package com.nisanth.simbridge;

import android.content.res.AssetManager;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;

/** Resolves the WebView's HTTPS origin directly from the APK. */
final class PackagedAssets {
    static final String ORIGIN = "https://appassets.androidplatform.net";
    static final String ENTRY = ORIGIN + "/assets/index.html";
    private static final String ROOT = "/assets/";
    private final AssetManager assets;

    PackagedAssets(AssetManager assets) { this.assets = assets; }

    WebResourceResponse load(WebResourceRequest request) {
        Uri url = request.getUrl();
        String path = url.getPath();
        if (!"GET".equals(request.getMethod())
                || !"https".equals(url.getScheme())
                || !"appassets.androidplatform.net".equals(url.getEncodedAuthority())
                || path == null || !path.startsWith(ROOT)) {
            return missing();
        }
        String asset = path.substring(ROOT.length());
        String mime;
        if ("index.html".equals(asset)) mime = "text/html";
        else if ("app.js".equals(asset) || "jsQR.js".equals(asset)) mime = "application/javascript";
        else if ("fonts.css".equals(asset) || "styles.css".equals(asset)) mime = "text/css";
        else if (asset.matches("fonts/f[0-9]\\.woff2")) mime = "font/woff2";
        else return missing();

        try {
            return new WebResourceResponse(mime, "font/woff2".equals(mime) ? null : "UTF-8",
                    200, "OK", Collections.singletonMap("X-Content-Type-Options", "nosniff"),
                    assets.open(asset));
        } catch (IOException missing) {
            return missing();
        }
    }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", Collections.emptyMap(),
                new ByteArrayInputStream(new byte[0]));
    }
}
