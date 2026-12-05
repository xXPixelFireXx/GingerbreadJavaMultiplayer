package com.gingerbread.framework;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;

public final class FrameworkService extends Service {
    private static final String TAG = "JPE188Framework";
    private static final int LISTEN_PORT = 8765;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean stopping;
    private volatile ServerSocket listener;
    private volatile LocalClient activeClient;
    private Thread acceptThread;

    @Override
    public void onCreate() {
        super.onCreate();
        acceptThread = new Thread(new Runnable() {
            public void run() {
                listen();
            }
        }, "JpeFrameworkListener");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        ServerSocket server = listener;
        if (server != null) {
            try {
                server.close();
            } catch (IOException exception) {
                report("Unable to stop local WISP listener: " + exception.getMessage());
            }
        }
        LocalClient client = activeClient;
        if (client != null) {
            client.close("Framework service stopped");
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void listen() {
        try {
            listener = new ServerSocket(LISTEN_PORT, 4,
                    InetAddress.getByName("127.0.0.1"));
            report("Listening on ws://127.0.0.1:" + LISTEN_PORT + "/wisp");
            while (!stopping) {
                final Socket socket = listener.accept();
                socket.setSoTimeout(0);
                final LocalClient client = new LocalClient(socket);
                LocalClient previous = activeClient;
                activeClient = client;
                if (previous != null) {
                    previous.close("Replaced by a new local client");
                }
                Thread thread = new Thread(client, "JpeLocalWebSocket");
                thread.setDaemon(true);
                thread.start();
            }
        } catch (IOException exception) {
            if (!stopping) {
                report("Local WISP listener failed: " + exception.getMessage());
            }
        }
    }

    private void report(final String message) {
        mainHandler.post(new Runnable() {
            public void run() {
                Log.i(TAG, message);
                Toast.makeText(FrameworkService.this, message,
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private final class LocalClient implements Runnable {
        private final Socket socket;
        private final Object writeLock = new Object();
        private volatile boolean closed;
        private volatile WebSocket websocket;
        private volatile Minecraft18Connection minecraft;
        private volatile int connectionGeneration;

        LocalClient(Socket clientSocket) {
            socket = clientSocket;
        }

        public void run() {
            try {
                websocket = new WebSocket(socket);
                websocket.accept();
                while (!closed && !stopping) {
                    byte[] message = websocket.readBinary();
                    if (message == null) {
                        break;
                    }
                    handleWisp(PacketCodec.decode(message));
                }
            } catch (IOException exception) {
                if (!closed && !stopping) {
                    if (exception instanceof EOFException) {
                        Log.i(TAG, "Local WISP client closed its WebSocket");
                    } else {
                        sendStatus(2, exception.getMessage());
                    }
                }
            } finally {
                close("Local client disconnected", false);
            }
        }

        private void handleWisp(PacketCodec.Packet packet) throws IOException {
            if (packet.id == 0x01) {
                connect(packet.payload);
            } else if (packet.id == 0x02) {
                handleJpe(PacketCodec.decode(packet.payload));
            } else if (packet.id == 0x03) {
                close("Client closed WISP session");
            } else if (packet.id == 0x04) {
                if (packet.payload.length != 0) {
                    throw new IOException("WISP CONTINUE payload must be empty");
                }
            } else {
                throw new IOException("unknown WISP frame type: " + packet.id);
            }
        }

        private void connect(byte[] payload) throws IOException {
            DataInputStream input = new DataInputStream(
                    new ByteArrayInputStream(payload));
            String host = readString(input);
            int port = input.readUnsignedShort();
            String username = readString(input);
            requireEnd(input);
            if (host.length() == 0 || username.length() == 0
                    || username.length() > 16 || port == 0) {
                throw new IOException("invalid Java server connection parameters");
            }
            final int generation = ++connectionGeneration;
            Minecraft18Connection old = minecraft;
            if (old != null) {
                old.close();
            }
            sendStatus(0, "Connecting to " + host + ":" + port);
            minecraft = new Minecraft18Connection(host, port, username,
                    new Minecraft18Connection.Listener() {
                        public void onPacket(int id, byte[] body) {
                            if (!closed && generation == connectionGeneration) {
                                sendJpe(id, body);
                            }
                        }

                        public void onStatus(int status, String reason) {
                            if (!closed && generation == connectionGeneration) {
                                sendStatus(status, reason);
                            }
                        }
                    });
            minecraft.start();
        }

        private void handleJpe(PacketCodec.Packet packet) throws IOException {
            Minecraft18Connection connection = minecraft;
            if (connection == null) {
                throw new IOException("connect to a Java server before sending gameplay packets");
            }
            connection.handleJpe(packet.id, packet.payload);
        }

        private void sendJpe(int packetId, byte[] payload) {
            try {
                sendWisp(0x02, PacketCodec.encode(packetId, payload));
            } catch (IOException exception) {
                report("Unable to send JPE packet to local WebSocket client: "
                        + exception.getMessage());
                close(exception.getMessage(), false);
            }
        }

        private void sendStatus(int status, String reason) {
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                DataOutputStream output = new DataOutputStream(bytes);
                output.writeByte(status);
                writeString(output, reason == null ? "" : reason);
                sendJpe(0x10, bytes.toByteArray());
            } catch (IOException exception) {
                report("Unable to send connection status to local WebSocket client: "
                        + exception.getMessage());
                close(exception.getMessage(), false);
            }
        }

        private void sendWisp(int type, byte[] payload) throws IOException {
            WebSocket peer = websocket;
            if (peer == null || closed) {
                throw new IOException("local WebSocket is closed");
            }
            synchronized (writeLock) {
                peer.writeBinary(PacketCodec.encode(type, payload));
            }
        }

        void close(String reason) {
            close(reason, true);
        }

        private synchronized void close(String reason, boolean sendReason) {
            if (closed) {
                return;
            }
            closed = true;
            connectionGeneration++;
            Minecraft18Connection connection = minecraft;
            if (connection != null) {
                connection.close();
            }
            WebSocket peer = websocket;
            if (peer != null && sendReason) {
                try {
                    synchronized (writeLock) {
                        peer.writeBinary(PacketCodec.encode(0x03,
                                reason.getBytes("UTF-8")));
                    }
                } catch (IOException exception) {
                    report("Unable to send WISP close reason: "
                            + exception.getMessage());
                }
            }
            try {
                socket.close();
            } catch (IOException exception) {
                report("Unable to close local client socket: " + exception.getMessage());
            }
        }
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "UTF-8");
    }

    private static void writeString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        if (bytes.length > 65535) {
            throw new IOException("UTF-8 string exceeds protocol limit");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private static void requireEnd(DataInputStream input) throws IOException {
        if (input.available() != 0) {
            throw new IOException("WISP CONNECT payload contains trailing bytes");
        }
    }

    private static final class WebSocket {
        private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        private final Socket socket;
        private final DataInputStream input;
        private final OutputStream output;

        WebSocket(Socket client) throws IOException {
            socket = client;
            input = new DataInputStream(client.getInputStream());
            output = client.getOutputStream();
        }

        void accept() throws IOException {
            String headers = readHeaders(input);
            String[] lines = headers.split("\r\n");
            if (lines.length == 0 || !lines[0].startsWith("GET /wisp ")) {
                throw new IOException("WebSocket endpoint must be /wisp");
            }
            String key = null;
            String protocol = null;
            int i;
            for (i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 1) {
                    continue;
                }
                String name = lines[i].substring(0, colon).trim();
                String value = lines[i].substring(colon + 1).trim();
                if ("Sec-WebSocket-Key".equalsIgnoreCase(name)) {
                    key = value;
                } else if ("Sec-WebSocket-Protocol".equalsIgnoreCase(name)) {
                    protocol = value;
                }
            }
            if (key == null || !"wisp-v1".equals(protocol)) {
                throw new IOException("WebSocket requires the wisp-v1 subprotocol");
            }
            String accept;
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-1");
                byte[] hash = digest.digest((key + GUID).getBytes("US-ASCII"));
                accept = android.util.Base64.encodeToString(hash,
                        android.util.Base64.NO_WRAP);
            } catch (java.security.NoSuchAlgorithmException exception) {
                throw new IOException("SHA-1 is unavailable for WebSocket handshake");
            }
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n"
                    + "Sec-WebSocket-Protocol: wisp-v1\r\n\r\n";
            output.write(response.getBytes("US-ASCII"));
            output.flush();
        }

        byte[] readBinary() throws IOException {
            while (true) {
                int first = input.readUnsignedByte();
                int second = input.readUnsignedByte();
                boolean fin = (first & 0x80) != 0;
                int opcode = first & 0x0f;
                boolean masked = (second & 0x80) != 0;
                if ((first & 0x70) != 0 || !fin || !masked) {
                    throw new IOException("unsupported or unmasked WebSocket frame");
                }
                long length = second & 0x7f;
                if (length == 126) {
                    length = input.readUnsignedShort();
                } else if (length == 127) {
                    length = input.readLong();
                }
                if (length < 0 || length > 65537
                        || (opcode >= 8 && length > 125)) {
                    throw new IOException("WebSocket message exceeds WISP limits");
                }
                byte[] mask = new byte[4];
                input.readFully(mask);
                byte[] payload = new byte[(int) length];
                input.readFully(payload);
                int i;
                for (i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
                if (opcode == 8) {
                    writeFrame(8, payload);
                    return null;
                }
                if (opcode == 9) {
                    writeFrame(10, payload);
                    continue;
                }
                if (opcode == 10) {
                    continue;
                }
                if (opcode != 2) {
                    throw new IOException("WISP requires binary WebSocket messages");
                }
                return payload;
            }
        }

        void writeBinary(byte[] payload) throws IOException {
            writeFrame(2, payload);
        }

        private void writeFrame(int opcode, byte[] payload) throws IOException {
            synchronized (output) {
                output.write(0x80 | opcode);
                if (payload.length < 126) {
                    output.write(payload.length);
                } else if (payload.length <= 65535) {
                    output.write(126);
                    output.write((payload.length >>> 8) & 0xff);
                    output.write(payload.length & 0xff);
                } else {
                    throw new IOException("WebSocket frame exceeds WISP limits");
                }
                output.write(payload);
                output.flush();
            }
        }

        private static String readHeaders(InputStream input) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
            int matched = 0;
            while (bytes.size() < 8192) {
                int value = input.read();
                if (value < 0) {
                    throw new EOFException("connection closed during WebSocket handshake");
                }
                bytes.write(value);
                if ((matched == 0 && value == '\r')
                        || (matched == 1 && value == '\n')
                        || (matched == 2 && value == '\r')
                        || (matched == 3 && value == '\n')) {
                    matched++;
                    if (matched == 4) {
                        return new String(bytes.toByteArray(), "US-ASCII");
                    }
                } else {
                    matched = value == '\r' ? 1 : 0;
                }
            }
            throw new IOException("WebSocket handshake headers exceed limit");
        }
    }
}
