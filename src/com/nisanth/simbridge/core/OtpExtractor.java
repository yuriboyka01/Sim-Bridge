package com.nisanth.simbridge.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java OTP extraction and SMS classification.
 * No Android dependencies — compiled and tested on host JVM.
 *
 * Public API (must stay stable — referenced by BridgeTests):
 *   extractOtp(String)       -> "" | 4-8 digit string
 *   classifyMessage(String)  -> "otp" | "txn" | "general"
 *   extractTxnBadge(String)  -> "" | "Debited ₹NNN" | "Credited ₹NNN"
 */
public class OtpExtractor {

    // ── Patterns ─────────────────────────────────────────────────────────────

    /** XX1234, XXXX1234, *1234, ****1234, xx1234 — masked card/account numbers */
    private static final Pattern PAT_MASKED =
            Pattern.compile("(?:\\b(?:XX+|x{2,})|\\*+)\\d{2,4}\\b", Pattern.CASE_INSENSITIVE);

    /** 4-8 consecutive digits */
    private static final Pattern PAT_DIGIT = Pattern.compile("\\b(\\d{4,8})\\b");

    /** Labelled OTP: "OTP is 123456", "PIN: 1234", "code 456789" */
    private static final Pattern PAT_LABELLED =
            Pattern.compile(
                "(?:otp|one.time.password|verification.code|passcode|password|pass.code|pin|" +
                "access.code|security.code|auth.code|mpin)" +
                "\\s*(?:is|:|=|\\-)\\s*(?:[A-Za-z]-)?(\\d{4,8})\\b",
                Pattern.CASE_INSENSITIVE);

    /** "OTP 2025 for …" — OTP followed directly by digits (no separator) */
    private static final Pattern PAT_OTP_SPACE_DIGIT =
            Pattern.compile("\\botp\\s+(\\d{4,8})\\b", Pattern.CASE_INSENSITIVE);

    /** "Code: 2025" — code/pin followed by digits */
    private static final Pattern PAT_CODE_DIGIT =
            Pattern.compile("\\b(?:code|pin)\\s*[:\\-]\\s*(\\d{4,8})\\b", Pattern.CASE_INSENSITIVE);

    /** Prefix letter+dash OTP like "G-591820" */
    private static final Pattern PAT_PREFIX_OTP =
            Pattern.compile("\\b[A-Za-z]-(\\d{4,8})\\b");

    /**
     * Transaction reference / order numbers — typically 4+ digits after ref/txn/order keywords.
     */
    private static final Pattern PAT_TXN_REF =
            Pattern.compile(
                "\\b(?:ref(?:erence)?|txn|trans(?:action)?|order)\\s*(?:no\\.?|id|#)?\\s*(\\d{4,})\\b",
                Pattern.CASE_INSENSITIVE);

    /** "1800 6161" or "18001234" helpline numbers */
    private static final Pattern PAT_HELPLINE =
            Pattern.compile("\\b1[89]00(?:\\s+\\d{4,}|\\d{4,})\\b");

    /** Currency prefix or suffix around digits */
    private static final Pattern PAT_CURRENCY_NUM =
            Pattern.compile(
                "(?:(?:Rs\\.?|INR|₹)\\s*\\d[\\d,]*(?:\\.\\d{1,2})?|\\b\\d[\\d,]*(?:\\.\\d{1,2})?\\s*(?:Rs\\.?|INR|₹)\\b)",
                Pattern.CASE_INSENSITIVE);

    /** Amount: "Rs. 500", "INR 1,200.00", "₹249.50" */
    private static final Pattern PAT_AMOUNT_RS =
            Pattern.compile(
                "(?:Rs\\.?|INR|₹)\\s*(\\d[\\d,]*(?:\\.\\d{1,2})?)",
                Pattern.CASE_INSENSITIVE);

    /** ₹ followed directly by number (no space) */
    private static final Pattern PAT_AMOUNT_RUPEE =
            Pattern.compile("₹(\\d[\\d,]*(?:\\.\\d{1,2})?)");

    /** "Avl Bal" / "Available balance" / "Available Bal" prefix to skip */
    private static final Pattern PAT_AVL_BAL =
            Pattern.compile(
                "(?:Avl\\s*Bal|Available\\s*[Bb]al(?:ance)?|balance\\s+in\\s+A/c(?:\\s*No\\.?\\s*\\d+)?)\\s*(?:is|:|\\-)?\\s*" +
                "(?:Rs\\.?|INR|₹)\\s*[\\d,]+(?:\\.\\d{1,2})?",
                Pattern.CASE_INSENSITIVE);

    /** "A/c No. NNNN" — often precedes a spurious balance number */
    private static final Pattern PAT_AC_NO =
            Pattern.compile("A/c\\s*No\\.?\\s*\\d+", Pattern.CASE_INSENSITIVE);

    /** Current year for year-penalty heuristic */
    private static final int CURRENT_YEAR;
    static {
        int y;
        try { y = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR); }
        catch (Exception e) { y = 2026; }
        CURRENT_YEAR = y;
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /** Extract the most-likely OTP. Returns "" if none found. */
    public static String extractOtp(String body) {
        if (body == null || body.isEmpty()) return "";
        String lower = body.toLowerCase(Locale.ROOT);

        if (!looksLikeOtpMessage(lower)) return "";

        // 1. Explicit labelled "OTP is …" / "PIN: …" / "code: …" / "OTP 2025"
        // Explicitly labelled OTPs are allowed to be year-like (e.g., "Your OTP is 2026")
        for (Pattern p : new Pattern[]{PAT_LABELLED, PAT_OTP_SPACE_DIGIT, PAT_CODE_DIGIT}) {
            Matcher m = p.matcher(body);
            if (m.find()) {
                String cand = m.group(1);
                if (cand != null && !isDateLike8(cand)) return cand;
            }
        }

        // 2. Strip noise from body before scanning
        String cleaned = PAT_HELPLINE.matcher(body).replaceAll("HELPLINE");
        cleaned = PAT_MASKED.matcher(cleaned).replaceAll("MASKED");
        cleaned = PAT_CURRENCY_NUM.matcher(cleaned).replaceAll("AMOUNT");
        cleaned = maskDigitsInMatches(PAT_TXN_REF, cleaned);

        // Check G-591820 style prefixed OTPs after noise stripping
        Matcher pm = PAT_PREFIX_OTP.matcher(cleaned);
        if (pm.find()) {
            String cand = pm.group(1);
            if (cand != null && passesUnlabelledFilter(cand) && !isTxnRef(cand, body)) {
                return cand;
            }
        }

        // 3. Scan remaining digits
        Matcher m = PAT_DIGIT.matcher(cleaned);
        String best = "";
        int bestScore = Integer.MIN_VALUE;
        while (m.find()) {
            String cand = m.group(1);
            if (cand == null || !passesUnlabelledFilter(cand)) continue;
            if (isTxnRef(cand, body)) continue;
            int score = scoreCandidate(cand, lower);
            if (score > bestScore) { bestScore = score; best = cand; }
        }
        return bestScore > 0 ? best : "";
    }

    /** Classify the SMS category: "otp", "txn", or "general". */
    public static String classifyMessage(String body) {
        if (body == null) return "general";
        String lower = body.toLowerCase(Locale.ROOT);
        if (looksLikeTxnMessage(lower) && extractOtp(body).isEmpty()) return "txn";
        if (looksLikeOtpMessage(lower)) return "otp";
        if (looksLikeTxnMessage(lower)) return "txn";
        return "general";
    }

    /** Alias for classifyMessage — used by BridgeStore. */
    public static String classifyCategory(String body) {
        return classifyMessage(body);
    }

    /**
     * Extract a human-friendly transaction badge.
     * Format: "Debited ₹NNN" | "Credited ₹NNN" | ""
     */
    public static String extractTxnBadge(String body) {
        if (body == null || body.isEmpty()) return "";
        String lower = body.toLowerCase(Locale.ROOT);
        if (!looksLikeTxnMessage(lower) && !looksLikeOtpMessage(lower)) return "";

        boolean isDebit  = lower.contains("debited") || lower.contains("debit")
                        || lower.contains("paid") || lower.contains("sent to");
        boolean isCredit = lower.contains("credited") || lower.contains("credit")
                        || lower.contains("received from") || lower.contains("added to");

        String stripped = PAT_AVL_BAL.matcher(body).replaceAll("AVL_BAL");
        stripped = PAT_AC_NO.matcher(stripped).replaceAll("AC_NO");

        String amount = findTxnAmount(stripped, isDebit, isCredit);
        if (amount.isEmpty()) return "";

        String prefix = isDebit ? "Debited" : (isCredit ? "Credited" : "");
        if (prefix.isEmpty()) return "";

        return prefix + " \u20B9" + amount;
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    private static String maskDigitsInMatches(Pattern pattern, String input) {
        Matcher m = pattern.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group().replaceAll("\\d", "X")));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String findTxnAmount(String text, boolean isDebit, boolean isCredit) {
        List<String> amounts = new ArrayList<>();
        Matcher m = PAT_AMOUNT_RS.matcher(text);
        while (m.find()) {
            amounts.add(m.group(1));
        }
        Matcher m2 = PAT_AMOUNT_RUPEE.matcher(text);
        while (m2.find()) {
            String raw = m2.group(1);
            if (!amounts.contains(raw)) amounts.add(raw);
        }

        if (amounts.isEmpty()) return "";

        String best;
        if (amounts.size() == 1) {
            best = amounts.get(0);
        } else if (isDebit) {
            best = amounts.get(amounts.size() - 1);
        } else {
            best = amounts.get(0);
        }

        return formatAmount(best);
    }

    private static String formatAmount(String raw) {
        if (raw.endsWith(".00")) raw = raw.substring(0, raw.length() - 3);
        return raw;
    }

    private static boolean looksLikeOtpMessage(String lower) {
        return lower.contains("otp") || lower.contains("one-time") || lower.contains("one time")
            || lower.contains("passcode") || lower.contains("pass code")
            || lower.contains("verification") || lower.contains("verify")
            || lower.contains("authentication") || lower.contains("auth alert")
            || lower.contains("security code") || lower.contains("access code")
            || lower.contains("login") || lower.contains("upi pin") || lower.contains("mpin")
            || lower.contains("code:") || lower.contains("code is")
            || lower.contains("pin:") || lower.contains("pin is")
            || lower.contains("password is");
    }

    private static boolean looksLikeTxnMessage(String lower) {
        return lower.contains("debited") || lower.contains("credited")
            || lower.contains("transaction") || lower.contains("payment")
            || lower.contains("sent to") || lower.contains("received from")
            || lower.contains("balance") || lower.contains("upi ref")
            || lower.contains("₹") || lower.contains("rs.")
            || lower.contains("paid ");
    }

    private static boolean isDateLike8(String cand) {
        if (cand.length() != 8) return false;
        try {
            int val = Integer.parseInt(cand);
            int y1 = val / 10000;
            int y2 = val % 10000;
            return (y1 >= 1900 && y1 <= 2100) || (y2 >= 1900 && y2 <= 2100);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean passesUnlabelledFilter(String cand) {
        int len = cand.length();
        if (len < 4 || len > 8) return false;

        if (len == 4) {
            try {
                int val = Integer.parseInt(cand);
                if (val >= CURRENT_YEAR - 2 && val <= CURRENT_YEAR + 2) return false;
            } catch (NumberFormatException ignored) {}
        }

        if (isDateLike8(cand)) return false;

        return true;
    }

    /** Check if a digit candidate appears as a txn/ref number in original body. */
    private static boolean isTxnRef(String cand, String body) {
        Pattern p = Pattern.compile(
            "\\b(?:ref(?:erence)?|txn|trans(?:action)?|order)\\s*(?:no\\.?|id|#)?\\s*"
                + Pattern.quote(cand) + "\\b",
            Pattern.CASE_INSENSITIVE);
        return p.matcher(body).find();
    }

    private static int scoreCandidate(String cand, String lower) {
        int score = 0;
        int len = cand.length();

        if (len == 6) score += 10;
        else if (len == 4 || len == 5) score += 7;
        else if (len == 7 || len == 8) score += 4;

        String[] boostPhrases = {
            "otp ", "otp:", "otp is ", "otp\t",
            "code is ", "pin is ", "password is ",
            "passcode is ", "passcode: ", "pin: "
        };
        for (String phrase : boostPhrases) {
            if (lower.contains(phrase + cand.toLowerCase(Locale.ROOT))) { score += 20; break; }
        }

        // Boost if followed by "is your" / "passcode" / "otp"
        String candLower = cand.toLowerCase(Locale.ROOT);
        if (lower.contains(candLower + " is your") || lower.contains(candLower + " passcode")
                || lower.contains(candLower + " otp")) {
            score += 15;
        }

        // Deduct for sequential/repeated
        boolean sequential = true, repeated = true;
        for (int i = 1; i < len; i++) {
            if (cand.charAt(i) - cand.charAt(i - 1) != 1) sequential = false;
            if (cand.charAt(i) != cand.charAt(0)) repeated = false;
        }
        if (sequential) score -= 3;
        if (repeated) score -= 5;

        return score;
    }
}
