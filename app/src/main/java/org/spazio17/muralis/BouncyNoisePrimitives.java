/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.math.ec.rfc7748.X25519;

import java.security.GeneralSecurityException;

/**
 * X25519 and ChaCha20-Poly1305 for {@link NoiseResponder}, from BouncyCastle's lightweight API,
 * because Android 8 has neither in its platform. Pure Java, no provider registered.
 */
final class BouncyNoisePrimitives implements NoiseResponder.Primitives {
    private static final int TAG_BITS = 128;

    @Override
    public byte[] publicKey(byte[] privateKey) {
        byte[] publicKey = new byte[X25519.POINT_SIZE];
        X25519.scalarMultBase(privateKey, 0, publicKey, 0);
        return publicKey;
    }

    @Override
    public byte[] agree(byte[] privateKey, byte[] peerPublicKey) throws GeneralSecurityException {
        byte[] secret = new byte[X25519.POINT_SIZE];
        if (!X25519.calculateAgreement(privateKey, 0, peerPublicKey, 0, secret, 0)) {
            // An all-zero result: the peer sent a point of small order.
            throw new GeneralSecurityException("the peer's key is not usable");
        }
        return secret;
    }

    @Override
    public byte[] seal(byte[] key, byte[] nonce, byte[] associatedData, byte[] plaintext)
            throws GeneralSecurityException {
        return run(true, key, nonce, associatedData, plaintext);
    }

    @Override
    public byte[] open(byte[] key, byte[] nonce, byte[] associatedData, byte[] ciphertext)
            throws GeneralSecurityException {
        return run(false, key, nonce, associatedData, ciphertext);
    }

    private static byte[] run(boolean encrypt, byte[] key, byte[] nonce, byte[] associatedData,
            byte[] input) throws GeneralSecurityException {
        ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
        cipher.init(encrypt, new AEADParameters(new KeyParameter(key), TAG_BITS, nonce,
                associatedData));
        byte[] output = new byte[cipher.getOutputSize(input.length)];
        int length = cipher.processBytes(input, 0, input.length, output, 0);
        try {
            length += cipher.doFinal(output, length);
        } catch (InvalidCipherTextException | IllegalStateException failed) {
            throw new GeneralSecurityException("the message does not verify", failed);
        }
        return length == output.length ? output : java.util.Arrays.copyOf(output, length);
    }
}
