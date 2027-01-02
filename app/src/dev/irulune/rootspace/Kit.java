// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared views for Home and Setup. Implements the sketch rule: every button responds to
 * hover, focus, touch, and press with a colour change and gentle scale feedback.
 */
final class Kit {
    private Kit() { }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context c, int color, int radiusDp, int stroke) {
        return shape(c, color, radiusDp, stroke, 1f);
    }

    static GradientDrawable shape(Context c, int color, int radiusDp, int stroke, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        return d;
    }

    private static int mix(int a, int b, float t) {
        int r = 0xFF000000;
        for (int s = 0; s <= 16; s += 8) {
            r |= (int) (((a >> s) & 255) * (1 - t) + ((b >> s) & 255) * t) << s;
        }
        return r;
    }

    /** Makes a view respond to hover, focus, ripple, and touch press-in. */
    static void press(View v, int color, int radiusDp, View.OnClickListener click) {
        press(v, color, radiusDp, 0, click);
    }

    static void press(View v, int color, int radiusDp, int stroke, View.OnClickListener click) {
        Context c = v.getContext();
        int accent = ThemePrefs.accent(c);
        int base = color == Color.TRANSPARENT ? ThemePrefs.card(c) : color;
        int over = color == accent
                ? mix(color, ThemePrefs.onAccent(c), 0.16f)
                : mix(base, accent, 0.18f);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_hovered}, shape(c, over, radiusDp, stroke));
        states.addState(new int[] {android.R.attr.state_focused}, shape(c, over, radiusDp, accent, 2f));
        states.addState(new int[] {}, shape(c, color, radiusDp, stroke));
        GradientDrawable mask = shape(c, Color.WHITE, radiusDp, 0);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x338090A0), states, mask));
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnClickListener(click);
        v.setOnTouchListener((view, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
            }
            return false;
        });
    }

    static TextView text(LinearLayout parent, CharSequence s, float sp, int color, int topDp) {
        TextView t = new TextView(parent.getContext());
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (sp >= 26) {
            t.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
            t.setLetterSpacing(-0.025f);
        } else if (sp >= 18) {
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            t.setLetterSpacing(-0.01f);
        }
        add(parent, t, topDp);
        return t;
    }

    static TextView label(Context c, CharSequence s, float sp, int color, boolean medium) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    static ImageView icon(Context c, int resId, int sizeDp, int tint) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(resId);
        iv.setColorFilter(tint);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return iv;
    }

    static TextView button(LinearLayout parent, CharSequence s, boolean primary, int topDp, View.OnClickListener click) {
        Context c = parent.getContext();
        int bg = primary ? ThemePrefs.accent(c) : ThemePrefs.bg(c);
        int stroke = primary ? 0 : ThemePrefs.line(c);
        int fg = primary ? ThemePrefs.onAccent(c) : ThemePrefs.textPrimary(c);
        TextView t = text(parent, s, 14.5f, fg, topDp);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMinHeight(dp(c, 44));
        t.setPadding(dp(c, 18), dp(c, 8), dp(c, 18), dp(c, 8));
        press(t, bg, 14, stroke, click);
        return t;
    }

    static void add(LinearLayout parent, View v, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                parent.getOrientation() == LinearLayout.VERTICAL ? -1 : -2, -2);
        p.topMargin = dp(parent.getContext(), topDp);
        parent.addView(v, p);
    }

    /** The distribution's mark: crisp vector Arch logo or initial badge. */
    static View mark(Context c, String name, int sizeDp, int color) {
        if ("arch".equalsIgnoreCase(name)) {
            ImageView iv = new ImageView(c);
            iv.setImageResource(R.drawable.ic_distro_arch);
            iv.setColorFilter(color);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
            return iv;
        }
        TextView t = new TextView(c);
        int res = c.getResources().getIdentifier("distro_" + name.toLowerCase(java.util.Locale.ROOT),
                "drawable", c.getPackageName());
        if (res != 0) {
            t.setBackgroundResource(res);
        } else {
            t.setText(name.substring(0, 1));
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(c, sizeDp) * 0.48f);
            t.setTextColor(color);
            t.setGravity(Gravity.CENTER);
            t.setBackground(shape(c, 0, sizeDp / 2, color, 1.5f));
        }
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return t;
    }
}
