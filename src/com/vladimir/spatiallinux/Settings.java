package com.vladimir.spatiallinux;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * User settings, as percentages: zoom per Linux app (keyed like sessions:
 * "desktop:<desktop file id>") and the dock's icon size. Changed from the dock's settings
 * panel or Ctrl+Alt+Shift+=/-/0 in a window; open windows follow through a listener.
 */
final class Settings {
    private Settings() { }

    static final int[] ZOOM_STEPS = {50, 67, 75, 80, 90, 100, 110, 125, 150, 175, 200, 250, 300};
    static final int[] ICON_STEPS = {50, 67, 75, 90, 100, 125, 150, 200};
    static final String ICONS = "icons";

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    static String zoomKey(String app) { return "zoom:" + app; }

    private static final String SETUP_CHOICE = "setup:extras";

    /** Extras chosen on the first-launch setup screen (Extras ids), or null before the choice is made. */
    static java.util.List<String> setupChoice(Context c) {
        String v = prefs(c).getString(SETUP_CHOICE, null);
        if (v == null) return null;
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (String id : v.split(",")) if (!id.isEmpty()) ids.add(id);
        return ids;
    }

    static void setSetupChoice(Context c, java.util.List<String> ids) {
        prefs(c).edit().putString(SETUP_CHOICE, String.join(",", ids)).commit();
    }

    static int percent(Context c, String key) { return prefs(c).getInt(key, 100); }

    /** Moves a setting one step up (+1) or down (-1); 0 resets it to 100%. */
    static void step(Context c, String key, int[] steps, int dir) {
        int cur = percent(c, key), next = 100;
        if (dir > 0) { next = steps[steps.length - 1]; for (int z : steps) if (z > cur) { next = z; break; } }
        if (dir < 0) { next = steps[0]; for (int z : steps) if (z < cur) next = z; }
        prefs(c).edit().putInt(key, next).apply();
    }
}
