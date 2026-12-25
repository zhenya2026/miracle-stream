#!/bin/sh
# Mac/Linux 交叉编译 Windows exe（Codemagic Mac 免费实例同样可用）
# 构建时下载 ffmpeg 并内嵌进 exe，用户双击即用
set -e
cd "$(dirname "$0")"
if [ ! -s assets/ffmpeg.exe ] || [ "$(wc -c < assets/ffmpeg.exe)" -lt 52428800 ]; then
  echo "下载 ffmpeg Windows 构建（gyan.dev essentials）并内嵌……"
  curl -fsSL -o /tmp/ffmpeg-essentials.zip "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"
  rm -rf /tmp/ffmpeg-extract && mkdir -p /tmp/ffmpeg-extract
  unzip -q -o /tmp/ffmpeg-essentials.zip -d /tmp/ffmpeg-extract
  mkdir -p assets
  cp "$(find /tmp/ffmpeg-extract -path '*/bin/ffmpeg.exe' | head -n 1)" assets/ffmpeg.exe
  LICENSE_FILE=$(find /tmp/ffmpeg-extract -maxdepth 2 -iname 'LICENSE*' | head -n 1)
  [ -n "$LICENSE_FILE" ] && cp "$LICENSE_FILE" assets/LICENSE-ffmpeg.txt || true
fi
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -H windowsgui" -o miracle-host.exe .
echo "已生成 miracle-host.exe（已内嵌 ffmpeg，双击即用，首次运行自动释放 ffmpeg.exe 到同目录）"
