package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.entities.MobManager;
import com.pauljang.towerDefense.entities.MobStateProfile;
import com.pauljang.towerDefense.entities.TDMob;
import com.pauljang.towerDefense.towers.Tower;
import com.pauljang.towerDefense.towers.TowerConfigManager;
import com.pauljang.towerDefense.towers.TowerManager;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Plays like the better bots of the simulation (simulation/tdsim/strategies.py): it looks at both paths and works out
 * which towers stop the mobs that come, and which mobs the other team's towers can do least about. It learns from its
 * waves: when they don't get through, it tries something else. The Expert always takes the best choice it finds; the
 * Intermediate judges less exactly, is slower, learns less from each wave and leaves a few tricks out.
 */
final class SmartBrain extends Brain {

    /**
     * What a tower does to Tier 1 Zombies that walk past it once: {all damage to 1 of them, all damage to 10} for each
     * level. Measured with "python simulation/run.py towers"; measure again after changing towers a lot.
     */
    private static final Map<String, double[][]> POWER = Map.ofEntries(
            Map.entry("ARCHER", new double[][]{{36, 53}, {86, 125}, {153, 217}}),
            Map.entry("FIRE", new double[][]{{39, 390}, {110, 930}, {156, 1436}}),
            Map.entry("POISON", new double[][]{{20, 117}, {42, 333}, {78, 572}}),
            Map.entry("GOLEM", new double[][]{{39, 130}, {104, 286}}),
            Map.entry("HAPPY_GHAST", new double[][]{{15, 89}, {40, 282}, {99, 475}}),
            Map.entry("DRIPSTONE", new double[][]{{16, 32}, {41, 123}, {81, 266}}),
            Map.entry("THUNDER", new double[][]{{39, 488}, {163, 910}, {260, 2600}}),
            Map.entry("TURRET:gatling", new double[][]{{81, 128}, {90, 294}, {403, 621}, {845, 2589}}),
            Map.entry("TURRET:scatter", new double[][]{{81, 128}, {90, 352}, {154, 849}, {632, 1544}}),
            Map.entry("BOMBARDIER:bigger_bombs", new double[][]{{6, 47}, {30, 110}, {63, 250}, {80, 656}}),
            Map.entry("BOMBARDIER:landmines", new double[][]{{6, 47}, {683, 1235}, {800, 1957}, {900, 3101}}),
            Map.entry("BEEHIVE:queen_bee", new double[][]{{13, 52}, {60, 117}, {80, 169}, {90, 228}, {110, 293}, {200, 350}}),
            Map.entry("BEEHIVE:swarm", new double[][]{{13, 52}, {17, 78}, {39, 176}, {60, 439}, {78, 507}, {98, 894}}));
    private static final double ZOMBIE_SPEED = 3.0; // blocks per second in that measurement
    private static final double REDSTONE_BOOST = 0.4;
    private static final int MOST_MOBS = 60;        // in one wave
    private static final int MOST_PATIENCE = 90;    // seconds of income it saves for a wave

    /** One kind of mob to be ready for. {@code health}: how much of it to expect at once, {@code count}: in how many mobs. */
    private record Threat(MobStateProfile mob, double weight, double health, double count) {}

    /** A purchase for the bot's defence. {@code worth}: how much it helps for each gold. */
    private record Purchase(double worth, int cost, Runnable buy) {}

    /**
     * A wave to send. {@code worth}: how much it hurts for each gold, {@code arrives}: whether some should reach the
     * castle, {@code expected}: the damage it should take on the way, before what the bot learned.
     */
    private record Wave(double worth, String chain, int tier, int count, boolean express, boolean arrives, double expected) {}

    private final boolean expert;
    private final double mistakes; // how far its judgement can be off: 0.8 is up to 80% too high or too low
    private final String otherArena;
    private final List<Location> otherPath;
    private final double mobSpeed;

    /** A plot or a lane, and the range of a tower. */
    private record Reach(String place, double range) {}
    private final Map<Reach, BitSet> covered = new HashMap<>();
    private final Map<Reach, Integer> mostCovered = new HashMap<>();
    // What it knows about the towers until something is bought, see forget().
    private final Map<String, List<Tower>> lanes = new HashMap<>();
    private final Map<Tower, Boolean> boosted = new HashMap<>();
    private final Map<String, Double> burnSums = new HashMap<>();
    private final Map<MobStateProfile, double[]> seen = new HashMap<>(); // kind of mob -> {health, count} of its waves lately
    private List<Threat> threats = List.of();
    private final Map<TowerType, double[]> burning = new HashMap<>(); // on its own path, see burning()
    private boolean castleHit; // mobs are at its castle now
    private int spentOnTowers;
    private int spentOnMobs;
    private int nextSpell;
    private final WaveMemory memory;
    private boolean armageddon;
    private boolean saving; // for a bigger wave

    SmartBrain(TowerDefense plugin, FakePlayer body, Match match, String arena, BotLevel level) {
        super(plugin, body, match, arena);
        expert = level == BotLevel.EXPERT;
        mistakes = expert ? 0 : 0.8;
        mobSpeed = plugin.getConfig().getDouble("combat.mob-speed-multiplier", 1);
        otherArena = "1".equals(arena) ? "2" : "1";
        otherPath = pathOf(otherArena);
        path.add(castle(arena));
        otherPath.add(castle(otherArena));
        memory = new WaveMemory(body.id, otherArena, plugin.getWaypointConfigManager().getWaypointGraph(match, otherArena), expert ? 0.6 : 0.25);
    }

    @Override
    int pause() {
        return expert ? 20 : 80 + random.nextInt(80);
    }

    @Override
    void think(Player player, int tick) {
        forget();
        List<TDMob> attackers = attackers();
        look(attackers);
        memory.look(tick, match.getActiveMobs(), this::kindOf, match.getArenaHealth().getOrDefault(otherArena, 0), match.isArmageddonActive());
        if (match.isArmageddonActive() != armageddon) { // a new phase, with its own budget
            armageddon = match.isArmageddonActive();
            spentOnTowers = 0;
            spentOnMobs = 0;
        }
        if (!expert || !repairWithExp(player)) spendExp(player);
        if (tick >= nextSpell && castSpell(player, attackers)) nextSpell = tick + 400;
        if (expert ? repairBest(player) : repair(player, myTowers())) return;
        spendGold(player);
        // It thinks slowly, so with a lot of gold it buys a few things at a time.
        for (int i = 0; i < 2 && !expert && game.getGold(body.id) > 40 * income(); i++) spendGold(player);
    }

    /** Towers may have changed: look at them again. */
    private void forget() {
        lanes.clear();
        boosted.clear();
        burnSums.clear();
    }

    /** One tower, upgrade or wave. */
    private void spendGold(Player player) {
        forget();
        int before = game.getGold(body.id);
        boolean towersFirst = wantsTowers();
        boolean waiting = towersFirst && buyTower(player);
        int left = game.getGold(body.id);
        spentOnTowers += before - left;
        if (waiting || left < before || match.isInGracePeriod()) return;
        sendWave(player);
        int after = game.getGold(body.id);
        spentOnMobs += left - after;
        if (after < left || towersFirst) return;
        boolean tooRich = !saving && game.getGoldGenLevel(body.id) >= 4 && left > 60 * income();
        if (tooRich || (saving && castleHit)) { // no time to save while its own castle is hit
            buyTower(player);
            spentOnTowers += after - game.getGold(body.id);
        }
    }

    private int income() {
        return Math.max(5, game.getPlayerIncomeRate(body.id));
    }

    /** An estimate as good as this player's judgement. */
    private double judge(double value) {
        return value * (1 + mistakes * (2 * random.nextDouble() - 1));
    }

    // --- What comes down the path ---

    /** Remembers the mobs on its path, and works out what to be ready for. */
    private void look(List<TDMob> attackers) {
        seen.values().forEach(wave -> { wave[0] *= expert ? 0.99 : 0.96; wave[1] *= expert ? 0.99 : 0.96; });
        seen.values().removeIf(wave -> wave[1] < 0.5);
        Map<MobStateProfile, Integer> now = new HashMap<>();
        for (TDMob mob : attackers) {
            MobStateProfile kind = kindOf(mob);
            if (kind != null) now.merge(kind, 1, Integer::sum);
        }
        now.forEach((kind, count) -> {
            double[] wave = seen.computeIfAbsent(kind, k -> new double[2]);
            wave[1] = Math.max(wave[1], count);
            wave[0] = Math.max(wave[0], count * kind.getHp());
        });
        Map<MobStateProfile, Integer> atCastle = new HashMap<>();
        for (TDMob mob : attackers) {
            MobStateProfile kind = mob.hasReachedFinalWaypoint() ? kindOf(mob) : null;
            if (kind != null) atCastle.merge(kind, 1, Integer::sum);
        }
        castleHit = !atCastle.isEmpty();

        double minutes = Math.max(0, com.pauljang.towerDefense.core.GameClock.now() - match.getStartTick()) / 1200.0;
        double usual = 500 + 350 * Math.min(minutes, 30);
        // While its towers can't stop what is coming now, other mobs hardly matter.
        double others = isSafe() ? 1 : expert ? 0.05 : 0.3;
        List<Threat> list = new ArrayList<>();
        for (String chain : chains()) list.add(new Threat(profile(chain, 1), others, usual, 8));
        if (expert && minutes > 3) list.add(new Threat(profile("spider", 4), others, usual, 8)); // invisible ones may come
        double all = seen.values().stream().mapToDouble(wave -> wave[0]).sum();
        seen.forEach((kind, wave) -> list.add(new Threat(kind, 25 * wave[0] / all, 1.5 * wave[0], wave[1])));
        if (expert) { // first of all, get rid of those that are hitting the castle
            atCastle.forEach((kind, count) -> list.add(new Threat(kind, 60.0 * count / attackers.size(), 1.5 * count * kind.getHp(), count)));
        }
        list.removeIf(threat -> threat.mob == null);
        threats = list;
    }

    /** What a mob on the path is, going by its looks and its tier. */
    private MobStateProfile kindOf(TDMob mob) {
        MobStateProfile best = null;
        for (String chain : chains()) {
            for (MobStateProfile kind : plugin.getMobManager().getUpgradeRegistry().getAllTiers(chain).values()) {
                if (kind.getEntityType() != mob.getEntity().getType() || isInvisible(kind) != mob.getEntity().isInvisible()) continue;
                if (kind.getTier() == mob.getTier()) return kind;
                if (best == null) best = kind;
            }
        }
        return best;
    }

    private MobStateProfile profile(String chain, int tier) {
        return plugin.getMobManager().getUpgradeRegistry().getProfile(chain, tier);
    }

    private static boolean isInvisible(MobStateProfile mob) {
        return mob.getSpecialMechanics().contains("Invisible");
    }

    // --- What towers do ---

    /** How much of a tower's damage gets through to a mob (0-1), as the menus of the two say. */
    private static double worksOn(TowerType tower, String path, MobStateProfile mob) {
        if (mob.getImmunities().contains(tower.name())) return 0;
        if (isInvisible(mob) && tower != TowerType.FIRE) return 0;
        if (mob.getUpgradeChain().equals("breeze") && (tower == TowerType.ARCHER || tower == TowerType.TURRET)) return 0;
        if ("landmines".equals(path) && mob.getSpecialMechanics().contains("Flying")) return 0;
        return mob.getUpgradeChain().equals("enderman") ? 0.7 : 1;
    }

    private static double[][] power(TowerType type, String path) {
        double[][] power = POWER.get(TowerManager.isBranchingType(type) ? type + ":" + path : type.name());
        // A tower whose path isn't chosen yet is the same on every path.
        return power != null || !TowerConfigManager.DEFAULT_PATH.equals(path) ? power
                : POWER.entrySet().stream().filter(e -> e.getKey().startsWith(type + ":")).map(Map.Entry::getValue).findFirst().orElse(null);
    }

    /**
     * All damage a tower does to {@code count} mobs that walk past, one a second or {@code together}. Towers that hit
     * one mob at a time have less time for a wave that comes all together.
     */
    private double damage(TowerType type, String path, int level, String plot, String lane, MobStateProfile mob, double count, boolean together) {
        double[][] power = power(type, path);
        double works = power == null || burns(type) ? 0 : worksOn(type, path, mob);
        if (works == 0) return 0;
        double one = power[Math.min(level, power.length) - 1][0], ten = power[Math.min(level, power.length) - 1][1];
        double more = (ten - one) / 9;
        if (together) more *= Math.max(0, Math.min(1, (ten / one - 1.5) / 8.5));
        double time = "landmines".equals(path) && level > 1 ? 1 : timeInRange(mob);
        double range = plugin.getTowerConfigManager().getRange(type, path, level, type.getRange());
        return works * time * reach(plot, range, lane) * (one + more * (Math.max(1, count) - 1));
    }

    /** How long a mob is in range, compared with a Tier 1 Zombie. */
    private double timeInRange(MobStateProfile mob) {
        double speed = mob.getSpeed() * mobSpeed;
        return Math.max(0.2, Math.min(1.7, ZOMBIE_SPEED / speed));
    }

    private double damage(Tower tower, String lane, MobStateProfile mob, double count, boolean together) {
        if (tower.isArmageddonDisabled()) return 0;
        double damage = damage(tower.getType(), tower.getPathId(), tower.getLevel(), tower.getPlotId(), lane, mob, count, together);
        return damage > 0 && isBoosted(tower) ? damage * (1 + REDSTONE_BOOST) : damage;
    }

    /** How much of a path a tower here covers, compared with the best plot for that range (0-1). */
    private double reach(String plot, double range, String lane) {
        if (range > 100) return 1;
        BitSet blocks = covered(plot, range, lane);
        double share = blocks.cardinality() / (double) mostCovered(range, lane);
        // Mobs stay at the castle until they die, so then towers that don't reach it are worth half.
        return castleHit && arena.equals(lane) ? 0.5 * share + (blocks.get(path.size() - 1) ? 0.5 : 0) : share;
    }

    private Location castle(String lane) {
        return plugin.getWaypointConfigManager().getWaypointGraph(match, lane).values().stream()
                .filter(waypoint -> waypoint.getNextIds().isEmpty()).map(waypoint -> waypoint.getLocation()).findFirst().orElseThrow();
    }

    /** The blocks of a path that a tower here reaches. The last one is the castle. */
    private BitSet covered(String plot, double range, String lane) {
        return covered.computeIfAbsent(new Reach(plot, range), key -> {
            List<Location> points = arena.equals(lane) ? path : otherPath;
            Location center = plugin.getPlotConfigManager().getPlotCenter(plot);
            BitSet blocks = new BitSet();
            for (int i = 0; center != null && i < points.size(); i++) {
                double x = points.get(i).getX() - center.getX(), z = points.get(i).getZ() - center.getZ();
                if (x * x + z * z <= range * range) blocks.set(i);
            }
            return blocks;
        });
    }

    private int mostCovered(double range, String lane) {
        Reach key = new Reach(lane, range);
        Integer known = mostCovered.get(key);
        if (known != null) return known;
        int most = plugin.getPlotConfigManager().getPlots(match).keySet().stream().filter(plot -> lane.equals(laneOf(plot)))
                .mapToInt(plot -> covered(plot, range, lane).cardinality()).max().orElse(0);
        mostCovered.put(key, Math.max(1, most));
        return Math.max(1, most);
    }

    /** Fire and poison don't add up: a mob that burns already doesn't burn faster next to a second Fire Tower. */
    private static boolean burns(TowerType type) {
        return type == TowerType.FIRE || type == TowerType.POISON;
    }

    /** The damage a mob takes from burning on each block of a path: the strongest tower that reaches the block counts. */
    private double[] burning(TowerType type, List<Tower> lane, String arena) {
        double[] blocks = new double[(arena.equals(this.arena) ? path : otherPath).size()];
        for (Tower tower : lane) {
            if (tower.getType() != type || tower.isArmageddonDisabled()) continue;
            double strength = burnStrength(type, tower.getLevel(), arena);
            covered(tower.getPlotId(), tower.getRange(), arena).stream().forEach(i -> blocks[i] = Math.max(blocks[i], strength));
        }
        return blocks;
    }

    private double burnStrength(TowerType type, int level, String lane) {
        double range = plugin.getTowerConfigManager().getRange(type, level, type.getRange());
        return power(type, TowerConfigManager.DEFAULT_PATH)[level - 1][1] / 10 / mostCovered(range, lane);
    }

    /** Adds up burning along the path. Mobs that stand at the castle keep burning there. */
    private double sum(double[] burning) {
        double sum = 0;
        for (double block : burning) sum += block;
        return castleHit ? 0.5 * sum + 15 * burning[burning.length - 1] : sum;
    }

    /** What {@code burn} on a Tier 1 Zombie comes to on {@code count} mobs of another kind. */
    private double burnDamage(TowerType type, double burn, MobStateProfile mob, double count) {
        return burn * Math.max(1, count) * worksOn(type, TowerConfigManager.DEFAULT_PATH, mob) * timeInRange(mob);
    }

    /** All damage the towers of a side do to a wave. */
    private double damage(List<Tower> lane, String arena, MobStateProfile mob, double count, boolean together) {
        double damage = lane.stream().mapToDouble(tower -> damage(tower, arena, mob, count, together)).sum();
        for (TowerType type : List.of(TowerType.FIRE, TowerType.POISON)) {
            double burn = burnSums.computeIfAbsent(arena + type, key -> sum(burning(type, lane, arena)));
            damage += burnDamage(type, burn, mob, count);
        }
        return damage;
    }

    /** Landmines and bees don't come faster next to a Redstone Tower, and burning mobs don't burn faster. */
    private static boolean canBeBoosted(Tower tower) {
        return power(tower.getType(), tower.getPathId()) != null && !burns(tower.getType()) && tower.getType() != TowerType.BEEHIVE && !"landmines".equals(tower.getPathId());
    }

    private boolean isBoosted(Tower tower) {
        return boosted.computeIfAbsent(tower, key -> canBeBoosted(tower) && lane(laneOf(tower.getPlotId())).stream()
                .filter(other -> other.getType() == TowerType.REDSTONE)
                .anyMatch(other -> other.getCenterLocation().distanceSquared(tower.getCenterLocation()) <= other.getRange() * other.getRange()));
    }

    private List<Tower> lane(String lane) {
        return lanes.computeIfAbsent(lane, key -> towers.getPlacedTowers().values().stream().filter(tower -> lane.equals(laneOf(tower.getPlotId()))).toList());
    }

    // --- Towers ---

    /** Whether the next gold goes to towers. The more it is in trouble, the larger the share for towers may get. */
    private boolean wantsTowers() {
        if (match.isInGracePeriod() || lane(arena).size() < 2) return true;
        if (expert && armageddon) { // repairs count too. Without waves of its own it can only lose
            return spentOnTowers <= (castleHit ? 0.6 : isSafe() ? 0.35 : 0.5) * (spentOnTowers + spentOnMobs);
        }
        double share = game.getGoldGenLevel(body.id) < 4 ? 0.3 : 0.45;
        if (castleHit) share = 0.9;
        else if (!isSafe()) share = 0.7;
        return spentOnTowers <= share * (spentOnTowers + spentOnMobs);
    }

    /** Whether its towers can stop another wave of each kind it has seen lately. */
    private boolean isSafe() {
        List<Tower> mine = lane(arena);
        return seen.entrySet().stream().allMatch(e -> damage(mine, arena, e.getKey(), e.getValue()[1], false) >= 1.25 * e.getValue()[0]);
    }

    /** What a tower of this level here would do to each threat, on top of the burning there is already. */
    private double[] against(TowerType type, String path, int level, String plot) {
        if (!burns(type)) return threats.stream().mapToDouble(threat -> damage(type, path, level, plot, arena, threat.mob, threat.count, false)).toArray();
        double[] now = burning.get(type), more = now.clone();
        double strength = burnStrength(type, level, arena), range = plugin.getTowerConfigManager().getRange(type, level, type.getRange());
        covered(plot, range, arena).stream().forEach(i -> more[i] = Math.max(more[i], strength));
        double burn = sum(more) - sum(now);
        return threats.stream().mapToDouble(threat -> burnDamage(type, burn, threat.mob, threat.count)).toArray();
    }

    /** What would be missing without this tower. */
    private double[] against(Tower tower) {
        TowerType type = tower.getType();
        if (!burns(type)) return threats.stream().mapToDouble(threat -> damage(tower, arena, threat.mob, threat.count, false)).toArray();
        double burn = sum(burning.get(type)) - sum(burning(type, lane(arena).stream().filter(other -> other != tower).toList(), arena));
        return threats.stream().mapToDouble(threat -> burnDamage(type, burn, threat.mob, threat.count)).toArray();
    }

    /** How ready it is for all threats together. More damage to a mob that is already covered counts for less and less. */
    private double ready(double[] now, double[] plus, double[] minus, double factor) {
        double sum = 0;
        for (int i = 0; i < now.length; i++) {
            double damage = now[i] + factor * plus[i] - (minus == null ? 0 : minus[i]);
            sum += threats.get(i).weight * Math.log1p(Math.max(0, damage) / threats.get(i).health);
        }
        return sum;
    }

    /** Buys what helps its defence most for the price. Returns true if it bought something or is saving up for it. */
    private boolean buyTower(Player player) {
        int gold = game.getGold(body.id);
        int most = gold + (castleHit ? 0 : income() * (lane(arena).size() < 4 ? 5 : 25));
        for (TowerType type : List.of(TowerType.FIRE, TowerType.POISON)) burning.put(type, burning(type, lane(arena), arena));
        double[] now = threats.stream().mapToDouble(threat -> damage(lane(arena), arena, threat.mob, threat.count, false)).toArray();
        List<Purchase> options = new ArrayList<>();
        List<Tower> mine = myTowers();
        List<String> small = freePlots(false), large = freePlots(true);
        for (TowerType type : towers.getBuyTowerOrder()) {
            List<String> plots = TowerManager.needsBigPlot(type) || small.isEmpty() ? large : small;
            if (type == TowerType.REDSTONE && expert) addRedstone(player, options, now, small);
            else if (!plots.isEmpty()) addNew(player, options, now, type, bestPlot(type, plots), null);
            else if (expert) {
                // No room: it can take the place of the tower that cost least.
                mine.stream().filter(tower -> !tower.isArmageddonDisabled() && tower.getType() != type
                                && isLarge(tower.getPlotId()) == TowerManager.needsBigPlot(type))
                        .min(Comparator.comparingInt(Tower::getTotalValue))
                        .ifPresent(old -> addNew(player, options, now, type, old.getPlotId(), old));
            }
        }
        for (Tower tower : mine) {
            if (tower.isArmageddonDisabled()) continue;
            boolean choosePath = TowerManager.isBranchingType(tower.getType()) && !tower.hasPath();
            for (String path : choosePath ? towers.getPathNamesInOrder(tower.getType()) : List.of(tower.getPathId())) {
                int level = tower.getLevel();
                addPlan(options, now, tower.getType(), path, tower.getPlotId(), level, burns(tower.getType()) ? null : against(tower), isBoosted(tower) ? 1 + REDSTONE_BOOST : 1, 0,
                        () -> clickUpgrade(player, tower, level, choosePath ? path : null));
            }
        }
        Purchase best = options.stream().filter(option -> option.cost <= most && option.worth > 0)
                .max(Comparator.comparingDouble(Purchase::worth)).orElse(null);
        // Something cheap that hardly helps is a waste if it can soon pay for something much better.
        double better = options.stream().filter(option -> option.cost <= gold + 60 * income()).mapToDouble(Purchase::worth).max().orElse(0);
        if (better <= 0) return false;
        if (best != null && best.cost <= gold && best.worth >= 0.3 * better) best.buy.run();
        return true;
    }

    private String bestPlot(TowerType type, List<String> plots) {
        double range = plugin.getTowerConfigManager().getRange(type, 1, type.getRange()) + 1;
        return plots.stream().max(Comparator.comparingDouble(plot -> judge(reach(plot, range, arena)))).orElseThrow();
    }

    /** A new tower, in place of {@code old} if there is one. */
    private void addNew(Player player, List<Purchase> options, double[] now, TowerType type, String plot, Tower old) {
        for (String path : TowerManager.isBranchingType(type) ? towers.getPathNamesInOrder(type) : List.of(TowerConfigManager.DEFAULT_PATH)) {
            addPlan(options, now, type, path, plot, 0, old == null ? null : against(old), 1, old == null ? 0 : old.getTotalValue() / 2, () -> {
                if (old != null) clickSell(player, plot);
                clickBuild(player, plot, type);
            });
        }
    }

    /**
     * Adds the next step of a tower: a level now, valued by the best level it leads to, because some towers only get
     * good later. The Intermediate doesn't look that far ahead. {@code instead}: the damage that goes away for it. {@code refund}: gold that comes back first.
     */
    private void addPlan(List<Purchase> options, double[] now, TowerType type, String path, String plot, int level, double[] instead,
                         double factor, int refund, Runnable buy) {
        double[][] power = power(type, path);
        if (power == null) return;
        double before = ready(now, new double[now.length], null, 0), worth = 0;
        int paid = -refund, first = 0;
        int last = Math.min(power.length, plugin.getTowerConfigManager().getMaxLevel(type, path));
        for (int next = level + 1; next <= (expert ? last : Math.min(last, level + 2)); next++) {
            int cost = plugin.getTowerConfigManager().getCost(type, path, next, type.getCost());
            if (first == 0) first = cost - refund;
            paid += cost;
            worth = Math.max(worth, (ready(now, against(type, path, next, plot), instead, factor) - before) / Math.max(25, paid));
        }
        if (first != 0) options.add(new Purchase(judge(worth), Math.max(0, first), buy));
    }

    /** A Redstone Tower on the plot where it speeds up the most. */
    private void addRedstone(Player player, List<Purchase> options, double[] now, List<String> plots) {
        List<Tower> slow = lane(arena).stream().filter(tower -> canBeBoosted(tower) && !isBoosted(tower)).toList();
        double range = plugin.getTowerConfigManager().getRange(TowerType.REDSTONE, 1, TowerType.REDSTONE.getRange());
        double before = ready(now, new double[now.length], null, 0);
        int cost = price(TowerType.REDSTONE);
        Map<Tower, double[]> damages = new HashMap<>();
        for (String plot : plots) {
            Location center = plugin.getPlotConfigManager().getPlotCenter(plot);
            double[] plus = new double[now.length];
            boolean any = false;
            for (Tower tower : slow) {
                if (center == null || tower.getCenterLocation().distanceSquared(center) > range * range) continue;
                any = true;
                double[] damage = damages.computeIfAbsent(tower, this::against);
                for (int i = 0; i < plus.length; i++) plus[i] += damage[i];
            }
            if (any) options.add(new Purchase((ready(now, plus, null, REDSTONE_BOOST) - before) / cost, cost, () -> clickBuild(player, plot, TowerType.REDSTONE)));
        }
    }

    // --- Repairs ---

    /** In Armageddon, repairs are the best use for EXP. Returns true if it repaired a tower. */
    private boolean repairWithExp(Player player) {
        Tower tower = mostMissed();
        if (tower == null || towers.getReenableXpCost(tower) > game.getExp(body.id)) return false;
        towers.openManageTowerGUI(player, tower.getPlotId());
        body.click(15, ClickType.LEFT);
        forget();
        return true;
    }

    /** Repairs the tower it misses most with gold, unless it is time for a wave. Returns true if it did. */
    private boolean repairBest(Player player) {
        Tower tower = mostMissed();
        if (tower == null || !wantsTowers()) return false;
        int before = game.getGold(body.id);
        boolean repaired = repair(player, List.of(tower));
        spentOnTowers += before - game.getGold(body.id);
        return repaired;
    }

    /** The disabled tower that would help most for the price of its repair, or null. */
    private Tower mostMissed() {
        List<Tower> disabled = myTowers().stream().filter(Tower::isArmageddonDisabled).toList();
        if (disabled.isEmpty()) return null;
        for (TowerType type : List.of(TowerType.FIRE, TowerType.POISON)) burning.put(type, burning(type, lane(arena), arena));
        return disabled.stream().max(Comparator.comparingDouble(tower -> {
            double help = 0;
            if (power(tower.getType(), tower.getPathId()) != null) {
                double[] damage = against(tower.getType(), tower.getPathId(), tower.getLevel(), tower.getPlotId());
                for (int i = 0; i < damage.length; i++) help += threats.get(i).weight * damage[i] / threats.get(i).health;
            }
            return help / towers.getReenableGoldCost(tower);
        })).orElseThrow();
    }

    // --- Mobs ---

    /** The best it can do with this gold and one tier of one mob. */
    private Wave wave(String chain, int tier, int gold) {
        MobStateProfile mob = profile(chain, tier);
        if (mob == null) return null;
        int count = (int) Math.min(MOST_MOBS, gold / mob.getPrice());
        if (count < 1) return null;
        List<Tower> theirs = lane(otherArena);
        double strength = expert ? memory.towerStrength(mob) : memory.towerStrengthComparedWithOthers(mob), bite = expert ? memory.bite(mob) : 1;
        double expWorth = expWorth();
        Wave best = null;
        for (boolean express : expert ? new boolean[]{false, true} : new boolean[]{false}) {
            double extra = express ? 1 + plugin.getConfig().getDouble("economy.express-delivery-percent") / 100 : 1;
            int sent = Math.min(count, (int) (gold / extra / mob.getPrice()));
            if (sent < 1) continue;
            double cost = sent * mob.getPrice() * extra, health = sent * mob.getHp();
            double expected = damage(theirs, otherArena, mob, sent, express), damage = expected * strength;
            double through = Math.max(0, health - damage);
            double worth = through / mob.getHp() * WaveMemory.castleDamage(mob) * bite / cost + expWorth * mob.getExpReward() * sent / cost;
            if (expert) worth += 0.001 * health / Math.max(1, damage); // if nothing gets through: what comes closest
            if (best == null || worth > best.worth) best = new Wave(worth, chain, tier, sent, express, through > 0, expected);
        }
        return best;
    }

    /** What one EXP is worth in gold. It buys income first, then better mobs, and in the end nothing. */
    private double expWorth() {
        if (game.getGoldGenLevel(body.id) < 4) return 8;
        if (!expert) return 3;
        int left = 0, mastered = 0; // left to unlock
        for (String chain : chains()) {
            for (int tier = bestTier(chain) + 1; tier <= 5; tier++) left += MobManager.getTierUnlockCost(tier);
            if (bestTier(chain) == 5) mastered++;
        }
        return 3.0 / (1 + mastered) * Math.max(0, 1 - game.getExp(body.id) / Math.max(1.0, left));
    }

    /**
     * Seconds of income it saves for a wave: more after waves that failed, because a bigger one may get through. While
     * it still needs EXP, small waves are worth it anyway.
     */
    private double patience() {
        return expert ? Math.min(MOST_PATIENCE, 20 + 10 * memory.failures() * Math.max(0, 1 - expWorth() / 3)) : 20;
    }

    private void sendWave(Player player) {
        saving = false;
        int gold = game.getGold(body.id);
        boolean opening = game.getGoldGenLevel(body.id) < 4;
        if (gold < Math.max(110, income() * (opening ? 8 : 20))) return;
        Wave best = null;
        for (String chain : chains()) {
            for (int tier = 1; tier <= bestTier(chain); tier++) {
                Wave wave = wave(chain, tier, gold);
                if (wave == null) continue;
                wave = new Wave(judge(wave.worth), chain, tier, wave.count, wave.express, wave.arrives, wave.expected);
                if (best == null || wave.worth > best.worth) best = wave;
            }
        }
        if (best == null) return;
        saving = !opening && !best.arrives && gold < income() * patience();
        if (saving) return;
        memory.sent(profile(best.chain, best.tier), best.count, best.expected);
        clickSend(player, best.chain, best.tier, best.count, best.express);
        int spent = gold - game.getGold(body.id);
        if (expert && spent >= 1500 && game.getGold(body.id) >= 600) {
            boolean few = lane(otherArena).size() <= 8; // then losing one for a moment matters
            if (game.getSpellUsesLeft(body.id, few ? "TOWER_EMP" : "HASTE_RUSH") > 0) clickUpgrades(player, few ? 22 : 21);
        }
    }

    // --- EXP and spells ---

    private void spendExp(Player player) {
        int exp = game.getExp(body.id), generator = game.getGoldGenLevel(body.id), sword = game.getSwordLevel(body.id);
        boolean buySword = generator >= 4 ? sword < 4 : sword < generator; // its sword keeps up with its income
        if (generator < 4 || buySword) {
            int next = buySword ? sword + 1 : generator + 1;
            if (exp >= plugin.getConfig().getInt("upgrades." + (buySword ? "sword" : "gold-gen") + ".upgrade-costs.level" + next)) {
                clickUpgrades(player, buySword ? 10 : 4);
            }
            return;
        }
        // Then the tier that beats the other team's towers best, for the EXP it takes to get there.
        int gold = (int) Math.max(1000, income() * Math.max(30, patience()));
        double now = 0;
        for (String chain : chains()) now = Math.max(now, worth(chain, bestTier(chain), gold));
        String aim = null;
        double best = 0;
        for (String chain : chains()) {
            int needed = 0;
            for (int tier = bestTier(chain) + 1; tier <= (expert ? 5 : Math.min(5, bestTier(chain) + 1)); tier++) {
                needed += MobManager.getTierUnlockCost(tier);
                double better = judge(worth(chain, tier, gold)) / Math.max(0.01, now) / Math.pow(needed, 0.35);
                if (better <= best) continue;
                best = better;
                aim = chain;
            }
        }
        if (aim != null && exp >= MobManager.getTierUnlockCost(bestTier(aim) + 1)) clickUnlock(player, aim, bestTier(aim) + 1);
    }

    private double worth(String chain, int tier, int gold) {
        Wave wave = wave(chain, tier, gold);
        return wave == null ? 0 : wave.worth;
    }

    /** Casts the spell that helps against the mobs on its path, if it can easily pay for one. */
    private boolean castSpell(Player player, List<TDMob> attackers) {
        if (attackers.size() < 8 || game.getGold(body.id) < 1000) return false;
        double health = attackers.stream().mapToDouble(mob -> mob.getEntity().getHealth()).average().orElse(0);
        String spell = health <= 60 ? "DAMAGE_STORM" : castleHit ? "OVERCHARGE" : isSafe() ? null : "FREEZE";
        if (spell == null || game.getSpellUsesLeft(body.id, spell) <= 0) return false;
        clickUpgrades(player, spell.equals("OVERCHARGE") ? 12 : spell.equals("FREEZE") ? 13 : 14);
        return true;
    }
}
