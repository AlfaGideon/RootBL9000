package com.rootbl9000.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;

/** Receives PackageInstaller results and opens Android's mandatory user-confirmation screen. */
public class InstallStatusReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;

        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String toolId = intent.getStringExtra(MainActivity.EXTRA_TOOL_ID);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (message == null || message.trim().isEmpty()) message = "";

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation;
            if (Build.VERSION.SDK_INT >= 33) {
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            } else {
                //noinspection deprecation
                confirmation = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirmation);
                } catch (Exception e) {
                    Toast.makeText(context.getApplicationContext(),
                            "Откройте системное уведомление установки и подтвердите действие.",
                            Toast.LENGTH_LONG).show();
                }
            } else {
                Toast.makeText(context.getApplicationContext(),
                        "Android ожидает подтверждения установки приложения.", Toast.LENGTH_LONG).show();
            }
            return;
        }

        MainActivity.publishInstallResult(context, toolId, status, message);
    }
}
