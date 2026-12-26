package esguibridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import esguibridge.http.BridgeHttpServer;
import esguibridge.security.BridgeAuth;
import esguibridge.security.BridgeAuth.SignatureMode;
import esguibridge.service.JobsHook;
import esguibridge.service.LeaderboardService;
import esguibridge.service.LinkService;
import esguibridge.service.OrderService;
import esguibridge.service.QuestsHook;
import esguibridge.service.RiwayatService;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import io.papermc.paper.event.player.AsyncChatEvent;
import me.gypopo.economyshopgui.api.events.PostTransactionEvent;
import me.gypopo.economyshopgui.api.events.ShopItemsLoadEvent;
import me.gypopo.economyshopgui.util.Transaction;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Level;

public final class EsguiBridgePlugin extends JavaPlugin implements Listener {

    private record ChatMessage(long id, String timestamp, String sender, String message) {}

    private BridgeAuth auth;
    private BridgeHttpServer httpServer;
    private OrderService orderService;
    private LinkService linkService;
    private JobsHook jobsHook;
    private QuestsHook questsHook;
    private RiwayatService riwayatService;
    private LeaderboardService leaderboardService;

    private boolean chatRelayEnabled;
    private int chatRateLimitPerMin;
    private int chatMaxLength;
    private final AtomicLong chatSeq = new AtomicLong(0);
    private final ConcurrentLinkedDeque<ChatMessage> chatBuffer = new ConcurrentLinkedDeque<>();
    private int apiEventDepth = 0;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        FileConfiguration cfg = getConfig();

        int port = cfg.getInt("port", 0);
        if (port <= 0 || port > 65535) {
            getLogger().severe("port belum diisi, bridge tidak dinyalakan");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Map<String, String> keys = loadAndEnsureKeys(cfg);
        String sigModeRaw = cfg.getString("signature-mode", "v2").trim().toLowerCase(Locale.ROOT);
        SignatureMode sigMode = sigModeRaw.equals("hybrid") ? SignatureMode.HYBRID : SignatureMode.V2;

        this.auth = new BridgeAuth(keys, sigMode);
        if (!auth.hasKeys()) {
            getLogger().severe("secret minimal 32 karakter, bridge tidak dinyalakan");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.riwayatService = new RiwayatService(this, cfg.getInt("riwayat.max-entries-per-player", 2000));
        this.orderService = new OrderService(
                this,
                cfg.getInt("max-lines", 54),
                cfg.getInt("max-qty-per-line", 2304),
                cfg.getDouble("max-order-total", 10_000_000.0),
                cfg.getLong("order-retention-days", 90L),
                cfg.getLong("mailbox-retention-days", 90L),
                cfg.getBoolean("shop.include-hidden-sections", false)
        );
        try {
            riwayatService.init();
            orderService.initStorage();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Folder data gagal diinisialisasi", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.linkService = new LinkService(
                this,
                cfg.getInt("pairing.default-ttl-seconds", 300),
                cfg.getInt("pairing.max-ttl-seconds", 600),
                cfg.getBoolean("pairing.case-insensitive-username", false),
                cfg.getBoolean("pairing.require-auth-plugin-login", true)
        );
        this.jobsHook = new JobsHook(this);
        this.questsHook = new QuestsHook(this);
        this.leaderboardService = new LeaderboardService(this, orderService, jobsHook);

        this.chatRelayEnabled = cfg.getBoolean("chat-relay.enabled", false);
        this.chatRateLimitPerMin = cfg.getInt("chat-relay.rate-limit-per-minute", 10);
        this.chatMaxLength = cfg.getInt("chat-relay.max-length", 256);

        String bindHost = cfg.getString("bind", "0.0.0.0");
        boolean tlsEnabled = cfg.getBoolean("tls.enabled", true);
        Path certPath = resolveServerPath(cfg.getString("tls.cert-path", "ssl/cert.pem"));
        Path keyPath = resolveServerPath(cfg.getString("tls.key-path", "ssl/privkey.pem"));
        boolean allowInsecureHttp = cfg.getBoolean("tls.allow-insecure-http", false);
        boolean allowLocalHttp = cfg.getBoolean("tls.allow-local-http", true);
        Set<String> allowedIps = new HashSet<>(cfg.getStringList("allowed-ips"));
        Set<String> trustedProxies = new HashSet<>(cfg.getStringList("trusted-proxies"));
        int maxBodyBytes = cfg.getInt("max-body-bytes", 65536);
        long mainTimeoutMs = cfg.getLong("main-thread-timeout-ms", 5000L);

        this.httpServer = new BridgeHttpServer(
                this, auth, bindHost, port,
                tlsEnabled, certPath, keyPath,
                allowInsecureHttp, allowLocalHttp,
                allowedIps, trustedProxies,
                maxBodyBytes, mainTimeoutMs
        );
        if (!httpServer.start()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        PluginManager pm = getServer().getPluginManager();
        pm.registerEvents(this, this);
        registerEssentialsBalanceHook(pm);

        long refreshTicks = Math.max(10L, cfg.getLong("snapshot-refresh-seconds", 60L)) * 20L;
        getServer().getScheduler().runTaskLater(this, () -> {
            orderService.refreshShopSnapshotOnMainThread();
            leaderboardService.refreshBaltopOnMainThread();
        }, 40L);
        getServer().getScheduler().runTaskTimer(this, () -> {
            orderService.refreshShopSnapshotOnMainThread();
            leaderboardService.refreshBaltopOnMainThread();
        }, refreshTicks, refreshTicks);

        getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
            jobsHook.refreshPublicSnapshot();
            questsHook.refreshPublicSnapshot();
            auth.purgeExpired(System.currentTimeMillis());
            linkService.purgeExpired();
        }, 60L, refreshTicks);

        getLogger().info("EsguiBridge v" + getPluginMeta().getVersion() + " aktif (signature-mode=" + sigMode + ", tls=" + httpServer.isRunningTls() + ")");
    }

    @Override
    public void onDisable() {
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
    }

    public LinkService getLinkService() { return linkService; }
    public RiwayatService getRiwayatService() { return riwayatService; }
    public boolean isChatRelayEnabled() { return chatRelayEnabled; }
    public int getChatRateLimitPerMin() { return chatRateLimitPerMin; }

    public Reply handleHealth() {
        JsonObject caps = new JsonObject();
        boolean esguiReady = orderService.isReady();
        caps.addProperty("inventory", esguiReady);
        caps.addProperty("orders", esguiReady);
        caps.addProperty("link", true);
        caps.addProperty("playerJobs", jobsHook.isAvailable());
        caps.addProperty("playerQuests", jobsHook.isAvailable());
        caps.addProperty("playerRiwayat", true);
        caps.addProperty("shopCatalog", esguiReady);
        caps.addProperty("jobsCatalog", jobsHook.isAvailable());
        caps.addProperty("serverQuests", questsHook.isAvailable());
        caps.addProperty("leaderboard", orderService.getEconomy() != null || jobsHook.isAvailable());
        caps.addProperty("serverStatus", true);
        caps.addProperty("chatRelay", chatRelayEnabled);

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("apiVersion", 2);
        body.addProperty("serverVersion", Bukkit.getMinecraftVersion());
        body.addProperty("shopPlugin", "EconomyShopGUI");
        body.addProperty("supportsOfflineDelivery", true);
        body.add("capabilities", caps);
        return Reply.ok(body);
    }

    public Reply handlePlayerInfo(String mcUsername) {
        return orderService.getPlayerInfo(mcUsername);
    }

    public Reply handlePlayerInventory(String mcUsername) {
        return orderService.getPlayerInventory(mcUsername);
    }

    public Reply handleOrder(String idemKey, String bodyHash, JsonObject body, Function<Callable<Reply>, Reply> syncRunner) {
        return orderService.handleOrder(idemKey, bodyHash, body, syncRunner);
    }

    public Reply handlePlayerJobs(String mcUsername) {
        OfflinePlayer op = orderService.findPlayer(mcUsername);
        if (op == null) throw new FailException(404, "player-not-found", "Player has never joined.");
        return jobsHook.getPlayerJobs(op);
    }

    public Reply handlePlayerQuests(String mcUsername) {
        OfflinePlayer op = orderService.findPlayer(mcUsername);
        if (op == null) throw new FailException(404, "player-not-found", "Player has never joined.");
        return jobsHook.getPlayerQuests(op);
    }

    public Reply handlePlayerRiwayat(String mcUsername, String limit, String cursor, String since) {
        OfflinePlayer op = orderService.findPlayer(mcUsername);
        if (op == null) throw new FailException(404, "player-not-found", "Player has never joined.");
        return riwayatService.getPlayerRiwayat(op, limit, cursor, since);
    }

    public Reply handlePublicShop(String ifNoneMatch) {
        return orderService.getPublicShop(ifNoneMatch);
    }

    public Reply handlePublicJobs(String ifNoneMatch) {
        return jobsHook.getPublicJobs(ifNoneMatch);
    }

    public Reply handlePublicQuests(String ifNoneMatch) {
        return questsHook.getPublicQuests(ifNoneMatch);
    }

    public Reply handleLeaderboard(String type, String job, String limit) {
        return leaderboardService.getLeaderboard(type, job, limit);
    }

    public Reply handleServerStatus() {
        double[] tps = Bukkit.getTPS();
        double currentTps = tps.length > 0 ? Math.min(20.0, JsonUtil.round2Double(tps[0])) : 20.0;
        JsonArray players = new JsonArray();
        for (Player p : Bukkit.getOnlinePlayers()) {
            JsonObject po = new JsonObject();
            po.addProperty("name", p.getName());
            po.addProperty("ping", p.getPing());
            players.add(po);
        }
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("tps", currentTps);
        body.addProperty("onlineCount", players.size());
        body.addProperty("maxPlayers", Bukkit.getMaxPlayers());
        body.add("players", players);
        return Reply.ok(body);
    }

    public Reply handleGetChat(String sinceParam, String limitParam) {
        long sinceId = 0L;
        if (sinceParam != null && !sinceParam.isBlank()) {
            try { sinceId = Long.parseLong(sinceParam.trim()); }
            catch (NumberFormatException e) { throw new FailException(400, "invalid-request", "Invalid since id."); }
        }
        int limit = 50;
        if (limitParam != null && !limitParam.isBlank()) {
            try { limit = Math.max(1, Math.min(100, Integer.parseInt(limitParam.trim()))); }
            catch (NumberFormatException e) { throw new FailException(400, "invalid-request", "Invalid limit."); }
        }
        JsonArray arr = new JsonArray();
        for (ChatMessage cm : chatBuffer) {
            if (cm.id() > sinceId) {
                JsonObject o = new JsonObject();
                o.addProperty("id", cm.id());
                o.addProperty("timestamp", cm.timestamp());
                o.addProperty("sender", cm.sender());
                o.addProperty("message", cm.message());
                arr.add(o);
                if (arr.size() >= limit) break;
            }
        }
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.add("messages", arr);
        return Reply.ok(body);
    }

    public Reply handlePostChat(String mcUsername, String rawMessage) {
        if (!linkService.isUserVerified(mcUsername)) {
            throw new FailException(401, "invalid-signature", "Account must be paired via /mcbridge link first.");
        }
        String sanitized = rawMessage.replaceAll("[\\r\\n\\t\\p{Cntrl}]", "").trim();
        sanitized = sanitized.replaceAll("(?i)[&§](#[0-9a-f]{6}|[0-9a-fk-orx])", "");
        if (sanitized.isEmpty() || sanitized.startsWith("/") || sanitized.length() > chatMaxLength) {
            throw new FailException(400, "invalid-request", "Invalid chat message.");
        }
        Component line = Component.text("[Web] " + mcUsername + ": " + sanitized);
        Bukkit.broadcast(line);
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        return Reply.ok(body);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        orderService.recordJoin(p);
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            int pendingBefore = orderService.countPendingMailbox(p.getUniqueId());
            if (pendingBefore > 0) {
                int claimed = orderService.claimMailbox(p);
                int remaining = orderService.countPendingMailbox(p.getUniqueId());
                if (claimed > 0) {
                    p.sendMessage(Component.text("Kiriman toko web diterima: " + claimed + " barang.", NamedTextColor.GREEN));
                }
                if (remaining > 0) {
                    p.sendMessage(Component.text("Masih ada " + remaining + " barang kiriman. Kosongkan inventory lalu ketik /klaim", NamedTextColor.YELLOW));
                }
            }
        }, 20L);
    }

    @EventHandler
    public void onShopLoad(ShopItemsLoadEvent event) {
        getServer().getScheduler().runTaskLater(this, () -> orderService.refreshShopSnapshotOnMainThread(), 5L);
    }

    public void fireApiTransactionEvent(PostTransactionEvent event) {
        apiEventDepth++;
        try {
            Bukkit.getPluginManager().callEvent(event);
        } finally {
            apiEventDepth--;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEsguiTransaction(PostTransactionEvent event) {
        if (apiEventDepth > 0) {
            return;
        }
        if (event.getTransactionResult() != Transaction.Result.SUCCESS || event.getPlayer() == null) {
            return;
        }
        String typeStr = event.getTransactionType().name();
        boolean isBuy = typeStr.contains("BUY");
        String itemId = event.getShopItem() != null && event.getShopItem().getItemToGive() != null
                ? event.getShopItem().getItemToGive().getType().getKey().getKey()
                : "unknown";
        String itemName = event.getShopItem() != null
                ? JsonUtil.stripColors(OrderService.resolveDisplayName(event.getShopItem()))
                : itemId;
        if (itemName.isEmpty()) itemName = itemId;
        double signedAmount = isBuy ? -Math.abs(event.getPrice()) : Math.abs(event.getPrice());
        riwayatService.recordInGameShop(
                event.getPlayer().getUniqueId(),
                isBuy ? "buy" : "sell",
                itemId,
                itemName,
                event.getAmount(),
                signedAmount
        );
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!chatRelayEnabled) return;
        String plain = PlainTextComponentSerializer.plainText().serialize(event.message());
        long id = chatSeq.incrementAndGet();
        chatBuffer.addLast(new ChatMessage(id, JsonUtil.isoNow(), event.getPlayer().getName(), plain));
        while (chatBuffer.size() > 200) {
            chatBuffer.pollFirst();
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        if (cmd.equals("klaim")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Command ini hanya untuk pemain di dalam game.");
                return true;
            }
            int pending = orderService.countPendingMailbox(player.getUniqueId());
            if (pending == 0) {
                player.sendMessage(Component.text("Tidak ada barang kiriman yang menunggu di mailbox.", NamedTextColor.GRAY));
                return true;
            }
            int claimed = orderService.claimMailbox(player);
            int remaining = orderService.countPendingMailbox(player.getUniqueId());
            if (claimed < 0) {
                player.sendMessage(Component.text("Klaim gagal: data mailbox tidak dapat dibaca.", NamedTextColor.RED));
            } else {
                player.sendMessage(Component.text("KLAIM: " + claimed + " barang diambil, " + remaining + " tumpuk tersisa.", NamedTextColor.GREEN));
            }
            return true;
        }

        if (cmd.equals("mcbridge")) {
            if (args.length >= 2 && args[0].equalsIgnoreCase("link")) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage("Command /mcbridge link hanya untuk pemain in-game.");
                    return true;
                }
                String msg = linkService.verifyInGame(player, args[1]);
                player.sendMessage(msg);
                return true;
            }
            if (args.length >= 1 && args[0].equalsIgnoreCase("status") && sender.hasPermission("esguibridge.admin")) {
                sender.sendMessage("EsguiBridge v" + getPluginMeta().getVersion()
                        + " | TLS=" + (httpServer != null && httpServer.isRunningTls())
                        + " | Jobs=" + jobsHook.isAvailable()
                        + " | Quests=" + questsHook.isAvailable());
                return true;
            }
            sender.sendMessage("§eGunakan: /mcbridge link <kode>");
            return true;
        }
        return false;
    }

    private Map<String, String> loadAndEnsureKeys(FileConfiguration cfg) {
        Map<String, String> keys = new HashMap<>();
        String legacySecret = cfg.getString("secret", "");
        ConfigurationSection keysSec = cfg.getConfigurationSection("keys");
        if (keysSec != null) {
            Map<String, String> rawKeys = new HashMap<>();
            for (String keyId : keysSec.getKeys(false)) {
                String val = keysSec.getString(keyId, "");
                rawKeys.put(keyId, val);
                if (val != null && val.length() >= 32) {
                    keys.put(keyId, val);
                }
            }
            for (String shortId : BridgeAuth.findShortKeyIds(rawKeys)) {
                getLogger().warning(BridgeAuth.formatShortKeyWarning(shortId, rawKeys.get(shortId)));
            }
        }
        if (keys.isEmpty()) {
            if (legacySecret != null && legacySecret.length() >= 32) {
                keys.put("k1", legacySecret);
                cfg.set("keys.k1", legacySecret);
                saveConfig();
            } else if (legacySecret == null || legacySecret.isBlank()) {
                byte[] buf = new byte[32];
                new SecureRandom().nextBytes(buf);
                String gen = JsonUtil.HEX.formatHex(buf);
                cfg.set("secret", gen);
                cfg.set("keys.k1", gen);
                saveConfig();
                keys.put("k1", gen);
                getLogger().warning("Rahasia HMAC baru dibuat di plugins/EsguiBridge/config.yml (key-id: k1)");
            } else {
                getLogger().warning(BridgeAuth.formatShortKeyWarning("secret", legacySecret));
            }
        }
        return keys;
    }

    private Path resolveServerPath(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) return null;
        Path p = Path.of(pathStr);
        if (p.isAbsolute()) return p;
        return getServer().getWorldContainer().toPath().resolve(p).normalize();
    }

    @SuppressWarnings("unchecked")
    private void registerEssentialsBalanceHook(PluginManager pm) {
        if (!pm.isPluginEnabled("Essentials")) return;
        try {
            Class<? extends Event> eventClass = (Class<? extends Event>) Class.forName("net.ess3.api.events.UserBalanceUpdateEvent");
            pm.registerEvent(eventClass, this, EventPriority.MONITOR, (listener, event) -> {
                try {
                    Object cause = event.getClass().getMethod("getCause").invoke(event);
                    if (cause == null || !"COMMAND_PAY".equals(cause.toString())) return;
                    Player p = (Player) event.getClass().getMethod("getPlayer").invoke(event);
                    BigDecimalValue oldBal = new BigDecimalValue(event.getClass().getMethod("getOldBalance").invoke(event));
                    BigDecimalValue newBal = new BigDecimalValue(event.getClass().getMethod("getNewBalance").invoke(event));
                    double diff = newBal.val - oldBal.val;
                    if (Math.abs(diff) < 0.01) return;
                    String type = diff > 0 ? "transfer_in" : "transfer_out";
                    riwayatService.recordTransfer(p.getUniqueId(), type, diff, "Pemain");
                } catch (Throwable ignored) {
                }
            }, this, true);
        } catch (Throwable ignored) {
        }
    }

    private static final class BigDecimalValue {
        final double val;
        BigDecimalValue(Object o) {
            this.val = (o instanceof Number n) ? n.doubleValue() : 0.0;
        }
    }
}
