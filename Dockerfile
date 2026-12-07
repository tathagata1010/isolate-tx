# syntax=docker/dockerfile:1.7
# Isolate server: safe shared state for AI agents, over HTTP and MCP.
#   docker build -t isolate .
#   docker run -p 7070:7070 -v isolate-data:/data isolate

FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /src
COPY pom.xml .
COPY isolate-core isolate-core
COPY isolate-jdbc isolate-jdbc
COPY isolate-server isolate-server
COPY isolate-cli isolate-cli
COPY isolate-bench isolate-bench
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -pl isolate-server -am package -DskipTests

FROM eclipse-temurin:21-jre-alpine
LABEL org.opencontainers.image.title="isolate" \
      org.opencontainers.image.description="Transactions for AI agents: stop concurrent agents from overwriting each other" \
      org.opencontainers.image.source="https://github.com/tathagata1010/isolate-tx" \
      org.opencontainers.image.licenses="MIT"
RUN addgroup -S -g 10001 isolate && adduser -S -u 10001 -G isolate isolate && mkdir /data && chown isolate:isolate /data
COPY --from=build /src/isolate-server/target/isolate-server.jar /app/isolate-server.jar
USER isolate
ENV ISOLATE_DATA_DIR=/data ISOLATE_PORT=7070 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
VOLUME /data
EXPOSE 7070
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s \
  CMD wget -qO- http://127.0.0.1:7070/healthz >/dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/isolate-server.jar"]
