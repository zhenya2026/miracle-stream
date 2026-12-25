package com.miracle.stream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;

/**
 * 局域网物理网络（WiFi/以太网）绑定层。
 *
 * 连着 VPN 时，系统默认网络是 VPN 隧道：getActiveNetwork() 拿到隧道、
 * 本机 IP 是隧道地址，未绑定的 socket 全部进隧道，局域网广播/子网探测
 * 自然搜不到主机。本类用 requestNetwork 指定 WiFi 传输拿到物理网络，
 * 并把局域网 socket 逐个 bindSocket 到该网络，绕过 VPN；
 * 远程（公网 IP/域名）连接不绑定，仍走系统默认网络（5G/VPN）。
 */
final class LanNetwork {
    private static volatile Context appContext;
    private static volatile Network requestedWifi;
    private static volatile boolean requestRegistered;

    private LanNetwork() {
    }

    /** 两个 Activity onCreate 调用；重复调用只注册一次网络请求。 */
    static void init(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        if (requestRegistered) return;
        requestRegistered = true;
        try {
            ConnectivityManager cm = cm();
            if (cm == null) return;
            // 指定 WiFi 传输；去掉 INTERNET 要求，WiFi 无外网验证时也能拿到；
            // 默认请求含 NOT_VPN，拿到的就是物理 WiFi 而非隧道。
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.requestNetwork(request, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    requestedWifi = network;
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(requestedWifi)) requestedWifi = null;
                }
            });
        } catch (Exception ignored) {
            // 注册失败时 wifiNetwork() 仍可从 getAllNetworks 现找
        }
    }

    private static ConnectivityManager cm() {
        Context ctx = appContext;
        if (ctx == null) return null;
        return (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    /**
     * 当前 WiFi/以太网物理网络；没有则 null。
     * 优先 requestNetwork 回调给的，其次遍历全部网络现找
     * （VPN 开着时底层 WiFi 仍在 getAllNetworks 里）。
     */
    static Network wifiNetwork() {
        ConnectivityManager cm = cm();
        if (cm == null) return null;
        Network req = requestedWifi;
        if (req != null && isPhysical(cm, req)) return req;
        Network ethernet = null;
        try {
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null) continue;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return network;
                }
                if (ethernet == null
                        && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    ethernet = network;
                }
            }
        } catch (Exception ignored) {
        }
        return ethernet;
    }

    private static boolean isPhysical(ConnectivityManager cm, Network network) {
        try {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        } catch (Exception e) {
            return false;
        }
    }

    /** 系统默认网络是否为 VPN（日志提示用）。 */
    static boolean vpnActive() {
        try {
            ConnectivityManager cm = cm();
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            return caps != null
                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Exception e) {
            return false;
        }
    }

    /** WiFi 物理网络上的本机 IPv4（VPN 开着也不会拿到隧道地址）。 */
    static String selfIpv4() {
        ConnectivityManager cm = cm();
        Network wifi = wifiNetwork();
        if (cm != null && wifi != null) {
            try {
                LinkProperties props = cm.getLinkProperties(wifi);
                if (props != null) {
                    String fallback = null;
                    for (LinkAddress la : props.getLinkAddresses()) {
                        InetAddress addr = la.getAddress();
                        if (addr instanceof Inet4Address
                                && !addr.isLoopbackAddress()) {
                            String ip = addr.getHostAddress();
                            if (isLanHost(ip)) return ip; // 优先私网地址
                            if (fallback == null) fallback = ip;
                        }
                    }
                    if (fallback != null) return fallback;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 目标是否为局域网地址（私网/链路本地/.local/本机名），远程地址返回 false。 */
    static boolean isLanHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon
                && h.substring(colon + 1).matches("\\d+")) {
            h = h.substring(0, colon); // 去掉 host:port 的端口
        }
        if (h.isEmpty()) return false;
        if (h.endsWith(".local") || !h.contains(".")) return true;
        String[] parts = h.split("\\.");
        if (parts.length != 4) return false; // 域名按远程处理
        int[] ip = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                ip[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (ip[i] < 0 || ip[i] > 255) return false;
        }
        return ip[0] == 10
                || (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31)
                || (ip[0] == 192 && ip[1] == 168)
                || (ip[0] == 169 && ip[1] == 254)
                || ip[0] == 127;
    }

    /** 局域网目标才绑定 WiFi 物理网络，远程目标不绑（走默认网络）。 */
    static void bind(Socket socket, String host) {
        if (isLanHost(host)) bindLan(socket);
    }

    static void bind(DatagramSocket socket, String host) {
        if (isLanHost(host)) bindLan(socket);
    }

    /** 无条件绑定 WiFi 物理网络（发现广播、WoL 等局域网专用 socket）。 */
    static void bindLan(Socket socket) {
        Network wifi = wifiNetwork();
        if (wifi == null || socket == null) return;
        try {
            wifi.bindSocket(socket);
        } catch (IOException ignored) {
            // 绑定失败退回默认路由，不阻断连接
        }
    }

    static void bindLan(DatagramSocket socket) {
        Network wifi = wifiNetwork();
        if (wifi == null || socket == null) return;
        try {
            wifi.bindSocket(socket);
        } catch (IOException ignored) {
        }
    }

    /** 是否已绑定到 WiFi 物理网络（日志/双路径兜底判断用）。 */
    static boolean hasWifiNetwork() {
        return wifiNetwork() != null;
    }

    /** 不绑定、走系统默认网络的 HTTP 连接（WiFi 绑定路径失败时兜底重试）。 */
    static URLConnection openConnectionDefault(URL url) throws IOException {
        return url.openConnection();
    }

    /** HTTP 连接：局域网目标经 WiFi 物理网络打开，远程走默认网络。 */
    static URLConnection openConnection(URL url) throws IOException {
        Network wifi = wifiNetwork();
        if (wifi != null && isLanHost(url.getHost())) {
            return wifi.openConnection(url);
        }
        return url.openConnection();
    }
}
