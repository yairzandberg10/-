package com.yz.fileexplorer;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Installs .apk, and split bundles .apks / .xapk / .apkm (unencrypted) using the PackageInstaller session API. */
public final class Installer {
    private Installer() {}

    public static void install(Context ctx, File f) throws IOException {
        String e = FileUtil.ext(f.getName());
        if (e.equals("apk")) {
            try (InputStream in = new FileInputStream(f)) {
                installStreams(ctx, new String[]{"base.apk"}, new InputStream[]{in}, new long[]{f.length()});
            }
            return;
        }
        // split bundle (zip containing several .apk files)
        try (ZipFile zf = new ZipFile(f)) {
            java.util.List<ZipEntry> apks = new java.util.ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry z = en.nextElement();
                String n = z.getName().toLowerCase(Locale.ROOT);
                if (!z.isDirectory() && n.endsWith(".apk")) apks.add(z);
            }
            if (apks.isEmpty()) throw new IOException("לא נמצאו קבצי APK בתוך החבילה");
            PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            int id = pi.createSession(params);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                int i = 0;
                for (ZipEntry z : apks) {
                    String name = (i++) + "_" + new File(z.getName()).getName();
                    try (InputStream in = zf.getInputStream(z);
                         OutputStream out = s.openWrite(name, 0, z.getSize() > 0 ? z.getSize() : -1)) {
                        FileUtil.pipe(in, out);
                        s.fsync(out);
                    }
                }
                s.commit(statusSender(ctx, id));
            } catch (IOException | RuntimeException ex) {
                try { pi.abandonSession(id); } catch (Exception ignored) {}
                throw ex;
            }
        }
    }

    public static void installStreams(Context ctx, String[] names, InputStream[] ins, long[] sizes) throws IOException {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            for (int i = 0; i < names.length; i++) {
                try (OutputStream out = s.openWrite(names[i], 0, sizes[i] > 0 ? sizes[i] : -1)) {
                    FileUtil.pipe(ins[i], out);
                    s.fsync(out);
                }
            }
            s.commit(statusSender(ctx, id));
        } catch (IOException | RuntimeException ex) {
            try { pi.abandonSession(id); } catch (Exception ignored) {}
            throw ex;
        }
    }

    private static android.content.IntentSender statusSender(Context ctx, int id) {
        Intent i = new Intent(ctx, InstallReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(ctx, id, i, flags).getIntentSender();
    }

    public static boolean canInstall(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    public static Intent unknownSourcesSettings(Context ctx) {
        return new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:" + ctx.getPackageName()));
    }
}
