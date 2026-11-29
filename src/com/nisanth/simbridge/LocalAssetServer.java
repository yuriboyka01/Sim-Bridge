package com.nisanth.simbridge;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Minimal local HTTP server that serves assets from AssetManager on loopback.
 *
 * This allows the WebView to load via http://127.0.0.1:<port>/<token>/index.html
 * instead of file:// — which unlocks getUserMedia (camera) support.
 */
public class LocalAssetServer {
    private final AssetManager assets;
    private final String       token;
    private ServerSocket serverSocket;
    private volatile boolean   running = false;
    private int                port    = 0;

    public LocalAssetServer(Context ctx) {
        this.assets = ctx.getAssets();
        this.token  = UUID.randomUUID().toString().replace("-", "");
    }

    /** Start server on a random loopback port. Returns base URL. */
    public String start() throws IOException {
        serverSocket = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        serverSocket.setReuseAddress(true);
        port    = serverSocket.getLocalPort();
        running = true;
        new Thread(this::acceptLoop, "local-asset-srv").start();
        return "http://127.0.0.1:" + port + "/" + token + "/";
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                new Thread(() -> serveRequest(sock)).start();
            } catch (Exception e) {
                if (running) BridgeStore.addLog("LocalAssetServer error: " + e.getMessage());
            }
        }
    }

    private void serveRequest(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(3000);
            byte[] requestBuf = new byte[4096];
            int read = s.getInputStream().read(requestBuf);
            if (read <= 0) return;

            String request = new String(requestBuf, 0, read, StandardCharsets.UTF_8);
            String firstLine = request.split("\r?\n")[0];
            String[] requestParts = firstLine.split(" ");
            if (requestParts.length < 2) return;

            String urlPath = requestParts[1];
            // Strip query string
            int q = urlPath.indexOf('?');
            if (q != -1) urlPath = urlPath.substring(0, q);

            // Strip the token prefix
            String prefix = "/" + token + "/";
            String assetPath;
            if (urlPath.startsWith(prefix)) {
                assetPath = urlPath.substring(prefix.length());
                if (assetPath.isEmpty()) assetPath = "index.html";
            } else {
                sendStatus(s, 404, "Not Found");
                return;
            }

            // Serve from AssetManager
            byte[] body;
            try (InputStream is = assets.open(assetPath)) {
                body = readAll(is);
            } catch (IOException e) {
                sendStatus(s, 404, "Asset not found: " + assetPath);
                return;
            }

            String mime = mimeFor(assetPath);
            String header = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: " + mime + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: close\r\n\r\n";
            s.getOutputStream().write(header.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().write(body);
            s.getOutputStream().flush();
        } catch (Exception ignored) {}
    }

    private static void sendStatus(Socket s, int code, String msg) throws IOException {
        byte[] body   = msg.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " Error\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        s.getOutputStream().write(header.getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().write(body);
        s.getOutputStream().flush();
    }

    private static byte[] readAll(InputStream is) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = is.read(tmp)) != -1) buf.write(tmp, 0, n);
        return buf.toByteArray();
    }

    private static String mimeFor(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js"))   return "application/javascript; charset=utf-8";
        if (path.endsWith(".css"))  return "text/css; charset=utf-8";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".png"))  return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".svg"))  return "image/svg+xml";
        if (path.endsWith(".ico"))  return "image/x-icon";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (path.endsWith(".woff"))  return "font/woff";
        return "application/octet-stream";
    }
}
