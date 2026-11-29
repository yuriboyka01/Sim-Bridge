package com.nisanth.simbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import com.nisanth.simbridge.core.HmacAuth;

public class MainActivity extends Activity {
    private static final int REQ_CONTACT = 1001;
    private static final int REQ_PERMS   = 1002;

    private WebView        webView;
    private LocalAssetServer assetServer;
    private String         assetBaseUrl = "";
    private String         pendingUpiUri = "";

    // Async bridge
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, Future<?>> pendingReqs = new ConcurrentHashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // Event listener for pushing events to WebView
    private BridgeStore.EventListener eventListener;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF07090F);
        getWindow().setNavigationBarColor(0xFF07090F);

        // Start local asset server for getUserMedia support
        assetServer = new LocalAssetServer(this);
        try {
            assetBaseUrl = assetServer.start();
        } catch (Exception e) {
            assetBaseUrl = ""; // fallback to file://
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF07090F);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (!assetBaseUrl.isEmpty()) {
            ws.setAllowFileAccess(false);            // not needed when using local server
            ws.setAllowContentAccess(true);
        } else {
            ws.setAllowFileAccess(true);
        }
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Grant RESOURCE_VIDEO_CAPTURE when CAMERA permission is granted
                if (checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
                    request.grant(request.getResources());
                } else {
                    request.deny();
                }
            }
        });
        webView.addJavascriptInterface(new NativeBridge(), "Native");
        setContentView(webView);

        handleIncomingIntent(getIntent());

        String url = assetBaseUrl.isEmpty()
                ? "file:///android_asset/index.html"
                : assetBaseUrl + "index.html";
        webView.loadUrl(url);
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeStore.mainActivityForeground = true;
        // Register event listener to push events to WebView
        eventListener = (eventType, payloadJson) -> {
            String escaped = payloadJson.replace("\\", "\\\\").replace("'", "\\'");
            String js = "window.onBridgeEvent && window.onBridgeEvent('"
                    + eventType + "', '" + escaped + "')";
            mainHandler.post(() -> webView.evaluateJavascript(js, null));
        };
        BridgeStore.addListener(eventListener);
    }

    @Override
    protected void onPause() {
        super.onPause();
        BridgeStore.mainActivityForeground = false;
        if (eventListener != null) {
            BridgeStore.removeListener(eventListener);
            eventListener = null;
        }
    }

    @Override
    protected void onDestroy() {
        if (assetServer != null) assetServer.stop();
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        // UPI deep-link
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            String uri = intent.getData().toString();
            if (uri.startsWith("upi://")) {
                pendingUpiUri = uri;
                if (webView != null) {
                    String safe = JSONObject.quote(uri);
                    webView.post(() -> webView.evaluateJavascript(
                            "window.onIncomingUpi && window.onIncomingUpi(" + safe + ")", null));
                }
            }
        }
        // Share image intent
        if (Intent.ACTION_SEND.equals(action)) {
            Uri imageUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (imageUri != null) {
                executor.submit(() -> {
                    try {
                        InputStream is = getContentResolver().openInputStream(imageUri);
                        if (is == null) return;
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
                        is.close();
                        byte[] raw = baos.toByteArray();
                        String mime = getContentResolver().getType(imageUri);
                        if (mime == null) mime = "image/jpeg";
                        String b64  = Base64.getEncoder().encodeToString(raw);
                        String dataUrl = "data:" + mime + ";base64," + b64;
                        String safe    = JSONObject.quote(dataUrl);
                        mainHandler.post(() -> webView.evaluateJavascript(
                                "window.onIncomingQrImage && window.onIncomingQrImage(" + safe + ")", null));
                    } catch (Exception e) {
                        BridgeStore.addLog("Image share error: " + e.getMessage());
                    }
                });
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CONTACT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            try (Cursor c = getContentResolver().query(data.getData(),
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                                 ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    String num  = c.getString(1);
                    String js   = "window.onContactPicked && window.onContactPicked("
                            + JSONObject.quote(name == null ? "" : name) + ","
                            + JSONObject.quote(num  == null ? "" : num)  + ")";
                    webView.post(() -> webView.evaluateJavascript(js, null));
                }
            } catch (Exception ignored) {}
        }
    }

    // ── NativeBridge ──────────────────────────────────────────────────────────

    public class NativeBridge {

        // ── Config ────────────────────────────────────────────────────────────

        @JavascriptInterface
        public String getConfig() {
            JSONObject o = new JSONObject();
            try {
                o.put("mode",           BridgeStore.getMode(MainActivity.this));
                o.put("pin",            BridgeStore.getPin(MainActivity.this));
                o.put("gatewayIp",      BridgeStore.getGatewayIp(MainActivity.this));
                o.put("upiApp",         BridgeStore.getPreferredUpiApp(MainActivity.this));
                o.put("autoPushUpi",    BridgeStore.getAutoPushUpi(MainActivity.this));
                o.put("autoCopyOtp",    BridgeStore.getAutoCopyOtp(MainActivity.this));
                o.put("autoBootGateway", BridgeStore.getAutoBootGateway(MainActivity.this));
                o.put("autoBootClient", BridgeStore.getAutoBootClient(MainActivity.this));
                o.put("localIp",        GatewayService.getLocalIpAddress());
                o.put("gatewayRunning", BridgeStore.gatewayRunning);
                o.put("clientRunning",  BridgeStore.clientRunning);
                o.put("sseConnected",   BridgeStore.sseConnected);
                o.put("deviceName",     android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
                o.put("pendingUpiUri",  pendingUpiUri);
                o.put("overlayGranted", Settings.canDrawOverlays(MainActivity.this));
                o.put("gatewayAlias",   BridgeStore.getGatewayAlias(MainActivity.this));
                o.put("clientAlias",    BridgeStore.getClientAlias(MainActivity.this));
                o.put("transportPref",  BridgeStore.getTransportPref(MainActivity.this));
                o.put("bluetoothMac",   BridgeStore.getBluetoothMac(MainActivity.this));
                o.put("defaultSimSlot", BridgeStore.getDefaultSimSlot(MainActivity.this));
                o.put("confirmBeforeCall", BridgeStore.getConfirmBeforeCall(MainActivity.this));
                o.put("hasPairingSecret", !BridgeStore.getPairingSecret(MainActivity.this).isEmpty());
                o.put("sessionEpoch",   BridgeStore.getSessionEpoch());
                o.put("smsGranted",     checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
                                     && checkSelfPermission(Manifest.permission.SEND_SMS)    == PackageManager.PERMISSION_GRANTED);
                o.put("phoneGranted",   checkSelfPermission(Manifest.permission.CALL_PHONE)         == PackageManager.PERMISSION_GRANTED
                                     && checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED);
                o.put("cameraGranted",  checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED);
                o.put("btGranted",      Build.VERSION.SDK_INT < 31
                                     || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED);
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public void saveConfig(String mode, String ip, String pin, String upiApp,
                               boolean autoPushUpi, boolean autoCopyOtp, boolean autoBootGateway) {
            if (mode   != null && !mode.isEmpty())   BridgeStore.setMode(MainActivity.this, mode);
            if (ip     != null)                      BridgeStore.setGatewayIp(MainActivity.this, ip);
            if (pin    != null && !pin.isEmpty())    BridgeStore.setPin(MainActivity.this, pin);
            if (upiApp != null && !upiApp.isEmpty()) BridgeStore.setPreferredUpiApp(MainActivity.this, upiApp);
            BridgeStore.setAutoPushUpi(MainActivity.this, autoPushUpi);
            BridgeStore.setAutoCopyOtp(MainActivity.this, autoCopyOtp);
            BridgeStore.setAutoBootGateway(MainActivity.this, autoBootGateway);
        }

        @JavascriptInterface
        public void saveConfigExt(String gatewayAlias, String clientAlias, String transportPref,
                                  String btMac, int simSlot, boolean autoBootClient,
                                  boolean confirmBeforeCall) {
            if (gatewayAlias  != null) BridgeStore.setGatewayAlias(MainActivity.this, gatewayAlias);
            if (clientAlias   != null) BridgeStore.setClientAlias(MainActivity.this, clientAlias);
            if (transportPref != null) BridgeStore.setTransportPref(MainActivity.this, transportPref);
            if (btMac         != null) BridgeStore.setBluetoothMac(MainActivity.this, btMac);
            BridgeStore.setDefaultSimSlot(MainActivity.this, simSlot);
            BridgeStore.setAutoBootClient(MainActivity.this, autoBootClient);
            BridgeStore.setConfirmBeforeCall(MainActivity.this, confirmBeforeCall);
        }

        @JavascriptInterface
        public void setPairingSecret(String hex) {
            BridgeStore.setPairingSecret(MainActivity.this, hex == null ? "" : hex.trim());
        }

        // ── Async API call (non-blocking) ─────────────────────────────────────

        @JavascriptInterface
        public void apiCallAsync(String reqId, String method, String path, String bodyJson) {
            String ip     = BridgeStore.getGatewayIp(MainActivity.this);
            String secret = BridgeStore.getPairingSecret(MainActivity.this);

            Future<?> fut = executor.submit(() -> {
                String result;
                if (ip.isEmpty()) {
                    result = "{\"ok\":false,\"error\":\"Gateway IP not set\"}";
                } else {
                    result = performHttpCall(method, path, bodyJson, ip, secret);
                }
                final String json = result;
                mainHandler.post(() -> webView.evaluateJavascript(
                        "window.__onNativeResult && window.__onNativeResult('"
                                + escapeJs(reqId) + "', " + json + ")", null));
                pendingReqs.remove(reqId);
            });
            pendingReqs.put(reqId, fut);
        }

        /** Cancel an in-flight request (best-effort). */
        @JavascriptInterface
        public void cancelRequest(String reqId) {
            Future<?> fut = pendingReqs.remove(reqId);
            if (fut != null) fut.cancel(true);
        }

        /** Legacy synchronous apiCall — kept for compatibility; avoid in UI thread. */
        @JavascriptInterface
        public String apiCall(String method, String path, String bodyJson) {
            String ip     = BridgeStore.getGatewayIp(MainActivity.this);
            String secret = BridgeStore.getPairingSecret(MainActivity.this);
            if (ip.isEmpty()) return "{\"ok\":false,\"error\":\"Gateway IP not set\"}";
            return performHttpCall(method, path, bodyJson, ip, secret);
        }

        private String performHttpCall(String method, String path, String bodyJson,
                                       String ip, String secret) {
            java.net.HttpURLConnection conn = null;
            try {
                boolean needsAuth = !path.startsWith("/api/ping") && !path.startsWith("/api/pair");
                long   tsMs  = System.currentTimeMillis();
                String nonce = UUID.randomUUID().toString();
                String body  = bodyJson == null ? "{}" : bodyJson;
                String sig   = "";
                if (needsAuth && !secret.isEmpty()) {
                    sig = HmacAuth.sign(secret, method, path, tsMs, nonce,
                            body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                java.net.URL url = new java.net.URL("http://" + ip + ":" + GatewayService.HTTP_PORT + path);
                conn = (java.net.HttpURLConnection) url.openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(4000);
                conn.setRequestProperty("X-Bridge-Ts",    String.valueOf(tsMs));
                conn.setRequestProperty("X-Bridge-Nonce", nonce);
                if (!sig.isEmpty()) conn.setRequestProperty("X-Bridge-Sig", sig);
                if ("POST".equalsIgnoreCase(method)) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] out = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = conn.getOutputStream()) { os.write(out); }
                }
                int code = conn.getResponseCode();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                        code >= 400 && conn.getErrorStream() != null
                                ? conn.getErrorStream() : conn.getInputStream(),
                        java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                return sb.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":"
                        + JSONObject.quote(e.getMessage() == null ? "Connection failed" : e.getMessage()) + "}";
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        // ── Async gateway detect ──────────────────────────────────────────────

        @JavascriptInterface
        public void detectGatewayAsync(String reqId) {
            executor.submit(() -> {
                // 1. UDP beacon
                String ip = DiscoveryHelper.receiveBeacon(GatewayService.UDP_PORT, 1600);
                // 2. ConnectivityManager
                if (ip == null) ip = DiscoveryHelper.getGatewayIpFromNetwork(MainActivity.this);
                // 3. Fallback
                if (ip == null) ip = "192.168.43.1";
                final String found = ip;
                mainHandler.post(() -> webView.evaluateJavascript(
                        "window.__onNativeResult && window.__onNativeResult('"
                                + escapeJs(reqId) + "', {\"ok\":true,\"ip\":"
                                + JSONObject.quote(found) + "})", null));
            });
        }

        /** Legacy synchronous detectGatewayIp. */
        @JavascriptInterface
        public String detectGatewayIp() {
            String ip = DiscoveryHelper.receiveBeacon(GatewayService.UDP_PORT, 1600);
            if (ip == null) ip = DiscoveryHelper.getGatewayIpFromNetwork(MainActivity.this);
            return ip != null ? ip : "192.168.43.1";
        }

        // ── UPI / payees ──────────────────────────────────────────────────────

        @JavascriptInterface
        public String getPinnedPayees() { return BridgeStore.getPinnedPayees(MainActivity.this); }

        @JavascriptInterface
        public void savePinnedPayees(String json) { BridgeStore.setPinnedPayees(MainActivity.this, json); }

        @JavascriptInterface
        public String getUpiHistory() { return BridgeStore.getUpiHistory(MainActivity.this); }

        @JavascriptInterface
        public void saveUpiHistory(String json) { BridgeStore.setUpiHistory(MainActivity.this, json); }

        @JavascriptInterface
        public void clearPendingUpi() { pendingUpiUri = ""; }

        // ── Services ──────────────────────────────────────────────────────────

        @JavascriptInterface
        public void startGateway() {
            startForegroundService(new Intent(MainActivity.this, GatewayService.class));
        }

        @JavascriptInterface
        public void stopGateway() {
            stopService(new Intent(MainActivity.this, GatewayService.class));
        }

        @JavascriptInterface
        public void startClientSync() {
            startForegroundService(new Intent(MainActivity.this, ClientService.class));
        }

        @JavascriptInterface
        public void stopClientSync() {
            stopService(new Intent(MainActivity.this, ClientService.class));
        }

        // ── Logs ──────────────────────────────────────────────────────────────

        @JavascriptInterface
        public String getGatewayLogs() { return BridgeStore.getLogsJson().toString(); }

        // ── Contacts ──────────────────────────────────────────────────────────

        @JavascriptInterface
        public String getContactsJson() {
            JSONArray arr = new JSONArray();
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS)
                    != PackageManager.PERMISSION_GRANTED) return "[]";
            Set<String> seen = new HashSet<>();
            try (Cursor c = getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                                 ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
                if (c != null) {
                    while (c.moveToNext() && arr.length() < 600) {
                        String name   = c.getString(0);
                        String rawNum = c.getString(1);
                        if (name == null || rawNum == null) continue;
                        String num = rawNum.replaceAll("[^0-9+*#]", "");
                        if (num.length() < 3) continue;
                        String key = name.trim() + "|" + num;
                        if (seen.add(key)) {
                            JSONObject o = new JSONObject();
                            o.put("n", name.trim());
                            o.put("p", num);
                            arr.put(o);
                        }
                    }
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }

        @JavascriptInterface
        public void pickContact() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_PICK,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI);
                startActivityForResult(i, REQ_CONTACT);
            });
        }

        // ── Bluetooth devices ─────────────────────────────────────────────────

        @JavascriptInterface
        public String getPairedBluetoothDevices() {
            if (Build.VERSION.SDK_INT >= 31
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) return "[]";
            try {
                android.bluetooth.BluetoothManager bm =
                        (android.bluetooth.BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
                if (bm == null) return "[]";
                List<JSONObject> devs = BluetoothLink.listPairedDevices(bm.getAdapter());
                JSONArray arr = new JSONArray();
                for (JSONObject d : devs) arr.put(d);
                return arr.toString();
            } catch (Exception e) { return "[]"; }
        }

        // ── UI helpers ────────────────────────────────────────────────────────

        @JavascriptInterface
        public void haptic(String level) {
            try {
                Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                long ms = "heavy".equals(level) ? 35 : ("medium".equals(level) ? 18 : 10);
                int amp  = "heavy".equals(level) ? 160 : ("medium".equals(level) ? 95 : 55);
                v.vibrate(VibrationEffect.createOneShot(ms, amp));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("SimBridge", text));
                    Toast.makeText(MainActivity.this, "Copied: " + text, Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        // ── Permissions ───────────────────────────────────────────────────────

        @JavascriptInterface
        public void requestGatewayPermissions() {
            runOnUiThread(() -> {
                List<String> perms = new ArrayList<>();
                perms.add(Manifest.permission.RECEIVE_SMS);
                perms.add(Manifest.permission.READ_SMS);
                perms.add(Manifest.permission.SEND_SMS);
                perms.add(Manifest.permission.READ_PHONE_STATE);
                perms.add(Manifest.permission.READ_CALL_LOG);
                perms.add(Manifest.permission.CALL_PHONE);
                perms.add(Manifest.permission.ANSWER_PHONE_CALLS);
                if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
                if (Build.VERSION.SDK_INT >= 31) {
                    perms.add(Manifest.permission.BLUETOOTH_CONNECT);
                    perms.add(Manifest.permission.BLUETOOTH_SCAN);
                }
                requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
            });
        }

        @JavascriptInterface
        public void requestClientPermissions() {
            runOnUiThread(() -> {
                List<String> perms = new ArrayList<>();
                perms.add(Manifest.permission.READ_CONTACTS);
                perms.add(Manifest.permission.CAMERA);
                if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
                if (Build.VERSION.SDK_INT >= 31) {
                    perms.add(Manifest.permission.BLUETOOTH_CONNECT);
                    perms.add(Manifest.permission.BLUETOOTH_SCAN);
                }
                requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
            });
        }

        @JavascriptInterface
        public void openOverlaySettings() {
            runOnUiThread(() -> {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            });
        }

        @JavascriptInterface
        public void requestBatteryOptimizationExemption() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public boolean isBatteryOptimized() {
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                return pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception e) { return true; }
        }
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private static String escapeJs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }
}
