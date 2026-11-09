package com.vladimir.spatiallinux;

import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal tar reader (ustar + GNU long names + PAX) that unpacks a rootfs into
 * app storage. Android forbids hard links for apps, so hard-linked entries are
 * materialised as copies once the whole archive has been read.
 */
final class TarExtractor {
    interface Progress { void onEntry(int count, String name); }

    static int extract(InputStream in, File dest, Progress progress) throws IOException {
        byte[] hdr = new byte[512];
        String longName = null, longLink = null;
        Map<String, String> pax = null;
        List<String[]> hardLinks = new ArrayList<>();
        List<Object[]> dirModes = new ArrayList<>();
        int count = 0;

        while (readFully(in, hdr)) {
            if (allZero(hdr)) break;
            String name = str(hdr, 0, 100);
            int mode = (int) num(hdr, 100, 8);
            long size = num(hdr, 124, 12);
            char type = (char) hdr[156];
            String link = str(hdr, 157, 100);
            if (str(hdr, 257, 5).equals("ustar")) {
                String prefix = str(hdr, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
            }

            if (type == 'L') { longName = cstr(readData(in, size)); continue; }
            if (type == 'K') { longLink = cstr(readData(in, size)); continue; }
            if (type == 'x') { pax = parsePax(readData(in, size)); continue; }
            if (type == 'g') { readData(in, size); continue; }

            if (longName != null) { name = longName; longName = null; }
            if (longLink != null) { link = longLink; longLink = null; }
            if (pax != null) {
                if (pax.containsKey("path")) name = pax.get("path");
                if (pax.containsKey("linkpath")) link = pax.get("linkpath");
                if (pax.containsKey("size")) size = Long.parseLong(pax.get("size"));
                pax = null;
            }

            String rel = normalize(name);
            if (rel == null) { skip(in, size); continue; }
            File f = new File(dest, rel);

            try {
                switch (type) {
                    case '5':
                        f.mkdirs();
                        dirModes.add(new Object[]{f, mode});
                        skip(in, size);
                        break;
                    case '2':
                        f.getParentFile().mkdirs();
                        f.delete();
                        Os.symlink(link, f.getPath());
                        skip(in, size);
                        break;
                    case '1':
                        hardLinks.add(new String[]{normalize(link), rel});
                        skip(in, size);
                        break;
                    case '0': case '\0': case '7':
                        f.getParentFile().mkdirs();
                        f.delete();
                        try (OutputStream out = new FileOutputStream(f)) {
                            copy(in, out, size);
                        }
                        skipPadding(in, size);
                        Os.chmod(f.getPath(), (mode & 07777) | 0600);
                        break;
                    default: // devices, fifos: not needed in a proot rootfs
                        skip(in, size);
                }
            } catch (android.system.ErrnoException e) {
                throw new IOException(rel + ": " + e.getMessage(), e);
            }
            if (++count % 500 == 0 && progress != null) progress.onEntry(count, rel);
        }

        for (String[] hl : hardLinks) {
            if (hl[0] == null) continue;
            File src = new File(dest, hl[0]), dst = new File(dest, hl[1]);
            dst.getParentFile().mkdirs();
            dst.delete();
            try (InputStream s = new FileInputStream(src); OutputStream o = new FileOutputStream(dst)) {
                copy(s, o, Long.MAX_VALUE);
            }
            try { Os.chmod(dst.getPath(), Os.stat(src.getPath()).st_mode & 07777); } catch (Exception ignored) { }
        }
        for (int i = dirModes.size() - 1; i >= 0; i--) {
            try { Os.chmod(((File) dirModes.get(i)[0]).getPath(), ((int) dirModes.get(i)[1] & 07777) | 0700); } catch (Exception ignored) { }
        }
        return count;
    }

    private static String normalize(String name) {
        if (name == null) return null;
        while (name.startsWith("./")) name = name.substring(2);
        while (name.startsWith("/")) name = name.substring(1);
        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        if (name.isEmpty() || name.equals(".")) return null;
        for (String part : name.split("/")) if (part.equals("..")) return null;
        return name;
    }

    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> m = new HashMap<>();
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int len = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            if (len <= 0) break;
            String rec = new String(data, sp + 1, i + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) m.put(rec.substring(0, eq), rec.substring(eq + 1));
            i += len;
        }
        return m;
    }

    private static long num(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) { // base-256
            long v = b[off] & 0x7f;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
            return v;
        }
        String s = str(b, off, len).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static String cstr(byte[] b) { return str(b, 0, b.length); }

    private static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) { if (n == 0) return false; throw new IOException("truncated tar"); }
            n += r;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        byte[] b = new byte[(int) size];
        if (size > 0 && !readFully(in, b)) throw new IOException("truncated tar");
        skipPadding(in, size);
        return b;
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = size;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) { if (size == Long.MAX_VALUE) return; throw new IOException("truncated tar"); }
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skip(InputStream in, long size) throws IOException {
        copy(in, new OutputStream() { @Override public void write(int b) { } @Override public void write(byte[] b, int o, int l) { } }, size);
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) readFully(in, new byte[(int) pad]);
    }
}
