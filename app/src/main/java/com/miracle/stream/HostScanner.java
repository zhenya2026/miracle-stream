package com.miracle.stream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 局域网发现（自研协议，与 host/discovery.go 对齐）：
 * UDP 48995 广播发 "MIRACLE_DISCOVER"，主机单播回 JSON
 * {"magic":"MIRACLE_STREAM","version":1,"name":主机名,"ips":[...],
 *  "control_port":48990,"video_port":48991,"audio_port":48992}；
 * 主机每 3 秒也向 48995 广播同一 JSON，本类绑 48995 被动收得到。
 * UDP 没发现时兜底：/24 子网扫 TCP 48990，连上读 hello 确认是奇迹串流主机
 * （只读 hello 不鉴权，不消耗配对码、不触发鉴权锁定）。
 * 可取消；切后台由界面调用 stop()。
 */
final class HostScanner {
    interface Callback {
        void onFound(String ip, String hostname, String source);

        void onDone(int foundCount, boolean cancelled);
    }

    static final int DISCOVERY_PORT = 48995;
    private static final byte[] QUERY = "MIRACLE_DISCOVER".getBytes(StandardCharsets.UTF_8);
    private static final long LISTEN_MS = 6000;
    private static final long FALLBACK_AT_MS = 2500;

    private final Context context;
    private final Probe.Logger logger;
    private final Callback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean doneSent = new AtomicBoolean(false);
    private final Set<String> seen = ConcurrentHashMap.newKeySet();

    private volatile DatagramSocket socket;
    private WifiManager.MulticastLock multicastLock;
    private ExecutorService pool;

    HostScanner(Context context, Probe.Logger logger, Callback callback) {
        this.context = context.getApplicationContext();
        this.logger = logger;
        this.callback = callback;
    }

    boolean isRunning() {
        return running.get();
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        seen.clear();
        doneSent.set(false);
        pool = Executors.newFixedThreadPool(32);
        new Thread(this::scan, "host-scan").start();
    }

    void stop() {
        if (!running.compareAndSet(true, false)) return;
        DatagramSocket s = socket;
        if (s != null) s.close();
        if (pool != null) pool.shutdownNow();
        releaseMulticastLock();
        logger.log("扫描已停止");
        sendDone(true);
    }

    private void sendDone(boolean cancelled) {
        if (doneSent.compareAndSet(false, true)) {
            callback.onDone(seen.size(), cancelled);
        }
    }

    private void scan() {
        logger.log("=== 发现局域网主机（UDP " + DISCOVERY_PORT + " 广播查询）===");
        if (LanNetwork.vpnActive()) {
            logger.log("检测到 VPN 已连接，发现改走 WiFi 物理网络（绕过 VPN）");
        }
        acquireMulticastLock();
        String self = selfIpv4();
        if (self != null) logger.log("手机 IP: " + self);
        Thread fallback = null;
        try {
            socket = openSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(400);
            long start = System.currentTimeMillis();
            long nextQuery = 0;
            boolean fallbackStarted = false;
            byte[] buf = new byte[2048];
            while (running.get()
                    && System.currentTimeMillis() - start < LISTEN_MS) {
                long now = System.currentTimeMillis();
                if (now >= nextQuery) {
                    sendQuery(self);
                    nextQuery = now + 1200;
                }
                if (!fallbackStarted && seen.isEmpty()
                        && now - start >= FALLBACK_AT_MS && self != null) {
                    fallbackStarted = true;
                    logger.log("UDP 暂未发现，子网扫 TCP "
                            + Protocol.TCP_CONTROL_PORT + " 兜底…");
                    fallback = new Thread(() -> subnetScan(self), "host-scan-tcp");
                    fallback.setDaemon(true);
                    fallback.start();
                }
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    socket.receive(packet);
                    handlePacket(packet);
                } catch (java.net.SocketTimeoutException ignored) {
                    // 轮询检查超时/重发查询
                } catch (Exception e) {
                    if (running.get()) {
                        logger.log("发现收包异常: " + e.getMessage());
                    }
                    break;
                }
            }
        } catch (Exception e) {
            if (running.get()) logger.log("发现异常: " + e.getMessage());
        } finally {
            if (fallback != null) {
                try {
                    fallback.join(4000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            DatagramSocket s = socket;
            socket = null;
            if (s != null) s.close();
            if (pool != null) pool.shutdownNow();
            releaseMulticastLock();
            if (running.compareAndSet(true, false)) {
                logger.log("=== 发现完成，找到 " + seen.size() + " 台 ===");
                sendDone(false);
            }
        }
    }

    /** 优先绑 48995（收得到主机周期广播），被占则退随机端口（只收查询回复）。 */
    private DatagramSocket openSocket() throws Exception {
        try {
            DatagramSocket s = new DatagramSocket(null);
            LanNetwork.bindLan(s); // VPN 开着时广播也要走 WiFi 物理网络
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(DISCOVERY_PORT));
            return s;
        } catch (Exception e) {
            logger.log("绑发现端口 " + DISCOVERY_PORT + " 失败（" + e.getMessage()
                    + "），改随机端口发查询");
            DatagramSocket s = new DatagramSocket(null);
            LanNetwork.bindLan(s);
            s.bind(new InetSocketAddress(0));
            return s;
        }
    }

    private void sendQuery(String self) {
        List<String> targets = new ArrayList<>();
        targets.add("255.255.255.255");
        if (self != null) {
            String subnetBroadcast = self.substring(0, self.lastIndexOf('.') + 1) + "255";
            if (!targets.contains(subnetBroadcast)) targets.add(subnetBroadcast);
        }
        for (String target : targets) {
            try {
                socket.send(new DatagramPacket(QUERY, QUERY.length,
                        InetAddress.getByName(target), DISCOVERY_PORT));
            } catch (Exception e) {
                logger.log("发现查询发送失败 " + target + ": " + e.getMessage());
            }
        }
    }

    private void handlePacket(DatagramPacket packet) {
        String text = new String(packet.getData(), packet.getOffset(),
                packet.getLength(), StandardCharsets.UTF_8).trim();
        if (!text.startsWith("{")) return; // 自己发的查询等杂包
        try {
            JSONObject obj = new JSONObject(text);
            if (!"MIRACLE_STREAM".equals(obj.optString("magic"))) return;
            String ip = packet.getAddress().getHostAddress();
            String name = obj.optString("name", "").trim();
            // 记住 MAC，设备详情「远程开机」(Wake-on-LAN) 用
            String mac = obj.optString("mac", "").trim();
            if (!mac.isEmpty() && ip != null) {
                context.getSharedPreferences("route", Context.MODE_PRIVATE)
                        .edit().putString("mac_" + ip, mac).apply();
            }
            report(ip, name.isEmpty() ? "电脑" : name, "UDP发现");
        } catch (Exception ignored) {
            // 不是主机回复，静默
        }
    }

    private void report(String ip, String name, String source) {
        if (ip == null || ip.isEmpty()) return;
        if (seen.add(ip)) {
            logger.log("发现主机: " + name + " @ " + ip + "（" + source + "）");
            callback.onFound(ip, name, source);
        }
    }

    // ---------- 子网 TCP 兜底 ----------

    private void subnetScan(String self) {
        String prefix = self.substring(0, self.lastIndexOf('.') + 1);
        List<String> targets = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            String ip = prefix + i;
            if (!ip.equals(self)) targets.add(ip);
        }
        CountDownLatch latch = new CountDownLatch(targets.size());
        for (String ip : targets) {
            if (!running.get() || pool == null || pool.isShutdown()) {
                latch.countDown();
                continue;
            }
            try {
                pool.execute(() -> {
                    try {
                        if (running.get()) probeTcp(ip);
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (Exception e) {
                latch.countDown();
            }
        }
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** 连 TCP 48990 读一行 hello，确认是奇迹串流主机才上报；不鉴权。 */
    private void probeTcp(String ip) {
        try (Socket s = new Socket()) {
            LanNetwork.bind(s, ip);
            s.connect(new InetSocketAddress(ip, Protocol.TCP_CONTROL_PORT), 400);
            s.setSoTimeout(800);
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    s.getInputStream(), StandardCharsets.UTF_8));
            String line = reader.readLine();
            if (line == null) return;
            JSONObject obj = new JSONObject(line);
            if (!Protocol.MSG_HELLO.equals(obj.optString("type"))) return;
            String name = obj.optString("host_name", "").trim();
            report(ip, name.isEmpty() ? "电脑" : name, "子网扫描");
        } catch (Exception ignored) {
            // 连不上/超时/不是主机，静默
        }
    }

    // ---------- 本机 IP / 多播锁 ----------

    private String selfIpv4() {
        // 优先 WiFi 物理网络地址：VPN 开着时 getActiveNetwork 是隧道，
        // 隧道地址推出的网段搜不到局域网主机。
        String wifiIp = LanNetwork.selfIpv4();
        if (wifiIp != null) return wifiIp;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network network = cm.getActiveNetwork();
                if (network != null) {
                    LinkProperties props = cm.getLinkProperties(network);
                    if (props != null) {
                        for (LinkAddress la : props.getLinkAddresses()) {
                            InetAddress addr = la.getAddress();
                            if (addr instanceof Inet4Address
                                    && !addr.isLoopbackAddress()) {
                                return addr.getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.log("取手机 IP 异常: " + e.getMessage());
        }
        try {
            for (NetworkInterface ni
                    : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()
                            && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wifi = (WifiManager)
                    context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("miracle-stream-scan");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }
}
