package com.miracle.stream;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 控制通道（星核模式）：纯 Java 最小 ENet 子集 + GameStream 控制消息加密信封。
 * 依据社区公开协议笔记附录 D 实现，不含 Moonlight/阿西西代码。
 *
 * ENet（全部大端）：包头 peerID BE16（0x8000=sentTime 标志，置位时跟 BE16 sentTime；
 * bits13:12 = outgoingSessionID，VERIFY 后必须带上，主机按 incomingSessionID 校验，
 * 不带/带错整包被丢弃且不回 ACK——真机日志已证），
 * 命令头 [command u8（0x80=需 ACK）][channel u8][reliableSeq BE16]。
 * 所有发送（ACK/保活/重传/IDR/输入）统一进发送队列，由专用发送线程 socket.send，
 * 任何线程（含 UI 主线程）调用本类发送接口都不会触发 NetworkOnMainThreadException。
 * 流程：CONNECT（命令2|0x80，channel 0xFF，头 peerID 0xFFF|sentTime，data=
 * X-SS-Connect-Data）→ 收 VERIFY_CONNECT 采纳 peerID/session 并 ACK → 之后 ACK
 * 所有带 ACK 标志的命令、500ms ENet PING、可靠发送 + 简单重传（未 ACK 500ms 重发，
 * 上限 10 次）、收 SEND_RELIABLE/UNRELIABLE/UNSEQUENCED 解析交付。
 *
 * 控制消息加密信封：[0x0001 LE16][len LE16=4+16+4+payload][seq LE32 从0]
 * [tag16][密文=type LE16|payloadLen LE16|payload]，AES-GCM key=rikey，
 * IV=[seq 小端, 6 字节 0, 'C','C'] 发、收 byte10='H'。
 *
 * 连上后发 StartA(0x0305,2 零字节,ch0)、StartB(0x0307,1 零字节,ch0)，
 * 之后 100ms 周期 ping(0x0200,[04 00...]8 字节,ch0 可靠)保活——不发主机 10 秒杀会话。
 *
 * 预留：输入注入（键鼠/手柄消息）后续阶段在本类上加 sendControlMessage 调用即可。
 */
final class ControlChannel {
    interface Callback {
        void onConnected();

        void onMessage(int type, byte[] payload);

        void onTerminated(int code);

        void onDisconnected(String reason);
    }

    // ENet 命令
    private static final int CMD_ACK = 1;
    private static final int CMD_CONNECT = 2;
    private static final int CMD_VERIFY_CONNECT = 3;
    private static final int CMD_DISCONNECT = 4;
    private static final int CMD_PING = 5;
    private static final int CMD_SEND_RELIABLE = 6;
    private static final int CMD_SEND_UNRELIABLE = 7;
    private static final int CMD_SEND_UNSEQUENCED = 8;
    private static final int CMD_SEND_FRAGMENT = 9;
    private static final int CMD_BANDWIDTH_LIMIT = 10;
    private static final int CMD_THROTTLE_CONFIGURE = 11;
    private static final int FLAG_ACK = 0x80;
    private static final int CHANNEL_NONE = 0xFF;
    private static final int PEER_ID_NONE = 0xFFF;

    private static final int CHANNEL_COUNT = 48;
    private static final int MTU = 900;

    private final String host;
    private final int port;
    private final long connectData;
    private final byte[] riKey;
    private final boolean encryptionEnabled;
    private final Probe.Logger logger;
    private final Callback callback;

    private DatagramSocket socket;
    private InetAddress hostAddr;
    private volatile boolean running;
    private volatile boolean connected;
    private Thread thread;
    private Thread senderThread;
    /** 发送队列：任务在发送线程执行（组信封/分配序号/socket.send 全串行）。 */
    private final BlockingQueue<Runnable> outQueue = new LinkedBlockingQueue<>();
    private static final Runnable POISON = () -> { };

    private int peerId = PEER_ID_NONE;
    private volatile int outgoingSessionId; // VERIFY 的 outgoingSessionID，写进包头 bits13:12
    private volatile int incomingSessionId;
    private final int connectId = new SecureRandom().nextInt();
    private long envelopeSeq; // 控制信封序号，从 0
    private boolean startSent;
    private boolean pendingStart; // VERIFY 已收，待 ACK 发出后再发 StartA/B
    private boolean connectFailNotified;

    private final int[] nextReliableSeq = new int[64];
    private final int[] lastDeliveredSeq = new int[64];
    private final Map<Integer, Pending> pending = new HashMap<>();
    private final Map<Integer, Integer> messageTypeCounts = new HashMap<>();

    private long lastConnectSentMs;
    private int connectAttempts;
    private long lastEnetPingMs;
    private long lastControlPingMs;
    // 日志限流
    private long lastAbandonLogMs;
    private int abandonedSinceLog;
    private long lastSendFailLogMs;
    private long acksReceived;

    private static final class Pending {
        final int channel;
        final int seq;
        final byte[] command;
        long lastSentMs;
        int retries;

        Pending(int channel, int seq, byte[] command, long now) {
            this.channel = channel;
            this.seq = seq;
            this.command = command;
            this.lastSentMs = now;
        }
    }

    ControlChannel(String host, int port, long connectData, byte[] riKey,
                   boolean encryptionEnabled, Probe.Logger logger, Callback callback) {
        this.host = host;
        this.port = port;
        this.connectData = connectData;
        this.riKey = riKey;
        this.encryptionEnabled = encryptionEnabled;
        this.logger = logger;
        this.callback = callback;
        for (int i = 0; i < nextReliableSeq.length; i++) nextReliableSeq[i] = 1;
    }

    boolean isConnected() {
        return connected;
    }

    void start() throws Exception {
        socket = new DatagramSocket(null);
        LanNetwork.bind(socket, host);
        socket.bind(new java.net.InetSocketAddress(0));
        socket.setSoTimeout(50);
        hostAddr = InetAddress.getByName(host);
        running = true;
        senderThread = new Thread(this::senderLoop, "control-send");
        senderThread.setDaemon(true);
        senderThread.start();
        thread = new Thread(this::runLoop, "control-enet");
        thread.setDaemon(true);
        thread.start();
        logger.log("控制通道启动 " + host + ":" + port + " connectData=" + connectData
                + " 加密信封=" + encryptionEnabled);
    }

    void stop() {
        boolean wasConnected = connected;
        connected = false;
        if (wasConnected && socket != null) {
            // DISCONNECT 也走发送队列，保证在关 socket 前发出；本方法可从 UI 线程调
            enqueue(() -> {
                byte[] cmd = new byte[8];
                cmd[0] = CMD_DISCONNECT;
                cmd[1] = (byte) CHANNEL_NONE;
                try {
                    sendPacketNow(new byte[][]{cmd});
                } catch (Exception ignored) {
                    // 退出路径，失败无所谓，主机靠超时也会回收
                }
            });
        }
        running = false;
        outQueue.offer(POISON);
        if (thread != null) thread.interrupt();
        // 等发送线程把队列（含 DISCONNECT）发完再关 socket，最多等 500ms
        Thread closer = new Thread(() -> {
            try {
                if (senderThread != null) senderThread.join(500);
            } catch (InterruptedException ignored) {
            }
            if (socket != null) socket.close();
        }, "control-close");
        closer.setDaemon(true);
        closer.start();
    }

    /** 输入数据（0x0206，鼠标通道3）。任意线程可调，日志只打首条。 */
    private volatile boolean inputLogged;
    void sendInput(byte[] payload) {
        if (!connected) return;
        if (!inputLogged) { inputLogged = true; logger.log("input 首条输入已发送 len=" + payload.length); }
        sendControlMessage(0x0206, payload, 3);
    }

    /** 请求 IDR 关键帧（丢帧/等首帧时用，上层限频）。任意线程可调。 */
    void requestIdr() {
        if (!connected) return;
        enqueue(() -> {
            try {
                doSendControlMessage(0x0302, new byte[2], 1);
                logger.log("control 已请求 IDR");
            } catch (Exception e) {
                logSendFailure("请求 IDR", e);
            }
        });
    }

    // ---------- 发送队列（唯一 socket.send 出口） ----------

    private void enqueue(Runnable task) {
        if (running) outQueue.offer(task);
    }

    private void senderLoop() {
        while (true) {
            Runnable task;
            try {
                task = outQueue.take();
            } catch (InterruptedException e) {
                break;
            }
            if (task == POISON) break;
            try {
                task.run();
            } catch (Exception e) {
                logSendFailure("发送", e);
            }
        }
        // 排空残留，避免 stop 后任务堆积（新会话是新实例，无影响）
        outQueue.clear();
    }

    private void logSendFailure(String what, Exception e) {
        long now = System.currentTimeMillis();
        if (now - lastSendFailLogMs >= 1000) {
            lastSendFailLogMs = now;
            logger.log("control " + what + "失败: " + e);
        }
    }

    // ---------- 主循环 ----------

    private void runLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                handlePacket(packet.getData(), packet.getOffset(), packet.getLength());
            } catch (SocketTimeoutException ignored) {
                // 落到定时器
            } catch (Exception e) {
                if (running) logger.log("control 收包异常: " + e);
                if (!running) break;
            }
            try {
                timers();
            } catch (Exception e) {
                if (running) logger.log("control 定时器异常: " + e);
            }
        }
    }

    private void timers() throws Exception {
        long now = System.currentTimeMillis();
        if (!connected) {
            if (now - lastConnectSentMs >= 500) {
                lastConnectSentMs = now;
                connectAttempts++;
                enqueuePacket(new byte[][]{buildConnectCommand()});
                if (connectAttempts == 1 || connectAttempts % 10 == 0) {
                    logger.log("control 发送 CONNECT 第" + connectAttempts + "次");
                }
                if (connectAttempts >= 40 && !connectFailNotified) {
                    connectFailNotified = true;
                    logger.log("control 20 秒内未建立连接（未收到 VERIFY_CONNECT），继续重试");
                    callback.onDisconnected("控制通道连接失败（主机未返回 VERIFY_CONNECT）");
                }
            }
            return;
        }
        if (now - lastEnetPingMs >= 500) {
            lastEnetPingMs = now;
            byte[] ping = {(byte) (CMD_PING | FLAG_ACK), (byte) CHANNEL_NONE, 0, 0};
            enqueuePacket(new byte[][]{ping});
        }
        if (startSent && now - lastControlPingMs >= 100) {
            lastControlPingMs = now;
            sendControlMessage(0x0200, new byte[]{4, 0, 0, 0, 0, 0, 0, 0}, 0);
        }
        retransmit(now);
    }

    private void retransmit(long now) {
        List<Pending> resend = new ArrayList<>();
        synchronized (pending) {
            Iterator<Map.Entry<Integer, Pending>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                Pending p = it.next().getValue();
                if (now - p.lastSentMs >= 500) {
                    if (p.retries >= 10) {
                        abandonedSinceLog++;
                        if (now - lastAbandonLogMs >= 5000) {
                            lastAbandonLogMs = now;
                            logger.log("control 可靠消息放弃重传（近5秒共"
                                    + abandonedSinceLog + "条，最近 channel=" + p.channel
                                    + " seq=" + p.seq + "，累计收到ACK=" + acksReceived + "）");
                            abandonedSinceLog = 0;
                        }
                        it.remove();
                    } else {
                        p.retries++;
                        p.lastSentMs = now;
                        resend.add(p);
                    }
                }
            }
        }
        for (Pending p : resend) {
            try {
                enqueuePacket(new byte[][]{p.command});
            } catch (Exception e) {
                logger.log("control 重传失败: " + e);
            }
        }
    }

    // ---------- 收包解析 ----------

    private void handlePacket(byte[] data, int off, int len) throws Exception {
        if (len < 2) return;
        int headerPeer = Crypto.be16(data, off);
        boolean hasSentTime = (headerPeer & 0x8000) != 0;
        int pos = off + 2;
        int packetSentTime = 0;
        if (hasSentTime) {
            if (len < 4) return;
            packetSentTime = Crypto.be16(data, pos);
            pos += 2;
        }
        int end = off + len;
        List<byte[]> acks = new ArrayList<>();

        while (pos + 4 <= end) {
            int cmdByte = data[pos] & 0xFF;
            int type = cmdByte & 0x0F;
            boolean ackRequested = (cmdByte & FLAG_ACK) != 0;
            int channel = data[pos + 1] & 0xFF;
            int reliableSeq = Crypto.be16(data, pos + 2);
            int cmdLen = commandLength(type, data, pos, end);
            if (cmdLen <= 0 || pos + cmdLen > end) {
                logger.log("control 未知/截断命令 type=" + type + " channel=" + channel
                        + " pos=" + (pos - off) + " len=" + len);
                break;
            }

            switch (type) {
                case CMD_ACK: {
                    int ackedSeq = Crypto.be16(data, pos + 4);
                    synchronized (pending) {
                        pending.remove(channel * 65536 + ackedSeq);
                    }
                    if (++acksReceived == 1) {
                        logger.log("control 收到第一个 ACK channel=" + channel
                                + " seq=" + ackedSeq + "（主机已确认，通道通了）");
                    }
                    break;
                }
                case CMD_VERIFY_CONNECT:
                    onVerifyConnect(data, pos);
                    break;
                case CMD_DISCONNECT: {
                    long code = Crypto.be32(data, pos + 4);
                    logger.log("control 主机发来 DISCONNECT data=" + code);
                    if (connected) {
                        connected = false;
                        callback.onDisconnected("主机断开控制通道");
                    }
                    break;
                }
                case CMD_PING:
                    break;
                case CMD_SEND_RELIABLE: {
                    int dataLen = Crypto.be16(data, pos + 4);
                    if (channel < lastDeliveredSeq.length) {
                        if (reliableSeq <= lastDeliveredSeq[channel]
                                && lastDeliveredSeq[channel] != 0) {
                            break; // 重复包，只 ACK 不重复交付
                        }
                        lastDeliveredSeq[channel] = reliableSeq;
                    }
                    deliverControlMessage(data, pos + 6, dataLen, channel);
                    break;
                }
                case CMD_SEND_UNRELIABLE: {
                    int dataLen = Crypto.be16(data, pos + 6);
                    deliverControlMessage(data, pos + 8, dataLen, channel);
                    break;
                }
                case CMD_SEND_UNSEQUENCED: {
                    int dataLen = Crypto.be16(data, pos + 6);
                    deliverControlMessage(data, pos + 8, dataLen, channel);
                    break;
                }
                case CMD_SEND_FRAGMENT:
                    logger.log("control 收到分片消息（星核模式不重组）channel=" + channel
                            + " seq=" + reliableSeq);
                    break;
                default:
                    break;
            }

            if (ackRequested && type != CMD_ACK) {
                acks.add(buildAckCommand(channel, reliableSeq, packetSentTime));
            }
            pos += cmdLen;
        }

        if (!acks.isEmpty()) {
            enqueuePacket(acks.toArray(new byte[0][]));
        }
        // ENet 主机在收到 VERIFY 的 ACK 前可能丢弃其他命令，Start 必须排在 ACK 之后
        if (pendingStart) {
            pendingStart = false;
            sendControlMessage(0x0305, new byte[2], 0);
            sendControlMessage(0x0307, new byte[1], 0);
            startSent = true;
            lastControlPingMs = System.currentTimeMillis();
            lastEnetPingMs = System.currentTimeMillis();
            logger.log("control 已发 StartA/StartB，开始保活 ping");
            callback.onConnected();
        }
    }

    private int commandLength(int type, byte[] data, int pos, int end) {
        switch (type) {
            case CMD_ACK:
                return 8;
            case CMD_CONNECT:
                return 48;
            case CMD_VERIFY_CONNECT:
                return 44;
            case CMD_DISCONNECT:
                return 8;
            case CMD_PING:
                return 4;
            case CMD_SEND_RELIABLE:
                return pos + 6 <= end ? 6 + Crypto.be16(data, pos + 4) : -1;
            case CMD_SEND_UNRELIABLE:
            case CMD_SEND_UNSEQUENCED:
                return pos + 8 <= end ? 8 + Crypto.be16(data, pos + 6) : -1;
            case CMD_SEND_FRAGMENT:
                return pos + 24 <= end ? 24 + Crypto.be16(data, pos + 6) : -1;
            case CMD_BANDWIDTH_LIMIT:
                return 12;
            case CMD_THROTTLE_CONFIGURE:
                return 12;
            default:
                return -1;
        }
    }

    private void onVerifyConnect(byte[] data, int pos) throws Exception {
        int newPeerId = Crypto.be16(data, pos + 4);
        int incomingSession = data[pos + 6] & 0xFF;
        int outgoingSession = data[pos + 7] & 0xFF;
        long mtu = Crypto.be32(data, pos + 8);
        long window = Crypto.be32(data, pos + 12);
        long channelCount = Crypto.be32(data, pos + 16);
        peerId = newPeerId;
        incomingSessionId = incomingSession;
        outgoingSessionId = outgoingSession; // 之后所有包头带此 session 位（含 VERIFY 的 ACK）
        if (connected) return; // 重复 VERIFY（我们的 ACK 丢了），只回 ACK 不重发 Start
        connected = true;
        logger.log("control VERIFY_CONNECT peerID=" + peerId
                + " session in=" + incomingSession + " out=" + outgoingSession
                + " mtu=" + mtu + " window=" + window + " channels=" + channelCount);
        pendingStart = true; // handlePacket 发完 ACK 后再发 StartA/B
    }

    // ---------- 控制消息信封 ----------

    /** 任意线程可调：入队后由发送线程组信封并发出（信封序号/可靠序号全串行）。 */
    void sendControlMessage(int type, byte[] payload, int channel) {
        enqueue(() -> {
            try {
                doSendControlMessage(type, payload, channel);
            } catch (Exception e) {
                logSendFailure("发送控制消息 type=0x" + Integer.toHexString(type), e);
            }
        });
    }

    private void doSendControlMessage(int type, byte[] payload, int channel) throws Exception {
        byte[] envelope;
        if (encryptionEnabled) {
            long seq = envelopeSeq++;
            byte[] plain = new byte[4 + payload.length];
            Crypto.putLe16(plain, 0, type);
            Crypto.putLe16(plain, 2, payload.length);
            System.arraycopy(payload, 0, plain, 4, payload.length);
            Crypto.Encrypted enc = Crypto.gcmEncrypt(riKey,
                    Crypto.ivWithSeq(seq, 'C', 'C'), plain);
            envelope = new byte[24 + enc.cipher.length];
            Crypto.putLe16(envelope, 0, 0x0001);
            Crypto.putLe16(envelope, 2, 24 + payload.length);
            Crypto.putLe32(envelope, 4, seq);
            System.arraycopy(enc.tag, 0, envelope, 8, 16);
            System.arraycopy(enc.cipher, 0, envelope, 24, enc.cipher.length);
        } else {
            envelope = new byte[4 + payload.length];
            Crypto.putLe16(envelope, 0, type);
            Crypto.putLe16(envelope, 2, payload.length);
            System.arraycopy(payload, 0, envelope, 4, payload.length);
        }
        sendReliable(channel, envelope);
    }

    private void deliverControlMessage(byte[] data, int off, int len, int channel) {
        try {
            int type;
            byte[] payload;
            if (len >= 24 && Crypto.le16(data, off) == 0x0001) {
                long seq = Crypto.le32(data, off + 4);
                byte[] plain = Crypto.gcmDecrypt(riKey, Crypto.ivWithSeq(seq, 'H', 'C'),
                        data, off + 24, len - 24, data, off + 8);
                if (plain.length < 4) return;
                type = Crypto.le16(plain, 0);
                int payloadLen = Math.min(Crypto.le16(plain, 2), plain.length - 4);
                payload = java.util.Arrays.copyOfRange(plain, 4, 4 + payloadLen);
            } else {
                if (len < 4) return;
                type = Crypto.le16(data, off);
                int payloadLen = Math.min(Crypto.le16(data, off + 2), len - 4);
                payload = java.util.Arrays.copyOfRange(data, off + 4, off + 4 + payloadLen);
            }

            int count = messageTypeCounts.merge(type, 1, Integer::sum);
            if (count == 1 || count % 200 == 0) {
                logger.log(String.format(java.util.Locale.US,
                        "control 收到消息 type=0x%04X channel=%d payload=%d字节（第%d条）",
                        type, channel, payload.length, count));
            }
            if (type == 0x0109) {
                int code = payload.length >= 4 ? (int) Crypto.le32(payload, 0) : 0;
                logger.log("control 主机终止会话 termination code=" + code);
                callback.onTerminated(code);
            }
            callback.onMessage(type, payload);
        } catch (Exception e) {
            logger.log("control 消息解密/解析失败 channel=" + channel + " len=" + len + ": " + e);
        }
    }

    // ---------- ENet 发送 ----------

    private void sendReliable(int channel, byte[] data) throws Exception {
        int seq;
        synchronized (nextReliableSeq) {
            seq = nextReliableSeq[channel]++;
            if (nextReliableSeq[channel] > 0xFFFF) nextReliableSeq[channel] = 1;
        }
        byte[] cmd = new byte[6 + data.length];
        cmd[0] = (byte) (CMD_SEND_RELIABLE | FLAG_ACK);
        cmd[1] = (byte) channel;
        Crypto.putBe16(cmd, 2, seq);
        Crypto.putBe16(cmd, 4, data.length);
        System.arraycopy(data, 0, cmd, 6, data.length);
        synchronized (pending) {
            pending.put(channel * 65536 + seq,
                    new Pending(channel, seq, cmd, System.currentTimeMillis()));
        }
        sendPacketNow(new byte[][]{cmd}); // 已在发送线程
    }

    private byte[] buildConnectCommand() {
        byte[] cmd = new byte[48];
        cmd[0] = (byte) (CMD_CONNECT | FLAG_ACK);
        cmd[1] = (byte) CHANNEL_NONE;
        Crypto.putBe16(cmd, 2, 1); // channel 0xFF 的可靠序号
        Crypto.putBe16(cmd, 4, 0); // outgoingPeerID
        cmd[6] = (byte) 0xFF; // incomingSessionID：0xFF=无既有会话，主机据此分配
        cmd[7] = (byte) 0xFF; // outgoingSessionID 同上，VERIFY 里回分配结果
        Crypto.putBe32(cmd, 8, MTU);
        Crypto.putBe32(cmd, 12, 65536); // windowSize
        Crypto.putBe32(cmd, 16, CHANNEL_COUNT);
        Crypto.putBe32(cmd, 20, 0); // incomingBandwidth
        Crypto.putBe32(cmd, 24, 0); // outgoingBandwidth
        Crypto.putBe32(cmd, 28, 5000); // packetThrottleInterval
        Crypto.putBe32(cmd, 32, 2); // packetThrottleAcceleration
        Crypto.putBe32(cmd, 36, 2); // packetThrottleDeceleration
        Crypto.putBe32(cmd, 40, connectId & 0xFFFFFFFFL);
        Crypto.putBe32(cmd, 44, connectData);
        return cmd;
    }

    private byte[] buildAckCommand(int channel, int ackedSeq, int ackedSentTime) {
        byte[] cmd = new byte[8];
        cmd[0] = CMD_ACK;
        cmd[1] = (byte) channel;
        Crypto.putBe16(cmd, 2, ackedSeq); // ENet 的 ACK 命令头可靠序号=被确认序号
        Crypto.putBe16(cmd, 4, ackedSeq);
        Crypto.putBe16(cmd, 6, ackedSentTime);
        return cmd;
    }

    /** 入队发送（任意线程可调）；包头在发送时组装，确保用最新 peerId/session。 */
    private void enqueuePacket(byte[][] commands) {
        enqueue(() -> {
            try {
                sendPacketNow(commands);
            } catch (Exception e) {
                logSendFailure("发送", e);
            }
        });
    }

    /** 仅发送线程调用：组 ENet 包头并 socket.send。 */
    private void sendPacketNow(byte[][] commands) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[4];
        // peerID(12bit) | outgoingSessionID<<12 | sentTime 标志。
        // CONNECT 时 peerId=0xFFF（session 位自然为 3，主机走 peer==NULL 路径不校验）；
        // VERIFY 后 session 位必须等于主机分配的 outgoingSessionID，否则主机整包丢弃。
        Crypto.putBe16(header, 0, (peerId & 0xFFF)
                | ((outgoingSessionId & 0x3) << 12) | 0x8000);
        Crypto.putBe16(header, 2, (int) ((System.nanoTime() / 1000000L) & 0xFFFF));
        out.write(header, 0, 4);
        for (byte[] cmd : commands) out.write(cmd, 0, cmd.length);
        byte[] bytes = out.toByteArray();
        socket.send(new DatagramPacket(bytes, bytes.length, hostAddr, port));
    }
}
