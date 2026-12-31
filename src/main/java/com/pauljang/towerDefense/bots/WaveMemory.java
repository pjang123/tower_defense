package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TDKeys;
import com.pauljang.towerDefense.data.TDWaypoint;
import com.pauljang.towerDefense.entities.MobStateProfile;
import com.pauljang.towerDefense.entities.TDMob;
import org.bukkit.Location;
import org.bukkit.entity.Mob;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a bot learns during a match from the waves it sent. It watches how far its mobs get and what they do to the
 * castle, as a player could, and compares that with what it expected.
 */
final class WaveMemory {

    private static final double FORGET_TICKS = 6000; // after 5 minutes, half of a lesson is left

    /** One wave on its way. {@code expected}: the damage its mobs should have taken. */
    private static final class Wave {
        private final MobStateProfile kind;
        private final int count;
        private final double expected;
        private final Map<UUID, Walk> walks = new HashMap<>();
        private int lastSeen;

        private Wave(MobStateProfile kind, int count, double expected, int tick) {
            this.kind = kind;
            this.count = count;
            this.expected = expected;
            this.lastSeen = tick;
        }
    }

    /** How one mob is doing. */
    private static final class Walk {
        private double share;      // of the path, 1 is the castle
        private double healthLeft; // when it was last seen on the path, 0-1
        private boolean arrived;
    }

    /** What it knows about one kind of mob. */
    private static final class Lesson {
        private double strength = 1; // of the other team's towers against it, compared with what the bot expected
        private int tick;
        private double hits;         // damage it did to the castle
        private double promised;     // what its arrivals should have been worth, in the bot's own measure

        private double strength(int now) {
            return Math.pow(strength, Math.pow(0.5, (now - tick) / FORGET_TICKS));
        }
    }

    private final UUID owner;
    private final String lane;
    private final double learning; // how much a new wave counts, 0-1
    private final Map<String, TDWaypoint> graph;
    private final Map<String, Double> toCastle = new HashMap<>(); // blocks from each waypoint
    private final List<Wave> waves = new ArrayList<>();
    private final Map<String, Lesson> lessons = new HashMap<>();
    private int now;
    private int failures; // waves in a row of which nothing arrived
    private int castle = -1;
    private boolean armageddon;

    /** {@code lane}: the path the mobs of {@code owner} walk. */
    WaveMemory(UUID owner, String lane, Map<String, TDWaypoint> graph, double learning) {
        this.owner = owner;
        this.lane = lane;
        this.graph = graph;
        this.learning = learning;
        for (TDWaypoint point : graph.values()) if (point.getNextIds().isEmpty()) toCastle.put(point.getId(), 0.0);
        // Paths can have loops, so this repeats a fixed number of times.
        for (int i = 0; i < graph.size(); i++) {
            for (TDWaypoint point : graph.values()) {
                for (String next : point.getNextIds()) {
                    if (!toCastle.containsKey(next)) continue;
                    toCastle.merge(point.getId(), toCastle.get(next) + point.getLocation().distance(graph.get(next).getLocation()), Math::min);
                }
            }
        }
    }

    /** A lesson is about a mob, and about its invisible tiers on their own. */
    private static String key(MobStateProfile kind) {
        return kind.getUpgradeChain() + (kind.getSpecialMechanics().contains("Invisible") ? " invisible" : "");
    }

    void sent(MobStateProfile kind, int count, double expected) {
        if (count > 0) waves.add(new Wave(kind, count, expected, now));
    }

    /** Looks at the other team's path and castle. {@code kindOf}: what a mob is, going by its looks. */
    void look(int tick, List<TDMob> mobs, Function<TDMob, MobStateProfile> kindOf, int castleHealth, boolean armageddonNow) {
        now = tick;
        Map<MobStateProfile, Integer> atCastle = new HashMap<>();
        List<UUID> alive = new ArrayList<>();
        for (TDMob mob : mobs) {
            Mob entity = mob.getEntity();
            if (!lane.equals(mob.getArena()) || !entity.isValid()
                    || !owner.toString().equals(entity.getPersistentDataContainer().get(TDKeys.SENDER, PersistentDataType.STRING))) continue;
            MobStateProfile kind = kindOf.apply(mob);
            if (kind == null) continue;
            UUID id = entity.getUniqueId();
            Wave wave = waves.stream().filter(w -> w.walks.containsKey(id)).findFirst()
                    .orElseGet(() -> waves.stream().filter(w -> w.kind == kind && w.walks.size() < w.count).findFirst().orElse(null));
            if (mob.hasReachedFinalWaypoint()) atCastle.merge(kind, 1, Integer::sum);
            if (wave == null) continue;
            alive.add(id);
            wave.lastSeen = tick;
            Walk walk = wave.walks.computeIfAbsent(id, key -> new Walk());
            if (walk.arrived) continue;
            walk.arrived = mob.hasReachedFinalWaypoint();
            walk.share = Math.max(walk.share, shareWalked(mob));
            var most = entity.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
            walk.healthLeft = most == null ? 1 : Math.min(1, entity.getHealth() / most.getValue());
            if (walk.arrived) lessons.computeIfAbsent(key(kind), key -> new Lesson()).promised += walk.healthLeft * castleDamage(kind);
        }
        if (armageddon == armageddonNow && castle > castleHealth) castleWasHit(castle - castleHealth, atCastle);
        castle = castleHealth;
        armageddon = armageddonNow;
        waves.removeIf(wave -> {
            boolean onTheWay = wave.walks.entrySet().stream().anyMatch(e -> !e.getValue().arrived && alive.contains(e.getKey()));
            if (onTheWay || (wave.walks.size() < wave.count && tick - wave.lastSeen < 300)) return false;
            learn(wave);
            return true;
        });
    }

    private double shareWalked(TDMob mob) {
        if (mob.hasReachedFinalWaypoint()) return 1;
        String next = mob.getCurrentWaypointId();
        Location to = mob.getNextWaypoint();
        double all = toCastle.getOrDefault("0", 0.0);
        if (all <= 0 || to == null || !toCastle.containsKey(next)) return 0;
        Location at = mob.getEntity().getLocation();
        double left = toCastle.get(next) + Math.hypot(at.getX() - to.getX(), at.getZ() - to.getZ());
        return Math.max(0, Math.min(1, 1 - left / all));
    }

    /** A wave is over: how strong were the towers really? */
    private void learn(Wave wave) {
        if (wave.walks.isEmpty()) return;
        double health = wave.kind.getHp(), taken = 0;
        int arrived = 0;
        for (Walk walk : wave.walks.values()) {
            // A mob that dies halfway could have taken twice its health on the whole path.
            taken += walk.arrived ? health * (1 - walk.healthLeft) : health / Math.max(0.1, walk.share);
            if (walk.arrived) arrived++;
        }
        taken *= (double) wave.count / wave.walks.size();
        double strength = Math.max(0.2, Math.min(5, taken / Math.max(wave.expected, 0.1 * health * wave.count)));
        Lesson lesson = lessons.computeIfAbsent(key(wave.kind), key -> new Lesson());
        lesson.strength = Math.pow(lesson.strength(now), 1 - learning) * Math.pow(strength, learning);
        lesson.tick = now;
        failures = arrived == 0 ? failures + 1 : 0;
    }

    private void castleWasHit(int damage, Map<MobStateProfile, Integer> atCastle) {
        double all = atCastle.entrySet().stream().mapToDouble(e -> e.getValue() * e.getKey().getDamage()).sum();
        if (all <= 0) return;
        atCastle.forEach((kind, count) -> lessons.computeIfAbsent(key(kind), key -> new Lesson()).hits += damage * count * kind.getDamage() / all);
    }

    /** How strong the other team's towers are against this mob: 2 is twice as strong as the bot would think. */
    double towerStrength(MobStateProfile kind) {
        Lesson lesson = lessons.get(key(kind));
        if (lesson != null && lesson.tick > 0) return lesson.strength(now);
        // Not tried yet: probably a bit like the others, but it may be worth a try.
        double average = lessons.values().stream().filter(other -> other.tick > 0).mapToDouble(other -> Math.log(other.strength(now))).average().orElse(0);
        return Math.exp(average / 2);
    }

    /** The same, but only compared with the other mobs it tried: 2 if this one does twice as badly as they do. */
    double towerStrengthComparedWithOthers(MobStateProfile kind) {
        Lesson lesson = lessons.get(key(kind));
        if (lesson == null || lesson.tick == 0) return 1;
        double usual = lessons.values().stream().filter(other -> other.tick > 0).mapToDouble(other -> Math.log(other.strength(now))).average().orElse(0);
        return Math.max(0.5, Math.min(2, lesson.strength(now) / Math.exp(usual)));
    }

    /** How many waves in a row never reached the castle. */
    int failures() {
        return failures;
    }

    /** What a mob that gets through should do to the castle, compared with other mobs. It hits until it dies, but a Creeper explodes only once. */
    static double castleDamage(MobStateProfile kind) {
        return (kind.getUpgradeChain().equals("creeper") ? 25 : Math.min(3000, kind.getHp())) * kind.getDamage();
    }

    /** Whether this mob did more damage at the castle than the others did, for what was expected of it (2 is twice as much). */
    double bite(MobStateProfile kind) {
        double hits = lessons.values().stream().mapToDouble(lesson -> lesson.hits).sum();
        double promised = lessons.values().stream().mapToDouble(lesson -> lesson.promised).sum();
        Lesson lesson = lessons.get(key(kind));
        if (lesson == null || hits < 200 || promised <= 0) return 1;
        double usual = hits / promised, doubt = 0.5 * promised / lessons.size();
        return Math.max(0.3, Math.min(3, (lesson.hits + doubt * usual) / (lesson.promised + doubt) / usual));
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("failures " + failures);
        lessons.forEach((name, l) -> text.append(String.format(", %s x%.1f hits %.0f", name, l.strength(now), l.hits)));
        return text.toString();
    }
}
