import com.nisanth.simbridge.core.ContactNormalizer;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.OtpExtractor;
import com.nisanth.simbridge.core.RateLimiter;
import com.nisanth.simbridge.core.UpiUriHelper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

public class BridgeTests {

    private static int passed = 0;

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("FAILED: " + message);
        }
        passed++;
    }

    private static void checkEquals(Object expected, Object actual, String message) {
        boolean eq = (expected == null) ? (actual == null) : expected.equals(actual);
        if (!eq) {
            throw new AssertionError("FAILED: " + message + " | expected=<" + expected + "> actual=<" + actual + ">");
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testHttpFraming();
        testFullReplayCache();
        testHmacAuth();
        testRateLimiter();
        testOtpExtractor();
        testUpiUriHelper();
        testContactNormalizer();
        System.out.println("BridgeTests PASSED: " + passed + " assertions verified.");
    }

    private static void testHttpFraming() throws Exception {
        String text = "? caf�";
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String wire = "POST /api/sms/send HTTP/1.1\r\nContent-Length: " + body.length + "\r\n\r\n" + text;
        java.io.DataInputStream input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(
                (wire + "!").getBytes(StandardCharsets.UTF_8)));
        com.nisanth.simbridge.core.HttpFraming req = com.nisanth.simbridge.core.HttpFraming.read(input);
        check(java.util.Arrays.equals(body, req.body), "Unicode payload preserved byte for byte");
        check(input.read() == '!', "No read past declared body");
        for (String invalid : new String[]{"Content-Length: 2\r\n\r\nx", "Content-Length: 65537\r\n\r\n",
                "Transfer-Encoding: chunked\r\n\r\n", "Content-Length: 0\r\nContent-Length: 1\r\n\r\n"}) {
            try {
                com.nisanth.simbridge.core.HttpFraming.read(new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(("POST / HTTP/1.1\r\n" + invalid).getBytes(StandardCharsets.UTF_8))));
                throw new AssertionError("Invalid framing accepted");
            } catch (java.io.IOException expected) { passed++; }
        }
    }

    private static void testFullReplayCache() {
        HmacAuth auth = new HmacAuth();
        String key = HmacAuth.generateSecretHex();
        for (int i = 0; i <= 2048; i++) {
            String nonce = "n" + i;
            String signature = HmacAuth.sign(key, "GET", "/", 1000, nonce, null);
            check(auth.verifyAt(key, "GET", "/", "1000", nonce, signature, null, 1000) == (i < 2048),
                    "Replay window capacity");
        }
        String first = HmacAuth.sign(key, "GET", "/", 1000, "n0", null);
        check(!auth.verifyAt(key, "GET", "/", "1000", "n0", first, null, 1000), "Live nonce retained at capacity");
        String fresh = HmacAuth.sign(key, "GET", "/", 62000, "n0", null);
        check(auth.verifyAt(key, "GET", "/", "62000", "n0", fresh, null, 62000), "Expired capacity reclaimed");
    }

    private static void testHmacAuth() {
        String s1 = HmacAuth.generateSecretHex();
        String s2 = HmacAuth.generateSecretHex();
        check(s1.matches("^[0-9a-f]{64}$"), "secret1 64 lowercase hex");
        check(s2.matches("^[0-9a-f]{64}$"), "secret2 64 lowercase hex");
        check(!s1.equals(s2), "generated secrets must be unique");

        String emptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        checkEquals(emptySha, HmacAuth.sha256Hex(null), "sha256Hex(null)");
        checkEquals(emptySha, HmacAuth.sha256Hex(new byte[0]), "sha256Hex(empty)");
        checkEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                HmacAuth.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)),
                "sha256Hex('abc')");

        checkEquals(
                "POST\n/api/sms/send\n1700000000000\nn1\nabc",
                HmacAuth.canonicalString("post", "/api/sms/send", 1700000000000L, "n1", "abc"),
                "canonicalString format");

        HmacAuth auth = new HmacAuth();
        long now = 1_700_000_000_000L;

        String getSig = HmacAuth.sign(s1, "GET", "/api/state", now, "nonce-get", null);
        check(auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "nonce-get", getSig, null, now),
                "GET verify happy path");

        byte[] postBody = "{\"msg\":\"\u20B9500\"}".getBytes(StandardCharsets.UTF_8);
        String postSig = HmacAuth.sign(s1, "POST", "/api/sms/send", now, "nonce-post", postBody);
        check(auth.verifyAt(s1, "POST", "/api/sms/send", String.valueOf(now), "nonce-post", postSig, postBody, now),
                "POST UTF-8 verify happy path");

        check(!auth.verifyAt(s1, "POST", "/api/sms/send", String.valueOf(now), "nonce-t1", postSig,
                "{\"msg\":\"\u20B9501\"}".getBytes(StandardCharsets.UTF_8), now), "tampered body rejected");
        check(!auth.verifyAt(s1, "POST", "/api/call/dial", String.valueOf(now), "nonce-t2", postSig, postBody, now),
                "tampered path rejected");
        check(!auth.verifyAt(s1, "PUT", "/api/sms/send", String.valueOf(now), "nonce-t3", postSig, postBody, now),
                "tampered method rejected");
        String flippedSig = (postSig.charAt(0) == 'a' ? "b" : "a") + postSig.substring(1);
        check(!auth.verifyAt(s1, "POST", "/api/sms/send", String.valueOf(now), "nonce-t4", flippedSig, postBody, now),
                "tampered sig rejected");
        check(!auth.verifyAt(s2, "POST", "/api/sms/send", String.valueOf(now), "nonce-t5", postSig, postBody, now),
                "wrong secret rejected");

        long plus60 = now + HmacAuth.MAX_SKEW_MS;
        long minus60 = now - HmacAuth.MAX_SKEW_MS;
        String sigPlus60 = HmacAuth.sign(s1, "GET", "/api/state", plus60, "n-p60", null);
        String sigMinus60 = HmacAuth.sign(s1, "GET", "/api/state", minus60, "n-m60", null);
        check(auth.verifyAt(s1, "GET", "/api/state", String.valueOf(plus60), "n-p60", sigPlus60, null, now),
                "+60000ms skew accepted");
        check(auth.verifyAt(s1, "GET", "/api/state", String.valueOf(minus60), "n-m60", sigMinus60, null, now),
                "-60000ms skew accepted");

        long plus61 = now + HmacAuth.MAX_SKEW_MS + 1L;
        long minus61 = now - HmacAuth.MAX_SKEW_MS - 1L;
        String sigPlus61 = HmacAuth.sign(s1, "GET", "/api/state", plus61, "n-p61", null);
        String sigMinus61 = HmacAuth.sign(s1, "GET", "/api/state", minus61, "n-m61", null);
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(plus61), "n-p61", sigPlus61, null, now),
                "+60001ms skew rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(minus61), "n-m61", sigMinus61, null, now),
                "-60001ms skew rejected");

        String replaySig = HmacAuth.sign(s1, "GET", "/api/state", now, "n-replay", null);
        check(auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-replay", replaySig, null, now),
                "first use of nonce accepted");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-replay", replaySig, null, now),
                "replayed nonce rejected");

        String goodSigForBurn = HmacAuth.sign(s1, "GET", "/api/state", now, "n-good", null);
        String badSigForBurn = (goodSigForBurn.charAt(0) == '0' ? "1" : "0") + goodSigForBurn.substring(1);
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-good", badSigForBurn, null, now),
                "forged sig rejected");
        check(auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-good", goodSigForBurn, null, now),
                "forged sig must not burn nonce");

        check(!auth.verifyAt(s1, "GET", "/api/state", null, "n-x", getSig, null, now), "null tsHeader rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", "not-a-num", "n-x", getSig, null, now), "bad tsHeader rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "", getSig, null, now), "empty nonce rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n\nx", getSig, null, now), "newline nonce rejected");
        String crlfWrappedSig = HmacAuth.sign(s1, "GET", "/api/state", now, "n-clean", null);
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "\r\nn-clean\r\n", crlfWrappedSig, null, now),
                "leading/trailing CRLF nonce rejected before trim");
        String minTsSig = HmacAuth.sign(s1, "GET", "/api/state", Long.MIN_VALUE, "n-min-ts", null);
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(Long.MIN_VALUE), "n-min-ts", minTsSig, null, 0L),
                "Long.MIN_VALUE timestamp rejected safely without Math.abs overflow");
        String maxTsSig = HmacAuth.sign(s1, "GET", "/api/state", Long.MAX_VALUE, "n-max-ts", null);
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(Long.MAX_VALUE), "n-max-ts", maxTsSig, null, 0L),
                "Long.MAX_VALUE timestamp rejected safely");
        check(!auth.verifyAt("badhex", "GET", "/api/state", String.valueOf(now), "n-x", getSig, null, now), "bad secret rejected");
        check(!auth.verifyAt("abc", "GET", "/api/state", String.valueOf(now), "n-x", getSig, null, now), "odd secret rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-x", null, null, now), "null sig rejected");
        check(!auth.verifyAt(s1, "GET", "/api/state", String.valueOf(now), "n-x", "zzzz", null, now), "invalid sig rejected");

        HmacAuth cacheAuth = new HmacAuth();
        long t = now;
        for (int i = 0; i < 2500; i++) {
            t += 1000L;
            String n = "bulk-" + i;
            String sig = HmacAuth.sign(s1, "GET", "/api/ping", t, n, null);
            check(cacheAuth.verifyAt(s1, "GET", "/api/ping", String.valueOf(t), n, sig, null, t),
                    "bulk nonce pruning request " + i);
        }

        long liveNow = System.currentTimeMillis();
        String liveSig = HmacAuth.sign(s1, "GET", "/api/state", liveNow, "live-n1", null);
        check(auth.verify(s1, "GET", "/api/state", String.valueOf(liveNow), "live-n1", liveSig, null),
                "wall-clock verify works");
    }

    private static void testRateLimiter() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        RateLimiter rl = new RateLimiter(5, 60_000L, clock::get);

        checkEquals(Integer.valueOf(1), Integer.valueOf(rl.recordFailure("ipA")), "failure 1");
        checkEquals(Integer.valueOf(2), Integer.valueOf(rl.recordFailure("ipA")), "failure 2");
        checkEquals(Integer.valueOf(3), Integer.valueOf(rl.recordFailure("ipA")), "failure 3");
        checkEquals(Integer.valueOf(4), Integer.valueOf(rl.recordFailure("ipA")), "failure 4");
        check(!rl.isLockedOut("ipA"), "4 failures under threshold");
        checkEquals(Long.valueOf(0L), Long.valueOf(rl.retryAfterSeconds("ipA")), "retryAfter 0 before lockout");

        checkEquals(Integer.valueOf(5), Integer.valueOf(rl.recordFailure("ipA")), "failure 5 triggers lockout");
        check(rl.isLockedOut("ipA"), "5th failure locks out ipA");
        checkEquals(Long.valueOf(60L), Long.valueOf(rl.retryAfterSeconds("ipA")), "retryAfter 60s initially");

        clock.set(1_000_500L);
        checkEquals(Long.valueOf(60L), Long.valueOf(rl.retryAfterSeconds("ipA")), "ceil rounding at 59.5s left");
        checkEquals(Integer.valueOf(5), Integer.valueOf(rl.recordFailure("ipA")), "failure while locked does not reset");

        clock.set(1_059_500L);
        checkEquals(Long.valueOf(1L), Long.valueOf(rl.retryAfterSeconds("ipA")), "ceil rounding at 0.5s left");

        check(!rl.isLockedOut("ipB"), "ipB isolated from ipA");
        check(!rl.isLockedOut("AA:BB:CC:DD:EE:FF"), "BT MAC isolated from ipA");

        clock.set(1_060_000L);
        check(!rl.isLockedOut("ipA"), "lockout expires at exact boundary");
        checkEquals(Long.valueOf(0L), Long.valueOf(rl.retryAfterSeconds("ipA")), "retryAfter 0 after expiry");
        checkEquals(Integer.valueOf(1), Integer.valueOf(rl.recordFailure("ipA")), "counter resets after expiry");

        for (int i = 0; i < 4; i++) {
            rl.recordFailure("ipA");
        }
        check(rl.isLockedOut("ipA"), "re-locked after 5 more failures");
        rl.reset("ipA");
        check(!rl.isLockedOut("ipA"), "manual reset clears lockout");
        checkEquals(Long.valueOf(0L), Long.valueOf(rl.retryAfterSeconds("ipA")), "retryAfter 0 after reset");
        checkEquals(Integer.valueOf(1), Integer.valueOf(rl.recordFailure("ipA")), "counter 1 after reset");

        check(!rl.isLockedOut(null), "null key not locked");
        checkEquals(Integer.valueOf(1), Integer.valueOf(rl.recordFailure(null)), "null key failure");
        rl.reset(null);
        check(!rl.isLockedOut(null), "null key reset safe");
    }

    private static void testOtpExtractor() {
        checkEquals("482910", OtpExtractor.extractOtp("Your OTP is 482910"), "standard 6-digit OTP");
        checkEquals("1234", OtpExtractor.extractOtp("1234 is your verification PIN"), "4-digit prefix OTP");
        checkEquals("591820", OtpExtractor.extractOtp("G-591820 is your Google verification code"), "G-prefixed OTP");
        checkEquals("87654321", OtpExtractor.extractOtp("87654321 passcode"), "8-digit passcode OTP");

        checkEquals("202581", OtpExtractor.extractOtp("202581 is your HDFC NetBanking OTP"), "202* 6-digit OTP");
        checkEquals("202099", OtpExtractor.extractOtp("Login verification code is 202099"), "202099 6-digit OTP");

        checkEquals("2026", OtpExtractor.extractOtp("Your OTP is 2026"), "explicit 'OTP is 2026'");
        checkEquals("2025", OtpExtractor.extractOtp("Code: 2025"), "explicit 'Code: 2025'");
        checkEquals("2025", OtpExtractor.extractOtp("Your OTP 2025 for login"), "explicit 'OTP 2025' without separator");
        checkEquals("", OtpExtractor.extractOtp("Use 2026 to verify"), "unlabeled 2026 near verify rejected");
        checkEquals("", OtpExtractor.extractOtp("Statement for 2025 auth required"), "statement year 2025 near auth rejected");
        checkEquals("849201", OtpExtractor.extractOtp("Login on 27-11-2026. OTP is 849201"), "date year ignored over OTP");
        checkEquals("", OtpExtractor.extractOtp("Login failed on 2026"), "standalone year 2026 rejected");

        checkEquals("918273", OtpExtractor.extractOtp("OTP for Rs. 2,499.00 on card XX4821 is 918273"),
                "currency and XX masked card stripped");
        checkEquals("654321", OtpExtractor.extractOtp("INR 15000 on ****1234. OTP: 654321"),
                "INR amount and **** masked card stripped");
        checkEquals("", OtpExtractor.extractOtp("Verify transaction on card *1234"),
                "single-star masked card *1234 rejected");
        checkEquals("", OtpExtractor.extractOtp("Auth alert: 1500 INR spent at merchant."),
                "suffix currency 1500 INR rejected");
        checkEquals("", OtpExtractor.extractOtp("Auth alert: 1500 Rs. spent at merchant."),
                "suffix currency 1500 Rs. rejected");
        checkEquals("", OtpExtractor.extractOtp("New login detected. Call 1800 6161 if not you."),
                "helpline multi-group number rejected");

        checkEquals("", OtpExtractor.extractOtp("Order 123456 confirmed. Verify delivery in app."),
                "6-digit Order ref near Verify rejected");
        String refLoginTxn = "Rs. 1500 debited via UPI ref no 456789. Login to app to dispute.";
        checkEquals("", OtpExtractor.extractOtp(refLoginTxn),
                "6-digit UPI ref no near Login rejected");
        checkEquals("txn", OtpExtractor.classifyMessage(refLoginTxn),
                "UPI debit with ref no classified as txn not otp");
        checkEquals("", OtpExtractor.extractOtp("A/c XX1234 debited Rs. 500. Ref 482910. Call 18001234 to verify"),
                "Ref 482910 and helpline near verify rejected");

        String upiTxn = "A/c XX9876 debited by Rs. 500 via UPI Ref 4567";
        checkEquals("", OtpExtractor.extractOtp(upiTxn), "UPI txn ref not mistaken for OTP");
        checkEquals("txn", OtpExtractor.classifyMessage(upiTxn), "UPI txn classified as txn");
        checkEquals("Debited \u20B9500", OtpExtractor.extractTxnBadge(upiTxn), "UPI debit badge");

        checkEquals("778899", OtpExtractor.extractOtp("Txn 112233 failed. Your OTP is 778899"),
                "proximity prefers OTP over txn ID");

        String creditMsg = "Your A/c XX5678 is credited with INR 1,200.00. Avl Bal Rs 9,000";
        checkEquals("txn", OtpExtractor.classifyMessage(creditMsg), "credit msg classified as txn");
        checkEquals("Credited \u20B91,200", OtpExtractor.extractTxnBadge(creditMsg), "credit badge skips Avl Bal");

        String balOnlyDebit = "Your A/c XX1234 has been debited. Avl Bal Rs. 9,000.00";
        checkEquals("", OtpExtractor.extractTxnBadge(balOnlyDebit), "Avl Bal must not be extracted as debited amount");
        checkEquals("txn", OtpExtractor.classifyMessage(balOnlyDebit), "debit without amount still classified as txn");

        String balFirstDebit = "Avl Bal: Rs 5000. Your A/c XX1234 is debited by Rs 250";
        checkEquals("Debited \u20B9250", OtpExtractor.extractTxnBadge(balFirstDebit), "balance-first SMS picks txn amount");

        String balDecimalFirstDebit = "Avl Bal: Rs. 5,000.50. Available balance in A/c No. 1234 is Rs. 5,000.50. Your A/c XX1234 is debited by Rs. 250.00";
        checkEquals("Debited \u20B9250", OtpExtractor.extractTxnBadge(balDecimalFirstDebit), "decimal Avl Bal with A/c No. stripped cleanly");

        String paidMsg = "Paid \u20B9249.50";
        checkEquals("txn", OtpExtractor.classifyMessage(paidMsg), "paid msg classified as txn");
        checkEquals("Debited \u20B9249.50", OtpExtractor.extractTxnBadge(paidMsg), "paid decimal badge preserved");

        checkEquals("otp", OtpExtractor.classifyMessage("Your OTP is 482910"), "otp classified as otp");
        checkEquals("general", OtpExtractor.classifyMessage("Hey, see you at 6pm"), "general msg classified as general");
        checkEquals("", OtpExtractor.extractTxnBadge("Hey, see you at 6pm"), "general msg empty txn badge");
        checkEquals("general", OtpExtractor.classifyMessage(null), "null msg classified as general");
        checkEquals("", OtpExtractor.extractOtp(null), "null msg empty OTP");
        checkEquals("", OtpExtractor.extractTxnBadge(null), "null msg empty txn badge");
    }

    private static void testUpiUriHelper() {
        check(UpiUriHelper.isUpiUri("upi://pay?pa=a@b"), "lowercase upi://");
        check(UpiUriHelper.isUpiUri("UPI://PAY?pa=a@b"), "uppercase UPI://");
        check(UpiUriHelper.isUpiUri("Upi://mandate?pa=a@b"), "mixed case Upi://mandate");
        check(!UpiUriHelper.isUpiUri("https://a.com"), "https not upi");
        check(!UpiUriHelper.isUpiUri(null), "null not upi");

        String sample = "upi://pay?pa=shop@okaxis&pn=Tea%20Shop&cu=INR";
        checkEquals("shop@okaxis", UpiUriHelper.getParam(sample, "pa"), "getParam pa");
        checkEquals("Tea Shop", UpiUriHelper.getParam(sample, "pn"), "getParam pn decoded");
        checkEquals("", UpiUriHelper.getParam(sample, "am"), "getParam missing am");

        String added = UpiUriHelper.setAmount(sample, "150");
        check(added.startsWith("upi://pay?"), "setAmount preserves scheme/host");
        check(added.contains("pa=shop@okaxis"), "setAmount preserves unmangled pa");
        checkEquals("150", UpiUriHelper.getParam(added, "am"), "setAmount sets am=150");
        checkEquals(Integer.valueOf(1), Integer.valueOf(countOccurrences(added, "am=")), "single am= when added");

        String replacedZero = UpiUriHelper.setAmount("UPI://pay?pa=shop@okaxis&am=0&cu=INR", "250");
        check(replacedZero.startsWith("upi://pay?"), "scheme normalized to lowercase upi://");
        checkEquals("250", UpiUriHelper.getParam(replacedZero, "am"), "replaces am=0 with 250");
        checkEquals("INR", UpiUriHelper.getParam(replacedZero, "cu"), "preserves cu=INR");
        checkEquals(Integer.valueOf(1), Integer.valueOf(countOccurrences(replacedZero, "am=")), "single am= when replacing 0");

        String replacedDup = UpiUriHelper.setAmount("upi://pay?pa=a@b&am=&am=10", "99.50");
        checkEquals("99.50", UpiUriHelper.getParam(replacedDup, "am"), "replaces empty and duplicate am");
        checkEquals(Integer.valueOf(1), Integer.valueOf(countOccurrences(replacedDup, "am=")), "deduplicates am=");

        String cleared = UpiUriHelper.setAmount("upi://pay?pa=a@b&am=50&cu=INR", "");
        checkEquals("", UpiUriHelper.getParam(cleared, "am"), "empty amount clears am=");
        checkEquals("a@b", UpiUriHelper.getParam(cleared, "pa"), "cleared keeps pa");
        checkEquals("INR", UpiUriHelper.getParam(cleared, "cu"), "cleared keeps cu");
        checkEquals(Integer.valueOf(0), Integer.valueOf(countOccurrences(cleared, "am=")), "no am= when cleared");
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static void testContactNormalizer() {
        checkEquals("9876543210", ContactNormalizer.normalize("+91 98765 43210"), "+91 spaced");
        checkEquals("9876543210", ContactNormalizer.normalize("09876543210"), "leading 0");
        checkEquals("9876543210", ContactNormalizer.normalize("98765-43210"), "dashed 10-digit");
        checkEquals("9876543210", ContactNormalizer.normalize("(987) 654-3210"), "parenthesized");
        checkEquals("9876543210", ContactNormalizer.normalize("00919876543210"), "0091 international");
        checkEquals("198", ContactNormalizer.normalize("198"), "short code 198");
        checkEquals("12345", ContactNormalizer.normalize(" 12-345 "), "short code with spaces/dash");
        checkEquals("", ContactNormalizer.normalize(null), "null input");
        checkEquals("", ContactNormalizer.normalize("---"), "dashes only");
        checkEquals("", ContactNormalizer.normalize("AD-HDFCBK"), "alphanumeric sender ID");
    }
}
