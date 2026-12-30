package com.pauljang.towerDefense.entities;

import com.pauljang.towerDefense.TDKeys;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.entity.Mob;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Mob Mastery: a player who has unlocked every tier of a mob gets a buff on all mobs they send, for the rest of the
 * match. The same buff from several mobs adds up. The percentages are in config.yml under mob-mastery.
 */
public enum Mastery {
    HEALTH("health", "have %d%% more health", "zombie", "slime", "hoglin", "giant"),
    SPEED("speed", "walk %d%% faster", "spider", "silverfish", "endermite", "vex"),
    CASTLE("castle-damage", "do %d%% more damage to castles", "creeper", "ravager", "zombie pigman"),
    FIRE("fire-resistance", "take %d%% less damage from Fire Towers", "blaze"),
    POISON("poison-resistance", "take %d%% less damage from Poison Towers", "witch"),
    ARROWS("arrow-resistance", "take %d%% less damage from Archer and Turret Towers", "skeleton", "breeze"),
    SLOW("slow-resistance", "are slowed and frozen %d%% less", "warden"),
    DODGE("dodge", "dodge %d%% of all tower hits", "enderman"),
    TOUGH("toughness", "take %d%% less damage from everything", "evoker");

    private final String setting;
    private final String text;
    private final List<String> chains;

    Mastery(String setting, String text, String... chains) {
        this.setting = setting;
        this.text = text;
        this.chains = List.of(chains);
    }

    /** The buff for mastering this mob. */
    public static Mastery of(String chain) {
        return Arrays.stream(values()).filter(m -> m.chains.contains(chain.toLowerCase())).findFirst().orElse(null);
    }

    /** What the buff does when it was earned this many times, such as "walk 8% faster". */
    public String describe(int times) {
        return String.format(text, (int) Math.round(percent() * times));
    }

    /** How often the player has earned this buff in this match. */
    public int count(UUID player) {
        return player == null ? 0 : (int) chains.stream().filter(c -> plugin().getGameManager().isMastered(player, c)).count();
    }

    /** The factor for health, speed and castle damage of mobs this player sends. */
    public double boost(UUID player) {
        return 1 + percent() * count(player) / 100;
    }

    /** Writes the buffs that work when the mob gets hit or slowed onto the mob. */
    public static void mark(Mob mob, UUID player) {
        List<String> buffs = new ArrayList<>();
        for (Mastery m : List.of(FIRE, POISON, ARROWS, SLOW, DODGE, TOUGH)) {
            for (int i = m.count(player); i > 0; i--) buffs.add(m.name());
        }
        if (!buffs.isEmpty()) mob.getPersistentDataContainer().set(TDKeys.MASTERY, PersistentDataType.STRING, String.join(",", buffs));
    }

    /** What is left of damage or slowness on this mob: 1 without this buff, 0.75 with 25%. */
    public double left(Mob mob) {
        String buffs = mob.getPersistentDataContainer().get(TDKeys.MASTERY, PersistentDataType.STRING);
        if (buffs == null) return 1;
        long times = Arrays.stream(buffs.split(",")).filter(name()::equals).count();
        return times == 0 ? 1 : Math.max(0, 1 - percent() * times / 100);
    }

    /** The damage of a tower's hit after the mob's buffs; 0 if the mob dodges it. */
    public static double afterHit(Mob mob, TowerType tower, double damage) {
        if (Math.random() >= DODGE.left(mob)) {
            mob.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, mob.getLocation().add(0, 1, 0), 10, 0.3, 0.5, 0.3, 0.1);
            return 0;
        }
        return tower == TowerType.ARCHER || tower == TowerType.TURRET ? damage * ARROWS.left(mob) : damage;
    }

    private double percent() {
        return plugin().getConfig().getDouble("mob-mastery." + setting);
    }

    private static TowerDefense plugin() {
        return JavaPlugin.getPlugin(TowerDefense.class);
    }
}
