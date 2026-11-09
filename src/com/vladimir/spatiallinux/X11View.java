package com.vladimir.spatiallinux;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.SparseIntArray;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.nio.ByteBuffer;

/**
 * Shows one Xvnc display (frames from RfbClient drawn as a bitmap) and turns
 * Android input into X input: touch/controller ray = mouse, hover = pointer
 * motion, wheel = buttons 4/5, hardware keys = X keysyms (modifiers as real
 * key presses). No input method / on-screen keyboard (see the end of the class).
 */
public class X11View extends View {
    private static final SparseIntArray KEYSYMS = new SparseIntArray();
    static {
        int[][] m = {
                {KeyEvent.KEYCODE_ENTER, 0xff0d}, {KeyEvent.KEYCODE_NUMPAD_ENTER, 0xff8d}, {KeyEvent.KEYCODE_DEL, 0xff08},
                {KeyEvent.KEYCODE_FORWARD_DEL, 0xffff}, {KeyEvent.KEYCODE_TAB, 0xff09}, {KeyEvent.KEYCODE_ESCAPE, 0xff1b},
                {KeyEvent.KEYCODE_DPAD_LEFT, 0xff51}, {KeyEvent.KEYCODE_DPAD_UP, 0xff52}, {KeyEvent.KEYCODE_DPAD_RIGHT, 0xff53},
                {KeyEvent.KEYCODE_DPAD_DOWN, 0xff54}, {KeyEvent.KEYCODE_MOVE_HOME, 0xff50}, {KeyEvent.KEYCODE_MOVE_END, 0xff57},
                {KeyEvent.KEYCODE_PAGE_UP, 0xff55}, {KeyEvent.KEYCODE_PAGE_DOWN, 0xff56}, {KeyEvent.KEYCODE_INSERT, 0xff63},
                {KeyEvent.KEYCODE_SHIFT_LEFT, 0xffe1}, {KeyEvent.KEYCODE_SHIFT_RIGHT, 0xffe2},
                {KeyEvent.KEYCODE_CTRL_LEFT, 0xffe3}, {KeyEvent.KEYCODE_CTRL_RIGHT, 0xffe4},
                {KeyEvent.KEYCODE_ALT_LEFT, 0xffe9}, {KeyEvent.KEYCODE_ALT_RIGHT, 0xffea},
                {KeyEvent.KEYCODE_META_LEFT, 0xffeb}, {KeyEvent.KEYCODE_META_RIGHT, 0xffec},
                {KeyEvent.KEYCODE_CAPS_LOCK, 0xffe5}, {KeyEvent.KEYCODE_MENU, 0xff67}, {KeyEvent.KEYCODE_SPACE, ' '},
                {KeyEvent.KEYCODE_MINUS, '-'}, {KeyEvent.KEYCODE_EQUALS, '='}, {KeyEvent.KEYCODE_LEFT_BRACKET, '['},
                {KeyEvent.KEYCODE_RIGHT_BRACKET, ']'}, {KeyEvent.KEYCODE_BACKSLASH, '\\'}, {KeyEvent.KEYCODE_SEMICOLON, ';'},
                {KeyEvent.KEYCODE_APOSTROPHE, '\''}, {KeyEvent.KEYCODE_GRAVE, '`'}, {KeyEvent.KEYCODE_COMMA, ','},
                {KeyEvent.KEYCODE_PERIOD, '.'}, {KeyEvent.KEYCODE_SLASH, '/'},
        };
        for (int[] e : m) KEYSYMS.put(e[0], e[1]);
        for (int i = 0; i < 26; i++) KEYSYMS.put(KeyEvent.KEYCODE_A + i, 'a' + i);
        for (int i = 0; i < 10; i++) KEYSYMS.put(KeyEvent.KEYCODE_0 + i, '0' + i);
        for (int i = 0; i < 12; i++) KEYSYMS.put(KeyEvent.KEYCODE_F1 + i, 0xffbe + i);
    }

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect dst = new Rect();
    private RfbClient rfb;
    private Bitmap bmp;
    private int lastVersion = -1, mask;
    private float wheel;
    /** Sticky Ctrl from the toolbar: applies to the next key or typed character. */
    public boolean ctrlLatched;

    public X11View(Context c) {
        super(c);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.rgb(30, 30, 30));
    }

    public void attach(RfbClient client) {
        rfb = client;
        postOnAnimation(frameTick);
    }

    private final Runnable frameTick = new Runnable() {
        @Override public void run() {
            RfbClient c = rfb;
            if (c == null) return;
            if (c.isConnected() && c.frameVersion() != lastVersion && c.width() > 0) {
                lastVersion = c.frameVersion();
                if (bmp == null || bmp.getWidth() != c.width() || bmp.getHeight() != c.height())
                    bmp = Bitmap.createBitmap(c.width(), c.height(), Bitmap.Config.ARGB_8888);
                ByteBuffer f = c.frameBuffer();
                synchronized (f) {
                    f.rewind();
                    if (f.remaining() >= bmp.getByteCount()) bmp.copyPixelsFromBuffer(f);
                    f.rewind();
                }
                invalidate();
            }
            postOnAnimation(this);
        }
    };

    @Override protected void onDraw(Canvas canvas) {
        if (bmp == null) return;
        float s = Math.min((float) getWidth() / bmp.getWidth(), (float) getHeight() / bmp.getHeight());
        int w = Math.round(bmp.getWidth() * s), h = Math.round(bmp.getHeight() * s);
        dst.set((getWidth() - w) / 2, (getHeight() - h) / 2, (getWidth() + w) / 2, (getHeight() + h) / 2);
        canvas.drawBitmap(bmp, null, dst, paint);
    }

    private int fx(float x) { return bmp == null || dst.width() == 0 ? 0 : Math.round((x - dst.left) * bmp.getWidth() / dst.width()); }
    private int fy(float y) { return bmp == null || dst.height() == 0 ? 0 : Math.round((y - dst.top) * bmp.getHeight() / dst.height()); }

    // ---- pointer ----

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (rfb == null) return false;
        requestFocus();
        int x = fx(e.getX()), y = fy(e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mask = (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0 ? 4
                        : (e.getButtonState() & MotionEvent.BUTTON_TERTIARY) != 0 ? 2 : 1;
                rfb.pointer(x, y, 0);
                rfb.pointer(x, y, mask);
                break;
            case MotionEvent.ACTION_MOVE:
                rfb.pointer(x, y, mask);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                rfb.pointer(x, y, 0);
                mask = 0;
                break;
        }
        return true;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if (rfb == null) return false;
        int x = fx(e.getX()), y = fy(e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                rfb.pointer(x, y, mask);
                return true;
            case MotionEvent.ACTION_SCROLL:
                wheel += e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                while (wheel >= 1f) { rfb.wheel(x, y, 1, mask); wheel -= 1f; }
                while (wheel <= -1f) { rfb.wheel(x, y, -1, mask); wheel += 1f; }
                return true;
        }
        return super.onGenericMotionEvent(e);
    }

    // ---- keyboard ----

    @Override public boolean onKeyDown(int keyCode, KeyEvent e) { return key(keyCode, e, true) || super.onKeyDown(keyCode, e); }
    @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return key(keyCode, e, false) || super.onKeyUp(keyCode, e); }

    private boolean key(int keyCode, KeyEvent e, boolean down) {
        String sent = keyToX(keyCode, e, down);
        android.util.Log.i(KEY_TAG, describe(e) + " -> " + (sent == null ? "not handled" : sent) + " | X held: " + held);
        return sent != null;
    }

    /** Sends the key to X. Returns what was sent (for the key log), or null when not handled. */
    private String keyToX(int keyCode, KeyEvent e, boolean down) {
        if (rfb == null || keyCode == KeyEvent.KEYCODE_BACK) return null;
        boolean virtual = e.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD || e.getDeviceId() < 0;
        // Soft keyboards send printable keys with meta state but no modifier presses: type the character.
        if (virtual) {
            int uc = e.getUnicodeChar(e.getMetaState());
            if (uc > 0 && uc != '\n' && uc != '\t') {
                if (down) typeText(String.valueOf((char) uc));
                return down ? "typed as text" : "ignored (typed on down)";
            }
        }
        int sym;
        if (down) {
            sym = keysymFor(keyCode, e);
            if (sym == 0) return null;
            pressed.put(keyCode, sym);
        } else {
            // Release the keysym that was pressed, even if Shift changed in between
            // (Shift let go before the letter: the release must still be 'A', not 'a').
            sym = pressed.get(keyCode, 0);
            pressed.delete(keyCode);
            if (sym == 0) sym = keysymFor(keyCode, e);
            if (sym == 0) return null;
        }
        if (ctrlLatched && down && !isModifier(keyCode)) {
            pressed.delete(keyCode);
            ctrlLatched = false;
            sendKey(0xffe3, true);
            sendKey(sym, true);
            sendKey(sym, false);
            sendKey(0xffe3, false);
            return "latched Ctrl + " + symName(sym);
        }
        sendKey(sym, down);
        return symName(sym) + (down ? " down" : " up");
    }

    // ---- key diagnostics (adb logcat -s SpatialLinuxKeys): finding stuck modifiers ----

    private static final String KEY_TAG = "SpatialLinuxKeys";
    /** Keysyms pressed in X and not yet released, as X sees them. */
    private final java.util.Set<String> held = new java.util.LinkedHashSet<>();

    private void sendKey(int sym, boolean down) {
        if (down) held.add(symName(sym)); else held.remove(symName(sym));
        rfb.key(sym, down);
    }

    /** Modifier and special keys by name; printable keys stay anonymous so typed text never reaches the log. */
    private static String symName(int sym) {
        switch (sym) {
            case 0xffe1: return "Shift_L";
            case 0xffe2: return "Shift_R";
            case 0xffe3: return "Control_L";
            case 0xffe4: return "Control_R";
            case 0xffe9: return "Alt_L";
            case 0xffea: return "Alt_R";
            case 0xffeb: return "Super_L";
            case 0xffec: return "Super_R";
            case 0xffe5: return "Caps_Lock";
        }
        boolean special = sym >= 0xff00 && sym <= 0xffff && !(sym >= 0xffaa && sym <= 0xffb9);   // keypad digits/operators are text
        return special ? String.format("0x%04x", sym) : "printable";
    }

    private static String describe(KeyEvent e) {
        int k = e.getKeyCode();
        boolean printable = k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9 || k >= KeyEvent.KEYCODE_A && k <= KeyEvent.KEYCODE_Z
                || k == KeyEvent.KEYCODE_SPACE || k >= KeyEvent.KEYCODE_COMMA && k <= KeyEvent.KEYCODE_PERIOD
                || k >= KeyEvent.KEYCODE_GRAVE && k <= KeyEvent.KEYCODE_AT || k == KeyEvent.KEYCODE_UNKNOWN
                || k == KeyEvent.KEYCODE_STAR || k == KeyEvent.KEYCODE_POUND || k == KeyEvent.KEYCODE_PLUS
                || k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN;
        android.view.InputDevice d = android.view.InputDevice.getDevice(e.getDeviceId());
        return String.format(java.util.Locale.ROOT, "%s %s rep=%d dev=%d(%s) src=0x%x androidMeta=[%s] flags=0x%x",
                e.getAction() == KeyEvent.ACTION_DOWN ? "DOWN" : e.getAction() == KeyEvent.ACTION_UP ? "UP" : "MULTI",
                printable ? "printable" : KeyEvent.keyCodeToString(k), e.getRepeatCount(), e.getDeviceId(),
                d == null ? "?" : d.getName(), e.getSource(), metaNames(e.getMetaState()), e.getFlags());
    }

    private static String metaNames(int m) {
        StringBuilder sb = new StringBuilder();
        if ((m & KeyEvent.META_SHIFT_ON) != 0) sb.append("shift ");
        if ((m & KeyEvent.META_CTRL_ON) != 0) sb.append("ctrl ");
        if ((m & KeyEvent.META_ALT_ON) != 0) sb.append("alt ");
        if ((m & KeyEvent.META_META_ON) != 0) sb.append("meta ");
        if ((m & KeyEvent.META_CAPS_LOCK_ON) != 0) sb.append("capslock ");
        return sb.toString().trim();
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        android.util.Log.i(KEY_TAG, "window focus " + (hasWindowFocus ? "gained" : "lost") + " | X held: " + held);
    }

    @Override protected void onFocusChanged(boolean gained, int direction, Rect previous) {
        super.onFocusChanged(gained, direction, previous);
        android.util.Log.i(KEY_TAG, "view focus " + (gained ? "gained" : "lost") + " | X held: " + held);
    }

    /** For key events the activity saw that never reached this view (it wasn't focused). */
    void logUnroutedKey(KeyEvent e) {
        android.util.Log.i(KEY_TAG, "NOT AT X VIEW (unfocused): " + describe(e) + " | X held: " + held);
    }

    /** Keysym sent for each key currently down, by Android keycode. */
    private final SparseIntArray pressed = new SparseIntArray();

    /**
     * Special keys map to fixed keysyms. Printable keys send the character they type with
     * the current Shift / Caps Lock state ('A', '!'): Xvnc types exactly the keysym it gets,
     * and un-shifts a lowercase 'a' even while Shift is held.
     */
    private static int keysymFor(int keyCode, KeyEvent e) {
        int sym = KEYSYMS.get(keyCode, 0);
        if (sym >= 0x100) return sym;
        int uc = e.getUnicodeChar(e.getMetaState() & (KeyEvent.META_SHIFT_MASK | KeyEvent.META_CAPS_LOCK_ON));
        if (uc > 0) return uc < 0x100 ? uc : 0x01000000 | uc;
        return sym;   // 0 = not a key X knows
    }

    private static boolean isModifier(int k) {
        return k == KeyEvent.KEYCODE_SHIFT_LEFT || k == KeyEvent.KEYCODE_SHIFT_RIGHT || k == KeyEvent.KEYCODE_CTRL_LEFT
                || k == KeyEvent.KEYCODE_CTRL_RIGHT || k == KeyEvent.KEYCODE_ALT_LEFT || k == KeyEvent.KEYCODE_ALT_RIGHT
                || k == KeyEvent.KEYCODE_META_LEFT || k == KeyEvent.KEYCODE_META_RIGHT;
    }

    /** Presses one keysym (with the sticky Ctrl if latched). */
    public void tap(int sym) {
        if (rfb == null) return;
        boolean ctrl = ctrlLatched;
        ctrlLatched = false;
        if (ctrl) sendKey(0xffe3, true);
        sendKey(sym, true);
        sendKey(sym, false);
        if (ctrl) sendKey(0xffe3, false);
    }

    public void typeText(CharSequence text) {
        if (rfb == null || text.length() == 0) return;
        String s = text.toString();
        if (ctrlLatched) {
            tap(Character.toLowerCase(s.charAt(0)));
            s = s.substring(1);
        }
        if (!s.isEmpty()) rfb.text(s);
    }

    // Deliberately not a text editor (no onCheckIsTextEditor / InputConnection), and the
    // window opts out of the input method: an input method sits in front of hardware keys,
    // and some headsets' input methods turn letter presses into committed text and swallows
    // Shift's key-up when Shift is released before the letter, leaving Shift stuck in X.
    // Without it every press and release reaches onKeyDown/onKeyUp as typed.
}
