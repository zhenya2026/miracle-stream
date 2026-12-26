package com.miracle.stream;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 自研协议 UDP 视频接收 + 分片组帧。包格式见 {@link Protocol}（24 字节小端包头）。
 *
 * 流程：绑本地端口收包 → 协商拿到 session_id 后周期发 ping 包，电脑把视频回送到
 * ping 源地址。组帧：按 frame_id 收集 frag_index 分片，齐了拼成一整帧 AnnexB
 * 上交解码器；不完整帧（丢片）超时/被更新帧超越时丢弃计数并通知上层请求 IDR。
 * 优先用 FEC 和 NACK 恢复。只在实际跨过缺失帧时统计一次。
 */
final class VideoReceiver {
    interface Callback {
        void onFrame(byte[] annexB, long frameIndex, boolean containsIdr);

        /** 检测到丢帧（帧号跳变或不完整帧被弃），上层应请求 IDR（自带限频）。 */
        void onLoss();
    }

    private static final int MAX_PACKET = 2048;
    private static final int MAX_FRAGS = 512;

    private final String host;
    private final int serverPort;
    private final Probe.Logger logger;
    private final Callback callback;

    private DatagramSocket socket;
    private volatile boolean running;
    private volatile boolean pinging;
    private volatile int sessionId;
    private Thread recvThread;
    private Thread pingThread;

    // 统计（UI 状态行用）
    volatile long packets;
    volatile long bytesIn;
    volatile long framesComplete;
    volatile long framesDropped;
    volatile long lastFrameAtMs;

    private long lastDeliveredFrame = -1;
    private boolean haveDelivered;
    private long lastDropLogMs;
    private long lastBadPacketLogMs;
    private long lastStatsMs;
    private long statsPackets;
    private long statsFrames;
    private long statsDropped;
    private long statsBytes;
    private boolean firstPacketLogged;

    private static final class FrameAsm {
        final long frameId;
        final long firstSeenMs = System.currentTimeMillis();
        final byte[][] frags;
        final java.util.Map<Integer, byte[]> parity = new HashMap<>();
        final java.util.Map<Integer, Integer> parityLastLen = new HashMap<>();
        int received;
        boolean keyframe;
        long readyAtMs;
        long lastNackMs;
        int nackCount;

        FrameAsm(long frameId, int fragCount) {
            this.frameId = frameId;
            this.frags = new byte[fragCount][];
        }
    }

    private final Map<Long, FrameAsm> pending = new HashMap<>();
    /** 已组齐但等前序帧（NACK 重传中）的帧，有序交付防 P 帧引用丢失帧拖影。 */
    private final Map<Long, FrameAsm> ready = new HashMap<>();
    private InetAddress hostAddr;
    private long lossNotifiedFor = Long.MIN_VALUE; // 已为哪个缺口报过丢帧（防重复要 IDR）
    volatile long nackSent;
    volatile long nackRecovered;

    VideoReceiver(String host, int serverPort, Probe.Logger logger, Callback callback) {
        this.host = host;
        this.serverPort = serverPort;
        this.logger = logger;
        this.callback = callback;
    }

    /** 绑 socket 并开始收包（协商前调用，避免错过首帧）；ping 由 startPing 单独开。 */
    void start() throws Exception {
        socket = bindClientSocket(Protocol.CLIENT_UDP_VIDEO_PORT, logger, "video", host);
        try {
            socket.setReceiveBufferSize(4 << 20);
        } catch (Exception ignored) {
            // 个别机型不让调大，忽略
        }
        socket.setSoTimeout(5); // 短超时驱动 NACK/有序交付定时检查（5ms 降丢包恢复延迟）
        running = true;
        recvThread = new Thread(this::recvLoop, "video-recv");
        recvThread.setDaemon(true);
        recvThread.setPriority(Thread.MAX_PRIORITY); // 收包线程最高优先级，防调度延迟溢出缓冲
        recvThread.start();
        logger.log("视频接收就绪 本地端口=" + socket.getLocalPort() + " 接收缓冲=" + socket.getReceiveBufferSize()
                + " 电脑=" + host + ":" + serverPort);
    }

    int localPort() {
        return socket != null ? socket.getLocalPort() : 0;
    }

    /** 协商完成、拿到 session_id 后调用：周期 ping 让电脑知道回送地址。 */
    void startPing(int sessionId) {
        this.sessionId = sessionId;
        try {
            hostAddr = InetAddress.getByName(host);
        } catch (Exception ignored) {
        }
        if (pinging) return;
        pinging = true;
        pingThread = new Thread(this::pingLoop, "video-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    void stop() {
        running = false;
        pinging = false;
        if (socket != null) socket.close();
        if (pingThread != null) pingThread.interrupt();
        if (recvThread != null) recvThread.interrupt();
    }

    static DatagramSocket bindClientSocket(int preferredPort, Probe.Logger logger, String what,
            String host)
            throws Exception {
        try {
            DatagramSocket s = new DatagramSocket(null);
            LanNetwork.bind(s, host); // 局域网串流绕过 VPN 走 WiFi 物理网络
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(preferredPort));
            return s;
        } catch (Exception e) {
            logger.log(what + " 绑固定端口 " + preferredPort + " 失败(" + e + ")，改用随机端口");
            DatagramSocket s = new DatagramSocket(null);
            LanNetwork.bind(s, host);
            s.bind(new InetSocketAddress(0));
            return s;
        }
    }

    private void pingLoop() {
        try {
            InetAddress addr = InetAddress.getByName(host);
            long lastFailLogMs = 0;
            while (running && pinging) {
                byte[] ping = Protocol.udpPing(true, sessionId);
                try {
                    socket.send(new DatagramPacket(ping, ping.length, addr, serverPort));
                } catch (Exception e) {
                    long now = System.currentTimeMillis();
                    if (running && now - lastFailLogMs >= 10000) {
                        lastFailLogMs = now;
                        logger.log("video ping 发送失败: " + e);
                    }
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException ignored) {
            // stop() 中断
        } catch (Exception e) {
            if (running) logger.log("video ping 线程异常: " + e);
        }
    }

    private void recvLoop() {
        byte[] buf = new byte[MAX_PACKET];
        lastStatsMs = System.currentTimeMillis();
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                nackDueFrames();
                drainReady();
                pruneStaleFrames();
                logStatsIfDue();
                continue;
            } catch (Exception e) {
                if (running) logger.log("video 收包异常: " + e);
                break;
            }
            try {
                onPacket(packet.getData(), packet.getOffset(), packet.getLength());
            } catch (Exception e) {
                logBadPacket("处理包异常: " + e);
            }
            logStatsIfDue();
        }
    }

    /** 每秒一行统计：定位黑屏卡在哪层（包=0 电脑没推/ping 没通，包涨帧=0 组帧问题）。 */
    private void logStatsIfDue() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastStatsMs;
        if (elapsed < 1000) return;
        long dPackets = packets - statsPackets;
        long dFrames = framesComplete - statsFrames;
        long dDropped = framesDropped - statsDropped;
        long dBytes = bytesIn - statsBytes;
        lastStatsMs = now;
        statsPackets = packets;
        statsFrames = framesComplete;
        statsDropped = framesDropped;
        statsBytes = bytesIn;
        double secs = elapsed / 1000.0;
        logger.log(String.format(java.util.Locale.US,
                "video 统计 包=%d(+%.0f/s) 帧=%d fps=%.0f 丢帧=%d(+%d) 码率=%.1fMbps 待组帧=%d NACK=%d",
                packets, dPackets / secs, framesComplete, dFrames / secs,
                framesDropped, dDropped,
                dBytes * 8.0 / secs / 1_000_000.0, pending.size(), nackSent));
    }

    private void onPacket(byte[] data, int off, int len) {
        if (len < Protocol.VIDEO_HEADER_LEN
                || data[off] != 'M' || data[off + 1] != 'V'
                || data[off + 2] != Protocol.VERSION) {
            logBadPacket("非自研视频包 len=" + len);
            return;
        }
        int flags = data[off + 3] & 0xFF;
        if ((flags & Protocol.FLAG_PING) != 0) return; // 电脑回的 ping 确认（如有）
        int pktSession = (int) Protocol.le32(data, off + 4);
        if (sessionId != 0 && pktSession != sessionId) {
            logBadPacket("session_id 不符 " + pktSession + " 期望 " + sessionId);
            return;
        }
        long frameId = Protocol.le32(data, off + 8);
        int fragIndex = Protocol.le16(data, off + 12);
        int fragCount = Protocol.le16(data, off + 14);
        int payloadLen = Protocol.le16(data, off + 20);
        boolean isParity = (flags & Protocol.FLAG_PARITY) != 0;
        if (fragCount < 1 || fragCount > MAX_FRAGS
                || (!isParity && fragIndex >= fragCount)
                || (isParity && fragIndex * 8 >= fragCount)
                || payloadLen < 0 || Protocol.VIDEO_HEADER_LEN + payloadLen > len) {
            logBadPacket("分片头异常 frame=" + frameId + " frag=" + fragIndex
                    + "/" + fragCount + " payload=" + payloadLen + " len=" + len);
            return;
        }

        packets++;
        bytesIn += len;
        if (!firstPacketLogged) {
            firstPacketLogged = true;
            logger.log("video 收到第一个视频包 " + len + " 字节 frame=" + frameId
                    + " frag=" + fragIndex + "/" + fragCount
                    + " 关键帧=" + ((flags & Protocol.FLAG_KEYFRAME) != 0));
        }
        if (haveDelivered && frameDiff(frameId, lastDeliveredFrame) <= 0) {
            return; // 迟到分片（该帧已交付或更旧）
        }

        if (ready.containsKey(frameId)) return; // 等前序帧时忽略晚到的校验包
        FrameAsm frame = pending.get(frameId);
        if (frame == null) {
            frame = new FrameAsm(frameId, fragCount);
            pending.put(frameId, frame);
        } else if (frame.frags.length != fragCount) {
            logBadPacket("frame=" + frameId + " fragCount 前后不一致 "
                    + frame.frags.length + "/" + fragCount);
            return;
        }
        if ((flags & Protocol.FLAG_KEYFRAME) != 0) frame.keyframe = true;
        if (isParity) {
            if (!frame.parity.containsKey(fragIndex)) {
                byte[] par = new byte[payloadLen];
                System.arraycopy(data, off + Protocol.VIDEO_HEADER_LEN, par, 0, payloadLen);
                frame.parity.put(fragIndex, par);
                frame.parityLastLen.put(fragIndex, Protocol.le16(data, off + 22));
            }
        } else {
            if (frame.frags[fragIndex] != null) return; // 重复分片
            byte[] frag = new byte[payloadLen];
            System.arraycopy(data, off + Protocol.VIDEO_HEADER_LEN, frag, 0, payloadLen);
            frame.frags[fragIndex] = frag;
            frame.received++;
        }
        tryRecover(frame);
        if (frame.received == frame.frags.length) {
            pending.remove(frameId);
            frame.readyAtMs = System.currentTimeMillis();
            ready.put(frameId, frame);
            drainReady();
        }
        nackDueFrames();
    }

    /** uint32 帧号差（处理回绕）：正数表示 a 比 b 新。 */
    private static long frameDiff(long a, long b) {
        long d = (a - b) & 0xFFFFFFFFL;
        return d >= 0x80000000L ? d - 0x100000000L : d;
    }

    /** FEC 恢复：每组 8 片恰好缺 1 片且校验包已到时 XOR 还原。 */
    private void tryRecover(FrameAsm frame) {
        for (Map.Entry<Integer, byte[]> e : frame.parity.entrySet()) {
            int start = e.getKey() * 8;
            int end = Math.min(start + 8, frame.frags.length);
            int missing = -1;
            for (int i = start; i < end; i++) {
                if (frame.frags[i] == null) {
                    if (missing >= 0) { missing = -2; break; }
                    missing = i;
                }
            }
            if (missing < 0) continue;
            byte[] rec = e.getValue().clone();
            for (int i = start; i < end; i++) {
                if (i == missing) continue;
                byte[] f = frame.frags[i];
                for (int j = 0; j < f.length && j < rec.length; j++) rec[j] ^= f[j];
            }
            int len = rec.length;
            if (missing == end - 1) {
                int lastLen = frame.parityLastLen.getOrDefault(e.getKey(), len);
                if (lastLen > 0 && lastLen < len) len = lastLen;
            }
            byte[] frag = new byte[len];
            System.arraycopy(rec, 0, frag, 0, len);
            frame.frags[missing] = frag;
            frame.received++;
            logDrop("FEC 恢复分片 frame=" + frame.frameId + " frag=" + missing);
        }
    }

    private void deliver(FrameAsm frame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] frag : frame.frags) out.write(frag, 0, frag.length);
        byte[] annexB = out.toByteArray();

        pruneOlderThan(frame.frameId);
        lastDeliveredFrame = frame.frameId;
        haveDelivered = true;
        framesComplete++;
        lastFrameAtMs = System.currentTimeMillis();
        callback.onFrame(annexB, frame.frameId,
                frame.keyframe || containsIdr(annexB));
    }

    private void pruneOlderThan(long frameId) {
        ready.keySet().removeIf(id -> frameDiff(id, frameId) < 0);
        Iterator<Map.Entry<Long, FrameAsm>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, FrameAsm> e = it.next();
            if (frameDiff(e.getKey(), frameId) < 0) {
                logDrop("弃不完整帧 frame=" + e.getKey() + " 分片 "
                        + e.getValue().received + "/" + e.getValue().frags.length);
                it.remove();
            }
        }
    }

    /** 超时未齐的帧弃掉，避免 pending 无限涨（电脑停推/大面积丢包时）。 */
    private void pruneStaleFrames() {
        long now = System.currentTimeMillis();
        List<Long> stale = new ArrayList<>();
        for (FrameAsm f : pending.values()) {
            if (now - f.firstSeenMs > 1000) stale.add(f.frameId);
        }
        for (Long id : stale) {
            pending.remove(id);
            logDrop("弃超时不完整帧 frame=" + id);
            callback.onLoss();
        }
    }

    /**
     * 有序交付：下一帧齐了立即交付；前序帧丢片时先等 NACK 重传（最多约 60ms），
     * 超时或关键帧已到才跳过交付并报丢帧。直接交付引用丢失帧的 P 帧正是
     * 弹窗区域拖影/花屏的根源。
     */
    private void drainReady() {
        while (!ready.isEmpty()) {
            FrameAsm next = null;
            if (!haveDelivered) {
                for (FrameAsm f : ready.values()) {
                    if (next == null || frameDiff(f.frameId, next.frameId) < 0) next = f;
                }
            } else {
                for (FrameAsm f : ready.values()) {
                    if (frameDiff(f.frameId, lastDeliveredFrame) == 1) { next = f; break; }
                }
            }
            if (next != null) {
                ready.remove(next.frameId);
                deliver(next);
                continue;
            }
            // 有缺口：找等待最久的已齐帧
            FrameAsm oldest = null;
            for (FrameAsm f : ready.values()) {
                if (oldest == null || f.readyAtMs < oldest.readyAtMs) oldest = f;
            }
            long waited = System.currentTimeMillis() - oldest.readyAtMs;
            long gap = haveDelivered
                    ? frameDiff(oldest.frameId, lastDeliveredFrame) - 1 : 0;
            if (gap > 0 && !oldest.keyframe) {
                // 缺口后的 P 帧引用丢失帧，喂给解码器就是打开窗口时的残影。
                // 先报丢帧要 IDR，宁可短暂冻结最后一帧好画面，等关键帧
                // （自然 GOP 0.5 秒或主机重启管线）到了直接跳过去交付；
                // 500ms 还等不到才交付 P 帧兜底，防永久冻结。
                if (waited >= 60 && lossNotifiedFor != oldest.frameId) {
                    lossNotifiedFor = oldest.frameId;
                    logDrop("帧号跳变丢 " + gap + " 帧（NACK 未恢复），等关键帧清残影");
                    callback.onLoss();
                }
                FrameAsm key = null;
                for (FrameAsm f : ready.values()) {
                    if (f.keyframe && (key == null
                            || frameDiff(f.frameId, key.frameId) < 0)) key = f;
                }
                if (key != null) {
                    framesDropped += frameDiff(key.frameId, lastDeliveredFrame) - 1;
                    ready.remove(key.frameId);
                    deliver(key); // pruneOlderThan 会清掉缺口后的坏 P 帧
                    continue;
                }
                if (waited < 500) break; // 等关键帧，不交付坏 P 帧
            }
            if (oldest.keyframe || waited >= 60) {
                if (gap > 0) {
                    framesDropped += gap;
                    if (lossNotifiedFor != oldest.frameId) {
                        logDrop("帧号跳变丢 " + gap + " 帧（NACK 未恢复），请求 IDR");
                        callback.onLoss();
                    }
                }
                ready.remove(oldest.frameId);
                deliver(oldest);
                continue;
            }
            break; // 等重传
        }
    }

    /** 给不完整帧发 NACK 请求重传缺片：4ms 首发，12ms 重发，最多 5 次。 */
    private void nackDueFrames() {
        if (hostAddr == null || sessionId == 0 || pending.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (FrameAsm f : pending.values()) {
            if (f.received >= f.frags.length || f.nackCount >= 5) continue;
            if (haveDelivered && frameDiff(f.frameId, lastDeliveredFrame) <= 0) continue;
            // 首帧组装中先等分片自然到齐（同帧分片间隔极短），4ms 后仍缺就要
            long dueAfter = f.nackCount == 0 ? 4 : 12;
            long base = f.nackCount == 0 ? f.firstSeenMs : f.lastNackMs;
            if (now - base < dueAfter) continue;
            sendNack(f);
            f.lastNackMs = now;
            f.nackCount++;
        }
    }

    private void sendNack(FrameAsm f) {
        try {
            int bitmapLen = (f.frags.length + 7) / 8;
            byte[] pkt = new byte[Protocol.VIDEO_HEADER_LEN + bitmapLen];
            pkt[0] = 'M'; pkt[1] = 'V'; pkt[2] = Protocol.VERSION;
            pkt[3] = (byte) Protocol.FLAG_NACK;
            Protocol.putLe32(pkt, 4, sessionId);
            Protocol.putLe32(pkt, 8, (int) f.frameId);
            Protocol.putLe16(pkt, 14, f.frags.length);
            Protocol.putLe16(pkt, 20, bitmapLen);
            for (int i = 0; i < f.frags.length; i++) {
                if (f.frags[i] == null) {
                    pkt[Protocol.VIDEO_HEADER_LEN + i / 8] |= (byte) (1 << (i % 8));
                }
            }
            socket.send(new DatagramPacket(pkt, pkt.length, hostAddr, serverPort));
            nackSent++;
        } catch (Exception e) {
            logBadPacket("NACK 发送失败: " + e);
        }
    }

    /** 扫 AnnexB 起始码找 IDR(5)/SPS(7)，只扫前 256KB 足够（关键 NAL 在帧头）。 */
    static boolean containsIdr(byte[] annexB) {
        int limit = Math.min(annexB.length - 4, 256 * 1024);
        for (int i = 0; i < limit; i++) {
            if (annexB[i] == 0 && annexB[i + 1] == 0) {
                int nalPos = -1;
                if (annexB[i + 2] == 1) nalPos = i + 3;
                else if (annexB[i + 2] == 0 && annexB[i + 3] == 1) nalPos = i + 4;
                if (nalPos > 0 && nalPos < annexB.length) {
                    int type = annexB[nalPos] & 0x1F;
                    if (type == 5 || type == 7) return true;
                    i = nalPos;
                }
            }
        }
        return false;
    }

    private void logDrop(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastDropLogMs >= 1000) {
            lastDropLogMs = now;
            logger.log("video " + msg + "（累计丢帧=" + framesDropped + "）");
        }
    }

    private void logBadPacket(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastBadPacketLogMs >= 1000) {
            lastBadPacketLogMs = now;
            logger.log("video " + msg);
        }
    }
}
