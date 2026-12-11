package com.nisanth.simbridge.core;

import java.util.BitSet;

public final class SmsSendResult {
    public static final int MAX_PARTS = 20;
    public final String status;
    public final byte[] acceptedParts;

    private SmsSendResult(String status, BitSet acceptedParts) {
        this.status = status;
        this.acceptedParts = acceptedParts.toByteArray();
    }

    public static SmsSendResult record(String priorStatus, byte[] priorParts, int partCount, int part, boolean accepted) {
        if (part < 0 || part >= partCount || partCount > MAX_PARTS
                || "sent".equals(priorStatus) || "failed".equals(priorStatus)) return null;
        BitSet parts = BitSet.valueOf(priorParts);
        if (parts.get(part)) return null;
        if (!accepted) return new SmsSendResult("failed", parts);
        parts.set(part);
        return new SmsSendResult(parts.cardinality() == partCount ? "sent" : priorStatus, parts);
    }
}
