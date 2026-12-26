package esguibridge.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import esguibridge.EsguiBridgePlugin;
import esguibridge.util.JsonUtil;
import esguibridge.util.JsonUtil.FailException;
import esguibridge.util.JsonUtil.Reply;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

public final class LeaderboardService {

    private record BalEntry(String player, double balance) {}

    private final EsguiBridgePlugin plugin;
    private final OrderService orderService;
    private final JobsHook jobsHook;

    private volatile double cachedServerTotal = 0.0;
    private volatile List<BalEntry> cachedBaltop = List.of();

    public LeaderboardService(EsguiBridgePlugin plugin, OrderService orderService, JobsHook jobsHook) {
        this.plugin = plugin;
        this.orderService = orderService;
        this.jobsHook = jobsHook;
    }

    public void refreshBaltopOnMainThread() {
        Economy eco = orderService.getEconomy();
        if (eco == null) return;
        try {
            OfflinePlayer[] all = Bukkit.getOfflinePlayers();
            List<BalEntry> entries = new ArrayList<>(all.length);
            double sum = 0.0;
            for (OfflinePlayer op : all) {
                if (op.getName() == null || op.getName().isBlank()) continue;
                if (!op.hasPlayedBefore() && !op.isOnline()) continue;
                double bal = JsonUtil.round2Double(eco.getBalance(op));
                sum += bal;
                entries.add(new BalEntry(op.getName(), bal));
            }
            entries.sort(Comparator.comparingDouble(BalEntry::balance).reversed());
            this.cachedServerTotal = JsonUtil.round2Double(sum);
            this.cachedBaltop = entries.size() > 100 ? new ArrayList<>(entries.subList(0, 100)) : entries;
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "Gagal refresh baltop", t);
        }
    }

    public Reply getLeaderboard(String typeParam, String jobParam, String limitParam) {
        String type = (typeParam == null || typeParam.isBlank()) ? "all" : typeParam.trim().toLowerCase(Locale.ROOT);
        if (!type.equals("all") && !type.equals("baltop") && !type.equals("jobs")) {
            throw new FailException(400, "invalid-request", "type must be 'all', 'baltop', or 'jobs'.");
        }
        int limit = 25;
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                limit = Integer.parseInt(limitParam.trim());
            } catch (NumberFormatException e) {
                throw new FailException(400, "invalid-request", "Invalid limit parameter.");
            }
            if (limit < 1 || limit > 100) {
                throw new FailException(400, "invalid-request", "limit must be between 1 and 100.");
            }
        }

        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.addProperty("capturedAt", JsonUtil.isoNow());

        if (type.equals("all") || type.equals("baltop")) {
            JsonObject baltopObj = new JsonObject();
            baltopObj.addProperty("serverTotal", cachedServerTotal);
            JsonArray arr = new JsonArray();
            List<BalEntry> snap = cachedBaltop;
            int max = Math.min(limit, snap.size());
            for (int i = 0; i < max; i++) {
                BalEntry be = snap.get(i);
                JsonObject o = new JsonObject();
                o.addProperty("rank", i + 1);
                o.addProperty("player", be.player());
                o.addProperty("balance", be.balance());
                arr.add(o);
            }
            baltopObj.add("entries", arr);
            body.add("baltop", baltopObj);
        }

        if (type.equals("all") || type.equals("jobs")) {
            if (!jobsHook.isAvailable()) {
                if (type.equals("jobs")) {
                    throw new FailException(503, "service-unavailable", "Jobs plugin is not active.");
                }
            } else {
                body.add("jobsTop", jobsHook.buildLeaderboard(jobParam, limit));
            }
        }

        return Reply.ok(body);
    }
}
