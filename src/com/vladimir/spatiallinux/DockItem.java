package com.vladimir.spatiallinux;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * One app tile in the launcher grid, styled after Ubuntu's app grid: icon with
 * its name underneath, rounded hover / press highlight, and orange dots under
 * the name, one per running window.
 */
public class DockItem extends LinearLayout {
    static final int UBUNTU_ORANGE = Color.rgb(233, 84, 32);

    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ImageView icon;
    private final TextView name;
    private float dp;
    private int running;

    /** dp: pixels per dock unit (the dock's icon-size setting scales it). */
    public DockItem(Context c, Bitmap image, String label, float dp, Runnable click) {
        super(c);
        this.dp = dp;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setWillNotDraw(false);
        setClickable(true);
        setFocusable(false);
        setContentDescription(label);
        setOnClickListener(v -> click.run());

        icon = new ImageView(c);
        icon.setImageBitmap(image);
        addView(icon);

        name = new TextView(c);
        name.setText(label);
        name.setTextColor(Color.WHITE);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        addView(name);
        dot.setColor(UBUNTU_ORANGE);
        setDp(dp);
    }

    /** Re-sizes the tile for a new dock scale. */
    public void setDp(float dp) {
        this.dp = dp;
        setPadding(px(6), px(10), px(6), px(14));
        float r = 14 * dp;
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, rounded(0x40FFFFFF, r));
        bg.addState(new int[]{android.R.attr.state_hovered}, rounded(0x26FFFFFF, r));
        bg.addState(new int[]{}, rounded(0x00000000, r));
        setBackground(new RippleDrawable(ColorStateList.valueOf(0x30FFFFFF), bg, rounded(0xFFFFFFFF, r)));
        icon.setLayoutParams(new LayoutParams(px(66), px(66)));
        name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 12 * dp);
        LayoutParams nl = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        nl.topMargin = px(8);
        name.setLayoutParams(nl);
        invalidate();
    }

    private int px(float v) { return Math.round(v * dp); }

    static GradientDrawable rounded(int argb, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(argb);
        g.setCornerRadius(radius);
        return g;
    }

    public void setRunning(int n) {
        if (n != running) { running = n; invalidate(); }
    }

    @Override public void setEnabled(boolean on) {
        super.setEnabled(on);
        icon.setAlpha(on ? 1f : 0.35f);
        name.setAlpha(on ? 1f : 0.5f);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int n = Math.min(running, 4);
        if (n == 0) return;
        float radius = 2.3f * dp, gap = 7f * dp;
        float y = getHeight() - 6f * dp, x0 = getWidth() / 2f - (n - 1) * gap / 2f;
        for (int i = 0; i < n; i++) canvas.drawCircle(x0 + i * gap, y, radius, dot);
    }
}
