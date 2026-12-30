package com.pauljang.towerDefense.orchestration;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Provisions a match by running one ephemeral container of the {@code docker/match-server} image,
 * waiting until its PaperMC server actually accepts connections, then handing back the published
 * host port. Talks to the local Docker daemon through the {@code docker} CLI (via
 * {@link ProcessBuilder}) so the plugin pulls in no Docker-Java/HTTP dependency.
 *
 * <p>Map templates are bind-mounted read-only from {@code mapsDir} on the host, so they can be
 * edited and dropped in without rebuilding the image. A Velocity forwarding secret, if supplied, is
 * passed as an env var the container's entrypoint turns into modern-forwarding config.
 *
 * <p><b>Containers publish no host ports.</b> They are reachable only by container name on the
 * shared {@code td-net} bridge. See {@link #buildRunCommand} for why that matters.
 */
public final class DockerMatchProvisioner implements MatchProvisioner {

    /** docker run/port/rm are quick; the long wait is the readiness poll, bounded separately. */
    private static final int CLI_TIMEOUT_SECONDS = 30;
    /** Where the container's plugin reads map templates from (server world container). */
    private static final String TEMPLATES_PATH = "/opt/td-server/GAME_WORLD_TEMPLATES";

    private final String image;
    private final String mapsDir;          // host dir bind-mounted read-only as the map templates
    private final String velocitySecret;   // null/blank => no proxy forwarding
    private final long readinessTimeoutSeconds;
    private final Logger log;

    public DockerMatchProvisioner(String image, String mapsDir, String velocitySecret,
                                  long readinessTimeoutSeconds, Logger log) {
        this.image = image;
        this.mapsDir = mapsDir;
        this.velocitySecret = velocitySecret;
        this.readinessTimeoutSeconds = readinessTimeoutSeconds;
        this.log = log;
    }

    /**
     * Match ids must be safe to use verbatim as a Docker container name, a label value, and an env
     * var, because all three have to agree: the container name is how the proxy reaches the match,
     * the label is how the reaper and Prometheus find it, and TD_MATCH_ID is what the container
     * reports back in its lifecycle sentinel. Sanitising each site separately would let them drift
     * apart, so the id is validated once here and then used as-is everywhere.
     *
     * <p>Today ids are always server-generated UUID prefixes, so this never trips. It is a guard
     * against a future caller passing something user-influenced -- note that ProcessBuilder already
     * rules out shell injection (no shell is involved), so this is about correctness and about
     * values that could be read as docker flags, not about escaping.
     */
    private static final java.util.regex.Pattern SAFE_MATCH_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,62}");

    @Override
    public MatchInstance provision(MatchRequest request) throws ProvisionException {
        if (request.matchId() == null || !SAFE_MATCH_ID.matcher(request.matchId()).matches()) {
            throw new ProvisionException("refusing to provision: unsafe match id '" + request.matchId()
                    + "' (must match " + SAFE_MATCH_ID.pattern() + ")");
        }
        String containerName = "td-match-" + request.matchId();
        String containerId = runDocker(buildRunCommand(request, containerName), "start container").trim();
        if (containerId.isEmpty()) {
            throw new ProvisionException("docker run returned no container id for " + containerName);
        }
        // Everything after the container starts must reap it on failure so we never orphan a container.
        try {
            // All containers share td-net, so reach the match by its container name on the
            // internal port (27565). The published host port isn't reachable via 127.0.0.1
            // from inside another container.
            String host = containerName;
            int port = 25565;
            awaitReachable(host, port);
            log.info("[orchestration] match " + request.matchId() + " -> container " + containerId
                    + " reachable on " + host + ":" + port);
            return new MatchInstance(request.matchId(), containerId, host, port);
        } catch (ProvisionException e) {
            safeRemove(containerId);
            throw e;
        }
    }

    private List<String> buildRunCommand(MatchRequest request, String containerName) {
        // SECURITY: no -P / -p here, deliberately. Match servers run online-mode=false and delegate
        // authentication entirely to the proxy, so a client that can open a TCP connection straight to
        // one can present any username/UUID it likes. Publishing the container's 25565 to a random
        // host port would expose exactly that path, bypassing Velocity. Nothing needs it either: the
        // lobby readiness-probes and the proxy connects by CONTAINER NAME over the shared td-net
        // bridge, never via the host. The only port reachable from outside is the proxy's own 25565.
        List<String> cmd = new ArrayList<>(List.of(
                "docker", "run", "-d",
                "--name", containerName,
                "--label", "td.matchId=" + request.matchId(),
                "--network", "td-net"));
        // Maps are bind-mounted read-only so they can be edited on the host without rebuilding.
        if (mapsDir != null && !mapsDir.isBlank()) {
            cmd.add("-v");
            cmd.add(new File(mapsDir).getAbsolutePath() + ":" + TEMPLATES_PATH + ":ro");
        }
        cmd.add("-e"); cmd.add("TD_MATCH_ID=" + request.matchId());
        cmd.add("-e"); cmd.add("TD_MAP_ID=" + request.mapId());
        cmd.add("-e"); cmd.add("TD_MATCH_MODE=" + request.mode());
        // The routed roster (comma-separated UUIDs), so the match server can pre-assign teams and wait
        // for everyone to arrive before starting rather than activating on the first join.
        if (!request.players().isEmpty()) {
            List<String> ids = new ArrayList<>();
            for (var player : request.players()) ids.add(player.toString());
            cmd.add("-e"); cmd.add("TD_PLAYER_UUIDS=" + String.join(",", ids));
        }
        if (velocitySecret != null && !velocitySecret.isBlank()) {
            cmd.add("-e"); cmd.add("TD_VELOCITY_SECRET=" + velocitySecret);
        }
        cmd.add(image);
        return cmd;
    }

    @Override
    public void shutdown(MatchInstance instance) {
        if (instance.containerId() == null || instance.containerId().isBlank()) return;
        safeRemove(instance.containerId());
    }

    /** Counts currently-running match containers (those carrying our td.matchId label). -1 on error. */
    public int countRunning() {
        try {
            String out = runDocker(java.util.List.of(
                    "docker", "ps", "-q", "--filter", "label=td.matchId"), "count match containers");
            int n = 0;
            for (String id : out.split("\\s+")) if (!id.isBlank()) n++;
            return n;
        } catch (ProvisionException e) {
            log.warning("[orchestration] could not count running containers: " + e.getMessage());
            return -1;
        }
    }

    /**
     * Garbage-collects orphaned match containers: any container carrying our td.matchId label that has
     * been running longer than maxAgeSeconds is force-removed. A healthy match either finishes (its
     * in-container watchdog stops it on the ENDED sentinel) or is short-lived, so a long-running
     * container is one that never got players or was abandoned mid-game. Returns the number reaped.
     */
    public int reapStale(long maxAgeSeconds) {
        int reaped = 0;
        try {
            String out = runDocker(java.util.List.of(
                    "docker", "ps", "-q", "--filter", "label=td.matchId"), "list match containers");
            for (String id : out.split("\\s+")) {
                if (id.isBlank()) continue;
                try {
                    String started = runDocker(java.util.List.of(
                            "docker", "inspect", "-f", "{{.State.StartedAt}}", id), "inspect container").trim();
                    java.time.Instant t0 = java.time.Instant.parse(started);
                    long ageSeconds = java.time.Duration.between(t0, java.time.Instant.now()).getSeconds();
                    if (ageSeconds >= maxAgeSeconds) {
                        runDocker(java.util.List.of("docker", "rm", "-f", id), "reap stale container");
                        log.info("[orchestration] reaped stale match container " + id
                                + " (age " + ageSeconds + "s >= " + maxAgeSeconds + "s)");
                        reaped++;
                    }
                } catch (RuntimeException e) {
                    log.warning("[orchestration] could not evaluate container " + id + " for reaping: " + e.getMessage());
                }
            }
        } catch (ProvisionException e) {
            log.warning("[orchestration] reap sweep failed to list containers: " + e.getMessage());
        }
        return reaped;
    }

    /** Polls the match server's port until it accepts a connection, so the proxy never routes too early. */
    private void awaitReachable(String host, int port) throws ProvisionException {
        long deadline = System.nanoTime() + readinessTimeoutSeconds * 1_000_000_000L;
        IOException last = null;
        while (System.nanoTime() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 2000);
                return; // accepting connections
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new ProvisionException("interrupted while waiting for the match server", ie);
                }
            }
        }
        throw new ProvisionException("match server did not accept connections on " + host + ":" + port
                + " within " + readinessTimeoutSeconds + "s" + (last != null ? " (" + last.getMessage() + ")" : ""));
    }

    private void safeRemove(String containerId) {
        try {
            runDocker(List.of("docker", "rm", "-f", containerId), "remove container");
        } catch (ProvisionException e) {
            log.warning("[orchestration] failed to remove container " + containerId + ": " + e.getMessage());
        }
    }

    /** Runs a docker command, returning its combined stdout/stderr; throws on non-zero exit or timeout. */
    private String runDocker(List<String> command, String what) throws ProvisionException {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            if (!p.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new ProvisionException("docker timed out trying to " + what);
            }
            if (p.exitValue() != 0) {
                throw new ProvisionException("docker failed to " + what
                        + " (exit " + p.exitValue() + "): " + out.toString().trim());
            }
            return out.toString();
        } catch (IOException e) {
            throw new ProvisionException("could not exec docker to " + what + " (is the daemon reachable?)", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProvisionException("interrupted while trying to " + what, e);
        }
    }

}
