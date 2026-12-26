package esguibridge.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import esguibridge.EsguiBridgePlugin;
import esguibridge.security.BridgeAuth;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

public final class BridgeHttpServer {

    private final EsguiBridgePlugin plugin;
    private final BridgeAuth auth;
    private final String bindHost;
    private final int port;
    private final boolean tlsEnabled;
    private final Path certPath;
    private final Path keyPath;
    private final boolean allowInsecureHttp;
    private final boolean allowLocalHttp;
    private final Set<String> allowedIps;
    private final Set<String> trustedProxies;
    private final int maxBodyBytes;
    private final long mainThreadTimeoutMs;

    private HttpServer server;
    private ExecutorService pool;
    private boolean runningTls;

    public BridgeHttpServer(
            EsguiBridgePlugin plugin,
            BridgeAuth auth,
            String bindHost,
            int port,
            boolean tlsEnabled,
            Path certPath,
            Path keyPath,
            boolean allowInsecureHttp,
            boolean allowLocalHttp,
            Set<String> allowedIps,
            Set<String> trustedProxies,
            int maxBodyBytes,
            long mainThreadTimeoutMs
    ) {
        this.plugin = plugin;
        this.auth = auth;
        this.bindHost = bindHost;
        this.port = port;
        this.tlsEnabled = tlsEnabled;
        this.certPath = certPath;
        this.keyPath = keyPath;
        this.allowInsecureHttp = allowInsecureHttp;
        this.allowLocalHttp = allowLocalHttp;
        this.allowedIps = allowedIps;
        this.trustedProxies = trustedProxies;
        this.maxBodyBytes = maxBodyBytes;
        this.mainThreadTimeoutMs = mainThreadTimeoutMs;
    }

    public boolean start() {
        System.setProperty("sun.net.httpserver.maxReqTime", "10");
        System.setProperty("sun.net.httpserver.maxRspTime", "20");
        System.setProperty("jdk.httpserver.maxConnections", "64");

        InetSocketAddress addr = new InetSocketAddress(bindHost, port);
        try {
            if (tlsEnabled && certPath != null && keyPath != null && Files.isRegularFile(certPath) && Files.isRegularFile(keyPath)) {
                SSLContext sslContext = buildSslContext(certPath, keyPath);
                HttpsServer https = HttpsServer.create(addr, 64);
                https.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
                    @Override
                    public void configure(HttpsParameters params) {
                        SSLParameters sslParams = getSSLContext().getDefaultSSLParameters();
                        params.setSSLParameters(sslParams);
                    }
                });
                this.server = https;
                this.runningTls = true;
            } else {
                if (tlsEnabled) {
                    plugin.getLogger().warning("TLS aktif di config tetapi file cert/key tidak ditemukan (" + certPath + " / " + keyPath + ").");
                    if (!allowInsecureHttp && !allowLocalHttp) {
                        plugin.getLogger().severe("Menolak start HTTP plain karena tls.allow-insecure-http=false.");
                        return false;
                    }
                    plugin.getLogger().warning("Fallback ke HTTP sementara (sesuai allow-insecure-http/allow-local-http).");
                }
                this.server = HttpServer.create(addr, 64);
                this.runningTls = false;
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Port " + port + " gagal dibuka: " + e.getMessage(), e);
            return false;
        }

        this.pool = new ThreadPoolExecutor(
                4, 16, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(128),
                r -> {
                    Thread t = new Thread(r, "EsguiBridge-http");
                    t.setDaemon(true);
                    return t;
                }
        );
        server.setExecutor(pool);
        server.createContext("/", this::handle);
        server.start();
        plugin.getLogger().info("Bridge menyala di " + (runningTls ? "https://" : "http://") + bindHost + ":" + port);
        return true;
    }

    public void stop() {
        if (server != null) {
            server.stop(1);
            server = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    public boolean isRunningTls() {
        return runningTls;
    }

    private void handle(HttpExchange ex) {
        Reply reply;
        try {
            reply = route(ex);
        } catch (FailException fe) {
            reply = fe.toReply();
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Permintaan gagal", t);
            reply = Reply.fail(503, "service-unavailable", "Internal server error.");
        }

        try {
            sendReply(ex, reply);
        } catch (IOException ignored) {
        } finally {
            ex.close();
        }
    }

    private Reply route(HttpExchange ex) throws IOException {
        String remoteIp = resolveClientIp(ex);
        if (!allowedIps.isEmpty() && !allowedIps.contains(remoteIp)) {
            throw new FailException(401, "invalid-signature", "Source IP not allowed.");
        }

        boolean isTlsRequest = runningTls || isForwardedHttps(ex);
        if (!isTlsRequest) {
            boolean isLoopback = isLoopbackIp(remoteIp);
            if (!(allowInsecureHttp || (allowLocalHttp && isLoopback))) {
                throw new FailException(400, "invalid-request", "HTTPS is required.");
            }
        }

        String method = ex.getRequestMethod().toUpperCase(java.util.Locale.ROOT);
        if (!method.equals("GET") && !method.equals("POST")) {
            throw new FailException(405, "method-not-allowed", "Only GET and POST are supported.");
        }

        byte[] rawBody = readLimitedBody(ex.getRequestBody(), maxBodyBytes);
        String rawPath = ex.getRequestURI().getRawPath();
        String rawQuery = ex.getRequestURI().getRawQuery();
        Headers headers = ex.getRequestHeaders();

        if (method.equals("POST")) {
            String ct = headers.getFirst("Content-Type");
            if (ct == null || !ct.toLowerCase(java.util.Locale.ROOT).contains("application/json")) {
                throw new FailException(400, "invalid-request", "Content-Type application/json is required for POST.");
            }
        }

        String keyId = auth.authenticate(method, rawPath, rawQuery, headers, rawBody);

        if (rawPath.equals("/bridge/health")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            return plugin.handleHealth();
        }

        if (rawPath.equals("/bridge/shop")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            auth.checkRateLimit("pub:" + keyId, 10);
            return plugin.handlePublicShop(headers.getFirst("If-None-Match"));
        }

        if (rawPath.equals("/bridge/jobs")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            auth.checkRateLimit("pub:" + keyId, 10);
            return plugin.handlePublicJobs(headers.getFirst("If-None-Match"));
        }

        if (rawPath.equals("/bridge/quests")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            auth.checkRateLimit("pub:" + keyId, 10);
            return plugin.handlePublicQuests(headers.getFirst("If-None-Match"));
        }

        if (rawPath.equals("/bridge/leaderboard")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            auth.checkRateLimit("pub:" + keyId, 10);
            Map<String, String> q = parseQuery(rawQuery);
            return plugin.handleLeaderboard(q.get("type"), q.get("job"), q.get("limit"));
        }

        if (rawPath.equals("/bridge/server/status")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            auth.checkRateLimit("pub:" + keyId, 10);
            return runOnMainThread(plugin::handleServerStatus);
        }

        if (rawPath.equals("/bridge/orders")) {
            if (!method.equals("POST")) throw new FailException(405, "method-not-allowed", "POST required.");
            String idemKey = requireIdempotencyKey(headers);
            String bodyHash = JsonUtil.sha256Hex(rawBody);
            Reply cached = auth.checkIdempotency("orders:" + idemKey, bodyHash);
            if (cached != null) return cached;

            JsonObject body = JsonUtil.parseObject(new String(rawBody, StandardCharsets.UTF_8));
            Reply result = plugin.handleOrder(idemKey, bodyHash, body, this::runOnMainThread);
            if (result.code() == 200) {
                auth.storeIdempotency("orders:" + idemKey, bodyHash, result.code(), result.body(), TimeUnit.HOURS.toMillis(24));
            }
            return result;
        }

        if (rawPath.equals("/bridge/link/request")) {
            if (!method.equals("POST")) throw new FailException(405, "method-not-allowed", "POST required.");
            String idemKey = requireIdempotencyKey(headers);
            String bodyHash = JsonUtil.sha256Hex(rawBody);
            Reply cached = auth.checkIdempotency("link:" + idemKey, bodyHash);
            if (cached != null) return cached;

            JsonObject body = JsonUtil.parseObject(new String(rawBody, StandardCharsets.UTF_8));
            String mcUsername = JsonUtil.getStr(body, "mcUsername", true);
            auth.checkRateLimit("linkreq:key:" + keyId, 30);
            auth.checkRateLimit("linkreq:user:" + mcUsername.toLowerCase(java.util.Locale.ROOT), 3);
            int ttl = JsonUtil.getInt(body, "ttlSeconds", plugin.getLinkService().getDefaultTtlSeconds(), false);

            Reply result = plugin.getLinkService().requestLink(mcUsername, ttl);
            auth.storeIdempotency("link:" + idemKey, bodyHash, result.code(), result.body(), TimeUnit.MINUTES.toMillis(10));
            return result;
        }

        if (rawPath.startsWith("/bridge/link/")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            String code = BridgeAuth.percentDecode(rawPath.substring("/bridge/link/".length()));
            if (code.isEmpty() || code.contains("/")) {
                throw new FailException(404, "link-not-found", "Invalid pairing code.");
            }
            auth.checkRateLimit("linkpoll:key:" + keyId, 120);
            auth.checkRateLimit("linkpoll:code:" + code.toUpperCase(java.util.Locale.ROOT), 30);
            String pairToken = headers.getFirst("X-Bridge-Pair-Token");
            return plugin.getLinkService().pollLink(code, pairToken);
        }

        if (rawPath.startsWith("/bridge/player/")) {
            if (!method.equals("GET")) throw new FailException(405, "method-not-allowed", "GET required.");
            String tail = rawPath.substring("/bridge/player/".length());
            int slash = tail.indexOf('/');
            String encodedUser = slash >= 0 ? tail.substring(0, slash) : tail;
            String sub = slash >= 0 ? tail.substring(slash) : "";
            String mcUsername = BridgeAuth.percentDecode(encodedUser);
            validateUsername(mcUsername);
            auth.checkRateLimit("player:" + mcUsername.toLowerCase(java.util.Locale.ROOT), 60);

            if (sub.isEmpty()) {
                return runOnMainThread(() -> plugin.handlePlayerInfo(mcUsername));
            } else if (sub.equals("/inventory")) {
                return runOnMainThread(() -> plugin.handlePlayerInventory(mcUsername));
            } else if (sub.equals("/jobs")) {
                return plugin.handlePlayerJobs(mcUsername);
            } else if (sub.equals("/quests")) {
                return plugin.handlePlayerQuests(mcUsername);
            } else if (sub.equals("/riwayat")) {
                Map<String, String> q = parseQuery(rawQuery);
                return plugin.handlePlayerRiwayat(mcUsername, q.get("limit"), q.get("cursor"), q.get("since"));
            }
            throw new FailException(404, "not-found", "Unknown player endpoint.");
        }

        if (rawPath.equals("/bridge/chat")) {
            return handleChatRoute(method, rawQuery, headers, rawBody, keyId);
        }

        throw new FailException(404, "not-found", "Unknown bridge route.");
    }

    private Reply handleChatRoute(String method, String rawQuery, Headers headers, byte[] rawBody, String keyId) {
        if (!plugin.isChatRelayEnabled()) {
            throw new FailException(404, "not-found", "Chat relay is disabled.");
        }
        if (method.equals("GET")) {
            auth.checkRateLimit("chat:get:" + keyId, 60);
            Map<String, String> q = parseQuery(rawQuery);
            return plugin.handleGetChat(q.get("since"), q.get("limit"));
        }
        if (method.equals("POST")) {
            JsonObject body = JsonUtil.parseObject(new String(rawBody, StandardCharsets.UTF_8));
            String mcUsername = JsonUtil.getStr(body, "mcUsername", true);
            String message = JsonUtil.getStr(body, "message", true);
            auth.checkRateLimit("chat:post:" + mcUsername.toLowerCase(java.util.Locale.ROOT), plugin.getChatRateLimitPerMin());
            return runOnMainThread(() -> plugin.handlePostChat(mcUsername, message));
        }
        throw new FailException(405, "method-not-allowed", "GET or POST required.");
    }

    public Reply runOnMainThread(Callable<Reply> task) {
        if (plugin.getServer().isPrimaryThread()) {
            try {
                return task.call();
            } catch (FailException fe) {
                throw fe;
            } catch (Exception e) {
                throw new FailException(503, "service-unavailable", e.getMessage());
            }
        }
        CompletableFuture<Reply> future = new CompletableFuture<>();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            throw new FailException(504, "request-timeout", "Main server thread execution timed out.");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof FailException fe) throw fe;
            throw new FailException(503, "service-unavailable", cause == null ? "Execution error." : cause.getMessage());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new FailException(503, "service-unavailable", "Interrupted.");
        }
    }

    private void sendReply(HttpExchange ex, Reply reply) throws IOException {
        Headers resp = ex.getResponseHeaders();
        if (reply.noStore()) {
            resp.set("Cache-Control", "no-store");
        }
        if (reply.etag() != null) {
            resp.set("ETag", reply.etag());
        }
        for (Map.Entry<String, String> h : reply.extraHeaders().entrySet()) {
            resp.set(h.getKey(), h.getValue());
        }

        if (reply.code() == 304) {
            ex.sendResponseHeaders(304, -1);
            return;
        }

        resp.set("Content-Type", "application/json; charset=utf-8");
        byte[] payload = JsonUtil.GSON.toJson(reply.body()).getBytes(StandardCharsets.UTF_8);

        String acceptEnc = ex.getRequestHeaders().getFirst("Accept-Encoding");
        boolean wantsGzip = acceptEnc != null && acceptEnc.toLowerCase(java.util.Locale.ROOT).contains("gzip");
        if (wantsGzip && payload.length > 1024) {
            ByteArrayOutputStream gzOut = new ByteArrayOutputStream(payload.length / 2);
            try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
                gzip.write(payload);
            }
            payload = gzOut.toByteArray();
            resp.set("Content-Encoding", "gzip");
            resp.set("Vary", "Accept-Encoding");
        }

        ex.sendResponseHeaders(reply.code(), payload.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(payload);
        }
    }

    private String resolveClientIp(HttpExchange ex) {
        String socketIp = ex.getRemoteAddress().getAddress().getHostAddress();
        if (!trustedProxies.isEmpty() && trustedProxies.contains(socketIp)) {
            String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma >= 0 ? xff.substring(0, comma) : xff).trim();
            }
        }
        return socketIp;
    }

    private boolean isForwardedHttps(HttpExchange ex) {
        String socketIp = ex.getRemoteAddress().getAddress().getHostAddress();
        if (trustedProxies.isEmpty() || !trustedProxies.contains(socketIp)) {
            return false;
        }
        String proto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
        return proto != null && proto.equalsIgnoreCase("https");
    }

    private static boolean isLoopbackIp(String ip) {
        try {
            return InetAddress.getByName(ip).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] readLimitedBody(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new FailException(400, "invalid-request", "Request body exceeds max limit of " + maxBytes + " bytes.");
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static String requireIdempotencyKey(Headers headers) {
        String k = headers.getFirst("Idempotency-Key");
        if (k == null || k.isBlank() || k.length() > 128) {
            throw new FailException(400, "invalid-request", "Missing or invalid Idempotency-Key header.");
        }
        return k.trim();
    }

    private static void validateUsername(String mcUsername) {
        if (mcUsername == null || mcUsername.isEmpty() || mcUsername.length() > 32
                || mcUsername.contains("/") || mcUsername.contains("..") || mcUsername.contains(" ")) {
            throw new FailException(400, "invalid-request", "Invalid player name.");
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new java.util.HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return map;
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String k = BridgeAuth.percentDecode(eq >= 0 ? part.substring(0, eq) : part);
            String v = BridgeAuth.percentDecode(eq >= 0 ? part.substring(eq + 1) : "");
            map.put(k, v);
        }
        return map;
    }

    private static SSLContext buildSslContext(Path certPath, Path keyPath) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs;
        try (InputStream in = Files.newInputStream(certPath)) {
            certs = cf.generateCertificates(in);
        }
        if (certs.isEmpty()) {
            throw new IllegalStateException("No X.509 certificates found in " + certPath);
        }

        String keyPem = Files.readString(keyPath, StandardCharsets.UTF_8);
        PrivateKey privateKey = parsePrivateKeyPem(keyPem);

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        char[] emptyPass = new char[0];
        ks.setKeyEntry("bridge", privateKey, emptyPass, certs.toArray(new Certificate[0]));

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, emptyPass);

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static PrivateKey parsePrivateKeyPem(String pem) throws Exception {
        Pattern p = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
        Matcher m = p.matcher(pem);
        if (!m.find()) {
            throw new IllegalArgumentException("Invalid PEM private key format.");
        }
        String type = m.group(1).trim();
        String base64 = m.group(2).replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(base64);

        byte[] pkcs8 = switch (type) {
            case "PRIVATE KEY" -> der;
            case "RSA PRIVATE KEY" -> wrapPkcs1RsaInPkcs8(der);
            default -> throw new IllegalArgumentException("Unsupported private key PEM type: " + type + " (expected PKCS#8 PRIVATE KEY or RSA PRIVATE KEY)");
        };

        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(pkcs8);
        for (String alg : List.of("RSA", "EC", "Ed25519")) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (Exception ignored) {
            }
        }
        throw new IllegalArgumentException("Unsupported private key algorithm in PEM.");
    }

    private static byte[] wrapPkcs1RsaInPkcs8(byte[] pkcs1) {
        // ASN.1 Sequence: Version(0), AlgId(rsaEncryption + NULL), OctetString(pkcs1)
        byte[] algId = new byte[]{
                0x30, 0x0d,
                0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
                0x05, 0x00
        };
        byte[] version = new byte[]{0x02, 0x01, 0x00};
        byte[] octetHeader = encodeDerLength(0x04, pkcs1.length);
        int innerLen = version.length + algId.length + octetHeader.length + pkcs1.length;
        byte[] seqHeader = encodeDerLength(0x30, innerLen);

        byte[] out = new byte[seqHeader.length + innerLen];
        int pos = 0;
        System.arraycopy(seqHeader, 0, out, pos, seqHeader.length); pos += seqHeader.length;
        System.arraycopy(version, 0, out, pos, version.length); pos += version.length;
        System.arraycopy(algId, 0, out, pos, algId.length); pos += algId.length;
        System.arraycopy(octetHeader, 0, out, pos, octetHeader.length); pos += octetHeader.length;
        System.arraycopy(pkcs1, 0, out, pos, pkcs1.length);
        return out;
    }

    private static byte[] encodeDerLength(int tag, int len) {
        if (len < 128) {
            return new byte[]{(byte) tag, (byte) len};
        }
        List<Byte> bytes = new ArrayList<>();
        int v = len;
        while (v > 0) {
            bytes.add(0, (byte) (v & 0xFF));
            v >>>= 8;
        }
        byte[] res = new byte[2 + bytes.size()];
        res[0] = (byte) tag;
        res[1] = (byte) (0x80 | bytes.size());
        for (int i = 0; i < bytes.size(); i++) {
            res[2 + i] = bytes.get(i);
        }
        return res;
    }
}
