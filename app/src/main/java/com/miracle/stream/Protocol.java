package com.miracle.stream;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 奇迹串流自研协议 v1（手机端与计算机端共同约定，计算机端照此实现即可）。
 *
 * <h3>通道总览</h3>
 * <ul>
 *   <li>TCP 控制 {@link #TCP_CONTROL_PORT}：换行分隔 JSON（NDJSON，一行一个对象，
 *       UTF-8，{@code \n} 结尾）。与电脑小助手（helper/miracle_helper.py）同一端口、
 *       同一鉴权、同一分帧：串流控制是一条长连接，文件/麦克风按小助手原约定走
 *       独立连接（JSON 头 + 二进制体），避免大文件堵住输入消息。</li>
 *   <li>UDP 视频 {@link #UDP_VIDEO_PORT}（电脑→手机）：H.264 AnnexB 分片，包头见下。</li>
 *   <li>UDP 音频 {@link #UDP_AUDIO_PORT}（电脑→手机）：Opus 裸帧，包头见下。</li>
 * </ul>
 * 公网直连时路由器转发以上三端口到电脑即可。手机端先从自己的 UDP socket 向电脑
 * 两个 UDP 端口发 ping 包，电脑把音视频回送到 ping 的源地址:端口（NAT 友好）；
 * 电脑在收到带正确 session_id 的 ping 前不应开始推媒体。
 *
 * <h3>TCP 鉴权（与小助手完全一致）</h3>
 * <pre>
 * 电脑→手机  {"type":"hello","version":1,"nonce":"&lt;32位hex随机串&gt;"}
 * 手机→电脑  {"type":"auth","hmac":"&lt;hex(HMAC-SHA256(key=配对口令UTF8, msg=nonce的UTF8))&gt;"}
 * 电脑→手机  {"type":"auth_ok","version":1}   或 {"type":"error","code":"auth_failed",...}
 * </pre>
 * 口令不在线路上传输。鉴权后同一连接可发串流控制、键鼠/手柄输入，以及小助手的
 * 小命令（剪贴板/关机等）；文件上传下载与麦克风仍按小助手约定另开连接
 * （每条连接重复 hello/auth）。
 *
 * <h3>串流协商</h3>
 * <pre>
 * 手机→电脑 {"type":"start_stream","width":2340,"height":1080,"fps":60,
 *            "bitrate_kbps":14000,
 *            "video":{"codec":"h264","format":"annexb","max_frag_payload":1200},
 *            "audio":{"codec":"opus","sample_rate":48000,"channels":2,"frame_ms":10},
 *            "client_udp_video_port":48993,"client_udp_audio_port":48994}
 * 电脑→手机 {"type":"stream_started","session_id":123456789,"width":2340,
 *            "height":1080,"fps":60,"bitrate_kbps":14000,
 *            "audio":{"sample_rate":48000,"channels":2,"frame_ms":10}}
 * </pre>
 * session_id 为电脑随机生成的非零 uint32，写进每个 UDP 包头，手机据此过滤杂包，
 * 也相当于 UDP 通道的会话凭证。width/height 是手机期望的编码分辨率，电脑可按
 * 实际显示器等比缩放后在 stream_started 里回报实际值。
 *
 * <h3>UDP 视频包头（24 字节，全部小端）</h3>
 * <pre>
 *  0  magic 'M','V'          2  version=1        3  flags（bit0=关键帧 bit1=含SPS/PPS bit7=ping）
 *  4  session_id u32         8  frame_id u32（从任意值起逐帧+1，回绕）
 * 12  frag_index u16        14  frag_count u16（ping 包为 0，无负载）
 * 16  timestamp_ms u32（采集时刻，回绕）         20  payload_len u16
 * 22  reserved u16 = 0
 * 24  负载：AnnexB 字节流的第 frag_index 片（每片 ≤ max_frag_payload）
 * </pre>
 *
 * <h3>UDP 音频包头（20 字节，全部小端）</h3>
 * <pre>
 *  0  magic 'M','A'          2  version=1        3  flags（bit7=ping，其余保留 0）
 *  4  session_id u32         8  seq u32（逐包+1，回绕）
 * 12  timestamp_samples u32（48kHz 采样时钟，10ms 帧每包 +480）
 * 16  payload_len u16       18  duration_samples u16（本帧采样数，如 480）
 * 20  负载：一整帧 Opus 裸帧（无 Ogg 封装）
 * </pre>
 *
 * <h3>输入消息（TCP，JSON）</h3>
 * <pre>
 * {"type":"mouse_move_rel","dx":3,"dy":-2}
 * {"type":"mouse_move_abs","x":100,"y":50,"width":2340,"height":1080}
 * {"type":"mouse_button","button":1,"down":true}        button: 1左 2中 3右 4侧 5侧
 * {"type":"mouse_scroll","amount":120}                  120=一格，正=上滚
 * {"type":"key","vk":65,"down":true,"modifiers":1}      vk=Windows虚拟键码
 *                                                       modifiers: Shift1 Ctrl2 Alt4 Meta8
 * {"type":"text","text":"中文上屏整段"}
 * {"type":"gamepad","buttons":4096,"lx":0,"ly":32767,"rx":0,"ry":0,"lt":0,"rt":255}
 *        buttons 位定义见下方 BTN_*；摇杆 -32768..32767，ly/ry 上为正；
 *        扳机 0..255。手机端 50Hz 限频合并，状态不变不发（1 秒保活重发除外）。
 * {"type":"request_idr"}  {"type":"stop_stream"}  {"type":"ping"}→{"type":"pong"}
 * 电脑→手机 {"type":"stream_ended","reason":"..."} / {"type":"error","code":..,"message":..}
 * </pre>
 */
final class Protocol {
    private Protocol() {
    }

    static final int VERSION = 1;

    /** TCP 控制端口，与电脑小助手共用（同一计算机端程序监听）。 */
    static final int TCP_CONTROL_PORT = 48990;
    /** 计算机端 UDP 视频端口（手机向此端口发 ping，电脑向 ping 源回送视频）。 */
    static final int UDP_VIDEO_PORT = 48991;
    /** 计算机端 UDP 音频端口（同上）。 */
    static final int UDP_AUDIO_PORT = 48992;
    /** 手机端 UDP 本地首选端口（被占则随机，电脑以 ping 源为准，不依赖此值）。 */
    static final int CLIENT_UDP_VIDEO_PORT = 48993;
    static final int CLIENT_UDP_AUDIO_PORT = 48994;

    /** 单行 JSON 上限（与小助手一致，剪贴板大文本也够用）。 */
    static final int MAX_JSON_LINE = 4 * 1024 * 1024;
    /** UDP 分片负载上限：避开常见 MTU 分片，局域网/公网都稳。 */
    static final int MAX_FRAG_PAYLOAD = 1200;

    static final int DEFAULT_WIDTH = 2340;
    static final int DEFAULT_HEIGHT = 1080;
    static final int AUDIO_SAMPLE_RATE = 48000;
    static final int AUDIO_CHANNELS = 2;
    static final int AUDIO_FRAME_MS = 10;

    // ---- TCP 消息 type（串流与输入） ----
    static final String MSG_HELLO = "hello";
    static final String MSG_AUTH = "auth";
    static final String MSG_AUTH_OK = "auth_ok";
    static final String MSG_ERROR = "error";
    static final String MSG_PING = "ping";
    static final String MSG_PONG = "pong";
    static final String MSG_START_STREAM = "start_stream";
    static final String MSG_STREAM_STARTED = "stream_started";
    static final String MSG_STOP_STREAM = "stop_stream";
    static final String MSG_STREAM_ENDED = "stream_ended";
    static final String MSG_REQUEST_IDR = "request_idr";
    static final String MSG_STATS = "stats";
    static final String MSG_BYE = "bye";
    static final String MSG_MOUSE_MOVE_REL = "mouse_move_rel";
    static final String MSG_MOUSE_MOVE_ABS = "mouse_move_abs";
    static final String MSG_MOUSE_BUTTON = "mouse_button";
    static final String MSG_MOUSE_SCROLL = "mouse_scroll";
    static final String MSG_KEY = "key";
    static final String MSG_TEXT = "text";
    static final String MSG_GAMEPAD = "gamepad";
    static final String MSG_WATCH_FOREGROUND = "watch_foreground";
    static final String MSG_FOREGROUND = "foreground";

    // ---- TCP 消息 type（小助手原有，独立连接或同连接小命令） ----
    static final String MSG_LIST_FILES = "list_files";
    static final String MSG_FILE_LIST = "file_list";
    static final String MSG_UPLOAD = "upload";
    static final String MSG_READY = "ready";
    static final String MSG_UPLOAD_OK = "upload_ok";
    static final String MSG_DOWNLOAD = "download";
    static final String MSG_DOWNLOAD_START = "download_start";
    static final String MSG_DOWNLOAD_END = "download_end";
    static final String MSG_GET_CLIPBOARD = "get_clipboard";
    static final String MSG_SET_CLIPBOARD = "set_clipboard";
    static final String MSG_CLIPBOARD = "clipboard";
    static final String MSG_OK = "ok";
    static final String MSG_POWER = "power";
    static final String MSG_MIC_START = "mic_start";
    static final String MSG_MIC_READY = "mic_ready";
    static final String MSG_MIC_STOPPED = "mic_stopped";

    // ---- 手柄 buttons 位定义（与 XInput 习惯一致，计算机端直接映射虚拟手柄） ----
    static final int BTN_DPAD_UP = 0x0001;
    static final int BTN_DPAD_DOWN = 0x0002;
    static final int BTN_DPAD_LEFT = 0x0004;
    static final int BTN_DPAD_RIGHT = 0x0008;
    static final int BTN_START = 0x0010;
    static final int BTN_BACK = 0x0020;
    static final int BTN_LEFT_STICK = 0x0040;
    static final int BTN_RIGHT_STICK = 0x0080;
    static final int BTN_LEFT_BUMPER = 0x0100;
    static final int BTN_RIGHT_BUMPER = 0x0200;
    static final int BTN_HOME = 0x0400;
    static final int BTN_A = 0x1000;
    static final int BTN_B = 0x2000;
    static final int BTN_X = 0x4000;
    static final int BTN_Y = 0x8000;
    static final int BTN_PADDLE1 = 0x00010000;
    static final int BTN_PADDLE2 = 0x00020000;
    static final int BTN_PADDLE3 = 0x00040000;
    static final int BTN_PADDLE4 = 0x00080000;
    static final int BTN_TOUCHPAD = 0x00100000;
    static final int BTN_MISC = 0x00200000;

    // ---- UDP 包头 ----
    static final int VIDEO_HEADER_LEN = 24;
    static final int AUDIO_HEADER_LEN = 20;
    static final int FLAG_KEYFRAME = 0x01;
    static final int FLAG_PARITY = 0x04;
    static final int FLAG_RS_FEC = 0x08; // Reed-Solomon RS(k+2,k) 双校验包
    static final int FLAG_CONFIG = 0x02;
    static final int FLAG_PING = 0x80;
    static final int FLAG_NACK = 0x10; // 手机→主机丢片重传请求，负载=缺片位图

    /** 组一个 UDP ping 包（视频/音频共用形状，靠 magic 区分）。 */
    static byte[] udpPing(boolean video, int sessionId) {
        byte[] p = new byte[video ? VIDEO_HEADER_LEN : AUDIO_HEADER_LEN];
        p[0] = 'M';
        p[1] = (byte) (video ? 'V' : 'A');
        p[2] = VERSION;
        p[3] = (byte) FLAG_PING;
        putLe32(p, 4, sessionId);
        return p;
    }

    // ---- 鉴权 ----

    /** 与小助手一致：hex(HMAC-SHA256(key=口令UTF8, msg=nonce字符串UTF8))。 */
    static String authHmacHex(String pairingCode, String nonce) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pairingCode.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] out = mac.doFinal(nonce.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(out.length * 2);
        for (byte b : out) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    // ---- NDJSON 收发 ----

    static byte[] encodeJsonLine(JSONObject obj) {
        return (obj.toString() + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** 逐行读 JSON 的小工具（控制连接与小助手连接共用）。 */
    static final class JsonLineReader {
        private final BufferedReader reader;

        JsonLineReader(InputStream in) {
            this.reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        /** 读一行并解析；EOF 返回 null；超长/坏 JSON 抛 IOException。 */
        JSONObject read() throws IOException {
            String line = reader.readLine();
            if (line == null) return null;
            if (line.length() > MAX_JSON_LINE) {
                throw new IOException("JSON 行过长 " + line.length());
            }
            if (line.trim().isEmpty()) return read();
            try {
                return new JSONObject(line);
            } catch (Exception e) {
                throw new IOException("JSON 解析失败: " + e.getMessage());
            }
        }
    }

    // ---- 小端读写（UDP 包头用） ----

    static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    static void putLe32(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static long le32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }
}
