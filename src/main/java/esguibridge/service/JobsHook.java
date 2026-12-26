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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class JobsHook {

    private static final Pattern SAFE_SQL_IDENT = Pattern.compile("^[A-Za-z0-9_]+$");
    private static final Pattern CMD_MONEY_PATTERN = Pattern.compile(
            "(?:^|\\s)/?(?:cmi\\s+)?(?:eco|money)\\s+give\\s+\\S+\\s+\\$?([0-9][0-9,]*(?:\\.[0-9]+)?)(?!\\w)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CMD_POINTS_PATTERN = Pattern.compile(
            "(?:^|\\s)/?(?:jobs\\s+(?:givepoints|points\\s+add)|points\\s+give)\\s+\\S+\\s+([0-9][0-9,]*)(?!\\w)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DESC_MONEY_PATTERN = Pattern.compile(
            "(?:\\$([0-9][0-9,]*(?:\\.[0-9]+)?)|([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*(?:bucks|dollars|coins)\\b)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DESC_POINTS_PATTERN = Pattern.compile(
            "([0-9][0-9,]*)\\s*(?:job\\s*)?points?\\b",
            Pattern.CASE_INSENSITIVE
    );

    public record JobsSnapshot(JsonObject payload, String etag) {}

    record LeaderboardRow(String player, int level, double xp) {}

    record QuestReward(double money, int points) {}

    private final EsguiBridgePlugin plugin;
    private volatile JobsSnapshot cachedJobsSnapshot;
    private final java.util.concurrent.atomic.AtomicBoolean loggedQuestRewardDiag = new java.util.concurrent.atomic.AtomicBoolean(false);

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
                        QuestReward reward = extractQuestReward(quest);
                        double rewardMoney = reward.money();
                        if (rewardMoney == 0.0 && reward.points() == 0 && loggedQuestRewardDiag.compareAndSet(false, true)) {
                            List<String> getters = new ArrayList<>();
                            for (Method m : quest.getClass().getMethods()) {
                                String mn = m.getName().toLowerCase(Locale.ROOT);
                                if (m.getParameterCount() == 0 && (mn.contains("reward") || mn.contains("point") || mn.contains("money"))) {
                                    getters.add(m.getName());
                                }
                            }
                            plugin.getLogger().warning("Quest Jobs mengembalikan reward 0. Method kandidat pada " + quest.getClass().getSimpleName() + ": " + getters);
                        }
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
                        qo.addProperty("rewardPoints", reward.points());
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
        int safeLimit = Math.max(1, limit);

        Path dbPath = plugin.getDataFolder().toPath().resolveSibling("Jobs").resolve("jobs.sqlite.db");
        if (Files.isRegularFile(dbPath)) {
            querySqliteLeaderboard(dbPath, jobFilter, safeLimit, globalArr, byJobObj);
        }

        if (isAvailable() && globalArr.isEmpty() && byJobObj.isEmpty()) {
            populateLeaderboardFromApi(jobFilter, safeLimit, globalArr, byJobObj);
        }

        out.add("global", globalArr);
        out.add("byJob", byJobObj);
        return out;
    }

    private void querySqliteLeaderboard(Path dbPath, String jobFilter, int limit, JsonArray globalArr, JsonObject byJobObj) {
        String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        try (Connection conn = DriverManager.getConnection(url)) {
            Set<String> tables = listSqliteTables(conn);
            String jobsTable = pickTableName(tables, "_jobs");
            String usersTable = pickTableName(tables, "_users");
            String jobNamesTable = pickTableName(tables, "_jobNames");
            if (jobsTable == null || usersTable == null) {
                plugin.getLogger().warning("Skema SQLite Jobs tidak dikenali (tables=" + tables + "). Fallback ke API Jobs.");
                return;
            }

            Set<String> jobCols = listSqliteColumns(conn, jobsTable);
            Set<String> userCols = listSqliteColumns(conn, usersTable);
            Set<String> jobNameCols = jobNamesTable != null ? listSqliteColumns(conn, jobNamesTable) : Set.of();
            String sql = buildLeaderboardSql(jobsTable, usersTable, jobNamesTable, jobCols, userCols, jobNameCols);
            if (sql == null) {
                plugin.getLogger().warning("Kolom SQLite Jobs tidak lengkap (jobsCols=" + jobCols
                        + ", userCols=" + userCols + ", jobNamesCols=" + jobNameCols + "). Fallback ke API Jobs.");
                return;
            }

            Map<String, String> jobIdToName = Map.of();
            if (jobNamesTable != null) {
                String jnIdCol = pickColumnName(jobNameCols, "id", "jobid");
                String jnNameCol = pickColumnName(jobNameCols, "name", "job", "jobname");
                if (jnIdCol != null && jnNameCol != null) {
                    jobIdToName = loadJobNamesMap(conn, jobNamesTable, jnIdCol, jnNameCol);
                }
            }

            Map<String, List<LeaderboardRow>> byJobRows = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String player = rs.getString("player");
                    String jobName = rs.getString("job_name");
                    if (player == null || player.isBlank() || jobName == null || jobName.isBlank()) continue;
                    String mapped = jobIdToName.get(jobName.trim());
                    if (mapped != null && !mapped.isBlank()) {
                        jobName = mapped;
                    }
                    int level = rs.getInt("level");
                    double xp = rs.getDouble("xp");
                    if (!Double.isFinite(xp)) xp = 0.0;
                    String key = jobName.toLowerCase(Locale.ROOT);
                    byJobRows.computeIfAbsent(key, k -> new ArrayList<>()).add(new LeaderboardRow(player, level, xp));
                }
            }
            populateLeaderboardJson(byJobRows, jobFilter, limit, globalArr, byJobObj);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "SQLite leaderboard query gagal (" + dbPath.getFileName() + "): " + t.getMessage() + ". Fallback ke API Jobs.");
        }
    }

    private void populateLeaderboardFromApi(String jobFilter, int limit, JsonArray globalArr, JsonObject byJobObj) {
        try {
            Class<?> jobsClass = Class.forName("com.gamingmesh.jobs.Jobs");
            Object pm = jobsClass.getMethod("getPlayerManager").invoke(null);
            if (pm == null) return;

            Map<UUID, Object> playersMap = new LinkedHashMap<>();
            Object cached = invokeAny(pm, "getPlayers", "getPlayersCache");
            if (cached instanceof Map<?, ?> m) {
                for (Object v : m.values()) {
                    UUID id = extractPlayerUuid(v);
                    if (id != null) playersMap.put(id, v);
                }
            } else if (cached instanceof Collection<?> col) {
                for (Object v : col) {
                    UUID id = extractPlayerUuid(v);
                    if (id != null) playersMap.put(id, v);
                }
            }

            int offlineChecked = 0;
            for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
                if (op == null || op.getUniqueId() == null) continue;
                if (playersMap.containsKey(op.getUniqueId())) continue;
                if (offlineChecked >= 500) break;
                offlineChecked++;
                Object jp = fetchJobsPlayer(op.getUniqueId());
                if (jp != null) playersMap.put(op.getUniqueId(), jp);
            }

            Map<String, List<LeaderboardRow>> byJobRows = new LinkedHashMap<>();
            for (Map.Entry<UUID, Object> entry : playersMap.entrySet()) {
                Object jp = entry.getValue();
                if (jp == null) continue;
                String name = null;
                Object nameObj = invokeAny(jp, "getName", "getUserName");
                if (nameObj != null) name = String.valueOf(nameObj);
                if (name == null || name.isBlank() || "null".equals(name)) {
                    OfflinePlayer op = Bukkit.getOfflinePlayer(entry.getKey());
                    name = op.getName() != null ? op.getName() : entry.getKey().toString();
                }
                Object progListObj = invokeNoArg(jp, "getJobProgression");
                if (!(progListObj instanceof Collection<?> progs)) continue;
                for (Object prog : progs) {
                    if (prog == null) continue;
                    Object job = invokeNoArg(prog, "getJob");
                    if (job == null) continue;
                    String jobName = String.valueOf(invokeNoArg(job, "getName"));
                    if (jobName == null || jobName.isBlank() || "null".equals(jobName)) continue;
                    int level = toInt(invokeNoArg(prog, "getLevel"), 0);
                    double xp = toDouble(invokeAny(prog, "getExperience", "getExp"), 0.0);
                    if (!Double.isFinite(xp)) xp = 0.0;
                    String key = jobName.toLowerCase(Locale.ROOT);
                    byJobRows.computeIfAbsent(key, k -> new ArrayList<>()).add(new LeaderboardRow(name, level, xp));
                }
            }
            populateLeaderboardJson(byJobRows, jobFilter, limit, globalArr, byJobObj);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "API leaderboard Jobs gagal: " + t.getMessage());
        }
    }

    static void populateLeaderboardJson(
            Map<String, List<LeaderboardRow>> byJobRows,
            String jobFilter,
            int limit,
            JsonArray globalArr,
            JsonObject byJobObj
    ) {
        if (byJobRows == null || byJobRows.isEmpty()) return;
        int safeLimit = Math.max(1, limit);
        Comparator<LeaderboardRow> rankOrder = Comparator
                .comparingInt(LeaderboardRow::level).reversed()
                .thenComparing(Comparator.comparingDouble(LeaderboardRow::xp).reversed())
                .thenComparing(LeaderboardRow::player, String.CASE_INSENSITIVE_ORDER);

        if (jobFilter == null || jobFilter.isBlank()) {
            Map<String, double[]> totals = new HashMap<>(); // [0]=sumLevel, [1]=sumXp
            Map<String, String> displayNames = new HashMap<>();
            for (List<LeaderboardRow> rows : byJobRows.values()) {
                for (LeaderboardRow row : rows) {
                    String pk = row.player().toLowerCase(Locale.ROOT);
                    displayNames.putIfAbsent(pk, row.player());
                    double[] acc = totals.computeIfAbsent(pk, k -> new double[2]);
                    acc[0] += row.level();
                    acc[1] += row.xp();
                }
            }
            List<LeaderboardRow> globalRows = new ArrayList<>();
            for (Map.Entry<String, double[]> e : totals.entrySet()) {
                globalRows.add(new LeaderboardRow(displayNames.get(e.getKey()), (int) Math.round(e.getValue()[0]), e.getValue()[1]));
            }
            globalRows.sort(rankOrder);
            int rank = 1;
            for (LeaderboardRow r : globalRows) {
                if (rank > safeLimit) break;
                JsonObject o = new JsonObject();
                o.addProperty("rank", rank++);
                o.addProperty("player", r.player());
                o.addProperty("level", r.level());
                o.addProperty("xp", JsonUtil.round2Double(r.xp()));
                globalArr.add(o);
            }
        }

        String filterKey = (jobFilter == null || jobFilter.isBlank()) ? null : jobFilter.trim().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<LeaderboardRow>> entry : byJobRows.entrySet()) {
            String jKey = entry.getKey().toLowerCase(Locale.ROOT);
            if (filterKey != null && !filterKey.equals(jKey)) continue;
            List<LeaderboardRow> rows = new ArrayList<>(entry.getValue());
            rows.sort(rankOrder);
            JsonArray arr = new JsonArray();
            int rank = 1;
            for (LeaderboardRow r : rows) {
                if (rank > safeLimit) break;
                JsonObject o = new JsonObject();
                o.addProperty("rank", rank++);
                o.addProperty("player", r.player());
                o.addProperty("level", r.level());
                o.addProperty("xp", JsonUtil.round2Double(r.xp()));
                arr.add(o);
            }
            byJobObj.add(jKey, arr);
        }
    }

    static String buildLeaderboardSql(
            String jobsTable,
            String usersTable,
            String jobNamesTable,
            Set<String> jobCols,
            Set<String> userCols,
            Set<String> jobNameCols
    ) {
        if (jobsTable == null || usersTable == null) return null;
        if (!SAFE_SQL_IDENT.matcher(jobsTable).matches() || !SAFE_SQL_IDENT.matcher(usersTable).matches()) return null;

        String userIdCol = pickColumnName(userCols, "id", "userid");
        String userNameCol = pickColumnName(userCols, "username", "name", "player");
        String jobUserFkCol = pickColumnName(jobCols, "userid", "user_id");
        String jobLevelCol = pickColumnName(jobCols, "level");
        String jobXpCol = pickColumnName(jobCols, "experience", "exp");
        if (userIdCol == null || userNameCol == null || jobUserFkCol == null || jobLevelCol == null || jobXpCol == null) {
            return null;
        }

        String jobNameCol = pickColumnName(jobCols, "job", "jobname");
        if (jobNameCol != null) {
            return "SELECT u." + userNameCol + " AS player, j." + jobNameCol + " AS job_name, "
                    + "j." + jobLevelCol + " AS level, j." + jobXpCol + " AS xp "
                    + "FROM " + jobsTable + " j "
                    + "JOIN " + usersTable + " u ON u." + userIdCol + " = j." + jobUserFkCol;
        }

        String jobIdFkCol = pickColumnName(jobCols, "jobid", "job_id");
        if (jobIdFkCol != null && jobNamesTable != null && SAFE_SQL_IDENT.matcher(jobNamesTable).matches()) {
            String jnIdCol = pickColumnName(jobNameCols, "id", "jobid");
            String jnNameCol = pickColumnName(jobNameCols, "name", "job", "jobname");
            if (jnIdCol != null && jnNameCol != null) {
                return "SELECT u." + userNameCol + " AS player, jn." + jnNameCol + " AS job_name, "
                        + "j." + jobLevelCol + " AS level, j." + jobXpCol + " AS xp "
                        + "FROM " + jobsTable + " j "
                        + "JOIN " + usersTable + " u ON u." + userIdCol + " = j." + jobUserFkCol
                        + " JOIN " + jobNamesTable + " jn ON jn." + jnIdCol + " = j." + jobIdFkCol;
            }
        }
        return null;
    }

    static String pickTableName(Set<String> tables, String suffix) {
        if (tables == null || suffix == null || suffix.isBlank()) return null;
        String bare = suffix.startsWith("_") ? suffix.substring(1) : suffix;
        String bareLow = bare.toLowerCase(Locale.ROOT);
        String withUnderscoreLow = "_" + bareLow;
        String preferredPrefixed = "jobs_" + bareLow;

        String exactBare = null;
        String suffixed = null;
        for (String t : tables) {
            if (t == null || !SAFE_SQL_IDENT.matcher(t).matches()) continue;
            String low = t.toLowerCase(Locale.ROOT);
            if (low.equals(preferredPrefixed)) return t;
            if (exactBare == null && low.equals(bareLow)) {
                exactBare = t;
            } else if (suffixed == null && low.endsWith(withUnderscoreLow)) {
                suffixed = t;
            }
        }
        return exactBare != null ? exactBare : suffixed;
    }

    private static Map<String, String> loadJobNamesMap(Connection conn, String table, String idCol, String nameCol) {
        Map<String, String> map = new HashMap<>();
        if (!SAFE_SQL_IDENT.matcher(table).matches()) return map;
        String sql = "SELECT " + idCol + " AS id, " + nameCol + " AS name FROM " + table;
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString("id");
                String name = rs.getString("name");
                if (id != null && !id.isBlank() && name != null && !name.isBlank()) {
                    map.put(id.trim(), name.trim());
                }
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    static String pickColumnName(Set<String> columns, String... candidates) {
        if (columns == null || candidates == null) return null;
        for (String cand : candidates) {
            for (String col : columns) {
                if (col != null && SAFE_SQL_IDENT.matcher(col).matches() && col.equalsIgnoreCase(cand)) {
                    return col;
                }
            }
        }
        return null;
    }

    private static Set<String> listSqliteTables(Connection conn) throws Exception {
        Set<String> tables = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT name FROM sqlite_master WHERE type='table'");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String n = rs.getString(1);
                if (n != null && !n.isBlank()) tables.add(n);
            }
        }
        return tables;
    }

    private static Set<String> listSqliteColumns(Connection conn, String tableName) throws Exception {
        Set<String> cols = new HashSet<>();
        if (!SAFE_SQL_IDENT.matcher(tableName).matches()) return cols;
        try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(\"" + tableName + "\")");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String n = rs.getString("name");
                if (n != null && !n.isBlank()) cols.add(n);
            }
        }
        return cols;
    }

    private static UUID extractPlayerUuid(Object jobsPlayer) {
        Object id = invokeAny(jobsPlayer, "getUniqueId", "getPlayerUUID");
        if (id instanceof UUID u) return u;
        if (id instanceof String s) {
            try { return UUID.fromString(s); } catch (IllegalArgumentException ignored) {}
        }
        return null;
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
        Number val = invokeNumber(jPlayer, "getBonus", "getBoost");
        if (val != null) {
            double d = val.doubleValue();
            if (Double.isFinite(d)) {
                return JsonUtil.round2Double(Math.max(0.0, d));
            }
        }
        return 0.0;
    }

    static int extractRewardPoints(Object quest) {
        Number val = invokeNumber(quest, "getRewardPoints", "getPointsReward", "getPoints");
        if (val != null) {
            double d = val.doubleValue();
            if (Double.isFinite(d) && d > 0.0) {
                return (int) Math.min(Integer.MAX_VALUE, Math.round(d));
            }
        }
        return 0;
    }

    static QuestReward extractQuestReward(Object quest) {
        if (quest == null) return new QuestReward(0.0, 0);

        double money = 0.0;
        Number directMoney = invokeNumber(quest, "getRewardAmount", "getRewardMoney", "getMoneyReward", "getMoney");
        if (directMoney != null) {
            double d = directMoney.doubleValue();
            if (Double.isFinite(d) && d > 0.0) {
                money = d;
            }
        }

        int points = extractRewardPoints(quest);

        List<String> cmds = toStringList(invokeAny(quest, "getRewardCommands", "getCommands"));
        if (money == 0.0 && !cmds.isEmpty()) {
            money = sumPatternAmounts(cmds, CMD_MONEY_PATTERN);
        }
        if (points == 0 && !cmds.isEmpty()) {
            points = clampPoints(sumPatternAmounts(cmds, CMD_POINTS_PATTERN));
        }

        List<String> desc = toStringList(invokeAny(quest, "getRewardDesc", "getDescription"));
        if (money == 0.0 && !desc.isEmpty()) {
            money = sumPatternAmounts(desc, DESC_MONEY_PATTERN);
        }
        if (points == 0 && !desc.isEmpty()) {
            points = clampPoints(sumPatternAmounts(desc, DESC_POINTS_PATTERN));
        }

        return new QuestReward(JsonUtil.round2Double(money), points);
    }

    private static Number invokeNumber(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                Object v = target.getClass().getMethod(name).invoke(target);
                if (v instanceof Number n && Double.isFinite(n.doubleValue())) {
                    return n;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static List<String> toStringList(Object obj) {
        if (!(obj instanceof Collection<?> col) || col.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(col.size());
        for (Object item : col) {
            if (item != null) {
                out.add(JsonUtil.stripColors(String.valueOf(item)));
            }
        }
        return out;
    }

    private static double sumPatternAmounts(List<String> lines, Pattern pattern) {
        double sum = 0.0;
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            Matcher m = pattern.matcher(line);
            while (m.find()) {
                String raw = null;
                for (int g = 1; g <= m.groupCount(); g++) {
                    if (m.group(g) != null) {
                        raw = m.group(g);
                        break;
                    }
                }
                if (raw == null) continue;
                try {
                    double v = Double.parseDouble(raw.replace(",", ""));
                    if (Double.isFinite(v) && v > 0.0) {
                        double next = sum + v;
                        if (Double.isFinite(next)) sum = next;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return sum;
    }

    private static int clampPoints(double value) {
        if (!Double.isFinite(value) || value <= 0.0) return 0;
        return (int) Math.min(Integer.MAX_VALUE, Math.round(value));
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
