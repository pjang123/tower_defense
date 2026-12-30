package com.pauljang.towerDefense.listeners;

import com.pauljang.towerDefense.core.GameClock;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.TDKeys;
import com.pauljang.towerDefense.ui.TDMenuHolder;
import com.pauljang.towerDefense.ui.TDMenuHolder.MenuType;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityCombustByBlockEvent;
import org.bukkit.event.entity.EntityCombustByEntityEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;

public class MobListener implements Listener {

    private final TowerDefense plugin;

    public MobListener(TowerDefense plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason reason = event.getSpawnReason();
        String worldName = event.getEntity().getWorld().getName();
        
        // Disable natural/unwanted mob spawning in game and lobby worlds
        if (worldName.equals("game_world") || worldName.equals("lobby_world")) {
            if (reason != org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM) {
                event.setCancelled(true);
                return;
            }
        }

        Entity entity = event.getEntity();
        if (entity instanceof org.bukkit.entity.Ageable ageable) {
            ageable.setAdult();
        }
        if (entity instanceof org.bukkit.entity.Zombie zombie) {
            zombie.setBaby(false);
        }
        if (entity instanceof org.bukkit.entity.Piglin piglin) {
            piglin.setBaby(false);
        }
    }

    /**
     * Blocks players from swapping/taking the shield held by an evoker's shield-ring armor stands.
     * Without this, a player could right-click a stand and walk off with (or lose) items.
     */
    @EventHandler(ignoreCancelled = true)
    public void onArmorStandManipulate(org.bukkit.event.player.PlayerArmorStandManipulateEvent event) {
        if (event.getRightClicked().getPersistentDataContainer()
                .has(TDKeys.EVOKER_SHIELD, PersistentDataType.BYTE)) {
            event.setCancelled(true);
        }
    }

    /** Blocks any other right-click interaction with the evoker shield stands. */
    @EventHandler(ignoreCancelled = true)
    public void onInteractShieldStand(org.bukkit.event.player.PlayerInteractAtEntityEvent event) {
        if (event.getRightClicked().getPersistentDataContainer()
                .has(TDKeys.EVOKER_SHIELD, PersistentDataType.BYTE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onMobBurn(EntityCombustEvent event) {
        Entity entity = event.getEntity();
        NamespacedKey key = TDKeys.MOB;

        // If the entity has our custom TD Mob tag (includes both mobs and mounts)
        if (entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            NamespacedKey fireImmuneKey = TDKeys.FIRE_IMMUNE;

            // If immune to fire, cancel all combustion
            if (entity.getPersistentDataContainer().has(fireImmuneKey, PersistentDataType.BYTE)) {
                event.setCancelled(true);
                return;
            }

            // If it's caused by a block (fire/lava) or another entity, we allow it.
            if (event instanceof EntityCombustByBlockEvent || event instanceof EntityCombustByEntityEvent) {
                return;
            }
            // Cancel sunlight burning
            event.setCancelled(true);
        }
    }

    /** Applies combat.sword- and bow-damage-multiplier before anything else looks at the damage. */
    @EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
    public void onPlayerHitsMob(org.bukkit.event.entity.EntityDamageByEntityEvent event) {
        if (!event.getEntity().getPersistentDataContainer().has(TDKeys.MOB, PersistentDataType.BYTE)) return;
        String weapon;
        if (event.getDamager() instanceof Player) weapon = "sword";
        else if (event.getDamager() instanceof org.bukkit.entity.Projectile shot && shot.getShooter() instanceof Player) weapon = "bow";
        else return;
        double multiplier = plugin.getConfig().getDouble("combat." + weapon + "-damage-multiplier", 1.0);
        if (multiplier != 1.0) event.setDamage(event.getDamage() * multiplier);
    }

    /** Totals the damage mobs take in each lane, for the match log. */
    @EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
    public void onMobDamageCounted(EntityDamageEvent event) {
        String arena = event.getEntity().getPersistentDataContainer().get(TDKeys.ARENA, PersistentDataType.STRING);
        if (arena == null) return;
        for (Match match : plugin.getGameManager().getActiveMatches()) {
            if (event.getEntity().getWorld().equals(match.getWorld())) {
                match.getMobDamageTaken().merge(arena, event.getFinalDamage(), Double::sum);
            }
        }
    }

    @EventHandler
    public void onMobDamage(EntityDamageEvent event) {
        if (event.isCancelled()) return;
        Entity entity = event.getEntity();
        if (!(entity instanceof Mob mob)) return;

        NamespacedKey key = TDKeys.MOB;
        if (mob.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            // Enderman teleport dodge: 30% chance to negate any incoming damage with a teleport effect.
            if (mob.getType() == org.bukkit.entity.EntityType.ENDERMAN) {
                if (Math.random() < 0.3) {
                    event.setCancelled(true);
                    mob.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, mob.getLocation(), 20);
                    mob.getWorld().playSound(mob.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                    return;
                }
            }

            // Check for fire-related damage if the mob has fire immunity
            NamespacedKey fireImmuneKey = TDKeys.FIRE_IMMUNE;
            EntityDamageEvent.DamageCause cause = event.getCause();
            if (mob.getPersistentDataContainer().has(fireImmuneKey, PersistentDataType.BYTE)) {
                if (cause == EntityDamageEvent.DamageCause.FIRE ||
                    cause == EntityDamageEvent.DamageCause.FIRE_TICK ||
                    cause == EntityDamageEvent.DamageCause.LAVA ||
                    cause == EntityDamageEvent.DamageCause.HOT_FLOOR ||
                    cause == EntityDamageEvent.DamageCause.MELTING) {
                    event.setCancelled(true);
                    return;
                }
            }

            // Custom fire tick damage scaling
            if (cause == EntityDamageEvent.DamageCause.FIRE_TICK) {
                NamespacedKey fireDmgKey = TDKeys.FIRE_DAMAGE;
                if (mob.getPersistentDataContainer().has(fireDmgKey, PersistentDataType.DOUBLE)) {
                    double customDmg = mob.getPersistentDataContainer().get(fireDmgKey, PersistentDataType.DOUBLE);
                    event.setDamage(customDmg);
                }
            }

            // Custom poison tick damage scaling
            if (cause == EntityDamageEvent.DamageCause.POISON) {
                NamespacedKey poisonDmgKey = TDKeys.POISON_DAMAGE;
                if (mob.getPersistentDataContainer().has(poisonDmgKey, PersistentDataType.DOUBLE)) {
                    double customDmg = mob.getPersistentDataContainer().get(poisonDmgKey, PersistentDataType.DOUBLE);
                    event.setDamage(customDmg);
                }
            }

            // Dripstone vulnerability: +15% damage taken from all sources while tagged
            NamespacedKey vulnKey = TDKeys.VULNERABLE_UNTIL;
            Long vulnUntil = mob.getPersistentDataContainer().get(vulnKey, PersistentDataType.LONG);
            if (vulnUntil != null) {
                if (GameClock.now() < vulnUntil) {
                    event.setDamage(event.getDamage() * 1.15);
                } else {
                    mob.getPersistentDataContainer().remove(vulnKey);
                }
            }

            // Evoker shield: while its spinning ring still has HP, it soaks ALL incoming damage. The
            // shield pool drains by the damage that would have hit the evoker; at 0 it shatters and
            // resummons at full strength after 60 seconds.
            if (mob.getType() == org.bukkit.entity.EntityType.EVOKER) {
                com.pauljang.towerDefense.entities.TDMob evTd = plugin.getMobManager().findTDMob(mob);
                if (evTd != null && evTd.isShieldActive()) {
                    evTd.setShieldHp(evTd.getShieldHp() - event.getFinalDamage());
                    event.setCancelled(true);
                    mob.getWorld().playSound(mob.getLocation(), org.bukkit.Sound.ITEM_SHIELD_BLOCK, 0.8f, 1.0f);
                    mob.getWorld().spawnParticle(org.bukkit.Particle.CRIT, mob.getLocation().add(0, 1, 0), 6, 0.4, 0.5, 0.4, 0.1);
                    if (evTd.getShieldHp() <= 0) {
                        plugin.getMobManager().breakEvokerShield(evTd);
                    }
                    return;
                }
            }

            // Slime / Magma Cube Shrinking on lethal damage (3 sizes: largest 4, medium 2, smallest 1)
            double damage = event.getFinalDamage();
            double health = mob.getHealth();
            if (health - damage <= 0) {
                if (mob instanceof org.bukkit.entity.Slime slime) {
                    int currentSize = slime.getSize();
                    if (currentSize > 1) {
                        int nextSize = currentSize > 2 ? 2 : 1;
                        
                        // Capture existing attribute base values before shrinking, as setSize recalculates them
                        double speedVal = 0.1;
                        org.bukkit.attribute.AttributeInstance speedAttr = mob.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
                        if (speedAttr != null) speedVal = speedAttr.getBaseValue();

                        double kbVal = 1.0;
                        org.bukkit.attribute.AttributeInstance kbAttr = mob.getAttribute(org.bukkit.attribute.Attribute.KNOCKBACK_RESISTANCE);
                        if (kbAttr != null) kbVal = kbAttr.getBaseValue();

                        double armorVal = 0.0;
                        org.bukkit.attribute.AttributeInstance armorAttr = mob.getAttribute(org.bukkit.attribute.Attribute.ARMOR);
                        if (armorAttr != null) armorVal = armorAttr.getBaseValue();

                        double stepVal = 0.6;
                        org.bukkit.attribute.AttributeInstance stepAttr = mob.getAttribute(org.bukkit.attribute.Attribute.STEP_HEIGHT);
                        if (stepAttr != null) stepVal = stepAttr.getBaseValue();

                        // Cancel the lethal damage
                        event.setCancelled(true);
                        
                        // Shrink the slime
                        slime.setSize(nextSize);
                        
                        // Restore captured attribute base values
                        if (speedAttr != null) speedAttr.setBaseValue(speedVal);
                        if (kbAttr != null) kbAttr.setBaseValue(kbVal);
                        if (armorAttr != null) armorAttr.setBaseValue(armorVal);
                        if (stepAttr != null) stepAttr.setBaseValue(stepVal);
                        
                        // Recalculate and set the new max health based on the original config health
                        String presetKey = mob.getPersistentDataContainer().get(
                            TDKeys.PRESET,
                            PersistentDataType.STRING
                        );
                        if (presetKey == null) presetKey = mob.getType().name().toLowerCase();
                        
                        double baseMaxHealth = plugin.getConfig().getDouble("mobs." + presetKey + ".health", 50.0);
                        double multiplier = nextSize == 2 ? 0.5 : 0.25;
                        double newMaxHealth = baseMaxHealth * multiplier;
                        
                        org.bukkit.attribute.AttributeInstance maxHealthAttr = mob.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
                        if (maxHealthAttr != null) {
                            maxHealthAttr.setBaseValue(newMaxHealth);
                            mob.setHealth(newMaxHealth);
                        }
                        
                        // Play damage hurt flash and sound (use damage() to trigger hurt animation)
                        mob.damage(0.0);
                        org.bukkit.Sound hurtSound = (mob instanceof org.bukkit.entity.MagmaCube) 
                            ? org.bukkit.Sound.ENTITY_MAGMA_CUBE_HURT 
                            : org.bukkit.Sound.ENTITY_SLIME_HURT;
                        mob.getWorld().playSound(mob.getLocation(), hurtSound, 1.0f, 1.0f);
                        
                        // Play a shrinking sound and particles
                        mob.getWorld().playSound(mob.getLocation(), org.bukkit.Sound.ENTITY_SLIME_SQUISH, 1.0f, 0.8f);
                        mob.getWorld().spawnParticle(org.bukkit.Particle.POOF, mob.getLocation(), 10, 0.3, 0.3, 0.3, 0.05);
                        
                        // Update health bar immediately
                        plugin.getMobManager().updateHealthBar(mob);
                        return;
                    }
                }
            }

            // Update the healthbar 1 tick later to get the updated health value after damage is applied
            new BukkitRunnable() {
                @Override
                public void run() {
                    if (mob.isValid() && !mob.isDead()) {
                        plugin.getMobManager().updateHealthBar(mob);
                    }
                }
            }.runTaskLater(plugin, 1L);
        }
    }

    @EventHandler
    public void onMobTeleport(org.bukkit.event.entity.EntityTeleportEvent event) {
        // TD mobs (notably Endermen) now keep their AI enabled so they can be driven along the
        // track. Vanilla Endermen teleport away when damaged, which would break the path flow, so
        // cancel any self-initiated teleport for entities tagged as TD mobs.
        NamespacedKey key = TDKeys.MOB;
        if (event.getEntity().getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onMobKnockback(io.papermc.paper.event.entity.EntityKnockbackEvent event) {
        Entity entity = event.getEntity();
        NamespacedKey key = TDKeys.MOB;
        if (entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPotionEffect(org.bukkit.event.entity.EntityPotionEffectEvent event) {
        Entity entity = event.getEntity();
        NamespacedKey key = TDKeys.MOB;
        if (!entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) return;

        NamespacedKey slowImmuneKey = TDKeys.SLOW_IMMUNE;
        if (entity.getPersistentDataContainer().has(slowImmuneKey, PersistentDataType.BYTE)) {
            org.bukkit.potion.PotionEffect newEffect = event.getNewEffect();
            if (newEffect != null) {
                org.bukkit.potion.PotionEffectType type = newEffect.getType();
                org.bukkit.potion.PotionEffectType slowType = org.bukkit.potion.PotionEffectType.getByName("SLOW");
                org.bukkit.potion.PotionEffectType slownessType = org.bukkit.potion.PotionEffectType.getByName("SLOWNESS");
                
                if ((slowType != null && type.equals(slowType)) || 
                    (slownessType != null && type.equals(slownessType))) {
                    event.setCancelled(true);
                }
            }
        }
    }

    @EventHandler
    public void onWardenEffect(org.bukkit.event.entity.EntityPotionEffectEvent event) {
        // Wardens periodically inflict Darkness on nearby players, which is disruptive in a Tower
        // Defense setting. Cancel the screen-darkening effect when it is applied to a player by a
        // Warden, without touching the Warden's own entity data.
        if (event.getEntity() instanceof org.bukkit.entity.Player) {
            org.bukkit.potion.PotionEffectType modified = event.getModifiedType();
            if (modified != null
                    && (modified.equals(org.bukkit.potion.PotionEffectType.DARKNESS)
                        || modified.equals(org.bukkit.potion.PotionEffectType.BLINDNESS))
                    && event.getCause() == org.bukkit.event.entity.EntityPotionEffectEvent.Cause.WARDEN) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler
    public void onWitchDrink(org.bukkit.event.entity.EntityPotionEffectEvent event) {
        // Witches natively pause walking to drink potions; cancel the self-applied drink effect so
        // they never enter the drinking state and keep marching along the track.
        if (event.getEntity() instanceof org.bukkit.entity.Witch
                && event.getCause() == org.bukkit.event.entity.EntityPotionEffectEvent.Cause.POTION_DRINK) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onMobDeath(org.bukkit.event.entity.EntityDeathEvent event) {
        Entity entity = event.getEntity();
        NamespacedKey key = TDKeys.MOB;
        if (entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            event.getDrops().clear();
            event.setDroppedExp(0);

            // Remove any mount (e.g. a Skeleton dying on a Skeleton Horse) so it doesn't linger.
            if (entity.getVehicle() != null) {
                entity.getVehicle().remove();
            }

            // Remove any health-bar ArmorStand passenger (used by invisible mobs like high-tier Spiders).
            for (Entity passenger : entity.getPassengers()) {
                if (passenger instanceof org.bukkit.entity.ArmorStand) {
                    passenger.remove();
                }
            }

            // Get the arena this mob was walking on
            String mobArena = entity.getPersistentDataContainer().get(TDKeys.ARENA, PersistentDataType.STRING);
            if (mobArena == null) mobArena = "1";

            // Pay the defenders in gold and the sender in EXP
            com.pauljang.towerDefense.core.Match killMatch = plugin.getGameManager().getMatchIn(entity.getWorld());
            if (killMatch != null) {
                var data = entity.getPersistentDataContainer();
                String sender = data.get(TDKeys.SENDER, PersistentDataType.STRING);
                plugin.getGameManager().rewardKill(killMatch, mobArena,
                        data.getOrDefault(TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, 0),
                        data.getOrDefault(TDKeys.XP_REWARD, PersistentDataType.INTEGER, 0),
                        sender == null ? null : java.util.UUID.fromString(sender));
            }

            // Tier 5 Charged Creeper: its supercharged death blast EMPs nearby towers on its own track
            // for a few seconds (only the Tier 5 creeper spawns powered).
            if (entity instanceof org.bukkit.entity.Creeper creeper && creeper.isPowered()) {
                plugin.getTowerManager().empTowersNear(mobArena, entity.getLocation(), 8.0, GameClock.seconds(5));
            }

            // Slime / Magma Cube Split Handling
            if (entity instanceof org.bukkit.entity.Slime || entity instanceof org.bukkit.entity.MagmaCube) {
                final Location deathLoc = entity.getLocation();
                final String arena = mobArena;

                // Find the parent mob and its match
                com.pauljang.towerDefense.core.Match parentMatch = null;
                String parentWpId = "0";
                for (com.pauljang.towerDefense.core.Match match : plugin.getGameManager().getActiveMatches()) {
                    for (com.pauljang.towerDefense.entities.TDMob tdMob : match.getActiveMobs()) {
                        if (tdMob.getEntity().equals(entity)) {
                            parentWpId = tdMob.getCurrentWaypointId();
                            parentMatch = match;
                            break;
                        }
                    }
                    if (parentMatch != null) break;
                }

                if (parentMatch == null) return; // No match found, skip splitting

                final String wpId = parentWpId;
                final com.pauljang.towerDefense.core.Match finalMatch = parentMatch;
                org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    double radius = 3.0;
                    for (org.bukkit.entity.Entity nearby : deathLoc.getWorld().getNearbyEntities(deathLoc, radius, radius, radius)) {
                        if (nearby instanceof org.bukkit.entity.Slime child) {
                            NamespacedKey mobKey = TDKeys.MOB;
                            if (!child.getPersistentDataContainer().has(mobKey, PersistentDataType.BYTE)) {
                                child.getPersistentDataContainer().set(mobKey, PersistentDataType.BYTE, (byte) 1);
                                child.getPersistentDataContainer().set(TDKeys.ARENA, PersistentDataType.STRING, arena);
                                child.getPersistentDataContainer().set(TDKeys.PRESET, PersistentDataType.STRING, child.getType() == org.bukkit.entity.EntityType.MAGMA_CUBE ? "magma_cube" : "slime");
                                child.getPersistentDataContainer().set(TDKeys.GOLD_REWARD, PersistentDataType.INTEGER, 0); // No farming split slimes
                                child.getPersistentDataContainer().set(TDKeys.XP_REWARD, PersistentDataType.INTEGER, 0);

                                org.bukkit.attribute.AttributeInstance kbResist = child.getAttribute(org.bukkit.attribute.Attribute.KNOCKBACK_RESISTANCE);
                                if (kbResist != null) {
                                    kbResist.setBaseValue(1.0);
                                }

                                java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph = plugin.getWaypointConfigManager().getWaypointGraph(finalMatch, arena);
                                com.pauljang.towerDefense.entities.TDMob childTDMob = new com.pauljang.towerDefense.entities.TDMob(child, graph);
                                childTDMob.setCurrentWaypointId(wpId);
                                finalMatch.getActiveMobs().add(childTDMob);
                                plugin.getMobManager().updateHealthBar(child);
                            }
                        }
                    }
                }, 1L);
            }
        }
    }

    @EventHandler
    public void onMobTarget(org.bukkit.event.entity.EntityTargetEvent event) {
        Entity entity = event.getEntity();
        if (entity == null) return;

        NamespacedKey key = TDKeys.MOB;
        if (entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            event.setCancelled(true);
            event.setTarget(null);
            return;
        }

        // Prevent Tower Ghasts and Golems from targeting players
        if (entity instanceof org.bukkit.entity.HappyGhast || entity instanceof org.bukkit.entity.Ghast || entity instanceof org.bukkit.entity.IronGolem) {
            for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
                if (entity.equals(tower.getSpawnedGhast()) || entity.equals(tower.getSpawnedGolem())) {
                    if (event.getTarget() instanceof org.bukkit.entity.Player) {
                        event.setCancelled(true);
                        event.setTarget(null);
                        return;
                    }
                }
            }
        }
    }

    @EventHandler
    public void onPlayerJoin(org.bukkit.event.player.PlayerJoinEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();

        // Ephemeral match-server container: the proxy transfers players straight into the hosted match,
        // so route them into it instead of the lobby. GameManager handles the (async) world-not-ready
        // race by holding them in the lobby until the match world exists.
        if (plugin.getGameManager().isMatchServerMode()) {
            plugin.getGameManager().handleMatchServerJoin(player);
            return;
        }

        org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
        org.bukkit.Location lobbySpawn = lobbyWorld != null ? lobbyWorld.getSpawnLocation() : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation();
        player.teleport(lobbySpawn);

        if (plugin.getGameManager().getBossBar() != null) {
            plugin.getGameManager().getBossBar().addPlayer(player);
        }
        com.pauljang.towerDefense.core.GameState state = plugin.getGameManager().getCurrentState();
        if (state == com.pauljang.towerDefense.core.GameState.ACTIVE || state == com.pauljang.towerDefense.core.GameState.STARTING) {
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);
            if (state == com.pauljang.towerDefense.core.GameState.ACTIVE) {
                plugin.getGameManager().giveStarterWeapons(player);
            }
        } else if (state == com.pauljang.towerDefense.core.GameState.LOBBY) {
            plugin.getGameManager().giveLobbyItems(player);
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);
        }
        // Guarantee a navigation compass regardless of game state (giveStarterWeapons does not grant one)
        plugin.getGameManager().ensureCompass(player);
        plugin.getGameManager().updateTabNames();
    }

    @EventHandler
    public void onPlayerRespawn(org.bukkit.event.player.PlayerRespawnEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        if (plugin.getGameManager().getCurrentState() == com.pauljang.towerDefense.core.GameState.ACTIVE) {
            String arena = plugin.getGameManager().getPlayerArena(player.getUniqueId());
            java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
            if (waypoints != null && !waypoints.isEmpty()) {
                event.setRespawnLocation(waypoints.get(0).clone().add(0, 1, 0));
            } else {
                org.bukkit.World gameWorld = org.bukkit.Bukkit.getWorld("game_world");
                if (gameWorld != null) {
                    event.setRespawnLocation(gameWorld.getSpawnLocation());
                }
            }
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (plugin.getGameManager().getCurrentState() == com.pauljang.towerDefense.core.GameState.ACTIVE) {
                    plugin.getGameManager().giveStarterWeapons(player);
                }
            }, 1L);
        } else {
            org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
            org.bukkit.Location lobbySpawn = lobbyWorld != null ? lobbyWorld.getSpawnLocation() : org.bukkit.Bukkit.getWorlds().get(0).getSpawnLocation();
            event.setRespawnLocation(lobbySpawn);
        }
    }

    @EventHandler
    public void onInventoryClose(org.bukkit.event.inventory.InventoryCloseEvent event) {
        // If a single-player player escapes the difficulty picker without choosing, clear the pending
        // map selection so they aren't stranded (chooseDifficulty clears it first, so a real pick here
        // is a no-op).
        if (!(event.getInventory().getHolder() instanceof TDMenuHolder holder)) return;
        if (holder.getType() != MenuType.CHOOSE_DIFFICULTY) return;
        if (!(event.getPlayer() instanceof org.bukkit.entity.Player player)) return;
        if (plugin.getQueueManager().isPickingDifficulty(player.getUniqueId())) {
            plugin.getQueueManager().cancelDifficultySelection(player);
        }
    }

    @EventHandler
    public void onInventoryClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (isLobbyCompass(event.getCurrentItem()) || isLobbyCompass(event.getCursor())) {
            event.setCancelled(true);
            return;
        }

        // The queue Map Vote paper is locked in place: it can't be moved within or out of the inventory.
        if (plugin.getQueueManager().isVoteItem(event.getCurrentItem())
                || plugin.getQueueManager().isVoteItem(event.getCursor())) {
            event.setCancelled(true);
            return;
        }

        if (event.getClick() == org.bukkit.event.inventory.ClickType.NUMBER_KEY) {
            int hotbarSlot = event.getHotbarButton();
            if (hotbarSlot >= 0 && hotbarSlot < 9) {
                org.bukkit.inventory.ItemStack hotbarItem = event.getWhoClicked().getInventory().getItem(hotbarSlot);
                if (isLobbyCompass(hotbarItem) || plugin.getQueueManager().isVoteItem(hotbarItem)) {
                    event.setCancelled(true);
                    return;
                }
            }
        }

        // Block offhand slot interactions in player's own inventory only
        if (event.getClickedInventory() instanceof org.bukkit.inventory.PlayerInventory) {
            if (event.getSlot() == 40 || event.getClick() == org.bukkit.event.inventory.ClickType.SWAP_OFFHAND) {
                event.setCancelled(true);
                return;
            }
        }

        org.bukkit.inventory.ItemStack clickedItem = event.getCurrentItem();
        if (clickedItem != null && clickedItem.hasItemMeta()) {
            org.bukkit.inventory.meta.ItemMeta meta = clickedItem.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                String name = meta.getDisplayName();
                if (name.equals(org.bukkit.ChatColor.LIGHT_PURPLE + "" + org.bukkit.ChatColor.BOLD + "Mob Spawner Menu") ||
                    name.equals(org.bukkit.ChatColor.GOLD + "" + org.bukkit.ChatColor.BOLD + "Player Upgrades Menu")) {
                    event.setCancelled(true);
                    return;
                }
            }
        }

        // Dispatch on a stable holder type rather than the (display-only) inventory title, so
        // re-theming a menu's title can never silently break its click handling.
        if (!(event.getInventory().getHolder() instanceof TDMenuHolder holder)) return;
        MenuType menuType = holder.getType();
        if (menuType == MenuType.OPEN_GAMES) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;

            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            int slot = event.getRawSlot();
            if (slot == 11) {
                // Single Player queue
                player.closeInventory();
                plugin.getQueueManager().toggleSinglePlayerQueue(player);
            } else if (plugin.getQueueManager().getMultiplayerSlots().get(slot) instanceof Integer players) {
                player.closeInventory();
                plugin.getQueueManager().toggleMultiplayerQueue(player, players);
            }
            return;
        }

        // Voting GUI
        if (menuType == MenuType.VOTE_MAP) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            int slot = event.getRawSlot();
            com.pauljang.towerDefense.core.QueueManager.VotingSession session =
                plugin.getQueueManager().getSession(player.getUniqueId());
            if (session != null) {
                if (session.pickTeam(player, slot)) return;
                int mapIndex = session.slotToOption(slot);
                if (mapIndex >= 0) {
                    session.castVote(player.getUniqueId(), mapIndex);
                    player.sendMessage(org.bukkit.ChatColor.GREEN + "Vote cast!");
                }
            }
            return;
        }

        // Single-player difficulty picker (shown after the map vote)
        if (menuType == MenuType.CHOOSE_DIFFICULTY) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            com.pauljang.towerDefense.core.Difficulty difficulty =
                    com.pauljang.towerDefense.core.Difficulty.fromGuiSlot(event.getRawSlot());
            if (difficulty != null) {
                plugin.getQueueManager().chooseDifficulty(player, difficulty);
            }
            return;
        }

        if (menuType == MenuType.MOB_SPAWNER) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            int slot = event.getRawSlot();

            // Sort buttons (row 4): set the player's sort mode, or reset it if the active one is re-clicked.
            com.pauljang.towerDefense.entities.MobManager.SortMode clickedSort = null;
            if (slot == 38) clickedSort = com.pauljang.towerDefense.entities.MobManager.SortMode.GOLD_HP;
            else if (slot == 40) clickedSort = com.pauljang.towerDefense.entities.MobManager.SortMode.GOLD_XP;
            else if (slot == 42) clickedSort = com.pauljang.towerDefense.entities.MobManager.SortMode.GOLD_SPEED;
            if (clickedSort != null) {
                com.pauljang.towerDefense.entities.MobManager mm = plugin.getMobManager();
                boolean alreadyActive = mm.getSpawnerSort(player.getUniqueId()) == clickedSort;
                mm.setSpawnerSort(player.getUniqueId(),
                        alreadyActive ? com.pauljang.towerDefense.entities.MobManager.SortMode.NONE : clickedSort);
                mm.openMobSpawnerGUI(player);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
                return;
            }

            String chainName = plugin.getMobManager().getChainForSlot(player.getUniqueId(), slot);
            if (chainName != null) {
                // The main menu strictly navigates to the tier sub-GUI; all queueing and dequeueing
                // (including shift-click bulk actions) happens inside that tier menu.
                plugin.getMobManager().openMobTierGUI(player, chainName);
                return;
            }

            if (slot == 47) { // Clear Queue and refund
                java.util.Map<String, java.util.Map<Integer, Integer>> queue =
                        plugin.getMobManager().getQueueByTier(player.getUniqueId());
                int totalRefund = 0;
                for (java.util.Map.Entry<String, java.util.Map<Integer, Integer>> chainEntry : queue.entrySet()) {
                    for (java.util.Map.Entry<Integer, Integer> tierEntry : chainEntry.getValue().entrySet()) {
                        if (tierEntry.getValue() <= 0) continue;
                        com.pauljang.towerDefense.entities.MobStateProfile profile =
                                plugin.getMobManager().getUpgradeRegistry().getProfile(chainEntry.getKey(), tierEntry.getKey());
                        if (profile != null) totalRefund += (int) profile.getPrice() * tierEntry.getValue();
                    }
                }
                plugin.getMobManager().clearQueue(player.getUniqueId());
                if (totalRefund > 0) {
                    plugin.getGameManager().addGold(player.getUniqueId(), totalRefund, false);
                    plugin.getGameManager().logPlayerAction(player.getUniqueId(), "mob_queue_clear", "gold_refund", totalRefund);
                }
                player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_CHEST_CLOSE, 0.8f, 0.8f);
                player.sendMessage(org.bukkit.ChatColor.RED + "Queue cleared. Refunded " + totalRefund + " Gold.");
                plugin.getMobManager().openMobSpawnerGUI(player);
            } else if (slot == 49) { // Send Wave
                com.pauljang.towerDefense.core.Match m = plugin.getGameManager().getPlayerMatch(player.getUniqueId());
                if (m != null && m.isInGracePeriod()) {
                    long secs = Math.max(1, GameClock.toSecondsCeil(m.getGraceUntil() - GameClock.now()));
                    player.sendMessage(org.bukkit.ChatColor.RED + "Build phase! You can send mobs in " + secs + "s.");
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    return;
                }
                plugin.getMobManager().sendQueue(player.getUniqueId());
                player.closeInventory();
                player.sendMessage(org.bukkit.ChatColor.GREEN + "Sending the mob wave!");
            } else if (slot == 51) { // Open upgrades screen
                player.closeInventory();
                org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    plugin.getGameManager().openUpgradesGUI(player);
                }, 1L);
                player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_CHIME, 0.8f, 1.2f);
            }
        } else if (menuType == MenuType.MOB_TIER) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            // Canonical chain key carried on the holder (no longer derived from the display title).
            String chainKey = holder.getData();

            int slot = event.getRawSlot();

            if (slot >= 10 && slot <= 14) {
                int selectedTier = slot - 9; // slot 10 = tier 1, 11 = tier 2, …, 14 = tier 5
                com.pauljang.towerDefense.entities.MobStateProfile profile =
                        plugin.getMobManager().getUpgradeRegistry().getProfile(chainKey, selectedTier);
                if (profile == null) return;

                String displayName = plugin.getMobManager().getChainDisplayName(chainKey);

                // --- Dequeue branches (right-click): Shift+Right removes 5, plain Right removes 1.
                // No unlock/progression checks needed; just remove what's queued and refund. ---
                if (event.isRightClick()) {
                    int toRemove = event.isShiftClick() ? 5 : 1;
                    int removed = 0;
                    int refund = 0;
                    for (int i = 0; i < toRemove; i++) {
                        if (!plugin.getMobManager().removeFromQueue(player.getUniqueId(), chainKey, selectedTier)) break;
                        removed++;
                        refund += (int) profile.getPrice();
                    }
                    if (removed > 0) {
                        plugin.getGameManager().addGold(player.getUniqueId(), refund, true);
                        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "mob_dequeue",
                                "mob", chainKey, "tier", selectedTier, "count", removed, "gold_refund", refund);
                        player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.5f, 0.7f);
                        player.sendMessage(org.bukkit.ChatColor.YELLOW + "Dequeued " + removed + "x " + displayName
                                + " Tier " + selectedTier + ". Refunded " + refund + " Gold.");
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "No " + displayName
                                + " Tier " + selectedTier + " queued to remove.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.5f, 1.0f);
                    }
                    plugin.getMobManager().openMobTierGUI(player, chainKey);
                    return;
                }

                // --- Queue branches (left-click): Shift+Left queues 5, plain Left queues 1.
                // Requires the tier to be reachable and unlocked first. ---
                if (!event.isLeftClick()) return;

                // Enforce linear progression: a tier can only be unlocked one step above the player's
                // current highest unlocked tier (e.g. you cannot buy Lvl 3 before unlocking Lvl 2).
                int currentLevel = 1; // Tier 1 is always unlocked
                for (int t = 2; t <= 5; t++) {
                    if (plugin.getGameManager().isTierUnlocked(player.getUniqueId(), chainKey, t)) {
                        currentLevel = t;
                    }
                }
                if (selectedTier > currentLevel + 1) {
                    player.sendMessage(org.bukkit.ChatColor.RED + "You must unlock Level "
                            + (currentLevel + 1) + " first!");
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.5f, 1.0f);
                    return;
                }

                // If tier is not yet unlocked, spend EXP to unlock it first
                if (!plugin.getGameManager().isTierUnlocked(player.getUniqueId(), chainKey, selectedTier)) {
                    int xpCost = com.pauljang.towerDefense.entities.MobManager.getTierUnlockCost(selectedTier);
                    if (plugin.getGameManager().getExp(player.getUniqueId()) >= xpCost) {
                        plugin.getGameManager().removeExp(player.getUniqueId(), xpCost);
                        plugin.getGameManager().unlockTier(player.getUniqueId(), chainKey, selectedTier);
                        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "mob_unlock",
                                "mob", chainKey, "tier", selectedTier, "xp_cost", xpCost);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Unlocked "
                                + displayName + " Tier " + selectedTier + "! (" + xpCost + " EXP spent)");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.2f);
                        // Unlocking is its own action: refresh and require a second click to queue.
                        plugin.getMobManager().openMobTierGUI(player, chainKey);
                        return;
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough EXP to unlock Tier " + selectedTier
                                + "! Need " + xpCost + " EXP, you have "
                                + plugin.getGameManager().getExp(player.getUniqueId()) + ".");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.5f, 1.0f);
                        plugin.getMobManager().openMobTierGUI(player, chainKey);
                        return;
                    }
                }

                int qty = event.isShiftClick() ? 5 : 1;

                // Each queued mob keeps the exact tier selected; queueing a higher tier no longer
                // overrides previously queued lower-tier mobs of the same chain.
                int totalCost = (int) profile.getPrice() * qty;

                if (plugin.getGameManager().removeGold(player.getUniqueId(), totalCost)) {
                    // Track the most recently selected tier for the chain's GUI display/highlight.
                    plugin.getGameManager().setMobTier(player.getUniqueId(), chainKey, selectedTier);
                    for (int i = 0; i < qty; i++) {
                        plugin.getMobManager().addToQueue(player.getUniqueId(), chainKey, selectedTier);
                    }
                    plugin.getGameManager().logPlayerAction(player.getUniqueId(), "mob_queue",
                            "mob", chainKey, "tier", selectedTier, "count", qty, "gold_cost", totalCost);
                    player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.5f, 1.5f);
                    player.sendMessage(org.bukkit.ChatColor.GREEN + "Queued " + qty + "x "
                            + displayName + " Tier " + selectedTier + " for " + totalCost + " Gold.");
                } else {
                    player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + totalCost + " Gold.");
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.5f, 1.0f);
                }
                plugin.getMobManager().openMobTierGUI(player, chainKey);
                return;
            }

            if (slot == 22) { // Back button
                player.closeInventory();
                org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    plugin.getMobManager().openMobSpawnerGUI(player);
                }, 1L);
            }
        } else if (menuType == MenuType.BUY_TOWER) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;

            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            String plotId = holder.getData();
            int slot = event.getRawSlot();

            // Slots are laid out by ascending cost; resolve the clicked slot to a type via the same order.
            com.pauljang.towerDefense.towers.TowerType type = null;
            int buyIdx = plugin.getTowerManager().buyTowerSlotIndex(slot);
            if (buyIdx >= 0) {
                java.util.List<com.pauljang.towerDefense.towers.TowerType> order =
                        plugin.getTowerManager().getBuyTowerOrder();
                if (buyIdx < order.size()) type = order.get(buyIdx);
            }

            if (type != null) {
                org.bukkit.Location[] bounds = plugin.getPlotConfigManager().getPlotBounds(plotId);
                int plotSize = 3;
                if (bounds != null) {
                    int plotWidth = Math.abs(bounds[1].getBlockX() - bounds[0].getBlockX()) + 1;
                    int plotLength = Math.abs(bounds[1].getBlockZ() - bounds[0].getBlockZ()) + 1;
                    plotSize = Math.max(plotWidth, plotLength);
                }

                boolean is5x5Tower = com.pauljang.towerDefense.towers.TowerManager.needsBigPlot(type);
                if (is5x5Tower && plotSize < 5) {
                    player.sendMessage(org.bukkit.ChatColor.RED + "You cannot place a 5x5 tower (" + type.getDisplayName() + ") on a 3x3 plot!");
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    player.closeInventory();
                    return;
                }

                // Branching towers (turret/bombardier/beehive) now buy a shared base Level 1 here;
                // the upgrade path (Gatling/Scatter, etc.) is chosen later from the Manage GUI.
                int cost = plugin.getTowerConfigManager().getCost(type, 1, type.getCost());
                if (plugin.getGameManager().removeGold(player.getUniqueId(), cost)) {
                    plugin.getTowerManager().placeTower(plotId, type, player.getUniqueId());
                    plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_place",
                            "plot", plotId, "tower", type.name().toLowerCase(), "gold_cost", cost);
                    player.sendMessage(org.bukkit.ChatColor.GREEN + "Placed " + type.getDisplayName() + " on plot " + plotId + "!");
                    player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_STONE_PLACE, 1.0f, 1.0f);
                    player.closeInventory();
                } else {
                    player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                }
            }
        } else if (menuType == MenuType.CHOOSE_PATH) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            String plotId = holder.getData();
            com.pauljang.towerDefense.towers.TowerType type =
                    plugin.getTowerManager().getPendingPathChoice(player.getUniqueId());
            if (type == null) {
                player.closeInventory();
                return;
            }

            // The picker lays paths out across slots in towers.yaml order; map the clicked slot back.
            int slot = event.getRawSlot();
            java.util.List<String> paths = plugin.getTowerManager().getPathNamesInOrder(type);
            int[] slots = com.pauljang.towerDefense.towers.TowerManager.pathPickerSlots(paths.size());
            String path = null;
            for (int i = 0; i < paths.size() && i < slots.length; i++) {
                if (slot == slots[i]) { path = paths.get(i); break; }
            }
            if (path == null) return;

            // The picker is the base Level 1 -> Level 2 upgrade onto a chosen path.
            com.pauljang.towerDefense.towers.Tower tower = plugin.getTowerManager().getTower(plotId);
            if (tower == null) {
                plugin.getTowerManager().clearPendingPathChoice(player.getUniqueId());
                player.closeInventory();
                return;
            }

            int nextLevel = tower.getLevel() + 1; // base Level 1 -> Level 2
            int cost = plugin.getTowerConfigManager().getCost(type, path, nextLevel, type.getCost());
            if (plugin.getGameManager().removeGold(player.getUniqueId(), cost)) {
                plugin.getTowerManager().clearPendingPathChoice(player.getUniqueId());
                tower.setPathId(path);
                tower.incrementLevel();
                logTowerUpgrade(player, tower, cost);
                respawnBeesOnUpgrade(tower);
                plugin.getTowerManager().buildTowerStructure(tower);
                plugin.getTowerManager().updateHologram(tower);
                player.sendMessage(org.bukkit.ChatColor.GREEN + "Upgraded " + type.getDisplayName()
                        + org.bukkit.ChatColor.GREEN + " onto the " + path.replace('_', ' ')
                        + " path (Level " + tower.getLevel() + ")!");
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
            } else {
                player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            }
            player.closeInventory();
        } else if (menuType == MenuType.MANAGE_TOWER) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;

            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            String plotId = holder.getData();
            com.pauljang.towerDefense.towers.Tower tower = plugin.getTowerManager().getTower(plotId);
            if (tower == null) {
                player.closeInventory();
                return;
            }

            int slot = event.getRawSlot();

            // Withered (Wither-disabled) towers show the re-enable menu: slot 11 pays Gold, slot 15 pays
            // TD XP, to bring the tower back online for the rest of the match.
            if (tower.isArmageddonDisabled()) {
                int goldCost = plugin.getTowerManager().getReenableGoldCost(tower);
                int xpCost = plugin.getTowerManager().getReenableXpCost(tower);
                if (slot == 11) {
                    if (plugin.getGameManager().removeGold(player.getUniqueId(), goldCost)) {
                        plugin.getTowerManager().reenableTower(tower);
                        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_reenable",
                                "plot", plotId, "gold_cost", goldCost);
                        player.closeInventory();
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Tower re-enabled for " + goldCost + " Gold!" + plugin.getTowerManager().describeWitherProtection(tower));
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + goldCost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                } else if (slot == 15) {
                    if (plugin.getGameManager().removeExp(player.getUniqueId(), xpCost)) {
                        plugin.getTowerManager().reenableTower(tower);
                        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_reenable",
                                "plot", plotId, "xp_cost", xpCost);
                        player.closeInventory();
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Tower re-enabled for " + xpCost + " TD XP!" + plugin.getTowerManager().describeWitherProtection(tower));
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough TD XP! Requires " + xpCost + " XP.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                return;
            }

            switch (slot) {
                case 15 -> { // Return Ghast to Tower
                    if (tower.getType() == com.pauljang.towerDefense.towers.TowerType.HAPPY_GHAST) {
                        org.bukkit.entity.HappyGhast ghast = tower.getSpawnedGhast();
                        if (ghast != null && ghast.isValid()) {
                            new java.util.ArrayList<>(ghast.getPassengers()).forEach(p -> ghast.removePassenger(p));
                            double returnHeight = tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() + 1.0 : 5.0;
                            org.bukkit.Location returnLoc = tower.getCenterLocation().clone().add(0, returnHeight, 0);
                            ghast.teleport(returnLoc);
                            ghast.setAI(false);
                            ghast.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                            tower.setAutopilot(true);
                            player.sendMessage(org.bukkit.ChatColor.GREEN + "Happy Ghast returned to its post!");
                            player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 0.8f, 1.5f);
                        } else {
                            player.sendMessage(org.bukkit.ChatColor.RED + "Happy Ghast not found!");
                        }
                        plugin.getTowerManager().openManageTowerGUI(player, plotId);
                    }
                }
                case 22 -> { // Upgrade Tower
                    // Branching towers at base Level 1 pick a path (Gatling/Scatter, etc.) first.
                    if (com.pauljang.towerDefense.towers.TowerManager.isBranchingType(tower.getType())
                            && tower.getLevel() == 1 && !tower.hasPath()) {
                        player.closeInventory();
                        plugin.getTowerManager().openPathPickerGUI(player, plotId, tower.getType());
                        return;
                    }
                    int cost = tower.getUpgradeCost();
                    if (cost == -1) {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Tower is already at the maximum level!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                        return;
                    }
                    if (plugin.getGameManager().removeGold(player.getUniqueId(), cost)) {
                        tower.incrementLevel();
                        logTowerUpgrade(player, tower, cost);
                        respawnBeesOnUpgrade(tower);
                        plugin.getTowerManager().buildTowerStructure(tower);
                        plugin.getTowerManager().updateHologram(tower);
                        if (tower.getType() == com.pauljang.towerDefense.towers.TowerType.REDSTONE) {
                            String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                            plugin.getTowerManager().updateAllTowerHologramsInArena(arena);
                        }
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Upgraded Tower to Level " + tower.getLevel() + "!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
                        // Refresh GUI
                        plugin.getTowerManager().openManageTowerGUI(player, plotId);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 31 -> { // Cycle Targeting Mode
                    if (!com.pauljang.towerDefense.towers.TowerManager.usesTargeting(tower)) {
                        return;
                    }
                    com.pauljang.towerDefense.towers.TargetingMode current = tower.getTargetingMode();
                    com.pauljang.towerDefense.towers.TargetingMode next = com.pauljang.towerDefense.towers.TargetingMode.FIRST;
                    switch (current) {
                        case FIRST: next = com.pauljang.towerDefense.towers.TargetingMode.LAST; break;
                        case LAST: next = com.pauljang.towerDefense.towers.TargetingMode.STRONG; break;
                        case STRONG: next = com.pauljang.towerDefense.towers.TargetingMode.WEAK; break;
                        case WEAK: next = com.pauljang.towerDefense.towers.TargetingMode.CLOSE; break;
                        case CLOSE: next = com.pauljang.towerDefense.towers.TargetingMode.FIRST; break;
                    }
                    tower.setTargetingMode(next);
                    plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_targeting",
                            "plot", plotId, "mode", next.name().toLowerCase());
                    plugin.getTowerManager().updateHologram(tower);
                    player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
                    // Refresh GUI
                    plugin.getTowerManager().openManageTowerGUI(player, plotId);
                }
                case 40 -> { // Destroy Tower
                    // Teammates may upgrade and repair each other's towers, but not sell them.
                    java.util.UUID owner = tower.getOwnerId();
                    if (owner != null && !owner.equals(player.getUniqueId())
                            && plugin.getGameManager().getPlayerMatch(owner) == plugin.getGameManager().getPlayerMatch(player.getUniqueId())) {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Only the player who placed this tower can destroy it!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                        return;
                    }
                    int refund = plugin.getTowerManager().sellTower(player, tower);
                    player.closeInventory();
                    player.sendMessage(org.bukkit.ChatColor.RED + "Demolished Tower on plot " + plotId + "! Refunded " + refund + " Gold.");
                    player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_ANVIL_BREAK, 0.8f, 1.0f);
                }
            }
        } else if (menuType == MenuType.CONFIRM_SELL_ALL) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;
            int slot = event.getRawSlot();
            if (slot != 11 && slot != 15) return;
            player.closeInventory();
            com.pauljang.towerDefense.core.Match match = plugin.getGameManager().getPlayerMatch(player.getUniqueId());
            if (slot == 11 && match != null && match.getCurrentState() == com.pauljang.towerDefense.core.GameState.ACTIVE) {
                plugin.getTowerManager().sellAllTowers(player);
            }
        } else if (menuType == MenuType.PLAYER_UPGRADES) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof org.bukkit.entity.Player player)) return;

            if (clickedItem == null || clickedItem.getType() == org.bukkit.Material.AIR) return;

            int slot = event.getRawSlot();
            java.util.UUID uuid = player.getUniqueId();
            com.pauljang.towerDefense.core.GameManager gm = plugin.getGameManager();

            // Global 0.5s anti-spam cooldown across all spell/sabotage slots.
            String spellClicked = com.pauljang.towerDefense.core.GameManager.spellInSlot(slot);
            boolean isSpellSlot = spellClicked != null;
            if (isSpellSlot && gm.getSpellUsesLeft(uuid, spellClicked) <= 0) {
                player.sendMessage(org.bukkit.ChatColor.RED + "You have used up this spell for this match!");
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                return;
            }
            if (isSpellSlot && gm.isGlobalSpellOnCooldown(uuid)) {
                player.sendMessage(org.bukkit.ChatColor.RED + "Slow down! Wait a moment before casting another spell.");
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                return;
            }

            switch (slot) {
                case 4 -> { // Passive Gold Generator Upgrade
                    int lvl = gm.getGoldGenLevel(uuid);
                    if (lvl >= 4) {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Passive Gold Generator is already at max level!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                        return;
                    }
                    int cost = lvl == 1 ? plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level2", 100) : lvl == 2 ? plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level3", 300) : plugin.getConfig().getInt("upgrades.gold-gen.upgrade-costs.level4", 600);
                    if (gm.getExp(uuid) >= cost) {
                        gm.removeExp(uuid, cost);
                        gm.setGoldGenLevel(uuid, lvl + 1);
                        gm.logPlayerAction(uuid, "player_upgrade", "upgrade", "gold_gen", "level", lvl + 1, "xp_cost", cost);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Upgraded Passive Gold Generator to Level " + (lvl + 1) + "!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough TD EXP! Requires " + cost + " EXP.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 53 -> { // Sell all towers (asks first)
                    plugin.getTowerManager().openSellAllGUI(player);
                    return;
                }
                case 40 -> { // Vote for Armageddon
                    if (clickedItem.getType() != org.bukkit.Material.WITHER_SKELETON_SKULL) return;
                    player.closeInventory();
                    gm.toggleArmageddonVote(player);
                    return;
                }
                case 10 -> { // Sword Upgrade
                    gm.upgradeSword(player);
                }
                case 11 -> { // Bow Upgrade
                    int lvl = gm.getBowLevel(uuid);
                    if (lvl >= 3) {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Your bow is already at max level!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                        return;
                    }
                    int cost = lvl == 1 ? plugin.getConfig().getInt("upgrades.bow.upgrade-costs.level2", 150) : plugin.getConfig().getInt("upgrades.bow.upgrade-costs.level3", 450);
                    if (gm.getExp(uuid) >= cost) {
                        gm.removeExp(uuid, cost);
                        gm.setBowLevel(uuid, lvl + 1);
                        gm.logPlayerAction(uuid, "player_upgrade", "upgrade", "bow", "level", lvl + 1, "xp_cost", cost);
                        gm.giveStarterWeapons(player);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Upgraded bow to Level " + (lvl + 1) + "!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_ANVIL_USE, 1.0f, 1.0f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough TD EXP! Requires " + cost + " EXP.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 12 -> { // Overcharge Spell
                    int mult = gm.getNextSpellMultiplier(uuid, "OVERCHARGE");
                    int cost = plugin.getConfig().getInt("spells.overcharge.cost", 250) * mult;
                    int duration = plugin.getConfig().getInt("spells.overcharge.duration", 10);
                    String arena = gm.getPlayerArena(uuid);
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "OVERCHARGE", mult, cost);
                        gm.castSpell(arena, "OVERCHARGE", duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Spell: Overcharge on your track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 13 -> { // Freeze Spell
                    long freezeCd = gm.getFreezeCooldownRemaining(uuid);
                    if (freezeCd > 0) {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Freeze is on cooldown for "
                                + GameClock.toSecondsCeil(freezeCd) + "s!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                        return;
                    }
                    int mult = gm.getNextSpellMultiplier(uuid, "FREEZE");
                    int cost = plugin.getConfig().getInt("spells.freeze.cost", 200) * mult;
                    int duration = plugin.getConfig().getInt("spells.freeze.duration", 10);
                    String arena = gm.getPlayerArena(uuid);
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "FREEZE", mult, cost);
                        gm.castSpell(arena, "FREEZE", duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Spell: Freeze on your track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 14 -> { // Damage Storm Spell
                    int mult = gm.getNextSpellMultiplier(uuid, "DAMAGE_STORM");
                    int cost = plugin.getConfig().getInt("spells.damage-storm.cost", 300) * mult;
                    int duration = plugin.getConfig().getInt("spells.damage-storm.duration", 10);
                    String arena = gm.getPlayerArena(uuid);
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "DAMAGE_STORM", mult, cost);
                        gm.castSpell(arena, "DAMAGE_STORM", duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Spell: Damage Storm on your track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 21 -> { // Haste Rush Sabotage (Cast on Opponent)
                    int mult = gm.getNextSpellMultiplier(uuid, "HASTE_RUSH");
                    int cost = plugin.getConfig().getInt("spells.haste-rush.cost", 200) * mult;
                    int duration = plugin.getConfig().getInt("spells.haste-rush.duration", 6);
                    String playerArena = gm.getPlayerArena(uuid);
                    String targetArena = playerArena.equals("1") ? "2" : "1";
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "HASTE_RUSH", mult, cost);
                        gm.castSpell(targetArena, "HASTE_RUSH", duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Sabotage: Haste Rush on your opponent's track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 22 -> { // Tower EMP Sabotage (Cast on Opponent)
                    int mult = gm.getNextSpellMultiplier(uuid, "TOWER_EMP");
                    int cost = plugin.getConfig().getInt("spells.tower-emp.cost", 250) * mult;
                    int duration = plugin.getConfig().getInt("spells.tower-emp.duration", 6);
                    String playerArena = gm.getPlayerArena(uuid);
                    String targetArena = playerArena.equals("1") ? "2" : "1";
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "TOWER_EMP", mult, cost);
                        gm.castSpell(targetArena, "TOWER_EMP", duration);
                        gm.disableRandomTower(targetArena, duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Sabotage: Tower EMP on your opponent's track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 23 -> { // Slow Shield Sabotage (Cast on Opponent)
                    int mult = gm.getNextSpellMultiplier(uuid, "SLOW_SHIELD");
                    int cost = plugin.getConfig().getInt("spells.slow-shield.cost", 150) * mult;
                    int duration = plugin.getConfig().getInt("spells.slow-shield.duration", 10);
                    String playerArena = gm.getPlayerArena(uuid);
                    String targetArena = playerArena.equals("1") ? "2" : "1";
                    if (gm.hasGold(uuid, cost)) {
                        gm.removeGold(uuid, cost);
                        gm.recordSpellCast(uuid, "SLOW_SHIELD", mult, cost);
                        gm.castSpell(targetArena, "SLOW_SHIELD", duration);
                        player.sendMessage(org.bukkit.ChatColor.GREEN + "Activated Sabotage: Slow Shield on your opponent's track for " + duration + " seconds!");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.5f);
                    } else {
                        player.sendMessage(org.bukkit.ChatColor.RED + "Not enough Gold! Requires " + cost + " Gold.");
                        player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                    }
                }
                case 45 -> { // Back to spawner GUI
                    player.closeInventory();
                    org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                        plugin.getMobManager().openMobSpawnerGUI(player);
                    }, 1L);
                    player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_CHIME, 0.8f, 0.8f);
                    return;
                }
            }
            gm.openUpgradesGUI(player);
        }
    }

    @EventHandler
    public void onItemDamage(org.bukkit.event.player.PlayerItemDamageEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        if (player.getGameMode() == org.bukkit.GameMode.SURVIVAL || player.getGameMode() == org.bukkit.GameMode.ADVENTURE) {
            org.bukkit.Material type = event.getItem().getType();
            if (type == org.bukkit.Material.BOW || type == org.bukkit.Material.CROSSBOW || type.name().endsWith("_SWORD")) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
    public void onCompassInteract(org.bukkit.event.player.PlayerInteractEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        org.bukkit.inventory.ItemStack item = event.getItem();
        if (item == null) return;

        // Compass click handling
        if (item.getType() == org.bukkit.Material.COMPASS && item.hasItemMeta()) {
            if (event.getHand() == org.bukkit.inventory.EquipmentSlot.OFF_HAND) return;
            org.bukkit.event.block.Action action = event.getAction();
            String worldName = player.getWorld().getName();

            // Post-match return compass: once a player's match has ENDED, the only compass they hold is
            // the "Return to Lobby" compass — any click sends them back to the lobby instead of tearing
            // them out of the world automatically. Guarded on match state so an active player holding the
            // matchmaking compass is never affected.
            com.pauljang.towerDefense.core.Match playerMatch =
                    plugin.getGameManager().getPlayerMatch(player.getUniqueId());
            if (!worldName.equals("lobby_world") && isLobbyCompass(item) && playerMatch != null
                    && playerMatch.getCurrentState() == com.pauljang.towerDefense.core.GameState.ENDED) {
                event.setCancelled(true);
                plugin.getGameManager().returnToLobbyFromMatch(player);
                return;
            }

            // Lobby World Behavior: either click opens the games/matchmaking GUI (no teleport forward)
            if (worldName.equals("lobby_world")) {
                event.setCancelled(true);
                if (action == org.bukkit.event.block.Action.RIGHT_CLICK_AIR || action == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                        || action == org.bukkit.event.block.Action.LEFT_CLICK_AIR || action == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) {
                    plugin.getGameManager().openGamesGUI(player);
                }
                return;
            }
            
            // Game World Behavior (before active match)
            if (worldName.equals("game_world") && plugin.getGameManager().getCurrentState() != com.pauljang.towerDefense.core.GameState.ACTIVE) {
                // RIGHT-CLICK: Teleport player forward 8 blocks horizontally
                if (action == org.bukkit.event.block.Action.RIGHT_CLICK_AIR || action == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
                    event.setCancelled(true);
                    
                    Location start = player.getLocation().add(0, 0.5, 0); // start slightly above feet to avoid ground collision
                    double yawRad = Math.toRadians(player.getLocation().getYaw());
                    double dx = -Math.sin(yawRad);
                    double dz = Math.cos(yawRad);
                    org.bukkit.util.Vector dir = new org.bukkit.util.Vector(dx, 0.0, dz).normalize();
                    
                    double distance = 8.0;
                    org.bukkit.util.RayTraceResult rayTrace = player.getWorld().rayTraceBlocks(start, dir, distance, org.bukkit.FluidCollisionMode.NEVER, true);
                    Location targetLoc;
                    if (rayTrace != null && rayTrace.getHitBlock() != null) {
                        targetLoc = rayTrace.getHitPosition().toLocation(player.getWorld()).subtract(dir.multiply(0.5));
                    } else {
                        targetLoc = start.clone().add(dir.multiply(distance));
                    }
                    targetLoc.subtract(0, 0.5, 0); // adjust back to feet level
                    targetLoc.setYaw(player.getLocation().getYaw());
                    targetLoc.setPitch(player.getLocation().getPitch());

                    // Ensure target location is safe from clipping
                    if (targetLoc.getBlock().getType().isSolid() || targetLoc.clone().add(0, 1, 0).getBlock().getType().isSolid()) {
                        int attempts = 0;
                        while ((targetLoc.getBlock().getType().isSolid() || targetLoc.clone().add(0, 1, 0).getBlock().getType().isSolid()) && attempts < 5) {
                            targetLoc.add(0, 1, 0);
                            attempts++;
                        }
                    }
                    
                    player.teleport(targetLoc);
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);
                    player.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, player.getLocation(), 15, 0.5, 0.5, 0.5, 0.1);
                    return;
                }
                
                // LEFT-CLICK: Return to lobby
                if (action == org.bukkit.event.block.Action.LEFT_CLICK_AIR || action == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) {
                    event.setCancelled(true);
                    org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
                    if (lobbyWorld != null) {
                        player.teleport(lobbyWorld.getSpawnLocation());
                        player.sendMessage(org.bukkit.ChatColor.YELLOW + "Returned to the lobby.");
                    }
                    return;
                }
            }
        }
    }

    @EventHandler
    public void onPlayerInteract(org.bukkit.event.player.PlayerInteractEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        org.bukkit.inventory.ItemStack item = event.getItem();
        if (item == null) return;

        // Queue Map Vote paper: any click opens the player's active map-vote panel (or tells them it
        // hasn't started yet). The item is only held while in the multiplayer queue.
        if (plugin.getQueueManager().isVoteItem(item)) {
            event.setCancelled(true);
            com.pauljang.towerDefense.core.QueueManager.VotingSession session =
                    plugin.getQueueManager().getSession(player.getUniqueId());
            if (session != null) {
                session.openGUI(player);
                player.playSound(player.getLocation(), org.bukkit.Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            } else {
                player.sendMessage(org.bukkit.ChatColor.YELLOW + "Map voting hasn't started yet — waiting for more players to join the queue.");
            }
            return;
        }

        // Custom bow / crossbow shooting with zero arrows in inventory
        if (item.getType() == org.bukkit.Material.BOW || item.getType() == org.bukkit.Material.CROSSBOW) {
            org.bukkit.event.block.Action action = event.getAction();
            if (action == org.bukkit.event.block.Action.RIGHT_CLICK_AIR || action == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
                if (plugin.getGameManager().getCurrentState() != com.pauljang.towerDefense.core.GameState.ACTIVE) {
                    return;
                }
                
                if (player.hasCooldown(item.getType())) {
                    return;
                }
                
                event.setCancelled(true);
                
                int bowLevel = plugin.getGameManager().getBowLevel(player.getUniqueId());
                int cooldownTicks = 15; // default bow: 15 ticks (0.75s)
                
                if (item.getType() == org.bukkit.Material.CROSSBOW) {
                    cooldownTicks = bowLevel == 3 ? 8 : 10; // Level 3: 8 ticks (0.4s), Level 2: 10 ticks (0.5s)
                }

                player.setCooldown(item.getType(), cooldownTicks);
                
                org.bukkit.util.Vector direction = player.getEyeLocation().getDirection();
                org.bukkit.Location spawnLoc = player.getEyeLocation().add(direction.clone().multiply(1.2));
                
                org.bukkit.entity.Arrow arrow = spawnLoc.getWorld().spawn(spawnLoc, org.bukkit.entity.Arrow.class);
                arrow.setShooter(player);
                arrow.setVelocity(direction.multiply(2.5));
                arrow.setPickupStatus(org.bukkit.entity.AbstractArrow.PickupStatus.DISALLOWED);

                // Set arrow damage based on bow level
                double arrowDamage = switch (bowLevel) {
                    case 1 -> 4.0;  // Bow
                    case 2 -> 6.0;  // Crossbow with Quick Charge I
                    case 3 -> 8.0;  // Crossbow with Quick Charge III + Piercing IV
                    default -> 4.0;
                };
                arrow.setDamage(arrowDamage);

                if (item.getType() == org.bukkit.Material.CROSSBOW) {
                    player.playSound(player.getLocation(), org.bukkit.Sound.ITEM_CROSSBOW_SHOOT, 1.0f, 1.0f);
                    if (bowLevel == 3) {
                        arrow.setPierceLevel(4);
                    }
                } else {
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_ARROW_SHOOT, 1.0f, 1.0f);
                }
            }
            return;
        }

        if (!item.hasItemMeta()) return;

        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta == null || !meta.hasDisplayName()) return;

        String displayName = meta.getDisplayName();
        if (displayName.equals(org.bukkit.ChatColor.LIGHT_PURPLE + "" + org.bukkit.ChatColor.BOLD + "Mob Spawner Menu")) {
            event.setCancelled(true);
            if (event.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_AIR || event.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
                plugin.getMobManager().openMobSpawnerGUI(player);
            }
        } else if (displayName.equals(org.bukkit.ChatColor.GOLD + "" + org.bukkit.ChatColor.BOLD + "Player Upgrades Menu")) {
            event.setCancelled(true);
            if (event.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_AIR || event.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
                plugin.getGameManager().openUpgradesGUI(player);
            }
        }
    }

    @EventHandler
    public void onPlayerDropItem(org.bukkit.event.player.PlayerDropItemEvent event) {
        org.bukkit.inventory.ItemStack item = event.getItemDrop().getItemStack();
        if (isLobbyCompass(item)) {
            event.setCancelled(true);
            return;
        }
        if (plugin.getQueueManager().isVoteItem(item)) {
            event.setCancelled(true);
            return;
        }
        if (item.hasItemMeta()) {
            org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                String name = meta.getDisplayName();
                if (name.equals(org.bukkit.ChatColor.LIGHT_PURPLE + "" + org.bukkit.ChatColor.BOLD + "Mob Spawner Menu") ||
                    name.equals(org.bukkit.ChatColor.GOLD + "" + org.bukkit.ChatColor.BOLD + "Player Upgrades Menu")) {
                    event.setCancelled(true);
                }
            }
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.HIGH)
    public void onEntityDamageByEntity(org.bukkit.event.entity.EntityDamageByEntityEvent event) {
        org.bukkit.entity.Entity victim = event.getEntity();

        // Wardens are velocity-driven track mobs; cancel any damage they deal (notably the sonic
        // boom) so they never blast allied mobs walking the same path.
        if (event.getDamager() instanceof org.bukkit.entity.Warden warden
                && warden.getPersistentDataContainer().has(TDKeys.MOB, PersistentDataType.BYTE)) {
            event.setCancelled(true);
            return;
        }

        // Prevent players from hurting each other (PvP prevention)
        if (victim instanceof org.bukkit.entity.Player) {
            org.bukkit.entity.Entity damager = event.getDamager();
            org.bukkit.entity.Player attacker = null;

            if (damager instanceof org.bukkit.entity.Player p) {
                attacker = p;
            } else if (damager instanceof org.bukkit.entity.Projectile proj) {
                if (proj.getShooter() instanceof org.bukkit.entity.Player p) {
                    attacker = p;
                }
            } else if (damager instanceof org.bukkit.entity.AreaEffectCloud cloud) {
                if (cloud.getSource() instanceof org.bukkit.entity.Player p) {
                    attacker = p;
                }
            } else if (damager instanceof org.bukkit.entity.ThrownPotion potion) {
                if (potion.getShooter() instanceof org.bukkit.entity.Player p) {
                    attacker = p;
                }
            }

            if (attacker != null) {
                event.setCancelled(true);
                return;
            }
        }

        NamespacedKey tdKey = TDKeys.MOB;

        // Only run checks for custom TD Mobs (includes both mobs and mounts)
        if (!victim.getPersistentDataContainer().has(tdKey, PersistentDataType.BYTE)) {
            return;
        }

        // Block damage to MOUNTS: if this victim carries a TD-mob rider, it's the mount (e.g. a horse a
        // skeleton rides) and players must hit the rider instead. Do NOT blanket-cancel on ANY passenger,
        // or invisible mobs (which carry an armor-stand health bar) and spiders that spawn with a vanilla
        // skeleton jockey become undamageable — the reported "can't hit the first spider" bug. Only a
        // passenger that is itself a TD mob marks the victim as a mount to protect.
        boolean carriesTdRider = false;
        for (org.bukkit.entity.Entity passenger : victim.getPassengers()) {
            if (passenger.getPersistentDataContainer().has(tdKey, PersistentDataType.BYTE)) {
                carriesTdRider = true;
                break;
            }
        }
        if (carriesTdRider) {
            event.setCancelled(true);
            return;
        }

        // Determine the player responsible for the attack (melee or ranged/potions)
        org.bukkit.entity.Player attacker = null;
        org.bukkit.entity.Entity damager = event.getDamager();

        if (damager instanceof org.bukkit.entity.Player p) {
            attacker = p;
        } else if (damager instanceof org.bukkit.entity.Projectile proj) {
            if (proj.getShooter() instanceof org.bukkit.entity.Player p) {
                attacker = p;
            }
        } else if (damager instanceof org.bukkit.entity.AreaEffectCloud cloud) {
            if (cloud.getSource() instanceof org.bukkit.entity.Player p) {
                attacker = p;
            }
        } else if (damager instanceof org.bukkit.entity.ThrownPotion potion) {
            if (potion.getShooter() instanceof org.bukkit.entity.Player p) {
                attacker = p;
            }
        }

        if (attacker != null) {
            NamespacedKey arenaKey = TDKeys.ARENA;
            String mobArena = victim.getPersistentDataContainer().get(arenaKey, PersistentDataType.STRING);
            if (mobArena == null) mobArena = "1";

            String playerArena = plugin.getGameManager().getPlayerArena(attacker.getUniqueId());

            // Players can ONLY damage mobs on their OWN track (where they placed towers to defend)
            // Cancel if trying to hit a mob on the OPPONENT's track (where they sent the mobs)
            if (!mobArena.equals(playerArena)) {
                event.setCancelled(true);
            } else {
                // Credit the player with the weapon damage they land (end-of-game stats).
                plugin.getGameManager().recordDamageDealt(attacker.getUniqueId(), event.getFinalDamage());
            }
        }
    }

    @EventHandler
    public void onSlimeSplit(org.bukkit.event.entity.SlimeSplitEvent event) {
        event.setCancelled(true);
    }

    @EventHandler
    public void onPlayerQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        plugin.getGameManager().handlePlayerDisconnect(event.getPlayer());
        plugin.getGameManager().checkMatchServerAbandoned();
        org.bukkit.entity.Player player = event.getPlayer();
        if (player.getWorld().getName().equals("game_world")) {
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                plugin.getGameManager().checkGameStopConditions();
            }, 1L);
        }
    }

    @EventHandler
    public void onPlayerKick(org.bukkit.event.player.PlayerKickEvent event) {
        plugin.getGameManager().handlePlayerDisconnect(event.getPlayer());
        plugin.getGameManager().checkMatchServerAbandoned();
    }

    @EventHandler
    public void onPlayerInteractEntity(org.bukkit.event.player.PlayerInteractEntityEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        org.bukkit.entity.Entity clicked = event.getRightClicked();

        // Check if we are in LOBBY state
        if (plugin.getGameManager().getCurrentState() != com.pauljang.towerDefense.core.GameState.LOBBY) {
            return;
        }

        // Check if player clicked a lobby NPC (e.g. Villager or ArmorStand)
        if (clicked instanceof org.bukkit.entity.Villager || clicked instanceof org.bukkit.entity.ArmorStand) {
            // Check if they are in the lobby world
            if (clicked.getWorld().getName().equals("lobby_world")) {
                event.setCancelled(true);
                plugin.getGameManager().toggleQueue(player);
            }
        }
    }

    @EventHandler
    public void onPlayerDamage(org.bukkit.event.entity.EntityDamageEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.Player player)) return;
        String worldName = player.getWorld().getName();
        org.bukkit.event.entity.EntityDamageEvent.DamageCause cause = event.getCause();

        // The void never damages players; it bounces them back to safety instead.
        if (cause == org.bukkit.event.entity.EntityDamageEvent.DamageCause.VOID) {
            event.setCancelled(true);
            if (worldName.equals("lobby_world")) {
                org.bukkit.World lobbyWorld = org.bukkit.Bukkit.getWorld("lobby_world");
                if (lobbyWorld != null) player.teleport(lobbyWorld.getSpawnLocation());
            } else {
                String arena = plugin.getGameManager().getPlayerArena(player.getUniqueId());
                java.util.List<Location> waypoints = plugin.getWaypointConfigManager().getWaypoints(arena);
                if (waypoints != null && !waypoints.isEmpty()) {
                    player.teleport(waypoints.get(0).clone().add(0, 1, 0));
                } else {
                    player.teleport(player.getWorld().getSpawnLocation());
                }
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);
            }
            return;
        }

        // Players are fully invulnerable to everything (other than the void bounce above), in every
        // world — no fire, no mob melee, no fall damage, nothing.
        event.setCancelled(true);
    }

    @EventHandler
    public void onFoodLevelChange(org.bukkit.event.entity.FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof org.bukkit.entity.Player) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.LOW)
    public void onGoldBarrelClick(org.bukkit.event.player.PlayerInteractEntityEvent event) {
        if (event.getHand() != org.bukkit.inventory.EquipmentSlot.HAND) return; // ignore off-hand duplicate
        if (plugin.getTowerManager().handleBarrelClick(event.getPlayer(), event.getRightClicked())) {
            event.setCancelled(true);
        }
    }

    /** A click on a mob that is part of a tower's design, such as the Gambling Tower's villager, counts as a click on the tower. */
    @EventHandler
    public void onTowerDecorationClick(org.bukkit.event.player.PlayerInteractEntityEvent event) {
        for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
            if (!tower.getDecorations().contains(event.getRightClicked())) continue;
            event.setCancelled(true); // no trading
            if (event.getHand() != org.bukkit.inventory.EquipmentSlot.HAND) return; // ignore off-hand duplicate
            org.bukkit.entity.Player player = event.getPlayer();
            if (plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()).equals(plugin.getGameManager().getPlayerArena(player.getUniqueId()))) {
                plugin.getTowerManager().openManageTowerGUI(player, tower.getPlotId());
            }
            return;
        }
    }

    @EventHandler
    public void onPlayerRideGhast(org.bukkit.event.player.PlayerInteractEntityEvent event) {
        org.bukkit.entity.Entity clicked = event.getRightClicked();
        if (clicked instanceof org.bukkit.entity.HappyGhast ghast) {
            for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
                if (ghast.equals(tower.getSpawnedGhast())) {
                    event.setCancelled(true);
                    
                    String playerArena = plugin.getGameManager().getPlayerArena(event.getPlayer().getUniqueId());
                    String plotArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                    if (!playerArena.equals(plotArena)) {
                        event.getPlayer().sendMessage(org.bukkit.ChatColor.RED + "You cannot ride the opponent's Ghast!");
                        return;
                    }

                    // Only the tower owner can mount the Happy Ghast
                    java.util.UUID ownerId = tower.getOwnerId();
                    if (ownerId != null && !ownerId.equals(event.getPlayer().getUniqueId())) {
                        event.getPlayer().sendMessage(org.bukkit.ChatColor.RED + "Only the player who placed this tower can ride the Happy Ghast!");
                        return;
                    }

                    ghast.addPassenger(event.getPlayer());
                    ghast.setAI(true);
                    event.getPlayer().sendMessage(org.bukkit.ChatColor.GREEN + "You are now riding the Happy Ghast! Look to steer. Left-click to shoot!");
                    return;
                }
            }
        }
    }

    @EventHandler
    public void onPlayerLeftClick(org.bukkit.event.player.PlayerAnimationEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        if (player.getVehicle() instanceof org.bukkit.entity.HappyGhast ghast) {
            for (com.pauljang.towerDefense.towers.Tower tower : plugin.getTowerManager().getPlacedTowers().values()) {
                if (ghast.equals(tower.getSpawnedGhast())) {
                    if (player.hasCooldown(org.bukkit.Material.COMPASS)) {
                        return;
                    }
                    
                    int cooldownTicks = 50 - (tower.getLevel() - 1) * 10; // Tier 1: 50, Tier 2: 40, Tier 3: 30
                    player.setCooldown(org.bukkit.Material.COMPASS, cooldownTicks);
                    
                    org.bukkit.util.Vector dir = player.getEyeLocation().getDirection();
                    org.bukkit.Location spawnLoc = ghast.getLocation().add(dir.clone().multiply(3.0));
                    
                    org.bukkit.entity.LargeFireball fireball = spawnLoc.getWorld().spawn(spawnLoc, org.bukkit.entity.LargeFireball.class, fb -> {
                        fb.setShooter(player);
                        fb.setDirection(dir);
                        fb.setIsIncendiary(false);
                        fb.setYield(0.0f);
                        fb.setMetadata("td_happy_fireball", new org.bukkit.metadata.FixedMetadataValue(plugin, tower));
                    });
                    
                    ghast.getWorld().playSound(ghast.getLocation(), org.bukkit.Sound.ENTITY_GHAST_SHOOT, 1.0f, 1.0f);
                    break;
                }
            }
        }
    }

    @EventHandler
    public void onWorldChange(org.bukkit.event.player.PlayerChangedWorldEvent event) {
        org.bukkit.entity.Player player = event.getPlayer();
        String fromWorld = event.getFrom().getName();
        String toWorld = player.getWorld().getName();
        
        if (toWorld.equals("game_world")) {
            if (plugin.getGameManager().getCurrentState() == com.pauljang.towerDefense.core.GameState.LOBBY) {
                plugin.getGameManager().giveLobbyItems(player);
                player.setGameMode(org.bukkit.GameMode.ADVENTURE);
                player.setAllowFlight(true);
            }
            plugin.getGameManager().checkGameStartConditions();
        } else if (toWorld.equals("lobby_world")) {
            plugin.getGameManager().giveLobbyItems(player);
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.setAllowFlight(true);
        }
        
        if (fromWorld.equals("game_world")) {
            plugin.getGameManager().checkGameStopConditions();
        }
        // Switching dimensions/worlds must never leave a player without their interaction compass
        plugin.getGameManager().ensureCompass(player);
        plugin.getGameManager().updateTabNames();
    }

    @EventHandler
    public void onPlayerSwapHandItems(org.bukkit.event.player.PlayerSwapHandItemsEvent event) {
        event.setCancelled(true);
    }

    @EventHandler
    public void onInventoryDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (event.getInventorySlots().contains(40) || event.getRawSlots().contains(45)) {
            event.setCancelled(true);
        }
    }

    // Safety net: Bombardier TNT is spawned with yield 0; if a build still produces a block
    // list, make sure no terrain is destroyed.
    @EventHandler
    public void onEntityExplode(org.bukkit.event.entity.EntityExplodeEvent event) {
        if (event.getEntity().hasMetadata("td_bombardier")) {
            event.blockList().clear();
        }
    }

    @EventHandler
    public void onProjectileHit(org.bukkit.event.entity.ProjectileHitEvent event) {
        // Scatter arrows (the only ones without a shooter) fly through invisible mobs: only Fire Towers can touch those.
        if (event.getEntity() instanceof org.bukkit.entity.Arrow towerArrow && towerArrow.getShooter() == null
                && event.getHitEntity() instanceof org.bukkit.entity.Mob mob
                && com.pauljang.towerDefense.towers.TowerManager.isUnseen(mob)) {
            event.setCancelled(true);
            return;
        }

        // Spent player/tower arrows that land on the ground should disappear quickly instead of
        // littering the track. Remove shortly after a block hit (entity hits already despawn arrows).
        if (event.getEntity() instanceof org.bukkit.entity.Arrow landedArrow && event.getHitBlock() != null) {
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (landedArrow.isValid()) landedArrow.remove();
            }, 20L);
        }

        if (event.getEntity() instanceof org.bukkit.entity.LargeFireball fireball) {
            if (fireball.hasMetadata("td_happy_fireball")) {
                if (event.getHitEntity() instanceof org.bukkit.entity.Player) {
                    event.setCancelled(true);
                    return;
                }
                java.util.List<org.bukkit.metadata.MetadataValue> metadata = fireball.getMetadata("td_happy_fireball");
                if (!metadata.isEmpty()) {
                    org.bukkit.metadata.MetadataValue val = metadata.get(0);
                    if (val.value() instanceof com.pauljang.towerDefense.towers.Tower tower) {
                        plugin.getTowerManager().explodeFireball(tower, fireball);
                    }
                }
            }
        }
    }

    @EventHandler
    public void onEntityDismount(org.bukkit.event.entity.EntityDismountEvent event) {
        if (event.getDismounted() instanceof org.bukkit.entity.HappyGhast ghast) {
            ghast.setAI(false);
            ghast.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
            // Teleport back to the same spot 2 ticks later to counteract any drift from dismount physics
            org.bukkit.Location freezeLoc = ghast.getLocation().clone();
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (ghast.isValid()) {
                    ghast.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                    ghast.teleport(freezeLoc);
                }
            }, 2L);
        }
    }

    @EventHandler
    public void onBlockFade(org.bukkit.event.block.BlockFadeEvent event) {
        org.bukkit.Material type = event.getBlock().getType();
        if (type == org.bukkit.Material.ICE || type == org.bukkit.Material.FROSTED_ICE || type == org.bukkit.Material.SNOW) {
            event.setCancelled(true);
        }
    }

    // When a Beehive is upgraded, clear its current swarm so the tower ticker instantly
    // resummons a fresh swarm at the new path's count/size.
    private void respawnBeesOnUpgrade(com.pauljang.towerDefense.towers.Tower tower) {
        if (tower.getType() != com.pauljang.towerDefense.towers.TowerType.BEEHIVE) return;
        for (org.bukkit.entity.Bee bee : tower.getSpawnedBees()) {
            if (bee != null && bee.isValid()) bee.remove();
        }
        tower.getSpawnedBees().clear();
    }

    private boolean isLobbyCompass(org.bukkit.inventory.ItemStack item) {
        if (item == null || item.getType() != org.bukkit.Material.COMPASS || !item.hasItemMeta()) {
            return false;
        }
        org.bukkit.inventory.meta.ItemMeta meta = item.getItemMeta();
        if (meta == null || !meta.hasDisplayName()) {
            return false;
        }
        String displayName = org.bukkit.ChatColor.stripColor(meta.getDisplayName());
        return displayName.equals("Game Selector") || displayName.equals("Return to Lobby");
    }

    private void logTowerUpgrade(org.bukkit.entity.Player player, com.pauljang.towerDefense.towers.Tower tower, int cost) {
        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_upgrade",
                "plot", tower.getPlotId(), "tower", tower.getType().name().toLowerCase(), "path", tower.getPathId(),
                "level", tower.getLevel(), "gold_cost", cost);
    }
}


