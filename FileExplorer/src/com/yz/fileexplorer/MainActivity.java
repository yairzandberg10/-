package com.yz.fileexplorer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaScannerConnection;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
    private static final int M_HOME = 0, M_BROWSE = 1, M_LIST = 2;
    private static final int REQ_PERM = 11;

    private Ui ui;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final ExecutorService thumbIo = Executors.newFixedThreadPool(3);
    private LruCache<String, Bitmap> thumbs;
    private SharedPreferences prefs;

    private LinearLayout root;
    private int mode = M_HOME;
    private File storageRoot, cwd;
    private String listTitle;
    private final List<File> items = new ArrayList<>();
    private final Set<File> selected = new LinkedHashSet<>();
    private boolean selecting, searching, listShowsPath;
    private final List<File> clip = new ArrayList<>();
    private boolean clipCut;
    private final Map<String, Integer> scrollPos = new HashMap<>();
    private final AtomicInteger loadGen = new AtomicInteger();
    private Runnable listReloader;
    private final List<File> listAll = new ArrayList<>();

    // browse views
    private ListView listView;
    private Adapter adapter;
    private TextView emptyView, titleView;
    private LinearLayout toolbar, crumbs, actionBar, pasteBar;
    private HorizontalScrollView crumbScroll;
    private EditText searchBox;
    private ProgressBar loading;
    private ScrollView homeScroll;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        prefs = getSharedPreferences("prefs", MODE_PRIVATE);
        int mem = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        thumbs = new LruCache<String, Bitmap>(mem) {
            @Override protected int sizeOf(String k, Bitmap v) { return v.getByteCount() / 1024; }
        };
        storageRoot = Environment.getExternalStorageDirectory();
        cwd = storageRoot;
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);
        setContentView(root);
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        render();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        boolean wasDark = ui.dark;
        ui = new Ui(this);
        if (wasDark != ui.dark) recreate();
        else render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!hasAccess()) { renderPermission(); return; }
        if (root.getTag() == "perm") render();
        else if (mode == M_HOME) render();
        else if (mode == M_BROWSE && !searching) reloadBrowse();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
        thumbIo.shutdownNow();
    }

    // ---------------------------------------------------------------- permission

    private boolean hasAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
        if (hasAccess()) render();
    }

    private void renderPermission() {
        root.removeAllViews();
        root.setTag("perm");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(32), ui.dp(32), ui.dp(32), ui.dp(32));
        ImageView ic = ui.icon(R.drawable.ic_folder, 0xFFFFFFFF, 88);
        ic.setBackground(ui.circle(Ui.typeColor(FileUtil.T_FOLDER)));
        ic.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20));
        box.addView(ic);
        TextView t = ui.tv("נדרשת גישה לכל הקבצים", 24, ui.text, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, ui.dp(24), 0, ui.dp(12));
        box.addView(t);
        TextView d = ui.tv("כדי להציג, לפתוח, להעתיק, להעביר ולמחוק את כל הקבצים במכשיר, ולהתקין קובצי APK, יש לאפשר ל\"סייר הקבצים\" גישה לניהול כל הקבצים.\n\nבמסך שייפתח: הפעל את המתג \"אפשר גישה לניהול כל הקבצים\" וחזור.", 15, ui.sub, false);
        d.setGravity(Gravity.CENTER);
        d.setLineSpacing(ui.dp(3), 1);
        box.addView(d);
        TextView btn = ui.pillButton("אפשר גישה", true, v -> requestAccess());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.dp(32);
        box.addView(btn, lp);
        FrameLayout f = new FrameLayout(this);
        f.addView(box, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        root.addView(f, new LinearLayout.LayoutParams(-1, -1));
    }

    // ---------------------------------------------------------------- render dispatcher

    private void render() {
        if (!hasAccess()) { renderPermission(); return; }
        root.setTag(null);
        if (mode == M_HOME) renderHome();
        else renderBrowse();
    }

    // ---------------------------------------------------------------- home

    private void renderHome() {
        root.removeAllViews();
        selecting = false; searching = false; selected.clear();
        int screenH = getResources().getDisplayMetrics().heightPixels;

        // pinned toolbar with collapsing small title
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(20), ui.dp(4), ui.dp(4), ui.dp(4));
        TextView small = ui.tv(getString(R.string.app_name), 20, ui.text, true);
        small.setAlpha(0f);
        bar.addView(small, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(ui.iconButton(R.drawable.ic_search, "חיפוש", v -> { cwd = storageRoot; mode = M_BROWSE; renderBrowse(); startSearch(); }));
        bar.addView(ui.iconButton(R.drawable.ic_more, "עוד", this::homeMenu));
        root.addView(bar);

        homeScroll = new ScrollView(this);
        homeScroll.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(24));
        homeScroll.addView(col);
        root.addView(homeScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // big title area
        LinearLayout big = new LinearLayout(this);
        big.setOrientation(LinearLayout.VERTICAL);
        big.setGravity(Gravity.CENTER);
        int bigH = (int) (screenH * 0.26f);
        TextView bigT = ui.tv(getString(R.string.app_name), 36, ui.text, false);
        bigT.setGravity(Gravity.CENTER);
        big.addView(bigT);
        TextView bigSub = ui.tv("", 14, ui.sub, false);
        bigSub.setGravity(Gravity.CENTER);
        bigSub.setPadding(0, ui.dp(6), 0, 0);
        big.addView(bigSub);
        col.addView(big, new LinearLayout.LayoutParams(-1, bigH));
        homeScroll.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            float p = Math.min(1f, y / (float) Math.max(1, bigH - ui.dp(40)));
            small.setAlpha(p < 0.7f ? 0f : (p - 0.7f) / 0.3f);
            big.setAlpha(1f - p);
        });

        // recent files
        LinearLayout recentCard = cardBox();
        recentCard.setVisibility(View.GONE);
        col.addView(recentCard, cardLp());
        LinearLayout recHead = sectionHeader("קבצים אחרונים");
        recentCard.addView(recHead);
        HorizontalScrollView rs = new HorizontalScrollView(this);
        rs.setHorizontalScrollBarEnabled(false);
        LinearLayout recRow = new LinearLayout(this);
        recRow.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(14));
        rs.addView(recRow);
        recentCard.addView(rs);
        recHead.setOnClickListener(v -> openCategory(-1, "קבצים אחרונים"));

        // categories grid
        LinearLayout cats = cardBox();
        cats.setPadding(ui.dp(6), ui.dp(16), ui.dp(6), ui.dp(12));
        col.addView(cats, cardLp());
        Object[][] cdef = {
                {FileUtil.T_IMAGE, "תמונות", 1}, {FileUtil.T_VIDEO, "סרטונים", 2}, {FileUtil.T_AUDIO, "קובצי שמע", 3}, {FileUtil.T_DOC, "מסמכים", 4},
                {-2, "הורדות", 5}, {FileUtil.T_APK, "קובצי התקנה", 6}, {FileUtil.T_ARCHIVE, "קבצים דחוסים", 7}, {-3, "קבצים גדולים", 8}};
        LinearLayout row = null;
        for (int i = 0; i < cdef.length; i++) {
            if (i % 4 == 0) { row = new LinearLayout(this); cats.addView(row); }
            final int t = (Integer) cdef[i][0];
            final String label = (String) cdef[i][1];
            final int catId = (Integer) cdef[i][2];
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(0, ui.dp(8), 0, ui.dp(8));
            cell.setBackground(ui.rippleOn(null, 18));
            int icRes = t == -2 ? R.drawable.ic_download : t == -3 ? R.drawable.ic_storage_folder : Ui.typeIcon(t);
            int col2 = t == -2 ? 0xFF3D7BFD : t == -3 ? 0xFFE0723A : Ui.typeColor(t);
            ImageView ic = ui.icon(icRes, 0xFFFFFFFF, 50);
            ic.setBackground(ui.circle(col2));
            ic.setPadding(ui.dp(13), ui.dp(13), ui.dp(13), ui.dp(13));
            cell.addView(ic);
            TextView lt = ui.tv(label, 12.5f, ui.text, false);
            lt.setGravity(Gravity.CENTER);
            lt.setMaxLines(2);
            lt.setPadding(ui.dp(2), ui.dp(8), ui.dp(2), 0);
            cell.addView(lt);
            cell.setOnClickListener(v -> {
                if (catId == 5) {
                    File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    browse(storageRoot, dl);
                } else openCategory(catId, label);
            });
            row.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
        }

        // storage
        LinearLayout st = cardBox();
        col.addView(st, cardLp());
        st.addView(sectionHeader("אחסון"));
        addStorageRow(st, storageRoot, "אחסון פנימי", R.drawable.ic_phone, bigSub);
        for (File sd : sdCards()) addStorageRow(st, sd, "כרטיס SD", R.drawable.ic_sdcard, null);

        // utilities
        LinearLayout ut = cardBox();
        col.addView(ut, cardLp());
        ut.addView(sectionHeader("כלים"));
        addLinkRow(ut, R.drawable.ic_install, 0xFF22B3A6, "התקנת אפליקציות (APK)", "הצג את כל קובצי ההתקנה במכשיר", v -> openCategory(6, "קובצי התקנה"));
        addLinkRow(ut, R.drawable.ic_settings, 0xFF8A94A6, "הרשאת התקנה", Installer.canInstall(this) ? "מותר להתקין אפליקציות ✓" : "לחץ כדי לאפשר התקנת APK",
                v -> { try { startActivity(Installer.unknownSourcesSettings(this)); } catch (Exception ignored) {} });

        loadRecents(recentCard, recRow);
    }

    private LinearLayout cardBox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(ui.card());
        l.setClipToOutline(true);
        return l;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.dp(12);
        return lp;
    }

    private LinearLayout sectionHeader(String s) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(ui.dp(22), ui.dp(16), ui.dp(16), ui.dp(10));
        l.addView(ui.tv(s, 16, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
        return l;
    }

    private void addStorageRow(LinearLayout card, File dir, String name, int icon, TextView summaryOut) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(16));
        r.setBackground(ui.rippleOn(null, 0));
        ImageView ic = ui.icon(icon, 0xFFFFFFFF, 44);
        ic.setBackground(ui.circle(0xFF3D7BFD));
        ic.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        r.addView(ic);
        LinearLayout tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        tx.setPadding(ui.dp(16), 0, 0, 0);
        LinearLayout top = new LinearLayout(this);
        top.addView(ui.tv(name, 16, ui.text, false), new LinearLayout.LayoutParams(0, -2, 1));
        long total = 0, free = 0;
        try { StatFs fs = new StatFs(dir.getPath()); total = fs.getTotalBytes(); free = fs.getAvailableBytes(); } catch (Exception ignored) {}
        long used = total - free;
        top.addView(ui.tv(FileUtil.size(used) + " / " + FileUtil.size(total), 13, ui.sub, false));
        tx.addView(top);
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(1000);
        pb.setProgress(total > 0 ? (int) (used * 1000 / total) : 0);
        pb.setProgressTintList(ColorStateList.valueOf(ui.accent));
        pb.setProgressBackgroundTintList(ColorStateList.valueOf(ui.divider));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, ui.dp(8));
        plp.topMargin = ui.dp(8);
        tx.addView(pb, plp);
        r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1));
        r.setOnClickListener(v -> browse(dir, dir));
        card.addView(r);
        if (summaryOut != null) summaryOut.setText(FileUtil.size(free) + " פנויים מתוך " + FileUtil.size(total));
    }

    private void addLinkRow(LinearLayout card, int icon, int color, String title, String sub, View.OnClickListener l) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        r.setBackground(ui.rippleOn(null, 0));
        ImageView ic = ui.icon(icon, 0xFFFFFFFF, 40);
        ic.setBackground(ui.circle(color));
        ic.setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9));
        r.addView(ic);
        LinearLayout tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        tx.setPadding(ui.dp(16), 0, 0, 0);
        tx.addView(ui.tv(title, 16, ui.text, false));
        tx.addView(ui.tv(sub, 13, ui.sub, false));
        r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1));
        r.setOnClickListener(l);
        card.addView(r);
    }

    private List<File> sdCards() {
        List<File> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 30) return out;
        try {
            StorageManager sm = getSystemService(StorageManager.class);
            for (StorageVolume v : sm.getStorageVolumes()) {
                if (v.isRemovable() && Environment.MEDIA_MOUNTED.equals(v.getState()) && v.getDirectory() != null)
                    out.add(v.getDirectory());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void homeMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        m.add(0, 1, 0, "אחסון פנימי");
        m.add(0, 2, 0, "הרשאות גישה לקבצים");
        m.add(0, 3, 0, "הרשאת התקנת אפליקציות");
        m.add(0, 4, 0, "אודות");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: browse(storageRoot, storageRoot); break;
                case 2: requestAccess(); break;
                case 3: try { startActivity(Installer.unknownSourcesSettings(this)); } catch (Exception ignored) {} break;
                case 4:
                    new AlertDialog.Builder(this).setTitle(getString(R.string.app_name))
                            .setMessage("גרסה 1.0\nסייר קבצים: פתיחת כל סוגי הקבצים, העתקה, העברה, שינוי שם, מחיקה, דחיסה וחילוץ ZIP, והתקנת APK / APKS / XAPK.")
                            .setPositiveButton("אישור", null).show();
                    break;
            }
            return true;
        });
        pm.show();
    }

    // ---------------------------------------------------------------- media store queries

    private static final String[] PROJ = {MediaStore.MediaColumns.DATA};

    private String catSelection(int cat) {
        String noHidden = MediaStore.MediaColumns.DATA + " NOT LIKE '%/.%'";
        switch (cat) {
            case 1: return "media_type=1 AND " + noHidden;
            case 2: return "media_type=3 AND " + noHidden;
            case 3: return "media_type=2 AND " + noHidden;
            case 4: return likeAny("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "rtf", "odt", "ods", "odp", "csv", "epub", "hwp", "md");
            case 6: return likeAny("apk", "apks", "xapk", "apkm");
            case 7: return likeAny("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz");
            case 8: return MediaStore.MediaColumns.SIZE + " > " + (100L * 1024 * 1024) + " AND mime_type IS NOT NULL";
            default: return "mime_type IS NOT NULL AND " + noHidden + " AND " + MediaStore.MediaColumns.DATA + " NOT LIKE '%/Android/%'";
        }
    }

    private static String likeAny(String... exts) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < exts.length; i++) {
            if (i > 0) sb.append(" OR ");
            sb.append("_data LIKE '%.").append(exts[i]).append("'");
        }
        return sb.append(")").toString();
    }

    private List<File> queryCategory(int cat, int limit) {
        List<File> out = new ArrayList<>();
        Uri uri = MediaStore.Files.getContentUri("external");
        String order = cat == 8 ? MediaStore.MediaColumns.SIZE + " DESC" : MediaStore.MediaColumns.DATE_MODIFIED + " DESC";
        try (Cursor c = getContentResolver().query(uri, PROJ, catSelection(cat), null, order)) {
            if (c != null) while (c.moveToNext()) {
                String p = c.getString(0);
                if (p == null) continue;
                File f = new File(p);
                if (f.isFile()) out.add(f);
                if (limit > 0 && out.size() >= limit) break;
            }
        } catch (Exception ignored) {}
        if (cat == 6 && out.isEmpty()) { // fallback: scan Download for apks if MediaStore has none
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File[] k = dl.listFiles();
            if (k != null) for (File f : k) if (f.isFile() && FileUtil.isApk(f)) out.add(f);
        }
        return out;
    }

    private void loadRecents(LinearLayout card, LinearLayout row) {
        io.execute(() -> {
            List<File> rec = queryCategory(-1, 15);
            h.post(() -> {
                if (rec.isEmpty() || mode != M_HOME) return;
                card.setVisibility(View.VISIBLE);
                row.removeAllViews();
                for (File f : rec) {
                    LinearLayout cell = new LinearLayout(this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setPadding(ui.dp(6), ui.dp(4), ui.dp(6), ui.dp(4));
                    cell.setBackground(ui.rippleOn(null, 16));
                    FrameLayout thumbBox = new FrameLayout(this);
                    thumbBox.setBackground(ui.round(ui.chip, 16));
                    thumbBox.setClipToOutline(true);
                    ImageView iv = new ImageView(this);
                    bindIcon(iv, f, 32);
                    thumbBox.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                    cell.addView(thumbBox, new LinearLayout.LayoutParams(ui.dp(84), ui.dp(84)));
                    TextView n = ui.tv(f.getName(), 12, ui.text, false);
                    n.setSingleLine(true);
                    n.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    n.setPadding(0, ui.dp(6), 0, 0);
                    cell.addView(n, new LinearLayout.LayoutParams(ui.dp(84), -2));
                    cell.setOnClickListener(v -> openFile(f));
                    cell.setOnLongClickListener(v -> { showFileMenu(v, f); return true; });
                    row.addView(cell);
                }
            });
        });
    }

    // ---------------------------------------------------------------- browse / list screen

    private void browse(File rootDir, File dir) {
        storageRoot = rootDir;
        if (!FileUtil.isInside(dir, rootDir)) storageRoot = Environment.getExternalStorageDirectory();
        cwd = dir;
        mode = M_BROWSE;
        selecting = false; selected.clear(); searching = false;
        renderBrowse();
    }

    private void openCategory(int cat, String title) {
        mode = M_LIST;
        listTitle = title;
        listShowsPath = true;
        selecting = false; selected.clear(); searching = false;
        renderBrowse();
        listReloader = () -> {
            int gen = loadGen.incrementAndGet();
            loading.setVisibility(View.VISIBLE);
            io.execute(() -> {
                List<File> r = queryCategory(cat, 0);
                h.post(() -> {
                    if (gen != loadGen.get()) return;
                    listAll.clear();
                    listAll.addAll(r);
                    setItems(r, false);
                    loading.setVisibility(View.GONE);
                });
            });
        };
        listReloader.run();
    }

    private void renderBrowse() {
        root.removeAllViews();
        // toolbar
        toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, ui.dp(60)));
        // breadcrumbs
        crumbScroll = new HorizontalScrollView(this);
        crumbScroll.setHorizontalScrollBarEnabled(false);
        crumbs = new LinearLayout(this);
        crumbs.setGravity(Gravity.CENTER_VERTICAL);
        crumbs.setPadding(ui.dp(14), 0, ui.dp(14), ui.dp(6));
        crumbScroll.addView(crumbs);
        root.addView(crumbScroll);

        FrameLayout cardF = new FrameLayout(this);
        cardF.setBackground(ui.card());
        cardF.setClipToOutline(true);
        listView = new ListView(this);
        listView.setDivider(null);
        listView.setSelector(new android.graphics.drawable.ColorDrawable(0));
        listView.setFastScrollEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, ui.dp(6), 0, ui.dp(6));
        adapter = new Adapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((p, v, pos, id) -> onItemClick(items.get(pos)));
        listView.setOnItemLongClickListener((p, v, pos, id) -> {
            File f = items.get(pos);
            if (!selecting) { selecting = true; selected.clear(); }
            toggleSel(f);
            return true;
        });
        cardF.addView(listView, new FrameLayout.LayoutParams(-1, -1));
        emptyView = ui.tv("אין פריטים", 16, ui.sub, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        cardF.addView(emptyView, new FrameLayout.LayoutParams(-1, -1));
        loading = new ProgressBar(this);
        loading.setVisibility(View.GONE);
        cardF.addView(loading, new FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.CENTER));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, 0, 1);
        clp.setMargins(ui.dp(10), 0, ui.dp(10), ui.dp(8));
        root.addView(cardF, clp);

        // bottom bars
        actionBar = new LinearLayout(this);
        actionBar.setGravity(Gravity.CENTER);
        actionBar.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(8));
        actionBar.setVisibility(View.GONE);
        root.addView(actionBar);
        pasteBar = new LinearLayout(this);
        pasteBar.setGravity(Gravity.CENTER);
        pasteBar.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(10));
        pasteBar.setVisibility(View.GONE);
        root.addView(pasteBar);

        buildToolbar();
        buildCrumbs();
        updateBars();
        if (mode == M_BROWSE) reloadBrowse();
        else if (listReloader != null && !items.isEmpty()) setItems(new ArrayList<>(items), false);
    }

    private void buildToolbar() {
        toolbar.removeAllViews();
        if (selecting) {
            toolbar.addView(ui.iconButton(R.drawable.ic_close, "ביטול בחירה", v -> exitSelection()));
            titleView = ui.tv(selected.size() + " נבחרו", 20, ui.text, true);
            toolbar.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
            toolbar.addView(ui.iconButton(R.drawable.ic_select_all, "בחר הכל", v -> {
                if (selected.size() == items.size()) selected.clear(); else selected.addAll(items);
                refreshSelectionUi();
            }));
            return;
        }
        if (searching) {
            toolbar.addView(ui.iconButton(R.drawable.ic_back, "חזרה", v -> stopSearch()));
            searchBox = new EditText(this);
            searchBox.setHint("חיפוש ב" + (mode == M_BROWSE ? folderLabel(cwd) : listTitle));
            searchBox.setSingleLine(true);
            searchBox.setTextColor(ui.text);
            searchBox.setHintTextColor(ui.sub);
            searchBox.setBackground(ui.round(ui.chip, 22));
            searchBox.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
            searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            searchBox.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
            lp.setMarginEnd(ui.dp(12));
            toolbar.addView(searchBox, lp);
            final Runnable[] pending = new Runnable[1];
            searchBox.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                public void onTextChanged(CharSequence s, int a, int b, int c) {}
                public void afterTextChanged(Editable e) {
                    if (pending[0] != null) h.removeCallbacks(pending[0]);
                    pending[0] = () -> runSearch(e.toString());
                    h.postDelayed(pending[0], 350);
                }
            });
            searchBox.setOnEditorActionListener((v, a, ev) -> { runSearch(v.getText().toString()); hideKb(); return true; });
            searchBox.requestFocus();
            h.postDelayed(() -> {
                InputMethodManager im = getSystemService(InputMethodManager.class);
                if (im != null && searchBox != null) im.showSoftInput(searchBox, 0);
            }, 150);
            return;
        }
        toolbar.addView(ui.iconButton(R.drawable.ic_back, "חזרה", v -> onBackPressed()));
        titleView = ui.tv(mode == M_BROWSE ? folderLabel(cwd) : listTitle, 20, ui.text, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        toolbar.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
        toolbar.addView(ui.iconButton(R.drawable.ic_search, "חיפוש", v -> startSearch()));
        toolbar.addView(ui.iconButton(R.drawable.ic_more, "עוד", this::browseMenu));
    }

    private String folderLabel(File d) {
        if (d.equals(Environment.getExternalStorageDirectory())) return "אחסון פנימי";
        if (d.equals(storageRoot) && !storageRoot.equals(Environment.getExternalStorageDirectory())) return "כרטיס SD";
        return d.getName();
    }

    private void buildCrumbs() {
        crumbs.removeAllViews();
        if (mode != M_BROWSE || searching) { crumbScroll.setVisibility(View.GONE); return; }
        crumbScroll.setVisibility(View.VISIBLE);
        List<File> chain = new ArrayList<>();
        for (File f = cwd; f != null; f = f.getParentFile()) {
            chain.add(0, f);
            if (f.equals(storageRoot)) break;
        }
        ImageView home = ui.icon(R.drawable.ic_home, ui.sub, 34);
        home.setPadding(ui.dp(7), ui.dp(7), ui.dp(7), ui.dp(7));
        home.setBackground(ui.rippleCircle());
        home.setOnClickListener(v -> goHome());
        crumbs.addView(home);
        for (int i = 0; i < chain.size(); i++) {
            File f = chain.get(i);
            ImageView chev = ui.icon(R.drawable.ic_chevron, ui.sub, 16);
            crumbs.addView(chev);
            boolean last = i == chain.size() - 1;
            TextView t = ui.tv(folderLabel(f), 14, last ? ui.accent : ui.sub, last);
            t.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));
            t.setBackground(ui.rippleOn(null, 14));
            t.setOnClickListener(v -> navigate(f));
            crumbs.addView(t);
        }
        crumbScroll.post(() -> crumbScroll.fullScroll(getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? View.FOCUS_LEFT : View.FOCUS_RIGHT));
    }

    private void navigate(File dir) {
        if (listView != null && mode == M_BROWSE) scrollPos.put(cwd.getAbsolutePath(), listView.getFirstVisiblePosition());
        cwd = dir;
        selecting = false; selected.clear();
        buildToolbar();
        buildCrumbs();
        updateBars();
        reloadBrowse();
    }

    private void reloadBrowse() {
        if (listView == null) { renderBrowse(); return; }
        final File dir = cwd;
        final int gen = loadGen.incrementAndGet();
        loading.setVisibility(View.VISIBLE);
        io.execute(() -> {
            File[] k = dir.listFiles();
            List<File> r = new ArrayList<>();
            boolean hidden = prefs.getBoolean("hidden", false);
            if (k != null) for (File f : k) if (hidden || !f.getName().startsWith(".")) r.add(f);
            h.post(() -> {
                if (gen != loadGen.get()) return;
                loading.setVisibility(View.GONE);
                listShowsPath = false;
                setItems(r, true);
                Integer pos = scrollPos.get(dir.getAbsolutePath());
                if (pos != null) listView.setSelection(pos);
                if (k == null && dir.exists()) emptyView.setText("אין גישה לתיקייה זו");
            });
        });
    }

    private void setItems(List<File> r, boolean sort) {
        if (sort || mode == M_BROWSE) sortList(r);
        items.clear();
        items.addAll(r);
        selected.retainAll(items);
        adapter.notifyDataSetChanged();
        emptyView.setText(searching ? "לא נמצאו תוצאות" : mode == M_BROWSE ? "תיקייה ריקה" : "אין קבצים");
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void sortList(List<File> r) {
        final int by = prefs.getInt("sort", 0);
        final boolean asc = prefs.getBoolean("asc", by == 0);
        Comparator<File> c;
        switch (by) {
            case 1: c = (a, b) -> Long.compare(a.lastModified(), b.lastModified()); break;
            case 2: c = (a, b) -> Long.compare(a.isDirectory() ? 0 : a.length(), b.isDirectory() ? 0 : b.length()); break;
            case 3: c = (a, b) -> FileUtil.ext(a.getName()).compareTo(FileUtil.ext(b.getName())); break;
            default: c = (a, b) -> a.getName().compareToIgnoreCase(b.getName());
        }
        if (!asc) c = Collections.reverseOrder(c);
        final Comparator<File> cc = c;
        Collections.sort(r, (a, b) -> {
            boolean da = a.isDirectory(), db = b.isDirectory();
            if (da != db) return da ? -1 : 1;
            int x = cc.compare(a, b);
            return x != 0 ? x : a.getName().compareToIgnoreCase(b.getName());
        });
    }

    private void browseMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        if (mode == M_BROWSE) m.add(0, 1, 0, "תיקייה חדשה");
        m.add(0, 2, 0, "בחירה");
        m.add(0, 3, 0, "מיון לפי…");
        if (mode == M_BROWSE) {
            m.add(0, 4, 0, prefs.getBoolean("hidden", false) ? "הסתר קבצים מוסתרים" : "הצג קבצים מוסתרים");
            m.add(0, 6, 0, "פרטי תיקייה");
        }
        m.add(0, 5, 0, "רענן");
        m.add(0, 7, 0, "דף הבית");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: newFolder(); break;
                case 2: selecting = true; selected.clear(); refreshSelectionUi(); break;
                case 3: sortDialog(); break;
                case 4: prefs.edit().putBoolean("hidden", !prefs.getBoolean("hidden", false)).apply(); reloadBrowse(); break;
                case 5: refresh(); break;
                case 6: details(Collections.singletonList(cwd)); break;
                case 7: goHome(); break;
            }
            return true;
        });
        pm.show();
    }

    private void refresh() {
        if (mode == M_BROWSE) reloadBrowse();
        else if (searching && searchBox != null) runSearch(searchBox.getText().toString());
        else if (listReloader != null) listReloader.run();
    }

    private void sortDialog() {
        String[] opts = {"שם", "תאריך שינוי", "גודל", "סוג"};
        int by = prefs.getInt("sort", 0);
        new AlertDialog.Builder(this).setTitle("מיון לפי")
                .setSingleChoiceItems(opts, by, (d, w) -> {
                    boolean asc = prefs.getBoolean("asc", by == 0);
                    if (w == by) asc = !asc; else asc = w == 0 || w == 3;
                    prefs.edit().putInt("sort", w).putBoolean("asc", asc).apply();
                    d.dismiss();
                    List<File> copy = new ArrayList<>(items);
                    setItems(copy, true);
                    Toast.makeText(this, opts[w] + (asc ? " ↑ עולה" : " ↓ יורד"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("ביטול", null).show();
    }

    private void goHome() {
        mode = M_HOME;
        storageRoot = Environment.getExternalStorageDirectory();
        listView = null;
        renderHome();
    }

    // ---------------------------------------------------------------- search

    private void startSearch() {
        searching = true;
        selecting = false; selected.clear();
        buildToolbar();
        buildCrumbs();
        updateBars();
    }

    private void stopSearch() {
        searching = false;
        hideKb();
        loadGen.incrementAndGet();
        buildToolbar();
        buildCrumbs();
        if (mode == M_BROWSE) reloadBrowse(); else if (listReloader != null) listReloader.run();
    }

    private void runSearch(String q) {
        final String query = q.trim().toLowerCase(Locale.ROOT);
        final int gen = loadGen.incrementAndGet();
        if (query.isEmpty()) {
            if (mode == M_BROWSE) reloadBrowse(); else if (listReloader != null) listReloader.run();
            return;
        }
        loading.setVisibility(View.VISIBLE);
        listShowsPath = true;
        final List<File> pool = mode == M_LIST ? new ArrayList<>(listAll) : null;
        final File base = cwd;
        final boolean hidden = prefs.getBoolean("hidden", false);
        io.execute(() -> {
            List<File> res = new ArrayList<>();
            if (pool != null) {
                for (File f : pool) if (f.getName().toLowerCase(Locale.ROOT).contains(query)) res.add(f);
            } else {
                ArrayList<File> stack = new ArrayList<>();
                stack.add(base);
                long lastPush = System.currentTimeMillis();
                while (!stack.isEmpty() && gen == loadGen.get()) {
                    File d = stack.remove(stack.size() - 1);
                    File[] k = d.listFiles();
                    if (k == null) continue;
                    for (File f : k) {
                        if (!hidden && f.getName().startsWith(".")) continue;
                        if (f.getName().toLowerCase(Locale.ROOT).contains(query)) res.add(f);
                        if (f.isDirectory()) stack.add(f);
                    }
                    if (System.currentTimeMillis() - lastPush > 400) { // progressive results
                        lastPush = System.currentTimeMillis();
                        final List<File> part = new ArrayList<>(res);
                        h.post(() -> { if (gen == loadGen.get()) { items.clear(); items.addAll(part); adapter.notifyDataSetChanged(); } });
                    }
                }
            }
            h.post(() -> {
                if (gen != loadGen.get()) return;
                loading.setVisibility(View.GONE);
                listShowsPath = true;
                setItems(res, true);
            });
        });
    }

    private void hideKb() {
        InputMethodManager im = getSystemService(InputMethodManager.class);
        if (im != null && getCurrentFocus() != null) im.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
    }

    // ---------------------------------------------------------------- selection & bars

    private void toggleSel(File f) {
        if (!selected.remove(f)) selected.add(f);
        if (selected.isEmpty() && selecting) { refreshSelectionUi(); return; }
        refreshSelectionUi();
    }

    private void exitSelection() {
        selecting = false;
        selected.clear();
        refreshSelectionUi();
    }

    private void refreshSelectionUi() {
        buildToolbar();
        updateBars();
        adapter.notifyDataSetChanged();
    }

    private void updateBars() {
        actionBar.removeAllViews();
        pasteBar.removeAllViews();
        if (selecting) {
            actionBar.setVisibility(View.VISIBLE);
            pasteBar.setVisibility(View.GONE);
            boolean any = !selected.isEmpty();
            addAction(R.drawable.ic_move, "העבר", any, v -> setClip(true));
            addAction(R.drawable.ic_copy, "העתק", any, v -> setClip(false));
            addAction(R.drawable.ic_share, "שתף", any && noDirs(), v -> share(new ArrayList<>(selected)));
            addAction(R.drawable.ic_delete, "מחק", any, v -> confirmDelete(new ArrayList<>(selected)));
            addAction(R.drawable.ic_more, "עוד", any, this::selectionMore);
            return;
        }
        actionBar.setVisibility(View.GONE);
        if (!clip.isEmpty() && mode == M_BROWSE && !searching) {
            pasteBar.setVisibility(View.VISIBLE);
            TextView cancel = ui.pillButton("ביטול", false, v -> { clip.clear(); updateBars(); });
            TextView paste = ui.pillButton((clipCut ? "העבר לכאן" : "הדבק כאן") + " (" + clip.size() + ")", true, v -> paste());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(ui.dp(4), 0, ui.dp(4), 0);
            pasteBar.addView(cancel, lp);
            pasteBar.addView(paste, new LinearLayout.LayoutParams(lp));
        } else pasteBar.setVisibility(View.GONE);
    }

    private boolean noDirs() {
        for (File f : selected) if (f.isDirectory()) return false;
        return true;
    }

    private void addAction(int icon, String label, boolean enabled, View.OnClickListener l) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, ui.dp(6), 0, ui.dp(6));
        b.setBackground(ui.rippleOn(null, 16));
        b.addView(ui.icon(icon, ui.text, 24));
        TextView t = ui.tv(label, 12, ui.text, false);
        t.setPadding(0, ui.dp(4), 0, 0);
        b.addView(t);
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.35f);
        if (enabled) b.setOnClickListener(l);
        actionBar.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void selectionMore(View anchor) {
        final List<File> sel = new ArrayList<>(selected);
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        if (sel.size() == 1) m.add(0, 1, 0, "שינוי שם");
        m.add(0, 2, 0, "פרטים");
        m.add(0, 3, 0, "דחוס ל-ZIP");
        if (sel.size() == 1 && FileUtil.isZip(sel.get(0))) m.add(0, 4, 0, "חלץ");
        if (sel.size() == 1 && sel.get(0).isFile()) m.add(0, 5, 0, "פתח באמצעות…");
        if (sel.size() == 1 && listShowsPath) m.add(0, 6, 0, "הצג בתיקייה");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: rename(sel.get(0)); break;
                case 2: details(sel); break;
                case 3: compress(sel); break;
                case 4: extract(sel.get(0), true); break;
                case 5: openWith(sel.get(0)); break;
                case 6: showInFolder(sel.get(0)); break;
            }
            return true;
        });
        pm.show();
    }

    private void showFileMenu(View anchor, File f) {
        PopupMenu pm = new PopupMenu(this, anchor);
        Menu m = pm.getMenu();
        m.add(0, 1, 0, "פתח");
        m.add(0, 2, 0, "פתח באמצעות…");
        m.add(0, 3, 0, "שתף");
        m.add(0, 4, 0, "הצג בתיקייה");
        m.add(0, 5, 0, "פרטים");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: openFile(f); break;
                case 2: openWith(f); break;
                case 3: share(Collections.singletonList(f)); break;
                case 4: showInFolder(f); break;
                case 5: details(Collections.singletonList(f)); break;
            }
            return true;
        });
        pm.show();
    }

    private void showInFolder(File f) {
        File p = f.getParentFile();
        if (p == null) return;
        File r = Environment.getExternalStorageDirectory();
        for (File sd : sdCards()) if (FileUtil.isInside(p, sd)) r = sd;
        browse(r, p);
    }

    // ---------------------------------------------------------------- file operations

    private void setClip(boolean cut) {
        clip.clear();
        clip.addAll(selected);
        clipCut = cut;
        selecting = false;
        selected.clear();
        if (mode != M_BROWSE) {
            Toast.makeText(this, "נווט לתיקיית היעד ולחץ " + (cut ? "\"העבר לכאן\"" : "\"הדבק כאן\""), Toast.LENGTH_LONG).show();
            File target = clip.isEmpty() ? storageRoot : clip.get(0).getParentFile();
            searching = false;
            browse(Environment.getExternalStorageDirectory(), target != null ? target : storageRoot);
            return;
        }
        if (searching) { stopSearch(); }
        refreshSelectionUi();
        Toast.makeText(this, "בחר תיקיית יעד ולחץ " + (cut ? "\"העבר לכאן\"" : "\"הדבק כאן\""), Toast.LENGTH_SHORT).show();
    }

    private void paste() {
        final List<File> src = new ArrayList<>(clip);
        final boolean cut = clipCut;
        final File dest = cwd;
        for (File s : src) if (s.isDirectory() && FileUtil.isInside(dest, s)) {
            Toast.makeText(this, "לא ניתן להדביק תיקייה לתוך עצמה", Toast.LENGTH_LONG).show();
            return;
        }
        clip.clear();
        updateBars();
        runOp(cut ? "מעביר…" : "מעתיק…", () -> {
            List<String> changed = new ArrayList<>();
            for (File s : src) {
                File parent = s.getParentFile();
                File t;
                if (cut && parent != null && parent.equals(dest)) continue;
                t = FileUtil.uniqueTarget(dest, s.getName());
                if (cut) FileUtil.move(s, t); else FileUtil.copy(s, t);
                changed.add(t.getAbsolutePath());
                if (cut) changed.add(s.getAbsolutePath());
            }
            scan(changed);
            return (cut ? "הועברו " : "הועתקו ") + src.size() + " פריטים";
        });
    }

    private void confirmDelete(List<File> files) {
        String msg = files.size() == 1 ? "למחוק את \"" + files.get(0).getName() + "\"?" : "למחוק " + files.size() + " פריטים?";
        new AlertDialog.Builder(this).setTitle("מחיקה").setMessage(msg + "\nלא ניתן לשחזר פעולה זו.")
                .setNegativeButton("ביטול", null)
                .setPositiveButton("מחק", (d, w) -> runOp("מוחק…", () -> {
                    int ok = 0;
                    List<String> changed = new ArrayList<>();
                    for (File f : files) { if (FileUtil.delete(f)) ok++; changed.add(f.getAbsolutePath()); }
                    scan(changed);
                    if (ok < files.size()) throw new Exception("נמחקו " + ok + " מתוך " + files.size());
                    return "נמחקו " + ok + " פריטים";
                })).show();
    }

    private void rename(File f) {
        EditText et = dialogInput(f.getName());
        int dot = f.isDirectory() ? -1 : f.getName().lastIndexOf('.');
        et.setSelection(0, dot > 0 ? dot : f.getName().length());
        new AlertDialog.Builder(this).setTitle("שינוי שם").setView(wrap(et))
                .setNegativeButton("ביטול", null)
                .setPositiveButton("שנה", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (n.isEmpty() || n.contains("/")) { Toast.makeText(this, "שם לא חוקי", Toast.LENGTH_SHORT).show(); return; }
                    File t = new File(f.getParentFile(), n);
                    if (t.exists()) { Toast.makeText(this, "כבר קיים פריט בשם זה", Toast.LENGTH_SHORT).show(); return; }
                    if (f.renameTo(t)) { scan(Arrays.asList(f.getAbsolutePath(), t.getAbsolutePath())); afterOp(); }
                    else Toast.makeText(this, "שינוי השם נכשל", Toast.LENGTH_SHORT).show();
                }).show();
        showKbFor(et);
    }

    private void newFolder() {
        EditText et = dialogInput("תיקייה חדשה");
        et.selectAll();
        new AlertDialog.Builder(this).setTitle("יצירת תיקייה").setView(wrap(et))
                .setNegativeButton("ביטול", null)
                .setPositiveButton("צור", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (n.isEmpty() || n.contains("/")) { Toast.makeText(this, "שם לא חוקי", Toast.LENGTH_SHORT).show(); return; }
                    File t = new File(cwd, n);
                    if (t.exists()) Toast.makeText(this, "כבר קיים פריט בשם זה", Toast.LENGTH_SHORT).show();
                    else if (!t.mkdirs()) Toast.makeText(this, "לא ניתן ליצור תיקייה כאן", Toast.LENGTH_SHORT).show();
                    else reloadBrowse();
                }).show();
        showKbFor(et);
    }

    private void compress(List<File> files) {
        File parent = files.get(0).getParentFile();
        if (parent == null) return;
        String base = files.size() == 1 ? files.get(0).getName().replaceFirst("\\.[^.]*$", "") : "ארכיון";
        EditText et = dialogInput(base + ".zip");
        new AlertDialog.Builder(this).setTitle("דחיסה ל-ZIP").setView(wrap(et))
                .setNegativeButton("ביטול", null)
                .setPositiveButton("דחוס", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (!n.toLowerCase(Locale.ROOT).endsWith(".zip")) n += ".zip";
                    final File out = FileUtil.uniqueTarget(parent, n);
                    runOp("דוחס…", () -> {
                        FileUtil.zip(files.toArray(new File[0]), out);
                        scan(Collections.singletonList(out.getAbsolutePath()));
                        return "נוצר " + out.getName();
                    });
                }).show();
    }

    private void extract(File zip, boolean ownFolder) {
        File parent = zip.getParentFile();
        if (parent == null) return;
        final File dest = ownFolder ? FileUtil.uniqueTarget(parent, zip.getName().replaceFirst("\\.[^.]*$", "")) : parent;
        runOp("מחלץ…", () -> {
            dest.mkdirs();
            int n = FileUtil.unzip(zip, dest);
            scan(Collections.singletonList(dest.getAbsolutePath()));
            return "חולצו " + n + " קבצים אל " + dest.getName();
        });
    }

    private void details(List<File> files) {
        TextView tv = ui.tv("מחשב…", 15, ui.text, false);
        tv.setLineSpacing(ui.dp(4), 1);
        tv.setTextIsSelectable(true);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle("פרטים").setView(wrap(tv)).setPositiveButton("סגור", null).show();
        io.execute(() -> {
            StringBuilder sb = new StringBuilder();
            if (files.size() == 1) {
                File f = files.get(0);
                sb.append("שם: ").append(f.getName()).append("\n");
                sb.append("נתיב: ").append(f.getAbsolutePath()).append("\n");
                if (f.isDirectory()) {
                    int[] c = FileUtil.countDir(f);
                    sb.append("תוכן: ").append(c[0]).append(" קבצים, ").append(c[1]).append(" תיקיות\n");
                } else {
                    sb.append("סוג: ").append(FileUtil.mime(f)).append("\n");
                }
                sb.append("גודל: ").append(FileUtil.size(FileUtil.dirSize(f))).append("\n");
                sb.append("שונה לאחרונה: ").append(FileUtil.date(f.lastModified())).append("\n");
                sb.append("הרשאות: ").append(f.canRead() ? "קריאה " : "").append(f.canWrite() ? "כתיבה" : "").append(f.isHidden() ? "\nמוסתר" : "");
                if (FileUtil.isApk(f) && FileUtil.ext(f.getName()).equals("apk")) {
                    PackageInfo pi = getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
                    if (pi != null) sb.append("\n\nחבילה: ").append(pi.packageName).append("\nגרסה: ").append(pi.versionName);
                }
            } else {
                long s = 0;
                for (File f : files) s += FileUtil.dirSize(f);
                sb.append(files.size()).append(" פריטים\nגודל כולל: ").append(FileUtil.size(s));
            }
            h.post(() -> { if (dlg.isShowing()) tv.setText(sb.toString()); });
        });
    }

    private interface Op { String run() throws Exception; }

    private void runOp(String label, Op op) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        l.addView(new ProgressBar(this), new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        TextView t = ui.tv(label, 16, ui.text, false);
        t.setPadding(ui.dp(20), 0, 0, 0);
        l.addView(t);
        AlertDialog dlg = new AlertDialog.Builder(this).setView(l).setCancelable(false).show();
        io.execute(() -> {
            String msg;
            try { msg = op.run(); } catch (Exception e) { msg = "שגיאה: " + e.getMessage(); }
            final String fm = msg;
            h.post(() -> {
                try { dlg.dismiss(); } catch (Exception ignored) {}
                if (fm != null) Toast.makeText(this, fm, Toast.LENGTH_SHORT).show();
                afterOp();
            });
        });
    }

    private void afterOp() {
        selecting = false;
        selected.clear();
        if (listView == null) return;
        buildToolbar();
        updateBars();
        refresh();
    }

    private void scan(List<String> paths) {
        try { MediaScannerConnection.scanFile(getApplicationContext(), paths.toArray(new String[0]), null, null); } catch (Exception ignored) {}
    }

    private EditText dialogInput(String text) {
        EditText et = new EditText(this);
        et.setText(text);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        return et;
    }

    private View wrap(View v) {
        FrameLayout f = new FrameLayout(this);
        f.setPadding(ui.dp(22), ui.dp(12), ui.dp(22), 0);
        f.addView(v);
        return f;
    }

    private void showKbFor(EditText et) {
        et.requestFocus();
        h.postDelayed(() -> {
            InputMethodManager im = getSystemService(InputMethodManager.class);
            if (im != null) im.showSoftInput(et, 0);
        }, 200);
    }

    // ---------------------------------------------------------------- open / share

    private void onItemClick(File f) {
        if (selecting) { toggleSel(f); return; }
        if (f.isDirectory()) {
            if (mode != M_BROWSE || searching) {
                searching = false;
                hideKb();
                File r = Environment.getExternalStorageDirectory();
                for (File sd : sdCards()) if (FileUtil.isInside(f, sd)) r = sd;
                browse(r, f);
            } else navigate(f);
            return;
        }
        openFile(f);
    }

    private void openFile(File f) {
        if (!f.exists()) { Toast.makeText(this, "הקובץ לא נמצא", Toast.LENGTH_SHORT).show(); return; }
        if (FileUtil.isApk(f)) {
            startActivity(new Intent(this, InstallActivity.class).putExtra(InstallActivity.EXTRA_PATH, f.getAbsolutePath()));
            return;
        }
        if (FileUtil.isZip(f)) {
            String[] opts = {"חלץ לתיקייה \"" + f.getName().replaceFirst("\\.[^.]*$", "") + "\"", "חלץ לתיקייה הנוכחית", "פתח באמצעות אפליקציה אחרת"};
            new AlertDialog.Builder(this).setTitle(f.getName()).setItems(opts, (d, w) -> {
                if (w == 0) extract(f, true); else if (w == 1) extract(f, false); else openWith(f);
            }).show();
            return;
        }
        Uri u = FilesProvider.uriFor(this, f);
        String mime = FileUtil.mime(f);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(u, mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            int t = FileUtil.type(f);
            if (t == FileUtil.T_TEXT || f.length() < 512 * 1024) { openInternal(f, "text"); return; }
            openAsDialog(f);
        } catch (Exception e) {
            Toast.makeText(this, "לא ניתן לפתוח: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void openInternal(File f, String mode) {
        Intent v = new Intent(this, ViewerActivity.class);
        v.setDataAndType(FilesProvider.uriFor(this, f), mode.equals("image") ? "image/*" : "text/plain");
        v.putExtra(ViewerActivity.EXTRA_MODE, mode);
        v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(v);
    }

    private void openAsDialog(File f) {
        String[] opts = {"טקסט (מציג מובנה)", "תמונה (מציג מובנה)", "וידאו", "אודיו", "אחר — בחר אפליקציה"};
        new AlertDialog.Builder(this).setTitle("פתח בתור").setItems(opts, (d, w) -> {
            switch (w) {
                case 0: openInternal(f, "text"); break;
                case 1: openInternal(f, "image"); break;
                case 2: openTyped(f, "video/*"); break;
                case 3: openTyped(f, "audio/*"); break;
                default: openTyped(f, "*/*");
            }
        }).show();
    }

    private void openTyped(File f, String mime) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(FilesProvider.uriFor(this, f), mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { startActivity(Intent.createChooser(i, "פתח באמצעות")); }
        catch (Exception e) { Toast.makeText(this, "לא נמצאה אפליקציה מתאימה", Toast.LENGTH_SHORT).show(); }
    }

    private void openWith(File f) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(FilesProvider.uriFor(this, f), FileUtil.mime(f));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (getPackageManager().queryIntentActivities(i, 0).isEmpty()) { openAsDialog(f); return; }
        startActivity(Intent.createChooser(i, "פתח באמצעות"));
    }

    private void share(List<File> files) {
        List<File> fl = new ArrayList<>();
        for (File f : files) if (f.isFile()) fl.add(f);
        if (fl.isEmpty()) return;
        Intent i;
        if (fl.size() == 1) {
            i = new Intent(Intent.ACTION_SEND);
            Uri u = FilesProvider.uriFor(this, fl.get(0));
            i.setType(FileUtil.mime(fl.get(0)));
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.setClipData(ClipData.newRawUri("", u));
        } else {
            i = new Intent(Intent.ACTION_SEND_MULTIPLE);
            ArrayList<Uri> us = new ArrayList<>();
            ClipData cd = null;
            for (File f : fl) {
                Uri u = FilesProvider.uriFor(this, f);
                us.add(u);
                if (cd == null) cd = ClipData.newRawUri("", u); else cd.addItem(new ClipData.Item(u));
            }
            i.setType("*/*");
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, us);
            i.setClipData(cd);
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "שיתוף"));
    }

    // ---------------------------------------------------------------- back

    @Override
    public void onBackPressed() {
        if (root.getTag() == "perm") { super.onBackPressed(); return; }
        if (selecting) { exitSelection(); return; }
        if (searching) { stopSearch(); return; }
        if (mode == M_LIST) { goHome(); return; }
        if (mode == M_BROWSE) {
            File p = cwd.getParentFile();
            if (!cwd.equals(storageRoot) && p != null && FileUtil.isInside(p, storageRoot)) {
                File old = cwd;
                navigate(p);
                return;
            }
            goHome();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        return super.onKeyDown(keyCode, e);
    }

    // ---------------------------------------------------------------- icons & thumbnails

    private void bindIcon(ImageView iv, File f, int glyphPadDp) {
        int t = FileUtil.type(f);
        String key = f.getAbsolutePath() + "@" + f.lastModified();
        iv.setTag(key);
        Bitmap cached = thumbs.get(key);
        if (cached != null) { setThumb(iv, cached); return; }
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setImageResource(Ui.typeIcon(t));
        iv.setImageTintList(ColorStateList.valueOf(0xFFFFFFFF));
        iv.setBackground(ui.circle(Ui.typeColor(t)));
        int pad = ui.dp(glyphPadDp == 32 ? 22 : 10);
        iv.setPadding(pad, pad, pad, pad);
        if (glyphPadDp == 32) iv.setBackground(ui.round(Ui.typeColor(t), 16));
        if (t != FileUtil.T_IMAGE && t != FileUtil.T_VIDEO && !(t == FileUtil.T_APK && FileUtil.ext(f.getName()).equals("apk")) && t != FileUtil.T_AUDIO) return;
        thumbIo.execute(() -> {
            if (!key.equals(iv.getTag())) return;
            Bitmap bm = null;
            int px = ui.dp(96);
            try {
                if (t == FileUtil.T_IMAGE) {
                    if (Build.VERSION.SDK_INT >= 29) bm = ThumbnailUtils.createImageThumbnail(f, new Size(px, px), null);
                    else {
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inJustDecodeBounds = true;
                        BitmapFactory.decodeFile(f.getPath(), o);
                        int s = 1;
                        while (o.outWidth / s > px * 2 || o.outHeight / s > px * 2) s *= 2;
                        o = new BitmapFactory.Options();
                        o.inSampleSize = s;
                        bm = BitmapFactory.decodeFile(f.getPath(), o);
                    }
                } else if (t == FileUtil.T_VIDEO) {
                    if (Build.VERSION.SDK_INT >= 29) bm = ThumbnailUtils.createVideoThumbnail(f, new Size(px, px), null);
                } else if (t == FileUtil.T_AUDIO) {
                    if (Build.VERSION.SDK_INT >= 29) bm = ThumbnailUtils.createAudioThumbnail(f, new Size(px, px), null);
                } else {
                    PackageManager pm = getPackageManager();
                    PackageInfo pi = pm.getPackageArchiveInfo(f.getAbsolutePath(), 0);
                    if (pi != null && pi.applicationInfo != null) {
                        ApplicationInfo ai = pi.applicationInfo;
                        ai.sourceDir = f.getAbsolutePath();
                        ai.publicSourceDir = f.getAbsolutePath();
                        Drawable d = ai.loadIcon(pm);
                        bm = drawableToBitmap(d, px);
                    }
                }
            } catch (Throwable ignored) {}
            if (bm == null) return;
            final Bitmap fb = bm;
            thumbs.put(key, fb);
            h.post(() -> { if (key.equals(iv.getTag())) setThumb(iv, fb); });
        });
    }

    private void setThumb(ImageView iv, Bitmap bm) {
        iv.setImageTintList(null);
        iv.setPadding(0, 0, 0, 0);
        iv.setBackground(null);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setImageBitmap(bm);
    }

    private static Bitmap drawableToBitmap(Drawable d, int px) {
        if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, px, px);
        d.draw(c);
        return b;
    }

    // ---------------------------------------------------------------- list adapter

    private class Adapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            Holder hd;
            if (cv == null) {
                LinearLayout r = new LinearLayout(MainActivity.this);
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10));
                r.setMinimumHeight(ui.dp(68));
                r.setBackground(ui.rippleOn(null, 0));
                hd = new Holder();
                hd.check = new ImageView(MainActivity.this);
                hd.check.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24));
                clp.setMarginEnd(ui.dp(14));
                r.addView(hd.check, clp);
                FrameLayout iconBox = new FrameLayout(MainActivity.this);
                iconBox.setClipToOutline(true);
                iconBox.setBackground(ui.round(0, 12));
                hd.icon = new ImageView(MainActivity.this);
                iconBox.addView(hd.icon, new FrameLayout.LayoutParams(-1, -1));
                r.addView(iconBox, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
                LinearLayout tx = new LinearLayout(MainActivity.this);
                tx.setOrientation(LinearLayout.VERTICAL);
                tx.setPadding(ui.dp(16), 0, ui.dp(8), 0);
                hd.name = ui.tv("", 16, ui.text, false);
                hd.name.setMaxLines(2);
                hd.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                hd.sub = ui.tv("", 13, ui.sub, false);
                hd.sub.setSingleLine(true);
                hd.sub.setEllipsize(TextUtils.TruncateAt.START);
                tx.addView(hd.name);
                tx.addView(hd.sub);
                r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1));
                hd.right = ui.tv("", 13, ui.sub, false);
                r.addView(hd.right);
                r.setTag(hd);
                cv = r;
            } else hd = (Holder) cv.getTag();

            File f = items.get(pos);
            final File ff = f;
            hd.name.setText(f.getName());
            bindIcon(hd.icon, f, 10);
            if (f.isDirectory()) {
                hd.icon.setBackground(ui.circle(Ui.typeColor(FileUtil.T_FOLDER)));
                String[] k = f.list();
                int n = k == null ? 0 : k.length;
                hd.right.setText(n + (n == 1 ? " פריט" : " פריטים"));
                hd.sub.setText(listShowsPath ? parentPath(f) : FileUtil.date(f.lastModified()));
            } else {
                hd.right.setText("");
                hd.sub.setText(listShowsPath ? FileUtil.size(f.length()) + "  ·  " + parentPath(f)
                        : FileUtil.date(f.lastModified()) + "  ·  " + FileUtil.size(f.length()));
            }
            if (selecting) {
                hd.check.setVisibility(View.VISIBLE);
                boolean s = selected.contains(ff);
                hd.check.setImageResource(R.drawable.ic_check);
                hd.check.setImageTintList(ColorStateList.valueOf(s ? 0xFFFFFFFF : 0));
                android.graphics.drawable.GradientDrawable g = ui.circle(s ? ui.accent : 0);
                if (!s) g.setStroke(ui.dp(2), ui.sub);
                hd.check.setBackground(g);
                hd.right.setVisibility(View.GONE);
            } else {
                hd.check.setVisibility(View.GONE);
                hd.right.setVisibility(View.VISIBLE);
            }
            return cv;
        }
    }

    private String parentPath(File f) {
        String p = f.getParent();
        if (p == null) return "";
        String r = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (p.startsWith(r)) p = "אחסון פנימי" + p.substring(r.length());
        return p;
    }

    private static class Holder {
        ImageView check, icon;
        TextView name, sub, right;
    }
}
