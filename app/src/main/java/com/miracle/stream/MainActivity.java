package com.miracle.stream;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 奇迹串流主页（Material 3 浅色现代极简风格，XML 布局重构）。
 * 底部三页签：设备 / 远程 / 设置；点击设备卡片进入设备详情，点「连接」直达桌面。
 */
public class MainActivity extends AppCompatActivity {
    static final int PORT_DISCOVERY_UDP = 48995;
    static final int PORT_CONTROL_TCP = 48990;
    static final int PORT_VIDEO_UDP = 48991;
    static final int PORT_AUDIO_UDP = 48992;
    private static final int REQ_PICK_FILE = 71;

    static final String[] PRESET_NAMES = {"流畅", "均衡", "清晰"};
    static final int[] PRESET_FPS = {60, 90, 120};
    static final int[] PRESET_BR = {8000, 14000, 30000};

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Set<String> seenIps = new HashSet<>();
    private final Map<String, HostCardHolder> hostCards = new HashMap<>();
    private final List<Runnable> settingRefreshers = new ArrayList<>();

    private Probe probe;
    private HostScanner scanner;
    private int scanGeneration;
    private int pendingScans;
    private int scanFoundTotal;
    private boolean scanCancelledAny;
    private volatile boolean busy;
    private volatile boolean scanning;
    private boolean streamedOnce;
    private boolean suppressAutoRemoteOnce;

    private ScrollView pageScroll;
    private TextView tvPageTitle, tvPageSubtitle, tvStatus, tvLog;
    private ScrollView logScroll;
    private CircularProgressIndicator progressStatus;
    private MaterialButton btnTopRefresh;
    private View panelDevices, panelRemote, panelSettings, panelDetail, cardEmpty;
    private LinearLayout hostList, settingsContainer;
    private BottomNavigationView bottomNav;

    private TextInputEditText etRemoteHost, etRemoteCode, etManualIp;
    private MaterialSwitch swAutoRemote;
    private TextView tvDetailName, tvDetailIp;

    private int currentTab; // 0 设备 / 1 远程 / 2 设置
    private String netTestValue = "点击测试";
    private String detailIp = "";
    private String detailName = "";
    private boolean detailRemote;
    private String pendingFileIp = "";
    private TransferUiHelper transferUi;

    private static final class HostCardHolder {
        String name;
        boolean remote;
        TextView nameView;
        TextView badgeView;
        TextView ipView;
        FrameLayout iconBox;
        ImageView iconView;
    }

    private SharedPreferences sp(String name) {
        return getSharedPreferences(name, MODE_PRIVATE);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LanNetwork.init(this);
        setContentView(R.layout.activity_main);
        transferUi = new TransferUiHelper(this);

        bindViews();
        setupRemoteTab();
        buildSettingsTab();
        setupDetailActions();
        setupBottomNav();

        executor.execute(() -> {
            try {
                probe = new Probe(getFilesDir(), this::appendLog);
                appendLog("初始化完成");
            } catch (Exception e) {
                appendLog("初始化失败: " + e);
                setStatus("初始化失败，请在「设置」页查看诊断日志", false);
            }
        });

        showTab(0);
        showRememberedHosts();
        if (sp("stream").getBoolean("autoScan", true)) {
            startScan();
        } else if (hostList.getChildCount() > 0) {
            setStatus("点击设备卡片即可连接", false);
        } else {
            cardEmpty.setVisibility(View.VISIBLE);
            setStatus("点击「重新搜索」查找局域网设备", false);
        }
    }

    private void bindViews() {
        pageScroll = findViewById(R.id.page_scroll);
        tvPageTitle = findViewById(R.id.tv_page_title);
        tvPageSubtitle = findViewById(R.id.tv_page_subtitle);
        tvStatus = findViewById(R.id.tv_status);
        progressStatus = findViewById(R.id.progress_status);
        btnTopRefresh = findViewById(R.id.btn_top_refresh);
        panelDevices = findViewById(R.id.panel_devices);
        panelRemote = findViewById(R.id.panel_remote);
        panelSettings = findViewById(R.id.panel_settings);
        panelDetail = findViewById(R.id.panel_detail);
        hostList = findViewById(R.id.host_list);
        cardEmpty = findViewById(R.id.card_empty);
        settingsContainer = findViewById(R.id.settings_container);
        bottomNav = findViewById(R.id.bottom_nav);

        etRemoteHost = findViewById(R.id.et_remote_host);
        etRemoteCode = findViewById(R.id.et_remote_code);
        swAutoRemote = findViewById(R.id.sw_auto_remote);
        etManualIp = findViewById(R.id.et_manual_ip);

        tvDetailName = findViewById(R.id.tv_detail_name);
        tvDetailIp = findViewById(R.id.tv_detail_ip);

        tvLog = findViewById(R.id.tv_log);
        logScroll = findViewById(R.id.log_scroll);

        View.OnClickListener scanClick = v -> {
            suppressAutoRemoteOnce = false;
            showTab(0);
            startScan();
        };
        btnTopRefresh.setOnClickListener(scanClick);
        findViewById(R.id.btn_rescan).setOnClickListener(scanClick);

        findViewById(R.id.btn_log_copy).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("probe-log", tvLog.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btn_log_clear).setOnClickListener(v -> tvLog.setText(""));
        findViewById(R.id.btn_log_disconnect).setOnClickListener(v -> cancelSession());
    }

    private void setupBottomNav() {
        bottomNav.setOnItemSelectedListener(item -> {
            int id = item.getItemId();
            if (id == R.id.nav_devices) {
                showTab(0);
                return true;
            } else if (id == R.id.nav_remote) {
                showTab(1);
                return true;
            } else if (id == R.id.nav_settings) {
                showTab(2);
                return true;
            }
            return false;
        });
    }

    private void showTab(int idx) {
        currentTab = idx;
        panelDetail.setVisibility(View.GONE);
        panelDevices.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        panelRemote.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        panelSettings.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        btnTopRefresh.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);

        String[] titles = {"我的设备", "远程连接", "设置"};
        String[] subs = {"奇迹串流 · 低延迟远程桌面", "5G / 公网直连或手动输入局域网 IP", "画质、音频、输入与诊断选项"};
        tvPageTitle.setText(titles[idx]);
        tvPageSubtitle.setText(subs[idx]);
        if (idx == 2) refreshSettings();
        pageScroll.post(() -> pageScroll.scrollTo(0, 0));
    }

    private void setupRemoteTab() {
        etRemoteHost.setText(sp("remote").getString("host", ""));
        String remoteHost = sp("remote").getString("host", "").trim();
        String savedRemoteCode = remoteHost.isEmpty() ? sp("helper").getString("token", "") : hostToken(remoteHost);
        etRemoteCode.setText(savedRemoteCode);

        swAutoRemote.setChecked(sp("remote").getBoolean("auto", true));
        swAutoRemote.setOnCheckedChangeListener((btn, checked) -> {
            sp("remote").edit().putBoolean("auto", checked).apply();
            refreshSettings();
        });

        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String h = textOf(etRemoteHost);
                String c = textOf(etRemoteCode);
                saveRemote(h, c);
            }
        };
        etRemoteHost.addTextChangedListener(watcher);
        etRemoteCode.addTextChangedListener(watcher);

        findViewById(R.id.btn_connect_remote).setOnClickListener(v -> {
            String host = textOf(etRemoteHost);
            String code = textOf(etRemoteCode);
            if (host.isEmpty()) {
                Toast.makeText(this, "请输入域名或公网 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            saveRemote(host, code);
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connect(host, "远程电脑", true, code);
        });
        findViewById(R.id.btn_port_help).setOnClickListener(v -> showPortDialog());

        etManualIp.setText(sp("probe").getString("ip", ""));
        findViewById(R.id.btn_connect_manual).setOnClickListener(v -> {
            String ip = textOf(etManualIp);
            if (ip.isEmpty()) {
                Toast.makeText(this, "请输入计算机 IP 地址", Toast.LENGTH_SHORT).show();
                return;
            }
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connect(ip, ip, false, hostToken(ip));
        });
    }

    // ---------- 设置页（Material 3 分组白卡 + 真实 MaterialSwitch） ----------

    private void buildSettingsTab() {
        LinearLayout net = createSettingGroup("网络");
        addChoiceRow(net, "带宽限制", "限制串流最大码率；「自动」按 20M 上限自适应",
                new String[]{"自动", "8M", "14M", "30M"},
                () -> {
                    int br = sp("stream").getInt("bitrate", 14000);
                    return br == 0 ? 0 : br == 8000 ? 1 : br == 14000 ? 2 : br == 30000 ? 3 : -1;
                },
                () -> {
                    int br = sp("stream").getInt("bitrate", 14000);
                    return br == 0 ? "自动" : (br / 1000) + "M";
                },
                idx -> sp("stream").edit().putInt("bitrate", new int[]{0, 8000, 14000, 30000}[idx]).apply());
        addSwitchRow(net, "自动切换远程", "局域网未发现设备时自动连接远程地址",
                () -> sp("remote").getBoolean("auto", true),
                on -> {
                    sp("remote").edit().putBoolean("auto", on).apply();
                    if (swAutoRemote != null) swAutoRemote.setChecked(on);
                });
        addValueRow(net, "网络延迟测试", "测试与已保存计算机的 TCP 握手延迟", () -> netTestValue, v -> runNetworkTest());
        addSwitchRow(net, "低延迟硬解", "优先降低解码延迟（Android 11+）",
                () -> sp("stream").getBoolean("lowLatency", true),
                on -> sp("stream").edit().putBoolean("lowLatency", on).apply());

        LinearLayout video = createSettingGroup("视频");
        addChoiceRow(video, "画质预设", "一键同时配置帧率与码率",
                new String[]{"流畅（60帧 · 8M）", "均衡（90帧 · 14M）", "清晰（120帧 · 30M）"},
                () -> {
                    int fps = sp("stream").getInt("fps", 60);
                    int br = sp("stream").getInt("bitrate", 14000);
                    for (int i = 0; i < PRESET_NAMES.length; i++) {
                        if (PRESET_FPS[i] == fps && PRESET_BR[i] == br) return i;
                    }
                    return -1;
                },
                () -> {
                    int fps = sp("stream").getInt("fps", 60);
                    int br = sp("stream").getInt("bitrate", 14000);
                    for (int i = 0; i < PRESET_NAMES.length; i++) {
                        if (PRESET_FPS[i] == fps && PRESET_BR[i] == br) return PRESET_NAMES[i];
                    }
                    return "自定义";
                },
                idx -> sp("stream").edit().putInt("fps", PRESET_FPS[idx]).putInt("bitrate", PRESET_BR[idx]).apply());

        final int[][] resolutions = {{1280, 720}, {1920, 1080}, {2560, 1440}, {2340, 1080}};
        addChoiceRow(video, "分辨率", "串流画布分辨率（支持 720P / 1080P / 2K / 全面屏）",
                new String[]{"1280×720 (720P)", "1920×1080 (1080P)", "2560×1440 (2K)", "2340×1080 (全面屏)"},
                () -> {
                    int w = sp("stream").getInt("width", 1920);
                    int h = sp("stream").getInt("height", 1080);
                    for (int i = 0; i < resolutions.length; i++) {
                        if (resolutions[i][0] == w && resolutions[i][1] == h) return i;
                    }
                    return -1;
                },
                () -> sp("stream").getInt("width", 1920) + "×" + sp("stream").getInt("height", 1080),
                idx -> sp("stream").edit().putInt("width", resolutions[idx][0]).putInt("height", resolutions[idx][1]).apply());

        final int[] fpsOptions = {30, 60, 90, 120, 144, 0};
        addChoiceRow(video, "目标帧率", "「不限制」按手机屏幕最高刷新率封顶",
                new String[]{"30帧", "60帧", "90帧", "120帧", "144帧", "不限制"},
                () -> {
                    int fps = sp("stream").getInt("fps", 60);
                    for (int i = 0; i < fpsOptions.length; i++) {
                        if (fpsOptions[i] == fps) return i;
                    }
                    return -1;
                },
                () -> {
                    int fps = sp("stream").getInt("fps", 60);
                    return fps <= 0 ? "不限制" : fps + "帧";
                },
                idx -> sp("stream").edit().putInt("fps", fpsOptions[idx]).apply());
        addSwitchRow(video, "HEVC (H.265) 优先", "同等码率画质更清晰、支持 10-bit HDR（不支持时自动降级 H.264）",
                () -> sp("stream").getBoolean("preferHevc", true),
                on -> sp("stream").edit().putBoolean("preferHevc", on).apply());
        addSwitchRow(video, "HDR10 高动态范围", "需电脑开启 Windows HDR 且手机支持 HDR10，自动启用 P010 10-bit",
                () -> sp("stream").getBoolean("preferHdr", false),
                on -> sp("stream").edit().putBoolean("preferHdr", on).apply());

        LinearLayout audio = createSettingGroup("音频");
        addSwitchRow(audio, "播放电脑声音", "通过电脑端原生 WASAPI 回环传输系统音频",
                () -> !sp("stream").getBoolean("muted", false),
                on -> sp("stream").edit().putBoolean("muted", !on).apply());

        LinearLayout input = createSettingGroup("输入与手柄");
        final String[] inputNames = {"鼠标", "触摸", "手柄"};
        addChoiceRow(input, "默认操作方式", "进入串流时默认启用的输入模式",
                new String[]{"鼠标（触控板滑动）", "触摸（点哪到哪）", "手柄（虚拟手柄）"},
                () -> clamp(sp("stream").getInt("inputMode", 0), 0, 2),
                () -> inputNames[clamp(sp("stream").getInt("inputMode", 0), 0, 2)],
                idx -> sp("stream").edit().putInt("inputMode", idx).apply());
        final String[] speedNames = {"慢", "中", "快"};
        addChoiceRow(input, "光标速度", "鼠标模式下滑动移动光标的灵敏度",
                speedNames,
                () -> clamp(sp("stream").getInt("mouseSpeedIdx", 1), 0, 2),
                () -> speedNames[clamp(sp("stream").getInt("mouseSpeedIdx", 1), 0, 2)],
                idx -> sp("stream").edit().putInt("mouseSpeedIdx", idx).apply());
        addSwitchRow(input, "同步剪贴板", "串流时自动双向同步手机与电脑剪贴板",
                () -> sp("helper").getBoolean("clipboardAuto", false),
                on -> sp("helper").edit().putBoolean("clipboardAuto", on).apply());
        final String[] skinNames = {"Xbox", "PS", "Switch"};
        addChoiceRow(input, "虚拟手柄样式", "按键命名与默认排布",
                skinNames,
                () -> clamp(sp("gamepad").getInt("skin", 0), 0, 2),
                () -> skinNames[clamp(sp("gamepad").getInt("skin", 0), 0, 2)],
                idx -> sp("gamepad").edit().putInt("skin", idx).apply());
        final float[] deadzones = {0f, 0.06f, 0.12f, 0.20f};
        addChoiceRow(input, "摇杆死区", "防止虚拟摇杆轻微漂移",
                new String[]{"0%", "6%", "12%", "20%"},
                () -> {
                    float dz = sp("gamepad").getFloat("deadzone", 0.12f);
                    for (int i = 0; i < deadzones.length; i++) {
                        if (Math.abs(deadzones[i] - dz) < 0.001f) return i;
                    }
                    return -1;
                },
                () -> Math.round(sp("gamepad").getFloat("deadzone", 0.12f) * 100) + "%",
                idx -> sp("gamepad").edit().putFloat("deadzone", deadzones[idx]).apply());
        addSwitchRow(input, "手柄按键震动", "按下虚拟手柄按键时提供震动反馈",
                () -> sp("gamepad").getBoolean("vibrate", true),
                on -> sp("gamepad").edit().putBoolean("vibrate", on).apply());
        addSwitchRow(input, "互换 A / B 键", "适配任天堂或日系游戏确认/取消键位",
                () -> sp("gamepad").getBoolean("swapAB", false),
                on -> sp("gamepad").edit().putBoolean("swapAB", on).apply());

        LinearLayout general = createSettingGroup("常规");
        addSwitchRow(general, "性能信息叠加", "在串流画面左上角显示实时 FPS、码率与丢帧",
                () -> sp("stream").getBoolean("perfOverlay", true),
                on -> sp("stream").edit().putBoolean("perfOverlay", on).apply());
        addSwitchRow(general, "启动时自动搜索", "打开 App 自动扫描局域网电脑",
                () -> sp("stream").getBoolean("autoScan", true),
                on -> sp("stream").edit().putBoolean("autoScan", on).apply());

        refreshSettings();
    }

    private LinearLayout createSettingGroup(String title) {
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        label.setTextSize(13);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        lp.bottomMargin = dp(8);
        settingsContainer.addView(label, lp);

        MaterialCardView card = new MaterialCardView(this);
        card.setCardBackgroundColor(ContextCompat.getColor(this, R.color.bg_surface));
        card.setRadius(dp(16));
        card.setStrokeColor(ContextCompat.getColor(this, R.color.stroke_card));
        card.setStrokeWidth(dp(1));
        card.setCardElevation(0);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        card.addView(inner, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(16);
        settingsContainer.addView(card, cardLp);
        return inner;
    }

    private void addDividerIfNeeded(LinearLayout group) {
        if (group.getChildCount() > 0) {
            View div = new View(this);
            div.setBackgroundColor(ContextCompat.getColor(this, R.color.divider_line));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            lp.leftMargin = dp(16);
            group.addView(div, lp);
        }
    }

    private void addValueRow(LinearLayout group, String title, String desc,
                             Supplier<String> value, View.OnClickListener onClick) {
        addDividerIfNeeded(group);
        View row = LayoutInflater.from(this).inflate(R.layout.item_setting_row, group, false);
        ((TextView) row.findViewById(R.id.tv_setting_title)).setText(title);
        ((TextView) row.findViewById(R.id.tv_setting_desc)).setText(desc);
        TextView val = row.findViewById(R.id.tv_setting_value);
        settingRefreshers.add(() -> val.setText(value.get()));
        row.setOnClickListener(onClick);
        group.addView(row);
    }

    private void addChoiceRow(LinearLayout group, String title, String desc,
                              String[] labels, Supplier<Integer> currentIndex,
                              Supplier<String> value, Consumer<Integer> onPick) {
        addValueRow(group, title, desc, value, v ->
                new MaterialAlertDialogBuilder(this)
                        .setTitle(title)
                        .setSingleChoiceItems(labels, currentIndex.get(), (d, which) -> {
                            onPick.accept(which);
                            refreshSettings();
                            d.dismiss();
                        })
                        .setNegativeButton("取消", null)
                        .show());
    }

    private void addSwitchRow(LinearLayout group, String title, String desc,
                              Supplier<Boolean> current, Consumer<Boolean> onToggle) {
        addDividerIfNeeded(group);
        View row = LayoutInflater.from(this).inflate(R.layout.item_setting_switch, group, false);
        ((TextView) row.findViewById(R.id.tv_switch_title)).setText(title);
        ((TextView) row.findViewById(R.id.tv_switch_desc)).setText(desc);
        MaterialSwitch sw = row.findViewById(R.id.sw_setting);
        final boolean[] updating = {false};
        settingRefreshers.add(() -> {
            updating[0] = true;
            sw.setChecked(current.get());
            updating[0] = false;
        });
        sw.setOnCheckedChangeListener((b, checked) -> {
            if (updating[0]) return;
            onToggle.accept(checked);
            refreshSettings();
        });
        row.setOnClickListener(v -> sw.toggle());
        group.addView(row);
    }

    private void refreshSettings() {
        for (Runnable r : settingRefreshers) r.run();
    }

    // ---------- 设备详情 ----------

    private void setupDetailActions() {
        findViewById(R.id.btn_detail_back).setOnClickListener(v -> showTab(0));
        findViewById(R.id.btn_detail_enter).setOnClickListener(v -> enterDesktop(false));
        findViewById(R.id.btn_detail_view_only).setOnClickListener(v -> enterDesktop(true));
        findViewById(R.id.btn_detail_files).setOnClickListener(v -> showFileDialog());
        findViewById(R.id.btn_detail_wol).setOnClickListener(v -> wakeOnLan());
        findViewById(R.id.btn_detail_pair).setOnClickListener(v -> {
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            showPairCodeDialog(detailIp, detailName, detailRemote);
        });
        findViewById(R.id.btn_detail_restart).setOnClickListener(v -> confirmPower("restart", "重启计算机"));
        findViewById(R.id.btn_detail_shutdown).setOnClickListener(v -> confirmPower("shutdown", "关闭计算机"));
    }

    private void showDetail(String ip, String name, boolean remote) {
        detailIp = ip;
        detailName = name;
        detailRemote = remote;
        panelDevices.setVisibility(View.GONE);
        panelRemote.setVisibility(View.GONE);
        panelSettings.setVisibility(View.GONE);
        panelDetail.setVisibility(View.VISIBLE);
        btnTopRefresh.setVisibility(View.GONE);
        tvPageTitle.setText("设备详情");
        tvPageSubtitle.setText(remote ? "远程主机" : "局域网主机");
        tvDetailName.setText(name);
        tvDetailIp.setText("奇迹串流 · " + ip);
        pageScroll.post(() -> pageScroll.scrollTo(0, 0));
    }

    private void enterDesktop(boolean viewOnly) {
        sp("stream").edit().putBoolean("viewOnly", viewOnly).apply();
        connect(detailIp, detailName, detailRemote, hostToken(detailIp));
    }

    // ---------- 主机卡片列表 ----------

    private void addHostCard(String ip, String hostname, boolean remote, boolean remembered) {
        String name = hostname == null || hostname.trim().isEmpty() ? "电脑" : hostname.trim();
        HostCardHolder existing = hostCards.get(ip);
        if (!seenIps.add(ip) && existing != null) {
            existing.name = name;
            existing.remote = remote;
            if (!remembered) {
                existing.nameView.setText(name);
                existing.badgeView.setText("在线");
                existing.badgeView.setTextColor(ContextCompat.getColor(this, R.color.brand_teal));
                existing.badgeView.setBackgroundResource(R.drawable.bg_status_badge_online);
                existing.iconBox.setBackgroundResource(R.drawable.bg_status_badge_online);
                existing.iconView.setColorFilter(ContextCompat.getColor(this, R.color.brand_teal));
            }
            return;
        }

        View card = LayoutInflater.from(this).inflate(R.layout.item_host_card, hostList, false);
        HostCardHolder holder = new HostCardHolder();
        holder.name = name;
        holder.remote = remote;
        holder.nameView = card.findViewById(R.id.tv_host_name);
        holder.badgeView = card.findViewById(R.id.tv_host_badge);
        holder.ipView = card.findViewById(R.id.tv_host_ip);
        holder.iconBox = card.findViewById(R.id.host_icon_box);
        holder.iconView = card.findViewById(R.id.iv_host_icon);

        holder.nameView.setText(name);
        holder.ipView.setText(ip);
        if (remembered) {
            holder.badgeView.setText("已连接过");
            holder.badgeView.setTextColor(ContextCompat.getColor(this, R.color.status_offline));
            holder.badgeView.setBackgroundResource(R.drawable.bg_status_badge_offline);
            holder.iconBox.setBackgroundResource(R.drawable.bg_status_badge_offline);
            holder.iconView.setColorFilter(ContextCompat.getColor(this, R.color.status_offline));
        }

        card.setOnClickListener(v -> showDetail(ip, holder.name, holder.remote));
        card.setOnLongClickListener(v -> {
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            showPairCodeDialog(ip, holder.name, holder.remote);
            return true;
        });
        card.findViewById(R.id.btn_host_files).setOnClickListener(v -> {
            detailIp = ip;
            detailName = holder.name;
            detailRemote = holder.remote;
            showFileDialog();
        });
        card.findViewById(R.id.btn_host_connect).setOnClickListener(v -> {
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connect(ip, holder.name, holder.remote, hostToken(ip));
        });

        hostCards.put(ip, holder);
        hostList.addView(card);
        cardEmpty.setVisibility(View.GONE);
        if (!busy && !remembered) setStatus("已发现设备，点「连接」进入桌面或点卡片查看详情", scanning);
    }

    // ---------- 多主机隔离 Token 获取 ----------

    /** 按目标主机读取对应口令：优先 Probe 持久凭据 → 按 IP 存的 pair → 兜底全局 token。 */
    private String hostToken(String host) {
        if (host == null || host.trim().isEmpty()) return "";
        String t = Probe.storedCredential(getFilesDir(), host);
        if (!t.isEmpty()) return t;
        t = sp("pair").getString(host.trim(), "").trim();
        if (!t.isEmpty()) return t;
        return sp("helper").getString("token", "").trim();
    }

    private String detailTokenOrToast() {
        String token = hostToken(detailIp);
        if (token.isEmpty()) {
            Toast.makeText(this, "该设备尚未配对，请先点击「进入桌面」完成首次配对",
                    Toast.LENGTH_LONG).show();
            return null;
        }
        return token;
    }

    private HelperClient newDetailHelper(String host, String token) {
        return new HelperClient(host, token, this::appendLog, new HelperClient.Callback() {
            @Override
            public void onRoute(String routeLabel, String routeHost) {
                transferUi.setRoute(routeLabel);
                appendLog("文件/主机通道路线：" + routeLabel + " " + routeHost);
            }
        });
    }

    // ---------- 文件传输 / 电源 / WoL ----------

    private void showFileDialog() {
        if (detailTokenOrToast() == null) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle("文件传输 · " + detailName)
                .setItems(new String[]{"发送文件至计算机", "从计算机接收文件"}, (d, which) -> {
                    if (which == 0) {
                        pendingFileIp = detailIp;
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        startActivityForResult(intent, REQ_PICK_FILE);
                    } else {
                        receiveFileList();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void receiveFileList() {
        String token = detailTokenOrToast();
        if (token == null) return;
        String host = detailIp;
        HelperClient helper = newDetailHelper(host, token);
        Toast.makeText(this, "正在获取计算机文件列表…", Toast.LENGTH_SHORT).show();
        helper.listFiles(new HelperClient.ListCallback() {
            @Override
            public void onSuccess(List<HelperClient.FileInfo> files) {
                helper.close();
                runOnUiThread(() -> showRemoteFileList(host, files));
            }

            @Override
            public void onError(String message) {
                helper.close();
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "获取文件列表失败：" + message, Toast.LENGTH_LONG).show());
            }
        });
    }

    private void showRemoteFileList(String host, List<HelperClient.FileInfo> files) {
        if (files == null || files.isEmpty()) {
            Toast.makeText(this, "计算机共享目录暂无文件", Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[files.size()];
        for (int i = 0; i < files.size(); i++) {
            labels[i] = files.get(i).name + "（" + TransferUiHelper.formatBytes(files.get(i).size) + "）";
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("选择要接收的文件")
                .setItems(labels, (d, which) -> {
                    String token = detailTokenOrToast();
                    if (token == null) return;
                    String name = files.get(which).name;
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = getFilesDir();
                    String safe = new File(name).getName();
                    File dest = new File(dir, safe);
                    HelperClient helper = newDetailHelper(host, token);
                    transferUi.show("正在接收 " + safe);
                    helper.downloadFile(name, dest,
                            (done, total, percent, bps) -> runOnUiThread(() -> transferUi.update(done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override public void onSuccess(String message) {
                                    helper.close();
                                    String saved = saveToDownloads(dest, safe);
                                    transferUi.finish(true, message + "，已保存到 " + saved);
                                }
                                @Override public void onError(String message) {
                                    helper.close();
                                    transferUi.finish(false, message);
                                }
                            });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String saveToDownloads(File src, String name) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (InputStream in = new FileInputStream(src);
                         OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out != null) {
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        }
                    }
                    // 已写入公共下载目录，删除私有临时副本避免占用双份空间
                    //noinspection ResultOfMethodCallIgnored
                    src.delete();
                    return "手机「下载(Download)」目录/" + name;
                }
            } catch (Exception ignored) {
            }
        }
        return src.getAbsolutePath();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        String host = pendingFileIp.isEmpty() ? detailIp : pendingFileIp;
        String token = hostToken(host);
        if (token.isEmpty()) {
            Toast.makeText(this, "该设备尚未配对", Toast.LENGTH_LONG).show();
            return;
        }
        Uri uri = data.getData();
        Thread t = new Thread(() -> {
            InputStream in = null;
            try {
                String name = TransferUiHelper.queryDisplayName(this, uri);
                long size = TransferUiHelper.querySize(this, uri);
                if (size < 0) {
                    runOnUiThread(() -> Toast.makeText(this, "无法获取文件大小，请更换文件重试", Toast.LENGTH_LONG).show());
                    return;
                }
                in = getContentResolver().openInputStream(uri);
                if (in == null) throw new IllegalStateException("无法打开该文件");
                final InputStream stream = in;
                HelperClient helper = newDetailHelper(host, token);
                runOnUiThread(() -> transferUi.show("正在发送 " + name));
                helper.sendStream(name, size, stream,
                        (done, total, percent, bps) -> runOnUiThread(() -> transferUi.update(done, total, percent, bps)),
                        new HelperClient.SimpleCallback() {
                            @Override public void onSuccess(String message) {
                                TransferUiHelper.closeQuietly(stream);
                                helper.close();
                                transferUi.finish(true, message);
                            }
                            @Override public void onError(String message) {
                                TransferUiHelper.closeQuietly(stream);
                                helper.close();
                                transferUi.finish(false, message);
                            }
                        });
            } catch (Exception e) {
                TransferUiHelper.closeQuietly(in);
                transferUi.finish(false, "发送失败：" + e.getMessage());
            }
        }, "file-send");
        t.setDaemon(true);
        t.start();
    }

    private void confirmPower(String action, String label) {
        String token = detailTokenOrToast();
        if (token == null) return;
        String host = detailIp;
        new MaterialAlertDialogBuilder(this)
                .setTitle("远程" + label)
                .setMessage("确定要对「" + detailName + "」执行" + label + "操作吗？")
                .setPositiveButton("继续", (d, w) -> new MaterialAlertDialogBuilder(this)
                        .setTitle("再次确认")
                        .setMessage("执行后计算机将立即" + (action.equals("shutdown") ? "关机" : "重启")
                                + "，未保存数据可能丢失。确定继续吗？")
                        .setPositiveButton("确认" + label, (d2, w2) -> {
                            HelperClient helper = newDetailHelper(host, token);
                            helper.power(action, new HelperClient.SimpleCallback() {
                                @Override public void onSuccess(String msg) {
                                    helper.close();
                                    runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
                                }
                                @Override public void onError(String msg) {
                                    helper.close();
                                    runOnUiThread(() -> Toast.makeText(MainActivity.this, label + "失败：" + msg, Toast.LENGTH_LONG).show());
                                }
                            });
                        })
                        .setNegativeButton("取消", null)
                        .show())
                .setNegativeButton("取消", null)
                .show();
    }

    private void wakeOnLan() {
        String mac = sp("route").getString("mac_" + detailIp, "").trim();
        byte[] macBytes = parseMac(mac);
        if (macBytes == null) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("远程开机")
                    .setMessage("尚未记录该设备的 MAC 地址，请先在局域网内搜索或连接一次。")
                    .setPositiveButton("确定", null)
                    .show();
            return;
        }
        String ip = detailIp;
        Thread t = new Thread(() -> {
            try {
                byte[] packet = new byte[6 + 16 * 6];
                for (int i = 0; i < 6; i++) packet[i] = (byte) 0xFF;
                for (int i = 0; i < 16; i++) System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6);
                try (DatagramSocket socket = new DatagramSocket(null)) {
                    LanNetwork.bindLan(socket);
                    socket.bind(new InetSocketAddress(0));
                    socket.setBroadcast(true);
                    socket.send(new DatagramPacket(packet, packet.length, InetAddress.getByName("255.255.255.255"), 9));
                    String subnet = subnetBroadcast(ip);
                    if (subnet != null) {
                        socket.send(new DatagramPacket(packet, packet.length, InetAddress.getByName(subnet), 9));
                    }
                }
                appendLog("已发送 WoL 魔术包 MAC=" + mac + " ip=" + ip);
                runOnUiThread(() -> Toast.makeText(this, "远程开机信号已发送，请等待数十秒后重新搜索", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "远程开机失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "wol");
        t.setDaemon(true);
        t.start();
    }

    private void runNetworkTest() {
        Map<String, String> targets = new LinkedHashMap<>();
        String lan = sp("route").getString("lanHost", "").trim();
        if (!lan.isEmpty()) targets.put(lan, "局域网");
        String last = sp("probe").getString("ip", "").trim();
        if (!last.isEmpty() && !targets.containsKey(last)) targets.put(last, "上次连接");
        String remote = sp("remote").getString("host", "").trim();
        if (!remote.isEmpty() && !targets.containsKey(remote)) targets.put(remote, "远程");
        if (targets.isEmpty()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("网络测试")
                    .setMessage("尚未保存计算机地址，请先连接一次设备。")
                    .setPositiveButton("确定", null)
                    .show();
            return;
        }
        netTestValue = "测试中…";
        refreshSettings();
        Thread t = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            String best = null;
            for (Map.Entry<String, String> e : targets.entrySet()) {
                ControlEndpoint ep = new ControlEndpoint(e.getKey());
                long start = System.currentTimeMillis();
                try (Socket socket = new Socket()) {
                    LanNetwork.bind(socket, ep.host);
                    socket.connect(new InetSocketAddress(InetAddress.getByName(ep.host), ep.port), 3000);
                    long ms = System.currentTimeMillis() - start;
                    sb.append(e.getValue()).append(" ").append(e.getKey()).append("：").append(ms).append(" ms\n");
                    if (best == null) best = ms + " ms";
                } catch (Exception ex) {
                    sb.append(e.getValue()).append(" ").append(e.getKey()).append("：连不上（").append(ex.getMessage()).append("）\n");
                }
            }
            final String result = sb.toString().trim();
            final String bestValue = best;
            runOnUiThread(() -> {
                netTestValue = bestValue != null ? bestValue : "连不上";
                refreshSettings();
                new MaterialAlertDialogBuilder(this)
                        .setTitle("网络延迟测试结果")
                        .setMessage(result)
                        .setPositiveButton("确定", null)
                        .show();
            });
        }, "net-test");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 生命周期与扫描 ----------

    @Override
    protected void onPause() {
        super.onPause();
        scanGeneration++;
        scanning = false;
        stopScanners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (streamedOnce && !busy) {
            streamedOnce = false;
            suppressAutoRemoteOnce = true;
            if (sp("stream").getBoolean("autoScan", true)) {
                setStatus("串流已断开，正在重新搜索设备…", true);
                startScan();
            } else {
                setStatus("串流已断开，点击「重新搜索」可再次查找", false);
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (panelDetail != null && panelDetail.getVisibility() == View.VISIBLE) {
            showTab(0);
            return;
        }
        if (currentTab != 0) {
            bottomNav.setSelectedItemId(R.id.nav_devices);
            return;
        }
        super.onBackPressed();
    }

    private void stopScanners() {
        if (scanner != null && scanner.isRunning()) scanner.stop();
    }

    private void startScan() {
        if (busy) return;
        final int gen = ++scanGeneration;
        stopScanners();
        seenIps.clear();
        hostCards.clear();
        hostList.removeAllViews();
        showRememberedHosts();
        cardEmpty.setVisibility(View.GONE);
        scanning = true;
        pendingScans = 1;
        scanFoundTotal = 0;
        scanCancelledAny = false;
        setStatus("正在搜索局域网设备…", true);
        scanner = new HostScanner(this, this::appendLog, new HostScanner.Callback() {
            @Override public void onFound(String ip, String hostname, String source) {
                runOnUiThread(() -> {
                    if (gen == scanGeneration) addHostCard(ip, hostname, false, false);
                });
            }
            @Override public void onDone(int foundCount, boolean cancelled) {
                onScanDone(gen, foundCount, cancelled);
            }
        });
        scanner.start();
    }

    private void onScanDone(int gen, int foundCount, boolean cancelled) {
        runOnUiThread(() -> {
            if (gen != scanGeneration) return;
            scanFoundTotal += foundCount;
            if (cancelled) scanCancelledAny = true;
            if (--pendingScans > 0) return;
            scanning = false;
            if (busy) return;
            if (scanFoundTotal > 0) {
                setStatus("已发现 " + scanFoundTotal + " 台在线设备", false);
            } else if (!scanCancelledAny) {
                String remoteHost = sp("remote").getString("host", "").trim();
                boolean auto = sp("remote").getBoolean("auto", true);
                if (auto && !remoteHost.isEmpty() && !suppressAutoRemoteOnce) {
                    setStatus("局域网未发现设备，正在自动切换至远程连接…", true);
                    sp("stream").edit().putBoolean("viewOnly", false).apply();
                    connect(remoteHost, "远程电脑", true, hostToken(remoteHost));
                } else if (hostList.getChildCount() > 0) {
                    setStatus("未搜索到在线设备，可点击已连接过的设备尝试连接", false);
                } else {
                    cardEmpty.setVisibility(View.VISIBLE);
                    setStatus("未发现可用设备", false);
                }
            }
            suppressAutoRemoteOnce = false;
        });
    }

    private void rememberHost(String ip, String name, boolean remote) {
        if (ip == null || ip.trim().isEmpty()) return;
        String host = ip.trim();
        String label = name == null || name.trim().isEmpty() ? host : name.trim();
        List<String> lines = new ArrayList<>();
        lines.add(host + "\t" + label + "\t" + (remote ? "1" : "0") + "\t" + System.currentTimeMillis());
        for (String line : rememberedHostLines()) {
            String[] f = line.split("\t", -1);
            if (f.length >= 1 && !f[0].equals(host) && lines.size() < 8) lines.add(line);
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(line);
        }
        sp("hosts").edit().putString("list", sb.toString()).apply();
    }

    private List<String> rememberedHostLines() {
        List<String> out = new ArrayList<>();
        String raw = sp("hosts").getString("list", "");
        if (raw != null && !raw.trim().isEmpty()) {
            for (String line : raw.split("\n")) {
                if (!line.trim().isEmpty()) out.add(line.trim());
            }
        }
        if (out.isEmpty()) {
            String ip = sp("probe").getString("ip", "").trim();
            if (ip.isEmpty()) ip = sp("route").getString("lanHost", "").trim();
            if (!ip.isEmpty() && !hostToken(ip).isEmpty()) out.add(ip + "\t" + ip + "\t0\t0");
        }
        return out;
    }

    private void showRememberedHosts() {
        for (String line : rememberedHostLines()) {
            String[] f = line.split("\t", -1);
            if (f.length < 1 || f[0].trim().isEmpty()) continue;
            String ip = f[0].trim();
            String name = f.length > 1 && !f[1].trim().isEmpty() ? f[1].trim() : ip;
            boolean remote = f.length > 2 && "1".equals(f[2].trim());
            addHostCard(ip, name, remote, true);
        }
    }

    // ---------- 配对与连接 ----------

    private void saveRemote(String host, String code) {
        sp("remote").edit().putString("host", host).apply();
        if (!code.isEmpty()) {
            sp("helper").edit().putString("token", code).apply();
            if (!host.isEmpty()) sp("pair").edit().putString(host, code).apply();
        }
    }

    private void showPairCodeDialog(String host, String name, boolean remote) {
        showPairCodeDialog(host, name, remote, null);
    }

    private void showPairCodeDialog(String host, String name, boolean remote, String reason) {
        EditText input = new EditText(this);
        input.setHint("6 位连接码");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (reason == null) input.setText(sp("pair").getString(host, ""));
        int pad = dp(20);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(reason == null ? "输入连接码" : "重新配对")
                .setMessage(reason != null ? reason
                        : "请在电脑任务栏托盘右键菜单查看 6 位连接码并输入，配对一次后免输。")
                .setView(box)
                .setPositiveButton("连接", (d, w) -> {
                    String code = input.getText().toString().trim();
                    if (code.isEmpty()) {
                        Toast.makeText(this, "请输入连接码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    connect(host, name, remote, code);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPortDialog() {
        new MaterialAlertDialogBuilder(this)
                .setTitle("路由器端口转发说明")
                .setMessage("将以下 3 条规则转发至电脑内网 IP（建议 DHCP 静态绑定）：\n\n"
                        + "• TCP " + PORT_CONTROL_TCP + "（控制 / 键鼠 / 手柄 / 文件 / 剪贴板）\n"
                        + "• UDP " + PORT_VIDEO_UDP + "（视频画面）\n"
                        + "• UDP " + PORT_AUDIO_UDP + "（音频）\n\n"
                        + "局域网发现 UDP " + PORT_DISCOVERY_UDP + " 无需转发。宽带需具备公网 IP（支持 DDNS 域名）。")
                .setPositiveButton("确定", null)
                .show();
    }

    private void connect(String ip, String name, boolean remote, String pairCode) {
        if (busy) {
            Toast.makeText(this, "正在连接，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        String code = pairCode == null ? "" : pairCode.trim();
        if (code.isEmpty()) {
            showPairCodeDialog(ip, name, remote);
            return;
        }
        scanGeneration++;
        scanning = false;
        stopScanners();
        sp("probe").edit().putString("ip", ip).apply();
        if (!remote) sp("route").edit().putString("lanHost", ip).apply();
        busy = true;
        setStatus("正在连接 " + name + (remote ? "（远程）" : "") + "…", true);
        executor.execute(() -> {
            try {
                if (probe == null) throw new IllegalStateException("尚未就绪，请稍后重试");
                probe.host = ip;
                appendLog("=== 一键连接 " + name + " @ " + ip + " ===");
                probe.serverInfo();

                boolean paired = false;
                if (probe.hasStoredServerCert() && code.equals(probe.credential())) {
                    setStatus("已配对，正在准备画面…", true);
                    try {
                        probe.appList();
                    } catch (Probe.AuthRejectedException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IllegalStateException("主机无响应，请稍后重试：" + e.getMessage(), e);
                    }
                    paired = true;
                }
                if (!paired) {
                    setStatus("正在验证配对码…", true);
                    probe.pair(code);
                    probe.appList();
                }

                String effectiveCode = probe.credential().isEmpty() ? code : probe.credential();
                sp("pair").edit().putString(ip, effectiveCode).apply();
                sp("helper").edit().putString("token", effectiveCode).apply();
                if (remote) saveRemote(ip, effectiveCode);

                Probe.App target = probe.apps.get(0);
                setStatus("正在启动串流…", true);
                Probe.SessionParams params = probe.launch(target.id, chosenFps());
                streamedOnce = true;
                rememberHost(ip, name, remote);
                final String appTitle = target.title;
                runOnUiThread(() -> {
                    Intent intent = new Intent(this, StreamActivity.class);
                    intent.putExtra(StreamActivity.EXTRA_HOST, params.host);
                    intent.putExtra(StreamActivity.EXTRA_SESSION_URL, params.sessionUrl);
                    intent.putExtra(StreamActivity.EXTRA_PAIRING_CODE, effectiveCode);
                    intent.putExtra(StreamActivity.EXTRA_APP_TITLE, appTitle);
                    intent.putExtra(StreamActivity.EXTRA_FPS, chosenFps());
                    intent.putExtra(StreamActivity.EXTRA_BITRATE, chosenBitrateKbps());
                    intent.putExtra(StreamActivity.EXTRA_WIDTH, sp("stream").getInt("width", 1920));
                    intent.putExtra(StreamActivity.EXTRA_HEIGHT, sp("stream").getInt("height", 1080));
                    intent.putExtra(StreamActivity.EXTRA_REMOTE, remote);
                    startActivity(intent);
                });
            } catch (Probe.AuthRejectedException e) {
                appendLog("!!! 鉴权失败: " + e.getMessage());
                if (e.locked()) {
                    setStatus("连接码错误次数过多，请 60 秒后再试", false);
                } else {
                    if (probe != null) probe.clearCredential();
                    sp("pair").edit().remove(ip).apply();
                    setStatus("配对已失效，请重新输入连接码", false);
                    runOnUiThread(() -> showPairCodeDialog(ip, name, remote,
                            "已保存的配对口令已失效，请输入电脑托盘菜单显示的 6 位连接码重新配对。"));
                }
            } catch (Exception e) {
                appendLog("!!! 连接失败: " + e.getMessage());
                setStatus("连接失败：" + e.getMessage(), false);
            } finally {
                busy = false;
            }
        });
    }

    private void cancelSession() {
        if (busy || probe == null || probe.host == null) return;
        busy = true;
        setStatus("正在断开…", true);
        executor.execute(() -> {
            try {
                probe.cancel();
                setStatus("已断开", false);
            } catch (Exception e) {
                setStatus("断开失败：" + e.getMessage(), false);
            } finally {
                busy = false;
            }
        });
    }

    // ---------- 工具方法 ----------

    private void setStatus(String text, boolean spinning) {
        runOnUiThread(() -> {
            tvStatus.setText(text);
            progressStatus.setVisibility(spinning ? View.VISIBLE : View.GONE);
        });
    }

    private int chosenFps() {
        return sp("stream").getInt("fps", 60);
    }

    private int chosenBitrateKbps() {
        int br = sp("stream").getInt("bitrate", 14000);
        return br == 0 ? 20000 : br;
    }

    private void appendLog(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            if (tvLog == null) return;
            tvLog.append("[" + time + "] " + line + "\n");
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private static String textOf(EditText et) {
        return et == null || et.getText() == null ? "" : et.getText().toString().trim();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private int dp(int value) {
        return TransferUiHelper.dp(this, value);
    }

    private static byte[] parseMac(String mac) {
        if (mac == null) return null;
        String hex = mac.replace(":", "").replace("-", "").replace(".", "").trim();
        if (hex.length() != 12) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String subnetBroadcast(String ip) {
        String[] parts = ip == null ? new String[0] : ip.split("\\.");
        if (parts.length != 4) return null;
        try {
            for (String p : parts) {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return null;
            }
            return parts[0] + "." + parts[1] + "." + parts[2] + ".255";
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
