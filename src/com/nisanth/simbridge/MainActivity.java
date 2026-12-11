package com.nisanth.simbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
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
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Future;
import com.nisanth.simbridge.core.HmacAuth;

public class MainActivity extends Activity {
    private static final int REQ_CONTACT = 1001;
    private static final int REQ_PERMS   = 1002;

    private WebView        webView;
    private boolean pageReady;
    private String pendingImageScript;
    private volatile String pendingUpiUri = "";

    // Async bridge
    private final ExecutorService executor = new ThreadPoolExecutor(4, 4, 0L,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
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

        PackagedAssets assets = new PackagedAssets(getAssets());

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF07090F);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        webView.setWebViewClient(new android.webkit.WebViewClient() {
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, android.webkit.WebResourceRequest request) {
                return assets.load(request);
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (!PackagedAssets.ENTRY.equals(url)) return;
                pageReady = true;
                if (pendingImageScript != null) {
                    view.evaluateJavascript(pendingImageScript, null);
                    pendingImageScript = null;
                }
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Grant RESOURCE_VIDEO_CAPTURE when CAMERA permission is granted.
                // WebView getOrigin() appends a trailing "/", so match scheme + authority.
                Uri origin = request.getOrigin();
                boolean trustedOrigin = origin != null
                        && "https".equals(origin.getScheme())
                        && "appassets.androidplatform.net".equals(origin.getEncodedAuthority());
                if (trustedOrigin
                        && java.util.Arrays.asList(request.getResources()).contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                        && checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    request.deny();
                }
            }
        });
        webView.addJavascriptInterface(new NativeBridge(), "Native");
        setContentView(webView);

        handleIncomingIntent(getIntent());

        webView.loadUrl(PackagedAssets.ENTRY);
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeStore.mainActivityForeground = true;
        // Register event listener to push events to WebView
        eventListener = (eventType, payloadJson) -> {
            String js = "window.onBridgeEvent && window.onBridgeEvent("
                    + JSONObject.quote(eventType) + "," + JSONObject.quote(payloadJson) + ")";
            mainHandler.post(() -> webView.evaluateJavascript(js, null));
        };
        BridgeStore.addListener(eventListener);

        // Auto-start active mode service so user doesn't have to tap Start every time
        String mode = BridgeStore.getMode(this);
        if ("gateway".equals(mode) && !BridgeStore.gatewayRunning) {
            try {
                stopService(new Intent(this, ClientService.class));
                startForegroundService(new Intent(this, GatewayService.class));
            } catch (Exception ignored) {}
        } else if ("client".equals(mode) && !BridgeStore.clientRunning
                && (BridgeStore.getPeer(this).isPaired() || BridgeStore.getPendingPeer(this).isPaired())) {
            try {
                stopService(new Intent(this, GatewayService.class));
                startForegroundService(new Intent(this, ClientService.class));
            } catch (Exception ignored) {}
        }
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
            if ("upi".equalsIgnoreCase(intent.getData().getScheme())) {
                pendingUpiUri = uri;
                if (pageReady) {
                    String safe = JSONObject.quote(uri);
                    webView.post(() -> webView.evaluateJavascript(
                            "window.onIncomingUpi && window.onIncomingUpi(" + safe + ",true)", null));
                }
            }
        }
        // Share image intent
        if (Intent.ACTION_SEND.equals(action)) {
            Uri imageUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (imageUri != null && "content".equals(imageUri.getScheme())) {
                if (!submitBackground(() -> {
                    try (InputStream is = getContentResolver().openInputStream(imageUri)) {
                        if (is == null) return;
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            if (baos.size() + n > 4 * 1024 * 1024) throw new java.io.IOException("Image exceeds 4 MiB");
                            baos.write(buf, 0, n);
                        }
                        byte[] raw = baos.toByteArray();
                        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                                (long)bounds.outWidth * bounds.outHeight > 8000000)
                            throw new java.io.IOException("Unsupported image or exceeds 8 megapixels");
                        String mime = bounds.outMimeType;
                        String b64  = Base64.getEncoder().encodeToString(raw);
                        String dataUrl = "data:" + mime + ";base64," + b64;
                        String safe    = JSONObject.quote(dataUrl);
                        String script = "window.onIncomingQrImage && window.onIncomingQrImage(" + safe + ")";
                        mainHandler.post(() -> {
                            if (isDestroyed()) return;
                            if (pageReady) webView.evaluateJavascript(script, null);
                            else pendingImageScript = script;
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> Toast.makeText(MainActivity.this,
                                "Use a QR image under 4 MiB and 8 megapixels", Toast.LENGTH_LONG).show());
                    }
                })) Toast.makeText(this, "Device busy. Try again.", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS && pageReady && webView != null) {
            mainHandler.post(() -> webView.evaluateJavascript(
                    "window.onPermissionsUpdated && window.onPermissionsUpdated()", null));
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
                o.put("gatewayIp",      BridgeStore.getGatewayIp(MainActivity.this));
                o.put("upiApp",         BridgeStore.getPreferredUpiApp(MainActivity.this));
                o.put("autoPushUpi",    BridgeStore.getAutoPushUpi(MainActivity.this));
                o.put("autoCopyOtp",    BridgeStore.getAutoCopyOtp(MainActivity.this));
                o.put("autoBootGateway", BridgeStore.getAutoBootGateway(MainActivity.this));
                o.put("autoBootClient", BridgeStore.getAutoBootClient(MainActivity.this));
                o.put("localIp",        GatewayService.getLocalIpAddress());
                o.put("gatewayRunning", BridgeStore.gatewayRunning);
                o.put("gatewayReady", BridgeStore.gatewayReady);
                o.put("gatewayError", BridgeStore.gatewayError);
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
                o.put("hasPairingSecret", BridgeStore.getPeer(MainActivity.this).isPaired());
                o.put("pairingPending", BridgeStore.getPendingPeer(MainActivity.this).isPaired());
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
        public void saveConfig(String mode, String ip, String upiApp,
                               boolean autoPushUpi, boolean autoCopyOtp, boolean autoBootGateway) {
            if (mode   != null && !mode.isEmpty())   BridgeStore.setMode(MainActivity.this, mode);
            if (ip     != null && (ip.isEmpty() || DiscoveryHelper.isIpv4(ip))) BridgeStore.setGatewayIp(MainActivity.this, ip);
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
        public String newEnrollment() { return GatewayTls.enrollment(GatewayService.getLocalIpAddress()); }

        @JavascriptInterface
        public void enrollGatewayAsync(String reqId, String ip, String pin, String token) {
            if (!submitBackground(() -> sendNativeResult(reqId, GatewayRpc.enroll(MainActivity.this, ip, pin, token)))) {
                sendBusy(reqId);
            }
        }

        @JavascriptInterface
        public void discardEnrollmentAsync(String reqId) {
            if (!submitBackground(() -> {
                try {
                    GatewayRpc.discardEnrollment(MainActivity.this);
                    sendNativeResult(reqId, "{\"ok\":true}");
                } catch (IllegalStateException failure) {
                    sendNativeResult(reqId, "{\"ok\":false,\"error\":\"Could not remove pending pairing\"}");
                }
            })) sendBusy(reqId);
        }

        // ── Async API call (non-blocking) ─────────────────────────────────────

        @JavascriptInterface
        public void apiCallAsync(String reqId, String method, String path, String bodyJson) {
            BridgeStore.Peer peer = BridgeStore.getPeer(MainActivity.this);
            java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
                sendNativeResult(reqId, GatewayRpc.call(MainActivity.this, peer, method, path, bodyJson));
                return null;
            }) {
                @Override protected void done() { pendingReqs.remove(reqId, this); }
            };
            if (pendingReqs.putIfAbsent(reqId, task) != null) return;
            if (!submitBackground(task)) {
                task.cancel(false);
                sendBusy(reqId);
            }
        }

        /** Cancel an in-flight request (best-effort). */
        @JavascriptInterface
        public void cancelRequest(String reqId) {
            Future<?> fut = pendingReqs.remove(reqId);
            if (fut != null) fut.cancel(true);
        }

        // ── Async gateway detect ──────────────────────────────────────────────

        @JavascriptInterface
        public void detectGatewayAsync(String reqId) {
            if (!submitBackground(() -> {
                BridgeStore.Peer peer = BridgeStore.getPeer(MainActivity.this);
                String ip = DiscoveryHelper.verifiedAddress(MainActivity.this, peer);
                if (ip != null && BridgeStore.updateVerifiedAddress(MainActivity.this, peer, ip)) {
                    sendNativeResult(reqId, "{\"ok\":true,\"ip\":" + JSONObject.quote(ip) + "}");
                } else {
                    String message = peer.isPaired() ? "Paired gateway not found" : "Scan a gateway pairing QR first";
                    sendNativeResult(reqId, "{\"ok\":false,\"error\":" + JSONObject.quote(message) + "}");
                }
            })) sendBusy(reqId);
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
            stopService(new Intent(MainActivity.this, ClientService.class));
            startForegroundService(new Intent(MainActivity.this, GatewayService.class));
        }

        @JavascriptInterface
        public void stopGateway() {
            stopService(new Intent(MainActivity.this, GatewayService.class));
        }

        @JavascriptInterface
        public void startClientSync() {
            stopService(new Intent(MainActivity.this, GatewayService.class));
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
                try {
                    Intent i = new Intent(Intent.ACTION_PICK,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI);
                    startActivityForResult(i, REQ_CONTACT);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Contacts app unavailable", Toast.LENGTH_SHORT).show();
                }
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
                if (SensitiveClipboard.copy(MainActivity.this, text)) {
                    Toast.makeText(MainActivity.this, "Copied", Toast.LENGTH_SHORT).show();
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
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Overlay settings not supported on this device", Toast.LENGTH_SHORT).show();
                }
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

    private boolean submitBackground(Runnable work) {
        try { executor.execute(work); return true; }
        catch (RejectedExecutionException full) { return false; }
    }

    private void sendBusy(String reqId) {
        sendNativeResult(reqId, "{\"ok\":false,\"error\":\"Device busy. Try again.\"}");
    }

    private void sendNativeResult(String reqId, String result) {
        String js = "window.__onNativeResult && window.__onNativeResult(" + JSONObject.quote(reqId)
                + "," + JSONObject.quote(result) + ")";
        mainHandler.post(() -> { if (!isDestroyed()) webView.evaluateJavascript(js, null); });
    }
}
