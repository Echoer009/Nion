#!/bin/sh
# 把 nion-daemon 二进制包成双击即可安装的 Nion.app，再压成 zip（CI 发布和本地测试共用）。
#
# 用法：sh agent/daemon/dist/macos-app.sh <nion-daemon 二进制> <版本号> <输出 zip>
# 双击 Nion.app = 不带子命令运行 nion-daemon：把自己装进 ~/.nion-daemon/bin、注册开机自启、弹配对窗口。
set -eu

bin="$1"
version="$2"
out="$3"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
work="$(mktemp -d)"
app="$work/Nion.app"

mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin" "$app/Contents/MacOS/Nion"
chmod 755 "$app/Contents/MacOS/Nion"

# 图标：从仓库里的 Nion 图标生成 icns
iconset="$work/Nion.iconset"
mkdir -p "$iconset"
for size in 16 32 128 256; do
    sips -z "$size" "$size" "$root/docs/nion-icon.png" --out "$iconset/icon_${size}x${size}.png" >/dev/null
    double=$((size * 2))
    sips -z "$double" "$double" "$root/docs/nion-icon.png" --out "$iconset/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$iconset" -o "$app/Contents/Resources/Nion.icns"

cat > "$app/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key><string>Nion</string>
    <key>CFBundleDisplayName</key><string>Nion</string>
    <key>CFBundleIdentifier</key><string>org.echonion.nion.pc</string>
    <key>CFBundleExecutable</key><string>Nion</string>
    <key>CFBundleIconFile</key><string>Nion</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>LSMinimumSystemVersion</key><string>11.0</string>
    <key>NSHighResolutionCapable</key><true/>
</dict>
</plist>
EOF

# 没有开发者证书：做 ad-hoc 签名，Apple Silicon 至少要有签名才能运行
codesign --force --deep --sign - "$app"
rm -f "$out"
ditto -c -k --keepParent "$app" "$out"
rm -rf "$work"
echo "已生成 $out"
