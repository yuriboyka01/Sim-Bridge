package com.nisanth.simbridge.core;

public final class TelephonyCommands {
    private TelephonyCommands() {}

    public static String forwardingCode(boolean enable, String target) {
        if (!enable) return "#21#";
        String number = ContactNormalizer.normalize(target);
        if (!number.matches("\\+?[0-9]{3,15}")) throw new IllegalArgumentException("Enter a valid forwarding number");
        return "*21*" + number + "#";
    }
}
