package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.GameState;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.core.MatchMode;
import com.pauljang.towerDefense.core.QueueManager;
import com.pauljang.towerDefense.data.TDWaypoint;
import com.pauljang.towerDefense.entities.MobManager;
import com.pauljang.towerDefense.towers.Tower;
import com.pauljang.towerDefense.towers.TowerManager;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Two opponents to practise against, added with {@code /td addbot}. They wait in the lobby, join the multiplayer
 * queue a person is in, play like a beginner and come back to the lobby afterwards. They pay the same prices and
 * click the same menus as everyone else.
 */
public class BeginnerBots {

    /** How a bot likes to spend its gold. The numbers are chances in percent; mobs get the rest. */
    public enum Style {
        BUILDER("BotBuilder", 50, 30), RUSHER("BotRusher", 25, 15);

        private final String playerName;
        private final int build;
        private final int upgrade;

        Style(String playerName, int build, int upgrade) {
            this.playerName = playerName;
            this.build = build;
            this.upgrade = upgrade;
        }

        public String getPlayerName() {
            return playerName;
        }
    }

    private static final int SAVE_SECONDS = 40;      // how long a bot usually saves up for something before changing its mind
    private static final int SAVE_LONG_SECONDS = 120; // one time in four, so that it gets to the large towers too
    private static final int RESULTS_SECONDS = 5;    // how long it looks at the results of a match
    // Towers that hurt nothing: only a third of a bot's towers may be one of these.
    private static final Set<TowerType> SUPPORT = Set.of(TowerType.CHORUS, TowerType.PRISMARINE, TowerType.REDSTONE, TowerType.GOLD);

    private final TowerDefense plugin;
    private final Map<Style, Bot> bots = new EnumMap<>(Style.class);
    private final Random random = new Random();
    private int tick;

    public BeginnerBots(TowerDefense plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public boolean isBot(UUID id) {
        for (Bot bot : bots.values()) if (bot.body.id.equals(id)) return true;
        return false;
    }

    /** True if at least one of these players is a person. */
    public boolean anyPerson(Collection<UUID> ids) {
        return ids.stream().anyMatch(id -> !isBot(id));
    }

    public boolean isEmpty() {
        return bots.isEmpty();
    }

    /** Adds a bot to the lobby. Returns false if it is there already. */
    public boolean add(Style style) throws ReflectiveOperationException {
        if (bots.containsKey(style)) return false;
        bots.put(style, new Bot(style, new FakePlayer(style.getPlayerName())));
        return true;
    }

    /** Takes a bot off the server. Returns false if it wasn't there. */
    public boolean remove(Style style) {
        Bot bot = bots.get(style);
        if (bot == null) return false;
        try {
            if (bot.body.player() != null) bot.body.remove();
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().log(Level.WARNING, "Could not remove " + style.getPlayerName(), e);
        }
        bots.remove(style); // last, because leaving the match or queue still has to know it is a bot
        return true;
    }

    public void removeAll() {
        for (Style style : Style.values()) remove(style);
    }

    private void tick() {
        tick++;
        for (Bot bot : new ArrayList<>(bots.values())) {
            if (bots.get(bot.style) != bot) continue;
            if (bot.body.player() == null) { // kicked
                bots.remove(bot.style);
                continue;
            }
            try {
                bot.body.tick();
                bot.tick();
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, bot.style.getPlayerName() + " stopped working and was removed", e);
                remove(bot.style);
            }
        }
    }

    /** Something a bot is saving up for. */
    private record Goal(int cost, Runnable buy) {}

    private final class Bot {
        private final Style style;
        private final FakePlayer body;
        private final GameManager game = plugin.getGameManager();
        private final TowerManager towers = plugin.getTowerManager();
        private Goal goal;          // what it wants to buy next with gold
        private int giveUpAt;
        private String wish;        // what it wants to buy next with EXP: gold-gen, sword or unlock
        private int nextThought;
        private int leaveAt;        // when it goes back to the lobby after a match, 0 if not decided
        private Match pathOf;
        private final List<Location> path = new ArrayList<>();

        private Bot(Style style, FakePlayer body) {
            this.style = style;
            this.body = body;
        }

        private void tick() {
            Player player = body.player();
            if (player.isDead()) {
                player.spigot().respawn();
                return;
            }
            Match match = game.getPlayerMatch(body.id);
            boolean everySecond = tick % 20 == style.ordinal() * 10;
            if (match == null) {
                goal = null;
                leaveAt = 0;
                if (everySecond) followPeople(player);
                return;
            }
            if (match.getCurrentState() == GameState.ENDED) {
                if (leaveAt == 0) leaveAt = tick + RESULTS_SECONDS * 20;
                else if (tick >= leaveAt) game.returnToLobbyFromMatch(player);
                return;
            }
            if (everySecond && match.getPlayers().stream().noneMatch(id -> !isBot(id) && Bukkit.getPlayer(id) != null && game.getPlayerMatch(id) == match)) {
                game.endMatch(match); // no people left to play against
                return;
            }
            if (match.getCurrentState() != GameState.ACTIVE || player.getWorld() != match.getWorld()) return;
            String arena = match.getPlayerArenas().getOrDefault(body.id, "1");
            body.act(plugin, match, arena, tick);
            if (everySecond) agreeOnArmageddon(player, match);
            if (tick < nextThought) return;
            nextThought = tick + 40 + random.nextInt(60); // a beginner needs a few seconds for every decision
            try {
                spendExp(player);
                spendGold(player, match, arena);
            } finally {
                player.closeInventory();
            }
        }

        // --- Lobby ---

        /** Goes where people go: accepts a duel, or waits in the queue someone is in. */
        private void followPeople(Player player) {
            if (game.isChallenged(body.id)) {
                game.acceptChallenge(player);
                return;
            }
            QueueManager queue = plugin.getQueueManager();
            if (queue.getSession(body.id) != null) return;
            MatchMode mine = null, wanted = null;
            for (MatchMode mode : MatchMode.values()) {
                List<UUID> waiting = queue.getQueued(mode);
                if (waiting.contains(body.id)) mine = mode;
                if (anyPerson(waiting) && (wanted == null || mine == mode)) wanted = mode;
            }
            if (wanted == mine) return;
            if (wanted == null) queue.leaveQueues(body.id);
            else queue.toggleMultiplayerQueue(player, wanted);
        }

        // --- Match ---

        /** Votes for Armageddon when a person has, so the bots never decide it and never block it. */
        private void agreeOnArmageddon(Player player, Match match) {
            if (match.isArmageddonActive()) return;
            boolean wanted = !match.getArmageddonVotes().isEmpty() && anyPerson(match.getArmageddonVotes());
            if (wanted != match.getArmageddonVotes().contains(body.id)) game.setArmageddonVote(player, wanted);
        }

        private void spendExp(Player player) {
            if (wish == null) {
                int roll = random.nextInt(100);
                wish = roll < 45 ? "gold-gen" : roll < 65 ? "sword" : "unlock";
            }
            int exp = game.getExp(body.id);
            if (wish.equals("unlock")) {
                List<String> chains = chains();
                String chain = chains.get(random.nextInt(chains.size()));
                int next = bestTier(chain) + 1;
                if (next > 5) return;
                if (exp < MobManager.getTierUnlockCost(next)) {
                    // Only the first unlock is worth waiting for; a higher tier may take too long.
                    if (next > 2) wish = null;
                    return;
                }
                plugin.getMobManager().openMobTierGUI(player, chain);
                body.click(9 + next, ClickType.LEFT);
                wish = null;
                return;
            }
            boolean sword = wish.equals("sword");
            int level = sword ? game.getSwordLevel(body.id) : game.getGoldGenLevel(body.id);
            if (level >= (sword ? 5 : 4)) {
                wish = null;
                return;
            }
            if (exp < plugin.getConfig().getInt("upgrades." + wish + ".upgrade-costs.level" + (level + 1))) return;
            game.openUpgradesGUI(player);
            body.click(sword ? 10 : 4, ClickType.LEFT);
            wish = null;
        }

        private void spendGold(Player player, Match match, String arena) {
            List<Tower> mine = new ArrayList<>();
            for (Tower tower : towers.getPlacedTowers().values()) {
                if (body.id.equals(tower.getOwnerId())) mine.add(tower);
            }
            int gold = game.getGold(body.id);
            for (Tower tower : mine) {
                if (!tower.isArmageddonDisabled() || towers.getReenableGoldCost(tower) > gold) continue;
                towers.openManageTowerGUI(player, tower.getPlotId());
                body.click(11, ClickType.LEFT);
                return;
            }
            if (goal == null || tick > giveUpAt) {
                int seconds = mine.size() >= 3 && random.nextInt(4) == 0 ? SAVE_LONG_SECONDS : SAVE_SECONDS;
                goal = choose(player, match, arena, mine, gold + game.getPlayerIncomeRate(body.id) * seconds);
                giveUpAt = tick + (seconds + 5) * 20;
            }
            if (goal == null || gold < goal.cost) return;
            goal.buy.run();
            goal = null;
        }

        /** Picks something to buy that costs no more than {@code most}. */
        private Goal choose(Player player, Match match, String arena, List<Tower> mine, int most) {
            int roll = random.nextInt(100);
            Goal choice = null;
            if (mine.size() < 3 || match.isInGracePeriod() || roll < style.build) choice = build(player, match, arena, mine, most);
            if (choice == null && !mine.isEmpty() && (match.isInGracePeriod() || roll < style.build + style.upgrade)) choice = upgrade(player, mine, most);
            if (choice == null && !match.isInGracePeriod()) choice = sendMobs(player, most);
            return choice;
        }

        private Goal build(Player player, Match match, String arena, List<Tower> mine, int most) {
            List<String> small = new ArrayList<>(), big = new ArrayList<>();
            for (String plot : plugin.getPlotConfigManager().getPlots(match).keySet()) {
                if (!arena.equals(plugin.getPlotConfigManager().getPlotArena(plot)) || towers.hasTower(plot)) continue;
                Location[] corners = plugin.getPlotConfigManager().getPlotBounds(plot);
                if (corners == null) continue;
                int size = Math.max(Math.abs(corners[1].getBlockX() - corners[0].getBlockX()), Math.abs(corners[1].getBlockZ() - corners[0].getBlockZ())) + 1;
                (size >= 5 ? big : small).add(plot);
            }
            long support = mine.stream().filter(tower -> SUPPORT.contains(tower.getType())).count();
            List<TowerType> choices = new ArrayList<>();
            for (TowerType type : towers.getBuyTowerOrder()) {
                if (price(type) > most) continue;
                if (TowerManager.needsBigPlot(type) ? big.isEmpty() : small.isEmpty() && big.isEmpty()) continue;
                if (SUPPORT.contains(type) && support >= mine.size() / 3) continue;
                choices.add(type);
            }
            if (choices.isEmpty()) return null;
            TowerType type = choices.get(random.nextInt(choices.size()));
            List<String> plots = TowerManager.needsBigPlot(type) || small.isEmpty() ? big : small;
            // Close to the path is better, but a beginner doesn't find the very best place every time.
            plots.sort(Comparator.comparingInt((String plot) -> pathInRange(match, arena, plot)).reversed());
            String plot = plots.get(random.nextInt(Math.min(4, plots.size())));
            return new Goal(price(type), () -> {
                if (towers.hasTower(plot)) return; // a teammate was faster
                towers.openBuyTowerGUI(player, plot);
                int index = towers.getBuyTowerOrder().indexOf(type);
                for (int slot = 0; slot < 54; slot++) {
                    if (towers.buyTowerSlotIndex(slot) != index) continue;
                    body.click(slot, ClickType.LEFT);
                    return;
                }
            });
        }

        private int price(TowerType type) {
            return plugin.getTowerConfigManager().getCost(type, 1, type.getCost());
        }

        private Goal upgrade(Player player, List<Tower> mine, int most) {
            List<Goal> choices = new ArrayList<>();
            for (Tower tower : mine) {
                String plot = tower.getPlotId();
                int level = tower.getLevel();
                if (TowerManager.isBranchingType(tower.getType()) && level == 1 && !tower.hasPath()) {
                    List<String> paths = towers.getPathNamesInOrder(tower.getType());
                    int path = random.nextInt(paths.size());
                    int cost = plugin.getTowerConfigManager().getCost(tower.getType(), paths.get(path), 2, tower.getType().getCost());
                    if (cost > most) continue;
                    choices.add(new Goal(cost, () -> {
                        if (towers.getTower(plot) != tower || tower.getLevel() != level) return;
                        towers.openManageTowerGUI(player, plot);
                        body.click(22, ClickType.LEFT);
                        body.click(TowerManager.pathPickerSlots(paths.size())[path], ClickType.LEFT);
                    }));
                } else if (tower.getUpgradeCost() != -1 && tower.getUpgradeCost() <= most) {
                    choices.add(new Goal(tower.getUpgradeCost(), () -> {
                        if (towers.getTower(plot) != tower || tower.getLevel() != level) return;
                        towers.openManageTowerGUI(player, plot);
                        body.click(22, ClickType.LEFT);
                    }));
                }
            }
            return choices.isEmpty() ? null : choices.get(random.nextInt(choices.size()));
        }

        /** Five to fifteen of one mob at the highest tier the bot has unlocked. */
        private Goal sendMobs(Player player, int most) {
            List<String> choices = new ArrayList<>();
            for (String chain : chains()) {
                if (fiveOf(chain) <= most) choices.add(chain);
            }
            if (choices.isEmpty()) return null;
            String chain = choices.get(random.nextInt(choices.size()));
            int cost = fiveOf(chain);
            return new Goal(cost, () -> {
                int groups = Math.max(1, Math.min(3, game.getGold(body.id) * 2 / 3 / cost));
                plugin.getMobManager().openMobTierGUI(player, chain);
                for (int i = 0; i < groups; i++) body.click(9 + bestTier(chain), ClickType.SHIFT_LEFT);
                plugin.getMobManager().openMobSpawnerGUI(player);
                body.click(49, ClickType.LEFT);
            });
        }

        private int fiveOf(String chain) {
            return 5 * (int) plugin.getMobManager().getUpgradeRegistry().getProfile(chain, bestTier(chain)).getPrice();
        }

        private List<String> chains() {
            return plugin.getMobManager().getUpgradeRegistry().getAvailableChains().stream()
                    .filter(chain -> !chain.equals("endermite")).toList(); // not in the menu
        }

        private int bestTier(String chain) {
            int tier = 1;
            while (tier < 5 && game.isTierUnlocked(body.id, chain, tier + 1)) tier++;
            return tier;
        }

        /** How much of the mobs' path a tower on this plot would reach. */
        private int pathInRange(Match match, String arena, String plot) {
            if (pathOf != match) {
                pathOf = match;
                path.clear();
                Map<String, TDWaypoint> graph = plugin.getWaypointConfigManager().getWaypointGraph(match, arena);
                for (TDWaypoint waypoint : graph.values()) {
                    Location from = waypoint.getLocation();
                    for (String next : waypoint.getNextIds()) {
                        Location to = graph.containsKey(next) ? graph.get(next).getLocation() : null;
                        if (from == null || to == null) continue;
                        int steps = (int) Math.ceil(from.distance(to));
                        for (int i = 0; i < steps; i++) {
                            path.add(from.clone().add(to.clone().subtract(from).multiply((double) i / steps)));
                        }
                    }
                }
            }
            Location center = plugin.getPlotConfigManager().getPlotCenter(plot);
            if (center == null) return 0;
            int count = 0;
            for (Location point : path) {
                double x = point.getX() - center.getX(), z = point.getZ() - center.getZ();
                if (x * x + z * z <= 81) count++;
            }
            return count;
        }
    }
}
