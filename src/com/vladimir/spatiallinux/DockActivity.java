package com.vladimir.spatiallinux;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.TextView;

/**
 * The 2D launcher, styled after Ubuntu's app grid: icon tiles over an aubergine
 * wallpaper, one tile per app found in Debian's .desktop files. A click brings an
 * app's open window back, or opens one; terminals open a new window per click.
 * Orange dots = running windows. Setup
 * progress and warnings show at the bottom. The last tile opens Settings (icon
 * size, each app's zoom) in its own window.
 */
public class DockActivity extends Activity {
    /**
     * Pixels per dock unit. Fixed rather than the display density: some headsets give
     * freely resizable apps a lower density (2.0) than plain 2D windows (2.5), and the dock
     * was sized for 2.5.
     */
    static final float UNIT = 2.5f;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float dp = UNIT;
    private android.widget.ScrollView scroll;
    private DockItem settings;
    private TextView status;
    private GridLayout grid;
    private DesktopApps desktopApps;
    // Discovered apps currently shown, keyed by session key ("desktop:<id>").
    private final java.util.Map<String, DockItem> discovered = new java.util.LinkedHashMap<>();
    private String shownSignature = "";
    private String pendingLaunch;
    private long nextScan;
    private volatile boolean scanning;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);

        FrameLayout root = new FrameLayout(this);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.rgb(44, 0, 30), Color.rgb(94, 39, 80), Color.rgb(119, 33, 111)}));

        // As many columns as fit the window (two in the default dock); rows scroll when there are many apps.
        desktopApps = new DesktopApps(new LinuxEnv(this).rootfs);
        grid = new GridLayout(this);
        grid.setColumnCount(2);
        settings = new DockItem(this, settingsIcon(), "Settings", iconDp(), this::openSettings);
        grid.addView(settings, tile());
        FrameLayout centre = new FrameLayout(this);
        FrameLayout.LayoutParams gl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gl.gravity = Gravity.CENTER;
        centre.addView(grid, gl);
        scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);   // short lists stay vertically centred
        scroll.addView(centre, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams scl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        scl.bottomMargin = px(40);   // leave room for the status line
        root.addView(scroll, scl);
        scroll.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> { if (r - l != or - ol) fitColumns(); });

        loading = buildLoading();
        root.addView(loading, scl);

        status = new TextView(this);
        status.setTextColor(Color.rgb(230, 220, 230));
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(13));
        status.setGravity(Gravity.CENTER);
        status.setPadding(px(16), 0, px(16), px(16));
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.gravity = Gravity.BOTTOM;
        root.addView(status, sl);

        if (Settings.setupChoice(this) == null) {
            // First launch: choose what to install; Debian downloads meanwhile.
            LinuxService.startBuiltin(this, "install");
            chooser = buildChooser();
            root.addView(chooser, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            scroll.setVisibility(android.view.View.GONE);
            status.setVisibility(android.view.View.GONE);
        } else {
            LinuxService.startBuiltin(this, "setup");
        }

        setContentView(root);
        padForSystemBars(root);
        if (b == null) WindowResizer.resize(root, 800, 1200);   // compact portrait dock; app windows go landscape
        Settings.prefs(this).registerOnSharedPreferenceChangeListener(settingChanged);
        ui.post(refresh);
        launchFromIntent(getIntent());
    }

    private int px(float v) { return Math.round(v * dp); }

    // ---- first-launch setup screen ----

    private android.view.View chooser;

    /** "Set up SpatialLinux": the optional extras (all checked), Bare minimum on top, Install below. */
    private android.view.View buildChooser() {
        android.widget.LinearLayout list = new android.widget.LinearLayout(this);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        list.setPadding(px(28), px(24), px(28), px(24));

        TextView title = text("Set up SpatialLinux", 20, Color.WHITE);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        list.addView(title);
        TextView intro = text("Choose optional components to install.",
                13, Color.rgb(220, 205, 220));
        intro.setPadding(0, px(6), 0, px(14));
        list.addView(intro);

        java.util.List<android.widget.CheckBox> boxes = new java.util.ArrayList<>();
        TextView bare = pill("Bare minimum", false, v -> { for (android.widget.CheckBox c : boxes) c.setChecked(false); });
        android.widget.LinearLayout.LayoutParams bl = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.bottomMargin = px(10);
        list.addView(bare, bl);

        for (Extras.Extra e : Extras.ALL) {
            android.widget.CheckBox c = new android.widget.CheckBox(this);
            c.setText(e.label);
            c.setTag(e.id);
            c.setChecked(true);
            c.setTextColor(Color.WHITE);
            c.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(15));
            c.setButtonTintList(android.content.res.ColorStateList.valueOf(DockItem.UBUNTU_ORANGE));
            boxes.add(c);
            list.addView(c);
        }

        android.widget.LinearLayout.LayoutParams il = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        il.topMargin = px(20);
        list.addView(pill("Install", true, v -> {
            java.util.List<String> ids = new java.util.ArrayList<>();
            for (android.widget.CheckBox c : boxes) if (c.isChecked()) ids.add((String) c.getTag());
            Settings.setSetupChoice(this, ids);
            ((ViewGroup) chooser.getParent()).removeView(chooser);
            chooser = null;
            status.setVisibility(android.view.View.VISIBLE);
            refresh.run();
            LinuxService.startBuiltin(this, "setup");
        }), il);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(list);
        return sv;
    }

    // ---- install progress: shown instead of the tiles until setup is done ----

    private android.view.View loading;
    private android.widget.ProgressBar spinner;
    private TextView loadingTitle, console;
    private android.widget.ScrollView consoleScroll;
    private int consoleSeq = -1;
    private boolean followConsole = true;

    /** A spinner with the current step, and the setup's console output below it. */
    private android.view.View buildLoading() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(px(20), px(20), px(20), 0);

        android.widget.LinearLayout head = new android.widget.LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        spinner = new android.widget.ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(DockItem.UBUNTU_ORANGE));
        head.addView(spinner, new android.widget.LinearLayout.LayoutParams(px(26), px(26)));
        loadingTitle = text("", 15, Color.WHITE);
        loadingTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        loadingTitle.setPadding(px(10), 0, 0, 0);
        head.addView(loadingTitle, new android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(head);

        console = text("", 9, Color.rgb(225, 215, 225));
        console.setTypeface(android.graphics.Typeface.MONOSPACE);
        console.setPadding(px(10), px(8), px(10), px(8));
        consoleScroll = new android.widget.ScrollView(this);
        consoleScroll.setBackground(DockItem.rounded(0x66000000, px(10)));
        consoleScroll.addView(console);
        // Follow new output while scrolled to the end: scroll once the grown text has been laid out.
        // Scrolling back up stops following; scrolling to the end again resumes it.
        consoleScroll.setOnScrollChangeListener((v, x, y, ox, oy) ->
                followConsole = y + consoleScroll.getHeight() >= console.getHeight() - px(16));
        console.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (followConsole) consoleScroll.scrollTo(0, console.getHeight());
        });
        android.widget.LinearLayout.LayoutParams cl = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        cl.topMargin = px(14);
        box.addView(consoleScroll, cl);
        return box;
    }

    /** Tiles (and Settings) once Linux is set up; until then the install progress. */
    private void showSetupState() {
        boolean choosing = chooser != null, ready = LinuxService.isSetupDone();
        scroll.setVisibility(ready && !choosing ? android.view.View.VISIBLE : android.view.View.GONE);
        loading.setVisibility(!ready && !choosing ? android.view.View.VISIBLE : android.view.View.GONE);
        if (ready || choosing) return;
        String s = LinuxService.status();
        if (s.equals("stopped")) s = "starting";
        spinner.setVisibility(s.startsWith("error") ? android.view.View.GONE : android.view.View.VISIBLE);
        loadingTitle.setText(Character.toUpperCase(s.charAt(0)) + s.substring(1));
        int seq = LinuxService.logSeq();
        if (seq != consoleSeq) {
            consoleSeq = seq;
            console.setText(LinuxService.logTail(300));
        }
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        return t;
    }

    /** Rounded button: filled orange (primary) or a light outline, with hover / press highlight. */
    private TextView pill(String label, boolean primary, android.view.View.OnClickListener click) {
        TextView t = text(label, 15, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(18), px(10), px(18), px(10));
        GradientDrawable normal = DockItem.rounded(primary ? DockItem.UBUNTU_ORANGE : 0x1AFFFFFF, px(20));
        if (!primary) normal.setStroke(Math.max(1, px(1)), 0x80FFFFFF);
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, DockItem.rounded(primary ? 0xFFC2441A : 0x40FFFFFF, px(20)));
        bg.addState(new int[]{android.R.attr.state_hovered}, DockItem.rounded(primary ? 0xFFF0703F : 0x33FFFFFF, px(20)));
        bg.addState(new int[]{}, normal);
        t.setBackground(bg);
        t.setOnClickListener(click);
        return t;
    }

    /** Pixels per unit for app tiles: the dock unit times the icon-size setting. */
    private float iconDp() { return dp * Settings.percent(this, Settings.ICONS) / 100f; }

    private java.util.List<DockItem> tiles() {
        java.util.List<DockItem> all = new java.util.ArrayList<>();
        all.addAll(discovered.values());
        all.add(settings);
        return all;
    }

    /** Sets the column count to what fits the dock's width at the current icon size. */
    private void fitColumns() {
        int w = scroll.getWidth() - scroll.getPaddingLeft() - scroll.getPaddingRight();
        if (w <= 0) return;
        int cols = Math.max(1, w / Math.round(128 * iconDp()));   // tile 112 + margins 16
        if (cols == grid.getColumnCount()) return;
        // GridLayout rejects a column count below a child's column index, so re-add the children.
        java.util.List<android.view.View> kids = new java.util.ArrayList<>();
        for (int i = 0; i < grid.getChildCount(); i++) kids.add(grid.getChildAt(i));
        grid.removeAllViews();
        grid.setColumnCount(cols);
        for (android.view.View k : kids) grid.addView(k, tile());
    }

    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener settingChanged = (p, key) -> {
        if (Settings.ICONS.equals(key)) {
            for (DockItem d : tiles()) { d.setDp(iconDp()); d.setLayoutParams(tile()); }
            fitColumns();
        }
    };

    /**
     * Android 16 lays windows out edge-to-edge, so caption / status bars draw over
     * the content unless it is inset by them.
     */
    static void padForSystemBars(android.view.View root) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.captionBar());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            android.util.Log.i(LinuxEnv.TAG, "window insets " + i + " for " + v.getContext().getClass().getSimpleName());
            return android.view.WindowInsets.CONSUMED;
        });
    }

    private GridLayout.LayoutParams tile() {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        float u = iconDp();
        lp.width = Math.round(112 * u);
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        int m = Math.round(8 * u);
        lp.setMargins(m, m, m, m);
        return lp;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        launchFromIntent(intent);
    }

    /** Sent by LinuxService the first time a Linux app records without the mic permission granted. */
    static final String EXTRA_ASK_MIC = "askMic";

    /** adb shell am start -n <pkg>/com.vladimir.spatiallinux.DockActivity --es launch <desktop file id, e.g. debian-xterm> */
    private void launchFromIntent(Intent intent) {
        String id = intent.getStringExtra("launch");
        if (id != null) { pendingLaunch = id; nextScan = 0; }   // launched once the app list is (re)scanned
        if (intent.getBooleanExtra(EXTRA_ASK_MIC, false)) requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 1);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        // Start the mic right away if the app that asked is still recording.
        if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) LinuxService.startBuiltin(this, "mic");
    }

    /** Rescans .desktop entries off the UI thread and rebuilds the extra tiles when the set changed. */
    private void scanApps() {
        if (scanning || !LinuxService.isSetupDone()) return;
        scanning = true;
        new Thread(() -> {
            java.util.List<DesktopApps.Entry> apps = desktopApps.scan();
            StringBuilder sig = new StringBuilder();
            for (DesktopApps.Entry e : apps) sig.append(e.id).append('|').append(e.name).append('|').append(e.exec).append('\n');
            String signature = sig.toString();
            if (signature.equals(shownSignature)) { ui.post(() -> launchPending(apps)); scanning = false; return; }
            java.util.List<Bitmap> icons = new java.util.ArrayList<>();
            for (DesktopApps.Entry e : apps) {
                Bitmap b = desktopApps.icon(e);
                icons.add(b != null ? b : letterIcon(e.name));
            }
            ui.post(() -> {
                for (DockItem d : discovered.values()) grid.removeView(d);
                discovered.clear();
                for (int k = 0; k < apps.size(); k++) {
                    DesktopApps.Entry e = apps.get(k);
                    DockItem d = new DockItem(this, icons.get(k), e.name, iconDp(), () -> launchDesktop(e));
                    discovered.put(e.key(), d);
                    grid.addView(d, tile());
                }
                grid.removeView(settings);   // Settings stays the last tile
                grid.addView(settings, tile());
                shownSignature = signature;
                scanning = false;
                launchPending(apps);
            });
        }, "app-scan").start();
    }

    private void launchPending(java.util.List<DesktopApps.Entry> apps) {
        if (pendingLaunch == null) return;
        for (DesktopApps.Entry e : apps) if (e.id.equals(pendingLaunch)) { pendingLaunch = null; launchDesktop(e); return; }
    }

    /** Settings tile: dark rounded tile with a white gear. */
    private Bitmap settingsIcon() {
        int s = 256;
        float c = s / 2f;
        Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.RectF tile = new android.graphics.RectF(s * 0.06f, s * 0.06f, s * 0.94f, s * 0.94f);
        p.setShader(new android.graphics.LinearGradient(0, tile.top, 0, tile.bottom,
                Color.rgb(72, 72, 72), Color.rgb(40, 40, 40), android.graphics.Shader.TileMode.CLAMP));
        cv.drawRoundRect(tile, s * 0.16f, s * 0.16f, p);
        p.setShader(null);
        p.setStyle(android.graphics.Paint.Style.STROKE);
        p.setStrokeWidth(s * 0.012f);
        p.setColor(Color.rgb(110, 110, 110));
        cv.drawRoundRect(tile, s * 0.16f, s * 0.16f, p);
        // Gear: 8 teeth around a ring, with a hole in the middle.
        p.setStyle(android.graphics.Paint.Style.FILL);
        p.setColor(Color.WHITE);
        android.graphics.Path gear = new android.graphics.Path();
        float outer = s * 0.30f, inner = s * 0.23f;
        int teeth = 8;
        for (int i = 0; i < teeth * 4; i++) {
            double a = Math.PI * 2 * i / (teeth * 4);
            float r = (i % 4 == 1 || i % 4 == 2) ? outer : inner;
            float x = c + (float) Math.cos(a) * r, y = c + (float) Math.sin(a) * r;
            if (i == 0) gear.moveTo(x, y); else gear.lineTo(x, y);
        }
        gear.close();
        gear.addCircle(c, c, s * 0.10f, android.graphics.Path.Direction.CCW);
        gear.setFillType(android.graphics.Path.FillType.EVEN_ODD);
        cv.drawPath(gear, p);
        return bmp;
    }

    private void openSettings() {
        if (bringToFront(SettingsActivity.openTask())) return;
        startActivity(new Intent(this, SettingsActivity.class)
                .setData(Uri.parse("spatiallinux://settings/" + System.nanoTime()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }

    /** Fallback tile for apps whose icon is SVG-only: a rounded square with the first letter. */
    private Bitmap letterIcon(String name) {
        int s = 256;
        Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        float[] hsv = {Math.abs(name.hashCode()) % 360, 0.55f, 0.75f};
        p.setColor(Color.HSVToColor(hsv));
        c.drawRoundRect(new android.graphics.RectF(s * 0.06f, s * 0.06f, s * 0.94f, s * 0.94f), s * 0.18f, s * 0.18f, p);
        p.setColor(Color.WHITE);
        p.setTextSize(s * 0.5f);
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        c.drawText(name.substring(0, 1).toUpperCase(), s / 2f, s * 0.67f, p);
        return bmp;
    }

    /**
     * Opens the app in a new window, or brings back its open window: Linux GUI apps are usually
     * single-instance, and a second copy in another window (its own proot session) can't find the
     * first one and would run against the same profile. Terminals always get a new window.
     */
    private void launchDesktop(DesktopApps.Entry e) {
        if (!e.terminalEmulator && bringToFront(X11WindowActivity.openTask(e.key()))) return;
        // Always a new task: on some headsets a task launched without MULTIPLE_TASK is
        // nested into the dock's own window and hides the dock.
        Intent i = new Intent(this, X11WindowActivity.class)
                .putExtra(X11WindowActivity.EXTRA_APP, e.key())
                .putExtra(X11WindowActivity.EXTRA_EXEC, e.command())
                .putExtra(X11WindowActivity.EXTRA_TITLE, e.name)
                .putExtra(X11WindowActivity.EXTRA_TERMINAL, e.terminal)
                .setData(Uri.parse("spatiallinux://app/" + e.id + "/" + System.nanoTime()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        startActivity(i);
    }

    private boolean bringToFront(Integer taskId) {
        if (taskId == null) return false;
        for (android.app.ActivityManager.AppTask t : getSystemService(android.app.ActivityManager.class).getAppTasks()) {
            if (t.getTaskInfo().taskId == taskId) { t.moveToFront(); return true; }
        }
        return false;
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            String warn = LinuxService.warning();
            status.setText(warn.isEmpty() ? "" : "⚠ " + warn);   // progress itself shows on the install screen
            showSetupState();
            for (java.util.Map.Entry<String, DockItem> d : discovered.entrySet())
                d.getValue().setRunning(LinuxService.sessionCount(d.getKey()));
            if (System.currentTimeMillis() >= nextScan) {
                nextScan = System.currentTimeMillis() + 3000;
                scanApps();
            }
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onDestroy() {
        Settings.prefs(this).unregisterOnSharedPreferenceChangeListener(settingChanged);
        ui.removeCallbacks(refresh);
        super.onDestroy();
    }
}
