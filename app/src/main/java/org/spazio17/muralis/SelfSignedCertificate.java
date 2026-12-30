/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Assembled from the ASN.1 of RFC 5280, because Android issues certificates only for keys its
 * Keystore holds. No address in it: a panel's address changes, and a browser warns once either way.
 */
final class SelfSignedCertificate {
    private static final byte[] OID_ECDSA_WITH_SHA256 = {
        0x06, 0x08, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x04, 0x03, 0x02};
    private static final byte[] OID_COMMON_NAME = {0x06, 0x03, 0x55, 0x04, 0x03};

    private static final int SEQUENCE = 0x30;
    private static final int SET = 0x31;
    private static final int INTEGER = 0x02;
    private static final int BIT_STRING = 0x03;
    private static final int UTF8_STRING = 0x0C;
    private static final int UTC_TIME = 0x17;
    private static final int GENERALIZED_TIME = 0x18;
    private static final int VERSION_TAG = 0xA0;
    private static final byte[] VERSION_3 = {0x02};

    private SelfSignedCertificate() {
    }

    /**
     * Read back and verified before it is returned, so a mistake in the encoding fails here and not
     * in a browser.
     */
    static X509Certificate issue(KeyPair pair, String commonName, Date notBefore, Date notAfter,
            BigInteger serial) throws GeneralSecurityException {
        byte[] algorithm = der(SEQUENCE, OID_ECDSA_WITH_SHA256);
        byte[] name = der(SEQUENCE, der(SET, der(SEQUENCE, concat(OID_COMMON_NAME,
                der(UTF8_STRING, commonName.getBytes(StandardCharsets.UTF_8))))));
        byte[] tbs = der(SEQUENCE, concat(
                der(VERSION_TAG, der(INTEGER, VERSION_3)),
                der(INTEGER, serial.toByteArray()),
                algorithm,
                name,
                der(SEQUENCE, concat(time(notBefore), time(notAfter))),
                name,
                pair.getPublic().getEncoded()));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(tbs);
        // The leading zero says no bits are unused.
        byte[] signature = der(BIT_STRING, concat(new byte[] {0}, signer.sign()));
        byte[] encoded = der(SEQUENCE, concat(tbs, algorithm, signature));
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(encoded));
        certificate.verify(pair.getPublic());
        return certificate;
    }

    /**
     * As RFC 5280 wants it: UTCTime up to 2049, GeneralizedTime from 2050, in UTC to the second.
     */
    private static byte[] time(Date date) {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT);
        utc.setTime(date);
        boolean generalized = utc.get(Calendar.YEAR) >= 2050;
        SimpleDateFormat format = new SimpleDateFormat(
                generalized ? "yyyyMMddHHmmss'Z'" : "yyMMddHHmmss'Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return der(generalized ? GENERALIZED_TIME : UTC_TIME,
                format.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] der(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 4);
        out.write(tag);
        int length = content.length;
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length & 0xFF);
        }
        out.write(content, 0, length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }
}
