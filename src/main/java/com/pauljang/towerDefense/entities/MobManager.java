package com.pauljang.towerDefense.entities;

import com.pauljang.towerDefense.core.GameClock;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.TDKeys;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.entities.MobStateProfile;
import com.pauljang.towerDefense.entities.MobUpgradeRegistry;
import com.pauljang.towerDefense.entities.PresetMobType;
import com.pauljang.towerDefense.data.TDWaypoint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class MobManager {

    private final TowerDefense plugin;
    private final MobUpgradeRegistry upgradeRegistry;
    // Per-player queue tracks the exact tier of each queued mob: chain -> (tier -> count).
    // This preserves mixed-tier waves (e.g. five Lvl 1 Zombies plus one Lvl 5 Zombie).
    private final Map<UUID, Map<String, Map<Integer, Integer>>> playerQueues = new HashMap<>();

    private boolean warnedHealthCap = false;

    public MobManager(TowerDefense plugin) {
        this.plugin = plugin;
        this.upgradeRegistry = new MobUpgradeRegistry(plugin);
        startMobTicker();
    }

    // Legacy methods - these require a Match parameter
    public void spawnMob(Match match, EntityType type) {
        spawnMob(match, "1", type);
    }

    public void spawnMob(Match match, String arena, EntityType type) {
        spawnMob(match, arena, type, 1.0, -1.0, 0.0, false, false, 15, 5);
    }

    public void spawnMob(Match match, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire) {
        spawnMob(match, "1", type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, 15, 5);
    }

    public void spawnMob(Match match, String arena, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire) {
        spawnMob(match, arena, type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, 15, 5);
    }

    public void spawnMob(Match match, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire, int goldReward) {
        int xpReward = Math.max(1, goldReward / 3);
        spawnMob(match, "1", type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, goldReward, xpReward);
    }

    public void spawnMob(Match match, String arena, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire, int goldReward) {
        int xpReward = Math.max(1, goldReward / 3);
        spawnMob(match, arena, type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, goldReward, xpReward);
    }

    public void spawnMob(Match match, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire, int goldReward, int xpReward) {
        spawnMob(match, "1", type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, goldReward, xpReward);
    }

    public void spawnMob(Match match, String arena, EntityType type, double speedMultiplier, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire, int goldReward, int xpReward) {
        spawnMob(match, arena, type, speedMultiplier, maxHealth, armor, immuneToSlow, immuneToFire, goldReward, xpReward, type.name().toLowerCase());
    }

    public MobUpgradeRegistry getUpgradeRegistry() {
        return upgradeRegistry;
    }

    // Slot → chain index mapping for the main GUI: the full 3x7 inner area (rows 1-3, columns 1-7).
    // 21 slots so every mob chain fits on a single page even as new chains are added.
    private static final int[] MOB_SLOTS = {
            10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25,
            28, 29, 30, 31, 32, 33, 34};

    /**
     * Chains shown in the spawner GUI. The standalone Endermite is hidden — players can no longer
     * select it individually; it only appears as the Tier 4-5 polymorph of the Silverfish chain.
     */
    private List<String> getGuiChains() {
        List<String> chains = new ArrayList<>(upgradeRegistry.getAvailableChains());
        chains.remove("endermite");
        return chains;
    }

    /** Mob-spawner sort options selectable from the GUI buttons (NONE = default chain order). */
    public enum SortMode { NONE, GOLD_HP, GOLD_XP, GOLD_SPEED }

    private final Map<UUID, SortMode> spawnerSort = new HashMap<>();

    public SortMode getSpawnerSort(UUID uuid) { return spawnerSort.getOrDefault(uuid, SortMode.NONE); }

    public void setSpawnerSort(UUID uuid, SortMode mode) {
        if (mode == null || mode == SortMode.NONE) spawnerSort.remove(uuid);
        else spawnerSort.put(uuid, mode);
    }

    /** Sort key for a chain under a given mode, computed from its Tier-1 stats (lower = listed first). */
    private double sortMetric(String chain, SortMode mode) {
        MobStateProfile p = upgradeRegistry.getProfile(chain, 1);
        if (p == null) return Double.MAX_VALUE;
        double price = p.getPrice();
        return switch (mode) {
            case GOLD_HP -> p.getHp() <= 0 ? Double.MAX_VALUE : price / p.getHp();
            case GOLD_XP -> p.getExpReward() <= 0 ? Double.MAX_VALUE : price / p.getExpReward();
            case GOLD_SPEED -> p.getSpeed() <= 0 ? Double.MAX_VALUE : price / p.getSpeed();
            default -> 0;
        };
    }

    /** GUI chain list ordered by the player's chosen sort mode (default insertion order for NONE). */
    public List<String> getSortedGuiChains(UUID uuid) {
        List<String> chains = new ArrayList<>(getGuiChains());
        SortMode mode = getSpawnerSort(uuid);
        if (mode != SortMode.NONE) {
            chains.sort(java.util.Comparator.comparingDouble(c -> sortMetric(c, mode)));
        }
        return chains;
    }

    public String getChainForSlot(int slot) {
        List<String> chains = getGuiChains();
        for (int i = 0; i < MOB_SLOTS.length && i < chains.size(); i++) {
            if (MOB_SLOTS[i] == slot) return chains.get(i);
        }
        return null;
    }

    /** Slot -> chain using the player's current sort order, so clicks match what they see. */
    public String getChainForSlot(UUID uuid, int slot) {
        List<String> chains = getSortedGuiChains(uuid);
        for (int i = 0; i < MOB_SLOTS.length && i < chains.size(); i++) {
            if (MOB_SLOTS[i] == slot) return chains.get(i);
        }
        return null;
    }

    String sortModeLabel(SortMode mode) {
        return switch (mode) {
            case GOLD_HP -> "Gold / HP";
            case GOLD_XP -> "Gold / XP";
            case GOLD_SPEED -> "Gold / Speed";
            default -> "Default";
        };
    }

    public String getChainDisplayName(String chainKey) {
        String[] words = chainKey.split(" ");
        StringBuilder sb = new StringBuilder();
        for (String word : words) {
            if (sb.length() > 0) sb.append(" ");
            if (!word.isEmpty()) {
                sb.append(Character.toUpperCase(word.charAt(0)));
                if (word.length() > 1) sb.append(word.substring(1));
            }
        }
        return sb.toString();
    }

    private org.bukkit.Material getChainMaterial(String chainKey) {
        return switch (chainKey) {
            case "zombie"       -> org.bukkit.Material.ZOMBIE_SPAWN_EGG;
            case "spider"       -> org.bukkit.Material.SPIDER_SPAWN_EGG;
            case "skeleton"     -> org.bukkit.Material.SKELETON_SPAWN_EGG;
            case "creeper"      -> org.bukkit.Material.CREEPER_SPAWN_EGG;
            case "silverfish"   -> org.bukkit.Material.SILVERFISH_SPAWN_EGG;
            case "blaze"        -> org.bukkit.Material.BLAZE_SPAWN_EGG;
            case "zombie pigman"-> org.bukkit.Material.ZOMBIFIED_PIGLIN_SPAWN_EGG;
            case "witch"        -> org.bukkit.Material.WITCH_SPAWN_EGG;
            case "slime"        -> org.bukkit.Material.SLIME_SPAWN_EGG;
            case "giant"        -> org.bukkit.Material.ROTTEN_FLESH;
            case "warden"       -> org.bukkit.Material.WARDEN_SPAWN_EGG;
            case "ravager"      -> org.bukkit.Material.RAVAGER_SPAWN_EGG;
            case "hoglin"       -> org.bukkit.Material.HOGLIN_SPAWN_EGG;
            case "enderman"     -> org.bukkit.Material.ENDERMAN_SPAWN_EGG;
            case "endermite"    -> org.bukkit.Material.ENDERMITE_SPAWN_EGG;
            case "breeze"       -> org.bukkit.Material.BREEZE_SPAWN_EGG;
            case "evoker"       -> org.bukkit.Material.EVOKER_SPAWN_EGG;
            case "vex"          -> org.bukkit.Material.VEX_SPAWN_EGG;
            default             -> org.bukkit.Material.ZOMBIE_SPAWN_EGG;
        };
    }

    public Mob spawnMob(Match match, String arena, EntityType type, double blocksPerSecond, double maxHealth, double armor, boolean immuneToSlow, boolean immuneToFire, int goldReward, int xpReward, String presetKey) {
        if (match.getCurrentState() == com.pauljang.towerDefense.core.GameState.ENDED) return null; // still queued when the match ended
        java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph = plugin.getWaypointConfigManager().getWaypointGraph(match, arena);
        if (graph.isEmpty() || !graph.containsKey("0")) {
            plugin.getLogger().warning("Cannot spawn mob: No starting waypoint '0' defined for arena " + arena + "!");
            return null;
        }

        Location startLocation = graph.get("0").getLocation();
        
        // Flying check: spawn slightly higher if height-offset > 0
        double heightOffset = plugin.getConfig().getDouble("mobs." + presetKey + ".height-offset", 0.0);
        Location spawnLoc = startLocation.clone();
        if (heightOffset > 0.0) {
            spawnLoc.add(0, heightOffset, 0);
        }

        // Ensure the chunk is loaded before spawning
        if (spawnLoc.getWorld() != null && !spawnLoc.getChunk().isLoaded()) {
            spawnLoc.getChunk().load();
        }

        Mob entity = (Mob) spawnPlain(spawnLoc, type);

        // Force spawned mobs to be their adult versions
        if (entity instanceof org.bukkit.entity.Ageable ageable) {
            ageable.setAdult();
        }
        if (entity instanceof org.bukkit.entity.Zombie zombie) {
            zombie.setBaby(false);
        }
        if (entity instanceof org.bukkit.entity.Piglin piglin) {
            piglin.setBaby(false);
        }

        // Mobs never push each other off the track or clump up.
        // Use scoreboard team collision rules instead of setCollidable(false) so projectiles can still hit.
        org.bukkit.scoreboard.Scoreboard scoreboard = org.bukkit.Bukkit.getScoreboardManager().getMainScoreboard();
        org.bukkit.scoreboard.Team tdMobTeam = scoreboard.getTeam("td_mobs");
        if (tdMobTeam == null) {
            tdMobTeam = scoreboard.registerNewTeam("td_mobs");
            tdMobTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
        }
        tdMobTeam.addEntry(entity.getUniqueId().toString());

        // Force persistence so vanilla's despawn/garbage-collection never wipes a TD mob (Giants in
        // particular vanish otherwise, since their huge hitbox keeps them far from any player).
        entity.setRemoveWhenFarAway(false);
        entity.setPersistent(true);

        // Every TD mob is velocity-driven, so fully strip its vanilla AI goals. This stops Witches
        // from pausing to drink potions and Wardens from aggroing onto other mobs along the path.
        stopThinking(entity);

        // Eject any vanilla "jockey" rider (e.g. the skeleton a spider can randomly spawn carrying).
        // Left attached it rides the mob as a passenger, which both looks wrong and — via the mount
        // protection in MobListener — made the carrier undamageable (the "can't hit the first spider"
        // bug). Our own passengers (mounts, invisible-mob health bars) are added later, so anything
        // riding the freshly spawned entity here is unwanted.
        for (org.bukkit.entity.Entity passenger : new java.util.ArrayList<>(entity.getPassengers())) {
            entity.removePassenger(passenger);
            passenger.remove();
        }

        // Scrub any random vanilla equipment (armor/weapons) so only CSV-defined equipment shows.
        if (entity.getEquipment() != null) {
            entity.getEquipment().clear();
        }

        // Mark as a TD Mob so we can handle events (like sunlight burning)
        entity.getPersistentDataContainer().set(TDKeys.MOB, PersistentDataType.BYTE, (byte) 1);

        // Store preset key
        entity.getPersistentDataContainer().set(TDKeys.PRESET, PersistentDataType.STRING, presetKey);

        // Store gold reward amount in container
        entity.getPersistentDataContainer().set(TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, goldReward);

        // Store xp reward amount in container
        entity.getPersistentDataContainer().set(TDKeys.XP_REWARD, PersistentDataType.INTEGER, xpReward);

        // Store arena ID in container
        entity.getPersistentDataContainer().set(TDKeys.ARENA, PersistentDataType.STRING, arena);

        // Set size if it's a Slime/Magma Cube. AI stays ENABLED: the movement task overrides the
        // entity's velocity every tick to push it along the track. setAI(false) removes the entity
        // from the horizontal-movement tick loop, so setVelocity() would be ignored and the mob
        // would freeze in place. Brain-AI mobs (Giant, Warden, Enderman, Zombified Piglin, Hoglin,
        // Zoglin, Breeze), Creepers, Magma Cubes, and Wither Skeletons are all driven the same way.
        if (entity instanceof org.bukkit.entity.Slime slime) {
            slime.setSize(4);
        }

        // Mark slow and fire immunities if requested or SLOW_SHIELD is active on the arena
        boolean isSlowShieldActive = plugin.getGameManager().isSpellActive(arena, "SLOW_SHIELD");
        if (immuneToSlow || isSlowShieldActive) {
            // Slow (Prismarine) and Freeze (Ice) now use distinct immunity keys; a slow-immune mob
            // resists both, so tag it with each.
            entity.getPersistentDataContainer().set(TDKeys.SLOW_IMMUNE, PersistentDataType.BYTE, (byte) 1);
            entity.getPersistentDataContainer().set(TDKeys.FREEZE_IMMUNE, PersistentDataType.BYTE, (byte) 1);
        }
        if (isSlowShieldActive) {
            entity.getPersistentDataContainer().set(TDKeys.SLOW_SHIELDED, PersistentDataType.BYTE, (byte) 1);
        }
        if (immuneToFire) {
            entity.getPersistentDataContainer().set(TDKeys.FIRE_IMMUNE, PersistentDataType.BYTE, (byte) 1);
        }

        // Make the mob immune to knockback via attributes
        org.bukkit.attribute.AttributeInstance kbResist = entity.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        if (kbResist != null) {
            kbResist.setBaseValue(1.0);
        }

        setSpeed(entity, blocksPerSecond);

        // Set max health modifier
        // The server caps max health at attributes.overrides in config/paper-global.yml (1024 by default),
        // so clamp to the attribute's effective value to avoid IllegalArgumentException.
        if (maxHealth > 0) {
            org.bukkit.attribute.AttributeInstance maxHealthAttr = entity.getAttribute(Attribute.MAX_HEALTH);
            if (maxHealthAttr != null) {
                maxHealthAttr.setBaseValue(maxHealth);
                entity.setHealth(Math.min(maxHealth, maxHealthAttr.getValue()));
                if (maxHealthAttr.getValue() < maxHealth && !warnedHealthCap) {
                    warnedHealthCap = true;
                    plugin.getLogger().warning("Mob health is capped at " + (int) maxHealthAttr.getValue()
                            + " by this server, so high-tier mobs are weaker than configured. Set "
                            + "attributes.overrides.minecraft:max_health.max to 100000 in config/paper-global.yml and restart.");
                }
            }
        }

        // Set armor modifier
        if (armor > 0) {
            org.bukkit.attribute.AttributeInstance armorAttr = entity.getAttribute(Attribute.ARMOR);
            if (armorAttr != null) {
                armorAttr.setBaseValue(armor);
            }
        }

        // Give Giant extra step height so it doesn't get stuck on 1-block steps
        if (type == EntityType.GIANT) {
            org.bukkit.attribute.AttributeInstance stepAttr = entity.getAttribute(Attribute.STEP_HEIGHT);
            if (stepAttr != null) {
                stepAttr.setBaseValue(1.5);
            }
        }

        // Handle gravity for flying mobs
        if (heightOffset > 0.0) {
            entity.setGravity(false);
        }

        // Initialize healthbar
        updateHealthBar(entity);

        TDMob tdMob = new TDMob(entity, graph);
        tdMob.setArena(arena);
        match.getActiveMobs().add(tdMob);
        return entity;
    }

    /**
     * Spawns a mob using the upgrade chain + tier from the registry,
     * applying equipment, mount, and flying attributes from the CSV profile.
     */
    public Mob spawnMobByChain(Match match, String arena, String upgradeChain, int tier) {
        return spawnMobByChain(match, arena, upgradeChain, tier, null);
    }

    /** As above, for a mob sent by a player, who gets its EXP when it dies. */
    public Mob spawnMobByChain(Match match, String arena, String upgradeChain, int tier, UUID sender) {
        String chain = upgradeChain.toLowerCase();
        MobStateProfile profile = upgradeRegistry.getProfile(chain, tier);
        if (profile == null) {
            plugin.getLogger().warning("No mob profile for '" + chain + "' tier " + tier);
            return null;
        }

        boolean isFlying = profile.getSpecialMechanics().contains("Flying") || profile.getSpecialMechanics().contains("flying");
        boolean fireImmune = profile.getImmunities().contains("FIRE")
                || profile.getSpecialMechanics().toLowerCase().contains("fire resistant");
        // Ice-tower (freeze) immunity and Prismarine (slow) immunity are independent. A mob immune to
        // ICE resists the Ice Tower / Freeze, while SLOW immunity resists the Prismarine slow. e.g. a
        // Blaze (ICE only) is frozen-proof but can still be slowed by Prismarine, and a Breeze (neither)
        // is affected by both.
        boolean freezeImmune = profile.getImmunities().contains("ICE");
        boolean prismarineImmune = profile.getImmunities().contains("SLOW");

        // Kill gold reward = economy.kill-gold-percent of the spawn price (20 by default), minimum 2.
        int killGold = Math.max(2, (int) (profile.getPrice() * plugin.getConfig().getDouble("economy.kill-gold-percent", 20) / 100.0));
        // XP awarded to the sender, buffed 50% over the base CSV payout.
        int xpReward = Math.max(1, (int) Math.round(profile.getExpReward() * 1.5));

        // presetKey drives height-offset config lookup; use "flying" for flying mobs
        String presetKey = isFlying ? chain : chain.replace(" ", "_");

        // Flying mobs (e.g. Breeze) must hover like Blazes. Don't rely solely on a config.yml preset
        // key — many flying chains have none — so forcefully pin a 2.0 height-offset for this preset
        // before spawning. spawnMob() then raises the spawn point and the movement ticker keeps it
        // airborne via this same config value.
        if (isFlying) {
            plugin.getConfig().set("mobs." + presetKey + ".height-offset", 5.0);
        }

        // Armageddon mode buffs every player-sent mob with +25% health and movement speed.
        double armageddonMult = match.isArmageddonActive() ? 1.25 : 1.0;
        // Their health can also keep growing, so that Armageddon always ends the match.
        double armageddonGrowth = Math.min(20, Math.pow(1 + plugin.getConfig().getDouble("game.armageddon-mob-growth", 0) / 100.0,
                match.getArmageddonMinutes()));

        // Pass immuneToSlow=false here so spawnMob doesn't blanket-set both immunity keys; we set the
        // freeze and slow keys independently below. (spawnMob still applies the temporary SLOW_SHIELD
        // sabotage blanket immunity on its own.)
        Mob entity = spawnMob(match, arena, profile.getEntityType(), getSpeed(profile) * armageddonMult * Mastery.SPEED.boost(sender),
                profile.getHp() * armageddonMult * armageddonGrowth * Mastery.HEALTH.boost(sender), 0.0, false, fireImmune, killGold, xpReward, presetKey);
        if (entity == null) return null;
        if (sender != null) {
            entity.getPersistentDataContainer().set(TDKeys.SENDER, PersistentDataType.STRING, sender.toString());
            Mastery.mark(entity, sender);
        }

        // Apply the decoupled immunities: ICE -> Ice Tower/Freeze proof, SLOW -> Prismarine proof.
        if (freezeImmune) {
            entity.getPersistentDataContainer().set(TDKeys.FREEZE_IMMUNE, PersistentDataType.BYTE, (byte) 1);
        }
        if (prismarineImmune) {
            entity.getPersistentDataContainer().set(TDKeys.SLOW_IMMUNE, PersistentDataType.BYTE, (byte) 1);
        }

        // Override gravity for flying mobs so they don't sink toward the ground.
        if (isFlying) {
            entity.setGravity(false);
        }

        // Store tower immunities in PDC so TowerManager can check them
        if (!profile.getImmunities().isEmpty()) {
            String immunityStr = String.join(",", profile.getImmunities());
            entity.getPersistentDataContainer().set(
                TDKeys.IMMUNITIES,
                org.bukkit.persistence.PersistentDataType.STRING, immunityStr);
        }

        // Store the castle damage this mob deals when it reaches the end of the track.
        entity.getPersistentDataContainer().set(
            TDKeys.CASTLE_DAMAGE,
            org.bukkit.persistence.PersistentDataType.DOUBLE, profile.getDamage() * Mastery.CASTLE.boost(sender));

        // Record this mob's tier on its TDMob wrapper (the most recent entry spawnMob appended).
        if (!match.getActiveMobs().isEmpty()) {
            TDMob spawned = match.getActiveMobs().get(match.getActiveMobs().size() - 1);
            if (spawned.getEntity().equals(entity)) {
                spawned.setTier(tier);

                // Evoker: spin up its damage-absorbing shield ring. Shield HP is a high multiple of the
                // evoker's own (moderate) health so the shield is the real obstacle, not the body.
                if (profile.getEntityType() == EntityType.EVOKER
                        && profile.getSpecialMechanics().contains("Shielded")) {
                    org.bukkit.attribute.AttributeInstance hpAttr = entity.getAttribute(Attribute.MAX_HEALTH);
                    double evokerMaxHp = hpAttr != null ? hpAttr.getValue() : profile.getHp();
                    double shieldMax = evokerMaxHp * 2.0;
                    spawned.setShieldMaxHp(shieldMax);
                    spawned.setShieldHp(shieldMax);
                    spawnEvokerShieldRing(spawned);
                }
            }
        }

        // Vex: stop the vanilla self-damaging lifespan so it survives on the track, and clear its
        // charge/teleport AI (already de-goaled, but Vexes also track via brain memory).
        if (profile.getEntityType() == EntityType.VEX && entity instanceof org.bukkit.entity.Vex vexEntity) {
            vexEntity.setLimitedLifetime(false);
            vexEntity.setCharging(false);
        }

        // Apply equipment (helmet or hand item based on material type)
        if (profile.getEquipment() != null) {
            org.bukkit.inventory.ItemStack equipItem = new org.bukkit.inventory.ItemStack(profile.getEquipment());
            String matName = profile.getEquipment().name();
            org.bukkit.inventory.EntityEquipment eq = entity.getEquipment();
            if (eq != null) {
                if (matName.endsWith("_HELMET")) {
                    eq.setHelmet(equipItem);
                    eq.setHelmetDropChance(0.0f);
                } else if (matName.endsWith("_SWORD") || matName.endsWith("_AXE")) {
                    eq.setItemInMainHand(equipItem);
                    eq.setItemInMainHandDropChance(0.0f);
                }
            }
        }

        // Charged creeper check
        if (profile.getEntityType() == EntityType.CREEPER
                && profile.getSpecialMechanics().contains("Charged")) {
            ((org.bukkit.entity.Creeper) entity).setPowered(true);
        }

        // Invisibility special mechanic (e.g. higher-tier Spiders). An invisible entity also hides
        // its own custom name (the health bar), so attach an invisible marker ArmorStand as a
        // passenger to carry a visible health bar; updateHealthBar() renders onto the passenger.
        if (profile.getSpecialMechanics().contains("Invisible")) {
            entity.addPotionEffect(new org.bukkit.potion.PotionEffect(
                    org.bukkit.potion.PotionEffectType.INVISIBILITY, Integer.MAX_VALUE, 0, false, false));

            org.bukkit.Location asLoc = entity.getLocation();
            if (asLoc.getWorld() != null) {
                org.bukkit.entity.ArmorStand nameTag = asLoc.getWorld().spawn(asLoc, org.bukkit.entity.ArmorStand.class, as -> {
                    as.setVisible(false);
                    as.setMarker(true);
                    as.setGravity(false);
                    as.setInvulnerable(true);
                    as.setPersistent(false);
                    as.setSmall(true);
                });
                entity.addPassenger(nameTag);
            }
        }

        // Spawn mount entity and set the mob as its passenger
        if (profile.getMountType() != null) {
            org.bukkit.Location spawnLoc = entity.getLocation();
            if (spawnLoc.getWorld() != null) {
                org.bukkit.entity.Entity mount = spawnPlain(spawnLoc, profile.getMountType());
                // Strip the mount's wander/combat goals so it doesn't fight the velocity override,
                // but keep its AI ENABLED so it physically moves when the tick loop sets its velocity.
                if (mount instanceof Mob mountMob) {
                    stopThinking(mountMob);
                }
                // Mark ALL mounts as TD mobs (prevents burning in sunlight AND protects from player damage)
                mount.getPersistentDataContainer().set(
                    TDKeys.MOB,
                    PersistentDataType.BYTE, (byte) 1);
                mount.addPassenger(entity);
            }
        }
        return entity;
    }

    /** The speed shown in the menus, which is also how fast the mob walks, in blocks per second. */
    private double getSpeed(MobStateProfile profile) {
        return profile.getSpeed() * plugin.getConfig().getDouble("combat.mob-speed-multiplier", 1.0);
    }

    private void setSpeed(Mob mob, double blocksPerSecond) {
        double perTick = blocksPerSecond / GameClock.TICKS_PER_SECOND;
        mob.getPersistentDataContainer().set(TDKeys.SPEED, PersistentDataType.DOUBLE, perTick);
        org.bukkit.attribute.AttributeInstance attribute = mob.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attribute != null) attribute.setBaseValue(perTick);
    }

    /** The mob's own speed in blocks per tick, changed by the slowness and speed effects on it. */
    private static double speedNow(Mob mob) {
        double speed = mob.getPersistentDataContainer().getOrDefault(TDKeys.SPEED, PersistentDataType.DOUBLE, 0.1);
        org.bukkit.attribute.AttributeInstance attribute = mob.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attribute == null || attribute.getBaseValue() <= 0) return speed;
        speed *= attribute.getValue() / attribute.getBaseValue();
        org.bukkit.potion.PotionEffect slowness = mob.getPotionEffect(org.bukkit.potion.PotionEffectType.SLOWNESS);
        double left = slowness == null ? 1 : Mastery.SLOW.left(mob);
        if (left < 1) {
            double slow = 0.15 * (slowness.getAmplifier() + 1); // how much Minecraft slows mobs per level
            if (slow < 1) speed *= (1 - slow * left) / (1 - slow);
        }
        return speed;
    }

    /**
     * Spawns a mob without Minecraft's random extras, such as a baby zombie on a chicken, a skeleton on a spider or
     * armor. Every mob on the path has to be spawned with this.
     */
    public static org.bukkit.entity.Entity spawnPlain(Location at, EntityType type) {
        return at.getWorld().spawnEntity(at, type, false);
    }

    /** True for mobs that fly above the path. */
    public boolean isFlying(Mob mob) {
        String preset = mob.getPersistentDataContainer().get(TDKeys.PRESET, PersistentDataType.STRING);
        return preset != null && plugin.getConfig().getDouble("mobs." + preset + ".height-offset", 0.0) > 0;
    }

    /**
     * Stops a mob from doing anything by itself, so only the plugin moves it. A Hoglin would run at players and, after
     * 15 seconds, turn into a new Zoglin that the plugin doesn't know.
     */
    public static void stopThinking(Mob mob) {
        org.bukkit.Bukkit.getMobGoals().removeAllGoals(mob);
        mob.setAware(false);
        if (mob instanceof org.bukkit.entity.Piglin piglin) piglin.setImmuneToZombification(true);
        if (mob instanceof org.bukkit.entity.Hoglin hoglin) hoglin.setImmuneToZombification(true);
    }

    /**
     * Some zombies for a team that hasn't been sent any mobs for a while, so it can still earn gold. Nobody gets EXP
     * for them. {@code gold} is for all of them together.
     */
    public void sendPityMobs(Match match, String arena, int tier, int count, int gold) {
        for (int i = 0; i < count; i++) {
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Mob mob = spawnMobByChain(match, arena, "zombie", tier);
                if (mob == null) return;
                mob.getPersistentDataContainer().set(TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, Math.max(1, gold / count));
                mob.getPersistentDataContainer().set(TDKeys.XP_REWARD, PersistentDataType.INTEGER, 0);
            }, i * 20L);
        }
    }

    /**
     * Spawns a fully-equipped Tier 1 Zombie at the Giant's current location and makes it inherit
     * the Giant's pathing state so it continues along the track from that position.
     *
     * ROOT CAUSE: Teleporting after spawn doesn't work - the teleport fails (likely due to world/chunk
     * validation issues when called from within the ticker).
     *
     * SOLUTION: Spawn the zombie directly at the Giant's location by manually creating it instead of
     * using spawnMobByChain which hardcodes waypoint 0 as the spawn point.
     */
    public void summonZombieAt(Match match, TDMob giant, String arena) {
        Mob giantEntity = giant.getEntity();
        if (giantEntity.isDead() || !giantEntity.isValid()) return;

        // Get the waypoint graph for this arena
        java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph =
            plugin.getWaypointConfigManager().getWaypointGraph(match, arena);
        if (graph.isEmpty()) {
            plugin.getLogger().warning("Cannot summon zombie: No waypoints for arena " + arena);
            return;
        }

        // Spawn the zombie entity directly at the Giant's location
        Location spawnLoc = giantEntity.getLocation();
        if (spawnLoc.getWorld() == null) return;

        // Ensure chunk is loaded
        if (!spawnLoc.getChunk().isLoaded()) {
            spawnLoc.getChunk().load();
        }

        // Spawn a basic zombie
        org.bukkit.entity.Zombie zombie = (org.bukkit.entity.Zombie) spawnPlain(spawnLoc, EntityType.ZOMBIE);

        // Apply standard TD mob configuration
        zombie.setBaby(false);
        // Use scoreboard team collision rules instead of setCollidable(false) so projectiles can still hit
        org.bukkit.scoreboard.Scoreboard scoreboard = org.bukkit.Bukkit.getScoreboardManager().getMainScoreboard();
        org.bukkit.scoreboard.Team tdMobTeam = scoreboard.getTeam("td_mobs");
        if (tdMobTeam == null) {
            tdMobTeam = scoreboard.registerNewTeam("td_mobs");
            tdMobTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
        }
        tdMobTeam.addEntry(zombie.getUniqueId().toString());
        zombie.setRemoveWhenFarAway(false);
        zombie.setPersistent(true);
        stopThinking(zombie);

        if (zombie.getEquipment() != null) {
            zombie.getEquipment().clear();
        }

        // Mark as TD mob
        zombie.getPersistentDataContainer().set(
            TDKeys.MOB, PersistentDataType.BYTE, (byte) 1);
        zombie.getPersistentDataContainer().set(
            TDKeys.PRESET, PersistentDataType.STRING, "zombie");
        zombie.getPersistentDataContainer().set(
            TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, 2);
        zombie.getPersistentDataContainer().set(
            TDKeys.XP_REWARD, PersistentDataType.INTEGER, 7);
        zombie.getPersistentDataContainer().set(
            TDKeys.ARENA, PersistentDataType.STRING, arena);
        zombie.getPersistentDataContainer().set(
            TDKeys.CASTLE_DAMAGE, PersistentDataType.DOUBLE, 1.0);

        // Set zombie stats (Tier 1 from CSV)
        org.bukkit.attribute.AttributeInstance kbResist = zombie.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        if (kbResist != null) kbResist.setBaseValue(1.0);

        MobStateProfile zombieProfile = upgradeRegistry.getProfile("zombie", 1);
        setSpeed(zombie, zombieProfile != null ? getSpeed(zombieProfile) : 2.0);

        org.bukkit.attribute.AttributeInstance maxHealthAttr = zombie.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealthAttr != null) {
            maxHealthAttr.setBaseValue(80.0);
            zombie.setHealth(80.0);
        }

        // Initialize healthbar
        updateHealthBar(zombie);

        // Create TDMob wrapper with the Giant's state
        TDMob zombieTDMob = new TDMob(zombie, graph);
        zombieTDMob.setArena(arena);
        zombieTDMob.setTier(1);

        // Copy the Giant's pathing state EXACTLY
        String giantCurrentWaypoint = giant.getCurrentWaypointId();
        List<String> giantHistory = giant.getPathHistory();
        List<String> zombieHistory = new java.util.ArrayList<>(giantHistory);

        zombieTDMob.setPathHistory(zombieHistory);
        zombieTDMob.setCurrentWaypointId(giantCurrentWaypoint);

        // Add to active mobs - the zombie is already at the correct location
        match.getActiveMobs().add(zombieTDMob);
    }

    // ===================== Vex splitting =====================
    /** A vex lineage tops out at generation 4 (16 leaf vexes), after which leaves can no longer split. */
    private static final int VEX_MAX_GENERATION = 4;

    /** Finds the TDMob wrapper for a live mob entity across all active matches, or null. */
    public TDMob findTDMob(org.bukkit.entity.Mob mob) {
        if (mob == null) return null;
        for (Match m : plugin.getGameManager().getActiveMatches()) {
            for (TDMob t : m.getActiveMobs()) {
                if (t.getEntity().equals(mob)) return t;
            }
        }
        return null;
    }

    /**
     * Splits a vex when it is disrupted (slowed by Prismarine, frozen by Ice, or teleported by Chorus):
     * the vex and a fresh copy both advance to the next generation, so one disruption turns N same-gen
     * vexes into 2N. Capped at {@link #VEX_MAX_GENERATION}; a 500ms debounce stops a single AoE pulse
     * from splitting the same vex multiple times in consecutive ticks.
     */
    public void tryVexSplit(org.bukkit.entity.Mob mob) {
        if (mob == null || mob.getType() != EntityType.VEX) return;
        if (!mob.getPersistentDataContainer().has(TDKeys.MOB, PersistentDataType.BYTE)) return;
        Match match = null;
        TDMob tdMob = null;
        outer:
        for (Match m : plugin.getGameManager().getActiveMatches()) {
            for (TDMob t : m.getActiveMobs()) {
                if (t.getEntity().equals(mob)) { tdMob = t; match = m; break outer; }
            }
        }
        if (tdMob == null || match == null) return;
        if (tdMob.getVexGeneration() >= VEX_MAX_GENERATION) return;
        if (GameClock.now() - tdMob.getLastVexSplit() < 10L) return;

        int newGen = tdMob.getVexGeneration() + 1;
        tdMob.setVexGeneration(newGen);
        tdMob.setLastVexSplit(GameClock.now());
        spawnVexChild(match, tdMob, newGen);

        if (mob.getWorld() != null) {
            mob.getWorld().spawnParticle(org.bukkit.Particle.WITCH, mob.getLocation().add(0, 0.5, 0), 14, 0.3, 0.4, 0.3, 0.0);
            mob.getWorld().playSound(mob.getLocation(), org.bukkit.Sound.ENTITY_VEX_CHARGE, 1.0f, 1.5f);
        }
    }

    /** Spawns one vex copy at the parent's position, inheriting its stats, path progress, and arena. */
    private void spawnVexChild(Match match, TDMob parent, int generation) {
        org.bukkit.entity.Mob parentEntity = parent.getEntity();
        if (parentEntity.isDead() || !parentEntity.isValid()) return;
        String arena = parent.getArena();
        java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph =
                plugin.getWaypointConfigManager().getWaypointGraph(match, arena);
        if (graph.isEmpty()) return;
        Location spawnLoc = parentEntity.getLocation();
        if (spawnLoc.getWorld() == null) return;
        if (!spawnLoc.getChunk().isLoaded()) spawnLoc.getChunk().load();

        org.bukkit.entity.Vex child = (org.bukkit.entity.Vex) spawnPlain(spawnLoc, EntityType.VEX);
        child.setLimitedLifetime(false);
        child.setCharging(false);

        org.bukkit.scoreboard.Scoreboard scoreboard = org.bukkit.Bukkit.getScoreboardManager().getMainScoreboard();
        org.bukkit.scoreboard.Team tdMobTeam = scoreboard.getTeam("td_mobs");
        if (tdMobTeam == null) {
            tdMobTeam = scoreboard.registerNewTeam("td_mobs");
            tdMobTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
        }
        tdMobTeam.addEntry(child.getUniqueId().toString());
        child.setRemoveWhenFarAway(false);
        child.setPersistent(true);
        stopThinking(child);
        child.setGravity(false);

        child.getPersistentDataContainer().set(TDKeys.MOB, PersistentDataType.BYTE, (byte) 1);
        child.getPersistentDataContainer().set(TDKeys.PRESET, PersistentDataType.STRING, "vex");
        child.getPersistentDataContainer().set(TDKeys.ARENA, PersistentDataType.STRING, arena);
        child.getPersistentDataContainer().set(TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, 0); // no farming splits
        child.getPersistentDataContainer().set(TDKeys.XP_REWARD, PersistentDataType.INTEGER, 0);
        double castleDmg = parentEntity.getPersistentDataContainer().getOrDefault(
                TDKeys.CASTLE_DAMAGE, PersistentDataType.DOUBLE, 1.0);
        child.getPersistentDataContainer().set(TDKeys.CASTLE_DAMAGE, PersistentDataType.DOUBLE, castleDmg);
        String mastery = parentEntity.getPersistentDataContainer().get(TDKeys.MASTERY, PersistentDataType.STRING);
        if (mastery != null) child.getPersistentDataContainer().set(TDKeys.MASTERY, PersistentDataType.STRING, mastery);

        org.bukkit.attribute.AttributeInstance kbResist = child.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        if (kbResist != null) kbResist.setBaseValue(1.0);
        setSpeed(child, parentEntity.getPersistentDataContainer().getOrDefault(TDKeys.SPEED, PersistentDataType.DOUBLE, 0.1) * 20);
        org.bukkit.attribute.AttributeInstance pHp = parentEntity.getAttribute(Attribute.MAX_HEALTH);
        org.bukkit.attribute.AttributeInstance cHp = child.getAttribute(Attribute.MAX_HEALTH);
        if (pHp != null && cHp != null) {
            cHp.setBaseValue(pHp.getBaseValue());
            child.setHealth(Math.min(pHp.getBaseValue(), cHp.getValue()));
        }
        updateHealthBar(child);

        TDMob childMob = new TDMob(child, graph);
        childMob.setArena(arena);
        childMob.setTier(parent.getTier());
        childMob.setVexGeneration(generation);
        childMob.setPathHistory(new java.util.ArrayList<>(parent.getPathHistory()));
        childMob.setCurrentWaypointId(parent.getCurrentWaypointId());
        match.getActiveMobs().add(childMob);
    }

    // ===================== Evoker shield =====================
    private static final int EVOKER_SHIELD_STANDS = 6;
    private static final double EVOKER_SHIELD_RADIUS = 1.7;
    // Vertical offset of each (now full-size) shield stand so its held shield sits at the evoker's body.
    private static final double EVOKER_SHIELD_Y = -0.3;
    private static final long EVOKER_SHIELD_RESPAWN_TICKS = GameClock.seconds(60);

    /** Spawns the ring of invisible, shield-holding armor stands around an evoker (clearing any prior ring). */
    public void spawnEvokerShieldRing(TDMob evoker) {
        org.bukkit.entity.Mob entity = evoker.getEntity();
        if (entity == null || entity.isDead() || !entity.isValid()) return;
        org.bukkit.World world = entity.getWorld();
        if (world == null) return;
        clearEvokerShield(evoker);
        Location base = entity.getLocation();
        for (int i = 0; i < EVOKER_SHIELD_STANDS; i++) {
            double ang = evoker.getShieldAngle() + (2 * Math.PI * i / EVOKER_SHIELD_STANDS);
            Location loc = base.clone().add(Math.cos(ang) * EVOKER_SHIELD_RADIUS, EVOKER_SHIELD_Y, Math.sin(ang) * EVOKER_SHIELD_RADIUS);
            loc.setYaw((float) (Math.toDegrees(ang) - 180));
            org.bukkit.entity.ArmorStand stand = world.spawn(loc, org.bukkit.entity.ArmorStand.class, as -> {
                as.setVisible(false);
                as.setMarker(false);
                as.setArms(true);
                as.setBasePlate(false);
                as.setGravity(false);
                as.setInvulnerable(true);
                as.setPersistent(false);
                as.setSmall(false);
                as.setRightArmPose(new org.bukkit.util.EulerAngle(Math.toRadians(-90), 0, 0));
                // Tag so the interaction listener can block players from manipulating/looting the shield.
                as.getPersistentDataContainer().set(com.pauljang.towerDefense.TDKeys.EVOKER_SHIELD,
                        org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
                org.bukkit.inventory.EntityEquipment eq = as.getEquipment();
                if (eq != null) {
                    eq.setItemInMainHand(new org.bukkit.inventory.ItemStack(org.bukkit.Material.SHIELD));
                }
            });
            evoker.getShieldStands().add(stand.getUniqueId());
        }
    }

    /** Removes the evoker's shield armor stands (no-op if none). */
    public void clearEvokerShield(TDMob evoker) {
        for (java.util.UUID id : evoker.getShieldStands()) {
            org.bukkit.entity.Entity e = org.bukkit.Bukkit.getEntity(id);
            if (e != null) e.remove();
        }
        evoker.getShieldStands().clear();
    }

    /** Shatters the shield: zeroes its HP, despawns the ring, and schedules a full resummon in 60s. */
    public void breakEvokerShield(TDMob evoker) {
        evoker.setShieldHp(0.0);
        evoker.setShieldRespawnAt(GameClock.now() + EVOKER_SHIELD_RESPAWN_TICKS);
        org.bukkit.entity.Mob entity = evoker.getEntity();
        if (entity != null && entity.getWorld() != null) {
            entity.getWorld().playSound(entity.getLocation(), org.bukkit.Sound.ITEM_SHIELD_BREAK, 1.2f, 0.8f);
            entity.getWorld().spawnParticle(org.bukkit.Particle.CRIT, entity.getLocation().add(0, 1, 0), 30, 0.8, 0.8, 0.8, 0.2);
        }
        clearEvokerShield(evoker);
    }

    /** Per-tick driver for an evoker: rotates the live shield ring, or resummons it once 60s have passed. */
    public void tickEvokerShield(TDMob evoker, long tickCounter) {
        org.bukkit.entity.Mob entity = evoker.getEntity();
        if (entity == null || entity.isDead() || !entity.isValid()) return;

        if (evoker.isShieldActive()) {
            evoker.setShieldAngle(evoker.getShieldAngle() + 0.06);
            Location base = entity.getLocation();
            java.util.List<java.util.UUID> stands = evoker.getShieldStands();
            if (stands.isEmpty()) { spawnEvokerShieldRing(evoker); return; }
            int n = stands.size();
            for (int i = 0; i < n; i++) {
                org.bukkit.entity.Entity e = org.bukkit.Bukkit.getEntity(stands.get(i));
                if (!(e instanceof org.bukkit.entity.ArmorStand stand) || !stand.isValid()) continue;
                double ang = evoker.getShieldAngle() + (2 * Math.PI * i / n);
                Location loc = base.clone().add(Math.cos(ang) * EVOKER_SHIELD_RADIUS, EVOKER_SHIELD_Y, Math.sin(ang) * EVOKER_SHIELD_RADIUS);
                loc.setYaw((float) (Math.toDegrees(ang) - 180));
                stand.teleport(loc);
            }
            if (tickCounter % 10 == 0 && entity.getWorld() != null) {
                entity.getWorld().spawnParticle(org.bukkit.Particle.ENCHANT,
                        base.clone().add(0, 1, 0), 6, EVOKER_SHIELD_RADIUS * 0.6, 0.4, EVOKER_SHIELD_RADIUS * 0.6, 0.0);
            }
        } else if (evoker.getShieldRespawnAt() > 0 && GameClock.now() >= evoker.getShieldRespawnAt()) {
            evoker.setShieldHp(evoker.getShieldMaxHp());
            evoker.setShieldRespawnAt(0L);
            spawnEvokerShieldRing(evoker);
            if (entity.getWorld() != null) {
                entity.getWorld().playSound(entity.getLocation(), org.bukkit.Sound.BLOCK_CONDUIT_ACTIVATE, 1.0f, 1.2f);
                entity.getWorld().spawnParticle(org.bukkit.Particle.END_ROD, entity.getLocation().add(0, 1, 0), 30, 0.6, 0.8, 0.6, 0.05);
            }
        }
    }


    public void updateHealthBar(Mob mob) {
        org.bukkit.attribute.AttributeInstance maxHealthAttr = mob.getAttribute(Attribute.MAX_HEALTH);
        double maxHealth = maxHealthAttr != null ? maxHealthAttr.getValue() : mob.getHealth();
        double health = mob.getHealth();
        double ratio = Math.max(0.0, Math.min(1.0, health / maxHealth));

        int totalBars = 10;
        int greenBars = (int) Math.round(ratio * totalBars);
        int grayBars = totalBars - greenBars;

        org.bukkit.ChatColor color;
        if (ratio >= 0.6) {
            color = org.bukkit.ChatColor.GREEN;
        } else if (ratio >= 0.25) {
            color = org.bukkit.ChatColor.YELLOW;
        } else {
            color = org.bukkit.ChatColor.RED;
        }

        StringBuilder bar = new StringBuilder();
        bar.append(color);
        for (int i = 0; i < greenBars; i++) {
            bar.append("■");
        }
        bar.append(org.bukkit.ChatColor.GRAY);
        for (int i = 0; i < grayBars; i++) {
            bar.append("■");
        }

        // Status icons stack, each carrying its own distinct colour code.
        StringBuilder status = new StringBuilder();
        if (mob.getFireTicks() > 0) {
            status.append(" ").append(org.bukkit.ChatColor.GOLD).append("🔥");
        }
        // Poison is tracked via a PDC timestamp (undead mobs are immune to the vanilla POISON effect),
        // but still honour a real POISON effect if some other source applied one.
        boolean poisoned = mob.hasPotionEffect(org.bukkit.potion.PotionEffectType.POISON);
        if (!poisoned) {
            org.bukkit.NamespacedKey poisonedUntilKey = TDKeys.POISONED_UNTIL;
            if (mob.getPersistentDataContainer().has(poisonedUntilKey, PersistentDataType.LONG)) {
                long poisonUntil = mob.getPersistentDataContainer().get(poisonedUntilKey, PersistentDataType.LONG);
                if (GameClock.now() < poisonUntil) poisoned = true;
            }
        }
        if (poisoned) {
            status.append(" ").append(org.bukkit.ChatColor.DARK_GREEN).append("🤢");
        }
        // Freeze (Ice Tower, PDC key). The Ice Tower also natively applies SLOWNESS, so the snail is
        // suppressed while frozen to avoid showing both ❄ and 🐌 for the same effect.
        org.bukkit.NamespacedKey frozenKey = TDKeys.FROZEN_UNTIL;
        boolean isFrozen = false;
        if (mob.getPersistentDataContainer().has(frozenKey, PersistentDataType.LONG)) {
            long freezeEnd = mob.getPersistentDataContainer().get(frozenKey, PersistentDataType.LONG);
            if (GameClock.now() < freezeEnd) {
                status.append(" ").append(org.bukkit.ChatColor.AQUA).append("❄");
                isFrozen = true;
            }
        }
        // Slow (Prismarine, SLOWNESS effect) — only shown when the mob isn't already frozen.
        if (!isFrozen && mob.hasPotionEffect(org.bukkit.potion.PotionEffectType.SLOWNESS)) {
            status.append(" ").append(org.bukkit.ChatColor.BLUE).append("🐌");
        }
        // Vulnerable (Dripstone hazard tiles, +15% damage taken)
        org.bukkit.NamespacedKey vulnKey = TDKeys.VULNERABLE_UNTIL;
        if (mob.getPersistentDataContainer().has(vulnKey, PersistentDataType.LONG)) {
            long vulnUntil = mob.getPersistentDataContainer().get(vulnKey, PersistentDataType.LONG);
            if (GameClock.now() < vulnUntil) {
                status.append(" ").append(org.bukkit.ChatColor.LIGHT_PURPLE).append("💔");
            }
        }
        if (status.length() > 0) {
            bar.append(status);
        }

        // Invisible mobs (e.g. higher-tier Spiders) hide their own name, so an ArmorStand passenger
        // carries the visible health bar instead.
        org.bukkit.entity.ArmorStand nameHolder = null;
        for (org.bukkit.entity.Entity passenger : mob.getPassengers()) {
            if (passenger instanceof org.bukkit.entity.ArmorStand as) {
                nameHolder = as;
                break;
            }
        }
        if (nameHolder != null) {
            nameHolder.setCustomName(bar.toString());
            nameHolder.setCustomNameVisible(true);
            mob.setCustomNameVisible(false);
        } else {
            mob.setCustomName(bar.toString());
            mob.setCustomNameVisible(true);
        }
    }

    private void startMobTicker() {
        new BukkitRunnable() {
            private long tickCounter = 0;

            @Override
            public void run() {
                for (Match match : plugin.getGameManager().getActiveMatches()) {
                    Iterator<TDMob> iterator = match.getActiveMobs().iterator();
                    while (iterator.hasNext()) {
                        TDMob mob = iterator.next();
                        
                        if (mob.getEntity().isDead() || !mob.getEntity().isValid()) {
                            if (!mob.getShieldStands().isEmpty()) clearEvokerShield(mob); // despawn evoker shield ring
                            iterator.remove();
                            continue;
                        }

                        // Evoker: rotate its shield ring and resummon it on the 60s timer.
                        if (mob.getEntity().getType() == EntityType.EVOKER
                                && (mob.isShieldActive() || mob.getShieldRespawnAt() > 0)) {
                            tickEvokerShield(mob, tickCounter);
                        }

                        if (tickCounter % 5 == 0) {
                            updateHealthBar(mob.getEntity());
                        }

                        String mobArena = mob.getArena();

                        // Poison damage-over-time.
                        org.bukkit.NamespacedKey poisonedUntilKey = TDKeys.POISONED_UNTIL;
                        if (mob.getEntity().getPersistentDataContainer().has(poisonedUntilKey, org.bukkit.persistence.PersistentDataType.LONG)) {
                            long poisonUntil = mob.getEntity().getPersistentDataContainer().get(poisonedUntilKey, org.bukkit.persistence.PersistentDataType.LONG);
                            if (GameClock.now() < poisonUntil) {
                                if (tickCounter % 20 == 0) {
                                    double pdmg = mob.getEntity().getPersistentDataContainer().getOrDefault(
                                            TDKeys.POISON_DAMAGE,
                                            org.bukkit.persistence.PersistentDataType.DOUBLE, 1.0);
                                    mob.getEntity().damage(pdmg * Mastery.POISON.left(mob.getEntity()));
                                    mob.getEntity().getWorld().spawnParticle(org.bukkit.Particle.WITCH,
                                            mob.getEntity().getLocation().add(0, 0.5, 0), 6, 0.25, 0.4, 0.25, 0.0);
                                }
                            } else {
                                mob.getEntity().getPersistentDataContainer().remove(poisonedUntilKey);
                            }
                        }

                        // Witches heal nearby allied mobs every 30 seconds.
                        if (mob.getEntity() instanceof org.bukkit.entity.Witch witchHealer && tickCounter % 600 == 0) {
                            double healAmount = witchHeal(mob.getTier());
                            witchHealer.getWorld().spawnParticle(org.bukkit.Particle.HEART, witchHealer.getLocation().add(0, 2, 0), 3);
                            for (TDMob ally : match.getActiveMobs()) {
                                org.bukkit.entity.Mob allyEnt = ally.getEntity();
                                if (allyEnt == null || allyEnt.isDead() || !allyEnt.isValid()) continue;
                                if (allyEnt instanceof org.bukkit.entity.Witch) continue; // neither itself nor other witches
                                if (!ally.getArena().equals(mob.getArena())) continue;
                                if (allyEnt.getLocation().distanceSquared(witchHealer.getLocation()) >= 25.0) continue;
                                org.bukkit.attribute.AttributeInstance maxHpAttr = allyEnt.getAttribute(Attribute.MAX_HEALTH);
                                if (maxHpAttr == null) continue;
                                double maxHp = maxHpAttr.getValue();
                                double curHp = allyEnt.getHealth();
                                if (Double.isNaN(maxHp) || Double.isNaN(curHp)) continue;
                                allyEnt.setHealth(Math.max(0.0, Math.min(maxHp, curHp + healAmount)));
                                allyEnt.getWorld().spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, allyEnt.getLocation().add(0, 1, 0), 5);
                            }
                        }

                        // Warden (Siege Commander): a slow damage sponge that emits a 5-block aura
                        // buffing the movement speed and armor (damage resistance) of all smaller mobs
                        // around it, so the swarm rushes past towers unless players focus the Warden first.
                        if (mob.getEntity() instanceof org.bukkit.entity.Warden warden && tickCounter % 20 == 0) {
                            double auraRadius = 5.0;
                            warden.getWorld().spawnParticle(org.bukkit.Particle.SCULK_SOUL,
                                    warden.getLocation().add(0, 1.2, 0), 12, auraRadius * 0.5, 0.6, auraRadius * 0.5, 0.0);
                            for (TDMob ally : match.getActiveMobs()) {
                                org.bukkit.entity.Mob allyEnt = ally.getEntity();
                                if (allyEnt == null || allyEnt.isDead() || !allyEnt.isValid()) continue;
                                if (allyEnt.equals(warden)) continue;
                                if (allyEnt instanceof org.bukkit.entity.Warden) continue; // only buff smaller mobs
                                if (!ally.getArena().equals(mob.getArena())) continue;
                                if (allyEnt.getLocation().distanceSquared(warden.getLocation()) > auraRadius * auraRadius) continue;
                                // Refreshed each second (duration 40t > 20t interval) so the buff is
                                // continuous while in range and fades shortly after leaving the aura.
                                allyEnt.addPotionEffect(new org.bukkit.potion.PotionEffect(
                                        org.bukkit.potion.PotionEffectType.SPEED, 40, 1, true, false, true));
                                allyEnt.addPotionEffect(new org.bukkit.potion.PotionEffect(
                                        org.bukkit.potion.PotionEffectType.RESISTANCE, 40, 1, true, false, true));
                            }
                        }

                        // Giants periodically summon a Tier 1 Zombie
                        if (mob.getEntity().getType() == EntityType.GIANT && tickCounter % 100 == 0) {
                            final TDMob giantMob = mob;
                            final String giantArena = mobArena;
                            final Match currentMatch = match;
                            org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
                                org.bukkit.entity.Mob giantEntity = giantMob.getEntity();
                                if (!giantEntity.isDead() && giantEntity.isValid()) {
                                    summonZombieAt(currentMatch, giantMob, giantArena);
                                }
                            });
                        }

                        handleMobMovement(match, mob, iterator, tickCounter);
                    }
                }
                tickCounter++;
            }
        }.runTaskTimer(plugin, 0L, 1L); // Run every tick
    }

    /**
     * All TD mobs are driven by manual velocity overrides rather than vanilla AI pathfinding, which
     * keeps every mob moving smoothly along the track regardless of entity type. Any entity carrying
     * the {@code td_mob} persistent-data key is treated as velocity-driven.
     */
    private boolean isVelocityDriven(org.bukkit.entity.Mob entity, double heightOffset) {
        return entity.getPersistentDataContainer().has(
                TDKeys.MOB,
                org.bukkit.persistence.PersistentDataType.BYTE);
    }

    private void handleMobMovement(Match match, TDMob mob, Iterator<TDMob> iterator, long currentTick) {
        // Skip movement if mob was recently teleported by Chorus Tower
        if (mob.isTeleported()) {
            mob.getEntity().setVelocity(new org.bukkit.util.Vector(0, 0, 0));
            return;
        }

        String mobArena = mob.getArena();

        // Witches will otherwise periodically stop walking to drink potions — a hardcoded vanilla
        // mechanic that applies a heavy movement-speed penalty while the drink animation plays, which
        // stutters their velocity-driven travel. Cancel the drink state outright every tick (rather
        // than stripping the held potion after the fact) so they never enter the slowed use-state and
        // glide continuously along the track.
        if (mob.getEntity() instanceof org.bukkit.entity.Witch witch) {
            if (witch.isDrinkingPotion() || witch.getPotionUseTimeLeft() > 0) {
                witch.setPotionUseTimeLeft(0);
                witch.setDrinkingPotion(new org.bukkit.inventory.ItemStack(org.bukkit.Material.AIR));
            }
            org.bukkit.inventory.EntityEquipment eq = witch.getEquipment();
            if (eq != null) {
                org.bukkit.inventory.ItemStack mainHand = eq.getItemInMainHand();
                if (mainHand != null && mainHand.getType() == org.bukkit.Material.POTION) {
                    eq.setItemInMainHand(null);
                }
            }
            witch.setTarget(null);
        }

        // Zoglins (and Hoglins) are natively aggressive and keep re-acquiring player targets through
        // their brain even with goals stripped, which makes them lunge off-track and "break" their
        // movement. Continuously clear the target and brain memory so they stay velocity-driven.
        if (mob.getEntity() instanceof org.bukkit.entity.Zoglin
                || mob.getEntity() instanceof org.bukkit.entity.Hoglin) {
            mob.getEntity().setTarget(null);
            if (mob.getEntity() instanceof org.bukkit.entity.Mob aggro) {
                aggro.setAggressive(false);
            }
        }

        // Freeze status check (applied by Ice Towers)
        boolean isFrozen = false;
        org.bukkit.NamespacedKey freezeUntilKey = TDKeys.FROZEN_UNTIL;
        if (mob.getEntity().getPersistentDataContainer().has(freezeUntilKey, org.bukkit.persistence.PersistentDataType.LONG)) {
            long frozenUntil = mob.getEntity().getPersistentDataContainer().get(freezeUntilKey, org.bukkit.persistence.PersistentDataType.LONG);
            if (GameClock.now() < frozenUntil) {
                isFrozen = true;
            }
        }

        if (isFrozen) {
            // Stop pathfinding
            mob.getEntity().getPathfinder().stopPathfinding();
            // Zero out horizontal velocity, keep vertical velocity (Y) so gravity still works
            org.bukkit.util.Vector currentVel = mob.getEntity().getVelocity();
            mob.getEntity().setVelocity(new org.bukkit.util.Vector(0, currentVel.getY(), 0));

            // Spawn ice/snowflake particles periodically
            if (currentTick % 5 == 0) {
                mob.getEntity().getWorld().spawnParticle(
                    org.bukkit.Particle.SNOWFLAKE,
                    mob.getEntity().getLocation().add(0, 0.5, 0),
                    3, 0.2, 0.2, 0.2, 0.02
                );
            }
            
            // Bypass progression and target-setting
            if (mob.hasReachedFinalWaypoint()) {
                Location finalTarget = mob.getFinalOffsetWaypoint();
                if (finalTarget != null) {
                    // Attack logic: damage castle every 40 ticks
                    if (currentTick - mob.getLastAttackTick() >= 40) {
                        mob.setLastAttackTick(currentTick);
                        hitCastle(match, mobArena, 1, mob);
                        mob.getEntity().swingMainHand();
                        for (org.bukkit.entity.Player p : plugin.getGameManager().getTeam(match, mobArena)) {
                            p.playSound(mob.getEntity().getLocation(), org.bukkit.Sound.ENTITY_ZOMBIE_ATTACK_WOODEN_DOOR, 1.0f, 1.0f);
                        }
                    }
                }
            }
            return;
        }

        boolean isFreezeActive = plugin.getGameManager().isSpellActive(mobArena, "FREEZE");
        boolean isHasteActive = plugin.getGameManager().isSpellActive(mobArena, "HASTE_RUSH");
        boolean isSlowImmune = mob.getEntity().getPersistentDataContainer().has(
            TDKeys.SLOW_IMMUNE,
            org.bukkit.persistence.PersistentDataType.BYTE
        );

        double slowMult = 1.0;
        if (isFreezeActive && !isSlowImmune) {
            slowMult = 1 - (1 - plugin.getConfig().getDouble("spells.freeze.slow-multiplier", 0.7)) * Mastery.SLOW.left(mob.getEntity());
        }

        double hasteMult = 1.0;
        if (isHasteActive) {
            hasteMult = plugin.getConfig().getDouble("spells.haste-rush.speed-multiplier", 1.6);
        }

        String presetKey = mob.getEntity().getPersistentDataContainer().get(
            TDKeys.PRESET,
            org.bukkit.persistence.PersistentDataType.STRING
        );
        if (presetKey == null) presetKey = mob.getEntity().getType().name().toLowerCase();

        double heightOffset = plugin.getConfig().getDouble("mobs." + presetKey + ".height-offset", 0.0);

        // End of track: the mob reached the final waypoint (a node with no outgoing connections) —
        // the castle door. The mob stays alive and continuously sieges the castle on an attack
        // cooldown rather than despawning or draining health 20x/second.
        if (mob.hasReachedFinalWaypoint()) {
            // Armageddon Wither: never let its enormous hitbox camp the castle door (it blocks players
            // from hitting the other mobs gathered there). Instead, loop it back to the first waypoint
            // to march the track again, continuing to disable towers along the way.
            if (mob.getEntity().getPersistentDataContainer().has(
                    TDKeys.ARMAGEDDON_WITHER, org.bukkit.persistence.PersistentDataType.BYTE)) {
                TDWaypoint start = mob.getWaypointGraph().get("0");
                if (start != null && start.getLocation() != null) {
                    mob.getEntity().teleport(start.getLocation().clone().add(0, heightOffset, 0));
                    mob.resetToStart();
                }
                return;
            }

            // Fan out around the castle door: rather than every mob stacking on the exact final node,
            // each walks to its own random offset point near it (set at spawn), then settles to siege.
            Location fanTarget = mob.getFinalOffsetWaypoint();
            if (fanTarget != null && !mob.isSettledAtEnd()) {
                org.bukkit.entity.Mob physicalMover = mob.getEntity();
                if (mob.getEntity().getVehicle() instanceof org.bukkit.entity.Mob vMob) physicalMover = vMob;
                Location loc = physicalMover.getLocation();
                Location fanLoc = fanTarget.clone().add(0, heightOffset, 0);
                double fanDistSq = Math.pow(loc.getX() - fanLoc.getX(), 2) + Math.pow(loc.getZ() - fanLoc.getZ(), 2);
                // Settle-timeout safety net: a large/slow mob (Warden, Giant) that can't quite reach its
                // offset spot still settles after ~2s so it always begins sieging the castle.
                if (fanDistSq > 0.45 && mob.incrementEndFanTicks() < 40) {
                    double fanSpeed = speedNow(mob.getEntity());
                    if (isVelocityDriven(mob.getEntity(), heightOffset)) {
                        org.bukkit.util.Vector dir = fanLoc.clone().subtract(loc).toVector();
                        if (heightOffset <= 0.0) dir.setY(0);
                        if (dir.lengthSquared() > 1.0e-4) {
                            dir.normalize();
                            physicalMover.setRotation((float) Math.toDegrees(Math.atan2(-dir.getX(), dir.getZ())), 0f);
                            if (heightOffset > 0.0) physicalMover.setVelocity(dir.multiply(fanSpeed));
                            else physicalMover.setVelocity(dir.multiply(fanSpeed).setY(physicalMover.getVelocity().getY()));
                        }
                    } else {
                        mob.getEntity().getPathfinder().moveTo(fanLoc, 1.0);
                    }
                    return; // still spreading out — don't stop or siege yet
                }
                mob.setSettledAtEnd(true); // arrived at its fan-out spot
            }

            // Creepers are suicide bombers: they detonate once for their (larger) damage and are
            // consumed, instead of standing at the door.
            if (mob.getEntity().getType() == EntityType.CREEPER) {
                Location loc = mob.getEntity().getLocation();
                loc.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION, loc, 1);
                loc.getWorld().playSound(loc, org.bukkit.Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.0f);
                hitCastle(match, mobArena, getCastleDamage(mob.getEntity()), mob);

                org.bukkit.entity.Entity creeperVehicle = mob.getEntity().getVehicle();
                if (creeperVehicle != null) creeperVehicle.remove();
                for (org.bukkit.entity.Entity passenger : mob.getEntity().getPassengers()) {
                    if (passenger instanceof org.bukkit.entity.ArmorStand) passenger.remove();
                }
                // remove(), not setHealth(0)/damage(), so no death/reward event fires at the door.
                mob.getEntity().remove();
                iterator.remove();
                return;
            }

            // Stand still at the door, but let a mob that was knocked into the air come down again.
            org.bukkit.entity.Mob standing = mob.getEntity().getVehicle() instanceof org.bukkit.entity.Mob vehicleMob ? vehicleMob : mob.getEntity();
            double fall = standing.getVelocity().getY();
            if (!standing.hasGravity()) {
                double above = fanTarget == null ? 0 : standing.getLocation().getY() - fanTarget.getY() - heightOffset;
                fall = above > 0.1 ? -Math.min(0.3, above) : 0;
            }
            mob.getEntity().setVelocity(new org.bukkit.util.Vector(0, fall, 0));
            if (standing != mob.getEntity()) standing.setVelocity(new org.bukkit.util.Vector(0, fall, 0));

            // Attack the castle once every 1.5 seconds with a visual/audio cue.
            long now = GameClock.now();
            if (now - mob.getLastCastleAttackTime() >= 30L) {
                mob.setLastCastleAttackTime(now);
                hitCastle(match, mobArena, getCastleDamage(mob.getEntity()), mob);
                mob.getEntity().getWorld().playSound(mob.getEntity().getLocation(),
                        org.bukkit.Sound.ENTITY_ZOMBIE_ATTACK_WOODEN_DOOR, 1.0f, 0.8f);
                mob.getEntity().swingMainHand();
            }
            return;
        }

        // Vexes fly and would otherwise glide into/through the castle walls on the final leg, ending up
        // inside the castle where melee players can't hit them. So while a vex is heading toward the final
        // node (the castle door), let it keep advancing along the open path but stop it ~2 blocks short of
        // that node: once within 2 blocks (X/Z) of the door, treat it as arrived and let the siege logic
        // damage the castle from there. settledAtEnd is forced so it never fans out toward the door offset
        // (which is inside the walls). The bottom reach-check below skips vexes at the final node so it
        // can't auto-advance them past this stop point.
        if (mob.getEntity().getType() == EntityType.VEX && mob.getCurrentWaypointId() != null) {
            TDWaypoint headingTo = mob.getWaypointGraph().get(mob.getCurrentWaypointId());
            if (headingTo != null && headingTo.getNextIds().isEmpty() && headingTo.getLocation() != null) {
                Location finalLoc = headingTo.getLocation();
                Location vexLoc = mob.getEntity().getLocation();
                double dx = vexLoc.getX() - finalLoc.getX();
                double dz = vexLoc.getZ() - finalLoc.getZ();
                if (dx * dx + dz * dz <= 4.0) { // within ~2 blocks of the door
                    mob.setCurrentWaypointId(null); // hasReachedFinalWaypoint() is now true
                    mob.setSettledAtEnd(true);      // skip the fan-out toward the door
                    mob.getEntity().setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                    return;
                }
            }
        }

        Location target = mob.getNextWaypoint();
        if (target == null) {
            // Backup in case waypoints were empty
            iterator.remove();
            return;
        }

        Location targetLoc = target.clone().add(0, heightOffset, 0);

        if (isVelocityDriven(mob.getEntity(), heightOffset)) {
            // Velocity-based movement: Brain AI mobs, velocity-only mobs, mounted mobs, and flying mobs
            // For mounted Creepers (T3/T4), drive the vehicle entity so it carries the passenger
            org.bukkit.entity.Mob physicalMover = mob.getEntity();
            if (mob.getEntity().getVehicle() instanceof org.bukkit.entity.Mob vehicleMob) physicalMover = vehicleMob;
            Location loc = physicalMover.getLocation();
            org.bukkit.util.Vector dir = targetLoc.clone().subtract(loc).toVector();
            double distanceSq = dir.lengthSquared();

            // slowMult and hasteMult are the Freeze and Haste Rush spells; 1 when they are not active.
            double speed = speedNow(mob.getEntity()) * slowMult * hasteMult;
            if (mob.getEntity().getPersistentDataContainer().has(TDKeys.ARMAGEDDON_WITHER, PersistentDataType.BYTE)) {
                // The Withers get a little faster every minute, up to twice as fast.
                speed *= Math.min(2, 1 + plugin.getConfig().getDouble("game.armageddon-wither-speedup-percent") / 100 * match.getArmageddonMinutes());
            }

            speed = Math.min(speed, Math.max(0.3, Math.sqrt(distanceSq))); // the fastest ones would fly past the waypoint

            if (distanceSq > 0.01) {
                if (heightOffset <= 0.0) dir.setY(0);
                if (dir.lengthSquared() < 1.0e-8) dir.setZ(1.0e-4); // exactly above the waypoint: any direction will do
                dir.normalize();

                // Update rotation smoothly
                float yaw = (float) Math.toDegrees(Math.atan2(-dir.getX(), dir.getZ()));
                float pitch = heightOffset > 0.0 ? (float) Math.toDegrees(Math.atan2(-dir.getY(), Math.sqrt(dir.getX()*dir.getX() + dir.getZ()*dir.getZ()))) : 0.0f;
                physicalMover.setRotation(yaw, pitch);

                // Move towards target
                if (heightOffset > 0.0) {
                    physicalMover.setVelocity(dir.multiply(speed));
                } else {
                    physicalMover.setVelocity(dir.multiply(speed).setY(physicalMover.getVelocity().getY()));
                }
            }
        } else {
            double pathfinderSpeed = 1.0;
            if (isFreezeActive && !isSlowImmune) {
                pathfinderSpeed = pathfinderSpeed * slowMult;
                if (currentTick % 20 == 0) {
                    mob.getEntity().addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.SLOWNESS, 40, 2, false, false, true));
                }
            }
            if (isHasteActive) {
                pathfinderSpeed = pathfinderSpeed * hasteMult;
                if (currentTick % 20 == 0) {
                    mob.getEntity().addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.SPEED, 40, 0, false, false, true));
                }
            }

            // Re-calculate pathing only when target waypoint ID changes or periodically (every 5 ticks / 250ms)
            String currentWpId = mob.getCurrentWaypointId();
            if (currentWpId == null || !currentWpId.equals(mob.getLastPathfindWaypointId()) || currentTick % 5 == 0) {
                mob.getEntity().getPathfinder().moveTo(targetLoc, pathfinderSpeed);
                mob.setLastPathfindWaypointId(currentWpId);
            }


        }

        // Check if they are close enough to the waypoint to target the next one. Use only the X/Z
        // plane: flying and tall mobs sit at a different Y than the node, so a 3D distance would
        // never collapse and they'd get stuck. A generous radius keeps fast mobs from overshooting
        // the node in a single tick.
        Location mobLoc = mob.getEntity().getLocation();
        double reachDistSq = Math.pow(mobLoc.getX() - targetLoc.getX(), 2)
                + Math.pow(mobLoc.getZ() - targetLoc.getZ(), 2);
        double reachThreshold = isVelocityDriven(mob.getEntity(), heightOffset) ? 0.5 : 0.25;
        // At the final node, use a much larger acceptance radius. Tall/large mobs (Warden, Giant) can be
        // physically blocked by the castle structure from getting within ~0.7 blocks of the end node, so
        // they'd stall just short and never trigger the castle siege. A 2.5-block radius lets them reach
        // "final" reliably and start attacking.
        // Vexes are excluded: the vex block above stops them ~2 blocks short of the final node, so we
        // must not let this larger acceptance radius auto-advance them to "final" (and into the
        // inside-the-walls fan-out) at 2.5 blocks before that stop fires.
        String curWp = mob.getCurrentWaypointId();
        if (curWp != null && mob.getEntity().getType() != EntityType.VEX) {
            TDWaypoint curNode = mob.getWaypointGraph().get(curWp);
            if (curNode != null && curNode.getNextIds().isEmpty()) {
                reachThreshold = 6.25; // (2.5 blocks)^2
            }
        }
        if (reachDistSq < reachThreshold) {
            mob.advanceToNextWaypoint();
        }
    }

    /**
     * Castle damage a mob deals when it reaches the end of the track. Creepers use their configured
     * (larger) explosion damage; otherwise the value stored at spawn from the profile, defaulting to 1.
     */
    private double getCastleDamage(Mob entity) {
        org.bukkit.NamespacedKey key = TDKeys.CASTLE_DAMAGE;
        return entity.getPersistentDataContainer().getOrDefault(key, org.bukkit.persistence.PersistentDataType.DOUBLE, 1.0);
    }

    public void cleanup(Match match) {
        for (TDMob mob : match.getActiveMobs()) {
            // Remove any health-bar ArmorStand passenger (invisible mobs) so none are left floating.
            for (org.bukkit.entity.Entity passenger : mob.getEntity().getPassengers()) {
                if (passenger instanceof org.bukkit.entity.ArmorStand) {
                    passenger.remove();
                }
            }
            clearEvokerShield(mob);
            if (mob.getEntity().getVehicle() != null) mob.getEntity().getVehicle().remove();
            mob.getEntity().remove();
        }
        match.getActiveMobs().clear();
    }

    public void cleanup() {
        for (Match match : plugin.getGameManager().getActiveMatches()) {
            cleanup(match);
        }
    }

    public List<TDMob> getActiveMobs(Match match) {
        return match.getActiveMobs();
    }

    /**
     * Returns a combined list of all active mobs across all currently active matches.
     * Note: Modifications to this returned list (like .add() or .remove()) will NOT 
     * affect the underlying Match state. Use addActiveMob or removeActiveMob instead.
     */
    public List<TDMob> getActiveMobs() {
        List<TDMob> allMobs = new ArrayList<>();
        for (Match match : plugin.getGameManager().getActiveMatches()) {
            allMobs.addAll(match.getActiveMobs());
        }
        return allMobs;
    }

    /**
     * Removes a TDMob from whichever Match it currently belongs to.
     */
    public boolean removeActiveMob(TDMob mob) {
        for (Match match : plugin.getGameManager().getActiveMatches()) {
            if (match.getActiveMobs().remove(mob)) return true;
        }
        return false;
    }

    /**
     * Re-adds a TDMob to the Match corresponding to its current world.
     */
    public void addActiveMob(TDMob mob) {
        if (mob.getEntity() == null) return;
        org.bukkit.World world = mob.getEntity().getWorld();
        for (Match match : plugin.getGameManager().getActiveMatches()) {
            if (match.getWorld().equals(world)) {
                if (!match.getActiveMobs().contains(mob)) {
                    match.getActiveMobs().add(mob);
                }
                return;
            }
        }
    }

    // --- GUI & Queue System ---

    /** A single queued mob preserving its exact tier. */
    private record QueuedSpawn(String chain, int tier) {}

    /** Full queue view for a player: chain -> (tier -> count). Lazily created. */
    public Map<String, Map<Integer, Integer>> getQueueByTier(UUID uuid) {
        return playerQueues.computeIfAbsent(uuid, k -> new LinkedHashMap<>());
    }

    /** Total queued count for a chain, summed across all tiers. */
    public int getQueueTotal(UUID uuid, String chain) {
        Map<Integer, Integer> tiers = getQueueByTier(uuid).get(chain.toLowerCase());
        if (tiers == null) return 0;
        int total = 0;
        for (int c : tiers.values()) total += c;
        return total;
    }

    /** Queues one mob of the given chain at the exact tier selected. */
    public void addToQueue(UUID uuid, String chain, int tier) {
        Map<Integer, Integer> tiers = getQueueByTier(uuid)
                .computeIfAbsent(chain.toLowerCase(), k -> new java.util.TreeMap<>());
        tiers.merge(tier, 1, Integer::sum);
    }

    /**
     * Removes one queued mob of the chain (highest tier first) and returns the tier removed,
     * or -1 if the chain had nothing queued.
     */
    public int removeOneFromQueue(UUID uuid, String chain) {
        Map<Integer, Integer> tiers = getQueueByTier(uuid).get(chain.toLowerCase());
        if (tiers == null || tiers.isEmpty()) return -1;
        int topTier = java.util.Collections.max(tiers.keySet());
        int count = tiers.getOrDefault(topTier, 0);
        if (count <= 1) {
            tiers.remove(topTier);
        } else {
            tiers.put(topTier, count - 1);
        }
        return topTier;
    }

    /**
     * Removes one queued mob of the chain at the exact tier given. Returns true if one was removed,
     * false if none of that tier were queued.
     */
    public boolean removeFromQueue(UUID uuid, String chain, int tier) {
        Map<Integer, Integer> tiers = getQueueByTier(uuid).get(chain.toLowerCase());
        if (tiers == null) return false;
        int count = tiers.getOrDefault(tier, 0);
        if (count <= 0) return false;
        if (count <= 1) {
            tiers.remove(tier);
        } else {
            tiers.put(tier, count - 1);
        }
        return true;
    }

    /** Legacy overloads kept for any existing callers; default to tier 1. */
    public void addToQueue(UUID uuid, PresetMobType type) {
        addToQueue(uuid, type.name().toLowerCase(), 1);
    }

    /** Legacy overload kept for any existing callers. */
    public void removeFromQueue(UUID uuid, PresetMobType type) {
        removeOneFromQueue(uuid, type.name().toLowerCase());
    }

    public void clearQueue(UUID uuid) {
        getQueueByTier(uuid).clear();
    }

    public void clearAllQueues() {
        playerQueues.clear();
    }

    /** What express delivery costs on top of the price of everything in the queue. */
    public int getExpressCost(UUID uuid) {
        double cost = 0;
        for (Map.Entry<String, Map<Integer, Integer>> chain : getQueueByTier(uuid).entrySet()) {
            for (Map.Entry<Integer, Integer> tier : chain.getValue().entrySet()) {
                MobStateProfile profile = upgradeRegistry.getProfile(chain.getKey(), tier.getKey());
                if (profile != null) cost += (int) profile.getPrice() * tier.getValue();
            }
        }
        return (int) Math.ceil(cost * plugin.getConfig().getDouble("economy.express-delivery-percent") / 100);
    }

    /** Sends everything in the player's queue: one mob a second, or all at once with express delivery. */
    public void sendQueue(UUID uuid, boolean express) {
        Map<String, Map<Integer, Integer>> queue = playerQueues.get(uuid);
        if (queue == null || queue.isEmpty()) return;

        // Build-phase grace: no mobs may be sent until the match clock starts (towers can still be placed).
        com.pauljang.towerDefense.core.Match graceMatch = plugin.getGameManager().getPlayerMatch(uuid);
        if (graceMatch != null && graceMatch.isInGracePeriod()) return;

        // Flatten the queue into a spawn list preserving each mob's exact tier.
        List<QueuedSpawn> spawnList = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, Integer>> chainEntry : queue.entrySet()) {
            for (Map.Entry<Integer, Integer> tierEntry : chainEntry.getValue().entrySet()) {
                for (int i = 0; i < tierEntry.getValue(); i++) {
                    spawnList.add(new QueuedSpawn(chainEntry.getKey(), tierEntry.getKey()));
                }
            }
        }

        if (spawnList.isEmpty()) return;

        // Credit the sender with the mobs they're about to deploy (end-of-game stats).
        plugin.getGameManager().recordMobSpawned(uuid, spawnList.size());

        // Determine opponent's arena
        String playerArena = plugin.getGameManager().getPlayerArena(uuid);
        String targetArena = playerArena.equals("1") ? "2" : "1";
        Match match = plugin.getGameManager().getPlayerMatch(uuid);
        if (match == null) return;

        List<Map<String, Object>> sent = new ArrayList<>();
        queue.forEach((chain, tiers) -> tiers.forEach((tier, count) -> {
            if (count > 0) sent.add(Map.of("mob", chain, "tier", tier, "count", count));
        }));
        plugin.getGameManager().logPlayerAction(uuid, "mob_send", "target_arena", targetArena, "mobs", sent, "express", express);

        // Without express delivery, the mobs come 20 ticks (1 second) apart
        new BukkitRunnable() {
            int index = 0;

            @Override
            public void run() {
                do {
                    if (index >= spawnList.size() || match.getCurrentState() != com.pauljang.towerDefense.core.GameState.ACTIVE) {
                        cancel();
                        return;
                    }
                    QueuedSpawn qs = spawnList.get(index);
                    spawnMobByChain(match, targetArena, qs.chain(), qs.tier(), uuid);
                    match.getLastMobsTick().put(targetArena, GameClock.now());
                    index++;
                } while (express);
            }
        }.runTaskTimer(plugin, 0L, 20L);

        // Reset the player's queue after spawning
        clearQueue(uuid);
    }

    public void openMobSpawnerGUI(Player player) {
        // Single player has no opponent lane to send mobs to, so the spawner GUI is disabled entirely.
        com.pauljang.towerDefense.core.Match playerMatch = plugin.getGameManager().getPlayerMatch(player.getUniqueId());
        if (playerMatch != null && playerMatch.getMapData().isSinglePlayer()) {
            return;
        }

        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.MOB_SPAWNER);
        org.bukkit.inventory.Inventory gui = org.bukkit.Bukkit.createInventory(holder, 54, ChatColor.DARK_RED + "TD Mob Spawner");
        holder.setInventory(gui);
        Map<String, Map<Integer, Integer>> queue = getQueueByTier(player.getUniqueId());

        // Border: top row, bottom row, left and right columns
        org.bukkit.inventory.ItemStack border = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        org.bukkit.inventory.ItemStack filler = createGUIItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 54; i++) {
            if (i < 9 || i >= 45 || i % 9 == 0 || i % 9 == 8) {
                gui.setItem(i, border);
            } else {
                gui.setItem(i, filler);
            }
        }

        // Header (slot 4): title + the player's current sort mode.
        SortMode sortMode = getSpawnerSort(player.getUniqueId());
        gui.setItem(4, createGUIItem(Material.WITHER_SKELETON_SKULL,
                ChatColor.RED + "" + ChatColor.BOLD + "Mob Spawner",
                ChatColor.GRAY + "Queue mobs to send down your opponent's lane.",
                "",
                ChatColor.GRAY + "Sorted by: " + ChatColor.YELLOW + sortModeLabel(sortMode)));

        // Place all selectable mob chains in the player's chosen order (standalone Endermite excluded).
        List<String> chains = getSortedGuiChains(player.getUniqueId());
        for (int i = 0; i < MOB_SLOTS.length && i < chains.size(); i++) {
            String chain = chains.get(i);
            int queuedCount = getQueueTotal(player.getUniqueId(), chain);
            gui.setItem(MOB_SLOTS[i], createChainGUIItem(player, chain, queuedCount));
        }

        // Compute total queue cost, total XP payout, and a per-tier breakdown for the Send Wave lore
        int totalCost = 0;
        int totalXpPayout = 0;
        List<String> queuedMobLines = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, Integer>> chainEntry : queue.entrySet()) {
            for (Map.Entry<Integer, Integer> tierEntry : chainEntry.getValue().entrySet()) {
                int count = tierEntry.getValue();
                if (count <= 0) continue;
                int tier = tierEntry.getKey();
                MobStateProfile profile = upgradeRegistry.getProfile(chainEntry.getKey(), tier);
                if (profile == null) continue;
                totalCost += (int) profile.getPrice() * count;
                totalXpPayout += plugin.getGameManager().expEarned(profile.getExpReward()) * count;
                queuedMobLines.add(ChatColor.DARK_GRAY + "- " + ChatColor.YELLOW + "x" + count + " "
                        + ChatColor.WHITE + getChainDisplayName(chainEntry.getKey())
                        + ChatColor.GRAY + " (Lvl " + tier + ")");
            }
        }

        // Build the Send Wave lore: description, cost, the queued-mob breakdown, and total XP payout
        List<String> sendWaveLore = new ArrayList<>();
        sendWaveLore.add(ChatColor.GRAY + "Spawn all queued mobs on the opponent's track.");
        sendWaveLore.add(ChatColor.GOLD + "Total Cost: " + ChatColor.YELLOW + totalCost + " Gold");
        sendWaveLore.add("");
        if (queuedMobLines.isEmpty()) {
            sendWaveLore.add(ChatColor.GRAY + "Queued Mobs: " + ChatColor.DARK_GRAY + "(none)");
        } else {
            sendWaveLore.add(ChatColor.GRAY + "Queued Mobs:");
            sendWaveLore.addAll(queuedMobLines);
            sendWaveLore.add("");
            sendWaveLore.add(ChatColor.GREEN + "Total Payout: " + ChatColor.DARK_GREEN + "+" + totalXpPayout + " XP");
        }

        // Sort buttons (row 4): reorder the grid by value ratios; click the active one again to reset.
        gui.setItem(38, createSortButton(Material.IRON_INGOT, "Gold / HP",
                "Cheapest HP per gold first.", sortMode == SortMode.GOLD_HP));
        gui.setItem(40, createSortButton(Material.EXPERIENCE_BOTTLE, "Gold / XP",
                "Least XP given to the enemy per gold.", sortMode == SortMode.GOLD_XP));
        gui.setItem(42, createSortButton(Material.SUGAR, "Gold / Speed",
                "Cheapest speed per gold first.", sortMode == SortMode.GOLD_SPEED));

        // Action buttons (bottom row).
        gui.setItem(47, createGUIItem(Material.RED_WOOL,
                ChatColor.RED + "" + ChatColor.BOLD + "Clear Queue",
                ChatColor.GRAY + "Dequeue all mobs and refund Gold."));
        gui.setItem(49, createGUIItem(Material.LIME_WOOL,
                ChatColor.GREEN + "" + ChatColor.BOLD + "Send Wave",
                sendWaveLore.toArray(new String[0])));
        gui.setItem(50, createGUIItem(Material.CHEST_MINECART,
                ChatColor.AQUA + "" + ChatColor.BOLD + "Express Delivery",
                ChatColor.GRAY + "Sends your whole queue at once.",
                ChatColor.GOLD + "Extra Cost: " + ChatColor.YELLOW + getExpressCost(player.getUniqueId()) + " Gold"
                        + ChatColor.GRAY + " (" + plugin.getConfig().getInt("economy.express-delivery-percent") + "% of the queue)"));
        gui.setItem(51, createGUIItem(Material.NETHER_STAR,
                ChatColor.GOLD + "" + ChatColor.BOLD + "Player Upgrades",
                ChatColor.GRAY + "Open weapons & upgrades screen."));

        player.openInventory(gui);
    }

    private org.bukkit.inventory.ItemStack createSortButton(Material mat, String name, String desc, boolean active) {
        java.util.List<String> lore = new java.util.ArrayList<>();
        lore.add(ChatColor.GRAY + desc);
        lore.add("");
        lore.add(active ? ChatColor.GREEN + "" + ChatColor.BOLD + "ACTIVE — click to reset"
                        : ChatColor.YELLOW + "Click to sort by this");
        org.bukkit.inventory.ItemStack item = createGUIItem(mat,
                (active ? ChatColor.GREEN : ChatColor.WHITE) + "" + ChatColor.BOLD + "Sort: " + name,
                lore.toArray(new String[0]));
        if (active) {
            org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                meta.addEnchant(org.bukkit.enchantments.Enchantment.UNBREAKING, 1, true);
                meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ENCHANTS);
                item.setItemMeta(meta);
            }
        }
        return item;
    }

    /**
     * One line about what a mob does at this tier, for both mob menus. The simulation's bots read these lines
     * too (works_on in simulation/tdsim/strategies.py), so change them together.
     */
    private String describe(String chain, int tier) {
        return switch (chain.toLowerCase().replace('_', ' ')) {
            case "zombie" -> "Cheap mob with no special ability.";
            case "spider" -> tier >= 4 ? "Invisible: only Fire Towers can target it." : "Fast mob that can't be poisoned.";
            case "skeleton" -> tier >= 4 ? "Strong mob that can't be set on fire." : "Average mob with no special ability.";
            case "creeper" -> tier == 1 ? "Explodes at the castle for heavy damage."
                    : tier < 5 ? "Explodes at the castle and slowly heals itself."
                    : "Explodes at the castle. Its death knocks out nearby towers.";
            case "silverfish" -> "Small mob that Archer, Poison and Ice Towers can't hurt.";
            case "blaze" -> "Flies and can't be set on fire.";
            case "zombie pigman" -> "Tougher zombie that can't be set on fire.";
            case "witch" -> "Heals nearby mobs by " + witchHeal(tier) + " HP every 30 seconds.";
            case "slime" -> "Shrinks and keeps going twice before it dies.";
            case "giant" -> "Summons zombies and slowly heals itself.";
            case "warden" -> "Makes nearby mobs faster and tougher.";
            case "ravager" -> "Heavy mob that can't be slowed or frozen.";
            case "hoglin" -> tier >= 5 ? "Strong mob that can't be set on fire." : "Strong mob with no special ability.";
            case "enderman" -> "Has a 30% chance to dodge each attack.";
            case "endermite" -> "Small mob that can't be teleported.";
            case "breeze" -> "Flies. Deflects all shots from Archer and Turret Towers and bows.";
            case "evoker" -> "Has a shield that must be broken first.";
            case "vex" -> "Flies. Splits in two when slowed, frozen or teleported.";
            default -> "";
        };
    }

    private org.bukkit.inventory.ItemStack createChainGUIItem(Player player, String chain, int queuedCount) {
        int tier = plugin.getGameManager().getMobTier(player.getUniqueId(), chain);
        MobStateProfile profile = upgradeRegistry.getProfile(chain, tier);

        org.bukkit.Material mat = getChainMaterial(chain);
        int stackAmt = Math.max(1, Math.min(queuedCount, 64));
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(mat, stackAmt);
        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;

        String displayName = getChainDisplayName(chain);
        ChatColor nameColor = getTierColor(tier);
        meta.setDisplayName(nameColor + displayName + ChatColor.GRAY + " [Tier " + tier + "]");

        List<String> lore = new ArrayList<>();
        if (profile != null) {
            lore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + (int) profile.getPrice() + " Gold/mob");
            lore.add(ChatColor.GOLD + "EXP Payout: " + ChatColor.LIGHT_PURPLE + plugin.getGameManager().expEarned(profile.getExpReward()) + " XP");
            lore.add("");
            lore.add(ChatColor.DARK_GRAY + "HP: " + ChatColor.WHITE + (int) profile.getHp()
                    + "  Dmg: " + ChatColor.WHITE + Math.round(profile.getDamage() * mobDamageMultiplier() * 100) / 100.0);
            lore.add(ChatColor.DARK_GRAY + "Speed: " + ChatColor.WHITE
                    + String.format("%.1f", getSpeed(profile)) + " Blocks/sec");
            if (!profile.getImmunities().isEmpty()) {
                lore.add(ChatColor.AQUA + "Immune: " + String.join(", ", profile.getImmunities()));
            }
            lore.add(ChatColor.LIGHT_PURPLE + describe(chain, tier));
        }
        Mastery buff = Mastery.of(chain);
        if (buff != null) {
            lore.add(plugin.getGameManager().isMastered(player.getUniqueId(), chain)
                    ? ChatColor.GREEN + "Mastered: your mobs " + buff.describe(1)
                    : ChatColor.DARK_AQUA + "Unlock all tiers: your mobs " + buff.describe(1));
        }
        lore.add("");
        if (queuedCount > 0) {
            lore.add(ChatColor.GREEN + "Queued: " + ChatColor.YELLOW + queuedCount);
        }
        lore.add(ChatColor.GREEN + "Click " + ChatColor.GRAY + "→ choose tier (queue & dequeue inside)");

        meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    /** Health a Witch of this tier gives each mob near it. */
    private static int witchHeal(int tier) {
        return switch (tier) {
            case 2 -> 10;
            case 3 -> 20;
            case 4 -> 35;
            case 5 -> 50;
            default -> 5;
        };
    }

    private ChatColor getTierColor(int tier) {
        return switch (tier) {
            case 1 -> ChatColor.GRAY;
            case 2 -> ChatColor.GREEN;
            case 3 -> ChatColor.AQUA;
            case 4 -> ChatColor.LIGHT_PURPLE;
            case 5 -> ChatColor.GOLD;
            default -> ChatColor.WHITE;
        };
    }

    /** XP cost to unlock each tier, rounded to 10. Tier 1 is always free. High tiers are intentionally expensive. */
    public static int getTierUnlockCost(int tier) {
        int base = switch (tier) {
            case 2 -> 300;
            case 3 -> 800;
            case 4 -> 1800;
            case 5 -> 3600;
            default -> 0;
        };
        double multiplier = org.bukkit.plugin.java.JavaPlugin.getPlugin(TowerDefense.class).getConfig()
                .getDouble("economy.mob-unlock-cost-multiplier", 1.0);
        return (int) (Math.round(base * multiplier / 10.0) * 10);
    }

    public void openMobTierGUI(Player player, String chain) {
        String displayName = getChainDisplayName(chain);
        // Carry the canonical chain key on the holder so the click handler no longer has to
        // reverse it from the localized display name in the title.
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.MOB_TIER, chain);
        org.bukkit.inventory.Inventory gui = org.bukkit.Bukkit.createInventory(holder, 27,
                ChatColor.DARK_PURPLE + "Mob Tier: " + displayName);
        holder.setInventory(gui);

        org.bukkit.inventory.ItemStack border = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        org.bukkit.inventory.ItemStack filler = createGUIItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            if (i < 9 || i >= 18 || i % 9 == 0 || i % 9 == 8) {
                gui.setItem(i, border);
            } else {
                gui.setItem(i, filler);
            }
        }

        int currentTier = plugin.getGameManager().getMobTier(player.getUniqueId(), chain);
        Map<Integer, MobStateProfile> allTiers = upgradeRegistry.getAllTiers(chain);

        // Tiers at slots 10–14 (up to 5 tiers)
        for (int t = 1; t <= 5; t++) {
            MobStateProfile profile = allTiers.get(t);
            if (profile == null) continue;
            boolean unlocked = plugin.getGameManager().isTierUnlocked(player.getUniqueId(), chain, t);
            gui.setItem(9 + t, createTierItem(profile, t == currentTier, unlocked));
        }

        Mastery buff = Mastery.of(chain);
        if (buff != null) {
            boolean mastered = plugin.getGameManager().isMastered(player.getUniqueId(), chain);
            List<String> lore = new ArrayList<>();
            lore.add(mastered ? ChatColor.GREEN + "Mastered! All mobs you send" : ChatColor.GRAY + "Unlock all 5 tiers, and all mobs you send");
            lore.add((mastered ? ChatColor.GREEN : ChatColor.GRAY) + buff.describe(1) + ".");
            lore.add("");
            lore.add(ChatColor.GOLD + "All your mastery buffs:");
            int before = lore.size();
            for (Mastery m : Mastery.values()) {
                int times = m.count(player.getUniqueId());
                if (times > 0) lore.add(ChatColor.GRAY + "- Your mobs " + m.describe(times));
            }
            if (lore.size() == before) lore.add(ChatColor.GRAY + "- none yet");
            gui.setItem(16, createGUIItem(mastered ? Material.ENCHANTED_BOOK : Material.BOOK,
                    ChatColor.GOLD + "" + ChatColor.BOLD + displayName + " Mastery", lore.toArray(new String[0])));
        }

        // Back button at slot 22
        gui.setItem(22, createGUIItem(Material.ARROW,
                ChatColor.GRAY + "← Back",
                ChatColor.GRAY + "Return to the mob spawner."));

        player.openInventory(gui);
    }

    private org.bukkit.inventory.ItemStack createTierItem(MobStateProfile profile, boolean isSelected, boolean isUnlocked) {
        int tier = profile.getTier();
        ChatColor color = getTierColor(tier);
        org.bukkit.Material mat = isUnlocked ? getChainMaterial(profile.getUpgradeChain()) : org.bukkit.Material.BARRIER;
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(mat);
        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;

        String selectedTag = isSelected ? ChatColor.YELLOW + " ★ SELECTED" : "";
        String lockedTag = !isUnlocked ? ChatColor.RED + " 🔒 LOCKED" : "";
        meta.setDisplayName(color + "Tier " + tier + ": " + profile.getEntityType().name() + selectedTag + lockedTag);

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.LIGHT_PURPLE + describe(profile.getUpgradeChain(), tier));
        lore.add("");
        if (!isUnlocked) {
            lore.add(ChatColor.RED + "Unlock Cost: " + ChatColor.YELLOW + getTierUnlockCost(tier) + " EXP");
            lore.add("");
        }
        lore.add(ChatColor.GOLD + "Cost: " + ChatColor.YELLOW + (int) profile.getPrice() + " Gold");
        lore.add("");

        // Raw static stats from the profile (no cross-tier comparisons).
        lore.add(ChatColor.RED + "HP: " + ChatColor.WHITE + (int) profile.getHp());
        lore.add(ChatColor.DARK_RED + "Damage: " + ChatColor.WHITE + Math.round(profile.getDamage() * mobDamageMultiplier() * 100) / 100.0);
        lore.add(ChatColor.GREEN + "Speed: " + ChatColor.WHITE
                + String.format("%.1f", getSpeed(profile)) + " Blocks/sec");
        lore.add(ChatColor.LIGHT_PURPLE + "EXP Payout: " + ChatColor.WHITE + plugin.getGameManager().expEarned(profile.getExpReward()));
        lore.add("");

        boolean hasTraits = !profile.getImmunities().isEmpty() || profile.getMountType() != null
                || profile.getEquipment() != null;
        if (hasTraits) {
            if (!profile.getImmunities().isEmpty()) {
                lore.add(ChatColor.AQUA + "Immune: " + String.join(", ", profile.getImmunities()));
            }
            if (profile.getMountType() != null) {
                lore.add(ChatColor.YELLOW + "Mount: " + profile.getMountType().name());
            }
            if (profile.getEquipment() != null) {
                lore.add(ChatColor.YELLOW + "Equipment: " + profile.getEquipment().name());
            }
            lore.add("");
        }

        if (isUnlocked) {
            lore.add(ChatColor.GREEN + "Left-Click " + ChatColor.GRAY + "→ queue 1 at this tier");
            lore.add(ChatColor.GREEN + "Shift+Left " + ChatColor.GRAY + "→ queue 5 at this tier");
            lore.add(ChatColor.RED + "Right-Click " + ChatColor.GRAY + "→ dequeue 1 at this tier");
            lore.add(ChatColor.RED + "Shift+Right " + ChatColor.GRAY + "→ dequeue 5 at this tier");
        } else {
            lore.add(ChatColor.YELLOW + "Left-Click " + ChatColor.GRAY + "→ spend EXP to unlock");
        }

        meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private org.bukkit.inventory.ItemStack createGUIItem(Material material, String name, String... lore) {
        org.bukkit.inventory.ItemStack item = new org.bukkit.inventory.ItemStack(material);
        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            meta.setLore(java.util.Arrays.asList(lore));
            item.setItemMeta(meta);
        }
        return item;
    }

    private double mobDamageMultiplier() {
        return plugin.getConfig().getDouble("combat.mob-damage-multiplier", 1.0);
    }

    private void hitCastle(Match match, String arena, double damage, TDMob mob) {
        int whole = match.wholeCastleDamage(arena, damage * mobDamageMultiplier());
        if (whole > 0) plugin.getGameManager().damageCastle(match, arena, whole, presetOf(mob));
    }

    private static String presetOf(TDMob mob) {
        return mob.getEntity().getPersistentDataContainer().get(TDKeys.PRESET, PersistentDataType.STRING);
    }
}
