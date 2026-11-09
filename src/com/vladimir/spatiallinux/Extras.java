package com.vladimir.spatiallinux;

import java.util.ArrayList;
import java.util.List;

/**
 * Optional software offered on the first-launch setup screen. The base install (X server,
 * window manager, audio, xterm, basic tools) is always there; these are installed once, on
 * top, in the order listed.
 */
final class Extras {
    private Extras() { }

    static final class Extra {
        final String id, label;
        /** Debian packages, installed together with the other chosen extras' packages. */
        final String packages;
        /** Shell run before apt (e.g. adding a repository), or null. */
        final String before;
        /** Shell run after apt, or null. */
        final String after;

        Extra(String id, String label, String packages, String before, String after) {
            this.id = id; this.label = label;
            this.packages = packages; this.before = before; this.after = after;
        }
    }

    static final Extra[] ALL = {
            new Extra("vscode", "VS Code", "", null,
                    "if ! command -v code >/dev/null; then\n"
                    + "  D=/var/cache/spatiallinux/code.deb; mkdir -p /var/cache/spatiallinux\n"
                    + "  [ -f $D ] || curl -fL -o $D 'https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64'\n"
                    + "  apt-get install -y --no-install-recommends $D\n"
                    + "fi\n"
                    // Defaults that suit a headset: VS Code's own title bar (no window decorations here), no telemetry or self-update.
                    + "S=/root/.config/Code/User/settings.json; mkdir -p ${S%/*}\n"
                    + "[ -f $S ] || printf '{\\n  \"window.titleBarStyle\": \"custom\",\\n"
                    + "  \"security.workspace.trust.enabled\": false,\\n  \"telemetry.telemetryLevel\": \"off\",\\n"
                    + "  \"update.mode\": \"none\",\\n  \"workbench.startupEditor\": \"none\"\\n}\\n' > $S\n"),
            new Extra("chromium", "Chromium (needed for signing in)", "chromium", null, null),
            new Extra("git", "Git", "git openssh-client", null, null),
            new Extra("node", "Node.js 26", "nodejs",
                    "mkdir -p /etc/apt/keyrings\n"
                    + "curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key -o /etc/apt/keyrings/nodesource.asc\n"
                    + "echo 'deb [signed-by=/etc/apt/keyrings/nodesource.asc] https://deb.nodesource.com/node_26.x nodistro main'"
                    + " > /etc/apt/sources.list.d/nodesource.list\n", null),
            new Extra("python", "Python 3", "python3 python3-pip python3-venv", null, null),
    };

    /** Shell that installs the given extras (ids), or null if none are chosen. */
    static String script(List<String> ids) {
        List<Extra> chosen = new ArrayList<>();
        for (Extra e : ALL) if (ids.contains(e.id)) chosen.add(e);
        if (chosen.isEmpty()) return null;
        StringBuilder s = new StringBuilder("set -e\n");
        StringBuilder pkgs = new StringBuilder();
        for (Extra e : chosen) {
            if (e.before != null) s.append(e.before);
            if (!e.packages.isEmpty()) pkgs.append(' ').append(e.packages);
        }
        s.append("apt-get update || echo 'apt-get update failed (offline?) - using cached package lists'\n");
        if (pkgs.length() > 0) s.append("apt-get install -y --no-install-recommends").append(pkgs).append('\n');
        for (Extra e : chosen) if (e.after != null) s.append(e.after);
        return s.toString();
    }

    static String labels(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (Extra e : ALL) if (ids.contains(e.id)) sb.append(sb.length() > 0 ? ", " : "").append(e.label);
        return sb.toString();
    }
}
