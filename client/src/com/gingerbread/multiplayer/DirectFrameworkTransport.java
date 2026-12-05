package com.gingerbread.multiplayer;

import android.app.Activity;

import com.gingerbread.framework.FrameworkService;
import com.gingerbread.multiplayer.world.WorldState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.LinkedList;

final class DirectFrameworkTransport extends Thread
        implements GameActivity.NetworkActions, FrameworkService.Client {
    private static final int MAX_QUEUED_PACKETS = 256;
    private static final int MAX_WORLD_BLOCKS =
            80 * 80 * WorldState.MAX_WORLD_HEIGHT;

    private final GameActivity activity;
    private final WorldState world;
    private final Object queueLock = new Object();
    private final LinkedList<OutboundPacket> outgoing =
            new LinkedList<OutboundPacket>();
    private volatile FrameworkService service;
    private volatile boolean shutdown;
    private volatile boolean connected;
    private ConnectionDetails pendingConnection;

    DirectFrameworkTransport(GameActivity gameActivity, WorldState worldState) {
        super("DirectFrameworkTransport");
        if (gameActivity == null || worldState == null) {
            throw new IllegalArgumentException("activity and world must not be null");
        }
        activity = gameActivity;
        world = worldState;
        setDaemon(true);
        start();
    }

    void setService(FrameworkService frameworkService) {
        if (frameworkService == null) {
            throw new IllegalArgumentException("frameworkService must not be null");
        }
        service = frameworkService;
        ConnectionDetails pending;
        synchronized (queueLock) {
            pending = pendingConnection;
            pendingConnection = null;
        }
        if (pending != null && !shutdown) {
            beginConnection(frameworkService, pending);
        }
    }

    void onServiceDisconnected() {
        service = null;
        connected = false;
        activity.onConnectionStatus(2, "Embedded framework service disconnected");
    }

    public void connect(String host, int port, String username) {
        if (host == null || host.length() == 0 || port < 1 || port > 65535
                || username == null || username.length() == 0
                || username.length() > 16) {
            throw new IllegalArgumentException("invalid Minecraft connection parameters");
        }
        ConnectionDetails details = new ConnectionDetails(host, port, null,
                username);
        FrameworkService activeService = service;
        connected = false;
        synchronized (queueLock) {
            outgoing.clear();
            if (activeService == null) {
                pendingConnection = details;
            }
        }
        activity.onConnectionStatus(0, "Connecting to " + host + ":" + port);
        if (activeService != null) {
            beginConnection(activeService, details);
        }
    }

    public void connectWebSocket(String endpoint, String username) {
        if (endpoint == null || username == null || username.length() == 0
                || username.length() > 16) {
            throw new IllegalArgumentException(
                    "invalid Eaglercraft connection parameters");
        }
        ConnectionDetails details = new ConnectionDetails(null, 0, endpoint,
                username);
        FrameworkService activeService = service;
        connected = false;
        synchronized (queueLock) {
            outgoing.clear();
            if (activeService == null) {
                pendingConnection = details;
            }
        }
        activity.onConnectionStatus(0, "Connecting to " + endpoint);
        if (activeService != null) {
            beginConnection(activeService, details);
        }
    }

    private void beginConnection(FrameworkService activeService,
            ConnectionDetails details) {
        try {
            if (details.webSocketUrl == null) {
                activeService.connect(details.host, details.port,
                        details.username, this);
            } else {
                activeService.connectWebSocket(details.webSocketUrl,
                        details.username, this);
            }
        } catch (IllegalArgumentException exception) {
            activity.onConnectionStatus(2, exception.getMessage());
        }
    }

    public void disconnect() {
        connected = false;
        synchronized (queueLock) {
            pendingConnection = null;
            outgoing.clear();
        }
        FrameworkService activeService = service;
        if (activeService != null) {
            activeService.disconnect("Disconnected by user");
        } else {
            activity.onConnectionStatus(2, "Disconnected by user");
        }
    }

    public void shutdown() {
        shutdown = true;
        disconnect();
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        interrupt();
    }

    public void sendMove(float x, float y, float z, float yaw, float pitch,
            int flags) {
        if ((flags & ~7) != 0) {
            throw new IllegalArgumentException("unknown movement flags");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(21);
        DataOutputStream output = new DataOutputStream(bytes);
        try {
            output.writeFloat(x);
            output.writeFloat(y);
            output.writeFloat(z);
            output.writeFloat(yaw);
            output.writeFloat(pitch);
            output.writeByte(flags);
            enqueue(0x02, bytes.toByteArray());
        } catch (IOException exception) {
            reportEncodingFailure(exception);
        }
    }

    public void sendBlockAction(int action, int x, int y, int z, int face,
            int hotbarSlot) {
        if (action < 0 || action > 2 || face < 0 || face > 255
                || hotbarSlot < 0 || hotbarSlot > 8) {
            throw new IllegalArgumentException("invalid block action");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(14);
        DataOutputStream output = new DataOutputStream(bytes);
        try {
            output.writeByte(action);
            output.writeInt(x);
            output.writeInt(y);
            output.writeInt(z);
            output.writeByte(face);
            output.writeByte(hotbarSlot);
            enqueue(0x03, bytes.toByteArray());
        } catch (IOException exception) {
            reportEncodingFailure(exception);
        }
    }

    public void selectHotbar(int slot) {
        if (slot < 0 || slot > 8) {
            throw new IllegalArgumentException("hotbar slot is out of range");
        }
        enqueue(0x05, new byte[] { (byte) slot });
    }

    public void swapInventory(int fromSlot, int toSlot) {
        if (fromSlot < 0 || fromSlot > 35 || toSlot < 0 || toSlot > 35) {
            throw new IllegalArgumentException("inventory slot is out of range");
        }
        enqueue(0x04, new byte[] { (byte) fromSlot, (byte) toSlot });
    }

    public void sendChat(String message) {
        if (message == null) {
            throw new IllegalArgumentException("message must not be null");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        try {
            writeString(output, message);
            enqueue(0x06, bytes.toByteArray());
        } catch (IOException exception) {
            reportEncodingFailure(exception);
        }
    }

    private void enqueue(int packetId, byte[] payload) {
        if (!connected || shutdown) {
            return;
        }
        synchronized (queueLock) {
            if (outgoing.size() >= MAX_QUEUED_PACKETS) {
                activity.onConnectionStatus(2,
                        "Framework outgoing packet queue is full");
                return;
            }
            outgoing.add(new OutboundPacket(packetId, payload));
            queueLock.notifyAll();
        }
    }

    public void run() {
        while (!shutdown) {
            OutboundPacket packet;
            synchronized (queueLock) {
                while (!shutdown && outgoing.isEmpty()) {
                    try {
                        queueLock.wait();
                    } catch (InterruptedException exception) {
                        if (shutdown) {
                            return;
                        }
                    }
                }
                if (shutdown) {
                    return;
                }
                packet = outgoing.removeFirst();
            }
            FrameworkService activeService = service;
            if (activeService == null || !connected) {
                continue;
            }
            try {
                activeService.sendPacket(packet.id, packet.payload);
            } catch (IOException exception) {
                activity.onConnectionStatus(2,
                        "Unable to send gameplay packet: "
                                + exception.getMessage());
            }
        }
    }

    public void onPacket(int id, byte[] payload) {
        try {
            handlePacket(id, payload);
        } catch (IOException exception) {
            connected = false;
            String detail = exception.getMessage();
            if (exception instanceof EOFException) {
                detail = "truncated payload (EOFException)";
            } else if (detail == null || detail.length() == 0) {
                detail = exception.getClass().getSimpleName();
            }
            String reason = "Invalid framework packet 0x"
                    + Integer.toHexString(id) + " (" + payload.length
                    + " bytes): " + detail;
            FrameworkService activeService = service;
            if (activeService != null) {
                activeService.disconnect(reason);
            } else {
                activity.onConnectionStatus(2, reason);
            }
        }
    }

    public void onStatus(int status, String reason) {
        if (status == 1) {
            connected = true;
        } else if (status == 2) {
            connected = false;
            synchronized (queueLock) {
                outgoing.clear();
            }
        }
        activity.onConnectionStatus(status, reason);
    }

    private void handlePacket(int id, byte[] payload) throws IOException {
        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(payload));
        switch (id) {
        case 0x10:
            int status = input.readUnsignedByte();
            if (status > 2) {
                throw new IOException("invalid connection status");
            }
            String reason = readString(input);
            requireEnd(input);
            onStatus(status, reason);
            break;
        case 0x11:
            handleChunkSlice(input);
            break;
        case 0x12:
            world.setBlock(input.readInt(), input.readInt(), input.readInt(),
                    input.readUnsignedShort());
            requireEnd(input);
            break;
        case 0x13:
            activity.onPlayerPosition(input.readFloat(), input.readFloat(),
                    input.readFloat(), input.readFloat(), input.readFloat(),
                    input.readFloat(), input.readUnsignedByte());
            requireEnd(input);
            break;
        case 0x14:
            handleEntities(input);
            break;
        case 0x15:
            handleInventory(input);
            break;
        case 0x16:
            activity.onChatReceived(readString(input));
            requireEnd(input);
            break;
        default:
            throw new IOException("unknown server packet ID: " + id);
        }
    }

    private void handleChunkSlice(DataInputStream input) throws IOException {
        int centerX = input.readInt();
        int centerZ = input.readInt();
        int radius = input.readUnsignedByte();
        int minimumY = input.readInt();
        int maximumY = input.readInt();
        int runCount = input.readUnsignedShort();
        if (radius > WorldState.MAX_RADIUS_CHUNKS || minimumY > maximumY
                || ((long) maximumY - minimumY + 1L)
                > WorldState.MAX_WORLD_HEIGHT) {
            throw new IOException("chunk slice exceeds client world limits");
        }
        int width = (radius * 2 + 1) * 16;
        long expectedLong = (long) width * width
                * ((long) maximumY - minimumY + 1L);
        if (expectedLong < 1 || expectedLong > MAX_WORLD_BLOCKS) {
            throw new IOException("chunk slice block count exceeds client memory limit");
        }
        int requiredRuns = (int) ((expectedLong + 65534L) / 65535L);
        if (runCount < requiredRuns || runCount > expectedLong
                || input.available() != runCount * 4) {
            throw new IOException("invalid chunk slice RLE length");
        }
        short[] decoded = new short[(int) expectedLong];
        int offset = 0;
        int run;
        for (run = 0; run < runCount; run++) {
            int runLength = input.readUnsignedShort();
            int blockId = input.readUnsignedShort();
            if (runLength == 0 || runLength > decoded.length - offset) {
                throw new IOException("invalid chunk slice RLE run");
            }
            java.util.Arrays.fill(decoded, offset, offset + runLength,
                    (short) blockId);
            offset += runLength;
        }
        requireEnd(input);
        if (offset != decoded.length) {
            throw new IOException("chunk slice RLE does not fill the declared volume");
        }
        world.applyChunkSlice(centerX, centerZ, radius, minimumY, maximumY,
                decoded);
    }

    private void handleEntities(DataInputStream input) throws IOException {
        int count = input.readUnsignedShort();
        if (count > WorldState.MAX_ENTITIES) {
            throw new IOException("entity batch exceeds client entity capacity");
        }
        int index;
        for (index = 0; index < count; index++) {
            int entityId = input.readInt();
            int type = input.readUnsignedByte();
            int mobId = input.readUnsignedShort();
            float x = input.readFloat();
            float y = input.readFloat();
            float z = input.readFloat();
            float yaw = input.readFloat();
            float pitch = input.readFloat();
            int removed = input.readUnsignedByte();
            if (type > 1 || removed > 1) {
                throw new IOException("invalid entity type or removal flag");
            }
            world.updateEntity(entityId, type, mobId, x, y, z, yaw, pitch,
                    removed == 1);
        }
        requireEnd(input);
    }

    private void handleInventory(DataInputStream input) throws IOException {
        int[] ids = new int[WorldState.INVENTORY_SLOTS];
        int[] counts = new int[WorldState.INVENTORY_SLOTS];
        int[] states = new int[WorldState.INVENTORY_SLOTS];
        int slot;
        for (slot = 0; slot < WorldState.INVENTORY_SLOTS; slot++) {
            ids[slot] = input.readUnsignedShort();
            counts[slot] = input.readUnsignedByte();
            states[slot] = input.readUnsignedByte();
        }
        requireEnd(input);
        world.setInventory(ids, counts, states);
        activity.onInventoryChanged();
    }

    private void reportEncodingFailure(IOException exception) {
        activity.onConnectionStatus(2,
                "Unable to encode gameplay packet: " + exception.getMessage());
    }

    private static void writeString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        if (bytes.length > 65535) {
            throw new IOException("UTF-8 string exceeds protocol limit");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "UTF-8");
    }

    private static void requireEnd(DataInputStream input) throws IOException {
        if (input.available() != 0) {
            throw new IOException("packet payload contains trailing bytes");
        }
    }

    private static final class ConnectionDetails {
        final String host;
        final int port;
        final String webSocketUrl;
        final String username;

        ConnectionDetails(String targetHost, int targetPort, String endpoint,
                String playerName) {
            host = targetHost;
            port = targetPort;
            webSocketUrl = endpoint;
            username = playerName;
        }
    }

    private static final class OutboundPacket {
        final int id;
        final byte[] payload;

        OutboundPacket(int packetId, byte[] packetPayload) {
            id = packetId;
            payload = packetPayload;
        }
    }
}
