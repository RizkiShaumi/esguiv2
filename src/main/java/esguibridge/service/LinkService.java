package esguibridge.service;

import com.google.gson.JsonObject;
import esguibridge.EsguiBridgePlugin;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class LinkService {

    private static final char[] CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RNG = new SecureRandom();

    public enum Status {
        PENDING("pending"),
        VERIFIED("verified"),
        EXPIRED("expired");

        private final String jsonValue;
        Status(String jsonValue) { this.jsonValue = jsonValue; }
        public String jsonValue() { return jsonValue; }
    }

    public static final class LinkSession {
        public final String code;
        public final String mcUsername;
        public final String pairToken;
        public final long expiresAtMs;
        public volatile Status status;
        public volatile Long verifiedAtMs;

        public LinkSession(String code, String mcUsername, String pairToken, long expiresAtMs) {
            this.code = code;
            this.mcUsername = mcUsername;
            this.pairToken = pairToken;
            this.expiresAtMs = expiresAtMs;
            this.status = Status.PENDING;
            this.verifiedAtMs = null;
        }
    }

    private final EsguiBridgePlugin plugin;
    private final int defaultTtlSeconds;
    private final int maxTtlSeconds;
    private final boolean caseInsensitiveUsername;
    private final boolean requireAuthPluginLogin;

    private final ConcurrentHashMap<String, LinkSession> sessionsByCode = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeCodeByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> verifiedUsers = new ConcurrentHashMap<>();

    public LinkService(
            EsguiBridgePlugin plugin,
            int defaultTtlSeconds,
            int maxTtlSeconds,
            boolean caseInsensitiveUsername,
            boolean requireAuthPluginLogin
    ) {
        this.plugin = plugin;
        this.defaultTtlSeconds = Math.max(30, defaultTtlSeconds);
        this.maxTtlSeconds = Math.max(this.defaultTtlSeconds, Math.min(600, maxTtlSeconds));
        this.caseInsensitiveUsername = caseInsensitiveUsername;
        this.requireAuthPluginLogin = requireAuthPluginLogin;
    }

    public int getDefaultTtlSeconds() {
        return defaultTtlSeconds;
    }

    public synchronized Reply requestLink(String mcUsername, int requestedTtl) {
        if (mcUsername == null || mcUsername.isBlank() || mcUsername.length() > 32) {
            throw new FailException(400, "invalid-request", "Invalid mcUsername.");
        }
        int ttl = requestedTtl <= 0 ? defaultTtlSeconds : Math.min(requestedTtl, maxTtlSeconds);

        String userKey = mcUsername.toLowerCase(Locale.ROOT);
        String oldCode = activeCodeByUser.remove(userKey);
        if (oldCode != null) {
            sessionsByCode.remove(oldCode);
        }

        String code = generateCode();
        byte[] tokenBytes = new byte[16];
        RNG.nextBytes(tokenBytes);
        String pairToken = JsonUtil.HEX.formatHex(tokenBytes);
        long expiresAtMs = System.currentTimeMillis() + (ttl * 1000L);

        LinkSession session = new LinkSession(code, mcUsername, pairToken, expiresAtMs);
        sessionsByCode.put(code, session);
        activeCodeByUser.put(userKey, code);

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("mcUsername", mcUsername);
        body.addProperty("code", code);
        body.addProperty("pairToken", pairToken);
        body.addProperty("command", "/mcbridge link " + code);
        body.addProperty("expiresAt", JsonUtil.isoOf(expiresAtMs));
        return Reply.ok(body);
    }

    public synchronized Reply pollLink(String codeRaw, String pairToken) {
        if (pairToken == null || pairToken.isBlank()) {
            throw new FailException(404, "link-not-found", "Pairing code not found.");
        }
        String code = codeRaw.toUpperCase(Locale.ROOT);
        LinkSession session = sessionsByCode.get(code);
        if (session == null) {
            throw new FailException(404, "link-not-found", "Pairing code not found.");
        }
        if (!constantTimeEquals(session.pairToken, pairToken.trim())) {
            throw new FailException(404, "link-not-found", "Pairing code not found.");
        }

        long now = System.currentTimeMillis();
        if (session.status == Status.PENDING && now >= session.expiresAtMs) {
            session.status = Status.EXPIRED;
        }

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("code", session.code);
        body.addProperty("mcUsername", session.mcUsername);
        body.addProperty("status", session.status.jsonValue());
        if (session.verifiedAtMs != null) {
            body.addProperty("verifiedAt", JsonUtil.isoOf(session.verifiedAtMs));
        } else {
            body.add("verifiedAt", com.google.gson.JsonNull.INSTANCE);
        }

        if (session.status == Status.VERIFIED) {
            // One-time consumption upon backend verification read
            sessionsByCode.remove(code);
            activeCodeByUser.remove(session.mcUsername.toLowerCase(Locale.ROOT), code);
        }
        return Reply.ok(body);
    }

    /**
     * Executed on main server thread when player runs /mcbridge link <code>.
     */
    public synchronized String verifyInGame(Player player, String codeRaw) {
        if (requireAuthPluginLogin && !isAuthenticatedInGame(player)) {
            return "§cKamu harus login terlebih dahulu sebelum melakukan verifikasi akun web!";
        }
        if (codeRaw == null || codeRaw.isBlank()) {
            return "§cGunakan: /mcbridge link <kode>";
        }
        String code = codeRaw.trim().toUpperCase(Locale.ROOT);
        LinkSession session = sessionsByCode.get(code);
        if (session == null) {
            return "§cKode verifikasi tidak ditemukan atau sudah kedaluwarsa.";
        }
        long now = System.currentTimeMillis();
        if (now >= session.expiresAtMs) {
            session.status = Status.EXPIRED;
            return "§cKode verifikasi sudah kedaluwarsa. Silakan buat ulang di web.";
        }
        if (session.status == Status.VERIFIED) {
            return "§cKode verifikasi ini sudah digunakan.";
        }

        String playerName = player.getName();
        boolean matches = caseInsensitiveUsername
                ? playerName.equalsIgnoreCase(session.mcUsername)
                : playerName.equals(session.mcUsername);
        if (!matches) {
            return "§cKode ini bukan untuk akun §e" + playerName + "§c.";
        }

        session.status = Status.VERIFIED;
        session.verifiedAtMs = now;
        verifiedUsers.put(playerName.toLowerCase(Locale.ROOT), now);
        return "§aAkun Minecraft §f" + playerName + " §aberhasil diverifikasi untuk web! Silakan kembali ke halaman web.";
    }

    public boolean isUserVerified(String mcUsername) {
        if (mcUsername == null) return false;
        return verifiedUsers.containsKey(mcUsername.toLowerCase(Locale.ROOT));
    }

    public void purgeExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, LinkSession>> it = sessionsByCode.entrySet().iterator();
        while (it.hasNext()) {
            LinkSession s = it.next().getValue();
            // Keep expired sessions briefly for polling, purge after +5 minutes
            if (now - s.expiresAtMs > 300_000L) {
                it.remove();
                activeCodeByUser.remove(s.mcUsername.toLowerCase(Locale.ROOT), s.code);
            }
        }
    }

    /**
     * Checks AuthMe, nLogin, or OpeNLogin authentication status via reflection if installed.
     */
    public boolean isAuthenticatedInGame(Player player) {
        // 1. AuthMe
        Plugin authMe = Bukkit.getPluginManager().getPlugin("AuthMe");
        if (authMe != null && authMe.isEnabled()) {
            try {
                Class<?> apiClass = Class.forName("fr.xephi.authme.api.v3.AuthMeApi");
                Object api = apiClass.getMethod("getInstance").invoke(null);
                Boolean authed = (Boolean) apiClass.getMethod("isAuthenticated", Player.class).invoke(api, player);
                return Boolean.TRUE.equals(authed);
            } catch (Throwable ignored) {
                return false;
            }
        }

        // 2. nLogin
        Plugin nLogin = Bukkit.getPluginManager().getPlugin("nLogin");
        if (nLogin != null && nLogin.isEnabled()) {
            try {
                Class<?> apiClass = Class.forName("com.nickuc.login.api.nLoginAPI");
                Object api = apiClass.getMethod("getApi").invoke(null);
                Boolean authed = (Boolean) apiClass.getMethod("isAuthenticated", UUID.class).invoke(api, player.getUniqueId());
                return Boolean.TRUE.equals(authed);
            } catch (Throwable ignored) {
                try {
                    Class<?> apiClass = Class.forName("com.nickuc.login.api.nLoginAPI");
                    Object api = apiClass.getMethod("getApi").invoke(null);
                    Boolean authed = (Boolean) apiClass.getMethod("isAuthenticated", String.class).invoke(api, player.getName());
                    return Boolean.TRUE.equals(authed);
                } catch (Throwable ignored2) {
                    return false;
                }
            }
        }

        // 3. OpeNLogin
        Plugin openLogin = Bukkit.getPluginManager().getPlugin("OpeNLogin");
        if (openLogin != null && openLogin.isEnabled()) {
            try {
                Class<?> bukkitClass = Class.forName("com.nickuc.openlogin.bukkit.OpenLoginBukkit");
                Object api = bukkitClass.getMethod("getApi").invoke(null);
                Boolean authed = (Boolean) api.getClass().getMethod("isAuthenticated", Player.class).invoke(api, player);
                return Boolean.TRUE.equals(authed);
            } catch (Throwable ignored) {
                return false;
            }
        }

        // No login plugin installed on server
        return true;
    }

    private String generateCode() {
        for (int attempt = 0; attempt < 20; attempt++) {
            char[] buf = new char[8];
            for (int i = 0; i < 8; i++) {
                buf[i] = CODE_CHARS[RNG.nextInt(CODE_CHARS.length)];
            }
            String code = new String(buf);
            if (!sessionsByCode.containsKey(code)) {
                return code;
            }
        }
        throw new IllegalStateException("Failed to generate unique pairing code.");
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
