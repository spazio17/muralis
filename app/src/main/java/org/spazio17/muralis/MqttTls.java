/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

final class MqttTls {
    static volatile CertificatePins.Waiting waiting;

    static final String REMOVED = "The broker is refused from the next connection until the broker's"
            + " certificate is trusted again.";

    private MqttTls() {
    }

    static String waitingLine(CertificatePins.Waiting refused) {
        return "The broker's certificate is not trusted: issued to " + refused.issuedTo
                + ", valid until " + refused.validUntil + ", SHA-256 " + refused.fingerprint
                + ". Trust the certificate only if the certificate is your broker's.";
    }

    static String clientLine(String names, long untilMs) {
        return names.isEmpty() ? "None yet"
                : "Client certificate for " + names + ", valid until "
                        + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                                .format(new java.util.Date(untilMs)) + ".";
    }

    static final class Connection {
        final SSLSocketFactory socketFactory;
        final HostnameVerifier hostnameVerifier;

        Connection(SSLSocketFactory socketFactory, HostnameVerifier hostnameVerifier) {
            this.socketFactory = socketFactory;
            this.hostnameVerifier = hostnameVerifier;
        }
    }

    static Connection connection(String host, String pin, CertificateUpload client)
            throws GeneralSecurityException {
        return connection(host, pin, client, refused -> waiting = refused);
    }

    static Connection connection(String host, String pin, CertificateUpload client,
            java.util.function.Consumer<CertificatePins.Waiting> refused)
            throws GeneralSecurityException {
        TrustManagerFactory system = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        system.init((KeyStore) null);
        X509TrustManager android = null;
        for (TrustManager one : system.getTrustManagers()) {
            if (one instanceof X509TrustManager) {
                android = (X509TrustManager) one;
            }
        }
        if (android == null) {
            throw new GeneralSecurityException("no trust manager");
        }
        javax.net.ssl.KeyManager[] keys = null;
        if (client != null) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            try {
                store.load(null, null);
            } catch (java.io.IOException impossible) {
                throw new GeneralSecurityException(impossible);
            }
            char[] none = new char[0];
            store.setKeyEntry("client", client.key, none, client.chain);
            KeyManagerFactory factory = KeyManagerFactory.getInstance(
                    KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, none);
            keys = factory.getKeyManagers();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys, new TrustManager[] {new Trust(android, pin, host, refused)}, null);
        HostnameVerifier names = HttpsURLConnection.getDefaultHostnameVerifier();
        HostnameVerifier verifier = (name, session) -> {
            String leaf = leafFingerprint(session);
            if (!pin.isEmpty() && pin.equals(leaf)) {
                return true;
            }
            if (names.verify(host, session)) {
                return true;
            }
            refused.accept(waitingFor(session, host));
            return false;
        };
        return new Connection(context.getSocketFactory(), verifier);
    }

    private static String leafFingerprint(SSLSession session) {
        try {
            java.security.cert.Certificate[] peer = session.getPeerCertificates();
            return peer.length == 0 ? "" : CertificatePins.fingerprint(peer[0].getEncoded());
        } catch (SSLPeerUnverifiedException | java.security.cert.CertificateEncodingException none) {
            return "";
        }
    }

    private static CertificatePins.Waiting waitingFor(SSLSession session, String host) {
        try {
            java.security.cert.Certificate[] peer = session.getPeerCertificates();
            if (peer.length > 0 && peer[0] instanceof X509Certificate) {
                return describe((X509Certificate) peer[0], host);
            }
        } catch (SSLPeerUnverifiedException none) {
        }
        return null;
    }

    static CertificatePins.Waiting describe(X509Certificate leaf, String host) {
        try {
            return new CertificatePins.Waiting(host, CertificatePins.fingerprint(leaf.getEncoded()),
                    CertificateUpload.names(leaf), new java.text.SimpleDateFormat("yyyy-MM-dd",
                            java.util.Locale.ROOT).format(leaf.getNotAfter()));
        } catch (java.security.cert.CertificateEncodingException unreadable) {
            return null;
        }
    }

    private static final class Trust extends X509ExtendedTrustManager {
        private final X509TrustManager android;
        private final String pin;
        private final String host;
        private final java.util.function.Consumer<CertificatePins.Waiting> refused;

        Trust(X509TrustManager android, String pin, String host,
                java.util.function.Consumer<CertificatePins.Waiting> refused) {
            this.android = android;
            this.pin = pin;
            this.host = host;
            this.refused = refused;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("the server sent no certificate");
            }
            if (!pin.isEmpty() && pin.equals(CertificatePins.fingerprint(chain[0].getEncoded()))) {
                return;
            }
            try {
                android.checkServerTrusted(chain, authType);
            } catch (CertificateException notTrusted) {
                refused.accept(describe(chain[0], host));
                throw notTrusted;
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            checkServerTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            checkServerTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException("a broker connection takes no clients");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return android.getAcceptedIssuers();
        }
    }
}
