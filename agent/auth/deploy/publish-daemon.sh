#!/usr/bin/env bash
# 把电脑端安装包传到 echonion（/root/nion-auth/files），echonion.org/pc 和安装脚本都从这里下载。
#
# 用法：bash agent/auth/deploy/publish-daemon.sh <目录> <版本号>
# 目录里放要更新的文件（只传有的那些，其余保持服务器上原样）：
#   Nion-Windows.exe  Nion-macOS.zip                                   双击安装
#   nion-daemon-windows-x64.exe  nion-daemon-linux-x64  nion-daemon-linux-arm64   安装脚本
# mac 的 nion-daemon-macos-{arm64,x64} 不用传，服务器上从 Nion-macOS.zip 里取。
# 先传到临时名再改名，下载中的用户不会拿到半个文件；最后在服务器上按现有文件重算 SHA256SUMS。
#
# 最后更新自动更新清单（协议 §11）：manifest.json 记每个平台的版本和 sha256，用发布私钥签名成
# manifest.json.sig。只更新这次传了的平台，其余平台的项保持服务器上原样。
# 私钥默认 ~/.nion-release/daemon-sign.key（openssl genpkey -algorithm ed25519 生成），
# 公钥写死在 agent/daemon/src/update.rs 的 RELEASE_PUB。
set -euo pipefail

HOST="${NION_AUTH_HOST:-echonion}"
DEST="${NION_AUTH_DEST:-/root/nion-auth}/files"
KEY="${NION_RELEASE_KEY:-$HOME/.nion-release/daemon-sign.key}"
SRC="$(cd "$1" && pwd)"
VERSION="${2:?用法：publish-daemon.sh <目录> <版本号>}"
[ -r "$KEY" ] || { echo "找不到发布私钥 $KEY" >&2; exit 1; }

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

# 自动更新清单：在本机合并、签名（私钥不离开本机），二进制都就位之后才换上，
# daemon 不会看到指向还没传完的文件的清单。
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
ssh "$HOST" "cat '$DEST/manifest.json' 2>/dev/null || echo '{\"assets\":{}}'" > "$work/old.json"
python3 - "$SRC" "$VERSION" "$work/old.json" "$work/manifest.json" <<'PY'
import hashlib, json, os, sys, zipfile
src, version, old_path, out_path = sys.argv[1:5]
manifest = json.load(open(old_path))
assets = manifest.setdefault("assets", {})
def put(name, data):
    assets[name] = {"version": version, "sha256": hashlib.sha256(data).hexdigest()}
for name in sorted(os.listdir(src)):
    if name.startswith("nion-daemon-"):
        put(name, open(os.path.join(src, name), "rb").read())
# mac 两个架构都是 Nion.app 里那份通用二进制（与上面服务器上取出来的同一份字节）
zip_path = os.path.join(src, "Nion-macOS.zip")
if os.path.exists(zip_path):
    data = zipfile.ZipFile(zip_path).read("Nion.app/Contents/MacOS/Nion")
    put("nion-daemon-macos-arm64", data)
    put("nion-daemon-macos-x64", data)
open(out_path, "w").write(json.dumps(manifest, sort_keys=True, separators=(",", ":")))
PY
openssl pkeyutl -sign -inkey "$KEY" -rawin -in "$work/manifest.json" | base64 | tr -d '\n' > "$work/manifest.json.sig"
rsync -a -e "ssh -o ServerAliveInterval=15" "$work/manifest.json" "$HOST:$DEST/.manifest.json.part"
rsync -a -e "ssh -o ServerAliveInterval=15" "$work/manifest.json.sig" "$HOST:$DEST/.manifest.json.sig.part"
# 先换签名再换清单：中间那一瞬 daemon 验签失败只会跳过这次检查，不会装错东西
ssh "$HOST" "cd '$DEST' && mv -f .manifest.json.sig.part manifest.json.sig && mv -f .manifest.json.part manifest.json && cat manifest.json"
echo
