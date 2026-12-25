package com.miracle.stream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 电脑主机小助手功能客户端（文件互传 / 剪贴板 / 手机麦克风 / 远程关机），
 * 与串流共用同一电脑端程序、同一 TCP 端口 47990、同一口令 HMAC 鉴权，
 * 协议见 host/PROTOCOL.md 与 Protocol.java。
 *
 * <p>每项操作开一条独立连接（hello → auth → 命令），避免大文件堵住串流输入；
 * 全部在后台线程执行，回调在后台线程触发，界面层需自行切主线程。
 * 纯 Java 实现（不依赖 Android API / org.json），便于单测。</p>
 */
final class HelperClient {
    interface Logger {
        void log(String line);
    }

    /**
     * 界面状态回调（中文文案，可直接展示）。全部默认空实现：
     * 界面层（StreamActivity）只实现 onResult/onFileList/onClipboardText，
     * 带回调参数的接口走 onStatus/onError + 各自的 SimpleCallback 等。
     */
    interface Callback {
        default void onStatus(String message) { }

        default void onError(String operation, String message) { }

        /** 无参适配接口（ping/sendFile(String,byte[])/power 等）的结果。 */
        default void onResult(String action, boolean ok, String message) { }

        /** listFiles() 无参适配接口的结果：电脑端文件名列表。 */
        default void onFileList(List<String> files) { }

        /** getClipboard() 无参适配接口的结果。 */
        default void onClipboardText(String text) { }
    }

    interface SimpleCallback {
        void onSuccess(String message);

        void onError(String message);
    }

    interface ProgressCallback {
        void onProgress(long doneBytes, long totalBytes, int percent);
    }

    interface ListCallback {
        void onSuccess(List<FileInfo> files);

        void onError(String message);
    }

    interface ClipboardCallback {
        void onSuccess(String text);

        void onError(String message);
    }

    static final class FileInfo {
        final String name;
        final long size;
        final long mtimeSeconds;

        FileInfo(String name, long size, long mtimeSeconds) {
            this.name = name;
            this.size = size;
            this.mtimeSeconds = mtimeSeconds;
        }
    }

    private static final int CONTROL_PORT = 47990;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int IO_TIMEOUT_MS = 30000;
    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final int CHUNK = 256 * 1024;

    private final String host;
    private final String token;
    private final Logger logger;
    private final Callback callback;
    private final ExecutorService executor;

    private Socket micSocket;
    private OutputStream micOut;
    private volatile boolean micActive;

    HelperClient(String host, String token, Logger logger, Callback callback) {
        this.host = host;
        this.token = token == null ? "" : token.trim();
        this.logger = logger != null ? logger : line -> { };
        this.callback = callback != null ? callback : new Callback() {
            @Override public void onStatus(String message) { }
            @Override public void onError(String operation, String message) { }
        };
        this.executor = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "helper-client");
                t.setDaemon(true);
                return t;
            }
        });
    }

    void close() {
        micStop();
        executor.shutdownNow();
    }

    // ---------------- 对外接口 ----------------

    void ping(SimpleCallback cb) {
        run("测活", cb, conn -> {
            conn.sendJson("{\"type\":\"ping\"}");
            String resp = conn.readJsonChecked();
            return strField(resp, "message", "电脑主机在线");
        });
    }

    void sendFile(File file, ProgressCallback progress) {
        sendFile(file, progress, null);
    }

    void sendFile(File file, ProgressCallback progress, SimpleCallback cb) {
        run("发送文件", cb, conn -> {
            if (file == null || !file.isFile()) {
                throw new IOException("要发送的文件不存在");
            }
            long size = file.length();
            conn.sendJson("{\"type\":\"upload\",\"name\":" + jsonString(file.getName())
                    + ",\"size\":" + size + "}");
            String ready = conn.readJsonChecked();
            if (!"ready".equals(strField(ready, "type", ""))) {
                throw new IOException("电脑未就绪：" + ready);
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long sent = 0;
            long lastReport = 0;
            byte[] buf = new byte[CHUNK];
            try (InputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    conn.out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    sent += n;
                    if (progress != null && (sent - lastReport >= CHUNK || sent == size)) {
                        lastReport = sent;
                        progress.onProgress(sent, size, percent(sent, size));
                    }
                }
            }
            conn.out.flush();
            String done = conn.readJsonChecked();
            String remoteSha = strField(done, "sha256", "");
            if (!remoteSha.isEmpty() && !remoteSha.equals(hex(sha.digest()))) {
                throw new IOException("文件校验不一致，传输可能损坏，请重试");
            }
            return strField(done, "message", "已发送到电脑：" + file.getName());
        });
    }

    void listFiles(ListCallback cb) {
        executor.execute(() -> {
            try (Conn conn = connect()) {
                conn.sendJson("{\"type\":\"list_files\"}");
                String resp = conn.readJsonChecked();
                List<FileInfo> files = parseFileList(resp);
                callback.onStatus("电脑共享目录共 " + files.size() + " 个文件");
                if (cb != null) cb.onSuccess(files);
            } catch (Exception e) {
                fail("列文件", e, cb == null ? null : cb::onError);
            }
        });
    }

    void downloadFile(String name, File target, ProgressCallback progress) {
        downloadFile(name, target, progress, null);
    }

    void downloadFile(String name, File target, ProgressCallback progress,
                      SimpleCallback cb) {
        run("下载文件", cb, conn -> {
            conn.sendJson("{\"type\":\"download\",\"name\":" + jsonString(name) + "}");
            String head = conn.readJsonChecked();
            if (!"download_start".equals(strField(head, "type", ""))) {
                throw new IOException("电脑未开始发送：" + head);
            }
            long size = longField(head, "size", -1);
            if (size < 0) throw new IOException("电脑返回的文件大小不合法");
            File parent = target.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("无法创建下载目录");
            }
            File part = new File(target.getAbsolutePath() + ".part");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long got = 0;
            long lastReport = 0;
            byte[] buf = new byte[CHUNK];
            try (OutputStream out = new FileOutputStream(part)) {
                while (got < size) {
                    int n = conn.in.read(buf, 0, (int) Math.min(buf.length, size - got));
                    if (n < 0) throw new IOException("下载中断，已收到 " + got + "/" + size);
                    out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    got += n;
                    if (progress != null && (got - lastReport >= CHUNK || got == size)) {
                        lastReport = got;
                        progress.onProgress(got, size, percent(got, size));
                    }
                }
            }
            String end = conn.readJsonChecked();
            String remoteSha = strField(end, "sha256", "");
            if (!remoteSha.isEmpty() && !remoteSha.equals(hex(sha.digest()))) {
                part.delete();
                throw new IOException("文件校验不一致，下载可能损坏，请重试");
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("无法覆盖已有文件：" + target.getName());
            }
            if (!part.renameTo(target)) {
                throw new IOException("保存下载文件失败");
            }
            return "已下载到手机：" + target.getName();
        });
    }

    void getClipboard(ClipboardCallback cb) {
        executor.execute(() -> {
            try (Conn conn = connect()) {
                conn.sendJson("{\"type\":\"get_clipboard\"}");
                String resp = conn.readJsonChecked();
                String text = strField(resp, "text", "");
                callback.onStatus("已读取电脑剪贴板（" + text.length() + " 字）");
                if (cb != null) cb.onSuccess(text);
            } catch (Exception e) {
                fail("读剪贴板", e, cb == null ? null : cb::onError);
            }
        });
    }

    void setClipboard(String text, SimpleCallback cb) {
        run("写剪贴板", cb, conn -> {
            conn.sendJson("{\"type\":\"set_clipboard\",\"text\":"
                    + jsonString(text == null ? "" : text) + "}");
            String resp = conn.readJsonChecked();
            return strField(resp, "message", "已写入电脑剪贴板");
        });
    }

    /** action: "shutdown" / "restart"，默认延迟 5 秒（电脑上可取消）。 */
    void power(String action, SimpleCallback cb) {
        power(action, 5, cb);
    }

    void power(String action, int delaySeconds, SimpleCallback cb) {
        run("远程电源", cb, conn -> {
            if (!"shutdown".equals(action) && !"restart".equals(action)) {
                throw new IOException("电源动作只支持 shutdown/restart");
            }
            conn.sendJson("{\"type\":\"power\",\"action\":" + jsonString(action)
                    + ",\"delay_seconds\":" + delaySeconds + "}");
            String resp = conn.readJsonChecked();
            return strField(resp, "message",
                    "已下达" + ("shutdown".equals(action) ? "关机" : "重启") + "命令");
        });
    }

    // ---------------- 手机麦克风上行 ----------------
    // micStart 建长连接；micSendPcm 由录音线程调用（16 位小端 PCM）；
    // micStop 发结束帧并关闭。电脑端需虚拟声卡，缺失时 micStart 报错。

    void micStart(int sampleRate, int channels, SimpleCallback cb) {
        executor.execute(() -> {
            try {
                synchronized (this) {
                    if (micActive) throw new IOException("麦克风已在上行中");
                }
                Conn conn = connect();
                conn.socket.setSoTimeout(IO_TIMEOUT_MS);
                conn.sendJson("{\"type\":\"mic_start\",\"sample_rate\":" + sampleRate
                        + ",\"channels\":" + channels + ",\"bits\":16}");
                String resp = conn.readJsonChecked();
                if (!"mic_ready".equals(strField(resp, "type", ""))) {
                    conn.close();
                    throw new IOException("电脑未接受麦克风：" + resp);
                }
                synchronized (this) {
                    micSocket = conn.socket;
                    micOut = conn.out;
                    micActive = true;
                }
                String msg = strField(resp, "message", "手机麦克风已接通电脑");
                callback.onStatus(msg);
                if (cb != null) cb.onSuccess(msg);
            } catch (Exception e) {
                fail("麦克风", e, cb == null ? null : cb::onError);
            }
        });
    }

    /** 录音线程调用；返回 false 表示未接通或已断开。 */
    boolean micSendPcm(byte[] pcm, int offset, int length) {
        OutputStream out;
        synchronized (this) {
            if (!micActive || micOut == null) return false;
            out = micOut;
        }
        try {
            synchronized (out) {
                out.write((length >>> 24) & 0xFF);
                out.write((length >>> 16) & 0xFF);
                out.write((length >>> 8) & 0xFF);
                out.write(length & 0xFF);
                out.write(pcm, offset, length);
                out.flush();
            }
            return true;
        } catch (IOException e) {
            logger.log("麦克风上行中断：" + e.getMessage());
            micStop();
            return false;
        }
    }

    void micStop() {
        Socket socket;
        OutputStream out;
        synchronized (this) {
            if (!micActive) return;
            micActive = false;
            socket = micSocket;
            out = micOut;
            micSocket = null;
            micOut = null;
        }
        try {
            if (out != null) {
                synchronized (out) {
                    out.write(new byte[]{0, 0, 0, 0}); // 长度 0 = 结束帧
                    out.flush();
                }
            }
        } catch (IOException ignored) {
        }
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        callback.onStatus("手机麦克风已停止");
    }

    boolean isMicActive() {
        return micActive;
    }

    // ---------------- 界面适配接口（StreamActivity 调用形状） ----------------
    // 结果统一经 Callback.onResult/onFileList/onClipboardText 回界面；
    // 内部复用上面带回调的正式接口，协议与鉴权不变。

    private SimpleCallback resultCallback(String action) {
        return new SimpleCallback() {
            @Override
            public void onSuccess(String message) {
                callback.onResult(action, true, message);
            }

            @Override
            public void onError(String message) {
                callback.onResult(action, false, message);
            }
        };
    }

    void ping() {
        ping(resultCallback("测活"));
    }

    /** 发送内存中的文件内容到电脑共享目录（界面从相册/文件选择器读入后调用）。 */
    void sendFile(String fileName, byte[] data) {
        final byte[] bytes = data == null ? new byte[0] : data;
        final String name = fileName == null || fileName.trim().isEmpty()
                ? "miracle-file" : new File(fileName).getName();
        run("发送文件", resultCallback("发送文件"), conn -> {
            conn.sendJson("{\"type\":\"upload\",\"name\":" + jsonString(name)
                    + ",\"size\":" + bytes.length + "}");
            String ready = conn.readJsonChecked();
            if (!"ready".equals(strField(ready, "type", ""))) {
                throw new IOException("电脑未就绪：" + ready);
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(bytes);
            conn.out.write(bytes);
            conn.out.flush();
            String done = conn.readJsonChecked();
            String remoteSha = strField(done, "sha256", "");
            if (!remoteSha.isEmpty() && !remoteSha.equals(hex(sha.digest()))) {
                throw new IOException("文件校验不一致，传输可能损坏，请重试");
            }
            return strField(done, "message", "已发送到电脑：" + name);
        });
    }

    void listFiles() {
        listFiles(new ListCallback() {
            @Override
            public void onSuccess(List<FileInfo> files) {
                List<String> names = new ArrayList<>();
                for (FileInfo f : files) names.add(f.name);
                callback.onFileList(names);
            }

            @Override
            public void onError(String message) {
                callback.onResult("列文件", false, message);
            }
        });
    }

    void downloadFile(String name, File destFile) {
        downloadFile(name, destFile, null, resultCallback("接收文件"));
    }

    void getClipboard() {
        getClipboard(new ClipboardCallback() {
            @Override
            public void onSuccess(String text) {
                callback.onClipboardText(text);
            }

            @Override
            public void onError(String message) {
                callback.onResult("读剪贴板", false, message);
            }
        });
    }

    void setClipboard(String text) {
        setClipboard(text, resultCallback("写剪贴板"));
    }

    void power(String action) {
        power(action, resultCallback("远程电源"));
    }

    /** 单声道 16 位 PCM 上行（界面录音固定单声道）。 */
    void micStart(int sampleRate) {
        micStart(sampleRate, 1, resultCallback("麦克风"));
    }

    boolean micSendPcm(byte[] pcm16le, int length) {
        return micSendPcm(pcm16le, 0, length);
    }

    // ---------------- 连接与鉴权 ----------------

    private interface Op {
        String run(Conn conn) throws Exception;
    }

    private interface ErrorSink {
        void onError(String message);
    }

    private void run(String operation, SimpleCallback cb, Op op) {
        executor.execute(() -> {
            try (Conn conn = connect()) {
                String message = op.run(conn);
                callback.onStatus(message);
                if (cb != null) cb.onSuccess(message);
            } catch (Exception e) {
                fail(operation, e, cb == null ? null : cb::onError);
            }
        });
    }

    private void fail(String operation, Exception e, ErrorSink sink) {
        String message = friendly(e);
        logger.log(operation + "失败：" + message);
        callback.onError(operation, message);
        if (sink != null) sink.onError(message);
    }

    private static String friendly(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        return m;
    }

    private Conn connect() throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, CONTROL_PORT), CONNECT_TIMEOUT_MS);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(IO_TIMEOUT_MS);
        Conn conn = new Conn(socket);
        String hello = conn.readJsonRaw();
        if (!"hello".equals(strField(hello, "type", ""))) {
            conn.close();
            throw new IOException("对方不是奇迹串流电脑端（没回 hello）");
        }
        String nonce = strField(hello, "nonce", "");
        conn.sendJson("{\"type\":\"auth\",\"hmac\":\""
                + authHmacHex(token, nonce) + "\"}");
        String reply = conn.readJsonRaw();
        if (!"auth_ok".equals(strField(reply, "type", ""))) {
            conn.close();
            throw new IOException(strField(reply, "message",
                    "配对口令鉴权失败，请核对电脑上显示的配对码/口令"));
        }
        return conn;
    }

    static String authHmacHex(String pairingCode, String nonce) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pairingCode.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"));
        return hex(mac.doFinal(nonce.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class Conn implements AutoCloseable {
        final Socket socket;
        final BufferedInputStream in;
        final BufferedOutputStream out;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), CHUNK);
            this.out = new BufferedOutputStream(socket.getOutputStream(), CHUNK);
        }

        void sendJson(String json) throws IOException {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.write('\n');
            out.flush();
        }

        String readJsonRaw() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') break;
                line.write(b);
                if (line.size() > MAX_LINE_BYTES) {
                    throw new IOException("电脑返回消息过长");
                }
            }
            if (b < 0 && line.size() == 0) {
                throw new IOException("电脑已断开连接");
            }
            return new String(line.toByteArray(), StandardCharsets.UTF_8);
        }

        /** 读一行并把 {"type":"error"} 转成异常（中文 message）。 */
        String readJsonChecked() throws IOException {
            String json = readJsonRaw();
            if ("error".equals(strField(json, "type", ""))) {
                throw new IOException(strField(json, "message", "电脑返回错误"));
            }
            return json;
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------- 极简 JSON（只够本协议用） ----------------

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** 取字符串字段；找不到返回 def。处理引号、反斜杠、换行、Unicode 等转义。 */
    static String strField(String json, String key, String def) {
        int i = findValueStart(json, key);
        if (i < 0 || i >= json.length() || json.charAt(i) != '"') return def;
        StringBuilder sb = new StringBuilder();
        for (int p = i + 1; p < json.length(); p++) {
            char c = json.charAt(p);
            if (c == '"') return sb.toString();
            if (c == '\\' && p + 1 < json.length()) {
                char e = json.charAt(++p);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (p + 4 < json.length()) {
                            sb.append((char) Integer.parseInt(
                                    json.substring(p + 1, p + 5), 16));
                            p += 4;
                        }
                        break;
                    default: sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        return def;
    }

    static long longField(String json, String key, long def) {
        int i = findValueStart(json, key);
        if (i < 0) return def;
        int p = i;
        if (p < json.length() && json.charAt(p) == '-') p++;
        int start = p;
        while (p < json.length() && Character.isDigit(json.charAt(p))) p++;
        if (p == start) return def;
        try {
            return Long.parseLong(json.substring(i, p));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int findValueStart(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return -1;
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) return -1;
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        return p;
    }

    static List<FileInfo> parseFileList(String json) {
        List<FileInfo> out = new ArrayList<>();
        int i = json.indexOf('[');
        if (i < 0) return out;
        while (true) {
            int open = json.indexOf('{', i);
            if (open < 0) break;
            int close = matchingBrace(json, open);
            if (close < 0) break;
            String obj = json.substring(open, close + 1);
            String name = strField(obj, "name", "");
            if (!name.isEmpty()) {
                out.add(new FileInfo(name, longField(obj, "size", 0),
                        longField(obj, "mtime", 0)));
            }
            i = close + 1;
        }
        return out;
    }

    private static int matchingBrace(String s, int open) {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\') i++;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int percent(long done, long total) {
        if (total <= 0) return 100;
        return (int) Math.min(100, done * 100 / total);
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }
}
