package esguibridge.service;

import com.google.gson.JsonObject;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class QuestsHookTest {

    @Test
    void parsesSupportedMoneyCommandsAndIgnoresNonMoneyRewards() {
        double total = QuestsHook.parseRewardMoney(List.of(
                "eco give %player% 1,500.50",
                "/money  give %player% $250",
                "cmi money give {player} 99.5",
                "give %player% diamond 5",
                "lp user %player% parent add vip",
                "eco give %player% -10",
                "eco give %player% NaN"
        ));
        assertEquals(1850.0, total, 0.0001);
    }

    @Test
    void sumsMultipleMoneyRewardsAndHandlesEmptyList() {
        assertEquals(0.0, QuestsHook.parseRewardMoney(List.of()), 0.0001);
        assertEquals(750.25, QuestsHook.parseRewardMoney(List.of(
                "eco give %player% 500",
                "money give %player% 250.25"
        )), 0.0001);
    }

    @Test
    void unwrapsCategoriesRootNodeAndReadsDisplayMetadata(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("categories.yml");
        Files.writeString(file, """
                categories:
                  mingguan:
                    display:
                      name: "&e&lMingguan"
                      type: "CLOCK"
                  harian:
                    display:
                      name: "&a&lHarian"
                      type: "minecraft:SUNFLOWER"
                  pemula:
                    display:
                      name: "&bPemula"
                      type: "WOODEN_PICKAXE"
                """);
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        Map<String, JsonObject> cats = QuestsHook.parseCategoriesYaml(yml);

        assertFalse(cats.containsKey("categories"));
        assertEquals(3, cats.size());

        JsonObject mingguan = cats.get("mingguan");
        assertNotNull(mingguan);
        assertEquals("Mingguan", mingguan.get("name").getAsString());
        assertEquals("clock", mingguan.get("iconId").getAsString());

        JsonObject harian = cats.get("harian");
        assertNotNull(harian);
        assertEquals("Harian", harian.get("name").getAsString());
        assertEquals("sunflower", harian.get("iconId").getAsString());

        JsonObject pemula = cats.get("pemula");
        assertNotNull(pemula);
        assertEquals("Pemula", pemula.get("name").getAsString());
        assertEquals("wooden_pickaxe", pemula.get("iconId").getAsString());
    }

    @Test
    void supportsFlatCategoriesYamlWithoutRootWrapper(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("categories.yml");
        Files.writeString(file, """
                survival:
                  display:
                    name: "&6Survival"
                    type: "IRON_SWORD"
                """);
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        Map<String, JsonObject> cats = QuestsHook.parseCategoriesYaml(yml);

        assertEquals(1, cats.size());
        assertEquals("Survival", cats.get("survival").get("name").getAsString());
        assertEquals("iron_sword", cats.get("survival").get("iconId").getAsString());
    }
}
