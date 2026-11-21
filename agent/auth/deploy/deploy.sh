#!/usr/bin/env bash
# 把 nion-auth 同步到 VPS 构建并重启，最后检查健康。
#
# 首次部署前（一次性）：
#   ssh <host> "mkdir -p /root/nion-auth && chmod 700 /root/nion-auth"
#   按 deploy/.env.example 写好 /root/nion-auth/.env（chmod 600）
#   停掉旧的 music-register 容器：ssh <host> "docker rm -f music-register"
#   Caddyfile 加上 /auth/*、/pc、/pc/*、/t/*、/.well-known/assetlinks.json 指向 nion-auth:8000（不剥前缀）
set -euo pipefail

HOST="${NION_AUTH_HOST:-echonion}"
DEST="${NION_AUTH_DEST:-/root/nion-auth}"
HERE="$(cd "$(dirname "$0")" && pwd)"
AUTH="$(cd "$HERE/.." && pwd)"
ROOT="$(cd "$AUTH/../.." && pwd)"

ssh "$HOST" "mkdir -p '$DEST/build' && chmod 700 '$DEST'"
rsync -az --delete "$AUTH/static/" "$HOST:$DEST/build/static/"
rsync -az --delete "$ROOT/agent/daemon/dist/" "$HOST:$DEST/build/dist/"
scp -q "$AUTH/app.py" "$AUTH/Dockerfile" "$HOST:$DEST/build/"
scp -q "$HERE/compose.yaml" "$HERE/.env.example" "$HOST:$DEST/"

ssh "$HOST" "cd '$DEST' && docker compose up -d --build"

for _ in $(seq 1 30); do
    if ssh "$HOST" "docker exec nion-auth python -c 'import urllib.request;print(urllib.request.urlopen(\"http://127.0.0.1:8000/healthz\").read().decode())'" 2>/dev/null; then
        curl -fsS -o /dev/null -w 'pc 页面：%{http_code}\n' https://echonion.org/pc
        exit 0
    fi
    sleep 2
done
echo "健康检查失败：ssh $HOST 'docker logs --tail 50 nion-auth'" >&2
exit 1
