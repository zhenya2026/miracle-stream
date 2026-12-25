package com.miracle.stream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 星核模式局域网主机自动扫描：mDNS（_nvstream._tcp）优先 + /24 子网探测 47989/serverinfo 兜底。
 * 可取消；切后台由界面调用 stop()。不含任何 Moonlight/阿西西代码。
 */
final class GsHostScanner {
    interface Callback {
        void onFound(String ip, String hostname, String source);

        void onDone(int foundCount, boolean cancelled);
    }

    private final Context context;
    private final Probe.Logger logger;
    private final Callback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<String> seen = ConcurrentHashMap.newKeySet();

    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    private WifiManager.MulticastLock multicastLock;
    private ExecutorService pool;

    GsHostScanner(Context context, Probe.Logger logger, Callback callback) {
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
        pool = Executors.newFixedThreadPool(32);
        new Thread(this::scan, "host-scan").start();
    }

    void stop() {
        if (!running.compareAndSet(true, false)) return;
        stopDiscovery();
        if (pool != null) pool.shutdownNow();
        releaseMulticastLock();
        logger.log("扫描已停止");
        callback.onDone(seen.size(), true);
    }

    private void scan() {
        logger.log("=== 扫描局域网主机 ===");
        if (LanNetwork.vpnActive()) {
            logger.log("检测到 VPN 已连接，扫描改走 WiFi 物理网络（绕过 VPN）");
        }
        logger.log("网络状态：VPN=" + LanNetwork.vpnActive()
                + " WiFi物理网络=" + LanNetwork.hasWifiNetwork()
                + " 手机WiFi IP=" + LanNetwork.selfIpv4());
        startDiscovery();
        List<String> targets = subnetTargets();
        // 上次连接成功的星核 IP 优先直探：网段推导错/换网时也能找回主机
        String remembered = context.getSharedPreferences("probe", Context.MODE_PRIVATE)
                .getString("ip", "");
        if (remembered != null && !remembered.isEmpty() && !targets.contains(remembered)) {
            targets.add(0, remembered);
            logger.log("优先探测上次连接的星核 IP: " + remembered);
        }
        if (targets.isEmpty()) {
            logger.log("没拿到手机 WiFi 网段，只靠 mDNS 发现；确认手机连着 WiFi");
        } else {
            logger.log("子网探测 " + targets.size() + " 个地址（47989/serverinfo，超时 900ms）…");
            CountDownLatch latch = new CountDownLatch(targets.size());
            for (String ip : targets) {
                if (!running.get()) break;
                pool.execute(() -> {
                    try {
                        if (running.get()) probeIp(ip, "子网扫描");
                    } finally {
                        latch.countDown();
                    }
                });
            }
            try {
                latch.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
        // 给 mDNS 多留几秒收尾
        try {
            Thread.sleep(3000);
        } catch (InterruptedException ignored) {
        }
        if (running.compareAndSet(true, false)) {
            stopDiscovery();
            if (pool != null) pool.shutdownNow();
            releaseMulticastLock();
            logger.log("=== 扫描完成，找到 " + seen.size() + " 台 ===");
            callback.onDone(seen.size(), false);
        }
    }

    // ---------- mDNS ----------

    private void startDiscovery() {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("miracle-stream-scan");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) {
                logger.log("mDNS 不可用，只走子网扫描");
                return;
            }
            discoveryListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String serviceType) {
                    logger.log("mDNS 发现已启动（_nvstream._tcp）");
                }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    logger.log("mDNS 发现服务: " + serviceInfo.getServiceName() + "，解析中…");
                    nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            InetAddress addr = info.getHost();
                            if (addr == null) return;
                            String ip = addr.getHostAddress();
                            logger.log("mDNS 解析: " + info.getServiceName() + " -> " + ip + ":" + info.getPort());
                            if (pool != null && running.get()) {
                                pool.execute(() -> probeIp(ip, "mDNS"));
                            }
                        }

                        @Override
                        public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                            logger.log("mDNS 解析失败: " + info.getServiceName() + " 错误码 " + errorCode);
                        }
                    });
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                }

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    logger.log("mDNS 启动失败，错误码 " + errorCode + "，只走子网扫描");
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                }
            };
            android.net.Network wifiNet = LanNetwork.wifiNetwork();
            if (wifiNet != null && android.os.Build.VERSION.SDK_INT >= 34) {
                // Android 14+ 可指定 mDNS 走 WiFi 物理网络，绕过 VPN
                nsdManager.discoverServices("_nvstream._tcp",
                        NsdManager.PROTOCOL_DNS_SD, wifiNet,
                        Runnable::run, discoveryListener);
            } else {
                nsdManager.discoverServices("_nvstream._tcp",
                        NsdManager.PROTOCOL_DNS_SD, discoveryListener);
            }
        } catch (Exception e) {
            logger.log("mDNS 异常，只走子网扫描: " + e.getMessage());
        }
    }

    private void stopDiscovery() {
        try {
            if (nsdManager != null && discoveryListener != null) {
                nsdManager.stopServiceDiscovery(discoveryListener);
            }
        } catch (Exception ignored) {
        }
        discoveryListener = null;
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }

    // ---------- 子网扫描 ----------

    /** 取手机当前 IPv4，推 /24 网段全部地址（去掉自己和广播）。 */
    private List<String> subnetTargets() {
        List<String> targets = new ArrayList<>();
        String self = selfIpv4();
        if (self == null) return targets;
        logger.log("手机 IP: " + self);
        String prefix = self.substring(0, self.lastIndexOf('.') + 1);
        for (int i = 1; i <= 254; i++) {
            String ip = prefix + i;
            if (!ip.equals(self)) targets.add(ip);
        }
        return targets;
    }

    private String selfIpv4() {
        // 优先 WiFi 物理网络地址，VPN 开着时默认网络是隧道、网段不对
        String wifiIp = LanNetwork.selfIpv4();
        if (wifiIp != null) return wifiIp;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network network = cm.getActiveNetwork();
                if (network != null) {
                    LinkProperties props = cm.getLinkProperties(network);
                    if (props != null) {
                        for (LinkAddress la : props.getLinkAddresses()) {
                            InetAddress addr = la.getAddress();
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                return addr.getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.log("取手机 IP 异常: " + e.getMessage());
        }
        return null;
    }

    private final java.util.concurrent.atomic.AtomicInteger probeErrors =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 探测单个 IP 的 serverinfo，命中且是 GameStream 主机才上报。
     *  双路径：先走 WiFi 物理网络（绕 VPN），失败再走系统默认网络兜底，
     *  防止绑定到错误网络时整段扫描全灭。 */
    private void probeIp(String ip, String source) {
        if (probeIpOnce(ip, source, true)) return;
        probeIpOnce(ip, source, false);
    }

    private boolean probeIpOnce(String ip, String source, boolean wifiPath) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":47989/serverinfo?uniqueid=scan&uuid=scan");
            conn = (HttpURLConnection) (wifiPath
                    ? LanNetwork.openConnection(url)
                    : LanNetwork.openConnectionDefault(url));
            conn.setConnectTimeout(900);
            conn.setReadTimeout(1500);
            conn.setRequestProperty("User-Agent", "miracle-stream-probe");
            int code = conn.getResponseCode();
            if (code != 200) {
                logger.log("探测 " + ip + " 返回 HTTP " + code + "（非星核 serverinfo）");
                return true;
            }
            String body;
            try (InputStream in = conn.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                body = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
            String hostname = GsProbe.tag(body, "hostname");
            String state = GsProbe.tag(body, "state");
            if (hostname.isEmpty() && state.isEmpty()) {
                logger.log("探测 " + ip + " 有响应但不是星核/GameStream 主机");
                return true;
            }
            if (seen.add(ip)) {
                String name = hostname.isEmpty() ? "(无名主机)" : hostname;
                logger.log("发现主机: " + name + " @ " + ip + "（" + source + "）状态 " + state);
                callback.onFound(ip, name, source);
            }
            return true;
        } catch (Exception e) {
            // 连不上多半是没主机；抽样打前几条错误，绑定路径异常时能定位
            if (!wifiPath && probeErrors.incrementAndGet() <= 3) {
                logger.log("探测 " + ip + " 失败（双路径均不通）: " + e);
            }
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
