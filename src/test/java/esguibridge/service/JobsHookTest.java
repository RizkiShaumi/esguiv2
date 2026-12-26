package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JobsHookTest {

    static final class StubQuestWithPoints {
        public double getRewardPoints() { return 12.6; }
    }

    static final class StubQuestAltPoints {
        public int getPointsReward() { return 25; }
    }

    static final class StubQuestEmpty {}

    static final class StubPlayerWithBonus {
        public double getBonus() { return 15.5; }
    }

    static final class StubPlayerBadBonus {
        public double getBonus() { return Double.NaN; }
    }

    static final class StubQuestWithCommands {
        public double getRewardAmount() { return 0.0; }
        public List<String> getRewardCommands() {
            return List.of(
                    "money give [playerName] 1,250.50",
                    "eco give [playerName] 249.50",
                    "jobs givepoints [playerName] 15",
                    "msg [playerName] Completed!"
            );
        }
    }

    static final class StubQuestWithDescOnly {
        public List<String> getRewardDesc() {
            return List.of(
                    "Break 300 Oak wood",
                    "Get $500.25 and 10 job points!"
            );
        }
    }

    static final class StubQuestNullFirstGetter {
        public Double getRewardAmount() { return null; }
        public double getRewardMoney() { return 300.0; }
        public Double getRewardPoints() { return null; }
        public int getPointsReward() { return 20; }
    }

    static final class StubPlayerNullBonusFallbackBoost {
        public Double getBonus() { return null; }
        public double getBoost() { return 12.5; }
    }

    @Test
    void extractsRewardPointsWithSafeFallbacks() {
        assertEquals(13, JobsHook.extractRewardPoints(new StubQuestWithPoints()));
        assertEquals(25, JobsHook.extractRewardPoints(new StubQuestAltPoints()));
        assertEquals(0, JobsHook.extractRewardPoints(new StubQuestEmpty()));
        assertEquals(0, JobsHook.extractRewardPoints(null));
    }

    @Test
    void extractsBonusPercentWithSafeFallbacks() {
        assertEquals(15.5, JobsHook.extractBonusPercent(new StubPlayerWithBonus()), 0.0001);
        assertEquals(12.5, JobsHook.extractBonusPercent(new StubPlayerNullBonusFallbackBoost()), 0.0001);
        assertEquals(0.0, JobsHook.extractBonusPercent(new StubPlayerBadBonus()), 0.0001);
        assertEquals(0.0, JobsHook.extractBonusPercent(null), 0.0001);
    }

    @Test
    void extractsQuestMoneyAndPointsFromCommandsDescriptionAndFallbackGetters() {
        JobsHook.QuestReward fromCmds = JobsHook.extractQuestReward(new StubQuestWithCommands());
        assertEquals(1500.0, fromCmds.money(), 0.0001);
        assertEquals(15, fromCmds.points());

        JobsHook.QuestReward fromDesc = JobsHook.extractQuestReward(new StubQuestWithDescOnly());
        assertEquals(500.25, fromDesc.money(), 0.0001);
        assertEquals(10, fromDesc.points());

        JobsHook.QuestReward fromFallback = JobsHook.extractQuestReward(new StubQuestNullFirstGetter());
        assertEquals(300.0, fromFallback.money(), 0.0001);
        assertEquals(20, fromFallback.points());

        JobsHook.QuestReward empty = JobsHook.extractQuestReward(new StubQuestEmpty());
        assertEquals(0.0, empty.money(), 0.0001);
        assertEquals(0, empty.points());
    }

    @Test
    void picksPreferredUnprefixedAndPrefixedSqliteTablesAndColumns() {
        Set<String> unprefixed = Set.of(
                "worlds", "log", "blocks", "jobs", "archive",
                "sqlite_sequence", "users", "limits", "jobNames", "exploreData", "points"
        );
        assertEquals("jobs", JobsHook.pickTableName(unprefixed, "_jobs"));
        assertEquals("users", JobsHook.pickTableName(unprefixed, "_users"));
        assertEquals("jobNames", JobsHook.pickTableName(unprefixed, "_jobNames"));

        assertEquals("jobs_jobs", JobsHook.pickTableName(Set.of("jobs_archive", "jobs_jobs", "jobs_jobNames"), "_jobs"));
        assertEquals("custom_jobs", JobsHook.pickTableName(Set.of("custom_jobs", "custom_users", "custom_log"), "_jobs"));
        assertEquals("custom_users", JobsHook.pickTableName(Set.of("custom_jobs", "custom_users"), "_users"));
        assertNull(JobsHook.pickTableName(Set.of("other_table"), "_jobs"));

        assertEquals("experience", JobsHook.pickColumnName(Set.of("id", "userid", "level", "experience"), "experience", "exp"));
        assertEquals("exp", JobsHook.pickColumnName(Set.of("id", "userid", "level", "exp"), "experience", "exp"));
        assertEquals("name", JobsHook.pickColumnName(Set.of("id", "name"), "username", "name", "player"));
        assertNull(JobsHook.pickColumnName(Set.of("id", "foo"), "username", "name"));
    }

    @Test
    void buildsSqliteLeaderboardSqlForDirectJobColumnAndJobNamesJoin() {
        String directSql = JobsHook.buildLeaderboardSql(
                "jobs", "users", null,
                Set.of("id", "userid", "job", "level", "experience"),
                Set.of("id", "username"),
                Set.of()
        );
        assertEquals(
                "SELECT u.username AS player, j.job AS job_name, j.level AS level, j.experience AS xp "
                        + "FROM jobs j JOIN users u ON u.id = j.userid",
                directSql
        );

        String joinSql = JobsHook.buildLeaderboardSql(
                "jobs", "users", "jobNames",
                Set.of("id", "userid", "jobid", "level", "exp"),
                Set.of("id", "username"),
                Set.of("id", "name")
        );
        assertEquals(
                "SELECT u.username AS player, jn.name AS job_name, j.level AS level, j.exp AS xp "
                        + "FROM jobs j JOIN users u ON u.id = j.userid JOIN jobNames jn ON jn.id = j.jobid",
                joinSql
        );

        assertNull(JobsHook.buildLeaderboardSql(
                "jobs", "users", null,
                Set.of("id", "userid", "jobid", "level", "exp"),
                Set.of("id", "username"),
                Set.of()
        ));
    }

    @Test
    void aggregatesLeaderboardRowsDeterministicallyWithJobFilterAndLimit() {
        Map<String, List<JobsHook.LeaderboardRow>> byJob = Map.of(
                "miner", List.of(
                        new JobsHook.LeaderboardRow("Alice", 18, 120.5),
                        new JobsHook.LeaderboardRow("Bob", 18, 250.0)
                ),
                "crafter", List.of(
                        new JobsHook.LeaderboardRow("Alice", 14, 50.0)
                ),
                "fisherman", List.of(
                        new JobsHook.LeaderboardRow("Alice", 24, 10.0)
                )
        );
        JsonArray globalArr = new JsonArray();
        JsonObject byJobObj = new JsonObject();

        JobsHook.populateLeaderboardJson(byJob, null, 10, globalArr, byJobObj);

        assertEquals(2, globalArr.size());
        assertEquals("Alice", globalArr.get(0).getAsJsonObject().get("player").getAsString());
        assertEquals(56, globalArr.get(0).getAsJsonObject().get("level").getAsInt());
        assertEquals(180.5, globalArr.get(0).getAsJsonObject().get("xp").getAsDouble(), 0.0001);
        assertEquals("Bob", globalArr.get(1).getAsJsonObject().get("player").getAsString());
        assertEquals("Bob", byJobObj.getAsJsonArray("miner").get(0).getAsJsonObject().get("player").getAsString());
        assertEquals(1, byJobObj.getAsJsonArray("miner").get(0).getAsJsonObject().get("rank").getAsInt());

        JsonArray filteredGlobal = new JsonArray();
        JsonObject filteredByJob = new JsonObject();
        JobsHook.populateLeaderboardJson(byJob, "Miner", 1, filteredGlobal, filteredByJob);
        assertEquals(0, filteredGlobal.size());
        assertEquals(1, filteredByJob.size());
        assertEquals(1, filteredByJob.getAsJsonArray("miner").size());
        assertEquals("Bob", filteredByJob.getAsJsonArray("miner").get(0).getAsJsonObject().get("player").getAsString());
    }
}
