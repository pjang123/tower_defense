package com.pauljang.towerDefense.towers;

import com.pauljang.towerDefense.core.GameClock;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.TDKeys;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.ChatColor;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.structure.Structure;
import org.bukkit.util.BlockVector;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.block.structure.Mirror;
import java.io.File;
import java.util.Random;

import java.util.HashMap;
import java.util.Map;

public class TowerManager {

    private final TowerDefense plugin;
    private final Map<String, Tower> placedTowers = new HashMap<>();
    // Tower type a player is choosing an upgrade path for (set when the path picker GUI opens)
    private final Map<java.util.UUID, TowerType> pendingPathChoice = new HashMap<>();

    // HappyGhast#setHarnessed(boolean) (Paper 1.21.5+) resolved once at class load instead of on
    // every ghast-tower placement. Null when the running server predates the API.
    private static final java.lang.reflect.Method SET_HARNESSED_METHOD = resolveSetHarnessed();

    private static java.lang.reflect.Method resolveSetHarnessed() {
        try {
            return org.bukkit.entity.HappyGhast.class.getMethod("setHarnessed", boolean.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    public TowerManager(TowerDefense plugin) {
        this.plugin = plugin;
        startTowerTicker();
    }

    public boolean hasTower(String plotId) {
        return placedTowers.containsKey(plotId);
    }

    public void placeTower(String plotId, TowerType type) {
        placeTower(plotId, type, null);
    }

    public void placeTower(String plotId, TowerType type, java.util.UUID ownerId) {
        placeTower(plotId, type, ownerId, null);
    }

    public void placeTower(String plotId, TowerType type, java.util.UUID ownerId, String pathId) {
        // Remove existing tower if any
        if (hasTower(plotId)) {
            removeTower(plotId);
        }

        Location center = plugin.getPlotConfigManager().getPlotCenter(plotId);
        if (center == null) return;

        // Clean up only ghost armor stands (not belonging to any currently placed tower) within a 5-block radius
        center.getWorld().getNearbyEntities(center, 5.0, 5.0, 5.0).stream()
            .filter(e -> e instanceof ArmorStand)
            .filter(as -> {
                for (Tower activeTower : placedTowers.values()) {
                    if (activeTower.getHolograms().contains(as) || activeTower.getLandmines().contains(as)) {
                        return false;
                    }
                }
                return true;
            })
            .forEach(org.bukkit.entity.Entity::remove);

        Tower tower = new Tower(plotId, center, type);
        tower.setPathId(pathId);
        tower.setOwnerId(ownerId);

        // If an EMP is currently active in this arena, the freshly placed tower starts disabled
        // for the remainder of the EMP window so it can't be used to dodge the disruption.
        String empArena = plugin.getPlotConfigManager().getPlotArena(plotId);
        long empEnd = plugin.getGameManager().getSpellEndTime(empArena, "TOWER_EMP");
        if (empEnd > 0L) {
            tower.setDisabledUntil(empEnd);
        }

        placedTowers.put(plotId, tower);

        buildTowerStructure(tower);
        updateHologram(tower);

        if (type == TowerType.REDSTONE) {
            updateAllTowerHologramsInArena(plugin.getPlotConfigManager().getPlotArena(plotId));
        }
    }

    public void buildTowerStructure(Tower tower) {
        Location center = tower.getCenterLocation();
        TowerType type = tower.getType();
        int level = tower.getLevel();

        // 1. Clear old structure blocks if they exist
        clearTowerBlocks(tower);

        // 2. Try loading level-specific NBT structure (e.g., structures/archer_1.nbt).
        // Path towers may provide per-path variants (e.g., structures/turret_gatling_1.nbt).
        String fileName = plugin.getTowerConfigManager().getStructureFile(type);
        File pathSpecificFile = tower.hasPath()
                ? new File(plugin.getDataFolder(), "structures/" + fileName + "_" + tower.getPathId() + "_" + level + ".nbt")
                : null;
        File levelSpecificFile = new File(plugin.getDataFolder(), "structures/" + fileName + "_" + level + ".nbt");
        File genericFile = new File(plugin.getDataFolder(), "structures/" + fileName + ".nbt");
        File targetFile = (pathSpecificFile != null && pathSpecificFile.exists()) ? pathSpecificFile
                : levelSpecificFile.exists() ? levelSpecificFile
                : (genericFile.exists() ? genericFile : null);
        
        Structure structure = null;
        if (targetFile != null) {
            try {
                structure = org.bukkit.Bukkit.getStructureManager().loadStructure(targetFile);
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to load structure file: " + targetFile.getName() + " - " + e.getMessage());
            }
        }

        if (structure != null) {
            BlockVector size = structure.getSize();
            tower.setStructureSize(size);
            
            int sizeX = size.getBlockX();
            int sizeY = size.getBlockY();
            int sizeZ = size.getBlockZ();
            
            Location placementLoc = center.clone().subtract(sizeX / 2, 0, sizeZ / 2).add(0, 1, 0);
            java.util.Map<org.bukkit.block.Block, org.bukkit.block.data.BlockData> neighbours = stairsAround(placementLoc, size);
            try {
                structure.place(placementLoc, true, StructureRotation.NONE, Mirror.NONE, 0, 1.0f, new Random(),
                        java.util.List.of(), java.util.List.of((region, x, y, z, entity, allowed) -> {
                            // Mobs saved with the design are only there for show.
                            entity.setInvulnerable(true);
                            entity.setSilent(true);
                            entity.setGravity(false);
                            if (entity instanceof org.bukkit.entity.LivingEntity living) {
                                living.setAI(false);
                                living.setCollidable(false);
                                living.setRemoveWhenFarAway(false);
                            }
                            entity.getPersistentDataContainer().set(TDKeys.TOWER_PET, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
                            tower.getDecorations().add(entity);
                            return true;
                        }));
                // Minecraft connects stairs that touch. Put the neighbours' stairs and this tower's own back as they were designed.
                neighbours.forEach((block, data) -> block.setBlockData(data, false));
                for (org.bukkit.block.BlockState design : structure.getPalettes().isEmpty() ? java.util.List.<org.bukkit.block.BlockState>of() : structure.getPalettes().get(0).getBlocks()) {
                    if (!(design.getBlockData() instanceof org.bukkit.block.data.type.Stairs)) continue;
                    placementLoc.clone().add(design.getX(), design.getY(), design.getZ()).getBlock().setBlockData(design.getBlockData(), false);
                }
            } catch (Exception e) {
                plugin.getLogger().severe("Failed to place structure " + type.name() + " (Level " + level + "): " + e.getMessage());
                e.printStackTrace();
            }
        } else {
            // Fallback default 3-block multiblock
            tower.setStructureSize(null);
            org.bukkit.Material baseMat = type.getBaseMaterial();
            org.bukkit.Material midMat = type.getMiddleMaterial();
            org.bukkit.Material topMat = type.getBlockMaterial();
            
            center.clone().add(0, 1, 0).getBlock().setType(baseMat.isBlock() ? baseMat : org.bukkit.Material.SOUL_SAND, false);
            center.clone().add(0, 2, 0).getBlock().setType(midMat.isBlock() ? midMat : org.bukkit.Material.NETHERRACK, false);
            center.clone().add(0, 3, 0).getBlock().setType(topMat.isBlock() ? topMat : org.bukkit.Material.RED_NETHER_BRICKS, false);
        }
        
        isolateTowerBlocks(center, tower.getStructureSize());
        clearNearbyDroppedItemsLater(center);

        // Dripstone T2+ hazards are now spawned dynamically by the ticker (tickDripstoneHazards),
        // landmine-style. Here we only clear any previously-spawned hazard displays on rebuild.
        for (org.bukkit.entity.BlockDisplay display : tower.getHazardDisplays()) {
            if (display != null && display.isValid()) display.remove();
        }
        tower.getHazardDisplays().clear();
        tower.getLandmines().removeIf(s -> s == null || !s.isValid());

        // Owner-name prefix applied to spawned Golems/Ghasts (e.g. "Steve's Iron Golem").
        String ownerPrefix = "";
        if (tower.getOwnerId() != null) {
            String ownerName = org.bukkit.Bukkit.getOfflinePlayer(tower.getOwnerId()).getName();
            if (ownerName != null) {
                ownerPrefix = org.bukkit.ChatColor.GOLD + ownerName + "'s ";
            }
        }
        final String ownerNamePrefix = ownerPrefix;

        // Handle Golem and Happy Ghast entity spawns
        if (type == TowerType.GOLEM) {
            if (tower.getSpawnedGolem() != null && tower.getSpawnedGolem().isValid()) {
                tower.getSpawnedGolem().remove();
            }
            
            String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            // Spawn at the nearest path waypoint inside the tower's radius so the golem patrols its own lane.
            java.util.List<Location> inRangeTrack = getTrackLocationsWithinRange(tower);
            Location spawnLoc;
            if (!inRangeTrack.isEmpty()) {
                Location nearest = inRangeTrack.get(0);
                double bestSq = nearest.distanceSquared(center);
                for (Location l : inRangeTrack) {
                    double dSq = l.distanceSquared(center);
                    if (dSq < bestSq) {
                        bestSq = dSq;
                        nearest = l;
                    }
                }
                spawnLoc = nearest.clone().add(0, 1.0, 0);
            } else {
                java.util.List<Location> wps = plugin.getWaypointConfigManager().getWaypoints(towerArena);
                spawnLoc = (!wps.isEmpty()) ? wps.get(0).clone().add(0, 1.0, 0) : center.clone().add(0, 1.5, 0);
            }
            
            org.bukkit.entity.LivingEntity golem = null;
            if (level == 1) {
                try {
                    org.bukkit.entity.EntityType typeEnum = org.bukkit.entity.EntityType.valueOf("COPPER_GOLEM");
                    org.bukkit.entity.Entity spawnedEnt = center.getWorld().spawn(spawnLoc, typeEnum.getEntityClass());
                    if (spawnedEnt instanceof org.bukkit.entity.LivingEntity le) {
                        golem = le;
                        if (golem instanceof org.bukkit.entity.Mob m) {
                            m.setAI(true);
                        }
                        golem.setInvulnerable(true);
                        golem.setGravity(true);
                        golem.setCollidable(false);
                        golem.setPersistent(true);
                        golem.setCustomName(ownerNamePrefix + org.bukkit.ChatColor.GOLD + "Copper Golem");
                        golem.setCustomNameVisible(true);
                    }
                } catch (Exception ignored) {
                    golem = center.getWorld().spawn(spawnLoc, org.bukkit.entity.IronGolem.class, g -> {
                        g.setAI(true);
                        g.setInvulnerable(true);
                        g.setGravity(true);
                        g.setCollidable(false);
                        g.setPersistent(true);
                        g.setCustomName(ownerNamePrefix + org.bukkit.ChatColor.GOLD + "Copper Golem");
                        setEntityScale(g, 0.6);
                        g.setCustomNameVisible(true);
                    });
                }
            } else {
                golem = center.getWorld().spawn(spawnLoc, org.bukkit.entity.IronGolem.class, g -> {
                    g.setAI(true);
                    g.setInvulnerable(true);
                    g.setGravity(true);
                    g.setCollidable(false);
                    g.setPersistent(true);
                    g.setCustomName(ownerNamePrefix + org.bukkit.ChatColor.GRAY + "Iron Golem");
                    setEntityScale(g, 1.0);
                    g.setCustomNameVisible(true);
                });
            }
            if (golem instanceof Mob m) {
                com.pauljang.towerDefense.entities.MobManager.stopThinking(m); // moveGolem walks it
                org.bukkit.attribute.AttributeInstance step = m.getAttribute(org.bukkit.attribute.Attribute.STEP_HEIGHT);
                if (step != null) step.setBaseValue(1.5);
            }
            golemWalks.remove(tower);
            tower.setSpawnedGolem(golem);
        } else if (type == TowerType.HAPPY_GHAST) {
            if (tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid()) {
                tower.getSpawnedGhast().getPassengers().clear();
                tower.getSpawnedGhast().remove();
            }
            double height = tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() : 4.0;
            Location spawnLoc = center.clone().add(0, height + 1.0, 0);
            
            org.bukkit.entity.HappyGhast ghast = center.getWorld().spawn(spawnLoc, org.bukkit.entity.HappyGhast.class, gh -> {
                gh.setAI(false);
                gh.setInvulnerable(true);
                gh.setGravity(false);
                gh.setCollidable(false);
                gh.setPersistent(true);
                gh.setCustomName(ownerNamePrefix + org.bukkit.ChatColor.LIGHT_PURPLE + "Happy Ghast [Lvl " + level + "]");
                gh.setCustomNameVisible(true);
                setEntityScale(gh, 0.5);
            });
            tower.setSpawnedGhast(ghast);

            // Equip harness so the Happy Ghast can be ridden.
            // Approach 1: setHarnessed(boolean) direct API (Paper 1.21.5+), via the Method cached once
            // at class load (SET_HARNESSED_METHOD).
            boolean harnessApplied = false;
            if (SET_HARNESSED_METHOD == null) {
                plugin.getLogger().info("[HappyGhast] setHarnessed() not found, trying item equip");
            } else {
                try {
                    SET_HARNESSED_METHOD.invoke(ghast, true);
                    harnessApplied = true;
                    plugin.getLogger().info("[HappyGhast] Harness applied via setHarnessed()");
                } catch (java.lang.reflect.InvocationTargetException e) {
                    plugin.getLogger().warning("[HappyGhast] setHarnessed() threw: " + e.getCause());
                } catch (Exception e) {
                    plugin.getLogger().warning("[HappyGhast] setHarnessed() reflection error: " + e);
                }
            }

            // Approach 2: equip a colored harness item in the BODY slot (Happy Ghast wears it like
            // a saddle). There is no generic Material.HARNESS enum calling Material.valueOf("HARNESS")
            // threw IllegalArgumentException and left the ghast unsteerable. We must pick a concrete
            // colored variant; choose it by the ghast's arena (this plugin's team distinction) so the
            // harness also gives a clear visual team color: arena "2" -> RED, otherwise BLUE.
            if (!harnessApplied) {
                try {
                    String ghastArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                    org.bukkit.Material harnessMaterial = "2".equals(ghastArena)
                            ? org.bukkit.Material.RED_HARNESS
                            : org.bukkit.Material.BLUE_HARNESS;
                    org.bukkit.inventory.EntityEquipment eq = ghast.getEquipment();
                    if (eq != null) {
                        eq.setItem(org.bukkit.inventory.EquipmentSlot.BODY, new org.bukkit.inventory.ItemStack(harnessMaterial));
                        eq.setDropChance(org.bukkit.inventory.EquipmentSlot.BODY, 0.0f);
                        harnessApplied = true;
                        plugin.getLogger().info("[HappyGhast] " + harnessMaterial.name() + " applied via BODY slot");
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning("[HappyGhast] BODY slot equip failed: " + e);
                }
            }

            if (!harnessApplied) {
                plugin.getLogger().warning("[HappyGhast] All harness approaches failed â€” ghast will not be rideable. Check logs above for details.");
            }
        }

        // Push out any player who ended up inside the tower's bounding box (e.g. standing on the plot
        // while the structure was raised), teleporting them safely to the top of the tower.
        int boundsY = tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() : 3;
        int boundsX = tower.getStructureSize() != null ? tower.getStructureSize().getBlockX() : 1;
        int boundsZ = tower.getStructureSize() != null ? tower.getStructureSize().getBlockZ() : 1;
        Location boxCenter = center.clone().add(0, boundsY / 2.0, 0);
        for (org.bukkit.entity.Entity nearby : center.getWorld().getNearbyEntities(
                boxCenter, boundsX / 2.0 + 0.5, boundsY / 2.0 + 1.0, boundsZ / 2.0 + 0.5)) {
            if (nearby instanceof Player trapped) {
                Location top = center.clone().add(0, boundsY + 1, 0);
                top.setYaw(trapped.getLocation().getYaw()); // keep looking the same way
                top.setPitch(trapped.getLocation().getPitch());
                trapped.closeInventory(); // their menu may belong to a plot they are no longer standing at
                trapped.teleport(top);
                trapped.sendMessage(ChatColor.YELLOW + "You were moved to the top of the tower.");
            }
        }
    }

    /** The stairs right next to a tower that is about to be built. */
    private static java.util.Map<org.bukkit.block.Block, org.bukkit.block.data.BlockData> stairsAround(Location corner, BlockVector size) {
        java.util.Map<org.bukkit.block.Block, org.bukkit.block.data.BlockData> stairs = new java.util.HashMap<>();
        for (int x = -1; x <= size.getBlockX(); x++) {
            for (int z = -1; z <= size.getBlockZ(); z++) {
                if (x >= 0 && x < size.getBlockX() && z >= 0 && z < size.getBlockZ()) continue; // the tower itself
                for (int y = 0; y < size.getBlockY(); y++) {
                    org.bukkit.block.Block block = corner.clone().add(x, y, z).getBlock();
                    if (block.getBlockData() instanceof org.bukkit.block.data.type.Stairs data) stairs.put(block, data);
                }
            }
        }
        return stairs;
    }

    private void isolateTowerBlocks(Location center, BlockVector size) {
        int sizeX = size != null ? size.getBlockX() : 1;
        int sizeY = size != null ? size.getBlockY() : 3;
        int sizeZ = size != null ? size.getBlockZ() : 1;
        
        Location scanStart = size != null 
            ? center.clone().subtract(sizeX / 2, 0, sizeZ / 2).add(0, 1, 0)
            : center.clone().add(0, 1, 0);
            
        // Expand the scan boundaries by 1 block in X and Z to disconnect neighbors
        for (int dx = -1; dx <= sizeX; dx++) {
            for (int dy = 0; dy < sizeY; dy++) {
                for (int dz = -1; dz <= sizeZ; dz++) {
                    Location loc = scanStart.clone().add(dx, dy, dz);
                    org.bukkit.block.Block block = loc.getBlock();
                    org.bukkit.block.data.BlockData blockData = block.getBlockData();
                    
                    boolean modified = false;
                    if (blockData instanceof org.bukkit.block.data.MultipleFacing multipleFacing) {
                        for (org.bukkit.block.BlockFace face : multipleFacing.getAllowedFaces()) {
                            multipleFacing.setFace(face, false);
                        }
                        modified = true;
                    } else if (blockData instanceof org.bukkit.block.data.type.Wall wall) {
                        wall.setHeight(org.bukkit.block.BlockFace.NORTH, org.bukkit.block.data.type.Wall.Height.NONE);
                        wall.setHeight(org.bukkit.block.BlockFace.SOUTH, org.bukkit.block.data.type.Wall.Height.NONE);
                        wall.setHeight(org.bukkit.block.BlockFace.EAST, org.bukkit.block.data.type.Wall.Height.NONE);
                        wall.setHeight(org.bukkit.block.BlockFace.WEST, org.bukkit.block.data.type.Wall.Height.NONE);
                        wall.setUp(true);
                        modified = true;
                    }
                    
                    if (modified) {
                        block.setBlockData(blockData, false);
                    }
                }
            }
        }
    }

    private void clearTowerBlocks(Tower tower) {
        tower.getDecorations().forEach(org.bukkit.entity.Entity::remove);
        tower.getDecorations().clear();
        Location center = tower.getCenterLocation();
        if (tower.getStructureSize() != null) {
            BlockVector size = tower.getStructureSize();
            int sizeX = size.getBlockX();
            int sizeY = size.getBlockY();
            int sizeZ = size.getBlockZ();
            Location placementLoc = center.clone().subtract(sizeX / 2, 0, sizeZ / 2).add(0, 1, 0);
            for (int dx = 0; dx < sizeX; dx++) {
                for (int dy = 0; dy < sizeY; dy++) {
                    for (int dz = 0; dz < sizeZ; dz++) {
                        Location blockLoc = placementLoc.clone().add(dx, dy, dz);
                        blockLoc.getBlock().setType(Material.AIR, false);
                    }
                }
            }
        } else {
            // Fallback clear
            center.clone().add(0, 1, 0).getBlock().setType(Material.AIR, false);
            center.clone().add(0, 2, 0).getBlock().setType(Material.AIR, false);
            center.clone().add(0, 3, 0).getBlock().setType(Material.AIR, false);
        }
        clearNearbyDroppedItemsLater(center);
    }

    public void updateHologram(Tower tower) {
        Location center = tower.getCenterLocation();
        double holoHeight = 4.2; // Default fallback height
        if (tower.getStructureSize() != null) {
            holoHeight = tower.getStructureSize().getBlockY() + 1.2;
        }
        // The Poison Tower's structure lacks a tall bounding box, so its hologram floats too high.
        // Pin it slightly lower so it sits just above the tower instead.
        if (tower.getType() == TowerType.POISON) {
            holoHeight = (tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() : 3) + 0.3;
        }

        long cooldown = tower.getCooldown();
        boolean isBoosted = isRedstoneBoosted(tower);
        if (isBoosted) {
            cooldown = Math.max(1L, (long)(cooldown * 0.7));
        }
        String speedStr = String.format("%.1fs", cooldown / 20.0);
        if (isBoosted) {
            speedStr += ChatColor.RED + " ⚡";
        }

        // Prepend the owner's name to the tower title, e.g. "Steve's Archer Tower".
        String ownerPrefix = "";
        if (tower.getOwnerId() != null) {
            String ownerName = org.bukkit.Bukkit.getOfflinePlayer(tower.getOwnerId()).getName();
            if (ownerName != null) {
                ownerPrefix = ChatColor.GOLD + ownerName + "'s ";
            }
        }

        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add(ownerPrefix + tower.getType().getColor().toString() + ChatColor.BOLD.toString()
                + tower.getType().getDisplayName() + tower.getDisplayPathSuffix() + " " + tower.getRomanLevel());
        
        if (tower.getType() == TowerType.REDSTONE) {
            lines.add(ChatColor.RED + "✦ " + ChatColor.GRAY + "Boost Range: " + ChatColor.GREEN + tower.getRange() + "m" +
                      ChatColor.GRAY + " | " + ChatColor.AQUA + "Boost: " + ChatColor.RED + "30% ⚡");
        } else if (tower.getType() == TowerType.GOLD) {
            // Economy tower: never attacks, so show its barrel economy instead of a (zero) damage stat.
            int gpb = plugin.getGameManager().goldEarned(plugin.getTowerConfigManager().getStat(TowerType.GOLD, tower.getPathId(), tower.getLevel(), "gold_per_barrel", 100));
            boolean gambling = plugin.getTowerConfigManager().getStat(TowerType.GOLD, tower.getPathId(), tower.getLevel(), "gambling", false);
            lines.add(gambling ? ChatColor.LIGHT_PURPLE + "??? gold/barrel"
                    : ChatColor.GOLD + "" + gpb + " gold/barrel" + ChatColor.GRAY + " | " + ChatColor.GOLD + goldPerSecond(tower.getPathId(), tower.getLevel()) + " gold/s");
        } else {
            // ❤ DMG | ⚡  Speed | ✦ Range
            lines.add(ChatColor.RED + "❤ " + String.format("%.1f", tower.getDamage()) + " DMG" +
                      ChatColor.GRAY + " | " + ChatColor.AQUA + "⚡ " + speedStr +
                      ChatColor.GRAY + " | " + ChatColor.GREEN + "✦ " + String.format("%.1f", tower.getRange()) + "m");
        }
        if (usesTargeting(tower)) {
            lines.add(ChatColor.GRAY + "Priority: " + ChatColor.GOLD + tower.getTargetingMode().getDisplayName());
        }

        java.util.List<ArmorStand> stands = tower.getHolograms();
        double spacing = 0.28;

        for (int i = 0; i < lines.size(); i++) {
            String text = lines.get(i);
            double lineY = holoHeight - (i * spacing);
            Location lineLoc = center.clone().add(0, lineY, 0);

            if (i < stands.size()) {
                ArmorStand as = stands.get(i);
                if (as != null && as.isValid()) {
                    as.teleport(lineLoc);
                    as.setCustomName(text);
                    as.setCustomNameVisible(true);
                } else {
                    final String nameText = text;
                    ArmorStand newAs = center.getWorld().spawn(lineLoc, ArmorStand.class, asSetup -> {
                        asSetup.setVisible(false);
                        asSetup.setGravity(false);
                        asSetup.setMarker(true);
                        asSetup.setInvulnerable(true);
                        asSetup.setPersistent(false);
                        asSetup.setCustomName(nameText);
                        asSetup.setCustomNameVisible(true);
                    });
                    stands.set(i, newAs);
                }
            } else {
                final String nameText = text;
                ArmorStand newAs = center.getWorld().spawn(lineLoc, ArmorStand.class, asSetup -> {
                    asSetup.setVisible(false);
                    asSetup.setGravity(false);
                    asSetup.setMarker(true);
                    asSetup.setInvulnerable(true);
                    asSetup.setPersistent(false);
                    asSetup.setCustomName(nameText);
                    asSetup.setCustomNameVisible(true);
                });
                stands.add(newAs);
            }
        }

        while (stands.size() > lines.size()) {
            ArmorStand extra = stands.remove(stands.size() - 1);
            if (extra != null && extra.isValid()) {
                extra.remove();
            }
        }
    }

    public void updateAllTowerHologramsInArena(String arena) {
        for (Tower tower : placedTowers.values()) {
            String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            if (arena.equals(towerArena)) {
                updateHologram(tower);
            }
        }
    }

    public Tower getTower(String plotId) {
        return placedTowers.get(plotId);
    }

    public void removeTower(String plotId) {
        Tower tower = placedTowers.remove(plotId);
        if (tower != null) {
            clearTowerBlocks(tower);
            removeHelpers(tower);

            // Clean up hologram ArmorStands
            for (ArmorStand hologram : tower.getHolograms()) {
                if (hologram != null && hologram.isValid()) {
                    hologram.remove();
                }
            }
            tower.getHolograms().clear();

            if (tower.getType() == TowerType.REDSTONE) {
                updateAllTowerHologramsInArena(plugin.getPlotConfigManager().getPlotArena(plotId));
            }
        }
    }

    /** The match is over: the towers stay standing, but everything they made that moves or makes noise goes. */
    public void silence(Match match) {
        for (Tower tower : placedTowers.values()) {
            if (tower.getCenterLocation().getWorld().equals(match.getWorld())) removeHelpers(tower);
        }
    }

    /** Removes everything the tower has spawned apart from its blocks: golems, ghasts, bees, mines and barrels. */
    private void removeHelpers(Tower tower) {
            if (tower.getSpawnedGolem() != null && tower.getSpawnedGolem().isValid()) {
                tower.getSpawnedGolem().remove();
            }
            if (tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid()) {
                tower.getSpawnedGhast().getPassengers().clear();
                tower.getSpawnedGhast().remove();
            }
            for (org.bukkit.entity.Bee bee : tower.getSpawnedBees()) {
                if (bee != null && bee.isValid()) {
                    bee.remove();
                }
            }
            tower.getSpawnedBees().clear();
            for (ArmorStand mine : tower.getLandmines()) {
                if (mine != null && mine.isValid()) {
                    mine.remove();
                }
            }
            tower.getLandmines().clear();

            // Clean up Dripstone hazard BlockDisplays via their tracked references.
            for (org.bukkit.entity.BlockDisplay display : tower.getHazardDisplays()) {
                if (display != null && display.isValid()) display.remove();
            }
            tower.getHazardDisplays().clear();

            // Clean up any uncollected Gold Tower barrels (BlockDisplay + Interaction pairs).
            for (GoldBarrel barrel : tower.getGoldBarrels()) {
                barrel.remove();
            }
            tower.getGoldBarrels().clear();
    }

    private void startTowerTicker() {
        new BukkitRunnable() {
            private long tick = 0;

            @Override
            public void run() {
                // Only attack when game is active
                if (plugin.getGameManager().getCurrentState() != com.pauljang.towerDefense.core.GameState.ACTIVE) {
                    return;
                }

                for (Tower tower : placedTowers.values()) {
                    if (tower.isDisabled()) {
                        tower.setEmpDisplayed(true);
                        // Make the disabled state obvious: relabel the top hologram line and emit particles.
                        // Armageddon Wither disables get a distinct withered/soul look vs. the EMP spell.
                        boolean witherDisabled = tower.isArmageddonDisabled();
                        java.util.List<ArmorStand> empStands = tower.getHolograms();
                        if (!empStands.isEmpty() && empStands.get(0) != null && empStands.get(0).isValid()) {
                            if (witherDisabled) {
                                empStands.get(0).setCustomName(ChatColor.WHITE + "" + ChatColor.MAGIC + "::: " + ChatColor.YELLOW + ChatColor.BOLD + "[WITHERED] " + ChatColor.WHITE + ChatColor.MAGIC + ":::");
                            } else {
                                empStands.get(0).setCustomName(ChatColor.RED + "" + ChatColor.MAGIC + "||| " + ChatColor.RED + ChatColor.BOLD + "[DISABLED EMP] " + ChatColor.RED + ChatColor.MAGIC + "|||");
                            }
                            empStands.get(0).setCustomNameVisible(true);
                        }
                        if (tick % 5 == 0) {
                            Location center = tower.getCenterLocation();
                            if (witherDisabled) {
                                center.getWorld().spawnParticle(org.bukkit.Particle.SMOKE, center.clone().add(0, 2, 0), 14, 0.5, 0.8, 0.5, 0.01);
                                center.getWorld().spawnParticle(org.bukkit.Particle.SCULK_SOUL, center.clone().add(0, 2.4, 0), 8, 0.45, 0.6, 0.45, 0.0);
                                center.getWorld().spawnParticle(org.bukkit.Particle.DUST, center.clone().add(0, 2.6, 0), 8, 0.5, 0.7, 0.5,
                                        new org.bukkit.Particle.DustOptions(org.bukkit.Color.fromRGB(30, 30, 30), 1.6f));
                            } else {
                                center.getWorld().spawnParticle(org.bukkit.Particle.LARGE_SMOKE, center.clone().add(0, 2, 0), 12, 0.5, 0.7, 0.5, 0.02);
                                center.getWorld().spawnParticle(org.bukkit.Particle.DUST, center.clone().add(0, 2.5, 0), 10, 0.5, 0.7, 0.5,
                                        new org.bukkit.Particle.DustOptions(org.bukkit.Color.RED, 1.5f));
                            }
                        }
                        continue;
                    }

                    // Tower just came back online after an EMP restore its normal hologram.
                    if (tower.isEmpDisplayed()) {
                        tower.setEmpDisplayed(false);
                        updateHologram(tower);
                    }

                    // Redstone passive towers don't fire active attacks, they only boost nearby towers
                    if (tower.getType() == TowerType.REDSTONE) {
                        if (tick % 20 == 0) {
                            Location center = tower.getCenterLocation();
                            double range = tower.getRange();
                            String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                            for (Tower other : placedTowers.values()) {
                                if (other != tower && canBeBoosted(other)) {
                                    String otherArena = plugin.getPlotConfigManager().getPlotArena(other.getPlotId());
                                    if (arena.equals(otherArena) && other.getCenterLocation().distanceSquared(center) <= range * range) {
                                        Location otherHolo = other.getCenterLocation().clone().add(0, 3.5, 0);
                                        otherHolo.getWorld().spawnParticle(
                                            org.bukkit.Particle.DUST,
                                            otherHolo,
                                            3, 0.2, 0.2, 0.2,
                                            new org.bukkit.Particle.DustOptions(org.bukkit.Color.RED, 1.0f)
                                        );
                                    }
                                }
                            }
                        }
                        continue;
                    }

                    // If Happy Ghast is ridden, handle boundaries and skip autopilot attack
                    if (tower.getType() == TowerType.HAPPY_GHAST && tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid()) {
                        java.util.List<org.bukkit.entity.Entity> passengers = tower.getSpawnedGhast().getPassengers();
                        if (!passengers.isEmpty()) {
                            tower.setAutopilot(false);
                            org.bukkit.entity.Entity passenger = passengers.get(0);
                            if (passenger instanceof Player rider) {
                                Location centerLoc = tower.getCenterLocation();
                                Location ghastLoc = tower.getSpawnedGhast().getLocation();
                                if (ghastLoc.distanceSquared(centerLoc) > 25.0 * 25.0) {
                                    org.bukkit.util.Vector pushBack = centerLoc.toVector().subtract(ghastLoc.toVector()).normalize().multiply(0.5);
                                    tower.getSpawnedGhast().setVelocity(pushBack);
                                    if (tick % 20 == 0) {
                                        rider.sendMessage(org.bukkit.ChatColor.RED + "⚠ You are reaching the edge of the arena boundary! Pushing back.");
                                    }
                                }
                            }
                            continue; // Skip automated attack
                        } else {
                            tower.setAutopilot(true);
                        }
                    }

                    if (tower.getType() == TowerType.GOLEM && tower.getSpawnedGolem() != null && tower.getSpawnedGolem().isValid()) {
                        moveGolem(tower, tower.getSpawnedGolem(), tick);
                    }

                    // Dripstone T2+: spawn landmine-style hazards over time that tag passing mobs as
                    // vulnerable (+15% damage taken) and despawn when triggered.
                    if (tower.getType() == TowerType.DRIPSTONE && tower.getLevel() >= 2) {
                        tickDripstoneHazards(tower, tick);
                    }

                    // Bombardier landmines path: mines are the attack, skip the generic targeting flow
                    if (tower.getType() == TowerType.BOMBARDIER && "landmines".equals(tower.getPathId())) {
                        tickLandmines(tower, tick);
                        continue;
                    }

                    // Beehive: bees are the attack, skip the generic targeting flow
                    if (tower.getType() == TowerType.BEEHIVE) {
                        tickBeehive(tower, tick);
                        continue;
                    }

                    // Gold Tower: pure economy structure — it never attacks. It spawns collectible
                    // barrels on the track and (on the syndicate path) auto-collects them.
                    if (tower.getType() == TowerType.GOLD) {
                        tickGoldTower(tower, tick);
                        continue;
                    }

                    long cooldown = tower.getCooldown();
                    String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                    if (plugin.getGameManager().isSpellActive(towerArena, "OVERCHARGE")) {
                        cooldown = Math.max(1L, (long) (cooldown * 0.85)); // 15% attack-speed boost
                    }

                    // Redstone passive cooldown reduction boost
                    if (isRedstoneBoosted(tower)) {
                        cooldown = (long) (cooldown * 0.7); // 30% speed boost
                        cooldown = Math.max(1L, cooldown);
                    }

                    if (tick - tower.getLastAttackTick() >= cooldown) {
                        Mob target = findTarget(tower);
                        // For AoE towers, they attack if there is any target in range
                        if (tower.getType() == TowerType.FIRE || tower.getType() == TowerType.PRISMARINE || tower.getType() == TowerType.POISON || tower.getType() == TowerType.ICE || tower.getType() == TowerType.THUNDER) {
                            java.util.List<Mob> inRadius = tower.getType() == TowerType.FIRE
                                    ? getAllMobsInRadius(tower.getCenterLocation(), tower.getRange(), towerArena)
                                    : getMobsInRadius(tower.getCenterLocation(), tower.getRange(), towerArena);
                            if (!inRadius.isEmpty()) {
                                shootTarget(tower, inRadius.get(0));
                                tower.setLastAttackTick(tick);
                            }
                        } else if (target != null) {
                            shootTarget(tower, target);
                            tower.setLastAttackTick(tick);
                        }
                    }
                }
                tick++;
            }
        }.runTaskTimer(plugin, 0L, 1L); // Tick every 50ms
    }

    /** A point on the mobs' path, about one block from the points it is connected to. */
    private static final class PathPoint {
        final Location at;
        final java.util.List<PathPoint> next = new java.util.ArrayList<>(); // in both directions
        PathPoint(Location at) { this.at = at; }

        double distanceSquared(Location from) {
            return Math.pow(at.getX() - from.getX(), 2) + Math.pow(at.getZ() - from.getZ(), 2);
        }
    }

    /** Where a golem may walk and where it is going. */
    private static final class GolemWalk {
        double range;
        java.util.List<PathPoint> points = new java.util.ArrayList<>();
        PathPoint step; // the point it is walking to right now
        PathPoint patrol; // the end of its stretch of path that it is headed for when there is nothing to fight
        boolean chasing;
    }

    private final java.util.Map<Tower, GolemWalk> golemWalks = new java.util.WeakHashMap<>();

    /** The part of the mobs' path within the tower's range, as points a golem can walk along. */
    private java.util.List<PathPoint> pathPointsInRange(Tower tower) {
        var graph = plugin.getWaypointConfigManager().getWaypointGraph(plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()));
        java.util.Map<String, PathPoint> waypoints = new java.util.HashMap<>();
        java.util.List<PathPoint> all = new java.util.ArrayList<>();
        if (graph == null) return all;
        graph.forEach((id, wp) -> {
            if (wp.getLocation() == null) return;
            waypoints.put(id, new PathPoint(wp.getLocation()));
            all.add(waypoints.get(id));
        });
        for (var entry : graph.entrySet()) {
            for (String nextId : entry.getValue().getNextIds()) {
                PathPoint from = waypoints.get(entry.getKey()), to = waypoints.get(nextId);
                if (from == null || to == null) continue;
                int steps = Math.max(1, (int) Math.ceil(from.at.distance(to.at)));
                PathPoint last = from;
                for (int i = 1; i <= steps; i++) {
                    PathPoint point = to;
                    if (i < steps) {
                        point = new PathPoint(from.at.clone().add(to.at.clone().subtract(from.at).toVector().multiply((double) i / steps)));
                        all.add(point);
                    }
                    last.next.add(point);
                    point.next.add(last);
                    last = point;
                }
            }
        }
        double rangeSq = tower.getRange() * tower.getRange();
        all.removeIf(p -> p.distanceSquared(tower.getCenterLocation()) > rangeSq);
        for (PathPoint p : all) p.next.retainAll(all);
        return all;
    }

    private static PathPoint nearest(java.util.Collection<PathPoint> points, Location to) {
        return points.stream().min(java.util.Comparator.comparingDouble(p -> p.distanceSquared(to))).orElse(null);
    }

    /**
     * Walks a golem along the mobs' path, never off it: to the nearest mob it can reach, or up and down its
     * stretch of path if there is none. Moves it every tick and decides where to go four times a second.
     */
    private void moveGolem(Tower tower, org.bukkit.entity.LivingEntity golem, long tick) {
        GolemWalk walk = golemWalks.computeIfAbsent(tower, t -> new GolemWalk());
        if (walk.range != tower.getRange()) { // new, or the tower was upgraded
            walk.range = tower.getRange();
            walk.points = pathPointsInRange(tower);
            walk.step = walk.patrol = null;
        }
        if (walk.points.isEmpty()) return;
        Location at = golem.getLocation();

        if (tick % 5 == 0 || walk.step == null) {
            PathPoint here = nearest(walk.points, at);
            if (here.distanceSquared(at) > 9 || Math.abs(here.at.getY() - at.getY()) > 5) { // pushed or fallen off the path
                golem.teleport(here.at.clone().add(0, 1, 0));
                at = golem.getLocation();
            }
            // Everywhere it can walk from here without leaving the range, and the way there.
            java.util.Map<PathPoint, PathPoint> cameFrom = new java.util.LinkedHashMap<>();
            cameFrom.put(here, here);
            java.util.ArrayDeque<PathPoint> open = new java.util.ArrayDeque<>(java.util.List.of(here));
            while (!open.isEmpty()) {
                PathPoint point = open.poll();
                for (PathPoint next : point.next) {
                    if (cameFrom.putIfAbsent(next, point) == null) open.add(next);
                }
            }

            PathPoint goal = null;
            double closest = Double.MAX_VALUE;
            String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            for (Mob mob : getMobsInRadius(tower.getCenterLocation(), tower.getRange(), arena)) {
                PathPoint near = nearest(cameFrom.keySet(), mob.getLocation());
                double distance = near.distanceSquared(at);
                if (near.distanceSquared(mob.getLocation()) <= 9 && distance < closest) { // a mob on a part of the path it can reach
                    closest = distance;
                    goal = near;
                }
            }
            walk.chasing = goal != null;
            if (goal == null) {
                if (walk.patrol == null || walk.patrol == here || !cameFrom.containsKey(walk.patrol)) {
                    walk.patrol = cameFrom.keySet().stream().max(java.util.Comparator.comparingDouble(p -> p.distanceSquared(here.at))).orElse(here);
                }
                goal = walk.patrol;
            }
            // Follow the way back from the goal to the first step from here.
            walk.step = goal;
            while (cameFrom.get(walk.step) != here && walk.step != here) walk.step = cameFrom.get(walk.step);
        }

        org.bukkit.util.Vector way = walk.step.at.toVector().subtract(at.toVector()).setY(0);
        double left = way.length();
        double speed = (walk.chasing ? 3.0 : 1.5) / GameClock.TICKS_PER_SECOND;
        double fall = golem.getVelocity().getY();
        if (left < 0.1) {
            golem.setVelocity(new org.bukkit.util.Vector(0, fall, 0));
            return;
        }
        golem.setRotation((float) Math.toDegrees(Math.atan2(-way.getX(), way.getZ())), 0f);
        golem.setVelocity(way.multiply(Math.min(speed, left) / left).setY(fall));
    }

    // Cooldown with the same overcharge/redstone modifiers the generic attack flow applies
    private long getEffectiveCooldown(Tower tower) {
        long cooldown = tower.getCooldown();
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        if (plugin.getGameManager().isSpellActive(arena, "OVERCHARGE")) {
            cooldown = Math.max(1L, (long) (cooldown * 0.85));
        }
        if (isRedstoneBoosted(tower)) {
            cooldown = Math.max(1L, (long) (cooldown * 0.7));
        }
        return cooldown;
    }

    // Dripstone T2+: landmine-style hazards. They spawn over time along the track, tag mobs that
    // step on them as vulnerable (+15% damage taken, 4s), then despawn on trigger.
    private void tickDripstoneHazards(Tower tower, long tick) {
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        int cap = plugin.getTowerConfigManager().getStat(TowerType.DRIPSTONE, tower.getLevel(), "hazard_count", 6);

        // 1. Clean up invalid hazards and check for mob triggers
        java.util.Iterator<org.bukkit.entity.BlockDisplay> it = tower.getHazardDisplays().iterator();
        while (it.hasNext()) {
            org.bukkit.entity.BlockDisplay display = it.next();
            if (display == null || !display.isValid()) {
                it.remove();
                continue;
            }
            Location loc = display.getLocation();

            // Check for mobs stepping on the hazard (checking slightly above ground)
            java.util.List<Mob> hit = getMobsInRadius(loc.clone().add(0, 1.0, 0), 1.5, arena);
            // Ground hazard: ignore flying mobs (they hover ~5 blocks up) while still tagging short
            // ground mobs. getMobsInRadius is cylindrical, so filter out anything above the tile plane.
            // Breezes are the exception: they are only immune to projectiles.
            hit.removeIf(m -> !isBreeze(m) && Math.abs(m.getLocation().getY() - loc.getY()) > 3.0);
            if (!hit.isEmpty()) {
                org.bukkit.NamespacedKey vulnKey = new org.bukkit.NamespacedKey(plugin, "td_vulnerable_until");
                long until = GameClock.now() + GameClock.seconds(4);
                for (Mob mob : hit) {
                    mob.getPersistentDataContainer().set(vulnKey, org.bukkit.persistence.PersistentDataType.LONG, until);
                }

                loc.getWorld().playSound(loc, Sound.BLOCK_POINTED_DRIPSTONE_BREAK, 1.0f, 1.2f);
                loc.getWorld().spawnParticle(org.bukkit.Particle.BLOCK, loc.clone().add(0, 0.5, 0), 15, 0.2, 0.2, 0.2, Material.POINTED_DRIPSTONE.createBlockData());

                display.remove();
                it.remove();
            }
        }

        // 2. Spawn new hazards randomly over time (try one every 40 ticks / 2 seconds)
        if (tower.getHazardDisplays().size() < cap && tick % 40 == 0) {
            java.util.List<Location[]> segments = getTrackSegmentsWithinRange(tower);
            if (segments.isEmpty()) return;

            // Pick a random in-range segment and a random point along it, so hazards land anywhere
            // between two waypoints instead of stacking on waypoint centers.
            Location[] segment = segments.get(new java.util.Random().nextInt(segments.size()));
            double t = Math.random();
            Location baseLoc = segment[0].clone().add(
                    segment[1].clone().subtract(segment[0]).toVector().multiply(t));
            // Slight perpendicular jitter so hazards spread across the lane width, but kept inside the
            // 1.5 trigger radius of the lane center so center-walking mobs reliably step on them.
            baseLoc.add((Math.random() - 0.5) * 1.0, 0, (Math.random() - 0.5) * 1.0);

            if (baseLoc.distanceSquared(tower.getCenterLocation()) <= tower.getRange() * tower.getRange()) {
                org.bukkit.entity.BlockDisplay hazard = baseLoc.getWorld().spawn(baseLoc, org.bukkit.entity.BlockDisplay.class, bd -> {
                    org.bukkit.block.data.type.PointedDripstone data =
                            (org.bukkit.block.data.type.PointedDripstone) Material.POINTED_DRIPSTONE.createBlockData();
                    data.setVerticalDirection(org.bukkit.block.BlockFace.UP);
                    bd.setBlock(data);
                    bd.addScoreboardTag("td_hazard");
                    bd.setPersistent(false);
                    bd.setTransformation(new org.bukkit.util.Transformation(
                            new org.joml.Vector3f(-0.5f, 0f, -0.5f),
                            new org.joml.Quaternionf(),
                            new org.joml.Vector3f(1f, 1f, 1f),
                            new org.joml.Quaternionf()
                    ));
                });
                tower.getHazardDisplays().add(hazard);
                // Cleanup on tower removal is handled by removeTower()'s hazard-location scan.
            }
        }
    }

    // Bombardier landmines: detonate mines on mob contact every tick; deploy a new mine on cooldown
    // up to a configurable cap, scattered randomly along the path segments inside the tower's radius.
    private void tickLandmines(Tower tower, long tick) {
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());

        // Periodically cull orphaned mines: stands this tower stamped as its own but that are no
        // longer in its tracked list (e.g. a list/world desync across rebuilds or chunk churn).
        // Without this the world can accumulate more live mines than the list-based cap allows.
        if (tick % 40 == 0) reconcileLandmines(tower);

        java.util.Iterator<ArmorStand> it = tower.getLandmines().iterator();
        boolean playedBlastThisTick = false;
        while (it.hasNext()) {
            ArmorStand mine = it.next();
            if (mine == null || !mine.isValid()) {
                it.remove();
                continue;
            }
            // Mobs walk above the sunk stand's origin, so check slightly higher with a wider radius.
            Location trigger = mine.getLocation().clone().add(0, 1.5, 0);
            java.util.List<Mob> hit = getMobsInRadius(trigger, 2.0, arena);
            // getMobsInRadius ignores height, so leave out flying mobs and anything else well above the mine.
            hit.removeIf(m -> plugin.getMobManager().isFlying(m) || Math.abs(m.getLocation().getY() - trigger.getY()) > 3.0);
            if (!hit.isEmpty()) {
                trigger.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION_EMITTER, trigger, 1);
                // Cap explosion sounds to one per tick per tower: a whole wave tripping mines in the
                // same tick would otherwise fire a burst of long ENTITY_GENERIC_EXPLODE samples and
                // exhaust the client's sound-source pool, silencing all audio mid-match.
                if (!playedBlastThisTick) {
                    trigger.getWorld().playSound(trigger, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.0f);
                    playedBlastThisTick = true;
                }
                hit(hit.get(0), tower, tower.getDamage());
                mine.remove();
                it.remove();
            }
        }

        int cap = plugin.getTowerConfigManager().getStat(TowerType.BOMBARDIER, tower.getPathId(), tower.getLevel(), "mine_count", 20);
        if (tower.getLandmines().size() >= cap) return;
        // Deploy mines on a short fixed interval (not the attack cooldown) so the field fills quickly.
        if (tick - tower.getLastAttackTick() < 8L) return;

        // Pick a random in-range path segment and a random point along it, then scatter the mine a
        // little off the path center so mines spread across the lane instead of stacking on waypoints.
        java.util.List<Location[]> segments = getTrackSegmentsWithinRange(tower);
        if (segments.isEmpty()) return;

        Location[] segment = segments.get(new Random().nextInt(segments.size()));
        double t = Math.random();
        Location mineLoc = segment[0].clone().add(
                segment[1].clone().subtract(segment[0]).toVector().multiply(t));
        // Keep the perpendicular jitter inside the 2.0 trigger radius of the lane center, otherwise a
        // mine can land too far off-path for a center-walking mob to ever touch it (fast, small mobs
        // like silverfish then slip straight through a field of unreachable mines).
        mineLoc.add((Math.random() - 0.5) * 1.5, 0, (Math.random() - 0.5) * 1.5);

        // Ensure the offset mine is still inside the tower's shooting radius
        if (mineLoc.distanceSquared(tower.getCenterLocation()) > tower.getRange() * tower.getRange()) {
            return; // Abort tick, will try again next tick
        }

        // Abort this tick if the chosen spot is too close to an existing mine
        for (ArmorStand existing : tower.getLandmines()) {
            if (existing.isValid() && existing.getLocation().distanceSquared(mineLoc) < 3.0) {
                return;
            }
        }

        // Sink the invisible stand so its TNT helmet renders on the ground
        Location standLoc = mineLoc.clone().add(0, -1.4, 0);
        ArmorStand stand = standLoc.getWorld().spawn(standLoc, ArmorStand.class, as -> {
            as.setInvisible(true);
            as.setMarker(true);
            as.setGravity(false);
            as.setInvulnerable(true);
            as.setPersistent(false);
            // Stamp the owning plot so reconcileLandmines() can recognise (and cull) any mine that
            // drifts out of the tracked list yet stays alive in the world, keeping the count <= cap.
            as.getPersistentDataContainer().set(TDKeys.LANDMINE_OWNER,
                    org.bukkit.persistence.PersistentDataType.STRING, tower.getPlotId());
            if (as.getEquipment() != null) {
                as.getEquipment().setHelmet(new ItemStack(Material.TNT));
            }
        });
        tower.getLandmines().add(stand);
        tower.setLastAttackTick(tick);
        mineLoc.getWorld().playSound(mineLoc, Sound.ENTITY_TNT_PRIMED, 0.6f, 1.5f);
    }

    // Despawn any landmine ArmorStand this tower stamped as its own that is no longer tracked in its
    // list. The list-based cap can only bound mines it still knows about; a desync (rebuild, chunk
    // churn, etc.) can leave live-but-untracked stands that make the field exceed mine_count. This
    // reconciliation keeps the world authoritative to the tracked list so the cap actually holds.
    private void reconcileLandmines(Tower tower) {
        Location center = tower.getCenterLocation();
        if (center == null || center.getWorld() == null) return;
        String plotId = tower.getPlotId();
        double r = Math.max(tower.getRange(), 16.0) + 4.0; // cover the whole deploy radius plus margin
        for (org.bukkit.entity.Entity e : center.getWorld().getNearbyEntities(center, r, r, r)) {
            if (!(e instanceof ArmorStand as)) continue;
            String owner = as.getPersistentDataContainer().get(
                    TDKeys.LANDMINE_OWNER, org.bukkit.persistence.PersistentDataType.STRING);
            if (plotId.equals(owner) && !tower.getLandmines().contains(as)) {
                as.remove();
            }
        }
    }

    // Beehive: spawn bees on cooldown up to the path's cap, steer them at mobs, detonate on contact
    private void tickBeehive(Tower tower, long tick) {
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        tower.getSpawnedBees().removeIf(bee -> bee == null || !bee.isValid() || bee.isDead());

        boolean queenBee = "queen_bee".equals(tower.getPathId());
        int cap = queenBee ? 1 : plugin.getTowerConfigManager().getStat(
                TowerType.BEEHIVE, tower.getPathId(), tower.getLevel(), "bee_count", 1);

        // Base Level 1 (default path) always fields a single starter bee.
        if (tower.getLevel() == 1) cap = 1;

        double structureHeight = tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() : 3.0;
        Location hiveTop = tower.getCenterLocation().clone().add(0, structureHeight + 1.0, 0);

        // Spawn the entire swarm at once once the previous one has been spent and the hive is ready.
        if (tower.getSpawnedBees().isEmpty() && tick - tower.getLastAttackTick() >= getEffectiveCooldown(tower)) {
            for (int i = 0; i < cap; i++) {
                org.bukkit.entity.Bee bee = hiveTop.getWorld().spawn(hiveTop, org.bukkit.entity.Bee.class, b -> {
                    b.setInvulnerable(true);
                    b.setCollidable(false);
                    b.setPersistent(true);
                    b.setRemoveWhenFarAway(false);
                    // td_tower_pet (not td_mob): keeps bees out of mob rewards/health-bar systems
                    b.getPersistentDataContainer().set(TDKeys.TOWER_PET,
                            org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
                    // Stamp spawn time so the ticker can cull bees that get permanently stuck (e.g. on slabs).
                    b.getPersistentDataContainer().set(new org.bukkit.NamespacedKey(plugin, "td_spawn_time"),
                            org.bukkit.persistence.PersistentDataType.LONG, GameClock.now());
                    try {
                        org.bukkit.Bukkit.getMobGoals().removeAllGoals(b);
                    } catch (Throwable ignored) {
                    }
                });
                if (queenBee) {
                    setEntityScale(bee, plugin.getTowerConfigManager().getStat(
                            TowerType.BEEHIVE, tower.getPathId(), tower.getLevel(), "scale", 2.0));
                }
                tower.getSpawnedBees().add(bee);
            }
            tower.setLastAttackTick(tick);
        }

        if (tick % 2 != 0) return;
        java.util.List<Mob> targets = getMobsInRadius(tower.getCenterLocation(), tower.getRange(), arena);

        int targetIndex = 0;
        int index = 0;
        java.util.Iterator<org.bukkit.entity.Bee> beeIt = tower.getSpawnedBees().iterator();
        while (beeIt.hasNext()) {
            org.bukkit.entity.Bee bee = beeIt.next();
            index++;

            // Swarm bees each take a different target; the single Queen Bee always uses the lead.
            Mob assignedTarget = null;
            if (targetIndex < targets.size()) {
                assignedTarget = targets.get(targetIndex);
                if (!queenBee) {
                    targetIndex++;
                }
            }

            if (assignedTarget == null || !assignedTarget.isValid()) {
                // No target available for this bee, orbit smoothly around the hive while idle
                double orbitSpeed = 0.05;
                double radius = 1.5 + (index * 0.2); // slight offset per bee
                double angle = (tick * orbitSpeed) + (index * Math.PI / 2);
                Location orbitLoc = hiveTop.clone().add(Math.cos(angle) * radius, Math.sin(tick * 0.05) * 0.5, Math.sin(angle) * radius);

                org.bukkit.util.Vector toOrbit = orbitLoc.toVector().subtract(bee.getLocation().toVector());
                if (toOrbit.lengthSquared() > 0.01) {
                    bee.setVelocity(toOrbit.normalize().multiply(0.3));
                }
                continue;
            }

            // Timeout: if a bee has been alive >10s (e.g. stuck on a slab), cull it so the hive can respawn.
            long spawnTime = bee.getPersistentDataContainer().getOrDefault(
                    new org.bukkit.NamespacedKey(plugin, "td_spawn_time"),
                    org.bukkit.persistence.PersistentDataType.LONG, GameClock.now());
            if (GameClock.now() - spawnTime > GameClock.seconds(10)) {
                bee.remove();
                beeIt.remove();
                continue;
            }

            // Aim for the eye location to keep bees higher off the ground, with a 2.0-block hit radius.
            double distSq = assignedTarget.getEyeLocation().distanceSquared(bee.getLocation());
            if (distSq <= 4.0) {
                Location pop = bee.getLocation();
                pop.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION, pop, 1);
                pop.getWorld().playSound(pop, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.0f);
                // Clear i-frames first so multiple bees landing the same tick all deal damage.
                assignedTarget.setNoDamageTicks(0);
                hit(assignedTarget, tower, tower.getDamage());
                bee.remove();
                beeIt.remove();
            } else {
                org.bukkit.util.Vector dir = assignedTarget.getEyeLocation().toVector()
                        .subtract(bee.getLocation().toVector()).normalize();
                bee.setVelocity(dir.multiply(0.45));
            }
        }
    }

    private Mob findTarget(Tower tower) {
        Location towerLoc = tower.getCenterLocation();

        // Happy Ghasts can leave their base (ridden or roaming on autopilot). When the ghast has
        // drifted away horizontally from its tower, sweep for targets around the Ghast's live
        // location instead of the static tower block so its detection radius tracks with it.
        if (tower.getType() == TowerType.HAPPY_GHAST
                && tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid()) {
            Location ghastLoc = tower.getSpawnedGhast().getLocation();
            double dx = ghastLoc.getX() - towerLoc.getX();
            double dz = ghastLoc.getZ() - towerLoc.getZ();
            if (dx * dx + dz * dz > 9.0) { // >3 blocks horizontal: ghast is off-station
                towerLoc = ghastLoc;
            }
        }

        double rangeSquared = Math.pow(tower.getRange(), 2);
        String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());

        java.util.List<com.pauljang.towerDefense.entities.TDMob> candidates = new java.util.ArrayList<>();

        for (com.pauljang.towerDefense.entities.TDMob tdMob : plugin.getMobManager().getActiveMobs()) {
            Mob mob = tdMob.getEntity();
            if (mob == null || mob.isDead() || !mob.isValid()) continue;

            if (!mob.getWorld().equals(towerLoc.getWorld())) continue;

            // Armageddon Wither bosses are invulnerable and not a valid target — towers must keep
            // firing at the player's mobs, not waste shots on the unkillable boss.
            if (mob.getPersistentDataContainer().has(TDKeys.ARMAGEDDON_WITHER, org.bukkit.persistence.PersistentDataType.BYTE)) continue;

            String mobArena = mob.getPersistentDataContainer().get(
                TDKeys.ARENA,
                org.bukkit.persistence.PersistentDataType.STRING
            );
            if (mobArena == null) mobArena = "1";
            if (!towerArena.equals(mobArena)) continue;

            // Invisible mobs (e.g. higher-tier Spiders) are untargetable by every tower except Fire.
            if (tower.getType() != TowerType.FIRE && isUnseen(mob)) {
                continue;
            }

            // Archers and Turrets can't hurt a Breeze, so they get no extra reach to waste shots on it.
            boolean shootsArrows = tower.getType() == TowerType.ARCHER || tower.getType() == TowerType.TURRET;
            double distSq = shootsArrows ? mob.getLocation().distanceSquared(towerLoc) : reachSquared(mob, towerLoc);
            if (distSq <= rangeSquared) {
                if (tower.getType() == TowerType.GOLEM) {
                    org.bukkit.entity.LivingEntity golem = tower.getSpawnedGolem();
                    if (golem == null || !golem.isValid() || reachSquared(mob, golem.getLocation()) > 3.0 * 3.0) {
                        continue;
                    }
                }
                candidates.add(tdMob);
            }
        }

        if (candidates.isEmpty()) return null;

        TargetingMode mode = tower.getTargetingMode();
        com.pauljang.towerDefense.entities.TDMob bestMob = null;

        switch (mode) {
            case FIRST: {
                double bestProgress = -1.0;
                for (com.pauljang.towerDefense.entities.TDMob tdMob : candidates) {
                    double progress = getMobProgress(tdMob);
                    if (progress > bestProgress) {
                        bestProgress = progress;
                        bestMob = tdMob;
                    }
                }
                break;
            }
            case LAST: {
                double worstProgress = Double.MAX_VALUE;
                for (com.pauljang.towerDefense.entities.TDMob tdMob : candidates) {
                    double progress = getMobProgress(tdMob);
                    if (progress < worstProgress) {
                        worstProgress = progress;
                        bestMob = tdMob;
                    }
                }
                break;
            }
            case STRONG: {
                double maxHealth = -1.0;
                for (com.pauljang.towerDefense.entities.TDMob tdMob : candidates) {
                    double hp = tdMob.getEntity().getHealth();
                    if (hp > maxHealth) {
                        maxHealth = hp;
                        bestMob = tdMob;
                    }
                }
                break;
            }
            case WEAK: {
                double minHealth = Double.MAX_VALUE;
                for (com.pauljang.towerDefense.entities.TDMob tdMob : candidates) {
                    double hp = tdMob.getEntity().getHealth();
                    if (hp < minHealth) {
                        minHealth = hp;
                        bestMob = tdMob;
                    }
                }
                break;
            }
            case CLOSE: {
                double minDistanceSq = Double.MAX_VALUE;
                for (com.pauljang.towerDefense.entities.TDMob tdMob : candidates) {
                    double distSq = tdMob.getEntity().getLocation().distanceSquared(towerLoc);
                    if (distSq < minDistanceSq) {
                        minDistanceSq = distSq;
                        bestMob = tdMob;
                    }
                }
                break;
            }
        }

        return bestMob != null ? bestMob.getEntity() : null;
    }

    private double getMobProgress(com.pauljang.towerDefense.entities.TDMob tdMob) {
        double progress = tdMob.getPathHistory().size() * 10000.0;
        Location nextWp = tdMob.getNextWaypoint();
        Mob mob = tdMob.getEntity();
        if (nextWp != null && mob.getWorld().equals(nextWp.getWorld())) {
            progress -= mob.getLocation().distance(nextWp);
        }
        return progress;
    }

    /** True when the vector has no usable horizontal direction (zero length or straight up/down). */
    private static boolean isVertical(org.bukkit.util.Vector v) {
        return v.getX() * v.getX() + v.getZ() * v.getZ() < 1.0e-4;
    }

    /** How far around the first mob an Ice Tower of this level freezes, in blocks. */
    private double freezeRadius(int level) {
        return plugin.getTowerConfigManager().getStat(TowerType.ICE, level, "freeze_radius", 0.0);
    }

    /** True for towers that pick one mob to shoot. The others hit everything in range or do not shoot. */
    public static boolean usesTargeting(Tower tower) {
        return switch (tower.getType()) {
            case ARCHER, CHORUS, GOLEM, HAPPY_GHAST, DRIPSTONE, TURRET -> true;
            case BOMBARDIER -> !"landmines".equals(tower.getPathId());
            default -> false;
        };
    }

    /** How many mobs a Chorus Tower of this level teleports at once. */
    private int chorusCount(int level) {
        return plugin.getTowerConfigManager().getStat(TowerType.CHORUS, level, "teleport_count", 1);
    }

    /** How many dripstones a Dripstone Tower of this level drops at once: one on the target, the rest behind it. */
    private int spikeCount(int level) {
        return 1 + plugin.getTowerConfigManager().getStat(TowerType.DRIPSTONE, level, "spike_rows", 0)
                * plugin.getTowerConfigManager().getStat(TowerType.DRIPSTONE, level, "spike_columns", 1);
    }

    /**
     * The tower's target and, from Tier 2, the mobs that have come furthest of those near it. Near the target,
     * not the tower: it fires as soon as the first mob is in range, when the ones behind it are not yet.
     */
    private java.util.List<Mob> chorusTargets(Tower tower, Mob target, String arena) {
        java.util.List<Mob> chosen = new java.util.ArrayList<>(java.util.List.of(target));
        java.util.Set<Mob> near = new java.util.HashSet<>(getMobsInRadius(target.getLocation(), tower.getRange(), arena));
        near.remove(target);
        plugin.getMobManager().getActiveMobs().stream()
                .filter(m -> near.contains(m.getEntity()) && !isMobImmuneToTower(m.getEntity(), "CHORUS"))
                .sorted(java.util.Comparator.comparingDouble(this::getMobProgress).reversed())
                .limit(chorusCount(tower.getLevel()) - 1)
                .forEach(m -> chosen.add(m.getEntity()));
        return chosen;
    }

    /** Moves a mob back along the path it came from. */
    private void teleportBack(Tower tower, Mob target) {
        // Chorus-immune mobs (e.g. Enderman) skip the rollback teleportation entirely.
        if (isMobImmuneToTower(target, "CHORUS")) {
            return;
        }
        plugin.getMobManager().tryVexSplit(target); // Vex splits when teleported by Chorus
        hit(target, tower, tower.getDamage());

        com.pauljang.towerDefense.entities.TDMob tdMob = null;
        for (com.pauljang.towerDefense.entities.TDMob active : plugin.getMobManager().getActiveMobs()) {
            if (active.getEntity().equals(target)) {
                tdMob = active;
                break;
            }
        }
        if (tdMob != null) {
            // Get the teleport-back distance from config (in blocks, not waypoints)
            double blocksBack = plugin.getTowerConfigManager().getStat(TowerType.CHORUS, tower.getLevel(), "teleport_back", 10.0);

            Location currentLoc = target.getLocation();
            java.util.List<String> history = tdMob.getPathHistory();
            java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph = tdMob.getWaypointGraph();


            if (history.isEmpty()) {
                return;
            }

            // Walk backwards along the path by blocksBack distance.
            // pathHistory includes currentWaypointId at the end (the waypoint the mob is targeting),
            // so the second-to-last entry is the waypoint the mob actually last passed through.

            if (history.size() < 2) {
                return;
            }

            // Start from the last waypoint the mob actually passed (not the current target)
            String lastPassedWpId = history.get(history.size() - 2);
            com.pauljang.towerDefense.data.TDWaypoint lastPassedWp = graph.get(lastPassedWpId);
            if (lastPassedWp == null) {
                return;
            }

            Location lastPassedLoc = lastPassedWp.getLocation();

            // Distance from current location back to the last passed waypoint
            double distToLastPassed = currentLoc.distance(lastPassedLoc);
            double remainingDist = blocksBack;

            Location teleportLoc = null;
            String newTargetWpId = null; // The waypoint the mob should target after teleport

            // Case 1: blocksBack is less than distance to last passed waypoint
            // Mob stays on current segment (between lastPassed and current target)
            if (remainingDist <= distToLastPassed) {
                // Interpolate horizontally only. currentLoc may be well above the path (flying
                // mobs like the Breeze hover at a height offset), so we must NOT carry its Y into
                // teleportLoc — the later height-offset adjustment re-adds that elevation, which
                // otherwise compounds and launches flying mobs steadily upward on every cast.
                org.bukkit.util.Vector direction = lastPassedLoc.toVector().subtract(currentLoc.toVector());
                direction.setY(0);
                if (direction.lengthSquared() > 1.0e-6) direction.normalize();
                teleportLoc = currentLoc.clone().add(direction.multiply(remainingDist));
                teleportLoc.setY(lastPassedLoc.getY()); // re-base onto the path's block level
                // Mob is still on same segment, keep current target waypoint
                newTargetWpId = history.get(history.size() - 1);
            } else {
                // Case 2: Need to go back past the last waypoint
                remainingDist -= distToLastPassed;
                Location walkbackLoc = lastPassedLoc.clone();

                // Walk backwards through earlier waypoints
                for (int i = history.size() - 2; i > 0; i--) {
                    String currentWpId = history.get(i);
                    String prevWpId = history.get(i - 1);

                    com.pauljang.towerDefense.data.TDWaypoint prevWp = graph.get(prevWpId);
                    if (prevWp == null) continue;

                    Location prevLoc = prevWp.getLocation();
                    double segmentDist = walkbackLoc.distance(prevLoc);

                    if (remainingDist <= segmentDist) {
                        // Found the segment - interpolate
                        org.bukkit.util.Vector direction = prevLoc.toVector().subtract(walkbackLoc.toVector()).normalize();
                        teleportLoc = walkbackLoc.clone().add(direction.multiply(remainingDist));
                        // Mob is now between prevWp and currentWp, so it should target currentWp
                        newTargetWpId = currentWpId;
                        break;
                    } else {
                        // Keep going backwards
                        remainingDist -= segmentDist;
                        walkbackLoc = prevLoc.clone();
                    }
                }

                // Fallback: if we ran out of path, go to waypoint 0 and target waypoint 1
                if (teleportLoc == null) {
                    String firstWpId = history.get(0);
                    com.pauljang.towerDefense.data.TDWaypoint firstWp = graph.get(firstWpId);
                    if (firstWp != null) {
                        teleportLoc = firstWp.getLocation().clone();
                        // If there's a waypoint after 0, target it; otherwise target 0
                        newTargetWpId = history.size() > 1 ? history.get(1) : firstWpId;
                    }
                }
            }

            if (teleportLoc == null || newTargetWpId == null) {
                return;
            }

            // Store the new target waypoint to update after respawn
            final String finalNewTargetWpId = newTargetWpId;

            // Adjust Y coordinate - waypoints are at block level, mobs need to be higher
            // Check if this is a flying mob first
            String presetKey = target.getPersistentDataContainer().get(
                TDKeys.PRESET,
                org.bukkit.persistence.PersistentDataType.STRING
            );
            if (presetKey == null) presetKey = target.getType().name().toLowerCase();
            double heightOffset = plugin.getConfig().getDouble("mobs." + presetKey + ".height-offset", 0.0);

            if (heightOffset > 0.0) {
                // Flying mob - use heightOffset only (already includes base height)
                teleportLoc.add(0, heightOffset, 0);
            } else {
                // Ground mob - add 1 block to stand on top of waypoint block
                teleportLoc.add(0, 1, 0);
            }

            // CRITICAL: Do NOT change currentWaypointId or pathHistory!
            // The mob should keep targeting the same waypoint it was heading toward.
            // This way, after teleporting backwards, it must walk forward again to reach it.

            // Visual and audio effects at current location
            target.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, currentLoc, 15, 0.5, 0.5, 0.5, 0.1);
            target.getWorld().playSound(currentLoc, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);


            // Store the final teleport location
            final Location finalTeleportLoc = teleportLoc;
            final Mob finalTarget = target;
            final com.pauljang.towerDefense.entities.TDMob finalTDMob = tdMob;

            // Pause movement for 10 ticks (0.5 seconds) to let the teleport stick
            tdMob.setTeleportedUntil(GameClock.now() + 10);

            // Defer teleport to next tick to avoid conflicts with movement system
            org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
                // Stop pathfinder and zero velocity
                finalTarget.getPathfinder().stopPathfinding();
                finalTarget.setVelocity(new org.bukkit.util.Vector(0, 0, 0));

                // Ensure chunk is loaded
                if (!finalTeleportLoc.getChunk().isLoaded()) {
                    finalTeleportLoc.getChunk().load();
                }

                // Check if entity is still valid
                if (!finalTarget.isValid() || finalTarget.isDead()) {
                    return;
                }

                // Check if destination is safe (not inside blocks)
                org.bukkit.block.Block atFeet = finalTeleportLoc.getBlock();
                org.bukkit.block.Block atHead = finalTeleportLoc.clone().add(0, 1, 0).getBlock();

                // FORCE teleport by removing and re-spawning at new location
                // This bypasses all teleport checks and events
                org.bukkit.entity.EntityType entityType = finalTarget.getType();
                double health = finalTarget.getHealth();
                org.bukkit.attribute.AttributeInstance maxHealthAttr = finalTarget.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
                double maxHealth = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0;

                // Get all PDC data
                org.bukkit.persistence.PersistentDataContainer pdc = finalTarget.getPersistentDataContainer();

                // Check if mob is riding a vehicle (e.g., skeleton on skeleton horse)
                org.bukkit.entity.Entity vehicle = finalTarget.getVehicle();
                org.bukkit.entity.EntityType vehicleType = null;
                if (vehicle != null) {
                    vehicleType = vehicle.getType();
                }

                // Check that TDMob is in activeMobs before removing
                boolean wasInList = plugin.getMobManager().removeActiveMob(finalTDMob);
                if (!wasInList) {
                }

                // Remove old entity and vehicle (but keep reference for copying data)
                if (vehicle != null) {
                    vehicle.remove();
                }
                finalTarget.remove();

                // Spawn new vehicle first if there was one
                org.bukkit.entity.Entity newVehicle = null;
                if (vehicleType != null) {
                    newVehicle = com.pauljang.towerDefense.entities.MobManager.spawnPlain(finalTeleportLoc, vehicleType);
                    // Configure vehicle - use scoreboard team for collision
                    if (newVehicle instanceof org.bukkit.entity.Mob vehicleMob) {
                        com.pauljang.towerDefense.entities.MobManager.stopThinking(vehicleMob);
                        org.bukkit.scoreboard.Scoreboard scoreboard = org.bukkit.Bukkit.getScoreboardManager().getMainScoreboard();
                        org.bukkit.scoreboard.Team tdMobTeam = scoreboard.getTeam("td_mobs");
                        if (tdMobTeam == null) {
                            tdMobTeam = scoreboard.registerNewTeam("td_mobs");
                            tdMobTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
                        }
                        tdMobTeam.addEntry(vehicleMob.getUniqueId().toString());
                        vehicleMob.setRemoveWhenFarAway(false);
                        vehicleMob.setPersistent(true);
                    }
                    // Mark the mount as a TD mob so it doesn't burn in sunlight (existing listener handles td_mob tag)
                    if (newVehicle instanceof org.bukkit.entity.AbstractHorse horse) {
                        horse.getPersistentDataContainer().set(
                            TDKeys.MOB,
                            org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
                    }
                }

                // Spawn new entity at target location
                org.bukkit.entity.Mob newEntity = (org.bukkit.entity.Mob) com.pauljang.towerDefense.entities.MobManager.spawnPlain(
                    finalTeleportLoc, entityType);

                // Mount the new entity on the new vehicle
                if (newVehicle != null) {
                    newVehicle.addPassenger(newEntity);
                }

                // Restore properties - use scoreboard team for collision instead of setCollidable
                org.bukkit.scoreboard.Scoreboard scoreboard = org.bukkit.Bukkit.getScoreboardManager().getMainScoreboard();
                org.bukkit.scoreboard.Team tdMobTeam = scoreboard.getTeam("td_mobs");
                if (tdMobTeam == null) {
                    tdMobTeam = scoreboard.registerNewTeam("td_mobs");
                    tdMobTeam.setOption(org.bukkit.scoreboard.Team.Option.COLLISION_RULE, org.bukkit.scoreboard.Team.OptionStatus.NEVER);
                }
                tdMobTeam.addEntry(newEntity.getUniqueId().toString());
                newEntity.setRemoveWhenFarAway(false);
                newEntity.setPersistent(true);
                com.pauljang.towerDefense.entities.MobManager.stopThinking(newEntity);
                // First of all, because it changes a slime's health and speed as well
                if (newEntity instanceof org.bukkit.entity.Slime newSlime && finalTarget instanceof org.bukkit.entity.Slime oldSlime) {
                    newSlime.setSize(oldSlime.getSize());
                }

                // Copy ALL attributes from old entity to new entity
                if (maxHealthAttr != null) {
                    org.bukkit.attribute.AttributeInstance newMaxHealthAttr = newEntity.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
                    if (newMaxHealthAttr != null) {
                        newMaxHealthAttr.setBaseValue(maxHealth);
                        // Guard against NaN / out-of-range carried health (a source of the
                        // "had NaN health set" console spam), clamping into the valid [0, max] band.
                        double safeHealth = health;
                        double newMax = newMaxHealthAttr.getValue();
                        if (Double.isNaN(safeHealth) || safeHealth <= 0.0) safeHealth = newMax;
                        newEntity.setHealth(Math.min(safeHealth, newMax));
                    }
                }

                // Copy movement speed
                org.bukkit.attribute.AttributeInstance oldSpeed = finalTarget.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
                if (oldSpeed != null) {
                    org.bukkit.attribute.AttributeInstance newSpeed = newEntity.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED);
                    if (newSpeed != null) {
                        newSpeed.setBaseValue(oldSpeed.getBaseValue());
                    }
                }

                // Copy knockback resistance
                org.bukkit.attribute.AttributeInstance oldKB = finalTarget.getAttribute(org.bukkit.attribute.Attribute.KNOCKBACK_RESISTANCE);
                if (oldKB != null) {
                    org.bukkit.attribute.AttributeInstance newKB = newEntity.getAttribute(org.bukkit.attribute.Attribute.KNOCKBACK_RESISTANCE);
                    if (newKB != null) {
                        newKB.setBaseValue(oldKB.getBaseValue());
                    }
                }

                // Copy armor
                org.bukkit.attribute.AttributeInstance oldArmor = finalTarget.getAttribute(org.bukkit.attribute.Attribute.ARMOR);
                if (oldArmor != null) {
                    org.bukkit.attribute.AttributeInstance newArmor = newEntity.getAttribute(org.bukkit.attribute.Attribute.ARMOR);
                    if (newArmor != null) {
                        newArmor.setBaseValue(oldArmor.getBaseValue());
                    }
                }

                // Copy equipment
                if (finalTarget.getEquipment() != null && newEntity.getEquipment() != null) {
                    newEntity.getEquipment().setHelmet(finalTarget.getEquipment().getHelmet());
                    newEntity.getEquipment().setItemInMainHand(finalTarget.getEquipment().getItemInMainHand());
                }

                // Copy baby/adult state for zombies
                if (newEntity instanceof org.bukkit.entity.Zombie newZombie && finalTarget instanceof org.bukkit.entity.Zombie oldZombie) {
                    newZombie.setBaby(oldZombie.isBaby());
                }

                // Copy the charge of creepers
                if (newEntity instanceof org.bukkit.entity.Creeper newCreeper && finalTarget instanceof org.bukkit.entity.Creeper oldCreeper) {
                    newCreeper.setPowered(oldCreeper.isPowered());
                }

                // Copy gravity
                newEntity.setGravity(finalTarget.hasGravity());

                // Copy all PDC data to new entity
                for (org.bukkit.NamespacedKey key : pdc.getKeys()) {
                    // Copy each data type
                    if (pdc.has(key, org.bukkit.persistence.PersistentDataType.STRING)) {
                        newEntity.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.STRING,
                            pdc.get(key, org.bukkit.persistence.PersistentDataType.STRING));
                    } else if (pdc.has(key, org.bukkit.persistence.PersistentDataType.INTEGER)) {
                        newEntity.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.INTEGER,
                            pdc.get(key, org.bukkit.persistence.PersistentDataType.INTEGER));
                    } else if (pdc.has(key, org.bukkit.persistence.PersistentDataType.BYTE)) {
                        newEntity.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.BYTE,
                            pdc.get(key, org.bukkit.persistence.PersistentDataType.BYTE));
                    } else if (pdc.has(key, org.bukkit.persistence.PersistentDataType.LONG)) {
                        newEntity.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.LONG,
                            pdc.get(key, org.bukkit.persistence.PersistentDataType.LONG));
                    } else if (pdc.has(key, org.bukkit.persistence.PersistentDataType.DOUBLE)) {
                        newEntity.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.DOUBLE,
                            pdc.get(key, org.bukkit.persistence.PersistentDataType.DOUBLE));
                    }
                }

                // Update TDMob to point to new entity using reflection
                java.lang.reflect.Field entityField;
                try {
                    entityField = finalTDMob.getClass().getDeclaredField("entity");
                    entityField.setAccessible(true);
                    entityField.set(finalTDMob, newEntity);
                } catch (Exception e) {
                    e.printStackTrace();
                    // If reflection fails, the mob will be lost - clean up new entity
                    newEntity.remove();
                    return;
                }

                // Update the mob's waypoint state to match its new position on the path
                // Trim history to only include waypoints before the new target
                java.util.List<String> newHistory = new java.util.ArrayList<>();
                for (String wpId : finalTDMob.getPathHistory()) {
                    if (wpId.equals(finalNewTargetWpId)) {
                        break;
                    }
                    newHistory.add(wpId);
                }
                finalTDMob.setPathHistory(newHistory);
                finalTDMob.setCurrentWaypointId(finalNewTargetWpId);

                // Re-add to active mobs - CRITICAL for mob to continue existing
                plugin.getMobManager().addActiveMob(finalTDMob);

                // Update health bar
                plugin.getMobManager().updateHealthBar(newEntity);


                // Effects at destination
                newEntity.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, finalTeleportLoc, 15, 0.5, 0.5, 0.5, 0.1);
                newEntity.getWorld().playSound(finalTeleportLoc, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.2f);

                // Zero velocity
                newEntity.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
            });
        }
    }

    private void shootTarget(Tower tower, Mob target) {
        double height = 2.5; // Default for 3-block multiblock
        if (tower.getStructureSize() != null) {
            height = tower.getStructureSize().getBlockY() - 0.5;
        }
        Location start = tower.getCenterLocation().clone().add(0, height, 0);
        String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        double range = tower.getRange();

        switch (tower.getType()) {
            case ARCHER -> {
                // Breeze deflects single-target Archer projectiles; Silverfish and Blazes are listed as immune.
                if (target.getType() == org.bukkit.entity.EntityType.BREEZE || isMobImmuneToTower(target, "ARCHER")) {
                    start.getWorld().playSound(target.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1f);
                    return;
                }
                hit(target, tower, tower.getDamage());
                drawParticleLine(start, target.getEyeLocation(), org.bukkit.Particle.CRIT);
                start.getWorld().playSound(start, Sound.ENTITY_ARROW_SHOOT, 0.8f, 1.2f);
            }
            case FIRE -> {
                int fireTicks = plugin.getTowerConfigManager().getStat(TowerType.FIRE, tower.getLevel(), "fire_ticks", 60 + (tower.getLevel() - 1) * 40);
                double damage = tower.getDamage();
                java.util.List<Mob> targets = getAllMobsInRadius(tower.getCenterLocation(), range, towerArena);
                org.bukkit.NamespacedKey fireDmgKey = TDKeys.FIRE_DAMAGE;
                for (Mob mob : targets) {
                    // Immune mobs take no fire damage, so they shouldn't look like they're burning either.
                    if (mob.getPersistentDataContainer().has(TDKeys.FIRE_IMMUNE, org.bukkit.persistence.PersistentDataType.BYTE)) continue;
                    mob.setFireTicks(fireTicks);
                    mob.getPersistentDataContainer().set(fireDmgKey, org.bukkit.persistence.PersistentDataType.DOUBLE, damage);
                }
                drawWave(tower.getCenterLocation(), range, org.bukkit.Particle.FLAME);
                start.getWorld().playSound(start, Sound.ENTITY_BLAZE_SHOOT, 0.8f, 1.0f);
            }
            case PRISMARINE -> {
                int slowLvl = plugin.getTowerConfigManager().getStat(TowerType.PRISMARINE, tower.getLevel(), "slowness_level", tower.getLevel());
                int slowDur = plugin.getTowerConfigManager().getStat(TowerType.PRISMARINE, tower.getLevel(), "slowness_duration", 40 + (tower.getLevel() - 1) * 20);
                double damage = tower.getDamage();
                java.util.List<Mob> targets = getMobsInRadius(tower.getCenterLocation(), range, towerArena);
                for (Mob mob : targets) {
                    hit(mob, tower, damage);
                    mob.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, slowDur, slowLvl - 1));
                    plugin.getMobManager().tryVexSplit(mob); // Vex splits when slowed
                }
                drawWave(tower.getCenterLocation(), range, org.bukkit.Particle.BUBBLE_POP);
                start.getWorld().playSound(start, Sound.ENTITY_PLAYER_SPLASH, 0.8f, 1.2f);
            }
            case CHORUS -> {
                for (Mob mob : chorusTargets(tower, target, towerArena)) teleportBack(tower, mob);
            }
            case POISON -> {
                int poisonDur = plugin.getTowerConfigManager().getStat(TowerType.POISON, tower.getLevel(), "poison_duration", 60 + (tower.getLevel() - 1) * 20);
                double damage = tower.getDamage();
                java.util.List<Mob> targets = getMobsInRadius(tower.getCenterLocation(), range, towerArena);
                
                drawWave(tower.getCenterLocation(), range, org.bukkit.Particle.WITCH);

                org.bukkit.NamespacedKey poisonDmgKey = TDKeys.POISON_DAMAGE;
                org.bukkit.NamespacedKey poisonedUntilKey = TDKeys.POISONED_UNTIL;
                long poisonEndTime = GameClock.now() + poisonDur;
                for (Mob mob : targets) {
                    if (isMobImmuneToTower(mob, "POISON")) {
                        continue; // Poison-immune mobs take no damage and show no ðŸ¤¢ indicator
                    }
                    mob.getPersistentDataContainer().set(poisonDmgKey, org.bukkit.persistence.PersistentDataType.DOUBLE, damage);
                    // Drive poison through a PDC timestamp rather than the vanilla POISON effect: undead
                    // mobs (Zombies, Skeletons, â€¦) are immune to that effect, which silently dropped both
                    // the damage-over-time and the ðŸ¤¢ health-bar symbol. Extend the window if longer.
                    long existing = mob.getPersistentDataContainer().getOrDefault(poisonedUntilKey, org.bukkit.persistence.PersistentDataType.LONG, 0L);
                    mob.getPersistentDataContainer().set(poisonedUntilKey, org.bukkit.persistence.PersistentDataType.LONG, Math.max(existing, poisonEndTime));
                }
                start.getWorld().playSound(start, Sound.BLOCK_BREWING_STAND_BREW, 0.8f, 1.0f);
            }
            case ICE -> {
                int slowDur = plugin.getTowerConfigManager().getStat(TowerType.ICE, tower.getLevel(), "freeze_duration", 40 + (tower.getLevel() - 1) * 20);
                double damage = tower.getDamage();
                // The tower fires as soon as the first mob is in range, when the ones behind it are not yet. So the
                // cold also spreads around that mob, further with every tier.
                double spread = freezeRadius(tower.getLevel());
                java.util.Set<Mob> targets = new java.util.LinkedHashSet<>(getMobsInRadius(tower.getCenterLocation(), range, towerArena));
                targets.addAll(getMobsInRadius(target.getLocation(), spread, towerArena));
                drawWave(tower.getCenterLocation(), range, org.bukkit.Particle.SNOWFLAKE);
                drawWave(target.getLocation(), spread, org.bukkit.Particle.SNOWFLAKE);
                org.bukkit.NamespacedKey freezeKey = TDKeys.FROZEN_UNTIL;
                // Ice Tower (Freeze) checks td_freeze_immune; Prismarine (Slow) keeps td_slow_immune.
                org.bukkit.NamespacedKey freezeImmuneKey = TDKeys.FREEZE_IMMUNE;

                for (Mob mob : targets) {
                    if (mob.getPersistentDataContainer().has(freezeImmuneKey, org.bukkit.persistence.PersistentDataType.BYTE)
                            || isMobImmuneToTower(mob, "ICE") || isMobImmuneToTower(mob, "SLOW")) {
                        continue; // Skip freeze/ice-immune mobs (e.g. Warden) no damage, freeze, or slowness
                    }
                    hit(mob, tower, damage);

                    // Freeze for slowDur ticks
                    long freezeEndTime = GameClock.now() + Math.round(slowDur * com.pauljang.towerDefense.entities.Mastery.SLOW.left(mob));
                    mob.getPersistentDataContainer().set(freezeKey, org.bukkit.persistence.PersistentDataType.LONG, freezeEndTime);

                    // Apply slowness II to visually slow/halt animations and trigger the snowflake indicator
                    mob.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, slowDur, 2));
                    plugin.getMobManager().tryVexSplit(mob); // Vex splits when frozen/stunned
                }
                start.getWorld().playSound(start, Sound.BLOCK_POWDER_SNOW_BREAK, 0.8f, 1.2f);
            }
            case GOLEM -> {
                double damage = tower.getDamage();
                if (tower.getLevel() == 1) {
                    damage = plugin.getTowerConfigManager().getDamage(TowerType.GOLEM, 1, 150.0); // Copper Golem
                } else {
                    damage = plugin.getTowerConfigManager().getDamage(TowerType.GOLEM, 2, 300.0); // Iron Golem
                }
                
                hit(target, tower, damage);
                
                if (tower.getSpawnedGolem() != null && tower.getSpawnedGolem().isValid()) {
                    tower.getSpawnedGolem().swingMainHand();
                    Location golemLoc = tower.getSpawnedGolem().getLocation();
                    org.bukkit.util.Vector dir = target.getEyeLocation().toVector().subtract(golemLoc.toVector()).normalize();
                    golemLoc.setDirection(dir);
                    tower.getSpawnedGolem().teleport(golemLoc);
                }
                
                if (tower.getLevel() == 2) {
                    target.setVelocity(new org.bukkit.util.Vector(0, 0.8, 0));
                    start.getWorld().playSound(target.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 1.0f, 1.0f);
                    start.getWorld().spawnParticle(org.bukkit.Particle.CLOUD, target.getLocation(), 5, 0.2, 0.2, 0.2, 0.1);
                } else {
                    start.getWorld().playSound(target.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 0.8f, 1.3f);
                }
            }
            case HAPPY_GHAST -> {
                if (tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid()) {
                    org.bukkit.entity.HappyGhast ghast = tower.getSpawnedGhast();
                    
                    Location ghastLoc = ghast.getLocation();
                    org.bukkit.util.Vector dir = target.getEyeLocation().toVector().subtract(ghastLoc.toVector()).normalize();
                    ghastLoc.setDirection(dir);
                    ghast.teleport(ghastLoc);
                    
                    org.bukkit.Location spawnLoc = ghast.getLocation().add(dir.clone().multiply(3.0));
                    org.bukkit.entity.LargeFireball fireball = spawnLoc.getWorld().spawn(spawnLoc, org.bukkit.entity.LargeFireball.class, fb -> {
                        fb.setShooter(ghast);
                        fb.setDirection(dir);
                        fb.setIsIncendiary(false);
                        fb.setYield(0.0f);
                        fb.setMetadata("td_happy_fireball", new org.bukkit.metadata.FixedMetadataValue(plugin, tower));
                    });
                    ghast.getWorld().playSound(ghast.getLocation(), Sound.ENTITY_GHAST_SHOOT, 1.0f, 1.0f);
                    if (isBreeze(target)) {
                        // A shot that misses a ground mob still lands next to it, but it flies past a Breeze in the
                        // air. So this one explodes as soon as it has flown far enough.
                        double distance = spawnLoc.distance(target.getEyeLocation());
                        new BukkitRunnable() {
                            @Override
                            public void run() {
                                if (!fireball.isValid()) {
                                    cancel();
                                } else if (fireball.getLocation().distance(spawnLoc) >= distance) {
                                    cancel();
                                    explodeFireball(tower, fireball);
                                }
                            }
                        }.runTaskTimer(plugin, 1L, 1L);
                    }
                }
            }
            case REDSTONE -> {
                // Passive Redstone Tower
            }
            case DRIPSTONE -> {
                playDripstoneStrike(tower, target.getLocation(), tower.getDamage(), target, false);

                // "Cave-In": spikes sweep back down the path behind the target, damaging everything in the
                // lane. T2 drops a single file of 3, T3 a wave 3 wide and 5 long.
                int rows = plugin.getTowerConfigManager().getStat(TowerType.DRIPSTONE, tower.getLevel(), "spike_rows", 0);
                int side = plugin.getTowerConfigManager().getStat(TowerType.DRIPSTONE, tower.getLevel(), "spike_columns", 1) / 2;
                if (rows > 0) {
                    com.pauljang.towerDefense.entities.TDMob tdMob = plugin.getMobManager().getActiveMobs().stream()
                            .filter(m -> m.getEntity().equals(target)).findFirst().orElse(null);

                    if (tdMob != null && tdMob.getPathHistory().size() >= 2) {
                        Location currentLoc = target.getLocation();
                        String prevWpId = tdMob.getPathHistory().get(tdMob.getPathHistory().size() - 2);
                        com.pauljang.towerDefense.data.TDWaypoint prevWp = tdMob.getWaypointGraph().get(prevWpId);

                        if (prevWp != null && prevWp.getLocation() != null) {
                            org.bukkit.util.Vector backDir = prevWp.getLocation().toVector().subtract(currentLoc.toVector());
                            if (isVertical(backDir) && tdMob.getNextWaypoint() != null) {
                                // Standing right on the previous waypoint: point away from the next one instead.
                                backDir = currentLoc.toVector().subtract(tdMob.getNextWaypoint().toVector());
                            }
                            if (isVertical(backDir)) return; // no direction to sweep in (normalize() would give NaN)
                            backDir.normalize();
                            org.bukkit.util.Vector rightDir = new org.bukkit.util.Vector(-backDir.getZ(), 0, backDir.getX()).normalize();

                            double waveDamage = tower.getDamage() * 0.5;

                            for (int length = 1; length <= rows; length++) {
                                for (int width = -side; width <= side; width++) {
                                    Location strikeLoc = currentLoc.clone()
                                            .add(backDir.clone().multiply(length))
                                            .add(rightDir.clone().multiply(width));

                                    long delay = length * 3L;
                                    org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                                        // isWave=true: the falling block applies its own AoE damage on impact.
                                        playDripstoneStrike(tower, strikeLoc, waveDamage, null, true);
                                    }, delay);
                                }
                            }
                        }
                    }
                }
            }
            case THUNDER -> {
                // Thunder strikes every mob on the path within range at once for full damage.
                for (Mob mob : getMobsInRadius(tower.getCenterLocation(), range, towerArena)) {
                    mob.getWorld().strikeLightningEffect(mob.getLocation());
                    hit(mob, tower, tower.getDamage());
                }
            }
            case TURRET -> {
                if ("scatter".equals(tower.getPathId())) {
                    int arrows = plugin.getTowerConfigManager().getStat(TowerType.TURRET, tower.getPathId(), tower.getLevel(), "arrows", 5);
                    double damage = tower.getDamage();

                    // Spawn arrows from above the top of the tower AND pushed horizontally out past the
                    // structure's footprint toward the target, so they never clip the tower's own blocks
                    // (which made spent arrows stick to the build).
                    double topHeight = (tower.getStructureSize() != null ? tower.getStructureSize().getBlockY() : 3) + 1.0;
                    Location towerTop = tower.getCenterLocation().clone().add(0, topHeight, 0);

                    // Horizontal aim direction (flatten Y) used to clear the footprint before re-aiming in 3D.
                    org.bukkit.util.Vector flatDir = target.getLocation().toVector().subtract(towerTop.toVector());
                    flatDir.setY(0);
                    if (flatDir.lengthSquared() < 1.0e-4) flatDir = new org.bukkit.util.Vector(0, 0, 1);
                    flatDir.normalize();

                    int structureWidth = tower.getStructureSize() != null ? tower.getStructureSize().getBlockX() : 5;
                    double clearOut = (structureWidth / 2.0) + 1.0;
                    Location safeStart = towerTop.clone().add(flatDir.clone().multiply(clearOut));

                    org.bukkit.util.Vector dir = target.getEyeLocation().toVector().subtract(safeStart.toVector()).normalize();

                    for (int i = 0; i < arrows; i++) {
                        // Offset spawn locations slightly so the arrows don't instantly collide with each other.
                        Location spawnLoc = safeStart.clone().add((Math.random() - 0.5) * 0.5, (Math.random() - 0.5) * 0.5, (Math.random() - 0.5) * 0.5);
                        org.bukkit.entity.Arrow arrow = safeStart.getWorld().spawn(spawnLoc, org.bukkit.entity.Arrow.class);
                        arrow.setDamage(damage);
                        arrow.setShooter(null);

                        // Apply a strong randomized spread to the velocity.
                        double spread = 0.35;
                        org.bukkit.util.Vector spreadDir = dir.clone().add(new org.bukkit.util.Vector(
                                (Math.random() - 0.5) * spread,
                                (Math.random() - 0.5) * spread,
                                (Math.random() - 0.5) * spread
                        )).normalize();

                        arrow.setVelocity(spreadDir.multiply(2.5));

                        // Despawn the arrow after 20 ticks (1s) so spent scatter arrows disappear quickly.
                        org.bukkit.entity.Arrow finalArrow = arrow;
                        org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                            if (finalArrow.isValid()) finalArrow.remove();
                        }, 20L);
                    }
                    start.getWorld().playSound(start, Sound.ENTITY_ARROW_SHOOT, 0.8f, 0.8f);
                } else { // gatling
                    if (target.getType() == org.bukkit.entity.EntityType.BREEZE) {
                        start.getWorld().playSound(target.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1f);
                        return;
                    }
                    // Vanilla ignores repeat hits for 10 ticks, which would swallow most of the Gatling's
                    // shots. Bypass that window for this hit, then restore it so the Gatling neither
                    // blocks nor helps the hits of other towers on the same mob.
                    int noDamageTicks = target.getNoDamageTicks();
                    double lastDamage = target.getLastDamage();
                    target.setNoDamageTicks(0);
                    hit(target, tower, tower.getDamage());
                    target.setNoDamageTicks(noDamageTicks);
                    target.setLastDamage(lastDamage);
                    drawParticleLine(start, target.getEyeLocation(), org.bukkit.Particle.CRIT);
                    // Fires up to 20x/s keep the click quiet
                    start.getWorld().playSound(start, Sound.BLOCK_LEVER_CLICK, 0.25f, 1.8f);
                }
            }
            case BOMBARDIER -> {
                if ("landmines".equals(tower.getPathId())) return; // handled in the ticker
                double radius = plugin.getTowerConfigManager().getStat(TowerType.BOMBARDIER, tower.getPathId(), tower.getLevel(), "radius", 3.5);
                double damage = tower.getDamage();
                Location targetLoc = target.getLocation().clone();

                // Spawn higher up so the bomb clears the tower's own structure instead of sticking inside it.
                Location bombStart = start.clone().add(0, 1.5, 0);

                org.bukkit.entity.TNTPrimed tnt = bombStart.getWorld().spawn(bombStart, org.bukkit.entity.TNTPrimed.class, t -> {
                    t.setFuseTicks(25);
                    t.setYield(0.0f);
                    t.setIsIncendiary(false);
                    t.setMetadata("td_bombardier", new org.bukkit.metadata.FixedMetadataValue(plugin, true));
                });
                org.bukkit.util.Vector dir = targetLoc.toVector().subtract(bombStart.toVector());
                double dist = Math.max(1.0, dir.length());
                // Boost the Y velocity so it arcs overhead and away from the tower.
                tnt.setVelocity(dir.normalize().multiply(0.07 * dist).setY(0.6));
                bombStart.getWorld().playSound(bombStart, Sound.ENTITY_TNT_PRIMED, 1.0f, 1.0f);

                // Detonate ourselves at fuse end (yield 0 means vanilla does no damage or block changes)
                org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    Location blast = tnt.isValid() ? tnt.getLocation() : targetLoc;
                    if (tnt.isValid()) tnt.remove();
                    blast.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION_EMITTER, blast, 1);
                    blast.getWorld().playSound(blast, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 0.9f);
                    for (Mob mob : getMobsInRadius(blast, radius, towerArena)) {
                        hit(mob, tower, damage);
                    }
                }, 25L);
            }
            case BEEHIVE -> {
                // Bees are managed in the ticker
            }
        }
    }

    // A 3D pointed-dripstone falls from above (rendered with a BlockDisplay so it's a true block in
    // the world without disrupting pathfinding) and deals damage exactly on impact. The T3 cave-in
    // wave ({@code isWave == true}) applies AoE damage within 1.5 blocks of the landing point.
    private void playDripstoneStrike(Tower tower, Location targetLoc, double damage, Mob target, boolean isWave) {
        Location startLoc = targetLoc.clone().add(0, 5.0, 0);
        if (startLoc.getWorld() == null) return;

        // Spawn a BlockDisplay for true 3D visuals: a Pointed Dripstone pointing downwards.
        org.bukkit.entity.BlockDisplay fallingSpike = startLoc.getWorld().spawn(startLoc, org.bukkit.entity.BlockDisplay.class, bd -> {
            org.bukkit.block.data.type.PointedDripstone data =
                    (org.bukkit.block.data.type.PointedDripstone) Material.POINTED_DRIPSTONE.createBlockData();
            data.setVerticalDirection(org.bukkit.block.BlockFace.DOWN); // Point downwards
            bd.setBlock(data);
            bd.setPersistent(false);
            // Center the 1x1 block on the location.
            bd.setTransformation(new org.bukkit.util.Transformation(
                    new org.joml.Vector3f(-0.5f, 0f, -0.5f),
                    new org.joml.Quaternionf(),
                    new org.joml.Vector3f(1f, 1f, 1f),
                    new org.joml.Quaternionf()
            ));
        });

        startLoc.getWorld().playSound(startLoc, Sound.BLOCK_POINTED_DRIPSTONE_FALL, 1.0f, 1.0f);
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());

        new BukkitRunnable() {
            int ticks = 0;
            @Override
            public void run() {
                if (ticks > 25 || !fallingSpike.isValid()) {
                    fallingSpike.remove();
                    this.cancel();
                    return;
                }

                Location current = fallingSpike.getLocation();
                // If the spike's world was torn down (e.g. the match ended mid-fall) its location can be
                // invalid; bail out rather than teleporting to a NaN position.
                if (current.getWorld() == null
                        || Double.isNaN(current.getX()) || Double.isNaN(current.getY()) || Double.isNaN(current.getZ())) {
                    fallingSpike.remove();
                    this.cancel();
                    return;
                }
                current.subtract(0, 0.4, 0);
                fallingSpike.teleport(current);

                if (current.getY() <= targetLoc.getY() + 0.5) {
                    current.getWorld().spawnParticle(org.bukkit.Particle.BLOCK, current, 15, 0.2, 0.1, 0.2, Material.POINTED_DRIPSTONE.createBlockData());
                    current.getWorld().playSound(current, Sound.BLOCK_POINTED_DRIPSTONE_LAND, 1.0f, 0.9f);

                    // Damage lands exactly when the block hits the ground.
                    if (isWave) {
                        for (Mob m : getMobsInRadius(current, 1.5, arena)) {
                            hit(m, tower, damage);
                        }
                    } else if (target != null && target.isValid() && !target.isDead()) {
                        hit(target, tower, damage);
                    }

                    fallingSpike.remove();
                    this.cancel();
                }
                ticks++;
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    private void setEntityScale(org.bukkit.entity.LivingEntity entity, double value) {
        try {
            org.bukkit.attribute.Attribute scaleAttr = null;
            String foundFieldName = "";
            try {
                java.lang.reflect.Field field = org.bukkit.attribute.Attribute.class.getField("GENERIC_SCALE");
                scaleAttr = (org.bukkit.attribute.Attribute) field.get(null);
                foundFieldName = "GENERIC_SCALE";
            } catch (Exception e) {
                try {
                    java.lang.reflect.Field field = org.bukkit.attribute.Attribute.class.getField("SCALE");
                    scaleAttr = (org.bukkit.attribute.Attribute) field.get(null);
                    foundFieldName = "SCALE";
                } catch (Exception e2) {
                    plugin.getLogger().warning("Failed to find GENERIC_SCALE or SCALE attribute via reflection!");
                }
            }
            if (scaleAttr != null) {
                org.bukkit.attribute.AttributeInstance instance = entity.getAttribute(scaleAttr);
                if (instance != null) {
                    instance.setBaseValue(value);
                    plugin.getLogger().info("Successfully set " + entity.getType() + " scale to " + value + " using attribute " + foundFieldName);
                } else {
                    plugin.getLogger().warning("AttributeInstance for " + foundFieldName + " was null on " + entity.getType());
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Error setting entity scale: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /** True for mobs that only Fire Towers can touch, such as high-tier Spiders. */
    public static boolean isUnseen(Mob mob) {
        return mob.hasPotionEffect(PotionEffectType.INVISIBILITY);
    }

    /** Every hit of a tower goes through here, so that the sender's Mob Mastery counts. */
    private static void hit(Mob mob, Tower tower, double damage) {
        double left = com.pauljang.towerDefense.entities.Mastery.afterHit(mob, tower.getType(), damage);
        if (left > 0 || damage <= 0) mob.damage(left);
    }

    /** Blows up a Happy Ghast's fireball without breaking blocks. Hurts every mob within 5 blocks. */
    public void explodeFireball(Tower tower, org.bukkit.entity.Entity fireball) {
        Location blast = fireball.getLocation();
        fireball.remove(); // a Breeze would send it flying on, to explode a second time
        blast.getWorld().spawnParticle(org.bukkit.Particle.EXPLOSION_EMITTER, blast, 1);
        blast.getWorld().playSound(blast, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.0f);
        for (Mob mob : getMobsInRadius(blast, 5.0, plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()))) {
            hit(mob, tower, tower.getDamage());
        }
    }

    private static boolean isBreeze(Mob mob) {
        return mob.getType() == org.bukkit.entity.EntityType.BREEZE;
    }

    /** Squared distance to a mob. Breezes hover high above the path but are only immune to projectiles, so their height doesn't count. */
    private static double reachSquared(Mob mob, Location from) {
        Location at = mob.getLocation();
        if (isBreeze(mob)) at.setY(from.getY());
        return at.distanceSquared(from);
    }

    /** The mobs towers can affect. Leaves out invisible ones, which are only for Fire Towers. */
    public java.util.List<Mob> getMobsInRadius(Location center, double radius, String arena) {
        java.util.List<Mob> seen = getAllMobsInRadius(center, radius, arena);
        seen.removeIf(TowerManager::isUnseen);
        return seen;
    }

    private java.util.List<Mob> getAllMobsInRadius(Location center, double radius, String arena) {
        java.util.List<Mob> result = new java.util.ArrayList<>();
        double radiusSq = radius * radius;
        for (com.pauljang.towerDefense.entities.TDMob tdMob : plugin.getMobManager().getActiveMobs()) {
            Mob mob = tdMob.getEntity();
            if (mob == null || mob.isDead() || !mob.isValid()) continue;
            if (!mob.getWorld().equals(center.getWorld())) continue;
            if (mob.getPersistentDataContainer().has(TDKeys.ARMAGEDDON_WITHER, org.bukkit.persistence.PersistentDataType.BYTE)) continue;

            String mobArena = mob.getPersistentDataContainer().get(
                TDKeys.ARENA,
                org.bukkit.persistence.PersistentDataType.STRING
            );
            if (mobArena == null) mobArena = "1";
            if (!arena.equals(mobArena)) continue;

            // Cylindrical (X/Z) range, ignoring vertical offset: flying mobs (Blaze, Breeze, Ghast) hover
            // several blocks up, so a spherical 3D check left them outside slow/AoE tower range even when
            // directly over the track — making them pseudo-immune. Matching the X/Z-only waypoint logic
            // brings them (and tall/elevated towers' reach) back in line.
            double dxr = mob.getLocation().getX() - center.getX();
            double dzr = mob.getLocation().getZ() - center.getZ();
            if (dxr * dxr + dzr * dzr <= radiusSq) {
                result.add(mob);
            }
        }
        return result;
    }

    /**
     * Walks the tower's arena waypoint graph from waypoint "0" (following splits) and returns
     * the track locations within the tower's range, in path order.
     */
    private java.util.List<Location> getTrackLocationsWithinRange(Tower tower) {
        java.util.List<Location> result = new java.util.ArrayList<>();
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph =
                plugin.getWaypointConfigManager().getWaypointGraph(arena);
        if (graph == null || graph.isEmpty()) return result;

        double rangeSq = tower.getRange() * tower.getRange();
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        queue.add("0");
        while (!queue.isEmpty()) {
            String id = queue.poll();
            if (!visited.add(id)) continue;
            com.pauljang.towerDefense.data.TDWaypoint wp = graph.get(id);
            if (wp == null) continue;
            Location loc = wp.getLocation();
            if (loc != null && loc.getWorld() != null
                    && loc.getWorld().equals(tower.getCenterLocation().getWorld())
                    && loc.distanceSquared(tower.getCenterLocation()) <= rangeSq) {
                result.add(loc.clone());
            }
            queue.addAll(wp.getNextIds());
        }
        return result;
    }

    /**
     * Returns the path segments (adjacent waypoint pairs) whose endpoints both sit within the
     * tower's radius. Used to scatter hazards/mines anywhere along a segment, not just on waypoints.
     * BFS with a visited set keeps this safe on cyclic waypoint graphs.
     */
    private java.util.List<Location[]> getTrackSegmentsWithinRange(Tower tower) {
        java.util.List<Location[]> result = new java.util.ArrayList<>();
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        java.util.Map<String, com.pauljang.towerDefense.data.TDWaypoint> graph =
                plugin.getWaypointConfigManager().getWaypointGraph(arena);
        if (graph == null || graph.isEmpty()) return result;

        double rangeSq = tower.getRange() * tower.getRange();
        Location center = tower.getCenterLocation();
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        queue.add("0");
        while (!queue.isEmpty()) {
            String id = queue.poll();
            if (!visited.add(id)) continue;
            com.pauljang.towerDefense.data.TDWaypoint wp = graph.get(id);
            if (wp == null) continue;
            Location loc = wp.getLocation();
            for (String nextId : wp.getNextIds()) {
                com.pauljang.towerDefense.data.TDWaypoint next = graph.get(nextId);
                if (next != null && next.getLocation() != null && loc != null
                        && loc.getWorld() != null
                        && loc.getWorld().equals(center.getWorld())
                        && loc.getWorld().equals(next.getLocation().getWorld())) {
                    // Clip the segment to the slice that actually lies within range and return that
                    // sub-segment. A tower placed mid-segment, with NEITHER waypoint in range, still
                    // gets the part of the path crossing its radius — so callers (gold barrels,
                    // dripstone, landmines) that pick a random point along the returned segment can
                    // land anywhere on the in-range path, not just next to waypoints.
                    Location[] clipped = clipSegmentToRange(loc, next.getLocation(), center, rangeSq);
                    if (clipped != null) result.add(clipped);
                }
                queue.add(nextId);
            }
        }
        return result;
    }

    /**
     * Clips the path segment A→B to the portion inside the sphere centred at {@code center} with the
     * given squared radius, returning the in-range endpoints (cloned) or {@code null} if the segment
     * never enters range. Solves |A + t·(B−A) − center|² ≤ rangeSq for t ∈ [0, 1].
     */
    private Location[] clipSegmentToRange(Location a, Location b, Location center, double rangeSq) {
        org.bukkit.util.Vector d = b.toVector().subtract(a.toVector());
        org.bukkit.util.Vector f = a.toVector().subtract(center.toVector());
        double aa = d.dot(d);
        if (aa < 1.0e-9) {
            // Degenerate segment (coincident waypoints): treat it as a single point.
            return f.dot(f) <= rangeSq ? new Location[]{a.clone(), b.clone()} : null;
        }
        double bb = 2.0 * f.dot(d);
        double cc = f.dot(f) - rangeSq;
        double disc = bb * bb - 4.0 * aa * cc;
        if (disc < 0) return null; // the segment's line never reaches the sphere
        double sqrt = Math.sqrt(disc);
        double t0 = Math.max(0.0, (-bb - sqrt) / (2.0 * aa));
        double t1 = Math.min(1.0, (-bb + sqrt) / (2.0 * aa));
        if (t0 > t1) return null; // the in-range interval lies outside [0, 1]
        Location start = a.clone().add(d.clone().multiply(t0));
        Location end = a.clone().add(d.clone().multiply(t1));
        return new Location[]{start, end};
    }

    /**
     * Returns true if the mob's {@code td_immunities} persistent-data string lists the given tower
     * keyword (case-insensitive), e.g. "POISON", "CHORUS", "ICE", "SLOW".
     */
    private boolean isMobImmuneToTower(Mob mob, String towerKeyword) {
        if (towerKeyword.equals("CHORUS") && mob.getPersistentDataContainer().has(TDKeys.SLOW_SHIELDED, org.bukkit.persistence.PersistentDataType.BYTE)) return true;
        String immunities = mob.getPersistentDataContainer().get(
                TDKeys.IMMUNITIES,
                org.bukkit.persistence.PersistentDataType.STRING);
        if (immunities == null || immunities.isEmpty()) return false;
        return immunities.toUpperCase().contains(towerKeyword.toUpperCase());
    }

    /** Redstone Towers speed up every tower except each other and Chorus Towers. */
    private static boolean canBeBoosted(Tower tower) {
        return tower.getType() != TowerType.REDSTONE && tower.getType() != TowerType.CHORUS;
    }

    private boolean isRedstoneBoosted(Tower targetTower) {
        if (!canBeBoosted(targetTower)) return false;
        Location targetLoc = targetTower.getCenterLocation();
        String targetArena = plugin.getPlotConfigManager().getPlotArena(targetTower.getPlotId());
        
        for (Tower tower : placedTowers.values()) {
            if (tower.getType() == TowerType.REDSTONE && !tower.isDisabled()) {
                String redstoneArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
                if (!targetArena.equals(redstoneArena)) continue;
                
                double range = tower.getRange();
                if (tower.getCenterLocation().distanceSquared(targetLoc) <= range * range) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A ring of particles that grows from the center to the given radius, one step per tick. */
    private void drawWave(Location center, double radius, org.bukkit.Particle particle) {
        final Location middle = center.clone().add(0, 1.0, 0);
        new BukkitRunnable() {
            double r = 1.0;
            @Override
            public void run() {
                // The match world can be gone before the wave has finished.
                if (r > radius || !middle.isWorldLoaded()) {
                    cancel();
                    return;
                }
                int count = (int) (2 * Math.PI * r * 1.5);
                for (int i = 0; i < count; i++) {
                    double angle = 2 * Math.PI * i / count;
                    middle.getWorld().spawnParticle(particle, middle.clone().add(Math.cos(angle) * r, 0, Math.sin(angle) * r), 1, 0.1, 0.1, 0.1, 0.0);
                }
                r += 1.0;
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    private void drawParticleLine(Location start, Location end, org.bukkit.Particle particle) {
        double distance = start.distance(end);
        org.bukkit.util.Vector direction = end.toVector().subtract(start.toVector()).normalize();

        for (double d = 0; d < distance; d += 0.25) {
            Location point = start.clone().add(direction.clone().multiply(d));
            start.getWorld().spawnParticle(particle, point, 1, 0.0, 0.0, 0.0, 0.0);
        }
    }

    /**
     * Gold cost to re-enable a Wither-disabled tower: its base (Tier 1) build cost, or the configured share of
     * everything paid for the tower if that is more.
     */
    public int getReenableGoldCost(Tower tower) {
        int base = plugin.getTowerConfigManager().getCost(tower.getType(), 1, tower.getType().getCost());
        double percent = plugin.getConfig().getDouble("game.armageddon-repair-cost-percent", 0);
        return Math.max(base, (int) (Math.round(tower.getTotalValue() * percent / 100.0 / 5.0) * 5));
    }

    /** TD-XP cost to re-enable a Wither-disabled tower: ~20% of its gold cost, min 15, rounded to 5. */
    public int getReenableXpCost(Tower tower) {
        int xp = (int) (Math.round(getReenableGoldCost(tower) * 0.2 / 5.0) * 5);
        return Math.max(15, xp);
    }

    /** " The Wither can't disable it for 3:00." for a protected tower, otherwise nothing. */
    public String describeWitherProtection(Tower tower) {
        return tower.isWitherProtected() ? " The Wither can't disable it for " + witherProtectionLeft(tower) + "." : "";
    }

    private static String witherProtectionLeft(Tower tower) {
        long seconds = GameClock.toSecondsCeil(Math.max(0, tower.getWitherProtectedUntil() - GameClock.now()));
        return String.format("%d:%02d", seconds / 60, seconds % 60);
    }

    /** Shows how long a repaired tower is still safe from the Wither, counting down while the menu is open. */
    private void showWitherProtection(Player player, Inventory gui, Tower tower) {
        if (!tower.isWitherProtected()) return;
        ItemStack filler = gui.getItem(4);
        Runnable draw = () -> gui.setItem(4, createGUIItem(Material.CLOCK,
                ChatColor.GREEN + "Safe from the Wither: " + ChatColor.WHITE + witherProtectionLeft(tower),
                ChatColor.GRAY + "After that, the Wither can",
                ChatColor.GRAY + "disable this tower again."));
        draw.run();
        new BukkitRunnable() {
            @Override
            public void run() {
                if (!gui.getViewers().contains(player)) {
                    cancel();
                } else if (tower.isWitherProtected()) {
                    draw.run();
                } else {
                    gui.setItem(4, filler);
                    cancel();
                }
            }
        }.runTaskTimer(plugin, 10L, 10L);
    }

    public int getRepairProtectionSeconds() {
        return plugin.getConfig().getInt("game.armageddon-repair-protection-seconds");
    }

    /** Brings a Wither-disabled (withered) tower back online and keeps the Wither off it for a while. */
    public void reenableTower(Tower tower) {
        tower.setArmageddonDisabled(false);
        tower.setDisabledUntil(0L);
        tower.setWitherProtectedUntil(GameClock.now() + GameClock.seconds(getRepairProtectionSeconds()));
        updateHologram(tower);
        Location c = tower.getCenterLocation();
        if (c != null && c.getWorld() != null) {
            c.getWorld().spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, c.clone().add(0, 1.5, 0), 15, 0.5, 0.8, 0.5, 0.0);
            c.getWorld().playSound(c, org.bukkit.Sound.BLOCK_BEACON_ACTIVATE, 0.8f, 1.4f);
        }
    }

    /** Shift-clicking a tower: repairs it with gold if it is withered, otherwise upgrades it, without opening its menu. */
    public void shiftClickTower(Player player, String plotId) {
        Tower tower = getTower(plotId);
        if (tower == null) return;
        if (tower.isArmageddonDisabled()) repairTower(player, tower, false);
        else upgradeTower(player, tower);
    }

    /** Pays to repair a withered tower, with EXP or with gold. */
    public void repairTower(Player player, Tower tower, boolean withExp) {
        int cost = withExp ? getReenableXpCost(tower) : getReenableGoldCost(tower);
        String currency = withExp ? "TD XP" : "Gold";
        boolean paid = withExp ? plugin.getGameManager().removeExp(player.getUniqueId(), cost) : plugin.getGameManager().removeGold(player.getUniqueId(), cost);
        if (!paid) {
            player.sendMessage(ChatColor.RED + "Not enough " + currency + "! Requires " + cost + " " + (withExp ? "XP" : "Gold") + ".");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }
        reenableTower(tower);
        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_reenable", "plot", tower.getPlotId(), withExp ? "xp_cost" : "gold_cost", cost);
        player.closeInventory();
        player.sendMessage(ChatColor.GREEN + "Tower re-enabled for " + cost + " " + currency + "!" + describeWitherProtection(tower));
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
    }

    /** Pays for the tower's next level. Opens the path menu instead if the tower has to choose a path first. Returns true if it was upgraded. */
    public boolean upgradeTower(Player player, Tower tower) {
        if (isBranchingType(tower.getType()) && tower.getLevel() == 1 && !tower.hasPath()) {
            player.closeInventory();
            openPathPickerGUI(player, tower.getPlotId(), tower.getType());
            return false;
        }
        int cost = tower.getUpgradeCost();
        if (cost == -1 || !plugin.getGameManager().removeGold(player.getUniqueId(), cost)) {
            player.sendMessage(ChatColor.RED + (cost == -1 ? "Tower is already at the maximum level!" : "Not enough Gold! Requires " + cost + " Gold."));
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return false;
        }
        finishUpgrade(player, tower, cost);
        if (tower.getType() == TowerType.REDSTONE) {
            updateAllTowerHologramsInArena(plugin.getPlotConfigManager().getPlotArena(tower.getPlotId()));
        }
        player.sendMessage(ChatColor.GREEN + "Upgraded " + tower.getType().getDisplayName() + ChatColor.GREEN + " to Level " + tower.getLevel() + "! (" + cost + " Gold)");
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
        return true;
    }

    /** Raises a tower by one level once it has been paid for. */
    public void finishUpgrade(Player player, Tower tower, int cost) {
        tower.incrementLevel();
        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_upgrade",
                "plot", tower.getPlotId(), "tower", tower.getType().name().toLowerCase(), "path", tower.getPathId(),
                "level", tower.getLevel(), "gold_cost", cost);
        // The bees come back by themselves, with the strength of the new level.
        for (org.bukkit.entity.Bee bee : tower.getSpawnedBees()) {
            if (bee != null && bee.isValid()) bee.remove();
        }
        tower.getSpawnedBees().clear();
        buildTowerStructure(tower);
        updateHologram(tower);
    }

    public void openManageTowerGUI(Player player, String plotId) {
        Tower tower = getTower(plotId);
        if (tower == null) return;

        // Withered (Armageddon-disabled) towers show a dedicated re-enable menu instead of the normal
        // management options: pay the tower's base (Tier 1) cost in Gold, or an equivalent in TD XP, to
        // bring it back online for the rest of the match (until another Wither skull strikes it).
        if (tower.isArmageddonDisabled()) {
            com.pauljang.towerDefense.ui.TDMenuHolder wHolder =
                    new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.MANAGE_TOWER, plotId);
            Inventory wGui = org.bukkit.Bukkit.createInventory(wHolder, 27, ChatColor.DARK_RED + "Withered Tower: " + plotId);
            wHolder.setInventory(wGui);
            ItemStack wFiller = createGUIItem(Material.BLACK_STAINED_GLASS_PANE, " ");
            for (int i = 0; i < 27; i++) wGui.setItem(i, wFiller);

            int goldCost = getReenableGoldCost(tower);
            int xpCost = getReenableXpCost(tower);

            wGui.setItem(13, createGUIItem(Material.WITHER_SKELETON_SKULL,
                    ChatColor.DARK_RED + "" + ChatColor.BOLD + tower.getType().getDisplayName() + " - Withered",
                    ChatColor.GRAY + "This tower was disabled by the Wither.",
                    ChatColor.GRAY + "Pay to bring it back online.",
                    ChatColor.GRAY + "The Wither can't disable it again for " + ChatColor.GREEN + getRepairProtectionSeconds() + " seconds" + ChatColor.GRAY + "."));
            wGui.setItem(11, createGUIItem(Material.GOLD_INGOT,
                    ChatColor.GOLD + "Re-enable with Gold",
                    ChatColor.GRAY + "Cost: " + ChatColor.YELLOW + goldCost + " Gold",
                    "",
                    ChatColor.GREEN + "Click to repair this tower."));
            wGui.setItem(15, createGUIItem(Material.EXPERIENCE_BOTTLE,
                    ChatColor.GREEN + "Re-enable with XP",
                    ChatColor.GRAY + "Cost: " + ChatColor.YELLOW + xpCost + " TD XP",
                    "",
                    ChatColor.GREEN + "Click to repair this tower."));

            player.openInventory(wGui);
            return;
        }

        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.MANAGE_TOWER, plotId);
        Inventory gui = org.bukkit.Bukkit.createInventory(holder, 54, ChatColor.DARK_BLUE + "Manage Tower: " + plotId);
        holder.setInventory(gui);

        // Fill background with gray stained glass pane
        ItemStack filler = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 54; i++) {
            gui.setItem(i, filler);
        }

        // Slot 13: Tower Info
        if (tower.getType() == TowerType.REDSTONE) {
            gui.setItem(13, createGUIItem(
                Material.BOOK,
                ChatColor.GREEN + "Tower Stats (" + tower.getType().getDisplayName() + ")",
                ChatColor.GRAY + "Level: " + ChatColor.YELLOW + tower.getLevel(),
                ChatColor.GRAY + "Boost Range: " + ChatColor.YELLOW + tower.getRange() + " blocks",
                ChatColor.GRAY + "Speed Boost: " + ChatColor.YELLOW + "30% (x0.7 Cooldown)"
            ));
        } else {
            java.util.List<String> stats = new java.util.ArrayList<>(java.util.List.of(
                ChatColor.GRAY + "Level: " + ChatColor.YELLOW + tower.getLevel()));
            if (tower.getType() == TowerType.GOLD) {
                stats.addAll(goldStats(null, 0, tower.getPathId(), tower.getLevel(), ""));
            } else {
                stats.add(ChatColor.GRAY + "Range: " + ChatColor.YELLOW + tower.getRange());
                stats.add(ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + String.format("%.1f", tower.getDamage()));
                stats.add(ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + String.format("%.1fs", tower.getCooldown() / 20.0));
            }
            if (usesTargeting(tower)) {
                stats.add(ChatColor.GRAY + "Targeting: " + ChatColor.YELLOW + tower.getTargetingMode().getDisplayName());
            }
            if (tower.getType() == TowerType.CHORUS) {
                stats.add(ChatColor.GRAY + "Mobs teleported at once: " + ChatColor.YELLOW + "up to " + chorusCount(tower.getLevel()));
            } else if (tower.getType() == TowerType.ICE) {
                stats.add(ChatColor.GRAY + "Freeze Radius: " + ChatColor.YELLOW + freezeRadius(tower.getLevel()));
            }
            gui.setItem(13, createGUIItem(
                Material.BOOK,
                ChatColor.GREEN + "Tower Stats (" + tower.getType().getDisplayName() + tower.getDisplayPathSuffix() + ")",
                stats.toArray(new String[0])
            ));
        }

        // Slot 15: Return Ghast button (Happy Ghast towers only)
        if (tower.getType() == TowerType.HAPPY_GHAST) {
            boolean ghastValid = tower.getSpawnedGhast() != null && tower.getSpawnedGhast().isValid();
            String ghastStatus = ghastValid ? ChatColor.GREEN + "Ghast is active" : ChatColor.RED + "Ghast not found";
            gui.setItem(15, createGUIItem(
                Material.FEATHER,
                ChatColor.AQUA + "Return Ghast to Tower",
                ghastStatus,
                ChatColor.GRAY + "Click to teleport the Ghast back to its post",
                ChatColor.GRAY + "and eject any passengers."
            ));
        }

        // Slot 22: Upgrade Tower
        // Branching towers at base Level 1: upgrading opens the path picker (Gatling/Scatter, etc.).
        // getUpgradeCost() would report -1 here (the default path tops out at Level 1), so this case
        // must be handled before the normal upgrade/maxed logic.
        int nextLvl = tower.getLevel() + 1;
        int cost = tower.getUpgradeCost();
        if (isBranchingType(tower.getType()) && tower.getLevel() == 1 && !tower.hasPath()) {
            gui.setItem(22, createGUIItem(
                Material.ANVIL,
                ChatColor.GOLD + "Choose Upgrade Path",
                ChatColor.GRAY + "This tower branches into " + getPathNamesInOrder(tower.getType()).size() + " paths at Level 2.",
                "",
                ChatColor.GREEN + "Click to pick a path and upgrade!"
            ));
        } else if (cost != -1) {
            double nextRange = plugin.getTowerConfigManager().getRange(tower.getType(), tower.getPathId(), nextLvl, tower.getRange() + 1.5);
            double nextDamage = plugin.getTowerConfigManager().getDamage(tower.getType(), tower.getPathId(), nextLvl, tower.getDamage() + 1.5);
            long nextCooldown = plugin.getTowerConfigManager().getCooldown(tower.getType(), tower.getPathId(), nextLvl, Math.max(8L, tower.getCooldown() - 2L));
            
            if (tower.getType() == TowerType.REDSTONE) {
                gui.setItem(22, createGUIItem(
                    Material.ANVIL,
                    ChatColor.GOLD + "Upgrade Tower (Lvl " + tower.getLevel() + " -> " + nextLvl + ")",
                    ChatColor.GRAY + "Cost: " + ChatColor.YELLOW + cost + " Gold",
                    "",
                    ChatColor.GRAY + "Stats Increase:",
                    ChatColor.GRAY + " - Boost Range: " + ChatColor.YELLOW + tower.getRange() + ChatColor.GREEN + " -> " + nextRange
                ));
            } else {
                java.util.List<String> lore = new java.util.ArrayList<>(java.util.List.of(
                    ChatColor.GRAY + "Cost: " + ChatColor.YELLOW + cost + " Gold",
                    "",
                    ChatColor.GRAY + "Stats Increase:"));
                if (tower.getType() == TowerType.GOLD) {
                    lore.addAll(goldStats(tower.getPathId(), tower.getLevel(), tower.getPathId(), nextLvl, " - "));
                } else {
                    lore.add(ChatColor.GRAY + " - Range: " + ChatColor.YELLOW + tower.getRange() + ChatColor.GREEN + " -> " + nextRange);
                    lore.add(ChatColor.GRAY + " - Damage: " + ChatColor.YELLOW + String.format("%.1f", tower.getDamage()) + ChatColor.GREEN + " -> " + String.format("%.1f", nextDamage));
                    lore.add(ChatColor.GRAY + " - Speed: " + ChatColor.YELLOW + String.format("%.1fs", tower.getCooldown() / 20.0) + ChatColor.GREEN + " -> " + String.format("%.1fs", nextCooldown / 20.0));
                }
                if (tower.getType() == TowerType.CHORUS) {
                    lore.add(ChatColor.GRAY + " - Mobs teleported: " + ChatColor.YELLOW + chorusCount(tower.getLevel()) + ChatColor.GREEN + " -> " + chorusCount(nextLvl));
                } else if (tower.getType() == TowerType.DRIPSTONE) {
                    lore.add(ChatColor.GRAY + " - Spikes: " + ChatColor.YELLOW + spikeCount(tower.getLevel()) + ChatColor.GREEN + " -> " + spikeCount(nextLvl));
                }
                if ("gambling".equals(tower.getPathId())) {
                    lore.add(ChatColor.GRAY + " - Bad luck: " + ChatColor.YELLOW + gamblingBadLuck(tower.getLevel()) + ChatColor.GREEN + " -> " + gamblingBadLuck(nextLvl));
                }
                if (tower.getType() == TowerType.ICE) {
                    lore.add(ChatColor.GRAY + " - Freeze Radius: " + ChatColor.YELLOW + freezeRadius(tower.getLevel()) + ChatColor.GREEN + " -> " + freezeRadius(nextLvl));
                }
                String newAbility = newAbility(tower.getType(), nextLvl);
                if (newAbility != null) {
                    lore.add("");
                    lore.add(ChatColor.GREEN + "New: " + newAbility);
                }
                gui.setItem(22, createGUIItem(
                    Material.ANVIL,
                    ChatColor.GOLD + "Upgrade Tower (Lvl " + tower.getLevel() + " -> " + nextLvl + ")",
                    lore.toArray(new String[0])
                ));
            }
        } else {
            gui.setItem(22, createGUIItem(
                Material.BEDROCK,
                ChatColor.RED + "Tower Maxed Out",
                ChatColor.GRAY + "This tower is at the maximum level."
            ));
        }

        // Slot 31: Targeting Mode / Affected Towers for Redstone
        if (tower.getType() == TowerType.REDSTONE) {
            java.util.List<String> affectedLores = new java.util.ArrayList<>();
            affectedLores.add(ChatColor.GRAY + "Provides a " + ChatColor.RED + "30% attack speed boost" + ChatColor.GRAY + " (x0.7 Cooldown) to nearby towers.");
            affectedLores.add(ChatColor.GRAY + "Does not affect Chorus Towers.");
            affectedLores.add(ChatColor.GRAY + "Range: " + ChatColor.YELLOW + tower.getRange() + " blocks");
            affectedLores.add("");
            affectedLores.add(ChatColor.GOLD + "Affected Towers:");
            
            Location rsLoc = tower.getCenterLocation();
            double range = tower.getRange();
            String rsArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            int count = 0;
            
            for (Tower other : placedTowers.values()) {
                if (other != tower && canBeBoosted(other)) {
                    String otherArena = plugin.getPlotConfigManager().getPlotArena(other.getPlotId());
                    if (rsArena.equals(otherArena) && other.getCenterLocation().distanceSquared(rsLoc) <= range * range) {
                        affectedLores.add(ChatColor.YELLOW + " - " + other.getType().getDisplayName() + " (" + other.getPlotId() + ") [Lvl " + other.getLevel() + "]");
                        count++;
                    }
                }
            }
            if (count == 0) {
                affectedLores.add(ChatColor.RED + " (No towers in range)");
            }
            
            gui.setItem(31, createGUIItem(
                Material.REDSTONE,
                ChatColor.RED + "" + ChatColor.BOLD + "Redstone Boost Status",
                affectedLores.toArray(new String[0])
            ));
        } else if (usesTargeting(tower)) {
            gui.setItem(31, createGUIItem(
                Material.COMPASS,
                ChatColor.AQUA + "Targeting Mode",
                ChatColor.GRAY + "Current Priority: " + ChatColor.YELLOW + tower.getTargetingMode().getDisplayName(),
                "",
                ChatColor.GRAY + "Click to cycle priorities:",
                ChatColor.GRAY + " -> FIRST -> LAST -> STRONG -> WEAK -> CLOSE"
            ));
        }

        // Slot 40: Destroy/Sell Tower
        int refund = tower.getTotalValue() / 2;
        gui.setItem(40, createGUIItem(
            Material.RED_WOOL,
            ChatColor.RED + "" + ChatColor.BOLD + "Destroy Tower",
            ChatColor.GRAY + (tower.getOwnerId() == null || tower.getOwnerId().equals(player.getUniqueId())
                    ? "Demolishes the tower on this plot." : "Only the player who placed it can do this."),
            ChatColor.GOLD + "Refund: " + ChatColor.YELLOW + refund + " Gold"
        ));

        player.openInventory(gui);
        showWitherProtection(player, gui, tower);
        player.playSound(player.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.8f, 1.2f);
    }

    // The buy-tower content slots, and the tower placed in each by the original (hand-authored) layout.
    // The GUI builds every tower's item at its original slot, then lays them out in getBuyTowerOrder();
    // the click handler maps a clicked slot back to a type via the same order.
    // Display slots: the nine 3x3 towers fill one row, the six 5x5 towers sit in the row below their label.
    private static final int[] BUY_TOWER_SLOTS = {18, 19, 20, 21, 22, 23, 24, 25, 26, 37, 38, 39, 41, 42, 43};
    /** Towers that need a 5x5 plot. All others also fit on a 3x3 plot. */
    private static final java.util.Set<TowerType> BIG_TOWERS = java.util.EnumSet.of(TowerType.GOLEM,
            TowerType.HAPPY_GHAST, TowerType.TURRET, TowerType.BOMBARDIER, TowerType.THUNDER, TowerType.BEEHIVE);

    public static boolean needsBigPlot(TowerType type) {
        return BIG_TOWERS.contains(type);
    }

    // Source slots the openBuyTowerGUI build section writes each BUY_TOWER_ORIGINAL[i] item to before the
    // cost-sort re-lays them out. Kept separate from the display slots so the hardcoded build positions
    // don't have to change when the display layout does.
    private static final int[] BUY_TOWER_BUILD_SLOTS = {10, 11, 12, 13, 14, 15, 16, 28, 29, 30, 31, 32, 33, 34, 19};
    private static final TowerType[] BUY_TOWER_ORIGINAL = {
            TowerType.ARCHER, TowerType.FIRE, TowerType.PRISMARINE, TowerType.CHORUS, TowerType.REDSTONE,
            TowerType.POISON, TowerType.ICE, TowerType.GOLEM, TowerType.HAPPY_GHAST, TowerType.DRIPSTONE,
            TowerType.THUNDER, TowerType.TURRET, TowerType.BOMBARDIER, TowerType.BEEHIVE, TowerType.GOLD};

    // ===================== GOLD TOWER: gold-bundle barrels =====================
    // The Gold Tower spawns barrels (BlockDisplay + Interaction) on the track; the player clicks them to
    // claim gold. Three paths: high_roller (big payout, tight despawn), syndicate (auto-collect, taxed),
    // gambling (random payout or a random good/bad event). See towers.yaml.

    private org.bukkit.NamespacedKey barrelKey() { return new org.bukkit.NamespacedKey(plugin, "td_gold_barrel"); }
    private org.bukkit.NamespacedKey barrelPlotKey() { return new org.bukkit.NamespacedKey(plugin, "td_gold_barrel_plot"); }

    /** True if the entity is a Gold Tower barrel's Interaction hitbox. */
    public boolean isGoldBarrel(org.bukkit.entity.Entity entity) {
        return entity instanceof org.bukkit.entity.Interaction
                && entity.getPersistentDataContainer().has(barrelKey(), org.bukkit.persistence.PersistentDataType.BYTE);
    }

    /** The gold in a barrel; for Gambling the usual prize. */
    private int goldPerBarrel(String path, int level) {
        TowerConfigManager config = plugin.getTowerConfigManager();
        return plugin.getGameManager().goldEarned("gambling".equals(path) ? (int) (double) config.getStat(TowerType.GOLD, path, level, "gambling_middle", 500.0)
                : config.getStat(TowerType.GOLD, path, level, "gold_per_barrel", 100));
    }

    /** What a Gold Tower makes on average if every barrel is collected. Only 7 in 10 Gambling barrels hold gold. */
    private String goldPerSecond(String path, int level) {
        double seconds = plugin.getTowerConfigManager().getCooldown(TowerType.GOLD, path, level, 400) / 20.0;
        return String.format(java.util.Locale.US, "%.1f", goldPerBarrel(path, level) * ("gambling".equals(path) ? 0.7 : 1) / seconds);
    }

    /** The numbers of a Gold Tower for the menus, after the numbers it has now ({@code oldPath} null: only one level). */
    private java.util.List<String> goldStats(String oldPath, int oldLevel, String path, int level, String dash) {
        TowerConfigManager config = plugin.getTowerConfigManager();
        java.util.function.BiFunction<String, Integer, String> every = (p, l) -> String.format(java.util.Locale.US, "%.1fs", config.getCooldown(TowerType.GOLD, p, l, 400) / 20.0);
        String[][] rows = {
                {"gambling".equals(path) ? "Usual Prize" : "Gold per Barrel", oldPath == null ? null : "" + goldPerBarrel(oldPath, oldLevel), "" + goldPerBarrel(path, level)},
                {"New Barrel every", oldPath == null ? null : every.apply(oldPath, oldLevel), every.apply(path, level)},
                {"Gold per Second", oldPath == null ? null : goldPerSecond(oldPath, oldLevel), goldPerSecond(path, level)}};
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (String[] row : rows) {
            lines.add(ChatColor.GRAY + dash + row[0] + ": " + ChatColor.YELLOW + (row[1] == null ? row[2] : row[1].equals(row[2]) ? row[1] : row[1] + ChatColor.GREEN + " -> " + row[2]));
        }
        return lines;
    }

    private void tickGoldTower(Tower tower, long tick) {
        TowerType T = TowerType.GOLD;
        String path = tower.getPathId();
        int level = tower.getLevel();
        TowerConfigManager cfg = plugin.getTowerConfigManager();

        int goldPer = plugin.getGameManager().goldEarned(cfg.getStat(T, path, level, "gold_per_barrel", 100));
        long despawnTicks = cfg.getStat(T, path, level, "despawn_ticks", 0L);
        int maxBarrels = cfg.getStat(T, path, level, "max_barrels", 3);
        boolean autoCollect = cfg.getStat(T, path, level, "auto_collect", false);
        long autoTicks = cfg.getStat(T, path, level, "auto_collect_ticks", 40L);
        boolean gambling = cfg.getStat(T, path, level, "gambling", false);

        // 1. Process existing barrels: detect clicks/attacks, auto-collect, despawn, and animate.
        java.util.Iterator<GoldBarrel> it = tower.getGoldBarrels().iterator();
        while (it.hasNext()) {
            GoldBarrel b = it.next();
            if (!b.isValid()) { b.remove(); it.remove(); continue; }

            // Left-click "attack" on the Interaction: the server records it even though we cancel damage.
            org.bukkit.entity.Interaction.PreviousInteraction atk = b.interaction.getLastAttack();
            if (atk != null && atk.getTimestamp() >= b.spawnGameTime && atk.getPlayer() != null) {
                org.bukkit.entity.Player clicker = atk.getPlayer().getPlayer();
                if (clicker != null && (tower.getOwnerId() == null || tower.getOwnerId().equals(clicker.getUniqueId()))) {
                    it.remove();
                    collectBarrel(tower, b, clicker);
                    continue;
                }
            }

            if (autoCollect && b.autoCollectTick > 0 && tick >= b.autoCollectTick) {
                it.remove();
                autoCollectBarrel(tower, b);
                continue;
            }

            if (b.despawnTick > 0 && tick >= b.despawnTick) {
                Location l = b.interaction.getLocation();
                l.getWorld().spawnParticle(org.bukkit.Particle.SMOKE, l.clone().add(0, 0.6, 0), 12, 0.2, 0.3, 0.2, 0.02);
                l.getWorld().playSound(l, Sound.ENTITY_ITEM_BREAK, 0.7f, 0.8f);
                b.remove();
                it.remove();
                continue;
            }

            // Urgency cue in the final 3 seconds before despawn (high_roller path mostly).
            if (b.despawnTick > 0 && (b.despawnTick - tick) <= 60) {
                if (!b.warned) {
                    b.warned = true;
                    Location l = b.interaction.getLocation();
                    l.getWorld().playSound(l, Sound.BLOCK_NOTE_BLOCK_PLING, 0.8f, 1.8f);
                }
                if (tick % 4 == 0) {
                    Location l = b.interaction.getLocation();
                    l.getWorld().spawnParticle(org.bukkit.Particle.LAVA, l.clone().add(0, 0.6, 0), 2, 0.2, 0.2, 0.2, 0.0);
                    l.getWorld().spawnParticle(org.bukkit.Particle.DUST, l.clone().add(0, 1.0, 0), 6, 0.3, 0.3, 0.3,
                            new org.bukkit.Particle.DustOptions(org.bukkit.Color.RED, 1.4f));
                }
            } else if (tick % 20 == 0) {
                Location l = b.interaction.getLocation();
                org.bukkit.Particle ambient = gambling ? org.bukkit.Particle.WITCH : org.bukkit.Particle.HAPPY_VILLAGER;
                l.getWorld().spawnParticle(ambient, l.clone().add(0, 1.0, 0), 4, 0.25, 0.3, 0.25, 0.0);
            }
        }

        // 2. Spawn a new barrel once the spawn interval (cooldown) elapses and we're under the cap.
        if (tower.getGoldBarrels().size() < maxBarrels && tick - tower.getLastAttackTick() >= tower.getCooldown()) {
            if (spawnGoldBarrel(tower, tick, goldPer, despawnTicks, autoCollect ? autoTicks : 0L, gambling)) {
                tower.setLastAttackTick(tick);
            }
        }
    }

    private boolean spawnGoldBarrel(Tower tower, long tick, int gold, long despawnTicks, long autoTicks, boolean gambling) {
        // Scatter barrels along the path like Bombardier landmines / Dripstone hazards: pick a random
        // in-range segment, a random point along it, then jitter perpendicular so they spread across the
        // lane instead of snapping to discrete waypoint tiles.
        java.util.List<Location[]> segments = getTrackSegmentsWithinRange(tower);
        if (segments.isEmpty()) return false;

        Location[] segment = segments.get(new Random().nextInt(segments.size()));
        double t = Math.random();
        Location chosen = segment[0].clone().add(
                segment[1].clone().subtract(segment[0]).toVector().multiply(t));
        chosen.add((Math.random() - 0.5) * 1.5, 0, (Math.random() - 0.5) * 1.5);
        org.bukkit.World world = chosen.getWorld();
        if (world == null) return false;

        // Keep the jittered point inside the tower's range so barrels never land off the reachable path.
        if (chosen.distanceSquared(tower.getCenterLocation()) > tower.getRange() * tower.getRange()) {
            return false;
        }

        // Don't stack barrels: skip a spot too close to an existing one so the field spreads out.
        for (GoldBarrel existing : tower.getGoldBarrels()) {
            if (existing.isValid()
                    && existing.interaction.getLocation().distanceSquared(chosen) < 3.0) {
                return false;
            }
        }

        // Sit the barrel one block above the path so it rests on the track instead of inside it. A
        // BlockDisplay renders from its lower-NW corner, so offset by -0.5 to centre the block on the
        // chosen point; the interaction hitbox stays centred there.
        Location displayLoc = new Location(world,
                chosen.getX() - 0.5, Math.floor(chosen.getY()) + 1, chosen.getZ() - 0.5);
        Location interLoc = new Location(world, chosen.getX(), displayLoc.getY(), chosen.getZ());

        org.bukkit.entity.BlockDisplay display = world.spawn(displayLoc, org.bukkit.entity.BlockDisplay.class, bd -> {
            bd.setBlock(Material.BARREL.createBlockData());
            bd.setPersistent(false);
            bd.setGlowing(gambling); // gambling barrels shimmer to flag the risk
            if (gambling) bd.setGlowColorOverride(org.bukkit.Color.PURPLE);
        });
        org.bukkit.entity.Interaction interaction = world.spawn(interLoc, org.bukkit.entity.Interaction.class, in -> {
            in.setInteractionWidth(1.0f);
            in.setInteractionHeight(1.2f);
            in.setResponsive(true);
            in.setPersistent(false);
            in.getPersistentDataContainer().set(barrelKey(), org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            in.getPersistentDataContainer().set(barrelPlotKey(), org.bukkit.persistence.PersistentDataType.STRING, tower.getPlotId());
        });

        long despawnTick = despawnTicks > 0 ? tick + despawnTicks : 0L;
        long autoCollectTick = autoTicks > 0 ? tick + autoTicks : 0L;
        tower.getGoldBarrels().add(new GoldBarrel(display, interaction, gold, gambling,
                tick, despawnTick, autoCollectTick, world.getGameTime()));

        world.spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, displayLoc.clone().add(0.5, 0.5, 0.5), 10, 0.3, 0.4, 0.3, 0.0);
        world.playSound(displayLoc, Sound.BLOCK_BARREL_OPEN, 0.6f, 1.4f);
        return true;
    }

    /** Player clicked a barrel's Interaction (right-click). Returns true if it was a barrel we handled. */
    public boolean handleBarrelClick(org.bukkit.entity.Player player, org.bukkit.entity.Entity clicked) {
        if (!isGoldBarrel(clicked)) return false;
        org.bukkit.entity.Interaction inter = (org.bukkit.entity.Interaction) clicked;
        String plotId = inter.getPersistentDataContainer().get(barrelPlotKey(), org.bukkit.persistence.PersistentDataType.STRING);
        Tower tower = plotId == null ? null : placedTowers.get(plotId);
        if (tower == null) { inter.remove(); return true; }
        // Only the tower's owner may claim its gold.
        if (tower.getOwnerId() != null && !tower.getOwnerId().equals(player.getUniqueId())) return true;
        GoldBarrel found = null;
        for (GoldBarrel b : tower.getGoldBarrels()) {
            if (inter.equals(b.interaction)) { found = b; break; }
        }
        if (found == null) { inter.remove(); return true; }
        tower.getGoldBarrels().remove(found);
        collectBarrel(tower, found, player);
        return true;
    }

    private void collectBarrel(Tower tower, GoldBarrel barrel, org.bukkit.entity.Player player) {
        Location loc = barrel.interaction.getLocation();
        barrel.remove();
        if (barrel.gambling) {
            applyGamblingOutcome(tower, player, loc);
        } else {
            awardBarrelGold(player, barrel.gold, loc, false);
        }
    }

    /** Syndicate path: the tower pulls the barrel in itself and pays the (offline-safe) owner. */
    private void autoCollectBarrel(Tower tower, GoldBarrel barrel) {
        Location loc = barrel.interaction.getLocation();
        // Particle beam from the tower to the barrel right before it's pulled in.
        Location towerTop = tower.getCenterLocation().clone().add(0, 2.5, 0);
        drawParticleLine(towerTop, loc.clone().add(0, 0.6, 0), org.bukkit.Particle.ENCHANT);
        barrel.remove();
        if (tower.getOwnerId() == null) return;
        plugin.getGameManager().addGold(tower.getOwnerId(), barrel.gold, true);
        org.bukkit.entity.Player owner = org.bukkit.Bukkit.getPlayer(tower.getOwnerId());
        if (owner != null && owner.isOnline()) {
            owner.sendActionBar(ChatColor.GOLD + "+" + barrel.gold + " gold (Syndicate)");
            owner.playSound(owner.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.4f, 1.6f);
        }
        loc.getWorld().spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, loc.clone().add(0, 0.6, 0), 8, 0.2, 0.3, 0.2, 0.0);
    }

    private void awardBarrelGold(org.bukkit.entity.Player player, int gold, Location loc, boolean gambled) {
        plugin.getGameManager().addGold(player.getUniqueId(), gold, true);
        String tag = gambled ? "" : ChatColor.GRAY + " (Gold Tower)";
        player.sendActionBar(ChatColor.GOLD + "+" + gold + " gold" + tag);
        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.4f);
        if (loc.getWorld() != null) {
            loc.getWorld().spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, loc.clone().add(0, 0.6, 0), 10, 0.3, 0.4, 0.3, 0.0);
        }
    }

    /**
     * Gambling path payout. Rolls a single weighted table: ~70% is a gold payout (see {@link #gamblingPrize}
     * decreasing odds), ~30% is a random event — a tower damage buff (good) or one of several nerfs
     * (player weakness, tower-cooldown penalty, or mobs sent to the player's own path). Stronger results
     * (jackpots, big buffs, severe nerfs, large mob waves) are deliberately rare.
     */
    private void applyGamblingOutcome(Tower tower, org.bukkit.entity.Player player, Location loc) {
        java.util.concurrent.ThreadLocalRandom rng = java.util.concurrent.ThreadLocalRandom.current();
        org.bukkit.World world = loc.getWorld();
        int roll = rng.nextInt(10000);

        // --- Gold payouts (0..6999) ---
        if (roll < 7000) {
            double middle = plugin.getGameManager().goldEarned((int) gamblingStat(tower, "gambling_middle", 500));
            int jackpot = (int) gamblingStat(tower, "gambling_jackpot", 1_000_000);
            int gold = gamblingPrize(middle, gamblingStat(tower, "gambling_spread", 0.35), jackpot,
                    (int) gamblingStat(tower, "gambling_jackpot_one_in", 10_000), rng);
            if (gold == BLACKOUT) {
                blackout(player, loc);
                return;
            }
            awardBarrelGold(player, gold, loc, true);
            if (gold == jackpot) {
                player.sendTitle(ChatColor.GOLD + "" + ChatColor.BOLD + "JACKPOT!",
                        ChatColor.YELLOW + "+" + gold + " gold!", 5, 50, 10);
                // Rare enough to tell everyone on the server, in the match or not.
                org.bukkit.Bukkit.broadcastMessage(ChatColor.GOLD + "" + ChatColor.BOLD + "JACKPOT! " + ChatColor.YELLOW + player.getName()
                        + " won " + String.format("%,d", gold) + " gold from a Gambling Tower!");
                for (org.bukkit.entity.Player p : org.bukkit.Bukkit.getOnlinePlayers()) {
                    p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
                }
                if (world != null) world.spawnParticle(org.bukkit.Particle.TOTEM_OF_UNDYING, loc.clone().add(0, 1, 0), 80, 0.6, 0.8, 0.6, 0.3);
            } else if (gold >= middle * 1.7) { // about 1 prize in 44
                player.sendActionBar(ChatColor.GOLD + "" + ChatColor.BOLD + "Big win! +" + gold + " gold!");
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.4f);
            }
            return;
        }

        // --- Events (7000..9999) ---
        int e = roll - 7000; // 0..2999
        boolean good = e >= 1000 && e < 1700 || e >= 2500 && e < 2850;
        // Higher levels turn part of the bad events into the small damage buff.
        if (!good && rng.nextDouble() >= gamblingStat(tower, "gambling_bad_luck", 1.0)) e = 1000;
        if (e < 1000) {                         // 10.0%  minor weakness (bad, mild)
            player.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, 120, 0));
            gamblingEventFeedback(player, loc, ChatColor.RED, "Snake Eyes",
                    "You feel weakened... (Weakness 6s)", Sound.ENTITY_WITCH_AMBIENT, false);
        } else if (e < 1700 || e >= 2500 && e < 2700) { // 9.0%   minor tower damage buff (good)
            applyOwnerTowerDamageBuff(tower, 1.25, GameClock.seconds(15));
            gamblingEventFeedback(player, loc, ChatColor.GREEN, "Lucky Streak",
                    "Your towers deal +25% damage for 15s!", Sound.BLOCK_NOTE_BLOCK_BELL, true);
        } else if (e < 2300) {                  // 6.0%   minor cooldown penalty (bad)
            applyOwnerTowerCooldownPenalty(tower, 1.5, GameClock.seconds(12));
            gamblingEventFeedback(player, loc, ChatColor.RED, "Rusted Gears",
                    "Your towers fire 50% slower for 12s!", Sound.BLOCK_ANVIL_LAND, false);
        } else if (e < 2500) {                  // 2.0%   small mob wave to own path (bad)
            int sent = sendMobsToOwnerPath(tower, 3, 1, 2, 300);
            gamblingEventFeedback(player, loc, ChatColor.RED, "Bad Beat",
                    sent + " mob(s) breach your own path!", Sound.ENTITY_ZOMBIE_AMBIENT, false);
        } else if (e < 2850) {                  // 1.5%   major tower damage buff (good, strong)
            applyOwnerTowerDamageBuff(tower, 1.75, GameClock.seconds(25));
            gamblingEventFeedback(player, loc, ChatColor.GOLD, "Hot Hand",
                    "Your towers deal +75% damage for 25s!", Sound.UI_TOAST_CHALLENGE_COMPLETE, true);
        } else if (e < 2950) {                  // 1.0%   major weakness (bad, strong)
            player.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, 240, 1));
            gamblingEventFeedback(player, loc, ChatColor.DARK_RED, "Cursed",
                    "A heavy curse saps your strength! (Weakness II 12s)", Sound.ENTITY_WITHER_SPAWN, false);
        } else if (e < 2990) {                  // 0.4%   severe cooldown penalty (bad, strong)
            applyOwnerTowerCooldownPenalty(tower, 2.5, GameClock.seconds(18));
            gamblingEventFeedback(player, loc, ChatColor.DARK_RED, "Seized Up",
                    "Your towers grind to a crawl for 18s!", Sound.BLOCK_ANVIL_DESTROY, false);
        } else {                                // 0.1%   large mob wave (bad, strong)
            int sent = sendMobsToOwnerPath(tower, 6, 2, 4, 1200);
            gamblingEventFeedback(player, loc, ChatColor.DARK_RED, "House Wins",
                    sent + " mobs swarm your own path!", Sound.ENTITY_WITHER_SPAWN, false);
        }
    }

    /**
     * The gold in a gambling barrel: a bell curve around {@code middle}, never below 1. {@code spread} is the
     * width of the curve as a share of the middle; two out of three prizes are within one width of it.
     * Apart from that, one barrel in {@code oneIn} holds the jackpot, and just as many hold {@link #BLACKOUT}.
     */
    static int gamblingPrize(double middle, double spread, int jackpot, int oneIn, java.util.random.RandomGenerator rng) {
        if (oneIn > 0) {
            if (rng.nextInt(oneIn) == 0) return jackpot;
            if (rng.nextInt(oneIn) == 0) return BLACKOUT;
        }
        return (int) Math.max(1, Math.round(middle * (1 + spread * rng.nextGaussian())));
    }

    /** No gold: all the player's own towers are sold. The jackpot's evil twin. */
    private static final int BLACKOUT = 0;

    /** Sells all the player's own towers, withered ones too, for the usual refund. Teammates keep theirs. */
    private void blackout(org.bukkit.entity.Player player, Location loc) {
        int refund = 0;
        for (Tower t : new java.util.ArrayList<>(placedTowers.values())) {
            if (player.getUniqueId().equals(t.getOwnerId())) refund += sellTower(player, t);
        }
        gamblingEventFeedback(player, loc, ChatColor.DARK_RED, "BLACKOUT!",
                "All your towers were sold!", Sound.ENTITY_WITHER_SPAWN, false);
        player.sendMessage(ChatColor.RED + "Your gamble went terribly wrong: all your towers were sold! You got " + refund + " Gold back.");
    }

    /** The share of a Gambling Tower's barrels that hold a bad event, such as "9.8%". */
    private String gamblingBadLuck(int level) {
        return String.format(java.util.Locale.US, "%.1f%%", 19.5 * plugin.getTowerConfigManager().getStat(TowerType.GOLD, "gambling", level, "gambling_bad_luck", 1.0));
    }

    private double gamblingStat(Tower tower, String key, double fallback) {
        return plugin.getTowerConfigManager().getStat(TowerType.GOLD, tower.getPathId(), tower.getLevel(), key, fallback);
    }

    private void gamblingEventFeedback(org.bukkit.entity.Player player, Location loc, ChatColor color,
                                       String title, String subtitle, Sound sound, boolean good) {
        player.sendTitle(color + "" + ChatColor.BOLD + title, color + subtitle, 5, 40, 10);
        player.playSound(player.getLocation(), sound, 1.0f, good ? 1.2f : 0.8f);
        if (loc.getWorld() != null) {
            org.bukkit.Particle p = good ? org.bukkit.Particle.HAPPY_VILLAGER : org.bukkit.Particle.ANGRY_VILLAGER;
            loc.getWorld().spawnParticle(p, loc.clone().add(0, 1, 0), 20, 0.4, 0.5, 0.4, 0.0);
        }
    }

    /** Removes a tower and gives the player half of everything paid for it. Returns that gold. */
    public int sellTower(org.bukkit.entity.Player player, Tower tower) {
        int refund = refundFor(tower);
        removeTower(tower.getPlotId());
        plugin.getGameManager().addGold(player.getUniqueId(), refund, false);
        plugin.getGameManager().logPlayerAction(player.getUniqueId(), "tower_sell",
                "plot", tower.getPlotId(), "tower", tower.getType().name().toLowerCase(), "path", tower.getPathId(),
                "level", tower.getLevel(), "gold_refund", refund);
        return refund;
    }

    private static int refundFor(Tower tower) {
        return tower.getTotalValue() / 2;
    }

    /** The player's own towers that can be sold; withered ones have to be repaired first. */
    private java.util.List<Tower> getSellableTowers(java.util.UUID owner) {
        return placedTowers.values().stream().filter(t -> owner.equals(t.getOwnerId()) && !t.isArmageddonDisabled()).toList();
    }

    /** Asks for confirmation before all of the player's towers are sold. */
    public void openSellAllGUI(org.bukkit.entity.Player player) {
        java.util.List<Tower> towers = getSellableTowers(player.getUniqueId());
        if (towers.isEmpty()) {
            player.sendMessage(ChatColor.RED + "You have no towers to sell!");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }
        int refund = towers.stream().mapToInt(TowerManager::refundFor).sum();
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.CONFIRM_SELL_ALL);
        Inventory gui = org.bukkit.Bukkit.createInventory(holder, 27, ChatColor.DARK_RED + "Sell all your towers?");
        holder.setInventory(gui);
        for (int i = 0; i < 27; i++) gui.setItem(i, createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " "));
        gui.setItem(11, createGUIItem(Material.LIME_CONCRETE, ChatColor.GREEN + "" + ChatColor.BOLD + "Yes, sell all " + towers.size(),
                ChatColor.GRAY + "You get " + ChatColor.GOLD + refund + " Gold" + ChatColor.GRAY + " (half of what you paid).",
                ChatColor.RED + "This can't be undone!"));
        gui.setItem(15, createGUIItem(Material.RED_CONCRETE, ChatColor.RED + "" + ChatColor.BOLD + "No, keep my towers"));
        player.openInventory(gui);
    }

    public void sellAllTowers(org.bukkit.entity.Player player) {
        java.util.List<Tower> towers = getSellableTowers(player.getUniqueId());
        int refund = 0;
        for (Tower tower : towers) refund += sellTower(player, tower);
        player.sendMessage(ChatColor.RED + "Sold " + towers.size() + " towers! Refunded " + refund + " Gold.");
        player.playSound(player.getLocation(), Sound.BLOCK_ANVIL_BREAK, 0.8f, 1.0f);
    }

    /** Applies a temporary damage multiplier to every tower owned by this tower's owner in its arena. */
    private void applyOwnerTowerDamageBuff(Tower source, double multiplier, long durationTicks) {
        java.util.UUID owner = source.getOwnerId();
        if (owner == null) return;
        String arena = plugin.getPlotConfigManager().getPlotArena(source.getPlotId());
        for (Tower t : placedTowers.values()) {
            if (!owner.equals(t.getOwnerId())) continue;
            if (!arena.equals(plugin.getPlotConfigManager().getPlotArena(t.getPlotId()))) continue;
            t.applyDamageBuff(multiplier, durationTicks);
        }
    }

    /** Applies a temporary cooldown multiplier (>1 = slower) to all of the owner's towers in its arena. */
    private void applyOwnerTowerCooldownPenalty(Tower source, double multiplier, long durationTicks) {
        java.util.UUID owner = source.getOwnerId();
        if (owner == null) return;
        String arena = plugin.getPlotConfigManager().getPlotArena(source.getPlotId());
        for (Tower t : placedTowers.values()) {
            if (!owner.equals(t.getOwnerId())) continue;
            if (!arena.equals(plugin.getPlotConfigManager().getPlotArena(t.getPlotId()))) continue;
            t.applyCooldownPenalty(multiplier, durationTicks);
        }
    }

    /** Sends {@code count} mobs of one random kind and tier onto the owner's own path, none worth more than {@code maxPrice}. */
    private int sendMobsToOwnerPath(Tower tower, int count, int minTier, int maxTier, int maxPrice) {
        java.util.UUID owner = tower.getOwnerId();
        if (owner == null) return 0;
        Match match = plugin.getGameManager().getPlayerMatch(owner);
        if (match == null) return 0;
        String arena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
        var registry = plugin.getMobManager().getUpgradeRegistry();
        java.util.List<com.pauljang.towerDefense.entities.MobStateProfile> choices = new java.util.ArrayList<>();
        for (String name : registry.getAvailableChains()) {
            for (int t = minTier; t <= maxTier; t++) {
                var profile = registry.getProfile(name, t);
                if (profile != null && profile.getPrice() <= maxPrice) choices.add(profile);
            }
        }
        if (choices.isEmpty()) return 0;
        var chosen = choices.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(choices.size()));
        String chain = chosen.getUpgradeChain();
        int tier = chosen.getTier();
        for (int i = 0; i < count; i++) {
            // Stagger spawns so they don't all stack on waypoint 0.
            org.bukkit.Bukkit.getScheduler().runTaskLater(plugin,
                    () -> plugin.getMobManager().spawnMobByChain(match, arena, chain, tier), i * 8L);
        }
        return count;
    }

    /**
     * Temporarily disables (EMPs) every tower on {@code arena} within {@code radius} of {@code center}
     * for {@code durationTicks}. Used by the Tier 5 Charged Creeper death blast. Reuses the existing
     * isDisabled() display path, so affected towers show the standard "[DISABLED EMP]" hologram and stop
     * firing until the window elapses.
     */
    public void empTowersNear(String arena, Location center, double radius, long durationTicks) {
        if (center == null || center.getWorld() == null) return;
        long until = GameClock.now() + durationTicks;
        int disabled = 0;
        for (Tower tower : getPlacedTowers().values()) {
            if (tower.isArmageddonDisabled()) continue; // permanently down already
            String towerArena = plugin.getPlotConfigManager().getPlotArena(tower.getPlotId());
            if (!arena.equals(towerArena)) continue;
            Location c = tower.getCenterLocation();
            if (c == null || c.getWorld() == null || !c.getWorld().equals(center.getWorld())) continue;
            if (c.distanceSquared(center) > radius * radius) continue;
            if (tower.getDisabledUntil() < until) tower.setDisabledUntil(until); // extend, never shorten
            disabled++;
        }
        center.getWorld().spawnParticle(org.bukkit.Particle.ELECTRIC_SPARK,
                center.clone().add(0, 1, 0), 50, radius * 0.5, 1.0, radius * 0.5, 0.15);
        center.getWorld().playSound(center, Sound.ENTITY_CREEPER_PRIMED, 1.2f, 0.6f);
        if (disabled > 0) {
            center.getWorld().playSound(center, Sound.BLOCK_BEACON_DEACTIVATE, 1.0f, 0.8f);
            for (Player p : center.getWorld().getPlayers()) {
                if (arena.equals(plugin.getGameManager().getPlayerArena(p.getUniqueId()))) {
                    p.sendMessage(ChatColor.DARK_GREEN + "" + ChatColor.BOLD + "[Charged Creeper] "
                            + ChatColor.RED + disabled + " tower(s) disabled for " + GameClock.toSecondsCeil(durationTicks) + "s!");
                }
            }
        }
    }

    /** Buyable tower types for the buy GUI: 3x3 towers first, then 5x5, each by Tier-1 cost (ties broken by name). */
    public java.util.List<TowerType> getBuyTowerOrder() {
        java.util.List<TowerType> types = new java.util.ArrayList<>(java.util.Arrays.asList(BUY_TOWER_ORIGINAL));
        types.sort(java.util.Comparator
                .comparing(TowerManager::needsBigPlot)
                .thenComparingInt((TowerType t) -> plugin.getTowerConfigManager().getCost(t, 1, t.getCost()))
                .thenComparing(Enum::name));
        return types;
    }

    /** Index into the cost-sorted buy order for a clicked content slot, or -1 if it isn't a tower slot. */
    public int buyTowerSlotIndex(int slot) {
        for (int i = 0; i < BUY_TOWER_SLOTS.length; i++) {
            if (BUY_TOWER_SLOTS[i] == slot) return i;
        }
        return -1;
    }

    public void openBuyTowerGUI(Player player, String plotId) {
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.BUY_TOWER, plotId);
        Inventory gui = org.bukkit.Bukkit.createInventory(holder, 54, ChatColor.DARK_BLUE + "Buy Tower: " + plotId);
        holder.setInventory(gui);

        // Background filler, with a coloured border around the perimeter for a cleaner, larger look.
        ItemStack filler = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        ItemStack border = createGUIItem(Material.CYAN_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 54; i++) {
            boolean edge = i < 9 || i >= 45 || i % 9 == 0 || i % 9 == 8;
            gui.setItem(i, edge ? border : filler);
        }

        // Header (slot 4)
        gui.setItem(4, createGUIItem(
            Material.NETHER_STAR,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Build a Tower",
            ChatColor.GRAY + "Choose a tower to place on this plot.",
            ChatColor.GRAY + "Top row: " + ChatColor.WHITE + "3x3 towers",
            ChatColor.GRAY + "Bottom row: " + ChatColor.WHITE + "5x5 towers"
        ));

        // Slot 10: Archer Tower
        int archerCost = plugin.getTowerConfigManager().getCost(TowerType.ARCHER, 1, 100);
        double archerRange = plugin.getTowerConfigManager().getRange(TowerType.ARCHER, 1, 15.0);
        double archerDamage = plugin.getTowerConfigManager().getDamage(TowerType.ARCHER, 1, 1.5);
        double archerSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.ARCHER, 1, 20L) / 20.0;
        gui.setItem(10, createGUIItem(
            Material.DISPENSER,
            ChatColor.GREEN + "Archer Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + archerCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + archerRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + archerDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + archerSpeed + "s",
            "",
            ChatColor.GRAY + "Shoots single targets fast."
        ));

        // Slot 11: Fire Tower
        int fireCost = plugin.getTowerConfigManager().getCost(TowerType.FIRE, 1, 175);
        double fireRange = plugin.getTowerConfigManager().getRange(TowerType.FIRE, 1, 8.0);
        double fireDamage = plugin.getTowerConfigManager().getDamage(TowerType.FIRE, 1, 1.0);
        double fireSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.FIRE, 1, 30L) / 20.0;
        gui.setItem(11, createGUIItem(
            Material.REDSTONE_LAMP,
            ChatColor.RED + "Fire Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + fireCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + fireRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + fireDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + fireSpeed + "s",
            "",
            ChatColor.GRAY + "Lights all mobs in radius on fire."
        ));

        // Slot 12: Prismarine Tower
        int prismarineCost = plugin.getTowerConfigManager().getCost(TowerType.PRISMARINE, 1, 125);
        double prismarineRange = plugin.getTowerConfigManager().getRange(TowerType.PRISMARINE, 1, 8.0);
        double prismarineDamage = plugin.getTowerConfigManager().getDamage(TowerType.PRISMARINE, 1, 0.5);
        double prismarineSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.PRISMARINE, 1, 30L) / 20.0;
        gui.setItem(12, createGUIItem(
            Material.PRISMARINE_BRICKS,
            ChatColor.DARK_AQUA + "Prismarine Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + prismarineCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + prismarineRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + prismarineDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + prismarineSpeed + "s",
            "",
            ChatColor.GRAY + "Slows all mobs in radius."
        ));

        // Slot 13: Chorus Tower
        int chorusCost = plugin.getTowerConfigManager().getCost(TowerType.CHORUS, 1, 150);
        double chorusRange = plugin.getTowerConfigManager().getRange(TowerType.CHORUS, 1, 8.0);
        double chorusDamage = plugin.getTowerConfigManager().getDamage(TowerType.CHORUS, 1, 0.0);
        double chorusSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.CHORUS, 1, 120L) / 20.0;
        gui.setItem(13, createGUIItem(
            Material.CHORUS_FLOWER,
            ChatColor.LIGHT_PURPLE + "Chorus Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + chorusCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + chorusRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + chorusDamage + " HP",
            ChatColor.GRAY + "Teleport Cooldown: " + ChatColor.YELLOW + chorusSpeed + "s",
            "",
            ChatColor.GRAY + "Teleports mobs back along the path."
        ));

        // Slot 14: Redstone Tower
        int redstoneCost = plugin.getTowerConfigManager().getCost(TowerType.REDSTONE, 1, 200);
        double redstoneRange = plugin.getTowerConfigManager().getRange(TowerType.REDSTONE, 1, 10.0);
        gui.setItem(14, createGUIItem(
            Material.REDSTONE_BLOCK,
            ChatColor.DARK_RED + "Redstone Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + redstoneCost + " Gold",
            ChatColor.GRAY + "Boost Radius: " + ChatColor.YELLOW + redstoneRange + " blocks",
            "",
            ChatColor.GRAY + "Boosts the attack speed of nearby towers."
        ));

        // Slot 15: Poison Tower
        int poisonCost = plugin.getTowerConfigManager().getCost(TowerType.POISON, 1, 150);
        double poisonRange = plugin.getTowerConfigManager().getRange(TowerType.POISON, 1, 8.0);
        double poisonDamage = plugin.getTowerConfigManager().getDamage(TowerType.POISON, 1, 0.5);
        double poisonSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.POISON, 1, 30L) / 20.0;
        gui.setItem(15, createGUIItem(
            Material.MUD_BRICKS,
            ChatColor.DARK_GREEN + "Poison Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + poisonCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + poisonRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + poisonDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + poisonSpeed + "s",
            "",
            ChatColor.GRAY + "Poisons all mobs in radius."
        ));

        // Slot 16: Ice Tower
        int iceCost = plugin.getTowerConfigManager().getCost(TowerType.ICE, 1, 125);
        double iceRange = plugin.getTowerConfigManager().getRange(TowerType.ICE, 1, 8.0);
        double iceDamage = plugin.getTowerConfigManager().getDamage(TowerType.ICE, 1, 0.5);
        double iceSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.ICE, 1, 30L) / 20.0;
        gui.setItem(16, createGUIItem(
            Material.PACKED_ICE,
            ChatColor.AQUA + "Ice Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + iceCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + iceRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + iceDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + iceSpeed + "s",
            "",
            ChatColor.GRAY + "Freezes all mobs in radius."
        ));

        // Slot 28: Golem Tower
        int golemCost = plugin.getTowerConfigManager().getCost(TowerType.GOLEM, 1, 400);
        double golemRange = plugin.getTowerConfigManager().getRange(TowerType.GOLEM, 1, 10.0);
        double golemDamage = plugin.getTowerConfigManager().getDamage(TowerType.GOLEM, 1, 20.0);
        double golemSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.GOLEM, 1, 40L) / 20.0;
        gui.setItem(28, createGUIItem(
            Material.IRON_BLOCK,
            ChatColor.GRAY + "" + ChatColor.BOLD + "Golem Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + golemCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + golemRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + golemDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + golemSpeed + "s",
            "",
            ChatColor.GRAY + "Sends out a golem that fights single targets."
        ));

        // Slot 29: Happy Ghast Tower
        int happyCost = plugin.getTowerConfigManager().getCost(TowerType.HAPPY_GHAST, 1, 500);
        double happyRange = plugin.getTowerConfigManager().getRange(TowerType.HAPPY_GHAST, 1, 15.0);
        double happyDamage = plugin.getTowerConfigManager().getDamage(TowerType.HAPPY_GHAST, 1, 15.0);
        double happySpeed = plugin.getTowerConfigManager().getCooldown(TowerType.HAPPY_GHAST, 1, 50L) / 20.0;
        gui.setItem(29, createGUIItem(
            Material.GHAST_SPAWN_EGG,
            ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Happy Ghast Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + happyCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + happyRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + happyDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + happySpeed + "s",
            "",
            ChatColor.GRAY + "Rideable ghast that shoots explosive fireballs."
        ));

        // --- Dripstone Tower ---
        int dripCost = plugin.getTowerConfigManager().getCost(TowerType.DRIPSTONE, 1, 200);
        double dripRange = plugin.getTowerConfigManager().getRange(TowerType.DRIPSTONE, 1, 10.0);
        double dripDamage = plugin.getTowerConfigManager().getDamage(TowerType.DRIPSTONE, 1, 6.0);
        double dripSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.DRIPSTONE, 1, 60L) / 20.0;
        gui.setItem(30, createGUIItem(
            Material.POINTED_DRIPSTONE,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Dripstone Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + dripCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + dripRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + dripDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + dripSpeed + "s",
            "",
            ChatColor.GRAY + "Drops heavy spikes on single targets."
        ));

        // --- Thunder Tower ---
        int thunderCost = plugin.getTowerConfigManager().getCost(TowerType.THUNDER, 1, 200);
        double thunderRange = plugin.getTowerConfigManager().getRange(TowerType.THUNDER, 1, 12.0);
        double thunderDamage = plugin.getTowerConfigManager().getDamage(TowerType.THUNDER, 1, 5.0);
        double thunderSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.THUNDER, 1, 80L) / 20.0;
        gui.setItem(31, createGUIItem(
            Material.LIGHTNING_ROD,
            ChatColor.YELLOW + "" + ChatColor.BOLD + "Thunder Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + thunderCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + thunderRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + thunderDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + thunderSpeed + "s",
            "",
            ChatColor.GRAY + "Strikes all mobs in radius with lightning."
        ));

        // --- Turret (Base Level 1; branches at Level 2) ---
        int turretCost = plugin.getTowerConfigManager().getCost(TowerType.TURRET, 1, 200);
        double turretRange = plugin.getTowerConfigManager().getRange(TowerType.TURRET, 1, 12.0);
        double turretDamage = plugin.getTowerConfigManager().getDamage(TowerType.TURRET, 1, 2.0);
        double turretSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.TURRET, 1, 10L) / 20.0;
        gui.setItem(32, createGUIItem(
            Material.OBSERVER,
            ChatColor.WHITE + "" + ChatColor.BOLD + "Turret",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + turretCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + turretRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + turretDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + turretSpeed + "s",
            "",
            ChatColor.GRAY + "Shoots a rapid stream of arrows at single targets."
        ));

        // --- Bombardier (Base Level 1; branches at Level 2) ---
        int bombCost = plugin.getTowerConfigManager().getCost(TowerType.BOMBARDIER, 1, 150);
        double bombRange = plugin.getTowerConfigManager().getRange(TowerType.BOMBARDIER, 1, 10.0);
        double bombDamage = plugin.getTowerConfigManager().getDamage(TowerType.BOMBARDIER, 1, 4.0);
        double bombSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.BOMBARDIER, 1, 60L) / 20.0;
        gui.setItem(33, createGUIItem(
            Material.TNT,
            ChatColor.DARK_RED + "" + ChatColor.BOLD + "Bombardier",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + bombCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + bombRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + bombDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + bombSpeed + "s",
            "",
            ChatColor.GRAY + "Throws explosive bombs at groups of mobs."
        ));

        // --- Beehive (Base Level 1; branches at Level 2) ---
        int beeCost = plugin.getTowerConfigManager().getCost(TowerType.BEEHIVE, 1, 100);
        double beeRange = plugin.getTowerConfigManager().getRange(TowerType.BEEHIVE, 1, 5.0);
        double beeDamage = plugin.getTowerConfigManager().getDamage(TowerType.BEEHIVE, 1, 2.0);
        double beeSpeed = plugin.getTowerConfigManager().getCooldown(TowerType.BEEHIVE, 1, 50L) / 20.0;
        gui.setItem(34, createGUIItem(
            Material.BEE_NEST,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Beehive",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + beeCost + " Gold",
            ChatColor.GRAY + "Range: " + ChatColor.YELLOW + beeRange + " blocks",
            ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + beeDamage + " HP",
            ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + beeSpeed + "s",
            "",
            ChatColor.GRAY + "Sends out a bee that stings single targets."
        ));

        // Build slot 19: Gold Tower (economy)
        int goldCost = plugin.getTowerConfigManager().getCost(TowerType.GOLD, 1, TowerType.GOLD.getCost());
        int goldPerBarrel = plugin.getTowerConfigManager().getStat(TowerType.GOLD, 1, "gold_per_barrel", 100);
        goldPerBarrel = plugin.getGameManager().goldEarned(goldPerBarrel);
        gui.setItem(19, createGUIItem(
            Material.GOLD_BLOCK,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Gold Tower",
            ChatColor.GRAY + "Base Cost: " + ChatColor.YELLOW + goldCost + " Gold",
            ChatColor.GRAY + "Gold per Barrel: " + ChatColor.YELLOW + goldPerBarrel,
            ChatColor.GRAY + "Gold per Second: " + ChatColor.YELLOW + goldPerSecond(TowerConfigManager.DEFAULT_PATH, 1),
            "",
            ChatColor.GRAY + "Drops gold barrels that you click to collect."
        ));

        // Lay the just-placed tower items out by size and cost. We read each tower's item back from its build slot, clear the
        // build area, then lay them out across the display slots; the click handler
        // resolves slot -> type via the same getBuyTowerOrder().
        java.util.Map<TowerType, ItemStack> built = new java.util.HashMap<>();
        for (int i = 0; i < BUY_TOWER_ORIGINAL.length && i < BUY_TOWER_BUILD_SLOTS.length; i++) {
            built.put(BUY_TOWER_ORIGINAL[i], gui.getItem(BUY_TOWER_BUILD_SLOTS[i]));
        }
        for (int slot : BUY_TOWER_BUILD_SLOTS) {
            gui.setItem(slot, filler); // clear stray build-only slots; display slots get re-placed below
        }
        java.util.List<TowerType> order = getBuyTowerOrder();
        for (int i = 0; i < order.size() && i < BUY_TOWER_SLOTS.length; i++) {
            ItemStack it = built.get(order.get(i));
            if (it != null) gui.setItem(BUY_TOWER_SLOTS[i], it);
        }
        gui.setItem(13, createGUIItem(Material.LIME_STAINED_GLASS_PANE, ChatColor.GREEN + "" + ChatColor.BOLD + "3x3 Towers",
                ChatColor.GRAY + "Fit on every plot."));
        gui.setItem(31, createGUIItem(Material.ORANGE_STAINED_GLASS_PANE, ChatColor.GOLD + "" + ChatColor.BOLD + "5x5 Towers",
                ChatColor.GRAY + "Only fit on large plots."));

        // Footer: show the player's current gold so they can see what they can afford.
        gui.setItem(49, createGUIItem(
            Material.GOLD_INGOT,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Your Gold: " + ChatColor.YELLOW + plugin.getGameManager().getGold(player.getUniqueId()),
            ChatColor.GRAY + "Spend gold to build and upgrade towers."
        ));

        player.openInventory(gui);
        player.playSound(player.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.8f, 1.0f);
    }

    public TowerType getPendingPathChoice(java.util.UUID playerId) {
        return pendingPathChoice.get(playerId);
    }

    public void clearPendingPathChoice(java.util.UUID playerId) {
        pendingPathChoice.remove(playerId);
    }

    /**
     * Returns the path names of a branching tower in towers.yaml order,
     * matching the slot order used by the path picker GUI (slots 11 and 15).
     */
    public java.util.List<String> getPathNamesInOrder(TowerType type) {
        TowerConfigManager.TowerDefinition def = plugin.getTowerConfigManager().getDefinition(type);
        if (def == null) return java.util.Collections.emptyList();
        return new java.util.ArrayList<>(def.getPathNames());
    }

    /** Branching towers carry a shared base Level 1 and split into named paths at Level 2. */
    public static boolean isBranchingType(TowerType type) {
        return type == TowerType.TURRET || type == TowerType.BOMBARDIER || type == TowerType.BEEHIVE
                || type == TowerType.GOLD;
    }

    public void openPathPickerGUI(Player player, String plotId, TowerType type) {
        java.util.List<String> paths = getPathNamesInOrder(type);
        if (paths.isEmpty()) return;

        // The picker is the Level 1 -> Level 2 upgrade step: show each path's Level 2 stats/cost.
        Tower existing = getTower(plotId);
        int targetLevel = existing != null ? existing.getLevel() + 1 : 2;

        pendingPathChoice.put(player.getUniqueId(), type);
        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.CHOOSE_PATH, plotId);
        Inventory gui = org.bukkit.Bukkit.createInventory(holder, 27, ChatColor.DARK_BLUE + "Choose Path: " + plotId);
        holder.setInventory(gui);

        ItemStack filler = createGUIItem(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            gui.setItem(i, filler);
        }

        int[] slots = pathPickerSlots(paths.size());
        for (int i = 0; i < paths.size() && i < slots.length; i++) {
            String path = paths.get(i);
            int cost = plugin.getTowerConfigManager().getCost(type, path, targetLevel, type.getCost());
            double pRange = plugin.getTowerConfigManager().getRange(type, path, targetLevel, type.getRange());
            double pDamage = plugin.getTowerConfigManager().getDamage(type, path, targetLevel, type.getDamage());
            double pSpeed = plugin.getTowerConfigManager().getCooldown(type, path, targetLevel, type.getCooldown()) / 20.0;
            int maxLevel = plugin.getTowerConfigManager().getMaxLevel(type, path);

            java.util.List<String> lore = new java.util.ArrayList<>();
            lore.add(ChatColor.GRAY + describePath(path));
            lore.add("");
            lore.add(ChatColor.GRAY + "Upgrade Cost: " + ChatColor.YELLOW + cost + " Gold");
            if (type == TowerType.GOLD) {
                lore.addAll(goldStats(TowerConfigManager.DEFAULT_PATH, targetLevel - 1, path, targetLevel, ""));
            } else {
                lore.add(ChatColor.GRAY + "Range: " + ChatColor.YELLOW + pRange + " blocks");
                lore.add(ChatColor.GRAY + "Damage: " + ChatColor.YELLOW + String.format("%.1f", pDamage) + " HP");
                lore.add(ChatColor.GRAY + "Attack Speed: " + ChatColor.YELLOW + String.format("%.2fs", pSpeed));
            }
            lore.add(ChatColor.GRAY + "Max Level: " + ChatColor.YELLOW + maxLevel);
            appendPathSpecialStat(lore, type, path, targetLevel);
            lore.add("");
            lore.add(ChatColor.GREEN + "Click to upgrade and lock in this path!");

            String displayPath = formatPathName(path);
            gui.setItem(slots[i], createGUIItem(
                pathIcon(type, path),
                type.getColor() + "" + ChatColor.BOLD + type.getDisplayName() + ": " + displayPath,
                lore.toArray(new String[0])
            ));
        }

        player.openInventory(gui);
        player.playSound(player.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.8f, 1.2f);
    }

    /** Inventory slots the path picker lays its choices across, centered for 2 or 3 paths. */
    public static int[] pathPickerSlots(int count) {
        return count >= 3 ? new int[]{11, 13, 15} : new int[]{11, 15};
    }

    private String formatPathName(String path) {
        String[] words = path.split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(Character.toUpperCase(words[i].charAt(0))).append(words[i].substring(1));
        }
        return sb.toString();
    }

    private Material pathIcon(TowerType type, String path) {
        return switch (path) {
            case "gatling" -> Material.CROSSBOW;
            case "scatter" -> Material.ARROW;
            case "bigger_bombs" -> Material.TNT;
            case "landmines" -> Material.STONE_PRESSURE_PLATE;
            case "queen_bee" -> Material.HONEY_BLOCK;
            case "swarm" -> Material.BEE_SPAWN_EGG;
            case "high_roller" -> Material.GOLD_INGOT;
            case "syndicate" -> Material.CHEST;
            case "gambling" -> Material.SCULK_CATALYST;
            default -> type.getBlockMaterial();
        };
    }

    /** What a tower can do from this level on that it couldn't before, or null if only its numbers go up. */
    private static String newAbility(TowerType type, int level) {
        if (type == TowerType.DRIPSTONE && level == 2) return "hazards on the path. Mobs that touch one take 15% more damage.";
        if (type == TowerType.GOLEM && level == 2) return "an Iron Golem that knocks mobs into the air.";
        if (type == TowerType.THUNDER && level == 3) return "strikes every mob on your path at once.";
        return null;
    }

    /** One line about an upgrade path, for the menu where players choose one. */
    private static String describePath(String path) {
        return switch (path) {
            case "gatling" -> "Shoots single targets extremely fast.";
            case "scatter" -> "Sprays arrows over a wide area.";
            case "bigger_bombs" -> "Throws bigger bombs that hit harder.";
            case "landmines" -> "Places landmines that flying mobs don't set off.";
            case "queen_bee" -> "Sends out one huge bee that hits hard.";
            case "swarm" -> "Sends out many small, fast bees.";
            case "high_roller" -> "Barrels hold more gold but disappear sooner.";
            case "syndicate" -> "Collects its barrels for you.";
            case "gambling" -> "Barrels hold a random prize, good or bad.";
            default -> "";
        };
    }

    private void appendPathSpecialStat(java.util.List<String> lore, TowerType type, String path, int level) {
        switch (path) {
            case "scatter" -> lore.add(ChatColor.GRAY + "Shots per Attack: " + ChatColor.YELLOW
                    + plugin.getTowerConfigManager().getStat(type, path, level, "arrows", 5));
            case "bigger_bombs" -> lore.add(ChatColor.GRAY + "Blast Radius: " + ChatColor.YELLOW
                    + plugin.getTowerConfigManager().getStat(type, path, level, "radius", 3.5) + " blocks");
            case "landmines" -> lore.add(ChatColor.GRAY + "Max Active Mines: " + ChatColor.YELLOW
                    + plugin.getTowerConfigManager().getStat(type, path, level, "mine_count", 3));
            case "queen_bee" -> lore.add(ChatColor.GRAY + "Bee Scale: " + ChatColor.YELLOW
                    + plugin.getTowerConfigManager().getStat(type, path, level, "scale", 2.0) + "x");
            case "swarm" -> lore.add(ChatColor.GRAY + "Max Bees: " + ChatColor.YELLOW
                    + plugin.getTowerConfigManager().getStat(type, path, level, "bee_count", 1));
            case "high_roller" -> {
                double despawn = plugin.getTowerConfigManager().getStat(type, path, level, "despawn_ticks", 300) / 20.0;
                lore.add(ChatColor.GRAY + "Despawn Timer: " + ChatColor.RED + String.format("%.0fs", despawn)
                        + ChatColor.GRAY + " (click fast!)");
            }
            case "gambling" -> {
                double jackpot = plugin.getTowerConfigManager().getStat(type, path, level, "gambling_jackpot", 1_000_000.0);
                lore.add(ChatColor.GRAY + "Jackpot: " + ChatColor.GOLD + String.format(java.util.Locale.US, "%,.0f Gold", jackpot) + ChatColor.GRAY + " (super rare)");
                lore.add(ChatColor.GRAY + "Bad luck: " + ChatColor.RED + gamblingBadLuck(level) + ChatColor.GRAY + " of barrels");
            }
        }
    }

    private ItemStack createGUIItem(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            meta.setLore(java.util.Arrays.asList(lore));
            item.setItemMeta(meta);
        }
        return item;
    }

    private void clearNearbyDroppedItemsLater(Location center) {
        if (!plugin.isEnabled()) return; // the server is stopping, so nothing can be scheduled
        org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (center.getWorld() != null) {
                center.getWorld().getNearbyEntities(center, 6.0, 8.0, 6.0).stream()
                    .filter(e -> e instanceof org.bukkit.entity.Item)
                    .forEach(org.bukkit.entity.Entity::remove);
            }
        }, 1L);
    }

    public void cleanup(Match match) {
        if (match == null || match.getWorld() == null) return;
        org.bukkit.World matchWorld = match.getWorld();

        java.util.List<String> plotIds = new java.util.ArrayList<>(placedTowers.keySet());
        for (String plotId : plotIds) {
            Tower tower = placedTowers.get(plotId);
            if (tower != null && tower.getCenterLocation().getWorld().equals(matchWorld)) {
                removeTower(plotId);
            }
        }
    }

    public void cleanup() {
        java.util.List<String> plotIds = new java.util.ArrayList<>(placedTowers.keySet());
        for (String plotId : plotIds) {
            removeTower(plotId);
        }
        placedTowers.clear();
    }

    public Map<String, Tower> getPlacedTowers() {
        return placedTowers;
    }
}
