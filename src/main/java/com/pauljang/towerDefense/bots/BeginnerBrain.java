package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.entities.MobManager;
import com.pauljang.towerDefense.entities.TDMob;
import com.pauljang.towerDefense.towers.Tower;
import com.pauljang.towerDefense.towers.TowerManager;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Builds and sends whatever it can pay for, much of it at random. */
final class BeginnerBrain extends Brain {

    private static final int SAVE_SECONDS = 40;      // how long it usually saves up for something before changing its mind
    private static final int SAVE_LONG_SECONDS = 120; // one time in four, so that it gets to the large towers too
    private static final int MANY_MOBS = 8;          // this many mobs on its path worry it
    // How much of its gold goes to towers; the rest goes to mobs.
    private static final double TOWERS_WHEN_CALM = 0.5;
    private static final double TOWERS_IN_DANGER = 0.8;
    // Towers that hurt nothing: only a third of its towers may be one of these.
    private static final Set<TowerType> SUPPORT = Set.of(TowerType.CHORUS, TowerType.PRISMARINE, TowerType.REDSTONE, TowerType.GOLD);

    /** Something it is saving up for. */
    private record Goal(int cost, boolean tower, Runnable buy) {}

    private Goal goal;          // what it wants to buy next with gold
    private int giveUpAt;
    private String wish;        // what it wants to buy next with EXP: gold-gen, sword or unlock
    private int spentOnTowers;
    private int spentOnMobs;
    private int castleHealth;
    private int tick;
    private int worriedUntil;   // after its castle was hit it cares more about towers for a minute

    BeginnerBrain(TowerDefense plugin, FakePlayer body, Match match, String arena) {
        super(plugin, body, match, arena);
        castleHealth = match.getArenaHealth().getOrDefault(arena, 0);
    }

    @Override
    int pause() {
        return 40 + random.nextInt(60); // a beginner needs a few seconds for every decision
    }

    @Override
    void think(Player player, int now) {
        tick = now;
        int health = match.getArenaHealth().getOrDefault(arena, castleHealth);
        if (health < castleHealth) worriedUntil = tick + 1200;
        castleHealth = health;
        spendExp(player);
        castSpell(player);
        spendGold(player);
    }

    /** Slows or hurts the mobs on its path when there are a lot, if that doesn't cost nearly all its gold. */
    private void castSpell(Player player) {
        if (attackers().size() < MANY_MOBS || random.nextInt(4) != 0) return;
        boolean freeze = random.nextBoolean();
        if (game.getGold(body.id) < 2 * plugin.getConfig().getInt(freeze ? "spells.freeze.cost" : "spells.damage-storm.cost")) return;
        clickUpgrades(player, freeze ? 13 : 14);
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
            clickUnlock(player, chain, next);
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
        clickUpgrades(player, sword ? 10 : 4);
        wish = null;
    }

    private void spendGold(Player player) {
        List<Tower> mine = myTowers();
        int gold = game.getGold(body.id);
        if (repair(player, mine)) return;
        if (goal == null || tick > giveUpAt) {
            int seconds = mine.size() >= 3 && random.nextInt(4) == 0 ? SAVE_LONG_SECONDS : SAVE_SECONDS;
            goal = choose(player, mine, gold + game.getPlayerIncomeRate(body.id) * seconds);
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
    private Goal choose(Player player, List<Tower> mine, int most) {
        List<TDMob> attackers = attackers();
        if (attackers.stream().anyMatch(mob -> mob.getEntity().isInvisible())
                && towers.getPlacedTowers().values().stream().noneMatch(tower -> tower.getType() == TowerType.FIRE && arena.equals(laneOf(tower.getPlotId())))) {
            Goal fire = build(player, mine, most, TowerType.FIRE); // nothing else touches invisible mobs
            if (fire != null) return fire;
        }
        boolean onlyTowers = mine.size() < 3 || match.isInGracePeriod();
        double share = tick < worriedUntil || attackers.size() >= MANY_MOBS ? TOWERS_IN_DANGER : TOWERS_WHEN_CALM;
        boolean tower = onlyTowers || spentOnTowers <= share * (spentOnTowers + spentOnMobs);
        Goal choice = tower ? defend(player, mine, most) : sendMobs(player, most);
        if (choice != null || onlyTowers) return choice;
        return tower ? sendMobs(player, most) : defend(player, mine, most);
    }

    private Goal defend(Player player, List<Tower> mine, int most) {
        boolean build = mine.size() < 3 || random.nextInt(100) < 55;
        Goal choice = build ? build(player, mine, most, null) : upgrade(player, mine, most);
        if (choice != null) return choice;
        return build ? upgrade(player, mine, most) : build(player, mine, most, null);
    }

    /** A new tower: {@code only} this type, or any if null. */
    private Goal build(Player player, List<Tower> mine, int most, TowerType only) {
        List<String> small = freePlots(false), big = freePlots(true);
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
        plots.sort(Comparator.comparingInt((String plot) -> pathInRange(plot, 9)).reversed());
        String plot = plots.get(random.nextInt(Math.min(4, plots.size())));
        return new Goal(price(type), true, () -> clickBuild(player, plot, type));
    }

    private Goal upgrade(Player player, List<Tower> mine, int most) {
        List<Goal> choices = new ArrayList<>();
        for (Tower tower : mine) {
            int level = tower.getLevel();
            if (TowerManager.isBranchingType(tower.getType()) && level == 1 && !tower.hasPath()) {
                List<String> paths = towers.getPathNamesInOrder(tower.getType());
                int path = random.nextInt(paths.size());
                int cost = plugin.getTowerConfigManager().getCost(tower.getType(), paths.get(path), 2, tower.getType().getCost());
                if (cost > most) continue;
                choices.add(new Goal(cost, true, () -> clickUpgrade(player, tower, level, paths.get(path))));
            } else if (tower.getUpgradeCost() != -1 && tower.getUpgradeCost() <= most) {
                choices.add(new Goal(tower.getUpgradeCost(), true, () -> clickUpgrade(player, tower, level, null)));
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
        // Looks at two mobs and takes the one that more of the other team's towers can't hurt.
        String first = choices.get(random.nextInt(choices.size())), second = choices.get(random.nextInt(choices.size()));
        String chain = harmless(second) > harmless(first) ? second : first;
        int cost = fiveOf(chain);
        return new Goal(cost, false, () -> {
            int groups = Math.max(1, Math.min(3, game.getGold(body.id) * 2 / 3 / cost));
            clickSend(player, chain, bestTier(chain), 5 * groups, false);
        });
    }

    /** How many of the other team's towers can't hurt this mob. */
    private long harmless(String chain) {
        List<String> immunities = plugin.getMobManager().getUpgradeRegistry().getProfile(chain, bestTier(chain)).getImmunities();
        return towers.getPlacedTowers().values().stream().filter(tower -> !arena.equals(laneOf(tower.getPlotId()))
                && immunities.contains(tower.getType().name())).count();
    }

    private int fiveOf(String chain) {
        return 5 * (int) plugin.getMobManager().getUpgradeRegistry().getProfile(chain, bestTier(chain)).getPrice();
    }
}
