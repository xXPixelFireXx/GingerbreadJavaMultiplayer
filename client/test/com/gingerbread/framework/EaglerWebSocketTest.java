package com.gingerbread.framework;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;

public final class EaglerWebSocketTest {
    public static void main(String[] args) throws Exception {
        testHandshakeAndPacketRoundTrip();
        testInvalidUpgradeRejected();
        System.out.println("Eagler WebSocket tests passed");
    }

    private static void testHandshakeAndPacketRoundTrip() throws Exception {
        final MockServer server = new MockServer();
        Thread serverThread = new Thread(server, "EaglerWebSocketMock");
        serverThread.start();

        EaglerWebSocket connection = EaglerWebSocket.open(
                "ws://127.0.0.1:" + server.port() + "/eagler?token=test");
        Throwable clientFailure = null;
        try {
            connection.performEaglerLogin("Test_User");
            connection.sendMinecraftPacket(0x05, new byte[] { 0x01, 0x02 });
            EaglerWebSocket.MinecraftPacket packet =
                    connection.readMinecraftPacket();
            require(packet.id == 0x02, "unexpected Minecraft packet ID");
            require(packet.payload.length == 2
                    && packet.payload[0] == (byte) 0xaa
                    && packet.payload[1] == (byte) 0xbb,
                    "unexpected Minecraft packet payload");
        } catch (Throwable exception) {
            clientFailure = exception;
        } finally {
            connection.close();
        }

        serverThread.join(5000);
        require(!serverThread.isAlive(), "mock server did not finish");
        server.rethrowFailure();
        if (clientFailure != null) {
            throw new Exception("client failed the mock WebSocket exchange",
                    clientFailure);
        }
    }

    private static void testInvalidUpgradeRejected() throws Exception {
        final ServerSocket listener = new ServerSocket(0);
        final Throwable[] failure = new Throwable[1];
        Thread serverThread = new Thread(new Runnable() {
            public void run() {
                try {
                    Socket socket = listener.accept();
                    socket.setSoTimeout(5000);
                    DataInputStream input = new DataInputStream(
                            socket.getInputStream());
                    readHeader(input, "sec-websocket-key");
                    while (readLine(input).length() != 0) {
                    }
                    socket.getOutputStream().write(
                            ("HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: invalid\r\n\r\n")
                                    .getBytes("US-ASCII"));
                    socket.getOutputStream().flush();
                    socket.close();
                    listener.close();
                } catch (Throwable exception) {
                    failure[0] = exception;
                }
            }
        }, "InvalidWebSocketMock");
        serverThread.start();

        boolean rejected = false;
        try {
            EaglerWebSocket.open("ws://127.0.0.1:"
                    + listener.getLocalPort() + "/");
        } catch (IOException expected) {
            rejected = expected.getMessage().contains("invalid WebSocket key");
        } finally {
            listener.close();
        }
        serverThread.join(5000);
        require(rejected, "invalid WebSocket upgrade was accepted");
        require(!serverThread.isAlive(), "invalid-upgrade server did not finish");
        if (failure[0] != null) {
            throw new Exception("invalid-upgrade mock server failed", failure[0]);
        }
    }

    private static final class MockServer implements Runnable {
        private final ServerSocket listener;
        private volatile Throwable failure;

        MockServer() throws IOException {
            listener = new ServerSocket(0);
        }

        int port() {
            return listener.getLocalPort();
        }

        public void run() {
            Socket socket = null;
            try {
                socket = listener.accept();
                socket.setSoTimeout(5000);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                String request = readLine(input);
                require(request.equals("GET /eagler?token=test HTTP/1.1"),
                        "unexpected WebSocket request target");
                String key = readHeader(input, "sec-websocket-key");
                while (readLine(input).length() != 0) {
                }
                String accepted = acceptKey(key);
                socket.getOutputStream().write(
                        ("HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: keep-alive, Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accepted + "\r\n\r\n")
                                .getBytes("US-ASCII"));
                socket.getOutputStream().flush();
                verifyLogin(readClientMessage(input));
                writeServerMessage(socket, serverIdentification());
                verifyUsername(readClientMessage(input));
                writeServerMessage(socket, uuidResponse());
                verifyMessageId(readClientMessage(input), 0x07);
                verifyMessageId(readClientMessage(input), 0x08);
                writeServerMessage(socket, new byte[] { 0x09 });

                byte[] outgoing = readClientMessage(input);
                require(outgoing.length == 3 && outgoing[0] == 0x05
                        && outgoing[1] == 0x01 && outgoing[2] == 0x02,
                        "outgoing Minecraft packet was not raw protocol data");
                writeServerMessage(socket,
                        new byte[] { 0x02, (byte) 0xaa, (byte) 0xbb });
                int closeOpcode = readClientFrame(input)[0] & 0x0f;
                require(closeOpcode == 0x08, "client did not send close frame");
                socket.close();
                listener.close();
            } catch (Throwable exception) {
                failure = exception;
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
                try {
                    listener.close();
                } catch (IOException ignored) {
                }
            }
        }

        void rethrowFailure() throws Exception {
            if (failure != null) {
                throw new Exception("mock server failed", failure);
            }
        }
    }

    private static void verifyLogin(byte[] message) throws Exception {
        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(message));
        require(input.readUnsignedByte() == 0x01, "wrong login packet ID");
        require(input.readUnsignedByte() == 0x02, "wrong handshake marker");
        require(input.readUnsignedShort() == 2, "wrong Eagler version count");
        require(input.readUnsignedShort() == 3, "missing Eagler protocol 3");
        require(input.readUnsignedShort() == 2, "missing Eagler protocol 2");
        require(input.readUnsignedShort() == 1, "wrong Minecraft version count");
        require(input.readUnsignedShort() == 47, "missing Minecraft protocol 47");
        readAsciiByteString(input);
        require("1.8.8".equals(readAsciiByteString(input)),
                "wrong Minecraft version");
        require(input.readUnsignedByte() == 0, "unexpected handshake flags");
        require("Test_User".equals(readAsciiByteString(input)),
                "wrong username in handshake");
        require(input.available() == 0, "trailing login handshake bytes");
    }

    private static byte[] serverIdentification() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeByte(0x02);
        output.writeShort(3);
        output.writeShort(47);
        writeAsciiByteString(output, "mock");
        writeAsciiByteString(output, "1.8.8");
        output.writeByte(0);
        output.writeShort(0);
        return bytes.toByteArray();
    }

    private static void verifyUsername(byte[] message) throws Exception {
        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(message));
        require(input.readUnsignedByte() == 0x04, "wrong username packet ID");
        require("Test_User".equals(readVarIntString(input)),
                "wrong username packet name");
        require("default".equals(readVarIntString(input)),
                "wrong username packet skin");
        require(input.readUnsignedByte() == 0, "unexpected username flags");
        require(input.available() == 0, "trailing username packet bytes");
    }

    private static byte[] uuidResponse() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeByte(0x05);
        writeVarIntString(output, "Test_User");
        output.write(new byte[16]);
        return bytes.toByteArray();
    }

    private static void verifyMessageId(byte[] message, int expected)
            throws IOException {
        require(message.length > 0 && (message[0] & 0xff) == expected,
                "unexpected Eagler handshake packet ID");
    }

    private static byte[] readClientMessage(DataInputStream input)
            throws IOException {
        byte[] frame = readClientFrame(input);
        require(frame[0] == 0x02, "client message is not binary");
        byte[] message = new byte[frame.length - 1];
        System.arraycopy(frame, 1, message, 0, message.length);
        return message;
    }

    private static byte[] readClientFrame(DataInputStream input)
            throws IOException {
        int first = input.readUnsignedByte();
        int second = input.readUnsignedByte();
        require((first & 0x80) != 0, "fragmented client frame");
        require((second & 0x80) != 0, "client frame was not masked");
        int length = second & 0x7f;
        if (length == 126) {
            length = input.readUnsignedShort();
        } else if (length == 127) {
            throw new IOException("unexpected large client test frame");
        }
        byte[] mask = new byte[4];
        input.readFully(mask);
        byte[] payload = new byte[length];
        input.readFully(payload);
        int index;
        for (index = 0; index < payload.length; index++) {
            payload[index] ^= mask[index & 3];
        }
        byte[] result = new byte[payload.length + 1];
        result[0] = (byte) (first & 0x0f);
        System.arraycopy(payload, 0, result, 1, payload.length);
        return result;
    }

    private static void writeServerMessage(Socket socket, byte[] payload)
            throws IOException {
        DataOutputStream output = new DataOutputStream(socket.getOutputStream());
        output.writeByte(0x82);
        output.writeByte(payload.length);
        output.write(payload);
        output.flush();
    }

    private static String readHeader(DataInputStream input, String wanted)
            throws IOException {
        String line;
        while ((line = readLine(input)).length() != 0) {
            int colon = line.indexOf(':');
            if (colon > 0 && wanted.equalsIgnoreCase(line.substring(0, colon))) {
                return line.substring(colon + 1).trim();
            }
        }
        throw new EOFException("missing header " + wanted);
    }

    private static String readLine(DataInputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value < 0) {
                throw new EOFException("connection closed before HTTP line");
            }
            if (value == '\n') {
                byte[] line = bytes.toByteArray();
                int length = line.length;
                if (length > 0 && line[length - 1] == '\r') {
                    length--;
                }
                return new String(line, 0, length, "US-ASCII");
            }
            bytes.write(value);
        }
    }

    private static String acceptKey(String key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                        .getBytes("US-ASCII"));
        StringBuffer result = new StringBuffer();
        int index;
        for (index = 0; index < digest.length; index += 3) {
            int remaining = digest.length - index;
            int value = (digest[index] & 0xff) << 16;
            if (remaining > 1) {
                value |= (digest[index + 1] & 0xff) << 8;
            }
            if (remaining > 2) {
                value |= digest[index + 2] & 0xff;
            }
            result.append(base64Char((value >>> 18) & 0x3f));
            result.append(base64Char((value >>> 12) & 0x3f));
            result.append(remaining > 1 ? base64Char((value >>> 6) & 0x3f) : '=');
            result.append(remaining > 2 ? base64Char(value & 0x3f) : '=');
        }
        return result.toString();
    }

    private static char base64Char(int value) {
        return "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
                .charAt(value);
    }

    private static void writeAsciiByteString(DataOutputStream output,
            String value) throws IOException {
        byte[] bytes = value.getBytes("US-ASCII");
        output.writeByte(bytes.length);
        output.write(bytes);
    }

    private static String readAsciiByteString(DataInputStream input)
            throws IOException {
        byte[] value = new byte[input.readUnsignedByte()];
        input.readFully(value);
        return new String(value, "US-ASCII");
    }

    private static void writeVarIntString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static String readVarIntString(DataInputStream input)
            throws IOException {
        int length = input.readUnsignedByte();
        byte[] value = new byte[length];
        input.readFully(value);
        return new String(value, "UTF-8");
    }

    private static void writeVarInt(DataOutputStream output, int value)
            throws IOException {
        while ((value & 0xffffff80) != 0) {
            output.writeByte((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        output.writeByte(value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
