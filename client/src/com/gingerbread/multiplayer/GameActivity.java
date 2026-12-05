package com.gingerbread.multiplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.gingerbread.framework.FrameworkService;
import com.gingerbread.multiplayer.pack.PackRegistry;
import com.gingerbread.multiplayer.pack.TextureAtlasManager;
import com.gingerbread.multiplayer.world.WorldRenderer;
import com.gingerbread.multiplayer.world.WorldState;

import java.io.IOException;

import android.opengl.GLSurfaceView;

public final class GameActivity extends Activity {
    private static final String PREFERENCES = "multiplayer_servers";
    private static final int RECENT_SERVER_COUNT = 5;

    public interface NetworkActions {
        void connect(String host, int port, String username);
        void connectWebSocket(String endpoint, String username);
        void disconnect();
        void sendMove(float x, float y, float z, float yaw, float pitch, int flags);
        void sendBlockAction(int action, int x, int y, int z, int face, int hotbarSlot);
        void selectHotbar(int slot);
        void swapInventory(int fromSlot, int toSlot);
        void sendChat(String message);
        void shutdown();
    }

    private final WorldState world = new WorldState();
    private final int[] raycastHit = new int[7];
    private GLSurfaceView surfaceView;
    private WorldRenderer renderer;
    private TouchControlsView controlsView;
    private FrameLayout root;
    private LinearLayout serverPanel;
    private EditText serverAddressInput;
    private EditText usernameInput;
    private TextView chatText;
    private ScrollView chatScroll;
    private FrameLayout inventoryLayer;
    private InventoryView inventoryView;
    private Bitmap itemsBitmap;
    private Bitmap uiBitmap;
    private PackRegistry packRegistry;
    private NetworkActions network;
    private DirectFrameworkTransport transport;
    private boolean frameworkServiceBound;
    private StringBuilder recentChat = new StringBuilder();
    private int selectedHotbarSlot;
    private final ServiceConnection frameworkConnection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            FrameworkService.LocalBinder localBinder =
                    (FrameworkService.LocalBinder) binder;
            if (transport != null) {
                transport.setService(localBinder.getService());
            }
        }

        public void onServiceDisconnected(ComponentName name) {
            if (transport != null) {
                transport.onServiceDisconnected();
            }
        }
    };

    public void setNetworkActions(NetworkActions actions) {
        network = actions;
    }

    public WorldState getWorldState() {
        return world;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        transport = new DirectFrameworkTransport(this, world);
        network = transport;
        frameworkServiceBound = bindService(
                new Intent(this, FrameworkService.class), frameworkConnection,
                BIND_AUTO_CREATE);
        if (!frameworkServiceBound) {
            showMessage("Unable to bind the embedded framework service");
        }
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = new FrameLayout(this);
        surfaceView = new GLSurfaceView(this);
        renderer = new WorldRenderer(this, world);
        surfaceView.setRenderer(renderer);
        surfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        controlsView = new TouchControlsView(this);
        root.addView(controlsView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        addChatHud();
        addInventoryButton();
        createServerPanel();
        setContentView(root);
        try {
            uiBitmap = new TextureAtlasManager(this).decodeUiForUi();
            controlsView.invalidate();
        } catch (IOException exception) {
            showMessage("Unable to load UI atlas: " + exception.getMessage());
        }
    }

    @Override
    protected void onPause() {
        if (surfaceView != null) {
            surfaceView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (surfaceView != null) {
            surfaceView.onResume();
        }
    }

    @Override
    protected void onDestroy() {
        if (itemsBitmap != null && !itemsBitmap.isRecycled()) {
            itemsBitmap.recycle();
            itemsBitmap = null;
        }
        if (uiBitmap != null && !uiBitmap.isRecycled()) {
            uiBitmap.recycle();
            uiBitmap = null;
        }
        if (network != null) {
            network.shutdown();
        }
        if (frameworkServiceBound) {
            unbindService(frameworkConnection);
            frameworkServiceBound = false;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (inventoryLayer != null) {
            closeInventory();
        } else if (serverPanel.getVisibility() != View.VISIBLE) {
            serverPanel.setVisibility(View.VISIBLE);
            if (network != null) {
                network.disconnect();
            }
        } else {
            super.onBackPressed();
        }
    }

    public void onConnectionStatus(final int status, final String reason) {
        runOnUiThread(new Runnable() {
            public void run() {
                if (status == 1) {
                    serverPanel.setVisibility(View.GONE);
                    appendChatLine(reason == null ? "Connected" : reason);
                } else if (status == 2) {
                    serverPanel.setVisibility(View.VISIBLE);
                    appendChatLine(reason == null
                            ? "Connection closed without a reason" : reason);
                } else if (reason != null && reason.length() > 0) {
                    appendChatLine(reason);
                }
            }
        });
    }

    public void onChatReceived(final String message) {
        runOnUiThread(new Runnable() {
            public void run() {
                appendChatLine(message);
            }
        });
    }

    public void onInventoryChanged() {
        runOnUiThread(new Runnable() {
            public void run() {
                if (inventoryView != null) {
                    inventoryView.invalidate();
                }
                controlsView.invalidate();
            }
        });
    }

    public void onPlayerPosition(float x, float y, float z, float yaw,
            float pitch, float health, int food) {
        world.setPlayerPosition(x, y, z, yaw, pitch);
        world.setPlayerVitals(health, food);
    }

    private void addChatHud() {
        chatText = new TextView(this);
        chatText.setTextColor(Color.WHITE);
        chatText.setTextSize(13);
        chatText.setBackgroundColor(Color.argb(150, 0, 0, 0));
        chatText.setPadding(dp(6), dp(4), dp(6), dp(4));
        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatScroll.setBackgroundColor(Color.argb(150, 0, 0, 0));
        chatScroll.addView(chatText, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams textParams = new FrameLayout.LayoutParams(
                dp(300), dp(104), Gravity.TOP | Gravity.LEFT);
        textParams.leftMargin = dp(8);
        textParams.topMargin = dp(8);
        root.addView(chatScroll, textParams);

        Button chatButton = new Button(this);
        chatButton.setText("Chat");
        chatButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                openChatInput();
            }
        });
        FrameLayout.LayoutParams buttonParams = new FrameLayout.LayoutParams(
                dp(84), dp(48), Gravity.TOP | Gravity.RIGHT);
        buttonParams.rightMargin = dp(8);
        buttonParams.topMargin = dp(8);
        root.addView(chatButton, buttonParams);
    }

    private void addInventoryButton() {
        Button inventoryButton = new Button(this);
        inventoryButton.setText("Inventory");
        inventoryButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                openInventory();
            }
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dp(112), dp(48), Gravity.TOP | Gravity.RIGHT);
        params.rightMargin = dp(8);
        params.topMargin = dp(58);
        root.addView(inventoryButton, params);
    }

    private void createServerPanel() {
        serverPanel = new LinearLayout(this);
        serverPanel.setOrientation(LinearLayout.VERTICAL);
        serverPanel.setPadding(dp(16), dp(12), dp(16), dp(12));
        serverPanel.setBackgroundColor(Color.argb(235, 20, 20, 20));
        TextView title = new TextView(this);
        title.setText("Multiplayer Server");
        title.setTextColor(Color.WHITE);
        title.setTextSize(18);
        serverPanel.addView(title);

        serverAddressInput = new EditText(this);
        serverAddressInput.setSingleLine(true);
        serverAddressInput.setHint("Java IP:Port or Eagler ws(s):// URL");
        serverAddressInput.setTextColor(Color.WHITE);
        serverPanel.addView(serverAddressInput);
        usernameInput = new EditText(this);
        usernameInput.setSingleLine(true);
        usernameInput.setHint("Offline-mode username");
        usernameInput.setTextColor(Color.WHITE);
        serverPanel.addView(usernameInput);

        addRecentServers(serverPanel);
        Button connectButton = new Button(this);
        connectButton.setText("Connect");
        connectButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                connectToServer();
            }
        });
        serverPanel.addView(connectButton);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dp(360), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(serverPanel, params);
    }

    private void addRecentServers(LinearLayout parent) {
        SharedPreferences preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
        int index;
        for (index = 0; index < RECENT_SERVER_COUNT; index++) {
            String address = preferences.getString("address_" + index, null);
            if (address == null || address.length() == 0) {
                continue;
            }
            final String recentAddress = address;
            final String recentUsername = preferences.getString(
                    "username_" + index, "");
            Button recentButton = new Button(this);
            recentButton.setText("Recent: " + recentAddress);
            recentButton.setOnClickListener(new View.OnClickListener() {
                public void onClick(View view) {
                    serverAddressInput.setText(recentAddress);
                    usernameInput.setText(recentUsername);
                }
            });
            parent.addView(recentButton);
        }
    }

    private void connectToServer() {
        String address = serverAddressInput.getText().toString().trim();
        String username = usernameInput.getText().toString().trim();
        if (address.length() == 0 || username.length() == 0) {
            showMessage("Enter a server address and username");
            return;
        }
        if (address.regionMatches(true, 0, "ws://", 0, 5)
                || address.regionMatches(true, 0, "wss://", 0, 6)) {
            saveRecentServer(address, username);
            if (network == null) {
                showMessage("Network transport is not ready");
                return;
            }
            network.connectWebSocket(address, username);
            appendChatLine("Connecting to " + address);
            return;
        }
        int port = 25565;
        String host = address;
        if (address.charAt(0) == '[') {
            int closing = address.indexOf(']');
            if (closing < 0) {
                showMessage("Invalid server address");
                return;
            }
            host = address.substring(1, closing);
            if (closing + 1 < address.length()) {
                if (address.charAt(closing + 1) != ':') {
                    showMessage("Invalid server address");
                    return;
                }
                try {
                    port = Integer.parseInt(address.substring(closing + 2));
                } catch (NumberFormatException exception) {
                    showMessage("Invalid server port");
                    return;
                }
            }
        } else {
            int colon = address.lastIndexOf(':');
            if (colon > 0 && address.indexOf(':') == colon) {
                host = address.substring(0, colon);
                try {
                    port = Integer.parseInt(address.substring(colon + 1));
                } catch (NumberFormatException exception) {
                    showMessage("Invalid server port");
                    return;
                }
            }
        }
        if (host.length() == 0 || port < 1 || port > 65535) {
            showMessage("Invalid server address or port");
            return;
        }
        saveRecentServer(address, username);
        if (network == null) {
            showMessage("Network transport is not ready");
            return;
        }
        network.connect(host, port, username);
        appendChatLine("Connecting to " + address);
    }

    private void saveRecentServer(String address, String username) {
        SharedPreferences preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
        SharedPreferences.Editor editor = preferences.edit();
        int oldIndex;
        int nextIndex = 1;
        for (oldIndex = 0; oldIndex < RECENT_SERVER_COUNT; oldIndex++) {
            String oldAddress = preferences.getString("address_" + oldIndex, null);
            if (oldAddress == null || oldAddress.equals(address)) {
                continue;
            }
            String oldUsername = preferences.getString("username_" + oldIndex, "");
            editor.putString("address_" + nextIndex, oldAddress);
            editor.putString("username_" + nextIndex, oldUsername);
            nextIndex++;
            if (nextIndex == RECENT_SERVER_COUNT) {
                break;
            }
        }
        editor.putString("address_0", address);
        editor.putString("username_0", username);
        while (nextIndex < RECENT_SERVER_COUNT) {
            editor.remove("address_" + nextIndex);
            editor.remove("username_" + nextIndex);
            nextIndex++;
        }
        editor.commit();
    }

    private void openChatInput() {
        final EditText messageInput = new EditText(this);
        messageInput.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Send chat")
                .setView(messageInput)
                .setPositiveButton("Send", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        String message = messageInput.getText().toString();
                        if (message.length() > 0 && network != null) {
                            network.sendChat(message);
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        messageInput.requestFocus();
        InputMethodManager inputManager = (InputMethodManager)
                getSystemService(Context.INPUT_METHOD_SERVICE);
        if (inputManager != null) {
            inputManager.showSoftInput(messageInput, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void openInventory() {
        if (inventoryLayer != null) {
            return;
        }
        if (itemsBitmap == null) {
            try {
                itemsBitmap = new TextureAtlasManager(this).decodeItemsForUi();
            } catch (IOException exception) {
                showMessage("Unable to load items atlas: " + exception.getMessage());
                return;
            }
        }
        if (packRegistry == null) {
            packRegistry = renderer.getPackRegistry();
        }
        inventoryLayer = new FrameLayout(this);
        inventoryView = new InventoryView(this);
        inventoryLayer.addView(inventoryView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        Button closeButton = new Button(this);
        closeButton.setText("Close");
        closeButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) {
                closeInventory();
            }
        });
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(
                dp(88), dp(48), Gravity.TOP | Gravity.RIGHT);
        closeParams.rightMargin = dp(8);
        closeParams.topMargin = dp(8);
        inventoryLayer.addView(closeButton, closeParams);
        root.addView(inventoryLayer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void closeInventory() {
        if (inventoryLayer != null) {
            root.removeView(inventoryLayer);
            inventoryLayer = null;
            inventoryView = null;
        }
    }

    private void appendChatLine(String message) {
        if (message == null) {
            return;
        }
        recentChat.append(message).append('\n');
        while (recentChat.length() > 2500) {
            int newline = recentChat.indexOf("\n");
            if (newline < 0) {
                recentChat.setLength(0);
                break;
            }
            recentChat.delete(0, newline + 1);
        }
        chatText.setText(recentChat.toString());
        chatScroll.fullScroll(View.FOCUS_DOWN);
    }

    private void showMessage(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return (int) (value * density + 0.5f);
    }

    private boolean drawUiTile(Canvas canvas, Paint paint, Rect source,
            Rect destination, int tile, int left, int top, int width,
            int height) {
        if (uiBitmap == null) {
            return false;
        }
        int tilesWide = uiBitmap.getWidth() / 16;
        int tileCount = tilesWide * (uiBitmap.getHeight() / 16);
        if (tile < 0 || tile >= tileCount) {
            return false;
        }
        int tileX = tile % tilesWide;
        int tileY = tile / tilesWide;
        source.set(tileX * 16, tileY * 16, (tileX + 1) * 16,
                (tileY + 1) * 16);
        destination.set(left, top, left + width, top + height);
        paint.setColor(Color.WHITE);
        canvas.drawBitmap(uiBitmap, source, destination, paint);
        return true;
    }

    private void handleLook(float deltaX, float deltaY) {
        float[] position = new float[7];
        world.copyPlayerSnapshot(position);
        float yaw = position[3] + deltaX * 0.35f;
        float pitch = position[4] + deltaY * 0.35f;
        if (pitch < -89.0f) {
            pitch = -89.0f;
        } else if (pitch > 89.0f) {
            pitch = 89.0f;
        }
        world.setPlayerPosition(position[0], position[1], position[2], yaw, pitch);
        sendCurrentMove(1);
    }

    private void handleMovement(float strafe, float forward, boolean jump) {
        float[] position = new float[7];
        world.copyPlayerSnapshot(position);
        double radians = Math.toRadians(position[3]);
        float x = position[0] + (float) (-Math.sin(radians) * forward
                + Math.cos(radians) * strafe) * 0.22f;
        float z = position[2] + (float) (-Math.cos(radians) * forward
                - Math.sin(radians) * strafe) * 0.22f;
        float y = position[1] + (jump ? 0.35f : 0.0f);
        world.setPlayerPosition(x, y, z, position[3], position[4]);
        sendCurrentMove(jump ? 0 : 1);
    }

    private void sendCurrentMove(int flags) {
        if (network == null) {
            return;
        }
        float[] position = new float[7];
        world.copyPlayerSnapshot(position);
        network.sendMove(position[0], position[1], position[2],
                position[3], position[4], flags);
    }

    private void sendBlockAction(int action) {
        if (network == null || packRegistry == null) {
            return;
        }
        float[] position = new float[7];
        world.copyPlayerSnapshot(position);
        double yaw = Math.toRadians(position[3]);
        double pitch = Math.toRadians(position[4]);
        float directionX = (float) (-Math.sin(yaw) * Math.cos(pitch));
        float directionY = (float) -Math.sin(pitch);
        float directionZ = (float) (-Math.cos(yaw) * Math.cos(pitch));
        if (!world.raycast(packRegistry, position[0],
                position[1] + 1.62f, position[2], directionX, directionY,
                directionZ, 5.0f, raycastHit)) {
            return;
        }
        int blockX = action == 2 ? raycastHit[4] : raycastHit[0];
        int blockY = action == 2 ? raycastHit[5] : raycastHit[1];
        int blockZ = action == 2 ? raycastHit[6] : raycastHit[2];
        network.sendBlockAction(action, blockX, blockY, blockZ,
                raycastHit[3], selectedHotbarSlot);
    }

    private void selectHotbar(int slot) {
        selectedHotbarSlot = slot;
        controlsView.invalidate();
        if (network != null) {
            network.selectHotbar(slot);
        }
    }

    private void swapInventory(int fromSlot, int toSlot) {
        world.swapInventorySlots(fromSlot, toSlot);
        if (network != null) {
            network.swapInventory(fromSlot, toSlot);
        }
    }

    private final class TouchControlsView extends View {
        private static final int GESTURE_NONE = 0;
        private static final int GESTURE_LOOK = 1;
        private static final int GESTURE_DPAD = 2;
        private static final int GESTURE_HOTBAR = 3;
        private static final int GESTURE_JUMP = 4;

        private final Paint paint = new Paint();
        private final Handler handler = new Handler();
        private final Rect source = new Rect();
        private final Rect destination = new Rect();
        private int gesture;
        private float lastX;
        private float lastY;
        private float totalDrag;
        private long downTime;
        private boolean breakStarted;
        private int dpadDirection;
        private float currentStrafe;
        private float currentForward;
        private final Runnable movementRunnable = new Runnable() {
            public void run() {
                if (gesture == GESTURE_DPAD && dpadDirection != 0) {
                    handleMovement(currentStrafe, currentForward, false);
                    handler.postDelayed(this, 100);
                }
            }
        };
        private final Runnable breakRunnable = new Runnable() {
            public void run() {
                if (gesture == GESTURE_LOOK && totalDrag < dp(14)) {
                    breakStarted = true;
                    sendBlockAction(0);
                }
            }
        };

        TouchControlsView(Context context) {
            super(context);
            setFocusable(false);
            paint.setAntiAlias(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (packRegistry == null) {
                packRegistry = renderer.getPackRegistry();
            }
            float height = getHeight();
            float leftX = dp(108);
            float centerY = height - dp(112);
            paint.setColor(Color.argb(110, 30, 30, 30));
            canvas.drawCircle(leftX, centerY, dp(40), paint);
            canvas.drawCircle(leftX - dp(43), centerY, dp(28), paint);
            canvas.drawCircle(leftX + dp(43), centerY, dp(28), paint);
            canvas.drawCircle(leftX, centerY - dp(43), dp(28), paint);
            canvas.drawCircle(leftX, centerY + dp(43), dp(28), paint);
            paint.setColor(Color.argb(150, 230, 230, 230));
            paint.setTextSize(dp(21));
            canvas.drawText("^", leftX - dp(8), centerY - dp(34), paint);
            canvas.drawText("v", leftX - dp(8), centerY + dp(57), paint);
            canvas.drawText("<", leftX - dp(72), centerY + dp(8), paint);
            canvas.drawText(">", leftX + dp(54), centerY + dp(8), paint);
            if (!drawUiTile(canvas, paint, source, destination, 2,
                    dp(219), (int) centerY - dp(31), dp(62), dp(62))) {
                canvas.drawCircle(dp(250), centerY, dp(31), paint);
            }
            canvas.drawText("J", dp(243), centerY + dp(8), paint);

            int slotSize = dp(42);
            int totalWidth = slotSize * 9;
            int startX = (getWidth() - totalWidth) / 2;
            int top = (int) height - dp(52);
            int slot;
            for (slot = 0; slot < 9; slot++) {
                int x = startX + slot * slotSize;
                if (!drawUiTile(canvas, paint, source, destination,
                        slot == selectedHotbarSlot ? 1 : 0, x, top,
                        slotSize - dp(2), slotSize - dp(2))) {
                    paint.setColor(slot == selectedHotbarSlot
                            ? Color.argb(220, 245, 220, 90)
                            : Color.argb(160, 20, 20, 20));
                    canvas.drawRect(x, top, x + slotSize - dp(2),
                            top + slotSize - dp(2), paint);
                }
                drawHotbarItem(canvas, slot, x, top, slotSize);
                paint.setColor(Color.WHITE);
                paint.setTextSize(dp(12));
                canvas.drawText(String.valueOf(slot + 1), x + dp(4),
                        top + dp(14), paint);
                int count = world.getInventoryCount(slot);
                if (count > 0) {
                    canvas.drawText(String.valueOf(count), x + dp(4),
                            top + slotSize - dp(7), paint);
                }
            }
        }

        private void drawHotbarItem(Canvas canvas, int slot, int left, int top,
                int slotSize) {
            if (itemsBitmap == null || packRegistry == null) {
                return;
            }
            int itemId = world.getInventoryId(slot);
            if (itemId == 0 || packRegistry.getType(itemId) != PackRegistry.TYPE_ITEM) {
                return;
            }
            int tilesWide = itemsBitmap.getWidth() / 16;
            int tile = packRegistry.getUvTop(itemId);
            int tileX = tile % tilesWide;
            int tileY = tile / tilesWide;
            if ((tileY + 1) * 16 > itemsBitmap.getHeight()) {
                return;
            }
            source.set(tileX * 16, tileY * 16, (tileX + 1) * 16,
                    (tileY + 1) * 16);
            destination.set(left + dp(5), top + dp(5),
                    left + slotSize - dp(6), top + slotSize - dp(5));
            paint.setColor(Color.WHITE);
            canvas.drawBitmap(itemsBitmap, source, destination, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX();
            float y = event.getY();
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                lastX = x;
                lastY = y;
                totalDrag = 0;
                downTime = System.currentTimeMillis();
                breakStarted = false;
                if (isHotbarTouch(x, y)) {
                    gesture = GESTURE_HOTBAR;
                    chooseHotbar(x);
                } else if (isLeftControl(x, y)) {
                    if (isJumpTouch(x, y)) {
                        gesture = GESTURE_JUMP;
                        handleMovement(0, 0, true);
                    } else {
                        gesture = GESTURE_DPAD;
                        updateDpad(x, y);
                    }
                } else {
                    gesture = GESTURE_LOOK;
                    handler.postDelayed(breakRunnable, 350);
                }
                return true;
            }
            if (event.getAction() == MotionEvent.ACTION_MOVE) {
                if (gesture == GESTURE_LOOK) {
                    float deltaX = x - lastX;
                    float deltaY = y - lastY;
                    totalDrag += Math.abs(deltaX) + Math.abs(deltaY);
                    if (totalDrag > dp(14)) {
                        handler.removeCallbacks(breakRunnable);
                        if (breakStarted) {
                            sendBlockAction(1);
                            breakStarted = false;
                        }
                        handleLook(deltaX, deltaY);
                    }
                    lastX = x;
                    lastY = y;
                } else if (gesture == GESTURE_DPAD) {
                    updateDpad(x, y);
                } else if (gesture == GESTURE_HOTBAR) {
                    chooseHotbar(x);
                }
                return true;
            }
            if (event.getAction() == MotionEvent.ACTION_UP
                    || event.getAction() == MotionEvent.ACTION_CANCEL) {
                handler.removeCallbacks(breakRunnable);
                if (gesture == GESTURE_LOOK) {
                    if (breakStarted) {
                        sendBlockAction(1);
                    } else if (totalDrag < dp(14)) {
                        if (System.currentTimeMillis() - downTime < 350) {
                            sendBlockAction(2);
                        } else {
                            sendBlockAction(0);
                            sendBlockAction(1);
                        }
                    }
                } else if (gesture == GESTURE_DPAD && dpadDirection != 0) {
                    handler.removeCallbacks(movementRunnable);
                    handleMovement(0, 0, false);
                }
                gesture = GESTURE_NONE;
                breakStarted = false;
                dpadDirection = 0;
                return true;
            }
            return true;
        }

        private boolean isHotbarTouch(float x, float y) {
            int slotSize = dp(42);
            int startX = (getWidth() - slotSize * 9) / 2;
            return y >= getHeight() - dp(52) && y < getHeight()
                    && x >= startX && x < startX + slotSize * 9;
        }

        private void chooseHotbar(float x) {
            int slotSize = dp(42);
            int startX = (getWidth() - slotSize * 9) / 2;
            int slot = (int) ((x - startX) / slotSize);
            if (slot >= 0 && slot < 9 && slot != selectedHotbarSlot) {
                selectHotbar(slot);
            }
        }

        private boolean isLeftControl(float x, float y) {
            return x < dp(300) && y > getHeight() - dp(220);
        }

        private boolean isJumpTouch(float x, float y) {
            float centerY = getHeight() - dp(112);
            return x > dp(205) && Math.abs(y - centerY) < dp(40);
        }

        private void updateDpad(float x, float y) {
            float centerX = dp(108);
            float centerY = getHeight() - dp(112);
            float deltaX = x - centerX;
            float deltaY = y - centerY;
            float strafe = 0;
            float forward = 0;
            if (Math.abs(deltaX) > Math.abs(deltaY)) {
                strafe = deltaX < 0 ? -1 : 1;
            } else {
                forward = deltaY < 0 ? 1 : -1;
            }
            int direction = (int) (strafe + 2 * forward);
            if (direction != dpadDirection) {
                dpadDirection = direction;
                currentStrafe = strafe;
                currentForward = forward;
                handleMovement(strafe, forward, false);
                handler.removeCallbacks(movementRunnable);
                if (direction != 0) {
                    handler.postDelayed(movementRunnable, 100);
                }
            }
        }
    }

    private final class InventoryView extends View {
        private final Paint paint = new Paint();
        private final Rect source = new Rect();
        private final Rect destination = new Rect();
        private int selectedSlot = -1;

        InventoryView(Context context) {
            super(context);
            paint.setAntiAlias(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(Color.argb(210, 0, 0, 0));
            int slotSize = Math.min(dp(58), (getWidth() - dp(32)) / 9);
            int gridWidth = slotSize * 9;
            int startX = (getWidth() - gridWidth) / 2;
            int startY = (getHeight() - slotSize * 4) / 2;
            drawUiTile(canvas, paint, source, destination, 3,
                    startX - dp(8), startY - dp(8), gridWidth + dp(16),
                    slotSize * 4 + dp(16));
            paint.setColor(Color.WHITE);
            paint.setTextSize(dp(14));
            canvas.drawText("Inventory - tap a source, then a destination",
                    startX, startY - dp(12), paint);
            int screenSlot;
            for (screenSlot = 0; screenSlot < 36; screenSlot++) {
                int row = screenSlot / 9;
                int column = screenSlot % 9;
                int inventorySlot = row == 3 ? column : 9 + row * 9 + column;
                int left = startX + column * slotSize;
                int top = startY + row * slotSize;
                if (!drawUiTile(canvas, paint, source, destination,
                        inventorySlot == selectedSlot ? 1 : 0, left, top,
                        slotSize - dp(3), slotSize - dp(3))) {
                    paint.setColor(inventorySlot == selectedSlot
                            ? Color.rgb(245, 220, 90) : Color.rgb(95, 95, 95));
                    canvas.drawRect(left, top, left + slotSize - dp(3),
                            top + slotSize - dp(3), paint);
                }
                int itemId = world.getInventoryId(inventorySlot);
                if (itemId != 0 && itemsBitmap != null && packRegistry != null
                        && packRegistry.getType(itemId) == PackRegistry.TYPE_ITEM) {
                    int tilesWide = itemsBitmap.getWidth() / 16;
                    int tile = packRegistry.getUvTop(itemId);
                    int tileX = tile % tilesWide;
                    int tileY = tile / tilesWide;
                    if ((tileY + 1) * 16 <= itemsBitmap.getHeight()) {
                        source.set(tileX * 16, tileY * 16,
                                (tileX + 1) * 16, (tileY + 1) * 16);
                        destination.set(left + dp(5), top + dp(5),
                                left + slotSize - dp(8), top + slotSize - dp(8));
                        paint.setColor(Color.WHITE);
                        canvas.drawBitmap(itemsBitmap, source, destination, paint);
                    }
                }
                int count = world.getInventoryCount(inventorySlot);
                if (count > 0) {
                    paint.setColor(Color.WHITE);
                    paint.setTextSize(dp(12));
                    canvas.drawText(String.valueOf(count), left + dp(4),
                            top + slotSize - dp(7), paint);
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() != MotionEvent.ACTION_UP) {
                return true;
            }
            int slotSize = Math.min(dp(58), (getWidth() - dp(32)) / 9);
            int startX = (getWidth() - slotSize * 9) / 2;
            int startY = (getHeight() - slotSize * 4) / 2;
            int column = ((int) event.getX() - startX) / slotSize;
            int row = ((int) event.getY() - startY) / slotSize;
            if (column < 0 || column >= 9 || row < 0 || row >= 4
                    || event.getX() < startX || event.getX() >= startX + slotSize * 9
                    || event.getY() < startY || event.getY() >= startY + slotSize * 4) {
                return true;
            }
            int destinationSlot = row == 3 ? column : 9 + row * 9 + column;
            if (selectedSlot < 0) {
                selectedSlot = destinationSlot;
            } else if (selectedSlot == destinationSlot) {
                selectedSlot = -1;
            } else {
                swapInventory(selectedSlot, destinationSlot);
                selectedSlot = -1;
            }
            invalidate();
            return true;
        }
    }
}
