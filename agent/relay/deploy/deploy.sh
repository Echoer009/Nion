#!/usr/bin/env bash
# 把 relay 源码同步到 VPS，在那边原生构建并重启容器，最后验证线上健康检查。
#
# 首次部署时先手工准备（一次性的）：
#   ssh <host> "mkdir -p /root/nion-relay/data && chmod 700 /root/nion-relay"
#   ssh <host> "cp /root/nion-relay/.env.example /root/nion-relay/.env && chmod 600 /root/nion-relay/.env"
#   # 再按需填 NION_RELAY_AUTH_PUBKEY（不填就没有登录与 Team）
set -euo pipefail

HOST="${NION_RELAY_HOST:-echonion}"
DEST="${NION_RELAY_DEST:-/root/nion-relay}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
BASE_URL="${NION_RELAY_BASE_URL:-https://echonion.org/agent}"

ssh "$HOST" "mkdir -p '$DEST/build' '$DEST/data' && chmod 700 '$DEST'"

# 只同步这两个 crate；--delete 让 VPS 上的旧文件不残留。
rsync -az --delete --exclude target "$ROOT/agent/protocol/" "$HOST:$DEST/build/protocol/"
rsync -az --delete --exclude target "$ROOT/agent/relay/" "$HOST:$DEST/build/relay/"
scp -q "$HERE/Cargo.toml" "$HERE/Dockerfile" "$HERE/.dockerignore" "$HOST:$DEST/build/"
scp -q "$HERE/compose.yaml" "$HERE/.env.example" "$HOST:$DEST/"

ssh "$HOST" "cd '$DEST' && docker compose up -d --build"

echo "等待健康检查：$BASE_URL/v2/health"
for _ in $(seq 1 30); do
    if curl -fsS "$BASE_URL/v2/health" >/dev/null 2>&1; then
        curl -fsS "$BASE_URL/v2/health"
        echo
        exit 0
    fi
    sleep 2
done
echo "健康检查失败，查看日志：ssh $HOST 'docker logs --tail 50 nion-relay'" >&2
exit 1
