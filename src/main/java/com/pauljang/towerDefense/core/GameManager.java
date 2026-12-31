package com.pauljang.towerDefense.core;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.Collection;


import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.bots.BotLevel;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Player;
import org.bukkit.entity.ArmorStand;

public class GameManager {
    private final TowerDefense plugin;
    private final com.pauljang.towerDefense.orchestration.OrchestrationService orchestration;
    
    // Concurrent match management
    private final Map<UUID, Match> activeMatches = new HashMap<>();
    private final Map<UUID, Match> playerToMatch = new HashMap<>();
    // Match ids whose end-of-game sequence has already fired / whose world teardown has run, so the
    // splash + stats display and world deletion each happen exactly once.
    private final java.util.Set<UUID> finishedMatches = new java.util.HashSet<>();
    private final java.util.Set<UUID> tornDownMatches = new java.util.HashSet<>();

    // Map of player UUID -> (upgrade chain -> tier)
    private final Map<UUID, Map<String, Integer>> playerMobTiers = new HashMap<>();
    // Map of player UUID -> (upgrade chain -> set of unlocked tiers); tier 1 is always unlocked implicitly
    private final Map<UUID, Map<String, java.util.Set<Integer>>> playerUnlockedTiers = new HashMap<>();

    private GameState currentState = null;

    private int maxCastleHealth = 1000;
    private int matchSize = 8;
    private final Map<String, Integer> arenaHealth = new HashMap<>();
    private final Map<String, Map<String, Long>> activeSpells = new HashMap<>();
    private final Map<Location, Material> originalFloorBlocks = new HashMap<>();
    private final Map<String, java.util.List<ArmorStand>> castleHolograms = new HashMap<>();
    private BossBar castleBossBar = null;

    private java.util.UUID pendingChallenger = null;
    private java.util.UUID pendingChallengeTarget = null;
    private long challengeTimestamp = 0L;
    
    private final java.util.Map<java.util.UUID, Integer> playerGold = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, Integer> playerExp = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, java.util.Set<com.pauljang.towerDefense.entities.PresetMobType>> playerUnlockedMobs = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, Integer> goldGenLevels = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, Integer> swordLevels = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, Integer> bowLevels = new java.util.HashMap<>();
    private final java.util.Map<java.util.UUID, String> playerArenas = new java.util.HashMap<>();
    private final java.util.List<java.util.UUID> matchQueue = new java.util.ArrayList<>();

    // The single arena a lone player occupies in single-player mode. The player and the wave engine
    // (WaveManager) MUST agree on this, or the player spawns on an empty lane and cannot fight the
    // mobs. Single-player maps must author their track/plots/castle under this arena.
    public static final String SINGLE_PLAYER_ARENA = "1";
    private org.bukkit.scheduler.BukkitTask lobbyQueueTask = null;
    private int lobbyQueueSecondsLeft = 0;

    // Pending action-bar gains, flushed once per second to avoid chat flooding from many kills.
    private final Map<UUID, Integer> pendingGold = new HashMap<>();
    private final Map<UUID, Integer> pendingExp = new HashMap<>();

    // Dynamic spell pricing: track the last cast time and current cost multiplier per spell per player.
    // Each successive cast of a spell doubles its cost; the cost resets after 10s without casting it.
    private final Map<UUID, Map<String, Long>> lastSpellCast = new HashMap<>();
    private final Map<UUID, Map<String, Integer>> spellCostMultiplier = new HashMap<>();
    // Last time the player cast ANY spell, used to enforce a global 0.5s anti-spam cooldown.
    private final Map<UUID, Long> lastAnySpellCast = new HashMap<>();

    // Cooldown windows (ticks): global anti-spam between any spells, and the long Freeze-specific cooldown.
    private static final long GLOBAL_SPELL_COOLDOWN_TICKS = 10L;
    private static final long SPELL_PRICE_RESET_TICKS = GameClock.seconds(10);
    private static final long FREEZE_COOLDOWN_TICKS = GameClock.seconds(30);

    // Armageddon mode: triggers game.armageddon-minutes into a match, with a chat countdown beginning
    // ARMAGEDDON_WARN_SECONDS earlier. Countdown announcements fire as each of these thresholds
    // (seconds-remaining) is crossed.
    private static final long ARMAGEDDON_WARN_SECONDS = 5 * 60;
    private static final long[] ARMAGEDDON_COUNTDOWN_THRESHOLDS = {300, 240, 180, 120, 60, 30, 10, 5, 4, 3, 2, 1};
    private final java.util.Random random = new java.util.Random();

    /**
     * Returns the current tier for a given upgrade chain for the player.
     * If no tier is stored, defaults to 1.
     */
    public int getMobTier(UUID playerId, String upgradeChain) {
        return playerMobTiers
                .getOrDefault(playerId, Collections.emptyMap())
                .getOrDefault(upgradeChain, 1);
    }

    /**
     * Sets the tier for a given upgrade chain for the player.
     */
    public void setMobTier(UUID playerId, String upgradeChain, int tier) {
        playerMobTiers.computeIfAbsent(playerId, k -> new HashMap<>()).put(upgradeChain, tier);
    }

    /** Tier 1 is always unlocked; higher tiers require explicit unlock via XP. */
    public boolean isTierUnlocked(UUID playerId, String chain, int tier) {
        if (tier <= 1) return true;
        return playerUnlockedTiers
                .getOrDefault(playerId, Collections.emptyMap())
                .getOrDefault(chain.toLowerCase(), Collections.emptySet())
                .contains(tier);
    }

    /** Whether the player has unlocked every tier of this mob. Tiers can only be unlocked in order. */
    public boolean isMastered(UUID playerId, String chain) {
        return isTierUnlocked(playerId, chain, 5);
    }

    /** Tells everyone in the match about a mastered mob, so the other team can change its towers. */
    public void announceMastery(Player player, String chain) {
        Match match = playerToMatch.get(player.getUniqueId());
        com.pauljang.towerDefense.entities.Mastery buff = com.pauljang.towerDefense.entities.Mastery.of(chain);
        if (match == null || buff == null) return;
        match.logEvent("mob_mastery", "player", player.getUniqueId().toString(), "mob", chain, "buff", buff.name().toLowerCase());
        String mob = plugin.getMobManager().getChainDisplayName(chain);
        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p == null) continue;
            boolean own = p.equals(player);
            p.sendMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "[Mastery] " + ChatColor.YELLOW + (own ? "You" : player.getName()) + " mastered the "
                    + mob + "! " + ChatColor.WHITE + "All mobs " + (own ? "you" : "they") + " send from now on " + buff.describe(1) + ".");
            p.playSound(p.getLocation(), own ? Sound.UI_TOAST_CHALLENGE_COMPLETE : Sound.BLOCK_NOTE_BLOCK_BELL, 0.8f, 1.0f);
        }
    }

    public void unlockTier(UUID playerId, String chain, int tier) {
        playerUnlockedTiers
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(chain.toLowerCase(), k -> new java.util.HashSet<>())
                .add(tier);
    }

    public void startMatch(List<UUID> playerIds, com.pauljang.towerDefense.data.MapManager.MapData mapData) {
        startMatch(playerIds, mapData, Difficulty.NORMAL);
    }

    public void startMatch(List<UUID> playerIds, com.pauljang.towerDefense.data.MapManager.MapData mapData,
                           Difficulty difficulty) {
        startMatch(playerIds, mapData, difficulty, MatchMode.STANDARD);
    }

    public void startMatch(List<UUID> playerIds, com.pauljang.towerDefense.data.MapManager.MapData mapData,
                           Difficulty difficulty, MatchMode mode) {
        // Match-server orchestration: when enabled, this lobby does not run the match in-process — it
        // provisions an ephemeral container and signals the proxy to route the players there instead of
        // cloning the world locally below. Default-off, so the classic single-server flow is unchanged.
        if (orchestration.isEnabled()) {
            String matchId = java.util.UUID.randomUUID().toString().substring(0, 8);
            plugin.getLogger().info("[orchestration] delegating match " + matchId + " (" + mapData.getId()
                    + ") to a container for " + playerIds.size() + " player(s)");
            orchestration.provisionAndRoute(matchId, mapData.getId(), mapData.isSinglePlayer(), mode.name(), playerIds);
            return;
        }
        // Finished matches linger so players can read their stats. Tear them down before loading a new
        // one: the plots/waypoints/HUD are shared, so a late teardown would wipe the new match's copy.
        for (Match old : new ArrayList<>(activeMatches.values())) {
            if (finishedMatches.contains(old.getMatchId())) endMatch(old);
        }
        Match match = new Match(plugin, mapData);
        // Set before any addPlayer call so starting gold is scaled for the chosen difficulty.
        match.setDifficulty(difficulty);
        match.setMode(mode);
        activeMatches.put(match.getMatchId(), match);

        // The singleton subsystems (tower firing in TowerManager, mob combat/gold in MobListener,
        // and the passive-income/spell tickers in this class) all gate on the global currentState.
        // The new per-match flow tracks state on the Match, so we must also drive the global state
        // or the game never "wakes up" after players are teleported in.
        currentState = GameState.STARTING;

        plugin.getLogger().info("Starting match with map: " + mapData.getDisplayName() + " (ID: " + mapData.getId() + ")");
        plugin.getLogger().info("Map is Single Player: " + mapData.isSinglePlayer());
        plugin.getLogger().info("Template directory: " + mapData.getDirectory().getAbsolutePath());

        // Clone the map template into a fresh match world off-thread, then assign players, run the
        // countdown and start the tickers back on the main thread.
        cloneMatchWorldAsync(match, mapData,
                (worldName, templateDir) -> finishMatchStartup(match, worldName, templateDir, playerIds, mapData));
    }

    /** Main-thread continuation invoked once a match world has been cloned to disk. */
    @FunctionalInterface
    private interface MatchWorldReady {
        void onReady(String worldName, File templateDir);
    }

    /**
     * Clones the map template into a fresh {@code match_<id>} world on an async worker — region files can
     * be tens of megabytes, and copying them on the main thread spikes TPS every time a match starts —
     * then hops back to the main thread to run {@code ready}. On copy failure the up-front match
     * registration is rolled back and {@code ready} never runs. Shared by the lobby
     * ({@link #startMatch}) and match-server ({@link #startMatchServerMatch}) start paths.
     */
    private void cloneMatchWorldAsync(Match match, com.pauljang.towerDefense.data.MapManager.MapData mapData,
                                      MatchWorldReady ready) {
        final String worldName = "match_" + match.getMatchId().toString().substring(0, 8);
        final File templateDir = mapData.getDirectory();
        final File targetDir = new File(Bukkit.getWorldContainer(), worldName);

        plugin.getLogger().info("Cloning world from " + templateDir.getAbsolutePath() + " to " + targetDir.getAbsolutePath());

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                copyDirectory(templateDir, targetDir);
                // Remove uid.dat to avoid world conflicts
                File uidFile = new File(targetDir, "uid.dat");
                if (uidFile.exists()) uidFile.delete();

                // Verify critical world files were copied
                File regionDir = new File(targetDir, "region");
                File levelDat = new File(targetDir, "level.dat");

                if (!levelDat.exists()) {
                    plugin.getLogger().severe("level.dat not found in cloned world! Path: " + levelDat.getAbsolutePath());
                }
                if (!regionDir.exists() || !regionDir.isDirectory()) {
                    plugin.getLogger().severe("Region folder not found at world root! Path: " + regionDir.getAbsolutePath());

                    // Check for nested structure
                    File nestedRegion = new File(targetDir, "dimensions/minecraft/overworld/region");
                    if (nestedRegion.exists()) {
                        plugin.getLogger().severe("Found region data in nested structure: dimensions/minecraft/overworld/region/");
                        plugin.getLogger().severe("This structure causes migration issues! Please move .mca files to region/ at world root.");
                    }

                    plugin.getLogger().severe("World will generate new terrain instead of using template!");
                } else {
                    String[] regionFiles = regionDir.list();
                    plugin.getLogger().info("Region folder found with " + (regionFiles != null ? regionFiles.length : 0) + " chunk files");
                }

                plugin.getLogger().info("Successfully cloned world directory");
            } catch (java.io.IOException e) {
                plugin.getLogger().severe("Failed to clone world for match " + match.getMatchId());
                e.printStackTrace();
                // Roll back the match registration done up front, back on the main thread.
                Bukkit.getScheduler().runTask(plugin, () -> activeMatches.remove(match.getMatchId()));
                return;
            }

            // Files are on disk; finish world load, teleports and tickers on the main thread.
            Bukkit.getScheduler().runTask(plugin, () -> ready.onReady(worldName, templateDir));
        });
    }

    /**
     * Loads the cloned match world and its map config: creates the Bukkit world, loads the template's
     * plots/waypoints onto the match, mirrors them into the GLOBAL config (which the singleton
     * subsystems read by world name), and resets castle health. Returns the live world, or null if it
     * failed to load (in which case the match registration is rolled back). All Bukkit calls here run on
     * the main thread. Shared by the lobby and match-server start paths.
     */
    private World prepareMatchWorld(Match match, String worldName, File templateDir,
                                    com.pauljang.towerDefense.data.MapManager.MapData mapData) {
        // Create world with proper settings
        org.bukkit.WorldCreator creator = new org.bukkit.WorldCreator(worldName);
        creator.environment(org.bukkit.World.Environment.NORMAL);
        creator.generateStructures(false); // Don't generate new structures

        World world = creator.createWorld();
        if (world == null) {
            plugin.getLogger().severe("Failed to load world " + worldName);
            activeMatches.remove(match.getMatchId());
            return null;
        }

        // Configure world settings
        world.setDifficulty(org.bukkit.Difficulty.EASY);
        world.setAutoSave(false); // Don't auto-save match worlds
        stopGrowth(world);
        world.setKeepSpawnInMemory(false); // Release spawn-chunk file locks so endMatch can delete the world

        plugin.getLogger().info("Successfully loaded world: " + worldName);
        match.setWorld(world);

        // Load map-specific config
        File plotsFile = new File(templateDir, "plots.yml");
        File waypointsFile = new File(templateDir, "waypoints.yml");
        plugin.getLogger().info("Loading plots from: " + plotsFile.getAbsolutePath() + " (exists: " + plotsFile.exists() + ")");
        plugin.getLogger().info("Loading waypoints from: " + waypointsFile.getAbsolutePath() + " (exists: " + waypointsFile.exists() + ")");

        plugin.getPlotConfigManager().loadMapConfig(match, plotsFile);
        plugin.getWaypointConfigManager().loadMapConfig(match, waypointsFile);

        // CRITICAL: also mirror the template's plots/waypoints into the in-memory GLOBAL config, remapped
        // to this cloned match world's name. The singleton tower-placement, tower-targeting, spell and
        // castle-HUD systems all read the global config by world name (getPlotAt, getPlotArena,
        // getWaypoints(arena), getWaypointGraph(arena), ...). Without this the cloned world has no plots
        // registered against it and players cannot place towers, and towers/holograms have no waypoints.
        plugin.getPlotConfigManager().loadGlobalForMatch(plotsFile, world);
        plugin.getWaypointConfigManager().loadGlobalForMatch(waypointsFile, world);

        // Reset the global castle health used by the boss bar / holograms for the new match.
        arenaHealth.put("1", maxCastleHealth);
        arenaHealth.put("2", maxCastleHealth);
        return world;
    }

    /**
     * Main-thread continuation of {@link #startMatch}, invoked once the world folder has been
     * cloned off-thread. Everything here touches the Bukkit API (world creation, players,
     * schedulers) and therefore must run on the main server thread.
     */
    private void finishMatchStartup(Match match, String worldName, File templateDir,
                                    List<UUID> playerIds, com.pauljang.towerDefense.data.MapManager.MapData mapData) {
        World world = prepareMatchWorld(match, worldName, templateDir, mapData);
        if (world == null) return; // load failed; match already rolled back

        // Assign players to arenas and prepare them
        for (int i = 0; i < playerIds.size(); i++) {
            UUID id = playerIds.get(i);
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;

            // Single-player maps author their track, plots and castle under arena "2" (the wave engine
            // spawns mobs on "2"), so the lone player must be on "2" as well — otherwise they spawn on
            // the empty arena "1", cannot damage the arena "2" mobs, and never see the arena "2" castle.
            String arena = mapData.isSinglePlayer() ? SINGLE_PLAYER_ARENA : ((i % 2 == 0) ? "1" : "2");
            match.addPlayer(p, arena);
            playerToMatch.put(id, match);
            plugin.getQueueManager().leaveQueues(id);

            p.sendMessage(ChatColor.GREEN + "Match starting in 5 seconds...");
            String teamWord = "1".equals(arena) ? ChatColor.BLUE + "Blue" : ChatColor.RED + "Red";
            p.sendMessage(ChatColor.YELLOW + "You are on the " + teamWord + ChatColor.YELLOW + " Team");
            p.sendTitle(ChatColor.GOLD + "Match Starting", ChatColor.YELLOW + "Teleporting in 5 seconds...", 10, 100, 10);
            p.playSound(p.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, 1.0f);
        }

        // Someone left while the world was loading: don't start a versus match with a side short of players.
        if (!mapData.isSinglePlayer() && match.getPlayers().size() < playerIds.size()) {
            cancelBeforeStart(match, "A player");
            return;
        }
        match.getPlayers().forEach(id -> tellTeammates(match, id));

        // Countdown
        final int[] countdown = {5};
        org.bukkit.scheduler.BukkitTask[] countdownTask = new org.bukkit.scheduler.BukkitTask[1];
        countdownTask[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            // Forfeited or abandoned during the countdown: don't bring a finished match back to life.
            if (finishedMatches.contains(match.getMatchId()) || tornDownMatches.contains(match.getMatchId())) {
                countdownTask[0].cancel();
                return;
            }
            countdown[0]--;
            if (countdown[0] > 0) {
                for (UUID id : playerIds) {
                    Player p = playerIn(match, id);
                    if (p != null) {
                        p.sendTitle(ChatColor.YELLOW + String.valueOf(countdown[0]), "", 0, 25, 5);
                        p.playSound(p.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f);
                    }
                }
            } else {
                countdownTask[0].cancel();

                // Teleport all players
                for (UUID id : playerIds) {
                    Player p = playerIn(match, id);
                    if (p == null) continue;

                    String arena = match.getPlayerArenas().get(id);

                    // Teleport to arena start (Waypoint 0)
                    org.bukkit.Location spawn = plugin.getWaypointConfigManager().getWaypoint(match, arena, "0");
                    if (spawn != null) {
                        p.teleport(spawn);
                        p.sendTitle(ChatColor.GREEN + "GO!", ChatColor.YELLOW + "Defend your castle!", 5, 40, 10);
                        p.sendMessage(ChatColor.GREEN + "Game Started! Defend your castle!");
                        p.playSound(p.getLocation(), org.bukkit.Sound.EVENT_RAID_HORN, 1.0f, 1.0f);
                        plugin.getLogger().info("Teleported " + p.getName() + " to arena " + arena + " at " + spawn);
                    } else {
                        plugin.getLogger().severe("Failed to teleport " + p.getName() + " - waypoint '0' not found for arena " + arena);
                        p.sendMessage(ChatColor.RED + "Error: Spawn point not found!");
                    }

                    // Give starting equipment
                    p.setGameMode(org.bukkit.GameMode.ADVENTURE);
                    p.setAllowFlight(true);
                    p.getInventory().clear();
                    resetPlayerForMatch(p, arena);
                    giveStarterWeapons(p);
                }

                match.setCurrentState(GameState.ACTIVE);
                // Wake the singleton subsystems (towers, mob combat, passive gold/HUD tickers) which
                // still read the global state. Without this the match world loads and players spawn,
                // but nothing actually runs — the "game never starts" symptom.
                currentState = GameState.ACTIVE;
                keepPathsLoaded(match);

                // 10-second build-phase grace: players are in the map and can place towers, but cannot
                // send mobs, and the wave/Armageddon clocks don't start ticking until it ends. We leave
                // startTick at 0 for now so tickArmageddon stays dormant during the grace window.
                final long graceTicks = GameClock.seconds(10);
                match.setGraceUntil(GameClock.now() + graceTicks);

                MatchLog.start(plugin, match);

                // Show the castle HUD now the match is live. The new per-match startMatch flow never
                // called these (only the legacy handleGameStart did), so the boss bar and castle
                // holograms never appeared — the "missing scoreboards" symptom.
                showBossBar();
                updateCastleHologram(match, "1");
                updateCastleHologram(match, "2");

                for (UUID id : playerIds) {
                    Player p = playerIn(match, id);
                    if (p == null) continue;
                    p.sendTitle(ChatColor.GREEN + "" + ChatColor.BOLD + "Build Phase",
                            ChatColor.YELLOW + "Place towers — mobs unlock in 10s!", 5, 60, 10);
                    p.sendMessage(ChatColor.GREEN + "Build phase! You have " + ChatColor.YELLOW + "10 seconds"
                            + ChatColor.GREEN + " to place towers before mobs can be sent.");
                    explainMode(match, p);
                }

                // Grace-end: start the match clock, lift the mob-spawn block, and (single-player) kick off
                // the wave engine.
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (match.getCurrentState() != GameState.ACTIVE) return; // ended during the build phase
                    match.setStartTick(GameClock.now());
                    match.logEvent("build_phase_end");
                    for (UUID id : playerIds) {
                        Player p = playerIn(match, id);
                        if (p == null) continue;
                        p.sendTitle(ChatColor.RED + "" + ChatColor.BOLD + "Mobs Incoming!",
                                ChatColor.YELLOW + "The battle begins!", 5, 40, 10);
                        p.playSound(p.getLocation(), org.bukkit.Sound.EVENT_RAID_HORN, 1.0f, 1.0f);
                        p.sendMessage(ChatColor.RED + "The build phase is over — mobs can now be sent!");
                    }
                    if (mapData.isSinglePlayer()) {
                        plugin.getWaveManager().startWaves(match);
                    }
                    plugin.getLogger().info("Match " + match.getMatchId() + " build-phase grace ended; clocks started.");
                }, graceTicks);

                plugin.getLogger().info("Match " + match.getMatchId() + " is now ACTIVE (10s build-phase grace)");
            }
        }, 0L, 20L); // Run every second

        // Single-player waves are started at grace-end (see the runTaskLater above), not here, so the
        // build phase isn't immediately overrun by the wave engine.
    }

    // ------------------------------------------------------------------------------------------------
    // Ephemeral match-server mode
    //
    // When this JVM runs as a docker/match-server container, the orchestration provisioner passes the
    // match it should host via the TD_MATCH_ID / TD_MAP_ID env vars. Rather than idling in the lobby,
    // the plugin clones that one map and waits; the Velocity proxy transfers the routed players in, and
    // each is slotted into the match as they connect (PlayerJoinEvent). The match wakes (build-phase
    // grace + HUD + waves) when the first player arrives, and ends — emitting the [TD-LIFECYCLE] ENDED
    // sentinel — exactly like a normal match, so the container watchdog stops the server and the
    // orchestrator reaps the container. All of this is inert unless the env vars are present, so the
    // classic single-server lobby flow is unchanged.
    // ------------------------------------------------------------------------------------------------

    private boolean matchServerMode = false;
    private Match matchServerMatch = null;
    private boolean matchServerActivated = false;
    private MatchServerMetrics matchServerMetrics = null;
    // Expected routed roster (TD_PLAYER_UUIDS), in lobby order, and each player's pre-assigned arena.
    // Empty when the orchestrator passed no roster (older provisioner) — then the match starts on the
    // first join instead of waiting for everyone.
    private final java.util.List<UUID> matchServerRoster = new java.util.ArrayList<>();
    private final Map<UUID, String> matchServerArenaByPlayer = new HashMap<>();
    // Safety net: start with whoever showed up if some expected players never connect, so the container
    // doesn't wait forever (and the orchestrator doesn't have to reap a stuck-waiting server).
    private static final long MATCH_SERVER_PLAYER_WAIT_SECONDS = 45L;

    /** True when this JVM was booted as an ephemeral per-match container (TD_MATCH_ID/TD_MAP_ID set). */
    public boolean isMatchServerMode() {
        return matchServerMode;
    }

    /** Stops the in-container match metrics exporter, if running. Called from the plugin's onDisable. */
    public void stopMatchServerMetrics() {
        if (matchServerMetrics != null) {
            matchServerMetrics.stop();
            matchServerMetrics = null;
        }
    }

    /**
     * In an ephemeral match-server container, shuts the server down once the last player has left an
     * already-activated match (an abandoned mid-game match). Emits the same [TD-LIFECYCLE] ENDED
     * sentinel the normal end paths use, so the container watchdog stops the JVM and the container exits
     * for the orchestrator to reap. No-op in the classic single-server (lobby) flow, before activation,
     * or while any player is still online. Call after a player disconnects.
     */
    public void checkMatchServerAbandoned() {
        if (!matchServerMode || !matchServerActivated) return;
        // Run next tick so the quitting player is already removed from the online set.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!Bukkit.getOnlinePlayers().isEmpty()) return; // someone is still here
            if (matchServerMatch == null) return;
            if (finishedMatches.contains(matchServerMatch.getMatchId())) return; // already ending
            plugin.getLogger().info("[match-server] all players left match "
                    + matchServerMatch.getMatchId() + "; shutting the container down.");
            // Reuse the canonical end path so the lifecycle sentinel fires exactly once.
            handleMatchEnd(matchServerMatch);
        }, 20L);
    }

    /**
     * If {@code TD_MATCH_ID} / {@code TD_MAP_ID} are present this JVM is an ephemeral match-server
     * container: resolve the requested map and start that one match immediately instead of sitting in
     * the lobby. A no-op (the classic lobby behaviour) when the env vars are absent. Called once from
     * {@code onEnable}, after the maps are loaded and the lobby/game worlds are set up.
     */
    public void maybeStartAsMatchServer() {
        String matchId = System.getenv("TD_MATCH_ID");
        String mapId = System.getenv("TD_MAP_ID");
        if (matchId == null || matchId.isBlank() || mapId == null || mapId.isBlank()) {
            return; // not a match-server container — keep the normal lobby flow
        }

        com.pauljang.towerDefense.data.MapManager.MapData map = plugin.getMapManager().getMap(mapId);
        if (map == null) {
            plugin.getLogger().severe("[match-server] TD_MAP_ID '" + mapId + "' did not resolve to a known map; "
                    + "this container cannot host match " + matchId + ". Check the bind-mounted "
                    + "GAME_WORLD_TEMPLATES and that the map id matches a template folder.");
            return;
        }

        matchServerMode = true;
        parseMatchServerRoster(System.getenv("TD_PLAYER_UUIDS"), map);
        plugin.getLogger().info("[match-server] booting as ephemeral match server for match " + matchId
                + " on map '" + map.getId() + "' (" + map.getDisplayName() + ", "
                + (map.isSinglePlayer() ? "single-player" : "multiplayer") + "); expecting "
                + (matchServerRoster.isEmpty() ? "an unknown number of" : String.valueOf(matchServerRoster.size()))
                + " routed player(s).");
        startMatchServerMatch(map);
    }

    /**
     * Parses the {@code TD_PLAYER_UUIDS} env (comma-separated UUIDs the orchestrator routed to this
     * container) into the expected roster, pre-assigning each player an arena using the same alternating
     * team layout the lobby uses (single-player -> the lone arena). Tolerates a blank/absent value
     * (older provisioner) and skips malformed entries.
     */
    private void parseMatchServerRoster(String csv, com.pauljang.towerDefense.data.MapManager.MapData map) {
        matchServerRoster.clear();
        matchServerArenaByPlayer.clear();
        if (csv == null || csv.isBlank()) return;

        int idx = 0;
        for (String token : csv.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) continue;
            UUID id;
            try {
                id = UUID.fromString(t);
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("[match-server] ignoring malformed UUID in TD_PLAYER_UUIDS: '" + t + "'");
                continue;
            }
            matchServerRoster.add(id);
            matchServerArenaByPlayer.put(id, map.isSinglePlayer() ? SINGLE_PLAYER_ARENA : ((idx % 2 == 0) ? "1" : "2"));
            idx++;
        }
        if (!matchServerRoster.isEmpty()) {
            plugin.getLogger().info("[match-server] routed roster: " + matchServerRoster);
        }
    }

    /**
     * Starts the single match this container hosts. Mirrors {@link #startMatch} (create + register the
     * match, clone its world off-thread) but finishes into {@link #finishMatchServerStartup}, which
     * leaves the match waiting for players rather than running a roster-driven countdown.
     */
    private void startMatchServerMatch(com.pauljang.towerDefense.data.MapManager.MapData mapData) {
        Match match = new Match(plugin, mapData);
        match.setDifficulty(Difficulty.NORMAL);
        if (MatchMode.BLITZ.name().equals(System.getenv("TD_MATCH_MODE"))) match.setMode(MatchMode.BLITZ);
        activeMatches.put(match.getMatchId(), match);
        // STARTING (not ACTIVE) keeps the singleton tower/mob/economy tickers dormant until the first
        // routed player actually arrives and wakes the match.
        currentState = GameState.STARTING;

        plugin.getLogger().info("[match-server] preparing match " + match.getMatchId() + " on map "
                + mapData.getDisplayName() + " (single-player: " + mapData.isSinglePlayer() + ")");
        cloneMatchWorldAsync(match, mapData,
                (worldName, templateDir) -> finishMatchServerStartup(match, worldName, templateDir, mapData));
    }

    /**
     * Main-thread continuation once the match-server world is cloned: load the world + config, mark the
     * match ready, and slot in any players the proxy already routed while the world was being prepared
     * (the proxy waits only for the TCP port, which opens before the async clone finishes). The match
     * stays in {@code STARTING} until enough players arrive (see {@link #slotPlayerIntoMatchServerMatch}).
     */
    private void finishMatchServerStartup(Match match, String worldName, File templateDir,
                                          com.pauljang.towerDefense.data.MapManager.MapData mapData) {
        World world = prepareMatchWorld(match, worldName, templateDir, mapData);
        if (world == null) {
            plugin.getLogger().severe("[match-server] failed to prepare the match world; this container has "
                    + "no match to host and will sit idle until it is reaped.");
            return;
        }
        matchServerMatch = match;
        plugin.getLogger().info("[match-server] match " + match.getMatchId() + " world ready; waiting for players.");

        // Start the in-container Prometheus exporter for this match's game-level health (TPS/players/heap).
        if (matchServerMetrics == null) {
            matchServerMetrics = new MatchServerMetrics(plugin, String.valueOf(match.getMatchId()));
            matchServerMetrics.start();
        }

        // Slot in everyone who connected during the (async) clone.
        for (Player p : Bukkit.getOnlinePlayers()) {
            slotPlayerIntoMatchServerMatch(p);
        }

        // Safety net: if some expected players never connect, start with whoever showed up after a grace
        // window rather than waiting forever. No-op once the match has already activated.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (matchServerActivated) return;
            if (match.getPlayers().isEmpty()) {
                plugin.getLogger().warning("[match-server] no players connected within "
                        + MATCH_SERVER_PLAYER_WAIT_SECONDS + "s; leaving the match idle for the orchestrator to reap.");
                return;
            }
            plugin.getLogger().warning("[match-server] starting match " + match.getMatchId() + " with "
                    + match.getPlayers().size() + " of " + Math.max(matchServerRoster.size(), match.getPlayers().size())
                    + " expected player(s) after a " + MATCH_SERVER_PLAYER_WAIT_SECONDS + "s wait.");
            activateMatchServerMatch(match);
        }, MATCH_SERVER_PLAYER_WAIT_SECONDS * 20L);
    }

    /**
     * Routes a player who connected to a match-server container. If the match world is still being
     * prepared they wait in the lobby world ({@link #finishMatchServerStartup} slots them in once it is
     * ready); otherwise they are placed into the match immediately. Called from
     * {@code MobListener.onPlayerJoin} when {@link #isMatchServerMode()}.
     */
    public void handleMatchServerJoin(Player player) {
        if (matchServerMatch == null || matchServerMatch.getWorld() == null) {
            org.bukkit.World lobby = Bukkit.getWorld("lobby_world");
            if (lobby != null) player.teleport(lobby.getSpawnLocation());
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);
            ensureCompass(player);
            plugin.getLogger().info("[match-server] " + player.getName() + " connected before the match world was "
                    + "ready; holding in lobby until it is.");
            return;
        }
        slotPlayerIntoMatchServerMatch(player);
    }

    /**
     * Adds a connected player to this container's match: assigns their arena (the pre-assigned team from
     * the routed roster, or alternating teams by arrival order for an unexpected player / no roster),
     * teleports them to their spawn and gives them gear. Wakes the match once the full expected roster
     * has arrived — or immediately when no roster was provided (older provisioner).
     */
    private void slotPlayerIntoMatchServerMatch(Player player) {
        Match match = matchServerMatch;
        if (match == null || match.getWorld() == null) return;
        UUID id = player.getUniqueId();
        if (match.getPlayers().contains(id)) return; // already slotted (e.g. re-scanned on world-ready)

        String arena = matchServerArenaByPlayer.get(id);
        if (arena == null) {
            // Not in the routed roster (or none was passed): fall back to parity by arrival order.
            arena = match.getMapData().isSinglePlayer()
                    ? SINGLE_PLAYER_ARENA
                    : (match.getPlayers().size() % 2 == 0 ? "1" : "2");
        }
        match.addPlayer(player, arena);
        playerToMatch.put(id, match);

        // Wake the match (and the singleton subsystems) BEFORE the teleport so tower firing / gold income
        // are already running by the time the player is on the track. With a known roster we wait for
        // everyone; with none, the first arrival starts it.
        if (!matchServerActivated) {
            boolean rosterComplete = !matchServerRoster.isEmpty()
                    && match.getPlayers().size() >= matchServerRoster.size();
            if (matchServerRoster.isEmpty() || rosterComplete) {
                activateMatchServerMatch(match);
            }
        }

        org.bukkit.Location spawn = plugin.getWaypointConfigManager().getWaypoint(match, arena, "0");
        if (spawn != null) {
            player.teleport(spawn);
        } else {
            plugin.getLogger().severe("[match-server] waypoint '0' not found for arena " + arena
                    + "; cannot place " + player.getName() + " on the track.");
        }

        player.setGameMode(org.bukkit.GameMode.ADVENTURE);
        player.setAllowFlight(true);
        player.getInventory().clear();
        resetPlayerForMatch(player, arena);
        giveStarterWeapons(player);
        ensureCompass(player);
        if (castleBossBar != null) castleBossBar.addPlayer(player);

        String teamWord = "1".equals(arena) ? ChatColor.BLUE + "Blue" : ChatColor.RED + "Red";
        player.sendMessage(ChatColor.GREEN + "Joined the match! You are on the " + teamWord + ChatColor.GREEN + " Team.");
        player.sendTitle(ChatColor.GREEN + "GO!", ChatColor.YELLOW + "Defend your castle!", 5, 40, 10);
        player.playSound(player.getLocation(), org.bukkit.Sound.EVENT_RAID_HORN, 1.0f, 1.0f);
        plugin.getLogger().info("[match-server] slotted " + player.getName() + " into arena " + arena
                + " of match " + match.getMatchId());
        updateTabNames();
    }

    /**
     * Wakes a match-server match: drives the global state to ACTIVE (so the singleton tower/mob/economy
     * tickers run), opens the 10s build-phase grace, shows the castle HUD, and at grace-end starts the
     * clocks and (single-player) the wave engine. Mirrors the ACTIVE transition in
     * {@link #finishMatchStartup}, minus the roster countdown.
     */
    private void activateMatchServerMatch(Match match) {
        if (matchServerActivated) return; // already woken (roster completed or deadline fired)
        matchServerActivated = true;
        match.setCurrentState(GameState.ACTIVE);
        currentState = GameState.ACTIVE;

        // 10-second build-phase grace: players can place towers but cannot send mobs, and the
        // wave/Armageddon clocks don't tick until it ends (startTick stays 0 until then).
        final long graceTicks = GameClock.seconds(10);
        match.setGraceUntil(GameClock.now() + graceTicks);
        MatchLog.start(plugin, match);

        showBossBar();
        updateCastleHologram(match, "1");
        updateCastleHologram(match, "2");

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            match.setStartTick(GameClock.now());
            match.logEvent("build_phase_end");
            match.getPlayers().forEach(id -> tellTeammates(match, id));
            for (UUID pid : match.getPlayers()) {
                Player p = playerIn(match, pid);
                if (p == null) continue;
                p.sendTitle(ChatColor.RED + "" + ChatColor.BOLD + "Mobs Incoming!",
                        ChatColor.YELLOW + "The battle begins!", 5, 40, 10);
                p.sendMessage(ChatColor.RED + "The build phase is over — mobs can now be sent!");
            }
            if (match.getMapData().isSinglePlayer()) {
                plugin.getWaveManager().startWaves(match);
            }
            plugin.getLogger().info("[match-server] match " + match.getMatchId()
                    + " build-phase grace ended; clocks started.");
        }, graceTicks);

        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p != null) explainMode(match, p);
        }
        plugin.getLogger().info("[match-server] match " + match.getMatchId() + " is now ACTIVE (10s build-phase grace).");
    }

    public void copyDirectory(File source, File target) throws java.io.IOException {
        if (source.isDirectory()) {
            if (!target.exists()) target.mkdirs();
            String[] children = source.list();
            if (children != null) {
                for (String child : children) {
                    // Skip the config files - they're loaded separately
                    if (child.equals("map.yml") || child.equals("plots.yml") || child.equals("waypoints.yml")) {
                        continue;
                    }
                    copyDirectory(new File(source, child), new File(target, child));
                }
            }
        } else {
            java.nio.file.Files.copy(source.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public java.util.Collection<Match> getActiveMatches() {
        return activeMatches.values();
    }

    public Match getPlayerMatch(UUID playerId) {
        return playerToMatch.get(playerId);
    }

    /** The match being played in this world, or null. */
    public Match getMatchIn(World world) {
        for (Match match : activeMatches.values()) {
            if (world.equals(match.getWorld())) return match;
        }
        return null;
    }

    /** True while a match is loading or being played on this server; the screen after a match doesn't count. */
    public boolean isMatchRunning() {
        return activeMatches.keySet().stream().anyMatch(id -> !finishedMatches.contains(id));
    }

    /** True if every match gets a server of its own instead of running on this one. */
    public boolean isOrchestrated() {
        return orchestration.isEnabled();
    }

    // --- Teams ---

    /** Keeps the land along the mobs' paths loaded. Otherwise mobs far from every player freeze and are lost. The tickets end with the world. */
    private void keepPathsLoaded(Match match) {
        for (String arena : new String[]{"1", "2"}) {
            var graph = plugin.getWaypointConfigManager().getWaypointGraph(match, arena);
            for (var waypoint : graph.values()) {
                Location from = waypoint.getLocation();
                if (from == null) continue;
                keepLoaded(match, from);
                for (String next : waypoint.getNextIds()) {
                    Location to = graph.containsKey(next) ? graph.get(next).getLocation() : null;
                    if (to == null) continue;
                    // One step per chunk, so the stretch between two waypoints is covered as well.
                    int steps = (int) Math.ceil(from.distance(to) / 16);
                    for (int i = 1; i < steps; i++) {
                        keepLoaded(match, from.clone().add(to.clone().subtract(from).toVector().multiply((double) i / steps)));
                    }
                }
            }
        }
    }

    private void keepLoaded(Match match, Location at) {
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                match.getWorld().addPluginChunkTicket((at.getBlockX() >> 4) + x, (at.getBlockZ() >> 4) + z, plugin);
            }
        }
    }

    /** The player if they are online and still in this match. Someone who left it early is not. */
    private Player playerIn(Match match, UUID id) {
        return playerToMatch.get(id) == match ? Bukkit.getPlayer(id) : null;
    }

    /** Everyone still playing for one side of a match. */
    public List<Player> getTeam(Match match, String arena) {
        List<Player> team = new ArrayList<>();
        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p != null && arena.equals(match.getPlayerArenas().get(id))) team.add(p);
        }
        return team;
    }

    /** Tells a player who they are playing with. Does nothing if they are alone. */
    private void tellTeammates(Match match, UUID id) {
        Player player = playerIn(match, id);
        if (player == null) return;
        List<String> names = new ArrayList<>();
        for (Player mate : getTeam(match, match.getPlayerArenas().get(id))) {
            if (mate != player) names.add(mate.getName());
        }
        if (!names.isEmpty()) {
            player.sendMessage(ChatColor.YELLOW + "You are playing with " + ChatColor.WHITE + String.join(", ", names));
            player.sendMessage(ChatColor.YELLOW + "Send them gold with " + ChatColor.GREEN + "/td pay "
                    + (names.size() > 1 ? "<player> " : "") + "<amount>");
        }
    }

    /**
     * Moves gold from one player's purse to a teammate's ({@code /td pay}). Nothing changes hands unless
     * the amount is a whole number above 0 that the sender has. {@code mateName} may be null with only
     * one teammate.
     */
    public void sendGold(Player from, String mateName, String amountText) {
        UUID id = from.getUniqueId();
        Match match = playerToMatch.get(id);
        if (match == null || match.getCurrentState() != GameState.ACTIVE) {
            from.sendMessage(ChatColor.RED + "You can only send gold during a match.");
            return;
        }
        List<Player> mates = getTeam(match, getPlayerArena(id));
        mates.remove(from);
        if (mates.isEmpty()) {
            from.sendMessage(ChatColor.RED + "You have no teammate to send gold to.");
            return;
        }
        if (mateName == null && mates.size() > 1) {
            from.sendMessage(ChatColor.RED + "Say who it's for: /td pay <player> <amount>");
            return;
        }
        Player to = mateName == null ? mates.get(0)
                : mates.stream().filter(p -> p.getName().equalsIgnoreCase(mateName)).findFirst().orElse(null);
        if (to == null) {
            from.sendMessage(ChatColor.RED + mateName + " is not on your team.");
            return;
        }
        int amount;
        try {
            amount = Integer.parseInt(amountText);
        } catch (NumberFormatException e) {
            amount = 0;
        }
        // removeGold would add gold for a negative amount, so this check must come first.
        if (amount <= 0) {
            from.sendMessage(ChatColor.RED + "The amount must be a whole number above 0.");
            return;
        }
        if (!removeGold(id, amount)) {
            from.sendMessage(ChatColor.RED + "You don't have enough gold! You have " + getGold(id) + ".");
            return;
        }
        // Not addGold: a gift doesn't count as gold earned in the match statistics.
        match.getPlayerGold().merge(to.getUniqueId(), amount, Integer::sum);
        logPlayerAction(id, "gold_send", "to", to.getUniqueId().toString(), "gold", amount);
        from.sendMessage(ChatColor.GREEN + "You sent " + ChatColor.GOLD + amount + " gold" + ChatColor.GREEN + " to "
                + to.getName() + ". You have " + getGold(id) + " left.");
        to.sendMessage(ChatColor.GREEN + from.getName() + " sent you " + ChatColor.GOLD + amount + " gold"
                + ChatColor.GREEN + "!");
        to.playSound(to.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
    }

    /**
     * Pays for a mob killed on {@code arena}'s path. The defenders share the gold: with twice the players
     * sending mobs, each one still earns what a single defender does. The EXP goes to whoever sent the mob.
     * If they left, or nobody did (gambling towers), the team across shares it. In single player there
     * is no other team, so the defender gets it.
     */
    public void rewardKill(Match match, String arena, int gold, int exp, UUID sender) {
        gold = goldEarned(gold);
        exp = expEarned(exp);
        List<Player> defenders = getTeam(match, arena);
        share(defenders, gold, (player, part) -> addGold(player.getUniqueId(), part, false));
        defenders.forEach(player -> recordMobKilled(player.getUniqueId()));

        if (sender != null && playerIn(match, sender) != null) {
            addExp(sender, exp);
        } else {
            boolean alone = match.getMapData().isSinglePlayer();
            share(alone ? defenders : getTeam(match, "1".equals(arena) ? "2" : "1"), exp,
                    (player, part) -> addExp(player.getUniqueId(), part));
        }
    }

    /** The mode of the match on this server. Only one runs at a time. */
    private MatchMode getMode() {
        return activeMatches.values().stream().filter(m -> !finishedMatches.contains(m.getMatchId()))
                .map(Match::getMode).findFirst().orElse(MatchMode.STANDARD);
    }

    /**
     * What a kill, a Gold Tower or the gold generator pays in the current match: more in Blitz. Refunds, gold from
     * teammates and the jackpot don't go through here, so nobody can earn by selling and rebuilding.
     */
    public int goldEarned(int amount) {
        return getMode() == MatchMode.BLITZ ? (int) Math.round(amount * plugin.getConfig().getDouble("blitz.gold-multiplier")) : amount;
    }

    /** What a killed mob pays in EXP in the current match: more in Blitz. */
    public int expEarned(int amount) {
        return getMode() == MatchMode.BLITZ ? (int) Math.round(amount * plugin.getConfig().getDouble("blitz.exp-multiplier")) : amount;
    }

    /** Reminds the player of Blitz's rules when the match begins. */
    private void explainMode(Match match, Player player) {
        if (match.getMode() != MatchMode.BLITZ) return;
        player.sendMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "Blitz! " + ChatColor.YELLOW + blitzEarnings()
                + ", and Armageddon begins after " + armageddonMinutes(match) + " minutes.");
    }

    /** Such as "x2 gold and x2 EXP". */
    private String blitzEarnings() {
        java.text.DecimalFormat number = new java.text.DecimalFormat("0.##");
        return "x" + number.format(plugin.getConfig().getDouble("blitz.gold-multiplier")) + " gold and x"
                + number.format(plugin.getConfig().getDouble("blitz.exp-multiplier")) + " EXP";
    }

    /** Splits an amount evenly. What is left over goes to random players, so it evens out over many kills. */
    private static void share(List<Player> team, int amount, java.util.function.BiConsumer<Player, Integer> pay) {
        if (team.isEmpty()) return;
        List<Player> order = new ArrayList<>(team);
        Collections.shuffle(order);
        for (int i = 0; i < order.size(); i++) {
            int part = amount / order.size() + (i < amount % order.size() ? 1 : 0);
            if (part > 0) pay.accept(order.get(i), part);
        }
    }

    /**
     * A player leaves while their team plays on: their towers go to the teammates, who can then sell them
     * and collect their gold, and their mob tiers and queued mobs are cleared.
     */
    private void leaveTeam(Match match, Player leaver) {
        UUID id = leaver.getUniqueId();
        List<Player> team = getTeam(match, match.getPlayerArenas().getOrDefault(id, "1"));
        team.remove(leaver);
        int next = 0;
        for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
            if (id.equals(tower.getOwnerId())) tower.setOwnerId(team.get(next++ % team.size()).getUniqueId());
        }
        playerMobTiers.remove(id);
        playerUnlockedTiers.remove(id);
        plugin.getMobManager().clearQueue(id);
        for (Player mate : team) {
            mate.sendMessage(ChatColor.YELLOW + "The match goes on without " + leaver.getName()
                    + ". Their towers now belong to your team's other players.");
        }
        match.getArmageddonVotes().remove(id);
    }

    /** True for a versus match on this server that hasn't begun yet (countdown). */
    private boolean isBeforeStart(Match match) {
        return !isMatchServerMode() && !match.getMapData().isSinglePlayer() && match.getPlayers().size() > 1
                && match.getCurrentState() == GameState.STARTING;
    }

    /** Calls off a match that hasn't begun because someone left, and puts the others back in the queue. */
    private void cancelBeforeStart(Match match, String leaverName) {
        List<UUID> rest = new ArrayList<>();
        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p == null) continue;
            p.sendMessage(ChatColor.RED + leaverName + " left before the match started. Match cancelled.");
            rest.add(id);
        }
        endMatch(match);
        plugin.getQueueManager().requeue(rest);
    }

    public GameManager(TowerDefense plugin) {
        this.plugin = plugin;
        this.maxCastleHealth = plugin.getConfig().getInt("game.max-castle-health", 1000);
        this.matchSize = Math.max(2, plugin.getConfig().getInt("game.players-per-match", 2));
        // Match-server orchestration. Read with code-level defaults so existing config.yml files
        // (which predate these keys) need no migration; default enabled=false keeps the local flow.
        this.orchestration = new com.pauljang.towerDefense.orchestration.OrchestrationService(
                plugin.getConfig().getBoolean("orchestration.enabled", false),
                plugin.getConfig().getString("orchestration.match-image", "td-match:latest"),
                plugin.getConfig().getString("orchestration.maps-dir", "GAME_WORLD_TEMPLATES"),
                plugin.getConfig().getString("orchestration.velocity-secret", ""),
                plugin.getConfig().getString("orchestration.redis.host", "127.0.0.1"),
                plugin.getConfig().getInt("orchestration.redis.port", 6379),
                plugin.getConfig().getString("orchestration.redis.password", ""),
                plugin.getConfig().getInt("orchestration.boot-timeout-seconds", 120),
                plugin.getLogger());
        arenaHealth.put("1", maxCastleHealth);
        arenaHealth.put("2", maxCastleHealth);
        
        // Start game loop (every 1 second) for passive gold income and HUD updates
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            boolean isActive = (currentState == GameState.ACTIVE);
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (isActive) {
                    int amount = getPlayerIncomeRate(player.getUniqueId());
                    addGold(player.getUniqueId(), amount, true); // Quiet passive generation
                }
                updateScoreboard(player);
                // Keep the inventory completely clear of arrows
                player.getInventory().remove(Material.ARROW);

                // Flush any accumulated gold/exp gains as a single combined chat message. Action bars
                // were unreliable (overridden by other HUD updates), so use standard chat instead.
                Integer pGold = pendingGold.remove(player.getUniqueId());
                Integer pExp = pendingExp.remove(player.getUniqueId());
                if (pGold != null || pExp != null) {
                    StringBuilder sb = new StringBuilder();
                    if (pGold != null && pGold != 0) {
                        sb.append(ChatColor.GOLD).append("+").append(pGold).append(" Gold");
                    }
                    if (pExp != null && pExp != 0) {
                        if (sb.length() > 0) sb.append(ChatColor.GRAY).append(" | ");
                        sb.append(ChatColor.GREEN).append("+").append(pExp).append(" XP");
                    }
                    if (sb.length() > 0) {
                        player.sendMessage(sb.toString());
                    }
                }
            }
            // Keep the castle HP holograms alive and current. They live at the far end of each track,
            // whose chunks unload when no one is near (keepSpawnInMemory=false), removing the stands;
            // refreshing here recreates them whenever a player is back in range to see them.
            if (isActive) {
                updateBossBar();
                updateCastleHologram("1");
                updateCastleHologram("2");

                // Damage Storm: while the spell is active on a track, scorch every mob on it once per
                // second. Previously the spell only spawned particles and dealt no damage at all.
                double stormDps = plugin.getConfig().getDouble("spells.damage-storm.damage-per-second", 2.0);
                for (String arena : new String[]{"1", "2"}) {
                    if (!isSpellActive(arena, "DAMAGE_STORM")) continue;
                    for (com.pauljang.towerDefense.entities.TDMob tdMob : plugin.getMobManager().getActiveMobs()) {
                        org.bukkit.entity.Mob mob = tdMob.getEntity();
                        if (mob == null || mob.isDead() || !mob.isValid()) continue;
                        if (!arena.equals(tdMob.getArena())) continue;
                        mob.setNoDamageTicks(0);
                        mob.damage(stormDps);
                        mob.getWorld().spawnParticle(org.bukkit.Particle.FLAME,
                                mob.getLocation().add(0, 0.6, 0), 6, 0.25, 0.4, 0.25, 0.02);
                    }
                }
            }

            // Drive Armageddon timing/effects for every live match (independent of the global HUD state).
            for (Match m : new java.util.ArrayList<>(activeMatches.values())) {
                refreshSpells(m);
                sendPityMobs(m);
                tickArmageddon(m);
            }

            updateTabNames();
        }, 0L, 20L);

        // Spell Particle Ticker (every 5 ticks)
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (currentState != GameState.ACTIVE) return;
            
            for (String arena : new String[]{"1", "2"}) {
                boolean overcharge = isSpellActive(arena, "OVERCHARGE");
                boolean freeze = isSpellActive(arena, "FREEZE");
                boolean storm = isSpellActive(arena, "DAMAGE_STORM");
                boolean haste = isSpellActive(arena, "HASTE_RUSH");
                boolean emp = isSpellActive(arena, "TOWER_EMP");
                boolean shield = isSpellActive(arena, "SLOW_SHIELD");
                
                if (!overcharge && !freeze && !storm && !haste && !emp && !shield) continue;
                
                java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
                for (Location wp : waypoints) {
                    Location loc = wp.clone().add(0, 0.1, 0);
                    org.bukkit.World world = loc.getWorld();
                    if (world == null) continue;
                    
                    if (overcharge) {
                        world.spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, loc, 1, 0.3, 0.1, 0.3, 0.0);
                    }
                    if (freeze) {
                        world.spawnParticle(org.bukkit.Particle.SNOWFLAKE, loc, 1, 0.3, 0.1, 0.3, 0.0);
                    }
                    if (storm) {
                        world.spawnParticle(org.bukkit.Particle.FLAME, loc, 1, 0.3, 0.1, 0.3, 0.02);
                    }
                    if (haste) {
                        world.spawnParticle(org.bukkit.Particle.CRIT, loc, 1, 0.3, 0.1, 0.3, 0.0);
                    }
                    if (emp) {
                        world.spawnParticle(org.bukkit.Particle.SMOKE, loc, 1, 0.3, 0.1, 0.3, 0.0);
                    }
                    if (shield) {
                        world.spawnParticle(org.bukkit.Particle.PORTAL, loc, 1, 0.3, 0.1, 0.3, 0.0);
                    }
                }
            }
        }, 0L, 5L);
    }

    public GameState getCurrentState() {
        return currentState;
    }

    public com.pauljang.towerDefense.orchestration.OrchestrationService getOrchestrationService() {
        return orchestration;
    }

    public int getCastleHealth() {
        return Math.min(arenaHealth.getOrDefault("1", maxCastleHealth), arenaHealth.getOrDefault("2", maxCastleHealth));
    }

    public int getArenaHealth(String arena) {
        return arenaHealth.getOrDefault(arena, maxCastleHealth);
    }

    public BossBar getBossBar() {
        return castleBossBar;
    }

    public void setGameState(GameState newState) {
        if (this.currentState == newState) return;

        this.currentState = newState;
        plugin.getLogger().info("Game state changed to: " + newState.name());

        // Handle transitions
        switch (newState) {
            case LOBBY -> handleLobbySetup();
            case STARTING -> handleCountdown();
            case ACTIVE -> handleGameStart();
            case ENDED -> handleGameEnd();
        }
        updateTabNames();
    }

    /** Keeps plants such as the flowers on Chorus Towers from growing. */
    static void stopGrowth(org.bukkit.World world) {
        world.setGameRule(org.bukkit.GameRule.RANDOM_TICK_SPEED, 0);
    }

    private void handleLobbySetup() {
        cleanupBossBar();
        cleanupCastleHolograms();
        arenaHealth.put("1", maxCastleHealth);
        arenaHealth.put("2", maxCastleHealth);
    }

    private void handleCountdown() {
        cleanupBossBar();
        arenaHealth.put("1", maxCastleHealth);
        arenaHealth.put("2", maxCastleHealth);
        plugin.getMobManager().clearAllQueues();

        org.bukkit.World gameWorld = org.bukkit.Bukkit.getWorld("game_world");
        if (gameWorld != null) {
            gameWorld.setDifficulty(org.bukkit.Difficulty.EASY);
            gameWorld.setGameRule(org.bukkit.GameRule.DO_MOB_SPAWNING, false);
            gameWorld.setGameRule(org.bukkit.GameRule.KEEP_INVENTORY, true);
            stopGrowth(gameWorld);
        }

        // FIX: First, teleport all queued players from lobby_world to game_world
        // This ensures they're in game_world before we try to assign them to arenas
        org.bukkit.Location gameWorldSpawn = gameWorld != null ? gameWorld.getSpawnLocation() : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation();
        for (java.util.UUID uuid : matchQueue) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && !player.getWorld().getName().equals("game_world")) {
                player.teleport(gameWorldSpawn);
                player.sendMessage(ChatColor.GREEN + "Teleporting to the game world!");
            }
        }

        // Populate matchQueue from the players physically in game_world if not already queued
        // (This handles the legacy case where players manually enter game_world)
        if (matchQueue.size() < matchSize) {
            if (gameWorld != null) {
                for (Player p : gameWorld.getPlayers()) {
                    if (!matchQueue.contains(p.getUniqueId()) && matchQueue.size() < matchSize) {
                        matchQueue.add(p.getUniqueId());
                    }
                }
            }
        }

        // Teleport queued players to their arena starts, assign arenas, and initialize stats
        org.bukkit.Location spawnLoc = gameWorldSpawn;

        int count = 0;
        for (java.util.UUID uuid : matchQueue) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) continue;

            // Alternate team assignments to support up to 4v4: even -> Blue (Arena 1), odd -> Red (Arena 2)
            String assignedArena = (count % 2 == 0) ? "1" : "2";
            setPlayerArena(player.getUniqueId(), assignedArena);
            count++;

            resetPlayerForMatch(player, getPlayerArena(player.getUniqueId()));
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);

            // Teleport to arena start waypoint, or fallback to spawnLoc if no waypoints
            java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(assignedArena);
            if (waypoints != null && !waypoints.isEmpty()) {
                player.teleport(waypoints.get(0).clone().add(0, 1, 0));
            } else {
                player.teleport(spawnLoc);
            }
            player.sendMessage(ChatColor.GREEN + "Teleporting to the game world!");
        }

        Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] Game starting in 10 seconds!");
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (currentState == GameState.STARTING) {
                setGameState(GameState.ACTIVE);
            }
        }, 200L); // 10 seconds (20 ticks = 1 sec)
    }

    private void handleGameStart() {
        arenaHealth.put("1", maxCastleHealth);
        arenaHealth.put("2", maxCastleHealth);
        showBossBar();
        updateCastleHologram("1");
        updateCastleHologram("2");
        Bukkit.broadcastMessage(ChatColor.GREEN + "[Tower Defense] The game has begun! Defend your castles!");
        for (java.util.UUID uuid : matchQueue) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                player.setGameMode(org.bukkit.GameMode.ADVENTURE);
                player.setAllowFlight(true);
                player.playSound(player.getLocation(), Sound.EVENT_RAID_HORN, 1.0f, 1.0f);
                teleportToArenaStart(player, getPlayerArena(uuid));
                // Strip the "Return to Lobby" compass entirely now the match is live.
                player.getInventory().remove(org.bukkit.Material.COMPASS);
            }
        }
    }

    private void handleGameEnd() {
        cleanupBossBar();
        cleanupCastleHolograms();
        plugin.getMobManager().cleanup();
        plugin.getTowerManager().cleanup();
        cleanupSpells();

        int hp1 = arenaHealth.getOrDefault("1", maxCastleHealth);
        int hp2 = arenaHealth.getOrDefault("2", maxCastleHealth);

        Player player1 = null;
        Player player2 = null;
        for (Player player : Bukkit.getOnlinePlayers()) {
            String arena = getPlayerArena(player.getUniqueId());
            if ("1".equals(arena)) {
                player1 = player;
            } else if ("2".equals(arena)) {
                player2 = player;
            }
        }

        String titleMsg;
        String subtitleMsg;

        if (hp1 <= 0 && hp2 > 0) {
            titleMsg = ChatColor.GREEN + "VICTORY";
            subtitleMsg = (player2 != null ? player2.getName() : "Red Team") + " wins the game!";
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] " + (player2 != null ? player2.getName() : "Red Team") + " has won the duel!");
        } else if (hp2 <= 0 && hp1 > 0) {
            titleMsg = ChatColor.GREEN + "VICTORY";
            subtitleMsg = (player1 != null ? player1.getName() : "Blue Team") + " wins the game!";
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] " + (player1 != null ? player1.getName() : "Blue Team") + " has won the duel!");
        } else if (hp1 <= 0 && hp2 <= 0) {
            titleMsg = ChatColor.RED + "DRAW";
            subtitleMsg = "Both castles were overrun!";
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] The game ended in a draw!");
        } else {
            titleMsg = ChatColor.YELLOW + "GAME ENDED";
            subtitleMsg = "The game was stopped.";
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] The game was stopped.");
        }

        // Clear all projectiles in the worlds of our waypoints
        java.util.Set<org.bukkit.World> worlds = new java.util.HashSet<>();
        for (Location wp : plugin.getWaypointConfigManager().getWaypoints("1")) {
            worlds.add(wp.getWorld());
        }
        for (Location wp : plugin.getWaypointConfigManager().getWaypoints("2")) {
            worlds.add(wp.getWorld());
        }
        for (org.bukkit.World world : worlds) {
            for (org.bukkit.entity.Entity entity : world.getEntities()) {
                if (entity instanceof org.bukkit.entity.Projectile) {
                    entity.remove();
                }
            }
        }

        // Reset individual player stats
        playerGold.clear();
        playerExp.clear();
        playerUnlockedMobs.clear();
        goldGenLevels.clear();
        swordLevels.clear();
        bowLevels.clear();
        playerArenas.clear();
        // Clear mob progression so unlocked tiers don't carry over into the next match;
        // everyone returns to Tier 1 (getMobTier defaults to 1, higher tiers default to locked).
        playerMobTiers.clear();
        playerUnlockedTiers.clear();
        pendingGold.clear();
        pendingExp.clear();
        lastSpellCast.clear();
        spellCostMultiplier.clear();
        lastAnySpellCast.clear();

        // Teleport back to spawn and reset queue
        org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
        org.bukkit.Location lobbySpawn = lobbyWorld != null ? lobbyWorld.getSpawnLocation() : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation();

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
            player.sendTitle(titleMsg, subtitleMsg, 10, 70, 20);
            
            // Teleport back to lobby spawn
            player.teleport(lobbySpawn);
            // Clear items
            player.getInventory().clear();
            giveLobbyItems(player);
            
            // Reset gamemode and preserve flight properties
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);
        }

        matchQueue.clear();

        // Trigger map reset (Step 2)
        resetGameWorld();
    }

    /**
     * A match participant left the server. Leaving counts as a loss: if nobody on their team is still
     * online the opposing team wins (single player just ends). Also runs for players who quit from the
     * post-game screen, so the finished match is torn down once the last one is gone.
     */
    private void handleMatchDisconnect(Player player, Match match) {
        UUID id = player.getUniqueId();
        playerToMatch.remove(id); // also makes the kick + quit event pair run this only once
        playerScoreboards.remove(id);

        if (isBeforeStart(match)) {
            cancelBeforeStart(match, player.getName());
            return;
        }
        if (!finishedMatches.contains(match.getMatchId())) {
            match.logEvent("player_disconnect", "player", id.toString());
            String arena = match.getPlayerArenas().getOrDefault(id, "1");
            boolean teammateOnline = false;
            for (UUID other : match.getPlayers()) {
                Player p = Bukkit.getPlayer(other);
                if (other.equals(id) || p == null || playerToMatch.get(other) != match) continue;
                p.sendMessage(ChatColor.RED + "[Tower Defense] " + player.getName() + " has disconnected!");
                if (arena.equals(match.getPlayerArenas().get(other))) teammateOnline = true;
            }
            if (teammateOnline) {
                leaveTeam(match, player);
                countArmageddonVotes(match);
            } else {
                match.setCurrentState(GameState.ENDED);
                handleMatchEnd(match, match.getMapData().isSinglePlayer() ? null : ("1".equals(arena) ? "2" : "1"));
            }
        }

        // A match-server container is stopped by its watchdog instead.
        if (isMatchServerMode()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (UUID other : match.getPlayers()) {
                if (playerToMatch.get(other) == match && Bukkit.getPlayer(other) != null) return;
            }
            endMatch(match);
        });
    }

    public void handlePlayerDisconnect(Player player) {
        plugin.getQueueManager().playerLeft(player);
        Match current = playerToMatch.get(player.getUniqueId());
        if (current != null) {
            handleMatchDisconnect(player, current);
            return;
        }

        // Capture match membership before removing — a disconnecting spectator must not trigger a forfeit.
        boolean wasInMatch = matchQueue.contains(player.getUniqueId());
        matchQueue.remove(player.getUniqueId());

        // Cancel lobby queue countdown if a queued player leaves
        if (lobbyQueueTask != null && matchQueue.size() < matchSize) {
            cancelLobbyQueueCountdown(player.getName() + " has disconnected.");
        }

        if (currentState != GameState.ACTIVE && currentState != GameState.STARTING) {
            return;
        }

        // Only an actual match participant disconnecting should forfeit the game.
        if (!wasInMatch) {
            return;
        }

        String quittingArena = getPlayerArena(player.getUniqueId());
        if (!"1".equals(quittingArena) && !"2".equals(quittingArena)) {
            return; // Not in the active game
        }

        // Determine the winning arena
        String winningArena = "1".equals(quittingArena) ? "2" : "1";

        Player winner = null;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!p.getUniqueId().equals(player.getUniqueId())) {
                String arena = getPlayerArena(p.getUniqueId());
                if (winningArena.equals(arena)) {
                    winner = p;
                    break;
                }
            }
        }

        // Broadcast disconnection and victory
        Bukkit.broadcastMessage(ChatColor.RED + "[Tower Defense] " + player.getName() + " has disconnected! The match has ended.");
        if (winner != null) {
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] " + winner.getName() + " wins by forfeit!");
        } else {
            Bukkit.broadcastMessage(ChatColor.GOLD + "[Tower Defense] The match ended because both players disconnected.");
        }

        // Force set the loser's health to 0 to trigger setGameState(GameState.ENDED) and display victory
        arenaHealth.put(quittingArena, 0);
        setGameState(GameState.ENDED);

        // Go back to lobby state after a short delay
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            setGameState(GameState.LOBBY);
        }, 100L); // 5 seconds delay to see the victory screen
    }

    /**
     * Gives up the match for one player. While a teammate is still playing, only this player goes back to
     * the lobby and the match goes on. Otherwise it ends and the other team wins.
     */
    public void forfeit(Player player) {
        // Per-match games (single player and the cloned-world duels) track membership via playerToMatch,
        // not the legacy matchQueue, so resolve the match that way and tear it down through endMatch.
        Match match = playerToMatch.get(player.getUniqueId());
        if (match == null) {
            player.sendMessage(ChatColor.RED + "You are not currently in an active game.");
            return;
        }

        if (finishedMatches.contains(match.getMatchId())) { // already over: this is just the way out
            returnToLobbyFromMatch(player);
            return;
        }
        if (isBeforeStart(match)) {
            playerToMatch.remove(player.getUniqueId());
            player.sendMessage(ChatColor.YELLOW + "You left before the match started.");
            cancelBeforeStart(match, player.getName());
            return;
        }

        String arena = match.getPlayerArenas().getOrDefault(player.getUniqueId(), "1");

        // Tell everyone in the match who forfeited.
        for (UUID id : new ArrayList<>(match.getPlayers())) {
            Player p = playerIn(match, id);
            if (p != null) {
                p.sendMessage(ChatColor.RED + "[Tower Defense] " + player.getName() + " has forfeited the match!");
            }
        }

        match.logEvent("player_forfeit", "player", player.getUniqueId().toString());
        if (getTeam(match, arena).size() > 1) {
            leaveTeam(match, player);
            player.leaveVehicle();
            returnToLobbyFromMatch(player);
            countArmageddonVotes(match);
            return;
        }

        // Run the same end-of-match sequence as a castle defeat: winner splash, chat stats, and a
        // return-to-lobby compass. In multiplayer the opposing arena wins; single-player has no winner.
        // handleMatchEnd keeps the match world alive and schedules teardown, so players can read their
        // stats and leave via the compass rather than being yanked straight to the lobby.
        match.setCurrentState(GameState.ENDED);
        String winningArena = match.getMapData().isSinglePlayer() ? null : ("1".equals(arena) ? "2" : "1");
        handleMatchEnd(match, winningArena);
    }

    public java.util.List<java.util.UUID> getMatchQueue() {
        return matchQueue;
    }

    /** Number of players required to fill a match. Configurable via game.players-per-match (min 2). */
    public int getMatchSize() {
        return matchSize;
    }

    public void toggleQueue(Player player) {
        if (currentState == GameState.ACTIVE || currentState == GameState.STARTING) {
            player.sendMessage(ChatColor.RED + "Cannot join the queue while a game is in progress!");
            return;
        }

        java.util.UUID uuid = player.getUniqueId();
        if (matchQueue.contains(uuid)) {
            matchQueue.remove(uuid);
            player.sendMessage(ChatColor.YELLOW + "You have left the match queue (" + matchQueue.size() + "/" + matchSize + ").");
            giveLobbyItems(player);
            if (lobbyQueueTask != null) {
                cancelLobbyQueueCountdown("A player has left the queue.");
            }
        } else {
            if (matchQueue.size() >= matchSize) {
                player.sendMessage(ChatColor.RED + "The match queue is already full!");
                return;
            }
            matchQueue.add(uuid);
            player.sendMessage(ChatColor.GREEN + "You have joined the match queue (" + matchQueue.size() + "/" + matchSize + ")!");
            giveLobbyItems(player);
            // Start the lobby countdown once at least 2 players are queued; others may still join.
            if (matchQueue.size() >= 2 && lobbyQueueTask == null) {
                startLobbyQueueCountdown();
            }
        }
        updateTabNames();
    }

    public void giveLobbyItems(Player player) {
        player.getInventory().clear();
        player.setHealth(player.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
        player.setFoodLevel(20);
        player.setFireTicks(0);
        for (org.bukkit.potion.PotionEffect effect : player.getActivePotionEffects()) {
            player.removePotionEffect(effect.getType());
        }
        
        player.getInventory().setItem(4, createCompass(player)); // Put it in the center slot
    }

    /**
     * Builds the navigation compass appropriate for the player's current world: a "Return to Lobby"
     * compass in the game world, otherwise the lobby "Game Selector" compass.
     */
    public org.bukkit.inventory.ItemStack createCompass(Player player) {
        org.bukkit.inventory.ItemStack compass = new org.bukkit.inventory.ItemStack(org.bukkit.Material.COMPASS);
        org.bukkit.inventory.meta.ItemMeta meta = compass.getItemMeta();
        if (meta != null) {
            String worldName = player.getWorld().getName();
            if (worldName.equals("game_world")) {
                meta.setDisplayName(ChatColor.RED + "" + ChatColor.BOLD + "Return to Lobby");
                java.util.List<String> lore = new java.util.ArrayList<>();
                lore.add(ChatColor.GRAY + "Left-click to return to the lobby.");
                lore.add(ChatColor.GRAY + "Right-click to teleport forward.");
                meta.setLore(lore);
            } else {
                meta.setDisplayName(ChatColor.GOLD + "" + ChatColor.BOLD + "Game Selector");
                java.util.List<String> lore = new java.util.ArrayList<>();
                lore.add(ChatColor.GRAY + "Click to view open games.");
                meta.setLore(lore);
            }
            compass.setItemMeta(meta);
        }
        return compass;
    }

    /**
     * Guarantees the player is holding the navigation compass appropriate for their current world,
     * without disturbing the rest of their inventory. Used on join and on world change (even mid-match,
     * where {@link #giveLobbyItems} — which wipes the inventory — must not be called).
     *
     * Any compass that does not match the world-appropriate one is stripped. In particular this
     * removes the lobby "Game Selector" matchmaking compass once the player enters the game world /
     * a match has started, so it can't linger and re-open the matchmaking GUI during play.
     */
    public void ensureCompass(Player player) {
        org.bukkit.inventory.ItemStack desired = createCompass(player);
        String desiredName = (desired.getItemMeta() != null && desired.getItemMeta().hasDisplayName())
                ? desired.getItemMeta().getDisplayName() : null;

        org.bukkit.inventory.PlayerInventory inv = player.getInventory();
        boolean hasDesired = false;
        for (int i = 0; i < inv.getSize(); i++) {
            org.bukkit.inventory.ItemStack it = inv.getItem(i);
            if (it == null || it.getType() != org.bukkit.Material.COMPASS) continue;
            String name = (it.hasItemMeta() && it.getItemMeta().hasDisplayName())
                    ? it.getItemMeta().getDisplayName() : null;
            if (desiredName != null && desiredName.equals(name)) {
                hasDesired = true; // keep the world-appropriate compass
            } else {
                inv.setItem(i, null); // strip the wrong-world compass (e.g. the matchmaking compass)
            }
        }
        if (!hasDesired) {
            inv.setItem(4, desired);
        }
    }

    public void openGamesGUI(Player player) {
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.OPEN_GAMES);
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(holder, 27, ChatColor.DARK_BLUE + "Open Games");
        holder.setInventory(gui);

        // Fill background with gray glass panes
        org.bukkit.inventory.ItemStack filler = new org.bukkit.inventory.ItemStack(org.bukkit.Material.GRAY_STAINED_GLASS_PANE);
        org.bukkit.inventory.meta.ItemMeta fillerMeta = filler.getItemMeta();
        if (fillerMeta != null) {
            fillerMeta.setDisplayName(" ");
            filler.setItemMeta(fillerMeta);
        }
        for (int i = 0; i < 27; i++) {
            gui.setItem(i, filler);
        }

        // Slot 11: Single Player Queue
        org.bukkit.inventory.ItemStack singlePlayerItem = new org.bukkit.inventory.ItemStack(org.bukkit.Material.PLAYER_HEAD);
        org.bukkit.inventory.meta.ItemMeta singlePlayerMeta = singlePlayerItem.getItemMeta();
        if (singlePlayerMeta != null) {
            singlePlayerMeta.setDisplayName(ChatColor.AQUA + "" + ChatColor.BOLD + "Single Player");
            java.util.List<String> lore = new java.util.ArrayList<>();
            lore.add(ChatColor.GRAY + "Fight waves of mobs alone!");
            lore.add("");
            lore.add(ChatColor.YELLOW + "• 100 pre-designed waves");
            lore.add(ChatColor.YELLOW + "• Endless mode after wave 100");
            lore.add(ChatColor.YELLOW + "• Starts immediately");
            lore.add("");
            lore.add(ChatColor.GREEN + "Click to join Single Player queue!");
            singlePlayerMeta.setLore(lore);
            singlePlayerItem.setItemMeta(singlePlayerMeta);
        }
        gui.setItem(11, singlePlayerItem);

        gui.setItem(13, multiplayerButton(MatchMode.BLITZ, org.bukkit.Material.BLAZE_POWDER, ChatColor.GOLD, "Short, fast matches!",
                blitzRules()));
        gui.setItem(15, multiplayerButton(MatchMode.STANDARD, org.bukkit.Material.DIAMOND_SWORD, ChatColor.RED, "Long matches with time to build!",
                standardRules()));
        if (botsCanPlay()) {
            gui.setItem(22, createCustomGUIItem(org.bukkit.Material.ZOMBIE_HEAD, ChatColor.GREEN + "" + ChatColor.BOLD + "Play Against a Bot", java.util.List.of(
                    ChatColor.GRAY + "A multiplayer match without other people!", "",
                    ChatColor.YELLOW + "• Beginner, Intermediate or Expert",
                    ChatColor.YELLOW + "• Blitz or Standard, on the map you choose",
                    ChatColor.YELLOW + "• Starts immediately", "",
                    ChatColor.GREEN + "Click to choose your opponent!")));
        }

        player.openInventory(gui);
    }

    private String[] blitzRules() {
        return new String[]{blitzEarnings(), "Armageddon begins after " + plugin.getConfig().getInt("blitz.armageddon-minutes") + " minutes"};
    }

    private String[] standardRules() {
        return new String[]{"Normal gold and EXP", plugin.getConfig().getBoolean("game.armageddon-automatic")
                ? "Armageddon begins after " + plugin.getConfig().getInt("game.armageddon-minutes") + " minutes"
                : "Armageddon only if players vote for it"};
    }

    /** Bots are players on this server, so they can't go to a separate match server. */
    public boolean botsCanPlay() {
        return !isOrchestrated() && !isMatchServerMode();
    }

    /** The menu for a match against a bot: its level in the top row, Blitz or Standard below. */
    public void openBotGUI(Player player, BotLevel chosen) {
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.PLAY_BOT, chosen.name());
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(holder, 45, ChatColor.DARK_BLUE + "Play Against a Bot");
        holder.setInventory(gui);
        org.bukkit.inventory.ItemStack filler = createCustomGUIItem(org.bukkit.Material.GRAY_STAINED_GLASS_PANE, " ", java.util.List.of());
        for (int i = 0; i < 45; i++) gui.setItem(i, filler);

        for (BotLevel level : BotLevel.values()) {
            java.util.List<String> lore = new java.util.ArrayList<>();
            lore.add(ChatColor.GRAY + level.getSummary());
            lore.add("");
            for (String habit : level.getHabits()) lore.add(ChatColor.YELLOW + "• " + habit);
            lore.add("");
            lore.add(level == chosen ? ChatColor.GREEN + "Your opponent" : ChatColor.WHITE + "Click to choose!");
            org.bukkit.inventory.ItemStack item = createCustomGUIItem(level.getIcon(), level.getColor() + "" + ChatColor.BOLD + level.getDisplayName(), lore);
            org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
            meta.setEnchantmentGlintOverride(level == chosen);
            item.setItemMeta(meta);
            gui.setItem(BOT_LEVEL_SLOT + 2 * level.ordinal(), item);
        }
        gui.setItem(BOT_BLITZ_SLOT, botMatchButton(MatchMode.BLITZ, chosen, org.bukkit.Material.BLAZE_POWDER, ChatColor.GOLD, "A short, fast match!", blitzRules()));
        gui.setItem(BOT_STANDARD_SLOT, botMatchButton(MatchMode.STANDARD, chosen, org.bukkit.Material.DIAMOND_SWORD, ChatColor.RED, "A long match with time to build!", standardRules()));
        gui.setItem(BOT_BACK_SLOT, createCustomGUIItem(org.bukkit.Material.ARROW, ChatColor.YELLOW + "Back", java.util.List.of()));
        player.openInventory(gui);
    }

    private static final int BOT_LEVEL_SLOT = 11; // the first level; the others are two slots further each
    private static final int BOT_BLITZ_SLOT = 30;
    private static final int BOT_STANDARD_SLOT = 32;
    private static final int BOT_BACK_SLOT = 36;

    private org.bukkit.inventory.ItemStack botMatchButton(MatchMode mode, BotLevel level, org.bukkit.Material icon, ChatColor color, String summary, String... rules) {
        java.util.List<String> lore = new java.util.ArrayList<>();
        lore.add(ChatColor.GRAY + summary);
        lore.add("");
        for (String rule : rules) lore.add(ChatColor.YELLOW + "• " + rule);
        lore.add("");
        lore.add(ChatColor.GREEN + "Click to play against " + level.getPlayerName() + "!");
        return createCustomGUIItem(icon, color + "" + ChatColor.BOLD + "Play " + mode.getDisplayName(), lore);
    }

    /** Handles a click in the bot menu. {@code chosen}: the level it shows as chosen. */
    public void clickBotGUI(Player player, BotLevel chosen, int slot) {
        for (BotLevel level : BotLevel.values()) {
            if (slot == BOT_LEVEL_SLOT + 2 * level.ordinal()) openBotGUI(player, level);
        }
        if (slot == BOT_BACK_SLOT) openGamesGUI(player);
        if (slot != BOT_BLITZ_SLOT && slot != BOT_STANDARD_SLOT) return;
        player.closeInventory();
        plugin.getQueueManager().startBotMatch(player, slot == BOT_BLITZ_SLOT ? MatchMode.BLITZ : MatchMode.STANDARD, chosen);
    }

    /** The button for one of the two multiplayer queues. */
    private org.bukkit.inventory.ItemStack multiplayerButton(MatchMode mode, org.bukkit.Material icon, ChatColor color, String summary, String... rules) {
        QueueManager queue = plugin.getQueueManager();
        int waiting = queue.getQueuedCount(mode), seconds = queue.getSecondsLeft(mode);
        java.util.List<String> lore = new java.util.ArrayList<>();
        lore.add(ChatColor.GRAY + summary);
        lore.add("");
        for (String rule : rules) lore.add(ChatColor.YELLOW + "• " + rule);
        lore.add("");
        lore.add(ChatColor.WHITE + "Waiting: " + waiting + "/" + queue.getMaxPlayers() + (waiting > 0 && seconds > 0 ? " (starts in " + seconds + "s)" : ""));
        lore.add(ChatColor.GREEN + "Click to join or leave the " + mode.getDisplayName() + " queue!");
        return createCustomGUIItem(icon, color + "" + ChatColor.BOLD + "Multiplayer: " + mode.getDisplayName(), lore);
    }

    public void checkGameStartConditions() {
        if (currentState != GameState.LOBBY) return;
        org.bukkit.World gameWorld = org.bukkit.Bukkit.getWorld("game_world");
        if (gameWorld != null && gameWorld.getPlayers().size() >= matchSize) {
            setGameState(GameState.STARTING);
        }
    }

    public void checkGameStopConditions() {
        if (currentState == GameState.STARTING) {
            org.bukkit.World gameWorld = org.bukkit.Bukkit.getWorld("game_world");
            if (gameWorld == null || gameWorld.getPlayers().size() < matchSize) {
                setGameState(GameState.LOBBY);
                Bukkit.broadcastMessage(ChatColor.RED + "[Tower Defense] Start countdown cancelled. Waiting for players...");
            }
        }
    }

    public void setupWorlds() {
        // Load lobby world
        org.bukkit.WorldCreator lobbyCreator = new org.bukkit.WorldCreator("lobby_world");
        org.bukkit.World lobbyWorld = org.bukkit.Bukkit.createWorld(lobbyCreator);
        if (lobbyWorld != null) {
            lobbyWorld.setGameRule(org.bukkit.GameRule.DO_MOB_SPAWNING, false);
            stopGrowth(lobbyWorld);
        }

        // Sweep any leftover match_xxxx worlds from a previous run (crash, or a delete that was still
        // file-locked when the server shut down) so they don't accumulate on disk.
        cleanupStaleMatchWorlds();

        // Load or reset game world
        resetGameWorld();
    }

    /**
     * Deletes leftover cloned match worlds (folders named "match_...") both at the world-container root
     * and under each loaded world's dimensions/minecraft/ folder where Paper migrates them. Runs at
     * startup, when no match is active, so nothing in use is touched.
     */
    private void cleanupStaleMatchWorlds() {
        File container = Bukkit.getWorldContainer();
        deleteMatchFoldersIn(container);
        for (World w : Bukkit.getWorlds()) {
            deleteMatchFoldersIn(new File(container, w.getName() + "/dimensions/minecraft"));
        }
    }

    private void deleteMatchFoldersIn(File dir) {
        File[] matchDirs = dir.listFiles((d, name) -> name.startsWith("match_"));
        if (matchDirs == null) return;
        for (File matchDir : matchDirs) {
            if (matchDir.isDirectory()) {
                deleteDirectory(matchDir);
                plugin.getLogger().info("Removed stale match world folder: " + matchDir.getAbsolutePath());
            }
        }
    }

    public void resetGameWorld() {
        plugin.getLogger().info("Starting game_world reset process...");
        
        // 1. Unload game_world without saving
        org.bukkit.World gameWorld = org.bukkit.Bukkit.getWorld("game_world");
        if (gameWorld != null) {
            // Teleport any players out first
            org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
            org.bukkit.Location fallbackLoc = lobbyWorld != null ? lobbyWorld.getSpawnLocation() : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation();
            for (Player player : gameWorld.getPlayers()) {
                player.teleport(fallbackLoc);
                player.sendMessage(ChatColor.YELLOW + "You have been teleported to the lobby because the game world is resetting.");
            }
            
            boolean unloaded = org.bukkit.Bukkit.unloadWorld(gameWorld, false);
            plugin.getLogger().info("game_world unload success: " + unloaded);
        }

        // Force JVM GC to release files lock if any (Windows workaround)
        System.gc();

        // 2. Delete the active game_world directory
        java.io.File gameWorldFolder = new java.io.File(org.bukkit.Bukkit.getWorldContainer(), "game_world");
        if (gameWorldFolder.exists()) {
            deleteDirectory(gameWorldFolder);
            plugin.getLogger().info("Deleted active game_world folder.");
        }

        // 2b. Delete the migrated game_world folder inside the primary world (Paper 1.21+ structure)
        String primaryWorldName = org.bukkit.Bukkit.getWorlds().isEmpty() ? "lobby_world" : org.bukkit.Bukkit.getWorlds().get(0).getName();
        java.io.File migratedFolder = new java.io.File(org.bukkit.Bukkit.getWorldContainer(), primaryWorldName + "/dimensions/minecraft/game_world");
        if (migratedFolder.exists()) {
            deleteDirectory(migratedFolder);
            plugin.getLogger().info("Deleted migrated game_world folder in " + primaryWorldName + " directory.");
        }

        // The legacy single "game_world" is no longer used: the multi-map architecture clones a fresh
        // per-match world (match_xxxx) for every game from GAME_WORLD_TEMPLATES. We deliberately do NOT
        // recreate game_world here anymore — recreating it caused Paper to migrate a stray world into
        // lobby_world/dimensions/minecraft/game_world on every startup. This method now only cleans up
        // any leftover game_world folders from older versions.
        plugin.getLogger().info("game_world reset complete (legacy world intentionally not recreated).");
    }

    private void deleteDirectory(java.io.File file) {
        java.io.File[] contents = file.listFiles();
        if (contents != null) {
            for (java.io.File f : contents) {
                deleteDirectory(f);
            }
        }
        file.delete();
    }

    /**
     * Deletes the given match-world folders off the main thread, retrying for a while. After a world is
     * unloaded the OS (especially Windows) can keep region-file handles open for a moment, so the first
     * delete attempt often fails; retrying on an async thread (where sleeping is safe) lets the handles
     * release without freezing the server. Pure filesystem work — no Bukkit API is touched here.
     */
    private void deleteWorldFoldersAsync(String worldName, java.io.File... folders) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            System.gc(); // hint the JVM to release memory-mapped region files
            boolean allGone = false;
            for (int attempt = 1; attempt <= 12 && !allGone; attempt++) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                allGone = true;
                for (java.io.File folder : folders) {
                    if (folder.exists()) {
                        deleteDirectory(folder);
                        if (folder.exists()) allGone = false;
                    }
                }
            }
            if (allGone) {
                plugin.getLogger().info("Cleaned up match world files for: " + worldName);
            } else {
                plugin.getLogger().warning("Could not fully delete match world files for " + worldName
                        + " (files may still be locked); they will be swept on the next server start.");
            }
        });
    }

    public void damageCastle(int amount) {
        damageCastle("1", amount);
    }

    public void damageCastle(String arena, int amount) {
        if (currentState != GameState.ACTIVE) return;

        int current = arenaHealth.getOrDefault(arena, maxCastleHealth);
        int updated = Math.max(0, current - amount);
        arenaHealth.put(arena, updated);
        updateBossBar();
        updateCastleHologram(arena);

        for (Player player : Bukkit.getOnlinePlayers()) {
            if (arena.equals(getPlayerArena(player.getUniqueId()))) {
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1.0f, 0.5f);
            }
            String teamName = "1".equals(arena) ? "Blue Team" : "Red Team";
            player.sendActionBar(ChatColor.RED + "⚠ " + teamName + " Damaged! Health: " + updated + "/" + maxCastleHealth + " ⚠");
        }

        if (updated <= 0) {
            // Defer the game-end transition by a tick. damageCastle() runs from inside the mob
            // movement ticker while it iterates activeMobs; ending immediately would run
            // handleGameEnd() → cleanup() → activeMobs.clear() mid-iteration, throwing a
            // ConcurrentModificationException. The guard avoids re-ending if already transitioned.
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (currentState == GameState.ACTIVE) {
                    setGameState(GameState.ENDED);
                }
            });
        }
    }

    public void showBossBar() {
        if (castleBossBar == null) {
            castleBossBar = Bukkit.createBossBar(
                ChatColor.BLUE + "Blue Team: " + ChatColor.WHITE + arenaHealth.getOrDefault("1", maxCastleHealth) + " HP " +
                ChatColor.GRAY + "| " +
                ChatColor.RED + "Red Team: " + ChatColor.WHITE + arenaHealth.getOrDefault("2", maxCastleHealth) + " HP",
                BarColor.RED,
                BarStyle.SOLID
            );
            castleBossBar.setVisible(true);
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            castleBossBar.addPlayer(player);
        }
    }

    public void updateBossBar() {
        if (castleBossBar == null) return;
        int hp1 = arenaHealth.getOrDefault("1", maxCastleHealth);
        int hp2 = arenaHealth.getOrDefault("2", maxCastleHealth);
        castleBossBar.setTitle(
            ChatColor.BLUE + "Blue Team: " + ChatColor.WHITE + hp1 + " HP " +
            ChatColor.GRAY + "| " +
            ChatColor.RED + "Red Team: " + ChatColor.WHITE + hp2 + " HP"
        );
        double progress1 = (double) hp1 / maxCastleHealth;
        double progress2 = (double) hp2 / maxCastleHealth;
        double progress = (progress1 + progress2) / 2.0;
        castleBossBar.setProgress(Math.max(0.0, Math.min(1.0, progress)));
    }

    public void cleanupBossBar() {
        if (castleBossBar != null) {
            castleBossBar.removeAll();
            castleBossBar = null;
        }
    }

    public void updateCastleHologram(String arena) {
        updateCastleHologram(null, arena);
    }

    public void updateCastleHologram(Match match, String arena) {
        if (currentState != GameState.ACTIVE && currentState != GameState.STARTING) return;

        // The castle sits at the highest-numbered waypoint. The track has Y-splits, so the
        // next-pointer chain can dead-end on a short branch before reaching the castle — the
        // authoring convention is that the max waypoint ID is the end. Pull it from the per-match
        // graph so the Location carries the live match world; fall back to the legacy numeric-sorted
        // list (last element = highest ID) when there's no match (e.g. the periodic HUD ticker).
        Location lastWp;
        if (match != null) {
            lastWp = plugin.getWaypointConfigManager().getLastWaypoint(match, arena);
        } else {
            java.util.List<Location> wps = plugin.getWaypointConfigManager().getWaypoints(arena);
            lastWp = wps.isEmpty() ? null : wps.get(wps.size() - 1);
        }
        if (lastWp == null || lastWp.getWorld() == null) return;

        int health = arenaHealth.getOrDefault(arena, maxCastleHealth);
        double ratio = Math.max(0.0, Math.min(1.0, (double) health / maxCastleHealth));
        int totalBars = 20;
        int filledBars = (int) Math.round(ratio * totalBars);

        ChatColor barColor = ratio >= 0.6 ? ChatColor.GREEN : (ratio >= 0.25 ? ChatColor.YELLOW : ChatColor.RED);
        StringBuilder bar = new StringBuilder();
        bar.append(barColor);
        for (int i = 0; i < filledBars; i++) bar.append("■");
        bar.append(ChatColor.GRAY);
        for (int i = filledBars; i < totalBars; i++) bar.append("■");

        boolean blue = "1".equals(arena);
        ChatColor teamColor = blue ? ChatColor.BLUE : ChatColor.RED;
        String teamName = blue ? "BLUE" : "RED";

        // Two-line, tower-style floating display: a coloured title and a health bar with the count.
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add(teamColor.toString() + ChatColor.BOLD + "⚔ " + teamName + " CASTLE");
        lines.add(ChatColor.RED + "❤ " + bar + ChatColor.GRAY + " ("
                + ChatColor.WHITE + health + ChatColor.GRAY + "/" + maxCastleHealth + ")");

        // Render the lines as a stack of floating ArmorStands, mirroring TowerManager.updateHologram so
        // the display survives chunk reloads: reuse/teleport existing stands, spawn missing ones, trim
        // extras. The periodic game-loop ticker calls this every second, so a stand that unloaded while
        // no player was near the castle is recreated as soon as a player returns and the chunk loads.
        Location base = lastWp.clone().add(0, 3.0, 0);
        java.util.List<ArmorStand> stands = castleHolograms.computeIfAbsent(arena, k -> new java.util.ArrayList<>());

        // Remove any stray castle-hologram stands at this spot that we are NOT tracking — ghosts left
        // by a chunk reload or an earlier render. Without this they stack and the text becomes an
        // unreadable blur. Restricted to invisible marker stands with a custom name so it never touches
        // tower holograms or other entities; the tracked stands below are reused, not removed.
        for (org.bukkit.entity.Entity e : base.getWorld().getNearbyEntities(base, 1.5, 3.0, 1.5)) {
            if (e instanceof ArmorStand as && as.isMarker() && !as.isVisible()
                    && as.getCustomName() != null && !stands.contains(as)) {
                as.remove();
            }
        }

        double spacing = 0.28;
        for (int i = 0; i < lines.size(); i++) {
            String text = lines.get(i);
            Location lineLoc = base.clone().add(0, -i * spacing, 0);
            if (i < stands.size() && stands.get(i) != null && stands.get(i).isValid()) {
                ArmorStand as = stands.get(i);
                as.teleport(lineLoc);
                as.setCustomName(text);
                as.setCustomNameVisible(true);
            } else {
                final String nameText = text;
                ArmorStand newAs = lineLoc.getWorld().spawn(lineLoc, ArmorStand.class, as -> {
                    as.setVisible(false);
                    as.setGravity(false);
                    as.setMarker(true);
                    as.setInvulnerable(true);
                    as.setPersistent(false);
                    as.setCustomName(nameText);
                    as.setCustomNameVisible(true);
                });
                if (i < stands.size()) stands.set(i, newAs);
                else stands.add(newAs);
            }
        }
        while (stands.size() > lines.size()) {
            ArmorStand extra = stands.remove(stands.size() - 1);
            if (extra != null && extra.isValid()) extra.remove();
        }
    }

    public void cleanupCastleHolograms() {
        for (java.util.List<ArmorStand> stands : castleHolograms.values()) {
            for (ArmorStand stand : stands) {
                if (stand != null && stand.isValid()) {
                    stand.remove();
                }
            }
        }
        castleHolograms.clear();
    }

    // --- Active Spells and Matchmaking Systems ---

    public boolean isSpellActive(String arena, String spellType) {
        java.util.Map<String, Long> spells = activeSpells.get(arena);
        if (spells == null) return false;
        Long end = spells.get(spellType.toUpperCase());
        return end != null && GameClock.now() < end;
    }

    /** Returns the end tick of an active spell in the arena, or 0 if not active. */
    public long getSpellEndTime(String arena, String spellType) {
        java.util.Map<String, Long> spells = activeSpells.get(arena);
        if (spells == null) return 0L;
        Long end = spells.get(spellType.toUpperCase());
        if (end == null || GameClock.now() >= end) return 0L;
        return end;
    }

    /** Damages a castle. {@code source} is the attacking mob's key, for the match log. */
    public void damageCastle(Match match, String arena, int amount, String source) {
        int current = match.getArenaHealth().getOrDefault(arena, maxCastleHealth);
        int updated = Math.max(0, current - amount);
        match.getArenaHealth().put(arena, updated);
        if (current > 0) match.logEvent("castle_damage", "arena", arena, "amount", amount, "health", updated, "mob", source);

        // Mirror to the global castle health so the singleton boss bar / holograms reflect the damage.
        // (Only one match is live at a time for these HUD elements.)
        arenaHealth.put(arena, updated);
        updateBossBar();
        updateCastleHologram(match, arena);

        for (UUID id : match.getPlayers()) {
            Player player = playerIn(match, id);
            if (player == null) continue; // back in the lobby
            if (arena.equals(match.getPlayerArenas().get(id))) {
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1.0f, 0.5f);
            }
            String teamName = "1".equals(arena) ? "Blue Team" : "Red Team";
            player.sendActionBar(ChatColor.RED + "⚠ " + teamName + " Damaged! Health: " + updated + "/" + maxCastleHealth + " ⚠");
        }

        if (updated <= 0) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (match.getCurrentState() == GameState.ACTIVE) {
                    match.setCurrentState(GameState.ENDED);
                    handleMatchEnd(match);
                }
            });
        }
    }

    public void damageCastle(Match match, String arena, int amount) {
        damageCastle(match, arena, amount, null);
    }

    // ===================== Armageddon Mode =====================

    /**
     * Per-second Armageddon driver for one match: announces the 5-minute chat countdown, triggers the
     * mode at {@link #armageddonMinutes}, and once active makes the Wither bosses fire skulls
     * that permanently disable towers.
     */
    private void tickArmageddon(Match match) {
        if (match == null || match.getCurrentState() != GameState.ACTIVE) return;
        // Single-player is a solo survival run with no opponent, so the late-game Armageddon escalation
        // (and its tower-disabling Wither bosses) is disabled there entirely.
        if (match.getMapData().isSinglePlayer()) return;
        if (match.getStartTick() <= 0L) return;

        if (match.isArmageddonActive()) {
            tickArmageddonWithers(match);
            return;
        }

        long elapsed = (GameClock.now() - match.getStartTick()) / GameClock.TICKS_PER_SECOND;
        if (!isArmageddonAutomatic(match)) {
            askForArmageddonVotes(match, elapsed);
            return;
        }

        long remaining = armageddonMinutes(match) * 60L - elapsed;

        if (remaining <= 0) {
            triggerArmageddon(match);
            return;
        }

        // Countdown: announce each threshold once, as it is crossed, starting 5 minutes out.
        if (remaining <= ARMAGEDDON_WARN_SECONDS) {
            for (long threshold : ARMAGEDDON_COUNTDOWN_THRESHOLDS) {
                if (remaining <= threshold && threshold < match.getArmageddonLastWarn()) {
                    match.setArmageddonLastWarn(threshold);
                    String pretty = threshold >= 60
                            ? (threshold / 60) + " minute" + (threshold / 60 == 1 ? "" : "s")
                            : threshold + " second" + (threshold == 1 ? "" : "s");
                    for (UUID id : match.getPlayers()) {
                        Player p = playerIn(match, id);
                        if (p == null) continue;
                        p.sendMessage(ChatColor.DARK_RED + "" + ChatColor.BOLD + "[Armageddon] "
                                + ChatColor.RED + "The end draws near... " + ChatColor.YELLOW + pretty
                                + ChatColor.RED + " until ARMAGEDDON.");
                        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1.0f, 0.5f);
                    }
                    break;
                }
            }
        }
    }

    /**
     * Admin/test hook: immediately starts Armageddon mode for a match, bypassing the timer.
     * Returns false if the match isn't an active game or is already in Armageddon.
     */
    public boolean forceArmageddon(Match match) {
        if (match == null || match.getCurrentState() != GameState.ACTIVE) return false;
        if (match.getMapData().isSinglePlayer()) return false; // no Armageddon in solo runs
        if (match.isArmageddonActive()) return false;
        triggerArmageddon(match);
        return true;
    }

    /** From {@code armageddon-minutes} on, opens the vote for everyone who hasn't voted yet, and again every few minutes. */
    private void askForArmageddonVotes(Match match, long elapsedSeconds) {
        int repeat = Math.max(1, plugin.getConfig().getInt("game.armageddon-vote-repeat-minutes")) * 60;
        if (elapsedSeconds < armageddonMinutes(match) * 60L + (long) repeat * match.getArmageddonVotesAsked()) return;
        match.setArmageddonVotesAsked(match.getArmageddonVotesAsked() + 1);
        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p == null || match.getArmageddonVotes().contains(id)) continue;
            p.sendMessage(ChatColor.DARK_RED + "" + ChatColor.BOLD + "[Armageddon] " + ChatColor.YELLOW + "The match has lasted "
                    + elapsedSeconds / 60 + " minutes. Do you want to start Armageddon? " + ChatColor.GRAY + "(or type " + ChatColor.GREEN + "/td vote" + ChatColor.GRAY + ")");
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1.0f, 0.5f);
            com.pauljang.towerDefense.ui.TDMenuHolder holder =
                    new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.ARMAGEDDON_VOTE);
            org.bukkit.inventory.Inventory gui = Bukkit.createInventory(holder, 27, ChatColor.DARK_RED + "Start Armageddon?");
            holder.setInventory(gui);
            for (int i = 0; i < 27; i++) gui.setItem(i, createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " "));
            gui.setItem(11, createCustomGUIItem(Material.LIME_CONCRETE, ChatColor.GREEN + "" + ChatColor.BOLD + "Yes, start Armageddon", java.util.List.of(
                    ChatColor.GRAY + "Castles above 25% health drop to 25%, a Wither",
                    ChatColor.GRAY + "disables towers and sent mobs get stronger.",
                    ChatColor.GRAY + "It begins when more than half of the players want it.")));
            gui.setItem(15, createGUIItem(Material.RED_CONCRETE, ChatColor.RED + "" + ChatColor.BOLD + "No, keep playing"));
            p.openInventory(gui);
        }
    }

    /** Adds a player's vote to start Armageddon now, or takes it back. */
    public void toggleArmageddonVote(Player player) {
        Match match = playerToMatch.get(player.getUniqueId());
        setArmageddonVote(player, match == null || !match.getArmageddonVotes().contains(player.getUniqueId()));
    }

    /** Records whether a player wants Armageddon to start now. */
    public void setArmageddonVote(Player player, boolean added) {
        UUID id = player.getUniqueId();
        Match match = playerToMatch.get(id);
        String problem = null;
        if (match == null || match.getCurrentState() != GameState.ACTIVE) problem = "You can only vote for Armageddon during a match.";
        else if (match.getMapData().isSinglePlayer()) problem = "There is no Armageddon in single player.";
        else if (match.isArmageddonActive()) problem = "Armageddon has already begun.";
        else if (match.getStartTick() <= 0L) problem = "Wait until the build phase is over.";
        if (problem != null) {
            player.sendMessage(ChatColor.RED + problem);
            return;
        }
        boolean before = added ? !match.getArmageddonVotes().add(id) : match.getArmageddonVotes().remove(id);
        if (added && before) return; // voted already
        match.logEvent("armageddon_vote", "player", id.toString(), "wants", added);
        for (UUID other : match.getPlayers()) {
            Player p = playerIn(match, other);
            if (p == null) continue;
            p.sendMessage(ChatColor.DARK_RED + "" + ChatColor.BOLD + "[Armageddon] " + ChatColor.YELLOW + player.getName()
                    + (added ? " wants to start Armageddon now! " : before ? " took back their vote. " : " wants to keep playing. ")
                    + ChatColor.GRAY + "(" + match.getArmageddonVotes().size() + "/" + armageddonVotesNeeded(match) + " votes)");
            if (added && !match.getArmageddonVotes().contains(other)) {
                p.sendMessage(ChatColor.GRAY + "Type " + ChatColor.GREEN + "/td vote" + ChatColor.GRAY + " if you agree.");
            }
        }
        countArmageddonVotes(match);
    }

    /** More than half of everyone still playing: both players in a 1v1, three of four in a 2v2. */
    private int armageddonVotesNeeded(Match match) {
        return (getTeam(match, "1").size() + getTeam(match, "2").size()) / 2 + 1;
    }

    /** Starts Armageddon if enough players voted for it; also called when someone leaves, as that lowers the number needed. Each team needs a vote, so one can't force it on the other. */
    private void countArmageddonVotes(Match match) {
        java.util.Set<UUID> votes = match.getArmageddonVotes();
        if (match.isArmageddonActive() || votes.size() < armageddonVotesNeeded(match)) return;
        for (String arena : new String[]{"1", "2"}) {
            List<Player> team = getTeam(match, arena);
            if (!team.isEmpty() && team.stream().noneMatch(p -> votes.contains(p.getUniqueId()))) return;
        }
        triggerArmageddon(match);
    }

    /** False if Armageddon only comes when players vote for it. In Blitz it always comes. */
    private boolean isArmageddonAutomatic(Match match) {
        return match.getMode() == MatchMode.BLITZ || plugin.getConfig().getBoolean("game.armageddon-automatic");
    }

    private int armageddonMinutes(Match match) {
        return match.getMode() == MatchMode.BLITZ ? plugin.getConfig().getInt("blitz.armageddon-minutes") : plugin.getConfig().getInt("game.armageddon-minutes");
    }

    /** Fires the one-time transition into Armageddon mode for a match. */
    private void triggerArmageddon(Match match) {
        if (match.isArmageddonActive()) return;
        match.setArmageddonActive(true);

        World world = match.getWorld();

        // Distinct arenas that actually hold players = the teams that each get a Wither.
        java.util.LinkedHashSet<String> teamArenas = new java.util.LinkedHashSet<>(match.getPlayerArenas().values());
        if (teamArenas.isEmpty()) teamArenas.add(SINGLE_PLAYER_ARENA);

        // Castles above 25% health drop to 25%. Weaker ones keep what they have.
        int quarter = Math.max(1, maxCastleHealth / 4);
        for (String arena : new String[]{"1", "2"}) {
            int left = Math.min(quarter, match.getArenaHealth().getOrDefault(arena, maxCastleHealth));
            match.getArenaHealth().put(arena, left);
            arenaHealth.put(arena, left);
        }
        updateBossBar();
        updateCastleHologram(match, "1");
        updateCastleHologram(match, "2");

        // Permanent night, clear skies: lock the day/weather cycles (no rain), and disable mob griefing
        // so the Wither's skulls and spawn blast can't carve up the map.
        if (world != null) {
            world.setGameRule(org.bukkit.GameRule.DO_DAYLIGHT_CYCLE, false);
            world.setGameRule(org.bukkit.GameRule.DO_WEATHER_CYCLE, false);
            world.setGameRule(org.bukkit.GameRule.MOB_GRIEFING, false);
            world.setTime(18000L);
            world.setStorm(false);
            world.setThundering(false);
            world.setWeatherDuration(Integer.MAX_VALUE);
            world.setThunderDuration(0);

            // One Wither boss per team. Each spawns at its lane's start (waypoint 0) and traverses the
            // track like a mob — velocity-driven by the mob-movement ticker — flying above the path and
            // firing skulls that permanently disable towers along the way. Scaled +200% and invulnerable
            // so it can't be stopped; rewards are zero. setInvulnerabilityTicks(0) skips the vanilla
            // spawn charge/explosion.
            String witherPreset = "armageddon_wither";
            plugin.getConfig().set("mobs." + witherPreset + ".height-offset", 4.0); // fly above the track
            for (String arena : teamArenas) {
                org.bukkit.entity.Mob spawned = plugin.getMobManager().spawnMob(
                        match, arena, org.bukkit.entity.EntityType.WITHER,
                        0.7, 500.0, 0.0, true, true, 0, 0, witherPreset); // 0.7 blocks per second at first
                if (!(spawned instanceof org.bukkit.entity.Wither wither)) continue;
                wither.setInvulnerable(true);
                wither.setInvulnerabilityTicks(0);
                // Hide the vanilla purple boss health bar; the wither is a swarm mob here, not a fight.
                if (wither.getBossBar() != null) wither.getBossBar().setVisible(false);
                org.bukkit.attribute.AttributeInstance scale = wither.getAttribute(org.bukkit.attribute.Attribute.SCALE);
                if (scale != null) scale.setBaseValue(3.0); // +200% size
                org.bukkit.attribute.AttributeInstance step = wither.getAttribute(org.bukkit.attribute.Attribute.STEP_HEIGHT);
                if (step != null) step.setBaseValue(1.5); // its large body shouldn't snag on the path
                wither.getPersistentDataContainer().set(com.pauljang.towerDefense.TDKeys.ARMAGEDDON_WITHER,
                        org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
                // Never hurts the castle: at the end of the path it starts again.
                wither.getPersistentDataContainer().set(com.pauljang.towerDefense.TDKeys.CASTLE_DAMAGE,
                        org.bukkit.persistence.PersistentDataType.DOUBLE, 0.0);
                match.getArmageddonWithers().add(wither.getUniqueId());
            }
        }

        // Splash + chat explanation for everyone in the match.
        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p == null) continue;
            p.sendTitle(ChatColor.DARK_RED + "" + ChatColor.BOLD + "ARMAGEDDON",
                    ChatColor.RED + "The final battle has begun!", 10, 80, 20);
            p.playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1.0f, 1.0f);
            p.sendMessage("");
            p.sendMessage(ChatColor.DARK_RED + "" + ChatColor.BOLD + "============ ARMAGEDDON ============");
            p.sendMessage(ChatColor.RED + (!isArmageddonAutomatic(match) || getMatchElapsedSeconds(match) < armageddonMinutes(match) * 60L
                    ? "ARMAGEDDON is here:"
                    : "The " + armageddonMinutes(match) + "-minute mark has passed and ARMAGEDDON is here:"));
            p.sendMessage(ChatColor.GRAY + " • Castles above 25% health have been reduced to " + ChatColor.RED + "25%" + ChatColor.GRAY + ".");
            p.sendMessage(ChatColor.GRAY + " • A " + ChatColor.DARK_RED + "Wither boss" + ChatColor.GRAY
                    + " now marches down each lane, firing skulls that " + ChatColor.RED + "disable towers" + ChatColor.GRAY + " until you pay to repair them.");
            p.sendMessage(ChatColor.GRAY + " • Mobs you send now have " + ChatColor.RED + "+25% health and speed" + ChatColor.GRAY + ".");
            if (plugin.getConfig().getDouble("game.armageddon-mob-growth", 0) > 0) {
                p.sendMessage(ChatColor.GRAY + " • They keep getting " + ChatColor.RED + "tougher every minute" + ChatColor.GRAY + ".");
            }
            if (plugin.getConfig().getDouble("game.armageddon-skull-doubling-minutes", 0) > 0) {
                p.sendMessage(ChatColor.GRAY + " • Withers disable nearby towers " + ChatColor.RED + "faster and faster" + ChatColor.GRAY + ".");
            }
            if (plugin.getConfig().getDouble("game.armageddon-wither-speedup-percent") > 0) {
                p.sendMessage(ChatColor.GRAY + " • Withers walk " + ChatColor.RED + "a little faster every minute" + ChatColor.GRAY + ".");
            }
            p.sendMessage(ChatColor.GRAY + " • Night has fallen over the battlefield.");
            p.sendMessage(ChatColor.DARK_RED + "" + ChatColor.BOLD + "===================================");
        }
        plugin.getLogger().info("Armageddon mode triggered for match " + match.getMatchId());
    }

    /**
     * How many skulls each Wither fires per second: slow at first, so a disabled tower is a recoverable
     * setback, then doubling every {@code doubling} minutes (0 = never), up to one a second.
     */
    static double skullsPerSecond(double secondsPerSkull, double doubling, double minutes) {
        double pace = 1 / Math.max(1, secondsPerSkull);
        return doubling > 0 ? Math.min(1, pace * Math.pow(2, minutes / doubling)) : pace;
    }

    /** While Armageddon is active, each Wither randomly lobs a skull that disables a tower on its team. */
    private void tickArmageddonWithers(Match match) {
        World world = match.getWorld();
        if (world == null) return;
        double pace = skullsPerSecond(plugin.getConfig().getDouble("game.armageddon-skull-seconds"),
                plugin.getConfig().getDouble("game.armageddon-skull-doubling-minutes", 0), match.getArmageddonMinutes());
        for (UUID witherId : match.getArmageddonWithers()) {
            org.bukkit.entity.Entity ent = Bukkit.getEntity(witherId);
            if (!(ent instanceof org.bukkit.entity.Wither wither) || wither.isDead() || !wither.isValid()) continue;
            if (random.nextDouble() < pace) fireArmageddonSkull(wither);
        }
    }

    /** Launches a Wither skull at a random still-active tower of the Wither's team near it, and disables it. */
    private void fireArmageddonSkull(org.bukkit.entity.Wither wither) {
        String arena = wither.getPersistentDataContainer().get(
                com.pauljang.towerDefense.TDKeys.ARENA, org.bukkit.persistence.PersistentDataType.STRING);

        double radius = plugin.getConfig().getDouble("game.armageddon-wither-radius");
        Location at = wither.getLocation();
        java.util.List<com.pauljang.towerDefense.towers.Tower> candidates = new java.util.ArrayList<>();
        for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
            if (tower.isDisabled() || tower.isWitherProtected()) continue;
            Location c = tower.getCenterLocation();
            if (radius > 0 && Math.hypot(c.getX() - at.getX(), c.getZ() - at.getZ()) > radius) continue;
            if (arena != null && !arena.equals(plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()))) continue;
            candidates.add(tower);
        }
        if (candidates.isEmpty()) return;
        com.pauljang.towerDefense.towers.Tower target = candidates.get(random.nextInt(candidates.size()));

        Location from = wither.getEyeLocation();
        Location to = target.getCenterLocation().clone().add(0, 1.5, 0);
        org.bukkit.util.Vector dir = to.toVector().subtract(from.toVector());
        if (dir.lengthSquared() < 1.0e-4) return;
        dir.normalize();

        org.bukkit.entity.WitherSkull skull = wither.getWorld().spawn(from, org.bukkit.entity.WitherSkull.class);
        skull.setShooter(wither);
        skull.setDirection(dir);
        skull.setCharged(true);

        // Disable the tower when the skull would arrive — independent of collision, so a skull never misses.
        long travelTicks = Math.max(5L, (long) (from.distance(to) / 0.8));
        final com.pauljang.towerDefense.towers.Tower disableTarget = target;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (disableTarget.isDisabled() || disableTarget.isWitherProtected()) return; // may have been repaired meanwhile
            disableTarget.setDisabledUntil(Long.MAX_VALUE); // permanent for the rest of the match
            disableTarget.setArmageddonDisabled(true);      // distinct "withered" display vs. EMP
            Location c = disableTarget.getCenterLocation();
            if (c.getWorld() != null) {
                c.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION, c.clone().add(0, 1.5, 0), 2);
                c.getWorld().playSound(c, Sound.ENTITY_WITHER_BREAK_BLOCK, 1.0f, 0.8f);
            }
        }, travelTicks);
    }

    /** Removes any Armageddon Wither bosses belonging to a match (called when the match ends). */
    private void clearArmageddonWithers(Match match) {
        if (match == null) return;
        for (UUID id : match.getArmageddonWithers()) {
            org.bukkit.entity.Entity ent = Bukkit.getEntity(id);
            if (ent != null && !ent.isDead()) ent.remove();
        }
        match.getArmageddonWithers().clear();
    }

    private void handleMatchEnd(Match match) {
        handleMatchEnd(match, null);
    }

    /**
     * Runs the end-of-match sequence (winner splash, chat stats, return-to-lobby compass) for every
     * way a game can end. When {@code winnerArenaOverride} is non-null it forces the winning arena —
     * used by forfeits, where both castles may still be standing. When null, the surviving castle wins
     * (the castle-destroyed path).
     */
    private void handleMatchEnd(Match match, String winnerArenaOverride) {
        if (match == null) return;
        if (!finishedMatches.add(match.getMatchId())) return; // already handled

        // Lifecycle sentinel for the ephemeral match-server container (docker/match-server):
        // the entrypoint watchdog tails the log for this exact marker and gracefully stops the
        // server once the match is over. Placed right after the once-only guard above so it fires
        // exactly once per match, for every end path (castle defeat + forfeit, single/multiplayer).
        plugin.getLogger().info("[TD-LIFECYCLE] ENDED matchId=" + match.getMatchId());

        match.setEndTick(GameClock.now());
        long durationSec = getMatchElapsedSeconds(match);
        boolean singlePlayer = match.getMapData().isSinglePlayer();

        // The losing castle is the one that hit 0; the other arena wins. (Single-player has no winner —
        // the lone defender's castle fell.) A forfeit passes the winner explicitly.
        String winnerArena = winnerArenaOverride != null
                ? winnerArenaOverride
                : (match.getArenaHealth().getOrDefault("1", maxCastleHealth) > 0 ? "1" : "2");

        if (match.getLog() != null) {
            match.logEvent("match_end",
                    "winner_arena", singlePlayer ? null : winnerArena,
                    "reason", match.getArenaHealth().containsValue(0) ? "castle_destroyed" : "player_left",
                    "wave", plugin.getWaveManager().getCurrentWave(match),
                    "castle_health", match.getArenaHealth(),
                    "players", match.getLog().playerStats());
            match.getLog().close();
        }

        // Withers from Armageddon mode (if it reached that phase) must stop firing and disappear now.
        clearArmageddonWithers(match);

        // Everything stops, so the world is quiet during the post-game screen. Only the towers stay standing.
        match.setCurrentState(GameState.ENDED);
        plugin.getWaveManager().stopWaves(match);
        plugin.getMobManager().cleanup(match);
        plugin.getTowerManager().silence(match);
        for (UUID id : match.getPlayers()) plugin.getMobManager().clearQueue(id);
        // Towers, spells and income run on the state of the whole server.
        if (activeMatches.values().stream().allMatch(m -> m.getCurrentState() == GameState.ENDED)) {
            cleanupSpells();
            currentState = GameState.ENDED;
        }

        // Build the team rosters for the chat summary.
        java.util.List<String> blueNames = new java.util.ArrayList<>();
        java.util.List<String> redNames = new java.util.ArrayList<>();
        for (UUID id : match.getPlayers()) {
            String name = Bukkit.getOfflinePlayer(id).getName();
            if (name == null) name = id.toString().substring(0, 8);
            if (playerToMatch.get(id) != match) name += " (left)";
            if ("1".equals(match.getPlayerArenas().getOrDefault(id, "1"))) blueNames.add(name);
            else redNames.add(name);
        }

        for (UUID id : match.getPlayers()) {
            Player p = playerIn(match, id);
            if (p == null) continue;
            String arena = match.getPlayerArenas().getOrDefault(id, "1");
            boolean won = !singlePlayer && arena.equals(winnerArena);

            // 1) Winner / loser splash screen.
            if (singlePlayer) {
                int wave = plugin.getWaveManager().getCurrentWave(match);
                p.sendTitle(ChatColor.RED + "" + ChatColor.BOLD + "GAME OVER",
                        ChatColor.GRAY + "Your castle has fallen on wave " + wave, 10, 80, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_WITHER_DEATH, 0.6f, 1.0f);
            } else if (won) {
                p.sendTitle(ChatColor.GREEN + "" + ChatColor.BOLD + "VICTORY!",
                        ChatColor.YELLOW + "Your castle stood strong!", 10, 80, 20);
                p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
            } else {
                p.sendTitle(ChatColor.RED + "" + ChatColor.BOLD + "DEFEAT",
                        ChatColor.GRAY + "Your castle has fallen!", 10, 80, 20);
                p.playSound(p.getLocation(), Sound.ENTITY_WITHER_DEATH, 0.6f, 1.0f);
            }

            // 2) Match summary in chat: team rosters + duration.
            p.sendMessage("");
            p.sendMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "============ MATCH OVER ============");
            if (!singlePlayer) {
                p.sendMessage(ChatColor.YELLOW + "Winner: "
                        + ("1".equals(winnerArena) ? ChatColor.BLUE + "BLUE Team" : ChatColor.RED + "RED Team"));
            }
            p.sendMessage(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + formatDuration(durationSec));
            p.sendMessage(ChatColor.BLUE + "Blue Team: " + ChatColor.WHITE
                    + (blueNames.isEmpty() ? "—" : String.join(", ", blueNames)));
            if (!singlePlayer) {
                p.sendMessage(ChatColor.RED + "Red Team: " + ChatColor.WHITE
                        + (redNames.isEmpty() ? "—" : String.join(", ", redNames)));
            }

            // 3) Personal stats.
            int spawned = match.getMobsSpawned().getOrDefault(id, 0);
            int killed = match.getMobsKilled().getOrDefault(id, 0);
            double dmg = match.getDamageDealt().getOrDefault(id, 0.0);
            int goldEarned = match.getTotalGoldEarned().getOrDefault(id, 0);
            int xpEarned = match.getTotalExpEarned().getOrDefault(id, 0);
            p.sendMessage(ChatColor.AQUA + "" + ChatColor.BOLD + "Your Stats:");
            p.sendMessage(ChatColor.GRAY + " • Mobs spawned: " + ChatColor.WHITE + spawned);
            p.sendMessage(ChatColor.GRAY + " • Mobs killed: " + ChatColor.WHITE + killed
                    + ChatColor.GRAY + " (" + String.format("%.1f", dmg) + " damage dealt)");
            p.sendMessage(ChatColor.GRAY + " • Total Gold earned: " + ChatColor.GOLD + goldEarned);
            p.sendMessage(ChatColor.GRAY + " • Total XP gained: " + ChatColor.GREEN + xpEarned);
            p.sendMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "===================================");
            p.sendMessage(ChatColor.YELLOW + "Click the " + ChatColor.GOLD + "compass"
                    + ChatColor.YELLOW + " to return to the lobby.");

            // 4) Do NOT kick the player out. Swap their game items for a single return-to-lobby compass.
            p.getInventory().clear();
            p.getInventory().remove(Material.ARROW);
            p.setFireTicks(0);
            for (org.bukkit.potion.PotionEffect effect : p.getActivePotionEffects()) {
                p.removePotionEffect(effect.getType());
            }
            p.setGameMode(org.bukkit.GameMode.ADVENTURE);
            p.setAllowFlight(true);
            p.getInventory().setItem(4, createReturnToLobbyCompass());
        }

        // Safety net: if players linger in the dead match world, tear it down automatically after 2
        // minutes so the cloned world can't leak. Players who click the compass leave sooner.
        final UUID matchId = match.getMatchId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Match m = activeMatches.get(matchId);
            if (m != null) endMatch(m);
        }, 20L * 120L);

        // Players waiting for this match to finish can start theirs, after a moment to read the results.
        Bukkit.getScheduler().runTaskLater(plugin, () -> plugin.getQueueManager().checkQueues(), 20L * 10L);
    }

    /** A compass that returns a player from a finished match to the lobby (recognised by isLobbyCompass). */
    public org.bukkit.inventory.ItemStack createReturnToLobbyCompass() {
        org.bukkit.inventory.ItemStack compass = new org.bukkit.inventory.ItemStack(Material.COMPASS);
        org.bukkit.inventory.meta.ItemMeta meta = compass.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(ChatColor.RED + "" + ChatColor.BOLD + "Return to Lobby");
            java.util.List<String> lore = new java.util.ArrayList<>();
            lore.add(ChatColor.GRAY + "Click to leave the match and return to the lobby.");
            meta.setLore(lore);
            compass.setItemMeta(meta);
        }
        return compass;
    }

    /**
     * Sends a player to the "lobby" server through the Velocity proxy via the BungeeCord/Velocity
     * "Connect" plugin message. Used by match-server containers so a finished player is moved back to
     * the real lobby server instead of the container's local (blank) lobby_world.
     */
    private void sendToLobbyViaProxy(Player player) {
        try {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out = new java.io.DataOutputStream(b);
            out.writeUTF("Connect");
            out.writeUTF("lobby");
            player.sendPluginMessage(plugin, "bungeecord:main", b.toByteArray());
            player.sendMessage(ChatColor.YELLOW + "Returning you to the lobby...");
        } catch (java.io.IOException e) {
            plugin.getLogger().warning("Failed to send " + player.getName() + " to lobby via proxy: " + e.getMessage());
        }
    }

    /**
     * Sends a single player from a finished match back to the lobby (compass click). Once the last
     * player has left the match world, the match is fully torn down.
     */
    public void returnToLobbyFromMatch(Player player) {
        // In an ephemeral match-server container, the local lobby_world is a blank placeholder. Send the
        // player back to the real lobby server through the proxy instead of teleporting them locally.
        if (isMatchServerMode()) {
            playerToMatch.remove(player.getUniqueId());
            playerScoreboards.remove(player.getUniqueId());
            sendToLobbyViaProxy(player);
            return;
        }
        Match match = playerToMatch.get(player.getUniqueId());
        org.bukkit.World lobby = Bukkit.getWorld("lobby_world");
        Location lobbySpawn = lobby != null ? lobby.getSpawnLocation() : Bukkit.getWorlds().get(0).getSpawnLocation();

        playerToMatch.remove(player.getUniqueId());
        playerScoreboards.remove(player.getUniqueId());
        player.teleport(lobbySpawn);
        player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        player.setGameMode(org.bukkit.GameMode.ADVENTURE);
        player.setAllowFlight(true);
        giveLobbyItems(player);
        player.sendMessage(ChatColor.YELLOW + "You have returned to the lobby.");

        // If nobody is left in the match world, finish tearing it down.
        if (match != null) {
            boolean anyoneLeft = false;
            for (UUID id : match.getPlayers()) {
                Player p = Bukkit.getPlayer(id);
                if (p != null && p.isOnline() && p.getWorld().equals(match.getWorld())) {
                    anyoneLeft = true;
                    break;
                }
            }
            if (!anyoneLeft) endMatch(match);
        }
    }

    /**
     * Cleanly tears down a match: stops its wave session, returns its players to the lobby, releases its
     * per-match plot/waypoint config, and unloads + deletes its cloned world (both the server-root copy
     * and Paper's migrated copy under the primary world's dimensions/ folder). When the last match ends
     * the global state drops back to LOBBY so the singleton tower/mob/gold systems go dormant again.
     */
    /** Closes the log of a match that is being torn down without a result. */
    private void abortMatchLog(Match match) {
        if (match.getLog() == null || !match.getLog().isOpen()) return;
        match.logEvent("match_aborted");
        match.getLog().close();
    }

    /** Closes the logs of any running matches when the server stops, and waits until they are saved. */
    public void closeMatchLogs() {
        activeMatches.values().forEach(this::abortMatchLog);
        MatchLog.finishWriting(plugin);
    }

    /**
     * Logs something a player chose to do, with their arena and what they have left afterwards. Call it
     * after paying, so {@code gold_after} and {@code xp_after} are right.
     */
    public void logPlayerAction(UUID uuid, String type, Object... keyValues) {
        Match match = playerToMatch.get(uuid);
        if (match == null) return;
        List<Object> all = new ArrayList<>(List.of("player", uuid.toString(),
                "arena", match.getPlayerArenas().getOrDefault(uuid, "1")));
        Collections.addAll(all, keyValues);
        Collections.addAll(all, "gold_after", match.getPlayerGold().getOrDefault(uuid, 0),
                "xp_after", match.getPlayerExp().getOrDefault(uuid, 0));
        match.logEvent(type, all.toArray());
    }

    public void endMatch(Match match) {
        if (match == null) return;
        if (!tornDownMatches.add(match.getMatchId())) return; // teardown already ran for this match

        activeMatches.remove(match.getMatchId());
        abortMatchLog(match);
        plugin.getWaveManager().stopWaves(match);

        // --- NEW: Clean up match-specific towers and mobs before unloading the world ---
        plugin.getTowerManager().cleanup(match);
        plugin.getMobManager().cleanup(match);

        org.bukkit.World lobby = Bukkit.getWorld("lobby_world");
        Location lobbySpawn = lobby != null ? lobby.getSpawnLocation() : Bukkit.getWorlds().get(0).getSpawnLocation();
        for (UUID id : new ArrayList<>(match.getPlayers())) {
            Match current = playerToMatch.get(id);
            if (current != null && current != match) continue; // already playing a newer match
            playerToMatch.remove(id);
            playerScoreboards.remove(id);
            // Reset mob progression so unlocked/selected tiers don't carry into the player's next match;
            // getMobTier defaults back to Tier 1 and higher tiers default to locked. Per-player removal
            // (not a global clear) keeps any concurrently running match's progression intact.
            playerMobTiers.remove(id);
            playerUnlockedTiers.remove(id);
            // Also drop any mobs the player had queued to send, so the queue starts empty next match.
            plugin.getMobManager().clearQueue(id);
            Player p = Bukkit.getPlayer(id);
            // current == null: they already went back to the lobby themselves, so leave them alone.
            if (p != null && current == match) {
                p.getInventory().clear();
                if (isMatchServerMode()) {
                    sendToLobbyViaProxy(p);
                    continue;
                }
                p.teleport(lobbySpawn);
                p.setGameMode(org.bukkit.GameMode.ADVENTURE);
                p.setAllowFlight(true);
                p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
                giveLobbyItems(p);
                p.sendMessage(ChatColor.YELLOW + "The match has ended. You have been returned to the lobby.");
            }
        }

        // Release per-match config so a future match on the same template loads fresh.
        plugin.getWaypointConfigManager().unloadMatch(match);
        plugin.getPlotConfigManager().unloadMatch(match);

        // Drop the global mirror of this match's plots/waypoints and tear down the shared HUD so neither
        // lingers into the lobby or the next match.
        plugin.getPlotConfigManager().clearGlobal();
        plugin.getWaypointConfigManager().clearGlobal();
        cleanupBossBar();
        cleanupCastleHolograms();

        // Unload and delete the cloned match world.
        org.bukkit.World world = match.getWorld();
        // In match-server mode players are sent to the real lobby via the proxy (above), so don't
        // teleport them into this container's blank local lobby_world as the world is torn down.
        if (!isMatchServerMode() && world != null && !world.getPlayers().isEmpty()) {
            for (Player p : world.getPlayers()) p.teleport(lobbySpawn);
        }
        if (world != null) {
            final String worldName = world.getName();

            // Remove all entities first so chunks aren't held by entity references when we delete the files.
            world.getEntities().forEach(org.bukkit.entity.Entity::remove);

            boolean unloaded = Bukkit.unloadWorld(world, false); // false = do not save the throwaway match world
            plugin.getLogger().info("Unloaded match world " + worldName + ": " + unloaded);

            File container = Bukkit.getWorldContainer();
            File worldFolder = new File(container, worldName);
            // Paper migrates loaded worlds into <primary>/dimensions/minecraft/<name>, so delete that copy too.
            String primaryWorldName = Bukkit.getWorlds().isEmpty() ? "lobby_world" : Bukkit.getWorlds().get(0).getName();
            File migratedFolder = new File(container, primaryWorldName + "/dimensions/minecraft/" + worldName);

            deleteWorldFoldersAsync(worldName, worldFolder, migratedFolder);
        }

        // Drop the global state once no matches remain so towers/mobs/gold stop ticking in the lobby.
        if (activeMatches.isEmpty()) {
            currentState = GameState.LOBBY;
        }
        plugin.getLogger().info("Match " + match.getMatchId() + " ended and cleaned up.");
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> plugin.getQueueManager().checkQueues());
    }

    /**
     * Computes the cost multiplier that would apply to the player's next cast of this spell, without
     * mutating any state. Each successive cast doubles the multiplier; 10 seconds of inactivity on that
     * specific spell resets it back to 1. Used both for display (openUpgradesGUI) and to price a cast.
     */
    public int getNextSpellMultiplier(UUID uuid, String spellType) {
        String spell = spellType.toUpperCase();
        long now = GameClock.now();
        Long last = lastSpellCast.getOrDefault(uuid, Collections.emptyMap()).get(spell);
        int storedMult = spellCostMultiplier.getOrDefault(uuid, Collections.emptyMap()).getOrDefault(spell, 1);
        if (last == null || now - last > SPELL_PRICE_RESET_TICKS) {
            return 1;
        }
        // Within the reset window, every additional cast doubles the cost.
        return storedMult * 2;
    }

    /** The spell behind a button in the Player Upgrades menu, or null. */
    public static String spellInSlot(int slot) {
        return switch (slot) {
            case 12 -> "OVERCHARGE";
            case 13 -> "FREEZE";
            case 14 -> "DAMAGE_STORM";
            case 21 -> "HASTE_RUSH";
            case 22 -> "TOWER_EMP";
            case 23 -> "SLOW_SHIELD";
            default -> null;
        };
    }

    /** How often a player can cast each spell until the next refresh; 0 means no limit. */
    private int getSpellLimit() {
        return plugin.getConfig().getInt("spells.uses-per-refresh");
    }

    /** Ticks between two refreshes; 0 if spells never come back. */
    private long getSpellRefreshTicks() {
        return GameClock.seconds(plugin.getConfig().getInt(getMode() == MatchMode.BLITZ ? "blitz.spell-refresh-minutes" : "spells.refresh-minutes") * 60);
    }

    /** Gives everyone in the match all their spells back every few minutes, counted from the end of the build phase. */
    private void refreshSpells(Match match) {
        if (match.getCurrentState() != GameState.ACTIVE || match.getStartTick() <= 0 || getSpellRefreshTicks() <= 0) return;
        long refreshes = (GameClock.now() - match.getStartTick()) / getSpellRefreshTicks();
        if (refreshes == match.getSpellRefreshes()) return;
        match.setSpellRefreshes(refreshes);
        for (UUID id : match.getSpellsCast().keySet()) {
            Player p = playerIn(match, id);
            if (p != null) p.sendMessage(ChatColor.LIGHT_PURPLE + "Your spells are refreshed: you can cast each one " + getSpellLimit() + " times again!");
        }
        match.getSpellsCast().clear();
    }

    /** How long until the player's spells come back, such as "3m 20s", or "the next match". */
    public String getSpellRefreshTime(UUID uuid) {
        Match match = playerToMatch.get(uuid);
        long every = getSpellRefreshTicks();
        if (match == null || every <= 0) return "the next match";
        long seconds = GameClock.toSecondsCeil(match.getStartTick() <= 0 ? every : every - (GameClock.now() - match.getStartTick()) % every);
        return seconds / 60 + "m " + seconds % 60 + "s";
    }

    /** Sends some zombies to every team that hasn't been sent any mobs for a while, so that it can still earn gold. */
    private void sendPityMobs(Match match) {
        if (match.getCurrentState() != GameState.ACTIVE || match.getStartTick() <= 0 || match.getMapData().isSinglePlayer()) return;
        int wait = plugin.getConfig().getInt("pity-mobs.after-seconds"), count = plugin.getConfig().getInt("pity-mobs.count");
        if (wait <= 0 || count <= 0) return;
        long minutes = getMatchElapsedSeconds(match) / 60;
        for (String arena : new java.util.HashSet<>(match.getPlayerArenas().values())) {
            if (GameClock.now() - match.getLastMobsTick().getOrDefault(arena, match.getStartTick()) < GameClock.seconds(wait)) continue;
            match.getLastMobsTick().put(arena, GameClock.now());
            int gold = plugin.getConfig().getInt("pity-mobs.gold") + (int) minutes * plugin.getConfig().getInt("pity-mobs.gold-per-minute");
            plugin.getMobManager().sendPityMobs(match, arena, (int) Math.min(5, 1 + minutes / 5), count, gold);
            match.logEvent("pity_mobs", "arena", arena, "count", count, "gold", gold);
            for (Player p : getTeam(match, arena)) {
                p.sendMessage(ChatColor.GRAY + "No mobs were sent to you for a while, so " + count + " zombies are coming. Killing them earns "
                        + ChatColor.GOLD + gold + " Gold" + ChatColor.GRAY + " in total.");
            }
        }
    }

    /** How often the player can still cast this spell in their match. */
    public int getSpellUsesLeft(UUID uuid, String spell) {
        Match match = playerToMatch.get(uuid);
        if (getSpellLimit() <= 0 || match == null) return Integer.MAX_VALUE;
        return Math.max(0, getSpellLimit() - match.getSpellsCast().getOrDefault(uuid, Collections.emptyMap()).getOrDefault(spell, 0));
    }

    /** Records that the player just paid {@code cost} for this spell at the given multiplier, for dynamic pricing. */
    public void recordSpellCast(UUID uuid, String spellType, int multiplier, int cost) {
        String spell = spellType.toUpperCase();
        long now = GameClock.now();
        lastSpellCast.computeIfAbsent(uuid, k -> new HashMap<>()).put(spell, now);
        spellCostMultiplier.computeIfAbsent(uuid, k -> new HashMap<>()).put(spell, multiplier);
        lastAnySpellCast.put(uuid, now);
        Match match = playerToMatch.get(uuid);
        if (match != null) match.getSpellsCast().computeIfAbsent(uuid, k -> new HashMap<>()).merge(spell, 1, Integer::sum);
        logPlayerAction(uuid, "spell_cast", "spell", spell.toLowerCase(), "gold_cost", cost);
    }

    /** True if the player is still within the global anti-spam cooldown after any spell cast. */
    public boolean isGlobalSpellOnCooldown(UUID uuid) {
        Long last = lastAnySpellCast.get(uuid);
        return last != null && (GameClock.now() - last) < GLOBAL_SPELL_COOLDOWN_TICKS;
    }

    /** Remaining Freeze-specific cooldown in ticks (0 if ready). */
    public long getFreezeCooldownRemaining(UUID uuid) {
        Long last = lastSpellCast.getOrDefault(uuid, Collections.emptyMap()).get("FREEZE");
        if (last == null) return 0L;
        long remaining = FREEZE_COOLDOWN_TICKS - (GameClock.now() - last);
        return Math.max(0L, remaining);
    }

    public void castSpell(String arena, String spellType, int durationSeconds) {
        String spell = spellType.toUpperCase();
        long endTime = GameClock.now() + GameClock.seconds(durationSeconds);
        activeSpells.computeIfAbsent(arena, k -> new java.util.HashMap<>()).put(spell, endTime);

        // Play cast sound at the middle of the waypoints (3D sound)
        java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
        if (!waypoints.isEmpty()) {
            Location soundLoc = waypoints.get(waypoints.size() / 2);
            Sound castSound = switch (spell) {
                case "OVERCHARGE" -> Sound.BLOCK_ANVIL_PLACE;
                case "FREEZE" -> Sound.BLOCK_GLASS_BREAK;
                case "DAMAGE_STORM" -> Sound.ENTITY_BLAZE_SHOOT;
                case "HASTE_RUSH" -> Sound.ENTITY_BAT_TAKEOFF;
                case "TOWER_EMP" -> Sound.ENTITY_LIGHTNING_BOLT_THUNDER;
                case "SLOW_SHIELD" -> Sound.ITEM_ARMOR_EQUIP_NETHERITE;
                default -> null;
            };
            if (castSound != null) {
                soundLoc.getWorld().playSound(soundLoc, castSound, 2.0f, 1.0f);
            }
        }

        Material blockMat = switch (spell) {
            case "OVERCHARGE" -> Material.EMERALD_BLOCK;
            case "FREEZE" -> Material.SNOW_BLOCK;
            case "DAMAGE_STORM" -> Material.MAGMA_BLOCK;
            case "HASTE_RUSH" -> Material.GOLD_BLOCK;
            case "TOWER_EMP" -> Material.REDSTONE_BLOCK;
            case "SLOW_SHIELD" -> Material.LAPIS_BLOCK;
            default -> null;
        };

        if (blockMat != null) {
            for (Location wp : waypoints) {
                Location floorLoc = wp.clone().subtract(0, 1, 0);
                if (!originalFloorBlocks.containsKey(floorLoc)) {
                    originalFloorBlocks.put(floorLoc, floorLoc.getBlock().getType());
                }
                floorLoc.getBlock().setType(blockMat);
            }

            final long thisRunEndTime = endTime;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (activeSpells.containsKey(arena) && activeSpells.get(arena).getOrDefault(spell, 0L).equals(thisRunEndTime)) {
                    activeSpells.get(arena).remove(spell);
                    restoreFloorBlocks(arena);
                }
            }, durationSeconds * 20L);
        }
    }

    public void restoreFloorBlocks(String arena) {
        String remainingSpell = null;
        if (activeSpells.containsKey(arena)) {
            for (java.util.Map.Entry<String, Long> entry : activeSpells.get(arena).entrySet()) {
                if (GameClock.now() + 1L < entry.getValue()) {
                    remainingSpell = entry.getKey();
                    break;
                }
            }
        }

        java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
        if (remainingSpell != null) {
            Material remainingMat = switch (remainingSpell) {
                case "OVERCHARGE" -> Material.EMERALD_BLOCK;
                case "FREEZE" -> Material.SNOW_BLOCK;
                case "DAMAGE_STORM" -> Material.MAGMA_BLOCK;
                case "HASTE_RUSH" -> Material.GOLD_BLOCK;
                case "TOWER_EMP" -> Material.REDSTONE_BLOCK;
                case "SLOW_SHIELD" -> Material.LAPIS_BLOCK;
                default -> null;
            };
            if (remainingMat != null) {
                for (Location wp : waypoints) {
                    Location floorLoc = wp.clone().subtract(0, 1, 0);
                    floorLoc.getBlock().setType(remainingMat);
                }
                return;
            }
        }

        for (Location wp : waypoints) {
            Location floorLoc = wp.clone().subtract(0, 1, 0);
            Material original = originalFloorBlocks.remove(floorLoc);
            if (original != null) {
                floorLoc.getBlock().setType(original);
            }
        }
    }

    public void cleanupSpells() {
        activeSpells.clear();
        for (java.util.Map.Entry<Location, Material> entry : originalFloorBlocks.entrySet()) {
            entry.getKey().getBlock().setType(entry.getValue());
        }
        originalFloorBlocks.clear();
    }

    public void disableRandomTower(String arena, int durationSeconds) {
        java.util.List<com.pauljang.towerDefense.towers.Tower> arenaTowers = new java.util.ArrayList<>();
        for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
            if (tower.isDisabled()) continue; // Don't re-target an already-disabled tower
            String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            if (arena.equals(towerArena)) {
                arenaTowers.add(tower);
            }
        }
        if (arenaTowers.isEmpty()) {
            return; // No towers to disable
        }
        // Pick a random tower
        java.util.Collections.shuffle(arenaTowers);
        com.pauljang.towerDefense.towers.Tower targetTower = arenaTowers.get(0);
        
        // Set disabled until
        targetTower.setDisabledUntil(GameClock.now() + GameClock.seconds(durationSeconds));
        
        // Play sound and visual effect at the tower
        Location center = targetTower.getCenterLocation();
        center.getWorld().playSound(center, Sound.ENTITY_ITEM_BREAK, 1.0f, 0.5f);
        center.getWorld().playSound(center, Sound.ENTITY_GENERIC_EXPLODE, 0.8f, 0.8f);
        center.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION, center.clone().add(0, 2, 0), 1);
        
        // Alert players on that track
        for (Player player : Bukkit.getOnlinePlayers()) {
            String pArena = getPlayerArena(player.getUniqueId());
            if (playerToMatch.containsKey(player.getUniqueId()) && arena.equals(pArena)) {
                player.sendMessage(ChatColor.RED + "⚡ Your " + targetTower.getType().getDisplayName() + " at " + targetTower.getPlotId() + " has been disabled by an EMP for " + durationSeconds + " seconds! ⚡");
                player.playSound(player.getLocation(), Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 0.8f, 0.8f);
            }
        }
    }

    public void challengePlayer(Player challenger, Player target) {
        if (getPlayerMatch(challenger.getUniqueId()) != null || getPlayerMatch(target.getUniqueId()) != null) {
            challenger.sendMessage(ChatColor.RED + "You or your target are already in a match!");
            return;
        }
        if (challenger.getUniqueId().equals(target.getUniqueId())) {
            challenger.sendMessage(ChatColor.RED + "You cannot challenge yourself!");
            return;
        }

        pendingChallenger = challenger.getUniqueId();
        pendingChallengeTarget = target.getUniqueId();
        challengeTimestamp = System.currentTimeMillis();

        challenger.sendMessage(ChatColor.GOLD + "[Tower Defense] You challenged " + target.getName() + " to a duel! They have 30 seconds to accept.");
        challenger.playSound(challenger.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.2f);
        
        target.sendMessage(ChatColor.GOLD + "[Tower Defense] " + challenger.getName() + " has challenged you to a Tower Defense duel!");
        target.sendMessage(ChatColor.YELLOW + "Type " + ChatColor.GREEN + "/td accept" + ChatColor.YELLOW + " to accept the challenge!");
        target.playSound(target.getLocation(), Sound.EVENT_RAID_HORN, 0.8f, 1.0f);
    }

    /** True if someone has challenged this player to a duel in the last 30 seconds. */
    public boolean isChallenged(UUID id) {
        return id.equals(pendingChallengeTarget) && System.currentTimeMillis() - challengeTimestamp <= 30000L;
    }

    public void acceptChallenge(Player target) {
        if (pendingChallengeTarget == null || !pendingChallengeTarget.equals(target.getUniqueId())) {
            target.sendMessage(ChatColor.RED + "You do not have any pending challenges!");
            return;
        }
        if (System.currentTimeMillis() - challengeTimestamp > 30000L) {
            target.sendMessage(ChatColor.RED + "The challenge has expired!");
            pendingChallenger = null;
            pendingChallengeTarget = null;
            return;
        }
        if (getPlayerMatch(target.getUniqueId()) != null || getPlayerMatch(pendingChallenger) != null) {
            target.sendMessage(ChatColor.RED + "You or the challenger are already in a match!");
            return;
        }
        if (!plugin.getQueueManager().canStart()) {
            target.sendMessage(ChatColor.RED + "Another match is being played. Try again when it's over.");
            return;
        }

        Player challenger = Bukkit.getPlayer(pendingChallenger);
        if (challenger == null || !challenger.isOnline()) {
            target.sendMessage(ChatColor.RED + "The challenger is no longer online!");
            pendingChallenger = null;
            pendingChallengeTarget = null;
            return;
        }

        pendingChallenger = null;
        pendingChallengeTarget = null;

        Bukkit.broadcastMessage(ChatColor.GREEN + "" + ChatColor.BOLD + "========================================");
        Bukkit.broadcastMessage(ChatColor.YELLOW + challenger.getName() + " vs " + target.getName() + " duel accepted! Vote for a map...");
        Bukkit.broadcastMessage(ChatColor.GREEN + "" + ChatColor.BOLD + "========================================");

        // Duels run through the same map-vote -> startMatch pipeline as the normal multiplayer queue
        // (registers a real Match / playerToMatch entry, which the economy and per-match world all key off).
        plugin.getQueueManager().startDuel(challenger, target);
    }

    private void resetPlayerForMatch(Player player, String arena) {
        java.util.UUID uuid = player.getUniqueId();
        playerGold.put(uuid, plugin.getConfig().getInt("game.starting-gold", 150));
        playerExp.put(uuid, 0);
        goldGenLevels.put(uuid, 1);
        swordLevels.put(uuid, 1);
        bowLevels.put(uuid, 1);
        setPlayerArena(uuid, arena);
        player.getInventory().clear();
        // Strip the lobby matchmaking compass so it can't linger into the match.
        player.getInventory().remove(org.bukkit.Material.COMPASS);
        player.setHealth(player.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
        player.setFoodLevel(20);
        player.setFireTicks(0);
        for (org.bukkit.potion.PotionEffect effect : player.getActivePotionEffects()) {
            player.removePotionEffect(effect.getType());
        }
        giveStarterWeapons(player);
    }

    private void teleportToArenaStart(Player player, String arena) {
        java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
        if (!waypoints.isEmpty()) {
            player.teleport(waypoints.get(0).clone().add(0, 1, 0));
        } else {
            player.sendMessage(ChatColor.RED + "Warning: No waypoints configured for Arena " + arena + ". Could not teleport!");
        }
    }

    // --- Economy / Gold System ---

    public int getGold(java.util.UUID uuid) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            return match.getPlayerGold().getOrDefault(uuid, plugin.getConfig().getInt("game.starting-gold", 150));
        }
        return 0;
    }

    public boolean hasGold(java.util.UUID uuid, int amount) {
        return getGold(uuid) >= amount;
    }

    public void addGold(java.util.UUID uuid, int amount, boolean silent) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            int current = match.getPlayerGold().getOrDefault(uuid, 0);
            match.getPlayerGold().put(uuid, current + amount);
            if (amount > 0) match.getTotalGoldEarned().merge(uuid, amount, Integer::sum);

            if (!silent) {
                pendingGold.merge(uuid, amount, Integer::sum);
                Player player = Bukkit.getPlayer(uuid);
                if (player != null && player.isOnline()) {
                    player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.5f, 1.2f);
                }
            }
        }
    }

    public boolean removeGold(java.util.UUID uuid, int amount) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            int current = match.getPlayerGold().getOrDefault(uuid, 0);
            if (current >= amount) {
                match.getPlayerGold().put(uuid, current - amount);
                return true;
            }
        }
        return false;
    }

    public int getExp(java.util.UUID uuid) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            return match.getPlayerExp().getOrDefault(uuid, 0);
        }
        return 0;
    }

    public void addExp(java.util.UUID uuid, int amount) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            int current = match.getPlayerExp().getOrDefault(uuid, 0);
            match.getPlayerExp().put(uuid, current + amount);
            if (amount > 0) match.getTotalExpEarned().merge(uuid, amount, Integer::sum);

            pendingExp.merge(uuid, amount, Integer::sum);
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && player.isOnline()) {
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.4f, 1.5f);
            }
        }
    }

    public boolean removeExp(java.util.UUID uuid, int amount) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            int current = match.getPlayerExp().getOrDefault(uuid, 0);
            if (current >= amount) {
                match.getPlayerExp().put(uuid, current - amount);
                return true;
            }
        }
        return false;
    }

    public String getPlayerArena(java.util.UUID uuid) {
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            return match.getPlayerArenas().getOrDefault(uuid, "1");
        }
        return playerArenas.getOrDefault(uuid, "1");
    }

    public void setPlayerArena(java.util.UUID uuid, String arena) {
        playerArenas.put(uuid, arena);
        // If the player is already in a match, getPlayerArena() reads the match's own arena map and
        // ignores the global one, so mirror the assignment there too — otherwise /td setarena has no
        // effect on a player who is already in a game.
        Match match = playerToMatch.get(uuid);
        if (match != null) {
            match.getPlayerArenas().put(uuid, arena);
        }
    }

    public int getPlayerIncomeRate(java.util.UUID uuid) {
        int genLevel = getGoldGenLevel(uuid);
        String key = "upgrades.gold-gen.level" + genLevel + "-income";
        return goldEarned(switch (genLevel) {
            case 2 -> plugin.getConfig().getInt(key, 20);
            case 3 -> plugin.getConfig().getInt(key, 50);
            case 4 -> plugin.getConfig().getInt(key, 100);
            default -> plugin.getConfig().getInt("upgrades.gold-gen.level1-income", 5);
        });
    }


    public int getGoldGenLevel(java.util.UUID uuid) {
        return goldGenLevels.getOrDefault(uuid, 1);
    }

    public void setGoldGenLevel(java.util.UUID uuid, int level) {
        goldGenLevels.put(uuid, level);
    }

    public int getSwordLevel(java.util.UUID uuid) {
        return swordLevels.getOrDefault(uuid, 1);
    }

    public void setSwordLevel(java.util.UUID uuid, int level) {
        swordLevels.put(uuid, level);
    }

    public int getBowLevel(java.util.UUID uuid) {
        return bowLevels.getOrDefault(uuid, 1);
    }

    public void setBowLevel(java.util.UUID uuid, int level) {
        bowLevels.put(uuid, level);
    }

    public void giveStarterWeapons(Player player) {
        java.util.UUID uuid = player.getUniqueId();
        int sLvl = getSwordLevel(uuid);
        int bLvl = getBowLevel(uuid);
        
        Material swordMat = switch (sLvl) {
            case 2 -> Material.STONE_SWORD;
            case 3 -> Material.IRON_SWORD;
            case 4 -> Material.DIAMOND_SWORD;
            case 5 -> Material.NETHERITE_SWORD;
            default -> Material.WOODEN_SWORD;
        };
        
        Material bowMat = switch (bLvl) {
            case 2, 3 -> Material.CROSSBOW;
            default -> Material.BOW;
        };
        
        replaceItemInInventory(player, swordMat, "SWORD");
        replaceItemInInventory(player, bowMat, "BOW");

        // Clear any arrows that might have been in the inventory
        player.getInventory().remove(Material.ARROW);
        // Strip the lobby matchmaking compass; the world-appropriate compass is granted via ensureCompass.
        player.getInventory().remove(Material.COMPASS);

        // Give Mob Spawner Menu Item in slot 7 (index 7). Single player has no opponent lane to send
        // mobs to, so the spawner is omitted there and the slot is left empty.
        Match playerMatch = getPlayerMatch(uuid);
        boolean singlePlayer = playerMatch != null && playerMatch.getMapData().isSinglePlayer();
        if (!singlePlayer) {
            org.bukkit.inventory.ItemStack spawnerItem = new org.bukkit.inventory.ItemStack(Material.NETHER_STAR);
            org.bukkit.inventory.meta.ItemMeta spawnerMeta = spawnerItem.getItemMeta();
            if (spawnerMeta != null) {
                spawnerMeta.setDisplayName(ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Mob Spawner Menu");
                spawnerMeta.setLore(java.util.Arrays.asList(ChatColor.GRAY + "Right-click to open the Mob Spawner GUI."));
                spawnerItem.setItemMeta(spawnerMeta);
            }
            player.getInventory().setItem(7, spawnerItem);
        } else {
            player.getInventory().setItem(7, null);
        }

        // Give Player Upgrades Menu Item in slot 8 (index 8)
        org.bukkit.inventory.ItemStack upgradeItem = new org.bukkit.inventory.ItemStack(Material.EMERALD);
        org.bukkit.inventory.meta.ItemMeta upgradeMeta = upgradeItem.getItemMeta();
        if (upgradeMeta != null) {
            upgradeMeta.setDisplayName(ChatColor.GOLD + "" + ChatColor.BOLD + "Player Upgrades Menu");
            upgradeMeta.setLore(java.util.Arrays.asList(ChatColor.GRAY + "Right-click to open the Player Upgrades GUI."));
            upgradeItem.setItemMeta(upgradeMeta);
        }
        player.getInventory().setItem(8, upgradeItem);
    }

    private void replaceItemInInventory(Player player, Material newMat, String type) {
        org.bukkit.inventory.PlayerInventory inv = player.getInventory();
        
        if (type.equals("SWORD")) {
            for (int i = 0; i < inv.getSize(); i++) {
                org.bukkit.inventory.ItemStack item = inv.getItem(i);
                if (item != null && item.getType().name().endsWith("_SWORD")) {
                    inv.setItem(i, null);
                }
            }
        } else if (type.equals("BOW")) {
            for (int i = 0; i < inv.getSize(); i++) {
                org.bukkit.inventory.ItemStack item = inv.getItem(i);
                if (item != null && (item.getType() == Material.BOW || item.getType() == Material.CROSSBOW)) {
                    inv.setItem(i, null);
                }
            }
        }
        
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(newMat);
        if (newMat == Material.CROSSBOW) {
            org.bukkit.inventory.meta.CrossbowMeta meta = (org.bukkit.inventory.meta.CrossbowMeta) item.getItemMeta();
            if (meta != null) {
                int bowLvl = getBowLevel(player.getUniqueId());
                if (bowLvl == 2) {
                    meta.addEnchant(org.bukkit.enchantments.Enchantment.QUICK_CHARGE, 1, true);
                } else if (bowLvl == 3) {
                    meta.addEnchant(org.bukkit.enchantments.Enchantment.QUICK_CHARGE, 3, true);
                    meta.addEnchant(org.bukkit.enchantments.Enchantment.PIERCING, 4, true);
                }
                item.setItemMeta(meta);
            }
        }
        
        inv.addItem(item);
    }

    public void upgradeSword(Player player) {
        java.util.UUID uuid = player.getUniqueId();
        int currentLevel = getSwordLevel(uuid);
        if (currentLevel >= 5) {
            player.sendMessage(ChatColor.RED + "Your sword is already at maximum level!");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }
        
        int cost = switch (currentLevel) {
            case 1 -> 80;   // Stone
            case 2 -> 200;  // Iron
            case 3 -> 450;  // Diamond
            case 4 -> 900;  // Netherite
            default -> 9999;
        };
        
        if (getExp(uuid) < cost) {
            player.sendMessage(ChatColor.RED + "Not enough TD EXP! Requires " + cost + " EXP.");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }
        
        removeExp(uuid, cost);
        setSwordLevel(uuid, currentLevel + 1);
        logPlayerAction(uuid, "player_upgrade", "upgrade", "sword", "level", currentLevel + 1, "xp_cost", cost);
        giveStarterWeapons(player);
        player.playSound(player.getLocation(), Sound.BLOCK_ANVIL_USE, 1.0f, 1.2f);
    }

    public void openUpgradesGUI(Player player) {
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.PLAYER_UPGRADES);
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(holder, 54, ChatColor.DARK_BLUE + "Player Upgrades");
        holder.setInventory(gui);
        java.util.UUID uuid = player.getUniqueId();
        
        org.bukkit.inventory.ItemStack border = createGUIItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        org.bukkit.inventory.ItemStack background = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        
        for (int i = 0; i < 54; i++) {
            if (i < 9 || i >= 45 || i % 9 == 0 || i % 9 == 8) {
                gui.setItem(i, border);
            } else {
                gui.setItem(i, background);
            }
        }
        
        // 1. Passive Gold Generator (Slot 4 - Top Middle)
        int goldLvl = getGoldGenLevel(uuid);
        Material genMat = Material.GOLD_INGOT;
        String genName = ChatColor.GOLD + "Passive Gold Generator";
        java.util.List<String> genLore = new java.util.ArrayList<>();
        genLore.add(ChatColor.GRAY + "Generates passive gold during the wave.");
        genLore.add(ChatColor.YELLOW + "Current Level: " + ChatColor.WHITE + goldLvl + "/4");
        genLore.add(ChatColor.YELLOW + "Current Rate: " + ChatColor.WHITE + getPlayerIncomeRate(uuid) + " Gold/sec");
        genLore.add("");
        if (goldLvl < 4) {
            int nextCost = goldLvl == 1 ? plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level2", 100) : goldLvl == 2 ? plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level3", 300) : plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level4", 600);
            int nextRate = goldLvl == 1 ? plugin.getConfig().getInt("upgrades.gold-gen.level2-income", 20) : goldLvl == 2 ? plugin.getConfig().getInt("upgrades.gold-gen.level3-income", 50) : plugin.getConfig().getInt("upgrades.gold-gen.level4-income", 100);
            genLore.add(ChatColor.GREEN + "Upgrade to Level " + (goldLvl + 1) + ":");
            genLore.add(ChatColor.GRAY + " - Rate: " + goldEarned(nextRate) + " Gold/sec");
            genLore.add(ChatColor.GOLD + " - Cost: " + ChatColor.YELLOW + nextCost + " TD EXP");
            genLore.add("");
            genLore.add(ChatColor.YELLOW + "Click to upgrade!");
        } else {
            genLore.add(ChatColor.RED + "MAX LEVEL REACHED");
        }
        gui.setItem(4, createCustomGUIItem(genMat, genName, genLore));
        
        // 2. Sword Upgrade (Slot 10)
        int sLvl = getSwordLevel(uuid);
        Material swordMat = sLvl == 1 ? Material.WOODEN_SWORD : sLvl == 2 ? Material.STONE_SWORD : sLvl == 3 ? Material.IRON_SWORD : sLvl == 4 ? Material.DIAMOND_SWORD : Material.NETHERITE_SWORD;
        String swordName = ChatColor.AQUA + "Sword Upgrade";
        java.util.List<String> swordLore = new java.util.ArrayList<>();
        swordLore.add(ChatColor.GRAY + "Upgrades your melee combat sword.");
        swordLore.add(ChatColor.YELLOW + "Current Tier: " + ChatColor.WHITE + swordMat.name().replace("_", " "));
        swordLore.add("");
        if (sLvl < 5) {
            int nextCost = sLvl == 1 ? plugin.getConfig().getInt("upgrades.sword.upgrade-costs.level2", 80) : sLvl == 2 ? plugin.getConfig().getInt("upgrades.sword.upgrade-costs.level3", 200) : sLvl == 3 ? plugin.getConfig().getInt("upgrades.sword.upgrade-costs.level4", 450) : plugin.getConfig().getInt("upgrades.sword.upgrade-costs.level5", 900);
            String nextTier = sLvl == 1 ? "Stone" : sLvl == 2 ? "Iron" : sLvl == 3 ? "Diamond" : "Netherite";
            swordLore.add(ChatColor.GREEN + "Upgrade to " + nextTier + " Sword:");
            swordLore.add(ChatColor.GOLD + " - Cost: " + ChatColor.YELLOW + nextCost + " TD EXP");
            swordLore.add("");
            swordLore.add(ChatColor.YELLOW + "Click to upgrade!");
        } else {
            swordLore.add(ChatColor.RED + "MAX LEVEL REACHED");
        }
        gui.setItem(10, createCustomGUIItem(swordMat, swordName, swordLore));
        
        // 3. Bow Upgrade (Slot 11)
        int bLvl = getBowLevel(uuid);
        Material bowMat = bLvl == 1 ? Material.BOW : Material.CROSSBOW;
        String bowName = ChatColor.LIGHT_PURPLE + "Bow Upgrade";
        java.util.List<String> bowLore = new java.util.ArrayList<>();
        bowLore.add(ChatColor.GRAY + "Upgrades your ranged combat weapon.");
        bowLore.add(ChatColor.YELLOW + "Current Weapon: " + ChatColor.WHITE + (bLvl == 1 ? "Bow" : bLvl == 2 ? "Crossbow (Quick Charge I)" : "Crossbow (Quick Charge III + Piercing IV)"));
        bowLore.add("");
        if (bLvl < 3) {
            int nextCost = bLvl == 1 ? plugin.getConfig().getInt("upgrades.bow.upgrade-costs.level2", 150) : plugin.getConfig().getInt("upgrades.bow.upgrade-costs.level3", 450);
            String nextWeapon = bLvl == 1 ? "Crossbow (Quick Charge I)" : "Crossbow (Quick Charge III + Piercing IV)";
            bowLore.add(ChatColor.GREEN + "Upgrade to " + nextWeapon + ":");
            bowLore.add(ChatColor.GOLD + " - Cost: " + ChatColor.YELLOW + nextCost + " TD EXP");
            bowLore.add("");
            bowLore.add(ChatColor.YELLOW + "Click to upgrade!");
        } else {
            bowLore.add(ChatColor.RED + "MAX LEVEL REACHED");
        }
        gui.setItem(11, createCustomGUIItem(bowMat, bowName, bowLore));

        // 4. Defensive Spells (Slot 12, 13, 14)
        int overchargeCost = plugin.getConfig().getInt("spells.overcharge.cost", 250) * getNextSpellMultiplier(uuid, "OVERCHARGE");
        int overchargeDur = plugin.getConfig().getInt("spells.overcharge.duration", 10);
        java.util.List<String> overchargeLore = new java.util.ArrayList<>();
        overchargeLore.add(ChatColor.GRAY + "Increases tower attack speeds on your track by 15%.");
        overchargeLore.add(ChatColor.GRAY + "Duration: " + overchargeDur + " seconds");
        overchargeLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + overchargeCost + " Gold");
        overchargeLore.add("");
        overchargeLore.add(ChatColor.YELLOW + "Click to cast on your track!");
        gui.setItem(12, createCustomGUIItem(Material.EMERALD_BLOCK, ChatColor.GREEN + "" + ChatColor.BOLD + "Spell: Overcharge", overchargeLore));

        int freezeCost = plugin.getConfig().getInt("spells.freeze.cost", 200) * getNextSpellMultiplier(uuid, "FREEZE");
        int freezeDur = plugin.getConfig().getInt("spells.freeze.duration", 10);
        double freezeSlow = plugin.getConfig().getDouble("spells.freeze.slow-multiplier", 0.7);
        int freezePct = (int) Math.round((1.0 - freezeSlow) * 100.0);
        java.util.List<String> freezeLore = new java.util.ArrayList<>();
        freezeLore.add(ChatColor.GRAY + "Slows down mobs traversing your track by " + freezePct + "%.");
        freezeLore.add(ChatColor.GRAY + "(Does not affect slow-immune mobs)");
        freezeLore.add(ChatColor.GRAY + "Duration: " + freezeDur + " seconds");
        freezeLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + freezeCost + " Gold");
        freezeLore.add(ChatColor.RED + "Cooldown: 30 seconds");
        long freezeRemaining = getFreezeCooldownRemaining(uuid);
        if (freezeRemaining > 0) {
            freezeLore.add(ChatColor.RED + "On cooldown: " + GameClock.toSecondsCeil(freezeRemaining) + "s remaining");
        }
        freezeLore.add("");
        freezeLore.add(ChatColor.YELLOW + "Click to cast on your track!");
        gui.setItem(13, createCustomGUIItem(Material.SNOW_BLOCK, ChatColor.AQUA + "" + ChatColor.BOLD + "Spell: Freeze", freezeLore));

        int stormCost = plugin.getConfig().getInt("spells.damage-storm.cost", 300) * getNextSpellMultiplier(uuid, "DAMAGE_STORM");
        int stormDur = plugin.getConfig().getInt("spells.damage-storm.duration", 10);
        double stormDps = plugin.getConfig().getDouble("spells.damage-storm.damage-per-second", 2.0);
        java.util.List<String> stormLore = new java.util.ArrayList<>();
        stormLore.add(ChatColor.GRAY + "Deals periodic damage (" + stormDps + " HP/s) to mobs traversing your track.");
        stormLore.add(ChatColor.GRAY + "Duration: " + stormDur + " seconds");
        stormLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + stormCost + " Gold");
        stormLore.add("");
        stormLore.add(ChatColor.YELLOW + "Click to cast on your track!");
        gui.setItem(14, createCustomGUIItem(Material.MAGMA_BLOCK, ChatColor.RED + "" + ChatColor.BOLD + "Spell: Damage Storm", stormLore));
 
        // 5. Offensive Spells / Sabotages (Slot 21, 22, 23)
        int hasteCost = plugin.getConfig().getInt("spells.haste-rush.cost", 200) * getNextSpellMultiplier(uuid, "HASTE_RUSH");
        int hasteDur = plugin.getConfig().getInt("spells.haste-rush.duration", 6);
        double hasteMult = plugin.getConfig().getDouble("spells.haste-rush.speed-multiplier", 1.6);
        int hastePct = (int) Math.round((hasteMult - 1.0) * 100.0);
        java.util.List<String> hasteLore = new java.util.ArrayList<>();
        hasteLore.add(ChatColor.GRAY + "Makes all mobs " + hastePct + "% faster that are");
        hasteLore.add(ChatColor.GRAY + "currently traversing the opponent's track.");
        hasteLore.add(ChatColor.GRAY + "Duration: " + hasteDur + " seconds");
        hasteLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + hasteCost + " Gold");
        hasteLore.add("");
        hasteLore.add(ChatColor.RED + "Click to cast on OPPONENT'S track!");
        gui.setItem(21, createCustomGUIItem(Material.GOLD_BLOCK, ChatColor.GOLD + "" + ChatColor.BOLD + "Sabotage: Haste Rush", hasteLore));
 
        int empCost = plugin.getConfig().getInt("spells.tower-emp.cost", 250) * getNextSpellMultiplier(uuid, "TOWER_EMP");
        int empDur = plugin.getConfig().getInt("spells.tower-emp.duration", 6);
        java.util.List<String> empLore = new java.util.ArrayList<>();
        empLore.add(ChatColor.GRAY + "Disables a random tower on the opponent's");
        empLore.add(ChatColor.GRAY + "track, stopping its attacks completely.");
        empLore.add(ChatColor.GRAY + "Duration: " + empDur + " seconds");
        empLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + empCost + " Gold");
        empLore.add("");
        empLore.add(ChatColor.RED + "Click to cast on OPPONENT'S track!");
        gui.setItem(22, createCustomGUIItem(Material.REDSTONE_BLOCK, ChatColor.RED + "" + ChatColor.BOLD + "Sabotage: Tower EMP", empLore));
 
        int shieldCost = plugin.getConfig().getInt("spells.slow-shield.cost", 150) * getNextSpellMultiplier(uuid, "SLOW_SHIELD");
        int shieldDur = plugin.getConfig().getInt("spells.slow-shield.duration", 5);
        java.util.List<String> shieldLore = new java.util.ArrayList<>();
        shieldLore.add(ChatColor.GRAY + "Mobs spawned on the opponent's track during the");
        shieldLore.add(ChatColor.GRAY + "spell can't be slowed, frozen or teleported by");
        shieldLore.add(ChatColor.GRAY + "Prismarine, Ice and Chorus Towers or Freeze.");
        shieldLore.add(ChatColor.GRAY + "Duration: " + shieldDur + " seconds");
        shieldLore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + shieldCost + " Gold");
        shieldLore.add("");
        shieldLore.add(ChatColor.RED + "Click to cast on OPPONENT'S track!");
        gui.setItem(23, createCustomGUIItem(Material.LAPIS_BLOCK, ChatColor.BLUE + "" + ChatColor.BOLD + "Sabotage: Slow Shield", shieldLore));

        // Every spell button shows how many casts are left.
        for (int slot = 12; slot <= 23 && getSpellLimit() > 0; slot++) {
            String spell = spellInSlot(slot);
            if (spell == null) continue;
            org.bukkit.inventory.ItemStack button = gui.getItem(slot);
            org.bukkit.inventory.meta.ItemMeta meta = button.getItemMeta();
            java.util.List<String> lore = new java.util.ArrayList<>(meta.getLore());
            int left = Math.min(getSpellLimit(), getSpellUsesLeft(uuid, spell));
            lore.add((left > 0 ? ChatColor.GREEN : ChatColor.RED) + "Uses left: " + left + "/" + getSpellLimit());
            if (getSpellRefreshTicks() > 0) lore.add(ChatColor.GRAY + "All uses come back in " + getSpellRefreshTime(uuid) + ".");
            meta.setLore(lore);
            button.setItemMeta(meta);
            gui.setItem(slot, button);
        }

        // Stats Display (Slot 49)
        java.util.List<String> statLore = new java.util.ArrayList<>();
        statLore.add(ChatColor.GOLD + "Gold: " + ChatColor.YELLOW + "$" + getGold(uuid));
        statLore.add(ChatColor.GREEN + "EXP: " + ChatColor.LIGHT_PURPLE + getExp(uuid) + " XP");
        gui.setItem(49, createCustomGUIItem(Material.PLAYER_HEAD, ChatColor.YELLOW + player.getName() + "'s Stats", statLore));

        // Back to spawner GUI (Slot 45)
        gui.setItem(45, createGUIItem(Material.ARROW, ChatColor.GRAY + "Back to Spawner GUI"));

        gui.setItem(53, createCustomGUIItem(Material.TNT, ChatColor.RED + "" + ChatColor.BOLD + "Sell All Towers", java.util.List.of(
                ChatColor.GRAY + "Sells every tower you placed for",
                ChatColor.GRAY + "half of what you paid for it.",
                ChatColor.GRAY + "Withered towers must be repaired first.",
                "",
                ChatColor.YELLOW + "Click, then confirm.")));

        // Vote to start Armageddon early (multiplayer only)
        Match voteMatch = playerToMatch.get(uuid);
        if (voteMatch != null && !voteMatch.getMapData().isSinglePlayer() && !voteMatch.isArmageddonActive()) {
            java.util.List<String> voteLore = new java.util.ArrayList<>();
            voteLore.add(ChatColor.GRAY + (isArmageddonAutomatic(voteMatch)
                    ? "Start Armageddon now instead of at " + armageddonMinutes(voteMatch) + " minutes."
                    : "Armageddon only starts if players vote for it."));
            voteLore.add(ChatColor.GRAY + "Needs more than half of the players,");
            voteLore.add(ChatColor.GRAY + "with at least one from each team.");
            voteLore.add("");
            voteLore.add(ChatColor.YELLOW + "Votes: " + ChatColor.WHITE + voteMatch.getArmageddonVotes().size() + "/" + armageddonVotesNeeded(voteMatch));
            voteLore.add(voteMatch.getArmageddonVotes().contains(uuid)
                    ? ChatColor.RED + "Click to take back your vote." : ChatColor.GREEN + "Click to vote!");
            gui.setItem(40, createCustomGUIItem(Material.WITHER_SKELETON_SKULL,
                    ChatColor.DARK_RED + "" + ChatColor.BOLD + "Vote for Armageddon", voteLore));
        }

        player.openInventory(gui);
    }

    private org.bukkit.inventory.ItemStack createCustomGUIItem(Material material, String name, java.util.List<String> lore) {
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(material);
        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            meta.setLore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private org.bukkit.inventory.ItemStack createGUIItem(Material material, String name) {
        return createCustomGUIItem(material, name, new java.util.ArrayList<>());
    }

    private org.bukkit.inventory.ItemStack createPotionGUIItem(String effectName, String fallbackName, String displayName, java.util.List<String> lore) {
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(Material.SPLASH_POTION);
        org.bukkit.inventory.meta.PotionMeta meta = (org.bukkit.inventory.meta.PotionMeta) item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(displayName);
            meta.setLore(lore);
            org.bukkit.potion.PotionEffectType type = org.bukkit.potion.PotionEffectType.getByName(effectName);
            if (type == null) {
                type = org.bukkit.potion.PotionEffectType.getByName(fallbackName);
            }
            if (type != null) {
                int duration = (effectName.contains("HEAL") || effectName.contains("HARM") || effectName.contains("DAMAGE")) ? 1 : 200;
                meta.addCustomEffect(new org.bukkit.potion.PotionEffect(type, duration, 1), true);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    public void startLobbyQueueCountdown() {
        if (lobbyQueueTask != null) return;

        lobbyQueueSecondsLeft = 45;

        for (java.util.UUID uuid : matchQueue) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) {
                p.sendMessage(ChatColor.GREEN + "Match found! Transporting to game in 45 seconds.");
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, 1.0f);
            }
        }
        
        lobbyQueueTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            lobbyQueueSecondsLeft--;
            
            if (lobbyQueueSecondsLeft <= 0) {
                if (lobbyQueueTask != null) {
                    lobbyQueueTask.cancel();
                    lobbyQueueTask = null;
                }
                
                setGameState(GameState.STARTING);
                return;
            }
            
            if (lobbyQueueSecondsLeft == 20 || lobbyQueueSecondsLeft == 10 || lobbyQueueSecondsLeft <= 5) {
                for (java.util.UUID uuid : matchQueue) {
                    Player p = Bukkit.getPlayer(uuid);
                    if (p != null) {
                        p.sendMessage(ChatColor.YELLOW + "Transporting in " + lobbyQueueSecondsLeft + " seconds...");
                        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f);
                        p.sendTitle(ChatColor.YELLOW + String.valueOf(lobbyQueueSecondsLeft), ChatColor.GRAY + "seconds until transport", 0, 20, 0);
                    }
                }
            }
        }, 20L, 20L);
    }

    /**
     * Forces the lobby countdown to finish in 3 seconds, transporting everyone queued. Requires at
     * least 2 players; starts the countdown first if it isn't already running.
     */
    public void forceStartMatch() {
        if (matchQueue.size() < 2) return;
        if (lobbyQueueTask == null) startLobbyQueueCountdown();
        lobbyQueueSecondsLeft = 3; // Force transport in 3 seconds
    }

    // Per-player sidebar scoreboards, reused across ticks so updates don't flicker.
    private final Map<UUID, org.bukkit.scoreboard.Scoreboard> playerScoreboards = new HashMap<>();

    public void updateScoreboard(Player player) {
        UUID uuid = player.getUniqueId();
        Match match = playerToMatch.get(uuid);

        // Not in a match, or registered to a match but not yet physically in its world (e.g. still in
        // the lobby during the pre-teleport countdown): tear down any sidebar we gave them and restore
        // the main scoreboard. Players join playerToMatch ~5s before they are teleported in, so gating
        // on world membership keeps the sidebar hidden until they actually arrive in the game world.
        if (match == null || match.getWorld() == null || !player.getWorld().equals(match.getWorld())) {
            if (playerScoreboards.remove(uuid) != null) {
                player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            }
            return;
        }

        // Get (or build) this player's dedicated scoreboard + sidebar objective.
        org.bukkit.scoreboard.Scoreboard board = playerScoreboards.get(uuid);
        org.bukkit.scoreboard.Objective obj;
        if (board == null || player.getScoreboard() != board) {
            board = Bukkit.getScoreboardManager().getNewScoreboard();
            obj = board.registerNewObjective("td_sidebar", "dummy",
                    ChatColor.GOLD + "" + ChatColor.BOLD + "TOWER DEFENSE");
            obj.setDisplaySlot(org.bukkit.scoreboard.DisplaySlot.SIDEBAR);
            playerScoreboards.put(uuid, board);
            player.setScoreboard(board);
        } else {
            obj = board.getObjective("td_sidebar");
            if (obj == null) {
                obj = board.registerNewObjective("td_sidebar", "dummy",
                        ChatColor.GOLD + "" + ChatColor.BOLD + "TOWER DEFENSE");
                obj.setDisplaySlot(org.bukkit.scoreboard.DisplaySlot.SIDEBAR);
            }
        }

        // Compose the lines (top to bottom).
        String arena = getPlayerArena(uuid);
        String teamLabel = "1".equals(arena)
                ? ChatColor.BLUE + "" + ChatColor.BOLD + "BLUE"
                : ChatColor.RED + "" + ChatColor.BOLD + "RED";
        int myHealth = match.getArenaHealth().getOrDefault(arena, maxCastleHealth);

        // Strikethrough spaces render as a clean horizontal rule regardless of font glyph support.
        String sep = ChatColor.DARK_GRAY + "" + ChatColor.STRIKETHROUGH + "              ";

        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add(sep);
        lines.add(ChatColor.GRAY + "Time: " + ChatColor.WHITE + formatDuration(getMatchElapsedSeconds(match)));
        lines.add(ChatColor.GRAY + "Team: " + teamLabel);
        lines.add(ChatColor.GOLD + "Gold: " + ChatColor.WHITE + "$" + getGold(uuid));
        lines.add(ChatColor.GREEN + "EXP: " + ChatColor.WHITE + getExp(uuid) + " XP");
        lines.add(" "); // spacer
        lines.add(ChatColor.RED + "" + ChatColor.BOLD + "Your Castle " + ChatColor.GRAY + "(" + myHealth + "/" + maxCastleHealth + ")");
        lines.add(healthBar(myHealth));
        if (match.getMapData().isSinglePlayer()) {
            int wave = plugin.getWaveManager().getCurrentWave(match);
            lines.add("  "); // spacer
            lines.add(ChatColor.AQUA + "" + ChatColor.BOLD + "Wave: " + ChatColor.WHITE + wave);
        } else {
            String oppArena = "1".equals(arena) ? "2" : "1";
            int oppHealth = match.getArenaHealth().getOrDefault(oppArena, maxCastleHealth);
            lines.add("  "); // spacer
            lines.add(ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Enemy Castle " + ChatColor.GRAY + "(" + oppHealth + "/" + maxCastleHealth + ")");
            lines.add(healthBar(oppHealth));
        }
        lines.add(sep);

        renderSidebar(board, obj, lines);
    }

    /**
     * Renders the given lines into the sidebar objective using one team per row. Each row uses a unique,
     * invisible entry string (a color code) as a stable key and carries its visible text in the team
     * prefix, so re-rendering each tick updates text in place rather than removing/re-adding lines
     * (which causes flicker).
     */
    private void renderSidebar(org.bukkit.scoreboard.Scoreboard board, org.bukkit.scoreboard.Objective obj, java.util.List<String> lines) {
        int n = lines.size();
        for (int i = 0; i < n; i++) {
            String teamId = "td_line_" + i;
            String entry = ChatColor.values()[i].toString() + ChatColor.RESET; // unique + invisible
            org.bukkit.scoreboard.Team team = board.getTeam(teamId);
            if (team == null) {
                team = board.registerNewTeam(teamId);
            }
            if (!team.hasEntry(entry)) {
                team.addEntry(entry);
            }
            team.setPrefix(lines.get(i));
            obj.getScore(entry).setScore(n - i); // higher score = higher on the sidebar
        }
        // Drop any rows left over from a previously longer render.
        for (int i = n; i < ChatColor.values().length; i++) {
            String teamId = "td_line_" + i;
            String entry = ChatColor.values()[i].toString() + ChatColor.RESET;
            board.resetScores(entry);
            org.bukkit.scoreboard.Team team = board.getTeam(teamId);
            if (team != null) team.unregister();
        }
    }

    /**
     * Builds a 10-segment castle-health bar using the same "■" glyph as the castle holograms (proven to
     * render here). Filled segments are coloured by remaining ratio; the rest are dark gray.
     */
    private String healthBar(int health) {
        int totalBars = 10;
        double ratio = maxCastleHealth > 0 ? (double) health / maxCastleHealth : 0.0;
        ratio = Math.max(0.0, Math.min(1.0, ratio));
        int filled = (int) Math.round(ratio * totalBars);

        ChatColor color = ratio >= 0.6 ? ChatColor.GREEN : ratio >= 0.25 ? ChatColor.YELLOW : ChatColor.RED;

        StringBuilder bar = new StringBuilder();
        bar.append(color);
        for (int i = 0; i < filled; i++) bar.append("■");
        bar.append(ChatColor.DARK_GRAY);
        for (int i = filled; i < totalBars; i++) bar.append("■");
        return bar.toString();
    }

    /** Elapsed seconds since the match started (0 before the start time is set). */
    public long getMatchElapsedSeconds(Match match) {
        if (match == null || match.getStartTick() <= 0L) return 0L;
        long end = match.getEndTick() > 0L ? match.getEndTick() : GameClock.now();
        return Math.max(0L, (end - match.getStartTick()) / GameClock.TICKS_PER_SECOND);
    }

    /** Formats a duration in seconds as M:SS (or H:MM:SS past an hour). */
    public String formatDuration(long totalSeconds) {
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format("%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format("%d:%02d", minutes, seconds);
    }

    // --- End-of-game stat tracking (per match, per player) ---

    public void recordMobSpawned(java.util.UUID uuid, int count) {
        Match match = playerToMatch.get(uuid);
        if (match != null) match.getMobsSpawned().merge(uuid, count, Integer::sum);
    }

    public void recordMobKilled(java.util.UUID uuid) {
        Match match = playerToMatch.get(uuid);
        if (match != null) match.getMobsKilled().merge(uuid, 1, Integer::sum);
    }

    public void recordDamageDealt(java.util.UUID uuid, double amount) {
        Match match = playerToMatch.get(uuid);
        if (match != null) match.getDamageDealt().merge(uuid, amount, Double::sum);
    }

    public void updateTabNames() {
        // Show each player's team in the tab player list and group the names by team. The vanilla tab
        // list orders players by their scoreboard team's registered name, so we use "td_team_1" (Blue)
        // and "td_team_2" (Red) to make Blue sort above Red. The coloured prefix labels which team each
        // player is on. Teams live on each viewer's own sidebar board, since that is the scoreboard the
        // client uses to render and sort the tab list.
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            UUID vid = viewer.getUniqueId();
            Match match = playerToMatch.get(vid);
            org.bukkit.scoreboard.Scoreboard board = playerScoreboards.get(vid);
            if (match == null || board == null || viewer.getScoreboard() != board) {
                continue;
            }

            org.bukkit.scoreboard.Team blue = getOrCreateTabTeam(board, "td_team_1",
                    ChatColor.BLUE, ChatColor.BLUE + "" + ChatColor.BOLD + "[BLUE] " + ChatColor.RESET);
            org.bukkit.scoreboard.Team red = getOrCreateTabTeam(board, "td_team_2",
                    ChatColor.RED, ChatColor.RED + "" + ChatColor.BOLD + "[RED] " + ChatColor.RESET);

            for (UUID id : match.getPlayers()) {
                Player p = playerIn(match, id);
                if (p == null) { // left the match early
                    String name = Bukkit.getOfflinePlayer(id).getName();
                    if (name != null) {
                        blue.removeEntry(name);
                        red.removeEntry(name);
                    }
                    continue;
                }
                String arena = match.getPlayerArenas().getOrDefault(id, "1");
                org.bukkit.scoreboard.Team team = "1".equals(arena) ? blue : red;
                // addEntry moves the player off any other team on this board, so a re-assigned
                // player (e.g. via /td setarena) lands in the right group on the next tick.
                if (!team.hasEntry(p.getName())) {
                    team.addEntry(p.getName());
                }
            }
        }
    }

    private org.bukkit.scoreboard.Team getOrCreateTabTeam(org.bukkit.scoreboard.Scoreboard board,
            String id, ChatColor color, String prefix) {
        org.bukkit.scoreboard.Team team = board.getTeam(id);
        if (team == null) {
            team = board.registerNewTeam(id);
        }
        team.setColor(color);
        team.setPrefix(prefix);
        return team;
    }

    public void cancelLobbyQueueCountdown(String reason) {
        if (lobbyQueueTask != null) {
            lobbyQueueTask.cancel();
            lobbyQueueTask = null;
        }
        lobbyQueueSecondsLeft = 0;
        
        for (java.util.UUID uuid : matchQueue) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) {
                p.sendMessage(ChatColor.RED + "Queue countdown cancelled: " + reason);
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                p.sendTitle(" ", " ", 0, 10, 0);
            }
        }
    }
}