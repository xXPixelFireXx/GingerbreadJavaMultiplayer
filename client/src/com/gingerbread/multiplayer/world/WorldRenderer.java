package com.gingerbread.multiplayer.world;

import android.content.Context;
import android.opengl.GLSurfaceView;

import com.gingerbread.multiplayer.pack.PackRegistry;
import com.gingerbread.multiplayer.pack.TextureAtlasManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Fixed-function OpenGL ES 1.1 viewport. Mesh batches and cube geometry use
 * persistent direct buffers so the frame loop does not allocate Java objects.
 */
public final class WorldRenderer implements GLSurfaceView.Renderer {
    private static final int CUBE_VERTEX_COUNT = 24;
    private static final int MAX_WORLD_BLOCKS = 80 * 80 * WorldState.MAX_WORLD_HEIGHT;
    private static final float EYE_HEIGHT = 1.62f;
    private static final float FOG_START = 12.0f;
    private static final float FOG_END = 40.0f;

    private static final float[] CUBE_FACE_CORNERS = {
        0, 0, 0,  1, 0, 0,  1, 0, 1,  0, 0, 1,
        0, 1, 1,  1, 1, 1,  1, 1, 0,  0, 1, 0,
        0, 0, 0,  0, 1, 0,  0, 1, 1,  0, 0, 1,
        1, 0, 1,  1, 1, 1,  1, 1, 0,  1, 0, 0,
        1, 0, 0,  1, 1, 0,  0, 1, 0,  0, 0, 0,
        0, 0, 1,  0, 1, 1,  1, 1, 1,  1, 0, 1
    };

    private final WorldState world;
    private final TextureAtlasManager textures;
    private final float[] playerSnapshot = new float[7];
    private final int[] entityIds = new int[WorldState.MAX_ENTITIES];
    private final byte[] entityTypes = new byte[WorldState.MAX_ENTITIES];
    private final short[] entityMobIds = new short[WorldState.MAX_ENTITIES];
    private final float[] entityPositions = new float[WorldState.MAX_ENTITIES * 5];
    private final FloatBuffer cubeVertices;
    private final ShortBuffer cubeIndices;
    private final FloatBuffer playerSpriteVertices;
    private final float[] fogColor = { 0.72f, 0.82f, 0.92f, 1.0f };
    private final ChunkMesher.MeshSink meshSink;

    private volatile PackRegistry registry;
    private GL10 gl;
    private ChunkMesher mesher;
    private int surfaceWidth;
    private int surfaceHeight;
    private boolean ready;

    public WorldRenderer(Context context, WorldState world) {
        if (world == null) {
            throw new IllegalArgumentException("world must not be null");
        }
        this.world = world;
        this.textures = new TextureAtlasManager(context);
        this.cubeVertices = ByteBuffer.allocateDirect(
                CUBE_VERTEX_COUNT * 5 * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        this.cubeIndices = ByteBuffer.allocateDirect(
                36 * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        this.playerSpriteVertices = ByteBuffer.allocateDirect(
                4 * 5 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        createCubeGeometry();
        createPlayerSpriteGeometry();
        this.meshSink = new ChunkMesher.MeshSink() {
            public void drawBatch(FloatBuffer vertexBuffer,
                    ShortBuffer indexBuffer, int faces) {
                drawMeshBatch(vertexBuffer, indexBuffer, faces);
            }
        };
    }

    public PackRegistry getPackRegistry() {
        return registry;
    }

    public void onSurfaceCreated(GL10 surfaceGl, EGLConfig config) {
        gl = surfaceGl;
        ready = false;
        textures.discardTextureHandles();
        gl.glClearColor(fogColor[0], fogColor[1], fogColor[2], fogColor[3]);
        gl.glEnable(GL10.GL_DEPTH_TEST);
        gl.glDepthFunc(GL10.GL_LEQUAL);
        gl.glEnable(GL10.GL_TEXTURE_2D);
        gl.glShadeModel(GL10.GL_FLAT);
        gl.glEnable(GL10.GL_FOG);
        gl.glFogf(GL10.GL_FOG_MODE, GL10.GL_EXP2);
        gl.glFogf(GL10.GL_FOG_DENSITY, 0.025f);
        gl.glFogf(GL10.GL_FOG_START, FOG_START);
        gl.glFogf(GL10.GL_FOG_END, FOG_END);
        gl.glFogfv(GL10.GL_FOG_COLOR, fogColor, 0);

        try {
            registry = textures.load(gl);
            mesher = new ChunkMesher(registry,
                    textures.getTerrainTilesWide(),
                    textures.getTerrainTilesHigh(), MAX_WORLD_BLOCKS);
            ready = true;
        } catch (IOException exception) {
            throw new IllegalStateException("unable to load local texture pack",
                    exception);
        }
    }

    public void onSurfaceChanged(GL10 surfaceGl, int width, int height) {
        gl = surfaceGl;
        surfaceWidth = Math.max(width, 1);
        surfaceHeight = Math.max(height, 1);
        gl.glViewport(0, 0, surfaceWidth, surfaceHeight);
        gl.glMatrixMode(GL10.GL_PROJECTION);
        gl.glLoadIdentity();
        float aspect = (float) surfaceWidth / (float) surfaceHeight;
        float near = 0.1f;
        float top = (float) (near * Math.tan(Math.toRadians(60.0) * 0.5));
        float right = top * aspect;
        gl.glFrustumf(-right, right, -top, top, near, 96.0f);
        gl.glMatrixMode(GL10.GL_MODELVIEW);
        gl.glLoadIdentity();
    }

    public void onDrawFrame(GL10 surfaceGl) {
        gl = surfaceGl;
        gl.glClear(GL10.GL_COLOR_BUFFER_BIT | GL10.GL_DEPTH_BUFFER_BIT);
        if (!ready) {
            return;
        }

        world.copyPlayerSnapshot(playerSnapshot);
        gl.glMatrixMode(GL10.GL_MODELVIEW);
        gl.glLoadIdentity();
        gl.glRotatef(-playerSnapshot[4], 1.0f, 0.0f, 0.0f);
        gl.glRotatef(-playerSnapshot[3], 0.0f, 1.0f, 0.0f);
        gl.glTranslatef(-playerSnapshot[0],
                -(playerSnapshot[1] + EYE_HEIGHT), -playerSnapshot[2]);

        gl.glEnable(GL10.GL_TEXTURE_2D);
        gl.glDisable(GL10.GL_BLEND);
        gl.glDepthMask(true);
        gl.glBindTexture(GL10.GL_TEXTURE_2D, textures.getTerrainTextureId());
        gl.glColor4f(1, 1, 1, 1);
        enableMeshArrays();
        mesher.buildNearby(world, false, playerSnapshot[0], playerSnapshot[1],
                playerSnapshot[2], 32, 48, meshSink);

        gl.glEnable(GL10.GL_BLEND);
        gl.glBlendFunc(GL10.GL_SRC_ALPHA, GL10.GL_ONE_MINUS_SRC_ALPHA);
        gl.glDepthMask(false);
        mesher.buildNearby(world, true, playerSnapshot[0], playerSnapshot[1],
                playerSnapshot[2], 32, 48, meshSink);
        gl.glDepthMask(true);
        gl.glDisable(GL10.GL_BLEND);

        renderEntities();
        gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY);
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY);
    }

    private void renderEntities() {
        int count = world.copyEntitiesTo(entityIds, entityTypes, entityMobIds,
                entityPositions);
        int index;
        for (index = 0; index < count; index++) {
            int position = index * 5;
            gl.glPushMatrix();
            gl.glTranslatef(entityPositions[position],
                    entityPositions[position + 1], entityPositions[position + 2]);
            if (entityTypes[index] == 0) {
                gl.glBindTexture(GL10.GL_TEXTURE_2D,
                        textures.getPlayerTextureId());
                if (textures.isPlayerTextureSprite()) {
                    gl.glRotatef(playerSnapshot[3], 0, 1, 0);
                    gl.glEnable(GL10.GL_BLEND);
                    gl.glBlendFunc(GL10.GL_SRC_ALPHA,
                            GL10.GL_ONE_MINUS_SRC_ALPHA);
                    gl.glDepthMask(false);
                    drawPlayerSprite();
                    gl.glDepthMask(true);
                    gl.glDisable(GL10.GL_BLEND);
                } else {
                    gl.glRotatef(-entityPositions[position + 3], 0, 1, 0);
                    setCubeTextureTile(0, 1, 1);
                    drawHumanoid();
                }
            } else {
                gl.glRotatef(-entityPositions[position + 3], 0, 1, 0);
                gl.glBindTexture(GL10.GL_TEXTURE_2D, textures.getMobsTextureId());
                int mobId = entityMobIds[index] & 0xffff;
                int tile = registry.getType(mobId) == PackRegistry.TYPE_MOB
                        ? registry.getUvTop(mobId) : 0;
                setCubeTextureTile(tile, textures.getMobsTilesWide(),
                        textures.getMobsTilesHigh());
                drawBox(0, 0.6f, 0, 0.8f, 1.2f, 0.8f);
            }
            gl.glPopMatrix();
        }
    }

    private void drawPlayerSprite() {
        playerSpriteVertices.position(0);
        gl.glVertexPointer(3, GL10.GL_FLOAT, 20, playerSpriteVertices);
        playerSpriteVertices.position(3);
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 20, playerSpriteVertices);
        gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void drawHumanoid() {
        drawBox(0, 1.5f, 0, 0.5f, 0.5f, 0.5f);
        drawBox(0, 0.85f, 0, 0.5f, 0.75f, 0.25f);
        drawBox(-0.38f, 0.9f, 0, 0.25f, 0.7f, 0.25f);
        drawBox(0.38f, 0.9f, 0, 0.25f, 0.7f, 0.25f);
        drawBox(-0.13f, 0.2f, 0, 0.25f, 0.6f, 0.25f);
        drawBox(0.13f, 0.2f, 0, 0.25f, 0.6f, 0.25f);
    }

    private void drawBox(float x, float y, float z, float width,
            float height, float depth) {
        gl.glPushMatrix();
        gl.glTranslatef(x, y, z);
        gl.glScalef(width, height, depth);
        cubeVertices.position(0);
        gl.glVertexPointer(3, GL10.GL_FLOAT, 20, cubeVertices);
        cubeVertices.position(3);
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 20, cubeVertices);
        cubeIndices.position(0);
        gl.glDrawElements(GL10.GL_TRIANGLES, 36, GL10.GL_UNSIGNED_SHORT,
                cubeIndices);
        gl.glPopMatrix();
    }

    private void enableMeshArrays() {
        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY);
        gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY);
    }

    private void drawMeshBatch(FloatBuffer vertexBuffer,
            ShortBuffer indexBuffer, int faces) {
        vertexBuffer.position(0);
        gl.glVertexPointer(3, GL10.GL_FLOAT, 20, vertexBuffer);
        vertexBuffer.position(3);
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 20, vertexBuffer);
        indexBuffer.position(0);
        gl.glDrawElements(GL10.GL_TRIANGLES, faces * 6,
                GL10.GL_UNSIGNED_SHORT, indexBuffer);
    }

    private void createCubeGeometry() {
        int vertex;
        for (vertex = 0; vertex < CUBE_VERTEX_COUNT; vertex++) {
            int source = vertex * 3;
            cubeVertices.put(CUBE_FACE_CORNERS[source] - 0.5f);
            cubeVertices.put(CUBE_FACE_CORNERS[source + 1] - 0.5f);
            cubeVertices.put(CUBE_FACE_CORNERS[source + 2] - 0.5f);
            int cornerInFace = vertex % 4;
            cubeVertices.put((cornerInFace == 0 || cornerInFace == 3)
                    ? 0.0f : 1.0f);
            cubeVertices.put(cornerInFace < 2 ? 1.0f : 0.0f);
        }
        int face;
        for (face = 0; face < 6; face++) {
            int base = face * 4;
            cubeIndices.put((short) base);
            cubeIndices.put((short) (base + 1));
            cubeIndices.put((short) (base + 2));
            cubeIndices.put((short) base);
            cubeIndices.put((short) (base + 2));
            cubeIndices.put((short) (base + 3));
        }
        cubeVertices.position(0);
        cubeIndices.position(0);
    }

    private void createPlayerSpriteGeometry() {
        playerSpriteVertices.put(-0.45f).put(-0.1f).put(0.0f).put(0.0f).put(1.0f);
        playerSpriteVertices.put(0.45f).put(-0.1f).put(0.0f).put(1.0f).put(1.0f);
        playerSpriteVertices.put(-0.45f).put(1.7f).put(0.0f).put(0.0f).put(0.0f);
        playerSpriteVertices.put(0.45f).put(1.7f).put(0.0f).put(1.0f).put(0.0f);
        playerSpriteVertices.position(0);
    }

    private void setCubeTextureTile(int tile, int tilesWide, int tilesHigh) {
        int tileCount = tilesWide * tilesHigh;
        if (tileCount < 1) {
            return;
        }
        int selected = tile % tileCount;
        int column = selected % tilesWide;
        int row = selected / tilesWide;
        float u0 = column / (float) tilesWide;
        float u1 = (column + 1) / (float) tilesWide;
        float v0 = 1.0f - (row + 1) / (float) tilesHigh;
        float v1 = 1.0f - row / (float) tilesHigh;
        int vertex;
        for (vertex = 0; vertex < CUBE_VERTEX_COUNT; vertex++) {
            int corner = vertex % 4;
            cubeVertices.put(vertex * 5 + 3,
                    (corner == 0 || corner == 3) ? u0 : u1);
            cubeVertices.put(vertex * 5 + 4, corner < 2 ? v1 : v0);
        }
    }
}
