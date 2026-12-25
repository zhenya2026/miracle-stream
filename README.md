# 奇迹串流（全自研两端）

手机串流电脑画面 + 键鼠/手柄反控 + 文件互传/剪贴板/手机麦克风/远程关机。
**两端全部自研协议，不依赖星核/Sunshine/Moonlight/阿西西**，代码从零写。

| 端 | 位置 | 说明 |
|---|---|---|
| 手机端 | `app/` | 安卓 App（包名 `com.miracle.stream`，纯 Java 零第三方依赖） |
| 电脑端 | `host/` | Go 单 exe + 外置 ffmpeg 捕获编码，见 [`host/README.md`](host/README.md) |
| 协议 | `host/PROTOCOL.md`、`app/.../Protocol.java` | 两端严格一致的自研协议 v1 |

## 功能

- 画面：H.264 硬解，2340×1080 完整等比显示不裁切（唯一画面模式），帧率/码率档位可选
- 手势（Moonlight 原版）：触控板单指滑动移光标/轻点左键/按住+第二指轻点右键/长按拖拽/双指滚动/三指轻点键盘；触摸屏点哪到哪/点住拖拽/长按右键/三指轻点键盘。双模式（自研/星核）一致，菜单「手势说明」可查
- 声音：电脑系统声音 Opus 推流；手机麦克风可上行到电脑
- 输入：触控板/触摸屏双模式、键盘、虚拟手柄（键位可拖拽自定义、手柄模式锁定）
- 傻瓜式连接：主页只显示扫到的电脑大卡片，点一下连接（首次输配对码，之后免输）；画面效果分流畅/均衡/清晰三档人话选项，5G直连/手动连接/日志收进设置二级页
- 5G/外网直连：填 DDNS 域名或公网 IP + 配对码，路由器转发端口即可
- 工具：文件互传、剪贴板双向同步、远程关机/重启
- 切后台自动断开，防后台耗电发热

## 端口（自研协议）

| 通道 | 端口 | 方向 | 内容 |
|---|---|---|---|
| TCP 控制 | 47990 | 双向 | NDJSON：配对鉴权/串流协商/键鼠手柄输入/文件/剪贴板/麦克风/关机 |
| UDP 视频 | 47991 | 电脑→手机 | H.264 AnnexB 分片（24B 小端头） |
| UDP 音频 | 47992 | 电脑→手机 | Opus 裸帧（20B 小端头） |
| UDP 发现 | 47995 | 双向 | 局域网发现（广播查询/主机回复），仅局域网不用转发 |
| HTTP 界面 | 47996 | 本机 | 仅 127.0.0.1，电脑上看 IP/配对码/状态 |

外网直连时路由器转发 TCP 47990 + UDP 47991 + UDP 47992 到电脑内网 IP
（需公网 IP + DDNS；CGNAT 无公网 IP 时直连不通，本协议不含中继）。

鉴权：电脑显示 6 位配对码，手机用 HMAC-SHA256 证明持有（口令不在线路上传输），
成功后主机下发持久口令并轮换配对码，手机保存后免输。

## 电脑端编码器

厂商无关，启动推流时自动探测试编：**NVENC（N 卡）→ AMF（A 卡）→
QSV（Intel 核显）→ libx264（软件兜底）**，第一个成功即用；
配置 `encoder` 可手动指定。捕获优先 DXGI（ddagrab），失败降级 GDI（gdigrab）。

## 用法

1. 电脑端：按 [`host/README.md`](host/README.md) 构建/运行 `miracle-host.exe`
   （ffmpeg.exe 放同目录），控制台会显示本机 IP 与 6 位配对码，
   防火墙放行 TCP 47990、UDP 47991/47992/47995。
2. 手机和电脑连同一 WiFi，打开 App，点发现的电脑卡片，输配对码连接。
3. 外网用：在「5G / 外网直连」填 DDNS 域名/公网 IP + 配对码。

## 构建（手机端）

Codemagic 免费 Mac mini M2 实例，`codemagic.yaml` 工作流 `miracle-stream-debug`，
产物 debug APK。本地构建需要 JDK 21 + Android SDK 34，
`gradle :app:assembleDebug`（仓库未带 wrapper，CI 会自动下载 Gradle 8.7）。

compileSdk 34，minSdk 26。debug 包使用仓库内固定签名
（`debug.keystore.b64`，CI 构建时解码为 `debug.keystore`），
保证每次构建签名一致、可直接覆盖安装。仅 debug 用途，密码为标准 `android`，
不得用于正式发布。本地构建前先解码：
`base64 -d debug.keystore.b64 > debug.keystore`
（macOS 用 `base64 -D -i debug.keystore.b64 -o debug.keystore`）。
