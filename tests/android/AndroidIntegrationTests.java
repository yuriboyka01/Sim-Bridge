package com.nisanth.simbridge;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Bundle;

import com.nisanth.simbridge.core.HmacAuth;

import org.json.JSONObject;

import java.io.File;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Device tests use the real preferences, journal and SMS-result code with disposable storage. */
public final class AndroidIntegrationTests extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Context target = getTargetContext();
        String prefix = "integration_" + UUID.randomUUID() + "_";
        File database = target.getDatabasePath(prefix + "commands.db");
        Context isolated = new ContextWrapper(target) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return target.getSharedPreferences(prefix + name, mode);
            }

            @Override public File getDatabasePath(String name) { return database; }
        };
        Bundle output = new Bundle();
        int result = Activity.RESULT_CANCELED;
        try {
            testEnrollmentRecovery(isolated);
            testJournalRestart(isolated);
            output.putString("stream", "\nPASS: Android enrollment preferences and journal restart tests\n");
            result = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            output.putString("stream", "\nFAIL: " + failure.getClass().getSimpleName() + ": " + failure.getMessage() + "\n");
        } finally {
            target.deleteDatabase(database.getName());
            target.deleteSharedPreferences(prefix + "simbridge_prefs");
            finish(result, output);
        }
    }

    private static void testEnrollmentRecovery(Context context) {
        String oldKey = HmacAuth.generateSecretHex();
        String candidateKey = HmacAuth.generateSecretHex();
        BridgeStore.Peer previous = new BridgeStore.Peer("192.168.1.1", HmacAuth.generateSecretHex().substring(0, 43), oldKey);
        BridgeStore.Peer candidate = new BridgeStore.Peer("192.168.1.2", HmacAuth.generateSecretHex().substring(0, 43), candidateKey);
        BridgeStore.finishPairing(context, previous);
        BridgeStore.stagePeer(context, candidate);
        check(BridgeStore.getPeer(context).secret.equals(oldKey), "Staging replaced the old peer");

        long expiry = System.currentTimeMillis() + 60_000;
        check(BridgeStore.prefs(context).edit().putString("gatewayPairingSecret", oldKey)
                .putString("enrollmentSecret", candidateKey).putLong("enrollmentExpiresAt", expiry).commit(), "Fixture write failed");
        byte[] empty = new byte[0];
        String candidateProof = GatewayTls.activationProof(candidateKey);
        check(GatewayTls.activateEnrollment(context, candidateProof, empty) == 1, "Prepared key did not activate");
        check(GatewayTls.activateEnrollment(context, candidateProof, empty) == 0, "Lost acknowledgment could not be retried");
        check(GatewayTls.activateEnrollment(context, GatewayTls.activationProof(oldKey), empty) == -1,
                "Retired key could acknowledge current enrollment");

        BridgeStore.finishPairing(context, candidate);
        BridgeStore.Peer readable = BridgeStore.getPeer(context);
        check(readable.secret.equals(candidateKey) && readable.pin.equals(candidate.pin) && readable.ip.equals(candidate.ip),
                "Committed pairing tuple is inconsistent");
        check(!BridgeStore.getPendingPeer(context).isPaired(), "Committed pairing stayed pending");
    }

    private static void testJournalRestart(Context context) throws Exception {
        String operation = UUID.randomUUID().toString();
        String body = new JSONObject().put("operationId", operation).toString();
        AtomicInteger handoffs = new AtomicInteger();
        try (CommandJournal first = new CommandJournal(context)) {
            first.dispatch("/api/sms/send", body, () -> {
                first.addOutgoing(new BridgeStore.SmsItem(1, "5550100", "Synthetic SMS", "", System.currentTimeMillis(),
                        "out", "sending", 1, "general", ""), operation, 3);
                handoffs.incrementAndGet();
                return new JSONObject();
            });
            check(first.recordSmsResult(1, 2, true, null) == null, "Incomplete parts should stay pending");
        }

        try (CommandJournal restored = new CommandJournal(context)) {
            check(restored.recordSmsResult(1, 2, true, null) == null, "Duplicate result advanced status");
            check(restored.recordSmsResult(1, 0, true, null) == null, "Incomplete parts reached a terminal state");
            BridgeStore.SmsItem sent = restored.recordSmsResult(1, 1, true, null);
            check(sent != null && "sent".equals(sent.status) && sent.simSlot == 1, "Restart lost multipart or SIM state");
            check(restored.recordSmsResult(1, 1, false, null) == null, "Late result overwrote a terminal state");
            JSONObject retry = restored.dispatch("/api/sms/send", body, () -> {
                handoffs.incrementAndGet();
                return new JSONObject();
            });
            check(handoffs.get() == 1 && retry.optBoolean("ok") && retry.optLong("smsId") == 1,
                    "Retry repeated dispatch or lost the terminal result");
        }
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
