# syntax=docker/dockerfile:1
#
# Tower Defense — standalone ephemeral match-server image (Phase 2).
#
# A single container == a single match. PaperMC boots, the Tower_Defense plugin builds the match
# world from the GAME_WORLD_TEMPLATES you bind-mount in (maps are NOT baked into the image — edit
# them on the host and drop them in anytime), and when the match reaches the ENDED lifecycle the
# entrypoint watchdog stops the server, so the container exits and the orchestrator can reap it.
#
#   build:  docker build -f docker/match-server/Dockerfile -t td-match:latest .
#           (the build context MUST be the repo root, not this folder)
#   run:    docker run --rm -p 25565:25565 \
#             -v /abs/path/GAME_WORLD_TEMPLATES:/opt/td-server/GAME_WORLD_TEMPLATES:ro \
#             td-match:latest
#
# NOTE on versions: the plugin targets Java 25 and Paper api-version 26.4.1
# (see pom.xml / plugin.yml) — NOT the Java 21 the original refactor note assumed.
# Both are overridable build args below.

ARG JAVA_VERSION=25
# Temurin only publishes -jre tags for LTS releases. 25 is non-LTS, so the runtime
# defaults to the JDK image. Override with --build-arg RUNTIME_IMAGE=eclipse-temurin:25-jre
# if/when a JRE image is available, or pin to an LTS for a smaller image.
ARG RUNTIME_IMAGE=eclipse-temurin:25-jdk
ARG PAPER_VERSION=26.4.1

# ---- Stage 1: compile the plugin -------------------------------------------
FROM maven:3-eclipse-temurin-${JAVA_VERSION} AS build
WORKDIR /build
# Resolve dependencies on their own layer so source edits don't re-download Paper.
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline || true
COPY src ./src
RUN mvn -B -q clean package
# finalName is timestamped (tower-defense-<ts>.jar); normalise to a stable name.
RUN cp "$(ls -t target/tower-defense-*.jar | head -n1)" /tower-defense.jar

# ---- Stage 2: runtime ------------------------------------------------------
FROM ${RUNTIME_IMAGE} AS runtime
ARG PAPER_VERSION

ENV SERVER_DIR=/opt/td-server \
    CONSOLE_FIFO=/tmp/td-console \
    JVM_OPTS="-Xms1G -Xmx2G" \
    MATCH_END_GRACE_SECONDS=15

RUN apt-get update \
 && apt-get install -y --no-install-recommends bash curl jq ca-certificates docker.io \
 && rm -rf /var/lib/apt/lists/*

WORKDIR ${SERVER_DIR}

# Fetch the latest PaperMC build (STABLE if one exists, else the newest) for ${PAPER_VERSION} at build time so the image
# always pins a real jar. Uses the v3 "fill" API (the old v2 api.papermc.io endpoint has
# been sunset); the build list is newest-first and each build carries a direct download URL.
# Override the version with --build-arg PAPER_VERSION=<ver>.
RUN set -eux; \
    api="https://fill.papermc.io/v3/projects/paper/versions/${PAPER_VERSION}/builds"; \
    url="$(curl -fsSL -H 'User-Agent: td-match-server' "${api}" \
            | jq -r '([.[] | select(.channel=="STABLE")][0] // .[0]).downloads."server:default".url')"; \
    test -n "${url}" && test "${url}" != "null"; \
    curl -fsSL -o "${SERVER_DIR}/paper.jar" "${url}"; \
    echo "eula=true" > "${SERVER_DIR}/eula.txt"

# Server config tuned for one ephemeral match behind a Velocity proxy.
COPY docker/match-server/server.properties ${SERVER_DIR}/server.properties
# Bake the mob upgrades CSV into the server root where the plugin looks for it.
COPY docker/match-server/mob_upgrades_polymorphic.csv ${SERVER_DIR}/mob_upgrades_polymorphic.csv

# Inject the compiled plugin.
COPY --from=build /tower-defense.jar ${SERVER_DIR}/plugins/Tower_Defense.jar

# Bake the tower NBT structures into the image so match-server containers can build towers.
COPY docker/match-server/plugin-data/structures ${SERVER_DIR}/plugins/Tower_Defense/structures

# Helper scripts (maps are bind-mounted at runtime, not bundled into the image).
COPY docker/match-server/match-watchdog.sh /opt/td/match-watchdog.sh
COPY docker/match-server/entrypoint.sh /opt/td/entrypoint.sh
RUN chmod +x /opt/td/entrypoint.sh

# Map templates are supplied by a read-only bind mount so they can be edited and dropped in without
# rebuilding. Declaring the mount point documents the contract (and gives an empty dir if unmounted).
VOLUME ["/opt/td-server/GAME_WORLD_TEMPLATES"]

EXPOSE 25565
ENTRYPOINT ["/opt/td/entrypoint.sh"]
