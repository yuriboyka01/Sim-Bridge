package com.nisanth.simbridge.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Versioned RFCOMM handshake and authenticated, direction-bound frames. */
public final class BluetoothSession {
    private static final int HEX_BYTES = 64;
    private static final int MAX_PAYLOAD = 2 * 1024 * 1024;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final String sessionKey;
    private final String outbound, inbound;
    private long sent, received;

    private BluetoothSession(DataInputStream input, DataOutputStream output, String key, boolean client) {
        this.input = input;
        this.output = output;
        this.sessionKey = key;
        this.outbound = client ? "/rfcomm/v2/to-gateway" : "/rfcomm/v2/to-client";
        this.inbound = client ? "/rfcomm/v2/to-client" : "/rfcomm/v2/to-gateway";
    }

    public static BluetoothSession connect(DataInputStream in, DataOutputStream out, String secret) throws IOException {
        String clientNonce = HmacAuth.generateSecretHex();
        writeHex(out, clientNonce);
        out.flush();
        String serverNonce = readHex(in);
        String proof = readHex(in);
        if (!matches(handshake(secret, "/rfcomm/v2/gateway-proof", clientNonce, serverNonce), proof)) {
            throw new IOException("Bluetooth gateway identity mismatch");
        }
        writeHex(out, handshake(secret, "/rfcomm/v2/client-proof", clientNonce, serverNonce));
        out.flush();
        return create(in, out, secret, clientNonce, serverNonce, true);
    }

    public static BluetoothSession accept(DataInputStream in, DataOutputStream out, String secret) throws IOException {
        String clientNonce = readHex(in);
        String serverNonce = HmacAuth.generateSecretHex();
        writeHex(out, serverNonce);
        writeHex(out, handshake(secret, "/rfcomm/v2/gateway-proof", clientNonce, serverNonce));
        out.flush();
        if (!matches(handshake(secret, "/rfcomm/v2/client-proof", clientNonce, serverNonce), readHex(in))) {
            throw new IOException("Bluetooth client identity mismatch");
        }
        return create(in, out, secret, clientNonce, serverNonce, false);
    }

    private static BluetoothSession create(DataInputStream in, DataOutputStream out, String secret,
                                            String clientNonce, String serverNonce, boolean client) {
        return new BluetoothSession(in, out, handshake(secret, "/rfcomm/v2/session-key", clientNonce, serverNonce), client);
    }

    private static String handshake(String secret, String operation, String clientNonce, String serverNonce) {
        return HmacAuth.sign(secret, "HANDSHAKE", operation, 0, clientNonce, serverNonce.getBytes(StandardCharsets.US_ASCII));
    }

    public synchronized void write(String json) throws IOException {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        if (payload.length < 1 || payload.length > MAX_PAYLOAD) throw new IOException("Invalid Bluetooth frame length");
        long sequence = ++sent;
        output.writeInt(payload.length);
        output.writeLong(sequence);
        output.write(payload);
        writeHex(output, HmacAuth.sign(sessionKey, "FRAME", outbound, sequence, "", payload));
        output.flush();
    }

    public String read() throws IOException {
        int length = input.readInt();
        long sequence = input.readLong();
        if (length < 1 || length > MAX_PAYLOAD || sequence != received + 1) throw new IOException("Invalid Bluetooth frame");
        byte[] payload = new byte[length];
        input.readFully(payload);
        if (!matches(HmacAuth.sign(sessionKey, "FRAME", inbound, sequence, "", payload), readHex(input))) {
            throw new IOException("Bluetooth frame authentication failed");
        }
        received = sequence;
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static String readHex(DataInputStream in) throws IOException {
        byte[] bytes = new byte[HEX_BYTES];
        in.readFully(bytes);
        String value = new String(bytes, StandardCharsets.US_ASCII);
        if (!value.matches("[0-9a-f]{64}")) throw new IOException("Invalid Bluetooth handshake or frame authenticator");
        return value;
    }

    private static void writeHex(DataOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean matches(String expected, String provided) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), provided.getBytes(StandardCharsets.US_ASCII));
    }
}
