/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;

public final class KioskDeviceAdminReceiver extends DeviceAdminReceiver {
    private static final String TAG = "MuralisAdmin";

    static ComponentName componentName(Context context) {
        return new ComponentName(context, KioskDeviceAdminReceiver.class);
    }

    static boolean isDeviceOwner(Context context) {
        DevicePolicyManager policy = context.getSystemService(DevicePolicyManager.class);
        return policy != null && policy.isDeviceOwnerApp(context.getPackageName());
    }

    /** Android 8 and 9 only: from Android 10 a QR enrolment sends no such broadcast. */
    @Override
    public void onProfileProvisioningComplete(Context context, android.content.Intent intent) {
        KioskConfig.keepProvisionedSettings(context, intent);
    }

    @Override
    public void onEnabled(Context context, android.content.Intent intent) {
        Log.i(TAG, "Muralis device admin enabled");
        KioskConfig.storageContext(context).getSharedPreferences("kiosk_runtime",
                Context.MODE_PRIVATE).edit().putBoolean(KioskService.OPEN_AFTER_SETUP, true).apply();
        // The process was started for the setup's questions, before Muralis was the owner, so
        // MuralisApplication did not start the service.
        try {
            KioskService.start(context);
        } catch (RuntimeException refused) {
            Log.w(TAG, "The service could not start when Muralis became the owner", refused);
        }
        // HOME is not claimed here: before a way out of Muralis is recorded, anything that closes
        // the app at start would leave no way out of the device.
    }

    /**
     * The HOME intent filter alone does not displace the maker's launcher, which is already the
     * user's default. Call only once both escape combinations are recorded.
     */
    static void pinAsHomeActivity(Context context) {
        DevicePolicyManager policy = context.getSystemService(DevicePolicyManager.class);
        if (policy == null || !policy.isDeviceOwnerApp(context.getPackageName())) {
            return;
        }
        IntentFilter home = new IntentFilter(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.addCategory(Intent.CATEGORY_DEFAULT);
        try {
            policy.addPersistentPreferredActivity(componentName(context), home,
                    new ComponentName(context, KioskActivity.class));
            Log.i(TAG, "Muralis pinned as the persistent HOME activity");
        } catch (SecurityException | IllegalArgumentException refused) {
            Log.w(TAG, "Could not pin Muralis as HOME; a reboot will land on the OEM launcher",
                    refused);
        }
    }

    @Override
    public CharSequence onDisableRequested(Context context, android.content.Intent intent) {
        return context.getString(R.string.device_admin_disable_warning);
    }

    @Override
    public void onDisabled(Context context, android.content.Intent intent) {
        Log.w(TAG, "Muralis device admin disabled, kiosk lock-task hardening is now unavailable");
    }

    static final String SETUP_APK = "https://muralis.spazio17.org/download/muralis-latest.apk";

    static String provisioningQr(Context context, org.json.JSONObject extras) {
        String download = BuildConfig.DEBUG ? BuildConfig.SETUP_APK_URL : SETUP_APK;
        String checksum = ownCertificateChecksum(context);
        if (download.isEmpty() || checksum == null) {
            return null;
        }
        try {
            return new org.json.JSONObject()
                    .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME",
                            componentName(context).flattenToShortString())
                    .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION",
                            download)
                    .put("android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM",
                            checksum)
                    .put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", true)
                    .put("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", true)
                    .put("android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE", extras)
                    .toString();
        } catch (org.json.JSONException impossible) {
            return null;
        }
    }

    /** SHA-256, base64url without padding, as the QR wants it. */
    @SuppressWarnings("deprecation")
    static String ownCertificateChecksum(Context context) {
        try {
            android.content.pm.PackageManager packages = context.getPackageManager();
            byte[] certificate;
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.content.pm.SigningInfo signing = packages.getPackageInfo(
                        context.getPackageName(),
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES).signingInfo;
                android.content.pm.Signature[] signers = signing.hasMultipleSigners()
                        ? signing.getApkContentsSigners() : signing.getSigningCertificateHistory();
                // The current key is the last of the history, the one the website's file carries.
                certificate = signers[signers.length - 1].toByteArray();
            } else {
                certificate = packages.getPackageInfo(context.getPackageName(),
                        android.content.pm.PackageManager.GET_SIGNATURES).signatures[0].toByteArray();
            }
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(certificate);
            return android.util.Base64.encodeToString(digest,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING
                            | android.util.Base64.NO_WRAP);
        } catch (android.content.pm.PackageManager.NameNotFoundException
                | java.security.NoSuchAlgorithmException | RuntimeException failure) {
            Log.w(TAG, "The app's signing certificate could not be read", failure);
            return null;
        }
    }
}
