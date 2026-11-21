#!/bin/sh
# Nion 电脑端（nion-daemon）一行安装：macOS / Linux。
#
#   curl -fsSL https://echonion.org/pc/install.sh | sh
#
# 可选环境变量：
#   NION_RELAY           自部署服务器地址（默认 https://echonion.org/agent）
#   NION_DAEMON_VERSION  指定版本，例如 1.0.0（默认最新）
#
# 做的事：下载对应平台的二进制 → 放到 ~/.nion-daemon/bin → 注册开机自启并启动 → 没配对就显示二维码。
set -eu

REPO="Echoer009/Nion"
BIN_DIR="$HOME/.nion-daemon/bin"

# 打印错误并退出。
die() {
    printf '安装失败：%s\n' "$1" >&2
    exit 1
}

# 算出本机对应的发布文件名。
asset_name() {
    case "$(uname -s)" in
        Darwin) os=macos ;;
        Linux) os=linux ;;
        *) die "不支持的系统 $(uname -s)，Windows 请用 PowerShell：irm https://echonion.org/pc/install.ps1 | iex" ;;
    esac
    case "$(uname -m)" in
        arm64 | aarch64) arch=arm64 ;;
        x86_64 | amd64) arch=x64 ;;
        *) die "不支持的 CPU 架构 $(uname -m)" ;;
    esac
    printf 'nion-daemon-%s-%s' "$os" "$arch"
}

# 找到要装的 daemon 发布 tag（daemon-vX.Y.Z）。
release_tag() {
    if [ -n "${NION_DAEMON_VERSION:-}" ]; then
        printf 'daemon-v%s' "$NION_DAEMON_VERSION"
        return
    fi
    tag=$(curl -fsSL "https://api.github.com/repos/$REPO/releases?per_page=50" |
        grep -o '"tag_name": *"daemon-v[^"]*"' | head -n 1 | sed 's/.*"\(daemon-v[^"]*\)"/\1/')
    [ -n "$tag" ] || die "没找到 nion-daemon 的发布版本（GitHub 访问不了时可以稍后重试）"
    printf '%s' "$tag"
}

# 下载、校验并原子替换二进制。
download() {
    asset=$1
    tag=$2
    base="https://github.com/$REPO/releases/download/$tag"
    tmp=$(mktemp -d)
    printf '下载 %s（%s）…\n' "$asset" "$tag"
    curl -fL --progress-bar -o "$tmp/$asset" "$base/$asset" || die "下载失败：$base/$asset"
    curl -fsSL -o "$tmp/SHA256SUMS" "$base/SHA256SUMS" || die "下载校验文件失败"
    expected=$(grep " $asset\$" "$tmp/SHA256SUMS" | cut -d ' ' -f 1)
    if command -v sha256sum >/dev/null 2>&1; then
        actual=$(sha256sum "$tmp/$asset" | cut -d ' ' -f 1)
    else
        actual=$(shasum -a 256 "$tmp/$asset" | cut -d ' ' -f 1)
    fi
    [ "$expected" = "$actual" ] || die "校验不通过，文件可能下载不完整"
    mkdir -p "$BIN_DIR"
    chmod 755 "$tmp/$asset"
    # mv 是原子替换，正在运行的旧版本不受影响，install 会重启服务
    mv -f "$tmp/$asset" "$BIN_DIR/nion-daemon"
    rm -rf "$tmp"
}

# 尽量把 nion-daemon 放进 PATH：~/.local/bin 在 PATH 里就链过去，否则提示。
link_path() {
    case ":$PATH:" in
        *":$HOME/.local/bin:"*)
            mkdir -p "$HOME/.local/bin"
            ln -sf "$BIN_DIR/nion-daemon" "$HOME/.local/bin/nion-daemon"
            ;;
        *":$BIN_DIR:"*) ;;
        *) printf '提示：把 %s 加进 PATH，就能直接用 nion-daemon 命令。\n' "$BIN_DIR" ;;
    esac
}

main() {
    asset=$(asset_name)
    tag=$(release_tag)
    download "$asset" "$tag"
    link_path
    if [ -n "${NION_RELAY:-}" ]; then
        "$BIN_DIR/nion-daemon" install --relay "$NION_RELAY"
    else
        "$BIN_DIR/nion-daemon" install
    fi
    # 从管道运行时 stdin 是脚本本身，把终端接回来，二维码页面和 Ctrl-C 才正常
    if [ -r /dev/tty ]; then
        "$BIN_DIR/nion-daemon" pair --if-unpaired </dev/tty
    else
        "$BIN_DIR/nion-daemon" pair --if-unpaired
    fi
}

main
