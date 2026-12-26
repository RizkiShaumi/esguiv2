package esguibridge.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderServiceShopTest {

    @Test
    void loadsNestedSectionMetaCaseInsensitively(@TempDir Path tempDir) throws IOException {
        Path nested = tempDir.resolve("blocks").resolve("Wood.yml");
        Files.createDirectories(nested.getParent());
        Files.writeString(nested, """
                item:
                  material: "minecraft:OAK_LOG"
                  displayname: "&6Wood Blocks"
                hidden: false
                sub-section: true
                """);
        Path catchAll = tempDir.resolve("Z_EverythingElse.yml");
        Files.writeString(catchAll, """
                item:
                  material: AIR
                  displayname: "Everything Else"
                hidden: true
                """);

        Map<String, OrderService.SectionMeta> map = OrderService.loadSectionMetaFromYaml(tempDir);
        OrderService.SectionMeta wood = map.get("wood");
        assertNotNull(wood);
        assertEquals("Wood Blocks", wood.label());
        assertEquals("oak_log", wood.iconId());
        assertFalse(wood.hidden());
        assertTrue(wood.subSection());

        OrderService.SectionMeta z = map.get("z_everythingelse");
        assertNotNull(z);
        assertNull(z.iconId()); // AIR ignored so fallback picks first valid item
        assertTrue(z.hidden());
    }

    @Test
    void resolvesSectionIconFallingBackToFirstItemBeforeChest() {
        OrderService.SectionMeta withIcon = new OrderService.SectionMeta("Wood", "oak_log", false, false);
        OrderService.SectionMeta emptyIcon = new OrderService.SectionMeta("Stone", null, false, false);

        assertEquals("oak_log", OrderService.resolveSectionIconId(withIcon, "stone"));
        assertEquals("cobblestone", OrderService.resolveSectionIconId(emptyIcon, "COBBLESTONE"));
        assertEquals("cobblestone", OrderService.resolveSectionIconId(null, "cobblestone"));
        assertEquals("chest", OrderService.resolveSectionIconId(null, null));
        assertEquals("chest", OrderService.resolveSectionIconId(emptyIcon, "air"));
    }

    @Test
    void deduplicatesExactRawPathsAndDisambiguatesCollidingLeafPaths() {
        Set<String> seenRaw = new HashSet<>();
        Set<String> usedPaths = new HashSet<>();

        String first = OrderService.resolveUniqueShopPath(
                "decorative_blocks", "decorative_blocks.pages.page1.items.gray_stained_glass", seenRaw, usedPaths);
        String exactDup = OrderService.resolveUniqueShopPath(
                "decorative_blocks", "decorative_blocks.pages.page1.items.gray_stained_glass", seenRaw, usedPaths);
        String secondDifferentRaw = OrderService.resolveUniqueShopPath(
                "decorative_blocks", "decorative_blocks.pages.page2.items.gray_stained_glass", seenRaw, usedPaths);

        assertEquals("decorative_blocks/gray_stained_glass", first);
        assertNull(exactDup);
        assertNotNull(secondDifferentRaw);
        assertEquals("decorative_blocks/gray_stained_glass_2", secondDifferentRaw);
        assertTrue(usedPaths.contains(first.toLowerCase()));
        assertTrue(usedPaths.contains(secondDifferentRaw.toLowerCase()));
    }

    @Test
    void hidesEverythingElseAndNonSubsectionHiddenSectionsOnly() {
        assertTrue(OrderService.isHiddenSection("Z_EverythingElse", false, false, false));
        assertTrue(OrderService.isHiddenSection("admin_shop", false, true, false));
        assertTrue(OrderService.isHiddenSection("secret", false, true, false));
        assertTrue(OrderService.isHiddenSection("secret", true, false, false));
        assertFalse(OrderService.isHiddenSection("wood", true, false, true)); // sub-section stays visible
        assertFalse(OrderService.isHiddenSection("wood", true, true, true)); // YAML hidden + sub-section stays visible
        assertFalse(OrderService.isHiddenSection("ores", false, false, false));
    }

    @Test
    void resolvesOrderFromSubsectionViaPathMapAndNormalizedFallback() {
        record FakeItem(String itemPath) {}
        FakeItem oakLog = new FakeItem("wood.pages.page1.items.oak_log");
        FakeItem birchLog = new FakeItem("wood.pages.page2.items.oak_log");
        java.util.List<FakeItem> items = java.util.List.of(oakLog, birchLog);
        Map<String, String> pathToRaw = Map.of(
                "wood/oak_log", "wood.pages.page1.items.oak_log",
                "wood/oak_log_2", "wood.pages.page2.items.oak_log"
        );

        assertEquals(oakLog, OrderService.findShopItemByPath("wood", "wood/oak_log", pathToRaw, items, FakeItem::itemPath));
        assertEquals(birchLog, OrderService.findShopItemByPath("wood", "wood/oak_log_2", pathToRaw, items, FakeItem::itemPath));
        assertEquals(oakLog, OrderService.findShopItemByPath("wood", "wood/oak_log", Map.of(), items, FakeItem::itemPath));
        assertNull(OrderService.findShopItemByPath("wood", "wood/missing", pathToRaw, items, FakeItem::itemPath));
    }
}
