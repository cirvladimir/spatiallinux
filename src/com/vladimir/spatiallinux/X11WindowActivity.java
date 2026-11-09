package com.vladimir.spatiallinux;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;

/**
 * One Android window = one Linux app on its own X display. The X screen keeps a
 * constant area (AREA pixels, divided by the app's zoom squared) in the window's
 * aspect ratio, and X11View scales it to fill the window: dragging the window
 * bigger or smaller scales the app, reshaping it reflows the app. Closing the
 * window ends the app; the app exiting closes the window. Input comes from the
 * controller ray and the attached keyboard.
 */
public class X11WindowActivity extends Activity {
    public static final String EXTRA_APP = "app", EXTRA_EXEC = "exec", EXTRA_TITLE = "title", EXTRA_TERMINAL = "terminal";
    /**
     * X screen area at 100% zoom: 2400x1350, the text size of the earlier fixed
     * 2560x1440 windows. Windows still open at 2560x1440 (big, so the system's rounded
     * window corners look proportionate).
     */
    private static final float AREA = 2400f * 1350f;

    // Latest open window (task) of each app, so the dock can bring it back instead of opening another.
    private static final Map<String, Integer> openTasks = new HashMap<>();

    public static synchronized Integer openTask(String app) { return openTasks.get(app); }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private String app, exec;
    private int display = -1;
    private RfbClient rfb;
    private X11View view;
    private TextView overlay;
    private boolean everConnected;
    private int lastW, lastH, viewW, viewH;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        app = getIntent().getStringExtra(EXTRA_APP);
        exec = getIntent().getStringExtra(EXTRA_EXEC);
        if (app == null || exec == null) { finishAndRemoveTask(); return; }   // launched without an app
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        setTitle(title != null ? title : app);
        synchronized (X11WindowActivity.class) { openTasks.put(app, getTaskId()); }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(24, 24, 27));
        view = new X11View(this);
        root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay = new TextView(this);
        overlay.setTextColor(Color.rgb(200, 200, 200));
        overlay.setTextSize(18);
        overlay.setGravity(Gravity.CENTER);
        overlay.setText("Starting " + getTitle() + "…");
        root.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // Never an input-method target, so hardware keys skip the IME (see the end of X11View).
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        DockActivity.padForSystemBars(root);
        // Some headsets open 2D windows small and portrait; open 16:9 instead (first creation only).
        if (b == null) WindowResizer.resize(root, 2560, 1440);

        view.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> onViewSized(r - l, btm - t));
        Settings.prefs(this).registerOnSharedPreferenceChangeListener(zoomChanged);
        ui.postDelayed(poll, 500);
    }

    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener zoomChanged = (p, key) -> {
        if (Settings.zoomKey(app).equals(key)) { lastW = lastH = 0; onViewSized(viewW, viewH); }
    };

    private void onViewSized(int w, int h) {
        if (w <= 0 || h <= 0) return;
        viewW = w;
        viewH = h;
        float zoom = Settings.percent(this, Settings.zoomKey(app)) / 100f;
        float s = (float) Math.sqrt(AREA / ((double) w * h)) / zoom;
        int xw = Math.round(w * s) & ~1, xh = Math.round(h * s) & ~1;
        // Scaling the window without reshaping it shifts the rounding by a pixel or two: not worth an X resize.
        if (Math.abs(xw - lastW) <= 4 && Math.abs(xh - lastH) <= 4) return;
        lastW = xw;
        lastH = xh;
        if (display < 0) {
            // Wait for the size to settle (the window is resized to landscape right after opening).
            ui.removeCallbacks(start);
            ui.postDelayed(start, 600);
        } else {
            ui.removeCallbacks(resize);
            ui.postDelayed(resize, 300);
        }
    }

    private final Runnable resize = () -> { if (rfb != null) rfb.setSize(lastW, lastH); };

    private final Runnable start = () -> {
        if (display >= 0 || isFinishing()) return;
        display = LinuxService.launchApp(this, app, exec, lastW, lastH);
        rfb = new RfbClient(new java.io.File(new LinuxEnv(this).rootfs, LinuxService.vncSocket(display)).getPath());
        rfb.setClipboardListener(text -> ui.post(() -> copyToAndroid(text)));
        if (hasWindowFocus()) pushAndroidClipboard();
        view.attach(rfb);
        LinuxService.log("window " + app + " -> display :" + display + " " + lastW + "x" + lastH);
    };

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            boolean connected = rfb != null && rfb.isConnected() && rfb.frameVersion() > 1;
            if (connected) {
                if (!everConnected) { everConnected = true; overlay.setVisibility(View.GONE); view.requestFocus(); }
            } else if (!everConnected) {
                if (display >= 0 && !LinuxService.isSessionAlive(display) && !LinuxService.warning().isEmpty())
                    overlay.setText(LinuxService.warning());   // the session failed to start (e.g. display in use)
                else overlay.setText("Starting " + getTitle() + "…\n\n" + LinuxService.status());
            }
            if (everConnected && display >= 0 && !LinuxService.isSessionAlive(display)) {
                finishAndRemoveTask();   // the Linux app exited
                return;
            }
            ui.postDelayed(this, 500);
        }
    };

    // ---- clipboard: Android's clipboard is the hub (PC streaming apps sync the PC into it) ----

    private ClipboardManager clipboard() { return getSystemService(ClipboardManager.class); }

    /** Linux copied something: make it the Android clipboard. */
    private void copyToAndroid(String text) {
        ClipData cur = clipboard().getPrimaryClip();
        if (cur != null && cur.getItemCount() > 0 && text.equals(String.valueOf(cur.getItemAt(0).coerceToText(this)))) return;
        clipboard().setPrimaryClip(ClipData.newPlainText("Linux", text));
    }

    /** Android apps may read the clipboard only while focused, so sync on focus and on change. */
    private void pushAndroidClipboard() {
        if (rfb == null) return;
        ClipData c = clipboard().getPrimaryClip();
        if (c == null || c.getItemCount() == 0) return;
        CharSequence t = c.getItemAt(0).coerceToText(this);
        if (t != null && t.length() > 0) rfb.setClipboard(t.toString());
    }

    private final ClipboardManager.OnPrimaryClipChangedListener clipChanged = () -> {
        if (hasWindowFocus()) pushAndroidClipboard();
    };

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        if (view != null && !view.hasFocus()) view.logUnroutedKey(e);
        if (zoomKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    /** Ctrl+Alt+Shift + = / - / 0 zooms this app (all its windows); the key itself never reaches Linux. */
    private boolean zoomKey(android.view.KeyEvent e) {
        if (!(e.isCtrlPressed() && e.isAltPressed() && e.isShiftPressed())) return false;
        int dir;
        switch (e.getKeyCode()) {
            case android.view.KeyEvent.KEYCODE_EQUALS: case android.view.KeyEvent.KEYCODE_PLUS:
            case android.view.KeyEvent.KEYCODE_NUMPAD_ADD: dir = 1; break;
            case android.view.KeyEvent.KEYCODE_MINUS: case android.view.KeyEvent.KEYCODE_NUMPAD_SUBTRACT: dir = -1; break;
            case android.view.KeyEvent.KEYCODE_0: case android.view.KeyEvent.KEYCODE_NUMPAD_0: dir = 0; break;
            default: return false;
        }
        if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0)
            Settings.step(this, Settings.zoomKey(app), Settings.ZOOM_STEPS, dir);
        return true;
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) pushAndroidClipboard();
    }

    @Override protected void onResume() {
        super.onResume();
        clipboard().addPrimaryClipChangedListener(clipChanged);
    }

    @Override protected void onPause() {
        clipboard().removePrimaryClipChangedListener(clipChanged);
        super.onPause();
    }

    @Override protected void onDestroy() {
        Settings.prefs(this).unregisterOnSharedPreferenceChangeListener(zoomChanged);
        ui.removeCallbacksAndMessages(null);
        synchronized (X11WindowActivity.class) {
            Integer t = openTasks.get(app);
            if (t != null && t == getTaskId()) openTasks.remove(app);
        }
        if (rfb != null) rfb.close();
        if (display >= 0 && LinuxService.isSessionAlive(display)) LinuxService.closeApp(this, display);
        super.onDestroy();
    }
}
