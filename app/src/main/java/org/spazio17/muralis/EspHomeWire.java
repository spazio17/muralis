/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The bytes of the ESPHome native API: the protocol-buffer fields its messages are made of, and
 * the two frame shapes they travel in (esphome/components/api/api.proto and its frame helpers).
 * Only the wire types the API uses: varint, 32-bit (fixed32 and float) and length-delimited
 * (strings, bytes, nested messages). No Android imports, so the host tests cover it.
 */
final class EspHomeWire {
    /** The largest message either side may send; ESPHome's own data limit is far below it. */
    static final int MAX_MESSAGE = 32_768;
    /** Plaintext frames start with this byte, Noise frames with {@link #NOISE_INDICATOR}. */
    static final int PLAINTEXT_INDICATOR = 0x00;
    static final int NOISE_INDICATOR = 0x01;

    private EspHomeWire() {
    }

    /** Builds one message, field by field, in the order the fields are written. */
    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Writer varint(int field, long value) {
            if (value == 0) {
                return this;
            }
            tag(field, 0);
            raw(value);
            return this;
        }

        Writer bool(int field, boolean value) {
            return varint(field, value ? 1 : 0);
        }

        /** A fixed32 field, which is how the API sends every entity key. */
        Writer fixed32(int field, int value) {
            tag(field, 5);
            littleEndian(value);
            return this;
        }

        Writer floating(int field, float value) {
            if (value == 0f) {
                return this;
            }
            tag(field, 5);
            littleEndian(Float.floatToIntBits(value));
            return this;
        }

        /** A float field written even when zero, for a reading that is really zero. */
        Writer floatingAlways(int field, float value) {
            tag(field, 5);
            littleEndian(Float.floatToIntBits(value));
            return this;
        }

        Writer string(int field, String value) {
            if (value == null || value.isEmpty()) {
                return this;
            }
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        /** A string written even when empty, as the API's "force" fields are. */
        Writer stringAlways(int field, String value) {
            return bytesAlways(field, (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
        }

        Writer bytes(int field, byte[] value) {
            if (value.length == 0) {
                return this;
            }
            return bytesAlways(field, value);
        }

        Writer message(int field, Writer nested) {
            return bytesAlways(field, nested.toByteArray());
        }

        private Writer bytesAlways(int field, byte[] value) {
            tag(field, 2);
            raw(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }

        private void tag(int field, int wireType) {
            raw(((long) field << 3) | wireType);
        }

        private void raw(long value) {
            while ((value & ~0x7FL) != 0) {
                out.write((int) ((value & 0x7F) | 0x80));
                value >>>= 7;
            }
            out.write((int) value);
        }

        private void littleEndian(int value) {
            out.write(value);
            out.write(value >>> 8);
            out.write(value >>> 16);
            out.write(value >>> 24);
        }
    }

    /**
     * One received message, read whole: every field's values by number. Varints and 32-bit
     * values are kept as longs (a float's bits included), length-delimited ones as bytes.
     */
    static final class Message {
        private final Map<Integer, List<Object>> fields = new HashMap<>();

        static Message parse(byte[] data) throws IOException {
            Message message = new Message();
            int[] position = {0};
            while (position[0] < data.length) {
                long tag = readVarint(data, position);
                int field = (int) (tag >>> 3);
                int wireType = (int) (tag & 7);
                if (field <= 0) {
                    throw new IOException("field number " + field);
                }
                Object value;
                switch (wireType) {
                    case 0:
                        value = readVarint(data, position);
                        break;
                    case 1:
                        need(data, position[0], 8);
                        long wide = 0;
                        for (int index = 7; index >= 0; index--) {
                            wide = (wide << 8) | (data[position[0] + index] & 0xFF);
                        }
                        position[0] += 8;
                        value = wide;
                        break;
                    case 2:
                        long length = readVarint(data, position);
                        if (length < 0 || length > data.length - position[0]) {
                            throw new IOException("field " + field + " runs past the message");
                        }
                        byte[] bytes = new byte[(int) length];
                        System.arraycopy(data, position[0], bytes, 0, bytes.length);
                        position[0] += bytes.length;
                        value = bytes;
                        break;
                    case 5:
                        need(data, position[0], 4);
                        long narrow = (data[position[0]] & 0xFFL)
                                | (data[position[0] + 1] & 0xFFL) << 8
                                | (data[position[0] + 2] & 0xFFL) << 16
                                | (data[position[0] + 3] & 0xFFL) << 24;
                        position[0] += 4;
                        value = narrow;
                        break;
                    default:
                        throw new IOException("wire type " + wireType);
                }
                message.fields.computeIfAbsent(field, unused -> new ArrayList<>()).add(value);
            }
            return message;
        }

        long number(int field) {
            Object value = last(field);
            return value instanceof Long ? (Long) value : 0L;
        }

        boolean bool(int field) {
            return number(field) != 0;
        }

        float floating(int field) {
            return Float.intBitsToFloat((int) number(field));
        }

        byte[] bytes(int field) {
            Object value = last(field);
            return value instanceof byte[] ? (byte[]) value : new byte[0];
        }

        String string(int field) {
            return new String(bytes(field), StandardCharsets.UTF_8);
        }

        boolean has(int field) {
            return fields.containsKey(field);
        }

        private Object last(int field) {
            List<Object> values = fields.get(field);
            return values == null ? null : values.get(values.size() - 1);
        }

        private static void need(byte[] data, int position, int count) throws IOException {
            if (data.length - position < count) {
                throw new IOException("the message ends inside a field");
            }
        }

        private static long readVarint(byte[] data, int[] position) throws IOException {
            long value = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (position[0] >= data.length) {
                    throw new IOException("the message ends inside a number");
                }
                int next = data[position[0]++] & 0xFF;
                value |= (long) (next & 0x7F) << shift;
                if ((next & 0x80) == 0) {
                    return value;
                }
            }
            throw new IOException("a number longer than ten bytes");
        }
    }

    /** A message as it travels: its type number and its encoded fields. */
    static final class Packet {
        final int type;
        final byte[] payload;

        Packet(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    /** A plaintext frame: the zero byte, the payload's size, the type, the payload. */
    static byte[] plaintextFrame(int type, byte[] payload) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 8);
        frame.write(PLAINTEXT_INDICATOR);
        writeVarint(frame, payload.length);
        writeVarint(frame, type);
        frame.write(payload, 0, payload.length);
        return frame.toByteArray();
    }

    /** Reads a plaintext frame whose zero byte has already been read. */
    static Packet readPlaintextFrame(InputStream in) throws IOException {
        long size = readStreamVarint(in);
        long type = readStreamVarint(in);
        if (size > MAX_MESSAGE || type > 0xFFFF) {
            throw new IOException("a plaintext frame of " + size + " bytes, type " + type);
        }
        return new Packet((int) type, readFully(in, (int) size));
    }

    /** A Noise frame: the indicator byte and the payload's size in two bytes, big-endian. */
    static byte[] noiseFrame(byte[] payload) {
        byte[] frame = new byte[3 + payload.length];
        frame[0] = NOISE_INDICATOR;
        frame[1] = (byte) (payload.length >>> 8);
        frame[2] = (byte) payload.length;
        System.arraycopy(payload, 0, frame, 3, payload.length);
        return frame;
    }

    /** Reads a Noise frame's size and payload, its indicator byte already read. */
    static byte[] readNoiseFrame(InputStream in, int limit) throws IOException {
        int size = (readByte(in) << 8) | readByte(in);
        if (size > limit) {
            throw new IOException("a frame of " + size + " bytes, more than " + limit);
        }
        return readFully(in, size);
    }

    static int readByte(InputStream in) throws IOException {
        int value = in.read();
        if (value < 0) {
            throw new EOFException();
        }
        return value;
    }

    static byte[] readFully(InputStream in, int size) throws IOException {
        byte[] data = new byte[size];
        int read = 0;
        while (read < size) {
            int count = in.read(data, read, size - read);
            if (count < 0) {
                throw new EOFException();
            }
            read += count;
        }
        return data;
    }

    private static long readStreamVarint(InputStream in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int next = readByte(in);
            value |= (long) (next & 0x7F) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("a frame size longer than five bytes");
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }
}
