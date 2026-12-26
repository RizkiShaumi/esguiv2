package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import esguibridge.EsguiBridgePlugin;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import me.gypopo.economyshopgui.api.EconomyShopGUIHook;
import me.gypopo.economyshopgui.api.events.PostTransactionEvent;
import me.gypopo.economyshopgui.objects.ShopItem;
import me.gypopo.economyshopgui.objects.shops.ShopSection;
import me.gypopo.economyshopgui.util.EconomyType;
import me.gypopo.economyshopgui.util.Transaction;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class OrderService {

    public record OrderLine(String id, ShopItem shopItem, int qty, double unitPrice, BigDecimal subtotal) {}

    public record ShopSnapshot(JsonObject payload, String etag, long capturedAtMs) {}

    record SectionMeta(String label, String iconId, boolean hidden, boolean subSection) {}

    private final EsguiBridgePlugin plugin;
    private final Path ordersDir;
    private final Path mailboxDir;
    private final Path auditLogPath;
    private final int maxLines;
    private final int maxQtyPerLine;
    private final BigDecimal maxOrderTotal;
    private final long orderRetentionDays;
    private final long mailboxRetentionDays;
    private final boolean includeHiddenSections;

    private final ConcurrentHashMap<String, UUID> knownNames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> nameLastSeen = new ConcurrentHashMap<>();
    private volatile ShopSnapshot cachedShopSnapshot;
    private volatile Map<String, String> shopPathToRawPath = Map.of();

    public OrderService(
            EsguiBridgePlugin plugin,
            int maxLines,
            int maxQtyPerLine,
            double maxOrderTotal,
            long orderRetentionDays,
            long mailboxRetentionDays
    ) {
        this(plugin, maxLines, maxQtyPerLine, maxOrderTotal, orderRetentionDays, mailboxRetentionDays, false);
    }

    public OrderService(
            EsguiBridgePlugin plugin,
            int maxLines,
            int maxQtyPerLine,
            double maxOrderTotal,
            long orderRetentionDays,
            long mailboxRetentionDays,
            boolean includeHiddenSections
    ) {
        this.plugin = plugin;
        Path dataDir = plugin.getDataFolder().toPath();
        this.ordersDir = dataDir.resolve("orders");
        this.mailboxDir = dataDir.resolve("mailbox");
        this.auditLogPath = dataDir.resolve("audit.log");
        this.maxLines = Math.max(1, maxLines);
        this.maxQtyPerLine = Math.max(1, maxQtyPerLine);
        this.maxOrderTotal = BigDecimal.valueOf(Math.max(1.0, maxOrderTotal)).setScale(2, RoundingMode.HALF_UP);
        this.orderRetentionDays = Math.max(1, orderRetentionDays);
        this.mailboxRetentionDays = Math.max(1, mailboxRetentionDays);
        this.includeHiddenSections = includeHiddenSections;
    }

    public void initStorage() throws IOException {
        Files.createDirectories(ordersDir);
        Files.createDirectories(mailboxDir);
        indexKnownPlayers();
        cleanOldFiles();
    }

    public void indexKnownPlayers() {
        for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
            String name = op.getName();
            if (name != null && !name.isBlank()) {
                long seen = op.getLastSeen();
                long prev = nameLastSeen.getOrDefault(name, -1L);
                if (seen >= prev) {
                    nameLastSeen.put(name, seen);
                    knownNames.put(name, op.getUniqueId());
                }
            }
        }
    }

    public void recordJoin(Player player) {
        knownNames.put(player.getName(), player.getUniqueId());
        nameLastSeen.put(player.getName(), System.currentTimeMillis());
    }

    public void cleanOldFiles() {
        long now = System.currentTimeMillis();
        long orderMaxAgeMs = TimeUnit.DAYS.toMillis(orderRetentionDays);
        try (Stream<Path> s = Files.list(ordersDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p)) continue;
                long mod = Files.getLastModifiedTime(p).toMillis();
                if (now - mod > orderMaxAgeMs) {
                    String content = Files.readString(p, StandardCharsets.UTF_8);
                    if (!content.contains("\"state\":\"pending\"")) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        } catch (IOException ignored) {
        }

        long mailMaxAgeMs = TimeUnit.DAYS.toMillis(mailboxRetentionDays);
        try (Stream<Path> s = Files.list(mailboxDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p)) continue;
                long mod = Files.getLastModifiedTime(p).toMillis();
                if (now - mod > mailMaxAgeMs) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException ignored) {
        }
    }

    public Economy getEconomy() {
        RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        return rsp == null ? null : rsp.getProvider();
    }

    public boolean isReady() {
        return Bukkit.getPluginManager().isPluginEnabled("EconomyShopGUI") && getEconomy() != null;
    }

    public OfflinePlayer findPlayer(String mcUsername) {
        Player exact = Bukkit.getPlayerExact(mcUsername);
        if (exact != null) return exact;

        UUID knownUuid = knownNames.get(mcUsername);
        if (knownUuid != null) {
            OfflinePlayer op = Bukkit.getOfflinePlayer(knownUuid);
            if (op.hasPlayedBefore() || op.isOnline()) return op;
        }

        for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
            if (mcUsername.equals(op.getName()) && (op.hasPlayedBefore() || op.isOnline())) {
                knownNames.put(mcUsername, op.getUniqueId());
                return op;
            }
        }
        return null;
    }

    public Reply getPlayerInfo(String mcUsername) {
        Economy eco = requireEconomy();
        OfflinePlayer op = requirePlayer(mcUsername);
        Player online = op.getPlayer();

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("mcUsername", op.getName() != null ? op.getName() : mcUsername);
        body.addProperty("online", online != null);
        body.addProperty("balance", JsonUtil.round2(eco.getBalance(op)));
        if (online != null) {
            int free = 0;
            for (ItemStack stack : online.getInventory().getStorageContents()) {
                if (stack == null || stack.isEmpty()) free++;
            }
            body.addProperty("freeSlots", free);
        }
        return Reply.ok(body);
    }

    public Reply getPlayerInventory(String mcUsername) {
        Economy eco = requireEconomy();
        OfflinePlayer op = requirePlayer(mcUsername);
        Player online = op.getPlayer();
        if (online == null) {
            throw new FailException(409, "player-offline", "Player must be online to inspect inventory.");
        }

        ItemStack[] contents = online.getInventory().getStorageContents();
        JsonArray items = new JsonArray();
        int free = 0;
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack st = contents[slot];
            if (st == null || st.isEmpty()) {
                free++;
                continue;
            }
            items.add(serializeInventoryItem(slot, st));
        }

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("mcUsername", online.getName());
        body.addProperty("online", true);
        body.addProperty("balance", JsonUtil.round2(eco.getBalance(op)));
        body.addProperty("freeSlots", free);
        body.add("items", items);
        return Reply.ok(body);
    }

    public void refreshShopSnapshotOnMainThread() {
        if (!Bukkit.getPluginManager().isPluginEnabled("EconomyShopGUI")) {
            return;
        }
        try {
            Map<String, ShopSection> sectionsMap = EconomyShopGUIHook.getSections();
            if (sectionsMap == null) return;

            Path sectionsDir = plugin.getDataFolder().toPath().resolveSibling("EconomyShopGUI").resolve("sections");
            Map<String, SectionMeta> sectionMeta = loadSectionMetaFromYaml(sectionsDir, plugin.getLogger());
            JsonArray sectionsArr = new JsonArray();
            JsonArray itemsArr = new JsonArray();
            Set<String> seenSections = new HashSet<>();
            Set<String> seenRawKeys = new HashSet<>();
            Set<String> usedPaths = new HashSet<>();
            Map<String, String> nextPathMap = new HashMap<>();

            for (Map.Entry<String, ShopSection> entry : sectionsMap.entrySet()) {
                String secKey = entry.getKey();
                ShopSection section = entry.getValue();
                if (section == null || !seenSections.add(secKey.toLowerCase(Locale.ROOT))) continue;

                SectionMeta meta = sectionMeta.get(secKey.toLowerCase(Locale.ROOT));
                boolean isSubSection = section.isSubSection() || (meta != null && meta.subSection());
                boolean hidden = isHiddenSection(secKey, section.isHidden(), meta != null && meta.hidden(), isSubSection);
                if (!includeHiddenSections && hidden) {
                    continue;
                }

                String firstItemMaterial = null;
                Collection<ShopItem> shopItems = section.getShopItems();
                if (shopItems != null) {
                    for (ShopItem si : shopItems) {
                        if (si == null || si.hasItemError() || si.isDisplayItem() || si.isHidden()) continue;
                        if (si.getEcoType() == null || si.getEcoType().getType() != EconomyType.VAULT) continue;

                        ItemStack sample = si.getItemToGive();
                        if (sample == null || sample.getType().isAir()) continue;

                        String rawItemPath = si.getItemPath();
                        String uniquePath = resolveUniqueShopPath(secKey, rawItemPath, seenRawKeys, usedPaths);
                        if (uniquePath == null) continue;

                        String itemId = sample.getType().getKey().getKey();
                        if (firstItemMaterial == null && itemId != null && !itemId.isBlank() && !"air".equalsIgnoreCase(itemId)) {
                            firstItemMaterial = itemId;
                        }
                        if (rawItemPath != null && !rawItemPath.isBlank()) {
                            nextPathMap.put(uniquePath.toLowerCase(Locale.ROOT), rawItemPath);
                        }

                        int bundleCount = Math.max(1, sample.getAmount());
                        double rawBuyTotal = getBaseBuyPrice(si, sample);
                        double rawSellTotal = getBaseSellPrice(si, sample);
                        boolean buyable = rawBuyTotal > 0.0;
                        boolean sellable = rawSellTotal > 0.0;

                        JsonObject itemObj = new JsonObject();
                        itemObj.addProperty("path", uniquePath);
                        itemObj.addProperty("id", itemId);
                        itemObj.addProperty("displayName", resolveDisplayName(si, sample));
                        itemObj.addProperty("count", bundleCount);
                        itemObj.addProperty("buyable", buyable);
                        itemObj.addProperty("sellable", sellable);
                        if (buyable) {
                            double unit = JsonUtil.round2Double(rawBuyTotal / bundleCount);
                            itemObj.addProperty("buyUnit", unit);
                            itemObj.addProperty("buyTotal", JsonUtil.round2Double(unit * bundleCount));
                        } else {
                            itemObj.add("buyUnit", JsonNull.INSTANCE);
                            itemObj.add("buyTotal", JsonNull.INSTANCE);
                        }
                        if (sellable) {
                            double unit = JsonUtil.round2Double(rawSellTotal / bundleCount);
                            itemObj.addProperty("sellUnit", unit);
                            itemObj.addProperty("sellTotal", JsonUtil.round2Double(unit * bundleCount));
                        } else {
                            itemObj.add("sellUnit", JsonNull.INSTANCE);
                            itemObj.add("sellTotal", JsonNull.INSTANCE);
                        }
                        itemObj.add("enchants", serializeEnchants(sample));
                        itemsArr.add(itemObj);
                    }
                }

                JsonObject secObj = new JsonObject();
                secObj.addProperty("key", secKey);
                secObj.addProperty("label", meta != null && meta.label() != null && !meta.label().isBlank() ? meta.label() : prettifyId(secKey));
                secObj.addProperty("iconId", resolveSectionIconId(meta, firstItemMaterial));
                secObj.addProperty("hidden", hidden);
                sectionsArr.add(secObj);
            }

            JsonObject payload = new JsonObject();
            payload.addProperty("ok", true);
            long now = System.currentTimeMillis();
            payload.addProperty("capturedAt", JsonUtil.isoOf(now));
            payload.add("sections", sectionsArr);
            payload.add("items", itemsArr);

            // Stable hash for ETag excluding capturedAt so unchanged shops return 304
            JsonObject hashBase = new JsonObject();
            hashBase.add("sections", sectionsArr);
            hashBase.add("items", itemsArr);
            String etag = "\"" + JsonUtil.sha256Hex(JsonUtil.GSON.toJson(hashBase)).substring(0, 24) + "\"";
            this.shopPathToRawPath = Map.copyOf(nextPathMap);
            this.cachedShopSnapshot = new ShopSnapshot(payload, etag, now);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Gagal memperbarui snapshot katalog shop", t);
        }
    }

    public Reply getPublicShop(String ifNoneMatch) {
        ShopSnapshot snap = this.cachedShopSnapshot;
        if (snap == null) {
            throw new FailException(503, "service-unavailable", "Shop catalog snapshot is not ready yet.");
        }
        if (ifNoneMatch != null && ifNoneMatch.trim().equals(snap.etag())) {
            return Reply.notModified(snap.etag());
        }
        return Reply.okPublic(snap.payload(), snap.etag());
    }

    public Reply handleOrder(String idemKey, String bodyHash, JsonObject req, Function<Callable<Reply>, Reply> syncRunner) {
        String orderId = JsonUtil.getStr(req, "orderId", true);
        String mcUsername = JsonUtil.getStr(req, "mcUsername", true);
        String side = JsonUtil.getStr(req, "side", true).toLowerCase(Locale.ROOT);
        if (!side.equals("buy") && !side.equals("sell")) {
            throw new FailException(400, "invalid-order", "Field side must be 'buy' or 'sell'.");
        }
        boolean isBuy = side.equals("buy");
        double maxSlippagePct = JsonUtil.getDouble(req, "maxSlippagePct", 1.0, false);
        if (maxSlippagePct < 0.0 || maxSlippagePct > 100.0) {
            throw new FailException(400, "invalid-order", "Invalid field: maxSlippagePct");
        }
        boolean deliverIfOffline = JsonUtil.getBool(req, "deliverIfOffline", false);
        JsonArray itemsJson = JsonUtil.getArray(req, "items");
        if (itemsJson.isEmpty()) {
            throw new FailException(400, "invalid-order", "Order has no items.");
        }
        if (itemsJson.size() > maxLines) {
            throw new FailException(400, "invalid-order", "Too many order lines.");
        }

        // Check persistent v1 idempotency files (k-<hash>.json / o-<hash>.json)
        Path keyFile = ordersDir.resolve("k-" + JsonUtil.sha256Hex(idemKey) + ".json");
        Path ordFile = ordersDir.resolve("o-" + JsonUtil.sha256Hex(orderId) + ".json");
        Reply existingPersistent = checkPersistentOrderFile(keyFile, bodyHash);
        if (existingPersistent != null) return existingPersistent;
        existingPersistent = checkPersistentOrderFile(ordFile, bodyHash);
        if (existingPersistent != null) return existingPersistent;

        return syncRunner.apply(() -> executeOrderOnMainThread(
                orderId, mcUsername, side, isBuy, maxSlippagePct, deliverIfOffline, itemsJson, bodyHash, keyFile, ordFile
        ));
    }

    private Reply executeOrderOnMainThread(
            String orderId,
            String mcUsername,
            String side,
            boolean isBuy,
            double maxSlippagePct,
            boolean deliverIfOffline,
            JsonArray itemsJson,
            String bodyHash,
            Path keyFile,
            Path ordFile
    ) {
        Economy eco = requireEconomy();
        OfflinePlayer op = requirePlayer(mcUsername);
        Player online = op.getPlayer();

        if (!isBuy && online == null) {
            throw new FailException(409, "player-offline", "Selling requires the player to be online.");
        }
        if (isBuy && online == null && !deliverIfOffline) {
            throw new FailException(409, "player-offline", "Player is offline and offline delivery is disabled.");
        }
        if (online != null && online.getGameMode() != GameMode.SURVIVAL && online.getGameMode() != GameMode.ADVENTURE) {
            throw new FailException(400, "invalid-order", "Trading is not allowed in this game mode.");
        }

        List<OrderLine> lines = new ArrayList<>(itemsJson.size());
        BigDecimal total = BigDecimal.ZERO;
        JsonArray liveItemsPreview = new JsonArray();
        boolean slippageExceeded = false;

        for (JsonElement el : itemsJson) {
            if (!el.isJsonObject()) {
                throw new FailException(400, "invalid-order", "Invalid order line.");
            }
            JsonObject lineObj = el.getAsJsonObject();
            int qty = JsonUtil.getInt(lineObj, "qty", 0, true);
            if (qty < 1 || qty > maxQtyPerLine) {
                throw new FailException(400, "invalid-order", "qty must be a whole number from 1 to " + maxQtyPerLine + ".");
            }
            double expectedUnitPrice = JsonUtil.getDouble(lineObj, "expectedUnitPrice", -1.0, true);
            if (expectedUnitPrice < 0.0) {
                throw new FailException(400, "invalid-order", "Invalid expectedUnitPrice.");
            }

            ShopItem si = resolveShopItem(lineObj, isBuy);
            validateTradeRules(si, online, qty, isBuy);

            double liveUnit = computeLiveUnitPrice(si, online, isBuy);
            BigDecimal subtotal = JsonUtil.round2(BigDecimal.valueOf(liveUnit).multiply(BigDecimal.valueOf(qty)));
            total = total.add(subtotal);

            double diffPct = expectedUnitPrice == 0.0
                    ? (liveUnit == 0.0 ? 0.0 : 100.0)
                    : Math.abs(liveUnit - expectedUnitPrice) / expectedUnitPrice * 100.0;
            if (diffPct > maxSlippagePct + 1e-9) {
                slippageExceeded = true;
            }

            String id = si.getItemToGive().getType().getKey().getKey();
            lines.add(new OrderLine(id, si, qty, liveUnit, subtotal));

            JsonObject preview = new JsonObject();
            preview.addProperty("id", id);
            preview.addProperty("liveUnitPrice", liveUnit);
            liveItemsPreview.add(preview);
        }

        if (slippageExceeded) {
            throw new FailException(409, "price-changed", "Live price moved past the allowed slippage.", Map.of("items", liveItemsPreview), Map.of());
        }

        total = JsonUtil.round2(total);
        if (total.compareTo(maxOrderTotal) > 0) {
            throw new FailException(400, "order-limit-exceeded", "Order total exceeds maxOrderTotal limit of " + maxOrderTotal);
        }

        if (isBuy) {
            BigDecimal bal = JsonUtil.round2(eco.getBalance(op));
            if (bal.compareTo(total) < 0) {
                throw new FailException(409, "insufficient-funds", "Balance is lower than the live total.");
            }
        } else {
            // Verify player has items to sell
            ItemStack[] sim = cloneStorage(online.getInventory().getStorageContents());
            for (OrderLine line : lines) {
                int removed = takeMatching(sim, line.shopItem().getItemToGive(), line.qty());
                if (removed < line.qty()) {
                    throw new FailException(409, "insufficient-items", "Not enough matching items: " + line.id());
                }
            }
        }

        boolean queuedMailbox = false;
        if (isBuy) {
            if (online == null) {
                queuedMailbox = true;
            } else {
                ItemStack[] sim = cloneStorage(online.getInventory().getStorageContents());
                for (OrderLine line : lines) {
                    if (!canFitAll(sim, line.shopItem().getItemToGive(), line.qty())) {
                        if (!deliverIfOffline) {
                            throw new FailException(409, "inventory-full", "Not enough free inventory slots.");
                        }
                        queuedMailbox = true;
                        break;
                    }
                }
            }
        }

        // Write pending state before money/item mutation
        JsonObject pendingState = new JsonObject();
        pendingState.addProperty("state", "pending");
        pendingState.addProperty("bodyHash", bodyHash);
        pendingState.addProperty("orderId", orderId);
        pendingState.addProperty("player", op.getName() != null ? op.getName() : mcUsername);
        writeOrderFiles(pendingState, keyFile, ordFile);

        if (isBuy) {
            EconomyResponse resp = eco.withdrawPlayer(op, total.doubleValue());
            if (!resp.transactionSuccess()) {
                deleteQuietly(keyFile, ordFile);
                throw new FailException(409, "insufficient-funds", "Payment was refused: " + resp.errorMessage);
            }
            if (queuedMailbox) {
                enqueueMailbox(op.getUniqueId(), orderId, lines);
            } else {
                giveAllToPlayer(online, lines);
            }
        } else {
            ItemStack[] contents = online.getInventory().getStorageContents();
            for (OrderLine line : lines) {
                takeMatching(contents, line.shopItem().getItemToGive(), line.qty());
            }
            online.getInventory().setStorageContents(contents);
            EconomyResponse resp = eco.depositPlayer(op, total.doubleValue());
            if (!resp.transactionSuccess()) {
                // Refund items
                giveAllToPlayer(online, lines);
                writeAudit("GAGAL-REFUND", orderId, online.getName(), side, total, lines);
                throw new FailException(503, "shop-unavailable", "Payout was refused, items were returned.");
            }
        }

        BigDecimal balanceAfter = JsonUtil.round2(eco.getBalance(op));
        String status = queuedMailbox ? "queued" : "completed";
        String delivery = queuedMailbox ? "mailbox" : "inventory";

        JsonArray respItems = new JsonArray();
        for (OrderLine line : lines) {
            JsonObject o = new JsonObject();
            o.addProperty("id", line.id());
            o.addProperty("qty", line.qty());
            o.addProperty("unitPrice", line.unitPrice());
            o.addProperty("subtotal", line.subtotal());
            respItems.add(o);
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("orderId", orderId);
        result.addProperty("status", status);
        result.addProperty("delivery", delivery);
        result.addProperty("side", side);
        result.addProperty("total", total);
        result.addProperty("balanceAfter", balanceAfter);
        result.add("items", respItems);

        JsonObject doneState = new JsonObject();
        doneState.addProperty("state", "done");
        doneState.addProperty("bodyHash", bodyHash);
        doneState.addProperty("orderId", orderId);
        doneState.addProperty("player", op.getName() != null ? op.getName() : mcUsername);
        doneState.add("result", result);
        writeOrderFiles(doneState, keyFile, ordFile);

        writeAudit(queuedMailbox ? "ANTRE" : "SELESAI", orderId, op.getName() != null ? op.getName() : mcUsername, side, total, lines);
        notifyPlayerAndFireEvents(online, op, lines, isBuy, queuedMailbox, total);

        // Record transaction into RiwayatService
        plugin.getRiwayatService().recordOrder(op.getUniqueId(), op.getName() != null ? op.getName() : mcUsername, orderId, side, total, lines);

        return Reply.ok(result);
    }

    public int claimMailbox(Player player) {
        UUID uuid = player.getUniqueId();
        Path mailFile = mailboxDir.resolve(uuid + ".json");
        if (!Files.isRegularFile(mailFile)) {
            return 0;
        }
        JsonArray arr;
        try {
            arr = JsonParser.parseString(Files.readString(mailFile, StandardCharsets.UTF_8)).getAsJsonArray();
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Klaim " + player.getName() + " gagal dibaca", e);
            return -1;
        }

        List<JsonElement> remaining = new ArrayList<>();
        int claimedCount = 0;
        PlayerInventory inv = player.getInventory();
        for (JsonElement el : arr) {
            try {
                JsonObject obj = el.getAsJsonObject();
                byte[] data = Base64.getDecoder().decode(obj.get("item").getAsString());
                ItemStack stack = ItemStack.deserializeBytes(data);
                Map<Integer, ItemStack> leftover = inv.addItem(stack);
                if (leftover.isEmpty()) {
                    claimedCount += stack.getAmount();
                } else {
                    for (ItemStack rem : leftover.values()) {
                        JsonObject remObj = new JsonObject();
                        remObj.addProperty("orderId", obj.has("orderId") ? obj.get("orderId").getAsString() : "");
                        remObj.addProperty("item", Base64.getEncoder().encodeToString(rem.serializeAsBytes()));
                        remaining.add(remObj);
                        claimedCount += Math.max(0, stack.getAmount() - rem.getAmount());
                    }
                }
            } catch (Exception e) {
                remaining.add(el);
            }
        }

        try {
            if (remaining.isEmpty()) {
                Files.deleteIfExists(mailFile);
            } else {
                JsonArray remArr = new JsonArray();
                remaining.forEach(remArr::add);
                Files.writeString(mailFile, JsonUtil.GSON.toJson(remArr), StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
        }
        return claimedCount;
    }

    public int countPendingMailbox(UUID uuid) {
        Path mailFile = mailboxDir.resolve(uuid + ".json");
        if (!Files.isRegularFile(mailFile)) return 0;
        try {
            JsonArray arr = JsonParser.parseString(Files.readString(mailFile, StandardCharsets.UTF_8)).getAsJsonArray();
            return arr.size();
        } catch (Exception e) {
            return 0;
        }
    }

    private void enqueueMailbox(UUID uuid, String orderId, List<OrderLine> lines) {
        Path mailFile = mailboxDir.resolve(uuid + ".json");
        JsonArray arr = new JsonArray();
        if (Files.isRegularFile(mailFile)) {
            try {
                arr = JsonParser.parseString(Files.readString(mailFile, StandardCharsets.UTF_8)).getAsJsonArray();
            } catch (Exception ignored) {
            }
        }
        for (OrderLine line : lines) {
            ItemStack base = line.shopItem().getItemToGive();
            int maxStack = Math.max(1, base.getMaxStackSize());
            int left = line.qty();
            while (left > 0) {
                int take = Math.min(left, maxStack);
                ItemStack piece = base.asQuantity(take);
                JsonObject obj = new JsonObject();
                obj.addProperty("orderId", orderId);
                obj.addProperty("item", Base64.getEncoder().encodeToString(piece.serializeAsBytes()));
                arr.add(obj);
                left -= take;
            }
        }
        try {
            Files.writeString(mailFile, JsonUtil.GSON.toJson(arr), StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Gagal menulis mailbox " + uuid, e);
        }
    }

    private void giveAllToPlayer(Player player, List<OrderLine> lines) {
        for (OrderLine line : lines) {
            ItemStack base = line.shopItem().getItemToGive();
            int maxStack = Math.max(1, base.getMaxStackSize());
            int left = line.qty();
            while (left > 0) {
                int take = Math.min(left, maxStack);
                Map<Integer, ItemStack> leftover = player.getInventory().addItem(base.asQuantity(take));
                for (ItemStack drop : leftover.values()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), drop);
                }
                left -= take;
            }
        }
    }

    private void notifyPlayerAndFireEvents(Player online, OfflinePlayer op, List<OrderLine> lines, boolean isBuy, boolean queued, BigDecimal total) {
        if (online != null) {
            if (isBuy && queued) {
                online.sendMessage(Component.text("Pembelian web $" + total + " berhasil. Inventory penuh, ambil dengan /klaim", NamedTextColor.GREEN));
            } else if (isBuy) {
                online.sendMessage(Component.text("Pembelian web berhasil: $" + total, NamedTextColor.GREEN));
            } else {
                online.sendMessage(Component.text("Penjualan web berhasil: +$" + total, NamedTextColor.GREEN));
            }
            for (OrderLine line : lines) {
                try {
                    PostTransactionEvent evt = new PostTransactionEvent(
                            line.shopItem(),
                            online,
                            line.qty(),
                            line.subtotal().doubleValue(),
                            isBuy ? Transaction.Type.BUY_SCREEN : Transaction.Type.SELL_SCREEN,
                            Transaction.Result.SUCCESS
                    );
                    plugin.fireApiTransactionEvent(evt);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private ShopItem resolveShopItem(JsonObject lineObj, boolean isBuy) {
        String shopPath = JsonUtil.getStr(lineObj, "shopPath", false);
        String itemId = JsonUtil.getStr(lineObj, "id", false);
        String displayName = JsonUtil.getStr(lineObj, "displayName", false);

        if (shopPath != null && !shopPath.isBlank()) {
            String sectionKey = shopPath.contains("/") ? shopPath.substring(0, shopPath.indexOf('/')) : shopPath.split("\\.")[0];
            ShopSection section = EconomyShopGUIHook.getShopSection(sectionKey);
            if (section != null && section.getShopItems() != null) {
                List<ShopItem> eligible = new ArrayList<>();
                for (ShopItem si : section.getShopItems()) {
                    if (si == null || si.hasItemError() || si.isDisplayItem()) continue;
                    eligible.add(si);
                }
                ShopItem found = findShopItemByPath(sectionKey, shopPath, this.shopPathToRawPath, eligible, ShopItem::getItemPath);
                if (found != null) {
                    return found;
                }
            }
            throw new FailException(400, "invalid-order", "Unknown shopPath: " + shopPath);
        }

        if (itemId == null || itemId.isBlank()) {
            throw new FailException(400, "invalid-order", "Missing shopPath or id.");
        }

        String normalizedId = itemId.startsWith("minecraft:") ? itemId.substring("minecraft:".length()) : itemId;
        List<ShopItem> matches = new ArrayList<>();
        Map<String, ShopSection> sections = EconomyShopGUIHook.getSections();
        if (sections != null) {
            for (ShopSection sec : sections.values()) {
                if (sec == null || sec.getShopItems() == null) continue;
                for (ShopItem si : sec.getShopItems()) {
                    if (si == null || si.hasItemError() || si.isDisplayItem() || si.isHidden()) continue;
                    ItemStack st = si.getItemToGive();
                    if (st == null) continue;
                    if (!st.getType().getKey().getKey().equalsIgnoreCase(normalizedId)) continue;
                    if (isBuy && getBaseBuyPrice(si, st) <= 0) continue;
                    if (!isBuy && getBaseSellPrice(si, st) <= 0) continue;
                    if (displayName != null && !displayName.isBlank()) {
                        String dn = resolveDisplayName(si, st);
                        if (!dn.equalsIgnoreCase(displayName.trim())) continue;
                    }
                    matches.add(si);
                }
            }
        }
        if (matches.isEmpty()) {
            throw new FailException(400, "invalid-order", "Unknown item: " + itemId);
        }
        if (matches.size() > 1) {
            throw new FailException(400, "invalid-order", "Ambiguous item '" + itemId + "': send displayName or shopPath as well.");
        }
        return matches.get(0);
    }

    private void validateTradeRules(ShopItem si, Player online, int qty, boolean isBuy) {
        if (si.getEcoType() == null || si.getEcoType().getType() != EconomyType.VAULT) {
            throw new FailException(400, "invalid-order", "Item uses another currency.");
        }
        ItemStack sample = si.getItemToGive();
        if (isBuy && getBaseBuyPrice(si, sample) <= 0) {
            throw new FailException(400, "invalid-order", "Item cannot be bought.");
        }
        if (!isBuy && getBaseSellPrice(si, sample) <= 0) {
            throw new FailException(400, "invalid-order", "Item cannot be sold.");
        }
        if (si.getLimitedStockMode() != 0 || si.getLimitedSellMode() != 0) {
            throw new FailException(400, "invalid-order", "Limited items can only be traded in game.");
        }
        if (isBuy && (si.isMaxBuy(qty) || si.isMinBuy(qty))) {
            throw new FailException(400, "invalid-order", "qty is outside the shop limits.");
        }
        if (!isBuy && (si.isMaxSell(qty) || si.isMinSell(qty))) {
            throw new FailException(400, "invalid-order", "qty is outside the shop limits.");
        }
        int fixedStack = getOptionalFixedStackSize(si);
        if (fixedStack > 0 && qty % fixedStack != 0) {
            throw new FailException(400, "invalid-order", "qty must be a multiple of " + fixedStack + ".");
        }
        Boolean meetsReq = checkOptionalRequirements(si, online);
        if (Boolean.FALSE.equals(meetsReq)) {
            throw new FailException(400, "invalid-order", "Player does not meet item requirements.");
        }
        if (online != null && !EconomyShopGUIHook.hasPermissions(si, online)) {
            throw new FailException(400, "invalid-order", "Player is not allowed to trade this item.");
        }
    }

    private static double getBaseBuyPrice(ShopItem si, ItemStack sample) {
        if (si == null || sample == null || !EconomyShopGUIHook.isBuyAble(si)) return -1.0;
        int amount = Math.max(1, sample.getAmount());
        return EconomyShopGUIHook.getItemBuyPrice(si, amount);
    }

    private static double getBaseSellPrice(ShopItem si, ItemStack sample) {
        if (si == null || sample == null || !EconomyShopGUIHook.isSellAble(si)) return -1.0;
        Double price = EconomyShopGUIHook.getItemSellPrice(si, sample);
        return price != null ? price : -1.0;
    }

    private static int getOptionalFixedStackSize(ShopItem si) {
        try {
            Object fixed = si.getClass().getMethod("isFixedStackSize").invoke(si);
            if (Boolean.TRUE.equals(fixed)) {
                Object size = si.getClass().getMethod("getFixedStackSize").invoke(si);
                if (size instanceof Number n) return n.intValue();
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return 0;
    }

    private static Boolean checkOptionalRequirements(ShopItem si, Player online) {
        Object req;
        try {
            req = si.getClass().getMethod("getRequirements").invoke(si);
        } catch (ReflectiveOperationException e) {
            return null;
        }
        if (req == null) return null;
        if (online == null) {
            throw new FailException(409, "player-offline", "This item has requirements, the player must be online.");
        }
        try {
            Object ok = req.getClass().getMethod("meetsRequirements", Player.class, boolean.class).invoke(req, online, false);
            return Boolean.TRUE.equals(ok);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static double computeLiveUnitPrice(ShopItem si, Player online, boolean isBuy) {
        ItemStack sample = si.getItemToGive();
        int bundle = Math.max(1, sample.getAmount());
        double totalPrice;
        if (isBuy) {
            totalPrice = online != null
                    ? EconomyShopGUIHook.getItemBuyPrice(si, online, bundle)
                    : EconomyShopGUIHook.getItemBuyPrice(si, bundle);
        } else {
            Double p = online != null
                    ? EconomyShopGUIHook.getItemSellPrice(si, sample, online)
                    : EconomyShopGUIHook.getItemSellPrice(si, sample);
            totalPrice = p != null ? p : 0.0;
        }
        return JsonUtil.round2Double(totalPrice / bundle);
    }

    private Reply checkPersistentOrderFile(Path file, String bodyHash) {
        if (!Files.isRegularFile(file)) return null;
        try {
            JsonObject stored = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            String storedHash = stored.has("bodyHash") ? stored.get("bodyHash").getAsString() : "";
            if (!storedHash.equals(bodyHash)) {
                throw new FailException(409, "idempotency-conflict", "Idempotency-Key or orderId was already used for a different order.");
            }
            String state = stored.has("state") ? stored.get("state").getAsString() : "";
            if ("done".equals(state) && stored.has("result") && stored.get("result").isJsonObject()) {
                return new Reply(200, stored.getAsJsonObject("result"), null, true, Map.of("X-Idempotent-Replay", "true"));
            }
            throw new FailException(503, "shop-unavailable", "This order was interrupted and needs a manual check by the server owner.");
        } catch (FailException fe) {
            throw fe;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeOrderFiles(JsonObject obj, Path keyFile, Path ordFile) {
        String json = JsonUtil.GSON.toJson(obj);
        try {
            Files.writeString(keyFile, json, StandardCharsets.UTF_8);
            Files.writeString(ordFile, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Hasil order gagal disimpan", e);
        }
    }

    private void deleteQuietly(Path... paths) {
        for (Path p : paths) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
            }
        }
    }

    private void writeAudit(String state, String orderId, String player, String side, BigDecimal total, List<OrderLine> lines) {
        StringBuilder itemsStr = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) itemsStr.append(", ");
            OrderLine l = lines.get(i);
            itemsStr.append(l.qty()).append("x ").append(l.shopItem().getItemPath()).append(" @").append(l.unitPrice());
        }
        String line = String.join("\t",
                JsonUtil.isoNow(),
                state,
                orderId,
                player,
                side,
                total.toPlainString(),
                itemsStr.toString()
        ) + System.lineSeparator();
        try {
            Files.writeString(auditLogPath, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "audit.log gagal ditulis", e);
        }
    }

    private Economy requireEconomy() {
        Economy eco = getEconomy();
        if (!Bukkit.getPluginManager().isPluginEnabled("EconomyShopGUI") || eco == null) {
            throw new FailException(503, "shop-unavailable", "EconomyShopGUI or Vault is not ready.");
        }
        return eco;
    }

    private OfflinePlayer requirePlayer(String mcUsername) {
        OfflinePlayer op = findPlayer(mcUsername);
        if (op == null) {
            throw new FailException(404, "player-not-found", "Player has never joined.");
        }
        return op;
    }

    private static JsonObject serializeInventoryItem(int slot, ItemStack stack) {
        JsonObject o = new JsonObject();
        o.addProperty("slot", slot);
        o.addProperty("id", stack.getType().getKey().getKey());
        o.addProperty("qty", stack.getAmount());
        ItemMeta meta = stack.getItemMeta();
        String title = (meta != null && meta.hasDisplayName() && meta.displayName() != null)
                ? PlainTextComponentSerializer.plainText().serialize(meta.displayName())
                : prettifyId(stack.getType().getKey().getKey());
        o.addProperty("displayName", title);
        o.add("enchants", serializeEnchants(stack));
        return o;
    }

    private static JsonArray serializeEnchants(ItemStack stack) {
        JsonArray arr = new JsonArray();
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return arr;
        Map<Enchantment, Integer> ench = (meta instanceof EnchantmentStorageMeta esm)
                ? esm.getStoredEnchants()
                : meta.getEnchants();
        List<Map.Entry<Enchantment, Integer>> sorted = new ArrayList<>(ench.entrySet());
        sorted.sort(Comparator.comparing(e -> e.getKey().getKey().getKey()));
        for (Map.Entry<Enchantment, Integer> e : sorted) {
            JsonObject eo = new JsonObject();
            eo.addProperty("id", e.getKey().getKey().getKey());
            eo.addProperty("level", e.getValue());
            arr.add(eo);
        }
        return arr;
    }

    public static String resolveDisplayName(ShopItem si) {
        if (si == null) return "";
        ItemStack sample = si.getItemToGive();
        if (sample == null) sample = si.getShopItem();
        return resolveDisplayName(si, sample);
    }

    private static String resolveDisplayName(ShopItem si, ItemStack sample) {
        if (sample != null) {
            ItemMeta meta = sample.getItemMeta();
            if (meta != null && meta.hasDisplayName() && meta.displayName() != null) {
                String plain = JsonUtil.stripColors(PlainTextComponentSerializer.plainText().serialize(meta.displayName())).trim();
                if (!plain.isEmpty()) return plain;
            }
        }
        ItemStack shopItem = si != null ? si.getShopItem() : null;
        if (shopItem != null) {
            ItemMeta meta = shopItem.getItemMeta();
            if (meta != null && meta.hasDisplayName() && meta.displayName() != null) {
                String plain = JsonUtil.stripColors(PlainTextComponentSerializer.plainText().serialize(meta.displayName())).trim();
                if (!plain.isEmpty()) return plain;
            }
        }
        if (sample != null) {
            return prettifyId(sample.getType().getKey().getKey());
        }
        if (shopItem != null) {
            return prettifyId(shopItem.getType().getKey().getKey());
        }
        return "unknown";
    }

    private static String normalizeShopPath(String secKey, String rawItemPath) {
        if (rawItemPath == null || rawItemPath.isEmpty()) return secKey;
        if (rawItemPath.contains("/")) return rawItemPath;
        int lastDot = rawItemPath.lastIndexOf('.');
        String leaf = lastDot >= 0 ? rawItemPath.substring(lastDot + 1) : rawItemPath;
        return secKey + "/" + leaf;
    }

    private static String prettifyId(String id) {
        String[] parts = id.split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    static String resolveUniqueShopPath(String secKey, String rawItemPath, Set<String> seenRawKeys, Set<String> usedPaths) {
        String rawNorm = rawItemPath == null ? "" : rawItemPath.trim().toLowerCase(Locale.ROOT);
        if (!rawNorm.isEmpty()) {
            String rawKey = secKey.toLowerCase(Locale.ROOT) + "\0" + rawNorm;
            if (!seenRawKeys.add(rawKey)) {
                return null;
            }
        }
        String base = normalizeShopPath(secKey, rawItemPath);
        if (usedPaths.add(base.toLowerCase(Locale.ROOT))) {
            return base;
        }
        int suffix = 2;
        while (true) {
            String candidate = base + "_" + suffix;
            if (usedPaths.add(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
            suffix++;
        }
    }

    static String resolveSectionIconId(SectionMeta meta, String firstItemMaterial) {
        if (meta != null && meta.iconId() != null && !meta.iconId().isBlank() && !"air".equalsIgnoreCase(meta.iconId())) {
            return meta.iconId().toLowerCase(Locale.ROOT).replace("minecraft:", "");
        }
        if (firstItemMaterial != null && !firstItemMaterial.isBlank() && !"air".equalsIgnoreCase(firstItemMaterial)) {
            return firstItemMaterial.toLowerCase(Locale.ROOT).replace("minecraft:", "");
        }
        return "chest";
    }

    static <T> T findShopItemByPath(
            String sectionKey,
            String shopPath,
            Map<String, String> pathToRawPath,
            Collection<T> items,
            Function<T, String> rawPathGetter
    ) {
        if (shopPath == null || shopPath.isBlank() || items == null) return null;
        String exactRawTarget = pathToRawPath != null ? pathToRawPath.get(shopPath.toLowerCase(Locale.ROOT)) : null;
        if (exactRawTarget != null) {
            for (T item : items) {
                String raw = rawPathGetter.apply(item);
                if (exactRawTarget.equalsIgnoreCase(raw)) {
                    return item;
                }
            }
        }
        for (T item : items) {
            String raw = rawPathGetter.apply(item);
            String p1 = normalizeShopPath(sectionKey, raw);
            if (shopPath.equalsIgnoreCase(p1) || (raw != null && shopPath.equalsIgnoreCase(raw))) {
                return item;
            }
        }
        return null;
    }

    static boolean isHiddenSection(String secKey, boolean apiHidden, boolean yamlHidden, boolean isSubSection) {
        if (secKey != null && secKey.equalsIgnoreCase("Z_EverythingElse")) return true;
        return (apiHidden || yamlHidden) && !isSubSection;
    }

    static Map<String, SectionMeta> loadSectionMetaFromYaml(Path sectionsDir) {
        return loadSectionMetaFromYaml(sectionsDir, null);
    }

    static Map<String, SectionMeta> loadSectionMetaFromYaml(Path sectionsDir, java.util.logging.Logger logger) {
        Map<String, SectionMeta> map = new HashMap<>();
        if (sectionsDir == null || !Files.isDirectory(sectionsDir)) return map;
        try (Stream<Path> s = Files.walk(sectionsDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".yml")) continue;
                String secKey = name.substring(0, name.length() - 4);
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(p.toFile());
                ConfigurationSection itemSec = yml.getConfigurationSection("item");
                String label = itemSec != null ? JsonUtil.stripColors(itemSec.getString("displayname", "")) : "";
                if (label.isEmpty()) label = prettifyId(secKey);
                String rawMat = itemSec != null ? itemSec.getString("material", "") : "";
                String iconId = rawMat == null ? "" : rawMat.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
                if (iconId.isEmpty() || "air".equals(iconId)) {
                    iconId = null;
                }
                boolean hidden = yml.getBoolean("hidden", false);
                boolean subSection = yml.getBoolean("sub-section", false);
                map.put(secKey.toLowerCase(Locale.ROOT), new SectionMeta(label, iconId, hidden, subSection));
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.log(Level.WARNING, "Gagal membaca metadata section EconomyShopGUI: " + e.getMessage());
            }
        }
        return map;
    }

    private static ItemStack[] cloneStorage(ItemStack[] src) {
        ItemStack[] copy = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) {
            copy[i] = src[i] == null ? null : src[i].clone();
        }
        return copy;
    }

    private static boolean canFitAll(ItemStack[] storage, ItemStack template, int qty) {
        int left = qty;
        int maxStack = Math.max(1, template.getMaxStackSize());
        for (int i = 0; i < storage.length && left > 0; i++) {
            ItemStack st = storage[i];
            if (st == null || st.isEmpty()) {
                int put = Math.min(left, maxStack);
                storage[i] = template.asQuantity(put);
                left -= put;
            } else if (st.isSimilar(template) && st.getAmount() < maxStack) {
                int space = maxStack - st.getAmount();
                int put = Math.min(left, space);
                st.setAmount(st.getAmount() + put);
                left -= put;
            }
        }
        return left == 0;
    }

    private static int takeMatching(ItemStack[] storage, ItemStack template, int qty) {
        int taken = 0;
        for (int i = 0; i < storage.length && taken < qty; i++) {
            ItemStack st = storage[i];
            if (st == null || st.isEmpty() || !st.isSimilar(template)) continue;
            int need = qty - taken;
            int amt = st.getAmount();
            if (amt <= need) {
                taken += amt;
                storage[i] = null;
            } else {
                st.setAmount(amt - need);
                taken += need;
            }
        }
        return taken;
    }
}
