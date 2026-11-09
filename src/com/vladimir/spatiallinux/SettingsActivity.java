package com.vladimir.spatiallinux;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The dock's Settings app, in its own window: dock icon size and each Linux app's
 * zoom. Changes apply at once to the dock and to open app windows (they listen to
 * the same preferences).
 */
public class SettingsActivity extends Activity {
    // The open Settings window's task, so the dock brings it back instead of opening another.
    private static Integer openTask;

    static synchronized Integer openTask() { return openTask; }

    private final float dp = DockActivity.UNIT;
    private final Map<String, TextView> values = new HashMap<>();
    private LinearLayout apps;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("Settings");
        synchronized (SettingsActivity.class) { openTask = getTaskId(); }

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(24), px(12), px(24), px(24));
        list.addView(heading("Dock"));
        list.addView(row("Icon size", Settings.ICONS, Settings.ICON_STEPS));
        list.addView(heading("Links"));
        list.addView(linuxBrowserRow());
        list.addView(heading("App zoom"));
        apps = new LinearLayout(this);
        apps.setOrientation(LinearLayout.VERTICAL);
        list.addView(apps);
        TextView tip = label("In an app window: Ctrl+Alt+Shift + = / − / 0", 12, Color.rgb(200, 185, 200));
        tip.setPadding(0, px(16), 0, 0);
        list.addView(tip);

        ScrollView root = new ScrollView(this);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.rgb(44, 0, 30), Color.rgb(94, 39, 80), Color.rgb(119, 33, 111)}));
        root.addView(list);
        setContentView(root);
        DockActivity.padForSystemBars(root);
        if (b == null) WindowResizer.resize(root, 800, 1000);

        Settings.prefs(this).registerOnSharedPreferenceChangeListener(changed);
        refresh();
        addDesktopApps();
    }

    /** Lists the installed desktop apps (found off the UI thread). */
    private void addDesktopApps() {
        new Thread(() -> {
            List<DesktopApps.Entry> found = new DesktopApps(new LinuxEnv(this).rootfs).scan();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                for (DesktopApps.Entry e : found) apps.addView(row(e.name, Settings.zoomKey(e.key()), Settings.ZOOM_STEPS));
                refresh();
            });
        }, "settings-scan").start();
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> refresh();

    private void refresh() {
        for (Map.Entry<String, TextView> e : values.entrySet())
            e.getValue().setText(Settings.percent(this, e.getKey()) + "%");
    }

    @Override protected void onDestroy() {
        Settings.prefs(this).unregisterOnSharedPreferenceChangeListener(changed);
        synchronized (SettingsActivity.class) { if (openTask != null && openTask == getTaskId()) openTask = null; }
        super.onDestroy();
    }

    private int px(float v) { return Math.round(v * dp); }

    private TextView label(String text, float size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        return t;
    }

    private TextView heading(String text) {
        TextView t = label(text, 15, Color.WHITE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, px(16), 0, px(4));
        return t;
    }

    /** On/off switch for opening web links in Linux's Chromium instead of the Android browser. */
    private LinearLayout linuxBrowserRow() {
        LinuxEnv env = new LinuxEnv(this);
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.addView(label("Use Linux browser for links (use for logging in)", 14, Color.rgb(240, 230, 240)));
        TextView state = label("", 12, Color.rgb(200, 185, 200));
        text.addView(state);
        r.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        android.widget.Switch s = new android.widget.Switch(this);
        s.setChecked(env.linuxBrowser());
        s.setOnCheckedChangeListener((v, on) -> {
            env.setLinuxBrowser(on);
            // Chromium isn't part of the base install: fetch it the first time this is switched on.
            if (on && !env.hasChromium()) LinuxService.startBuiltin(this, "chromium");
            showChromiumState(state, env, s);
        });
        showChromiumState(state, env, s);
        s.setScaleX(dp / getResources().getDisplayMetrics().density);   // match the dock's sizing
        s.setScaleY(dp / getResources().getDisplayMetrics().density);
        r.addView(s);
        return r;
    }

    /** "Installing Chromium..." under the switch while it's on and Chromium isn't there yet. */
    private void showChromiumState(TextView state, LinuxEnv env, android.widget.Switch s) {
        if (isDestroyed()) return;
        String c = LinuxService.chromiumState();
        boolean waiting = s.isChecked() && !env.hasChromium();
        state.setText(!waiting ? "" : c.equals("failed") ? "Installing Chromium failed: links open in the Android browser (see the log)"
                : "Installing Chromium… until then links open in the Android browser");
        state.setVisibility(waiting ? View.VISIBLE : View.GONE);
        if (waiting && !c.equals("failed")) state.postDelayed(() -> showChromiumState(state, env, s), 1000);
    }

    /** "Name        −  100%  +"; tapping the percentage resets it. */
    private LinearLayout row(String name, String key, int[] steps) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = label(name, 14, Color.rgb(240, 230, 240));
        n.setMaxLines(1);
        n.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(stepper("−", 20, v -> Settings.step(this, key, steps, -1)));
        TextView value = stepper("100%", 13, v -> Settings.step(this, key, steps, 0));
        value.setMinWidth(px(52));
        values.put(key, value);
        r.addView(value);
        r.addView(stepper("+", 20, v -> Settings.step(this, key, steps, 1)));
        return r;
    }

    private TextView stepper(String text, float size, View.OnClickListener click) {
        TextView t = label(text, size, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(px(36));
        t.setPadding(px(6), px(4), px(6), px(4));
        StateListDrawable bg = new StateListDrawable();   // hover / press highlight, like the dock tiles
        bg.addState(new int[]{android.R.attr.state_pressed}, DockItem.rounded(0x40FFFFFF, px(8)));
        bg.addState(new int[]{android.R.attr.state_hovered}, DockItem.rounded(0x26FFFFFF, px(8)));
        bg.addState(new int[]{}, DockItem.rounded(0x00000000, px(8)));
        t.setBackground(bg);
        t.setOnClickListener(click);
        return t;
    }
}
