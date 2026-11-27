# ============================================================================
# Git 仓库接入体检 · 容器镜像
#
# 两阶段构建：Maven 打 jar → JRE 只带运行时。最终镜像不含源码与 Maven，
# 体积约 250MB（eclipse-temurin:17-jre 基础镜像占大头）。
#
# 构建：docker build -t repo-check .
# 运行：docker run --rm -p 18989:18989 repo-check
#       浏览器打开 http://localhost:18989/api/
#
# 报告落盘在容器内 /app/data，需要留存就挂卷：
#       docker run --rm -p 18989:18989 -v repocheck-data:/app/data repo-check
# ============================================================================

# ---------- 阶段一：构建 ----------
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

# 先只拷 POM 并预取依赖：源码改动不会让这一层缓存失效，
# 反复构建时省掉整轮依赖下载（离线/弱网环境差别很大）。
COPY pom.xml ./
COPY ai-assistant-app/pom.xml ai-assistant-app/
RUN mvn -B -q -pl ai-assistant-app dependency:go-offline

COPY ai-assistant-app/src ai-assistant-app/src
RUN mvn -B -q -pl ai-assistant-app package -DskipTests

# ---------- 阶段二：运行 ----------
FROM eclipse-temurin:17-jre
WORKDIR /app

# curl 只为 HEALTHCHECK 存在。eclipse-temurin 的 JRE 镜像是最小化 Ubuntu，
# 默认没有 curl；不装的话健康检查会一直报 unhealthy，排查起来很费时间。
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# 不用 root 跑应用：容器被拿下时，写权限就是横向移动的第一步
RUN useradd --system --create-home --shell /usr/sbin/nologin appuser \
    && mkdir -p /app/data \
    && chown -R appuser:appuser /app
USER appuser

COPY --from=build --chown=appuser:appuser /src/ai-assistant-app/target/ai-assistant-app-1.0.0.jar /app/app.jar

ENV TZ=Asia/Shanghai \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -Dfile.encoding=UTF-8"

EXPOSE 18989

# 健康检查用页面本身：它由同一进程提供，能拿到 200 就说明 Web 层已就绪
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD ["sh", "-c", "curl -fsS http://127.0.0.1:18989/api/ >/dev/null || exit 1"]

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
