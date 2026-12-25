package com.miracle.stream;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RTSP 协商（星核模式）：OPTIONS → DESCRIBE → SETUP audio/video/control → ANNOUNCE → PLAY。
 * 依据社区公开协议笔记（castaway gamestream-protocol-notes 附录 B/C）纯 Java 实现，
 * 不含 Moonlight/阿西西代码。
 *
 * 每请求一条新 TCP 连接，读到服务器关连接为止。sessionUrl 为 rtspenc:// 时整条
 * 请求/响应走 AES-128-GCM 加密帧：24 字节头 [BE32 0x80000000|明文长][BE32 seq]
 * [16 字节 tag] + 密文；IV 前 4 字节 seq 小端，尾部发 'C','R' / 收 'H','R'，
 * seq 从 1 递增、收发独立。
 */
final class Rtsp {
    /** 协商结果：各通道端口、ping 载荷、控制连接数据、加密开关。 */
    static final class Result {
        String sessionId;
        int audioPort = 48000;
        int videoPort = 47998;
        int controlPort = 47999;
        String audioPingPayload;
        String videoPingPayload;
        long connectData;
        int encryptionSupported = -1;
        int encryptionRequested = -1;
        int encryptionEnabled;
    }

    // encryptionEnabled 位定义
    static final int ENC_CONTROL_V2 = 1;
    static final int ENC_VIDEO = 2;
    static final int ENC_AUDIO = 4;

    private static final int WIDTH = 2340;
    private static final int HEIGHT = 1080;
    private final int fps;
    private final int bitrateKbps;

    private final String host;
    private final int port;
    private final boolean encrypted;
    private final String baseUrl;
    private final byte[] riKey;
    private final Probe.Logger logger;

    private int cSeq;
    private int sendSeq = 1;
    private int recvSeqExpected = 1;
    private String sessionId;

    Rtsp(String sessionUrl, String fallbackHost, byte[] riKey, Probe.Logger logger,
         int fps, int bitrateKbps) {
        this.fps = fps;
        this.bitrateKbps = bitrateKbps;
        this.riKey = riKey;
        this.logger = logger;
        String scheme = "rtspenc";
        String h = fallbackHost;
        int p = 48010;
        try {
            URI uri = new URI(sessionUrl.trim());
            if (uri.getScheme() != null) scheme = uri.getScheme();
            if (uri.getHost() != null) h = uri.getHost();
            if (uri.getPort() > 0) p = uri.getPort();
        } catch (Exception e) {
            logger.log("sessionUrl 解析失败(" + sessionUrl + ")，回退 " + h + ":" + p + " rtspenc");
        }
        this.host = h;
        this.port = p;
        this.encrypted = "rtspenc".equalsIgnoreCase(scheme);
        this.baseUrl = scheme + "://" + h + ":" + p;
        logger.log("RTSP 目标 " + baseUrl + (encrypted ? "（加密帧）" : "（明文）"));
    }

    /** 跑完 OPTIONS..ANNOUNCE 并返回协商结果；PLAY 单独调，方便先把收包 socket 备好。 */
    Result handshake() throws Exception {
        Result result = new Result();

        request("OPTIONS", baseUrl, null, null);

        Response describe = request("DESCRIBE", baseUrl,
                new String[]{"Accept: application/sdp"}, null);
        result.encryptionSupported = sdpInt(describe.body, "encryptionSupported");
        result.encryptionRequested = sdpInt(describe.body, "encryptionRequested");
        logger.log("DESCRIBE encryptionSupported=" + result.encryptionSupported
                + " encryptionRequested=" + result.encryptionRequested);

        // 加密协商：控制加密必开（主机支持时）；视频/音频仅主机 requested 时才开。
        if (result.encryptionSupported < 0) {
            result.encryptionEnabled = ENC_CONTROL_V2;
            logger.log("DESCRIBE 无加密字段，默认只开控制加密");
        } else {
            int enabled = result.encryptionSupported & ENC_CONTROL_V2;
            if (result.encryptionRequested > 0) {
                enabled |= result.encryptionRequested & result.encryptionSupported
                        & (ENC_VIDEO | ENC_AUDIO);
            }
            result.encryptionEnabled = enabled;
        }
        logger.log("encryptionEnabled=" + result.encryptionEnabled
                + "（控制=" + ((result.encryptionEnabled & ENC_CONTROL_V2) != 0)
                + " 视频=" + ((result.encryptionEnabled & ENC_VIDEO) != 0)
                + " 音频=" + ((result.encryptionEnabled & ENC_AUDIO) != 0) + "）");

        Response audio = request("SETUP", "streamid=audio/0/0",
                new String[]{"Transport: unicast;X-GS-ClientPort=50000-50001"}, null);
        result.audioPort = serverPort(audio, result.audioPort);
        result.audioPingPayload = audio.headers.get("x-ss-ping-payload");

        Response video = request("SETUP", "streamid=video/0/0",
                new String[]{"Transport: unicast;X-GS-ClientPort=50002-50003"}, null);
        result.videoPort = serverPort(video, result.videoPort);
        result.videoPingPayload = video.headers.get("x-ss-ping-payload");

        Response control = request("SETUP", "streamid=control/13/0", null, null);
        result.controlPort = serverPort(control, result.controlPort);
        String connectData = control.headers.get("x-ss-connect-data");
        if (connectData != null) {
            try {
                result.connectData = Long.parseLong(connectData.trim()) & 0xFFFFFFFFL;
            } catch (NumberFormatException e) {
                logger.log("X-SS-Connect-Data 解析失败: " + connectData);
            }
        }

        result.sessionId = sessionId;
        logger.log("SETUP 完成 session=" + sessionId
                + " audioPort=" + result.audioPort + " videoPort=" + result.videoPort
                + " controlPort=" + result.controlPort
                + " connectData=" + result.connectData
                + " videoPing=" + result.videoPingPayload
                + " audioPing=" + result.audioPingPayload);

        String sdp = buildSdp(result.encryptionEnabled);
        logger.log("ANNOUNCE SDP " + sdp.getBytes(StandardCharsets.US_ASCII).length + " 字节 请求画面=" + WIDTH + "x" + HEIGHT + "x" + fps + " 码率=" + bitrateKbps + "Kbps");
        request("ANNOUNCE", "streamid=control/13/0",
                new String[]{"Content-Type: application/sdp",
                        "Content-Length: " + sdp.getBytes(StandardCharsets.US_ASCII).length},
                sdp);
        return result;
    }

    void play() throws Exception {
        request("PLAY", "/", null, null);
        logger.log("PLAY 已确认，主机开始推流");
    }

    // ---------- SDP ----------

    private String buildSdp(int encryptionEnabled) {
        boolean videoEncrypted = (encryptionEnabled & ENC_VIDEO) != 0;
        StringBuilder sb = new StringBuilder();
        sb.append("v=0\r\n");
        sb.append("o=- 0 0 IN IP4 0.0.0.0\r\n");
        sb.append("s=No Name\r\n");
        sb.append("t=0 0\r\n");
        attr(sb, "x-ml-general.featureFlags", 3);
        attr(sb, "x-ss-general.encryptionEnabled", encryptionEnabled);
        attr(sb, "x-nv-audio.surround.numChannels", 2);
        attr(sb, "x-nv-audio.surround.channelMask", 3);
        attr(sb, "x-nv-audio.surround.AudioQuality", 0);
        attr(sb, "x-nv-aqos.packetDuration", 5);
        attr(sb, "x-nv-video[0].packetSize", videoEncrypted ? 1360 : 1392);
        attr(sb, "x-nv-video[0].clientViewportWd", WIDTH);
        attr(sb, "x-nv-video[0].clientViewportHt", HEIGHT);
        attr(sb, "x-nv-video[0].maxFPS", fps);
        attr(sb, "x-nv-vqos[0].bw.maximumBitrateKbps", bitrateKbps);
        attr(sb, "x-ml-video.configuredBitrateKbps", bitrateKbps);
        attr(sb, "x-nv-video[0].clientRefreshRateX100", fps * 100);
        attr(sb, "x-nv-video[0].videoEncoderSlicesPerFrame", 1);
        attr(sb, "x-nv-video[0].maxNumReferenceFrames", 1);
        attr(sb, "x-nv-vqos[0].bitStreamFormat", 0); // 0=H.264
        attr(sb, "x-nv-general.useReliableUdp", 13);
        attr(sb, "x-nv-vqos[0].fec.minRequiredFecPackets", 2);
        attr(sb, "x-nv-video[0].encoderCscMode", 2); // 709 limited = (1<<1)|0
        return sb.toString();
    }

    private static void attr(StringBuilder sb, String name, int value) {
        // 属性格式 a=name:value \r\n（冒号值后带尾空格，主机解析器按此预期）
        sb.append("a=").append(name).append(':').append(value).append(" \r\n");
    }

    // ---------- 请求/响应 ----------

    private static final class Response {
        int status;
        final Map<String, String> headers = new HashMap<>();
        String body = "";
    }

    private Response request(String method, String url, String[] extraHeaders, String body)
            throws Exception {
        cSeq++;
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(url).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(cSeq).append("\r\n");
        sb.append("X-GS-ClientVersion: 14\r\n");
        sb.append("Host: 0.0.0.0\r\n");
        if (sessionId != null) sb.append("Session: ").append(sessionId).append("\r\n");
        if (extraHeaders != null) {
            for (String h : extraHeaders) sb.append(h).append("\r\n");
        }
        sb.append("\r\n");
        if (body != null) sb.append(body);
        String text = sb.toString();
        logger.log("RTSP >> " + method + " " + url + " CSeq=" + cSeq);

        String responseText = exchange(text);
        Response resp = parseResponse(responseText);
        logger.log("RTSP << " + method + " " + resp.status
                + (resp.headers.containsKey("session")
                        ? " Session=" + resp.headers.get("session") : "")
                + (resp.headers.containsKey("transport")
                        ? " Transport=" + resp.headers.get("transport") : ""));
        if (resp.status != 200) {
            throw new IllegalStateException("RTSP " + method + " 失败 status=" + resp.status
                    + " 响应: " + shorten(responseText.replaceAll("\\s+", " ")));
        }
        String session = resp.headers.get("session");
        if (session != null) {
            int semi = session.indexOf(';');
            sessionId = (semi >= 0 ? session.substring(0, semi) : session).trim();
        }
        return resp;
    }

    /** 一条 TCP 连接发一个请求，读到服务器关连接。 */
    private String exchange(String requestText) throws Exception {
        byte[] plain = requestText.getBytes(StandardCharsets.US_ASCII);
        byte[] raw;
        try (Socket socket = new Socket()) {
            LanNetwork.bind(socket, host);
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setSoTimeout(10000);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            if (encrypted) {
                out.write(encryptFrame(plain));
            } else {
                out.write(plain);
            }
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            try {
                int n;
                while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
            } catch (SocketTimeoutException e) {
                if (buf.size() == 0) throw e;
                logger.log("RTSP 读超时但已收到 " + buf.size() + " 字节，按已有数据解析");
            }
            raw = buf.toByteArray();
        }
        if (raw.length == 0) throw new IllegalStateException("RTSP 无响应（连接被直接关闭）");
        if (!encrypted) return new String(raw, StandardCharsets.US_ASCII);
        return new String(decryptFrames(raw), StandardCharsets.US_ASCII);
    }

    private byte[] encryptFrame(byte[] plain) throws Exception {
        int seq = sendSeq++;
        Crypto.Encrypted enc = Crypto.gcmEncrypt(riKey, Crypto.ivWithSeq(seq, 'C', 'R'), plain);
        byte[] frame = new byte[24 + enc.cipher.length];
        Crypto.putBe32(frame, 0, 0x80000000L | plain.length);
        Crypto.putBe32(frame, 4, seq);
        System.arraycopy(enc.tag, 0, frame, 8, 16);
        System.arraycopy(enc.cipher, 0, frame, 24, enc.cipher.length);
        return frame;
    }

    private byte[] decryptFrames(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int off = 0;
        while (off + 24 <= raw.length) {
            long lenWord = Crypto.be32(raw, off);
            int plainLen = (int) (lenWord & 0x7FFFFFFFL);
            long seq = Crypto.be32(raw, off + 4);
            if (plainLen < 0 || off + 24 + plainLen > raw.length) {
                throw new IllegalStateException("RTSP 加密帧长度异常 plainLen=" + plainLen
                        + " 总长=" + raw.length);
            }
            if (seq != recvSeqExpected) {
                logger.log("RTSP 收帧 seq=" + seq + " 期望=" + recvSeqExpected + "（继续按帧内 seq 解密）");
            }
            recvSeqExpected = (int) seq + 1;
            byte[] plain = Crypto.gcmDecrypt(riKey, Crypto.ivWithSeq(seq, 'H', 'R'),
                    raw, off + 24, plainLen, raw, off + 8);
            out.write(plain, 0, plain.length);
            off += 24 + plainLen;
        }
        if (off != raw.length) {
            logger.log("RTSP 响应尾部多出 " + (raw.length - off) + " 字节，忽略");
        }
        return out.toByteArray();
    }

    private Response parseResponse(String text) {
        Response resp = new Response();
        int split = text.indexOf("\r\n\r\n");
        String head = split >= 0 ? text.substring(0, split) : text;
        resp.body = split >= 0 ? text.substring(split + 4) : "";
        String[] lines = head.split("\r\n");
        if (lines.length > 0) {
            // RTSP/1.0 200 OK
            String[] parts = lines[0].split(" ");
            if (parts.length >= 2) {
                try {
                    resp.status = Integer.parseInt(parts[1].trim());
                } catch (NumberFormatException ignored) {
                    resp.status = -1;
                }
            }
        }
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String name = lines[i].substring(0, colon).trim().toLowerCase(java.util.Locale.US);
                String value = lines[i].substring(colon + 1).trim();
                if (!resp.headers.containsKey(name)) resp.headers.put(name, value);
            }
        }
        return resp;
    }

    private int serverPort(Response resp, int fallback) {
        String transport = resp.headers.get("transport");
        if (transport != null) {
            Matcher m = Pattern.compile("server_port=(\\d+)").matcher(transport);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        logger.log("SETUP 响应无 server_port，用默认 " + fallback);
        return fallback;
    }

    private static int sdpInt(String body, String name) {
        Matcher m = Pattern.compile(Pattern.quote(name) + ":(\\d+)").matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static String shorten(String s) {
        return s.length() <= 300 ? s : s.substring(0, 300) + "…(共" + s.length() + "字符)";
    }
}
