package com.nisanth.simbridge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;
import org.json.JSONObject;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/**
 * Unified UDP beacon helper.
 * - Gateway: sends periodic UDP broadcast beacons.
 * - Client: listens for gateway beacon with reuseAddress to avoid BindException.
 * - Both: wraps ConnectivityManager API for gateway-IP discovery (replaces deprecated getDhcpInfo).
 */
public class DiscoveryHelper {

    private static final String PREFIX = "SIMBRIDGE|";

    // ── Gateway beacon sender ────────────────────────────────────────────────

    /**
     * Runs in a loop on the caller's thread until interrupted.
     * @param ipSupplier callable that returns current local IP
     */
    public static void runBeaconSender(int udpPort, int httpPort, String model,
                                       IpSupplier ipSupplier) {
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    String ip = ipSupplier.get();
                    if (!ip.isEmpty()) {
                        String msg = PREFIX + ip + "|" + httpPort + "|" + model;
                        byte[] data = msg.getBytes(StandardCharsets.UTF_8);
                        DatagramPacket pkt = new DatagramPacket(data, data.length,
                                InetAddress.getByName("255.255.255.255"), udpPort);
                        ds.send(pkt);
                    }
                } catch (Exception ignored) {}
                try { Thread.sleep(2000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); break;
                }
            }
        } catch (Exception ignored) {}
    }

    // ── Client beacon receiver ───────────────────────────────────────────────

    /**
     * Binds with SO_REUSEADDR to avoid BindException when MainActivity also listens.
     * @param timeoutMs socket read timeout; pass 0 for no timeout
     * @return discovered IP, or null if nothing heard within timeout
     */
    public static String receiveBeacon(int udpPort, int timeoutMs) {
        try (DatagramSocket ds = new DatagramSocket(null)) {
            ds.setReuseAddress(true);
            ds.bind(new java.net.InetSocketAddress(udpPort));
            if (timeoutMs > 0) ds.setSoTimeout(timeoutMs);
            byte[] buf = new byte[256];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            ds.receive(pkt);
            String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
            if (msg.startsWith(PREFIX)) {
                String[] parts = msg.split("\\|");
                if (parts.length >= 2 && !parts[1].isEmpty()) return parts[1];
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ── Gateway IP from DHCP / ConnectivityManager ───────────────────────────

    /**
     * Returns the best-guess gateway IP using ConnectivityManager on API 26+.
     * Falls back to null if unavailable.
     */
    public static String getGatewayIpFromNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;

            // API 23+: use active network link properties
            Network active = cm.getActiveNetwork();
            if (active == null) return null;
            LinkProperties lp = cm.getLinkProperties(active);
            if (lp == null) return null;

            for (RouteInfo route : lp.getRoutes()) {
                InetAddress gw = route.getGateway();
                if (gw instanceof Inet4Address && !gw.isAnyLocalAddress()
                        && !gw.isLoopbackAddress()) {
                    return gw.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Parse a SIMBRIDGE beacon message; returns JSON {ip, port, model} or null. */
    public static JSONObject parseBeacon(String msg) {
        if (msg == null || !msg.startsWith(PREFIX)) return null;
        try {
            String[] parts = msg.split("\\|");
            if (parts.length < 3) return null;
            JSONObject o = new JSONObject();
            o.put("ip",    parts[1]);
            o.put("port",  Integer.parseInt(parts[2]));
            o.put("model", parts.length >= 4 ? parts[3] : "");
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    public interface IpSupplier {
        String get();
    }
}
