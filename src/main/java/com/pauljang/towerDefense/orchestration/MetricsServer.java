package com.pauljang.towerDefense.orchestration;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * A tiny Prometheus metrics exporter for the orchestration layer. Serves the standard text exposition
 * format on GET /metrics using the JDK's built-in HTTP server (no third-party dependency). All metrics
 * are process-wide counters/gauges updated from OrchestrationService as matches are provisioned, routed,
 * reaped, or fail.
 *
 * <p>Counters only ever increase; gauges can go up or down. Boot-duration is exposed as a running
 * sum + count so Prometheus can compute an average (rate of sum / rate of count).
 */
public final class MetricsServer {

    // Counters
    private final AtomicLong provisionAttempts = new AtomicLong();
    private final AtomicLong provisionSuccesses = new AtomicLong();
    private final AtomicLong provisionFailures = new AtomicLong();
    private final AtomicLong routesPublished = new AtomicLong();
    private final AtomicLong containersReaped = new AtomicLong();
    private final AtomicLong bootDurationSumMillis = new AtomicLong();
    private final AtomicLong bootDurationCount = new AtomicLong();

    // Gauges
    private final AtomicInteger activeMatches = new AtomicInteger();

    private final HttpServer server;
    private final Logger log;

    public MetricsServer(int port, Logger log) throws IOException {
        this.log = log;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.createContext("/metrics", exchange -> {
            byte[] body = render().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        this.server.setExecutor(null); // default executor
    }

    public void start() {
        server.start();
        log.info("[orchestration] metrics endpoint listening on :" + server.getAddress().getPort() + "/metrics");
    }

    public void stop() {
        server.stop(0);
    }

    // ---- mutators called from OrchestrationService ----
    public void onProvisionAttempt() { provisionAttempts.incrementAndGet(); }
    public void onProvisionSuccess(long bootMillis) {
        provisionSuccesses.incrementAndGet();
        bootDurationSumMillis.addAndGet(bootMillis);
        bootDurationCount.incrementAndGet();
        activeMatches.incrementAndGet();
    }
    public void onProvisionFailure() { provisionFailures.incrementAndGet(); }
    public void onRoutePublished() { routesPublished.incrementAndGet(); }
    public void onContainersReaped(int n) {
        if (n <= 0) return;
        containersReaped.addAndGet(n);
        // Reaped containers are matches that ended; reflect that in the active gauge (floored at 0).
        activeMatches.updateAndGet(v -> Math.max(0, v - n));
    }
    public void onMatchEnded() { activeMatches.updateAndGet(v -> Math.max(0, v - 1)); }
    /** Reconciles the active-matches gauge to the ground-truth running-container count. */
    public void setActiveMatches(int n) { if (n >= 0) activeMatches.set(n); }

    private String render() {
        StringBuilder b = new StringBuilder();
        counter(b, "td_provision_attempts_total", "Match provision attempts", provisionAttempts.get());
        counter(b, "td_provision_successes_total", "Successful match provisions", provisionSuccesses.get());
        counter(b, "td_provision_failures_total", "Failed match provisions", provisionFailures.get());
        counter(b, "td_routes_published_total", "Match route messages published to Redis", routesPublished.get());
        counter(b, "td_containers_reaped_total", "Match containers reaped by the GC sweep", containersReaped.get());
        counter(b, "td_boot_duration_millis_sum", "Sum of match-server boot durations (ms)", bootDurationSumMillis.get());
        counter(b, "td_boot_duration_millis_count", "Count of measured boot durations", bootDurationCount.get());
        gauge(b, "td_active_matches", "Currently active match containers", activeMatches.get());
        return b.toString();
    }

    private void counter(StringBuilder b, String name, String help, long v) {
        b.append("# HELP ").append(name).append(' ').append(help).append('\n');
        b.append("# TYPE ").append(name).append(" counter\n");
        b.append(name).append(' ').append(v).append('\n');
    }

    private void gauge(StringBuilder b, String name, String help, long v) {
        b.append("# HELP ").append(name).append(' ').append(help).append('\n');
        b.append("# TYPE ").append(name).append(" gauge\n");
        b.append(name).append(' ').append(v).append('\n');
    }
}
