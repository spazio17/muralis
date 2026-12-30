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
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * The key is made in software: an old tablet's Keystore signs slowly, and a page of thumbnails
 * opens six connections at once, which then overrun the handshake deadline. The certificate names
 * no address, since a panel's address changes, and lasts ten years, since an expired one would shut
 * everybody out.
 */
final class AdminCertificate {
    private static final String TAG = "MuralisTls";
    private static final String KEY_NAME = "admin_tls_key";
    private static final String CERTIFICATE_NAME = "admin_tls_certificate";
    private static final String RETIRED_KEYSTORE_ALIAS = "muralis-admin-tls";
    private static final String UPLOAD_KEY_NAME = "admin_tls_upload_key";
    private static final String UPLOAD_CHAIN_NAME = "admin_tls_upload_chain";
    private static final String ALIAS = "muralis-admin-tls";
    private static final int VALID_YEARS = 10;

    final SSLSocketFactory socketFactory;
    final String fingerprint;
    final boolean uploaded;
    final String uploadProblem;

    private AdminCertificate(SSLSocketFactory socketFactory, String fingerprint, boolean uploaded,
            String uploadProblem) {
        this.socketFactory = socketFactory;
        this.fingerprint = fingerprint;
        this.uploaded = uploaded;
        this.uploadProblem = uploadProblem;
    }

    boolean secure() {
        return socketFactory != null;
    }

    static AdminCertificate load(Context context) {
        String problem = null;
        if (KioskConfig.CERTIFICATE_UPLOADED.equals(KioskConfig.httpCertificateOf(context))) {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            String chain = secrets.getOrNull(UPLOAD_CHAIN_NAME);
            String key = secrets.getOrNull(UPLOAD_KEY_NAME);
            if (chain == null || key == null) {
                problem = "the certificate cannot be read yet";
            } else if (chain.isEmpty() || key.isEmpty()) {
                problem = "the certificate is no longer kept on this panel; upload the certificate again";
            } else {
                CertificateUpload upload = CertificateUpload.restore(chain, key);
                if (upload == null) {
                    problem = "the file no longer reads as a certificate and key; upload the certificate again";
                } else {
                    try {
                        SSLContext tls = SSLContext.getInstance("TLS");
                        tls.init(new KeyManager[] {new SingleKeyManager(upload.key, upload.chain)},
                                null, null);
                        return new AdminCertificate(tls.getSocketFactory(),
                                TlsPresentation.fingerprint(upload.chain[0].getEncoded()), true,
                                null);
                    } catch (GeneralSecurityException | RuntimeException failure) {
                        Log.e(TAG, "The uploaded certificate cannot be served", failure);
                        problem = "this device cannot serve the certificate";
                    }
                }
            }
            Log.w(TAG, "The uploaded certificate is not served: " + problem
                    + "; serving this panel's own");
        }
        AdminCertificate own = loadOwn(context);
        if (own == null) {
            return new AdminCertificate(null, "", false, problem);
        }
        return problem == null ? own
                : new AdminCertificate(own.socketFactory, own.fingerprint, false, problem);
    }

    private static final Object STORE = new Object();

    static String upload(Context context, String certificateText, String keyText) {
        CertificateUpload.Result read = CertificateUpload.parse(certificateText, keyText);
        if (read.problem != null) {
            return read.problem;
        }
        String chain = read.upload.chainText();
        String key = read.upload.keyText();
        X509Certificate first = read.upload.chain[0];
        synchronized (STORE) {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            String oldChain = secrets.getOrNull(UPLOAD_CHAIN_NAME);
            String oldKey = secrets.getOrNull(UPLOAD_KEY_NAME);
            secrets.put(UPLOAD_CHAIN_NAME, chain);
            secrets.put(UPLOAD_KEY_NAME, key);
            // Read back, not has(): SecretStore leaves the old value in place when it cannot
            // encrypt.
            String keptChain = secrets.getOrNull(UPLOAD_CHAIN_NAME);
            String keptKey = secrets.getOrNull(UPLOAD_KEY_NAME);
            if (!chain.equals(keptChain) || !key.equals(keptKey)) {
                Log.e(TAG, "An uploaded certificate could not be kept");
                if (java.util.Objects.equals(keptChain, oldChain)
                        && java.util.Objects.equals(keptKey, oldKey)) {
                    return oldChain == null || oldChain.isEmpty()
                            ? "this panel could not keep the certificate; try again"
                            : "this panel could not keep the certificate, and the previous one stays; try again";
                }
                forget(context, secrets);
                return "this panel could not keep the certificate; upload the certificate again";
            }
            try {
                List<String> names = CertificateUpload.nameList(first);
                KioskConfig.edit(context)
                        .httpUpload(TlsPresentation.fingerprint(first.getEncoded()), names.get(0),
                                CertificateUpload.names(first), first.getNotAfter().getTime())
                        .httpCertificate(KioskConfig.CERTIFICATE_UPLOADED)
                        .apply();
            } catch (java.security.cert.CertificateEncodingException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        Log.i(TAG, "Kept an uploaded certificate for " + CertificateUpload.names(first));
        return null;
    }

    static String removeUpload(Context context, String expectedSha256) {
        synchronized (STORE) {
            String kept = KioskConfig.certificateFacts(context).httpUploadSha256;
            if (kept.isEmpty()) {
                return "no certificate is uploaded";
            }
            if (expectedSha256 != null && !expectedSha256.trim().isEmpty()
                    && !hex(expectedSha256).equals(hex(kept))) {
                return "the uploaded certificate was replaced since this was asked; nothing was "
                        + "deleted";
            }
            forget(context, new SecretStore(KioskConfig.storageContext(context)));
        }
        Log.i(TAG, "Removed the uploaded certificate");
        return null;
    }

    private static String hex(String fingerprint) {
        return fingerprint.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(java.util.Locale.ROOT);
    }

    private static void forget(Context context, SecretStore secrets) {
        secrets.clear(UPLOAD_CHAIN_NAME);
        secrets.clear(UPLOAD_KEY_NAME);
        KioskConfig.edit(context)
                .httpUpload("", "", "", 0)
                .httpCertificate(KioskConfig.CERTIFICATE_OWN)
                .apply();
    }


    static final String FINGERPRINT_SENTENCE = "SHA-256 fingerprint, to compare with your"
            + " browser's:";

    static final String CLOSED_WITHOUT_TLS_SENTENCE = "Closed: this panel cannot use the "
            + "certificate right now, and the web admin never takes the password unencrypted. "
            + "After a restart the web admin opens once the device has been unlocked.";

    static String notServedSentence(String problem, boolean ownServed) {
        return "The uploaded certificate is not served: " + problem + "."
                + (ownServed ? " This panel's own is." : "");
    }

    static final String NOTHING_UPLOADED = "Nothing is uploaded yet.";

    static final String NOTHING_UPLOADED_HERE =
            "Nothing is uploaded yet; certificates are uploaded on the web admin.";

    static final String DELETE_CONSEQUENCE =
            "The key goes too, and the web admin serves this panel's own certificate again.";

    static String uploadLine(KioskConfig config, long nowMs) {
        return config.httpUploadSha256.isEmpty() ? "None yet"
                : config.httpUploadNames + " · "
                        + CertificateUpload.validity(config.httpUploadUntil, nowMs);
    }

    static boolean uploadExpired(KioskConfig config, long nowMs) {
        return !config.httpUploadSha256.isEmpty()
                && CertificateUpload.expired(config.httpUploadUntil, nowMs);
    }

    static String mainName(KioskConfig config) {
        if (!config.httpUploadName.trim().isEmpty()) {
            return config.httpUploadName;
        }
        String shown = config.httpUploadNames;
        int comma = shown.indexOf(", ");
        String first = (comma < 0 ? shown : shown.substring(0, comma)).trim();
        return first.isEmpty() ? "uploaded certificate" : first;
    }

    static String stateKey(KioskConfig facts) {
        return facts.httpCertificate + "|" + facts.httpUploadSha256 + "|"
                + KioskRuntimeState.httpAdminListening() + "|" + KioskRuntimeState.httpAdminSecure()
                + "|" + KioskRuntimeState.httpAdminCertificate() + "|"
                + KioskRuntimeState.httpAdminCertificateProblem();
    }

    /**
     * A new key is made only when nothing is stored anywhere, never over an unreadable one, or the
     * fingerprint a person wrote down would be lost.
     */
    private static AdminCertificate loadOwn(Context context) {
        try {
            SecretStore secrets = new SecretStore(KioskConfig.storageContext(context));
            if (!secrets.has(KEY_NAME) && !adoptCredentialStoredKey(context, secrets)
                    && !isUserUnlocked(context)) {
                Log.i(TAG, "No TLS key readable before the first unlock; web admin closed until then");
                return null;
            }
            String storedKey = secrets.getOrNull(KEY_NAME);
            String storedCertificate = secrets.getOrNull(CERTIFICATE_NAME);
            if (storedKey == null || storedCertificate == null) {
                Log.e(TAG, "The web admin's TLS key cannot be read right now; web admin closed");
                return null;
            }
            PrivateKey key;
            X509Certificate certificate;
            if (storedKey.isEmpty() || storedCertificate.isEmpty()) {
                KeyPair pair = generate();
                certificate = issue(pair, KioskConfig.load(context).deviceId);
                key = pair.getPrivate();
                secrets.put(KEY_NAME, Base64.encodeToString(key.getEncoded(), Base64.NO_WRAP));
                secrets.put(CERTIFICATE_NAME,
                        Base64.encodeToString(certificate.getEncoded(), Base64.NO_WRAP));
                if (!secrets.has(KEY_NAME) || !secrets.has(CERTIFICATE_NAME)) {
                    Log.w(TAG, "The web admin's TLS certificate could not be kept; "
                            + "a new one is made at the next start");
                }
                retireKeystoreKey();
                Log.i(TAG, "Created the web admin's TLS certificate");
            } else {
                key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(
                        Base64.decode(storedKey, Base64.NO_WRAP)));
                certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(
                                Base64.decode(storedCertificate, Base64.NO_WRAP)));
            }
            // The default key manager would want a KeyStore.
            X509Certificate[] chain = {certificate};
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(new KeyManager[] {new SingleKeyManager(key, chain)}, null, null);
            return new AdminCertificate(tls.getSocketFactory(),
                    TlsPresentation.fingerprint(certificate.getEncoded()), false, null);
        } catch (GeneralSecurityException | RuntimeException failure) {
            Log.e(TAG, "This device cannot serve HTTPS; the web admin stays closed", failure);
            return null;
        }
    }

    private static final class SingleKeyManager extends X509ExtendedKeyManager {
        private final PrivateKey key;
        private final X509Certificate[] chain;

        SingleKeyManager(PrivateKey key, X509Certificate[] chain) {
            this.key = key;
            this.chain = chain;
        }

        @Override public String chooseServerAlias(String keyType, java.security.Principal[] issuers, java.net.Socket socket) { return ALIAS; }
        @Override public String chooseEngineServerAlias(String keyType, java.security.Principal[] issuers, javax.net.ssl.SSLEngine engine) { return ALIAS; }
        @Override public String[] getServerAliases(String keyType, java.security.Principal[] issuers) { return new String[] {ALIAS}; }
        @Override public X509Certificate[] getCertificateChain(String alias) { return ALIAS.equals(alias) ? chain.clone() : null; }
        @Override public PrivateKey getPrivateKey(String alias) { return ALIAS.equals(alias) ? key : null; }
        @Override public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, java.net.Socket socket) { return null; }
        @Override public String[] getClientAliases(String keyType, java.security.Principal[] issuers) { return null; }
    }

    private static boolean adoptCredentialStoredKey(Context context, SecretStore target) {
        if (!isUserUnlocked(context)) {
            return false;
        }
        try {
            // Credential-encrypted on purpose: the one place an older version kept it.
            SecretStore old = new SecretStore(context);
            String key = old.getOrNull(KEY_NAME);
            String certificate = old.getOrNull(CERTIFICATE_NAME);
            if (key == null || certificate == null || key.isEmpty() || certificate.isEmpty()) {
                return false;
            }
            target.put(KEY_NAME, key);
            target.put(CERTIFICATE_NAME, certificate);
            if (!target.has(KEY_NAME) || !target.has(CERTIFICATE_NAME)) {
                return false;
            }
            old.clear(KEY_NAME);
            old.clear(CERTIFICATE_NAME);
            Log.i(TAG, "Moved the web admin's TLS key to device-protected storage");
            return true;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static boolean isUserUnlocked(Context context) {
        android.os.UserManager users = context.getSystemService(android.os.UserManager.class);
        return users == null || users.isUserUnlocked();
    }

    private static KeyPair generate() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static X509Certificate issue(KeyPair pair, String deviceId)
            throws GeneralSecurityException {
        Calendar notBefore = Calendar.getInstance();
        notBefore.add(Calendar.DAY_OF_MONTH, -1);
        Calendar notAfter = Calendar.getInstance();
        notAfter.add(Calendar.YEAR, VALID_YEARS);
        return SelfSignedCertificate.issue(pair, "Muralis " + deviceId,
                new Date(notBefore.getTimeInMillis()), new Date(notAfter.getTimeInMillis()),
                BigInteger.valueOf(System.currentTimeMillis()));
    }

    private static void retireKeystoreKey() {
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            if (keyStore.containsAlias(RETIRED_KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(RETIRED_KEYSTORE_ALIAS);
                Log.i(TAG, "Removed the Keystore TLS key of the earlier design");
            }
        } catch (GeneralSecurityException | java.io.IOException | RuntimeException ignored) {
        }
    }
}
