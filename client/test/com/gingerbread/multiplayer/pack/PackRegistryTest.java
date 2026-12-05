package com.gingerbread.multiplayer.pack;

import java.io.ByteArrayInputStream;
import java.io.IOException;

public final class PackRegistryTest {
    private PackRegistryTest() {
    }

    public static void main(String[] args) throws Exception {
        testValidRegistry();
        testSupportsLargeAtlases();
        testRejectsDuplicateId();
        testRequiresAirAtZero();
        System.out.println("pack registry tests passed");
    }

    private static void testValidRegistry() throws Exception {
        String text = "0\tBLOCK\tair\t0\t0\t0\ttrue\tfalse\n"
                + "4095\tBLOCK\tglass\t1\t2\t3\ttrue\ttrue\n"
                + "65535\tITEM\trare_item\t255\t254\t253\tfalse\tfalse\n";
        PackRegistry registry = read(text);
        check(registry.size() == 3, "entry count");
        check(registry.getType(4095) == PackRegistry.TYPE_BLOCK, "type");
        check(registry.getUvSide(4095) == 2, "UV side");
        check(registry.isTransparent(4095), "transparency");
        check(registry.isSolid(4095), "solidity");
        check("rare_item".equals(registry.getName(65535)), "maximum ID");
        check(registry.hasTransparentBlocks(), "transparent block summary");
        check(!registry.contains(65536), "out-of-range lookup");
    }

    private static void testRejectsDuplicateId() throws Exception {
        String text = "0\tBLOCK\tair\t0\t0\t0\ttrue\tfalse\n"
                + "0\tBLOCK\tduplicate\t0\t0\t0\tfalse\ttrue\n";
        expectInvalid(text, "duplicate registry ID");
    }

    private static void testSupportsLargeAtlases() throws Exception {
        PackRegistry registry = read("0\tBLOCK\tair\t0\t0\t0\ttrue\tfalse\n"
                + "4095\tBLOCK\tlast_tile\t4095\t4095\t4095\tfalse\ttrue\n");
        check(registry.getUvTop(4095) == 4095, "maximum atlas tile");
        registry.validateTileReferences(PackRegistry.TYPE_BLOCK, 4096);
    }

    private static void testRequiresAirAtZero() throws Exception {
        expectInvalid("1\tBLOCK\tstone\t1\t1\t1\tfalse\ttrue\n",
                "registry ID 0");
    }

    private static PackRegistry read(String text) throws IOException {
        return PackRegistry.read(new ByteArrayInputStream(text.getBytes("UTF-8")));
    }

    private static void expectInvalid(String text, String expectedMessage)
            throws Exception {
        try {
            read(text);
            throw new AssertionError("invalid registry was accepted");
        } catch (IOException exception) {
            check(exception.getMessage().indexOf(expectedMessage) >= 0,
                    "invalid-registry error message");
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("failed: " + label);
        }
    }
}
