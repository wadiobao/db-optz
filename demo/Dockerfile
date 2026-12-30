# syntax=docker/dockerfile:1.7

# ---- Stage 1: Install local db-optz modules & build Spring Boot layered demo JAR ----
FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /workspace

# Copy root & library POMs first for layer caching
COPY pom.xml ./
COPY testkit/pom.xml testkit/pom.xml
COPY kernel/pom.xml kernel/pom.xml
COPY sql-core/pom.xml sql-core/pom.xml
COPY micrometer/pom.xml micrometer/pom.xml
COPY jdbc-proxy/pom.xml jdbc-proxy/pom.xml
COPY dialects/postgres/pom.xml dialects/postgres/pom.xml
COPY packs/fintech/pom.xml packs/fintech/pom.xml
COPY packs/saas/pom.xml packs/saas/pom.xml
COPY packs/ai-sandbox/pom.xml packs/ai-sandbox/pom.xml
COPY nosql/mongo/pom.xml nosql/mongo/pom.xml
COPY spring-boot-starter/pom.xml spring-boot-starter/pom.xml
COPY junit/pom.xml junit/pom.xml

# Copy library sources and install locally into BuildKit cache
COPY kernel/src kernel/src
COPY sql-core/src sql-core/src
COPY micrometer/src micrometer/src
COPY jdbc-proxy/src jdbc-proxy/src
COPY dialects/postgres/src dialects/postgres/src
COPY packs/fintech/src packs/fintech/src
COPY packs/saas/src packs/saas/src
COPY packs/ai-sandbox/src packs/ai-sandbox/src
COPY nosql/mongo/src nosql/mongo/src
COPY spring-boot-starter/src spring-boot-starter/src

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -Dmaven.test.skip=true -pl kernel,sql-core,micrometer,jdbc-proxy,dialects/postgres,packs/fintech,packs/saas,packs/ai-sandbox,nosql/mongo,spring-boot-starter -am install

# Build demo application against the freshly installed db-optz modules
WORKDIR /workspace/demo
COPY demo/pom.xml ./pom.xml
COPY demo/src ./src

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests package && \
    java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

# ---- Stage 2: Build minimal custom JRE via jlink ----
FROM maven:3.9-eclipse-temurin-17-alpine AS jre-builder
RUN jlink \
    --add-modules java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.crypto.ec,jdk.management,jdk.unsupported \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    --compress=2 \
    --output /javaruntime

# ---- Stage 3: Ultra-slim non-root Alpine runtime ----
FROM alpine:3.20 AS runtime
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"

RUN apk add --no-cache libstdc++ tzdata && \
    addgroup -g 1001 -S app && \
    adduser -u 1001 -S app -G app

COPY --from=jre-builder /javaruntime ${JAVA_HOME}

WORKDIR /app
COPY --from=builder --chown=app:app /workspace/demo/extracted/dependencies/ ./
COPY --from=builder --chown=app:app /workspace/demo/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=app:app /workspace/demo/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=app:app /workspace/demo/extracted/application/ ./

USER app
EXPOSE 8080

HEALTHCHECK --interval=5s --timeout=3s --start-period=15s --retries=15 \
  CMD wget -qO- http://127.0.0.1:8080/actuator/health | grep -q UP || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+UseSerialGC", "-Djava.security.egd=file:/dev/./urandom", "org.springframework.boot.loader.launch.JarLauncher"]
