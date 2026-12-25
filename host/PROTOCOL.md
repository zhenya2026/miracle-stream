# 奇迹串流自研协议 v1（电脑端实现说明）

与手机端 `app/src/main/java/com/miracle/stream/Protocol.java` 严格一致，
本文是电脑端（host/）的实现对照表。两端自研，不依赖星核/Sunshine/Moonlight。

## 通道

| 通道 | 端口 | 方向 | 内容 |
|---|---|---|---|
| TCP 控制 | 48990 | 双向 | NDJSON（一行一个 JSON，UTF-8，`\n` 结尾） |
| UDP 视频 | 48991 | 电脑→手机 | H.264 AnnexB 分片，24B 小端头 |
| UDP 音频 | 48992 | 电脑→手机 | Opus 裸帧，20B 小端头 |
| UDP 发现 | 48995 | 双向 | 局域网发现（见下） |
| HTTP 界面 | 48996 | 本机 | 仅 127.0.0.1，显示 IP/配对码/状态 |

公网直连：路由器把 TCP 48990、UDP 48991、UDP 48992 转发到电脑，
手机填公网 IP/域名即可（需公网 IP + DDNS；CGNAT 无公网 IP 时直连不通，
需另想办法，本协议不含中继）。媒体回送地址以手机 ping 的源地址为准，
天然适配 NAT 映射。

## 鉴权（每条 TCP 连接都要走）

```
电脑→手机 {"type":"hello","version":1,"nonce":"<32位hex>","host_name":"..."}
手机→电脑 {"type":"auth","hmac":"<hex(HMAC-SHA256(key=配对口令UTF8,msg=nonceUTF8))>"}
电脑→手机 {"type":"auth_ok","version":1} 或 {"type":"error","code":"auth_failed","message":"..."}
```

- 配对口令二选一：6 位配对码（控制台/网页显示，10 分钟有效，用过即轮换）
  或持久口令（配置文件 `token`，16 位 hex）。用配对码鉴权成功时
  `auth_ok` 附带 `token` 字段下发持久口令，手机可保存后免输。
- 口令不在线路上传输；同一 IP 失败 5 次锁定 60 秒。
- 鉴权后一条连接可连续发多条命令。建议：串流+输入一条长连接，
  文件/麦克风各开独立连接，避免大文件堵输入。

## 串流协商

```
手机→电脑 {"type":"start_stream","width":2340,"height":1080,"fps":60,"bitrate_kbps":14000,
           "video":{"codec":"h264","format":"annexb","max_frag_payload":1200},
           "audio":{"codec":"opus","sample_rate":48000,"channels":2,"frame_ms":10},
           "client_udp_video_port":48993,"client_udp_audio_port":48994}
电脑→手机 {"type":"stream_started","session_id":<非零u32>,"width":2340,"height":1080,
           "fps":60,"bitrate_kbps":14000,"encoder":"h264_amf","capture":"ddagrab",
           "audio":{"sample_rate":48000,"channels":2,"frame_ms":10,"device":"..."}}
```

- `session_id` 电脑随机生成非零 uint32，写进每个 UDP 包头。
- 手机随后从自己的 UDP socket 向 48991/48992 发 ping 包（flags bit7，
  带 session_id）；电脑把媒体回送到 ping 源地址，**收到正确 session 的
  ping 前不推媒体**。ping 周期重发即可刷新 NAT 映射/地址变化。
- `{"type":"stop_stream"}` → 电脑回 `{"type":"stream_ended","reason":"已停止"}`。
- `{"type":"request_idr"}` → 电脑重启视频管线出 IDR（1 秒节流）；
  另有 2 秒周期关键帧兜底。
- `{"type":"ping"}` → `{"type":"pong",...}`；`{"type":"stats"}` → 状态；
  `{"type":"bye"}` → 电脑关连接。串流归属连接断开自动停流并释放键鼠。

## UDP 视频包（24B 头，小端）

```
0  'M','V'   2 version=1   3 flags(bit0关键帧 bit1含SPS/PPS bit7ping)
4  session_id u32          8 frame_id u32
12 frag_index u16         14 frag_count u16
16 timestamp_ms u32       20 payload_len u16   22 reserved u16=0
24 负载：AnnexB 一帧的第 frag_index 片（≤ max_frag_payload，默认 1200）
```

一帧 = 一个 AU（SPS/PPS/SEI/切片 NAL 以 00 00 00 01 起始码拼接）。

## UDP 音频包（20B 头，小端）

```
0  'M','A'   2 version=1   3 flags(bit7=ping，其余0)
4  session_id u32          8 seq u32
12 timestamp_samples u32（48kHz 采样时钟，10ms 帧每包+480）
16 payload_len u16        18 duration_samples u16（10ms=480）
20 负载：一整帧 Opus 裸帧
```

## 输入消息（TCP JSON，无回执）

```
{"type":"mouse_move_rel","dx":3,"dy":-2}
{"type":"mouse_move_abs","x":100,"y":50,"width":2340,"height":1080}
{"type":"mouse_button","button":1,"down":true}   1左 2中 3右 4侧 5侧
{"type":"mouse_scroll","amount":120}             120=一格，正=上滚
{"type":"key","vk":65,"down":true,"modifiers":1} vk=Windows虚拟键码
                                                 modifiers Shift1 Ctrl2 Alt4 Meta8
{"type":"text","text":"中文整段"}                 Unicode 注入
{"type":"gamepad","buttons":4096,"lx":0,"ly":32767,"rx":0,"ry":0,"lt":0,"rt":255}
        buttons 位：DPad 0x1/0x2/0x4/0x8 Start0x10 Back0x20 LS0x40 RS0x80
        LB0x100 RB0x200 Home0x400 A0x1000 B0x2000 X0x4000 Y0x8000
        摇杆 -32768..32767（ly 上正），扳机 0..255
```

电脑端：键鼠走 SendInput；手柄优先 ViGEm 虚拟 Xbox360，
无驱动降级键鼠映射（见 README）。

## 小助手命令（同 TCP 端口，建议独立连接）

```
{"type":"ping"}                         → {"type":"pong","message":"电脑主机在线",...}
{"type":"list_files"}                   → {"type":"file_list","files":[{"name","size","mtime"}]}
{"type":"upload","name":"a.jpg","size":123}
                                        → {"type":"ready","name":"最终名"} 后手机发 size 字节原始数据
                                        → {"type":"upload_ok","name","size","sha256","message"}
{"type":"download","name":"a.jpg"}      → {"type":"download_start","name","size"}
                                           + size 字节原始数据
                                           + {"type":"download_end","name","size","sha256"}
{"type":"get_clipboard"}                → {"type":"clipboard","text":"..."}
{"type":"set_clipboard","text":"..."}   → {"type":"ok","message":"已写入电脑剪贴板"}
{"type":"power","action":"shutdown"|"restart","delay_seconds":5}
                                        → {"type":"ok","message":"已下达关机命令"}
{"type":"display","on":false}           → {"type":"ok","on":false,"message":"电脑显示器已息屏（防窥）"}
                                        on=true 恢复显示。只关显示器，串流捕获照常；
                                        电脑上动鼠标/键盘会唤醒显示器（系统行为）。
                                        仅 Windows 支持，其余系统回 display_failed 错误。
{"type":"mic_start","sample_rate":16000,"channels":1,"bits":16}
                                        → {"type":"mic_ready","message":"..."}
                                           之后二进制帧：4B 大端长度+PCM，长度0=结束
                                        → {"type":"mic_stopped","bytes":N}
错误统一 {"type":"error","code":"...","message":"中文原因"}
```

文件只进出共享目录顶层（默认 `~/MiracleStreamFiles`），文件名取 basename
防路径穿越，同名自动加序号不覆盖，上传先写 `.part` 再改名。

## 局域网发现（UDP 48995）

- 手机广播或单播发 `MIRACLE_DISCOVER` → 电脑单播回 JSON：
  `{"magic":"MIRACLE_STREAM","version":1,"name":主机名,"ips":[...],
    "mac":"aa:bb:cc:dd:ee:ff","control_port":48990,"video_port":48991,"audio_port":48992}`
  `mac` 为首个 up 非 loopback 网卡的 MAC（小写冒号格式），无可用网卡为空字符串。
- 电脑每 3 秒向 255.255.255.255:48995 广播同一 JSON，手机被动监听亦可。

## 前台窗口上报（按游戏自动切手柄布局）

```
手机→电脑 {"type":"watch_foreground"}
电脑→手机 {"type":"foreground","process":"eldenring.exe","title":"ELDEN RING"}
```

手机订阅后电脑每秒查前台窗口，进程变化时上报（订阅后立即报一次当前值）。
手机端记住每个进程对应的手柄皮肤与键位位置，下次进该游戏自动切换；
没记录的游戏用默认布局。桌面/系统进程手机端按默认处理。
