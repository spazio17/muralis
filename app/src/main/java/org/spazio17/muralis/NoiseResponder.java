/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The responder's side of Noise_NNpsk0_25519_ChaChaPoly_SHA256, the encryption of the ESPHome
 * native API, as the Noise Protocol Framework (revision 34) defines it: the two handshake
 * messages {@code -> psk, e} and {@code <- e, ee}, then one cipher each way.
 *
 * <p>The state machine, the hashing and the key derivation are here; the two primitives a phone
 * may lack, X25519 and ChaCha20-Poly1305, come through {@link Primitives}. Android 8 has neither
 * in its platform (ChaCha20-Poly1305 arrived in Android 9, X25519 in 13), so the app supplies
 * them from BouncyCastle and the host tests from the JDK. SHA-256 and HMAC are in every platform.
 */
final class NoiseResponder {
    static final String PROTOCOL = "Noise_NNpsk0_25519_ChaChaPoly_SHA256";
    private static final int KEY_LENGTH = 32;
    private static final int TAG_LENGTH = 16;

    /** X25519 and ChaCha20-Poly1305 (RFC 7748 and RFC 8439), as the Noise spec names them. */
    interface Primitives {
        /** The public key of a 32-byte private key. */
        byte[] publicKey(byte[] privateKey);

        /** The shared secret of a private key and a peer's public key. */
        byte[] agree(byte[] privateKey, byte[] peerPublicKey) throws GeneralSecurityException;

        /** The ciphertext followed by its 16-byte tag. */
        byte[] seal(byte[] key, byte[] nonce, byte[] associatedData, byte[] plaintext)
                throws GeneralSecurityException;

        /** The plaintext, or an exception when the tag does not verify. */
        byte[] open(byte[] key, byte[] nonce, byte[] associatedData, byte[] ciphertext)
                throws GeneralSecurityException;
    }

    /** One direction's key and counter after the handshake. */
    static final class CipherState {
        private final Primitives primitives;
        private final byte[] key;
        private long counter;

        CipherState(Primitives primitives, byte[] key) {
            this.primitives = primitives;
            this.key = key;
        }

        byte[] encrypt(byte[] plaintext) throws GeneralSecurityException {
            return primitives.seal(key, nonce(counter++), new byte[0], plaintext);
        }

        byte[] decrypt(byte[] ciphertext) throws GeneralSecurityException {
            byte[] plaintext = primitives.open(key, nonce(counter), new byte[0], ciphertext);
            counter++;
            return plaintext;
        }
    }

    private final Primitives primitives;
    private final byte[] psk;
    private final byte[] ephemeralPrivate;
    private byte[] chainingKey;
    private byte[] hash;
    private byte[] cipherKey;
    private long nonce;
    private byte[] remoteEphemeral;
    private CipherState receiving;
    private CipherState sending;

    /**
     * @param prologue what both sides hash before the first message: "NoiseAPIInit" and the
     *                 client's hello frame, length first
     * @param psk      the 32-byte pre-shared key; all zeros while the panel is being paired
     */
    NoiseResponder(Primitives primitives, byte[] prologue, byte[] psk, SecureRandom random) {
        this(primitives, prologue, psk, newPrivateKey(random));
    }

    /** With a chosen ephemeral key, for the host test's fixed vector. */
    NoiseResponder(Primitives primitives, byte[] prologue, byte[] psk, byte[] ephemeralPrivate) {
        if (psk.length != KEY_LENGTH) {
            throw new IllegalArgumentException("the key must be 32 bytes");
        }
        this.primitives = primitives;
        this.psk = psk.clone();
        this.ephemeralPrivate = ephemeralPrivate.clone();
        byte[] name = PROTOCOL.getBytes(StandardCharsets.US_ASCII);
        hash = name.length <= KEY_LENGTH ? Arrays.copyOf(name, KEY_LENGTH) : sha256(name);
        chainingKey = hash.clone();
        mixHash(prologue);
    }

    /** Reads the initiator's {@code psk, e} message; false when its tag does not verify. */
    boolean readMessage(byte[] message) throws GeneralSecurityException {
        if (message.length < KEY_LENGTH + TAG_LENGTH) {
            return false;
        }
        mixKeyAndHash(psk);
        remoteEphemeral = Arrays.copyOfRange(message, 0, KEY_LENGTH);
        mixHash(remoteEphemeral);
        mixKey(remoteEphemeral);
        try {
            decryptAndHash(Arrays.copyOfRange(message, KEY_LENGTH, message.length));
        } catch (GeneralSecurityException wrongKey) {
            return false;
        }
        return true;
    }

    /** Writes the {@code e, ee} answer and splits the keys; the ciphers are ready after it. */
    byte[] writeMessage() throws GeneralSecurityException {
        byte[] ephemeralPublic = primitives.publicKey(ephemeralPrivate);
        mixHash(ephemeralPublic);
        mixKey(ephemeralPublic);
        mixKey(primitives.agree(ephemeralPrivate, remoteEphemeral));
        byte[] tag = encryptAndHash(new byte[0]);
        byte[][] keys = hkdf(chainingKey, new byte[0], 2);
        // The initiator encrypts with the first key, so the responder receives with it.
        receiving = new CipherState(primitives, Arrays.copyOf(keys[0], KEY_LENGTH));
        sending = new CipherState(primitives, Arrays.copyOf(keys[1], KEY_LENGTH));
        byte[] answer = new byte[ephemeralPublic.length + tag.length];
        System.arraycopy(ephemeralPublic, 0, answer, 0, ephemeralPublic.length);
        System.arraycopy(tag, 0, answer, ephemeralPublic.length, tag.length);
        return answer;
    }

    CipherState receiving() {
        return receiving;
    }

    CipherState sending() {
        return sending;
    }

    private void mixHash(byte[] data) {
        hash = sha256(concat(hash, data));
    }

    private void mixKey(byte[] input) {
        byte[][] out = hkdf(chainingKey, input, 2);
        chainingKey = out[0];
        cipherKey = Arrays.copyOf(out[1], KEY_LENGTH);
        nonce = 0;
    }

    private void mixKeyAndHash(byte[] input) {
        byte[][] out = hkdf(chainingKey, input, 3);
        chainingKey = out[0];
        mixHash(out[1]);
        cipherKey = Arrays.copyOf(out[2], KEY_LENGTH);
        nonce = 0;
    }

    private byte[] encryptAndHash(byte[] plaintext) throws GeneralSecurityException {
        byte[] ciphertext = primitives.seal(cipherKey, nonce(nonce++), hash, plaintext);
        mixHash(ciphertext);
        return ciphertext;
    }

    private byte[] decryptAndHash(byte[] ciphertext) throws GeneralSecurityException {
        byte[] plaintext = primitives.open(cipherKey, nonce(nonce), hash, ciphertext);
        nonce++;
        mixHash(ciphertext);
        return plaintext;
    }

    /** ChaChaPoly's nonce: four zero bytes, then the counter little-endian. */
    static byte[] nonce(long counter) {
        byte[] nonce = new byte[12];
        for (int index = 0; index < 8; index++) {
            nonce[4 + index] = (byte) (counter >>> (8 * index));
        }
        return nonce;
    }

    static byte[][] hkdf(byte[] chainingKey, byte[] input, int outputs) {
        byte[] temporary = hmac(chainingKey, input);
        byte[][] out = new byte[outputs][];
        byte[] previous = new byte[0];
        for (int index = 0; index < outputs; index++) {
            previous = hmac(temporary, concat(previous, new byte[] {(byte) (index + 1)}));
            out[index] = previous;
        }
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException("HMAC-SHA256 is missing", missing);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException("SHA-256 is missing", missing);
        }
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    private static byte[] newPrivateKey(SecureRandom random) {
        byte[] key = new byte[KEY_LENGTH];
        random.nextBytes(key);
        return key;
    }
}
