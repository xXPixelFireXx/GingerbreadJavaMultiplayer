package com.gingerbread.framework;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

final class PacketCodec {
    static final int MAX_FRAME_LENGTH = 65535;

    static final class Packet {
        final int id;
        final byte[] payload;

        Packet(int packetId, byte[] packetPayload) {
            id = packetId;
            payload = packetPayload;
        }
    }

    private PacketCodec() {
    }

    static byte[] encode(int packetId, byte[] payload) throws IOException {
        if (packetId < 0 || packetId > 255 || payload == null
                || payload.length + 1 > MAX_FRAME_LENGTH) {
            throw new IOException("invalid WISP packet");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(payload.length + 3);
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeShort(payload.length + 1);
        output.writeByte(packetId);
        output.write(payload);
        return bytes.toByteArray();
    }

    static Packet decode(byte[] frame) throws IOException {
        if (frame == null || frame.length < 3) {
            throw new IOException("WISP frame is too short");
        }
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(frame));
        int length = input.readUnsignedShort();
        if (length < 1 || length != frame.length - 2) {
            throw new IOException("WISP frame length prefix does not match frame size");
        }
        int id = input.readUnsignedByte();
        byte[] payload = new byte[length - 1];
        input.readFully(payload);
        return new Packet(id, payload);
    }
}
