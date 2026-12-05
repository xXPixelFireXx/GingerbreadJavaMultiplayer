package com.gingerbread.framework;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

public final class JpeChatPacketTest {
    private JpeChatPacketTest() {
    }

    public static void main(String[] args) throws Exception {
        testChatUsesUnsignedShortLengthAndUtf8();
        testChatLengthLimit();
        testPlayerSpawnUsesProtocol47Layout();
        System.out.println("JPE chat packet tests passed");
    }

    private static void testChatUsesUnsignedShortLengthAndUtf8()
            throws Exception {
        byte[] payload = Minecraft18Connection.encodeJpeString("A\u00e9");
        check(payload.length == 5, "UTF-8 bytes and length prefix");
        check((payload[0] & 0xff) == 0 && (payload[1] & 0xff) == 3,
                "JPE strings use a uint16 byte length");
        check(payload[2] == 'A' && (payload[3] & 0xff) == 0xc3
                && (payload[4] & 0xff) == 0xa9,
                "chat text is encoded as UTF-8");
    }

    private static void testChatLengthLimit() throws Exception {
        final StringBuilder oversized = new StringBuilder();
        int i;
        for (i = 0; i < 65536; i++) {
            oversized.append('a');
        }
        try {
            Minecraft18Connection.encodeJpeString(oversized.toString());
            throw new AssertionError("oversized JPE string must be rejected");
        } catch (IOException expected) {
            check("JPE string exceeds protocol limit".equals(
                    expected.getMessage()), "oversized string error");
        }
    }

    private static void testPlayerSpawnUsesProtocol47Layout() throws Exception {
        final byte[][] entityPacket = new byte[1][];
        Minecraft18Connection connection = new Minecraft18Connection("localhost",
                25565, "TestPlayer", new Minecraft18Connection.Listener() {
                    public void onPacket(int id, byte[] payload) {
                        if (id == 0x14) {
                            entityPacket[0] = payload;
                        }
                    }

                    public void onStatus(int status, String reason) {
                    }
                });
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        writeVarInt(output, 7);
        output.write(new byte[16]);
        output.writeInt(10 * 32);
        output.writeInt(64 * 32);
        output.writeInt(-5 * 32);
        output.writeByte(0);
        output.writeByte(0);
        output.writeShort(0);
        output.writeByte(0x7f);
        Method spawnPlayer = Minecraft18Connection.class.getDeclaredMethod(
                "spawnPlayer", DataInputStream.class);
        spawnPlayer.setAccessible(true);
        try {
            spawnPlayer.invoke(connection, new DataInputStream(
                    new ByteArrayInputStream(bytes.toByteArray())));
        } catch (InvocationTargetException exception) {
            throw new AssertionError("protocol-47 player spawn should parse",
                    exception.getCause());
        }

        check(entityPacket[0] != null, "player spawn emits an entity update");
        DataInputStream entity = new DataInputStream(
                new ByteArrayInputStream(entityPacket[0]));
        check(entity.readUnsignedShort() == 1, "one spawned player is emitted");
        entity.readInt();
        check(entity.readUnsignedByte() == 0, "spawned entity is a player");
        entity.readUnsignedShort();
        check(entity.readFloat() == 10.0f && entity.readFloat() == 64.0f
                && entity.readFloat() == -5.0f,
                "protocol-47 coordinates follow the UUID directly");
    }

    private static void writeVarInt(DataOutputStream output, int value)
            throws IOException {
        while ((value & 0xffffff80) != 0) {
            output.writeByte((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        output.writeByte(value);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("failed: " + label);
        }
    }
}
