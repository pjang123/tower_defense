package com.pauljang.towerDefense.core;

import com.pauljang.towerDefense.TowerDefense;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * A tiny Prometheus exporter that runs *inside a match-server container* and publishes game-level
 * health for that single match: server tick rate (TPS), online player count, and JVM heap usage.
 * Served on {@code /metrics} via the JDK HTTP server (no dependency), scraped by Prometheus through
 * Docker service discovery. Values are read live from the Bukkit/Runtime APIs on each scrape, except
 * TPS which Paper already maintains as a rolling average.
 */
public final class MatchServerMetrics {

    private static final int PORT = 9091;

    private final TowerDefense plugin;
    private final String matchId;
    private HttpServer server;

    public MatchServerMetrics(TowerDefense plugin, String matchId) {
        this.plugin = plugin;
        this.matchId = matchId == null ? "unknown" : matchId;
    }

    public void start() {
        try {
            server = HttpServer.create(new InetSocketAddress(PORT), 0);
            server.createContext("/metrics", exchange -> {
                byte[] body = render().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            server.setExecutor(null);
            server.start();
            plugin.getLogger().info("[match-server] metrics endpoint listening on :" + PORT + "/metrics");
        } catch (IOException e) {
            plugin.getLogger().warning("[match-server] could not start metrics endpoint: " + e.getMessage());
            server = null;
        }
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    private String render() {
        // TPS: Paper keeps a rolling average; take the 1-minute figure (index 0), clamped to 20.
        double tps = 20.0;
        try {
            double[] t = Bukkit.getServer().getTPS();
            if (t != null && t.length > 0) tps = Math.min(t[0], 20.0);
        } catch (Throwable ignored) {
            // Older/newer API differences: fall back to 20 rather than failing the scrape.
        }

        int players = Bukkit.getOnlinePlayers().size();

        Runtime rt = Runtime.getRuntime();
        long heapMax = rt.maxMemory();
        long heapUsed = rt.totalMemory() - rt.freeMemory();

        // Label every series with the match id so Grafana can break metrics out per match.
        String lbl = "{match_id=\"" + matchId + "\"}";
        StringBuilder b = new StringBuilder();

        b.append("# HELP td_match_tps Server ticks per second (1m avg, capped at 20).\n");
        b.append("# TYPE td_match_tps gauge\n");
        b.append("td_match_tps").append(lbl).append(' ').append(String.format("%.2f", tps)).append('\n');

        b.append("# HELP td_match_players_online Players currently connected to this match server.\n");
        b.append("# TYPE td_match_players_online gauge\n");
        b.append("td_match_players_online").append(lbl).append(' ').append(players).append('\n');

        b.append("# HELP td_match_heap_used_bytes JVM heap currently in use.\n");
        b.append("# TYPE td_match_heap_used_bytes gauge\n");
        b.append("td_match_heap_used_bytes").append(lbl).append(' ').append(heapUsed).append('\n');

        b.append("# HELP td_match_heap_max_bytes JVM max heap.\n");
        b.append("# TYPE td_match_heap_max_bytes gauge\n");
        b.append("td_match_heap_max_bytes").append(lbl).append(' ').append(heapMax).append('\n');

        return b.toString();
    }
}
