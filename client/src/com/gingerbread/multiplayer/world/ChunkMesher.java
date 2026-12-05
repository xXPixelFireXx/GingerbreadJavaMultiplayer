package com.gingerbread.multiplayer.world;

import com.gingerbread.multiplayer.pack.PackRegistry;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * Emits exposed block faces into reusable direct buffers. The buffers contain
 * XYZ and UV floats per vertex and unsigned-short triangle indices.
 */
public final class ChunkMesher {
    private static final int MAX_FACES_PER_BATCH = 1024;
    private static final int FLOATS_PER_VERTEX = 5;
    private static final int VERTICES_PER_FACE = 4;
    private static final int INDICES_PER_FACE = 6;

    private static final float[] CORNERS = {
        0, 1, 0,  1, 1, 0,  1, 1, 1,  0, 1, 1,
        0, 0, 1,  1, 0, 1,  1, 0, 0,  0, 0, 0,
        0, 0, 0,  0, 1, 0,  0, 1, 1,  0, 0, 1,
        1, 0, 1,  1, 1, 1,  1, 1, 0,  1, 0, 0,
        1, 0, 0,  1, 1, 0,  0, 1, 0,  0, 0, 0,
        0, 0, 1,  0, 1, 1,  1, 1, 1,  1, 0, 1
    };

    private final PackRegistry registry;
    private final int atlasTilesWide;
    private final int atlasTilesHigh;
    private final FloatBuffer vertices;
    private final ShortBuffer indices;
    private final short[] blockSnapshot;
    private final int[] worldInfo = new int[8];
    private WorldState snapshotWorld;
    private int snapshotRevision;
    private int faceCount;

    public interface MeshSink {
        void drawBatch(FloatBuffer vertexBuffer, ShortBuffer indexBuffer,
                int faces);
    }

    public ChunkMesher(PackRegistry registry, int tilesWide, int tilesHigh,
            int maximumBlockCount) {
        if (registry == null) {
            throw new IllegalArgumentException("registry must not be null");
        }
        if (tilesWide < 1 || tilesHigh < 1) {
            throw new IllegalArgumentException("invalid terrain atlas dimensions");
        }
        if (maximumBlockCount < 1) {
            throw new IllegalArgumentException("maximumBlockCount must be positive");
        }
        this.registry = registry;
        this.atlasTilesWide = tilesWide;
        this.atlasTilesHigh = tilesHigh;
        this.blockSnapshot = new short[maximumBlockCount];
        this.vertices = ByteBuffer.allocateDirect(
                MAX_FACES_PER_BATCH * VERTICES_PER_FACE
                        * FLOATS_PER_VERTEX * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        this.indices = ByteBuffer.allocateDirect(
                MAX_FACES_PER_BATCH * INDICES_PER_FACE * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
    }

    public void build(WorldState world, boolean transparentPass, MeshSink sink) {
        build(world, transparentPass, false, 0, 0, 0, 0, 0, sink);
    }

    public void buildNearby(WorldState world, boolean transparentPass,
            float centerX, float centerY, float centerZ, int horizontalRadius,
            int verticalRadius, MeshSink sink) {
        if (horizontalRadius < 1 || verticalRadius < 1) {
            throw new IllegalArgumentException("render bounds must be positive");
        }
        build(world, transparentPass, true, centerX, centerY, centerZ,
                horizontalRadius, verticalRadius, sink);
    }

    private void build(WorldState world, boolean transparentPass,
            boolean bounded, float centerX, float centerY, float centerZ,
            int horizontalRadius, int verticalRadius, MeshSink sink) {
        if (world == null || sink == null) {
            throw new IllegalArgumentException("world and sink must not be null");
        }
        if (snapshotWorld != world
                || snapshotRevision != world.getBlockRevision()) {
            if (!world.copyForMeshing(blockSnapshot, worldInfo)) {
                throw new IllegalStateException(
                        "world exceeds configured mesher capacity");
            }
            snapshotWorld = world;
            snapshotRevision = worldInfo[7];
        }

        int width = worldInfo[0];
        int height = worldInfo[1];
        int minimumY = worldInfo[2];
        long startX = ((long) worldInfo[3] - worldInfo[5]) * 16L;
        long startZ = ((long) worldInfo[4] - worldInfo[5]) * 16L;
        int firstX = 0;
        int lastX = width - 1;
        int firstY = 0;
        int lastY = height - 1;
        int firstZ = 0;
        int lastZ = width - 1;
        if (bounded) {
            firstX = clamp((int) Math.floor(centerX - horizontalRadius - startX),
                    0, width - 1);
            lastX = clamp((int) Math.floor(centerX + horizontalRadius - startX),
                    0, width - 1);
            firstY = clamp((int) Math.floor(centerY - verticalRadius - minimumY),
                    0, height - 1);
            lastY = clamp((int) Math.floor(centerY + verticalRadius - minimumY),
                    0, height - 1);
            firstZ = clamp((int) Math.floor(centerZ - horizontalRadius - startZ),
                    0, width - 1);
            lastZ = clamp((int) Math.floor(centerZ + horizontalRadius - startZ),
                    0, width - 1);
        }
        if (firstX > lastX || firstY > lastY || firstZ > lastZ) {
            return;
        }
        faceCount = 0;
        int y;
        int z;
        int x;
        for (y = firstY; y <= lastY; y++) {
            for (z = firstZ; z <= lastZ; z++) {
                for (x = firstX; x <= lastX; x++) {
                    int index = (y * width + z) * width + x;
                    int blockId = blockSnapshot[index] & 0xffff;
                    if (blockId == 0 || registry.getType(blockId) != PackRegistry.TYPE_BLOCK
                            || registry.isTransparent(blockId) != transparentPass) {
                        continue;
                    }

                    float worldX = (float) (startX + x);
                    float worldY = (float) ((long) minimumY + y);
                    float worldZ = (float) (startZ + z);
                    if (isVisible(blockSnapshot, index - width * width, y > 0)) {
                        emitFace(worldX, worldY, worldZ, blockId, 0);
                    }
                    if (isVisible(blockSnapshot, index + width * width,
                            y + 1 < height)) {
                        emitFace(worldX, worldY, worldZ, blockId, 1);
                    }
                    if (isVisible(blockSnapshot, index - width, z > 0)) {
                        emitFace(worldX, worldY, worldZ, blockId, 2);
                    }
                    if (isVisible(blockSnapshot, index + width, z + 1 < width)) {
                        emitFace(worldX, worldY, worldZ, blockId, 3);
                    }
                    if (isVisible(blockSnapshot, index - 1, x > 0)) {
                        emitFace(worldX, worldY, worldZ, blockId, 4);
                    }
                    if (isVisible(blockSnapshot, index + 1, x + 1 < width)) {
                        emitFace(worldX, worldY, worldZ, blockId, 5);
                    }
                    if (faceCount == MAX_FACES_PER_BATCH) {
                        flush(sink);
                    }
                }
            }
        }
        flush(sink);
    }

    private boolean isVisible(short[] blocks, int neighborIndex, boolean inBounds) {
        if (!inBounds) {
            return true;
        }
        int neighborId = blocks[neighborIndex] & 0xffff;
        return neighborId == 0 || registry.isTransparent(neighborId);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return value < minimum ? minimum : (value > maximum ? maximum : value);
    }

    private void emitFace(float x, float y, float z, int blockId, int face) {
        int textureTile;
        if (face == 0) {
            textureTile = registry.getUvBottom(blockId);
        } else if (face == 1) {
            textureTile = registry.getUvTop(blockId);
        } else {
            textureTile = registry.getUvSide(blockId);
        }
        int tileColumn = textureTile % atlasTilesWide;
        int tileRow = textureTile / atlasTilesWide;
        float u0 = tileColumn / (float) atlasTilesWide;
        float u1 = (tileColumn + 1) / (float) atlasTilesWide;
        float v0 = 1.0f - (tileRow + 1) / (float) atlasTilesHigh;
        float v1 = 1.0f - tileRow / (float) atlasTilesHigh;
        int baseVertex = faceCount * VERTICES_PER_FACE;
        int cornerOffset = face * 12;
        int vertex;
        for (vertex = 0; vertex < VERTICES_PER_FACE; vertex++) {
            int offset = cornerOffset + vertex * 3;
            vertices.put(x + CORNERS[offset]);
            vertices.put(y + CORNERS[offset + 1]);
            vertices.put(z + CORNERS[offset + 2]);
            vertices.put((vertex == 0 || vertex == 3) ? u0 : u1);
            vertices.put((vertex < 2) ? v1 : v0);
        }
        indices.put((short) baseVertex);
        indices.put((short) (baseVertex + 1));
        indices.put((short) (baseVertex + 2));
        indices.put((short) baseVertex);
        indices.put((short) (baseVertex + 2));
        indices.put((short) (baseVertex + 3));
        faceCount++;
    }

    private void flush(MeshSink sink) {
        if (faceCount == 0) {
            return;
        }
        vertices.position(0);
        vertices.limit(faceCount * VERTICES_PER_FACE * FLOATS_PER_VERTEX);
        indices.position(0);
        indices.limit(faceCount * INDICES_PER_FACE);
        sink.drawBatch(vertices, indices, faceCount);
        vertices.clear();
        indices.clear();
        faceCount = 0;
    }
}
