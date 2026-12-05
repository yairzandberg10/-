package com.yz.fileexplorer;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Shows app details for an APK / split bundle and installs it. Opened from the file list or from other apps. */
public class InstallActivity extends Activity {
    public static final String EXTRA_PATH = "path";
    private final Handler h = new Handler(Looper.getMainLooper());
    private Ui ui;
    private File file;
    private boolean waitingForPermission;
    private LinearLayout box;
    private TextView installBtn, status;
    private ProgressBar progress;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(ui.round(ui.card, 28));
        box.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(16));
        box.setMinimumWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.86));
        progress = new ProgressBar(this);
        box.addView(progress, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)) {{ gravity = Gravity.CENTER_HORIZONTAL; }});
        status = ui.tv("טוען…", 15, ui.sub, false);
        status.setGravity(Gravity.CENTER);
        box.addView(status);
        setContentView(box);
        getWindow().getDecorView().setLayoutDirection(android.view.View.LAYOUT_DIRECTION_RTL);
        getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9), ViewGroup.LayoutParams.WRAP_CONTENT);

        String path = getIntent().getStringExtra(EXTRA_PATH);
        if (path != null) { file = new File(path); load(); }
        else {
            Uri u = getIntent().getData();
            if (u == null) { finish(); return; }
            new Thread(() -> {
                try {
                    File f;
                    if ("file".equals(u.getScheme()) && u.getPath() != null) f = new File(u.getPath());
                    else {
                        f = new File(getCacheDir(), "incoming.apk");
                        try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(f)) {
                            FileUtil.pipe(in, out);
                        }
                    }
                    file = f;
                    h.post(this::load);
                } catch (Exception e) {
                    h.post(() -> { Toast.makeText(this, "לא ניתן לקרוא את הקובץ: " + e.getMessage(), Toast.LENGTH_LONG).show(); finish(); });
                }
            }).start();
        }
    }

    private void load() {
        new Thread(() -> {
            File apkForInfo = file;
            String note = null;
            try {
                if (!FileUtil.ext(file.getName()).equals("apk")) {
                    apkForInfo = extractBase(file);
                    note = "חבילה מפוצלת (" + FileUtil.ext(file.getName()).toUpperCase(Locale.ROOT) + ")";
                }
            } catch (Exception e) { apkForInfo = null; }
            final File af = apkForInfo;
            final String fnote = note;
            PackageManager pm = getPackageManager();
            PackageInfo pi = af == null ? null : pm.getPackageArchiveInfo(af.getAbsolutePath(), 0);
            Drawable icon = null;
            String label = file.getName();
            if (pi != null && pi.applicationInfo != null) {
                ApplicationInfo ai = pi.applicationInfo;
                ai.sourceDir = af.getAbsolutePath();
                ai.publicSourceDir = af.getAbsolutePath();
                try { icon = ai.loadIcon(pm); } catch (Exception ignored) {}
                try { label = String.valueOf(ai.loadLabel(pm)); } catch (Exception ignored) {}
            }
            String installed = null;
            if (pi != null) {
                try {
                    PackageInfo cur = pm.getPackageInfo(pi.packageName, 0);
                    installed = cur.versionName;
                } catch (Exception ignored) {}
            }
            final Drawable ficon = icon;
            final String flabel = label, finstalled = installed;
            h.post(() -> show(pi, ficon, flabel, finstalled, fnote));
        }).start();
    }

    /** Extract base.apk (or the largest apk) of a split bundle to cache for reading its info. */
    private File extractBase(File bundle) throws Exception {
        try (ZipFile zf = new ZipFile(bundle)) {
            ZipEntry best = null;
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry z = en.nextElement();
                String n = z.getName().toLowerCase(Locale.ROOT);
                if (!n.endsWith(".apk")) continue;
                if (n.endsWith("base.apk") || !n.contains("config.") && !n.contains("split")) {
                    if (best == null || n.endsWith("base.apk") || z.getSize() > best.getSize()) best = z;
                }
            }
            if (best == null) return null;
            File out = new File(getCacheDir(), "bundle_base.apk");
            try (InputStream in = zf.getInputStream(best); OutputStream o = new FileOutputStream(out)) { FileUtil.pipe(in, o); }
            return out;
        }
    }

    private void show(PackageInfo pi, Drawable icon, String label, String installed, String note) {
        box.removeAllViews();
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        if (icon != null) iv.setImageDrawable(icon);
        else { iv.setImageResource(R.drawable.ic_apk); iv.setImageTintList(android.content.res.ColorStateList.valueOf(0xFFFFFFFF));
               iv.setBackground(ui.circle(Ui.typeColor(FileUtil.T_APK))); iv.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14)); }
        head.addView(iv, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)));
        LinearLayout tt = new LinearLayout(this);
        tt.setOrientation(LinearLayout.VERTICAL);
        tt.setPadding(ui.dp(16), 0, 0, 0);
        tt.addView(ui.tv(label, 20, ui.text, true));
        if (pi != null) tt.addView(ui.tv(pi.packageName, 13, ui.sub, false));
        head.addView(tt, new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(head);

        StringBuilder sb = new StringBuilder();
        if (pi != null) {
            sb.append("גרסה: ").append(pi.versionName).append(" (").append(pi.getLongVersionCode()).append(")\n");
            if (installed != null) sb.append("גרסה מותקנת: ").append(installed).append(" — זהו עדכון\n");
            else sb.append("האפליקציה אינה מותקנת — התקנה חדשה\n");
            if (pi.applicationInfo != null) sb.append("Android מינימלי: API ").append(pi.applicationInfo.minSdkVersion).append("\n");
        } else sb.append("לא ניתן לקרוא פרטי אפליקציה מהקובץ. ייתכן שהקובץ פגום או מוצפן.\n");
        if (note != null) sb.append(note).append("\n");
        sb.append("גודל: ").append(FileUtil.size(file.length())).append("\n").append(file.getName());
        status = ui.tv(sb.toString(), 14, ui.sub, false);
        status.setLineSpacing(ui.dp(3), 1);
        status.setPadding(0, ui.dp(18), 0, ui.dp(18));
        box.addView(status);

        LinearLayout btns = new LinearLayout(this);
        btns.setGravity(Gravity.CENTER);
        TextView cancel = ui.pillButton("ביטול", false, v -> finish());
        installBtn = ui.pillButton(installed != null ? "עדכן" : "התקן", true, v -> doInstall());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(ui.dp(4), 0, ui.dp(4), 0);
        btns.addView(cancel, lp);
        btns.addView(installBtn, new LinearLayout.LayoutParams(lp));
        box.addView(btns);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        box.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(16)));
    }

    private void doInstall() {
        if (!Installer.canInstall(this)) {
            waitingForPermission = true;
            Toast.makeText(this, "אפשר את \"התקנת אפליקציות לא מוכרות\" עבור סייר הקבצים, וחזור", Toast.LENGTH_LONG).show();
            try { startActivity(Installer.unknownSourcesSettings(this)); } catch (Exception e) {
                Toast.makeText(this, "פתח את ההגדרות ואפשר התקנה ממקורות לא מוכרים", Toast.LENGTH_LONG).show();
            }
            return;
        }
        installBtn.setEnabled(false);
        installBtn.setAlpha(0.5f);
        progress.setVisibility(View.VISIBLE);
        new Thread(() -> {
            try {
                Installer.install(getApplicationContext(), file);
                h.post(() -> { Toast.makeText(this, "מתקין… אשר בחלון המערכת", Toast.LENGTH_SHORT).show(); finish(); });
            } catch (Exception e) {
                h.post(() -> {
                    progress.setVisibility(View.GONE);
                    installBtn.setEnabled(true);
                    installBtn.setAlpha(1f);
                    // Fallback: hand over to the system package installer.
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(FilesProvider.uriFor(this, file), "application/vnd.android.package-archive");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        if (FileUtil.ext(file.getName()).equals("apk")) {
                            for (android.content.pm.ResolveInfo ri : getPackageManager().queryIntentActivities(i, 0)) {
                                if (!ri.activityInfo.packageName.equals(getPackageName())) {
                                    i.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
                                    startActivity(i); finish(); return;
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                    Toast.makeText(this, "ההתקנה נכשלה: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (waitingForPermission && Installer.canInstall(this)) {
            waitingForPermission = false;
            doInstall();
        }
    }
}
