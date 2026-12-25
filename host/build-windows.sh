#!/bin/sh
# Mac/Linux 交叉编译 Windows exe（Codemagic Mac 免费实例同样可用）
set -e
cd "$(dirname "$0")"
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o miracle-host.exe .
echo "已生成 miracle-host.exe，把 ffmpeg.exe 放同目录后双击运行"
