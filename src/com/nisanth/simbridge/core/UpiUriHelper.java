package com.nisanth.simbridge.core;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;

/** Validates and canonicalizes payment links before Android dispatch. */
public final class UpiUriHelper {

    private UpiUriHelper() {
    }

    public static String validatePayment(String value) {
        if (value == null || value.length() > 4096) throw new IllegalArgumentException("Invalid UPI payment link");
        URI uri;
        try {
            uri = new URI(value.trim());
        } catch (URISyntaxException malformed) {
            throw new IllegalArgumentException("Invalid UPI payment link");
        }
        if (!"upi".equalsIgnoreCase(uri.getScheme()) || !"pay".equalsIgnoreCase(uri.getRawAuthority())
                || !"".equals(uri.getRawPath()) || uri.getRawFragment() != null || uri.getRawQuery() == null) {
            throw new IllegalArgumentException("Invalid UPI payment link");
        }
        Set<String> seen = new HashSet<>();
        List<String> fields = new ArrayList<>();
        for (String pair : uri.getRawQuery().split("&", -1)) {
            int equals = pair.indexOf('=');
            if (equals < 1) throw new IllegalArgumentException("Invalid UPI payment fields");
            String key = urlDecodeUtf8(pair.substring(0, equals)).toLowerCase(Locale.ROOT);
            String field = urlDecodeUtf8(pair.substring(equals + 1));
            if (!key.matches("[a-z][a-z0-9_]{0,31}") || !seen.add(key) || field.length() > 1024
                    || field.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0xfffd)) {
                throw new IllegalArgumentException("Invalid or duplicate UPI payment fields");
            }
            if ("pa".equals(key) && !field.matches("[a-zA-Z0-9._+-]{1,100}@[a-zA-Z0-9.-]{1,64}")) {
                throw new IllegalArgumentException("Invalid UPI payee address");
            }
            if ("am".equals(key) && (!field.matches("[0-9]{1,9}(\\.[0-9]{1,2})?")
                    || new java.math.BigDecimal(field).signum() <= 0)) {
                throw new IllegalArgumentException("Enter a positive UPI amount with at most two decimal places");
            }
            if ("cu".equals(key) && !"INR".equals(field)) throw new IllegalArgumentException("Unsupported UPI currency");
            fields.add(key + "=" + urlEncodeUtf8(field));
        }
        if (!seen.contains("pa")) throw new IllegalArgumentException("Enter the UPI payee address");
        return "upi://pay?" + String.join("&", fields);
    }

    private static String urlDecodeUtf8(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unsupported", e);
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
