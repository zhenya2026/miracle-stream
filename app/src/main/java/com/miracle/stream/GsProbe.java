package com.miracle.stream;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * 星核模式协议层（与自研协议并存）：NVHTTP 明文 47989（serverinfo/pair）+ TLS 47984（applist/launch/cancel）。
 * 依据社区公开协议笔记实现 GameStream gen7 配对，不含任何 Moonlight/阿西西代码。
 */
final class GsProbe {

    static final class App {
        final String id;
        final String title;

        App(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    /** 本地没有已存主机证书 = 确定未配对；与网络超时严格区分，超时绝不触发重新 PIN。 */
    static final class NotPairedException extends Exception {
        NotPairedException(String msg) { super(msg); }
    }

    private final Probe.Logger logger;
    private final File dir;
    private final Certs identity;
    private final SecureRandom random = new SecureRandom();

    String host;
    String uniqueId;
    int httpsPort = 47984;
    String appVersion = "";
    String serverState = "";
    String currentGame = "";
    final List<App> apps = new ArrayList<>();
    private X509Certificate serverCert; // 配对时拿到并钉住的主机证书

    GsProbe(File dir, Probe.Logger logger) throws Exception {
        this.dir = dir;
        this.logger = logger;
        this.identity = Certs.loadOrCreate(dir);
        File uidFile = new File(dir, "uniqueid.txt");
        if (uidFile.exists()) {
            uniqueId = new String(readAll(uidFile), StandardCharsets.UTF_8).trim();
        } else {
            byte[] raw = new byte[8];
            random.nextBytes(raw);
            uniqueId = hex(raw);
            writeAll(uidFile, uniqueId.getBytes(StandardCharsets.UTF_8));
        }
        File serverCertFile = new File(dir, "server-cert.pem");
        if (serverCertFile.exists()) {
            serverCert = Certs.parsePem(new String(readAll(serverCertFile), StandardCharsets.UTF_8));
        }
        logger.log("客户端身份就绪 uniqueid=" + uniqueId
                + " 客户端证书指纹=" + hex(sha256(identity.certDer)).substring(0, 16)
                + " 配对状态=" + (serverCert != null
                        ? "已配对（主机证书指纹=" + hex(sha256(serverCert.getEncoded())).substring(0, 16) + "，直接连接不输PIN）"
                        : "未配对（无已存主机证书，需输PIN）"));
    }

    /** 是否已有配对保存的主机证书。有则认已配对，applist 失败只报网络/主机问题。 */
    boolean hasStoredServerCert() {
        return serverCert != null;
    }

    // ---------- serverinfo ----------

    void serverInfo() throws Exception {
        String body = httpGet("http://" + host + ":47989/serverinfo?" + baseParams(), false, 10000);
        checkStatus(body, "serverinfo");
        appVersion = tag(body, "appversion");
        String hp = tag(body, "HttpsPort");
        if (!hp.isEmpty()) httpsPort = Integer.parseInt(hp.trim());
        serverState = tag(body, "state");
        currentGame = tag(body, "currentgame");
        logger.log("主机: " + tag(body, "hostname")
                + " appversion=" + appVersion
                + " HttpsPort=" + httpsPort
                + " state=" + serverState
                + " currentgame=" + currentGame
                + " PairStatus(明文恒0)=" + tag(body, "PairStatus")
                + " ServerCodecModeSupport=" + tag(body, "ServerCodecModeSupport"));
    }

    // ---------- 配对（gen7，SHA-256） ----------

    void pair(String pin) throws Exception {
        if (pin == null || pin.length() != 4) throw new IllegalArgumentException("PIN 必须是4位数字");
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        byte[] aesKey = Arrays.copyOf(sha256(concat(salt, pin.getBytes(StandardCharsets.US_ASCII))), 16);
        logger.log("配对开始 PIN=" + pin + " salt=" + hex(salt));
        logger.log("阶段1 getservercert：请求会一直挂着等你在电脑星核界面输入这个 PIN，输完才会返回");

        // 阶段1：发 salt + 客户端证书 PEM 的 hex，主机返回自己的证书 PEM hex
        String url1 = "http://" + host + ":47989/pair?" + baseParams()
                + "&devicename=MiracleStream&updateState=1&phrase=getservercert"
                + "&salt=" + hex(salt)
                + "&clientcert=" + hex(identity.certPem.getBytes(StandardCharsets.UTF_8));
        String body1 = httpGet(url1, false, 0); // 0=无限等 PIN 输入
        checkStatus(body1, "pair阶段1");
        requirePaired(body1, "pair阶段1");
        String plainCertHex = tag(body1, "plaincert");
        if (plainCertHex.isEmpty()) {
            throw new IllegalStateException("plaincert 为空：可能已有另一个配对在进行中，稍后再试");
        }
        String serverPem = new String(unhex(plainCertHex), StandardCharsets.UTF_8);
        X509Certificate newServerCert = Certs.parsePem(serverPem);
        logger.log("阶段1 成功，拿到主机证书 subject=" + newServerCert.getSubjectX500Principal().getName());

        // 阶段2：发 AES 加密的随机挑战，主机返回 ECB(hash || serverChallenge)
        byte[] clientChallenge = new byte[16];
        random.nextBytes(clientChallenge);
        String url2 = "http://" + host + ":47989/pair?" + baseParams()
                + "&devicename=MiracleStream&updateState=1"
                + "&clientchallenge=" + hex(aesEcb(aesKey, clientChallenge, true));
        String body2 = httpGet(url2, false, 10000);
        checkStatus(body2, "pair阶段2");
        requirePaired(body2, "pair阶段2");
        byte[] challengeResponse = aesEcb(aesKey, unhex(tag(body2, "challengeresponse")), false);
        if (challengeResponse.length < 48) {
            throw new IllegalStateException("challengeresponse 解密后长度异常: " + challengeResponse.length);
        }
        byte[] serverHash = Arrays.copyOfRange(challengeResponse, 0, 32);
        byte[] serverChallenge = Arrays.copyOfRange(challengeResponse, 32, 48);
        logger.log("阶段2 成功，拿到主机挑战");

        // 阶段3：发 ECB(SHA256(serverChallenge || 客户端证书签名 || clientSecret))
        byte[] clientSecret = new byte[16];
        random.nextBytes(clientSecret);
        byte[] clientHash = sha256(concat(serverChallenge,
                Certs.signatureBytes(identity.certDer), clientSecret));
        String url3 = "http://" + host + ":47989/pair?" + baseParams()
                + "&devicename=MiracleStream&updateState=1"
                + "&serverchallengeresp=" + hex(aesEcb(aesKey, clientHash, true));
        String body3 = httpGet(url3, false, 10000);
        checkStatus(body3, "pair阶段3");
        requirePaired(body3, "pair阶段3");
        byte[] pairingSecret = unhex(tag(body3, "pairingsecret"));
        if (pairingSecret.length <= 16) {
            throw new IllegalStateException("pairingsecret 长度异常: " + pairingSecret.length);
        }
        byte[] serverSecret = Arrays.copyOfRange(pairingSecret, 0, 16);
        byte[] serverSignature = Arrays.copyOfRange(pairingSecret, 16, pairingSecret.length);

        // 校验1：主机签名（防中间人）
        if (!Certs.verify(newServerCert.getPublicKey(), serverSecret, serverSignature)) {
            throw new IllegalStateException("主机签名校验失败（证书与签名对不上，停止信任这台主机）");
        }
        logger.log("阶段3 主机签名校验通过");
        // 校验2：阶段2 的哈希（PIN 对不对）
        byte[] expectedHash = sha256(concat(clientChallenge,
                Certs.signatureBytes(newServerCert.getEncoded()), serverSecret));
        if (!Arrays.equals(expectedHash, serverHash)) {
            throw new IllegalStateException("PIN 校验失败：计算机上输入的 PIN 与手机显示的不一致");
        }
        logger.log("阶段3 PIN 校验通过");

        // 阶段4：发 clientSecret || 客户端签名。失败时 status 仍是200，必须看 paired
        byte[] clientPairingSecret = concat(clientSecret, identity.sign(clientSecret));
        String url4 = "http://" + host + ":47989/pair?" + baseParams()
                + "&devicename=MiracleStream&updateState=1"
                + "&clientpairingsecret=" + hex(clientPairingSecret);
        String body4 = httpGet(url4, false, 10000);
        checkStatus(body4, "pair阶段4");
        if (!"1".equals(tag(body4, "paired").trim())) {
            throw new IllegalStateException("阶段4 主机拒绝配对（paired=0），证书未被接受");
        }
        logger.log("阶段4 成功，主机已接受客户端证书");

        // 阶段5：TLS pairchallenge，验证双向证书确实通过了
        serverCert = newServerCert;
        try {
            String body5 = httpGet("https://" + host + ":" + httpsPort + "/pair?" + baseParams()
                    + "&devicename=MiracleStream&updateState=1&phrase=pairchallenge", true, 10000);
            checkStatus(body5, "pair阶段5(TLS)");
            requirePaired(body5, "pair阶段5(TLS)");
        } catch (Exception e) {
            serverCert = null;
            throw new IllegalStateException("阶段5 TLS 验证失败，配对作废: " + e.getMessage(), e);
        }
        writeAll(new File(dir, "server-cert.pem"), serverPem.getBytes(StandardCharsets.UTF_8));
        // 落盘回读校验：读不回来就当场报错，绝不假装配对成功下次又输PIN
        X509Certificate reread = Certs.parsePem(new String(
                readAll(new File(dir, "server-cert.pem")), StandardCharsets.UTF_8));
        if (!Arrays.equals(reread.getEncoded(), serverCert.getEncoded())) {
            throw new IllegalStateException("主机证书落盘回读不一致，配对未保存");
        }
        logger.log("阶段5 TLS 双向证书验证通过，配对完成，主机证书已落盘回读校验（以后直接连接，不再输PIN）");
    }

    // ---------- applist / launch / cancel（TLS） ----------

    void appList() throws Exception {
        if (serverCert == null) throw new NotPairedException("尚未配对，没有钉住的主机证书");
        if (serverState.endsWith("_SERVER_BUSY")) {
            logger.log("提示: 主机忙(state=" + serverState + " currentgame=" + currentGame
                    + ")，applist 生成可能较慢，已放宽读取超时并自动重试");
        }
        // 主机忙/首次枚举应用时 applist 可能远超10s（真机实测 pairchallenge秒通、applist 10s超时），
        // 故连接10s/读取30s、最多3次。每次重试换新 uuid，避免主机按 uuid 去重挂起。
        String body = httpGetRetry(() -> "https://" + host + ":" + httpsPort + "/applist?" + baseParams(),
                true, 30000, 3, "applist");
        checkStatus(body, "applist");
        apps.clear();
        Matcher m = Pattern.compile("<App>(.*?)</App>", Pattern.DOTALL).matcher(body);
        while (m.find()) {
            String block = m.group(1);
            apps.add(new App(tag(block, "ID").trim(), tag(block, "AppTitle").trim()));
        }
        logger.log("应用列表共 " + apps.size() + " 个:");
        for (App app : apps) logger.log("  ID=" + app.id + "  " + app.title);
        if (apps.isEmpty()) logger.log("  （空列表：检查星核里有没有配置应用）");
    }

    /** launch 成功后交给串流页的参数：RTSP 地址 + 本次会话的 rikey。 */
    static final class SessionParams {
        final String host;
        final String sessionUrl;
        final byte[] riKey;
        final int riKeyId;

        SessionParams(String host, String sessionUrl, byte[] riKey, int riKeyId) {
            this.host = host;
            this.sessionUrl = sessionUrl;
            this.riKey = riKey;
            this.riKeyId = riKeyId;
        }
    }

    /** 旧签名兼容（MainActivity 现有调用）：默认 2340x1080。 */
    SessionParams launch(String appId, int fps) throws Exception {
        return launch(appId, fps, 2340, 1080);
    }

    /** 带分辨率的 launch：mode=宽x高xfps（如 1950x900x60），宽高不合法回落 2340x1080。 */
    SessionParams launch(String appId, int fps, int width, int height) throws Exception {
        final int modeW = (width < 320 || width > 7680) ? 2340 : width;
        final int modeH = (height < 320 || height > 7680) ? 1080 : height;
        byte[] riKey = new byte[16];
        byte[] riIvHead = new byte[4];
        random.nextBytes(riKey);
        random.nextBytes(riIvHead);
        int riKeyId = ((riIvHead[0] & 0xFF) << 24) | ((riIvHead[1] & 0xFF) << 16)
                | ((riIvHead[2] & 0xFF) << 8) | (riIvHead[3] & 0xFF);
        boolean busy = serverState.endsWith("_SERVER_BUSY") && !"0".equals(currentGame.trim());
        String verb = busy ? "resume" : "launch";
        logger.log("启动会话 " + verb + " appid=" + appId + " mode="
                + modeW + "x" + modeH + "x" + fps + " rikeyid=" + riKeyId);
        String body = httpGetRetry(() -> "https://" + host + ":" + httpsPort + "/" + verb + "?" + baseParams()
                + "&appid=" + appId
                + "&mode=" + modeW + "x" + modeH + "x" + fps
                + "&additionalStates=1&sops=1"
                + "&rikey=" + hex(riKey)
                + "&rikeyid=" + riKeyId
                + "&localAudioPlayMode=0"
                + "&surroundAudioInfo=196610"
                + "&remoteControllersBitmap=0&gcmap=0&gcpersist=1"
                + "&corever=1", true, 30000, 2, verb);
        checkStatus(body, verb);
        String sessionUrl = tag(body, "sessionUrl0").trim();
        logger.log("会话启动返回 sessionUrl0=" + sessionUrl);
        logger.log("gamesession=" + tag(body, "gamesession") + " resume=" + tag(body, "resume"));
        if (sessionUrl.isEmpty()) {
            throw new IllegalStateException(verb + " 返回的 sessionUrl0 为空，无法进入串流");
        }
        return new SessionParams(host, sessionUrl, riKey, riKeyId);
    }

    void cancel() throws Exception {
        String body = httpGetRetry(() -> "https://" + host + ":" + httpsPort + "/cancel?" + baseParams(),
                true, 30000, 3, "cancel");
        checkStatus(body, "cancel");
        logger.log("已请求取消会话 cancel=" + tag(body, "cancel"));
    }

    // ---------- HTTP ----------

    private String baseParams() {
        byte[] uuid = new byte[16];
        random.nextBytes(uuid);
        return "uniqueid=" + uniqueId + "&uuid=" + hex(uuid);
    }

    private interface UrlSupplier {
        String get();
    }

    /** TLS 接口重试：仅对 IOException（超时/连接/TLS）重试，退避1s/2s；业务状态错误不重试。 */
    private String httpGetRetry(UrlSupplier urlSupplier, boolean tls, int readTimeoutMs,
                                int maxAttempts, String what) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return httpGet(urlSupplier.get(), tls, readTimeoutMs);
            } catch (IOException e) {
                last = e;
                logger.log(what + " 第" + attempt + "/" + maxAttempts + "次失败: " + e);
                if (attempt < maxAttempts) {
                    long waitMs = attempt * 1000L;
                    logger.log(what + " " + waitMs + "ms 后重试（新连接、新uuid）");
                    Thread.sleep(waitMs);
                }
            }
        }
        throw last;
    }

    /** 双路径：先 WiFi 物理网络（绕 VPN），IOException 时走系统默认网络重试一次，
     *  防止 VPN 绑定改动绑到错误网络导致星核连接全灭。 */
    private String httpGet(String url, boolean tls, int readTimeoutMs) throws Exception {
        try {
            return httpGetPath(url, tls, readTimeoutMs, true);
        } catch (IOException e) {
            if (!LanNetwork.hasWifiNetwork()) throw e;
            logger.log("WiFi 物理网络路径失败（" + e + "），改走系统默认网络重试");
            return httpGetPath(url, tls, readTimeoutMs, false);
        }
    }

    private String httpGetPath(String url, boolean tls, int readTimeoutMs,
                               boolean wifiPath) throws Exception {
        logger.log("GET " + shorten(url) + (wifiPath ? "（WiFi物理网络）" : "（默认网络）"));
        HttpURLConnection conn = (HttpURLConnection) (wifiPath
                ? LanNetwork.openConnection(new URL(url))
                : LanNetwork.openConnectionDefault(new URL(url)));
        if (tls) {
            HttpsURLConnection https = (HttpsURLConnection) conn;
            https.setSSLSocketFactory(sslContext().getSocketFactory());
            https.setHostnameVerifier((hostname, session) -> true); // 证书靠钉住比对，不靠主机名
        }
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestMethod("GET");
        conn.setUseCaches(false);
        // Sunshine/星核是轻量 HTTP 服务：禁用连接复用，避免复用 pairchallenge 的半关闭连接挂起；
        // 明确 HTTP/1.1 语义与 Accept/User-Agent，与阶段5能通的请求保持一致并可对照日志。
        conn.setRequestProperty("Connection", "close");
        conn.setRequestProperty("Accept", "*/*");
        conn.setRequestProperty("User-Agent", "MiracleStream/0.4-stage1");
        long startMs = System.currentTimeMillis();
        try {
            conn.connect();
            if (tls) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                String cipher = "";
                String peer = "";
                try { cipher = https.getCipherSuite(); } catch (Exception ignored) { }
                try {
                    java.security.cert.Certificate[] certs = https.getServerCertificates();
                    if (certs.length > 0 && certs[0] instanceof X509Certificate) {
                        peer = ((X509Certificate) certs[0]).getSubjectX500Principal().getName();
                    }
                } catch (Exception ignored) { }
                logger.log("TLS 连接 cipher=" + cipher + " peer=" + peer
                        + " 耗时=" + (System.currentTimeMillis() - startMs) + "ms");
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = in == null ? "" : readText(in);
            logger.log("HTTP " + code + " 返回 " + body.length() + " 字节 耗时="
                    + (System.currentTimeMillis() - startMs) + "ms: "
                    + shorten(body.replaceAll("\\s+", " ")));
            return body;
        } catch (Exception e) {
            logger.log("请求异常 耗时=" + (System.currentTimeMillis() - startMs) + "ms: " + e);
            Throwable cause = e.getCause();
            while (cause != null) {
                logger.log("    原因链: " + cause);
                cause = cause.getCause();
            }
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private SSLContext sslContext() throws Exception {
        KeyManager keyManager = new X509KeyManager() {
            @Override public String[] getClientAliases(String keyType, java.security.Principal[] issuers) {
                return new String[]{"client"};
            }
            @Override public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, java.net.Socket socket) {
                return "client";
            }
            @Override public String[] getServerAliases(String keyType, java.security.Principal[] issuers) {
                return null;
            }
            @Override public String chooseServerAlias(String keyType, java.security.Principal[] issuers, java.net.Socket socket) {
                return null;
            }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[]{identity.certificate};
            }
            @Override public java.security.PrivateKey getPrivateKey(String alias) {
                return identity.privateKey;
            }
        };
        TrustManager trustManager = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (serverCert == null) {
                    throw new CertificateException("尚未配对，没有钉住的主机证书");
                }
                if (chain.length == 0 || !Arrays.equals(chain[0].getEncoded(), serverCert.getEncoded())) {
                    throw new CertificateException("主机证书与配对时钉住的不一致");
                }
            }
            @Override public X509Certificate[] getAcceptedIssuers() {
                return serverCert == null ? new X509Certificate[0] : new X509Certificate[]{serverCert};
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{keyManager}, new TrustManager[]{trustManager}, random);
        return ctx;
    }

    // ---------- 工具 ----------

    private void checkStatus(String body, String what) {
        Matcher m = Pattern.compile("status_code=\"([^\"]*)\"").matcher(body);
        String code = m.find() ? m.group(1) : "(无)";
        String message = "";
        Matcher mm = Pattern.compile("status_message=\"([^\"]*)\"").matcher(body);
        if (mm.find()) message = mm.group(1);
        if (!"200".equals(code)) {
            throw new IllegalStateException(what + " 失败 status_code=" + code
                    + (message.isEmpty() ? "" : " 原因: " + message));
        }
    }

    private void requirePaired(String body, String what) {
        if (!"1".equals(tag(body, "paired").trim())) {
            throw new IllegalStateException(what + " paired!=1");
        }
    }

    static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">(.*?)</" + name + ">", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] aesEcb(byte[] key, byte[] data, boolean encrypt) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        return cipher.doFinal(data);
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        s = s.trim();
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }

    private static String shorten(String s) {
        return s.length() <= 300 ? s : s.substring(0, 300) + "…(共" + s.length() + "字符)";
    }

    private static String readText(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeAll(File file, byte[] data) throws Exception {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
                out.flush();
                out.getFD().sync();
            }
            tmp.delete();
        }
    }
}
