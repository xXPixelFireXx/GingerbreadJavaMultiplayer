package com.gingerbread.multiplayer.world;

import com.gingerbread.multiplayer.pack.PackRegistry;

import java.io.ByteArrayInputStream;

public final class WorldStateTest {
    private WorldStateTest() {
    }

    public static void main(String[] args) {
        testWorldBoundsAndBlockUpdates();
        testChunkSliceAccumulation();
        testEntityLifecycle();
        testInventorySwap();
        testVoxelRaycast();
        System.out.println("world state tests passed");
    }

    private static void testWorldBoundsAndBlockUpdates() {
        WorldState world = new WorldState();
        world.setBlock(-32, -64, -32, 65535);
        check(world.getBlock(-32, -64, -32) == 65535, "unsigned block ID");
        check(world.getBlock(48, -64, -32) == 0, "outside world reads as air");
        world.setBlock(-32, -64, -32, 0);
        check(world.getBlock(-32, -64, -32) == 0, "block update to air");
    }

    private static void testChunkSliceAccumulation() {
        WorldState world = new WorldState();
        short[] lower = new short[16 * 16 * 2];
        short[] upper = new short[16 * 16 * 2];
        short[] restarted = new short[16 * 16 * 2];
        java.util.Arrays.fill(lower, (short) 4);
        java.util.Arrays.fill(upper, (short) 5);
        java.util.Arrays.fill(restarted, (short) 6);

        world.applyChunkSlice(0, 0, 0, -64, -63, lower);
        world.applyChunkSlice(0, 0, 0, -62, -61, upper);
        check(world.getBlock(0, -64, 0) == 4, "lower slice remains loaded");
        check(world.getBlock(0, -62, 0) == 5, "next slice is loaded");

        world.applyChunkSlice(0, 0, 0, -64, -63, restarted);
        check(world.getBlock(0, -64, 0) == 6, "new sync replaces old snapshot");
        check(world.getBlock(0, -62, 0) == 0, "new sync clears stale slices");
    }

    private static void testEntityLifecycle() {
        WorldState world = new WorldState();
        world.updateEntity(17, 1, 10, 1, 2, 3, 90, 0, false);
        int[] ids = new int[WorldState.MAX_ENTITIES];
        byte[] types = new byte[WorldState.MAX_ENTITIES];
        short[] mobIds = new short[WorldState.MAX_ENTITIES];
        float[] positions = new float[WorldState.MAX_ENTITIES * 5];
        check(world.copyEntitiesTo(ids, types, mobIds, positions) == 1,
                "entity inserted");
        check(ids[0] == 17 && types[0] == 1, "entity identity");
        check((mobIds[0] & 0xffff) == 10 && positions[3] == 90,
                "entity data");
        world.updateEntity(17, 1, 10, 0, 0, 0, 0, 0, true);
        check(world.copyEntitiesTo(ids, types, mobIds, positions) == 0,
                "entity removed");
    }

    private static void testInventorySwap() {
        WorldState world = new WorldState();
        world.setInventorySlot(0, 40000, 3, 2);
        world.setInventorySlot(35, 7, 9, 1);
        world.swapInventorySlots(0, 35);
        check(world.getInventoryId(0) == 7 && world.getInventoryCount(0) == 9,
                "destination slot after swap");
        check(world.getInventoryId(35) == 40000
                && world.getInventoryState(35) == 2, "source slot after swap");
    }

    private static void testVoxelRaycast() {
        try {
            PackRegistry registry = PackRegistry.read(new ByteArrayInputStream(
                    ("0\tBLOCK\tair\t0\t0\t0\ttrue\tfalse\n"
                    + "1\tBLOCK\tstone\t1\t1\t1\tfalse\ttrue\n")
                    .getBytes("UTF-8")));
            WorldState world = new WorldState();
            world.setBlock(-30, -64, -32, 1);
            int[] hit = new int[7];
            check(world.raycast(registry, -32.5f, -63.5f, -31.5f,
                    1, 0, 0, 5, hit), "ray hits block");
            check(hit[0] == -30 && hit[1] == -64 && hit[2] == -32,
                    "ray target coordinates");
            check(hit[3] == 4 && hit[4] == -31,
                    "ray face and placement coordinates");
            check(!world.raycast(registry, -32.5f, -63.5f, -31.5f,
                    0, 1, 0, 2, hit), "ray misses distant block");
        } catch (Exception exception) {
            throw new AssertionError("raycast test failed", exception);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("failed: " + label);
        }
    }
}
