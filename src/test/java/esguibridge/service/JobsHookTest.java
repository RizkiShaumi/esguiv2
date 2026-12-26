package esguibridge.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
        assertEquals(0.0, JobsHook.extractBonusPercent(new StubPlayerBadBonus()), 0.0001);
        assertEquals(0.0, JobsHook.extractBonusPercent(null), 0.0001);
    }
}
