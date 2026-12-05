package com.gingerbread.multiplayer.world;

import com.gingerbread.multiplayer.pack.PackRegistry;

import java.io.ByteArrayInputStream;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

public final class ChunkMesherTest {
    private ChunkMesherTest() {
    }

    public static void main(String[] args) throws Exception {
        PackRegistry registry = PackRegistry.read(new ByteArrayInputStream(
                ("0\tBLOCK\tair\t0\t0\t0\ttrue\tfalse\n"
                + "1\tBLOCK\tstone\t1\t1\t1\tfalse\ttrue\n"
                + "2\tBLOCK\tglass\t2\t2\t2\ttrue\tfalse\n")
                .getBytes("UTF-8")));
        WorldState world = new WorldState();
        int startX = -32;
        int startZ = -32;
        world.setBlock(startX, -64, startZ, 1);
        world.setBlock(startX + 1, -64, startZ, 1);

        ChunkMesher mesher = new ChunkMesher(registry, 16, 16,
                80 * 80 * WorldState.MAX_WORLD_HEIGHT);
        final int[] faces = new int[1];
        mesher.build(world, false, new ChunkMesher.MeshSink() {
            public void drawBatch(FloatBuffer vertexBuffer,
                    ShortBuffer indexBuffer, int batchFaces) {
                faces[0] += batchFaces;
                check(vertexBuffer.remaining() == batchFaces * 20,
                        "vertex buffer shape");
                check(indexBuffer.remaining() == batchFaces * 6,
                        "index buffer shape");
            }
        });
        check(faces[0] == 10, "shared opaque face is culled");

        world.setBlock(startX + 2, -64, startZ, 2);
        faces[0] = 0;
        mesher.build(world, false, new ChunkMesher.MeshSink() {
            public void drawBatch(FloatBuffer vertexBuffer,
                    ShortBuffer indexBuffer, int batchFaces) {
                faces[0] += batchFaces;
            }
        });
        check(faces[0] == 10, "opaque faces beside transparent blocks remain exposed");

        faces[0] = 0;
        mesher.build(world, true, new ChunkMesher.MeshSink() {
            public void drawBatch(FloatBuffer vertexBuffer,
                    ShortBuffer indexBuffer, int batchFaces) {
                faces[0] += batchFaces;
            }
        });
        check(faces[0] == 5, "transparent faces beside opaque blocks are culled");
        System.out.println("chunk mesher tests passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("failed: " + label);
        }
    }
}
