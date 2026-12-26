package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import esguibridge.EsguiBridgePlugin;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

public final class JobsHook {

    public record JobsSnapshot(JsonObject payload, String etag) {}

    private final EsguiBridgePlugin plugin;
    private volatile JobsSnapshot cachedJobsSnapshot;

    public JobsHook(EsguiBridgePlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isAvailable() {
        Plugin p = Bukkit.getPluginManager().getPlugin("Jobs");
        return p != null && p.isEnabled();
    }

    public Reply getPlayerJobs(OfflinePlayer op) {
        if (!isAvailable()) {
            throw new FailException(503, "service-unavailable", "Jobs plugin is not active.");
        }
        try {
            Object jPlayer = fetchJobsPlayer(op.getUniqueId());
            int maxJobs = readMaxJobs(jPlayer);
            double points = readPoints(jPlayer);
            double bonusPct = extractBonusPercent(jPlayer);

            JsonArray jobsArr = new JsonArray();
            if (jPlayer != null) {
                Object progListObj = invokeNoArg(jPlayer, "getJobProgression");
                if (progListObj instanceof Collection<?> progs) {
                    for (Object prog : progs) {
                        if (prog == null) continue;
                        Object job = invokeNoArg(prog, "getJob");
                        if (job == null) continue;

                        String name = String.valueOf(invokeNoArg(job, "getName"));
                        String iconId = extractIconId(invokeNoArg(job, "getGuiItem"), "iron_pickaxe");
                        int maxLevel = toInt(invokeNoArg(job, "getMaxLevel"), 200);
                        int level = toInt(invokeNoArg(prog, "getLevel"), 1);
                        double xp = JsonUtil.round2Double(toDouble(invokeAny(prog, "getExperience", "getExp"), 0.0));
                        double xpReq = JsonUtil.round2Double(resolveMaxExp(prog, level));

                        JsonObject jo = new JsonObject();
                        jo.addProperty("name", name);
                        jo.addProperty("iconId", iconId);
                        jo.addProperty("level", level);
                        jo.addProperty("maxLevel", maxLevel);
                        jo.addProperty("xp", xp);
                        jo.addProperty("xpRequired", xpReq);
                        jobsArr.add(jo);
                    }
                }
            }

            JsonObject body = new JsonObject();
            body.addProperty("ok", true);
            body.addProperty("mcUsername", op.getName() != null ? op.getName() : op.getUniqueId().toString());
            body.addProperty("maxJobs", maxJobs);
            body.addProperty("points", JsonUtil.round2Double(points));
            body.addProperty("bonusPct", bonusPct);
            body.add("jobs", jobsArr);
            return Reply.ok(body);
        } catch (FailException fe) {
            throw fe;
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Gagal membaca Jobs player " + op.getName(), t);
            throw new FailException(503, "service-unavailable", "Failed to read Jobs data.");
        }
    }

    public Reply getPlayerQuests(OfflinePlayer op) {
        if (!isAvailable()) {
            throw new FailException(503, "service-unavailable", "Jobs plugin is not active.");
        }
        try {
            Object jPlayer = fetchJobsPlayer(op.getUniqueId());
            JsonArray questsArr = new JsonArray();
            if (jPlayer != null) {
                Object qpListObj = invokeAny(jPlayer, "getQuestProgressions", "getQuestsProgression");
                if (qpListObj instanceof Collection<?> qps) {
                    for (Object qp : qps) {
                        if (qp == null) continue;
                        Object quest = invokeNoArg(qp, "getQuest");
                        if (quest == null) continue;

                        Object jobObj = invokeNoArg(quest, "getJob");
                        String jobName = jobObj != null ? String.valueOf(invokeNoArg(jobObj, "getName")) : "";
                        String questName = String.valueOf(invokeAny(quest, "getQuestName", "getConfigName"));
                        boolean completed = Boolean.TRUE.equals(invokeNoArg(qp, "isCompleted"));
                        double rewardMoney = toDouble(invokeAny(quest, "getRewardAmount"), 0.0);
                        long validUntil = toLong(invokeAny(qp, "getValidUntil"), 0L);

                        JsonArray objectives = new JsonArray();
                        Object objMap = invokeAny(quest, "getObjectives");
                        Object doneMap = invokeAny(qp, "getAmountsDone");
                        if (objMap instanceof Map<?, ?> oMap) {
                            for (Map.Entry<?, ?> entry : oMap.entrySet()) {
                                Object actionKey = entry.getKey();
                                Object subObj = entry.getValue();
                                if (subObj instanceof Map<?, ?> inner) {
                                    for (Map.Entry<?, ?> targetEntry : inner.entrySet()) {
                                        Object objective = targetEntry.getValue();
                                        String actionName = actionKey != null ? actionKey.toString().toLowerCase(Locale.ROOT) : "action";
                                        String targetName = String.valueOf(invokeAny(objective, "getTargetName", "getTargetId"));
                                        if (targetName == null || targetName.equals("null")) {
                                            targetName = String.valueOf(targetEntry.getKey());
                                        }
                                        int required = toInt(invokeNoArg(objective, "getAmount"), 1);
                                        int current = readDoneAmount(doneMap, objective, targetEntry.getKey());

                                        JsonObject oo = new JsonObject();
                                        oo.addProperty("action", actionName);
                                        oo.addProperty("target", targetName.toLowerCase(Locale.ROOT));
                                        oo.addProperty("label", prettify(targetName));
                                        oo.addProperty("current", current);
                                        oo.addProperty("required", required);
                                        objectives.add(oo);
                                    }
                                }
                            }
                        }

                        JsonObject qo = new JsonObject();
                        qo.addProperty("job", jobName);
                        qo.addProperty("name", JsonUtil.stripColors(questName));
                        qo.addProperty("completed", completed);
                        qo.addProperty("reward", "$" + JsonUtil.round2(rewardMoney));
                        qo.addProperty("rewardMoney", JsonUtil.round2Double(rewardMoney));
                        qo.addProperty("rewardPoints", extractRewardPoints(quest));
                        if (validUntil > 0) {
                            qo.addProperty("resetAt", JsonUtil.isoOf(validUntil));
                        } else {
                            qo.addProperty("resetAt", JsonUtil.isoNow());
                        }
                        qo.add("objectives", objectives);
                        questsArr.add(qo);
                    }
                }
            }

            JsonObject body = new JsonObject();
            body.addProperty("ok", true);
            body.addProperty("mcUsername", op.getName() != null ? op.getName() : op.getUniqueId().toString());
            body.addProperty("capturedAt", JsonUtil.isoNow());
            body.add("quests", questsArr);
            return Reply.ok(body);
        } catch (FailException fe) {
            throw fe;
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Gagal membaca Jobs quests " + op.getName(), t);
            throw new FailException(503, "service-unavailable", "Failed to read Jobs quests.");
        }
    }

    public void refreshPublicSnapshot() {
        if (!isAvailable()) return;
        try {
            Class<?> jobsClass = Class.forName("com.gamingmesh.jobs.Jobs");
            Object jobsCollection = jobsClass.getMethod("getJobs").invoke(null);
            Class<?> actionTypeClass = Class.forName("com.gamingmesh.jobs.container.ActionType");
            Object[] actionValues = (Object[]) actionTypeClass.getMethod("values").invoke(null);

            JsonArray jobsArr = new JsonArray();
            if (jobsCollection instanceof Collection<?> jobs) {
                for (Object job : jobs) {
                    if (job == null) continue;
                    String name = String.valueOf(invokeNoArg(job, "getName"));
                    String iconId = extractIconId(invokeNoArg(job, "getGuiItem"), "iron_pickaxe");
                    int maxLevel = toInt(invokeNoArg(job, "getMaxLevel"), 200);
                    int workers = toInt(invokeAny(job, "getTotalPlayers"), 0);
                    String desc = JsonUtil.stripColors(String.valueOf(invokeAny(job, "getDescription")));
                    if ("null".equals(desc)) desc = "";

                    JsonObject actionsObj = new JsonObject();
                    Method getJobInfo = job.getClass().getMethod("getJobInfo", actionTypeClass);
                    for (Object at : actionValues) {
                        Object infoListObj = getJobInfo.invoke(job, at);
                        if (!(infoListObj instanceof Collection<?> infos) || infos.isEmpty()) continue;

                        JsonArray actArr = new JsonArray();
                        for (Object info : infos) {
                            if (info == null) continue;
                            String target = String.valueOf(invokeAny(info, "getName", "getConfigName"));
                            double money = JsonUtil.round2Double(toDouble(invokeAny(info, "getBaseIncome"), 0.0));
                            double points = JsonUtil.round2Double(toDouble(invokeAny(info, "getBasePoints"), 0.0));
                            double xp = JsonUtil.round2Double(toDouble(invokeAny(info, "getBaseXp"), 0.0));

                            JsonObject item = new JsonObject();
                            item.addProperty("target", target.toLowerCase(Locale.ROOT));
                            item.addProperty("label", prettify(target));
                            item.addProperty("money", money);
                            item.addProperty("points", points);
                            item.addProperty("xp", xp);
                            actArr.add(item);
                        }
                        if (!actArr.isEmpty()) {
                            actionsObj.add(at.toString().toLowerCase(Locale.ROOT), actArr);
                        }
                    }

                    JsonObject jo = new JsonObject();
                    jo.addProperty("name", name);
                    jo.addProperty("iconId", iconId);
                    jo.addProperty("maxLevel", maxLevel);
                    jo.addProperty("workers", workers);
                    jo.addProperty("description", desc);
                    jo.add("actions", actionsObj);
                    jobsArr.add(jo);
                }
            }

            JsonObject payload = new JsonObject();
            payload.addProperty("ok", true);
            payload.addProperty("capturedAt", JsonUtil.isoNow());
            payload.add("jobs", jobsArr);

            JsonObject hashBase = new JsonObject();
            hashBase.add("jobs", jobsArr);
            String etag = "\"" + JsonUtil.sha256Hex(JsonUtil.GSON.toJson(hashBase)).substring(0, 24) + "\"";
            this.cachedJobsSnapshot = new JobsSnapshot(payload, etag);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Gagal memperbarui snapshot katalog Jobs", t);
        }
    }

    public Reply getPublicJobs(String ifNoneMatch) {
        JobsSnapshot snap = this.cachedJobsSnapshot;
        if (snap == null) {
            throw new FailException(503, "service-unavailable", "Jobs catalog is not ready yet.");
        }
        if (ifNoneMatch != null && ifNoneMatch.trim().equals(snap.etag())) {
            return Reply.notModified(snap.etag());
        }
        return Reply.okPublic(snap.payload(), snap.etag());
    }

    public JsonObject buildLeaderboard(String jobFilter, int limit) {
        JsonObject out = new JsonObject();
        JsonArray globalArr = new JsonArray();
        JsonObject byJobObj = new JsonObject();

        Path dbPath = plugin.getDataFolder().toPath().resolveSibling("Jobs").resolve("jobs.sqlite.db");
        if (Files.isRegularFile(dbPath)) {
            querySqliteLeaderboard(dbPath, jobFilter, limit, globalArr, byJobObj);
        }

        out.add("global", globalArr);
        out.add("byJob", byJobObj);
        return out;
    }

    private void querySqliteLeaderboard(Path dbPath, String jobFilter, int limit, JsonArray globalArr, JsonObject byJobObj) {
        String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        try (Connection conn = DriverManager.getConnection(url)) {
            if (jobFilter == null || jobFilter.isBlank()) {
                String globalSql = """
                        SELECT u.username AS player, SUM(j.level) AS total_level, SUM(j.experience) AS total_xp
                        FROM jobs_jobs j
                        JOIN jobs_users u ON u.id = j.userid
                        GROUP BY u.id, u.username
                        ORDER BY total_level DESC, total_xp DESC
                        LIMIT ?
                        """;
                try (PreparedStatement ps = conn.prepareStatement(globalSql)) {
                    ps.setInt(1, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        int rank = 1;
                        while (rs.next()) {
                            JsonObject e = new JsonObject();
                            e.addProperty("rank", rank++);
                            e.addProperty("player", rs.getString("player"));
                            e.addProperty("level", rs.getInt("total_level"));
                            e.addProperty("xp", JsonUtil.round2Double(rs.getDouble("total_xp")));
                            globalArr.add(e);
                        }
                    }
                }
            }

            List<String> jobNames = new ArrayList<>();
            if (jobFilter != null && !jobFilter.isBlank()) {
                jobNames.add(jobFilter);
            } else {
                try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT job FROM jobs_jobs");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        jobNames.add(rs.getString(1));
                    }
                }
            }

            String perJobSql = """
                    SELECT u.username AS player, j.level AS level, j.experience AS xp
                    FROM jobs_jobs j
                    JOIN jobs_users u ON u.id = j.userid
                    WHERE LOWER(j.job) = LOWER(?)
                    ORDER BY j.level DESC, j.experience DESC
                    LIMIT ?
                    """;
            for (String jName : jobNames) {
                JsonArray arr = new JsonArray();
                try (PreparedStatement ps = conn.prepareStatement(perJobSql)) {
                    ps.setString(1, jName);
                    ps.setInt(2, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        int rank = 1;
                        while (rs.next()) {
                            JsonObject e = new JsonObject();
                            e.addProperty("rank", rank++);
                            e.addProperty("player", rs.getString("player"));
                            e.addProperty("level", rs.getInt("level"));
                            e.addProperty("xp", JsonUtil.round2Double(rs.getDouble("xp")));
                            arr.add(e);
                        }
                    }
                }
                byJobObj.add(jName.toLowerCase(Locale.ROOT), arr);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "SQLite leaderboard query gagal: " + t.getMessage());
        }
    }

    private Object fetchJobsPlayer(UUID uuid) throws Exception {
        Class<?> jobsClass = Class.forName("com.gamingmesh.jobs.Jobs");
        Object pm = jobsClass.getMethod("getPlayerManager").invoke(null);
        Object jPlayer = pm.getClass().getMethod("getJobsPlayer", UUID.class).invoke(pm, uuid);
        if (jPlayer == null) {
            jPlayer = pm.getClass().getMethod("getJobsPlayerOffline", UUID.class).invoke(pm, uuid);
        }
        return jPlayer;
    }

    private int readMaxJobs(Object jPlayer) {
        try {
            if (jPlayer != null) {
                Object val = invokeAny(jPlayer, "getMaxJobsAllowed");
                if (val instanceof Number n && n.intValue() > 0) return n.intValue();
            }
            Path gc = plugin.getDataFolder().toPath().resolveSibling("Jobs").resolve("generalConfig.yml");
            if (Files.isRegularFile(gc)) {
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(gc.toFile());
                return yml.getInt("max-jobs", 3);
            }
        } catch (Throwable ignored) {
        }
        return 3;
    }

    private double readPoints(Object jPlayer) {
        try {
            if (jPlayer == null) return 0.0;
            Object pd = invokeNoArg(jPlayer, "getPointsData");
            if (pd != null) {
                return toDouble(invokeAny(pd, "getCurrentPoints", "getPoints"), 0.0);
            }
        } catch (Throwable ignored) {
        }
        return 0.0;
    }

    private static double resolveMaxExp(Object prog, int level) {
        try {
            Method m = prog.getClass().getMethod("getMaxExperience", int.class);
            Object v = m.invoke(prog, level);
            return toDouble(v, 0.0);
        } catch (Throwable ignored) {
            return toDouble(invokeAny(prog, "getMaxExperience"), 0.0);
        }
    }

    private static int readDoneAmount(Object doneMapObj, Object objective, Object fallbackKey) {
        if (!(doneMapObj instanceof Map<?, ?> map)) return 0;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey() == objective || String.valueOf(e.getKey()).equals(String.valueOf(fallbackKey))) {
                return toInt(e.getValue(), 0);
            }
        }
        return 0;
    }

    private static String extractIconId(Object itemObj, String fallback) {
        if (itemObj instanceof ItemStack stack && !stack.getType().isAir()) {
            return stack.getType().getKey().getKey();
        }
        return fallback;
    }

    static double extractBonusPercent(Object jPlayer) {
        Object val = invokeAny(jPlayer, "getBonus", "getBoost");
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d)) {
                return JsonUtil.round2Double(Math.max(0.0, d));
            }
        }
        return 0.0;
    }

    static int extractRewardPoints(Object quest) {
        Object val = invokeAny(quest, "getRewardPoints", "getPointsReward", "getPoints");
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d > 0.0) {
                return (int) Math.round(d);
            }
        }
        return 0;
    }

    private static Object invokeNoArg(Object target, String method) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object invokeAny(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                return target.getClass().getMethod(name).invoke(target);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static int toInt(Object o, int def) {
        return (o instanceof Number n) ? n.intValue() : def;
    }

    private static long toLong(Object o, long def) {
        return (o instanceof Number n) ? n.longValue() : def;
    }

    private static double toDouble(Object o, double def) {
        return (o instanceof Number n) ? n.doubleValue() : def;
    }

    private static String prettify(String raw) {
        if (raw == null) return "";
        String[] parts = raw.replace(':', '_').split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }
}
