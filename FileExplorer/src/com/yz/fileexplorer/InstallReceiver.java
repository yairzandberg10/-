package com.yz.fileexplorer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

public class InstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { ctx.startActivity(confirm); } catch (Exception e) {
                        Toast.makeText(ctx, "לא ניתן לפתוח את חלון האישור: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                Toast.makeText(ctx, "האפליקציה הותקנה בהצלחה ✓", Toast.LENGTH_LONG).show();
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                Toast.makeText(ctx, "ההתקנה בוטלה", Toast.LENGTH_SHORT).show();
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                Toast.makeText(ctx, "ההתקנה נכשלה: קיימת גרסה עם חתימה שונה. הסר את הגרסה הקיימת ונסה שוב.", Toast.LENGTH_LONG).show();
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                Toast.makeText(ctx, "ההתקנה נכשלה: האפליקציה אינה תואמת למכשיר", Toast.LENGTH_LONG).show();
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                Toast.makeText(ctx, "ההתקנה נכשלה: אין מספיק מקום אחסון", Toast.LENGTH_LONG).show();
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                Toast.makeText(ctx, "ההתקנה נכשלה: קובץ APK לא תקין" + (msg != null ? "\n" + msg : ""), Toast.LENGTH_LONG).show();
                break;
            default:
                Toast.makeText(ctx, "ההתקנה נכשלה" + (msg != null ? ": " + msg : ""), Toast.LENGTH_LONG).show();
        }
    }
}
