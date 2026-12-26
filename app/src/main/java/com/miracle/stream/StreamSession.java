package com.miracle.stream;

import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 一次串流会话的编排（自研协议，见 {@link Protocol}）：
 * TCP 控制连接（配对口令 HMAC 鉴权 → start_stream 协商分辨率/帧率/码率）+
 * UDP 视频（{@link VideoReceiver}）+ UDP 音频（{@link AudioReceiver}）+
 * 键鼠/键盘/文字/手柄输入（TCP JSON，鼠标相对移动与手柄限频合并）。
 *
 * 与电脑小助手合并：同一 TCP 端口、同一鉴权、同一 NDJSON 分帧。小命令
 * （剪贴板/关机等）可经 {@link #sendControlMessage} 走本连接，电脑回的消息
 * 经 {@link ControlListener} 转交；文件/麦克风按小助手约定另开独立连接，
 * 不堵输入通道。
 *
 * UI 回调接口与旧版一致。构造参数兼容旧调用：sessionUrl 可传配对口令本身，
 * 或 miracle://host:port?code=口令。
 * 新代码建议用带 pairingCode/width/height 的构造。
 */
final class StreamSession implements StreamControl {
    /** 兼容旧引用；新代码用 {@link StreamControl.Callback}。 */
    interface Callback extends StreamControl.Callback {
    }

    /** 电脑经控制连接发来的、非串流核心消息（剪贴板/ok/error 等）转交处。 */
    interface ControlListener {
        void onControlMessage(JSONObject msg);
    }

    private static final long MOUSE_FLUSH_MS = 4;   // 相对移动合并 ≈120Hz，降输入延迟
    private static final long GAMEPAD_FLUSH_MS = 8;  // 手柄合并 125Hz
    private static final long GAMEPAD_KEEPALIVE_MS = 1000;
    private static final long PING_INTERVAL_MS = 5000;

    private final String host;
    private final int controlPort;
    private final String pairingCode;
    private final Probe.Logger logger;
    private final StreamControl.Callback callback;
    private volatile int width;
    private volatile int height;
    private volatile int fps;
    private volatile int bitrateKbps;
    private final boolean preferHevc;
    private final boolean preferHdr;

    private VideoReceiver video;
    private AudioReceiver audio;
    private boolean muted;
    private Socket controlSocket;
    private OutputStream controlOut;
    private final BlockingQueue<byte[]> outQueue = new LinkedBlockingQueue<>();
    /** 输入专用优先队列：剪贴板大文本等普通消息不能堵住键鼠（时灵时不灵）。 */
    private final BlockingQueue<byte[]> inputQueue = new LinkedBlockingQueue<>();
    private static final byte[] POISON = new byte[0];
    private Thread writerThread;
    private Thread readerThread;
    private Thread tickThread;

    private volatile boolean running;
    private volatile boolean stopped;
    private volatile boolean controlConnected;
    private volatile int sessionId;
    private volatile ControlListener controlListener;
    private long lastIdrRequestMs;
    private long lastPingMs;

    // 鼠标绝对定位合并（触屏滑动每事件一条会堵控制通道）
    private int pendingAbsX, pendingAbsY, pendingAbsW, pendingAbsH;
    private boolean pendingAbs;
    private long lastAbsFlushMs;

    // 鼠标相对移动合并
    private int pendingDx;
    private int pendingDy;
    private long lastMouseFlushMs;

    // 手柄状态合并/去重（量化后的整型状态）
    private boolean gamepadDirty;
    private boolean gamepadEverSent;
    private int gpButtons;
    private int gpLx;
    private int gpLy;
    private int gpRx;
    private int gpRy;
    private int gpLt;
    private int gpRt;
    private long lastGamepadFlushMs;
    private long lastGamepadSentMs;
    private String lastGamepadJson;


    StreamSession(String host, String pairingCode, int width, int height,
                  Probe.Logger logger, StreamControl.Callback callback, int fps, int bitrateKbps) {
        this(host, pairingCode, width, height, logger, callback, fps, bitrateKbps, false, false);
    }

    StreamSession(String host, String pairingCode, int width, int height,
                  Probe.Logger logger, StreamControl.Callback callback, int fps, int bitrateKbps,
                  boolean preferHevc, boolean preferHdr) {
        // host 可带端口 host:port（公网直连改端口时用），默认协议端口
        ControlEndpoint endpoint = new ControlEndpoint(host);
        this.host = endpoint.host;
        this.controlPort = endpoint.port;
        this.pairingCode = pairingCode == null ? "" : pairingCode.trim();
        this.width = width > 0 ? width : Protocol.DEFAULT_WIDTH;
        this.height = height > 0 ? height : Protocol.DEFAULT_HEIGHT;
        this.logger = logger;
        this.callback = callback;
        this.fps = fps;
        this.bitrateKbps = bitrateKbps;
        this.preferHevc = preferHevc;
        this.preferHdr = preferHevc && preferHdr;
    }

    private static String parseCode(String sessionUrl) {
        if (sessionUrl == null) return "";
        String s = sessionUrl.trim();
        int idx = s.indexOf("code=");
        if (idx >= 0) {
            String rest = s.substring(idx + 5);
            int amp = rest.indexOf('&');
            return amp >= 0 ? rest.substring(0, amp) : rest;
        }
        // 纯口令（无 scheme）直接用；旧 rtspenc:// 等地址不含口令，返回空
        return s.contains("://") ? "" : s;
    }

    void setControlListener(ControlListener listener) {
        this.controlListener = listener;
    }

    /**
     * 在后台线程调用：绑 UDP 收包 → TCP 连接鉴权 → start_stream 协商 →
     * 开 ping 收媒体 → 起读写/节拍线程。失败抛异常，调用方负责 stop 清理。
     */
    @Override
    public void start() throws Exception {
        running = true;
        callback.onStatus("正在连接电脑…");

        video = new VideoReceiver(host, Protocol.UDP_VIDEO_PORT, logger,
                new VideoReceiver.Callback() {
                    @Override
                    public void onFrame(byte[] annexB, long frameIndex,
                                        boolean containsIdr) {
                        callback.onFrame(annexB, frameIndex, containsIdr);
                    }

                    @Override
                    public void onLoss() {
                        callback.onVideoLoss();
                        requestIdrThrottled();
                    }
                });
        video.start();
        synchronized (this) {
            audio = new AudioReceiver(host, Protocol.UDP_AUDIO_PORT, logger);
            audio.setMuted(muted);
        }
        audio.start();
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");

        controlSocket = new Socket();
        LanNetwork.bind(controlSocket, host);
        controlSocket.connect(new InetSocketAddress(host, controlPort), 5000);
        controlSocket.setTcpNoDelay(true);
        controlSocket.setSoTimeout(10000);
        controlOut = controlSocket.getOutputStream();
        Protocol.JsonLineReader reader =
                new Protocol.JsonLineReader(controlSocket.getInputStream());

        JSONObject hello = reader.read();
        if (hello == null || !Protocol.MSG_HELLO.equals(hello.optString("type"))) {
            throw new IllegalStateException("主机未返回握手响应（目标设备可能不是奇迹串流主机）"
                    + (hello == null ? "" : " 收到: " + hello));
        }
        String nonce = hello.optString("nonce", "");
        if (pairingCode.isEmpty()) {
            logger.log("警告：没有配对口令，鉴权大概率被电脑拒绝（请在连接页填口令）");
        }
        JSONObject auth = new JSONObject();
        auth.put("type", Protocol.MSG_AUTH);
        auth.put("kind", pairingCode.matches("\\d{6}") ? "pin" : "token");
        auth.put("hmac", Protocol.authHmacHex(pairingCode, nonce));
        writeNow(auth);
        JSONObject authReply = reader.read();
        if (authReply == null
                || !Protocol.MSG_AUTH_OK.equals(authReply.optString("type"))) {
            String msg = authReply == null ? "连接被关"
                    : authReply.optString("message", authReply.toString());
            throw new IllegalStateException("配对口令鉴权失败：" + msg);
        }
        logger.log("控制通道鉴权通过 " + host + ":" + controlPort);
        callback.onStatus("已连上电脑，正在协商画面…");
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");

        JSONObject start = new JSONObject();
        start.put("type", Protocol.MSG_START_STREAM);
        start.put("width", width);
        start.put("height", height);
        start.put("fps", fps);
        start.put("bitrate_kbps", bitrateKbps);
        JSONObject videoCfg = new JSONObject();
        videoCfg.put("codec", preferHevc ? "hevc" : "h264");
        videoCfg.put("hdr", preferHdr);
        videoCfg.put("format", "annexb");
        videoCfg.put("fec", "rs");
        videoCfg.put("max_frag_payload", Protocol.MAX_FRAG_PAYLOAD);
        start.put("video", videoCfg);
        JSONObject audioCfg = new JSONObject();
        audioCfg.put("codec", "opus");
        audioCfg.put("sample_rate", Protocol.AUDIO_SAMPLE_RATE);
        audioCfg.put("channels", Protocol.AUDIO_CHANNELS);
        audioCfg.put("frame_ms", Protocol.AUDIO_FRAME_MS);
        start.put("audio", audioCfg);
        start.put("client_udp_video_port", video.localPort());
        start.put("client_udp_audio_port", audio.localPort());
        writeNow(start);

        JSONObject started = reader.read();
        if (started == null
                || !Protocol.MSG_STREAM_STARTED.equals(started.optString("type"))) {
            String msg = started == null ? "连接被关"
                    : started.optString("message", started.toString());
            throw new IllegalStateException("电脑拒绝开始串流：" + msg);
        }
        sessionId = started.optInt("session_id", 0);
        String actualCodec = started.optString("codec", "h264");
        boolean actualHdr = started.optBoolean("hdr", false);
        callback.onVideoFormat(actualCodec, actualHdr);
        JSONObject cursor = started.optJSONObject("cursor");
        if (cursor != null) {
            callback.onCursorSync(cursor.optDouble("x", 0.5), cursor.optDouble("y", 0.5),
                    cursor.optInt("desktop_w", 0), cursor.optInt("desktop_h", 0));
        }
        logger.log("协商完成 session_id=" + sessionId
                + " codec=" + actualCodec + (actualHdr ? " HDR10" : " SDR")
                + " 实际 " + started.optInt("width", width) + "x"
                + started.optInt("height", height) + "x"
                + started.optInt("fps", fps) + " 码率"
                + started.optInt("bitrate_kbps", bitrateKbps) + "Kbps");
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");

        controlSocket.setSoTimeout(0);
        controlConnected = true;
        video.startPing(sessionId);
        audio.startPing(sessionId);

        writerThread = new Thread(this::writerLoop, "control-write");
        writerThread.setDaemon(true);
        writerThread.start();
        readerThread = new Thread(() -> readerLoop(reader), "control-read");
        readerThread.setDaemon(true);
        readerThread.start();
        tickThread = new Thread(this::tickLoop, "control-tick");
        tickThread.setDaemon(true);
        tickThread.start();
        lastPingMs = System.currentTimeMillis();
        // 订阅电脑前台窗口变化：按游戏自动切手柄布局（消息转交 ControlListener）
        send(Protocol.MSG_WATCH_FOREGROUND);
        callback.onStatus("等待第一帧画面…");
        requestIdrThrottled();
    }

    private void writeNow(JSONObject msg) throws Exception {
        controlOut.write(Protocol.encodeJsonLine(msg));
        controlOut.flush();
    }

    /** 任意线程可调：入队后由写线程发出（UI 线程不碰 socket）。 */
    @Override
    public boolean reconfigure(int width, int height, int fps, int bitrateKbps) {
        if (!controlConnected || stopped) return false;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "reconfigure");
            if (width > 0) msg.put("width", width);
            if (height > 0) msg.put("height", height);
            if (fps > 0) msg.put("fps", fps);
            if (bitrateKbps > 0) msg.put("bitrate_kbps", bitrateKbps);
            sendControlMessage(msg);
            if (width > 0) this.width = width;
            if (height > 0) this.height = height;
            if (fps > 0) this.fps = fps;
            if (bitrateKbps > 0) this.bitrateKbps = bitrateKbps;
            logger.log("已请求实时调整 " + width + "x" + height + "x" + fps
                    + " 码率" + bitrateKbps);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean requestDesktopResolutions() {
        if (!controlConnected || stopped) return false;
        send("list_resolutions");
        return true;
    }

    public boolean setDesktopResolution(int w, int h) {
        if (!controlConnected || stopped || w <= 0 || h <= 0) return false;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "set_desktop_res");
            msg.put("width", w);
            msg.put("height", h);
            sendControlMessage(msg);
            this.width = w;
            this.height = h;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    void sendControlMessage(JSONObject msg) {
        if (controlConnected && !stopped) outQueue.offer(Protocol.encodeJsonLine(msg));
    }

    private void sendInputMessage(JSONObject msg) {
        if (controlConnected && !stopped) inputQueue.offer(Protocol.encodeJsonLine(msg));
    }

    private void send(String type) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", type);
            sendControlMessage(msg);
        } catch (Exception ignored) {
            // JSONObject.put 对 String 不会抛，兜底
        }
    }

    private void writerLoop() {
        try {
            while (true) {
                byte[] line = inputQueue.poll();
                if (line == null) {
                    line = outQueue.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (line == null) continue;
                }
                if (line == POISON) break;
                controlOut.write(line);
                controlOut.flush();
                // 一次排空输入队列，减少逐条 flush 的系统调用
                byte[] extra;
                while ((extra = inputQueue.poll()) != null) {
                    if (extra == POISON) return;
                    controlOut.write(extra);
                }
                controlOut.flush();
            }
        } catch (InterruptedException ignored) {
            // stop() 中断
        } catch (Exception e) {
            if (running && !stopped) {
                logger.log("control 写失败: " + e);
                callback.onError("与电脑的连接断了（写失败）");
            }
        }
    }

    private void readerLoop(Protocol.JsonLineReader reader) {
        try {
            JSONObject msg;
            while (running && (msg = reader.read()) != null) {
                String type = msg.optString("type", "");
                switch (type) {
                    case Protocol.MSG_PONG:
                        JSONObject pos = msg.optJSONObject("cursor");
                        if (pos != null) {
                            callback.onCursorSync(pos.optDouble("x", 0.5), pos.optDouble("y", 0.5),
                                    pos.optInt("desktop_w"), pos.optInt("desktop_h"));
                        }
                        break;
                    case Protocol.MSG_STREAM_ENDED:
                        if (!stopped) {
                            callback.onTerminated("电脑已结束串流"
                                    + (msg.has("reason")
                                    ? "（" + msg.optString("reason") + "）" : ""));
                        }
                        return;
                    case "stream_reconfigured":
                        JSONObject rpos = msg.optJSONObject("cursor");
                        if (rpos != null) {
                            callback.onCursorSync(rpos.optDouble("x", 0.5), rpos.optDouble("y", 0.5),
                                    rpos.optInt("desktop_w"), rpos.optInt("desktop_h"));
                        }
                        forwardToListener(msg);
                        break;
                    case Protocol.MSG_ERROR:
                        logger.log("control 电脑报错 code=" + msg.optString("code")
                                + " " + msg.optString("message"));
                        forwardToListener(msg);
                        break;
                    default:
                        // 剪贴板/ok/stats 等：转交小助手侧处理，没有监听者只记日志
                        if (!forwardToListener(msg)) {
                            logger.log("control 收到消息 type=" + type);
                        }
                        break;
                }
            }
            if (running && !stopped) {
                callback.onError("与电脑的连接断了");
            }
        } catch (Exception e) {
            if (running && !stopped) {
                logger.log("control 读失败: " + e);
                callback.onError("与电脑的连接断了（读失败）");
            }
        } finally {
            controlConnected = false;
        }
    }

    private boolean forwardToListener(JSONObject msg) {
        ControlListener listener = controlListener;
        if (listener == null) return false;
        try {
            listener.onControlMessage(msg);
        } catch (Exception e) {
            logger.log("control 监听者处理异常: " + e);
        }
        return true;
    }

    /** 节拍线程：合并刷鼠标/手柄、控制保活 ping。 */
    private void tickLoop() {
        while (running && !stopped) {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                break;
            }
            long now = System.currentTimeMillis();
            flushMouseIfDue(now);
            flushAbsIfDue(now);
            flushGamepadIfDue(now);
            if (controlConnected && now - lastPingMs >= PING_INTERVAL_MS) {
                lastPingMs = now;
                send(Protocol.MSG_PING);
            }
        }
    }

    @Override
    public void requestIdrThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastIdrRequestMs < 400) return; // IDR 节流 400ms：丢帧残影尽快清（主机侧另有 700ms 节流防重启风暴）
        lastIdrRequestMs = now;
        if (controlConnected) {
            send(Protocol.MSG_REQUEST_IDR);
            logger.log("control 已请求 IDR");
        }
    }

    // ---------- 输入（JSON，字段约定见 Protocol） ----------

    @Override
    public void mouseMoveRel(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        synchronized (this) {
            pendingDx += dx;
            pendingDy += dy;
        }
        flushMouseIfDue(System.currentTimeMillis());
    }

    private synchronized void flushMouseIfDue(long now) {
        int dx;
        int dy;
        if (pendingDx == 0 && pendingDy == 0) return;
        if (now - lastMouseFlushMs < MOUSE_FLUSH_MS) return;
        dx = pendingDx;
        dy = pendingDy;
        pendingDx = 0;
        pendingDy = 0;
        lastMouseFlushMs = now;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_MOUSE_MOVE_REL);
            msg.put("dx", dx);
            msg.put("dy", dy);
            sendInputMessage(msg);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void mouseMoveAbs(int x, int y, int width, int height) {
        synchronized (this) {
            pendingAbsX = x; pendingAbsY = y;
            pendingAbsW = width; pendingAbsH = height;
            pendingAbs = true;
        }
        flushAbsIfDue(System.currentTimeMillis());
    }

    private synchronized void flushAbsIfDue(long now) {
        int x, y, w, h;
        if (!pendingAbs || now - lastAbsFlushMs < MOUSE_FLUSH_MS) return;
        x = pendingAbsX; y = pendingAbsY; w = pendingAbsW; h = pendingAbsH;
        pendingAbs = false;
        lastAbsFlushMs = now;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_MOUSE_MOVE_ABS);
            msg.put("x", x);
            msg.put("y", y);
            msg.put("width", w);
            msg.put("height", h);
            sendInputMessage(msg);
        } catch (Exception ignored) {
        }
    }

    private void flushAbsNow() {
        synchronized (this) {
            lastAbsFlushMs = 0;
        }
        flushAbsIfDue(System.currentTimeMillis());
    }

    @Override
    public synchronized void mouseButton(boolean down, int button) { // 1左 2中 3右 4/5侧键
        flushMouseNow();
        flushAbsNow(); // 点击前先把光标定位消息发出，防点到旧位置
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_MOUSE_BUTTON);
            msg.put("button", button);
            msg.put("down", down);
            sendInputMessage(msg);
        } catch (Exception ignored) {
        }
    }

    private void flushMouseNow() {
        synchronized (this) {
            lastMouseFlushMs = 0;
        }
        flushMouseIfDue(System.currentTimeMillis());
    }

    @Override
    public void mouseScroll(int amount) { // 120=一格，正=上滚
        if (amount == 0) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_MOUSE_SCROLL);
            msg.put("amount", amount);
            sendInputMessage(msg);
        } catch (Exception ignored) {
        }
    }

    // 键盘：vk=Windows 虚拟键码，modifiers Shift=1 Ctrl=2 Alt=4 Meta=8
    @Override
    public void keyEvent(int vkCode, boolean down, int modifiers) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_KEY);
            msg.put("vk", vkCode & 0xFF);
            msg.put("down", down);
            msg.put("modifiers", modifiers);
            sendInputMessage(msg);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void keyTap(int vkCode, int modifiers) {
        if (modifiers == 0) {
            keyEvent(vkCode, true, 0);
            keyEvent(vkCode, false, 0);
            return;
        }
        // 系统快捷键（Win+D/Win+Tab 等）：按下后留间隔再松开，
        // 立即 down/up 会被 Windows 外壳当作无效组合键吞掉。
        new Thread(() -> {
            keyEvent(vkCode, true, modifiers);
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            keyEvent(vkCode, false, modifiers);
        }, "key-tap").start();
    }

    /** 文字整段发送（含中文 IME 上屏），计算机端用 Unicode 注入。 */
    @Override
    public void sendUtf8Text(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", Protocol.MSG_TEXT);
            msg.put("text", text);
            sendInputMessage(msg);
            logger.log("input 已发送文字 " + text.length() + " 字");
        } catch (Exception e) {
            logger.log("input 文字发送失败: " + e);
        }
    }

    /**
     * 手柄状态：buttons 位定义见 Protocol.BTN_*；摇杆 -1..1（lx 右正、ly 上正，
     * 屏幕坐标需自行取反 ly），扳机 0..1。50Hz 限频合并，量化后状态不变不发，
     * 1 秒保活重发一次防计算机端误判掉线/按键卡住。
     */
    @Override
    public void gamepadState(int buttons, float lx, float ly, float rx, float ry,
                      float lt, float rt) {
        int qLx = quantizeStick(lx);
        int qLy = quantizeStick(ly);
        int qRx = quantizeStick(rx);
        int qRy = quantizeStick(ry);
        int qLt = quantizeTrigger(lt);
        int qRt = quantizeTrigger(rt);
        synchronized (this) {
            if (buttons == gpButtons && qLx == gpLx && qLy == gpLy
                    && qRx == gpRx && qRy == gpRy && qLt == gpLt && qRt == gpRt
                    && gamepadEverSent) {
                return; // 状态不变不发（保活由节拍线程负责）
            }
            gpButtons = buttons;
            gpLx = qLx;
            gpLy = qLy;
            gpRx = qRx;
            gpRy = qRy;
            gpLt = qLt;
            gpRt = qRt;
            gamepadDirty = true;
        }
        flushGamepadIfDue(System.currentTimeMillis());
    }

    private static int quantizeStick(float v) {
        if (Float.isNaN(v)) v = 0;
        v = Math.max(-1f, Math.min(1f, v));
        return Math.round(v * 32767f);
    }

    private static int quantizeTrigger(float v) {
        if (Float.isNaN(v)) v = 0;
        v = Math.max(0f, Math.min(1f, v));
        return Math.round(v * 255f);
    }

    private synchronized void flushGamepadIfDue(long now) {
        JSONObject msg;
        boolean active = (gpButtons | gpLx | gpLy | gpRx | gpRy | gpLt | gpRt) != 0;
        boolean keepalive = active && gamepadEverSent && !gamepadDirty
                && now - lastGamepadSentMs >= GAMEPAD_KEEPALIVE_MS;
        if (!gamepadDirty && !keepalive) return;
        if (gamepadDirty && now - lastGamepadFlushMs < GAMEPAD_FLUSH_MS
                && gamepadEverSent) {
            return; // 限频，节拍线程稍后刷
        }
        try {
            msg = new JSONObject();
            msg.put("type", Protocol.MSG_GAMEPAD);
            msg.put("buttons", gpButtons);
            msg.put("lx", gpLx);
            msg.put("ly", gpLy);
            msg.put("rx", gpRx);
            msg.put("ry", gpRy);
            msg.put("lt", gpLt);
            msg.put("rt", gpRt);
        } catch (Exception e) {
            return;
        }
        String json = msg.toString();
        if (!keepalive && json.equals(lastGamepadJson)) {
            gamepadDirty = false;
            return;
        }
        lastGamepadJson = json;
        gamepadDirty = false;
        gamepadEverSent = true;
        lastGamepadFlushMs = now;
        lastGamepadSentMs = now;
        sendInputMessage(msg);
    }

    // ---------- 状态/音频 ----------

    @Override
    public boolean isControlConnected() {
        return controlConnected;
    }

    VideoReceiver video() {
        return video;
    }

    AudioReceiver audio() {
        return audio;
    }

    int sessionId() {
        return sessionId;
    }

    @Override
    public synchronized void setMuted(boolean muted) {
        this.muted = muted;
        if (audio != null) audio.setMuted(muted);
    }

    @Override
    public long audioPackets() {
        return audio != null ? audio.packets() : 0;
    }

    @Override
    public long videoPackets() {
        VideoReceiver v = video;
        return v != null ? v.packets : 0;
    }

    @Override
    public long videoFrames() {
        VideoReceiver v = video;
        return v != null ? v.framesComplete : 0;
    }

    @Override
    public long videoDropped() {
        VideoReceiver v = video;
        return v != null ? v.framesDropped : 0;
    }

    /**
     * 干净退出：停节拍/收发、关 UDP、通知电脑 stop_stream 后关 TCP。幂等，
     * 可从 UI 线程调（关 socket 放后台线程，不阻塞 UI）。
     * cancelSession 旧参数保留兼容：true 时发 stop_stream 结束计算机端会话。
     */
    @Override
    public void stop(boolean cancelSession) {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
        }
        running = false;
        if (tickThread != null) tickThread.interrupt();
        if (video != null) video.stop();
        if (audio != null) audio.stop();
        logger.log("串流通道已停（audioPackets=" + audioPackets() + "）");
        boolean wasConnected = controlConnected;
        controlConnected = false;
        Thread closer = new Thread(() -> {
            try {
                if (wasConnected && controlOut != null) {
                    if (cancelSession) {
                        JSONObject stop = new JSONObject();
                        stop.put("type", Protocol.MSG_STOP_STREAM);
                        outQueue.offer(Protocol.encodeJsonLine(stop));
                    }
                    JSONObject bye = new JSONObject();
                    bye.put("type", Protocol.MSG_BYE);
                    outQueue.offer(Protocol.encodeJsonLine(bye));
                    outQueue.offer(POISON);
                    if (writerThread != null) writerThread.join(500);
                }
            } catch (Exception ignored) {
                // 退出路径，失败无所谓，电脑靠断开/超时回收
            } finally {
                try {
                    if (controlSocket != null) controlSocket.close();
                } catch (Exception ignored) {
                }
                if (readerThread != null) readerThread.interrupt();
                if (writerThread != null) writerThread.interrupt();
            }
        }, "session-close");
        closer.setDaemon(true);
        closer.start();
    }
}
