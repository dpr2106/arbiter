# syntax=docker/dockerfile:1

FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace

COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN chmod +x mvnw && ./mvnw dependency:go-offline -B

COPY src src
RUN ./mvnw package -DskipTests -B \
    && find target -maxdepth 1 -name 'arbiter-*.jar' ! -name '*.original' -exec cp {} /workspace/arbiter.jar \;

FROM eclipse-temurin:25-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends git curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system arbiter \
    && useradd --system --gid arbiter --create-home arbiter

WORKDIR /app
RUN mkdir -p /app/.arbiter/worktrees \
    && chown -R arbiter:arbiter /app

COPY --from=build --chown=arbiter:arbiter /workspace/arbiter.jar /app/arbiter.jar

USER arbiter
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/api/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/arbiter.jar"]
