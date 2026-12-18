/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Host tests for the ESPHome API: the Noise handshake against a vector made by an independent
 * implementation (the Python noiseprotocol library), the entity keys Home Assistant computes, the
 * key rules, and a plaintext session's pairing rules. The panel's crypto is BouncyCastle; here the
 * JDK's X25519 and ChaCha20-Poly1305 stand in through the same interface.
 */
public final class EspHomeTest {
    public static void main(String[] args) throws Exception {
        noiseVector();
        noiseWrongKey();
        entityKeys();
        darkColour();
        keyRules();
        plaintextWhilePairing();
        plaintextWhenPaired();
        pairingClosed();
        firstMessageMustBeHello();
        System.out.println("EspHomeTest passed");
    }

    // Made with noiseprotocol 0.3: initiator ephemeral 0x11 * 32, responder 0x22 * 32,
    // psk 1..32, prologue "NoiseAPIInit\0\0"; T1 and T2 are the first transport messages.
    private static final String M1 = "7b4e909bbe7ffe44c465a220037d608ee35897d31ef972f07f74892cb0f73f13"
            + "fe70b571e1dc2e2f0dbb3d06fa28a18b";
    private static final String M2 = "0faa684ed28867b97f4a6a2dee5df8ce974e76b7018e3f22a1c4cf2678570f20"
            + "461484439fedb2e127160d78ddb32933";
    private static final String T1 = "981d20334bf39306bef4ca03acf99342446a94a7e05105";
    private static final String T2 = "092c669dd20e1aa11a19b3d648bb4d23d5cc4330";

    private static NoiseResponder responder(byte[] psk) {
        byte[] prologue = "NoiseAPIInit\0\0".getBytes(StandardCharsets.US_ASCII);
        byte[] ephemeral = new byte[32];
        Arrays.fill(ephemeral, (byte) 0x22);
        return new NoiseResponder(new JdkPrimitives(), prologue, psk, ephemeral);
    }

    private static byte[] vectorPsk() {
        byte[] psk = new byte[32];
        for (int i = 0; i < 32; i++) {
            psk[i] = (byte) (i + 1);
        }
        return psk;
    }

    private static void noiseVector() throws Exception {
        NoiseResponder noise = responder(vectorPsk());
        check(noise.readMessage(hex(M1)), "the initiator's message is read");
        check(Arrays.equals(noise.writeMessage(), hex(M2)), "the answer matches the vector");
        check(Arrays.equals(noise.receiving().decrypt(hex(T1)),
                "\0\1\0\3abc".getBytes(StandardCharsets.US_ASCII)), "the first message decrypts");
        check(Arrays.equals(noise.sending().encrypt(new byte[] {0, 2, 0, 0}), hex(T2)),
                "the first answer encrypts as the vector");
    }

    private static void noiseWrongKey() throws Exception {
        NoiseResponder noise = responder(new byte[32]);
        check(!noise.readMessage(hex(M1)), "another key fails the tag");
        check(!responder(vectorPsk()).readMessage(new byte[10]), "a short message is refused");
    }

    private static void entityKeys() {
        // Home Assistant's numbers for the same object ids, from aioesphomeapi against a panel.
        check(EspHomeEntities.keyOf("screen") == 804877345, "the screen's key");
        check(EspHomeEntities.keyOf("status_light") == 604646018, "the status light's key");
        check(EspHomeEntities.objectId("Status light").equals("status_light"), "object id");
        check(EspHomeEntities.objectId("Wi-Fi 2.4").equals("wi-fi_2_4"), "object id signs");
    }

    private static void darkColour() throws Exception {
        // Home Assistant's dark red: full red, its darkness in color_brightness.
        EspHomeWire.Message request = EspHomeWire.Message.parse(new EspHomeWire.Writer()
                .fixed32(1, EspHomeEntities.keyOf("status_light")).bool(2, true).bool(3, true)
                .bool(6, true).floating(7, 1f).bool(20, true).floating(21, 0.2f)
                .toByteArray());
        List<EspHomeEntities.Command> commands = EspHomeEntities.lightCommands(request);
        check(commands.size() == 1 && commands.get(0).name.equals("light.on"), "one light.on");
        String value = commands.get(0).arguments.optString("value", "");
        check(value.equals("51,0,0"), "the colour darkened: " + value);
    }

    private static void keyRules() {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        check(Arrays.equals(EspHomeSession.decodeKey(Base64.getEncoder().encode(key)), key),
                "a 32-byte key is taken");
        check(EspHomeSession.decodeKey(Base64.getEncoder().encode(new byte[32])) == null,
                "the all-zero key is refused");
        check(EspHomeSession.decodeKey(Base64.getEncoder().encode(new byte[31])) == null,
                "31 bytes are refused");
        check(EspHomeSession.decodeKey("not base64!".getBytes(StandardCharsets.US_ASCII)) == null,
                "not base64 is refused");
        check(EspHomeSession.formatMac("26206a8d9951").equals("26:20:6A:8D:99:51"), "mac form");
    }

    private static void plaintextWhilePairing() throws Exception {
        FakeHost host = new FakeHost();
        host.pairing = true;
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 9);
        List<EspHomeWire.Packet> answers = run(host,
                frame(EspHomeSession.HELLO_REQUEST, new EspHomeWire.Writer()
                        .string(1, "test").varint(2, 1).varint(3, 20)),
                frame(EspHomeSession.DEVICE_INFO_REQUEST, new EspHomeWire.Writer()),
                frame(EspHomeSession.SET_KEY_REQUEST, new EspHomeWire.Writer()
                        .bytes(1, Base64.getEncoder().encode(key))),
                frame(EspHomeSession.LIST_ENTITIES_REQUEST, new EspHomeWire.Writer()),
                frame(EspHomeSession.LIGHT_COMMAND, new EspHomeWire.Writer()
                        .fixed32(1, EspHomeEntities.keyOf("status_light")).bool(2, true)
                        .bool(3, true)));
        check(answers.get(0).type == EspHomeSession.HELLO_RESPONSE, "hello answered");
        EspHomeWire.Message hello = EspHomeWire.Message.parse(answers.get(0).payload);
        check(hello.number(1) == 1 && hello.number(2) == 20, "API 1.20");
        EspHomeWire.Message info = EspHomeWire.Message.parse(answers.get(1).payload);
        check(info.bool(19) && info.bool(26), "encryption supported and provisionable");
        check(info.string(3).equals("26:20:6A:8D:99:51"), "the MAC formatted");
        check(answers.get(2).type == EspHomeSession.SET_KEY_RESPONSE
                && !EspHomeWire.Message.parse(answers.get(2).payload).bool(1),
                "a key over plaintext is refused");
        check(host.stored == null, "nothing stored");
        check(answers.get(answers.size() - 1).type == EspHomeSession.LIST_ENTITIES_DONE,
                "entities listed in plaintext");
        check(host.commands.isEmpty(), "no command runs over plaintext");
    }

    private static void plaintextWhenPaired() throws Exception {
        FakeHost host = new FakeHost();
        host.key = new byte[32];
        Arrays.fill(host.key, (byte) 5);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        session(host, frame(EspHomeSession.HELLO_REQUEST, new EspHomeWire.Writer()), out);
        byte[] answer = out.toByteArray();
        check(answer.length > 3 && answer[0] == 1, "a Noise frame answers plaintext");
        String text = new String(answer, 4, answer.length - 4, StandardCharsets.US_ASCII);
        check(text.equals("Bad indicator byte"), "refused as ESPHome refuses it: " + text);
    }

    private static void pairingClosed() throws Exception {
        FakeHost host = new FakeHost();
        List<EspHomeWire.Packet> answers = run(host,
                frame(EspHomeSession.HELLO_REQUEST, new EspHomeWire.Writer()),
                frame(EspHomeSession.DEVICE_INFO_REQUEST, new EspHomeWire.Writer()));
        check(answers.size() == 2, "hello, then the disconnect, then nothing");
        check(answers.get(1).type == EspHomeSession.DISCONNECT_REQUEST
                && EspHomeWire.Message.parse(answers.get(1).payload).number(1) == 1,
                "provisioning closed");
    }

    private static void firstMessageMustBeHello() throws Exception {
        FakeHost host = new FakeHost();
        host.pairing = true;
        List<EspHomeWire.Packet> answers = run(host,
                frame(EspHomeSession.LIST_ENTITIES_REQUEST, new EspHomeWire.Writer()),
                frame(EspHomeSession.HELLO_REQUEST, new EspHomeWire.Writer()));
        check(answers.isEmpty(), "a session that does not start with hello is closed");
    }

    // ---- the plumbing

    private static byte[] frame(int type, EspHomeWire.Writer payload) {
        return EspHomeWire.plaintextFrame(type, payload.toByteArray());
    }

    private static void session(FakeHost host, byte[] input, ByteArrayOutputStream out) {
        EspHomeSession session = new EspHomeSession(host, new ByteArrayInputStream(input), out,
                new JdkPrimitives(), new SecureRandom());
        try {
            session.run();
        } catch (IOException endOfInput) {
            // The test's input ran out: the client left.
        }
    }

    private static List<EspHomeWire.Packet> run(FakeHost host, byte[]... frames)
            throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        for (byte[] frame : frames) {
            input.write(frame);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        session(host, input.toByteArray(), out);
        List<EspHomeWire.Packet> packets = new ArrayList<>();
        ByteArrayInputStream answers = new ByteArrayInputStream(out.toByteArray());
        while (answers.available() > 0) {
            check(answers.read() == 0, "a plaintext answer");
            packets.add(EspHomeWire.readPlaintextFrame(answers));
        }
        return packets;
    }

    private static byte[] hex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError(what);
        }
    }

    private static final class FakeHost implements EspHomeSession.Host {
        byte[] key;
        boolean pairing;
        byte[] stored;
        final List<EspHomeEntities.Command> commands = new ArrayList<>();

        @Override public String name() { return "kiosk-test"; }
        @Override public String friendlyName() { return "Muralis kiosk-test"; }
        @Override public String mac() { return "26206a8d9951"; }
        @Override public String version() { return "0.7.3"; }
        @Override public String manufacturer() { return "Test"; }
        @Override public String model() { return "Host"; }
        @Override public int webAdminPort() { return 8080; }
        @Override public byte[] key() { return key; }
        @Override public boolean pairingOpen() { return pairing; }

        @Override
        public boolean storeKey(byte[] newKey) {
            stored = newKey;
            return true;
        }

        @Override
        public List<EspHomeEntities.Entity> entities() {
            return EspHomeEntities.catalogue(state(), Collections.emptyList());
        }

        @Override
        public JSONObject state() {
            try {
                return new JSONObject("{\"display\":{\"screen_on\":true,\"brightness_percent\":40},"
                        + "\"light\":{\"on\":false,\"color\":\"255,0,0\",\"brightness\":100}}");
            } catch (org.json.JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        @Override
        public String run(EspHomeEntities.Command command) {
            commands.add(command);
            return null;
        }
    }

    /** The JDK's X25519 and ChaCha20-Poly1305 (Java 11 and newer), for the host only. */
    private static final class JdkPrimitives implements NoiseResponder.Primitives {
        private static final byte[] BASE_POINT = new byte[32];

        static {
            BASE_POINT[0] = 9;
        }

        @Override
        public byte[] publicKey(byte[] privateKey) {
            try {
                return agree(privateKey, BASE_POINT);
            } catch (GeneralSecurityException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        @Override
        public byte[] agree(byte[] privateKey, byte[] peerPublicKey)
                throws GeneralSecurityException {
            KeyFactory factory = KeyFactory.getInstance("XDH");
            PrivateKey ours = factory.generatePrivate(
                    new XECPrivateKeySpec(NamedParameterSpec.X25519, privateKey));
            byte[] reversed = new byte[32];
            for (int i = 0; i < 32; i++) {
                reversed[i] = peerPublicKey[31 - i];
            }
            reversed[0] &= 0x7F;
            PublicKey theirs = factory.generatePublic(new XECPublicKeySpec(
                    NamedParameterSpec.X25519, new BigInteger(1, reversed)));
            KeyAgreement agreement = KeyAgreement.getInstance("XDH");
            agreement.init(ours);
            agreement.doPhase(theirs, true);
            return agreement.generateSecret();
        }

        @Override
        public byte[] seal(byte[] key, byte[] nonce, byte[] associatedData, byte[] plaintext)
                throws GeneralSecurityException {
            return cipher(Cipher.ENCRYPT_MODE, key, nonce, associatedData, plaintext);
        }

        @Override
        public byte[] open(byte[] key, byte[] nonce, byte[] associatedData, byte[] ciphertext)
                throws GeneralSecurityException {
            return cipher(Cipher.DECRYPT_MODE, key, nonce, associatedData, ciphertext);
        }

        private static byte[] cipher(int mode, byte[] key, byte[] nonce, byte[] associatedData,
                byte[] input) throws GeneralSecurityException {
            Cipher cipher = Cipher.getInstance("ChaCha20-Poly1305");
            cipher.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            cipher.updateAAD(associatedData);
            return cipher.doFinal(input);
        }
    }
}
