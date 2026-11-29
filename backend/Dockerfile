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
# A cold cache (for example right after the repository changed owner) downloads
# everything at once, so retry with backoff instead of failing the required
# Docker Build check on a transient rate limit.
RUN set -eu; \
    attempt=1; \
    until mvn -B -q -DskipTests dependency:go-offline; do \
      if [ "$attempt" -ge 5 ]; then \
        echo "dependency:go-offline failed after $attempt attempts" >&2; \
        exit 1; \
      fi; \
      attempt=$((attempt + 1)); \
      sleep $((attempt * 10)); \
    done
COPY backend/common/src common/src
COPY backend/identity/src identity/src
RUN set -eu; \
    attempt=1; \
    until mvn -B -q -DskipTests -Dproto.root=/app/contracts/proto package; do \
      if [ "$attempt" -ge 5 ]; then \
        echo "package failed after $attempt attempts" >&2; \
        exit 1; \
      fi; \
      attempt=$((attempt + 1)); \
      sleep $((attempt * 10)); \
    done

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
