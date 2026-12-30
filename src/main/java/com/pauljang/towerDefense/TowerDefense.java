package com.pauljang.towerDefense;

import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.GameState;
import com.pauljang.towerDefense.core.QueueManager;
import com.pauljang.towerDefense.core.WaveManager;
import com.pauljang.towerDefense.core.TDCommand;
import com.pauljang.towerDefense.data.MapManager;
import com.pauljang.towerDefense.data.PlotConfigManager;
import com.pauljang.towerDefense.data.WaypointConfigManager;
import com.pauljang.towerDefense.entities.MobManager;
import com.pauljang.towerDefense.listeners.MobListener;
import com.pauljang.towerDefense.listeners.WandListener;
import com.pauljang.towerDefense.listeners.WorldUnloadListener;
import com.pauljang.towerDefense.setup.SetupManager;
import com.pauljang.towerDefense.towers.TowerConfigManager;
import com.pauljang.towerDefense.towers.TowerManager;
import org.bukkit.plugin.java.JavaPlugin;

public final class TowerDefense extends JavaPlugin {

    private GameManager gameManager;
    private SetupManager setupManager;
    private PlotConfigManager plotConfigManager;
    private WaypointConfigManager waypointConfigManager;
    private MapManager mapManager;
    private QueueManager queueManager;
    private WaveManager waveManager;
    private MobManager mobManager;
    private TowerConfigManager towerConfigManager;
    private TowerManager towerManager;
    private com.pauljang.towerDefense.bots.PracticeBot practiceBot;

    @Override
    public void onEnable() {
        // Save default config.yml
        saveDefaultConfig();

        // One-time config migration. saveDefaultConfig() never overwrites an existing config.yml, so a
        // server first created when max-castle-health defaulted to 100 keeps that stale value even though
        // the bundled default is now 1000 — leaving every castle-HP display reading 100. Bump the legacy
        // value once, version-gated so a deliberate custom value set later is never clobbered. Runs before
        // GameManager/Match are constructed so they read the migrated value.
        if (getConfig().getInt("config-version", 0) < 1) {
            if (getConfig().getInt("game.max-castle-health", 1000) == 100) {
                getConfig().set("game.max-castle-health", 1000);
                getLogger().info("Config migration: bumped game.max-castle-health 100 -> 1000");
            }
            getConfig().set("config-version", 1);
            saveConfig();
        }

        // v2: scrub the published placeholder Velocity forwarding secret.
        //
        // The shipped default used to be the literal "changeme". Because saveDefaultConfig() never
        // overwrites, every server created before this change still has it on disk -- and a secret
        // whose value is printed in this repo's history authenticates nobody. Match servers run
        // online-mode=false and trust that secret as proof a connection came from the proxy, so a
        // known value means forgeable player identity.
        //
        // Blanking it rather than inventing a value is deliberate: OrchestrationService refuses to
        // provision on a blank secret with an actionable message, which surfaces the problem to the
        // operator instead of silently papering over it. Only the exact placeholder is touched, so a
        // real secret already configured here is never disturbed.
        if (getConfig().getInt("config-version", 0) < 2) {
            String secret = getConfig().getString("orchestration.velocity-secret", "");
            if (secret != null && secret.trim().equalsIgnoreCase("changeme")) {
                getConfig().set("orchestration.velocity-secret", "");
                getLogger().warning("Config migration: cleared the placeholder "
                        + "orchestration.velocity-secret (\"changeme\"). It is published in this "
                        + "project's source, so it provides no authentication. Set a real secret "
                        + "(openssl rand -base64 24) in config.yml, Velocity's forwarding.secret, and "
                        + "TD_VELOCITY_SECRET -- match provisioning is disabled until you do.");
            }
            getConfig().set("config-version", 2);
            saveConfig();
        }

        // Build the shared NamespacedKeys before any manager spawns mobs or reads PDC data.
        TDKeys.init(this);

        // Create structures directory if it doesn't exist
        java.io.File structuresDir = new java.io.File(getDataFolder(), "structures");
        if (!structuresDir.exists()) {
            structuresDir.mkdirs();
        }

        // Initialize managers
        this.gameManager = new GameManager(this);
        this.setupManager = new SetupManager();
        this.plotConfigManager = new PlotConfigManager(this);
        this.waypointConfigManager = new WaypointConfigManager(this);
        this.mapManager = new MapManager(this);
        this.queueManager = new QueueManager(this);
        this.waveManager = new WaveManager(this);
        this.mobManager = new MobManager(this);
        this.towerConfigManager = new TowerConfigManager(this);
        this.towerManager = new TowerManager(this);
        this.practiceBot = new com.pauljang.towerDefense.bots.PracticeBot(this);

        // Register commands
        getCommand("td").setExecutor(new TDCommand(this));

        // Register listeners
        getServer().getPluginManager().registerEvents(new WandListener(this), this);
        getServer().getPluginManager().registerEvents(new MobListener(this), this);
        getServer().getPluginManager().registerEvents(new WorldUnloadListener(this), this);
        // Velocity plugin messaging channel, so a match-server can send finished players back to the lobby proxy.
        getServer().getMessenger().registerOutgoingPluginChannel(this, "bungeecord:main");

        // Set up the lobby and game worlds
        this.gameManager.setupWorlds();

        // Set the default state
        this.gameManager.setGameState(GameState.LOBBY);

        // If this JVM was launched as an ephemeral match-server container (TD_MATCH_ID/TD_MAP_ID set),
        // auto-start the requested match instead of idling in the lobby; otherwise this is a no-op.
        this.gameManager.maybeStartAsMatchServer();

        getLogger().info("TowerDefense successfully enabled!");
    }

    @Override
    public void onDisable() {
        if (this.practiceBot != null) this.practiceBot.remove();
        if (this.gameManager != null) {
            this.gameManager.closeMatchLogs();
            this.gameManager.stopMatchServerMetrics();
            if (this.gameManager.getOrchestrationService() != null) {
                this.gameManager.getOrchestrationService().close();
            }
        }
        if (this.mobManager != null) {
            this.mobManager.cleanup();
        }
        if (this.towerManager != null) {
            this.towerManager.cleanup();
        }
        getLogger().info("TowerDefense successfully disabled!");
    }

    public GameManager getGameManager() {
        return gameManager;
    }

    public SetupManager getSetupManager() {
        return setupManager;
    }

    public PlotConfigManager getPlotConfigManager() {
        return plotConfigManager;
    }
    public WaypointConfigManager getWaypointConfigManager() {
        return waypointConfigManager;
    }
    public MapManager getMapManager() {
        return mapManager;
    }
    public com.pauljang.towerDefense.bots.PracticeBot getPracticeBot() {
        return practiceBot;
    }

    public QueueManager getQueueManager() {
        return queueManager;
    }
    public WaveManager getWaveManager() {
        return waveManager;
    }
    public MobManager getMobManager() {
        return mobManager;
    }
    public TowerConfigManager getTowerConfigManager() {
        return towerConfigManager;
    }
    public TowerManager getTowerManager() {
        return towerManager;
    }
}
