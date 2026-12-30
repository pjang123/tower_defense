package com.pauljang.towerDefense.orchestration;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Glue that turns a "start this match" request into a provisioned container plus a proxy-route
 * signal. {@code GameManager.startMatch} delegates here when orchestration is enabled: the lobby
 * provisions an ephemeral match server (instead of cloning a world in-process), waits for it to be
 * reachable, and publishes a {@link MatchRouteMessage} so the Velocity proxy transfers the players.
 *
 * <p>Provisioning does blocking I/O (the docker CLI, a readiness poll, and a Redis socket) and
 * touches no Bukkit API, so it runs on a private daemon thread rather than the main server thread.
 * Disabled by default — when {@link #isEnabled()} is false this class is inert and the caller keeps
 * its existing local flow.
 */
public final class OrchestrationService {

    private final boolean enabled;
    private final String matchImage;
    private final String mapsDir;
    private final String velocitySecret;
    private final RedisPublisher redis;
    private final long readinessTimeoutSeconds;
    private final Logger log;

    private MatchProvisioner provisioner; // lazy
    private ExecutorService worker;       // lazy — only spun up when actually enabled and used
    private ScheduledExecutorService reaper; // lazy — periodic orphaned-container GC
    private MetricsServer metrics; // lazy — Prometheus exporter on METRICS_PORT

    /** How often the reaper sweeps, and how old a container must be before it's considered orphaned. */
    private static final long REAP_PERIOD_SECONDS = 60L;
    private static final long REAP_MAX_AGE_SECONDS = 7200L; // 2h last-resort backstop; the watchdog + abandoned-check handle normal cases
    private static final int METRICS_PORT = 9091; // Prometheus scrape target inside the lobby container

    public OrchestrationService(boolean enabled, String matchImage, String mapsDir, String velocitySecret,
                                String redisHost, int redisPort, String redisPassword,
                                long readinessTimeoutSeconds, Logger log) {
        this.enabled = enabled;
        this.matchImage = matchImage;
        this.mapsDir = mapsDir;
        this.velocitySecret = velocitySecret;
        this.readinessTimeoutSeconds = readinessTimeoutSeconds;
        this.log = log;
        String pw = (redisPassword == null || redisPassword.isEmpty()) ? null : redisPassword;
        this.redis = new RedisPublisher(redisHost, redisPort, pw, 3000);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Placeholder secrets that must never be accepted. Each one appears in documentation or example
     * files somewhere public, so treating them as valid would mean shipping a server whose
     * forwarding secret is common knowledge.
     */
    private static final java.util.Set<String> WEAK_SECRETS = java.util.Set.of(
            "changeme", "change-me", "secret", "password", "default", "velocity", "todo");

    /**
     * Refuses to provision unless a real Velocity forwarding secret is configured.
     *
     * <p>Fails closed, deliberately. A match server runs {@code online-mode=false} and delegates all
     * authentication to the proxy, so the forwarding secret is the entire basis for believing a
     * connecting player is who they claim to be. Provisioning with it blank or set to a published
     * placeholder would stand up a server that cannot distinguish a real player from an impostor --
     * and would quietly corrupt player identity, which the stats pipeline depends on.
     *
     * <p>Logged once per attempt rather than throwing, so a misconfiguration surfaces as a clear
     * operator message instead of a stack trace on the game thread. To run without a proxy at all,
     * set {@code orchestration.enabled: false} and use the single-server flow.
     */
    private boolean forwardingSecretUsable() {
        String s = velocitySecret == null ? "" : velocitySecret.trim();
        if (s.isEmpty()) {
            log.severe("[orchestration] REFUSING to provision: orchestration.velocity-secret is blank. "
                    + "Match servers authenticate players only via the proxy's forwarding secret, so "
                    + "starting one without it would accept forged identities. Generate one with "
                    + "`openssl rand -base64 24` and set it in config.yml, Velocity's forwarding.secret, "
                    + "and TD_VELOCITY_SECRET -- all three must match.");
            return false;
        }
        if (WEAK_SECRETS.contains(s.toLowerCase(java.util.Locale.ROOT))) {
            log.severe("[orchestration] REFUSING to provision: orchestration.velocity-secret is the "
                    + "placeholder '" + s + "', which is published in this project's config and docs. "
                    + "A known secret is no secret. Replace it with `openssl rand -base64 24`.");
            return false;
        }
        return true;
    }

    /**
     * Asynchronously provisions a match server and publishes its route to the proxy. Returns
     * immediately; failures are logged, and a container that came up but couldn't be routed is reaped.
     */
    public void provisionAndRoute(String matchId, String mapId, boolean singlePlayer, String mode, List<UUID> players) {
        if (!enabled) return;
        if (!forwardingSecretUsable()) return;
        ensureReaper();
        ensureMetrics();
        List<UUID> roster = List.copyOf(players);
        worker().submit(() -> doProvisionAndRoute(matchId, mapId, singlePlayer, mode, roster));
    }

    /** Lazily starts the periodic orphaned-container reaper (idempotent). */
    private synchronized void ensureReaper() {
        if (reaper != null) return;
        reaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "td-orchestration-reaper");
            t.setDaemon(true);
            return t;
        });
        reaper.scheduleAtFixedRate(() -> {
            try {
                int n = provisioner().reapStale(REAP_MAX_AGE_SECONDS);
                if (n > 0) {
                    log.info("[orchestration] reaper swept " + n + " stale container(s)");
                    if (metrics != null) metrics.onContainersReaped(n);
                }
                // Reconcile the active-matches gauge to ground truth, so containers that self-reaped
                // (watchdog on normal end / abandoned match) are reflected even though the lobby never
                // explicitly decremented the gauge.
                if (metrics != null) {
                    int running = provisioner().countRunning();
                    if (running >= 0) metrics.setActiveMatches(running);
                }
            } catch (RuntimeException e) {
                log.warning("[orchestration] reaper sweep error: " + e.getMessage());
            }
        }, REAP_PERIOD_SECONDS, REAP_PERIOD_SECONDS, TimeUnit.SECONDS);
        log.info("[orchestration] orphaned-container reaper started (every " + REAP_PERIOD_SECONDS
                + "s, max age " + REAP_MAX_AGE_SECONDS + "s)");
    }

    /** Lazily starts the Prometheus metrics endpoint (idempotent). */
    private synchronized void ensureMetrics() {
        if (metrics != null) return;
        try {
            metrics = new MetricsServer(METRICS_PORT, log);
            metrics.start();
        } catch (IOException e) {
            log.warning("[orchestration] could not start metrics endpoint on :" + METRICS_PORT + ": " + e.getMessage());
            metrics = null;
        }
    }

    /** Exposes the metrics server so the reaper sweep can record reaped counts. */
    MetricsServer metrics() { return metrics; }

    private void doProvisionAndRoute(String matchId, String mapId, boolean singlePlayer, String mode, List<UUID> players) {
        MatchInstance instance = null;
        long t0 = System.currentTimeMillis();
        if (metrics != null) metrics.onProvisionAttempt();
        try {
            instance = provisioner().provision(new MatchRequest(matchId, mapId, singlePlayer, mode, players));
            if (metrics != null) metrics.onProvisionSuccess(System.currentTimeMillis() - t0);
            long subscribers = redis.publish(MatchRouteMessage.CHANNEL,
                    MatchRouteMessage.of(instance, players).toJson());
            if (metrics != null) metrics.onRoutePublished();
            log.info("[orchestration] match " + matchId + " ready on " + instance.host() + ":" + instance.port()
                    + "; routed " + players.size() + " player(s) to " + subscribers + " proxy subscriber(s)");
        } catch (MatchProvisioner.ProvisionException e) {
            if (metrics != null) metrics.onProvisionFailure();
            log.severe("[orchestration] could not provision match " + matchId + ": " + e.getMessage());
        } catch (IOException e) {
            if (metrics != null) metrics.onProvisionFailure();
            log.severe("[orchestration] match " + matchId + " started but the route publish failed; reaping its "
                    + "container so it does not orphan: " + e.getMessage());
            if (instance != null) provisioner().shutdown(instance);
        }
    }

    /** Frees the background worker. Call from the plugin's onDisable. */
    public void close() {
        if (worker != null) worker.shutdownNow();
        if (reaper != null) reaper.shutdownNow();
        if (metrics != null) metrics.stop();
    }

    private synchronized MatchProvisioner provisioner() {
        if (provisioner == null) {
            provisioner = new DockerMatchProvisioner(matchImage, mapsDir, velocitySecret, readinessTimeoutSeconds, log);
        }
        return provisioner;
    }

    private synchronized ExecutorService worker() {
        if (worker == null) {
            worker = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "td-orchestration");
                t.setDaemon(true);
                return t;
            });
        }
        return worker;
    }
}
