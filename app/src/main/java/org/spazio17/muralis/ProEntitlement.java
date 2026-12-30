/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.util.Log;

/**
 * Google Play's answer is the truth; the stored copy only bridges the times Play cannot be asked,
 * and is verified against Play's signature on every read.
 */
final class ProEntitlement {

    private static final String TAG = "ProEntitlement";

    /** Verbatim, because the signature is over exactly these bytes. */
    private static final String PURCHASE_JSON = "pro_purchase_json";
    private static final String PURCHASE_SIGNATURE = "pro_purchase_signature";

    /** Volatile is enough: a stale read costs one extra verification. */
    private static volatile Boolean cachedAnswer;

    private ProEntitlement() {
    }

    static String overrideDetail() {
        if (!BuildConfig.DEBUG || BuildConfig.PRO_OVERRIDE.isEmpty()) {
            return null;
        }
        return "on".equals(BuildConfig.PRO_OVERRIDE)
                ? "Forced on by this test build. Google Play was not asked."
                : "Forced off by this test build. Google Play was not asked.";
    }

    static boolean isActive(Context context) {
        // BuildConfig.DEBUG is a compile-time constant, so R8 removes this block from a release
        // build.
        if (BuildConfig.DEBUG && !BuildConfig.PRO_OVERRIDE.isEmpty()) {
            boolean forced = "on".equals(BuildConfig.PRO_OVERRIDE);
            Log.w(TAG, "Pro is forced " + (forced ? "ON" : "OFF")
                    + " by MURALIS_PRO_OVERRIDE; this is a debug build");
            return forced;
        }
        Boolean known = cachedAnswer;
        if (known != null) {
            return known;
        }
        boolean active = verifyStored(context);
        // Before the first unlock the keystore cannot decrypt, so "no" is no finding yet; keeping
        // it would hold Pro off until the process restarts.
        if (active || isUserUnlocked(context)) {
            cachedAnswer = active;
        }
        return active;
    }

    private static boolean isUserUnlocked(Context context) {
        android.os.UserManager users = context.getSystemService(android.os.UserManager.class);
        return users != null && users.isUserUnlocked();
    }

    static boolean record(Context context, String originalJson, String signature) {
        if (!PurchaseSignature.verify(BuildConfig.LICENSE_KEY, originalJson, signature)) {
            Log.w(TAG, BuildConfig.LICENSE_KEY.isEmpty()
                    ? "No licensing key in this build, so a purchase cannot be verified"
                    : "A purchase failed signature verification and was not stored");
            return isActive(context);
        }
        SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
        secrets.put(PURCHASE_JSON, originalJson);
        secrets.put(PURCHASE_SIGNATURE, signature);
        cachedAnswer = Boolean.TRUE;
        Log.i(TAG, "Muralis Pro verified and stored for this device");
        return true;
    }

    private static boolean verifyStored(Context context) {
        SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
        String json = secrets.getOrNull(PURCHASE_JSON);
        String signature = secrets.getOrNull(PURCHASE_SIGNATURE);
        if (json == null || signature == null || json.isEmpty() || signature.isEmpty()) {
            return false;
        }
        boolean verified = PurchaseSignature.verify(BuildConfig.LICENSE_KEY, json, signature);
        if (!verified) {
            // Kept, not deleted: the likeliest cause is a build without the licensing key, and the
            // purchase is still good.
            Log.w(TAG, "A stored purchase did not verify in this build; Pro stays off here");
        }
        return verified;
    }

    static void drop(Context context, String why) {
        SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
        if (secrets.has(PURCHASE_JSON) || secrets.has(PURCHASE_SIGNATURE)) {
            secrets.clear(PURCHASE_JSON);
            secrets.clear(PURCHASE_SIGNATURE);
            Log.w(TAG, "Muralis Pro is off on this panel: " + why);
        }
        cachedAnswer = Boolean.FALSE;
    }

    /** Whatever a debug override says: a forced answer is no purchase to lease to the fleet. */
    static boolean verifiedHere(Context context) {
        return verifyStored(context);
    }

    static String[] verifiedPurchase(Context context) {
        if (!verifyStored(context)) {
            return null;
        }
        SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
        return new String[] {secrets.getOrNull(PURCHASE_JSON), secrets.getOrNull(PURCHASE_SIGNATURE)};
    }

    static void invalidate() {
        cachedAnswer = null;
    }
}
