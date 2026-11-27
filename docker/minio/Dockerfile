# MinIO 社区版镜像（本地重建）
# 背景：MinIO 于 2025 年下线了 Docker Hub 的 minio/minio 镜像与 dl.min.io 的社区二进制（410 Gone），
# compose 中 image: minio/minio:latest 无法再从远端拉取。
# 本镜像从 bitnamilegacy/minio:2025.7.23-debian-12-r5（Bitnami 冻结前最后的社区版）提取 minio 二进制，
# 装进 alpine 并补上 compose 健康检查所需的 curl，行为与官方镜像一致。
# 构建方式：docker build -t minio/minio:latest .
FROM alpine:3.20

# apk 走清华镜像（构建环境直连 alpine 官方 CDN 不可靠）
RUN sed -i 's#https\?://dl-cdn.alpinelinux.org#https://mirrors.tuna.tsinghua.edu.cn#g' /etc/apk/repositories \
    && apk add --no-cache curl

COPY minio /usr/bin/minio
RUN chmod +x /usr/bin/minio

COPY docker-entrypoint.sh /usr/bin/docker-entrypoint.sh
RUN chmod +x /usr/bin/docker-entrypoint.sh

EXPOSE 9000 9001
VOLUME ["/data"]

ENTRYPOINT ["/usr/bin/docker-entrypoint.sh"]
CMD ["server", "/data"]
