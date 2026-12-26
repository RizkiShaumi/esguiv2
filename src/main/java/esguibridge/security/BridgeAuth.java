package esguibridge.security;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.Headers;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class BridgeAuth {

    public static final long TIMESTAMP_DRIFT_SECONDS = 60L;
    public static final long NONCE_TTL_MS = 120_000L;
    private static final int MAX_NONCES = 50_000;
    private static final int MAX_RATE_BUCKETS = 20_000;
    private static final int MAX_IDEMPOTENCY_ENTRIES = 10_000;
    private static final Pattern NONCE_PATTERN = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern NONCE_V1_PATTERN = Pattern.compile("^[0-9a-fA-F]{16,64}$");

    public enum SignatureMode {
        V2, HYBRID
    }

    public record RateBucket(long windowStartMs, int count) {}

    public record IdempotencyEntry(String bodyHash, int statusCode, JsonObject body, long expiresAtMs) {}

    private final Map<String, byte[]> keys;
    private final SignatureMode mode;
    private final ConcurrentHashMap<String, Long> nonces = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RateBucket> rateBuckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, IdempotencyEntry> idempotencyStore = new ConcurrentHashMap<>();

    public BridgeAuth(Map<String, String> keySecrets, SignatureMode mode) {
        this.keys = new ConcurrentHashMap<>();
        for (Map.Entry<String, String> entry : keySecrets.entrySet()) {
            if (entry.getValue() != null && entry.getValue().length() >= 32) {
                this.keys.put(entry.getKey(), entry.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        this.mode = mode;
    }

    public static List<String> findShortKeyIds(Map<String, String> keySecrets) {
        if (keySecrets == null || keySecrets.isEmpty()) {
            return List.of();
        }
        List<String> shortIds = new ArrayList<>();
        for (Map.Entry<String, String> entry : keySecrets.entrySet()) {
            String val = entry.getValue();
            if (val != null && !val.isBlank() && val.length() < 32) {
                shortIds.add(entry.getKey());
            }
        }
        shortIds.sort(Comparator.naturalOrder());
        return shortIds;
    }

    public static String formatShortKeyWarning(String keyId, String rawValue) {
        int len = rawValue == null ? 0 : rawValue.length();
        return "Key '" + keyId + "' diabaikan: panjang " + len + " karakter (minimal 32).";
    }

    public boolean hasKeys() {
        return !keys.isEmpty();
    }

    public String authenticate(String method, String rawPath, String rawQuery, Headers headers, byte[] rawBody) {
        String keyId = headers.getFirst("X-Bridge-Key-Id");
        String tsStr = headers.getFirst("X-Bridge-Timestamp");
        String nonce = headers.getFirst("X-Bridge-Nonce");
        String signature = headers.getFirst("X-Bridge-Signature");

        if (tsStr == null || nonce == null || signature == null) {
            throw new FailException(401, "invalid-signature", "Missing required signature headers.");
        }

        long ts;
        try {
            ts = Long.parseLong(tsStr.trim());
        } catch (NumberFormatException e) {
            throw new FailException(401, "stale-timestamp", "Invalid timestamp header.");
        }

        long nowSeconds = System.currentTimeMillis() / 1000L;
        if (Math.abs(nowSeconds - ts) > TIMESTAMP_DRIFT_SECONDS) {
            throw new FailException(401, "stale-timestamp", "Timestamp outside +/-60s window.");
        }

        if (keyId == null || keyId.isBlank()) {
            if (mode != SignatureMode.HYBRID) {
                throw new FailException(401, "invalid-signature", "Missing X-Bridge-Key-Id header.");
            }
            verifyV1(tsStr.trim(), nonce, signature, rawBody);
            return "v1";
        }

        byte[] secretBytes = keys.get(keyId.trim());
        if (secretBytes == null) {
            throw new FailException(401, "invalid-signature", "Unknown X-Bridge-Key-Id.");
        }

        if (!NONCE_PATTERN.matcher(nonce).matches()) {
            throw new FailException(401, "invalid-signature", "X-Bridge-Nonce must be 32 lowercase hex characters.");
        }

        String canonical = buildCanonicalRequest(method, rawPath, rawQuery, tsStr.trim(), nonce, rawBody);
        byte[] expectedMac = hmacSha256(secretBytes, canonical.getBytes(StandardCharsets.UTF_8));
        byte[] providedMac = parseHexLower(signature);
        if (providedMac == null || !MessageDigest.isEqual(expectedMac, providedMac)) {
            throw new FailException(401, "invalid-signature", "Signature mismatch.");
        }

        recordNonceOrThrow(keyId + ":" + nonce);
        return keyId.trim();
    }

    private void verifyV1(String ts, String nonce, String signature, byte[] rawBody) {
        if (!NONCE_V1_PATTERN.matcher(nonce).matches()) {
            throw new FailException(401, "invalid-signature", "Invalid nonce.");
        }
        byte[] secretBytes = keys.getOrDefault("k1", keys.values().stream().findFirst().orElse(null));
        if (secretBytes == null) {
            throw new FailException(401, "invalid-signature", "No active key configured.");
        }
        String payload = ts + "." + nonce + "." + new String(rawBody, StandardCharsets.UTF_8);
        byte[] expectedMac = hmacSha256(secretBytes, payload.getBytes(StandardCharsets.UTF_8));
        byte[] providedMac = parseHexAnyCase(signature);
        if (providedMac == null || !MessageDigest.isEqual(expectedMac, providedMac)) {
            throw new FailException(401, "invalid-signature", "Invalid v1 signature.");
        }
        recordNonceOrThrow("v1:" + nonce);
    }

    private void recordNonceOrThrow(String compositeNonce) {
        long nowMs = System.currentTimeMillis();
        if (nonces.size() >= MAX_NONCES) {
            purgeExpired(nowMs);
            if (nonces.size() >= MAX_NONCES) {
                throw new FailException(429, "rate-limited", "Nonce cache capacity reached.", Map.of(), Map.of("Retry-After", "5"));
            }
        }
        Long prev = nonces.putIfAbsent(compositeNonce, nowMs + NONCE_TTL_MS);
        if (prev != null) {
            if (prev > nowMs) {
                throw new FailException(401, "replayed-nonce", "Nonce has already been used.");
            }
            // Expired entry; replace atomically
            if (!nonces.replace(compositeNonce, prev, nowMs + NONCE_TTL_MS)) {
                throw new FailException(401, "replayed-nonce", "Nonce has already been used.");
            }
        }
    }

    public void checkRateLimit(String bucketKey, int maxPerMinute) {
        long now = System.currentTimeMillis();
        if (rateBuckets.size() >= MAX_RATE_BUCKETS) {
            purgeExpired(now);
        }
        final long windowMs = 60_000L;
        RateBucket updated = rateBuckets.compute(bucketKey, (k, existing) -> {
            if (existing == null || now - existing.windowStartMs() >= windowMs) {
                return new RateBucket(now, 1);
            }
            return new RateBucket(existing.windowStartMs(), existing.count() + 1);
        });
        if (updated.count() > maxPerMinute) {
            long retrySec = Math.max(1L, (windowMs - (now - updated.windowStartMs()) + 999L) / 1000L);
            throw new FailException(
                    429,
                    "rate-limited",
                    "Rate limit exceeded for " + bucketKey,
                    Map.of(),
                    Map.of("Retry-After", String.valueOf(retrySec))
            );
        }
    }

    public Reply checkIdempotency(String key, String bodyHash) {
        long now = System.currentTimeMillis();
        IdempotencyEntry entry = idempotencyStore.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMs() <= now) {
            idempotencyStore.remove(key, entry);
            return null;
        }
        if (!entry.bodyHash().equals(bodyHash)) {
            throw new FailException(409, "idempotency-conflict", "Idempotency-Key was already used with a different request body.");
        }
        return new Reply(entry.statusCode(), entry.body(), null, true, Map.of("X-Idempotent-Replay", "true"));
    }

    public void storeIdempotency(String key, String bodyHash, int statusCode, JsonObject body, long ttlMs) {
        long now = System.currentTimeMillis();
        if (idempotencyStore.size() >= MAX_IDEMPOTENCY_ENTRIES) {
            purgeExpired(now);
        }
        if (idempotencyStore.size() < MAX_IDEMPOTENCY_ENTRIES) {
            idempotencyStore.put(key, new IdempotencyEntry(bodyHash, statusCode, body, now + ttlMs));
        }
    }

    public void purgeExpired(long nowMs) {
        Iterator<Map.Entry<String, Long>> nIt = nonces.entrySet().iterator();
        while (nIt.hasNext()) {
            if (nIt.next().getValue() <= nowMs) {
                nIt.remove();
            }
        }
        Iterator<Map.Entry<String, RateBucket>> rIt = rateBuckets.entrySet().iterator();
        while (rIt.hasNext()) {
            if (nowMs - rIt.next().getValue().windowStartMs() >= 60_000L) {
                rIt.remove();
            }
        }
        Iterator<Map.Entry<String, IdempotencyEntry>> iIt = idempotencyStore.entrySet().iterator();
        while (iIt.hasNext()) {
            if (iIt.next().getValue().expiresAtMs() <= nowMs) {
                iIt.remove();
            }
        }
    }

    public static String buildCanonicalRequest(String method, String rawPath, String rawQuery, String timestamp, String nonce, byte[] rawBody) {
        String normalizedMethod = method.toUpperCase(java.util.Locale.ROOT);
        String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        String canonicalQuery = canonicalizeQuery(rawQuery);
        String bodyHash = JsonUtil.sha256Hex(rawBody == null ? new byte[0] : rawBody);
        return normalizedMethod + "\n"
                + path + "\n"
                + canonicalQuery + "\n"
                + timestamp + "\n"
                + nonce + "\n"
                + bodyHash;
    }

    public static String canonicalizeQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        String[] parts = rawQuery.split("&", -1);
        List<String[]> pairs = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String rawK = eq >= 0 ? part.substring(0, eq) : part;
            String rawV = eq >= 0 ? part.substring(eq + 1) : "";
            String encK = rfc3986Encode(percentDecode(rawK));
            String encV = rfc3986Encode(percentDecode(rawV));
            pairs.add(new String[]{encK, encV});
        }
        pairs.sort(Comparator.comparing((String[] p) -> p[0]).thenComparing(p -> p[1]));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) sb.append('&');
            sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return sb.toString();
    }

    public static String signHex(String secret, String canonicalRequest) {
        byte[] mac = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), canonicalRequest.getBytes(StandardCharsets.UTF_8));
        return JsonUtil.HEX.formatHex(mac);
    }

    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static byte[] parseHexLower(String s) {
        if (s == null || s.length() != 64) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return null;
            }
        }
        return JsonUtil.HEX.parseHex(s);
    }

    private static byte[] parseHexAnyCase(String s) {
        if (s == null || s.length() != 64) return null;
        try {
            return JsonUtil.HEX.parseHex(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String percentDecode(String s) {
        if (s == null || s.indexOf('%') < 0) {
            return s == null ? "" : s;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.writeBytes(utf8);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    public static String rfc3986Encode(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((c >>> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }
}
