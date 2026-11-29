package com.nisanth.simbridge.core;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java UPI deep-link parser and query-parameter updater.
 */
public final class UpiUriHelper {

    private UpiUriHelper() {
    }

    public static boolean isUpiUri(String uri) {
        return uri != null && uri.trim().toLowerCase(Locale.ROOT).startsWith("upi://");
    }

    public static String getParam(String uri, String key) {
        if (uri == null || key == null || key.isEmpty()) {
            return "";
        }
        String trimmed = uri.trim();
        int hashIdx = trimmed.indexOf('#');
        String beforeHash = (hashIdx >= 0) ? trimmed.substring(0, hashIdx) : trimmed;
        int qIdx = beforeHash.indexOf('?');
        if (qIdx < 0 || qIdx + 1 >= beforeHash.length()) {
            return "";
        }

        String query = beforeHash.substring(qIdx + 1);
        String[] parts = query.split("&");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                continue;
            }
            int eqIdx = part.indexOf('=');
            String rawKey = (eqIdx >= 0) ? part.substring(0, eqIdx) : part;
            String decodedKey = urlDecodeUtf8(rawKey);
            if (decodedKey.equals(key)) {
                if (eqIdx < 0 || eqIdx + 1 >= part.length()) {
                    return "";
                }
                return urlDecodeUtf8(part.substring(eqIdx + 1));
            }
        }
        return "";
    }

    public static String setAmount(String uri, String amount) {
        if (uri == null) {
            return "";
        }
        String trimmed = uri.trim();
        if (!isUpiUri(trimmed)) {
            return trimmed;
        }

        int hashIdx = trimmed.indexOf('#');
        String beforeHash = (hashIdx >= 0) ? trimmed.substring(0, hashIdx) : trimmed;
        String fragment = (hashIdx >= 0) ? trimmed.substring(hashIdx) : "";

        String normalized = "upi://" + beforeHash.substring(6);
        int qIdx = normalized.indexOf('?');
        String base = (qIdx >= 0) ? normalized.substring(0, qIdx) : normalized;
        String query = (qIdx >= 0 && qIdx + 1 < normalized.length()) ? normalized.substring(qIdx + 1) : "";

        String cleanAmount = (amount == null) ? "" : amount.trim();
        boolean hasNewAmount = !cleanAmount.isEmpty();
        String encodedAmountParam = hasNewAmount ? ("am=" + urlEncodeUtf8(cleanAmount)) : null;

        List<String> outParams = new ArrayList<String>();
        boolean replacedAmount = false;

        if (!query.isEmpty()) {
            String[] parts = query.split("&");
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.isEmpty()) {
                    continue;
                }
                int eqIdx = part.indexOf('=');
                String rawKey = (eqIdx >= 0) ? part.substring(0, eqIdx) : part;
                String decodedKey = urlDecodeUtf8(rawKey);
                if ("am".equals(decodedKey)) {
                    if (hasNewAmount && !replacedAmount) {
                        outParams.add(encodedAmountParam);
                        replacedAmount = true;
                    }
                } else {
                    outParams.add(part);
                }
            }
        }

        if (hasNewAmount && !replacedAmount) {
            outParams.add(encodedAmountParam);
        }

        if (outParams.isEmpty()) {
            return base + fragment;
        }

        StringBuilder sb = new StringBuilder(base).append('?');
        for (int i = 0; i < outParams.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(outParams.get(i));
        }
        sb.append(fragment);
        return sb.toString();
    }

    private static String urlDecodeUtf8(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unsupported", e);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String urlEncodeUtf8(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unsupported", e);
        }
    }
}
