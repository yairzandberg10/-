package com.yz.fileexplorer;

import android.webkit.MimeTypeMap;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class FileUtil {
    private FileUtil() {}

    public static final int T_FOLDER = 0, T_IMAGE = 1, T_VIDEO = 2, T_AUDIO = 3, T_DOC = 4, T_APK = 5,
            T_ARCHIVE = 6, T_FILE = 7, T_PDF = 8, T_TEXT = 9;

    public static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isApk(File f) {
        String e = ext(f.getName());
        return e.equals("apk") || e.equals("apks") || e.equals("xapk") || e.equals("apkm");
    }

    public static boolean isZip(File f) {
        String e = ext(f.getName());
        return e.equals("zip");
    }

    public static int type(File f) {
        if (f.isDirectory()) return T_FOLDER;
        return typeOfName(f.getName());
    }

    public static int typeOfName(String name) {
        switch (ext(name)) {
            case "jpg": case "jpeg": case "png": case "gif": case "webp": case "bmp": case "heic": case "heif": case "dng": case "svg": case "ico":
                return T_IMAGE;
            case "mp4": case "mkv": case "avi": case "mov": case "3gp": case "webm": case "m4v": case "ts": case "wmv": case "flv": case "mpg": case "mpeg":
                return T_VIDEO;
            case "mp3": case "wav": case "ogg": case "m4a": case "aac": case "flac": case "opus": case "amr": case "mid": case "midi": case "wma": case "3ga": case "m4b":
                return T_AUDIO;
            case "pdf":
                return T_PDF;
            case "txt": case "log": case "md": case "json": case "xml": case "csv": case "ini": case "conf": case "cfg": case "yml": case "yaml":
            case "java": case "kt": case "py": case "js": case "html": case "htm": case "css": case "sh": case "c": case "cpp": case "h": case "srt": case "vtt": case "prop": case "properties":
                return T_TEXT;
            case "doc": case "docx": case "xls": case "xlsx": case "ppt": case "pptx": case "rtf": case "odt": case "ods": case "odp": case "hwp": case "epub":
                return T_DOC;
            case "apk": case "apks": case "xapk": case "apkm":
                return T_APK;
            case "zip": case "rar": case "7z": case "tar": case "gz": case "bz2": case "xz": case "tgz": case "zst": case "obb":
                return T_ARCHIVE;
        }
        return T_FILE;
    }

    public static String mime(File f) {
        String e = ext(f.getName());
        if (e.equals("apk")) return "application/vnd.android.package-archive";
        if (e.equals("apks") || e.equals("xapk") || e.equals("apkm")) return "application/zip";
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e);
        if (m != null) return m;
        switch (typeOfName(f.getName())) {
            case T_TEXT: return "text/plain";
            case T_IMAGE: return "image/*";
            case T_VIDEO: return "video/*";
            case T_AUDIO: return "audio/*";
        }
        return "application/octet-stream";
    }

    public static String size(long b) {
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        do { v /= 1024; i++; } while (v >= 1024 && i < u.length - 1);
        return String.format(Locale.US, v >= 100 ? "%.0f %s" : "%.2f %s", v, u[i]);
    }

    public static String date(long t) {
        return new SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()).format(new Date(t));
    }

    public static long dirSize(File f) {
        if (!f.isDirectory()) return f.length();
        long s = 0;
        File[] k = f.listFiles();
        if (k != null) for (File c : k) s += dirSize(c);
        return s;
    }

    public static int[] countDir(File f) { // files, folders
        int[] r = new int[2];
        File[] k = f.listFiles();
        if (k != null) for (File c : k) {
            if (c.isDirectory()) { r[1]++; int[] s = countDir(c); r[0] += s[0]; r[1] += s[1]; }
            else r[0]++;
        }
        return r;
    }

    /** Returns a name that doesn't exist yet in dir, e.g. "a (1).txt". */
    public static File uniqueTarget(File dir, String name) {
        File t = new File(dir, name);
        if (!t.exists()) return t;
        String base = name, ex = "";
        int i = name.lastIndexOf('.');
        if (i > 0) { base = name.substring(0, i); ex = name.substring(i); }
        for (int n = 1; ; n++) {
            t = new File(dir, base + " (" + n + ")" + ex);
            if (!t.exists()) return t;
        }
    }

    public static void copy(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (isInside(dst, src)) throw new IOException("לא ניתן להעתיק תיקייה לתוך עצמה");
            if (!dst.exists() && !dst.mkdirs()) throw new IOException("לא ניתן ליצור " + dst);
            File[] k = src.listFiles();
            if (k != null) for (File c : k) copy(c, new File(dst, c.getName()));
        } else {
            try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                pipe(in, out);
            }
            dst.setLastModified(src.lastModified());
        }
    }

    public static void move(File src, File dst) throws IOException {
        if (isInside(dst, src)) throw new IOException("לא ניתן להעביר תיקייה לתוך עצמה");
        if (src.renameTo(dst)) return;
        copy(src, dst);
        if (!delete(src)) throw new IOException("ההעתקה הצליחה אך המקור לא נמחק");
    }

    public static boolean isInside(File child, File parent) {
        try {
            String c = child.getCanonicalPath(), p = parent.getCanonicalPath();
            return c.equals(p) || c.startsWith(p + File.separator);
        } catch (IOException e) { return false; }
    }

    public static boolean delete(File f) {
        if (f.isDirectory() && !isSymlink(f)) {
            File[] k = f.listFiles();
            if (k != null) for (File c : k) delete(c);
        }
        return f.delete() || !f.exists();
    }

    static boolean isSymlink(File f) {
        try { return !f.getCanonicalFile().equals(f.getAbsoluteFile()); } catch (IOException e) { return false; }
    }

    public static void pipe(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[256 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    public static int unzip(File zip, File destDir) throws IOException {
        int count = 0;
        String canonDest = destDir.getCanonicalPath() + File.separator;
        try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                File out = new File(destDir, e.getName());
                if (!(out.getCanonicalPath() + (e.isDirectory() ? File.separator : "")).startsWith(canonDest))
                    throw new IOException("נתיב לא חוקי בארכיון: " + e.getName());
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File p = out.getParentFile();
                if (p != null) p.mkdirs();
                try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out))) { pipe(zin, o); }
                if (e.getTime() > 0) out.setLastModified(e.getTime());
                count++;
            }
        }
        return count;
    }

    public static void zip(File[] files, File out) throws IOException {
        try (ZipOutputStream zo = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            for (File f : files) addZip(zo, f, f.getName());
        }
    }

    private static void addZip(ZipOutputStream zo, File f, String path) throws IOException {
        if (f.isDirectory()) {
            zo.putNextEntry(new ZipEntry(path + "/"));
            zo.closeEntry();
            File[] k = f.listFiles();
            if (k != null) for (File c : k) addZip(zo, c, path + "/" + c.getName());
        } else {
            ZipEntry e = new ZipEntry(path);
            e.setTime(f.lastModified());
            zo.putNextEntry(e);
            try (InputStream in = new FileInputStream(f)) { pipe(in, zo); }
            zo.closeEntry();
        }
    }
}
