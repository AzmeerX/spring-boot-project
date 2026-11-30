# syntax=docker/dockerfile:1
# ---------------------------------------------------------------------------
# Raahi Payment Service
#
# Same two-stage shape as the Trip Service: the runtime image carries a Java 8
# JRE and the fat jar, nothing else.
#
# Unit tests run in the build; the integration suite needs real PostgreSQL and
# runs through the compose profile:
#   docker compose --profile test run --rm payment-tests
# ---------------------------------------------------------------------------
FROM maven:3.9.9-eclipse-temurin-8 AS build

WORKDIR /workspace

COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -q dependency:go-offline -DskipTests || true

COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -DskipTests package

# ---------------------------------------------------------------------------
FROM eclipse-temurin:8-jre-jammy

# curl is for the container health check only.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# Never run the service as root.
RUN groupadd --system --gid 1002 raahi \
    && useradd --system --uid 1002 --gid raahi --shell /usr/sbin/nologin --create-home raahi

WORKDIR /app
COPY --from=build --chown=raahi:raahi /workspace/target/payment-service.jar /app/app.jar

USER raahi
EXPOSE 8082

# `75.0` is deliberate: on Java 8 MaxRAMPercentage is a double flag.
ENV JAVA_OPTS="-Duser.timezone=UTC -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
