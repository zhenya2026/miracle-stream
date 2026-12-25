# 奇迹串流 · 电脑端主机程序

两端自研，不用星核/Sunshine/Moonlight。电脑双击运行，手机填 IP + 配对码即连。
功能：屏幕捕获推流、系统声音推流、键鼠/手柄注入、文件互传、剪贴板同步、
手机麦克风上行、远程关机/重启、局域网发现、公网直连。

## 构建路线（为什么选 Go + ffmpeg）

| 路线 | 结论 |
|---|---|
| **Go 单 exe 内嵌 ffmpeg（选定）** | 无 cgo，Mac/Linux 一行交叉编译 Windows exe（Codemagic Mac 免费实例也能编）；用户本地有编译环境更可直接编。捕获/编码交给成熟的 ffmpeg，自己只写协议与调度，代码量最小、最稳。 |
| Python + PyInstaller 打包 | 打包体积大、杀软误报率高、捕获编码仍要靠 ffmpeg 或重型库，不划算。仅麦克风写虚拟声卡借 Python+pyaudio 小脚本（见下）。 |
| C++/Rust 原生 DXGI+编码器 SDK | 延迟最优但开发量数倍、交叉编译麻烦，现阶段不值。 |

编码器**厂商无关**：启动推流时按 **NVENC（N 卡）→ AMF（A 卡）→ QSV（Intel 核显）
→ libx264（软件兜底）** 顺序逐个试编 5 帧，第一个成功即用；控制台、网页界面、
`stream_started` 回执都显示实际编码器。配置 `encoder` 可手动指定
（`auto|h264_nvenc|h264_amf|h264_qsv|libx264`），指定的不可用会大声报错并自动兜底。

## 构建

```bat
:: Windows 本地（装 Go 后）
build-windows.bat
:: 或手动
set GOOS=windows& set GOARCH=amd64& go build -trimpath -ldflags="-s -w -H windowsgui" -o miracle-host.exe .
```

```bash
# Mac/Linux 交叉编译
./build-windows.sh
```

产物单个 `miracle-host.exe`（约 8MB，无依赖 DLL）。

## 运行（傻瓜式）

1. ffmpeg 已内嵌在 `miracle-host.exe` 里，首次运行自动释放 `ffmpeg.exe` 与 `FFMPEG-LICENSE.txt` 到同目录，双击即用，无需手动下载。内嵌不可用时程序会自动下载 gyan.dev essentials 构建兜底。ffmpeg 为 GPLv3 构建（gyan.dev），以独立子进程调用，许可证随程序释放。
2. 双击 `miracle-host.exe`，全程不显示终端窗口，只在任务栏托盘区出现小图标。
   首次运行 Windows 防火墙弹窗，勾「专用网络」允许；没弹窗或连不上时手动放行：
   入站 TCP 48990、UDP 48991/48992/48995。
3. 右键托盘图标，菜单直接显示 6 位连接码及有效期；点连接码可看本机 IP 详情，
   也可打开状态页。手机端点这台计算机并输入连接码即可（配对一次后免输）。
   本机浏览器开 http://127.0.0.1:48996/ 也能看连接码与状态（仅本机）。
4. 托盘右键菜单可勾选「开机自启」，写入当前用户 Run 注册表项，登录 Windows 后
   自动托盘常驻且不弹终端；再次点击可关闭。退出也从托盘菜单操作。
   ffmpeg、PowerShell、netstat/tasklist/taskkill 等子进程均以隐藏窗口方式启动。

## 配置（miracle-host.json，首次运行自动生成）

| 字段 | 默认 | 说明 |
|---|---|---|
| `token` | 自动生成 | 持久口令（配对码的长期替代，勿外泄） |
| `share_dir` | `~/MiracleStreamFiles` | 文件互传目录 |
| `encoder` | `auto` | 见上 |
| `capture` | `auto` | auto=DXGI(ddagrab)，失败自动降级 GDI(gdigrab)；`testsrc` 仅自测 |
| `ffmpeg_path` | 空 | 空=exe 同目录或 PATH |
| `audio_device` | 空 | 系统声音 dshow 设备名，空=自动探测 |
| `mic_sink` / `mic_device` | `pyaudio` / `CABLE Input` | 手机麦克风落点，见下 |
| `gamepad_mode` | `auto` | auto=ViGEm 优先无则键鼠映射；`keyboard` 强制映射 |
| `dry_run_power` | false | true 时关机/重启只演练（自测） |
| 各 `*_port` | 48990/48991/48992/48995/48996 | 改端口需手机端同步 |

## 系统声音（电脑→手机）现实路径

原生 ffmpeg 没有 WASAPI loopback 输入，所以系统声音靠 dshow 回环设备，
主机自动探测以下任一（按序）：`virtual-audio-capturer`
（screen-capture-recorder 自带）、VB-CABLE 的 `CABLE Output`、
声卡 `Stereo Mix/立体声混音`、Voicemeeter。都没有时**视频-only 并明确上报**，
装一个即可有声。推荐 VB-CABLE（与手机麦克风共用一套）。

## 手机麦克风（手机→电脑）现实限制

PCM 流本身变不成系统麦克风，必须写进虚拟声卡播放端，系统录音选其录音端：

1. 装 VB-CABLE（免费，vb-audio.com），系统「录音」设备选 `CABLE Output`；
2. 电脑装 Python 后 `pip install pyaudio`；
3. 主机收到 `mic_start` 时拉起内嵌脚本把 PCM 写到 `CABLE Input`
   （配置 `mic_device` 可改名，`mic_python` 可改解释器路径）。
缺 Python/pyaudio/虚拟声卡时手机端收到明确中文报错，不假装接通。
`mic_sink:"file"` 只把 PCM 存共享目录，用于自测链路。

## 虚拟手柄（ViGEm 评估与降级）

- ViGEmBus 是内核驱动：需管理员权限安装、驱动带签名，分发要走其安装包，
  **无法塞进单个 exe**；ViGEmClient.dll 本身可随程序放同目录动态加载。
  许可上 ViGEm 项目为 BSD-3 开源，自用/分发 DLL 与引导用户装驱动均可，
  但不应把驱动文件改名冒充自有组件。
- 落地：`gamepad_mode:auto` 时主机尝试加载同目录 `ViGEmClient.dll`
  并创建 Xbox360 虚拟手柄（用户先装 ViGEmBus 驱动）；成功则真手柄，
  失败自动降级键鼠映射并在日志说明。
- 键鼠映射默认：左摇杆 WASD、右摇杆鼠标、A 空格、B Esc、X F、Y R、
  LB Q、RB E、十字键方向键、Start 回车、Back Tab、左摇杆按 Shift、
  右摇杆按 Ctrl、RT 鼠标左键、LT 鼠标右键。

## 公网直连

路由器转发 TCP 48990、UDP 48991、UDP 48992 到电脑，手机填公网 IP/域名
（配 DDNS）。媒体回送以手机 ping 源地址为准，适配 NAT。
无公网 IP（CGNAT）时直连不通，需中继方案（本版不含）。
口令 HMAC 鉴权 + 失败锁定；但控制通道是明文 TCP，公网暴露时
剪贴板/文件内容不加密，介意者只在局域网用或走 VPN 回家。

## 协议

见 [PROTOCOL.md](PROTOCOL.md)，与手机端 `Protocol.java` 一致。
