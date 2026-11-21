# nion-relay 多阶段构建：宿主机是 macOS arm64，所以镜像在 VPS 上原生构建。
#
# 构建上下文只需要 protocol + relay 两个 crate 和一个临时 workspace 清单：
#   protocol/  relay/  Cargo.toml  Dockerfile
# 部署脚本（deploy.sh）和 ghcr 镜像工作流（.github/workflows/relay-image.yml）共用这一份。
FROM rust:1-bookworm AS builder
WORKDIR /src
COPY Cargo.toml ./
COPY protocol ./protocol
COPY relay ./relay
# rusqlite 的 bundled 特性会在容器里编译 sqlite（rust 镜像自带 cc）。
RUN cargo build --release -p nion-relay

# 运行阶段只留二进制，容器里不需要编译工具链。
FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*
COPY --from=builder /src/target/release/nion-relay /usr/local/bin/nion-relay
# sqlite 落在数据卷里，容器重建成也不丢 principal、配对与待投递消息。
WORKDIR /data
EXPOSE 8790
CMD ["nion-relay"]
