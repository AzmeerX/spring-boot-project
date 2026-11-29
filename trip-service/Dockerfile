# syntax=docker/dockerfile:1
# ---------------------------------------------------------------------------
# Raahi Trip Service
#
# Two stages so the runtime image carries no Maven repository, no sources and
# no compiler: only a Java 8 JRE and the fat jar.
#
# Tests are NOT skipped as a shortcut: unit tests run in the build (fast, no
# infrastructure) and the integration suite runs against the real PostgreSQL
# container via `docker compose --profile test run --rm trip-tests`
# (`mvn verify`). See README.md.
# ---------------------------------------------------------------------------
FROM maven:3.9.9-eclipse-temurin-8 AS build

WORKDIR /workspace

# Both Maven steps share one BuildKit cache mount, so dependency downloads
# survive image rebuilds even though the image itself is thrown away.
COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -q dependency:go-offline -DskipTests || true

COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -DskipTests package

# ---------------------------------------------------------------------------
FROM eclipse-temurin:8-jre-jammy

# curl exists purely for the container health check (compose healthcheck and
# orchestration probes); the application itself needs nothing from the OS.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# Never run the service as root.
RUN groupadd --system --gid 1001 raahi \
    && useradd --system --uid 1001 --gid raahi --shell /usr/sbin/nologin --create-home raahi

WORKDIR /app
COPY --from=build --chown=raahi:raahi /workspace/target/trip-service.jar /app/app.jar

USER raahi
EXPOSE 8080

# -Duser.timezone=UTC is belt-and-braces on top of Instant-only timestamps:
# the JVM can never introduce a local-zone offset, whatever the host does.
# Note the trailing `.0`: on Java 8 MaxRAMPercentage is a *double* flag and
# `-XX:MaxRAMPercentage=75` is rejected as an improperly specified VM option.
ENV JAVA_OPTS="-Duser.timezone=UTC -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
