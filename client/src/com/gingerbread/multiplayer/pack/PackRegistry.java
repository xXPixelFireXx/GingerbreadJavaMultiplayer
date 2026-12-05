package com.gingerbread.multiplayer.pack;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * Compact lookup table for pack registry IDs. The input format is UTF-8 TSV:
 * id, type, name, top tile, side tile, bottom tile, transparent, solid.
 */
public final class PackRegistry {
    public static final int TYPE_BLOCK = 1;
    public static final int TYPE_ITEM = 2;
    public static final int TYPE_MOB = 3;

    private static final int REGISTRY_SIZE = 65536;

    private final String[] names = new String[REGISTRY_SIZE];
    private final byte[] types = new byte[REGISTRY_SIZE];
    private final short[] uvTop = new short[REGISTRY_SIZE];
    private final short[] uvSide = new short[REGISTRY_SIZE];
    private final short[] uvBottom = new short[REGISTRY_SIZE];
    private final byte[] flags = new byte[REGISTRY_SIZE];
    private int size;
    private boolean hasTransparentBlocks;

    private PackRegistry() {
    }

    /**
     * Parses a registry without closing the supplied stream.
     */
    public static PackRegistry read(InputStream input) throws IOException {
        if (input == null) {
            throw new IllegalArgumentException("input must not be null");
        }

        PackRegistry registry = new PackRegistry();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, "UTF-8"));
        String line;
        int lineNumber = 0;
        while ((line = reader.readLine()) != null) {
            lineNumber++;
            String trimmed = line.trim();
            if (trimmed.length() == 0 || trimmed.charAt(0) == '#') {
                continue;
            }

            String[] fields = line.split("\\t", -1);
            if (fields.length != 8) {
                throw invalidLine(lineNumber, "expected 8 tab-separated fields");
            }

            int id = parseNumber(fields[0], 0, 65535, lineNumber, "registry ID");
            int type = parseType(fields[1], lineNumber);
            String name = fields[2].trim();
            if (name.length() == 0) {
                throw invalidLine(lineNumber, "name must not be empty");
            }
            int top = parseNumber(fields[3], 0, 4095, lineNumber, "top UV tile");
            int side = parseNumber(fields[4], 0, 4095, lineNumber, "side UV tile");
            int bottom = parseNumber(fields[5], 0, 4095, lineNumber, "bottom UV tile");
            boolean transparent = parseBoolean(fields[6], lineNumber);
            boolean solid = parseBoolean(fields[7], lineNumber);

            if (registry.names[id] != null) {
                throw invalidLine(lineNumber, "duplicate registry ID " + id);
            }

            registry.names[id] = name;
            registry.types[id] = (byte) type;
            registry.uvTop[id] = (short) top;
            registry.uvSide[id] = (short) side;
            registry.uvBottom[id] = (short) bottom;
            registry.flags[id] = (byte) ((transparent ? 1 : 0) | (solid ? 2 : 0));
            registry.size++;
            if (type == TYPE_BLOCK && transparent) {
                registry.hasTransparentBlocks = true;
            }
        }

        if (registry.size == 0) {
            throw new IOException("registry contains no entries");
        }
        if (!"air".equals(registry.names[0]) || registry.types[0] != TYPE_BLOCK) {
            throw new IOException("registry ID 0 must be the BLOCK entry named air");
        }
        return registry;
    }

    public int size() {
        return size;
    }

    public boolean contains(int registryId) {
        return registryId >= 0 && registryId < REGISTRY_SIZE
                && names[registryId] != null;
    }

    public String getName(int registryId) {
        return contains(registryId) ? names[registryId] : null;
    }

    public int getType(int registryId) {
        return contains(registryId) ? types[registryId] : 0;
    }

    public int getUvTop(int registryId) {
        return contains(registryId) ? uvTop[registryId] & 0xffff : 0;
    }

    public int getUvSide(int registryId) {
        return contains(registryId) ? uvSide[registryId] & 0xffff : 0;
    }

    public int getUvBottom(int registryId) {
        return contains(registryId) ? uvBottom[registryId] & 0xffff : 0;
    }

    public boolean isTransparent(int registryId) {
        return contains(registryId) && (flags[registryId] & 1) != 0;
    }

    public boolean isSolid(int registryId) {
        return contains(registryId) && (flags[registryId] & 2) != 0;
    }

    public boolean hasTransparentBlocks() {
        return hasTransparentBlocks;
    }

    public void validateTileReferences(int registryType, int tileCount)
            throws IOException {
        if (registryType < TYPE_BLOCK || registryType > TYPE_MOB || tileCount < 1) {
            throw new IllegalArgumentException("invalid registry type or atlas tile count");
        }
        int id;
        for (id = 0; id < REGISTRY_SIZE; id++) {
            if (types[id] == registryType
                    && ((uvTop[id] & 0xffff) >= tileCount
                    || (uvSide[id] & 0xffff) >= tileCount
                    || (uvBottom[id] & 0xffff) >= tileCount)) {
                throw new IOException("registry UV tile is outside the atlas: "
                        + names[id]);
            }
        }
    }

    private static int parseType(String value, int lineNumber) throws IOException {
        String type = value.trim();
        if ("BLOCK".equals(type)) {
            return TYPE_BLOCK;
        }
        if ("ITEM".equals(type)) {
            return TYPE_ITEM;
        }
        if ("MOB".equals(type)) {
            return TYPE_MOB;
        }
        throw invalidLine(lineNumber, "type must be BLOCK, ITEM, or MOB");
    }

    private static int parseNumber(String value, int minimum, int maximum,
            int lineNumber, String fieldName) throws IOException {
        final int number;
        try {
            number = Integer.parseInt(value.trim());
        } catch (NumberFormatException exception) {
            throw invalidLine(lineNumber, "invalid " + fieldName);
        }
        if (number < minimum || number > maximum) {
            throw invalidLine(lineNumber, fieldName + " is out of range");
        }
        return number;
    }

    private static boolean parseBoolean(String value, int lineNumber)
            throws IOException {
        String booleanText = value.trim();
        if ("true".equals(booleanText)) {
            return true;
        }
        if ("false".equals(booleanText)) {
            return false;
        }
        throw invalidLine(lineNumber, "boolean fields must be true or false");
    }

    private static IOException invalidLine(int lineNumber, String message) {
        return new IOException("registry line " + lineNumber + ": " + message);
    }
}
