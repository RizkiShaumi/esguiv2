package esguibridge.service;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
