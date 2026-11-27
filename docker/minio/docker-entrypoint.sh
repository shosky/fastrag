#!/bin/sh
# 与官方 minio 镜像入口一致：透传参数给 minio server（compose 里 command 即 server 启动参数）
exec /usr/bin/minio "$@"
