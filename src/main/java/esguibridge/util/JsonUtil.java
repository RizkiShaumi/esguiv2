package esguibridge.util;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;

public final class JsonUtil {

    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    public static final HexFormat HEX = HexFormat.of();
    public static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC);

    private JsonUtil() {}

    public record Reply(int code, JsonObject body, String etag, boolean noStore, Map<String, String> extraHeaders) {
        public static Reply ok(JsonObject body) {
            return new Reply(200, body, null, true, Map.of());
        }

        public static Reply okPublic(JsonObject body, String etag) {
            return new Reply(200, body, etag, false, Map.of());
        }

        public static Reply notModified(String etag) {
            return new Reply(304, null, etag, false, Map.of());
        }

        public static Reply fail(int code, String reason, String message) {
            return fail(code, reason, message, Map.of(), Map.of());
        }

        public static Reply fail(int code, String reason, String message, Map<String, Object> extra, Map<String, String> headers) {
            JsonObject obj = new JsonObject();
            obj.addProperty("ok", false);
            obj.addProperty("reason", reason);
            obj.addProperty("message", message);
            if (extra != null) {
                for (Map.Entry<String, Object> e : extra.entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof JsonElement je) {
                        obj.add(e.getKey(), je);
                    } else if (v instanceof Number n) {
                        obj.addProperty(e.getKey(), n);
                    } else if (v instanceof Boolean b) {
                        obj.addProperty(e.getKey(), b);
                    } else if (v != null) {
                        obj.addProperty(e.getKey(), v.toString());
                    }
                }
            }
            return new Reply(code, obj, null, true, headers == null ? Map.of() : headers);
        }
    }

    public static final class FailException extends RuntimeException {
        private final int code;
        private final String reason;
        private final Map<String, Object> extra;
        private final Map<String, String> headers;

        public FailException(int code, String reason, String message) {
            this(code, reason, message, Map.of(), Map.of());
        }

        public FailException(int code, String reason, String message, Map<String, Object> extra, Map<String, String> headers) {
            super(message);
            this.code = code;
            this.reason = reason;
            this.extra = extra == null ? Map.of() : extra;
            this.headers = headers == null ? Map.of() : headers;
        }

        public int code() { return code; }
        public String reason() { return reason; }
        public Map<String, Object> extra() { return extra; }
        public Map<String, String> headers() { return headers; }

        public Reply toReply() {
            return Reply.fail(code, reason, getMessage(), extra, headers);
        }
    }

    public static BigDecimal round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal round2(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    public static double round2Double(double value) {
        return round2(value).doubleValue();
    }

    public static String isoNow() {
        return ISO_UTC.format(Instant.now());
    }

    public static String isoOf(long epochMillis) {
        return ISO_UTC.format(Instant.ofEpochMilli(epochMillis));
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sha256Hex(String data) {
        return sha256Hex(data.getBytes(StandardCharsets.UTF_8));
    }

    public static JsonObject parseObject(String raw) {
        JsonElement el = JsonParser.parseString(raw);
        if (!el.isJsonObject()) {
            throw new FailException(400, "invalid-request", "Request body must be a JSON object.");
        }
        return el.getAsJsonObject();
    }

    public static String getStr(JsonObject obj, String key, boolean required) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            if (required) {
                throw new FailException(400, "invalid-request", "Missing field: " + key);
            }
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new FailException(400, "invalid-request", "Invalid string field: " + key);
        }
        String val = el.getAsString().trim();
        if (required && val.isEmpty()) {
            throw new FailException(400, "invalid-request", "Empty field: " + key);
        }
        return val;
    }

    public static boolean getBool(JsonObject obj, String key, boolean def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return def;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new FailException(400, "invalid-request", "Invalid boolean field: " + key);
        }
        return el.getAsBoolean();
    }

    public static int getInt(JsonObject obj, String key, int def, boolean required) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            if (required) {
                throw new FailException(400, "invalid-request", "Missing integer field: " + key);
            }
            return def;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new FailException(400, "invalid-request", "Invalid integer field: " + key);
        }
        try {
            return el.getAsInt();
        } catch (Exception e) {
            throw new FailException(400, "invalid-request", "Invalid integer field: " + key);
        }
    }

    public static double getDouble(JsonObject obj, String key, double def, boolean required) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            if (required) {
                throw new FailException(400, "invalid-request", "Missing numeric field: " + key);
            }
            return def;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new FailException(400, "invalid-request", "Invalid numeric field: " + key);
        }
        double val = el.getAsDouble();
        if (!Double.isFinite(val)) {
            throw new FailException(400, "invalid-request", "Non-finite numeric field: " + key);
        }
        return val;
    }

    public static JsonArray getArray(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonArray()) {
            throw new FailException(400, "invalid-request", "Missing array field: " + key);
        }
        return el.getAsJsonArray();
    }

    public static String stripColors(String input) {
        if (input == null) return "";
        return input
                .replaceAll("(?i)[&§](#[0-9a-f]{6}|[0-9a-fk-orx])", "")
                .replaceAll("<[^>]*>", "")
                .trim();
    }
}
