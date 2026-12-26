package esguibridge.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SignatureV2Test {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String TIMESTAMP = "1798280400";

    @Test
    void testVector1GetWithQuery() {
        String nonce = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
        String canonical = BridgeAuth.buildCanonicalRequest(
                "GET",
                "/bridge/player/.BedrockUser/riwayat",
                "since=2026-12-26T00:00:00Z&limit=50",
                TIMESTAMP,
                nonce,
                new byte[0]
        );
        String expectedCanonical = """
                GET
                /bridge/player/.BedrockUser/riwayat
                limit=50&since=2026-12-26T00%3A00%3A00Z
                1798280400
                a1b2c3d4e5f60718293a4b5c6d7e8f90
                e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855""";
        assertEquals(expectedCanonical, canonical);
        assertEquals(
                "94cc879096f37b8c4714006e8ca4d0aef3faf67d3390fab2b6cb812c4ab0a6bb",
                BridgeAuth.signHex(SECRET, canonical)
        );
    }

    @Test
    void testVector2PostWithJsonBody() {
        String nonce = "f0e1d2c3b4a5968778695a4b3c2d1e0f";
        byte[] rawBody = "{\"mcUsername\":\".BedrockUser\",\"ttlSeconds\":300}".getBytes(StandardCharsets.UTF_8);
        String canonical = BridgeAuth.buildCanonicalRequest(
                "POST",
                "/bridge/link/request",
                null,
                TIMESTAMP,
                nonce,
                rawBody
        );
        String expectedCanonical = """
                POST
                /bridge/link/request

                1798280400
                f0e1d2c3b4a5968778695a4b3c2d1e0f
                987249f5eaf52acfef7ea6b401f81124d9afea39913313e7c8a8fb27126ae078""";
        assertEquals(expectedCanonical, canonical);
        assertEquals(
                "7d2a111c277dfd2904383e65ed0ddc906f4cc30f72a37a521d00ce748701f999",
                BridgeAuth.signHex(SECRET, canonical)
        );
    }
}
