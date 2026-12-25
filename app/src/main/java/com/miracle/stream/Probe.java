package com.miracle.stream;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 自研协议垫片：保留旧界面（MainActivity）用到的签名，内部全部走两端自研协议
 * （见 {@link Protocol} 与 host/PROTOCOL.md），不再连接星核/Sunshine。
 *
 * <ul>
 *   <li>{@link #serverInfo()}：TCP 48990 连上读 hello（不鉴权、不消耗配对码），
 *       确认对方是奇迹串流计算机端。</li>
 *   <li>{@link #pair(String)}：用计算机端显示的 6 位配对码（或持久口令）做
 *       HMAC 鉴权；主机用配对码鉴权成功会在 auth_ok 里下发持久口令 token
 *       并轮换配对码，本类把 token 按主机落盘保存，之后免输码。</li>
 *   <li>{@link #hasStoredServerCert()}：本地已存该主机的持久口令 = 已配对。</li>
 *   <li>{@link #appList()}：用已存口令鉴权 + ping 验活，应用列表固定一项 Desktop。</li>
 *   <li>{@link #launch(String, int)}：只组会话参数（miracle://host:port?code=口令），
 *       真正的 start_stream 协商由 StreamSession 打开串流页时完成。</li>
 *   <li>{@link #cancel()}：新开连接鉴权后发 stop_stream。</li>
 * </ul>
 * 口令只存本机 filesDir，不进日志。
 */
final class Probe {
    interface Logger {
        void log(String line);
    }

    static final class App {
        final String id;
        final String title;

        App(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    /** 本地没有已存口令 = 确定未配对；与网络超时严格区分，超时绝不触发重新输码。 */
    static final class NotPairedException extends Exception {
        NotPairedException(String msg) { super(msg); }
    }

    /** 主机明确拒绝鉴权（code=auth_failed 需重新配对 / auth_locked 限速等待）。
     *  与网络无响应严格区分：auth_failed 时界面应清掉旧口令并弹连接码输入，
     *  绝不能拿失效口令反复重试把 IP 锁死。 */
    static final class AuthRejectedException extends Exception {
        final String code;
        AuthRejectedException(String code, String msg) {
            super(msg);
            this.code = code == null ? "" : code;
        }
        boolean needPair() { return "auth_failed".equals(code); }
        boolean locked() { return "auth_locked".equals(code); }
    }

    /** launch 组好的会话参数：sessionUrl 形如 miracle://host:48990?code=持久口令。 */
    static final class SessionParams {
        final String host;
        final String sessionUrl;
        final byte[] riKey; // 自研协议不用，保留字段兼容旧界面
        final int riKeyId;

        SessionParams(String host, String sessionUrl, byte[] riKey, int riKeyId) {
            this.host = host;
            this.sessionUrl = sessionUrl;
            this.riKey = riKey;
            this.riKeyId = riKeyId;
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int IO_TIMEOUT_MS = 10000;
    private static final String CRED_FILE = "miracle-credentials.properties";

    private final Logger logger;
    private final File dir;
    private final Properties credentials = new Properties();

    String host;
    String uniqueId;
    String appVersion = "";
    String serverState = "";
    String currentGame = "";
    String hostName = "";
    final List<App> apps = new ArrayList<>();

    Probe(File dir, Logger logger) throws Exception {
        this.dir = dir;
        this.logger = logger;
        File uidFile = new File(dir, "uniqueid.txt");
        if (uidFile.exists()) {
            uniqueId = new String(readAll(uidFile), StandardCharsets.UTF_8).trim();
        } else {
            byte[] raw = new byte[8];
            new SecureRandom().nextBytes(raw);
            uniqueId = hex(raw);
            writeAll(uidFile, uniqueId.getBytes(StandardCharsets.UTF_8));
        }
        File credFile = new File(dir, CRED_FILE);
        if (credFile.exists()) {
            try (FileInputStream in = new FileInputStream(credFile)) {
                credentials.load(in);
            } catch (IOException e) {
                logger.log("已存口令读取失败（将按未配对处理）: " + e.getMessage());
                credentials.clear();
            }
        }
        logger.log("自研协议就绪 uniqueid=" + uniqueId
                + " 已配对主机数=" + credentials.size());
    }

    /** 当前 host 已存的持久口令；没有返回空串。 */
    String credential() {
        if (host == null) return "";
        String v = credentials.getProperty(host.trim().toLowerCase(java.util.Locale.US), "");
        return v == null ? "" : v.trim();
    }

    /** 是否已配对过当前主机（本地有持久口令）。有则免输码，失败只报网络/主机问题。 */
    boolean hasStoredServerCert() {
        return !credential().isEmpty();
    }

    // ---------- serverinfo：连上读 hello，不鉴权 ----------

    void serverInfo() throws Exception {
        try (Conn conn = connect()) {
            hostName = conn.hello.optString("host_name", "");
            appVersion = String.valueOf(conn.hello.optInt("version", Protocol.VERSION));
            serverState = "online";
            logger.log("主机在线: " + (hostName.isEmpty() ? host : hostName)
                    + " 协议版本=" + appVersion + " 控制口=" + controlPort());
        }
    }

    // ---------- 配对：配对码/口令 HMAC 鉴权，保存下发的持久口令 ----------

    void pair(String code) throws Exception {
        String given = code == null ? "" : code.trim();
        if (given.isEmpty()) throw new IllegalArgumentException("配对码为空");
        try (Conn conn = connect()) {
            JSONObject reply = auth(conn, given, isPin(given) ? "pin" : "token");
            String token = reply.optString("token", "").trim();
            // 用 6 位配对码鉴权时主机下发持久口令并轮换配对码，必须存 token；
            // 直接用持久口令鉴权时无 token 字段，存输入本身。
            saveCredential(token.isEmpty() ? given : token);
            hostName = reply.optString("host_name", hostName);
            logger.log(token.isEmpty()
                    ? "鉴权通过（持久口令），已保存"
                    : "配对成功，主机已下发持久口令并保存（以后免输配对码）");
        }
    }

    // ---------- 应用列表：已存口令鉴权 + ping 验活，固定 Desktop 一项 ----------

    void appList() throws Exception {
        String cred = credential();
        if (cred.isEmpty()) {
            throw new NotPairedException("尚未配对，本地没有这台主机的口令");
        }
        try (Conn conn = connect()) {
            JSONObject reply = auth(conn, cred, "token");
            String token = reply.optString("token", "").trim();
            if (!token.isEmpty() && !token.equals(cred)) saveCredential(token);
            JSONObject ping = new JSONObject();
            ping.put("type", Protocol.MSG_PING);
            conn.send(ping);
            JSONObject pong = conn.reader.read();
            if (pong == null || !Protocol.MSG_PONG.equals(pong.optString("type"))) {
                throw new IllegalStateException("主机鉴权通过但 ping 无响应");
            }
            hostName = pong.optString("host_name", hostName);
        }
        apps.clear();
        apps.add(new App("desktop", "Desktop（电脑桌面）"));
        logger.log("应用列表共 1 个: Desktop（电脑桌面）");
    }

    /** 只组参数不真连：串流协商由 StreamSession 在串流页完成。 */
    SessionParams launch(String appId, int fps) throws Exception {
        String cred = credential();
        if (cred.isEmpty()) {
            throw new NotPairedException("尚未配对，没有可用的口令，无法启动会话");
        }
        String sessionUrl = "miracle://" + hostOnly() + ":" + controlPort()
                + "?code=" + cred;
        logger.log("会话参数已组好 appid=" + appId + " fps=" + fps
                + " host=" + hostOnly() + ":" + controlPort());
        return new SessionParams(host, sessionUrl, null, 0);
    }

    void cancel() throws Exception {
        String cred = credential();
        if (cred.isEmpty()) {
            throw new NotPairedException("尚未配对，没有口令可发停止指令");
        }
        try (Conn conn = connect()) {
            auth(conn, cred, "token");
            JSONObject stop = new JSONObject();
            stop.put("type", Protocol.MSG_STOP_STREAM);
            conn.send(stop);
            JSONObject reply = conn.reader.read(); // stream_ended，读不到也不算失败
            logger.log("已请求停止串流"
                    + (reply == null ? "" : "：" + reply.optString("reason", "")));
        }
    }

    // ---------- 连接与鉴权 ----------

    private static final class Conn implements AutoCloseable {
        final Socket socket;
        final Protocol.JsonLineReader reader;
        final OutputStream out;
        final JSONObject hello;

        Conn(Socket socket, Protocol.JsonLineReader reader, OutputStream out,
             JSONObject hello) {
            this.socket = socket;
            this.reader = reader;
            this.out = out;
            this.hello = hello;
        }

        void send(JSONObject obj) throws IOException {
            out.write(Protocol.encodeJsonLine(obj));
            out.flush();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private Conn connect() throws Exception {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalStateException("尚未配置主机地址");
        }
        Socket socket = new Socket();
        LanNetwork.bind(socket, hostOnly());
        try {
            socket.connect(new InetSocketAddress(hostOnly(), controlPort()),
                    CONNECT_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(IO_TIMEOUT_MS);
            Protocol.JsonLineReader reader =
                    new Protocol.JsonLineReader(socket.getInputStream());
            JSONObject hello = reader.read();
            if (hello == null) {
                throw new IllegalStateException("主机未返回握手响应（目标设备可能不是奇迹串流主机）");
            }
            if (Protocol.MSG_ERROR.equals(hello.optString("type"))) {
                throw new AuthRejectedException(hello.optString("code", ""),
                        hello.optString("message", "主机拒绝连接"));
            }
            if (!Protocol.MSG_HELLO.equals(hello.optString("type"))) {
                throw new IllegalStateException(
                        "对方不是奇迹串流计算机端（hello 类型不对：" + hello.optString("type") + "）");
            }
            return new Conn(socket, reader, socket.getOutputStream(), hello);
        } catch (Exception e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private static boolean isPin(String code) {
        return code != null && code.matches("\\d{6}");
    }

    private JSONObject auth(Conn conn, String code, String kind) throws Exception {
        String nonce = conn.hello.optString("nonce", "");
        JSONObject auth = new JSONObject();
        auth.put("type", Protocol.MSG_AUTH);
        auth.put("kind", kind);
        auth.put("hmac", Protocol.authHmacHex(code, nonce));
        conn.send(auth);
        JSONObject reply = conn.reader.read();
        if (reply == null) throw new IllegalStateException("鉴权时连接被主机关闭");
        if (!Protocol.MSG_AUTH_OK.equals(reply.optString("type"))) {
            throw new AuthRejectedException(reply.optString("code", "auth_failed"),
                    reply.optString("message",
                            "连接码错误，请核对计算机端托盘菜单里显示的连接码"));
        }
        return reply;
    }

    /** 清掉当前主机的已存口令（主机明确拒绝后调用，下次走重新配对）。 */
    void clearCredential() {
        if (host == null) return;
        credentials.remove(host.trim().toLowerCase(java.util.Locale.US));
        try {
            File target = new File(dir, CRED_FILE);
            try (FileOutputStream out = new FileOutputStream(target)) {
                credentials.store(out, "miracle-stream paired hosts");
            }
        } catch (IOException e) {
            logger.log("清除失效口令落盘失败: " + e.getMessage());
        }
    }

    private void saveCredential(String cred) throws IOException {
        credentials.setProperty(host.trim().toLowerCase(java.util.Locale.US), cred);
        File tmp = new File(dir, CRED_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            credentials.store(out, "miracle-stream paired hosts");
        }
        File target = new File(dir, CRED_FILE);
        if (!tmp.renameTo(target)) {
            // 个别文件系统 rename 不能覆盖，退回直接写
            try (FileOutputStream out = new FileOutputStream(target)) {
                credentials.store(out, "miracle-stream paired hosts");
            }
            tmp.delete();
        }
    }

    /** host 可带端口 host:port（公网直连改端口时用），与 StreamSession 一致。 */
    private String hostOnly() {
        String h = host == null ? "" : host.trim();
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon) {
            try {
                Integer.parseInt(h.substring(colon + 1));
                return h.substring(0, colon);
            } catch (NumberFormatException ignored) {
                // 不是端口，当完整主机名用
            }
        }
        return h;
    }

    private int controlPort() {
        String h = host == null ? "" : host.trim();
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon) {
            try {
                return Integer.parseInt(h.substring(colon + 1));
            } catch (NumberFormatException ignored) {
                // 不是端口，用默认控制口
            }
        }
        return Protocol.TCP_CONTROL_PORT;
    }

    // ---------- 小工具 ----------

    static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        if (s == null || s.length() % 2 != 0) return new byte[0];
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] readAll(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeAll(File file, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }
}
