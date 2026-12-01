package com.nisanth.simbridge.core;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** The gateway accepts a single fixed-length HTTP request per connection. */
public final class HttpFraming {
    public final String method, path;
    public String timestamp = "", nonce = "", signature = "";
    public byte[] body;

    private HttpFraming(String method, String path) {
        this.method = method;
        this.path = path;
    }

    public static HttpFraming read(DataInputStream in) throws IOException {
        String[] start = line(in).split(" ", -1);
        if (start.length != 3 || start[1].isEmpty() || !start[2].startsWith("HTTP/1."))
            throw new IOException("Invalid request line");
        HttpFraming req = new HttpFraming(start[0], start[1]);
        int length = 0;
        int total = 0;
        Set<String> names = new HashSet<>();
        for (;;) {
            String header = line(in);
            if (header.isEmpty()) break;
            total += header.length() + 2;
            int split = header.indexOf(':');
            if (total > 16384 || split <= 0) throw new IOException("Invalid headers");
            String name = header.substring(0, split).toLowerCase(Locale.ROOT);
            String value = header.substring(split + 1).trim();
            if (!names.add(name)) throw new IOException("Duplicate header");
            switch (name) {
                case "transfer-encoding": throw new IOException("Unsupported framing");
                case "content-length":
                    try { length = Integer.parseInt(value); }
                    catch (NumberFormatException invalid) { throw new IOException(invalid); }
                    if (length < 0 || length > 65536) throw new IOException("Invalid body length");
                    break;
                case "x-bridge-ts": req.timestamp = value; break;
                case "x-bridge-nonce": req.nonce = value; break;
                case "x-bridge-sig": req.signature = value; break;
            }
        }
        req.body = new byte[length];
        in.readFully(req.body);
        return req;
    }

    private static String line(DataInputStream in) throws IOException {
        StringBuilder result = new StringBuilder();
        while (result.length() <= 4096) {
            int c = in.readUnsignedByte();
            if (c == 13 && in.readUnsignedByte() == 10) return result.toString();
            if (c < 32 && c != 9 || c == 127) throw new IOException("Invalid header character");
            result.append((char)c);
        }
        throw new IOException("Line too long");
    }
}
