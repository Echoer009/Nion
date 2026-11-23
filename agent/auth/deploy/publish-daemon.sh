#!/usr/bin/env bash
# 把电脑端安装包传到 echonion（/root/nion-auth/files），echonion.org/pc 和安装脚本都从这里下载。
#
# 用法：bash agent/auth/deploy/publish-daemon.sh <目录>
# 目录里放要更新的文件（只传有的那些，其余保持服务器上原样）：
#   Nion-Windows.exe  Nion-macOS.zip                                   双击安装
#   nion-daemon-windows-x64.exe  nion-daemon-linux-x64  nion-daemon-linux-arm64   安装脚本
# mac 的 nion-daemon-macos-{arm64,x64} 不用传，服务器上从 Nion-macOS.zip 里取。
# 先传到临时名再改名，下载中的用户不会拿到半个文件；最后在服务器上按现有文件重算 SHA256SUMS。
set -euo pipefail

HOST="${NION_AUTH_HOST:-echonion}"
DEST="${NION_AUTH_DEST:-/root/nion-auth}/files"
SRC="$(cd "$1" && pwd)"

ssh "$HOST" "mkdir -p '$DEST'"
cd "$SRC"
for f in Nion-* nion-daemon-*; do
    [ -e "$f" ] || continue
    # 到孟买的线路会断：rsync --partial 断了接着传，最多重试 20 次
    for _ in $(seq 1 20); do
        rsync -a --partial --timeout=60 -e "ssh -o ServerAliveInterval=15" "$f" "$HOST:$DEST/.$f.part" && break
        sleep 3
    done
    ssh "$HOST" "mv -f '$DEST/.$f.part' '$DEST/$f'"
    echo "已上传 $f"
done
# install.sh 用的 mac 二进制直接取 Nion.app 里的通用二进制（arm64 + x64 都能跑），省得再传两份
if [ -e Nion-macOS.zip ]; then
    ssh "$HOST" "cd '$DEST' && python3 -c \"import zipfile;open('.mac.part','wb').write(zipfile.ZipFile('Nion-macOS.zip').read('Nion.app/Contents/MacOS/Nion'))\" \
        && chmod 755 .mac.part && cp .mac.part .arm.part && mv -f .arm.part nion-daemon-macos-arm64 && mv -f .mac.part nion-daemon-macos-x64"
fi
ssh "$HOST" "cd '$DEST' && sha256sum Nion-* nion-daemon-* > .SHA256SUMS.part && mv -f .SHA256SUMS.part SHA256SUMS && cat SHA256SUMS"
