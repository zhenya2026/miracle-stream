package com.miracle.stream;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 星核模式视频 UDP 接收 + 组帧。
 * 依据社区公开协议笔记附录 C/D 纯 Java 实现，不含 Moonlight/阿西西代码。
 *
 * 先周期发 ping（16 字节 ASCII 载荷 + BE32 序号，500ms）让主机知道客户端端点；
 * 同一 socket 收 RTP 包：12 字节 RTP 头 + 4 字节扩展 + 16 字节 NV 头 + 负载。
 * NV 头小端：streamPacketIndex u32 / frameIndex u32 / flags u8（SOF=4 EOF=2 PIC=1，
 * 按 FEC block 计）/ extraFlags / multiFecFlags / multiFecBlocks（bits5:4 当前块，
 * bits7:6 末块）/ fecInfo u32（bits21:12 shard 索引，bits11:4 fec%，bits31:22
 * data shard 数）。
 *
 * 组帧：按 frameIndex + block 收集 data shard（索引 &lt; dataShards 为 data，其余为
 * parity，星核模式丢弃不做 FEC 解码），全部 block 的 data 齐了才拼帧；首包剥 8 字节
 * 帧头（首字节 0x01）；AnnexB 原样上交解码器。丢包/不完整帧丢弃计数并通知上层
 * 请求 IDR。
 *
 * 视频加密开启时包前有 32 字节头 [IV12][frameNumber LE32][tag16]，AES-GCM
 * key=rikey 解密整个 RTP 包。
 */
final class GsVideoReceiver {
    interface Callback {
        void onFrame(byte[] annexB, long frameIndex, boolean containsIdr);

        /** 检测到丢帧（帧号跳变或不完整帧被弃），上层应请求 IDR（自带限频）。 */
        void onLoss();
    }

    private static final int CLIENT_PORT = 50002;
    private static final int MAX_PACKET = 2048;

    private final String host;
    private final int port;
    private final byte[] pingPayload;
    private final byte[] riKey;
    private final boolean videoEncrypted;
    private final Probe.Logger logger;
    private final Callback callback;

    private DatagramSocket socket;
    private volatile boolean running;
    private volatile boolean pinging;
    private Thread recvThread;
    private Thread pingThread;

    // 统计（UI 状态行用）
    volatile long packets;
    volatile long bytesIn;
    volatile long framesComplete;
    volatile long framesDropped;
    volatile long parityPackets;
    volatile long decryptErrors;
    volatile long lastFrameAtMs;

    private long lastDeliveredFrame = -1;
    private long highestFrameSeen = -1;
    private long lastDropLogMs;
    private long lastBadPacketLogMs;
    // 每秒统计日志的增量基线
    private long lastStatsMs;
    private long statsPackets;
    private long statsFrames;
    private long statsDropped;
    private long statsBytes;
    private boolean firstPacketLogged;

    private static final class Block {
        int dataShards = -1;
        byte[][] shards;
        int received;
    }

    private static final class FrameAsm {
        final long frameIndex;
        final long firstSeenMs = System.currentTimeMillis();
        final Map<Integer, Block> blocks = new HashMap<>();
        int lastBlock = -1;

        FrameAsm(long frameIndex) {
            this.frameIndex = frameIndex;
        }
    }

    private final Map<Long, FrameAsm> pending = new HashMap<>();

    GsVideoReceiver(String host, int port, String pingPayload, byte[] riKey,
                  boolean videoEncrypted, Probe.Logger logger, Callback callback) {
        this.host = host;
        this.port = port;
        this.pingPayload = normalizePingPayload(pingPayload, logger, "video");
        this.riKey = riKey;
        this.videoEncrypted = videoEncrypted;
        this.logger = logger;
        this.callback = callback;
    }

    static byte[] normalizePingPayload(String payload, Probe.Logger logger, String what) {
        byte[] out = new byte[16];
        java.util.Arrays.fill(out, (byte) '0');
        if (payload == null || payload.isEmpty()) {
            logger.log(what + " SETUP 无 X-SS-Ping-Payload，ping 载荷用全 '0'（主机可能不认）");
            return out;
        }
        byte[] raw = payload.trim().getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, out, 0, Math.min(16, raw.length));
        return out;
    }

    /** 绑 socket 并开始收包（PLAY 前调用，避免错过首帧）；ping 由 startPing 单独开。 */
    void start() throws Exception {
        socket = bindClientSocket(CLIENT_PORT, logger, "video", host);
        try {
            socket.setReceiveBufferSize(1 << 20);
        } catch (Exception ignored) {
            // 个别机型不让调大，忽略
        }
        socket.setSoTimeout(500);
        running = true;
        recvThread = new Thread(this::recvLoop, "video-recv");
        recvThread.setDaemon(true);
        recvThread.start();
        logger.log("视频接收就绪 本地端口=" + socket.getLocalPort()
                + " 主机=" + host + ":" + port + " 加密=" + videoEncrypted);
    }

    void startPing() {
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

    // ---------- ping ----------

    private void pingLoop() {
        long seq = 1;
        byte[] buf = new byte[20];
        System.arraycopy(pingPayload, 0, buf, 0, 16);
        try {
            InetAddress addr = InetAddress.getByName(host);
            while (running && pinging) {
                Crypto.putBe32(buf, 16, seq++);
                try {
                    socket.send(new DatagramPacket(buf, buf.length, addr, port));
                } catch (Exception e) {
                    if (running) logger.log("video ping 发送失败: " + e);
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException ignored) {
            // stop() 中断
        } catch (Exception e) {
            if (running) logger.log("video ping 线程异常: " + e);
        }
    }

    // ---------- 收包组帧 ----------

    private void recvLoop() {
        byte[] buf = new byte[MAX_PACKET];
        lastStatsMs = System.currentTimeMillis();
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                pruneStaleFrames();
                logStatsIfDue();
                continue;
            } catch (Exception e) {
                if (running) logger.log("video 收包异常: " + e);
                break;
            }
            packets++;
            bytesIn += packet.getLength();
            if (!firstPacketLogged) {
                firstPacketLogged = true;
                logger.log("video 收到第一个视频包 " + packet.getLength() + " 字节");
            }
            try {
                onPacket(packet.getData(), packet.getOffset(), packet.getLength());
            } catch (Exception e) {
                logBadPacket("处理包异常: " + e);
            }
            logStatsIfDue();
        }
    }

    /** 每秒一行统计：定位黑屏卡在哪层（包=0 主机没推/端口不对，包涨帧=0 组帧问题）。 */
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
                "video 统计 包=%d(+%.0f/s) 帧=%d fps=%.0f 丢帧=%d(+%d) parity=%d 码率=%.1fMbps 待组帧=%d",
                packets, dPackets / secs, framesComplete, dFrames / secs,
                framesDropped, dDropped, parityPackets,
                dBytes * 8.0 / secs / 1_000_000.0, pending.size()));
    }

    private void onPacket(byte[] data, int off, int len) throws Exception {
        byte[] packet = data;
        int packetOff = off;
        int packetLen = len;

        if (videoEncrypted) {
            if (len <= 32) {
                decryptErrors++;
                logBadPacket("加密视频包太短 len=" + len);
                return;
            }
            byte[] iv = java.util.Arrays.copyOfRange(data, off, off + 12);
            // off+12 处 4 字节 frameNumber 仅作参考，解密用包内 IV
            packet = Crypto.gcmDecrypt(riKey, iv, data, off + 32, len - 32, data, off + 16);
            packetOff = 0;
            packetLen = packet.length;
        }

        // RTP 头：12 字节 + CSRC + 可选扩展（规格为固定 4 字节扩展，这里按标准解析）
        if (packetLen < 12 + 16) {
            logBadPacket("视频包太短 len=" + packetLen);
            return;
        }
        int b0 = packet[packetOff] & 0xFF;
        boolean hasExtension = (b0 & 0x10) != 0;
        int cc = b0 & 0x0F;
        int headerLen = 12 + cc * 4;
        if (hasExtension) {
            if (packetLen < headerLen + 4) {
                logBadPacket("RTP 扩展头截断");
                return;
            }
            int extWords = Crypto.be16(packet, packetOff + headerLen + 2);
            headerLen += 4 + extWords * 4;
        }
        int nvOff = packetOff + headerLen;
        int payloadOff = nvOff + 16;
        if (payloadOff > packetOff + packetLen) {
            logBadPacket("NV 头截断 headerLen=" + headerLen + " len=" + packetLen);
            return;
        }

        long frameIndex = Crypto.le32(packet, nvOff + 4);
        int flags = packet[nvOff + 8] & 0xFF;
        int multiFecBlocks = packet[nvOff + 11] & 0xFF;
        long fecInfo = Crypto.le32(packet, nvOff + 12);
        int shardIndex = (int) ((fecInfo >>> 12) & 0x3FF);
        int dataShards = (int) ((fecInfo >>> 22) & 0x3FF);
        int currentBlock = (multiFecBlocks >>> 4) & 0x3;
        int lastBlock = (multiFecBlocks >>> 6) & 0x3;

        if (dataShards == 0) { // 无 FEC 信息时按单 shard 处理
            dataShards = 1;
            shardIndex = 0;
            currentBlock = 0;
            lastBlock = 0;
        }

        if (frameIndex > highestFrameSeen) highestFrameSeen = frameIndex;
        if (frameIndex <= lastDeliveredFrame) return; // 迟到包

        FrameAsm frame = pending.get(frameIndex);
        if (frame == null) {
            frame = new FrameAsm(frameIndex);
            pending.put(frameIndex, frame);
        }
        if (lastBlock > frame.lastBlock) frame.lastBlock = lastBlock;

        if (shardIndex >= dataShards) {
            parityPackets++; // parity 星核模式丢弃（不做 FEC 解码）
            return;
        }

        Block block = frame.blocks.get(currentBlock);
        if (block == null) {
            block = new Block();
            frame.blocks.put(currentBlock, block);
        }
        if (block.dataShards < 0) {
            block.dataShards = dataShards;
            block.shards = new byte[dataShards][];
        } else if (block.dataShards != dataShards) {
            logBadPacket("frame=" + frameIndex + " block=" + currentBlock
                    + " dataShards 前后不一致 " + block.dataShards + "/" + dataShards);
            return;
        }
        if (block.shards[shardIndex] != null) return; // 重复 shard

        int payloadLen = packetOff + packetLen - payloadOff;
        int copyFrom = payloadOff;
        if (currentBlock == 0 && shardIndex == 0 && payloadLen > 8
                && packet[payloadOff] == 0x01) {
            copyFrom += 8; // 剥 8 字节帧头
            payloadLen -= 8;
        } else if (currentBlock == 0 && shardIndex == 0 && (flags & 0x4) != 0
                && payloadLen > 0 && packet[payloadOff] != 0x01) {
            logBadPacket("首包首字节不是 0x01: " + (packet[payloadOff] & 0xFF)
                    + " frame=" + frameIndex);
        }
        byte[] shard = new byte[payloadLen];
        System.arraycopy(packet, copyFrom, shard, 0, payloadLen);
        block.shards[shardIndex] = shard;
        block.received++;

        if (isComplete(frame)) {
            pending.remove(frameIndex);
            deliver(frame);
        }
    }

    private boolean isComplete(FrameAsm frame) {
        if (frame.lastBlock < 0) return false;
        if (frame.blocks.size() != frame.lastBlock + 1) return false;
        for (int i = 0; i <= frame.lastBlock; i++) {
            Block b = frame.blocks.get(i);
            if (b == null || b.received != b.dataShards) return false;
        }
        return true;
    }

    private void deliver(FrameAsm frame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i <= frame.lastBlock; i++) {
            Block b = frame.blocks.get(i);
            for (byte[] shard : b.shards) out.write(shard, 0, shard.length);
        }
        byte[] annexB = out.toByteArray();

        if (lastDeliveredFrame >= 0 && frame.frameIndex > lastDeliveredFrame + 1) {
            long lost = frame.frameIndex - lastDeliveredFrame - 1;
            framesDropped += lost;
            logDrop("帧号跳变 " + lastDeliveredFrame + " -> " + frame.frameIndex
                    + " 丢 " + lost + " 帧，请求 IDR");
            callback.onLoss();
        }
        // 比本帧旧的不完整帧一律弃掉
        pruneOlderThan(frame.frameIndex);
        lastDeliveredFrame = frame.frameIndex;
        framesComplete++;
        lastFrameAtMs = System.currentTimeMillis();
        callback.onFrame(annexB, frame.frameIndex, containsIdr(annexB));
    }

    private void pruneOlderThan(long frameIndex) {
        Iterator<Map.Entry<Long, FrameAsm>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, FrameAsm> e = it.next();
            if (e.getKey() < frameIndex) {
                framesDropped++;
                logDrop("弃不完整帧 frame=" + e.getKey() + " blocks=" + e.getValue().blocks.size()
                        + "/" + (e.getValue().lastBlock + 1));
                it.remove();
            }
        }
    }

    /** 超时未齐的帧弃掉，避免 pending 无限涨（主机停推/大面积丢包时）。 */
    private void pruneStaleFrames() {
        long now = System.currentTimeMillis();
        List<Long> stale = new ArrayList<>();
        for (FrameAsm f : pending.values()) {
            if (now - f.firstSeenMs > 1000) stale.add(f.frameIndex);
        }
        for (Long idx : stale) {
            pending.remove(idx);
            framesDropped++;
            logDrop("弃超时不完整帧 frame=" + idx);
            callback.onLoss();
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
