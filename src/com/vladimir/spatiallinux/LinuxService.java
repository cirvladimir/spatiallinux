package com.vladimir.spatiallinux;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service that owns the proot processes so they survive the
 * activity pausing. Commands arrive as intents:
 *   cmd=<shell>            run once, stream output to the log
 *   cmd=<shell> job=<id>   long-running named job (restarted if it exists)
 *   builtin=install|setup|app:<display>:<w>x<h>|mic|chromium|selftest|jobs|stop:<id>|http:<url>
 * "setup" = rootfs (downloaded on first run) -> base packages; "app:..." = one window's session.
 */
public class LinuxService extends Service {
    public static final String EXTRA_CMD = "cmd", EXTRA_JOB = "job", EXTRA_BUILTIN = "builtin";
    public static final int SCREEN_W = 1600, SCREEN_H = 1000;
    private static final String CHANNEL = "spatiallinux";

    // Installs what every window needs once (X server, window manager, fonts, audio) plus the
    // Terminal app and a few basic tools; apt is a no-op when already installed. Everything else
    // the user installs with apt. Offline: debs pre-seeded into /var/cache/apt/archives are used
    // when the network is down.
    private static final String SETUP =
            "set -e\n"
            + "PKGS='ca-certificates curl procps less nano"
            + " tigervnc-standalone-server matchbox-window-manager fonts-dejavu-core x11-xserver-utils xauth dbus-x11 xterm"
            + " pulseaudio pulseaudio-utils libasound2-plugins'\n"
            + "if ! dpkg -s $PKGS >/dev/null 2>&1; then\n"
            + "  apt-get update || echo 'apt-get update failed (offline?) - using cached package lists'\n"
            + "  apt-get install -y --no-install-recommends $PKGS\n"
            + "fi\n"
            + "mkdir -p /root/workspace\n";

    /** Written (in the rootfs) once the first-launch extras are installed. */
    private static final String EXTRAS_DONE = "etc/spatiallinux/extras-installed";

    // Chromium, for Settings' "Use Linux browser for links", if it wasn't chosen at setup:
    // installed when that setting is first switched on.
    private static final String INSTALL_CHROMIUM =
            "apt-get update || echo 'apt-get update failed (offline?) - using cached package lists'\n"
            + "apt-get install -y --no-install-recommends chromium\n";

    // One PulseAudio server for all sessions (config: LinuxEnv.writeAudioConfig). The watcher
    // prints SPATIALLINUX_MIC 1/0 when "some app is capturing from headset_mic" changes, and
    // SPATIALLINUX_SPEAKER 1/0 likewise for playing to headset_speaker; corked (paused) streams
    // don't count, so an app that merely has a stream open releases the device.
    private static final String AUDIO =
            "export HOME=/root XDG_RUNTIME_DIR=/tmp/xdg LC_ALL=C\n"
            + "mkdir -p $XDG_RUNTIME_DIR " + new File(LinuxEnv.PULSE_SOCKET).getParent() + "\n"
            // A killed server leaves its socket and FIFOs behind, and the pipe modules refuse an existing FIFO.
            + "rm -f " + LinuxEnv.PULSE_SOCKET + " /" + LinuxEnv.MIC_FIFO + " /" + LinuxEnv.SPEAKER_FIFO + "\n"
            + "pulseaudio -n -F /etc/pulse/spatiallinux.pa --daemonize=no --use-pid-file=no --exit-idle-time=-1"
            + " --disable-shm=yes --realtime=no --high-priority=no --log-target=stderr --log-level=notice &\n"
            + "PA=$!\n"
            + "for i in $(seq 100); do pactl info >/dev/null 2>&1 && break; sleep 0.1; done\n"
            // busy <streams> <field> <devices> <name>: 1 while an unpaused stream uses that device.
            + "busy() {\n"
            + "  d=$(pactl list short $3 | awk -v n=\"$4\" '$2==n {print $1}')\n"
            + "  pactl list $1 | awk -v f=\"$2\" -v d=\"$d\" '/^[^\\t]/ {dev=\"\"} $0 ~ \"^\\t\" f \": \" {dev=$2}"
            + " /^\\tCorked: no/ {if (dev==d) n++} END {print (n>0 ? 1 : 0)}'\n"
            + "}\n"
            + "report() {\n"
            + "  m=$(busy source-outputs Source sources headset_mic); s=$(busy sink-inputs Sink sinks headset_speaker)\n"
            + "  [ \"$m\" = \"$mic\" ] || { mic=$m; echo \"SPATIALLINUX_MIC $mic\"; }\n"
            + "  [ \"$s\" = \"$spk\" ] || { spk=$s; echo \"SPATIALLINUX_SPEAKER $spk\"; }\n"
            + "}\n"
            + "report\n"
            + "pactl subscribe | while read -r line; do\n"
            + "  case \"$line\" in *source-output*|*sink-input*) report ;; esac\n"
            + "done\n"
            + "kill $PA\n";

    // Shared state so any UI (probe activity, Unity) can poll it.
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();
    private static int logSeq = 0;
    private static Writer logFile;
    private static volatile String status = "stopped";
    private static volatile String warning = "";
    private static volatile boolean setupDone = false;

    // Per-window X sessions (2D dock): display :n serves VNC on the Unix socket vncSocket(n), never TCP.
    // The socket lives in app-private storage, so other Android apps can't connect (TCP localhost
    // would let any app with INTERNET permission watch the screen and type into Linux).
    static final String VNC_DIR = "/tmp/.spatiallinux-vnc";
    /** Session exit code: another app's X server already owns the display number. */
    private static final int DISPLAY_BUSY = 75;
    /** Path of display n's VNC socket inside Debian; on Android it is under the rootfs. */
    static String vncSocket(int n) { return VNC_DIR + "/" + n; }
    public static final int FIRST_SESSION = 10, LAST_SESSION = 60;
    private static final Map<Integer, String> sessions = new HashMap<>();
    private static final Map<Integer, String> sessionCommands = new HashMap<>();

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, Process> jobs = new HashMap<>();
    private final Set<String> stopping = new HashSet<>();
    private LinuxEnv env;
    private MicBridge mic;
    private SpeakerBridge speaker;
    private volatile boolean micWanted, askedMicPermission;
    private PowerManager.WakeLock wake;
    /** Chromium install for the Linux-browser setting: "", "installing" or "failed". */
    private static volatile String chromium = "";

    // ---- static API (called from Unity via JNI) ----

    public static void start(Context c, Intent extras) {
        Intent i = new Intent(c, LinuxService.class);
        if (extras != null && extras.getExtras() != null) i.putExtras(extras.getExtras());
        c.startForegroundService(i);
    }

    public static void startBuiltin(Context c, String builtin) {
        Intent i = new Intent();
        i.putExtra(EXTRA_BUILTIN, builtin);
        start(c, i);
    }

    public static void runCommand(Context c, String cmd) {
        Intent i = new Intent();
        i.putExtra(EXTRA_CMD, cmd);
        start(c, i);
    }

    public static boolean isSetupDone() { return setupDone; }

    /**
     * Starts an installed app on its own Xvnc display sized w x h: key names the session
     * (running dots, zoom), command is the shell command run inside Debian. Returns the
     * display number; connect a RfbClient to vncSocket(display) under the rootfs.
     */
    public static int launchApp(Context c, String key, String command, int w, int h) {
        int n;
        File rootfs = new LinuxEnv(c).rootfs;
        synchronized (sessions) {
            n = FIRST_SESSION;
            while ((sessions.containsKey(n) || displayInUse(rootfs, n)) && n < LAST_SESSION) n++;
            sessions.put(n, key);
            if (command != null) sessionCommands.put(n, command);
        }
        startBuiltin(c, "app:" + n + ":" + w + "x" + h);
        return n;
    }

    public static boolean isSessionAlive(int display) {
        synchronized (sessions) { return sessions.containsKey(display); }
    }

    /**
     * True when an X server still owns display :n (its /tmp/.Xn-lock names a live pid),
     * e.g. one left behind by an older build. Never reuse it: a new window would attach to it.
     */
    private static boolean displayInUse(File rootfs, int n) {
        try {
            String pid = readProc(new File(rootfs, "tmp/.X" + n + "-lock")).trim();
            return !pid.isEmpty() && new File("/proc/" + Integer.parseInt(pid)).exists();
        } catch (Exception e) {
            return false;   // no lock file (or unreadable) = free
        }
    }

    /** Number of open sessions running this app (dock running indicators). */
    public static int sessionCount(String app) {
        int n = 0;
        synchronized (sessions) { for (String a : sessions.values()) if (a.equals(app)) n++; }
        return n;
    }

    public static void closeApp(Context c, int display) { startBuiltin(c, "stop:app" + display); }

    public static String status() { return status; }
    public static String chromiumState() { return chromium; }
    public static String warning() { return warning; }

    public static synchronized void log(String line) {
        Log.i(LinuxEnv.TAG, line);
        LOG.addLast(line);
        while (LOG.size() > 500) LOG.removeFirst();
        logSeq++;
        try { if (logFile != null) { logFile.write(line + "\n"); logFile.flush(); } } catch (IOException ignored) { }
    }

    public static synchronized int logSeq() { return logSeq; }

    public static synchronized String logTail(int lines) {
        StringBuilder sb = new StringBuilder();
        int skip = Math.max(0, LOG.size() - lines), i = 0;
        for (String l : LOG) if (i++ >= skip) sb.append(l).append('\n');
        return sb.toString();
    }

    private static void setStatus(String s) { status = s; log("STATUS " + s); }

    // ---- xdg-open bridge: links opened in Linux open in the Android browser ----

    private android.os.FileObserver openWatcher;

    private void watchOpenRequests() {
        File dir = new File(env.rootfs, LinuxEnv.OPEN_DIR);
        dir.mkdirs();
        openWatcher = new android.os.FileObserver(dir, android.os.FileObserver.MOVED_TO | android.os.FileObserver.CLOSE_WRITE) {
            @Override public void onEvent(int event, String name) {
                if (name != null && name.endsWith(".url")) openRequest(new File(dir, name));
            }
        };
        openWatcher.startWatching();
        File[] pending = dir.listFiles((d, n) -> n.endsWith(".url"));
        if (pending != null) for (File f : pending) openRequest(f);
    }

    private void openRequest(File f) {
        String url;
        try {
            url = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return;   // already handled (watch event + startup scan race)
        } finally {
            f.delete();
        }
        android.net.Uri uri = android.net.Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("mailto")) {
            log("xdg-open: refused " + scheme + " link");
            return;
        }
        log("xdg-open -> Android: " + url);
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            log("xdg-open: no Android app to open " + url + " (" + e.getMessage() + ")");
        }
    }

    // ---- service lifecycle ----

    @Override public void onCreate() {
        super.onCreate();
        env = new LinuxEnv(this);
        synchronized (LinuxService.class) {
            try { File d = new File(getFilesDir(), "logs"); d.mkdirs(); logFile = new FileWriter(new File(d, "spatiallinux.log"), true); }
            catch (IOException ignored) { }
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Linux", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, notification(false), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        mic = new MicBridge(new File(env.rootfs, LinuxEnv.MIC_FIFO));
        speaker = new SpeakerBridge(new File(env.rootfs, LinuxEnv.SPEAKER_FIFO));
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spatiallinux:jobs");
        wake.acquire();
        watchOpenRequests();
    }

    private Notification notification(boolean micOn) {
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("SpatialLinux").setContentText(micOn ? "A Linux app is using the microphone" : "Debian is running")
                .setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;
        String builtin = intent.getStringExtra(EXTRA_BUILTIN);
        String cmd = intent.getStringExtra(EXTRA_CMD);
        String job = intent.getStringExtra(EXTRA_JOB);
        if (builtin != null) pool.execute(() -> runBuiltin(builtin));
        else if (cmd != null) pool.execute(() -> runShell(job != null ? job : "cmd", cmd, job != null));
        return START_STICKY;
    }

    @Override public void onDestroy() {
        java.util.List<String> ids;
        synchronized (jobs) { ids = new java.util.ArrayList<>(jobs.keySet()); }
        for (String id : ids) stopJob(id);
        if (wake.isHeld()) wake.release();
        if (openWatcher != null) openWatcher.stopWatching();
        mic.setActive(false);
        speaker.setActive(false);
        pool.shutdownNow();
        status = "stopped";
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void runBuiltin(String b) {
        try {
            if (b.equals("install")) { env.install(LinuxService::log); }
            else if (b.equals("setup")) { ensureSetup(); }
            else if (b.startsWith("app:")) { runApp(b.split(":")); }
            else if (b.equals("selftest")) { selfTest(); }
            else if (b.equals("mic")) { applyMic(); }
            else if (b.equals("chromium")) { installChromium(); }
            else if (b.equals("jobs")) { synchronized (jobs) { log("jobs: " + jobs.keySet()); } }
            else if (b.startsWith("stop:")) { stopJob(b.substring(5), true); }
            else if (b.startsWith("http:")) { log("HTTP " + b.substring(5) + " -> " + httpStatus(b.substring(5))); }
            else log("unknown builtin " + b);
        } catch (Throwable t) {
            log("builtin " + b + " failed: " + t);
        }
    }

    /** Rootfs + dev toolchain, once per service lifetime. */
    private synchronized boolean ensureSetup() throws Exception {
        if (setupDone) return true;
        java.util.List<String> extras = Settings.setupChoice(this);
        if (extras == null) { setStatus("choose what to install"); return false; }   // first-launch screen still open
        setStatus(env.isInstalled() ? "starting Debian" : "downloading Debian (first run, about 30 MB)");
        env.install(LinuxService::log);
        importSeed();
        setStatus("installing the base system (first run can take a few minutes)");
        if (runShell("setup", SETUP, false) != 0) {
            String net = httpStatus("http://deb.debian.org/debian/dists/trixie/InRelease");
            setStatus("error: base install failed" + (net.startsWith("200") ? "" : " - network: " + net));
            return false;
        }
        // The extras chosen on the first-launch screen, once: removing one later with apt is the user's call.
        File extrasDone = new File(env.rootfs, EXTRAS_DONE);
        String script = Extras.script(extras);
        if (script != null && !extrasDone.exists()) {
            setStatus("installing " + Extras.labels(extras) + " (can take several minutes)");
            if (runShell("extras", script, false) == 0) {
                new java.io.FileOutputStream(extrasDone).close();
            } else {
                warning = "Installing " + Extras.labels(extras) + " failed; it is retried on the next start (log: adb logcat -s SpatialLinux)";
                log("WARNING " + warning);
            }
        }
        setupDone = true;
        pool.execute(this::keepAudio);
        setStatus("Linux ready");
        return true;
    }

    private void installChromium() throws Exception {
        if (chromium.equals("installing") || !ensureSetup()) return;
        chromium = "installing";
        boolean ok = runShell("chromium", INSTALL_CHROMIUM, false) == 0;
        chromium = ok ? "" : "failed";
        log(ok ? "chromium installed" : "chromium install failed");
    }

    /** builtin app:<display>:<w>x<h> - one Xvnc + WM + app; the session ends when the app exits. */
    private void runApp(String[] a) {
        int n = Integer.parseInt(a[1]);
        String size = a.length > 2 ? a[2] : SCREEN_W + "x" + SCREEN_H;
        String app, command;
        synchronized (sessions) {
            app = sessions.get(n);
            command = sessionCommands.get(n);
        }
        if (app == null) return;
        if (command == null) {
            log("session :" + n + " (" + app + "): no command");
            synchronized (sessions) { sessions.remove(n); }
            return;
        }
        try {
            if (!ensureSetup()) return;
            String script = "export DISPLAY=:" + n + " HOME=/root XDG_RUNTIME_DIR=/tmp/xdg; mkdir -p $XDG_RUNTIME_DIR /tmp/.X11-unix\n"
                    + "rm -f /tmp/.X" + n + "-lock /tmp/.X11-unix/X" + n + " " + vncSocket(n) + "\n"
                    + "mkdir -p " + VNC_DIR + "; chmod 700 " + VNC_DIR + "\n"
                    + "Xvnc :" + n + " -geometry " + size + " -depth 24 -SecurityTypes None"
                    + " -rfbport -1 -rfbunixpath " + vncSocket(n) + " -rfbunixmode 0600 -AlwaysShared -ac -nolisten tcp >/tmp/.spatiallinux-xvnc" + n + ".log 2>&1 &\n"
                    + "XV=$!; for i in $(seq 100); do [ -e /tmp/.X11-unix/X" + n + " ] && break; kill -0 $XV 2>/dev/null || break; sleep 0.1; done\n"
                    // X's abstract socket names are shared by all Android apps, so another app's X server
                    // (another proot Linux, for example) can already own this display number.
                    + "grep -q 'server already running' /tmp/.spatiallinux-xvnc" + n + ".log && exit " + DISPLAY_BUSY + "\n"
                    + "matchbox-window-manager -use_titlebar no >/dev/null 2>&1 &\n"
                    // Our defaults for X apps (xterm's font, colours, Ctrl+Shift+C/V): LinuxEnv.writeXResources.
                    + "xrdb -merge /" + LinuxEnv.XRESOURCES + " 2>/dev/null\n"
                    // The app's pid lets closing the window ask it to quit first (see askToQuit).
                    + command + " &\n"
                    + "echo $! > /" + appPidFile(n) + "; wait $!\n";
            int code = runShell("app" + n, script, true);
            log("session :" + n + " (" + app + ") ended, exit " + code);
            boolean closedByUs;
            synchronized (jobs) { closedByUs = stopping.remove("app" + n); }
            if (code == DISPLAY_BUSY) {
                warning = "Couldn't open " + app.replace("desktop:", "") + ": X display :" + n
                        + " is already used by another app on the headset (another Linux app?). Close that app and try again.";
                log("WARNING " + warning);
            } else if (code == 137 && !closedByUs) {
                warning = "Android killed a Linux app (32-process limit). Run once on your PC: "
                        + "adb shell settings put global settings_enable_monitor_phantom_procs false";
                log("WARNING " + warning);
            }
        } catch (Exception e) {
            log("session :" + n + " failed: " + e);
        } finally {
            new File(env.rootfs, appPidFile(n)).delete();   // never let a later session signal a reused pid
            synchronized (sessions) { sessions.remove(n); sessionCommands.remove(n); }
        }
    }

    /** Where session :n records its app's pid (relative to the rootfs). */
    private static String appPidFile(int n) { return "tmp/.spatiallinux-app" + n + ".pid"; }

    /**
     * Offline install: anything adb-pushed to <external files>/seed/{lists,debs} is copied
     * into apt's lists/cache so setup works without network (the rootfs itself: LinuxEnv).
     */
    private void importSeed() {
        File seed = new File(getExternalFilesDir(null), "seed");
        if (!seed.isDirectory()) return;
        int n = 0;
        n += copyDir(new File(seed, "lists"), new File(env.rootfs, "var/lib/apt/lists"));
        n += copyDir(new File(seed, "debs"), new File(env.rootfs, "var/cache/apt/archives"));
        log("imported " + n + " seed files from " + seed);
    }

    private static int copyDir(File from, File to) {
        File[] files = from.listFiles();
        if (files == null) return 0;
        to.mkdirs();
        int n = 0;
        for (File f : files) if (f.isFile() && copyFile(f, new File(to, f.getName()))) n++;
        return n;
    }

    private static boolean copyFile(File from, File to) {
        if (to.isFile() && to.length() == from.length()) return false;
        to.getParentFile().mkdirs();
        try (java.io.InputStream i = new java.io.FileInputStream(from); java.io.OutputStream o = new java.io.FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = i.read(buf)) > 0) o.write(buf, 0, r);
            return true;
        } catch (IOException e) {
            log("seed copy failed " + from + ": " + e.getMessage());
            return false;
        }
    }

    // ---- audio: PulseAudio server + headset mic (on only while a Linux app records) ----

    private void keepAudio() {
        for (int attempt = 0; attempt < 5; attempt++) {
            int code = runShell("audio", AUDIO, true, this::onAudioLine);
            micWanted = false;
            applyMic();
            speaker.setActive(false);
            synchronized (jobs) { if (stopping.remove("audio")) return; }
            log("audio server exited (" + code + "), restarting");
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        }
        log("audio server keeps exiting; Linux apps have no microphone (see [audio] log lines)");
    }

    private void onAudioLine(String line) {
        if (line.startsWith("SPATIALLINUX_MIC ")) {
            micWanted = line.endsWith(" 1");
            applyMic();
        } else if (line.startsWith("SPATIALLINUX_SPEAKER ")) {
            speaker.setActive(line.endsWith(" 1"));
        }
    }

    /**
     * Records while a Linux app is capturing. The foreground service gains the microphone
     * type for that time, so capture keeps working when the app's window loses focus.
     */
    private synchronized void applyMic() {
        boolean on = micWanted;
        if (on && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            on = false;
            if (!askedMicPermission) {   // once per run; the dock re-applies after the user answers
                askedMicPermission = true;
                log("mic: a Linux app wants the microphone; asking for permission");
                startActivity(new Intent(this, DockActivity.class).putExtra(DockActivity.EXTRA_ASK_MIC, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        }
        try {
            startForeground(1, notification(on), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    | (on ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        } catch (Exception e) {
            log("mic: could not add the microphone service type (" + e + "); capture may be silent in the background");
        }
        mic.setActive(on);
    }

    /** Runs a command in Debian, streaming output. Returns the exit code. */
    public int runShell(String tag, String cmd, boolean asJob) { return runShell(tag, cmd, asJob, null); }

    /** Same, also handing each output line to onLine. */
    private int runShell(String tag, String cmd, boolean asJob, LinuxEnv.LogSink onLine) {
        try {
            env.install(LinuxService::log);
            if (asJob) stopJob(tag);
            log("[" + tag + "] $ " + cmd.replace('\n', ' '));
            ProcessBuilder pb = env.processBuilder(cmd);
            // Marks proot and helpers it forks (e.g. its shm helper) so stopJob can find them all.
            if (asJob) pb.environment().put(JOB_MARKER, tag);
            Process p = pb.start();
            if (asJob) synchronized (jobs) { jobs.put(tag, p); }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log("[" + tag + "] " + line);
                    if (onLine != null) onLine.line(line);
                }
            }
            int code = p.waitFor();
            log("[" + tag + "] EXIT=" + code);
            if (asJob) synchronized (jobs) { if (jobs.get(tag) == p) jobs.remove(tag); }
            return code;
        } catch (Exception e) {
            log("[" + tag + "] failed: " + e);
            return -1;
        }
    }

    private void stopJob(String id) { stopJob(id, false); }

    /** graceful: for a window's session, let its app quit cleanly before killing what is left. */
    private void stopJob(String id, boolean graceful) {
        Process p;
        synchronized (jobs) { p = jobs.remove(id); if (p != null) stopping.add(id); }
        if (p == null) return;
        String quit = graceful && id.startsWith("app") ? askToQuit(Integer.parseInt(id.substring(3))) : "";
        int killed = killJobProcesses(id, pidOf(p));
        p.destroy();
        log("stopped job " + id + quit + " (" + killed + " processes killed)");
    }

    /**
     * Closing a window should act like closing it on a desktop, not like pulling the plug:
     * SIGTERM the session's app (Electron apps such as VS Code treat it like File > Quit and
     * save their state) and give it a few seconds. Returns a note for the log.
     */
    private String askToQuit(int n) {
        int pid;
        try { pid = Integer.parseInt(readProc(new File(env.rootfs, appPidFile(n))).trim()); }
        catch (Exception e) { return ""; }
        File proc = new File("/proc/" + pid);
        if (!proc.exists()) return "";
        try {   // second guard (pid files are removed at session end): it must be this session's process
            if (!readProc(new File(proc, "environ")).contains("\0DISPLAY=:" + n + "\0")) return "";
        } catch (IOException unreadable) { }   // non-dumpable processes hide environ; the pid file is still current
        android.os.Process.sendSignal(pid, android.system.OsConstants.SIGTERM);
        for (int i = 0; i < 50 && proc.exists(); i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        return proc.exists() ? " (app ignored the quit request for 5 s)" : " (app quit cleanly)";
    }

    private static final String JOB_MARKER = "SPATIALLINUX_JOB";

    /**
     * SIGKILLs everything belonging to a job. Destroying the proot process is not enough:
     * proot ignores SIGTERM for its tracees and only tears down when its first program
     * exits, and Electron/crashpad helpers daemonize. A job's processes are:
     *   - proot and anything it forks itself (they carry JOB_MARKER in their environment),
     *   - every descendant of the proot process,
     *   - for display sessions, any guest process with DISPLAY=:N (daemonized helpers).
     * Android only shows an app its own processes in /proc, so this never reaches others.
     */
    private static int killJobProcesses(String id, int rootPid) {
        String display = id.startsWith("app") ? ":" + id.substring(3) : id.equals("desktop") ? ":1" : null;
        Map<Integer, Integer> parent = new HashMap<>();
        Set<Integer> targets = new HashSet<>();
        int self = android.os.Process.myPid();
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return 0;
        for (File d : procs) {
            int pid;
            try { pid = Integer.parseInt(d.getName()); } catch (NumberFormatException e) { continue; }
            if (pid == self) continue;
            try {
                String stat = readProc(new File(d, "stat"));
                String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                parent.put(pid, Integer.parseInt(f[1]));
            } catch (Exception e) {
                continue;
            }
            try {
                String environ = "\0" + readProc(new File(d, "environ"));
                if (environ.contains("\0" + JOB_MARKER + "=" + id + "\0")
                        || (display != null && environ.contains("\0DISPLAY=" + display + "\0"))) targets.add(pid);
            } catch (Exception ignored) { }   // environ of non-dumpable processes is unreadable; ancestry covers them
        }
        if (rootPid > 0) targets.add(rootPid);
        boolean grew = true;
        while (grew) {   // close over descendants
            grew = false;
            for (Map.Entry<Integer, Integer> e : parent.entrySet())
                if (!targets.contains(e.getKey()) && targets.contains(e.getValue())) { targets.add(e.getKey()); grew = true; }
        }
        targets.remove(self);
        for (int pid : targets) android.os.Process.sendSignal(pid, android.os.Process.SIGNAL_KILL);
        return targets.size();
    }

    private static String readProc(File f) throws IOException {
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Android's Process.toString() is "Process[pid=N, ...]"; there is no public pid accessor. */
    private static int pidOf(Process p) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("pid=(\\d+)").matcher(String.valueOf(p));
        if (m.find()) return Integer.parseInt(m.group(1));
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Exception e) {
            return -1;
        }
    }

    static String httpStatus(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(3000); c.setReadTimeout(5000); c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            c.disconnect();
            return code + (loc != null ? " -> " + loc : "");
        } catch (Exception e) {
            return "ERR " + e.getMessage();
        }
    }

    private void selfTest() throws Exception {
        log("=== SELFTEST start (sdk " + android.os.Build.VERSION.SDK_INT + ", target "
                + getApplicationInfo().targetSdkVersion + ") ===");
        long t0 = System.currentTimeMillis();
        env.install(LinuxService::log);
        log("TEST install: " + (System.currentTimeMillis() - t0) + " ms");
        log("TEST unreadable /proc for app: " + LinuxEnv.unreadableProc());

        result("exec", runShell("t-exec", "cat /etc/os-release | head -1; uname -srm; id -u", false));
        result("hardlink", runShell("t-link", "cd /tmp && echo hi > a && ln -f a b && cat b && rm a b", false));
        result("procfs", runShell("t-proc", "head -2 /proc/stat; cat /proc/loadavg; nproc; head -3 /proc/meminfo", false));
        result("perf", runShell("t-perf",
                "s=$(date +%s%N); i=0; while [ $i -lt 2000 ]; do i=$((i+1)); done; m=$(date +%s%N); "
                        + "for j in $(seq 1 100); do /bin/true; done; e=$(date +%s%N); "
                        + "echo loop2000_ms=$(( (m-s)/1000000 )) exec100_ms=$(( (e-m)/1000000 ))", false));
        result("dns", runShell("t-dns", "getent hosts deb.debian.org", false));
        log("TEST http deb.debian.org: " + httpStatus("http://deb.debian.org/debian/dists/trixie/InRelease"));
        log("TEST https deb.debian.org: " + httpStatus("https://deb.debian.org/debian/dists/trixie/InRelease"));

        // Phantom-process limit: spawn 40 sleeps and see how many survive.
        result("proclimit", runShell("t-procs",
                "pids=''; for i in $(seq 1 40); do sleep 300 & pids=\"$pids $!\"; done; "
                        + "for t in 5 20 40 60; do sleep $([ $t = 5 ] && echo 5 || echo 20); "
                        + "n=0; for p in $pids; do kill -0 $p 2>/dev/null && n=$((n+1)); done; echo t=${t}s alive=$n/40; done; "
                        + "kill $pids 2>/dev/null; true", false));
        log("=== SELFTEST done in " + (System.currentTimeMillis() - t0) / 1000 + " s ===");
    }

    private static void result(String name, int code) { log("TEST " + name + ": " + (code == 0 ? "PASS" : "FAIL exit=" + code)); }
}
