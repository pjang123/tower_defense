package com.pauljang.towerDefense.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.pauljang.towerDefense.TowerDefense;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.scheduler.BukkitTask;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Records one match as JSON Lines in {@code plugins/Tower_Defense/match-logs/}: one event per line, in
 * order. The format is documented in the README under "Match logs".
 *
 * <p>{@code tick} counts from the moment the match went live (the start of the build phase). A file with
 * no {@code match_end} or {@code match_aborted} line was cut off, e.g. by a server crash. Logging must
 * never break a match, so an I/O error only logs a warning and stops this file.
 */
public final class MatchLog {

    private static final int FORMAT_VERSION = 1;
    private static final long SNAPSHOT_INTERVAL_TICKS = GameClock.seconds(5);
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final DateTimeFormatter FILE_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private final TowerDefense plugin;
    private final Match match;
    private final long originTick = GameClock.now();
    private BufferedWriter writer;
    private BukkitTask snapshotTask;

    private MatchLog(TowerDefense plugin, Match match) {
        this.plugin = plugin;
        this.match = match;
    }

    /** Starts logging a match that just went live. Does nothing if {@code match-log.enabled} is false. */
    static void start(TowerDefense plugin, Match match) {
        if (!plugin.getConfig().getBoolean("match-log.enabled", true)) return;
        MatchLog log = new MatchLog(plugin, match);
        Instant now = Instant.now();
        try {
            Path dir = plugin.getDataFolder().toPath().resolve("match-logs");
            Files.createDirectories(dir);
            log.writer = Files.newBufferedWriter(dir.resolve(
                    FILE_TIME.format(now) + "_" + match.getMatchId().toString().substring(0, 8) + ".jsonl"));
        } catch (IOException e) {
            plugin.getLogger().warning("Could not create the match log: " + e.getMessage());
            return;
        }
        match.setLog(log);

        List<Object> players = new ArrayList<>();
        for (UUID id : match.getPlayers()) {
            OfflinePlayer p = Bukkit.getOfflinePlayer(id);
            players.add(fields("player", id.toString(), "name", p.getName(),
                    "arena", match.getPlayerArenas().get(id), "gold", match.getPlayerGold().get(id)));
        }
        log.event("match_start",
                "format", FORMAT_VERSION,
                "match_id", match.getMatchId().toString(),
                "started_at", now.toString(),
                "plugin_version", plugin.getDescription().getVersion(),
                "map", match.getMapData().getId(),
                "single_player", match.getMapData().isSinglePlayer(),
                "difficulty", match.getDifficulty().name(),
                "mode", match.getMode().name(),
                "castle_health", match.getArenaHealth(),
                "players", players);
        log.snapshotTask = Bukkit.getScheduler().runTaskTimer(plugin, log::snapshot, 0L, SNAPSHOT_INTERVAL_TICKS);
    }

    /** Writes one event. {@code keyValues} alternates field names and JSON-friendly values. */
    public void event(String type, Object... keyValues) {
        if (writer == null) return;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("tick", GameClock.now() - originTick);
        line.put("event", type);
        line.putAll(fields(keyValues));
        try {
            writer.write(GSON.toJson(line));
            writer.write('\n');
        } catch (IOException e) {
            fail(e);
        }
    }

    /** Stops the snapshots and closes the file. Safe to call more than once. */
    void close() {
        if (snapshotTask != null) snapshotTask.cancel();
        if (writer == null) return;
        try {
            writer.close();
        } catch (IOException e) {
            plugin.getLogger().warning("Could not finish the match log: " + e.getMessage());
        }
        writer = null;
    }

    boolean isOpen() {
        return writer != null;
    }

    private void snapshot() {
        if (writer == null || match.getCurrentState() != GameState.ACTIVE) return;
        Map<String, Integer> mobs = new LinkedHashMap<>();
        for (var mob : match.getActiveMobs()) mobs.merge(mob.getArena(), 1, Integer::sum);
        event("snapshot",
                "wave", plugin.getWaveManager().getCurrentWave(match),
                "castle_health", match.getArenaHealth(),
                "mobs_alive", mobs,
                "mob_damage_taken", match.getMobDamageTaken(),
                "players", playerStats());
        try {
            if (writer != null) writer.flush(); // a crash loses at most one interval
        } catch (IOException e) {
            fail(e);
        }
    }

    /** Current economy and running totals for every player. */
    List<Object> playerStats() {
        List<Object> players = new ArrayList<>();
        for (UUID id : match.getPlayers()) {
            players.add(fields("player", id.toString(),
                    "gold", match.getPlayerGold().getOrDefault(id, 0),
                    "xp", match.getPlayerExp().getOrDefault(id, 0),
                    "gold_earned", match.getTotalGoldEarned().getOrDefault(id, 0),
                    "xp_earned", match.getTotalExpEarned().getOrDefault(id, 0),
                    "mobs_sent", match.getMobsSpawned().getOrDefault(id, 0),
                    "mobs_killed", match.getMobsKilled().getOrDefault(id, 0),
                    "damage_dealt", match.getDamageDealt().getOrDefault(id, 0.0)));
        }
        return players;
    }

    private void fail(IOException e) {
        plugin.getLogger().warning("Match log stopped: " + e.getMessage());
        close();
    }

    private static Map<String, Object> fields(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) map.put((String) keyValues[i], keyValues[i + 1]);
        return map;
    }
}
