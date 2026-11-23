#!/usr/bin/env bash
# 把电脑端安装包传到 echonion（/root/nion-auth/files），echonion.org/pc 和安装脚本都从这里下载。
#
# 用法：bash agent/auth/deploy/publish-daemon.sh <目录>
# 目录里放要更新的文件（只传有的那些，其余保持服务器上原样）：
#   Nion-Windows.exe  Nion-macOS.zip                                   双击安装
#   nion-daemon-windows-x64.exe  nion-daemon-macos-arm64  nion-daemon-macos-x64
#   nion-daemon-linux-x64  nion-daemon-linux-arm64                     安装脚本
# 先传到临时名再改名，下载中的用户不会拿到半个文件；最后在服务器上按现有文件重算 SHA256SUMS。
set -euo pipefail

HOST="${NION_AUTH_HOST:-echonion}"
DEST="${NION_AUTH_DEST:-/root/nion-auth}/files"
SRC="$(cd "$1" && pwd)"

ssh "$HOST" "mkdir -p '$DEST'"
cd "$SRC"
for f in Nion-* nion-daemon-*; do
    [ -e "$f" ] || continue
    scp -q "$f" "$HOST:$DEST/.$f.part"
    ssh "$HOST" "mv -f '$DEST/.$f.part' '$DEST/$f'"
    echo "已上传 $f"
done
ssh "$HOST" "cd '$DEST' && sha256sum Nion-* nion-daemon-* > .SHA256SUMS.part && mv -f .SHA256SUMS.part SHA256SUMS && cat SHA256SUMS"
