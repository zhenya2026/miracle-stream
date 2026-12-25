@echo off
rem Windows 本地编译（需先装 Go: https://go.dev/dl/）
cd /d %~dp0
set GOOS=windows
set GOARCH=amd64
set CGO_ENABLED=0
go build -trimpath -ldflags="-s -w" -o miracle-host.exe .
if errorlevel 1 (echo 编译失败 & pause & exit /b 1)
echo 已生成 miracle-host.exe，把 ffmpeg.exe 放同目录后双击运行
pause
