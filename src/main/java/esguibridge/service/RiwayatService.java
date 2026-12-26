package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import esguibridge.EsguiBridgePlugin;
import esguibridge.service.OrderService.OrderLine;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import org.bukkit.OfflinePlayer;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class RiwayatService {

    private final EsguiBridgePlugin plugin;
    private final Path riwayatDir;
    private final int maxEntriesPerPlayer;
    private final ConcurrentHashMap<UUID, Object> fileLocks = new ConcurrentHashMap<>();

    public RiwayatService(EsguiBridgePlugin plugin, int maxEntriesPerPlayer) {
        this.plugin = plugin;
        this.riwayatDir = plugin.getDataFolder().toPath().resolve("riwayat");
        this.maxEntriesPerPlayer = Math.max(100, maxEntriesPerPlayer);
    }

    public void init() throws IOException {
        Files.createDirectories(riwayatDir);
    }

    public void recordOrder(UUID uuid, String mcUsername, String orderId, String side, BigDecimal total, List<OrderLine> lines) {
        boolean isBuy = "buy".equalsIgnoreCase(side);
        boolean mixed = lines.size() > 1;
        int totalQty = 0;
        for (OrderLine l : lines) totalQty += l.qty();

        String itemId = mixed ? null : lines.get(0).id();
        String itemLabel = mixed
                ? lines.size() + " jenis item"
                : JsonUtil.stripColors(OrderService.resolveDisplayName(lines.get(0).shopItem()));
        if (itemLabel == null || itemLabel.isEmpty()) {
            itemLabel = mixed ? lines.size() + " jenis item" : lines.get(0).id();
        }

        BigDecimal signedAmount = isBuy ? total.negate() : total;
        appendEntry(uuid, orderId, isBuy ? "buy" : "sell", itemId, itemLabel, totalQty, signedAmount, null, mixed);
    }

    public void recordInGameShop(UUID uuid, String type, String itemId, String itemLabel, int qty, double signedAmount) {
        String id = "tx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        appendEntry(uuid, id, type, itemId, itemLabel, qty, JsonUtil.round2(signedAmount), null, false);
    }

    public void recordTransfer(UUID uuid, String type, double signedAmount, String counterparty) {
        String id = "tx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String label = "transfer_in".equals(type)
                ? "Terima dari " + counterparty
                : "Kirim ke " + counterparty;
        appendEntry(uuid, id, type, null, label, 1, JsonUtil.round2(signedAmount), counterparty, false);
    }

    private void appendEntry(
            UUID uuid,
            String id,
            String type,
            String itemId,
            String itemLabel,
            int qty,
            BigDecimal amount,
            String counterparty,
            boolean mixed
    ) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("timestamp", JsonUtil.isoNow());
        entry.addProperty("type", type);
        if (itemId != null) entry.addProperty("itemId", itemId);
        else entry.add("itemId", JsonNull.INSTANCE);
        entry.addProperty("item", itemLabel);
        entry.addProperty("qty", qty);
        entry.addProperty("amount", amount);
        if (counterparty != null) entry.addProperty("counterparty", counterparty);
        else entry.add("counterparty", JsonNull.INSTANCE);
        entry.addProperty("mixed", mixed);

        String line = JsonUtil.GSON.toJson(entry) + "\n";
        Object lock = fileLocks.computeIfAbsent(uuid, k -> new Object());
        synchronized (lock) {
            Path file = riwayatDir.resolve(uuid + ".jsonl");
            try {
                Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                trimIfNeeded(file);
            } catch (IOException e) {
                plugin.getLogger().log(Level.WARNING, "Gagal menyimpan riwayat " + uuid, e);
            }
        }
    }

    private void trimIfNeeded(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.size() > maxEntriesPerPlayer + 200) {
            List<String> tail = lines.subList(lines.size() - maxEntriesPerPlayer, lines.size());
            Files.write(file, tail, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        }
    }

    public Reply getPlayerRiwayat(OfflinePlayer op, String limitParam, String cursorParam, String sinceParam) {
        if (cursorParam != null && !cursorParam.isBlank() && sinceParam != null && !sinceParam.isBlank()) {
            throw new FailException(400, "invalid-request", "Cannot specify both cursor and since parameters.");
        }

        int limit = 100;
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                limit = Integer.parseInt(limitParam.trim());
            } catch (NumberFormatException e) {
                throw new FailException(400, "invalid-request", "Invalid limit parameter.");
            }
            if (limit < 1 || limit > 500) {
                throw new FailException(400, "invalid-request", "limit must be between 1 and 500.");
            }
        }

        Instant sinceInstant = null;
        if (sinceParam != null && !sinceParam.isBlank()) {
            try {
                sinceInstant = Instant.parse(sinceParam.trim());
            } catch (Exception e) {
                throw new FailException(400, "invalid-request", "Invalid ISO-8601 since timestamp.");
            }
        }

        int offset = 0;
        if (cursorParam != null && !cursorParam.isBlank()) {
            try {
                offset = Integer.parseInt(cursorParam.trim());
                if (offset < 0) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new FailException(400, "invalid-request", "Invalid cursor.");
            }
        }

        List<JsonObject> allNewestFirst = readEntriesNewestFirst(op.getUniqueId());
        List<JsonObject> filtered = new ArrayList<>();
        for (JsonObject entry : allNewestFirst) {
            if (sinceInstant != null && entry.has("timestamp")) {
                try {
                    Instant ts = Instant.parse(entry.get("timestamp").getAsString());
                    if (!ts.isAfter(sinceInstant)) {
                        continue;
                    }
                } catch (Exception ignored) {
                }
            }
            filtered.add(entry);
        }

        int end = Math.min(filtered.size(), offset + limit);
        JsonArray entries = new JsonArray();
        for (int i = offset; i < end; i++) {
            entries.add(filtered.get(i));
        }
        String nextCursor = end < filtered.size() ? String.valueOf(end) : null;

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("mcUsername", op.getName() != null ? op.getName() : op.getUniqueId().toString());
        if (nextCursor != null) body.addProperty("nextCursor", nextCursor);
        else body.add("nextCursor", JsonNull.INSTANCE);
        body.add("entries", entries);
        return Reply.ok(body);
    }

    private List<JsonObject> readEntriesNewestFirst(UUID uuid) {
        Path file = riwayatDir.resolve(uuid + ".jsonl");
        if (!Files.isRegularFile(file)) return List.of();
        Object lock = fileLocks.computeIfAbsent(uuid, k -> new Object());
        List<String> lines;
        synchronized (lock) {
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return List.of();
            }
        }
        List<JsonObject> list = new ArrayList<>(lines.size());
        for (String l : lines) {
            if (l == null || l.isBlank()) continue;
            try {
                list.add(JsonParser.parseString(l).getAsJsonObject());
            } catch (Exception ignored) {
            }
        }
        Collections.reverse(list);
        return list;
    }
}
