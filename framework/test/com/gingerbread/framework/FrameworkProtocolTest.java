package com.gingerbread.framework;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class FrameworkProtocolTest {
    private FrameworkProtocolTest() {
    }

    public static void main(String[] args) throws Exception {
        testWispFrameCodec();
        testJpeChatStringEncoding();
        testPlayerSpawnUsesProtocol47Layout();
        testOfflineMinecraftHandshakeAndMovement();
        System.out.println("framework protocol tests passed");
    }

    private static void testJpeChatStringEncoding() throws Exception {
        StringBuilder message = new StringBuilder();
        int i;
        for (i = 0; i < 110; i++) {
            message.append('a');
        }
        byte[] payload = Minecraft18Connection.encodeJpeString(
                message.toString());
        check(payload.length == 112, "chat payload includes its uint16 prefix");
        check((payload[0] & 0xff) == 0 && (payload[1] & 0xff) == 110,
                "JPE chat strings use a uint16 byte length");
        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(payload));
        int length = input.readUnsignedShort();
        byte[] decoded = new byte[length];
        input.readFully(decoded);
        check(message.toString().equals(new String(decoded, "UTF-8")),
                "JPE chat string round trips");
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

    private static void testWispFrameCodec() throws Exception {
        byte[] expected = new byte[] { 0, 3, 2, 1, 2 };
        byte[] encoded = PacketCodec.encode(2, new byte[] { 1, 2 });
        check(equal(expected, encoded), "WISP frame uses length/type/payload");
        PacketCodec.Packet packet = PacketCodec.decode(encoded);
        check(packet.id == 2 && packet.payload.length == 2
                && packet.payload[0] == 1 && packet.payload[1] == 2,
                "WISP data frame round trips");
        expectIOException(new RunnableWithException() {
            public void run() throws Exception {
                PacketCodec.decode(new byte[] { 0, 4, 2, 1 });
            }
        }, "truncated WISP frame is rejected");
    }

    private static void testOfflineMinecraftHandshakeAndMovement()
            throws Exception {
        final ServerSocket server = new ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"));
        final CountDownLatch joined = new CountDownLatch(1);
        final CountDownLatch chunkReceived = new CountDownLatch(1);
        final CountDownLatch inventoryReceived = new CountDownLatch(1);
        final CountDownLatch movementReceived = new CountDownLatch(1);
        final String[] serverFailure = new String[1];
        final String[] clientFailure = new String[1];
        final int[] chunkBlock = new int[] { -1, -1 };
        final int[] inventoryItems = new int[] { -1, -1 };
        final int[] chunkSliceCount = new int[1];
        final boolean[] oversizedChunkSlice = new boolean[1];
        Thread fakeServer = new Thread(new Runnable() {
            public void run() {
                Socket socket = null;
                try {
                    socket = server.accept();
                    DataInputStream input = new DataInputStream(
                            socket.getInputStream());
                    DataOutputStream output = new DataOutputStream(
                            socket.getOutputStream());
                    byte[] handshake = readMinecraftPacket(input);
                    check(packetId(handshake) == 0x00, "handshake packet ID");
                    DataInputStream handshakeBody = packetBody(handshake);
                    check(readVarInt(handshakeBody) == 47,
                            "handshake negotiates protocol 47");
                    readMinecraftString(handshakeBody);
                    handshakeBody.readUnsignedShort();
                    check(readVarInt(handshakeBody) == 2,
                            "handshake enters login state");

                    byte[] login = readMinecraftPacket(input);
                    check(packetId(login) == 0x00, "login start packet ID");
                    DataInputStream loginBody = packetBody(login);
                    check("TestPlayer".equals(readMinecraftString(loginBody)),
                            "login uses offline username");

                    writeMinecraftPacket(output, 0x02, new byte[0]);
                    ByteArrayOutputStream joinPayload = new ByteArrayOutputStream();
                    DataOutputStream join = new DataOutputStream(joinPayload);
                    join.writeInt(5);
                    join.writeByte(0);
                    join.writeByte(0);
                    join.writeByte(1);
                    join.writeByte(20);
                    writeMinecraftString(join, "default");
                    join.writeBoolean(false);
                    writeMinecraftPacket(output, 0x01, joinPayload.toByteArray());
                    writeMinecraftPacket(output, 0x21,
                            createOneSectionChunk());
                    writeMinecraftPacket(output, 0x21,
                            createHighEntropyChunk());
                    writeMinecraftPacket(output, 0x2f,
                            createSetSlot(36, 260, 2));
                    writeMinecraftPacket(output, 0x2f,
                            createSetSlot(37, 383, 200));

                    byte[] move = readMinecraftPacket(input);
                    check(packetId(move) == 0x06,
                            "movement maps to player position and look");
                    movementReceived.countDown();
                } catch (Exception exception) {
                    serverFailure[0] = exception.getMessage();
                } finally {
                    if (socket != null) {
                        try {
                            socket.close();
                        } catch (IOException ignored) {
                        }
                    }
                    try {
                        server.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "FakeMinecraft188Server");
        fakeServer.setDaemon(true);
        fakeServer.start();

        final CountDownLatch connected = new CountDownLatch(1);
        Minecraft18Connection connection = new Minecraft18Connection(
                "127.0.0.1", server.getLocalPort(), "TestPlayer",
                new Minecraft18Connection.Listener() {
                    public void onPacket(int id, byte[] payload) {
                        if (id == 0x11) {
                            chunkSliceCount[0]++;
                            if (payload.length + 1 > 65535) {
                                oversizedChunkSlice[0] = true;
                            }
                        }
                        if (id == 0x15) {
                            try {
                                DataInputStream inventory = new DataInputStream(
                                        new ByteArrayInputStream(payload));
                                inventoryItems[0] = inventory.readUnsignedShort();
                                inventory.readUnsignedByte();
                                inventory.readUnsignedByte();
                                inventoryItems[1] = inventory.readUnsignedShort();
                                if (inventoryItems[0] != 0
                                        && inventoryItems[1] != 0) {
                                    inventoryReceived.countDown();
                                }
                            } catch (IOException exception) {
                                clientFailure[0] = exception.getMessage();
                            }
                        }
                        if (id == 0x11 && chunkBlock[0] == -1) {
                            try {
                                DataInputStream slice = new DataInputStream(
                                        new ByteArrayInputStream(payload));
                                slice.readInt();
                                slice.readInt();
                                check(slice.readUnsignedByte() == 2,
                                        "compact chunk uses a bounded radius");
                                slice.readInt();
                                slice.readInt();
                                int runCount = slice.readUnsignedShort();
                                int[] decoded = new int[80 * 80 * 2];
                                int blockIndex = 0;
                                int run;
                                for (run = 0; run < runCount; run++) {
                                    int runLength = slice.readUnsignedShort();
                                    int blockId = slice.readUnsignedShort();
                                    int end = blockIndex + runLength;
                                    while (blockIndex < end
                                            && blockIndex < decoded.length) {
                                        decoded[blockIndex++] = blockId;
                                    }
                                }
                                chunkBlock[0] = decoded[32 * 80 + 32];
                                chunkBlock[1] = decoded[32 * 80 + 33];
                                chunkReceived.countDown();
                            } catch (IOException exception) {
                                clientFailure[0] = exception.getMessage();
                            }
                        }
                    }

                    public void onStatus(int status, String reason) {
                        if (status == 1) {
                            connected.countDown();
                        } else if (status == 2) {
                            clientFailure[0] = reason;
                        }
                    }
                });
        connection.start();
        if (!connected.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("offline login reaches Join Game: "
                    + clientFailure[0]);
        }
        if (!chunkReceived.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("Minecraft chunk data is converted to compact slices: "
                    + clientFailure[0]);
        }
        check(chunkBlock[0] == 16,
                "legacy stone block maps to its full-registry state ID");
        check(chunkBlock[1] == 17,
                "legacy block metadata remains available to select a variant");
        if (!inventoryReceived.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("Minecraft inventory item is converted: "
                    + clientFailure[0]);
        }
        check(inventoryItems[0] == 8192 + 260 * 16 + 2,
                "ordinary item damage maps to its registry variant ID");
        check(inventoryItems[1] == 45200,
                "extended spawn-egg metadata maps without truncation");
        ByteArrayOutputStream movePayload = new ByteArrayOutputStream(21);
        DataOutputStream move = new DataOutputStream(movePayload);
        move.writeFloat(1.0f);
        move.writeFloat(65.0f);
        move.writeFloat(-2.0f);
        move.writeFloat(90.0f);
        move.writeFloat(0.0f);
        move.writeByte(1);
        connection.handleJpe(0x02, movePayload.toByteArray());
        check(movementReceived.await(5, TimeUnit.SECONDS),
                "Minecraft movement packet reaches the server");
        check(chunkSliceCount[0] > 1 && chunkSliceCount[0] < 128,
                "chunk snapshots batch layers into bounded slices");
        check(!oversizedChunkSlice[0],
                "batched chunk slices fit the JPE frame limit");
        check(serverFailure[0] == null, "fake server completed without protocol error");
        connection.close();
    }

    private static byte[] readMinecraftPacket(DataInputStream input)
            throws IOException {
        int length = readVarInt(input);
        byte[] packet = new byte[length];
        input.readFully(packet);
        return packet;
    }

    private static void writeMinecraftPacket(DataOutputStream output, int id,
            byte[] payload) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream packet = new DataOutputStream(body);
        writeVarInt(packet, id);
        packet.write(payload);
        byte[] bytes = body.toByteArray();
        writeVarInt(output, bytes.length);
        output.write(bytes);
        output.flush();
    }

    private static byte[] createOneSectionChunk() throws IOException {
        ByteArrayOutputStream chunk = new ByteArrayOutputStream(12544);
        DataOutputStream data = new DataOutputStream(chunk);
        data.writeInt(0);
        data.writeInt(0);
        data.writeBoolean(true);
        data.writeShort(1);
        ByteArrayOutputStream contents = new ByteArrayOutputStream(12544);
        DataOutputStream sectionData = new DataOutputStream(contents);
        int block;
        for (block = 0; block < 4096; block++) {
            sectionData.writeByte(block == 0 ? 16 : (block == 1 ? 17 : 0));
            sectionData.writeByte(0);
        }
        sectionData.write(new byte[2048]);
        sectionData.write(new byte[2048]);
        sectionData.write(new byte[256]);
        byte[] raw = contents.toByteArray();
        writeVarInt(data, raw.length);
        data.write(raw);
        return chunk.toByteArray();
    }

    private static byte[] createHighEntropyChunk() throws IOException {
        ByteArrayOutputStream chunk = new ByteArrayOutputStream(200000);
        DataOutputStream data = new DataOutputStream(chunk);
        data.writeInt(0);
        data.writeInt(0);
        data.writeBoolean(true);
        data.writeShort(0xffff);
        ByteArrayOutputStream contents = new ByteArrayOutputStream(200000);
        DataOutputStream sectionData = new DataOutputStream(contents);
        int section;
        int block;
        for (section = 0; section < 16; section++) {
            for (block = 0; block < 4096; block++) {
                sectionData.writeByte((block & 1) == 0 ? 16 : 17);
                sectionData.writeByte(0);
            }
            sectionData.write(new byte[2048]);
            sectionData.write(new byte[2048]);
        }
        sectionData.write(new byte[256]);
        byte[] raw = contents.toByteArray();
        writeVarInt(data, raw.length);
        data.write(raw);
        return chunk.toByteArray();
    }

    private static byte[] createSetSlot(int slotNumber, int itemId, int damage)
            throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        DataOutputStream slot = new DataOutputStream(payload);
        slot.writeByte(0);
        slot.writeShort(slotNumber);
        slot.writeShort(itemId);
        slot.writeByte(1);
        slot.writeShort(damage);
        slot.writeByte(0);
        return payload.toByteArray();
    }

    private static DataInputStream packetBody(byte[] packet) {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(packet));
        try {
            readVarInt(input);
        } catch (IOException exception) {
            throw new AssertionError("packet omitted its identifier", exception);
        }
        return input;
    }

    private static int packetId(byte[] packet) throws IOException {
        return readVarInt(new DataInputStream(new ByteArrayInputStream(packet)));
    }

    private static void writeMinecraftString(DataOutputStream output,
            String value) throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static String readMinecraftString(DataInputStream input)
            throws IOException {
        int length = readVarInt(input);
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "UTF-8");
    }

    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        int position = 0;
        while (true) {
            int current = input.readUnsignedByte();
            value |= (current & 0x7f) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
            position += 7;
            if (position >= 35) {
                throw new IOException("test VarInt exceeds 5 bytes");
            }
        }
    }

    private static void writeVarInt(DataOutputStream output, int value)
            throws IOException {
        while ((value & 0xffffff80) != 0) {
            output.writeByte((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        output.writeByte(value);
    }

    private static boolean equal(byte[] left, byte[] right) {
        if (left.length != right.length) {
            return false;
        }
        int index;
        for (index = 0; index < left.length; index++) {
            if (left[index] != right[index]) {
                return false;
            }
        }
        return true;
    }

    private static void expectIOException(RunnableWithException runnable,
            String label) throws Exception {
        try {
            runnable.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("failed: " + label);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("failed: " + label);
        }
    }

    private interface RunnableWithException {
        void run() throws Exception;
    }
}
