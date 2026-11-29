package com.nisanth.simbridge.core;

/**
 * Pure-Java phone number normalizer for canonical contact matching across country codes and formatting.
 */
public final class ContactNormalizer {

    private ContactNormalizer() {
    }

    /**
     * Strips all non-digit characters. Returns the trailing 10 digits when at least 10 digits exist,
     * or the cleaned digits/short code when fewer than 10 digits are present.
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() >= 10) {
            return digits.substring(digits.length() - 10);
        }
        return digits;
    }
}
