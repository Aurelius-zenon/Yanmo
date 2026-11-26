# yanmo-app —— Java 主服务（BFF）
#
# 构建上下文必须是“仓库根”，因为要同时拿到 yanmo-app/ 与 ui/static/：
#   docker build -f yanmo-app/Dockerfile .
# compose 里已按此配置，无需手动输入。
#
# 两阶段构建：
#   第一阶段用 maven 镜像编译出 jar（带完整 JDK 与依赖缓存）；
#   第二阶段只留 JRE + jar，最终镜像从 ~800MB 降到 ~200MB。

# ── 阶段 1：编译 ─────────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /build

# 先单独拷 pom 并预下载依赖：只要 pom 没变，这一层就命中缓存，
# 后续改 Java 代码不会重新下载整个世界。
COPY yanmo-app/pom.xml yanmo-app/pom.xml
RUN mvn -B -q -f yanmo-app/pom.xml dependency:go-offline

# 再拷源码编译。target/ 已被 .dockerignore 排除，不会把本机产物带进来。
COPY yanmo-app yanmo-app
RUN mvn -B -q -f yanmo-app/pom.xml -DskipTests package

# ── 阶段 2：运行 ─────────────────────────────────────────────────────────────
FROM eclipse-temurin:17-jre

# 健康检查要用 curl / HTTPS 探活，基础镜像不保证自带，显式装一次
RUN apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app

# 只取可执行 jar（Spring Boot 会额外生成 *.jar.original，用通配要小心顺序）
COPY --from=build /build/yanmo-app/target/yanmo-app-1.0.0-SNAPSHOT.jar /app/app.jar

# 前端静态资源：只复制 JS/CSS，不带 audio/images（那是 Python 旧站才用的，
# 拷进来会白白让镜像变大）。新增 JS 只要还是 .js 就会自动被包含。
COPY ui/static/style.css /app/ui/static/style.css
COPY ui/static/*.js /app/ui/static/

# 运行时配置全部走环境变量，镜像本身与具体数据库无关
ENV YANMO_DB_PATH=/data/study.db \
    YANMO_CACHE_DIR=/data/cache \
    YANMO_STATIC_DIR=/app/ui/static \
    AI_BASE_URL=http://ai:8090 \
    TZ=Asia/Shanghai

# 数据卷挂载点（app.db / imports / sample 都落在这里）
RUN mkdir -p /data/cache

EXPOSE 8080

# Spring Boot Actuator 未引入，直接用业务健康检查端点；它不返回敏感信息
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=6 \
    CMD ["sh", "-c", "curl -fsS http://127.0.0.1:8080/healthz >/dev/null || exit 1"]

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
