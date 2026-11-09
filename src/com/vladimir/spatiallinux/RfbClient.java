package com.vladimir.spatiallinux;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.nio.ByteBuffer;

/**
 * Minimal VNC (RFB 3.8) client for the Xvnc server running inside Debian, over Xvnc's
 * Unix socket in app-private storage (no TCP port other apps could reach).
 * Security "None", Raw + CopyRect + DesktopSize encodings, 32bpp with bytes
 * laid out R,G,B,A so the framebuffer can be uploaded to a Unity RGBA32
 * texture as-is (top row first).
 */
public class RfbClient {
    private final String socketPath;
    private volatile LocalSocket socket;
    private DataOutputStream out;
    private volatile ByteBuffer frame;
    private volatile int width, height;
    private volatile int frameVersion;
    private volatile boolean connected, closed;
    private volatile boolean canResize;
    private volatile int screenId;
    private volatile int[] wantedSize;
    private byte[] fb; // reader-thread copy, published to `frame` after each update

    public RfbClient(String socketPath) {
        this.socketPath = socketPath;
        Thread t = new Thread(this::run, "rfb-client");
        t.setDaemon(true);
        t.start();
    }

    public boolean isConnected() { return connected; }
    public int width() { return width; }
    public int height() { return height; }
    public int frameVersion() { return frameVersion; }
    public ByteBuffer frameBuffer() { return frame; }

    private void run() {
        while (!closed) {
            try {
                session();
            } catch (Exception e) {
                if (!closed) Log.i(LinuxEnv.TAG, "rfb: " + e.getMessage());
            }
            connected = false;
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    private void session() throws IOException {
        LocalSocket s = new LocalSocket();
        s.connect(new LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM));
        s.setReceiveBufferSize(1 << 20);
        socket = s;
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20));
        DataOutputStream o = new DataOutputStream(s.getOutputStream());

        byte[] ver = new byte[12];
        in.readFully(ver);
        o.write("RFB 003.008\n".getBytes());
        int nTypes = in.readUnsignedByte();
        if (nTypes == 0) throw new IOException("server refused: " + readString(in));
        boolean none = false;
        for (int i = 0; i < nTypes; i++) if (in.readUnsignedByte() == 1) none = true;
        if (!none) throw new IOException("server needs auth; start Xvnc with -SecurityTypes None");
        o.writeByte(1);
        if (in.readInt() != 0) throw new IOException("security failed: " + readString(in));

        o.writeByte(1); // shared
        int w = in.readUnsignedShort(), h = in.readUnsignedShort();
        in.skipBytes(16); // server pixel format
        String name = readString(in);

        // SetPixelFormat: 32bpp, depth 24, little endian, true colour, R at bit 0 -> bytes R,G,B,X.
        o.writeByte(0); o.write(new byte[3]);
        o.writeByte(32); o.writeByte(24); o.writeByte(0); o.writeByte(1);
        o.writeShort(255); o.writeShort(255); o.writeShort(255);
        o.writeByte(0); o.writeByte(8); o.writeByte(16);
        o.write(new byte[3]);
        // SetEncodings: CopyRect, Raw, ExtendedDesktopSize + DesktopSize + ExtendedClipboard pseudo-encodings.
        int[] enc = {1, 0, -308, -223, EXT_CLIPBOARD};
        o.writeByte(2); o.writeByte(0); o.writeShort(enc.length);
        for (int e : enc) o.writeInt(e);
        synchronized (this) { out = o; }

        resize(w, h);
        connected = true;
        Log.i(LinuxEnv.TAG, "rfb connected to '" + name + "' " + w + "x" + h);
        request(false);

        while (!closed) {
            int type = in.readUnsignedByte();
            switch (type) {
                case 0: readUpdate(in); request(true); break;
                case 1: { // SetColourMapEntries (unused in true colour)
                    in.skipBytes(3);
                    int n = in.readUnsignedShort();
                    in.skipBytes(n * 6);
                    break;
                }
                case 2: break; // Bell
                case 3: readCutText(in); break; // ServerCutText (clipboard)
                default: throw new IOException("unknown server message " + type);
            }
        }
    }

    private void readUpdate(DataInputStream in) throws IOException {
        in.readUnsignedByte();
        int rects = in.readUnsignedShort();
        for (int r = 0; r < rects; r++) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int enc = in.readInt();
            if (enc == 0) {
                int stride = width * 4;
                for (int row = 0; row < h; row++) {
                    int off = (y + row) * stride + x * 4;
                    in.readFully(fb, off, w * 4);
                    for (int i = off + 3; i < off + w * 4; i += 4) fb[i] = (byte) 255;
                }
            } else if (enc == 1) {
                int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
                copyRect(sx, sy, x, y, w, h);
            } else if (enc == -223) {
                resize(w, h);
            } else if (enc == -308) {
                int screens = in.readUnsignedByte();
                in.skipBytes(3);
                for (int i = 0; i < screens; i++) {
                    int id = in.readInt();
                    in.skipBytes(12);
                    if (i == 0) screenId = id;
                }
                canResize = true;
                if (w != width || h != height) resize(w, h);
                int[] want = wantedSize;
                if (want != null && (want[0] != width || want[1] != height)) sendSetSize(want[0], want[1]);
            } else {
                throw new IOException("unexpected encoding " + enc);
            }
        }
        ByteBuffer f = frame;
        synchronized (f) {
            f.clear();
            f.put(fb, 0, Math.min(fb.length, f.capacity()));
            f.rewind();
        }
        frameVersion++;
    }

    private void copyRect(int sx, int sy, int dx, int dy, int w, int h) {
        int stride = width * 4;
        byte[] tmp = new byte[w * 4 * h];
        for (int row = 0; row < h; row++) System.arraycopy(fb, (sy + row) * stride + sx * 4, tmp, row * w * 4, w * 4);
        for (int row = 0; row < h; row++) System.arraycopy(tmp, row * w * 4, fb, (dy + row) * stride + dx * 4, w * 4);
    }

    private void resize(int w, int h) {
        fb = new byte[w * h * 4];
        frame = ByteBuffer.allocateDirect(w * h * 4);
        width = w;
        height = h;
        frameVersion++;
    }

    private synchronized void request(boolean incremental) throws IOException {
        out.writeByte(3);
        out.writeByte(incremental ? 1 : 0);
        out.writeShort(0); out.writeShort(0);
        out.writeShort(width); out.writeShort(height);
        out.flush();
    }

    private static String readString(DataInputStream in) throws IOException {
        byte[] b = new byte[in.readInt()];
        in.readFully(b);
        return new String(b);
    }

    /** Asks the server to resize its screen (Xvnc applies it via RandR). */
    public void setSize(int w, int h) {
        wantedSize = new int[]{w, h};
        if (canResize) sendSetSize(w, h);
    }

    private void sendSetSize(int w, int h) {
        int id = screenId;
        send(o -> {
            o.writeByte(251); o.writeByte(0);
            o.writeShort(w); o.writeShort(h);
            o.writeByte(1); o.writeByte(0);
            o.writeInt(id); o.writeShort(0); o.writeShort(0); o.writeShort(w); o.writeShort(h); o.writeInt(0);
        });
    }

    // ---- input (any thread) ----

    /** buttonMask bits: 1=left 2=middle 4=right 8=wheel up 16=wheel down. */
    public void pointer(int x, int y, int buttonMask) {
        send(o -> {
            o.writeByte(5); o.writeByte(buttonMask);
            o.writeShort(Math.max(0, x)); o.writeShort(Math.max(0, y));
        });
    }

    /** One wheel notch: up (dir>0) or down at x,y. */
    public void wheel(int x, int y, int dir, int heldMask) {
        int b = dir > 0 ? 8 : 16;
        pointer(x, y, heldMask | b);
        pointer(x, y, heldMask);
    }

    /** X11 keysym (ASCII chars are their own keysym). */
    public void key(int keysym, boolean down) {
        send(o -> {
            o.writeByte(4); o.writeByte(down ? 1 : 0); o.writeShort(0);
            o.writeInt(keysym);
        });
    }

    /** Types a string by pressing each character's keysym. */
    public void text(String s) {
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int sym = cp == '\n' ? 0xff0d : cp < 0x100 ? cp : 0x01000000 | cp;
            key(sym, true);
            key(sym, false);
        }
    }

    // ---- clipboard ----
    // Xvnc mirrors the X CLIPBOARD/PRIMARY selections over RFB cut-text messages.
    // With the Extended Clipboard pseudo-encoding (TigerVNC) text travels as zlib'd
    // UTF-8 with lazy notify -> request -> provide; plain cut text is Latin-1 only.

    public interface ClipboardListener { void onText(String text); }

    private static final int EXT_CLIPBOARD = 0xC0A1E5CE;
    private static final int CLIP_TEXT = 1, CAPS = 1 << 24, REQUEST = 1 << 25, PEEK = 1 << 26, NOTIFY = 1 << 27, PROVIDE = 1 << 28;
    private static final int MAX_CLIP = 4 << 20;

    private volatile ClipboardListener clipboardListener;
    private volatile String localClip;      // what we last offered the server
    private volatile boolean extClipboard;  // server announced Extended Clipboard caps

    public void setClipboardListener(ClipboardListener l) { clipboardListener = l; }

    /** Makes text the X clipboard (both CLIPBOARD and PRIMARY, Xvnc's default). */
    public void setClipboard(String text) {
        if (text == null || text.equals(localClip)) return;
        localClip = text;
        if (extClipboard) {
            sendExt(NOTIFY | CLIP_TEXT, null);
        } else {
            byte[] b = text.replace("\r\n", "\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            send(o -> { o.writeByte(6); o.write(new byte[3]); o.writeInt(b.length); o.write(b); });
        }
    }

    private void readCutText(DataInputStream in) throws IOException {
        in.skipBytes(3);
        int len = in.readInt();
        if (len >= 0) {   // classic: Latin-1 text
            byte[] b = new byte[Math.min(len, MAX_CLIP)];
            in.readFully(b);
            in.skipBytes(len - b.length);
            deliver(new String(b, java.nio.charset.StandardCharsets.ISO_8859_1));
            return;
        }
        byte[] p = new byte[-len];
        in.readFully(p);
        int flags = ((p[0] & 255) << 24) | ((p[1] & 255) << 16) | ((p[2] & 255) << 8) | (p[3] & 255);
        if ((flags & CAPS) != 0) {
            extClipboard = true;
            // Our caps: text only, the four actions, 4 MiB max.
            sendExt(CAPS | REQUEST | PEEK | NOTIFY | PROVIDE | CLIP_TEXT, intBytes(MAX_CLIP));
            if (localClip != null) sendExt(NOTIFY | CLIP_TEXT, null);
        } else if ((flags & NOTIFY) != 0) {
            if ((flags & CLIP_TEXT) != 0) sendExt(REQUEST | CLIP_TEXT, null);   // fetch the new X clipboard
        } else if ((flags & REQUEST) != 0) {
            if ((flags & CLIP_TEXT) != 0 && localClip != null) sendExt(PROVIDE | CLIP_TEXT, zlibText(localClip));
        } else if ((flags & PEEK) != 0) {
            sendExt(NOTIFY | (localClip != null ? CLIP_TEXT : 0), null);
        } else if ((flags & PROVIDE) != 0 && (flags & CLIP_TEXT) != 0) {
            java.util.zip.Inflater inf = new java.util.zip.Inflater();
            inf.setInput(p, 4, p.length - 4);
            try {
                byte[] head = new byte[4];
                inflateFully(inf, head);
                int n = Math.min(((head[0] & 255) << 24) | ((head[1] & 255) << 16) | ((head[2] & 255) << 8) | (head[3] & 255), MAX_CLIP);
                byte[] text = new byte[n];
                inflateFully(inf, text);
                String s = new String(text, java.nio.charset.StandardCharsets.UTF_8);
                int nul = s.indexOf('\0');
                deliver(nul >= 0 ? s.substring(0, nul) : s);
            } catch (java.util.zip.DataFormatException e) {
                Log.i(LinuxEnv.TAG, "rfb clipboard: " + e.getMessage());
            } finally {
                inf.end();
            }
        }
    }

    private void deliver(String text) {
        text = text.replace("\r\n", "\n");
        localClip = text;   // it's ours now too; don't echo it back
        ClipboardListener l = clipboardListener;
        if (l != null) l.onText(text);
    }

    private void sendExt(int flags, byte[] payload) {
        byte[] body = payload == null ? new byte[0] : payload;
        send(o -> {
            o.writeByte(6); o.write(new byte[3]);
            o.writeInt(-(4 + body.length));
            o.writeInt(flags);
            o.write(body);
        });
    }

    /** Provide payload: zlib(u32 length + UTF-8 text with CRLF line ends + NUL). */
    private static byte[] zlibText(String s) {
        byte[] t = (s.replace("\r\n", "\n").replace("\n", "\r\n") + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        raw.write(intBytes(t.length), 0, 4);
        raw.write(t, 0, t.length);
        java.util.zip.Deflater def = new java.util.zip.Deflater();
        def.setInput(raw.toByteArray());
        def.finish();
        java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!def.finished()) z.write(buf, 0, def.deflate(buf));
        def.end();
        return z.toByteArray();
    }

    private static void inflateFully(java.util.zip.Inflater inf, byte[] dst) throws java.util.zip.DataFormatException {
        int off = 0;
        while (off < dst.length) {
            int n = inf.inflate(dst, off, dst.length - off);
            if (n == 0 && (inf.finished() || inf.needsInput())) break;
            off += n;
        }
    }

    private static byte[] intBytes(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private interface Msg { void write(DataOutputStream o) throws IOException; }

    // Input is written from one background thread: callers may be the Android main
    // thread (sockets are banned there) or Unity's render loop (must not block).
    private final java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor();

    private void send(Msg m) {
        if (closed) return;
        sender.execute(() -> {
            synchronized (this) {
                if (out == null || !connected) return;
                try { m.write(out); out.flush(); } catch (IOException e) { Log.i(LinuxEnv.TAG, "rfb send: " + e.getMessage()); }
            }
        });
    }

    public void close() {
        closed = true;
        sender.shutdown();
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }
}
