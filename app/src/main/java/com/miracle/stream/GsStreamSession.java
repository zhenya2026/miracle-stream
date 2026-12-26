package com.miracle.stream;

import java.io.File;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;

/**
 * 星核模式一次串流会话的编排（与自研协议并存，双模式之一）：RTSP 协商 →
 * 备好视频/音频 socket → PLAY → 视频 ping + 音频 ping + 控制通道。
 * 退出时停全部线程/socket 并调 cancel。
 *
 * 星核模式限制：音频只 ping 保活 + 计数排空、不解码声音（setMuted 仅记录）；
 * 虚拟手柄经 CONTROLLER_MULTI(0x0C) 发送。键鼠/文字输入经
 * ControlChannel 输入消息注入。
 */
final class GsStreamSession implements StreamControl {
    private final File filesDir;
    private final String host;
    private final String sessionUrl;
    private final byte[] riKey;
    private final Probe.Logger logger;
    private final StreamControl.Callback callback;
    private final int fps;
    private final int bitrateKbps;

    private GsVideoReceiver video;
    private ControlChannel control;
    private DatagramSocket audioSocket;
    private Thread audioThread;
    private volatile boolean running;
    private volatile boolean audioPinging;
    private volatile boolean stopped;
    private volatile long audioPackets;
    private long lastIdrRequestMs;
    private volatile boolean muted;
    private volatile boolean gamepadWarned;

    GsStreamSession(File filesDir, String host, String sessionUrl, byte[] riKey,
                  Probe.Logger logger, StreamControl.Callback callback, int fps, int bitrateKbps) {
        this.fps = fps;
        this.bitrateKbps = bitrateKbps;
        this.filesDir = filesDir;
        this.host = host;
        this.sessionUrl = sessionUrl;
        this.riKey = riKey;
        this.logger = logger;
        this.callback = callback;
    }

    /** 在后台线程调用：协商 + 启动全部通道。失败抛异常，调用方负责 stop 清理。 */
    @Override
    public void start() throws Exception {
        running = true;
        callback.onStatus("正在和电脑协商…");
        Rtsp rtsp = new Rtsp(sessionUrl, host, riKey, logger, fps, bitrateKbps);
        Rtsp.Result result = rtsp.handshake();
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");
        callback.onStatus("协商完成，正在打开画面通道…");

        boolean videoEncrypted = (result.encryptionEnabled & Rtsp.ENC_VIDEO) != 0;
        boolean controlEncrypted = (result.encryptionEnabled & Rtsp.ENC_CONTROL_V2) != 0;

        video = new GsVideoReceiver(host, result.videoPort, result.videoPingPayload, riKey,
                videoEncrypted, logger, new GsVideoReceiver.Callback() {
            @Override
            public void onFrame(byte[] annexB, long frameIndex, boolean containsIdr) {
                callback.onFrame(annexB, frameIndex, containsIdr);
            }

            @Override
            public void onLoss() {
                requestIdrThrottled();
            }
        });
        video.start();
        startAudio(result);
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");

        rtsp.play();
        if (stopped) throw new IllegalStateException("用户已退出，取消串流");

        video.startPing();
        audioPinging = true;

        control = new ControlChannel(host, result.controlPort, result.connectData, riKey,
                controlEncrypted, logger, new ControlChannel.Callback() {
            @Override
            public void onConnected() {
                logger.log("控制通道已连通");
                // 主机可能在我们备好前就发过首个 IDR，连通后主动要一帧
                requestIdrThrottled();
            }

            @Override
            public void onMessage(int type, byte[] payload) {
                // 星核模式只记录（ControlChannel 内已限频日志）；输入为上行注入，反馈类消息暂不处理
            }

            @Override
            public void onTerminated(int code) {
                if (!stopped) callback.onTerminated("电脑已结束串流（code=" + code + "）");
            }

            @Override
            public void onDisconnected(String reason) {
                if (!stopped) callback.onError(reason);
            }
        });
        control.start();
        callback.onStatus("等待第一帧画面…");
    }

    /** 音频 socket：ping 保活 + 排空计数。星核模式不解码声音。 */
    private void startAudio(Rtsp.Result result) throws Exception {
        audioSocket = GsVideoReceiver.bindClientSocket(50000, logger, "audio", host);
        audioSocket.setSoTimeout(100);
        final byte[] pingPayload = GsVideoReceiver.normalizePingPayload(
                result.audioPingPayload, logger, "audio");
        final int audioPort = result.audioPort;
        audioThread = new Thread(() -> {
            byte[] ping = new byte[20];
            System.arraycopy(pingPayload, 0, ping, 0, 16);
            long seq = 1;
            long lastPingMs = 0;
            byte[] buf = new byte[2048];
            try {
                InetAddress addr = InetAddress.getByName(host);
                while (running) {
                    long now = System.currentTimeMillis();
                    if (audioPinging && now - lastPingMs >= 500) {
                        lastPingMs = now;
                        Crypto.putBe32(ping, 16, seq++);
                        try {
                            audioSocket.send(new DatagramPacket(ping, ping.length, addr, audioPort));
                        } catch (Exception e) {
                            if (running) logger.log("audio ping 发送失败: " + e);
                        }
                    }
                    try {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        audioSocket.receive(packet);
                        audioPackets++;
                        if (audioPackets == 1) {
                            logger.log("audio 收到第一个音频包 " + packet.getLength()
                                    + " 字节（星核模式不解码）");
                        }
                    } catch (SocketTimeoutException ignored) {
                        // 继续循环发 ping
                    }
                }
            } catch (Exception e) {
                if (running) logger.log("audio 线程异常: " + e);
            }
        }, "audio-ping");
        audioThread.setDaemon(true);
        audioThread.start();
        logger.log("音频保活就绪 本地端口=" + audioSocket.getLocalPort()
                + " 主机=" + host + ":" + audioPort);
    }

    @Override
    public void requestIdrThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastIdrRequestMs < 1000) return; // IDR 节流 1 秒：丢帧拖影尽快恢复
        lastIdrRequestMs = now;
        if (control != null) control.requestIdr();
    }

    // ---------- 输入（0x0206 负载：BE32 size | LE32 magic | body） ----------
    private byte[] inputPacket(int magic, byte[] body) {
        byte[] p = new byte[8 + body.length];
        Crypto.putBe32(p, 0, 4 + body.length);
        Crypto.putLe32(p, 4, magic);
        System.arraycopy(body, 0, p, 8, body.length);
        return p;
    }
    private void sendInput(int magic, byte[] body) {
        if (control != null) control.sendInput(inputPacket(magic, body));
    }
    // 移动合并：ENet 可靠通道逐事件发送会排队，点击被移动堵住（时灵时不灵）
    private int pendRelDx, pendRelDy;
    private int pendAbsX, pendAbsY, pendAbsW, pendAbsH;
    private boolean pendAbs;
    private long lastMoveSentMs;

    private synchronized void flushMovesLocked(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastMoveSentMs < 8) return;
        if (pendAbs) {
            byte[] b = new byte[10];
            Crypto.putBe16(b, 0, clamp16(pendAbsX));
            Crypto.putBe16(b, 2, clamp16(pendAbsY));
            Crypto.putBe16(b, 6, clamp16(pendAbsW - 1));
            Crypto.putBe16(b, 8, clamp16(pendAbsH - 1));
            sendInput(5, b);
            pendAbs = false;
            lastMoveSentMs = now;
        }
        if (pendRelDx != 0 || pendRelDy != 0) {
            byte[] b = new byte[4];
            Crypto.putBe16(b, 0, clamp16(pendRelDx));
            Crypto.putBe16(b, 2, clamp16(pendRelDy));
            sendInput(7, b);
            pendRelDx = 0; pendRelDy = 0;
            lastMoveSentMs = now;
        }
    }

    @Override
    public void mouseMoveRel(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        synchronized (this) {
            pendRelDx += dx; pendRelDy += dy;
            flushMovesLocked(false);
        }
    }
    @Override
    public void mouseMoveAbs(int x, int y, int width, int height) {
        synchronized (this) {
            pendAbsX = x; pendAbsY = y; pendAbsW = width; pendAbsH = height;
            pendAbs = true;
            flushMovesLocked(false);
        }
    }
    @Override
    public void mouseButton(boolean down, int button) { // 1左 2中 3右
        synchronized (this) {
            flushMovesLocked(true); // 点击前先定位
        }
        sendInput(down ? 8 : 9, new byte[]{(byte) button});
    }
    @Override
    public void mouseScroll(int amount) { // 1/120 轮单位，正=上滚
        if (amount == 0) return;
        byte[] b = new byte[6];
        Crypto.putBe16(b, 0, clamp16(amount)); Crypto.putBe16(b, 2, clamp16(amount));
        sendInput(10, b);
    }
    private static int clamp16(int v) { return Math.max(-32768, Math.min(32767, v)); }

    // 键盘（KEY_DOWN=3 / KEY_UP=4）：body = keyCode BE16(0x8000|VK) | modifiers u8 | zero BE16
    // modifiers: Shift=0x01 Ctrl=0x02 Alt=0x04 Meta=0x08（社区公开协议笔记）
    @Override
    public void keyEvent(int vkCode, boolean down, int modifiers) {
        byte[] b = new byte[5];
        Crypto.putBe16(b, 0, 0x8000 | (vkCode & 0xFF));
        b[2] = (byte) modifiers;
        sendInput(down ? 3 : 4, b);
    }
    @Override
    public void keyTap(int vkCode, int modifiers) {
        if (modifiers == 0) {
            keyEvent(vkCode, true, 0);
            keyEvent(vkCode, false, 0);
            return;
        }
        // 星核/Sunshine 只看 modifiers 位时 Win 组合键（Win+D/Win+Tab）不生效，
        // 必须显式发送修饰键实体事件（Win=0x5B），并留间隔再松开。
        new Thread(() -> {
            int[][] mods = {{0x02, 0xA2}, {0x01, 0xA0}, {0x04, 0xA4}, {0x08, 0x5B}}; // 左Ctrl/左Shift/左Alt/Win，Ctrl+Shift+Esc 需具体键码
            for (int[] m : mods) {
                if ((modifiers & m[0]) != 0) keyEvent(m[1], true, modifiers);
            }
            try { Thread.sleep(30); } catch (InterruptedException ignored) { }
            keyEvent(vkCode, true, modifiers);
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            keyEvent(vkCode, false, modifiers);
            for (int i = mods.length - 1; i >= 0; i--) {
                if ((modifiers & mods[i][0]) != 0) keyEvent(mods[i][1], false, 0);
            }
        }, "gs-key-tap").start();
    }
    /** UTF8_TEXT(0x17)：提交的文字（含中文 IME 上屏）整段发送，分片防超长。 */
    @Override
    public void sendUtf8Text(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            byte[] bytes = text.getBytes("UTF-8");
            int off = 0;
            while (off < bytes.length) {
                int len = Math.min(128, bytes.length - off);
                // 不切断多字节字符：回退到字符边界
                while (off + len < bytes.length && (bytes[off + len] & 0xC0) == 0x80) len--;
                byte[] chunk = new byte[len];
                System.arraycopy(bytes, off, chunk, 0, len);
                sendInput(0x17, chunk);
                off += len;
            }
            logger.log("input 已发送文字 " + text.length() + " 字");
        } catch (Exception e) {
            logger.log("input 文字发送失败: " + e);
        }
    }

    @Override
    public boolean isControlConnected() {
        return control != null && control.isConnected();
    }

    GsVideoReceiver video() {
        return video;
    }

    @Override
    public long audioPackets() {
        return audioPackets;
    }

    /**
     * 干净退出：停 ping/控制/收包、关 socket；cancelSession 为 true 时后台调
     * NVHTTP cancel 结束主机端会话。幂等，可从 UI 线程调。
     */
    @Override
    public void stop(boolean cancelSession) {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
        }
        running = false;
        audioPinging = false;
        if (control != null) control.stop();
        if (video != null) video.stop();
        if (audioSocket != null) audioSocket.close();
        if (audioThread != null) audioThread.interrupt();
        logger.log("串流通道已停（audioPackets=" + audioPackets + "）");
        if (cancelSession) {
            Thread t = new Thread(() -> {
                try {
                    GsProbe probe = new GsProbe(filesDir, logger);
                    probe.host = host;
                    probe.cancel();
                } catch (Exception e) {
                    logger.log("cancel 会话失败: " + e.getMessage());
                }
            }, "session-cancel");
            t.setDaemon(true);
            t.start();
        }
    }

    /** 虚拟手柄：CONTROLLER_MULTI(0x0C) 旧版兼容格式（社区公开协议笔记）。
     *  body=LE16 0x1A|LE16 控制器号0|LE16 activeMask1|LE16 0x14|LE16 按键位|
     *  u8 LT|u8 RT|LE16 左摇杆X/Y|LE16 右摇杆X/Y|LE32 0x9C|LE16 0x55。
     *  按键位为 XInput 标准位（与 GamepadOverlay 一致），摇杆上推为正。 */
    @Override
    public void gamepadState(int buttons, float lx, float ly, float rx, float ry,
                             float lt, float rt) {
        byte[] b = new byte[26];
        Crypto.putLe16(b, 0, 0x1A);
        Crypto.putLe16(b, 2, 0);
        Crypto.putLe16(b, 4, 1);
        Crypto.putLe16(b, 6, 0x14);
        Crypto.putLe16(b, 8, buttons & 0xFFFF);
        b[10] = (byte) Math.round(clamp01(lt) * 255);
        b[11] = (byte) Math.round(clamp01(rt) * 255);
        Crypto.putLe16(b, 12, axis(lx));
        Crypto.putLe16(b, 14, axis(ly));
        Crypto.putLe16(b, 16, axis(rx));
        Crypto.putLe16(b, 18, axis(ry));
        Crypto.putLe32(b, 20, 0x9C);
        Crypto.putLe16(b, 24, 0x55);
        sendInput(0x0C, b);
        if (!gamepadWarned) {
            gamepadWarned = true;
            logger.log("虚拟手柄状态已发送（星核模式 CONTROLLER_MULTI）");
        }
    }
    private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }
    private static int axis(float v) {
        return clamp16(Math.round(Math.max(-1f, Math.min(1f, v)) * 32767));
    }

    /** 星核模式暂不解码声音：仅记录静音状态。 */
    @Override
    public void setMuted(boolean muted) {
        this.muted = muted;
        logger.log("星核模式暂不解码声音，静音状态已记录 muted=" + muted);
    }

    boolean isMuted() {
        return muted;
    }

    @Override
    public long videoPackets() {
        GsVideoReceiver v = video;
        return v != null ? v.packets : 0;
    }

    @Override
    public long videoFrames() {
        GsVideoReceiver v = video;
        return v != null ? v.framesComplete : 0;
    }

    @Override
    public long videoDropped() {
        GsVideoReceiver v = video;
        return v != null ? v.framesDropped : 0;
    }
}
