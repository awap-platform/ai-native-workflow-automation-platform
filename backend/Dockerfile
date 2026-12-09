# Build stage
FROM maven:3.10-eclipse-temurin-25 AS build
WORKDIR /app
COPY backend/pom.xml pom.xml
COPY backend/checkstyle.xml checkstyle.xml
COPY backend/common/pom.xml common/pom.xml
COPY backend/identity/pom.xml identity/pom.xml
# Issue #291: the shared protobuf contract lives outside the Maven module tree.
COPY contracts/proto contracts/proto
# Maven Central answers HTTP 429 to bursts of requests from shared CI egress IPs.
# Issue 539: the retry policy lives in one wrapper (scripts/maven-retry.sh) that
# CI uses too, and the BuildKit cache mount keeps a warm ~/.m2 across builds so a
# cold cache does not download everything at once again.
COPY scripts/maven-retry.sh /usr/local/bin/maven-retry
RUN chmod 0555 /usr/local/bin/maven-retry
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    maven-retry --attempts 6 --budget 900 -- mvn -B -q -DskipTests dependency:go-offline
COPY backend/common/src common/src
COPY backend/identity/src identity/src
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    maven-retry --attempts 6 --budget 1800 -- mvn -B -q -DskipTests -Dproto.root=/app/contracts/proto package

# Runtime stage. Issue #407: run as UID 10001 (the Kubernetes securityContext in #406 pins this),
# size the JVM from the container limit, and ship an image healthcheck for Compose/Swarm. The image
# intentionally installs nothing: the healthcheck uses bash's /dev/tcp instead of curl.
FROM eclipse-temurin:25-jre
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --create-home --home-dir /app app
WORKDIR /app
COPY --from=build --chown=app:app /app/identity/target/awap-identity-0.0.1-SNAPSHOT.jar app.jar
COPY --chown=app:app backend/healthcheck.sh healthcheck.sh
RUN chmod 0555 /app/healthcheck.sh
# 75% of the limit leaves room for metaspace, thread stacks and the MinIO/HTTP clients; 40%
# initial avoids repeated heap growth. ExitOnOutOfMemoryError turns a silent SIGKILL into a
# restartable, logged failure, and the heap dump goes to the writable /tmp mount.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:InitialRAMPercentage=40 -XX:+ExitOnOutOfMemoryError -XX:+UseContainerSupport -XX:HeapDumpPath=/tmp/heapdump.hprof"
USER 10001
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=3 CMD ["/app/healthcheck.sh"]
ENTRYPOINT ["java", "-jar", "app.jar"]
