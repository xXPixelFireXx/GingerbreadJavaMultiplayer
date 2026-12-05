package com.gingerbread.multiplayer.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Big-endian length-prefixed packet framing for protocol version 1.
 * The length includes the packet ID and payload, but excludes its own prefix.
 */
public final class PacketCodec {
    public static final int MAX_FRAME_LENGTH = 65535;

    private PacketCodec() {
    }

    public static final class Packet {
        public final int packetId;
        public final byte[] payload;

        private Packet(int packetId, byte[] payload) {
            this.packetId = packetId;
            this.payload = payload;
        }
    }

    public static byte[] encode(int packetId, byte[] payload) throws IOException {
        if (packetId < 0 || packetId > 255) {
            throw new IllegalArgumentException("packetId must be an unsigned 8-bit integer");
        }
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }

        int frameLength = payload.length + 1;
        if (frameLength > MAX_FRAME_LENGTH) {
            throw new IllegalArgumentException("packet exceeds maximum frame length");
        }

        ByteArrayOutputStream bytes = new ByteArrayOutputStream(frameLength + 2);
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeShort(frameLength);
        output.writeByte(packetId);
        output.write(payload);
        output.flush();
        return bytes.toByteArray();
    }

    public static void write(OutputStream stream, int packetId, byte[] payload)
            throws IOException {
        if (stream == null) {
            throw new IllegalArgumentException("stream must not be null");
        }
        byte[] frame = encode(packetId, payload);
        stream.write(frame);
        stream.flush();
    }

    /**
     * Reads one complete packet. A clean EOF before any prefix byte returns null;
     * EOF after a partial prefix or frame is reported as an IOException.
     */
    public static Packet read(InputStream stream) throws IOException {
        if (stream == null) {
            throw new IllegalArgumentException("stream must not be null");
        }
        DataInputStream input = new DataInputStream(stream);
        int firstLengthByte = input.read();
        if (firstLengthByte < 0) {
            return null;
        }

        int secondLengthByte = input.read();
        if (secondLengthByte < 0) {
            throw new IOException("truncated packet length prefix");
        }
        int frameLength = (firstLengthByte << 8) | secondLengthByte;
        if (frameLength < 1) {
            throw new IOException("frame length must include a packet ID");
        }

        int packetId = input.readUnsignedByte();
        byte[] payload = new byte[frameLength - 1];
        input.readFully(payload);
        return new Packet(packetId, payload);
    }
}
