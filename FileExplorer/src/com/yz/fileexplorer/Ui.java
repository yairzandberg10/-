package com.yz.fileexplorer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

/** Colours and small view helpers for a clean rounded-card look. */
public final class Ui {
    public final Context c;
    public final boolean dark;
    public final int bg, card, text, sub, accent, divider, ripple, chip;

    public Ui(Context c) {
        this.c = c;
        dark = (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? 0xFF010101 : 0xFFF6F6F6;
        card = dark ? 0xFF171717 : 0xFFFCFCFC;
        text = dark ? 0xFFFAFAFA : 0xFF000000;
        sub = dark ? 0xFF9A9A9A : 0xFF7A7A7A;
        accent = dark ? 0xFF4C9DFF : 0xFF3E91FF;
        divider = dark ? 0xFF2A2A2A : 0xFFE9E9E9;
        ripple = dark ? 0x33FFFFFF : 0x22000000;
        chip = dark ? 0xFF262626 : 0xFFEDEDED;
    }

    public int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    public GradientDrawable round(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    public GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    public Drawable rippleOn(Drawable content, float radiusDp) {
        GradientDrawable mask = round(Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }

    public Drawable rippleCircle() {
        return new RippleDrawable(ColorStateList.valueOf(ripple), null, null);
    }

    public Drawable card() { return round(card, 26); }

    public TextView tv(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        return t;
    }

    public ImageView icon(int res, int tint, int sizeDp) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(res);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    /** Toolbar-style icon button with circular ripple. */
    public ImageView iconButton(int res, String desc, View.OnClickListener l) {
        ImageView iv = icon(res, text, 48);
        iv.setPadding(dp(12), dp(12), dp(12), dp(12));
        iv.setBackground(rippleCircle());
        iv.setContentDescription(desc);
        iv.setOnClickListener(l);
        iv.setLongClickable(true);
        iv.setTooltipText(desc);
        return iv;
    }

    public TextView pillButton(String s, boolean primary, View.OnClickListener l) {
        TextView b = tv(s, 16, primary ? Color.WHITE : accent, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(20), dp(12), dp(20), dp(12));
        b.setBackground(rippleOn(round(primary ? accent : chip, 24), 24));
        b.setOnClickListener(l);
        return b;
    }

    // Category colours
    public static int typeColor(int t) {
        switch (t) {
            case FileUtil.T_FOLDER: return 0xFFF6B12B;
            case FileUtil.T_IMAGE: return 0xFF39B86A;
            case FileUtil.T_VIDEO: return 0xFF8B5CF6;
            case FileUtil.T_AUDIO: return 0xFFF0466E;
            case FileUtil.T_DOC: return 0xFFF59E0B;
            case FileUtil.T_PDF: return 0xFFE5484D;
            case FileUtil.T_TEXT: return 0xFF607D8B;
            case FileUtil.T_APK: return 0xFF22B3A6;
            case FileUtil.T_ARCHIVE: return 0xFF8D6E63;
        }
        return 0xFF8A94A6;
    }

    public static int typeIcon(int t) {
        switch (t) {
            case FileUtil.T_FOLDER: return R.drawable.ic_folder;
            case FileUtil.T_IMAGE: return R.drawable.ic_image;
            case FileUtil.T_VIDEO: return R.drawable.ic_video;
            case FileUtil.T_AUDIO: return R.drawable.ic_audio;
            case FileUtil.T_DOC: return R.drawable.ic_doc;
            case FileUtil.T_PDF: return R.drawable.ic_pdf;
            case FileUtil.T_TEXT: return R.drawable.ic_text;
            case FileUtil.T_APK: return R.drawable.ic_apk;
            case FileUtil.T_ARCHIVE: return R.drawable.ic_archive;
        }
        return R.drawable.ic_file;
    }
}
