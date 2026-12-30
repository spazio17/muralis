/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Calendar;
import java.util.Date;

/**
 * A key that cannot be read before the first unlock is never replaced by a new one: that would end
 * every membership.
 */
final class FleetIdentity {
    private static final String TAG = "MuralisFleet";
    private static final String KEY_NAME = "fleet_key";
    private static final String CERTIFICATE_NAME = "fleet_certificate";
    private static final int VALID_YEARS = 10;

    final PrivateKey key;
    final X509Certificate certificate;
    final String spki;

    private FleetIdentity(PrivateKey key, X509Certificate certificate) {
        this.key = key;
        this.certificate = certificate;
        this.spki = FleetTls.spkiOf(certificate);
    }

    static FleetIdentity load(Context context) {
        try {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            String storedKey = secrets.getOrNull(KEY_NAME);
            String storedCertificate = secrets.getOrNull(CERTIFICATE_NAME);
            if (storedKey == null || storedCertificate == null) {
                Log.w(TAG, "The fleet key cannot be read right now; the member endpoint waits");
                return null;
            }
            if (storedKey.isEmpty() || storedCertificate.isEmpty()) {
                // Before the first unlock a Keystore may refuse the write, and a key served but not
                // kept would change at the next start.
                android.os.UserManager users = context.getSystemService(android.os.UserManager.class);
                if (users != null && !users.isUserUnlocked()) {
                    Log.i(TAG, "No fleet key before the first unlock; the member endpoint waits");
                    return null;
                }
                KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
                generator.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair pair = generator.generateKeyPair();
                X509Certificate certificate = issue(pair, KioskConfig.load(context).deviceId);
                secrets.put(KEY_NAME,
                        Base64.encodeToString(pair.getPrivate().getEncoded(), Base64.NO_WRAP));
                secrets.put(CERTIFICATE_NAME,
                        Base64.encodeToString(certificate.getEncoded(), Base64.NO_WRAP));
                if (!secrets.has(KEY_NAME) || !secrets.has(CERTIFICATE_NAME)) {
                    Log.w(TAG, "The fleet key could not be kept; a new one is made at the next start");
                }
                FleetIdentity made = new FleetIdentity(pair.getPrivate(), certificate);
                Log.i(TAG, "Created this panel's fleet key " + FleetTls.shortForm(made.spki));
                return made;
            }
            PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(
                    Base64.decode(storedKey, Base64.NO_WRAP)));
            X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(
                            Base64.decode(storedCertificate, Base64.NO_WRAP)));
            return new FleetIdentity(key, certificate);
        } catch (GeneralSecurityException | RuntimeException failure) {
            Log.e(TAG, "This panel's fleet key cannot be used", failure);
            return null;
        }
    }

    /** Nothing checks the dates: {@link FleetTls} judges a peer by its key alone. */
    private static X509Certificate issue(KeyPair pair, String deviceId)
            throws GeneralSecurityException {
        Calendar notBefore = Calendar.getInstance();
        notBefore.add(Calendar.DAY_OF_MONTH, -1);
        Calendar notAfter = Calendar.getInstance();
        notAfter.add(Calendar.YEAR, VALID_YEARS);
        return SelfSignedCertificate.issue(pair, "Muralis fleet " + deviceId,
                new Date(notBefore.getTimeInMillis()), new Date(notAfter.getTimeInMillis()),
                BigInteger.valueOf(System.currentTimeMillis()));
    }
}
