/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * From Android 12 the enrolment fails with "Can't set up device" unless the app answers
 * ACTION_GET_PROVISIONING_MODE and ACTION_ADMIN_POLICY_COMPLIANCE. Android 10 and 11 ask when the
 * app answers both, Android 8 and 9 never.
 */
public final class ProvisioningModeActivity extends Activity {
    private static final String TAG = "MuralisAdmin";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Provisioning.fullyManagedOffered(getIntent().getIntegerArrayListExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES))) {
            Log.i(TAG, "Setup asked for the provisioning mode: fully managed device");
            KioskConfig.storageContext(this).getSharedPreferences("kiosk_runtime", MODE_PRIVATE)
                    .edit().putBoolean(KioskService.COMPLIANCE_DUE, true).commit();
            KioskConfig.keepProvisionedSettings(this, getIntent());
            setResult(RESULT_OK, new Intent().putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE));
        } else {
            Log.w(TAG, "Setup offers no fully managed device, only a work profile: declined");
            setResult(RESULT_CANCELED);
        }
        finish();
    }
}
