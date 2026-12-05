package com.gingerbread.multiplayer.world;

import com.gingerbread.multiplayer.pack.PackRegistry;

import java.util.Arrays;

/**
 * Fixed-radius, primitive-array world and entity state shared by networking
 * and rendering threads.
 */
public final class WorldState {
    public static final int MAX_RADIUS_CHUNKS = 2;
    public static final int MAX_WORLD_HEIGHT = 384;
    public static final int MAX_ENTITIES = 128;
    public static final int INVENTORY_SLOTS = 36;

    private static final int CHUNK_SIZE = 16;
    private static final int PLAYER_SNAPSHOT_SIZE = 7;
    private static final int WORLD_INFO_SIZE = 8;

    private int centerChunkX;
    private int centerChunkZ;
    private int radiusChunks;
    private int width;
    private int height;
    private int minY;
    private int nextSliceY;
    private int blockRevision;
    private short[] blocks;

    private float playerX;
    private float playerY;
    private float playerZ;
    private float playerYaw;
    private float playerPitch;
    private float health = 20.0f;
    private int food = 20;

    private final int[] entityIds = new int[MAX_ENTITIES];
    private final byte[] entityTypes = new byte[MAX_ENTITIES];
    private final short[] entityMobIds = new short[MAX_ENTITIES];
    private final float[] entityPositions = new float[MAX_ENTITIES * 5];
    private int entityCount;

    private final short[] inventoryIds = new short[INVENTORY_SLOTS];
    private final byte[] inventoryCounts = new byte[INVENTORY_SLOTS];
    private final byte[] inventoryStates = new byte[INVENTORY_SLOTS];

    public WorldState() {
        configure(0, 0, MAX_RADIUS_CHUNKS, -64, 319);
    }

    public synchronized void configure(int chunkX, int chunkZ, int radius,
            int minimumY, int maximumY) {
        if (radius < 0 || radius > MAX_RADIUS_CHUNKS) {
            throw new IllegalArgumentException("radius exceeds client memory limit");
        }
        if (minimumY > maximumY
                || ((long) maximumY - (long) minimumY + 1L) > MAX_WORLD_HEIGHT) {
            throw new IllegalArgumentException("invalid world vertical range");
        }

        int nextWidth = (radius * 2 + 1) * CHUNK_SIZE;
        int nextHeight = maximumY - minimumY + 1;
        int nextCount = nextWidth * nextWidth * nextHeight;
        if (blocks == null || blocks.length != nextCount) {
            blocks = new short[nextCount];
        } else {
            Arrays.fill(blocks, (short) 0);
        }
        centerChunkX = chunkX;
        centerChunkZ = chunkZ;
        radiusChunks = radius;
        width = nextWidth;
        height = nextHeight;
        minY = minimumY;
        nextSliceY = minimumY;
        blockRevision++;
    }

    /**
     * Replaces the active volume. Input order is increasing Y, then Z, then X.
     */
    public synchronized void setChunkSlice(int chunkX, int chunkZ, int radius,
            int minimumY, int maximumY, short[] decodedBlocks) {
        if (decodedBlocks == null) {
            throw new IllegalArgumentException("decodedBlocks must not be null");
        }
        configure(chunkX, chunkZ, radius, minimumY, maximumY);
        if (decodedBlocks.length != blocks.length) {
            throw new IllegalArgumentException("chunk slice block count does not match bounds");
        }
        System.arraycopy(decodedBlocks, 0, blocks, 0, blocks.length);
        blockRevision++;
    }

    /**
     * Applies one vertical slice while retaining earlier slices in the sync.
     * A non-contiguous slice starts a new bounded world snapshot.
     */
    public synchronized void applyChunkSlice(int chunkX, int chunkZ, int radius,
            int minimumY, int maximumY, short[] decodedBlocks) {
        if (decodedBlocks == null || minimumY > maximumY
                || ((long) maximumY - minimumY + 1L) > MAX_WORLD_HEIGHT) {
            throw new IllegalArgumentException("invalid chunk slice");
        }
        int nextWidth = (radius * 2 + 1) * CHUNK_SIZE;
        long sliceHeight = (long) maximumY - minimumY + 1L;
        long expectedLength = (long) nextWidth * nextWidth * sliceHeight;
        if (radius < 0 || radius > MAX_RADIUS_CHUNKS
                || expectedLength != decodedBlocks.length) {
            throw new IllegalArgumentException("chunk slice block count does not match bounds");
        }

        boolean contiguous = blocks != null && chunkX == centerChunkX
                && chunkZ == centerChunkZ && radius == radiusChunks
                && minimumY == nextSliceY
                && (long) minimumY >= minY
                && (long) maximumY < (long) minY + height;
        if (!contiguous) {
            long worldMaximumY = (long) minimumY + MAX_WORLD_HEIGHT - 1L;
            if (worldMaximumY > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("chunk slice Y range is out of bounds");
            }
            configure(chunkX, chunkZ, radius, minimumY, (int) worldMaximumY);
        }

        int planeSize = width * width;
        int sliceHeightInt = (int) sliceHeight;
        int destinationOffset = (minimumY - minY) * planeSize;
        System.arraycopy(decodedBlocks, 0, blocks, destinationOffset,
                planeSize * sliceHeightInt);
        nextSliceY = maximumY == Integer.MAX_VALUE ? Integer.MAX_VALUE : maximumY + 1;
        blockRevision++;
    }

    public synchronized void setBlock(int worldX, int worldY, int worldZ,
            int registryId) {
        if (registryId < 0 || registryId > 65535) {
            throw new IllegalArgumentException("block registry ID is out of range");
        }
        int index = indexForWorldPosition(worldX, worldY, worldZ);
        if (index >= 0) {
            if ((blocks[index] & 0xffff) != registryId) {
                blocks[index] = (short) registryId;
                blockRevision++;
            }
        }
    }

    public synchronized int getBlock(int worldX, int worldY, int worldZ) {
        int index = indexForWorldPosition(worldX, worldY, worldZ);
        return index >= 0 ? blocks[index] & 0xffff : 0;
    }

    public synchronized void setPlayerPosition(float x, float y, float z,
            float yaw, float pitch) {
        playerX = x;
        playerY = y;
        playerZ = z;
        playerYaw = yaw;
        playerPitch = pitch;
    }

    public synchronized void setPlayerVitals(float newHealth, int newFood) {
        if (newFood < 0 || newFood > 255) {
            throw new IllegalArgumentException("food value is out of range");
        }
        health = newHealth;
        food = newFood;
    }

    public synchronized void copyPlayerSnapshot(float[] destination) {
        if (destination == null || destination.length < PLAYER_SNAPSHOT_SIZE) {
            throw new IllegalArgumentException("player snapshot buffer is too small");
        }
        destination[0] = playerX;
        destination[1] = playerY;
        destination[2] = playerZ;
        destination[3] = playerYaw;
        destination[4] = playerPitch;
        destination[5] = health;
        destination[6] = food;
    }

    public synchronized void updateEntity(int entityId, int entityType,
            int mobRegistryId, float x, float y, float z, float yaw,
            float pitch, boolean removed) {
        if (entityType < 0 || entityType > 1) {
            throw new IllegalArgumentException("unsupported entity type");
        }
        if (mobRegistryId < 0 || mobRegistryId > 65535) {
            throw new IllegalArgumentException("mob registry ID is out of range");
        }

        int index = findEntity(entityId);
        if (removed) {
            if (index >= 0) {
                removeEntityAt(index);
            }
            return;
        }
        if (index < 0) {
            if (entityCount == MAX_ENTITIES) {
                throw new IllegalStateException("entity table is full");
            }
            index = entityCount++;
        }
        entityIds[index] = entityId;
        entityTypes[index] = (byte) entityType;
        entityMobIds[index] = (short) mobRegistryId;
        int position = index * 5;
        entityPositions[position] = x;
        entityPositions[position + 1] = y;
        entityPositions[position + 2] = z;
        entityPositions[position + 3] = yaw;
        entityPositions[position + 4] = pitch;
    }

    public synchronized int copyEntitiesTo(int[] ids, byte[] types,
            short[] mobIds, float[] positions) {
        if (ids == null || types == null || mobIds == null || positions == null
                || ids.length < entityCount || types.length < entityCount
                || mobIds.length < entityCount || positions.length < entityCount * 5) {
            throw new IllegalArgumentException("entity snapshot buffers are too small");
        }
        System.arraycopy(entityIds, 0, ids, 0, entityCount);
        System.arraycopy(entityTypes, 0, types, 0, entityCount);
        System.arraycopy(entityMobIds, 0, mobIds, 0, entityCount);
        System.arraycopy(entityPositions, 0, positions, 0, entityCount * 5);
        return entityCount;
    }

    public synchronized void setInventorySlot(int slot, int registryId,
            int count, int state) {
        checkSlot(slot);
        if (registryId < 0 || registryId > 65535
                || count < 0 || count > 255 || state < 0 || state > 255) {
            throw new IllegalArgumentException("inventory value is out of range");
        }
        inventoryIds[slot] = (short) registryId;
        inventoryCounts[slot] = (byte) count;
        inventoryStates[slot] = (byte) state;
    }

    public synchronized void swapInventorySlots(int fromSlot, int toSlot) {
        checkSlot(fromSlot);
        checkSlot(toSlot);
        short item = inventoryIds[fromSlot];
        inventoryIds[fromSlot] = inventoryIds[toSlot];
        inventoryIds[toSlot] = item;
        byte count = inventoryCounts[fromSlot];
        inventoryCounts[fromSlot] = inventoryCounts[toSlot];
        inventoryCounts[toSlot] = count;
        byte state = inventoryStates[fromSlot];
        inventoryStates[fromSlot] = inventoryStates[toSlot];
        inventoryStates[toSlot] = state;
    }

    public synchronized void setInventory(int[] ids, int[] counts, int[] states) {
        if (ids == null || counts == null || states == null
                || ids.length != INVENTORY_SLOTS
                || counts.length != INVENTORY_SLOTS
                || states.length != INVENTORY_SLOTS) {
            throw new IllegalArgumentException("inventory sync must contain 36 slots");
        }
        int slot;
        for (slot = 0; slot < INVENTORY_SLOTS; slot++) {
            if (ids[slot] < 0 || ids[slot] > 65535
                    || counts[slot] < 0 || counts[slot] > 255
                    || states[slot] < 0 || states[slot] > 255) {
                throw new IllegalArgumentException("inventory value is out of range");
            }
        }
        for (slot = 0; slot < INVENTORY_SLOTS; slot++) {
            inventoryIds[slot] = (short) ids[slot];
            inventoryCounts[slot] = (byte) counts[slot];
            inventoryStates[slot] = (byte) states[slot];
        }
    }

    /**
     * Traverses voxels using DDA. hit is [blockX, blockY, blockZ, face,
     * placeX, placeY, placeZ]; face uses the protocol block-face numbering.
     */
    public synchronized boolean raycast(PackRegistry registry, float originX,
            float originY, float originZ, float directionX, float directionY,
            float directionZ, float maximumDistance, int[] hit) {
        if (registry == null || hit == null || hit.length < 7
                || maximumDistance <= 0.0f
                || Float.isNaN(maximumDistance) || Float.isInfinite(maximumDistance)) {
            throw new IllegalArgumentException("invalid raycast input");
        }
        if (Float.isNaN(originX) || Float.isNaN(originY) || Float.isNaN(originZ)
                || Float.isInfinite(originX) || Float.isInfinite(originY)
                || Float.isInfinite(originZ)) {
            throw new IllegalArgumentException("ray origin must be finite");
        }
        float directionLength = (float) Math.sqrt(directionX * directionX
                + directionY * directionY + directionZ * directionZ);
        if (directionLength == 0.0f || Float.isNaN(directionLength)
                || Float.isInfinite(directionLength)) {
            throw new IllegalArgumentException("ray direction must be finite and nonzero");
        }
        float dx = directionX / directionLength;
        float dy = directionY / directionLength;
        float dz = directionZ / directionLength;
        int x = floorToInt(originX);
        int y = floorToInt(originY);
        int z = floorToInt(originZ);
        int previousX = x;
        int previousY = y;
        int previousZ = z;
        int face = 255;
        float deltaX = dx == 0.0f ? Float.POSITIVE_INFINITY : Math.abs(1.0f / dx);
        float deltaY = dy == 0.0f ? Float.POSITIVE_INFINITY : Math.abs(1.0f / dy);
        float deltaZ = dz == 0.0f ? Float.POSITIVE_INFINITY : Math.abs(1.0f / dz);
        int stepX = dx < 0.0f ? -1 : 1;
        int stepY = dy < 0.0f ? -1 : 1;
        int stepZ = dz < 0.0f ? -1 : 1;
        float maxX = initialRayBoundary(originX, x, dx, stepX);
        float maxY = initialRayBoundary(originY, y, dy, stepY);
        float maxZ = initialRayBoundary(originZ, z, dz, stepZ);
        float distance = 0.0f;
        while (distance <= maximumDistance) {
            int blockId = blockAtUnsafe(x, y, z);
            if (blockId != 0 && registry.getType(blockId) == PackRegistry.TYPE_BLOCK) {
                hit[0] = x;
                hit[1] = y;
                hit[2] = z;
                hit[3] = face;
                hit[4] = previousX;
                hit[5] = previousY;
                hit[6] = previousZ;
                return true;
            }
            previousX = x;
            previousY = y;
            previousZ = z;
            if (maxX <= maxY && maxX <= maxZ) {
                distance = maxX;
                maxX += deltaX;
                x += stepX;
                face = stepX > 0 ? 4 : 5;
            } else if (maxY <= maxZ) {
                distance = maxY;
                maxY += deltaY;
                y += stepY;
                face = stepY > 0 ? 0 : 1;
            } else {
                distance = maxZ;
                maxZ += deltaZ;
                z += stepZ;
                face = stepZ > 0 ? 2 : 3;
            }
        }
        return false;
    }

    public synchronized int getInventoryId(int slot) {
        checkSlot(slot);
        return inventoryIds[slot] & 0xffff;
    }

    public synchronized int getInventoryCount(int slot) {
        checkSlot(slot);
        return inventoryCounts[slot] & 0xff;
    }

    public synchronized int getInventoryState(int slot) {
        checkSlot(slot);
        return inventoryStates[slot] & 0xff;
    }

    /**
     * Copies a consistent block snapshot and its dimensions under one lock.
     * Returns false if the reusable destination is too small.
     * info is [width, height, minY, centerChunkX, centerChunkZ, radius, count,
     * block revision].
     */
    synchronized boolean copyForMeshing(short[] destination, int[] info) {
        if (info == null || info.length < WORLD_INFO_SIZE) {
            throw new IllegalArgumentException("world info buffer is too small");
        }
        if (destination == null || destination.length < blocks.length) {
            return false;
        }
        System.arraycopy(blocks, 0, destination, 0, blocks.length);
        info[0] = width;
        info[1] = height;
        info[2] = minY;
        info[3] = centerChunkX;
        info[4] = centerChunkZ;
        info[5] = radiusChunks;
        info[6] = blocks.length;
        info[7] = blockRevision;
        return true;
    }

    synchronized int getBlockRevision() {
        return blockRevision;
    }

    private int indexForWorldPosition(int worldX, int worldY, int worldZ) {
        long localY = (long) worldY - minY;
        long startX = ((long) centerChunkX - radiusChunks) * CHUNK_SIZE;
        long startZ = ((long) centerChunkZ - radiusChunks) * CHUNK_SIZE;
        long localX = (long) worldX - startX;
        long localZ = (long) worldZ - startZ;
        if (localY < 0 || localY >= height
                || localX < 0 || localX >= width
                || localZ < 0 || localZ >= width) {
            return -1;
        }
        return (int) ((localY * width + (int) localZ) * width + (int) localX);
    }

    private int blockAtUnsafe(int worldX, int worldY, int worldZ) {
        int index = indexForWorldPosition(worldX, worldY, worldZ);
        return index >= 0 ? blocks[index] & 0xffff : 0;
    }

    private static int floorToInt(float value) {
        double floored = Math.floor(value);
        if (floored < Integer.MIN_VALUE || floored > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("ray coordinate is out of range");
        }
        return (int) floored;
    }

    private static float initialRayBoundary(float origin, int cell,
            float direction, int step) {
        if (direction == 0.0f) {
            return Float.POSITIVE_INFINITY;
        }
        float boundary = step > 0 ? cell + 1.0f : cell;
        return Math.abs((boundary - origin) / direction);
    }

    private int findEntity(int entityId) {
        int index;
        for (index = 0; index < entityCount; index++) {
            if (entityIds[index] == entityId) {
                return index;
            }
        }
        return -1;
    }

    private void removeEntityAt(int index) {
        int remaining = entityCount - index - 1;
        if (remaining > 0) {
            System.arraycopy(entityIds, index + 1, entityIds, index, remaining);
            System.arraycopy(entityTypes, index + 1, entityTypes, index, remaining);
            System.arraycopy(entityMobIds, index + 1, entityMobIds, index, remaining);
            System.arraycopy(entityPositions, (index + 1) * 5,
                    entityPositions, index * 5, remaining * 5);
        }
        entityCount--;
    }

    private static void checkSlot(int slot) {
        if (slot < 0 || slot >= INVENTORY_SLOTS) {
            throw new IllegalArgumentException("inventory slot is out of range");
        }
    }
}
