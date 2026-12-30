package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.GameState;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.core.MatchMode;
import com.pauljang.towerDefense.core.QueueManager;
import com.pauljang.towerDefense.data.TDWaypoint;
import com.pauljang.towerDefense.entities.MobManager;
import com.pauljang.towerDefense.entities.TDMob;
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
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * An opponent to practise against, added with {@code /td addbot}. It waits in the lobby, joins the multiplayer
 * queue a person is in, plays like a beginner and comes back to the lobby afterwards. It pays the same prices and
 * clicks the same menus as everyone else.
 */
public class PracticeBot {

    public static final String NAME = "BotPlayer";

    private static final int SAVE_SECONDS = 40;      // how long it usually saves up for something before changing its mind
    private static final int SAVE_LONG_SECONDS = 120; // one time in four, so that it gets to the large towers too
    private static final int RESULTS_SECONDS = 5;    // how long it looks at the results of a match
    private static final int MANY_MOBS = 8;          // this many mobs on its path worry it
    // How much of its gold goes to towers; the rest goes to mobs.
    private static final double TOWERS_WHEN_CALM = 0.5;
    private static final double TOWERS_IN_DANGER = 0.8;
    // Towers that hurt nothing: only a third of its towers may be one of these.
    private static final Set<TowerType> SUPPORT = Set.of(TowerType.CHORUS, TowerType.PRISMARINE, TowerType.REDSTONE, TowerType.GOLD);

    private final TowerDefense plugin;
    private final Random random = new Random();
    private Bot bot; // null while there is none
    private int tick;

    public PracticeBot(TowerDefense plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public boolean isHere() {
        return bot != null;
    }

    public boolean isBot(UUID id) {
        return bot != null && bot.body.id.equals(id);
    }

    /** True if at least one of these players is a person. */
    public boolean anyPerson(Collection<UUID> ids) {
        return ids.stream().anyMatch(id -> !isBot(id));
    }

    /** Adds the bot to the lobby. Returns false if it is there already. */
    public boolean add() throws ReflectiveOperationException {
        if (bot != null) return false;
        bot = new Bot(new FakePlayer(NAME));
        return true;
    }

    /** Takes the bot off the server. Returns false if it wasn't there. */
    public boolean remove() {
        if (bot == null) return false;
        try {
            if (bot.body.player() != null) bot.body.remove();
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().log(Level.WARNING, "Could not remove " + NAME, e);
        }
        bot = null; // last, because leaving the match or queue still has to know it is a bot
        return true;
    }

    private void tick() {
        tick++;
        if (bot == null) return;
        if (bot.body.player() == null) { // kicked
            bot = null;
            return;
        }
        try {
            bot.body.tick();
            bot.tick();
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, NAME + " stopped working and was removed", e);
            remove();
        }
    }

    /** Something the bot is saving up for. */
    private record Goal(int cost, boolean tower, Runnable buy) {}

    private final class Bot {
        private final FakePlayer body;
        private final GameManager game = plugin.getGameManager();
        private final TowerManager towers = plugin.getTowerManager();
        private Goal goal;          // what it wants to buy next with gold
        private int giveUpAt;
        private String wish;        // what it wants to buy next with EXP: gold-gen, sword or unlock
        private int nextThought;
        private int leaveAt;        // when it goes back to the lobby after a match, 0 if not decided
        private Match current;
        private final List<Location> path = new ArrayList<>(); // of the current match, one point per block
        private int spentOnTowers;
        private int spentOnMobs;
        private int castleHealth;
        private int worriedUntil;   // after its castle was hit it cares more about towers for a minute

        private Bot(FakePlayer body) {
            this.body = body;
        }

        private void tick() {
            Player player = body.player();
            if (player.isDead()) {
                player.spigot().respawn();
                return;
            }
            Match match = game.getPlayerMatch(body.id);
            boolean everySecond = tick % 20 == 0;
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
            if (match != current) prepare(match, arena);
            body.act(plugin, match, arena, tick);
            if (everySecond) agreeOnArmageddon(player, match);
            if (tick < nextThought) return;
            nextThought = tick + 40 + random.nextInt(60); // a beginner needs a few seconds for every decision
            int health = match.getArenaHealth().getOrDefault(arena, castleHealth);
            if (health < castleHealth) worriedUntil = tick + 1200;
            castleHealth = health;
            try {
                spendExp(player);
                castSpell(player, match, arena);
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

        /** Votes for Armageddon when a person has, so the bot never decides it and never blocks it. */
        private void agreeOnArmageddon(Player player, Match match) {
            if (match.isArmageddonActive()) return;
            boolean wanted = !match.getArmageddonVotes().isEmpty() && anyPerson(match.getArmageddonVotes());
            if (wanted != match.getArmageddonVotes().contains(body.id)) game.setArmageddonVote(player, wanted);
        }

        private void prepare(Match match, String arena) {
            current = match;
            goal = null;
            wish = null;
            spentOnTowers = 0;
            spentOnMobs = 0;
            worriedUntil = 0;
            castleHealth = match.getArenaHealth().getOrDefault(arena, 0);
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

        /** The mobs on the bot's own path. */
        private List<TDMob> attackers(Match match, String arena) {
            return match.getActiveMobs().stream().filter(mob -> arena.equals(mob.getArena()) && mob.getEntity().isValid()).toList();
        }

        /** Slows or hurts the mobs on its path when there are a lot, if that doesn't cost nearly all its gold. */
        private void castSpell(Player player, Match match, String arena) {
            if (attackers(match, arena).size() < MANY_MOBS || random.nextInt(4) != 0) return;
            boolean freeze = random.nextBoolean();
            if (game.getGold(body.id) < 2 * plugin.getConfig().getInt(freeze ? "spells.freeze.cost" : "spells.damage-storm.cost")) return;
            game.openUpgradesGUI(player);
            body.click(freeze ? 13 : 14, ClickType.LEFT);
            player.closeInventory();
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
            int spent = gold - game.getGold(body.id);
            if (goal.tower) spentOnTowers += spent;
            else spentOnMobs += spent;
            goal = null;
        }

        /**
         * Picks something to buy that costs no more than {@code most}. First a few towers, then towers and mobs in
         * turn, with more for towers while it is in danger.
         */
        private Goal choose(Player player, Match match, String arena, List<Tower> mine, int most) {
            List<TDMob> attackers = attackers(match, arena);
            if (attackers.stream().anyMatch(mob -> mob.getEntity().isInvisible())
                    && towers.getPlacedTowers().values().stream().noneMatch(tower -> tower.getType() == TowerType.FIRE && arena.equals(plugin.getPlotConfigManager().getPlotArena(tower.getPlotId())))) {
                Goal fire = build(player, match, arena, mine, most, TowerType.FIRE); // nothing else touches invisible mobs
                if (fire != null) return fire;
            }
            boolean onlyTowers = mine.size() < 3 || match.isInGracePeriod();
            double share = tick < worriedUntil || attackers.size() >= MANY_MOBS ? TOWERS_IN_DANGER : TOWERS_WHEN_CALM;
            boolean tower = onlyTowers || spentOnTowers <= share * (spentOnTowers + spentOnMobs);
            Goal choice = tower ? defend(player, match, arena, mine, most) : sendMobs(player, match, arena, most);
            if (choice != null || onlyTowers) return choice;
            return tower ? sendMobs(player, match, arena, most) : defend(player, match, arena, mine, most);
        }

        private Goal defend(Player player, Match match, String arena, List<Tower> mine, int most) {
            boolean build = mine.size() < 3 || random.nextInt(100) < 55;
            Goal choice = build ? build(player, match, arena, mine, most, null) : upgrade(player, mine, most);
            if (choice != null) return choice;
            return build ? upgrade(player, mine, most) : build(player, match, arena, mine, most, null);
        }

        /** A new tower: {@code only} this type, or any if null. */
        private Goal build(Player player, Match match, String arena, List<Tower> mine, int most, TowerType only) {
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
                if (price(type) > most || only != null && type != only) continue;
                if (TowerManager.needsBigPlot(type) ? big.isEmpty() : small.isEmpty() && big.isEmpty()) continue;
                if (SUPPORT.contains(type) && support >= mine.size() / 3) continue;
                choices.add(type);
            }
            if (choices.isEmpty()) return null;
            TowerType type = choices.get(random.nextInt(choices.size()));
            List<String> plots = TowerManager.needsBigPlot(type) || small.isEmpty() ? big : small;
            // Close to the path is better, but a beginner doesn't find the very best place every time.
            plots.sort(Comparator.comparingInt((String plot) -> pathInRange(plot)).reversed());
            String plot = plots.get(random.nextInt(Math.min(4, plots.size())));
            return new Goal(price(type), true, () -> {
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
                    choices.add(new Goal(cost, true, () -> {
                        if (towers.getTower(plot) != tower || tower.getLevel() != level) return;
                        towers.openManageTowerGUI(player, plot);
                        body.click(22, ClickType.LEFT);
                        body.click(TowerManager.pathPickerSlots(paths.size())[path], ClickType.LEFT);
                    }));
                } else if (tower.getUpgradeCost() != -1 && tower.getUpgradeCost() <= most) {
                    choices.add(new Goal(tower.getUpgradeCost(), true, () -> {
                        if (towers.getTower(plot) != tower || tower.getLevel() != level) return;
                        towers.openManageTowerGUI(player, plot);
                        body.click(22, ClickType.LEFT);
                    }));
                }
            }
            return choices.isEmpty() ? null : choices.get(random.nextInt(choices.size()));
        }

        /** Five to fifteen of one mob at the highest tier the bot has unlocked. */
        private Goal sendMobs(Player player, Match match, String arena, int most) {
            List<String> choices = new ArrayList<>();
            for (String chain : chains()) {
                if (fiveOf(chain) <= most) choices.add(chain);
            }
            if (choices.isEmpty()) return null;
            // Looks at two mobs and takes the one that more of the other team's towers can't hurt.
            String first = choices.get(random.nextInt(choices.size())), second = choices.get(random.nextInt(choices.size()));
            String chain = harmless(second, arena) > harmless(first, arena) ? second : first;
            int cost = fiveOf(chain);
            return new Goal(cost, false, () -> {
                int groups = Math.max(1, Math.min(3, game.getGold(body.id) * 2 / 3 / cost));
                plugin.getMobManager().openMobTierGUI(player, chain);
                for (int i = 0; i < groups; i++) body.click(9 + bestTier(chain), ClickType.SHIFT_LEFT);
                plugin.getMobManager().openMobSpawnerGUI(player);
                body.click(49, ClickType.LEFT);
            });
        }

        /** How many of the other team's towers can't hurt this mob. */
        private long harmless(String chain, String arena) {
            List<String> immunities = plugin.getMobManager().getUpgradeRegistry().getProfile(chain, bestTier(chain)).getImmunities();
            return towers.getPlacedTowers().values().stream().filter(tower -> !arena.equals(plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()))
                    && immunities.contains(tower.getType().name())).count();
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
        private int pathInRange(String plot) {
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
