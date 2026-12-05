package com.gingerbread.framework;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

import java.io.IOException;

public final class FrameworkService extends Service {
    public interface Client {
        void onPacket(int id, byte[] payload);
        void onStatus(int status, String reason);
    }

    public final class LocalBinder extends Binder {
        public FrameworkService getService() {
            return FrameworkService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Object connectionLock = new Object();
    private Minecraft18Connection minecraft;
    private Client client;
    private int generation;

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void connect(final String host, final int port, final String username,
            final Client listener) {
        if (host == null || host.length() == 0 || port < 1 || port > 65535
                || username == null || username.length() == 0
                || username.length() > 16 || listener == null) {
            throw new IllegalArgumentException("invalid Minecraft connection parameters");
        }
        connectInternal(host, port, null, username, listener);
    }

    public void connectWebSocket(final String endpoint, final String username,
            final Client listener) {
        if (username == null || username.length() == 0
                || username.length() > 16 || listener == null) {
            throw new IllegalArgumentException("invalid Eaglercraft connection parameters");
        }
        try {
            EaglerWebSocket.validateEndpoint(endpoint);
        } catch (IOException exception) {
            throw new IllegalArgumentException("invalid Eaglercraft WebSocket URL: "
                    + exception.getMessage());
        }
        connectInternal(null, 0, endpoint, username, listener);
    }

    private void connectInternal(final String host, final int port,
            final String endpoint, final String username, final Client listener) {
        final int connectionGeneration;
        Minecraft18Connection previous;
        synchronized (connectionLock) {
            connectionGeneration = ++generation;
            previous = minecraft;
            client = listener;
            minecraft = null;
        }
        if (previous != null) {
            previous.close();
        }

        listener.onStatus(0, endpoint == null
                ? "Connecting to " + host + ":" + port
                : "Connecting to Eaglercraft WebSocket " + endpoint);
        Minecraft18Connection connection = endpoint == null
                ? new Minecraft18Connection(host, port, username,
                        createListener(connectionGeneration))
                : new Minecraft18Connection(endpoint, username,
                        createListener(connectionGeneration));
        synchronized (connectionLock) {
            if (generation != connectionGeneration) {
                connection.close();
                return;
            }
            minecraft = connection;
        }
        connection.start();
    }

    private Minecraft18Connection.Listener createListener(
            final int connectionGeneration) {
        return new Minecraft18Connection.Listener() {
                    public void onPacket(int id, byte[] payload) {
                        Client active;
                        synchronized (connectionLock) {
                            if (generation != connectionGeneration) {
                                return;
                            }
                            active = client;
                        }
                        if (active != null) {
                            active.onPacket(id, payload);
                        }
                    }

                    public void onStatus(int status, String reason) {
                        Client active;
                        synchronized (connectionLock) {
                            if (generation != connectionGeneration) {
                                return;
                            }
                            active = client;
                        }
                        if (active != null) {
                            active.onStatus(status, reason);
                        }
                    }
                };
    }

    public void sendPacket(int packetId, byte[] payload) throws IOException {
        Minecraft18Connection connection;
        synchronized (connectionLock) {
            connection = minecraft;
        }
        if (connection == null) {
            throw new IOException("Minecraft session is not connected");
        }
        connection.handleJpe(packetId, payload);
    }

    public void disconnect(String reason) {
        Minecraft18Connection connection;
        Client listener;
        synchronized (connectionLock) {
            generation++;
            connection = minecraft;
            minecraft = null;
            listener = client;
            client = null;
        }
        if (connection != null) {
            connection.close();
        }
        if (listener != null) {
            listener.onStatus(2, reason == null ? "Disconnected" : reason);
        }
    }

    @Override
    public void onDestroy() {
        disconnect("Framework service stopped");
        super.onDestroy();
    }
}
