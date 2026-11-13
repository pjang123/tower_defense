package com.pauljang.towerdefense.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.slf4j.Logger;

import java.net.InetSocketAddress;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Subscribes to the Tower Defense match-route channel on Redis and, for each "match ready" message
 * the lobby publishes, registers the new match server with the proxy and transfers the listed
 * players to it. This is the proxy half of the Phase 3 routing loop (the lobby half is
 * {@code com.pauljang.towerDefense.orchestration} in the Paper plugin).
 *
 * <p>Redis connection comes from env vars: {@code TD_REDIS_HOST} (default 127.0.0.1),
 * {@code TD_REDIS_PORT} (default 6379), {@code TD_REDIS_PASSWORD} (optional).
 */
@Plugin(id = "td-router", name = "TD Router", version = "0.1",
        description = "Routes Tower Defense match players to dynamically provisioned match servers.")
public final class TdRouterPlugin {

    private final ProxyServer proxy;
    private final Logger logger;
    private RedisSubscriber subscriber;

    /**
     * When each {@code td-<matchId>} server was registered, so the sweeper below can retire it.
     *
     * <p>Match servers are ephemeral -- a container lives for one match and is then destroyed -- but
     * {@code registerServer} is permanent. Without this, every match leaks a RegisteredServer that
     * outlives its container by the uptime of the proxy, so the proxy slowly accumulates entries
     * pointing at dead addresses that nothing ever removes.
     */
    private final Map<String, Long> registeredAt = new ConcurrentHashMap<>();

    /** How often to look for match servers whose container is gone. */
    private static final long SWEEP_PERIOD_SECONDS = 120L;

    /**
     * Grace period before a registration is eligible for removal. Generous on purpose: the cost of
     * sweeping too early is dropping a live match's routing target, while the cost of sweeping late
     * is one stale map entry. A real match holds players, so it is never swept regardless of age.
     */
    private static final long SWEEP_MIN_AGE_SECONDS = 300L;

    @Inject
    public TdRouterPlugin(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        String host = env("TD_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(env("TD_REDIS_PORT", "6379"));
        String password = System.getenv("TD_REDIS_PASSWORD"); // nullable -> no AUTH

        if (password == null || password.isEmpty()) {
            logger.warn("[td-router] TD_REDIS_PASSWORD is not set -- connecting to Redis without AUTH. "
                    + "Anything able to reach Redis can publish match routes; keep Redis on the "
                    + "internal network with no published ports, and set a password in production.");
        }

        subscriber = new RedisSubscriber(host, port, password, MatchRouteMessage.CHANNEL, logger, this::onMatchReady);
        subscriber.start();
        logger.info("[td-router] subscribed to '{}' on {}:{}", MatchRouteMessage.CHANNEL, host, port);

        proxy.getScheduler().buildTask(this, this::sweepFinishedMatches)
                .repeat(SWEEP_PERIOD_SECONDS, TimeUnit.SECONDS)
                .schedule();
    }

    /**
     * Unregisters match servers whose container has gone away.
     *
     * <p>A match server is considered finished when it is old enough to have been routed to and has
     * no players left on it -- which covers both normal completion (the container self-reaps on its
     * ENDED sentinel) and abandonment. Servers holding players are never touched, however old, so a
     * genuinely long match cannot be unregistered from under its players.
     */
    private void sweepFinishedMatches() {
        long now = System.nanoTime();
        for (Iterator<Map.Entry<String, Long>> it = registeredAt.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> entry = it.next();
            String name = entry.getKey();

            Optional<RegisteredServer> server = proxy.getServer(name);
            if (server.isEmpty()) {
                it.remove(); // already gone; just drop our bookkeeping
                continue;
            }
            long ageSeconds = TimeUnit.NANOSECONDS.toSeconds(now - entry.getValue());
            if (ageSeconds < SWEEP_MIN_AGE_SECONDS) continue;
            if (!server.get().getPlayersConnected().isEmpty()) continue;

            proxy.unregisterServer(server.get().getServerInfo());
            it.remove();
            logger.info("[td-router] unregistered finished match server {} (idle, age {}s)", name, ageSeconds);
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        if (subscriber != null) subscriber.stop();
    }

    /**
     * A route message is a TRUST BOUNDARY, not just a notification.
     *
     * <p>Acting on one makes the proxy register an arbitrary backend and then push real players at
     * it. The transport is a Redis channel with no authentication by default, so anything that can
     * reach Redis and PUBLISH can name any destination it likes -- and players would be moved there
     * silently, still believing they are on this network. That is a credential-phishing and
     * fake-server primitive, and it needs no access to this proxy at all.
     *
     * <p>So the destination is validated against what a legitimate match server can actually be:
     * a container named {@code td-match-<matchId>} on the shared bridge, listening on the standard
     * internal port. The lobby's provisioner constructs exactly that and nothing else. Anything
     * that disagrees is dropped and logged rather than acted on.
     *
     * <p>This is defence in depth, not the only control -- Redis should also require a password and
     * stay off any published port. It is the layer that still holds when one of those slips.
     */
    private static final java.util.regex.Pattern SAFE_HOST =
            java.util.regex.Pattern.compile("td-match-[A-Za-z0-9][A-Za-z0-9_.-]{0,62}");

    /** The container-internal port every match server listens on; see docker/match-server/server.properties. */
    private static final int EXPECTED_PORT = 25565;

    private boolean isRouteTrustworthy(MatchRouteMessage msg) {
        String expectedHost = "td-match-" + msg.matchId();
        if (!SAFE_HOST.matcher(msg.host()).matches() || !msg.host().equals(expectedHost)) {
            logger.warn("[td-router] REJECTED route for match {}: host '{}' is not the expected "
                    + "container name '{}'. Ignoring -- this may be a spoofed route message.",
                    msg.matchId(), msg.host(), expectedHost);
            return false;
        }
        if (msg.port() != EXPECTED_PORT) {
            logger.warn("[td-router] REJECTED route for match {}: port {} is not the expected {}. "
                    + "Ignoring -- this may be a spoofed route message.",
                    msg.matchId(), msg.port(), EXPECTED_PORT);
            return false;
        }
        return true;
    }

    /** Registers the match server (idempotently) and connects each listed player that is online. */
    private void onMatchReady(MatchRouteMessage msg) {
        if (!isRouteTrustworthy(msg)) return;

        String name = "td-" + msg.matchId();
        ServerInfo info = new ServerInfo(name, new InetSocketAddress(msg.host(), msg.port()));
        RegisteredServer server = proxy.getServer(name).orElseGet(() -> proxy.registerServer(info));
        registeredAt.put(name, System.nanoTime());

        logger.info("[td-router] match {} ready at {}; routing {} player(s)",
                msg.matchId(), info.getAddress(), msg.players().size());

        for (UUID id : msg.players()) {
            Optional<Player> player = proxy.getPlayer(id);
            if (player.isPresent()) {
                player.get().createConnectionRequest(server).connect();
            } else {
                logger.warn("[td-router] player {} for match {} is not connected to the proxy; skipping",
                        id, msg.matchId());
            }
        }
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? def : v;
    }
}
