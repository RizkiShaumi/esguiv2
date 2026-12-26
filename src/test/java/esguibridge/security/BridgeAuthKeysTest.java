package esguibridge.security;

import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BridgeAuthKeysTest {

    @Test
    void detectsShortNonBlankKeyIdsWithoutAcceptingThem() {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put("k2", "too-short");
        raw.put("k1", "0123456789abcdef0123456789abcdef");
        raw.put("k3", "");
        raw.put("k4", "1234567890123456789012345678901"); // 31 chars

        assertEquals(List.of("k2", "k4"), BridgeAuth.findShortKeyIds(raw));
        BridgeAuth auth = new BridgeAuth(raw, BridgeAuth.SignatureMode.V2);
        assertTrue(auth.hasKeys());
    }

    @Test
    void returnsEmptyWhenAllKeysValidOrBlank() {
        Map<String, String> raw = Map.of(
                "k1", "0123456789abcdef0123456789abcdef",
                "k2", "   "
        );
        assertEquals(List.of(), BridgeAuth.findShortKeyIds(raw));
        assertFalse(new BridgeAuth(Map.of("k1", "short"), BridgeAuth.SignatureMode.V2).hasKeys());
    }

    @Test
    void formatsShortKeyWarningWithIdAndLengthWithoutSecret() {
        String msg = BridgeAuth.formatShortKeyWarning("k2", "too-short");
        assertEquals("Key 'k2' diabaikan: panjang 9 karakter (minimal 32).", msg);
        assertFalse(msg.contains("too-short"));
        assertEquals("Key 'secret' diabaikan: panjang 0 karakter (minimal 32).", BridgeAuth.formatShortKeyWarning("secret", null));
    }
}
