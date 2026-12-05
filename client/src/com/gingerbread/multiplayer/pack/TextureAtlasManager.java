package com.gingerbread.multiplayer.pack;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.opengl.GLUtils;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

import javax.microedition.khronos.opengles.GL10;

/**
 * Loads one atlas at a time, uploads it to GL, and immediately recycles its
 * bitmap so decoded image memory is not retained alongside the GPU texture.
 */
public final class TextureAtlasManager {
    private static final String DEFAULT_PACK_ASSET_PATH = "default_pack";
    private static final int MAX_ATLAS_DIMENSION = 1024;
    private static final int TILE_SIZE = 16;

    private final Context context;
    private final File externalPackDirectory;
    private PackRegistry registry;
    private int terrainTextureId;
    private int itemsTextureId;
    private int playerTextureId;
    private int mobsTextureId;
    private int terrainTilesWide;
    private int terrainTilesHigh;
    private int mobsTilesWide;
    private int mobsTilesHigh;
    private boolean playerTextureIsSprite;

    public TextureAtlasManager(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        this.context = context.getApplicationContext();
        this.externalPackDirectory = new File(
                Environment.getExternalStorageDirectory(), "MCThinClient/pack");
    }

    /**
     * Call on the GL thread. The returned registry is the one used to select
     * opaque versus alpha-capable terrain texture storage.
     */
    public PackRegistry load(GL10 gl) throws IOException {
        if (gl == null) {
            throw new IllegalArgumentException("gl must not be null");
        }
        if (terrainTextureId != 0 || itemsTextureId != 0
                || playerTextureId != 0 || mobsTextureId != 0) {
            throw new IllegalStateException("texture pack is already loaded");
        }

        if (externalPackDirectory.exists() && !externalPackDirectory.isDirectory()) {
            throw new IOException("pack path is not a directory: "
                    + externalPackDirectory.getAbsolutePath());
        }

        registry = loadRegistry();
        try {
            Bitmap terrain = decodeAtlas("terrain.png",
                    registry.hasTransparentBlocks() ? Bitmap.Config.ARGB_4444
                            : Bitmap.Config.RGB_565, AtlasKind.TILE_GRID);
            terrainTilesWide = terrain.getWidth() / TILE_SIZE;
            terrainTilesHigh = terrain.getHeight() / TILE_SIZE;
            validateTileReferences(registry, PackRegistry.TYPE_BLOCK,
                    terrainTilesWide * terrainTilesHigh, terrain);
            terrainTextureId = upload(gl, terrain);
            Bitmap items = decodeAtlas("items.png", Bitmap.Config.ARGB_4444,
                    AtlasKind.TILE_GRID);
            validateTileReferences(registry, PackRegistry.TYPE_ITEM,
                    items.getWidth() / TILE_SIZE * (items.getHeight() / TILE_SIZE),
                    items);
            itemsTextureId = upload(gl, items);
            playerTextureId = upload(gl, decodePlayerTexture());
            Bitmap mobs = decodeAtlas("mobs.png", Bitmap.Config.ARGB_4444,
                    AtlasKind.MOBS);
            mobsTilesWide = mobs.getWidth() / TILE_SIZE;
            mobsTilesHigh = mobs.getHeight() / TILE_SIZE;
            validateTileReferences(registry, PackRegistry.TYPE_MOB,
                    mobsTilesWide * mobsTilesHigh, mobs);
            mobsTextureId = upload(gl, mobs);
        } catch (IOException exception) {
            release(gl);
            registry = null;
            throw exception;
        } catch (RuntimeException exception) {
            release(gl);
            registry = null;
            throw exception;
        }
        return registry;
    }

    public void release(GL10 gl) {
        if (gl == null) {
            throw new IllegalArgumentException("gl must not be null");
        }
        deleteTextureHandles(gl);
        clearTextureHandles();
    }

    public void discardTextureHandles() {
        clearTextureHandles();
    }

    private void deleteTextureHandles(GL10 gl) {
        deleteTexture(gl, terrainTextureId);
        deleteTexture(gl, itemsTextureId);
        deleteTexture(gl, playerTextureId);
        deleteTexture(gl, mobsTextureId);
    }

    private void clearTextureHandles() {
        terrainTextureId = 0;
        itemsTextureId = 0;
        playerTextureId = 0;
        mobsTextureId = 0;
        terrainTilesWide = 0;
        terrainTilesHigh = 0;
        mobsTilesWide = 0;
        mobsTilesHigh = 0;
        playerTextureIsSprite = false;
    }

    public PackRegistry getRegistry() {
        return registry;
    }

    public int getTerrainTextureId() {
        return terrainTextureId;
    }

    public int getItemsTextureId() {
        return itemsTextureId;
    }

    public int getPlayerTextureId() {
        return playerTextureId;
    }

    public boolean isPlayerTextureSprite() {
        return playerTextureIsSprite;
    }

    public int getMobsTextureId() {
        return mobsTextureId;
    }

    public int getTerrainTilesWide() {
        return terrainTilesWide;
    }

    public int getTerrainTilesHigh() {
        return terrainTilesHigh;
    }

    public int getMobsTilesWide() {
        return mobsTilesWide;
    }

    public int getMobsTilesHigh() {
        return mobsTilesHigh;
    }

    public Bitmap decodeItemsForUi() throws IOException {
        return decodeAtlas("items.png", Bitmap.Config.ARGB_4444,
                AtlasKind.TILE_GRID);
    }

    public Bitmap decodeUiForUi() throws IOException {
        return decodeAtlas("ui.png", Bitmap.Config.ARGB_4444,
                AtlasKind.TILE_GRID);
    }

    private PackRegistry loadRegistry() throws IOException {
        InputStream input = openPackFile("registry.txt");
        if (input == null) {
            throw new IOException("registry.txt is missing from the external and default packs");
        }
        try {
            return PackRegistry.read(input);
        } finally {
            input.close();
        }
    }

    private Bitmap decodePlayerTexture() throws IOException {
        InputStream input = openExternalPackFile("player.png");
        if (input != null) {
            input.close();
            playerTextureIsSprite = true;
            return decodeAtlas("player.png", Bitmap.Config.ARGB_4444,
                    AtlasKind.PLAYER_SPRITE);
        }

        input = openExternalPackFile("steve.png");
        if (input != null) {
            input.close();
            playerTextureIsSprite = false;
            return decodeAtlas("steve.png", Bitmap.Config.ARGB_4444,
                    AtlasKind.CLASSIC_SKIN);
        }

        input = openPackFile("player.png");
        if (input != null) {
            input.close();
            playerTextureIsSprite = true;
            return decodeAtlas("player.png", Bitmap.Config.ARGB_4444,
                    AtlasKind.PLAYER_SPRITE);
        }

        playerTextureIsSprite = true;
        return createPlaceholder("player.png", Bitmap.Config.ARGB_4444,
                AtlasKind.PLAYER_SPRITE);
    }

    private Bitmap decodeAtlas(String name, Bitmap.Config config, AtlasKind kind)
            throws IOException {
        InputStream input = openPackFile(name);
        if (input == null) {
            return createPlaceholder(name, config, kind);
        }

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        bounds.inScaled = false;
        try {
            BitmapFactory.decodeStream(input, null, bounds);
        } finally {
            input.close();
        }
        validateDimensions(name, bounds.outWidth, bounds.outHeight, kind);

        input = openPackFile(name);
        if (input == null) {
            throw new IOException("pack file disappeared while loading: " + name);
        }
        Bitmap bitmap;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = config;
        options.inScaled = false;
        options.inDither = false;
        try {
            bitmap = BitmapFactory.decodeStream(input, null, options);
        } finally {
            input.close();
        }
        if (bitmap == null) {
            throw new IOException("unable to decode pack image: " + name);
        }
        validateDimensions(name, bitmap.getWidth(), bitmap.getHeight(), kind);
        return bitmap;
    }

    private InputStream openPackFile(String name) throws IOException {
        InputStream externalInput = openExternalPackFile(name);
        if (externalInput != null) {
            return externalInput;
        }

        AssetManager assets = context.getAssets();
        String[] defaultFiles = assets.list(DEFAULT_PACK_ASSET_PATH);
        int index;
        for (index = 0; index < defaultFiles.length; index++) {
            if (name.equals(defaultFiles[index])) {
                return assets.open(DEFAULT_PACK_ASSET_PATH + "/" + name);
            }
        }
        return null;
    }

    private InputStream openExternalPackFile(String name) throws IOException {
        File externalFile = new File(externalPackDirectory, name);
        if (externalFile.exists()) {
            if (!externalFile.isFile() || !externalFile.canRead()) {
                throw new IOException("pack file is not readable: "
                        + externalFile.getAbsolutePath());
            }
            return new FileInputStream(externalFile);
        }
        return null;
    }

    private static int upload(GL10 gl, Bitmap bitmap) {
        int[] texture = new int[1];
        try {
            gl.glGenTextures(1, texture, 0);
            if (texture[0] == 0) {
                throw new IllegalStateException("OpenGL could not allocate a texture");
            }
            gl.glBindTexture(GL10.GL_TEXTURE_2D, texture[0]);
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MIN_FILTER,
                    GL10.GL_NEAREST);
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MAG_FILTER,
                    GL10.GL_NEAREST);
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_S,
                    GL10.GL_CLAMP_TO_EDGE);
            gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_T,
                    GL10.GL_CLAMP_TO_EDGE);
            GLUtils.texImage2D(GL10.GL_TEXTURE_2D, 0, bitmap, 0);
            int error = gl.glGetError();
            if (error != GL10.GL_NO_ERROR) {
                throw new IllegalStateException("OpenGL texture upload failed: 0x"
                        + Integer.toHexString(error));
            }
            return texture[0];
        } catch (RuntimeException exception) {
            if (texture[0] != 0) {
                gl.glDeleteTextures(1, texture, 0);
            }
            throw exception;
        } finally {
            bitmap.recycle();
        }
    }

    private static void deleteTexture(GL10 gl, int textureId) {
        if (textureId != 0) {
            int[] texture = { textureId };
            gl.glDeleteTextures(1, texture, 0);
        }
    }

    private static void validateTileReferences(PackRegistry registry,
            int registryType, int tileCount, Bitmap bitmap) throws IOException {
        try {
            registry.validateTileReferences(registryType, tileCount);
        } catch (IOException exception) {
            bitmap.recycle();
            throw exception;
        }
    }

    private static void validateDimensions(String name, int width, int height,
            AtlasKind kind) throws IOException {
        if (kind == AtlasKind.CLASSIC_SKIN) {
            if (width != 64 || height != 32) {
                throw new IOException(name + " must be a 64x32 classic skin texture");
            }
            return;
        }

        if (kind == AtlasKind.PLAYER_SPRITE) {
            if (width != 16 || height != 32) {
                throw new IOException(name + " must be a 16x32 player sprite");
            }
            return;
        }

        if (kind == AtlasKind.MOBS) {
            if (width != height || width < TILE_SIZE
                    || width > MAX_ATLAS_DIMENSION
                    || (width % TILE_SIZE) != 0 || !isPowerOfTwo(width)) {
                throw new IOException(name
                        + " must be a square power-of-two atlas of 16x16 tiles");
            }
            return;
        }

        if (width < TILE_SIZE || height < TILE_SIZE
                || width > MAX_ATLAS_DIMENSION || height > MAX_ATLAS_DIMENSION
                || (width % TILE_SIZE) != 0 || (height % TILE_SIZE) != 0
                || !isPowerOfTwo(width) || !isPowerOfTwo(height)) {
            throw new IOException(name
                    + " must be a power-of-two atlas of 16x16 pixel tiles");
        }
    }

    private static boolean isPowerOfTwo(int value) {
        return value > 0 && (value & (value - 1)) == 0;
    }

    private static Bitmap createPlaceholder(String name, Bitmap.Config config,
            AtlasKind kind) {
        if (kind == AtlasKind.CLASSIC_SKIN) {
            Bitmap bitmap = Bitmap.createBitmap(64, 32, config);
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint();
            paint.setColor(0xff777777);
            canvas.drawRect(0, 0, 64, 32, paint);
            return bitmap;
        }
        if (kind == AtlasKind.PLAYER_SPRITE) {
            Bitmap bitmap = Bitmap.createBitmap(16, 32, config);
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint();
            paint.setColor(0xffbd936a);
            canvas.drawRect(5, 1, 11, 8, paint);
            paint.setColor(0xff2e6f4f);
            canvas.drawRect(4, 8, 12, 19, paint);
            paint.setColor(0xff40374e);
            canvas.drawRect(4, 19, 7, 31, paint);
            canvas.drawRect(9, 19, 12, 31, paint);
            return bitmap;
        }
        if (kind == AtlasKind.MOBS) {
            return createTiledPlaceholder(32, 32, config, name);
        }
        return createTiledPlaceholder(256, 256, config, name);
    }

    private static Bitmap createTiledPlaceholder(int width, int height,
            Bitmap.Config config, String name) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, config);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        int[] colors = {
            0xff777777, 0xff5d8b3e, 0xff79583d, 0xff777777,
            0xff4b7fbd, 0x997fc0ff, 0xff8b6c4a, 0xaa6a9c45,
            0xffa4a4a4, 0xff606060, 0xffe6c46b, 0xff8a4c3a,
            0xff7299a9, 0xff6a8141, 0xff9d7960, 0xffd0d0d0
        };
        int seed = "items.png".equals(name) ? 5 : ("mobs.png".equals(name) ? 11 : 0);
        int x;
        int y;
        for (y = 0; y < height; y += TILE_SIZE) {
            for (x = 0; x < width; x += TILE_SIZE) {
                int tile = (y / TILE_SIZE) * (width / TILE_SIZE)
                        + (x / TILE_SIZE);
                paint.setColor(colors[(tile + seed) % colors.length]);
                canvas.drawRect(x, y, x + TILE_SIZE, y + TILE_SIZE, paint);
            }
        }
        return bitmap;
    }

    private static enum AtlasKind {
        TILE_GRID,
        PLAYER_SPRITE,
        CLASSIC_SKIN,
        MOBS
    }
}
