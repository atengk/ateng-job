# ==============================================================================
# ateng-job-server 多架构生产镜像 (linux/amd64 + linux/arm64)
# 构建命令（先执行 ./mvnw -B -Pbuild-ui -pl ateng-job-ui,ateng-job-server -am package -DskipTests）:
#   docker build -f deploy/docker/Dockerfile -t ghcr.io/atengk/ateng-job-server:0.2.0-SNAPSHOT .
# ==============================================================================
FROM eclipse-temurin:21-jre-alpine

LABEL org.opencontainers.image.title="ateng-job-server" \
      org.opencontainers.image.description="AtengJob 现代 Java 任务调度平台独立服务端（共享库多副本壳）" \
      org.opencontainers.image.source="https://github.com/atengk/ateng-job" \
      org.opencontainers.image.licenses="Apache-2.0"

# 创建非 root 运行用户与外置 JDBC 驱动挂载目录（按需挂载 MySQL/MariaDB/达梦/人大金仓/Oracle 驱动）
RUN addgroup -g 10001 -S atengjob \
    && adduser -u 10001 -S -G atengjob -H -s /sbin/nologin atengjob \
    && mkdir -p /app /app/drivers /tmp \
    && chown -R atengjob:atengjob /app

WORKDIR /app

COPY --chown=atengjob:atengjob ateng-job-server/target/ateng-job-server-*.jar /app/ateng-job-server.jar

ENV SERVER_PORT=8080 \
    LOADER_PATH=/app/drivers \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

USER 10001:10001

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
  CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health/readiness" >/dev/null || exit 1

# 使用 exec 确保 JVM 成为 PID 1，直接接收 SIGTERM 并触发优雅停机排空
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -Dloader.path=${LOADER_PATH} -jar /app/ateng-job-server.jar"]
