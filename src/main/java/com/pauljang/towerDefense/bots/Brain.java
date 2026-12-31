package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.data.TDWaypoint;
import com.pauljang.towerDefense.entities.TDMob;
import com.pauljang.towerDefense.towers.Tower;
import com.pauljang.towerDefense.towers.TowerManager;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.Location;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** What a bot decides during one match. This class has its eyes and hands; the subclasses choose what to buy. */
abstract class Brain {

    final TowerDefense plugin;
    final FakePlayer body;
    final GameManager game;
    final TowerManager towers;
    final Match match;
    final String arena;
    final Random random = new Random();
    final List<Location> path; // the bot's own path, one point per block
    // Plots stay the same during a match, and looking them up in the settings is slow.
    private final Map<String, String> plotLanes = new HashMap<>();
    private final Map<String, Boolean> largePlots = new HashMap<>();

    Brain(TowerDefense plugin, FakePlayer body, Match match, String arena) {
        this.plugin = plugin;
        this.body = body;
        this.game = plugin.getGameManager();
        this.towers = plugin.getTowerManager();
        this.match = match;
        this.arena = arena;
        this.path = pathOf(arena);
    }

    /** Ticks until the next decision. */
    abstract int pause();

    /** Makes one decision or a few. */
    abstract void think(Player player, int tick);

    // --- Looking ---

    final List<Location> pathOf(String lane) {
        List<Location> points = new ArrayList<>();
        Map<String, TDWaypoint> graph = plugin.getWaypointConfigManager().getWaypointGraph(match, lane);
        for (TDWaypoint waypoint : graph.values()) {
            Location from = waypoint.getLocation();
            for (String next : waypoint.getNextIds()) {
                Location to = graph.containsKey(next) ? graph.get(next).getLocation() : null;
                if (from == null || to == null) continue;
                int steps = (int) Math.ceil(from.distance(to));
                for (int i = 0; i < steps; i++) {
                    points.add(from.clone().add(to.clone().subtract(from).multiply((double) i / steps)));
                }
            }
        }
        return points;
    }

    /** The mobs on the bot's own path. The Withers of Armageddon can't be killed, so they don't count. */
    final List<TDMob> attackers() {
        return match.getActiveMobs().stream().filter(mob -> arena.equals(mob.getArena()) && mob.getEntity().isValid()
                && mob.getEntity().getType() != EntityType.WITHER).toList();
    }

    final String laneOf(String plot) {
        return plotLanes.computeIfAbsent(plot, plugin.getPlotConfigManager()::getPlotArena);
    }

    final List<Tower> myTowers() {
        return towers.getPlacedTowers().values().stream().filter(tower -> body.id.equals(tower.getOwnerId())).toList();
    }

    /** The plots without a tower on the bot's side: the large ones or the small ones. */
    final List<String> freePlots(boolean large) {
        List<String> free = new ArrayList<>();
        for (String plot : plugin.getPlotConfigManager().getPlots(match).keySet()) {
            if (arena.equals(laneOf(plot)) && !towers.hasTower(plot) && isLarge(plot) == large) free.add(plot);
        }
        return free;
    }

    final boolean isLarge(String plot) {
        Boolean large = largePlots.computeIfAbsent(plot, key -> {
            Location[] corners = plugin.getPlotConfigManager().getPlotBounds(key);
            return corners == null ? null : Math.max(Math.abs(corners[1].getBlockX() - corners[0].getBlockX()),
                    Math.abs(corners[1].getBlockZ() - corners[0].getBlockZ())) + 1 >= 5;
        });
        return large != null && large;
    }

    /** How many blocks of the bot's path a tower on this plot would reach. */
    final int pathInRange(String plot, double range) {
        return pathInRange(path, plot, range);
    }

    final int pathInRange(List<Location> points, String plot, double range) {
        Location center = plugin.getPlotConfigManager().getPlotCenter(plot);
        if (center == null) return 0;
        int count = 0;
        for (Location point : points) {
            double x = point.getX() - center.getX(), z = point.getZ() - center.getZ();
            if (x * x + z * z <= range * range) count++;
        }
        return count;
    }

    final int price(TowerType type) {
        return plugin.getTowerConfigManager().getCost(type, 1, type.getCost());
    }

    final List<String> chains() {
        return plugin.getMobManager().getUpgradeRegistry().getAvailableChains().stream()
                .filter(chain -> !chain.equals("endermite")).toList(); // not in the menu
    }

    final int bestTier(String chain) {
        int tier = 1;
        while (tier < 5 && game.isTierUnlocked(body.id, chain, tier + 1)) tier++;
        return tier;
    }

    // --- Clicking ---

    /** Repairs one tower the Wither disabled, if there is one it can pay for. */
    final boolean repair(Player player, List<Tower> mine) {
        for (Tower tower : mine) {
            if (!tower.isArmageddonDisabled() || towers.getReenableGoldCost(tower) > game.getGold(body.id)) continue;
            towers.openManageTowerGUI(player, tower.getPlotId());
            body.click(11, ClickType.LEFT);
            return true;
        }
        return false;
    }

    final void clickBuild(Player player, String plot, TowerType type) {
        if (towers.hasTower(plot)) return; // a teammate was faster
        towers.openBuyTowerGUI(player, plot);
        int index = towers.getBuyTowerOrder().indexOf(type);
        for (int slot = 0; slot < 54; slot++) {
            if (towers.buyTowerSlotIndex(slot) != index) continue;
            body.click(slot, ClickType.LEFT);
            return;
        }
    }

    /** Upgrades a tower that still has this level. {@code path} is the upgrade path to choose, or null. */
    final void clickUpgrade(Player player, Tower tower, int level, String path) {
        String plot = tower.getPlotId();
        if (towers.getTower(plot) != tower || tower.getLevel() != level) return;
        towers.openManageTowerGUI(player, plot);
        body.click(22, ClickType.LEFT);
        if (path == null) return;
        List<String> paths = towers.getPathNamesInOrder(tower.getType());
        body.click(TowerManager.pathPickerSlots(paths.size())[paths.indexOf(path)], ClickType.LEFT);
    }

    final void clickSell(Player player, String plot) {
        towers.openManageTowerGUI(player, plot);
        body.click(40, ClickType.LEFT);
    }

    final void clickUnlock(Player player, String chain, int tier) {
        plugin.getMobManager().openMobTierGUI(player, chain);
        body.click(9 + tier, ClickType.LEFT);
    }

    final void clickSend(Player player, String chain, int tier, int count, boolean express) {
        plugin.getMobManager().openMobTierGUI(player, chain);
        for (int i = 0; i < count / 5; i++) body.click(9 + tier, ClickType.SHIFT_LEFT);
        for (int i = 0; i < count % 5; i++) body.click(9 + tier, ClickType.LEFT);
        plugin.getMobManager().openMobSpawnerGUI(player);
        body.click(express ? 50 : 49, ClickType.LEFT);
    }

    /** Clicks a button of the upgrades menu: a spell, the sword or the gold generator. */
    final void clickUpgrades(Player player, int slot) {
        game.openUpgradesGUI(player);
        body.click(slot, ClickType.LEFT);
        player.closeInventory();
    }
}
