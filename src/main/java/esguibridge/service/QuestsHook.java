package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import esguibridge.EsguiBridgePlugin;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class QuestsHook {

    private static final Pattern ECO_GIVE_PATTERN = Pattern.compile("(?:^|\\s)/?(?:cmi\\s+)?(?:eco|money)\\s+give\\s+\\S+\\s+\\$?([0-9][0-9,]*(?:\\.[0-9]+)?)(?!\\w)", Pattern.CASE_INSENSITIVE);

    public record QuestsSnapshot(JsonObject payload, String etag) {}

    private final EsguiBridgePlugin plugin;
    private volatile QuestsSnapshot cachedSnapshot;

    public QuestsHook(EsguiBridgePlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isAvailable() {
        Plugin p = Bukkit.getPluginManager().getPlugin("Quests");
        return p != null && p.isEnabled();
    }

    public void refreshPublicSnapshot() {
        if (!isAvailable()) return;
        Path questsRoot = plugin.getDataFolder().toPath().resolveSibling("Quests");
        if (!Files.isDirectory(questsRoot)) return;

        try {
            Map<String, JsonObject> categoriesMap = new LinkedHashMap<>();
            Map<String, List<QuestEntry>> questsByCategory = new LinkedHashMap<>();

            Path categoriesFile = questsRoot.resolve("categories.yml");
            if (Files.isRegularFile(categoriesFile)) {
                YamlConfiguration catYml = YamlConfiguration.loadConfiguration(categoriesFile.toFile());
                categoriesMap.putAll(parseCategoriesYaml(catYml));
                for (String catKey : categoriesMap.keySet()) {
                    questsByCategory.put(catKey, new ArrayList<>());
                }
            }

            Path questsDir = questsRoot.resolve("quests");
            if (Files.isDirectory(questsDir)) {
                try (Stream<Path> s = Files.walk(questsDir)) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (!Files.isRegularFile(p)) continue;
                        String fileName = p.getFileName().toString();
                        if (!fileName.endsWith(".yml")) continue;

                        String questId = fileName.substring(0, fileName.length() - 4);
                        YamlConfiguration qYml = YamlConfiguration.loadConfiguration(p.toFile());
                        ConfigurationSection disp = qYml.getConfigurationSection("display");
                        ConfigurationSection opts = qYml.getConfigurationSection("options");

                        String catKey = opts != null ? opts.getString("category", "umum") : "umum";
                        int sortOrder = opts != null ? opts.getInt("sort-order", 999) : 999;
                        List<String> reqs = opts != null ? opts.getStringList("requires") : List.of();

                        String qName = disp != null ? JsonUtil.stripColors(disp.getString("name", questId)) : questId;
                        List<String> loreLines = disp != null ? disp.getStringList("lore-normal") : List.of();
                        StringBuilder descSb = new StringBuilder();
                        for (String line : loreLines) {
                            String clean = JsonUtil.stripColors(line);
                            if (clean.isEmpty()) continue;
                            if (!descSb.isEmpty()) descSb.append(' ');
                            descSb.append(clean);
                        }

                        List<String> rewards = qYml.getStringList("rewards");
                        double rewardNum = parseRewardMoney(rewards);
                        String rewardText = rewardNum > 0 ? "$" + JsonUtil.round2(rewardNum) : (rewards.isEmpty() ? "" : String.join(", ", rewards));

                        JsonObject qObj = new JsonObject();
                        qObj.addProperty("id", questId);
                        qObj.addProperty("name", qName);
                        qObj.addProperty("locked", false);
                        qObj.addProperty("reward", rewardText);
                        qObj.addProperty("rewardNum", JsonUtil.round2Double(rewardNum));
                        qObj.addProperty("requirement", String.join(", ", reqs));
                        qObj.addProperty("description", descSb.toString());

                        categoriesMap.computeIfAbsent(catKey, k -> {
                            JsonObject c = new JsonObject();
                            c.addProperty("key", k);
                            c.addProperty("name", k);
                            c.addProperty("iconId", "book");
                            return c;
                        });
                        questsByCategory.computeIfAbsent(catKey, k -> new ArrayList<>()).add(new QuestEntry(sortOrder, questId, qObj));
                    }
                }
            }

            JsonArray catArray = new JsonArray();
            for (Map.Entry<String, JsonObject> entry : categoriesMap.entrySet()) {
                JsonObject catObj = entry.getValue().deepCopy();
                List<QuestEntry> list = questsByCategory.getOrDefault(entry.getKey(), List.of());
                list.sort(Comparator.comparingInt(QuestEntry::sortOrder).thenComparing(QuestEntry::id));
                JsonArray qArr = new JsonArray();
                for (QuestEntry qe : list) {
                    qArr.add(qe.json());
                }
                catObj.add("quests", qArr);
                catArray.add(catObj);
            }

            JsonObject payload = new JsonObject();
            payload.addProperty("ok", true);
            payload.addProperty("capturedAt", JsonUtil.isoNow());
            payload.add("categories", catArray);

            JsonObject hashBase = new JsonObject();
            hashBase.add("categories", catArray);
            String etag = "\"" + JsonUtil.sha256Hex(JsonUtil.GSON.toJson(hashBase)).substring(0, 24) + "\"";
            this.cachedSnapshot = new QuestsSnapshot(payload, etag);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Gagal memperbarui snapshot Quests", t);
        }
    }

    public Reply getPublicQuests(String ifNoneMatch) {
        QuestsSnapshot snap = this.cachedSnapshot;
        if (snap == null) {
            throw new FailException(503, "service-unavailable", "Server quests snapshot is not ready yet.");
        }
        if (ifNoneMatch != null && ifNoneMatch.trim().equals(snap.etag())) {
            return Reply.notModified(snap.etag());
        }
        return Reply.okPublic(snap.payload(), snap.etag());
    }

    static Map<String, JsonObject> parseCategoriesYaml(ConfigurationSection root) {
        Map<String, JsonObject> categoriesMap = new LinkedHashMap<>();
        if (root == null) return categoriesMap;

        ConfigurationSection categoriesSec = root.isConfigurationSection("categories")
                ? root.getConfigurationSection("categories")
                : root;
        if (categoriesSec == null) return categoriesMap;

        for (String catKey : categoriesSec.getKeys(false)) {
            ConfigurationSection sec = categoriesSec.getConfigurationSection(catKey);
            if (sec == null) continue;
            ConfigurationSection disp = sec.getConfigurationSection("display");
            String rawName = disp != null ? disp.getString("name", "") : "";
            String name = JsonUtil.stripColors(rawName);
            if (name.isEmpty()) name = catKey;

            String rawType = disp != null ? disp.getString("type", "") : "";
            String iconId = rawType == null ? "" : rawType.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
            if (iconId.isEmpty() || "air".equals(iconId)) {
                iconId = "book";
            }

            JsonObject catObj = new JsonObject();
            catObj.addProperty("key", catKey);
            catObj.addProperty("name", name);
            catObj.addProperty("iconId", iconId);
            categoriesMap.put(catKey, catObj);
        }
        return categoriesMap;
    }

    static double parseRewardMoney(List<String> rewards) {
        double sum = 0.0;
        if (rewards == null) return sum;
        for (String r : rewards) {
            if (r == null) continue;
            Matcher m = ECO_GIVE_PATTERN.matcher(r);
            if (m.find()) {
                try {
                    double v = Double.parseDouble(m.group(1).replace(",", ""));
                    if (Double.isFinite(v) && v > 0.0) {
                        sum += v;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return sum;
    }

    private record QuestEntry(int sortOrder, String id, JsonObject json) {}
}
