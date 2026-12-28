# syntax=docker/dockerfile:1.7

# Stage 1: Reproducible frontend build matching frontend/package.json engines.node
FROM node:24.15.0-alpine AS frontend-build
WORKDIR /src/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/index.html frontend/tsconfig.json frontend/tsconfig.app.json frontend/tsconfig.node.json frontend/vite.config.ts ./
COPY frontend/src ./src
RUN npm run build

# Stage 2: Single-origin Spring Boot fat JAR packaging (-Pweb embeds /src/frontend/dist into static/)
FROM eclipse-temurin:21-jdk-alpine AS backend-build
WORKDIR /src/backend
COPY backend/.mvn ./.mvn
COPY backend/mvnw backend/pom.xml ./
RUN chmod +x ./mvnw && ./mvnw -B -Pweb -DskipTests dependency:go-offline
COPY --from=frontend-build /src/frontend/dist /src/frontend/dist
COPY backend/src ./src
RUN ./mvnw -B -Pweb -DskipTests package \
    && test -f /src/backend/target/workbench.jar

# Stage 3: Minimal non-root JRE runtime (compatible with read-only rootfs)
FROM eclipse-temurin:21-jre-alpine AS runtime
ARG APP_VERSION=0.1.0-SNAPSHOT
ARG VCS_REF=unknown
ARG BUILD_DATE=unknown

LABEL org.opencontainers.image.title="ecommerce-ai-workbench" \
      org.opencontainers.image.description="AI Operations Workbench for cross-border e-commerce teams" \
      org.opencontainers.image.source="https://github.com/tanghui-sydk007/ecommerce-ai-workbench" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.created="${BUILD_DATE}"

# Let WORKDIR create /app as root. Alpine adduser would make it a user-owned home.
RUN addgroup -g 10001 -S workbench \
    && adduser -u 10001 -S -G workbench -H -h /app -s /sbin/nologin workbench

WORKDIR /app
# Root-owned read-only directory and JAR so UID 10001 cannot chmod or modify code even without read_only rootfs.
COPY --from=backend-build --chown=0:0 /src/backend/target/workbench.jar /app/workbench.jar
RUN chmod 0555 /app && chmod 0444 /app/workbench.jar \
    && test "$(stat -c '%u:%g:%a' /app)" = 0:0:555 \
    && test "$(stat -c '%u:%g:%a' /app/workbench.jar)" = 0:0:444

# Default runtime remains strictly fail-closed (workbench.auth.mode is intentionally unset).
# Container listens on 0.0.0.0 inside its isolated network namespace; host binding is controlled by compose/orchestrator.
ENV SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=18080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -Djava.io.tmpdir=/tmp"

EXPOSE 18080
USER 10001:10001

HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 \
    CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health/liveness" | grep -q '"UP"' || exit 1

ENTRYPOINT ["java", "-jar", "/app/workbench.jar"]
