# 契舟 SpecFerry 服务端镜像（docs/04 §4.1）。
#
# 运行镜像只带 JRE 17、应用与健康探针。先在仓库根目录构建应用，再以仓库根目录为上下文构建镜像：
#   ./gradlew :apps:server:bootJar
#   docker build -f deploy/Dockerfile -t specferry/server:0.1.0-SNAPSHOT .
#
# 生产环境应把基础镜像固定为经验证的 digest（docs/04 §4.1）。

FROM eclipse-temurin:17-jre-alpine

ARG VERSION=0.1.0-SNAPSHOT

# 预置非 root UID，对 /data 有写权限；临时大文件走 /data/tmp
RUN addgroup -S -g 10001 specferry \
    && adduser -S -D -u 10001 -G specferry specferry \
    && mkdir -p /opt/specferry/app /opt/specferry/bin /data/blobs /data/releases /data/tmp \
    && chown -R specferry:specferry /data /opt/specferry

COPY --chown=specferry:specferry apps/server/build/libs/specferry-apps-server-${VERSION}.jar /opt/specferry/app/server.jar
COPY --chmod=0555 deploy/bin/healthcheck deploy/bin/admin /opt/specferry/bin/

# 容器内需监听全部接口，宿主机回环映射由 Compose 的 ports 完成
ENV SPECFERRY_BIND_ADDRESS=0.0.0.0 \
    SPECFERRY_DATA_DIR=/data

USER specferry
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/opt/specferry/app/server.jar"]
