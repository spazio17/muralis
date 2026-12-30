/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * On the device, although Google advises a server: Muralis has none, and the privacy policy says
 * that nothing about a purchase reaches the developer. SHA1withRSA is Play's scheme and cannot be
 * changed here.
 */
final class PurchaseSignature {

    private static final String KEY_ALGORITHM = "RSA";
    private static final String SIGNATURE_ALGORITHM = "SHA1withRSA";

    private PurchaseSignature() {
    }

    /**
     * signedData is Purchase.getOriginalJson(), byte for byte: any reformatting invalidates the
     * signature.
     */
    static boolean verify(String base64PublicKey, String signedData, String base64Signature) {
        if (isBlank(base64PublicKey) || isBlank(signedData) || isBlank(base64Signature)) {
            return false;
        }
        try {
            PublicKey key = KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(base64PublicKey)));
            Signature verifier = Signature.getInstance(SIGNATURE_ALGORITHM);
            verifier.initVerify(key);
            verifier.update(signedData.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(base64Signature));
        } catch (Exception cannotVerify) {
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }
}
