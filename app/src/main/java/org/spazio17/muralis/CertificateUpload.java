/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The platform's key factory reads only PKCS#8, so the traditional shapes are wrapped here. CA:TRUE
 * alone is not refused: openssl req -x509 makes that by default, and browsers let a person past it.
 */
final class CertificateUpload {
    static final int MAX_CERTIFICATES = 8;
    /** The longest a DNS name can be. */
    static final int MAX_NAME_LENGTH = 253;

    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
    private static final String ANY_USAGE = "2.5.29.37.0";
    private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";
    /** The AlgorithmIdentifier of an RSA key, rsaEncryption with NULL parameters. */
    private static final byte[] RSA_ALGORITHM = {
        0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01,
        0x01, 0x01, 0x05, 0x00};
    private static final String REMOVE_PASSPHRASE =
            "the private key is protected by a passphrase, and a panel has nowhere to type one "
                    + "when the panel starts; save the key without one with openssl pkey -in key.pem "
                    + "-out key-open.pem";

    final X509Certificate[] chain;
    final PrivateKey key;

    private CertificateUpload(X509Certificate[] chain, PrivateKey key) {
        this.chain = chain;
        this.key = key;
    }

    static final class Result {
        final CertificateUpload upload;
        final String problem;

        private Result(CertificateUpload upload, String problem) {
            this.upload = upload;
            this.problem = problem;
        }
    }

    private static Result refused(String problem) {
        return new Result(null, problem);
    }

    static Result parse(String certificateText, String keyText) {
        return parse(certificateText, keyText, true);
    }

    static Result parseClient(String certificateText, String keyText) {
        return parse(certificateText, keyText, false);
    }

    private static Result parse(String certificateText, String keyText, boolean server) {
        String all = (certificateText == null ? "" : certificateText) + "\n"
                + (keyText == null ? "" : keyText);
        List<byte[]> certificateDers = new ArrayList<>();
        List<String> keyLabels = new ArrayList<>();
        List<byte[]> keyDers = new ArrayList<>();
        boolean request = false;
        Matcher block = PEM.matcher(all);
        while (block.find()) {
            String label = block.group(1);
            String body = block.group(2);
            switch (label) {
                case "CERTIFICATE":
                    byte[] der = decode(body);
                    if (der == null) {
                        return refused("a certificate in the file cannot be read");
                    }
                    if (!holds(certificateDers, der)) {
                        certificateDers.add(der);
                    }
                    break;
                case "ENCRYPTED PRIVATE KEY":
                    return refused(REMOVE_PASSPHRASE);
                case "PRIVATE KEY":
                case "EC PRIVATE KEY":
                case "RSA PRIVATE KEY":
                    // The traditional shapes carry their encryption as headers in the block.
                    if (body.contains("Proc-Type:") || body.contains("DEK-Info:")) {
                        return refused(REMOVE_PASSPHRASE);
                    }
                    byte[] keyDer = decode(body);
                    if (keyDer == null) {
                        return refused("the private key cannot be read");
                    }
                    if (!holds(keyDers, keyDer)) {
                        keyLabels.add(label);
                        keyDers.add(keyDer);
                    }
                    break;
                case "CERTIFICATE REQUEST":
                case "NEW CERTIFICATE REQUEST":
                    request = true;
                    break;
                default:
                    break;
            }
        }
        if (certificateDers.isEmpty()) {
            if (all.trim().isEmpty()) {
                return refused("no certificate was chosen");
            }
            return refused(request
                    ? "that is a certificate request; upload the certificate the authority "
                            + "sent back for the request"
                    : "no certificate was found; a certificate file begins with "
                            + "-----BEGIN CERTIFICATE-----");
        }
        if (certificateDers.size() > MAX_CERTIFICATES) {
            return refused("more than " + MAX_CERTIFICATES + " certificates were given");
        }
        if (keyDers.isEmpty()) {
            return refused("no private key was found; a key file begins with "
                    + "-----BEGIN PRIVATE KEY-----");
        }
        if (keyDers.size() > 1) {
            return refused("more than one private key was given");
        }

        List<X509Certificate> certificates = new ArrayList<>();
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            for (byte[] der : certificateDers) {
                certificates.add((X509Certificate) factory.generateCertificate(
                        new ByteArrayInputStream(der)));
            }
        } catch (CertificateException | RuntimeException unreadable) {
            return refused("a certificate in the file cannot be read");
        }
        X509Certificate first = certificates.get(0);
        String algorithm = first.getPublicKey().getAlgorithm();
        if (!algorithm.equals("EC") && !algorithm.equals("RSA")) {
            return refused("the certificate's key is " + algorithm
                    + "; the web admin serves RSA and EC keys");
        }

        boolean anyEc = false;
        for (X509Certificate certificate : certificates) {
            anyEc |= certificate.getPublicKey().getAlgorithm().equals("EC");
        }
        if (keyLabels.get(0).equals("EC PRIVATE KEY") && !anyEc) {
            return refused("the private key does not belong to the certificate");
        }
        PrivateKey key = readKey(keyLabels.get(0), keyDers.get(0), certificates);
        if (key == null) {
            return refused("the private key cannot be read");
        }
        int owner = -1;
        for (int index = 0; index < certificates.size() && owner < 0; index++) {
            if (belongsTo(key, certificates.get(index))) {
                owner = index;
            }
        }
        if (owner > 0) {
            return refused("the private key belongs to another certificate in the file; the "
                    + "server's own certificate has to come first");
        }
        if (owner < 0) {
            return refused("the private key does not belong to the certificate");
        }
        String usage = server ? serverUsageProblem(first) : clientUsageProblem(first);
        if (usage != null) {
            return refused(usage);
        }
        for (String name : server ? nameList(first) : java.util.Collections.<String>emptyList()) {
            if (name.length() > MAX_NAME_LENGTH) {
                return refused("a name in the certificate is longer than " + MAX_NAME_LENGTH
                        + " characters, which no browser matches to an address");
            }
        }
        List<X509Certificate> served = new ArrayList<>();
        served.add(first);
        for (int index = 1; index < certificates.size(); index++) {
            X509Certificate next = certificates.get(index);
            if (!next.getSubjectX500Principal().equals(next.getIssuerX500Principal())) {
                served.add(next);
            }
        }
        return new Result(new CertificateUpload(served.toArray(new X509Certificate[0]), key),
                null);
    }

    String chainText() {
        StringBuilder text = new StringBuilder();
        try {
            for (X509Certificate certificate : chain) {
                if (text.length() > 0) {
                    text.append(',');
                }
                text.append(Base64.getEncoder().encodeToString(certificate.getEncoded()));
            }
        } catch (CertificateException impossible) {
            throw new IllegalStateException(impossible);
        }
        return text.toString();
    }

    String keyText() {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    static CertificateUpload restore(String chainText, String keyText) {
        if (chainText == null || chainText.isEmpty() || keyText == null || keyText.isEmpty()) {
            return null;
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            List<X509Certificate> chain = new ArrayList<>();
            for (String der : chainText.split(",")) {
                chain.add((X509Certificate) factory.generateCertificate(
                        new ByteArrayInputStream(Base64.getDecoder().decode(der))));
            }
            PrivateKey key = KeyFactory.getInstance(chain.get(0).getPublicKey().getAlgorithm())
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyText)));
            if (!belongsTo(key, chain.get(0))) {
                return null;
            }
            return new CertificateUpload(chain.toArray(new X509Certificate[0]), key);
        } catch (GeneralSecurityException | RuntimeException unreadable) {
            return null;
        }
    }

    static final int NAMES_SHOWN = 3;

    /**
     * Control characters are taken out, since a line break in a name would forge a line in the log.
     */
    static List<String> nameList(X509Certificate certificate) {
        List<String> names = new ArrayList<>();
        try {
            Collection<List<?>> alternatives = certificate.getSubjectAlternativeNames();
            if (alternatives != null) {
                for (List<?> entry : alternatives) {
                    Object type = entry.get(0);
                    if ((Integer.valueOf(2).equals(type) || Integer.valueOf(7).equals(type))
                            && entry.get(1) instanceof String) {
                        names.add(cleanName((String) entry.get(1)));
                    }
                }
            }
        } catch (CertificateParsingException unreadable) {
        }
        if (names.isEmpty()) {
            names.add(cleanName(commonName(certificate.getSubjectX500Principal()
                    .getName(javax.security.auth.x500.X500Principal.RFC2253))));
        }
        return names;
    }

    static String names(X509Certificate certificate) {
        List<String> names = nameList(certificate);
        if (names.size() <= NAMES_SHOWN) {
            return String.join(", ", names);
        }
        return String.join(", ", names.subList(0, NAMES_SHOWN)) + ", and "
                + (names.size() - NAMES_SHOWN) + " more";
    }

    static String cleanName(String name) {
        return name.replaceAll("\\p{Cntrl}", "");
    }

    /** Android lacks javax.naming, which parses these. */
    static String commonName(String rfc2253) {
        int at = 0;
        while (at < rfc2253.length()) {
            int equals = rfc2253.indexOf('=', at);
            if (equals < 0) {
                break;
            }
            String type = rfc2253.substring(at, equals).trim();
            StringBuilder value = new StringBuilder();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int index = equals + 1;
            while (index < rfc2253.length()) {
                char c = rfc2253.charAt(index);
                if (c == '\\' && index + 1 < rfc2253.length()) {
                    char next = rfc2253.charAt(index + 1);
                    if (index + 2 < rfc2253.length() && Character.digit(next, 16) >= 0
                            && Character.digit(rfc2253.charAt(index + 2), 16) >= 0) {
                        bytes.write(Integer.parseInt(rfc2253.substring(index + 1, index + 3), 16));
                        index += 3;
                        continue;
                    }
                    flush(bytes, value);
                    value.append(next);
                    index += 2;
                    continue;
                }
                if (c == ',' || c == '+') {
                    break;
                }
                flush(bytes, value);
                value.append(c);
                index++;
            }
            flush(bytes, value);
            if (type.equalsIgnoreCase("CN")) {
                return value.toString();
            }
            at = index + 1;
        }
        return rfc2253;
    }

    private static void flush(ByteArrayOutputStream bytes, StringBuilder value) {
        if (bytes.size() > 0) {
            value.append(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            bytes.reset();
        }
    }

    static String validity(long notAfterMs, long nowMs) {
        String day = new SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(new Date(notAfterMs))
                .replace(' ', '\u00a0');
        return (expired(notAfterMs, nowMs) ? "expired on\u00a0" : "until\u00a0") + day;
    }

    static boolean expired(long notAfterMs, long nowMs) {
        return nowMs > notAfterMs;
    }

    private static String serverUsageProblem(X509Certificate certificate) {
        try {
            List<String> extended = certificate.getExtendedKeyUsage();
            if (extended != null && !extended.contains(SERVER_AUTH)
                    && !extended.contains(ANY_USAGE)) {
                return "the certificate is not one for a server (the extended key usage has no "
                        + "serverAuth), and no browser accepts such a certificate from a server";
            }
        } catch (CertificateParsingException unreadable) {
            return "a certificate in the file cannot be read";
        }
        boolean[] usage = certificate.getKeyUsage();
        if (usage != null && !usage[0]) {
            return "the certificate's key usage has no digitalSignature, and no browser accepts "
                    + "such a certificate from a server";
        }
        return null;
    }

    private static String clientUsageProblem(X509Certificate certificate) {
        try {
            List<String> extended = certificate.getExtendedKeyUsage();
            if (extended != null && !extended.contains(CLIENT_AUTH)
                    && !extended.contains(ANY_USAGE)) {
                return "the certificate is not one for a client (the extended key usage has no "
                        + "clientAuth), and a broker does not accept such a certificate from a client";
            }
        } catch (CertificateParsingException unreadable) {
            return "a certificate in the file cannot be read";
        }
        return null;
    }

    private static boolean holds(List<byte[]> blocks, byte[] block) {
        for (byte[] held : blocks) {
            if (java.util.Arrays.equals(held, block)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] decode(String body) {
        try {
            return Base64.getMimeDecoder().decode(body.trim());
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    private static PrivateKey readKey(String label, byte[] der, List<X509Certificate> certificates) {
        try {
            switch (label) {
                case "RSA PRIVATE KEY":
                    return KeyFactory.getInstance("RSA").generatePrivate(
                            new PKCS8EncodedKeySpec(wrap(RSA_ALGORITHM, der)));
                case "EC PRIVATE KEY": {
                    for (X509Certificate certificate : certificates) {
                        if (certificate.getPublicKey().getAlgorithm().equals("EC")) {
                            byte[] algorithm = firstElement(certificate.getPublicKey().getEncoded());
                            return KeyFactory.getInstance("EC").generatePrivate(
                                    new PKCS8EncodedKeySpec(wrap(algorithm, der)));
                        }
                    }
                    return null;
                }
                default:
                    for (String algorithm : new String[] {"EC", "RSA"}) {
                        try {
                            return KeyFactory.getInstance(algorithm)
                                    .generatePrivate(new PKCS8EncodedKeySpec(der));
                        } catch (GeneralSecurityException notThisOne) {
                        }
                    }
                    return null;
            }
        } catch (GeneralSecurityException | RuntimeException unreadable) {
            return null;
        }
    }

    static boolean belongsTo(PrivateKey key, X509Certificate certificate) {
        String algorithm = key.getAlgorithm();
        if (!algorithm.equals(certificate.getPublicKey().getAlgorithm())) {
            return false;
        }
        String signatureAlgorithm = algorithm.equals("EC") ? "SHA256withECDSA" : "SHA256withRSA";
        try {
            byte[] challenge = new byte[32];
            new SecureRandom().nextBytes(challenge);
            Signature signer = Signature.getInstance(signatureAlgorithm);
            signer.initSign(key);
            signer.update(challenge);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(signatureAlgorithm);
            verifier.initVerify(certificate.getPublicKey());
            verifier.update(challenge);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException mismatch) {
            return false;
        }
    }

    /** PKCS#8 around a traditional key: version 0, the algorithm, the key as an octet string. */
    private static byte[] wrap(byte[] algorithm, byte[] key) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x02);
        body.write(0x01);
        body.write(0x00);
        body.write(algorithm, 0, algorithm.length);
        writeTag(body, 0x04, key);
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        writeTag(whole, 0x30, body.toByteArray());
        return whole.toByteArray();
    }

    private static void writeTag(ByteArrayOutputStream out, int tag, byte[] content) {
        out.write(tag);
        int length = content.length;
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else if (length < 0x10000) {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length & 0xff);
        } else {
            out.write(0x83);
            out.write(length >> 16);
            out.write((length >> 8) & 0xff);
            out.write(length & 0xff);
        }
        out.write(content, 0, length);
    }

    /**
     * The first element of a DER SEQUENCE, tag and length included: of a SubjectPublicKeyInfo, the
     * key's AlgorithmIdentifier with the curve.
     */
    private static byte[] firstElement(byte[] sequence) {
        int start = 1 + lengthBytes(sequence, 1);
        int contentStart = start + 1 + lengthBytes(sequence, start + 1);
        int length = contentStart - start + contentLength(sequence, start + 1);
        byte[] element = new byte[length];
        System.arraycopy(sequence, start, element, 0, length);
        return element;
    }

    private static int lengthBytes(byte[] der, int at) {
        int first = der[at] & 0xff;
        return first < 0x80 ? 1 : 1 + (first & 0x7f);
    }

    private static int contentLength(byte[] der, int at) {
        int first = der[at] & 0xff;
        if (first < 0x80) {
            return first;
        }
        int length = 0;
        for (int index = 1; index <= (first & 0x7f); index++) {
            length = (length << 8) | (der[at + index] & 0xff);
        }
        return length;
    }
}
