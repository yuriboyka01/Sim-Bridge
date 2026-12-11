package com.nisanth.simbridge.core;

/**
 * Removes phone-number formatting while preserving carrier routing information.
 */
public final class ContactNormalizer {

    private ContactNormalizer() {
    }

    public static String normalize(String raw) {
        if (raw == null || raw.length() > 64) return "";
        String compact = raw.replaceAll("[\\s().-]", "");
        return compact.matches("\\+?[0-9]{1,15}") ? compact : "";
    }
}
