package com.gingerbread.framework;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;
import java.util.Hashtable;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

final class EaglerWebSocket {
    private static final String WEBSOCKET_GUID =
            "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE_SIZE = 2 * 1024 * 1024;
    private static final int MAX_HTTP_HEADER_SIZE = 16384;
    private static final int EAGLER_PROTOCOL_VERSION = 3;
    private static final int MINECRAFT_PROTOCOL_VERSION = 47;
    private static final char[] BASE64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
                    .toCharArray();

    private final Socket socket;
    private final DataInputStream input;
    private final OutputStream output;
    private final Endpoint endpoint;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    private EaglerWebSocket(Socket connectedSocket, Endpoint target)
            throws IOException {
        socket = connectedSocket;
        input = new DataInputStream(new BufferedInputStream(
                connectedSocket.getInputStream()));
        output = connectedSocket.getOutputStream();
        endpoint = target;
        performUpgrade();
        socket.setSoTimeout(0);
    }

    static void validateEndpoint(String address) throws IOException {
        parseEndpoint(address);
    }

    static EaglerWebSocket open(String address) throws IOException {
        Endpoint target = parseEndpoint(address);
        Socket rawSocket = new Socket();
        try {
            rawSocket.connect(new InetSocketAddress(target.host, target.port),
                    10000);
            rawSocket.setSoTimeout(20000);
            Socket connected = target.secure
                    ? wrapWithTls(rawSocket, target.host, target.port)
                    : rawSocket;
            return new EaglerWebSocket(connected, target);
        } catch (IOException exception) {
            closeQuietly(rawSocket);
            throw exception;
        } catch (RuntimeException exception) {
            closeQuietly(rawSocket);
            throw new IOException("Unable to open WebSocket: "
                    + messageOf(exception), exception);
        }
    }

    void performEaglerLogin(String username) throws IOException {
        validateUsername(username);
        sendBinaryMessage(createLoginRequest(username));
        validateServerIdentification(readBinaryMessage());

        ByteArrayOutputStream usernamePacket = new ByteArrayOutputStream();
        DataOutputStream usernameOutput = new DataOutputStream(usernamePacket);
        usernameOutput.writeByte(0x04);
        writeVarIntString(usernameOutput, username);
        writeVarIntString(usernameOutput, "default");
        usernameOutput.writeByte(0);
        sendBinaryMessage(usernamePacket.toByteArray());

        validateUuidResponse(readBinaryMessage());
        sendBinaryMessage(createSkinRequest());
        sendBinaryMessage(new byte[] { 0x08 });
        validateReadyResponse(readBinaryMessage());
    }

    void sendMinecraftPacket(int packetId, byte[] payload) throws IOException {
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }
        ByteArrayOutputStream packet = new ByteArrayOutputStream(
                payload.length + 5);
        DataOutputStream packetOutput = new DataOutputStream(packet);
        writeVarInt(packetOutput, packetId);
        packetOutput.write(payload);
        sendBinaryMessage(packet.toByteArray());
    }

    MinecraftPacket readMinecraftPacket() throws IOException {
        byte[] message = readBinaryMessage();
        DataInputStream packetInput = new DataInputStream(
                new ByteArrayInputStream(message));
        int packetId = readVarInt(packetInput);
        byte[] payload = new byte[packetInput.available()];
        packetInput.readFully(payload);
        return new MinecraftPacket(packetId, payload);
    }

    void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            try {
                byte[] closeCode = new byte[] { 0x03, (byte) 0xe8 };
                writeFrame(0x08, closeCode);
            } catch (IOException ignored) {
            } finally {
                closed = true;
            }
        }
        closeQuietly(socket);
    }

    private void performUpgrade() throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = base64(nonce);
        String path = endpoint.path.length() == 0 ? "/" : endpoint.path;
        if (endpoint.query != null && endpoint.query.length() > 0) {
            path += "?" + endpoint.query;
        }
        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + endpoint.hostHeader() + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Origin: null\r\n\r\n";
        output.write(request.getBytes("US-ASCII"));
        output.flush();

        int totalHeaderBytes = 0;
        String statusLine = readHttpLine();
        totalHeaderBytes += statusLine.length() + 2;
        if (!statusLine.startsWith("HTTP/1.1 101 ")
                && !statusLine.startsWith("HTTP/1.0 101 ")) {
            throw new IOException("WebSocket upgrade rejected: " + statusLine);
        }
        Hashtable<String, String> headers = new Hashtable<String, String>();
        while (true) {
            String line = readHttpLine();
            totalHeaderBytes += line.length() + 2;
            if (totalHeaderBytes > MAX_HTTP_HEADER_SIZE) {
                throw new IOException("WebSocket response headers exceed limit");
            }
            if (line.length() == 0) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IOException("invalid WebSocket response header");
            }
            String name = line.substring(0, colon).trim().toLowerCase();
            String value = line.substring(colon + 1).trim();
            headers.put(name, value);
        }
        if (!containsToken(headers.get("connection"), "upgrade")
                || !"websocket".equalsIgnoreCase(headers.get("upgrade"))) {
            throw new IOException("server did not accept the WebSocket upgrade");
        }
        String acceptedKey = headers.get("sec-websocket-accept");
        if (!websocketAccept(key).equals(acceptedKey)) {
            throw new IOException("server returned an invalid WebSocket key");
        }
        if (headers.containsKey("sec-websocket-extensions")) {
            throw new IOException("server enabled unsupported WebSocket extensions");
        }
    }

    private String readHttpLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (line.size() <= MAX_HTTP_HEADER_SIZE) {
            int value = input.read();
            if (value < 0) {
                throw new EOFException("connection closed during WebSocket upgrade");
            }
            if (value == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') {
                    length--;
                }
                return new String(bytes, 0, length, "US-ASCII");
            }
            line.write(value);
        }
        throw new IOException("WebSocket response line exceeds limit");
    }

    private byte[] readBinaryMessage() throws IOException {
        ByteArrayOutputStream fragmented = null;
        int fragmentedOpcode = 0;
        while (true) {
            int first = input.readUnsignedByte();
            int second = input.readUnsignedByte();
            boolean fin = (first & 0x80) != 0;
            if ((first & 0x70) != 0) {
                throw new IOException("WebSocket frame uses unsupported extensions");
            }
            int opcode = first & 0x0f;
            boolean masked = (second & 0x80) != 0;
            long payloadLength = second & 0x7f;
            if (payloadLength == 126) {
                payloadLength = input.readUnsignedShort();
                if (payloadLength < 126) {
                    throw new IOException("non-canonical WebSocket frame length");
                }
            } else if (payloadLength == 127) {
                payloadLength = 0;
                int index;
                for (index = 0; index < 8; index++) {
                    int next = input.readUnsignedByte();
                    if (index == 0 && (next & 0x80) != 0) {
                        throw new IOException("invalid WebSocket frame length");
                    }
                    payloadLength = (payloadLength << 8) | next;
                }
                if (payloadLength <= 65535) {
                    throw new IOException("non-canonical WebSocket frame length");
                }
            }
            boolean controlFrame = (opcode & 0x08) != 0;
            if (payloadLength > MAX_MESSAGE_SIZE
                    || (controlFrame && (!fin || payloadLength > 125))) {
                throw new IOException("WebSocket frame exceeds client limits");
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                input.readFully(mask);
            }
            byte[] payload = new byte[(int) payloadLength];
            input.readFully(payload);
            if (masked) {
                int index;
                for (index = 0; index < payload.length; index++) {
                    payload[index] ^= mask[index & 3];
                }
            }

            if (opcode == 0x08) {
                try {
                    writeFrame(0x08, payload);
                } catch (IOException ignored) {
                }
                throw new EOFException("Eaglercraft WebSocket was closed");
            } else if (opcode == 0x09) {
                writeFrame(0x0a, payload);
                continue;
            } else if (opcode == 0x0a) {
                continue;
            } else if (opcode == 0x02 || opcode == 0x01) {
                if (fragmented != null) {
                    throw new IOException("nested WebSocket data message");
                }
                if (fin) {
                    return requireBinaryMessage(opcode, payload);
                }
                fragmentedOpcode = opcode;
                fragmented = new ByteArrayOutputStream(payload.length);
                fragmented.write(payload);
            } else if (opcode == 0x00) {
                if (fragmented == null) {
                    throw new IOException("unexpected WebSocket continuation frame");
                }
                appendFragment(fragmented, payload);
                if (fin) {
                    return requireBinaryMessage(fragmentedOpcode,
                            fragmented.toByteArray());
                }
            } else {
                throw new IOException("unsupported WebSocket opcode: " + opcode);
            }
        }
    }

    private byte[] requireBinaryMessage(int opcode, byte[] payload)
            throws IOException {
        if (opcode != 0x02) {
            String reason = new String(payload, "UTF-8");
            throw new IOException(reason.length() == 0
                    ? "Eaglercraft server sent a text WebSocket message"
                    : "Eaglercraft server sent: " + reason);
        }
        return payload;
    }

    private void appendFragment(ByteArrayOutputStream message, byte[] payload)
            throws IOException {
        if (message.size() > MAX_MESSAGE_SIZE - payload.length) {
            throw new IOException("WebSocket message exceeds client limit");
        }
        message.write(payload);
    }

    private void sendBinaryMessage(byte[] payload) throws IOException {
        writeFrame(0x02, payload);
    }

    private synchronized void writeFrame(int opcode, byte[] payload)
            throws IOException {
        if (closed || socket.isClosed()) {
            throw new IOException("Eaglercraft WebSocket is closed");
        }
        if (payload.length > MAX_MESSAGE_SIZE) {
            throw new IOException("WebSocket message exceeds client limit");
        }
        output.write(0x80 | opcode);
        if (payload.length < 126) {
            output.write(0x80 | payload.length);
        } else if (payload.length <= 65535) {
            output.write(0x80 | 126);
            output.write((payload.length >>> 8) & 0xff);
            output.write(payload.length & 0xff);
        } else {
            output.write(0x80 | 127);
            long length = payload.length;
            int shift;
            for (shift = 56; shift >= 0; shift -= 8) {
                output.write((int) (length >>> shift) & 0xff);
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        output.write(mask);
        int index;
        for (index = 0; index < payload.length; index++) {
            output.write(payload[index] ^ mask[index & 3]);
        }
        output.flush();
    }

    private byte[] createLoginRequest(String username) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream packet = new DataOutputStream(bytes);
        packet.writeByte(0x01);
        packet.writeByte(0x02);
        packet.writeShort(2);
        packet.writeShort(EAGLER_PROTOCOL_VERSION);
        packet.writeShort(EAGLER_PROTOCOL_VERSION - 1);
        packet.writeShort(1);
        packet.writeShort(MINECRAFT_PROTOCOL_VERSION);
        writeAsciiByteString(packet, "GingerbreadJavaMultiplayer");
        writeAsciiByteString(packet, "1.8.8");
        packet.writeByte(0);
        writeAsciiByteString(packet, username);
        return bytes.toByteArray();
    }

    private byte[] createSkinRequest() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream packet = new DataOutputStream(bytes);
        packet.writeByte(0x07);
        writeVarIntString(packet, "skin_v1");
        packet.write(new byte[] { 0x00, 0x05, 0x01, 0x00, 0x00, 0x00 });
        writeVarInt(packet, 0);
        return bytes.toByteArray();
    }

    private void validateServerIdentification(byte[] message)
            throws IOException {
        DataInputStream packet = packetBody(message, 0x02, "server identification");
        int protocol = packet.readUnsignedShort();
        int minecraftProtocol = packet.readUnsignedShort();
        readAsciiByteString(packet);
        readAsciiByteString(packet);
        int authenticationMethod = packet.readUnsignedByte();
        int authenticationDataLength = packet.readUnsignedShort();
        if (authenticationDataLength > packet.available()) {
            throw new IOException("truncated Eaglercraft authentication response");
        }
        skipFully(packet, authenticationDataLength);
        requireEnd(packet, "server identification");
        if (authenticationMethod != 0) {
            throw new IOException("Eaglercraft server requires authentication");
        }
        if (protocol != EAGLER_PROTOCOL_VERSION
                && protocol != EAGLER_PROTOCOL_VERSION - 1) {
            throw new IOException("server selected unsupported Eaglercraft protocol "
                    + protocol);
        }
        if (minecraftProtocol != MINECRAFT_PROTOCOL_VERSION) {
            throw new IOException("Eaglercraft server selected Minecraft protocol "
                    + minecraftProtocol + "; expected 47");
        }
    }

    private void validateUuidResponse(byte[] message) throws IOException {
        DataInputStream packet = packetBody(message, 0x05, "UUID response");
        readVarIntString(packet);
        if (packet.available() != 16) {
            throw new IOException("invalid Eaglercraft UUID response");
        }
        skipFully(packet, 16);
        requireEnd(packet, "UUID response");
    }

    private void validateReadyResponse(byte[] message) throws IOException {
        DataInputStream packet = packetBody(message, 0x09, "ready response");
        requireEnd(packet, "ready response");
    }

    private DataInputStream packetBody(byte[] message, int expectedId,
            String packetName) throws IOException {
        if (message.length == 0) {
            throw new IOException("empty Eaglercraft " + packetName);
        }
        int packetId = message[0] & 0xff;
        if (packetId == 0xff) {
            throw decodeHandshakeDisconnect(message);
        }
        if (packetId != expectedId) {
            throw new IOException("unexpected Eaglercraft " + packetName
                    + " packet 0x" + Integer.toHexString(packetId));
        }
        return new DataInputStream(new ByteArrayInputStream(message, 1,
                message.length - 1));
    }

    private IOException decodeHandshakeDisconnect(byte[] message) {
        try {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(
                    message, 1, message.length - 1));
            int reasonCode = readVarInt(input);
            String reason = readVarIntString(input);
            requireEnd(input, "disconnect packet");
            return new IOException("Eaglercraft server rejected the connection"
                    + (reason.length() == 0 ? "" : ": " + reason));
        } catch (IOException exception) {
            return new IOException("Eaglercraft server rejected the connection");
        }
    }

    private static Endpoint parseEndpoint(String address) throws IOException {
        if (address == null || address.length() == 0
                || address.indexOf('\r') >= 0 || address.indexOf('\n') >= 0) {
            throw new IOException("invalid WebSocket URL");
        }
        final URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException exception) {
            throw new IOException("invalid WebSocket URL: "
                    + exception.getMessage());
        }
        String scheme = uri.getScheme();
        boolean secure;
        if ("ws".equalsIgnoreCase(scheme)) {
            secure = false;
        } else if ("wss".equalsIgnoreCase(scheme)) {
            secure = true;
        } else {
            throw new IOException("WebSocket URL must start with ws:// or wss://");
        }
        String host = uri.getHost();
        if (host == null || host.length() == 0 || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null) {
            throw new IOException("invalid WebSocket URL authority");
        }
        if (host.charAt(0) == '[' && host.charAt(host.length() - 1) == ']') {
            host = host.substring(1, host.length() - 1);
        }
        int port = uri.getPort();
        if (port == -1) {
            port = secure ? 443 : 80;
        }
        if (port < 1 || port > 65535) {
            throw new IOException("WebSocket URL port is out of range");
        }
        String path = uri.getRawPath();
        return new Endpoint(host, port, secure,
                path == null || path.length() == 0 ? "/" : path,
                uri.getRawQuery());
    }

    private static Socket wrapWithTls(Socket rawSocket, String host, int port)
            throws IOException {
        try {
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init((java.security.KeyStore) null);
            SSLContext context = tlsContext(trustManagers);
            SSLSocket tlsSocket = (SSLSocket) context.getSocketFactory()
                    .createSocket(rawSocket, host, port, true);
            tlsSocket.setEnabledProtocols(new String[] { "TLSv1.2" });
            tlsSocket.setSoTimeout(20000);
            tlsSocket.startHandshake();
            HostnameVerifier verifier =
                    HttpsURLConnection.getDefaultHostnameVerifier();
            if (!verifier.verify(host, tlsSocket.getSession())) {
                closeQuietly(tlsSocket);
                throw new IOException("TLS certificate does not match " + host);
            }
            return tlsSocket;
        } catch (IOException exception) {
            throw exception;
        } catch (GeneralSecurityException exception) {
            throw new IOException("Unable to initialize verified TLS 1.2: "
                    + messageOf(exception), exception);
        } catch (RuntimeException exception) {
            throw new IOException("TLS handshake failed: "
                    + messageOf(exception), exception);
        }
    }

    private static synchronized SSLContext tlsContext(
            TrustManagerFactory trustManagers)
            throws GeneralSecurityException {
        Provider jsse = Security.getProvider("BCJSSE");
        if (jsse == null) {
            Provider crypto = new BouncyCastleProvider();
            jsse = new BouncyCastleJsseProvider(false, crypto);
            Security.addProvider(jsse);
        }
        SSLContext context = SSLContext.getInstance("TLS", jsse);
        context.init(null, trustManagers.getTrustManagers(), new SecureRandom());
        return context;
    }

    private static boolean containsToken(String value, String expected) {
        if (value == null) {
            return false;
        }
        String[] tokens = value.split(",");
        int index;
        for (index = 0; index < tokens.length; index++) {
            if (expected.equalsIgnoreCase(tokens[index].trim())) {
                return true;
            }
        }
        return false;
    }

    private static String websocketAccept(String key) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(
                    (key + WEBSOCKET_GUID).getBytes("US-ASCII"));
            return base64(digest);
        } catch (GeneralSecurityException exception) {
            throw new IOException("SHA-1 is unavailable for WebSocket handshake",
                    exception);
        }
    }

    private static String base64(byte[] input) {
        StringBuffer result = new StringBuffer((input.length + 2) / 3 * 4);
        int index;
        for (index = 0; index < input.length; index += 3) {
            int remaining = input.length - index;
            int value = (input[index] & 0xff) << 16;
            if (remaining > 1) {
                value |= (input[index + 1] & 0xff) << 8;
            }
            if (remaining > 2) {
                value |= input[index + 2] & 0xff;
            }
            result.append(BASE64[(value >>> 18) & 0x3f]);
            result.append(BASE64[(value >>> 12) & 0x3f]);
            result.append(remaining > 1 ? BASE64[(value >>> 6) & 0x3f] : '=');
            result.append(remaining > 2 ? BASE64[value & 0x3f] : '=');
        }
        return result.toString();
    }

    private static void validateUsername(String username) throws IOException {
        if (username == null || username.length() < 1 || username.length() > 16) {
            throw new IOException("Eaglercraft username must contain 1 to 16 characters");
        }
        int index;
        for (index = 0; index < username.length(); index++) {
            char value = username.charAt(index);
            if (!((value >= 'a' && value <= 'z')
                    || (value >= 'A' && value <= 'Z')
                    || (value >= '0' && value <= '9') || value == '_')) {
                throw new IOException("Eaglercraft usernames may use only letters, "
                        + "digits, and underscores");
            }
        }
    }

    private static void writeAsciiByteString(DataOutputStream output,
            String value) throws IOException {
        byte[] bytes = value.getBytes("US-ASCII");
        if (bytes.length > 255) {
            throw new IOException("Eaglercraft handshake string exceeds limit");
        }
        output.writeByte(bytes.length);
        output.write(bytes);
    }

    private static String readAsciiByteString(DataInputStream input)
            throws IOException {
        int length = input.readUnsignedByte();
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "US-ASCII");
    }

    private static void writeVarIntString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        writeVarInt(output, bytes.length);
        output.write(bytes);
    }

    private static String readVarIntString(DataInputStream input)
            throws IOException {
        int length = readVarInt(input);
        if (length < 0 || length > MAX_MESSAGE_SIZE
                || length > input.available()) {
            throw new IOException("invalid Eaglercraft string length");
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, "UTF-8");
    }

    private static void writeVarInt(DataOutputStream output, int value)
            throws IOException {
        while ((value & 0xffffff80) != 0) {
            output.writeByte((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        output.writeByte(value);
    }

    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        int position = 0;
        while (position < 35) {
            int current = input.readUnsignedByte();
            value |= (current & 0x7f) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
            position += 7;
        }
        throw new IOException("Eaglercraft VarInt exceeds 5 bytes");
    }

    private static void skipFully(DataInputStream input, int length)
            throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int skipped = input.skipBytes(remaining);
            if (skipped <= 0) {
                throw new EOFException("truncated Eaglercraft packet");
            }
            remaining -= skipped;
        }
    }

    private static void requireEnd(DataInputStream input, String packetName)
            throws IOException {
        if (input.available() != 0) {
            throw new IOException("Eaglercraft " + packetName
                    + " contains trailing bytes");
        }
    }

    private static String messageOf(Throwable exception) {
        String message = exception.getMessage();
        return message == null || message.length() == 0
                ? exception.getClass().getName() : message;
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class Endpoint {
        final String host;
        final int port;
        final boolean secure;
        final String path;
        final String query;

        Endpoint(String serverHost, int serverPort, boolean useTls,
                String requestPath, String requestQuery) {
            host = serverHost;
            port = serverPort;
            secure = useTls;
            path = requestPath;
            query = requestQuery;
        }

        String hostHeader() {
            String formattedHost = host.indexOf(':') >= 0
                    ? "[" + host + "]" : host;
            int defaultPort = secure ? 443 : 80;
            return port == defaultPort ? formattedHost
                    : formattedHost + ":" + port;
        }
    }

    static final class MinecraftPacket {
        final int id;
        final byte[] payload;

        MinecraftPacket(int packetId, byte[] packetPayload) {
            id = packetId;
            payload = packetPayload;
        }
    }
}
