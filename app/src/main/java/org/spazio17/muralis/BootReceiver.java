/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;
import android.provider.Settings;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        android.app.admin.DevicePolicyManager policy =
                context.getSystemService(android.app.admin.DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(context.getPackageName())) {
            return;
        }
        KioskService.start(context);
        if (deviceReadyForDashboard(context)) {
            context.startActivity(new Intent(context, KioskActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    /** Only DEVICE_PROVISIONED is asked: USER_SETUP_COMPLETE is not in the public SDK. */
    static boolean deviceReadyForDashboard(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        boolean provisioned = Settings.Global.getInt(context.getContentResolver(),
                Settings.Global.DEVICE_PROVISIONED, 0) == 1;
        return users != null && users.isUserUnlocked() && provisioned;
    }
}
