package com.gingerbread.framework;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Iterator;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

final class Minecraft18Connection extends Thread {
    interface Listener {
        void onPacket(int id, byte[] payload);
        void onStatus(int status, String reason);
    }

    private static final int MAX_MINECRAFT_PACKET = 2 * 1024 * 1024;
    private static final int CHUNK_RADIUS = 2;
    private static final int MAX_JPE_PAYLOAD_LENGTH = 65534;
    private static final int CHUNK_SLICE_HEADER_LENGTH = 19;
    private static final int CHUNK_RLE_RUN_LENGTH = 4;
    private static final int MAX_CHUNK_SLICE_RUNS =
            (MAX_JPE_PAYLOAD_LENGTH - CHUNK_SLICE_HEADER_LENGTH)
                    / CHUNK_RLE_RUN_LENGTH;
    private static final int ITEM_REGISTRY_BASE = 8192;
    private static final int MOB_REGISTRY_BASE = 50000;
    private final String host;
    private final int port;
    private final String webSocketUrl;
    private final String username;
    private final Listener listener;
    private final Object outputLock = new Object();
    private final short[] inventory = new short[36];
    private final byte[] inventoryCount = new byte[36];
    private final byte[] inventoryDamage = new byte[36];
    private final Map<Integer, Entity> entities = new HashMap<Integer, Entity>();
    private final Map<Long, short[]> chunks = new HashMap<Long, short[]>();
    private volatile Socket socket;
    private volatile EaglerWebSocket webSocket;
    private volatile boolean closed;
    private volatile boolean joined;
    private int compressionThreshold = -1;
    private short windowAction;
    private boolean hasSkyLight = true;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private float health = 20.0f;
    private int food = 20;
    private int centerChunkX;
    private int centerChunkZ;
    private boolean hasChunkCenter;
    private int playerEntityId;
    private int currentMovementFlags;

    Minecraft18Connection(String serverHost, int serverPort, String playerName,
            Listener packetListener) {
        this(serverHost, serverPort, null, playerName, packetListener);
    }

    Minecraft18Connection(String endpoint, String playerName,
            Listener packetListener) {
        this(null, 0, endpoint, playerName, packetListener);
    }

    private Minecraft18Connection(String serverHost, int serverPort,
            String endpoint, String playerName, Listener packetListener) {
        super("Minecraft188Connection");
        host = serverHost;
        port = serverPort;
        webSocketUrl = endpoint;
        username = playerName;
        listener = packetListener;
        setDaemon(true);
    }

    public void run() {
        try {
            DataInputStream input = null;
            if (webSocketUrl != null) {
                EaglerWebSocket connection = EaglerWebSocket.open(webSocketUrl);
                webSocket = connection;
                connection.performEaglerLogin(username);
            } else {
                Socket connection = new Socket();
                socket = connection;
                connection.connect(new InetSocketAddress(host, port), 10000);
                connection.setSoTimeout(0);
                sendHandshake(connection);
                sendPacket(connection, 0x00, stringPayload(username));
                input = new DataInputStream(connection.getInputStream());
            }
            boolean loggedIn = false;
            while (!closed) {
                McPacket packet = webSocket == null
                        ? readPacket(input) : readWebSocketPacket();
                if (packet == null) {
                    throw new EOFException("server closed the connection");
                }
                try {
                    if (!loggedIn) {
                        if (packet.id == 0x00) {
                            throw new IOException("Java server disconnected during login: "
                                    + readDisconnect(packet.payload));
                        }
                        if (packet.id == 0x01) {
                            throw new IOException("Online-mode server requires authentication; "
                                    + "this framework supports offline-mode only");
                        }
                        if (packet.id == 0x03) {
                            if (webSocket == null) {
                                DataInputStream compression = packet.input();
                                compressionThreshold = readVarInt(compression);
                                requireEnd(compression);
                            }
                            continue;
                        }
                        if (packet.id == 0x02) {
                            loggedIn = true;
                            continue;
                        }
                        throw new IOException("unexpected Minecraft login packet 0x"
                                + Integer.toHexString(packet.id));
                    }
                    handleServerPacket(packet);
                } catch (RuntimeException exception) {
                    throw new IOException("Unable to process Java 1.8.8 packet 0x"
                            + Integer.toHexString(packet.id) + ": "
                            + messageOf(exception), exception);
                }
            }
        } catch (IOException exception) {
            if (!closed) {
                listener.onStatus(2, messageOf(exception));
            }
        } finally {
            close();
        }
    }

    synchronized void handleJpe(int packetId, byte[] payload) throws IOException {
        if (!joined || closed) {
            throw new IOException("Minecraft session is not in the play state");
        }
        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(payload));
        if (packetId == 0x02) {
            double nextX = input.readFloat();
            double nextY = input.readFloat();
            double nextZ = input.readFloat();
            float nextYaw = input.readFloat();
            float nextPitch = input.readFloat();
            int flags = input.readUnsignedByte();
            requireEnd(input);
            if ((flags & ~7) != 0) {
                throw new IOException("unknown movement flags");
            }
            x = nextX;
            y = nextY;
            z = nextZ;
            yaw = nextYaw;
            pitch = nextPitch;
            refreshChunkCenter();
            updateMovementActions(flags);
            ByteArrayOutputStream body = new ByteArrayOutputStream(33);
            DataOutputStream output = new DataOutputStream(body);
            output.writeDouble(x);
            output.writeDouble(y);
            output.writeDouble(z);
            output.writeFloat(yaw);
            output.writeFloat(pitch);
            output.writeBoolean((flags & 1) != 0);
            sendPacket(0x06, body.toByteArray());
        } else if (packetId == 0x03) {
            int action = input.readUnsignedByte();
            int blockX = input.readInt();
            int blockY = input.readInt();
            int blockZ = input.readInt();
            int face = input.readUnsignedByte();
            input.readUnsignedByte();
            requireEnd(input);
            if (action > 2 || face > 5) {
                throw new IOException("invalid block action values");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream(10);
            DataOutputStream output = new DataOutputStream(body);
            writeVarInt(output, action == 0 ? 0 : 2);
            output.writeLong(packPosition(blockX, blockY, blockZ));
            output.writeByte(face);
            if (action == 2) {
                body.reset();
                writeVarInt(output, 0);
                output.writeLong(packPosition(blockX, blockY, blockZ));
                output.writeByte(face);
                output.writeShort(-1);
                output.writeByte(8);
                output.writeByte(8);
                output.writeByte(8);
                sendPacket(0x08, body.toByteArray());
            } else {
                sendPacket(0x07, body.toByteArray());
            }
        } else if (packetId == 0x04) {
            int from = input.readUnsignedByte();
            int to = input.readUnsignedByte();
            requireEnd(input);
            if (from > 35 || to > 35) {
                throw new IOException("inventory slot is out of range");
            }
            swapInventory(from, to);
        } else if (packetId == 0x05) {
            int slot = input.readUnsignedByte();
            requireEnd(input);
            if (slot > 8) {
                throw new IOException("hotbar slot is out of range");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream(2);
            new DataOutputStream(body).writeShort(slot);
            sendPacket(0x09, body.toByteArray());
        } else if (packetId == 0x06) {
            int length = input.readUnsignedShort();
            byte[] text = new byte[length];
            input.readFully(text);
            requireEnd(input);
            String chat = new String(text, "UTF-8");
            if (chat.length() > 100) {
                throw new IOException(
                        "chat message exceeds Java 1.8.8 limit of 100 characters");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream(text.length + 3);
            DataOutputStream output = new DataOutputStream(body);
            writeString(output, chat);
            sendPacket(0x01, body.toByteArray());
        } else {
            throw new IOException("unsupported JPE client packet ID: " + packetId);
        }
    }

    void close() {
        closed = true;
        joined = false;
        EaglerWebSocket activeWebSocket = webSocket;
        webSocket = null;
        if (activeWebSocket != null) {
            activeWebSocket.close();
        }
        Socket active = socket;
        socket = null;
        if (active != null) {
            try {
                active.close();
            } catch (IOException exception) {
                listener.onStatus(2, "Unable to close Java server socket: "
                        + exception.getMessage());
            }
        }
    }

    private void sendHandshake(Socket connection) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(body);
        writeVarInt(output, 47);
        writeString(output, host);
        output.writeShort(port);
        writeVarInt(output, 2);
        sendPacket(connection, 0x00, body.toByteArray());
    }

    private void handleServerPacket(McPacket packet) throws IOException {
        DataInputStream input = packet.input();
        switch (packet.id) {
        case 0x00:
            int keepAlive = readVarInt(input);
            requireEnd(input);
            ByteArrayOutputStream response = new ByteArrayOutputStream(5);
            writeVarInt(new DataOutputStream(response), keepAlive);
            sendPacket(0x00, response.toByteArray());
            break;
        case 0x01:
            readJoinGame(input);
            break;
        case 0x02:
            emitChat(jsonText(readString(input)));
            break;
        case 0x06:
            health = input.readFloat();
            food = readVarInt(input);
            input.readFloat();
            sendPosition();
            break;
        case 0x08:
            applyPosition(input);
            break;
        case 0x0c:
            spawnPlayer(input);
            break;
        case 0x0f:
            spawnMob(input);
            break;
        case 0x13:
            removeEntities(input);
            break;
        case 0x18:
            teleportEntity(input);
            break;
        case 0x15:
            moveEntity(input, false, false);
            break;
        case 0x16:
            moveEntity(input, true, false);
            break;
        case 0x17:
            moveEntity(input, true, true);
            break;
        case 0x21:
            readChunk(input);
            break;
        case 0x23:
            readBlockUpdate(input);
            break;
        case 0x2f:
            readInventorySlot(input);
            break;
        case 0x30:
            readInventory(input);
            break;
        case 0x32:
            acknowledgeWindowTransaction(input);
            break;
        case 0x40:
            throw new IOException("Java server disconnected: "
                    + jsonText(readString(input)));
        default:
            break;
        }
    }

    private void readJoinGame(DataInputStream input) throws IOException {
        playerEntityId = input.readInt();
        input.readByte();
        int dimension = input.readByte();
        input.readUnsignedByte();
        input.readUnsignedByte();
        readString(input);
        input.readBoolean();
        requireEnd(input);
        hasSkyLight = dimension == 0;
        joined = true;
        String destination = webSocketUrl == null
                ? host + ":" + port : webSocketUrl;
        listener.onStatus(1, "Connected to " + destination + " as " + username);
        sendInventory();
        sendPosition();
    }

    private synchronized void swapInventory(int from, int to) throws IOException {
        int sourceSlot = toMinecraftSlot(from);
        int targetSlot = toMinecraftSlot(to);
        Slot source = new Slot(inventory[from] & 0xffff,
                inventoryCount[from] & 0xff, inventoryDamage[from] & 0xff);
        Slot target = new Slot(inventory[to] & 0xffff,
                inventoryCount[to] & 0xff, inventoryDamage[to] & 0xff);
        sendWindowClick(sourceSlot, source);
        sendWindowClick(targetSlot, target);
        sendWindowClick(sourceSlot, new Slot(0, 0, 0));
    }

    private void updateMovementActions(int flags) throws IOException {
        int action;
        if (((flags ^ currentMovementFlags) & 2) != 0) {
            action = (flags & 2) != 0 ? 0 : 1;
            sendEntityAction(action);
        }
        if (((flags ^ currentMovementFlags) & 4) != 0) {
            action = (flags & 4) != 0 ? 3 : 4;
            sendEntityAction(action);
        }
        currentMovementFlags = flags;
    }

    private void sendEntityAction(int action) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(9);
        DataOutputStream output = new DataOutputStream(body);
        writeVarInt(output, playerEntityId);
        writeVarInt(output, action);
        writeVarInt(output, 0);
        sendPacket(0x0b, body.toByteArray());
    }

    private void sendWindowClick(int serverSlot, Slot clicked) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(16);
        DataOutputStream output = new DataOutputStream(body);
        output.writeByte(0);
        output.writeShort(serverSlot);
        output.writeByte(0);
        output.writeShort(++windowAction);
        output.writeByte(0);
        writeSlot(output, clicked);
        sendPacket(0x0e, body.toByteArray());
    }

    private void applyPosition(DataInputStream input) throws IOException {
        double serverX = input.readDouble();
        double serverY = input.readDouble();
        double serverZ = input.readDouble();
        float serverYaw = input.readFloat();
        float serverPitch = input.readFloat();
        int flags = input.readUnsignedByte();
        requireEnd(input);
        if ((flags & 1) != 0) {
            serverX += x;
        }
        if ((flags & 2) != 0) {
            serverY += y;
        }
        if ((flags & 4) != 0) {
            serverZ += z;
        }
        if ((flags & 8) != 0) {
            serverYaw += yaw;
        }
        if ((flags & 16) != 0) {
            serverPitch += pitch;
        }
        x = serverX;
        y = serverY;
        z = serverZ;
        yaw = serverYaw;
        pitch = serverPitch;
        refreshChunkCenter();
        ByteArrayOutputStream response = new ByteArrayOutputStream(33);
        DataOutputStream output = new DataOutputStream(response);
        output.writeDouble(x);
        output.writeDouble(y);
        output.writeDouble(z);
        output.writeFloat(yaw);
        output.writeFloat(pitch);
        output.writeBoolean(true);
        sendPacket(0x06, response.toByteArray());
        sendPosition();
    }

    private synchronized void readChunk(DataInputStream input) throws IOException {
        int chunkX = input.readInt();
        int chunkZ = input.readInt();
        boolean groundUp = input.readBoolean();
        int primaryMask = input.readUnsignedShort();
        int length = readVarInt(input);
        if (length < 0 || length > MAX_MINECRAFT_PACKET || length > input.available()) {
            throw new IOException("invalid Minecraft chunk data length");
        }
        byte[] chunkData = new byte[length];
        input.readFully(chunkData);
        requireEnd(input);
        DataInputStream sections = new DataInputStream(
                new ByteArrayInputStream(chunkData));
        short[] blocks = new short[16 * 16 * 256];
        int sectionCount = bitCount(primaryMask);
        int section;
        for (section = 0; section < 16; section++) {
            if ((primaryMask & (1 << section)) == 0) {
                continue;
            }
            int block;
            for (block = 0; block < 4096; block++) {
                int state = sections.readUnsignedByte()
                        | (sections.readUnsignedByte() << 8);
                int localX = block & 15;
                int localZ = (block >>> 4) & 15;
                int localY = section * 16 + (block >>> 8);
                blocks[localY * 256 + localZ * 16 + localX] =
                        (short) mapBlock(state >>> 4, state & 0x0f);
            }
        }
        skipFully(sections, sectionCount * 2048);
        if (hasSkyLight) {
            skipFully(sections, sectionCount * 2048);
        }
        if (groundUp) {
            skipFully(sections, 256);
        }
        if (sections.available() != 0) {
            throw new IOException("chunk payload contains trailing bytes");
        }
        if (!hasChunkCenter) {
            centerChunkX = chunkX;
            centerChunkZ = chunkZ;
            hasChunkCenter = true;
        }
        if (Math.abs(chunkX - centerChunkX) <= CHUNK_RADIUS
                && Math.abs(chunkZ - centerChunkZ) <= CHUNK_RADIUS) {
            chunks.put(Long.valueOf(chunkKey(chunkX, chunkZ)), blocks);
            sendChunkSlices();
        }
    }

    private synchronized void sendChunkSlices() throws IOException {
        int width = (CHUNK_RADIUS * 2 + 1) * 16;
        ByteArrayOutputStream runs = new ByteArrayOutputStream();
        ByteArrayOutputStream layerRuns = new ByteArrayOutputStream(
                width * width * CHUNK_RLE_RUN_LENGTH);
        DataOutputStream layerOutput = new DataOutputStream(layerRuns);
        int runCount = 0;
        int sliceMinimumY = 0;
        int y;
        for (y = 0; y < 256; y++) {
            layerRuns.reset();
            int layerRunCount = 0;
            int previousBlockId = -1;
            int runLength = 0;
            int localZ;
            for (localZ = 0; localZ < width; localZ++) {
                int chunkZ = centerChunkZ - CHUNK_RADIUS + localZ / 16;
                int blockZ = localZ & 15;
                int localX;
                for (localX = 0; localX < width; localX++) {
                    int chunkX = centerChunkX - CHUNK_RADIUS + localX / 16;
                    short[] chunk = chunks.get(Long.valueOf(
                            chunkKey(chunkX, chunkZ)));
                    int blockId = chunk == null ? 0
                            : chunk[y * 256 + blockZ * 16 + (localX & 15)]
                                    & 0xffff;
                    if (runLength == 0) {
                        previousBlockId = blockId;
                        runLength = 1;
                    } else if (blockId == previousBlockId) {
                        runLength++;
                    } else {
                        layerOutput.writeShort(runLength);
                        layerOutput.writeShort(previousBlockId);
                        layerRunCount++;
                        previousBlockId = blockId;
                        runLength = 1;
                    }
                }
            }
            layerOutput.writeShort(runLength);
            layerOutput.writeShort(previousBlockId);
            layerRunCount++;

            if (runCount > 0
                    && runCount + layerRunCount > MAX_CHUNK_SLICE_RUNS) {
                sendChunkSlice(sliceMinimumY, y - 1, runCount, runs);
                runs.reset();
                runCount = 0;
            }
            if (runCount == 0) {
                sliceMinimumY = y;
            }
            layerRuns.writeTo(runs);
            runCount += layerRunCount;
        }
        if (runCount > 0) {
            sendChunkSlice(sliceMinimumY, 255, runCount, runs);
        }
    }

    private void sendChunkSlice(int minimumY, int maximumY, int runCount,
            ByteArrayOutputStream runs) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream(
                CHUNK_SLICE_HEADER_LENGTH + runs.size());
        DataOutputStream output = new DataOutputStream(payload);
        output.writeInt(centerChunkX);
        output.writeInt(centerChunkZ);
        output.writeByte(CHUNK_RADIUS);
        output.writeInt(minimumY);
        output.writeInt(maximumY);
        output.writeShort(runCount);
        runs.writeTo(output);
        listener.onPacket(0x11, payload.toByteArray());
    }

    private synchronized void refreshChunkCenter() throws IOException {
        int nextX = floorChunk(x);
        int nextZ = floorChunk(z);
        if (hasChunkCenter && nextX == centerChunkX && nextZ == centerChunkZ) {
            return;
        }
        centerChunkX = nextX;
        centerChunkZ = nextZ;
        hasChunkCenter = true;
        Iterator<Map.Entry<Long, short[]>> iterator =
                chunks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, short[]> entry = iterator.next();
            long key = entry.getKey().longValue();
            int chunkX = (int) (key >> 32);
            int chunkZ = (int) key;
            if (Math.abs(chunkX - centerChunkX) > CHUNK_RADIUS
                    || Math.abs(chunkZ - centerChunkZ) > CHUNK_RADIUS) {
                iterator.remove();
            }
        }
        if (!chunks.isEmpty()) {
            sendChunkSlices();
        }
    }

    private static int floorChunk(double coordinate) {
        return (int) Math.floor(coordinate / 16.0);
    }

    private static long chunkKey(int x, int z) {
        return (((long) x) << 32) | (z & 0xffffffffL);
    }

    private synchronized void readBlockUpdate(DataInputStream input) throws IOException {
        long packed = input.readLong();
        int blockState = readVarInt(input);
        requireEnd(input);
        int blockX = (int) (packed >> 38);
        int blockY = (int) ((packed >> 26) & 0xfff);
        int blockZ = (int) (packed << 38 >> 38);
        ByteArrayOutputStream payload = new ByteArrayOutputStream(14);
        DataOutputStream output = new DataOutputStream(payload);
        output.writeInt(blockX);
        output.writeInt(blockY);
        output.writeInt(blockZ);
        output.writeShort(mapBlock(blockState >>> 4, blockState & 0x0f));
        listener.onPacket(0x12, payload.toByteArray());
        int chunkX = blockX >> 4;
        int chunkZ = blockZ >> 4;
        short[] chunk = chunks.get(Long.valueOf(chunkKey(chunkX, chunkZ)));
        if (chunk != null && blockY >= 0 && blockY < 256) {
            int localX = blockX & 15;
            int localZ = blockZ & 15;
            chunk[blockY * 256 + localZ * 16 + localX] =
                    (short) mapBlock(blockState >>> 4, blockState & 0x0f);
        }
    }

    private void spawnPlayer(DataInputStream input) throws IOException {
        int entityId = readVarInt(input);
        skipFully(input, 16);
        double entityX = input.readInt() / 32.0;
        double entityY = input.readInt() / 32.0;
        double entityZ = input.readInt() / 32.0;
        float entityYaw = angle(input.readByte());
        float entityPitch = angle(input.readByte());
        input.readShort();
        Entity entity = new Entity(0, 0, entityX, entityY, entityZ,
                entityYaw, entityPitch);
        addEntity(entityId, entity);
        sendEntity(entityId, entity, false);
    }

    private void spawnMob(DataInputStream input) throws IOException {
        int entityId = readVarInt(input);
        int mobType = input.readUnsignedByte();
        double entityX = input.readInt() / 32.0;
        double entityY = input.readInt() / 32.0;
        double entityZ = input.readInt() / 32.0;
        float entityYaw = angle(input.readByte());
        float entityPitch = angle(input.readByte());
        input.readByte();
        input.readShort();
        input.readShort();
        input.readShort();
        Entity entity = new Entity(1, mapMob(mobType), entityX, entityY,
                entityZ, entityYaw, entityPitch);
        addEntity(entityId, entity);
        sendEntity(entityId, entity, false);
    }

    private void teleportEntity(DataInputStream input) throws IOException {
        int entityId = readVarInt(input);
        Entity entity = entities.get(Integer.valueOf(entityId));
        double entityX = input.readInt() / 32.0;
        double entityY = input.readInt() / 32.0;
        double entityZ = input.readInt() / 32.0;
        float entityYaw = angle(input.readByte());
        float entityPitch = angle(input.readByte());
        input.readBoolean();
        if (entity != null) {
            entity.x = entityX;
            entity.y = entityY;
            entity.z = entityZ;
            entity.yaw = entityYaw;
            entity.pitch = entityPitch;
            sendEntity(entityId, entity, false);
        }
    }

    private void moveEntity(DataInputStream input, boolean hasLook,
            boolean hasMovement) throws IOException {
        int entityId = readVarInt(input);
        Entity entity = entities.get(Integer.valueOf(entityId));
        if (hasMovement) {
            double deltaX = input.readByte() / 32.0;
            double deltaY = input.readByte() / 32.0;
            double deltaZ = input.readByte() / 32.0;
            if (entity != null) {
                entity.x += deltaX;
                entity.y += deltaY;
                entity.z += deltaZ;
            }
        }
        if (hasLook) {
            float nextYaw = angle(input.readByte());
            float nextPitch = angle(input.readByte());
            if (entity != null) {
                entity.yaw = nextYaw;
                entity.pitch = nextPitch;
            }
        }
        input.readBoolean();
        requireEnd(input);
        if (entity != null) {
            sendEntity(entityId, entity, false);
        }
    }

    private void addEntity(int entityId, Entity entity) throws IOException {
        if (!entities.containsKey(Integer.valueOf(entityId))
                && entities.size() >= 128) {
            throw new IOException("entity count exceeds client limit of 128");
        }
        entities.put(Integer.valueOf(entityId), entity);
    }

    private void removeEntities(DataInputStream input) throws IOException {
        int count = readVarInt(input);
        if (count < 0 || count > 256) {
            throw new IOException("entity removal count exceeds limit");
        }
        int index;
        for (index = 0; index < count; index++) {
            int entityId = readVarInt(input);
            Entity entity = entities.remove(Integer.valueOf(entityId));
            if (entity != null) {
                sendEntity(entityId, entity, true);
            }
        }
        requireEnd(input);
    }

    private synchronized void readInventorySlot(DataInputStream input) throws IOException {
        int window = input.readByte();
        int slot = input.readShort();
        Slot item = readSlot(input);
        requireEnd(input);
        if (window == 0 && slot >= 9 && slot <= 44) {
            setInventorySlot(slot >= 36 ? slot - 36 : slot, item);
            sendInventory();
        }
    }

    private synchronized void readInventory(DataInputStream input) throws IOException {
        int window = input.readUnsignedByte();
        int count = input.readUnsignedShort();
        if (count > 128) {
            throw new IOException("inventory window exceeds slot limit");
        }
        int index;
        for (index = 0; index < count; index++) {
            Slot item = readSlot(input);
            if (window == 0 && index >= 9 && index <= 44) {
                setInventorySlot(index >= 36 ? index - 36 : index, item);
            }
        }

        requireEnd(input);
        if (window == 0) {
            sendInventory();
        }
    }

    private void acknowledgeWindowTransaction(DataInputStream input)
            throws IOException {
        int window = input.readByte();
        short action = input.readShort();
        boolean accepted = input.readBoolean();
        requireEnd(input);
        ByteArrayOutputStream body = new ByteArrayOutputStream(4);
        DataOutputStream output = new DataOutputStream(body);
        output.writeByte(window);
        output.writeShort(action);
        output.writeBoolean(accepted);
        sendPacket(0x0f, body.toByteArray());
    }

    private Slot readSlot(DataInputStream input) throws IOException {
        int itemId = input.readShort();
        if (itemId < 0) {
            return new Slot(0, 0, 0);
        }
        int count = input.readByte() & 0xff;
        int damage = input.readShort() & 0xffff;
        skipNbt(input, 0);
        return new Slot(mapItem(itemId, damage), count, 0);
    }

    private static void skipNbt(DataInputStream input, int depth)
            throws IOException {
        int type = input.readUnsignedByte();
        if (type == 0) {
            return;
        }
        if (type < 1 || type > 12 || depth > 32) {
            throw new IOException("invalid item NBT tag");
        }
        int nameLength = input.readUnsignedShort();
        skipFully(input, nameLength);
        skipNbtPayload(input, type, depth);
    }

    private static void skipNbtPayload(DataInputStream input, int type,
            int depth) throws IOException {
        switch (type) {
        case 1: skipFully(input, 1); return;
        case 2: skipFully(input, 2); return;
        case 3:
        case 5: skipFully(input, 4); return;
        case 4:
        case 6: skipFully(input, 8); return;
        case 7:
            skipArray(input, 1);
            return;
        case 8:
            skipFully(input, input.readUnsignedShort());
            return;
        case 9:
            int elementType = input.readUnsignedByte();
            int listLength = checkedNbtLength(input.readInt());
            if (elementType == 0 && listLength > 0) {
                throw new IOException("invalid item NBT list type");
            }
            int item;
            for (item = 0; item < listLength; item++) {
                skipNbtPayload(input, elementType, depth + 1);
            }
            return;
        case 10:
            int childType;
            while ((childType = input.readUnsignedByte()) != 0) {
                if (childType < 1 || childType > 12 || depth > 32) {
                    throw new IOException("invalid item NBT compound tag");
                }
                skipFully(input, input.readUnsignedShort());
                skipNbtPayload(input, childType, depth + 1);
            }
            return;
        case 11:
            skipArray(input, 4);
            return;
        case 12:
            skipArray(input, 8);
            return;
        default:
            throw new IOException("unsupported item NBT tag type: " + type);
        }
    }

    private static void skipArray(DataInputStream input, int elementSize)
            throws IOException {
        int length = checkedNbtLength(input.readInt());
        long bytes = (long) length * elementSize;
        if (bytes > MAX_MINECRAFT_PACKET) {
            throw new IOException("item NBT array exceeds packet limit");
        }
        skipFully(input, (int) bytes);
    }

    private static int checkedNbtLength(int length) throws IOException {
        if (length < 0 || length > MAX_MINECRAFT_PACKET) {
            throw new IOException("item NBT length exceeds packet limit");
        }
        return length;
    }

    private void writeSlot(DataOutputStream output, Slot slot) throws IOException {
        if (slot.id == 0 || slot.count == 0) {
            output.writeShort(-1);
            return;
        }
        output.writeShort(slot.id == 7 ? 260 : (slot.id == 8 ? 280 : -1));
        if (slot.id != 7 && slot.id != 8) {
            return;
        }
        output.writeByte(slot.count);
        output.writeShort(slot.damage);
        output.writeByte(0);
    }

    private static int toMinecraftSlot(int jpeSlot) {
        return jpeSlot < 9 ? jpeSlot + 36 : jpeSlot;
    }

    private synchronized void setInventorySlot(int slot, Slot value) {
        inventory[slot] = (short) value.id;
        inventoryCount[slot] = (byte) value.count;
        inventoryDamage[slot] = (byte) value.damage;
    }

    private synchronized void sendInventory() throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream(144);
        DataOutputStream output = new DataOutputStream(payload);
        int slot;
        for (slot = 0; slot < 36; slot++) {
            output.writeShort(inventory[slot] & 0xffff);
            output.writeByte(inventoryCount[slot] & 0xff);
            output.writeByte(inventoryDamage[slot] & 0xff);
        }
        listener.onPacket(0x15, payload.toByteArray());
    }

    private void sendEntity(int id, Entity entity, boolean removed)
            throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream(31);
        DataOutputStream output = new DataOutputStream(payload);
        output.writeShort(1);
        output.writeInt(id);
        output.writeByte(entity.type);
        output.writeShort(entity.mobId);
        output.writeFloat((float) entity.x);
        output.writeFloat((float) entity.y);
        output.writeFloat((float) entity.z);
        output.writeFloat(entity.yaw);
        output.writeFloat(entity.pitch);
        output.writeByte(removed ? 1 : 0);
        listener.onPacket(0x14, payload.toByteArray());
    }

    private void sendPosition() throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream(25);
        DataOutputStream output = new DataOutputStream(payload);
        output.writeFloat((float) x);
        output.writeFloat((float) y);
        output.writeFloat((float) z);
        output.writeFloat(yaw);
        output.writeFloat(pitch);
        output.writeFloat(health);
        output.writeByte(food);
        listener.onPacket(0x13, payload.toByteArray());
    }

    private void emitChat(String message) throws IOException {
        listener.onPacket(0x16, encodeJpeString(message));
    }

    static byte[] encodeJpeString(String value) throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        if (bytes.length > 65535) {
            throw new IOException("JPE string exceeds protocol limit");
        }
        ByteArrayOutputStream payload = new ByteArrayOutputStream(bytes.length + 2);
        DataOutputStream output = new DataOutputStream(payload);
        output.writeShort(bytes.length);
        output.write(bytes);
        return payload.toByteArray();
    }

    private void sendPacket(int packetId, byte[] payload) throws IOException {
        EaglerWebSocket activeWebSocket = webSocket;
        if (activeWebSocket != null) {
            activeWebSocket.sendMinecraftPacket(packetId, payload);
            return;
        }
        Socket active = socket;
        if (active == null || active.isClosed()) {
            throw new IOException("Minecraft socket is closed");
        }
        ByteArrayOutputStream packet = new ByteArrayOutputStream(payload.length + 5);
        DataOutputStream body = new DataOutputStream(packet);
        writeVarInt(body, packetId);
        body.write(payload);
        synchronized (outputLock) {
            writeFramedPacket(active, packet.toByteArray(), compressionThreshold);
        }
    }

    private static void sendPacket(Socket connection, int packetId,
            byte[] payload) throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream(payload.length + 5);
        DataOutputStream body = new DataOutputStream(packet);
        writeVarInt(body, packetId);
        body.write(payload);
        writeFramedPacket(connection, packet.toByteArray(), -1);
    }

    private static void writeFramedPacket(Socket connection, byte[] data,
            int threshold) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(data.length + 8);
        DataOutputStream output = new DataOutputStream(frame);
        if (threshold >= 0) {
            if (data.length >= threshold) {
                byte[] compressed = deflate(data);
                writeVarInt(output, data.length);
                output.write(compressed);
            } else {
                writeVarInt(output, 0);
                output.write(data);
            }
            data = frame.toByteArray();
            frame.reset();
            output = new DataOutputStream(frame);
        }
        writeVarInt(output, data.length);
        output.write(data);
        connection.getOutputStream().write(frame.toByteArray());
        connection.getOutputStream().flush();
    }

    private McPacket readPacket(DataInputStream input) throws IOException {
        int frameLength = readVarInt(input);
        if (frameLength < 1 || frameLength > MAX_MINECRAFT_PACKET) {
            throw new IOException("Minecraft packet length exceeds limit: "
                    + frameLength);
        }
        byte[] frame = new byte[frameLength];
        input.readFully(frame);
        if (compressionThreshold >= 0) {
            DataInputStream compressed = new DataInputStream(
                    new ByteArrayInputStream(frame));
            int uncompressedLength = readVarInt(compressed);
            if (uncompressedLength == 0) {
                byte[] remaining = new byte[compressed.available()];
                compressed.readFully(remaining);
                frame = remaining;
            } else {
                if (uncompressedLength > MAX_MINECRAFT_PACKET
                        || uncompressedLength < compressionThreshold) {
                    throw new IOException("invalid compressed Minecraft packet length");
                }
                byte[] contents = new byte[compressed.available()];
                compressed.readFully(contents);
                frame = inflate(contents, uncompressedLength);
                if (frame.length != uncompressedLength) {
                    throw new IOException("compressed Minecraft packet length mismatch");
                }
            }
        }
        DataInputStream packet = new DataInputStream(new ByteArrayInputStream(frame));
        int id = readVarInt(packet);
        byte[] payload = new byte[packet.available()];
        packet.readFully(payload);
        return new McPacket(id, payload);
    }

    private McPacket readWebSocketPacket() throws IOException {
        EaglerWebSocket activeWebSocket = webSocket;
        if (activeWebSocket == null) {
            throw new IOException("Eaglercraft WebSocket is closed");
        }
        EaglerWebSocket.MinecraftPacket packet =
                activeWebSocket.readMinecraftPacket();
        return new McPacket(packet.id, packet.payload);
    }

    private static byte[] inflate(byte[] compressed, int maximum)
            throws IOException {
        Inflater inflater = new Inflater();
        inflater.setInput(compressed);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(
                Math.min(maximum, 8192));
        byte[] buffer = new byte[4096];
        try {
            while (!inflater.finished()) {
                int length = inflater.inflate(buffer);
                if (length == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IOException("truncated compressed Minecraft data");
                    }
                    if (!inflater.finished()) {
                        throw new IOException("invalid compressed Minecraft data");
                    }
                }
                if (bytes.size() + length > maximum) {
                    throw new IOException("decompressed Minecraft data exceeds limit");
                }
                bytes.write(buffer, 0, length);
            }
            return bytes.toByteArray();
        } catch (java.util.zip.DataFormatException exception) {
            throw new IOException("invalid compressed Minecraft data: "
                    + exception.getMessage());
        } finally {
            inflater.end();
        }
    }

    private static byte[] deflate(byte[] data) throws IOException {
        Deflater deflater = new Deflater();
        deflater.setInput(data);
        deflater.finish();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(data.length);
        byte[] buffer = new byte[4096];
        try {
            while (!deflater.finished()) {
                int length = deflater.deflate(buffer);
                if (length == 0 && deflater.needsInput()) {
                    throw new IOException("unable to compress Minecraft packet");
                }
                bytes.write(buffer, 0, length);
            }
            return bytes.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static int bitCount(int value) {
        int count = 0;
        while (value != 0) {
            count += value & 1;
            value >>>= 1;
        }
        return count;
    }

    private static int mapBlock(int id, int metadata) {
        if (id <= 0 || id > 197) {
            return 0;
        }
        return id * 16 + (metadata & 0x0f);
    }

    private static int mapItem(int id, int damage) {
        if (id <= 0 || id > 2267) {
            return 0;
        }
        if (id == 383 && damage > 15 && damage <= 200) {
            return 45000 + damage;
        }
        return ITEM_REGISTRY_BASE + id * 16 + (damage & 0x0f);
    }

    private static int mapMob(int id) {
        return MOB_REGISTRY_BASE + (id & 0xff);
    }

    private static long packPosition(int x, int y, int z) {
        return (((long) x & 0x3ffffffL) << 38)
                | (((long) y & 0xfffL) << 26)
                | ((long) z & 0x3ffffffL);
    }

    private static float angle(byte value) {
        return (value & 0xff) * (360.0f / 256.0f);
    }

    private static byte[] stringPayload(String value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writeString(new DataOutputStream(bytes), value);
        return bytes.toByteArray();
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = readVarInt(input);
        if (length < 0 || length > 32767 * 4 || length > input.available()) {
            throw new IOException("invalid Minecraft string length");
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "UTF-8");
    }

    private static void writeString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        if (bytes.length > 32767 * 4) {
            throw new IOException("Minecraft string exceeds protocol limit");
        }
        writeVarInt(output, bytes.length);
        output.write(bytes);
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
                throw new IOException("Minecraft VarInt exceeds 5 bytes");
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

    private static String readDisconnect(byte[] payload) throws IOException {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(payload));
        return jsonText(readString(input));
    }

    private static String jsonText(String json) {
        StringBuilder text = new StringBuilder();
        int index = 0;
        while ((index = json.indexOf("\"text\"", index)) >= 0) {
            int colon = json.indexOf(':', index + 6);
            int quote = colon < 0 ? -1 : json.indexOf('"', colon + 1);
            if (quote < 0) {
                break;
            }
            int end = quote + 1;
            boolean escaped = false;
            while (end < json.length()) {
                char value = json.charAt(end);
                if (value == '"' && !escaped) {
                    break;
                }
                if (value == '\\' && !escaped) {
                    escaped = true;
                } else {
                    escaped = false;
                }
                end++;
            }
            if (end >= json.length()) {
                break;
            }
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(unescapeJson(json.substring(quote + 1, end)));
            index = end + 1;
        }
        return text.length() == 0 ? json : text.toString();
    }

    private static String unescapeJson(String value) {
        StringBuilder result = new StringBuilder(value.length());
        boolean escaped = false;
        int i;
        for (i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (escaped) {
                if (current == 'n') {
                    result.append('\n');
                } else if (current == 'r') {
                    result.append('\r');
                } else if (current == 't') {
                    result.append('\t');
                } else {
                    result.append(current);
                }
                escaped = false;
            } else if (current == '\\') {
                escaped = true;
            } else {
                result.append(current);
            }
        }
        if (escaped) {
            result.append('\\');
        }
        return result.toString();
    }

    private static void skipFully(DataInputStream input, int length)
            throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int skipped = input.skipBytes(remaining);
            if (skipped <= 0) {
                throw new EOFException("truncated Minecraft packet payload");
            }
            remaining -= skipped;
        }
    }

    private static void requireEnd(DataInputStream input) throws IOException {
        if (input.available() != 0) {
            throw new IOException("Minecraft packet contains trailing bytes");
        }
    }

    private static String messageOf(Throwable exception) {
        String message = exception.getMessage();
        return message == null || message.length() == 0
                ? exception.getClass().getName() : message;
    }

    private static final class McPacket {
        final int id;
        final byte[] payload;

        McPacket(int packetId, byte[] packetPayload) {
            id = packetId;
            payload = packetPayload;
        }

        DataInputStream input() {
            return new DataInputStream(new ByteArrayInputStream(payload));
        }
    }

    private static final class Entity {
        final int type;
        final int mobId;
        double x;
        double y;
        double z;
        float yaw;
        float pitch;

        Entity(int entityType, int registryId, double entityX, double entityY,
                double entityZ, float entityYaw, float entityPitch) {
            type = entityType;
            mobId = registryId;
            x = entityX;
            y = entityY;
            z = entityZ;
            yaw = entityYaw;
            pitch = entityPitch;
        }
    }

    private static final class Slot {
        final int id;
        final int count;
        final int damage;

        Slot(int itemId, int itemCount, int itemDamage) {
            id = itemId;
            count = itemCount;
            damage = itemDamage;
        }
    }
}
