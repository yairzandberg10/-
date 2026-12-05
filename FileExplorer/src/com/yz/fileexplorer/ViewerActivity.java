package com.yz.fileexplorer;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;

/** Built-in viewer for text and images, used when no other app can open a file. */
public class ViewerActivity extends Activity {
    public static final String EXTRA_MODE = "mode"; // "text" or "image"
    private final Handler h = new Handler(Looper.getMainLooper());
    private Ui ui;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        Intent in = getIntent();
        Uri u = in.getData();
        if (u == null) { finish(); return; }
        String type = in.getType();
        if (type == null) type = getContentResolver().getType(u);
        String mode = in.getStringExtra(EXTRA_MODE);
        if (mode == null) mode = type != null && type.startsWith("image/") ? "image" : "text";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(mode.equals("image") ? 0xFF000000 : ui.bg);
        root.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(4), ui.dp(4), ui.dp(12), ui.dp(4));
        android.widget.ImageView back = ui.iconButton(R.drawable.ic_back, "חזרה", v -> finish());
        if (mode.equals("image")) back.setImageTintList(android.content.res.ColorStateList.valueOf(0xFFFFFFFF));
        bar.addView(back);
        String name = u.getLastPathSegment();
        TextView title = ui.tv(name == null ? "" : name, 18, mode.equals("image") ? 0xFFFFFFFF : ui.text, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);
        setContentView(root);
        getWindow().getDecorView().setLayoutDirection(android.view.View.LAYOUT_DIRECTION_RTL);

        if (mode.equals("image")) {
            getWindow().setStatusBarColor(0xFF000000);
            getWindow().setNavigationBarColor(0xFF000000);
            getWindow().getDecorView().setSystemUiVisibility(0);
            ZoomImageView iv = new ZoomImageView(this);
            root.addView(iv, new LinearLayout.LayoutParams(-1, 0, 1));
            new Thread(() -> {
                try {
                    Drawable d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(getContentResolver(), u), (dec, info, src) -> {
                        int w = info.getSize().getWidth(), hh = info.getSize().getHeight();
                        int max = 4096, s = 1;
                        while (w / s > max || hh / s > max) s *= 2;
                        if (s > 1) dec.setTargetSize(w / s, hh / s);
                    });
                    h.post(() -> { iv.setImageDrawable(d); if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).start(); });
                } catch (Exception e) {
                    try (InputStream is = getContentResolver().openInputStream(u)) {
                        Bitmap bm = BitmapFactory.decodeStream(is);
                        h.post(() -> iv.setImageBitmap(bm));
                    } catch (Exception e2) { h.post(() -> title.setText("לא ניתן להציג את התמונה")); }
                }
            }).start();
        } else {
            ScrollView sv = new ScrollView(this);
            HorizontalScrollView hs = new HorizontalScrollView(this);
            TextView tv = ui.tv("טוען…", 13, ui.text, false);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextIsSelectable(true);
            tv.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24));
            tv.setTextDirection(android.view.View.TEXT_DIRECTION_FIRST_STRONG);
            hs.addView(tv);
            sv.addView(hs);
            FrameLayout card = new FrameLayout(this);
            card.setBackground(ui.card());
            card.setClipToOutline(true);
            card.addView(sv);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1);
            lp.setMargins(ui.dp(10), 0, ui.dp(10), ui.dp(10));
            root.addView(card, lp);
            new Thread(() -> {
                try (InputStream is = getContentResolver().openInputStream(u)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[65536];
                    int n, total = 0, limit = 3 * 1024 * 1024;
                    while ((n = is.read(buf)) > 0 && total < limit) { bo.write(buf, 0, n); total += n; }
                    String s = new String(bo.toByteArray(), "UTF-8");
                    if (total >= limit) s += "\n\n… (הקובץ גדול מדי, מוצגים 3MB ראשונים)";
                    final String fs = s;
                    h.post(() -> tv.setText(fs));
                } catch (Exception e) { h.post(() -> tv.setText("שגיאה: " + e.getMessage())); }
            }).start();
        }
    }

    /** ImageView with pinch-zoom, pan and double-tap. */
    static class ZoomImageView extends ImageView {
        private final android.graphics.Matrix m = new android.graphics.Matrix();
        private float scale = 1f, lastX, lastY;
        private final ScaleGestureDetector sg;
        private final android.view.GestureDetector gd;

        ZoomImageView(android.content.Context c) {
            super(c);
            setScaleType(ScaleType.FIT_CENTER);
            sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    ensureMatrix();
                    float f = d.getScaleFactor();
                    float ns = Math.max(1f, Math.min(8f, scale * f));
                    f = ns / scale; scale = ns;
                    m.postScale(f, f, d.getFocusX(), d.getFocusY());
                    setImageMatrix(m);
                    return true;
                }
            });
            gd = new android.view.GestureDetector(c, new android.view.GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDoubleTap(MotionEvent e) {
                    if (scale > 1f) { scale = 1f; setScaleType(ScaleType.FIT_CENTER); }
                    else { ensureMatrix(); scale = 2.5f; m.postScale(2.5f, 2.5f, e.getX(), e.getY()); setImageMatrix(m); }
                    return true;
                }
            });
        }

        private void ensureMatrix() {
            if (getScaleType() != ScaleType.MATRIX) {
                m.set(getImageMatrix());
                setScaleType(ScaleType.MATRIX);
                setImageMatrix(m);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            sg.onTouchEvent(e);
            gd.onTouchEvent(e);
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { lastX = e.getX(); lastY = e.getY(); }
            else if (e.getActionMasked() == MotionEvent.ACTION_MOVE && !sg.isInProgress() && scale > 1f && e.getPointerCount() == 1) {
                m.postTranslate(e.getX() - lastX, e.getY() - lastY);
                setImageMatrix(m);
                lastX = e.getX(); lastY = e.getY();
            } else if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
                int idx = e.getActionIndex() == 0 ? 1 : 0;
                lastX = e.getX(idx); lastY = e.getY(idx);
            }
            return true;
        }
    }
}
