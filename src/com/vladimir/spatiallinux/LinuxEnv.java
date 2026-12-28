package com.vladimir.spatiallinux;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Owns the Debian rootfs in app storage and builds proot command lines.
 * proot and its loader ship as lib*.so in nativeLibraryDir, the only place an
 * app targeting API 29+ may exec() from.
 */
public final class LinuxEnv {
    public static final String TAG = "SpatialLinux";
    /**
     * The Debian rootfs is not shipped in the APK: on first run it is downloaded from Docker
     * Hub, the official debian:trixie-slim image for arm64 (a single gzipped tar layer), pinned
     * by its content digest so every install gets the same, verified files. Offline, a copy
     * with the same digest can be put at <external files>/seed/debian-rootfs.tar.gz.
     */
    static final String ROOTFS_REPO = "library/debian";
    static final String ROOTFS_SHA256 = "acd43e9bebc37bc4ba7a5f47bd7598913337803e53d468f37d940f11f5d5f1ef";
    static final String ROOTFS_SEED = "seed/debian-rootfs.tar.gz";

    // Files under /proc that SELinux hides from apps but that Linux tools expect.
    private static final String[] FAKE_PROC = {
            "/proc/stat", "/proc/loadavg", "/proc/uptime", "/proc/version", "/proc/vmstat",
            "/proc/sys/kernel/cap_last_cap", "/proc/sys/fs/inotify/max_user_watches"
    };

    public final Context context;
    public final File base, rootfs, tmp, fakeProc, libDir;

    public LinuxEnv(Context c) {
        context = c.getApplicationContext();
        base = context.getFilesDir();
        rootfs = new File(base, "debian");
        tmp = new File(base, "tmp");
        fakeProc = new File(base, "fakeproc");
        libDir = new File(context.getApplicationInfo().nativeLibraryDir);
    }

    public boolean isInstalled() { return new File(rootfs, ".spatiallinux-ok").exists(); }

    /** Fetches and unpacks the rootfs (first run only) and writes the Android-specific config. */
    public synchronized void install(LogSink log) throws IOException {
        if (isInstalled()) { configure(log); return; }
        File archive = rootfsArchive(log);
        log.line("Extracting Debian rootfs...");
        long t0 = System.currentTimeMillis();
        deleteTree(rootfs);
        rootfs.mkdirs();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(archive), 1 << 16), 1 << 16)) {
            int n = TarExtractor.extract(in, rootfs, (count, name) -> log.line("  " + count + " entries..."));
            log.line("Extracted " + n + " entries in " + (System.currentTimeMillis() - t0) + " ms");
        }
        configure(log);
        new FileOutputStream(new File(rootfs, ".spatiallinux-ok")).close();
        if (archive.getParentFile().equals(base)) archive.delete();   // keep a user's seed copy
    }

    /** The verified rootfs archive: the offline seed if present, else downloaded from Docker Hub. */
    private File rootfsArchive(LogSink log) throws IOException {
        File ext = context.getExternalFilesDir(null);
        File seed = ext == null ? null : new File(ext, ROOTFS_SEED);
        if (seed != null && seed.isFile()) {
            if (ROOTFS_SHA256.equals(sha256(seed))) { log.line("Using offline rootfs " + seed); return seed; }
            log.line("Ignoring " + seed + ": not the expected image (sha256 mismatch)");
        }
        File done = new File(base, "debian-rootfs.tar.gz");
        if (done.isFile() && ROOTFS_SHA256.equals(sha256(done))) return done;
        File part = new File(base, "debian-rootfs.tar.gz.part");
        log.line("Downloading Debian (" + ROOTFS_REPO + " sha256:" + ROOTFS_SHA256.substring(0, 12) + ") from Docker Hub...");
        // Anonymous pull token, then the blob (Docker Hub redirects to a signed CDN URL).
        String token;
        try (InputStream in = open("https://auth.docker.io/token?service=registry.docker.io&scope=repository:" + ROOTFS_REPO + ":pull", null)) {
            token = new org.json.JSONObject(new String(readAll(in), StandardCharsets.UTF_8)).getString("token");
        } catch (org.json.JSONException e) {
            throw new IOException("Docker Hub token: " + e.getMessage());
        }
        java.security.MessageDigest md = sha256Digest();
        long total = 0, nextLog = 0;
        try (InputStream in = open("https://registry-1.docker.io/v2/" + ROOTFS_REPO + "/blobs/sha256:" + ROOTFS_SHA256, token);
             FileOutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                total += n;
                if (total >= nextLog) { log.line("  " + (total >> 20) + " MB downloaded"); nextLog = total + (5 << 20); }
            }
        }
        if (!ROOTFS_SHA256.equals(hex(md.digest()))) { part.delete(); throw new IOException("downloaded Debian image failed its checksum"); }
        if (!part.renameTo(done)) throw new IOException("could not save " + done);
        log.line("Downloaded " + (total >> 20) + " MB, checksum OK");
        return done;
    }

    private static InputStream open(String url, String bearer) throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        int code = c.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " from " + url.replaceAll("\\?.*", ""));
        return new BufferedInputStream(c.getInputStream(), 1 << 16);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static java.security.MessageDigest sha256Digest() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String sha256(File f) throws IOException {
        java.security.MessageDigest md = sha256Digest();
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void configure(LogSink log) throws IOException {
        tmp.mkdirs();
        fakeProc.mkdirs();
        StringBuilder dns = new StringBuilder();
        for (String s : dnsServers()) dns.append("nameserver ").append(s).append('\n');
        write("etc/resolv.conf", dns.toString());
        write("etc/hosts", "127.0.0.1 localhost\n::1 localhost ip6-localhost\n127.0.1.1 x\n");
        write("etc/hostname", "x\n");
        // proot fakes root but cannot really drop privileges to _apt.
        write("etc/apt/apt.conf.d/01-spatiallinux", "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n");
        new File(rootfs, "tmp").mkdirs();
        try { android.system.Os.chmod(new File(rootfs, "tmp").getPath(), 01777); } catch (Exception ignored) { }
        writeFakeProc();
        writeOpenBridge();
        writeAudioConfig();
        writeXResources();
        writeTerminalEntry();
        new File(rootfs, SHARED_DIR).mkdirs();   // where command() maps the shared folder; makes it show up in ls
        log.line("Configured rootfs (dns: " + dns.toString().replace('\n', ' ').trim() + ")");
    }

    /** Folder (inside the rootfs) for exchanging files with a PC; see sharedDir(). */
    private static final String SHARED_DIR = "root/shared";

    /**
     * Android's side of /root/shared: <external files>/shared, which a PC sees over USB (MTP,
     * adb). Shared storage has no symlinks or executables, so it's only for passing files
     * across. Null while that storage is unavailable.
     */
    private File sharedDir() { return context.getExternalFilesDir("shared"); }

    private List<String> dnsServers() {
        List<String> out = new ArrayList<>();
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) for (InetAddress a : lp.getDnsServers()) out.add(a.getHostAddress());
        } catch (Exception e) {
            Log.w(TAG, "dns lookup failed", e);
        }
        if (out.isEmpty()) { out.add("8.8.8.8"); out.add("1.1.1.1"); }
        return out;
    }

    /** Folder (inside the rootfs) where the xdg-open bridge drops URLs for LinuxService to open. */
    public static final String OPEN_DIR = "tmp/.spatiallinux-open";

    /**
     * While this file exists (Settings: "Use Linux browser for links"), web links open in
     * Chromium inside the session of the app that opened them. Sign-ins then work: the
     * browser's app:// callback reaches the running app, which only accepts it from its
     * own proot session.
     */
    public static final String LINUX_BROWSER_FLAG = "etc/spatiallinux/linux-browser";

    /** X resources merged into every session (xrdb) before its app starts. */
    public static final String XRESOURCES = "etc/spatiallinux/Xresources";

    /**
     * Defaults for the stock xterm (and uxterm), so the Terminal app needs no special launch
     * command: a readable font and dark colours, a login shell, scrollback, and desktop-style
     * copy/paste (selecting copies; Ctrl+Shift+C / Ctrl+Shift+V).
     */
    private void writeXResources() throws IOException {
        StringBuilder r = new StringBuilder();
        for (String c : new String[]{"XTerm", "UXTerm"}) {
            r.append(c).append("*faceName: DejaVu Sans Mono\n")
                    .append(c).append("*faceSize: 24\n")
                    .append(c).append("*background: #1e1e1e\n")
                    .append(c).append("*foreground: #d4d4d4\n")
                    .append(c).append("*cursorColor: #aeafad\n")
                    .append(c).append("*cursorBlink: true\n")
                    .append(c).append("*saveLines: 5000\n")
                    .append(c).append("*loginShell: true\n")
                    .append(c).append("*selectToClipboard: true\n")
                    .append(c).append("*VT100.translations: #override \\\n")
                    .append("    Shift Ctrl <Key>C: copy-selection(CLIPBOARD) \\n\\\n")
                    .append("    Shift Ctrl <Key>V: insert-selection(CLIPBOARD)\n");
        }
        writeIfChanged(XRESOURCES, r.toString());
    }

    private static final String TERMINAL_ENTRY = "usr/local/share/applications/debian-xterm.desktop";
    private static final String TERMINAL_ICON = "usr/share/icons/hicolor/256x256/apps/spatiallinux-terminal.png";

    /**
     * xterm's launcher, renamed "Terminal" with our icon (res/raw/terminal_icon.png). It has the
     * same id as Debian's entry and sits in /usr/local, which XDG ranks first, so the dock shows
     * it like any other app. Removed again if xterm is uninstalled.
     */
    private void writeTerminalEntry() throws IOException {
        if (!new File(rootfs, "usr/bin/xterm").exists()) {
            new File(rootfs, TERMINAL_ENTRY).delete();
            return;
        }
        int id = context.getResources().getIdentifier("terminal_icon", "raw", context.getPackageName());
        File icon = new File(rootfs, TERMINAL_ICON);
        try (InputStream in = context.getResources().openRawResource(id)) {
            byte[] png = readAll(in);
            if (icon.length() != png.length) {
                icon.getParentFile().mkdirs();
                try (FileOutputStream o = new FileOutputStream(icon)) { o.write(png); }
            }
        }
        writeIfChanged(TERMINAL_ENTRY, "[Desktop Entry]\nType=Application\nName=Terminal\n"
                + "Comment=Command line (xterm)\nExec=xterm\nIcon=spatiallinux-terminal\n"
                + "Terminal=false\nCategories=System;TerminalEmulator;\n");
    }

    /**
     * /usr/local/bin/xdg-open (ahead of /usr/bin on PATH): web links are handed to
     * Android's browser by dropping <random>.url files into OPEN_DIR, or to Chromium
     * when LINUX_BROWSER_FLAG is set; anything else (local files, app:// links) goes to
     * Debian's own xdg-open. An app link handed back by that Chromium is the end of a
     * sign-in, so Chromium is then closed instead of lingering behind the app.
     */
    private void writeOpenBridge() throws IOException {
        String script = "#!/bin/sh\n"
                + "# SpatialLinux: open web links in the Android browser (picked up by the app's LinuxService),\n"
                + "# or in Chromium in this app's own session when the Linux-browser setting is on.\n"
                + "case \"$1\" in\n"
                + "  http://*|https://*)\n"
                + "    if [ -e /" + LINUX_BROWSER_FLAG + " ] && command -v chromium >/dev/null; then\n"
                + "      SPATIALLINUX_LOGIN_BROWSER=1 chromium \"$1\" >/dev/null 2>&1 &\n"
                + "      exit 0\n"
                + "    fi ;;\n"
                + "esac\n"
                + "# An app link (claude://...) from the login Chromium: deliver it, then close that Chromium.\n"
                + "if [ -n \"$SPATIALLINUX_LOGIN_BROWSER\" ] && [ \"$(cat /proc/$PPID/comm 2>/dev/null)\" = chromium ]; then\n"
                + "  case \"$1\" in\n"
                + "    http://*|https://*|mailto:*|file:*|/*) ;;\n"
                + "    *:*) env -u SPATIALLINUX_LOGIN_BROWSER /usr/bin/xdg-open \"$@\"; s=$?\n"
                + "         kill $PPID 2>/dev/null\n"
                + "         exit $s ;;\n"
                + "  esac\n"
                + "fi\n"
                + "unset SPATIALLINUX_LOGIN_BROWSER\n"
                + "case \"$1\" in\n"
                + "  http://*|https://*|mailto:*)\n"
                + "    d=/" + OPEN_DIR + "; mkdir -p \"$d\"\n"
                + "    f=$(mktemp \"$d/XXXXXX.tmp\") && printf '%s' \"$1\" > \"$f\" && mv \"$f\" \"${f%.tmp}.url\"\n"
                + "    exit $? ;;\n"
                + "esac\n"
                + "exec /usr/bin/xdg-open \"$@\"\n";
        File f = writeIfChanged("usr/local/bin/xdg-open", script);
        try { android.system.Os.chmod(f.getPath(), 0755); } catch (Exception ignored) { }
        // Debian's chromium launcher sources /etc/chromium.d/*: the same flags as our Electron apps.
        writeIfChanged("etc/chromium.d/spatiallinux",
                "export CHROMIUM_FLAGS=\"$CHROMIUM_FLAGS --no-sandbox --password-store=basic --disable-gpu --test-type\"\n");
    }

    public boolean linuxBrowser() { return new File(rootfs, LINUX_BROWSER_FLAG).exists(); }

    public boolean hasChromium() { return new File(rootfs, "usr/bin/chromium").exists(); }

    public void setLinuxBrowser(boolean on) {
        File f = new File(rootfs, LINUX_BROWSER_FLAG);
        if (!on) { f.delete(); return; }
        f.getParentFile().mkdirs();
        try { f.createNewFile(); } catch (IOException ignored) { }
    }

    /** PulseAudio socket shared by all sessions (one server, started by LinuxService). */
    public static final String PULSE_SOCKET = "/tmp/.spatiallinux-pulse/native";
    /** FIFO (inside the rootfs) that PulseAudio's headset_mic source reads; see MicBridge. */
    public static final String MIC_FIFO = "tmp/.spatiallinux-mic";
    /** FIFO (inside the rootfs) that PulseAudio's headset_speaker sink writes; see SpeakerBridge. */
    public static final String SPEAKER_FIFO = "tmp/.spatiallinux-speaker";

    /**
     * Audio: PulseAudio runs a minimal script (no hardware probing): a socket, plus the
     * headset mic and speakers as pipe source/sink that the app bridges to Android audio.
     * Clients never autospawn their own server, and ALSA-only apps are routed to Pulse.
     */
    private void writeAudioConfig() throws IOException {
        writeIfChanged("etc/pulse/spatiallinux.pa",
                "# SpatialLinux: written by the app on every start.\n"
                + "load-module module-native-protocol-unix auth-anonymous=1 socket=" + PULSE_SOCKET + "\n"
                + "load-module module-pipe-source source_name=headset_mic file=/" + MIC_FIFO
                + " format=s16le rate=" + MicBridge.RATE + " channels=1"
                + " source_properties=device.description=Headset_microphone\n"
                + "load-module module-pipe-sink sink_name=headset_speaker file=/" + SPEAKER_FIFO
                + " format=s16le rate=" + SpeakerBridge.RATE + " channels=2"
                + " sink_properties=device.description=Headset_speakers\n"
                + "set-default-source headset_mic\n"
                + "set-default-sink headset_speaker\n");
        writeIfChanged("etc/pulse/client.conf.d/spatiallinux.conf", "autospawn = no\n");
        writeIfChanged("etc/asound.conf", "pcm.!default { type pulse }\nctl.!default { type pulse }\n");
    }

    /**
     * configure() runs before every session: rewrite only on change so a file never
     * briefly disappears while an app might be reading it.
     */
    private File writeIfChanged(String rel, String content) throws IOException {
        File f = new File(rootfs, rel);
        try {
            if (new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).equals(content)) return f;
        } catch (IOException missing) { }
        write(rel, content);
        return f;
    }

    private void writeFakeProc() throws IOException {
        int cpus = Runtime.getRuntime().availableProcessors();
        StringBuilder stat = new StringBuilder("cpu  1000 0 1000 100000 0 0 0 0 0 0\n");
        for (int i = 0; i < cpus; i++) stat.append("cpu").append(i).append(" 100 0 100 10000 0 0 0 0 0 0\n");
        stat.append("intr 0\nctxt 0\nbtime ").append(System.currentTimeMillis() / 1000 - 3600)
                .append("\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n");
        writeAbs(new File(fakeProc, "stat"), stat.toString());
        writeAbs(new File(fakeProc, "loadavg"), "0.50 0.40 0.30 1/100 1000\n");
        writeAbs(new File(fakeProc, "uptime"), "3600.00 20000.00\n");
        writeAbs(new File(fakeProc, "version"), "Linux version " + System.getProperty("os.version") + " (spatiallinux) #1 SMP PREEMPT\n");
        writeAbs(new File(fakeProc, "vmstat"), "nr_free_pages 100000\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n");
        writeAbs(new File(fakeProc, "cap_last_cap"), "40\n");
        writeAbs(new File(fakeProc, "max_user_watches"), "524288\n");
    }

    /** Which of the /proc files tools expect are unreadable for this app. */
    public static List<String> unreadableProc() {
        List<String> out = new ArrayList<>();
        for (String p : FAKE_PROC) {
            try (FileInputStream in = new FileInputStream(p)) { in.read(new byte[16]); }
            catch (Exception e) { out.add(p); }
        }
        return out;
    }

    /** Full argv for running a shell command inside Debian. */
    public List<String> command(String shellCmd) {
        List<String> a = new ArrayList<>();
        a.add(new File(libDir, "libproot.so").getPath());
        a.add("--kill-on-exit");
        a.add("--link2symlink");
        a.add("--sysvipc");
        a.add("-L");
        a.add("-0");
        a.add("-r"); a.add(rootfs.getPath());
        a.add("-b"); a.add("/dev");
        a.add("-b"); a.add("/proc");
        a.add("-b"); a.add("/sys");
        a.add("-b"); a.add("/dev/urandom:/dev/random");
        a.add("-b"); a.add("/proc/self/fd:/dev/fd");
        a.add("-b"); a.add("/proc/self/fd/0:/dev/stdin");
        a.add("-b"); a.add("/proc/self/fd/1:/dev/stdout");
        a.add("-b"); a.add("/proc/self/fd/2:/dev/stderr");
        a.add("-b"); a.add(tmp.getPath() + ":/dev/shm");
        File shared = sharedDir();
        if (shared != null) { a.add("-b"); a.add(shared.getPath() + ":/" + SHARED_DIR); }
        for (String p : unreadableProc()) {
            a.add("-b"); a.add(new File(fakeProc, new File(p).getName()).getPath() + ":" + p);
        }
        a.add("-w"); a.add("/root");
        a.add("/usr/bin/env"); a.add("-i");
        a.add("HOME=/root"); a.add("USER=root"); a.add("LOGNAME=root");
        a.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        a.add("TERM=xterm-256color"); a.add("LANG=C.UTF-8"); a.add("TMPDIR=/tmp");
        a.add("DEBIAN_FRONTEND=noninteractive");
        a.add("BROWSER=xdg-open");   // Python webbrowser & co. go through the Android bridge too
        a.add("PULSE_SERVER=unix:" + PULSE_SOCKET);
        a.add("/bin/sh"); a.add("-c"); a.add(shellCmd);
        return a;
    }

    public ProcessBuilder processBuilder(String shellCmd) {
        ProcessBuilder pb = new ProcessBuilder(command(shellCmd));
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("LD_LIBRARY_PATH", libDir.getPath());
        env.put("PROOT_LOADER", new File(libDir, "libproot-loader.so").getPath());
        env.put("PROOT_TMP_DIR", tmp.getPath());
        env.put("HOME", base.getPath());
        env.put("PATH", "/system/bin");
        pb.directory(base);
        pb.redirectErrorStream(true);
        return pb;
    }

    private void write(String rel, String content) throws IOException {
        File f = new File(rootfs, rel);
        f.getParentFile().mkdirs();
        f.delete(); // may be a dangling symlink (e.g. resolv.conf)
        writeAbs(f, content);
    }

    private static void writeAbs(File f, String content) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(content.getBytes(StandardCharsets.UTF_8)); }
    }

    static void deleteTree(File f) {
        if (f.isDirectory() && !isSymlink(f)) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static boolean isSymlink(File f) {
        try { return android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.getPath()).st_mode); }
        catch (Exception e) { return false; }
    }

    public interface LogSink { void line(String s); }
}
