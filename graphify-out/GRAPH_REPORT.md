# Graph Report - Tower Defense  (2026-08-04)

## Corpus Check
- 51 files · ~84,607 words
- Verdict: corpus is large enough that graph structure adds value.

## Summary
- 1319 nodes · 3822 edges · 83 communities (66 shown, 17 thin omitted)
- Extraction: 66% EXTRACTED · 34% INFERRED · 0% AMBIGUOUS · INFERRED: 1307 edges (avg confidence: 0.8)
- Token cost: 0 input · 0 output

## Graph Freshness
- Built from commit: `377cd6f1`
- Run `git rev-parse HEAD` and compare to check if the graph is stale.
- Run `graphify update .` after code changes (no API cost).

## Community Hubs (Navigation)
- [[_COMMUNITY_Tower Placement & Mob Movement|Tower Placement & Mob Movement]]
- [[_COMMUNITY_Game State & Bukkit Events|Game State & Bukkit Events]]
- [[_COMMUNITY_Plot Configuration Management|Plot Configuration Management]]
- [[_COMMUNITY_Tower Config Types & Definitions|Tower Config Types & Definitions]]
- [[_COMMUNITY_Matchmaking Queue & Voting|Matchmaking Queue & Voting]]
- [[_COMMUNITY_Match State & Economy|Match State & Economy]]
- [[_COMMUNITY_Custom Mob (TDMob) Logic|Custom Mob (TDMob) Logic]]
- [[_COMMUNITY_Map Setup Guide|Map Setup Guide]]
- [[_COMMUNITY_GameManager Cleanup & Lifecycle|GameManager Cleanup & Lifecycle]]
- [[_COMMUNITY_Mob Spawner GUI|Mob Spawner GUI]]
- [[_COMMUNITY_Player Stats & Upgrades|Player Stats & Upgrades]]
- [[_COMMUNITY_TD Command Handling|TD Command Handling]]
- [[_COMMUNITY_Waypoint Configuration|Waypoint Configuration]]
- [[_COMMUNITY_Tower Agent Specification|Tower Agent Specification]]
- [[_COMMUNITY_Mob Implementation Guide|Mob Implementation Guide]]
- [[_COMMUNITY_Code Fixes Batch 6|Code Fixes Batch 6]]
- [[_COMMUNITY_Mob Queue Management|Mob Queue Management]]
- [[_COMMUNITY_GameManager GUI Items|GameManager GUI Items]]
- [[_COMMUNITY_Mob Update 6.6.25|Mob Update 6.6.25]]
- [[_COMMUNITY_Final Tower Adjustments|Final Tower Adjustments]]
- [[_COMMUNITY_Project Summary|Project Summary]]
- [[_COMMUNITY_Preset Mob Types|Preset Mob Types]]
- [[_COMMUNITY_MobManager Internals|MobManager Internals]]
- [[_COMMUNITY_Match Lifecycle & Spells|Match Lifecycle & Spells]]
- [[_COMMUNITY_Wave Management|Wave Management]]
- [[_COMMUNITY_Core Plugin Dependencies|Core Plugin Dependencies]]
- [[_COMMUNITY_Mob Upgrade Registry|Mob Upgrade Registry]]
- [[_COMMUNITY_Fixes Batch 7|Fixes Batch 7]]
- [[_COMMUNITY_World Unload Listener|World Unload Listener]]
- [[_COMMUNITY_Tower Type Materials|Tower Type Materials]]
- [[_COMMUNITY_Towers Reference Doc|Towers Reference Doc]]
- [[_COMMUNITY_Branching Tower Paths|Branching Tower Paths]]
- [[_COMMUNITY_Polish & Progression Fixes|Polish & Progression Fixes]]
- [[_COMMUNITY_Mob AI & Velocity Fixes|Mob AI & Velocity Fixes]]
- [[_COMMUNITY_Update 3 Balancing|Update 3 Balancing]]
- [[_COMMUNITY_Config & Spell Settings|Config & Spell Settings]]
- [[_COMMUNITY_Multi-Map & Singleplayer Update|Multi-Map & Singleplayer Update]]
- [[_COMMUNITY_Project Description|Project Description]]
- [[_COMMUNITY_Claude V2 Update|Claude V2 Update]]
- [[_COMMUNITY_Project Structure|Project Structure]]
- [[_COMMUNITY_Preliminary Balancing|Preliminary Balancing]]
- [[_COMMUNITY_Mob Types|Mob Types]]
- [[_COMMUNITY_Architecture Overview|Architecture Overview]]
- [[_COMMUNITY_Wave GUI & Warden Fixes|Wave GUI & Warden Fixes]]
- [[_COMMUNITY_Polymorphic Mob Upgrades|Polymorphic Mob Upgrades]]
- [[_COMMUNITY_Core File Modifications|Core File Modifications]]
- [[_COMMUNITY_Velocity Branch Fixes|Velocity Branch Fixes]]
- [[_COMMUNITY_Branching Path Towers|Branching Path Towers]]
- [[_COMMUNITY_Active Match Tracking|Active Match Tracking]]
- [[_COMMUNITY_Map Setup Concepts|Map Setup Concepts]]
- [[_COMMUNITY_Final Polish Fixes|Final Polish Fixes]]
- [[_COMMUNITY_Update 2 Fixes|Update 2 Fixes]]
- [[_COMMUNITY_Classpath Dependencies|Classpath Dependencies]]
- [[_COMMUNITY_Gemini Audit Directive|Gemini Audit Directive]]
- [[_COMMUNITY_Dripstone & Bombardier Mechanics|Dripstone & Bombardier Mechanics]]
- [[_COMMUNITY_Claude V2 Tower Fixes|Claude V2 Tower Fixes]]
- [[_COMMUNITY_Tower Adjustments Batch|Tower Adjustments Batch]]
- [[_COMMUNITY_Progression Fixes|Progression Fixes]]
- [[_COMMUNITY_TDKeys NamespacedKeys|TDKeys NamespacedKeys]]
- [[_COMMUNITY_Architecture Audit Directives|Architecture Audit Directives]]
- [[_COMMUNITY_Targeting Mode Enum|Targeting Mode Enum]]
- [[_COMMUNITY_Beehive Tower Mechanics|Beehive Tower Mechanics]]
- [[_COMMUNITY_Turret Scatter Mechanics|Turret Scatter Mechanics]]
- [[_COMMUNITY_State Desync Bugs|State Desync Bugs]]
- [[_COMMUNITY_World File Lock Bugs|World File Lock Bugs]]
- [[_COMMUNITY_Thunder Tower Strike|Thunder Tower Strike]]
- [[_COMMUNITY_Gemini Code (Java)|Gemini Code (Java)]]
- [[_COMMUNITY_Wand Plot Hash Bug|Wand Plot Hash Bug]]
- [[_COMMUNITY_Gemini Code (Java) 2|Gemini Code (Java) 2]]
- [[_COMMUNITY_Multiplayer Map Config|Multiplayer Map Config]]
- [[_COMMUNITY_Singleplayer Map Config|Singleplayer Map Config]]
- [[_COMMUNITY_README|README]]
- [[_COMMUNITY_EMP Disable Fix|EMP Disable Fix]]
- [[_COMMUNITY_Community 75|Community 75]]
- [[_COMMUNITY_Community 76|Community 76]]
- [[_COMMUNITY_Community 80|Community 80]]
- [[_COMMUNITY_Community 81|Community 81]]
- [[_COMMUNITY_Community 82|Community 82]]

## God Nodes (most connected - your core abstractions)
1. `GameManager` - 115 edges
2. `TowerManager` - 65 edges
3. `Tower` - 51 edges
4. `MobManager` - 47 edges
5. `TDMob` - 44 edges
6. `MobListener` - 42 edges
7. `Match` - 39 edges
8. `EventHandler` - 38 edges
9. `String` - 34 edges
10. `UUID` - 32 edges

## Surprising Connections (you probably didn't know these)
- `Happy Ghast Tower (5x5)` --implemented_in--> `TowerManager.java`  [INFERRED]
  PROJECT_SUMMARY.md → PROJECT_STRUCTURE.md
- `Graphify-Based Architecture Audit Directive` --conceptually_related_to--> `Graphify PreToolUse Enforcement Hook`  [INFERRED]
  gemini-code-1781158577643.md → .claude/settings.json
- `Dripstone 3D BlockDisplay Rendering` --semantically_similar_to--> `Dripstone Strike Impact-Synced Damage (ArmorStand)`  [INFERRED] [semantically similar]
  tower_defense_fixes_batch8.md → tower_defense_fixes_batch7.md
- `Turret Scatter Forward Safe-Spawn Offset` --semantically_similar_to--> `Turret Scatter Spread Mechanics`  [INFERRED] [semantically similar]
  tower_defense_fixes_batch8.md → tower_defense_fixes_batch7.md
- `Dripstone Hazards As Dynamic Landmines (Ticker)` --semantically_similar_to--> `Bombardier Arc & Landmine Triggers`  [INFERRED] [semantically similar]
  tower_defense_fixes_batch9.md → tower_defense_fixes_batch7.md

## Import Cycles
- None detected.

## Hyperedges (group relationships)
- **Dripstone Mechanic Evolution (ArmorStand to BlockDisplay to Landmine Ticker)** — tower_defense_fixes_batch7_dripstone_strike, tower_defense_fixes_batch8_dripstone_blockdisplay, tower_defense_fixes_batch9_dripstone_landmine, towers_dripstone [INFERRED 0.85]
- **Beehive Swarm Targeting Fix Progression** — tower_defense_fixes_batch7_beehive_iframes, tower_defense_fixes_batch8_beehive_targeting, tower_defense_fixes_batch9_beehive_slab_timeout, towers_beehive [INFERRED 0.80]
- **Match World Lifecycle State & File-Lock Bug Cluster** — bug_report_issue1_game_not_starting, bug_report_issue4_template_plots_waypoints, bug_report_issue5_match_world_dimensions_folder, bug_report_world_file_lock_cleanup [INFERRED 0.80]

## Communities (83 total, 17 thin omitted)

### Community 0 - "Tower Placement & Mob Movement"
Cohesion: 0.07
Nodes (6): Location, String, TowerConfigManager, UUID, TargetingMode, Tower

### Community 1 - "Game State & Bukkit Events"
Cohesion: 0.06
Nodes (28): BlockFadeEvent, CreatureSpawnEvent, EntityCombustEvent, EntityDamageByEntityEvent, EntityDamageEvent, EntityDismountEvent, EntityExplodeEvent, EntityKnockbackEvent (+20 more)

### Community 2 - "Plot Configuration Management"
Cohesion: 0.07
Nodes (24): Color, PlotConfigManager, WandListener, PlotConfigManager, SetupManager, SetupState, File, List (+16 more)

### Community 3 - "Tower Config Types & Definitions"
Cohesion: 0.08
Nodes (21): ConfigurationSection, WaveManager, WaveSession, NavigableMap, Set, Difficulty, TowerDefense, Integer (+13 more)

### Community 4 - "Matchmaking Queue & Voting"
Cohesion: 0.06
Nodes (30): Difficulty(), fromGuiSlot(), getColor(), getColoredName(), getDisplayName(), getGuiSlot(), getIcon(), getLoreLine1() (+22 more)

### Community 5 - "Match State & Economy"
Cohesion: 0.10
Nodes (9): Match, BossBar, GameState, List, MapData, Player, TDMob, TowerDefense (+1 more)

### Community 6 - "Custom Mob (TDMob) Logic"
Cohesion: 0.10
Nodes (8): TDMob, List, Location, Map, Mob, String, TDWaypoint, UUID

### Community 7 - "Map Setup Guide"
Cohesion: 0.06
Nodes (34): ExecutorService, HostPort, MatchProvisioner, DockerMatchProvisioner, escape(), fromJson(), JsonReader, of() (+26 more)

### Community 8 - "GameManager Cleanup & Lifecycle"
Cohesion: 0.20
Nodes (5): MatchWorldReady, Difficulty, File, MapData, Match

### Community 9 - "Mob Spawner GUI"
Cohesion: 0.14
Nodes (8): MobStateProfile, ItemStack, Material, Player, EntityType, List, Material, String

### Community 10 - "Player Stats & Upgrades"
Cohesion: 0.21
Nodes (8): Iterator, Particle, ProjectileHitEvent, GoldBarrel, Mob, TDMob, Tower, Wither

### Community 11 - "TD Command Handling"
Cohesion: 0.11
Nodes (19): Command, CommandExecutor, CommandSender, TDCommand, Listener, WorldUnloadListener, Path, SetupManager (+11 more)

### Community 12 - "Waypoint Configuration"
Cohesion: 0.16
Nodes (10): WaypointConfigManager, File, List, Location, Map, Match, String, TDWaypoint (+2 more)

### Community 13 - "Tower Agent Specification"
Cohesion: 0.08
Nodes (22): GameManager, Inject, JavaPlugin, MobManager, NamespacedKey, OrchestrationService, Plugin, ProxyInitializeEvent (+14 more)

### Community 14 - "Mob Implementation Guide"
Cohesion: 0.32
Nodes (8): bug_fixing/mob_implementation_guide.md, mob_upgrades_polymorphic.csv, bug_fixing/MOB_UPDATE_6_6_25.md, Queue Migration: PresetMobType → Chain String Keys, Mob Tier Sub-GUI (openMobTierGUI), PresetMobType.java (Enum), MobStateProfile.java, MobUpgradeRegistry.java

### Community 15 - "Code Fixes Batch 6"
Cohesion: 0.18
Nodes (8): InventoryClickEvent, Method, List, Material, String, TowerType, UUID, TowerManager

### Community 16 - "Mob Queue Management"
Cohesion: 0.11
Nodes (9): Double, EntityDeathEvent, Long, ArmorStand, Integer, Map, String, Tower (+1 more)

### Community 17 - "GameManager GUI Items"
Cohesion: 0.10
Nodes (7): GameManager, Objective, ItemStack, List, Material, String, UUID

### Community 18 - "Mob Update 6.6.25"
Cohesion: 0.14
Nodes (13): MobManager, MobUpgradeRegistry, PresetMobType, SortMode, ChatColor, EntityType, Integer, List (+5 more)

### Community 19 - "Final Tower Adjustments"
Cohesion: 0.22
Nodes (9): fromJson(), JsonReader, Boolean, IllegalArgumentException, List, Map, MatchRouteMessage, Object (+1 more)

### Community 20 - "Project Summary"
Cohesion: 0.17
Nodes (8): Consumer, InputStream, List, Logger, MatchRouteMessage, Object, String, RedisSubscriber

### Community 21 - "Preset Mob Types"
Cohesion: 0.17
Nodes (9): getColor(), getDisplayName(), getEntityType(), getMaterial(), PresetMobType(), ChatColor, EntityType, Material (+1 more)

### Community 22 - "MobManager Internals"
Cohesion: 0.20
Nodes (7): MapData, MapManager, File, List, MapData, String, TowerDefense

### Community 23 - "Match Lifecycle & Spells"
Cohesion: 0.11
Nodes (8): PlayerJoinEvent, PlayerRespawnEvent, GameState, Player, Override, PlayerChangedWorldEvent, PlayerQuitEvent, Override

### Community 24 - "Wave Management"
Cohesion: 0.14
Nodes (8): Entity, BlockVector, ChatColor, ItemStack, Location, Match, Player, TowerDefense

### Community 25 - "Core Plugin Dependencies"
Cohesion: 0.13
Nodes (8): ArmorStand, BlockDisplay, BlockVector, GoldBarrel, List, LivingEntity, LivingEntity, getBlockMaterial()

### Community 26 - "Mob Upgrade Registry"
Cohesion: 0.23
Nodes (3): Match, Mob, TDMob

### Community 27 - "Fixes Batch 7"
Cohesion: 0.20
Nodes (12): Beehive Goliath Path, Beehive Swarm Path, Tower Defense Fixes Batch 7, Beehive I-Frames Fix, Dripstone Mechanics Fix, EMP Targeting Fix, Turret Scatter Fix, Beehive Tower (+4 more)

### Community 29 - "Tower Type Materials"
Cohesion: 0.23
Nodes (8): ChatColor, Material, String, getBaseMaterial(), getColor(), getDisplayName(), getMiddleMaterial(), TowerType()

### Community 30 - "Towers Reference Doc"
Cohesion: 0.12
Nodes (16): 10. Dripstone Tower (`dripstone`), 11. Thunder Tower (`thunder`), 12. Turret (`turret`), 13. Bombardier (`bombardier`), 14. Beehive (`beehive`), 15. Gold Tower (`gold`), 1. Archer Tower (`archer`), 2. Fire Tower (`fire`) (+8 more)

### Community 31 - "Branching Tower Paths"
Cohesion: 0.20
Nodes (9): Bombardier Bigger Bombs Path, Bombardier Landmines Path, Slow Shield Spell, Archer Tower, Bombardier Tower, Fire Tower, Poison Tower, Prismarine Tower (+1 more)

### Community 32 - "Polish & Progression Fixes"
Cohesion: 0.50
Nodes (5): Tower Defense Progression Fixes, UI Pathing and Siege Combined Fixes, Universal Castle Attacking Fix, Giant Zombie Pathing Fix, Giant Mob

### Community 33 - "Mob AI & Velocity Fixes"
Cohesion: 0.20
Nodes (7): MobUpgradeRegistry, Integer, List, Map, MobStateProfile, String, TowerDefense

### Community 34 - "Update 3 Balancing"
Cohesion: 0.24
Nodes (3): HappyGhast, PlayerAnimationEvent, Map

### Community 35 - "Config & Spell Settings"
Cohesion: 0.17
Nodes (11): Max Castle Health Setting, Players Per Match Setting, Starting Gold Setting, Damage Storm Spell, Freeze Spell, Haste Rush Spell, Overcharge Spell, Ice Tower (+3 more)

### Community 38 - "Claude V2 Update"
Cohesion: 0.20
Nodes (7): Exception, MatchProvisioner, ProvisionException, MatchInstance, MatchRequest, String, Throwable

### Community 39 - "Project Structure"
Cohesion: 0.25
Nodes (9): TowerConfigManager.java, SetupManager.java, TargetingMode.java (Enum), Tower.java (Instance Model), TowerManager.java, TowerType.java (Enum), WandListener.java, Golem Tower (5x5) (+1 more)

### Community 42 - "Mob Types"
Cohesion: 0.20
Nodes (9): Blaze Mob, Creeper Mob, Ghast Mob, Zombie Pigman Mob, Silverfish Mob, Skeleton Mob, Slime/Magma Cube Mob, Spider Mob (+1 more)

### Community 43 - "Architecture Overview"
Cohesion: 0.43
Nodes (4): TDWaypoint, List, Location, String

### Community 44 - "Wave GUI & Warden Fixes"
Cohesion: 0.29
Nodes (7): Tower Defense Claude V2 Update, Tower Defense Polish Fixes, Chorus Tower Teleportation Fix, Health-Based Speed Scaling, Universal Velocity Movement Fix, Tower EMP Spell, Chorus Tower

### Community 46 - "Core File Modifications"
Cohesion: 0.29
Nodes (6): Build args (override with `--build-arg`), Build & run, Decisions & assumptions you should review, Ephemeral Match-Server Image (Phase 2 prototype), The auto-shutdown hook, What the image does

### Community 47 - "Velocity Branch Fixes"
Cohesion: 0.24
Nodes (11): bug_fixing/tower_defense_code_fixes_batch6.md, Happy Ghast Harness Fix (RED_HARNESS/BLUE_HARNESS), Velocity Branch Fix (setAI removal), bug_fixing/tower_defense_fixes.md, Tower_Defense Spigot Plugin, GameManager.java, MobListener.java, MobManager.java (+3 more)

### Community 48 - "Branching Path Towers"
Cohesion: 0.46
Nodes (8): bug_fixing/tower_defense_final_adjustments.md, Beehive Tower (Goliath/Swarm paths), Bombardier Tower (BiggerBombs/Landmines paths), Branching Path Tower System, Dripstone Tower, bug_fixing/tower_agent_specification.md, Thunder Tower, Turret Tower (Gatling/Scatter paths)

### Community 49 - "Active Match Tracking"
Cohesion: 0.18
Nodes (8): Collection, Scoreboard, Sound, BossBar, ChatColor, TowerDefense, World, Team

### Community 50 - "Map Setup Concepts"
Cohesion: 0.25
Nodes (8): Arena, Map Template (GAME_WORLD_TEMPLATES), Plot (5x5 Tower Build Area), Waypoint (Mob Path Node), World Cloning System, PlotConfigManager.java, WaypointConfigManager.java, Chorus Tower (Teleport Back)

### Community 51 - "Final Polish Fixes"
Cohesion: 0.33
Nodes (5): Flow, Integration point (wired, default-off), Orchestration (Phase 3), Pieces, Status

### Community 52 - "Update 2 Fixes"
Cohesion: 0.29
Nodes (7): Tower Defense Update 2, Golem Tower Target Acquisition Fix, Mob Level Reset Per Match, Wave GUI Enhancements, Golem Tower, Happy Ghast Tower, Wave System

### Community 53 - "Classpath Dependencies"
Cohesion: 0.29
Nodes (6): Classpath Dependencies, Kyori Adventure API 4.26.1, Google Guava 33.5.0, Paper API 26.1.2, SnakeYAML 2.2, TowerDefense Main Plugin Class

### Community 54 - "Gemini Audit Directive"
Cohesion: 0.40
Nodes (5): Fire Tower, Ice Tower (Freeze), Poison Tower, Prismarine Tower (Slow), Redstone Tower (Speed Boost)

### Community 55 - "Dripstone & Bombardier Mechanics"
Cohesion: 0.40
Nodes (6): Bombardier Arc & Landmine Triggers, Dripstone Strike Impact-Synced Damage (ArmorStand), Dripstone 3D BlockDisplay Rendering, Dripstone Hazards As Dynamic Landmines (Ticker), Bombardier Tower Config (Bombs/Landmines Paths), Dripstone Tower Config

### Community 56 - "Claude V2 Tower Fixes"
Cohesion: 0.33
Nodes (5): Build & install, Configuration (env vars on the proxy), ⚠️ Not compile-verified here, Still required for a full loop, TD Router — Velocity consumer (Phase 3)

### Community 57 - "Tower Adjustments Batch"
Cohesion: 0.60
Nodes (3): Interaction, BlockDisplay, GoldBarrel

### Community 58 - "Progression Fixes"
Cohesion: 0.40
Nodes (4): Already built and verified, Constraints / environment, Next-session prompt, NEXT TASK — finish the distributed loop (needs live infra)

### Community 60 - "Architecture Audit Directives"
Cohesion: 0.50
Nodes (4): God-Node / Betweenness-Centrality Audit, Graphify-Based Architecture Audit Directive, Tick-Loop Hot-Path & GC Pressure Optimization, Graphify PreToolUse Enforcement Hook

### Community 61 - "Targeting Mode Enum"
Cohesion: 0.67
Nodes (3): String, getDisplayName(), TargetingMode()

### Community 62 - "Beehive Tower Mechanics"
Cohesion: 0.83
Nodes (4): Beehive Swarm I-Frame Clearing, Beehive Unique-Target Assignment & Sounds, Beehive Slab-Stuck Timeout Safety, Beehive Tower Config (Goliath/Swarm Paths)

### Community 63 - "Turret Scatter Mechanics"
Cohesion: 0.83
Nodes (4): Turret Scatter Spread Mechanics, Turret Scatter Forward Safe-Spawn Offset, Scatter Arrow Lifespan Despawn, Turret Tower Config (Gatling/Scatter Paths)

### Community 64 - "State Desync Bugs"
Cohesion: 0.67
Nodes (3): Issue 1: Game Not Starting (Global vs Match State Desync), Issue 2: Player Can Queue During Transition Window, Issue 4: Template Plots/Waypoints Not Mapped To Match World

### Community 65 - "World File Lock Bugs"
Cohesion: 1.00
Nodes (3): Issue 3: loadworld/unloadworld File Lock Failures, Issue 5: Match Worlds Nested In Lobby Dimensions Folder, Match World File Lock Cleanup Strategy

### Community 67 - "Gemini Code (Java)"
Cohesion: 0.83
Nodes (3): watchdog-test.sh script, die(), pass()

### Community 73 - "README"
Cohesion: 0.07
Nodes (26): 10. Infrastructure & operations, 11. Repository layout, 12. Build & deploy, 13. Configuration reference, 14. Tech stack summary, 1. What this project is, 2. Why it's interesting (the core idea), 3. High-level architecture (+18 more)

## Knowledge Gaps
- **183 isolated node(s):** `entrypoint.sh script`, `match-watchdog.sh script`, `Difficulty`, `OrchestrationService`, `Wither` (+178 more)
  These have ≤1 connection - possible missing edges or undocumented components.
- **17 thin communities (<3 nodes) omitted from report** — run `graphify query` to explore isolated nodes.

## Suggested Questions
_Questions this graph is uniquely positioned to answer:_

- **Why does `GameManager` connect `GameManager GUI Items` to `Match State & Economy`, `GameManager Cleanup & Lifecycle`, `Community 41`, `Player Stats & Upgrades`, `Polymorphic Mob Upgrades`, `Tower Agent Specification`, `Mob Queue Management`, `Active Match Tracking`, `Match Lifecycle & Spells`, `Mob Upgrade Registry`?**
  _High betweenness centrality (0.052) - this node is a cross-community bridge._
- **Why does `Tower` connect `Tower Placement & Mob Movement` to `Game State & Bukkit Events`, `Update 3 Balancing`, `Player Stats & Upgrades`, `Code Fixes Batch 6`, `Core Plugin Dependencies`, `TDKeys NamespacedKeys`?**
  _High betweenness centrality (0.026) - this node is a cross-community bridge._
- **What connects `entrypoint.sh script`, `match-watchdog.sh script`, `Difficulty` to the rest of the system?**
  _195 weakly-connected nodes found - possible documentation gaps or missing edges._
- **Should `Tower Placement & Mob Movement` be split into smaller, more focused modules?**
  _Cohesion score 0.07198228128460686 - nodes in this community are weakly interconnected._
- **Should `Game State & Bukkit Events` be split into smaller, more focused modules?**
  _Cohesion score 0.0633879781420765 - nodes in this community are weakly interconnected._
- **Should `Plot Configuration Management` be split into smaller, more focused modules?**
  _Cohesion score 0.07192460317460317 - nodes in this community are weakly interconnected._
- **Should `Tower Config Types & Definitions` be split into smaller, more focused modules?**
  _Cohesion score 0.08270676691729323 - nodes in this community are weakly interconnected._