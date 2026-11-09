package com.vladimir.spatiallinux;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Finds GUI apps installed in the Debian rootfs by reading their freedesktop
 * .desktop entries straight from app storage (no proot needed), and resolves
 * their icons from the icon themes. Paths inside the rootfs are "guest" paths;
 * absolute symlinks are re-rooted into the rootfs before following them.
 */
public final class DesktopApps {
    public static final class Entry {
        public String id, name, exec, icon;
        public boolean terminal, terminalEmulator;
        /** Key used for sessions / running dots. */
        public String key() { return "desktop:" + id; }
        /** Shell command to run inside Debian; Terminal=true apps run in xterm (styled by LinuxEnv's X resources). */
        public String command() { return terminal ? "xterm -e " + exec : exec; }
    }

    // In XDG priority order: a user's entry overrides the system one with the same name.
    private static final String[] APP_DIRS = {
            "/root/.local/share/applications", "/usr/local/share/applications", "/usr/share/applications"};
    // Duplicates: xterm's package also ships UXTerm, the same terminal in UTF-8 mode (ours already is).
    private static final String[] HIDDEN = {"debian-uxterm"};
    private static final String[] SIZES = {"512x512", "256x256", "192x192", "128x128", "96x96", "72x72", "64x64", "48x48", "32x32"};
    private static final String[] THEMES = {"hicolor", "Adwaita", "Yaru"};

    private final File root;

    public DesktopApps(File rootfs) { root = rootfs; }

    public List<Entry> scan() {
        ElectronApps.update(root);   // corrected launchers for Electron apps, before reading them
        List<Entry> out = new ArrayList<>();
        for (String dir : APP_DIRS) {
            File[] files = guest(dir).listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.getName().endsWith(".desktop")) continue;
                String id = f.getName().substring(0, f.getName().length() - ".desktop".length());
                if (isHidden(id) || contains(out, id)) continue;
                Entry e = parse(f, id);
                if (e != null) out.add(e);
            }
        }
        Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    private static boolean isHidden(String id) {
        for (String h : HIDDEN) if (h.equals(id)) return true;
        return false;
    }

    private static boolean contains(List<Entry> list, String id) {
        for (Entry e : list) if (e.id.equals(id)) return true;
        return false;
    }

    private Entry parse(File f, String id) {
        Entry e = new Entry();
        e.id = id;
        boolean inMain = false, app = false, hidden = false;
        try (BufferedReader r = new BufferedReader(new FileReader(resolve(f)))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("[")) { inMain = line.equals("[Desktop Entry]"); continue; }
                if (!inMain || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim(), v = line.substring(eq + 1).trim();
                switch (k) {
                    case "Type": app = v.equals("Application"); break;
                    case "Name": e.name = v; break;
                    case "Exec": e.exec = v; break;
                    case "Icon": e.icon = v; break;
                    case "Terminal": e.terminal = v.equalsIgnoreCase("true"); break;
                    case "Categories": e.terminalEmulator = (";" + v + ";").contains(";TerminalEmulator;"); break;
                    case "NoDisplay": case "Hidden": if (v.equalsIgnoreCase("true")) hidden = true; break;
                    case "OnlyShowIn": hidden = true; break;   // desktop-specific helpers (GNOME/KDE panels etc.)
                }
            }
        } catch (Exception ex) {
            return null;
        }
        if (!app || hidden || e.name == null || e.exec == null) return null;
        e.exec = e.exec.replaceAll("%[fFuUdDnNickvm]", "").replace("%%", "%").trim();
        return e.exec.isEmpty() ? null : e;
    }

    /** Best PNG/JPG icon for the entry (SVG/XPM can't be decoded on Android), or null. */
    public Bitmap icon(Entry e) {
        if (e.icon == null || e.icon.isEmpty()) return null;
        if (e.icon.startsWith("/")) return decode(guest(e.icon));
        String n = e.icon.replaceAll("\\.(png|svg|xpm)$", "");
        for (String theme : THEMES)
            for (String size : SIZES)
                for (String cat : new String[]{"apps", "categories", "devices"}) {
                    Bitmap b = decode(guest("/usr/share/icons/" + theme + "/" + size + "/" + cat + "/" + n + ".png"));
                    if (b != null) return b;
                }
        return decode(guest("/usr/share/pixmaps/" + n + ".png"));
    }

    private Bitmap decode(File f) {
        File real = resolve(f);
        if (!real.isFile()) return null;
        String name = real.getName().toLowerCase(Locale.ROOT);
        if (!(name.endsWith(".png") || name.endsWith(".jpg"))) return null;
        return BitmapFactory.decodeFile(real.getPath());
    }

    private File guest(String path) { return new File(root, path.startsWith("/") ? path.substring(1) : path); }

    /** Follows symlinks, mapping absolute targets back into the rootfs. */
    private File resolve(File f) {
        for (int i = 0; i < 16; i++) {
            String target;
            try { target = Os.readlink(f.getPath()); } catch (Exception notALink) { return f; }
            f = target.startsWith("/") ? guest(target) : new File(f.getParentFile(), target);
        }
        return f;
    }
}
