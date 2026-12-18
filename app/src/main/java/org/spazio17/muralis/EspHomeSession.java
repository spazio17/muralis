/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One client of the panel's ESPHome API server, from its first byte to its last: the transport
 * (plaintext or Noise), the hello, and every message the panel answers. The rules of pairing
 * live here, so the host tests can hold them:
 *
 * <ul>
 *   <li>With a key, only Noise with that key; plaintext is refused as an ESPHome device with a
 *       key refuses it, so the smart home asks for the key.</li>
 *   <li>With no key and the pairing window open, plaintext may read (identity, entities, states)
 *       but changes nothing, and a Noise connection with the all-zero key may only set the key.
 *       This is how Home Assistant pairs an ESPHome device without anyone typing a key.</li>
 *   <li>With no key and the window closed, every hello is answered with "provisioning closed",
 *       which the smart home explains to its user.</li>
 *   <li>A smart home connected with the key may replace it or clear it, as with ESPHome.</li>
 * </ul>
 *
 * No Android imports: the streams, the clock-free rules and the panel behind {@link Host}.
 */
final class EspHomeSession {
    static final int API_MAJOR = 1;
    static final int API_MINOR = 20;
    private static final byte[] PROLOGUE = "NoiseAPIInit".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_HANDSHAKE = 128;

    // Message types (api.proto).
    static final int HELLO_REQUEST = 1;
    static final int HELLO_RESPONSE = 2;
    static final int DISCONNECT_REQUEST = 5;
    static final int DISCONNECT_RESPONSE = 6;
    static final int PING_REQUEST = 7;
    static final int PING_RESPONSE = 8;
    static final int DEVICE_INFO_REQUEST = 9;
    static final int DEVICE_INFO_RESPONSE = 10;
    static final int LIST_ENTITIES_REQUEST = 11;
    static final int LIST_ENTITIES_DONE = 19;
    static final int SUBSCRIBE_STATES = 20;
    static final int LIGHT_COMMAND = 32;
    static final int SUBSCRIBE_SERVICES = 34;
    static final int ACTION_REQUEST = 35;
    static final int SET_KEY_REQUEST = 124;
    static final int SET_KEY_RESPONSE = 125;
    static final int CAPABILITIES_REQUEST = 149;
    static final int CAPABILITIES_RESPONSE = 150;
    private static final int REASON_PROVISIONING_CLOSED = 1;

    /** The panel behind the session. Called from the session's own thread. */
    interface Host {
        /** The device name, letters, digits and dashes, at most 31. */
        String name();

        String friendlyName();

        /** Twelve lower-case hex digits, no separators, as ESPHome sends it. */
        String mac();

        String version();

        String manufacturer();

        String model();

        /** The web admin's port when it runs, else 0. */
        int webAdminPort();

        /** The 32-byte key, or null while the panel has none. */
        byte[] key();

        boolean pairingOpen();

        /** Stores a new key, or forgets the key when given an empty one; false when refused. */
        boolean storeKey(byte[] key);

        List<EspHomeEntities.Entity> entities();

        JSONObject state();

        /** Runs a panel command; null when done, otherwise why not. */
        String run(EspHomeEntities.Command command);
    }

    enum Access {
        /** Not past the hello yet. */
        NONE,
        /** Plaintext while pairing: reads only. */
        READ_ONLY,
        /** Noise with the all-zero key while pairing: the key only. */
        PAIRING,
        /** Noise with the panel's key. */
        FULL
    }

    private final Host host;
    private final InputStream in;
    private final OutputStream out;
    private final NoiseResponder.Primitives primitives;
    private final SecureRandom random;
    private final Object writeLock = new Object();
    private boolean noise;
    private boolean zeroKey;
    private NoiseResponder.CipherState receiving;
    private NoiseResponder.CipherState sending;
    private volatile Access access = Access.NONE;
    private volatile boolean statesSubscribed;
    private volatile boolean servicesSubscribed;
    private volatile boolean closed;
    private volatile String clientName = "";

    EspHomeSession(Host host, InputStream in, OutputStream out,
            NoiseResponder.Primitives primitives, SecureRandom random) {
        this.host = host;
        this.in = in;
        this.out = out;
        this.primitives = primitives;
        this.random = random;
    }

    /** Serves the client until it leaves, breaks the protocol or the panel closes it. */
    void run() throws IOException {
        int indicator = EspHomeWire.readByte(in);
        if (indicator == EspHomeWire.NOISE_INDICATOR) {
            if (!handshake()) {
                return;
            }
        } else if (indicator == EspHomeWire.PLAINTEXT_INDICATOR) {
            if (host.key() != null) {
                // As a keyed ESPHome device answers plaintext: a Noise frame refusing it, which
                // the client reads as "this device needs its encryption key".
                writeRaw(EspHomeWire.noiseFrame(reject("Bad indicator byte")));
                return;
            }
            noise = false;
            handle(EspHomeWire.readPlaintextFrame(in));
        } else {
            return;
        }
        while (!closed) {
            EspHomeWire.Packet packet = noise ? readNoisePacket() : readPlaintextPacket();
            if (packet == null) {
                return;
            }
            handle(packet);
        }
    }

    Access access() {
        return access;
    }

    String clientName() {
        return clientName;
    }

    /** Every entity's state, sent when the client subscribed; called from another thread. */
    void pushStates(List<EspHomeWire.Packet> states) throws IOException {
        if (statesSubscribed && !closed) {
            send(states);
        }
    }

    /** One event, sent when the client subscribed to states. */
    void pushEvent(EspHomeWire.Packet event) throws IOException {
        if (statesSubscribed && !closed) {
            send(java.util.Collections.singletonList(event));
        }
    }

    /** A tag held to the panel, as ESPHome's tag readers report it to Home Assistant. */
    void pushTag(String tagId) throws IOException {
        if (!servicesSubscribed || closed || access != Access.FULL) {
            return;
        }
        EspHomeWire.Writer data = new EspHomeWire.Writer().string(1, "tag_id").string(2, tagId);
        EspHomeWire.Writer action = new EspHomeWire.Writer()
                .string(1, "esphome.tag_scanned").message(2, data).bool(5, true);
        send(java.util.Collections.singletonList(
                new EspHomeWire.Packet(ACTION_REQUEST, action.toByteArray())));
    }

    void close() {
        closed = true;
    }

    private boolean handshake() throws IOException {
        byte[] clientHello = EspHomeWire.readNoiseFrame(in, MAX_HANDSHAKE);
        ByteArrayOutputStream prologue = new ByteArrayOutputStream();
        prologue.write(PROLOGUE, 0, PROLOGUE.length);
        prologue.write(clientHello.length >>> 8);
        prologue.write(clientHello.length);
        prologue.write(clientHello, 0, clientHello.length);
        byte[] key = host.key();
        zeroKey = key == null;
        NoiseResponder responder = new NoiseResponder(primitives, prologue.toByteArray(),
                zeroKey ? new byte[32] : key, random);
        byte[] name = host.name().getBytes(StandardCharsets.UTF_8);
        byte[] mac = host.mac().getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream serverHello = new ByteArrayOutputStream();
        serverHello.write(0x01);
        serverHello.write(name, 0, name.length);
        serverHello.write(0);
        serverHello.write(mac, 0, mac.length);
        serverHello.write(0);
        writeRaw(EspHomeWire.noiseFrame(serverHello.toByteArray()));

        if (EspHomeWire.readByte(in) != EspHomeWire.NOISE_INDICATOR) {
            writeRaw(EspHomeWire.noiseFrame(reject("Bad indicator byte")));
            return false;
        }
        byte[] message = EspHomeWire.readNoiseFrame(in, MAX_HANDSHAKE);
        try {
            if (message.length == 0 || message[0] != 0
                    || !responder.readMessage(Arrays.copyOfRange(message, 1, message.length))) {
                // The words aioesphomeapi turns into "invalid encryption key".
                writeRaw(EspHomeWire.noiseFrame(reject("Handshake MAC failure")));
                return false;
            }
            byte[] answer = responder.writeMessage();
            byte[] framed = new byte[answer.length + 1];
            System.arraycopy(answer, 0, framed, 1, answer.length);
            writeRaw(EspHomeWire.noiseFrame(framed));
        } catch (GeneralSecurityException failed) {
            writeRaw(EspHomeWire.noiseFrame(reject("Handshake failed")));
            return false;
        }
        receiving = responder.receiving();
        sending = responder.sending();
        noise = true;
        return true;
    }

    private EspHomeWire.Packet readNoisePacket() throws IOException {
        if (EspHomeWire.readByte(in) != EspHomeWire.NOISE_INDICATOR) {
            return null;
        }
        byte[] frame = EspHomeWire.readNoiseFrame(in, EspHomeWire.MAX_MESSAGE);
        byte[] message;
        try {
            message = receiving.decrypt(frame);
        } catch (GeneralSecurityException broken) {
            return null;
        }
        if (message.length < 4) {
            return null;
        }
        int type = (message[0] & 0xFF) << 8 | (message[1] & 0xFF);
        int length = (message[2] & 0xFF) << 8 | (message[3] & 0xFF);
        if (length > message.length - 4) {
            return null;
        }
        return new EspHomeWire.Packet(type, Arrays.copyOfRange(message, 4, 4 + length));
    }

    private EspHomeWire.Packet readPlaintextPacket() throws IOException {
        if (EspHomeWire.readByte(in) != EspHomeWire.PLAINTEXT_INDICATOR) {
            return null;
        }
        return EspHomeWire.readPlaintextFrame(in);
    }

    private void handle(EspHomeWire.Packet packet) throws IOException {
        EspHomeWire.Message request = EspHomeWire.Message.parse(packet.payload);
        if (access == Access.NONE && packet.type != HELLO_REQUEST
                && packet.type != DISCONNECT_REQUEST && packet.type != PING_REQUEST) {
            // ESPHome closes a connection whose first message is not the hello.
            closed = true;
            return;
        }
        switch (packet.type) {
            case HELLO_REQUEST:
                hello(request);
                return;
            case DISCONNECT_REQUEST:
                send(new EspHomeWire.Packet(DISCONNECT_RESPONSE, new byte[0]));
                closed = true;
                return;
            case DISCONNECT_RESPONSE:
                closed = true;
                return;
            case PING_REQUEST:
                send(new EspHomeWire.Packet(PING_RESPONSE, new byte[0]));
                return;
            case DEVICE_INFO_REQUEST:
                send(new EspHomeWire.Packet(DEVICE_INFO_RESPONSE, deviceInfo()));
                return;
            case SET_KEY_REQUEST:
                send(new EspHomeWire.Packet(SET_KEY_RESPONSE, new EspHomeWire.Writer()
                        .bool(1, setKey(request.bytes(1))).toByteArray()));
                return;
            default:
                break;
        }
        if (access == Access.PAIRING) {
            // The all-zero key is for setting the real one, nothing else.
            return;
        }
        switch (packet.type) {
            case CAPABILITIES_REQUEST:
                send(new EspHomeWire.Packet(CAPABILITIES_RESPONSE, new byte[0]));
                return;
            case LIST_ENTITIES_REQUEST: {
                List<EspHomeWire.Packet> listing = new ArrayList<>();
                for (EspHomeEntities.Entity entity : host.entities()) {
                    listing.add(EspHomeEntities.listing(entity));
                }
                listing.add(new EspHomeWire.Packet(LIST_ENTITIES_DONE, new byte[0]));
                send(listing);
                return;
            }
            case SUBSCRIBE_STATES:
                statesSubscribed = true;
                send(states(host.entities(), host.state()));
                return;
            case SUBSCRIBE_SERVICES:
                servicesSubscribed = true;
                return;
            case LIGHT_COMMAND:
                if (access == Access.FULL) {
                    for (EspHomeEntities.Command command : EspHomeEntities.lightCommands(request)) {
                        host.run(command);
                    }
                }
                return;
            default:
                // Logs, Home Assistant's states, the time and everything this panel does not
                // have: nothing to answer, as ESPHome answers nothing for what it lacks.
        }
    }

    private void hello(EspHomeWire.Message request) throws IOException {
        clientName = request.string(1);
        EspHomeWire.Writer response = new EspHomeWire.Writer()
                .varint(1, API_MAJOR).varint(2, API_MINOR)
                .stringAlways(3, "Muralis " + host.version()).stringAlways(4, host.name());
        send(new EspHomeWire.Packet(HELLO_RESPONSE, response.toByteArray()));
        byte[] key = host.key();
        if (key == null && !host.pairingOpen()) {
            send(new EspHomeWire.Packet(DISCONNECT_REQUEST, new EspHomeWire.Writer()
                    .varint(1, REASON_PROVISIONING_CLOSED).toByteArray()));
            closed = true;
            return;
        }
        if (!noise) {
            access = Access.READ_ONLY;
        } else if (zeroKey) {
            access = Access.PAIRING;
        } else {
            access = Access.FULL;
        }
    }

    private byte[] deviceInfo() {
        return new EspHomeWire.Writer()
                .stringAlways(2, host.name())
                .stringAlways(3, formatMac(host.mac()))
                .stringAlways(4, host.version())
                .stringAlways(5, "")
                .stringAlways(6, host.model())
                .varint(10, host.webAdminPort())
                .stringAlways(12, host.manufacturer())
                .stringAlways(13, host.friendlyName())
                .bool(19, true)
                .bool(26, host.key() == null)
                .toByteArray();
    }

    /** Applies a NoiseEncryptionSetKeyRequest by the rules in the class comment. */
    private boolean setKey(byte[] encoded) {
        if (access == Access.PAIRING) {
            if (!host.pairingOpen()) {
                return false;
            }
            byte[] key = decodeKey(encoded);
            return key != null && host.storeKey(key);
        }
        if (access == Access.FULL) {
            if (encoded.length == 0) {
                // The smart home removing the panel takes its key away with it.
                return host.storeKey(new byte[0]);
            }
            byte[] key = decodeKey(encoded);
            return key != null && host.storeKey(key);
        }
        // Never over plaintext: anyone on the network could read it there.
        return false;
    }

    /** A base64 key of 32 bytes that are not all zero, or null. */
    static byte[] decodeKey(byte[] encoded) {
        byte[] key;
        try {
            key = java.util.Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
        if (key.length != 32) {
            return null;
        }
        for (byte b : key) {
            if (b != 0) {
                return key;
            }
        }
        return null;
    }

    static List<EspHomeWire.Packet> states(List<EspHomeEntities.Entity> entities,
            JSONObject state) {
        List<EspHomeWire.Packet> packets = new ArrayList<>();
        for (EspHomeEntities.Entity entity : entities) {
            EspHomeWire.Packet packet = EspHomeEntities.state(entity, state);
            if (packet != null) {
                packets.add(packet);
            }
        }
        return packets;
    }

    private void send(EspHomeWire.Packet packet) throws IOException {
        send(java.util.Collections.singletonList(packet));
    }

    private void send(List<EspHomeWire.Packet> packets) throws IOException {
        ByteArrayOutputStream batch = new ByteArrayOutputStream();
        synchronized (writeLock) {
            for (EspHomeWire.Packet packet : packets) {
                byte[] frame;
                if (noise) {
                    byte[] message = new byte[4 + packet.payload.length];
                    message[0] = (byte) (packet.type >>> 8);
                    message[1] = (byte) packet.type;
                    message[2] = (byte) (packet.payload.length >>> 8);
                    message[3] = (byte) packet.payload.length;
                    System.arraycopy(packet.payload, 0, message, 4, packet.payload.length);
                    try {
                        frame = EspHomeWire.noiseFrame(sending.encrypt(message));
                    } catch (GeneralSecurityException failed) {
                        throw new IOException("encryption failed", failed);
                    }
                } else {
                    frame = EspHomeWire.plaintextFrame(packet.type, packet.payload);
                }
                batch.write(frame, 0, frame.length);
            }
            out.write(batch.toByteArray());
            out.flush();
        }
    }

    private void writeRaw(byte[] bytes) throws IOException {
        synchronized (writeLock) {
            out.write(bytes);
            out.flush();
        }
    }

    private static byte[] reject(String reason) {
        byte[] text = reason.getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[text.length + 1];
        payload[0] = 0x01;
        System.arraycopy(text, 0, payload, 1, text.length);
        return payload;
    }

    /** "aabbccddeeff" as "AA:BB:CC:DD:EE:FF", the form DeviceInfoResponse carries. */
    static String formatMac(String mac) {
        StringBuilder formatted = new StringBuilder();
        for (int index = 0; index + 1 < mac.length(); index += 2) {
            if (formatted.length() > 0) {
                formatted.append(':');
            }
            formatted.append(mac.substring(index, index + 2).toUpperCase(java.util.Locale.ROOT));
        }
        return formatted.toString();
    }
}
