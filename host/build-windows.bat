@echo off
rem Windows 本地编译（需先装 Go: https://go.dev/dl/）
rem 构建时下载 ffmpeg 并内嵌进 exe，用户双击即用
cd /d %~dp0
for %%A in (assets\ffmpeg.exe) do set FFMPEG_SIZE=%%~zA
if %FFMPEG_SIZE% LSS 52428800 (
  echo 下载 ffmpeg Windows 构建并内嵌……
  powershell -NoProfile -Command "Invoke-WebRequest 'https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip' -OutFile $env:TEMP\ffmpeg-essentials.zip; Expand-Archive -Force $env:TEMP\ffmpeg-essentials.zip $env:TEMP\ffmpeg-extract; $exe=Get-ChildItem -Recurse $env:TEMP\ffmpeg-extract -Filter ffmpeg.exe | Where-Object {$_.Directory.Name -eq 'bin'} | Select-Object -First 1; Copy-Item $exe.FullName assets\ffmpeg.exe -Force"
  if errorlevel 1 (echo ffmpeg 下载失败 & pause & exit /b 1)
)
set GOOS=windows
set GOARCH=amd64
set CGO_ENABLED=0
go build -trimpath -ldflags="-s -w -H windowsgui" -o miracle-host.exe .
if errorlevel 1 (echo 编译失败 & pause & exit /b 1)
echo 已生成 miracle-host.exe（已内嵌 ffmpeg，双击即用）
pause
