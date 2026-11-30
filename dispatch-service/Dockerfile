# syntax=docker/dockerfile:1
# ---------------------------------------------------------------------------
# Raahi Dispatch Service
#
# Same shape as the Trip Service image: Maven builds, a Java 8 JRE runs, and the
# runtime image contains no compiler and no sources.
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

# curl only for the container health probe.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

RUN groupadd --system --gid 1001 raahi \
    && useradd --system --uid 1001 --gid raahi --shell /usr/sbin/nologin --create-home raahi

WORKDIR /app
COPY --from=build --chown=raahi:raahi /workspace/target/dispatch-service.jar /app/app.jar

USER raahi
EXPOSE 8081

# Java 8: MaxRAMPercentage is a double flag, so the value must carry `.0`.
ENV JAVA_OPTS="-Duser.timezone=UTC -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
