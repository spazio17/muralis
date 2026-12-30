/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

/**
 * Required from Android 12, with ProvisioningModeActivity. The setup wizard steps back on anything
 * but OK, so the answer is set before anything else.
 */
public final class PolicyComplianceActivity extends Activity {
    private static final String TAG = "MuralisAdmin";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        KioskConfig.keepProvisionedSettings(this, getIntent());
        setResult(RESULT_OK);
        finish();
        KioskConfig.storageContext(this).getSharedPreferences("kiosk_runtime", MODE_PRIVATE)
                .edit().remove(KioskService.COMPLIANCE_DUE).commit();
        KioskService.reloadConfiguration(this);
        Log.i(TAG, "Setup asked for policy compliance: the QR's settings kept, the rest waits for"
                + " the first start");
    }
}
