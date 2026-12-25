package com.miracle.stream;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 自研协议 UDP 音频接收：Opus 裸帧（包格式见 {@link Protocol}，20 字节小端包头）
 * → MediaCodec audio/opus 解码（48kHz 立体声）→ AudioTrack 播放。
 *
 * 线程分工：收包线程只解析包头 + 小重排缓冲（等乱序包最多 30ms，超时跳过缺口
 * 计数），解码线程独占 MediaCodec/AudioTrack（stop 时由它自己释放，避免并发
 * 使用）。静音只调 AudioTrack 音量，解码照常跑，保持音画同步不断流。
 * 解码器起不来时不崩：继续收包计数排空，日志说明，画面不受影响。
 */
final class AudioReceiver {
    private static final int MAX_PACKET = 2048;
    private static final long REORDER_WAIT_MS = 30;
    private static final int DECODE_QUEUE_CAP = 50; // 10ms/帧 ≈ 500ms 上限，满了丢最旧

    private final String host;
    private final int serverPort;
    private final Probe.Logger logger;

    private DatagramSocket socket;
    private volatile boolean running;
    private volatile boolean pinging;
    private volatile int sessionId;
    private volatile boolean muted;
    private volatile AudioTrack track;
    private Thread recvThread;
    private Thread pingThread;
    private Thread decodeThread;

    private final BlockingQueue<byte[]> opusQueue =
            new ArrayBlockingQueue<>(DECODE_QUEUE_CAP);

    // 统计
    volatile long packets;
    volatile long framesDecoded;
    volatile long framesLost;
    volatile long decodeErrors;

    private boolean firstPacketLogged;
    private long lastBadPacketLogMs;
    private long lastStatsMs;
    private long statsPackets;
    private long statsDecoded;
    private long statsLost;

    AudioReceiver(String host, int serverPort, Probe.Logger logger) {
        this.host = host;
        this.serverPort = serverPort;
        this.logger = logger;
    }

    /** 绑 socket、起收包与解码线程（协商前调用）；ping 由 startPing 单独开。 */
    void start() throws Exception {
        socket = VideoReceiver.bindClientSocket(
                Protocol.CLIENT_UDP_AUDIO_PORT, logger, "audio", host);
        socket.setSoTimeout(5); // 短超时：兼作重排缓冲的缺口检查节拍
        running = true;
        decodeThread = new Thread(this::decodeLoop, "audio-decode");
        decodeThread.setDaemon(true);
        decodeThread.start();
        recvThread = new Thread(this::recvLoop, "audio-recv");
        recvThread.setDaemon(true);
        recvThread.start();
        logger.log("音频接收就绪 本地端口=" + socket.getLocalPort()
                + " 电脑=" + host + ":" + serverPort);
    }

    int localPort() {
        return socket != null ? socket.getLocalPort() : 0;
    }

    /** 协商完成、拿到 session_id 后调用：周期 ping 让电脑知道回送地址。 */
    void startPing(int sessionId) {
        this.sessionId = sessionId;
        if (pinging) return;
        pinging = true;
        pingThread = new Thread(this::pingLoop, "audio-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    void setMuted(boolean muted) {
        this.muted = muted;
        AudioTrack t = track;
        if (t != null) {
            try {
                t.setVolume(muted ? 0f : 1f);
            } catch (Exception ignored) {
                // track 正在释放，忽略
            }
        }
        logger.log("audio " + (muted ? "已静音" : "已取消静音"));
    }

    boolean isMuted() {
        return muted;
    }

    long packets() {
        return packets;
    }

    /** 干净停止：关 socket 解阻塞收包，解码线程自行释放 codec/track。幂等。 */
    void stop() {
        running = false;
        pinging = false;
        if (socket != null) socket.close();
        if (pingThread != null) pingThread.interrupt();
        if (recvThread != null) recvThread.interrupt();
        if (decodeThread != null) decodeThread.interrupt();
    }

    private void pingLoop() {
        try {
            InetAddress addr = InetAddress.getByName(host);
            long lastFailLogMs = 0;
            while (running && pinging) {
                byte[] ping = Protocol.udpPing(false, sessionId);
                try {
                    socket.send(new DatagramPacket(ping, ping.length, addr, serverPort));
                } catch (Exception e) {
                    long now = System.currentTimeMillis();
                    if (running && now - lastFailLogMs >= 10000) {
                        lastFailLogMs = now;
                        logger.log("audio ping 发送失败: " + e);
                    }
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException ignored) {
            // stop() 中断
        } catch (Exception e) {
            if (running) logger.log("audio ping 线程异常: " + e);
        }
    }

    // ---------- 收包 + 重排 ----------

    private void recvLoop() {
        byte[] buf = new byte[MAX_PACKET];
        TreeMap<Long, byte[]> reorder = new TreeMap<>();
        long nextSeq = -1; // 期望的下一个 seq（uint32 展开后的单调值）
        long gapSinceMs = 0;
        lastStatsMs = System.currentTimeMillis();
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            boolean received = false;
            try {
                socket.receive(packet);
                received = true;
            } catch (SocketTimeoutException e) {
                // 落到缺口检查
            } catch (Exception e) {
                if (running) logger.log("audio 收包异常: " + e);
                break;
            }
            if (received && packet.getLength() > 0) {
                long seq = parsePacket(packet.getData(), packet.getOffset(),
                        packet.getLength(), reorder, nextSeq);
                if (seq >= 0) {
                    if (nextSeq < 0) nextSeq = seq; // 首包定基准
                }
            }
            // 按序交付；缺口等 REORDER_WAIT_MS 后跳过
            while (nextSeq >= 0 && !reorder.isEmpty()) {
                byte[] frame = reorder.remove(nextSeq);
                if (frame != null) {
                    enqueueOpus(frame);
                    nextSeq++;
                    gapSinceMs = 0;
                    continue;
                }
                long first = reorder.firstKey();
                if (first < nextSeq) { // 迟到包，丢
                    reorder.remove(first);
                    continue;
                }
                long now = System.currentTimeMillis();
                if (gapSinceMs == 0) gapSinceMs = now;
                if (now - gapSinceMs >= REORDER_WAIT_MS) {
                    framesLost += first - nextSeq;
                    nextSeq = first;
                    gapSinceMs = 0;
                    continue;
                }
                break;
            }
            logStatsIfDue();
        }
    }

    /**
     * 解析一个 UDP 包，Opus 帧放入重排缓冲。返回展开后的 seq（以 nextSeq 为
     * 基准处理 uint32 回绕），无效包返回 -1。
     */
    private long parsePacket(byte[] data, int off, int len,
                             TreeMap<Long, byte[]> reorder, long nextSeq) {
        if (len < Protocol.AUDIO_HEADER_LEN
                || data[off] != 'M' || data[off + 1] != 'A'
                || data[off + 2] != Protocol.VERSION) {
            logBadPacket("非自研音频包 len=" + len);
            return -1;
        }
        int flags = data[off + 3] & 0xFF;
        if ((flags & Protocol.FLAG_PING) != 0) return -1;
        int pktSession = (int) Protocol.le32(data, off + 4);
        if (sessionId != 0 && pktSession != sessionId) {
            logBadPacket("session_id 不符 " + pktSession + " 期望 " + sessionId);
            return -1;
        }
        long rawSeq = Protocol.le32(data, off + 8);
        int payloadLen = Protocol.le16(data, off + 16);
        if (payloadLen <= 0 || Protocol.AUDIO_HEADER_LEN + payloadLen > len) {
            logBadPacket("负载长度异常 payload=" + payloadLen + " len=" + len);
            return -1;
        }
        packets++;
        if (!firstPacketLogged) {
            firstPacketLogged = true;
            logger.log("audio 收到第一个音频包 " + len + " 字节 seq=" + rawSeq
                    + " Opus帧=" + payloadLen + " 字节");
        }
        long seq = rawSeq;
        if (nextSeq >= 0) {
            // 把 rawSeq 展开到 nextSeq 附近（±2^31 内），处理回绕
            long base = nextSeq & ~0xFFFFFFFFL;
            seq = base + rawSeq;
            if (seq < nextSeq - 0x80000000L) seq += 0x100000000L;
            else if (seq > nextSeq + 0x80000000L) seq -= 0x100000000L;
            if (seq < nextSeq) return seq; // 迟到/重复，不入队
        }
        if (!reorder.containsKey(seq)) {
            byte[] frame = new byte[payloadLen];
            System.arraycopy(data, off + Protocol.AUDIO_HEADER_LEN,
                    frame, 0, payloadLen);
            reorder.put(seq, frame);
        }
        return seq;
    }

    private void enqueueOpus(byte[] frame) {
        if (!opusQueue.offer(frame)) {
            opusQueue.poll(); // 满了丢最旧，保实时性
            opusQueue.offer(frame);
            framesLost++;
        }
    }

    private void logStatsIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastStatsMs < 5000) return;
        long dPackets = packets - statsPackets;
        long dDecoded = framesDecoded - statsDecoded;
        long dLost = framesLost - statsLost;
        lastStatsMs = now;
        statsPackets = packets;
        statsDecoded = framesDecoded;
        statsLost = framesLost;
        if (dPackets > 0 || dDecoded > 0) {
            logger.log("audio 统计 包=" + packets + "(+5秒" + dPackets + ") 解码帧="
                    + framesDecoded + "(+" + dDecoded + ") 丢帧=" + framesLost
                    + "(+" + dLost + ") 解码错误=" + decodeErrors
                    + (muted ? " 静音中" : ""));
        }
    }

    // ---------- 解码 + 播放（解码线程独占） ----------

    private void decodeLoop() {
        MediaCodec codec = null;
        try {
            codec = createOpusDecoder();
            if (codec != null) {
                track = createAudioTrack();
                if (track != null) {
                    track.setVolume(muted ? 0f : 1f);
                    track.play();
                    logger.log("audio Opus 解码器与 AudioTrack 已就绪 48kHz 立体声");
                }
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running) {
                byte[] frame;
                try {
                    frame = opusQueue.poll(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (frame == null) {
                    if (codec != null) drainOutput(codec, info, 0);
                    continue;
                }
                if (codec == null) continue; // 无解码器：排空计数即可
                try {
                    feedInput(codec, frame);
                    drainOutput(codec, info, 5000);
                } catch (Exception e) {
                    decodeErrors++;
                    if (decodeErrors == 1 || decodeErrors % 100 == 0) {
                        logger.log("audio 解码异常（累计" + decodeErrors + "）: " + e);
                    }
                }
            }
        } catch (Exception e) {
            logger.log("audio 解码线程异常: " + e);
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (Exception ignored) {
                }
                track.release();
                track = null;
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
            logger.log("audio 已停止（包=" + packets + " 解码帧=" + framesDecoded
                    + " 丢帧=" + framesLost + "）");
        }
    }

    private MediaCodec createOpusDecoder() {
        // 首选：带 csd 的标准配置（Android 文档要求 Opus 三段 csd）
        try {
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    Protocol.AUDIO_SAMPLE_RATE, Protocol.AUDIO_CHANNELS);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()));
            format.setByteBuffer("csd-1", u64Native(0)); // pre-skip 纳秒，裸帧流为 0
            format.setByteBuffer("csd-2", u64Native(80_000_000L)); // seek pre-roll 80ms
            MediaCodec codec = MediaCodec.createDecoderByType(
                    MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, 0);
            codec.start();
            return codec;
        } catch (Exception e) {
            logger.log("audio 带 csd 创建 Opus 解码器失败(" + e + ")，试裸帧模式");
        }
        try {
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    Protocol.AUDIO_SAMPLE_RATE, Protocol.AUDIO_CHANNELS);
            MediaCodec codec = MediaCodec.createDecoderByType(
                    MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, 0);
            codec.start();
            logger.log("audio Opus 解码器裸帧模式已启动");
            return codec;
        } catch (Exception e) {
            logger.log("audio 创建 Opus 解码器失败，本次串流无声音: " + e);
            return null;
        }
    }

    /** OpusHead（RFC 7845，19 字节）：48kHz 立体声、pre-skip 0、映射族 0。 */
    private static byte[] opusHead() {
        byte[] h = new byte[19];
        byte[] magic = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
        System.arraycopy(magic, 0, h, 0, 8);
        h[8] = 1; // version
        h[9] = Protocol.AUDIO_CHANNELS;
        Protocol.putLe16(h, 10, 0); // pre-skip
        Protocol.putLe32(h, 12, Protocol.AUDIO_SAMPLE_RATE);
        Protocol.putLe16(h, 16, 0); // output gain
        h[18] = 0; // channel mapping family
        return h;
    }

    private static ByteBuffer u64Native(long v) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        b.putLong(v);
        b.flip();
        return b;
    }

    private AudioTrack createAudioTrack() {
        try {
            int minBuf = AudioTrack.getMinBufferSize(
                    Protocol.AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf,
                    Protocol.AUDIO_SAMPLE_RATE * Protocol.AUDIO_CHANNELS * 2 / 10);
            return new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
        } catch (Exception e) {
            logger.log("audio 创建 AudioTrack 失败，本次串流无声音: " + e);
            return null;
        }
    }

    private void feedInput(MediaCodec codec, byte[] frame) {
        int idx = codec.dequeueInputBuffer(5000);
        if (idx < 0) {
            decodeErrors++;
            return;
        }
        ByteBuffer in = codec.getInputBuffer(idx);
        if (in == null) return;
        in.clear();
        int n = Math.min(frame.length, in.capacity());
        in.put(frame, 0, n);
        codec.queueInputBuffer(idx, 0, n, 0, 0);
    }

    private void drainOutput(MediaCodec codec, MediaCodec.BufferInfo info,
                             long timeoutUs) {
        while (running) {
            int idx = codec.dequeueOutputBuffer(info, timeoutUs);
            timeoutUs = 0; // 只等第一块，后续非阻塞排空
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                logger.log("audio 解码输出格式 " + codec.getOutputFormat());
                continue;
            }
            if (idx < 0) return;
            ByteBuffer out = codec.getOutputBuffer(idx);
            if (out != null && info.size > 0 && track != null) {
                out.position(info.offset);
                out.limit(info.offset + info.size);
                byte[] pcm = new byte[info.size];
                out.get(pcm);
                track.write(pcm, 0, pcm.length);
                framesDecoded++;
            }
            codec.releaseOutputBuffer(idx, false);
        }
    }

    private void logBadPacket(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastBadPacketLogMs >= 1000) {
            lastBadPacketLogMs = now;
            logger.log("audio " + msg);
        }
    }
}
