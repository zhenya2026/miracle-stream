package com.miracle.stream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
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

/** 浅色清爽主页（原创实现）：底部三页签 我的设备 / 远程协助 / 我的。
 * 我的设备极简：状态 + 设备卡片 + 重新找电脑；点卡片进设备详情（进入桌面/
 * 文件传输/观看模式/终端/更多工具/快速启动），卡片上的「连接」按钮直接进桌面。
 * 远程协助：5G 直连 + 手动 IP。我的：分类设置（全部写 SharedPreferences
 * 真实生效）+ 诊断日志。
 * 双模式：自研主机（奇迹串流主机程序）与星核（Gs* 栈）同时扫描、各自出卡片，
 * 同一台电脑两张卡都显示；文件/关机等自研专属功能在星核详情标注不可用。
 *
 * 两端自研协议端口（与 Protocol.java 对齐，改端口必须两端同步）：
 *   控制 TCP 48990：配对鉴权/输入/文件/剪贴板/麦克风/关机（与电脑小助手共用）。
 *   视频 UDP 48991、音频 UDP 48992：电脑→手机，手机先 ping 电脑据源地址回送。
 *   已发现 UDP 48995：手机广播 MIRACLE_DISCOVER、主机单播回复 JSON（名称+IP），
 *                   与 host/discovery.go 对齐；仅局域网，路由器不用转发。实现收在
 *                   HostScanner 内部，本界面只收 Callback 结果。
 * 5G/外网直连时路由器转发 TCP 48990 + UDP 48991 + UDP 48992 到电脑内网 IP。
 */
public class MainActivity extends Activity {
    static final int PORT_DISCOVERY_UDP = 48995; // 与 host/discovery.go 对齐
    static final int PORT_CONTROL_TCP = 48990;
    static final int PORT_VIDEO_UDP = 48991;
    static final int PORT_AUDIO_UDP = 48992;
    private static final int REQ_PICK_FILE = 71;
    // 浅色主题：浅灰背景 / 白卡片 / 深色字 / 蓝绿强调
    private static final int BG = Color.rgb(242, 245, 248);
    private static final int CARD = Color.WHITE;
    private static final int CARD_LINE = Color.rgb(226, 232, 240);
    private static final int TEXT = Color.rgb(26, 35, 50);
    private static final int SUB = Color.rgb(100, 116, 139);
    private static final int FAINT = Color.rgb(148, 163, 184);
    private static final int BLUE = Color.rgb(37, 99, 235);
    private static final int TEAL = Color.rgb(13, 148, 136);
    private static final int ACCENT = Color.rgb(16, 185, 129); // 在线绿点
    private static final int ACCENT_SOFT = Color.rgb(224, 242, 254);
    // 人话画质档：流畅/均衡/清晰，一键同时定帧率+码率，小白不用懂参数
    static final String[] PRESET_NAMES = {"流畅", "均衡", "清晰"};
    static final int[] PRESET_FPS = {60, 90, 120};
    static final int[] PRESET_BR = {8000, 14000, 30000};

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Set<String> seenIps = new HashSet<>();
    private Probe probe;
    private GsProbe gsProbe; // 星核探针，懒创建（首次连星核时）
    private HostScanner scanner;
    private GsHostScanner gsScanner;
    private int scanGeneration; // 扫描代次：旧扫描的回调（停扫描触发的 onDone 等）一律忽略
    private int pendingScans; // 本代还没结束的扫描器数（自研+星核=2）
    private int scanFoundTotal;
    private boolean scanCancelledAny;
    private volatile boolean busy;
    private volatile boolean scanning;
    private boolean streamedOnce;
    private boolean suppressAutoRemoteOnce; // 从串流页回来那次扫描不自动重连远程，防循环

    private ScrollView pageScroll;
    private LinearLayout devicesPanel;
    private LinearLayout assistPanel;
    private LinearLayout minePanel;
    private LinearLayout detailPanel;
    private final List<Button> tabButtons = new ArrayList<>();
    private int currentTab; // 0 我的设备 / 1 远程协助 / 2 我的
    private TextView statusView;
    private ProgressBar spinner;
    private LinearLayout pinPanel;
    private TextView pinView;
    private LinearLayout hostList;
    private TextView emptyView;
    private Button rescanButton;
    private EditText remoteHostInput;
    private EditText remoteCodeInput;
    private Button autoRemoteButton;
    private EditText ipInput;
    private TextView logView;
    private ScrollView logScroll;
    private final List<Runnable> settingRefreshers = new ArrayList<>();
    private String netTestValue = "点击测试";
    // 设备详情当前设备
    private String detailIp = "";
    private String detailName = "";
    private boolean detailGs;
    // 文件传输进度弹窗
    private AlertDialog transferDialog;
    private TextView transferText;
    private ProgressBar transferBar;
    private volatile String transferRoute = "";
    private String pendingFileIp = "";
    private String pendingFileName = "";

    private SharedPreferences sp(String name) {
        return getSharedPreferences(name, MODE_PRIVATE);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LanNetwork.init(this); // 局域网发现/连接绕过 VPN 走 WiFi 物理网络

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(BG);

        pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(24));
        pageScroll.addView(root, matchWrap());
        shell.addView(pageScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 共享页头：标题 + 状态 + PIN，三个页签和详情页都看得见连接进度
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView logo = text("▶", 24, Color.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{BLUE, TEAL});
        logoBg.setCornerRadius(dp(18));
        logo.setBackground(logoBg);
        header.addView(logo, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout headerTexts = new LinearLayout(this);
        headerTexts.setOrientation(LinearLayout.VERTICAL);
        headerTexts.setPadding(dp(14), 0, 0, 0);
        headerTexts.addView(text("奇迹串流", 28, TEXT, true));
        headerTexts.addView(text("选择设备即可开始远程串流与控制", 14, SUB, false));
        header.addView(headerTexts);
        root.addView(header, withBottom(matchWrap(), 18));

        LinearLayout statusCard = card();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        spinner = new ProgressBar(this);
        statusRow.addView(spinner, new LinearLayout.LayoutParams(dp(26), dp(26)));
        statusView = text("正在准备…", 17, TEXT, true);
        statusView.setPadding(dp(12), 0, 0, 0);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(statusRow);
        root.addView(statusCard, withBottom(matchWrap(), 16));

        // 星核配对 PIN 面板：未配对连星核时大字显示，计算机端输入后自动继续
        pinPanel = card();
        pinPanel.setVisibility(View.GONE);
        TextView pinTitle = text("请在计算机端星核中输入此 PIN", 17, TEXT, true);
        pinTitle.setGravity(Gravity.CENTER);
        pinPanel.addView(pinTitle);
        pinView = text("", 48, TEAL, true);
        pinView.setGravity(Gravity.CENTER);
        pinView.setPadding(0, dp(6), 0, dp(2));
        pinPanel.addView(pinView);
        TextView pinHint = text("输入后点击计算机端的确认按钮，手机将自动继续连接", 13, SUB, false);
        pinHint.setGravity(Gravity.CENTER);
        pinPanel.addView(pinHint);
        root.addView(pinPanel, withBottom(matchWrap(), 16));

        devicesPanel = panel();
        assistPanel = panel();
        minePanel = panel();
        detailPanel = panel();
        root.addView(devicesPanel, matchWrap());
        root.addView(assistPanel, matchWrap());
        root.addView(minePanel, matchWrap());
        root.addView(detailPanel, matchWrap());
        buildDevicesPanel();
        buildAssistPanel();
        buildMinePanel();

        // 底部导航三页签
        View divider = new View(this);
        divider.setBackgroundColor(CARD_LINE);
        shell.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(Color.WHITE);
        nav.setPadding(dp(12), dp(8), dp(12), dp(8));
        String[] tabLabels = {"🖥\n我的设备", "🌐\n远程协助", "👤\n我的"};
        for (int i = 0; i < tabLabels.length; i++) {
            final int idx = i;
            Button tab = new Button(this);
            tab.setText(tabLabels[i]);
            tab.setTextSize(14);
            tab.setAllCaps(false);
            tab.setPadding(dp(8), dp(8), dp(8), dp(8));
            tab.setOnClickListener(v -> showTab(idx));
            tabButtons.add(tab);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            nav.addView(tab, lp);
        }
        shell.addView(nav, matchWrap());
        setContentView(shell);
        showTab(0);

        executor.execute(() -> {
            try {
                probe = new Probe(getFilesDir(), this::appendLog);
                appendLog("初始化完成");
            } catch (Exception e) {
                appendLog("初始化失败: " + e);
                setStatus("初始化失败，请在「我的」页面查看诊断日志", false);
            }
        });
        // 启动模式：关掉自动搜索设备时打开不扫描，等用户点「重新找电脑」
        if (sp("stream").getBoolean("autoScan", true)) {
            startScan();
        } else {
            emptyView.setVisibility(View.VISIBLE);
            setStatus("点击「重新搜索」查找可用设备", false);
        }
    }

    private LinearLayout panel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setVisibility(View.GONE);
        return p;
    }

    private void showTab(int idx) {
        currentTab = idx;
        detailPanel.setVisibility(View.GONE);
        devicesPanel.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        assistPanel.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        minePanel.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        refreshTabButtons();
        if (idx == 2) refreshSettings(); // 进「我的」时按最新 prefs 刷新设置行
        pageScroll.post(() -> pageScroll.scrollTo(0, 0));
    }

    private void refreshTabButtons() {
        for (int i = 0; i < tabButtons.size(); i++) {
            boolean sel = i == currentTab;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(sel ? ACCENT_SOFT : Color.TRANSPARENT);
            bg.setCornerRadius(dp(16));
            tabButtons.get(i).setBackground(bg);
            tabButtons.get(i).setTextColor(sel ? BLUE : SUB);
            tabButtons.get(i).setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // ---------- 页签一：我的设备（极简：状态在页头 + 设备卡片 + 重新找电脑） ----------

    private void buildDevicesPanel() {
        hostList = new LinearLayout(this);
        hostList.setOrientation(LinearLayout.VERTICAL);
        devicesPanel.addView(hostList);

        emptyView = text("未发现可用设备\n请确认计算机已开机、主机程序正在运行，且手机与计算机连接同一 WiFi 网络",
                15, SUB, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(8), dp(18), dp(8), dp(18));
        emptyView.setVisibility(View.GONE);
        devicesPanel.addView(emptyView);

        rescanButton = bigButton("🔍 重新搜索", true, v -> {
            suppressAutoRemoteOnce = false;
            startScan();
        });
        devicesPanel.addView(rescanButton, withBottom(matchWrap(), 10));
    }

    // ---------- 页签二：远程协助（5G 直连 + 手动 IP） ----------

    private void buildAssistPanel() {
        assistPanel.addView(text("远程协助", 24, TEXT, true));
        TextView sub = text("通过移动网络远程连接家中计算机", 14, SUB, false);
        sub.setPadding(0, dp(4), 0, dp(16));
        assistPanel.addView(sub);

        // 5G/外网直连卡：域名或公网 IP + 配对码，记住；局域网扫不到自动切这里
        LinearLayout remoteCard = card();
        remoteCard.addView(text("🌐 远程连接（5G / 外网）", 18, TEXT, true));
        TextView remoteHint = text("输入计算机的远程地址与配对码；使用前需在路由器中配置端口转发",
                13, SUB, false);
        remoteHint.setPadding(0, dp(4), 0, dp(8));
        remoteCard.addView(remoteHint);
        remoteHostInput = new EditText(this);
        remoteHostInput.setHint("计算机远程地址（域名或公网 IP）");
        remoteHostInput.setHintTextColor(FAINT);
        remoteHostInput.setTextColor(TEXT);
        remoteHostInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        remoteHostInput.setText(sp("remote").getString("host", ""));
        styleInput(remoteHostInput);
        remoteCard.addView(remoteHostInput, withBottom(matchWrap(), 10));
        remoteCodeInput = new EditText(this);
        remoteCodeInput.setHint("配对码（主机程序界面显示）");
        remoteCodeInput.setHintTextColor(FAINT);
        remoteCodeInput.setTextColor(TEXT);
        remoteCodeInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        remoteCodeInput.setText(sp("helper").getString("token", ""));
        styleInput(remoteCodeInput);
        remoteCard.addView(remoteCodeInput, withBottom(matchWrap(), 12));
        remoteCard.addView(bigButton("连接远程计算机", true, v -> {
            String host = remoteHostInput.getText().toString().trim();
            String code = remoteCodeInput.getText().toString().trim();
            if (host.isEmpty()) {
                Toast.makeText(this, "请输入域名或公网 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            saveRemote(host, code);
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connect(host, "远程电脑", true, code);
        }), withBottom(matchWrap(), 8));
        LinearLayout remoteRow = new LinearLayout(this);
        remoteRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRemoteButton = smallButton(autoRemoteLabel(), v -> {
            boolean on = !sp("remote").getBoolean("auto", true);
            sp("remote").edit().putBoolean("auto", on).apply();
            autoRemoteButton.setText(autoRemoteLabel());
            refreshSettings();
        });
        remoteRow.addView(autoRemoteButton);
        Button portButton = smallButton("端口转发配置说明",
                v -> showPortDialog());
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        portLp.leftMargin = dp(8);
        portButton.setLayoutParams(portLp);
        remoteRow.addView(portButton);
        // 边填边记：没点连接、切出去回来也不丢；扫不到自动连远程也用这份
        TextWatcher saveWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(Editable e) {
                saveRemote(remoteHostInput.getText().toString().trim(),
                        remoteCodeInput.getText().toString().trim());
            }
        };
        remoteHostInput.addTextChangedListener(saveWatcher);
        remoteCodeInput.addTextChangedListener(saveWatcher);
        remoteCard.addView(remoteRow);
        assistPanel.addView(remoteCard, withBottom(matchWrap(), 16));

        // 手动 IP 连接：扫不到时直接填地址
        LinearLayout manualCard = card();
        manualCard.addView(text("⌨ 手动连接", 18, TEXT, true));
        TextView manualHint = text("未自动发现设备时，可手动输入计算机地址", 13, SUB, false);
        manualHint.setPadding(0, dp(4), 0, dp(8));
        manualCard.addView(manualHint);
        ipInput = new EditText(this);
        ipInput.setHint("如 192.168.1.31");
        ipInput.setHintTextColor(FAINT);
        ipInput.setTextColor(TEXT);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setText(sp("probe").getString("ip", ""));
        styleInput(ipInput);
        manualCard.addView(ipInput, withBottom(matchWrap(), 10));
        manualCard.addView(bigButton("连接此设备（奇迹串流主机）", true, v -> {
            String ip = ipInput.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "请输入计算机 IP 地址", Toast.LENGTH_SHORT).show();
                return;
            }
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connect(ip, ip, false, savedPairCode(ip));
        }), withBottom(matchWrap(), 8));
        manualCard.addView(bigButton("连接星核（手动IP）", false, v -> {
            String ip = ipInput.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "请输入计算机 IP 地址", Toast.LENGTH_SHORT).show();
                return;
            }
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            connectGs(ip, ip);
        }));
        assistPanel.addView(manualCard, withBottom(matchWrap(), 16));
    }

    // ---------- 页签三：我的（分类设置 + 诊断日志） ----------
    // 每行：名称 + 当前值 + ›，点行切换/弹窗，全部写 SharedPreferences 真实生效。
    // prefs 约定（文件/键）：stream/bitrate|fps|width|height|lowLatency|muted|
    // inputMode|mouseSpeedIdx|perfOverlay|autoScan|viewOnly，remote/auto，
    // helper/clipboardAuto|token，gamepad/skin|deadzone|vibrate|swapAB。

    private void buildMinePanel() {
        minePanel.addView(text("我的", 24, TEXT, true));
        TextView sub = text("各项设置将在下次连接时自动生效", 14, SUB, false);
        sub.setPadding(0, dp(4), 0, dp(16));
        minePanel.addView(sub);

        // 网络
        LinearLayout net = categoryCard(minePanel, "网络");
        choiceRow(net, "带宽限制", "限制串流最大码率；「自动」表示不设上限",
                new String[]{"自动", "8M", "14M", "30M"},
                () -> {
                    int br = sp("stream").getInt("bitrate", 14000);
                    return br == 0 ? 0 : br == 8000 ? 1 : br == 14000 ? 2
                            : br == 30000 ? 3 : -1;
                },
                () -> {
                    int br = sp("stream").getInt("bitrate", 14000);
                    return br == 0 ? "自动" : (br / 1000) + "M";
                },
                idx -> sp("stream").edit().putInt("bitrate",
                        new int[]{0, 8000, 14000, 30000}[idx]).apply());
        toggleRow(net, "直接连接", "局域网未发现设备时，自动连接远程协助中配置的地址",
                () -> sp("remote").getBoolean("auto", true),
                on -> {
                    sp("remote").edit().putBoolean("auto", on).apply();
                    if (autoRemoteButton != null) {
                        autoRemoteButton.setText(autoRemoteLabel());
                    }
                }, "开", "关");
        settingRow(net, "网络测试", "测试与目标计算机的网络延迟", () -> netTestValue,
                v -> runNetworkTest(), true);
        toggleRow(net, "低延迟模式", "优先降低延迟，画面细节略有降低",
                () -> sp("stream").getBoolean("lowLatency", true),
                on -> sp("stream").edit().putBoolean("lowLatency", on).apply(),
                "开", "关");

        // 视频
        LinearLayout video = categoryCard(minePanel, "视频");
        choiceRow(video, "画质预设", "同时设置帧率与码率",
                new String[]{"流畅（60帧 · 8M）", "均衡（90帧 · 14M）",
                        "清晰（120帧 · 30M）"},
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
                        if (PRESET_FPS[i] == fps && PRESET_BR[i] == br) {
                            return PRESET_NAMES[i];
                        }
                    }
                    return "自定义";
                },
                idx -> sp("stream").edit()
                        .putInt("fps", PRESET_FPS[idx])
                        .putInt("bitrate", PRESET_BR[idx]).apply());
        final int[][] resolutions = {{2340, 1080}, {1950, 900}, {1560, 720}};
        choiceRow(video, "分辨率", "串流画面分辨率；较低分辨率更流畅且节省流量",
                new String[]{"2340x1080", "1950x900", "1560x720"},
                () -> {
                    int w = sp("stream").getInt("width", 2340);
                    int h = sp("stream").getInt("height", 1080);
                    for (int i = 0; i < resolutions.length; i++) {
                        if (resolutions[i][0] == w && resolutions[i][1] == h) return i;
                    }
                    return -1;
                },
                () -> sp("stream").getInt("width", 2340) + "x"
                        + sp("stream").getInt("height", 1080),
                idx -> sp("stream").edit()
                        .putInt("width", resolutions[idx][0])
                        .putInt("height", resolutions[idx][1]).apply());
        final int[] fpsOptions = {30, 60, 90, 120, 144};
        choiceRow(video, "帧率", "每秒画面帧数；帧率越高越流畅，流量消耗也越大",
                new String[]{"30帧", "60帧", "90帧", "120帧", "144帧"},
                () -> {
                    int fps = sp("stream").getInt("fps", 60);
                    for (int i = 0; i < fpsOptions.length; i++) {
                        if (fpsOptions[i] == fps) return i;
                    }
                    return -1;
                },
                () -> sp("stream").getInt("fps", 60) + "帧",
                idx -> sp("stream").edit().putInt("fps", fpsOptions[idx]).apply());
        infoRow(video, "HDR", null, "不支持", false, null);
        infoRow(video, "显示样式", "固定为完整显示，不裁切画面", "完整显示", true,
                "画面按计算机原始比例完整显示，不拉伸、不变形；"
                        + "比例不一致时，两侧或上下将保留黑边。");
        infoRow(video, "硬件解码", "固定使用硬件解码，降低功耗与延迟",
                "MediaCodec硬解", true,
                "视频解码固定使用 MediaCodec 硬件解码，不使用软件解码。");

        // 音频
        LinearLayout audio = categoryCard(minePanel, "音频");
        toggleRow(audio, "声音", "串流时播放计算机音频",
                () -> !sp("stream").getBoolean("muted", false),
                on -> sp("stream").edit().putBoolean("muted", !on).apply(),
                "开", "关");
        infoRow(audio, "麦克风", "将手机麦克风音频传输至计算机", "串流中开启", true,
                "麦克风可在串流界面的菜单中开启或关闭，此处不单独设置。");
        infoRow(audio, "立体声", "固定采样率", "48kHz", true,
                "音频固定以 48kHz 立体声传输，无需调整。");

        // 输入
        LinearLayout input = categoryCard(minePanel, "输入");
        final String[] inputNames = {"鼠标", "触摸", "手柄"};
        choiceRow(input, "默认操作方式", "进入串流时默认使用的操作方式",
                new String[]{"鼠标（滑动移动光标）", "触摸（点击定位）",
                        "手柄（虚拟手柄）"},
                () -> clamp(sp("stream").getInt("inputMode", 0), 0, 2),
                () -> inputNames[clamp(sp("stream").getInt("inputMode", 0), 0, 2)],
                idx -> sp("stream").edit().putInt("inputMode", idx).apply());
        toggleRow(input, "触控屏作触控板", "开启：滑动移动光标；关闭：点击定位",
                () -> sp("stream").getInt("inputMode", 0) == 0,
                on -> sp("stream").edit()
                        .putInt("inputMode", on ? 0 : 1).apply(),
                "开", "关");
        final String[] speedNames = {"慢", "中", "快"};
        choiceRow(input, "光标速度", "鼠标模式下滑动移动光标的速度",
                speedNames,
                () -> clamp(sp("stream").getInt("mouseSpeedIdx", 1), 0, 2),
                () -> speedNames[clamp(sp("stream").getInt("mouseSpeedIdx", 1), 0, 2)],
                idx -> sp("stream").edit().putInt("mouseSpeedIdx", idx).apply());
        toggleRow(input, "同步剪贴板", "手机与计算机剪贴板自动同步（奇迹串流主机）",
                () -> sp("helper").getBoolean("clipboardAuto", false),
                on -> sp("helper").edit().putBoolean("clipboardAuto", on).apply(),
                "开", "关");

        // 手柄
        LinearLayout pad = categoryCard(minePanel, "手柄");
        final String[] skinNames = {"Xbox", "PS", "Switch"};
        choiceRow(pad, "样式", "虚拟手柄按键样式",
                skinNames,
                () -> clamp(sp("gamepad").getInt("skin", 0), 0, 2),
                () -> skinNames[clamp(sp("gamepad").getInt("skin", 0), 0, 2)],
                idx -> sp("gamepad").edit().putInt("skin", idx).apply());
        final float[] deadzones = {0f, 0.06f, 0.12f, 0.20f};
        final String[] deadzoneNames = {"0%", "6%", "12%", "20%"};
        choiceRow(pad, "摇杆死区", "摇杆超出此范围才视为输入，防止漂移",
                deadzoneNames,
                () -> {
                    float dz = sp("gamepad").getFloat("deadzone", 0.12f);
                    for (int i = 0; i < deadzones.length; i++) {
                        if (Math.abs(deadzones[i] - dz) < 0.001f) return i;
                    }
                    return -1;
                },
                () -> Math.round(sp("gamepad").getFloat("deadzone", 0.12f) * 100) + "%",
                idx -> sp("gamepad").edit()
                        .putFloat("deadzone", deadzones[idx]).apply());
        toggleRow(pad, "震动模拟", "按下虚拟手柄按键时触发手机震动反馈",
                () -> sp("gamepad").getBoolean("vibrate", true),
                on -> sp("gamepad").edit().putBoolean("vibrate", on).apply(),
                "开", "关");
        toggleRow(pad, "反转技能键", "交换 A/B 键功能（适用于确认与取消键位相反的游戏）",
                () -> sp("gamepad").getBoolean("swapAB", false),
                on -> sp("gamepad").edit().putBoolean("swapAB", on).apply(),
                "开", "关");
        infoRow(pad, "按游戏自动切换布局", "识别游戏后自动切换手柄样式与布局",
                "已开启", true,
                "串流过程中将自动识别计算机上运行的游戏，"
                        + "并切换至该游戏对应的手柄样式与按键布局，无需手动调整。");

        // 常规
        LinearLayout general = categoryCard(minePanel, "常规");
        toggleRow(general, "性能信息叠加", "在串流画面上显示帧率、码率等性能信息",
                () -> sp("stream").getBoolean("perfOverlay", true),
                on -> sp("stream").edit().putBoolean("perfOverlay", on).apply(),
                "开", "关");
        toggleRow(general, "启动模式", "启动应用时自动搜索设备；关闭后需手动重新搜索",
                () -> sp("stream").getBoolean("autoScan", true),
                on -> sp("stream").edit().putBoolean("autoScan", on).apply(),
                "自动搜索设备", "手动");
        infoRow(general, "帧速调节", "帧率与码率随画质预设同步调整",
                "跟随画质预设", true,
                "帧率不单独调整：修改上方画质预设或帧率、带宽限制即可，"
                        + "也可在串流菜单中切换画质档位。");

        // 诊断日志
        minePanel.addView(sectionLabel("诊断日志"), withBottom(matchWrap(), 8));
        LinearLayout logCard = card();
        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        logRow.addView(smallButton("复制日志", v -> {
            ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("probe-log", logView.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        }));
        Button clearButton = smallButton("清空日志", v -> logView.setText(""));
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clearLp.leftMargin = dp(8);
        clearButton.setLayoutParams(clearLp);
        logRow.addView(clearButton);
        Button disconnectButton = smallButton("断开连接", v -> cancelSession());
        LinearLayout.LayoutParams discLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        discLp.leftMargin = dp(8);
        disconnectButton.setLayoutParams(discLp);
        logRow.addView(disconnectButton);
        logCard.addView(logRow, withBottom(matchWrap(), 10));
        logView = text("", 11, SUB, false);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.rgb(248, 250, 252));
        logBg.setCornerRadius(dp(12));
        logBg.setStroke(dp(1), CARD_LINE);
        logView.setBackground(logBg);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        logCard.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        minePanel.addView(logCard, withBottom(matchWrap(), 16));
        refreshSettings();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private LinearLayout categoryCard(LinearLayout parent, String title) {
        parent.addView(sectionLabel(title), withBottom(matchWrap(), 8));
        LinearLayout card = card();
        card.setPadding(dp(16), dp(6), dp(16), dp(6));
        parent.addView(card, withBottom(matchWrap(), 16));
        return card;
    }

    /** 设置行：名称(+说明) 左、当前值 + › 右。value 每次 refreshSettings 重读。 */
    private void settingRow(LinearLayout parent, String name, String desc,
                            Supplier<String> value, View.OnClickListener onClick,
                            boolean enabled) {
        if (parent.getChildCount() > 0) {
            View divider = new View(this);
            divider.setBackgroundColor(CARD_LINE);
            parent.addView(divider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(14), dp(4), dp(14));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(name, 16, enabled ? TEXT : FAINT, false));
        if (desc != null && !desc.isEmpty()) {
            TextView d = text(desc, 12, enabled ? SUB : FAINT, false);
            d.setPadding(0, dp(2), dp(8), 0);
            texts.addView(d);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView valueView = text("", 15, enabled ? SUB : FAINT, false);
        row.addView(valueView);
        TextView chevron = text("  ›", 18, enabled ? FAINT : CARD_LINE, false);
        row.addView(chevron);
        settingRefreshers.add(() -> valueView.setText(value.get()));
        if (enabled && onClick != null) {
            row.setClickable(true);
            row.setOnClickListener(onClick);
        }
        parent.addView(row, matchWrap());
    }

    /** 点行弹窗单选，选中写 prefs 后刷新全部行（联动项一起变）。 */
    private void choiceRow(LinearLayout parent, String name, String desc,
                           String[] labels, Supplier<Integer> currentIndex,
                           Supplier<String> value, Consumer<Integer> onPick) {
        settingRow(parent, name, desc, value, v ->
                new AlertDialog.Builder(this)
                        .setTitle(name)
                        .setSingleChoiceItems(labels, currentIndex.get(),
                                (d, which) -> {
                                    onPick.accept(which);
                                    refreshSettings();
                                    d.dismiss();
                                })
                        .setNegativeButton("取消", null)
                        .show(), true);
    }

    /** 点行直接切换开关。 */
    private void toggleRow(LinearLayout parent, String name, String desc,
                           Supplier<Boolean> current, Consumer<Boolean> onToggle,
                           String onLabel, String offLabel) {
        settingRow(parent, name, desc,
                () -> current.get() ? onLabel : offLabel,
                v -> {
                    onToggle.accept(!current.get());
                    refreshSettings();
                }, true);
    }

    /** 固定值/说明行：enabled=false 灰色不可点（如 HDR 不支持，诚实标注）。 */
    private void infoRow(LinearLayout parent, String name, String desc,
                         String value, boolean enabled, String message) {
        settingRow(parent, name, desc, () -> value,
                message == null ? null : v -> new AlertDialog.Builder(this)
                        .setTitle(name)
                        .setMessage(message)
                        .setPositiveButton("确定", null)
                        .show(), enabled);
    }

    private void refreshSettings() {
        for (Runnable r : settingRefreshers) r.run();
    }

    /** 网络测试：对已存的局域网/上次/远程地址逐个 TCP 连 48990 实测延迟。 */
    private void runNetworkTest() {
        Map<String, String> targets = new LinkedHashMap<>(); // host -> 标签
        String lan = sp("route").getString("lanHost", "").trim();
        if (!lan.isEmpty()) targets.put(lan, "局域网");
        String last = sp("probe").getString("ip", "").trim();
        if (!last.isEmpty() && !targets.containsKey(last)) targets.put(last, "上次连接");
        String remote = sp("remote").getString("host", "").trim();
        if (!remote.isEmpty() && !targets.containsKey(remote)) targets.put(remote, "远程");
        if (targets.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("网络测试")
                    .setMessage("尚未保存计算机地址。请先连接一次设备，"
                            + "或在「远程协助」中填写远程地址后再进行测试。")
                    .setPositiveButton("确定", null)
                    .show();
            return;
        }
        netTestValue = "测试中…";
        refreshSettings();
        Toast.makeText(this, "正在测试连接延迟…", Toast.LENGTH_SHORT).show();
        Thread t = new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            String best = null;
            for (Map.Entry<String, String> e : targets.entrySet()) {
                String host = e.getKey();
                long start = System.currentTimeMillis();
                try (Socket socket = new Socket()) {
                    LanNetwork.bind(socket, host);
                    socket.connect(new InetSocketAddress(
                            InetAddress.getByName(host), PORT_CONTROL_TCP), 3000);
                    long ms = System.currentTimeMillis() - start;
                    sb.append(e.getValue()).append(" ").append(host)
                            .append("：").append(ms).append(" ms\n");
                    if (best == null) best = ms + " ms";
                    appendLog("网络测试 " + e.getValue() + " " + host + " " + ms + "ms");
                } catch (Exception ex) {
                    sb.append(e.getValue()).append(" ").append(host)
                            .append("：连不上（").append(ex.getMessage()).append("）\n");
                    appendLog("网络测试 " + e.getValue() + " " + host
                            + " 失败: " + ex.getMessage());
                }
            }
            final String result = sb.toString().trim();
            final String bestValue = best;
            runOnUiThread(() -> {
                netTestValue = bestValue != null ? bestValue : "连不上";
                refreshSettings();
                new AlertDialog.Builder(this)
                        .setTitle("网络测试结果")
                        .setMessage(result + "\n\n延迟越低，操作响应越及时；"
                                + "局域网延迟通常为数毫秒至数十毫秒，5G 远程连接通常为数十至一百余毫秒。")
                        .setPositiveButton("确定", null)
                        .show();
            });
        }, "net-test");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 设备详情页 ----------

    private void showDetail(String ip, String name, boolean gs) {
        detailIp = ip;
        detailName = name;
        detailGs = gs;
        currentTab = 0;
        devicesPanel.setVisibility(View.GONE);
        assistPanel.setVisibility(View.GONE);
        minePanel.setVisibility(View.GONE);
        detailPanel.removeAllViews();
        detailPanel.setVisibility(View.VISIBLE);
        refreshTabButtons();
        pageScroll.post(() -> pageScroll.scrollTo(0, 0));

        Button back = smallButton("‹ 我的设备", v -> showTab(0));
        back.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        detailPanel.addView(back, withBottom(matchWrap(), 14));

        // 设备头卡：在线绿点 + 电脑名 + 类型/IP
        LinearLayout headCard = card();
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = text("🖥", 30, TEXT, false);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setColor(gs ? Color.rgb(219, 234, 254) : Color.rgb(209, 250, 229));
        iconBg.setCornerRadius(dp(16));
        icon.setBackground(iconBg);
        headRow.addView(icon, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        headTexts.setPadding(dp(14), 0, 0, 0);
        headTexts.addView(text(name, 22, TEXT, true));
        headTexts.addView(text("● 在线 · " + (gs ? "星核" : "奇迹串流") + " · " + ip,
                14, TEAL, false));
        headRow.addView(headTexts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        headCard.addView(headRow);
        detailPanel.addView(headCard, withBottom(matchWrap(), 14));

        // 大「进入桌面」
        Button enter = bigButton("▶ 进入桌面", true, v -> enterDesktop(false));
        enter.setTextSize(20);
        enter.setPadding(dp(16), dp(20), dp(16), dp(20));
        detailPanel.addView(enter, withBottom(matchWrap(), 14));

        // 功能格：文件传输 / 观看模式 / 终端 / 更多工具
        LinearLayout grid1 = gridRow();
        grid1.addView(detailButton(gs ? "📁 文件传输\n星核不可用" : "📁 文件传输", gs,
                v -> {
                    if (gs) gsUnavailable("文件传输");
                    else showFileDialog();
                }), gridLp(false));
        grid1.addView(detailButton("👀 观看模式", false,
                v -> enterDesktop(true)), gridLp(true));
        detailPanel.addView(grid1, withBottom(matchWrap(), 10));

        LinearLayout morePanel = new LinearLayout(this);
        morePanel.setOrientation(LinearLayout.VERTICAL);
        morePanel.setVisibility(View.GONE);
        LinearLayout grid2 = gridRow();
        grid2.addView(detailButton("⌨ 终端", false, v -> showTerminalDialog()),
                gridLp(false));
        Button moreButton = detailButton("🛠 更多工具 ▾", false, v -> {
            boolean show = morePanel.getVisibility() != View.VISIBLE;
            morePanel.setVisibility(show ? View.VISIBLE : View.GONE);
            ((Button) v).setText(show ? "🛠 更多工具 ▴" : "🛠 更多工具 ▾");
        });
        grid2.addView(moreButton, gridLp(true));
        detailPanel.addView(grid2, withBottom(matchWrap(), 10));

        // 更多工具：远程开机 / 重启 / 关机（自研专属，星核标注不可用）
        LinearLayout moreCard = card();
        LinearLayout powerRow = gridRow();
        powerRow.addView(detailButton(gs ? "⏰ 远程开机\n星核不可用" : "⏰ 远程开机", gs,
                v -> {
                    if (gs) gsUnavailable("远程开机");
                    else wakeOnLan();
                }), gridLp(false));
        powerRow.addView(detailButton(gs ? "🔄 重启\n星核不可用" : "🔄 重启", gs,
                v -> {
                    if (gs) gsUnavailable("远程重启");
                    else confirmPower("restart", "重新启动计算机");
                }), gridLp(true));
        powerRow.addView(detailButton(gs ? "⏻ 关机\n星核不可用" : "⏻ 关机", gs,
                v -> {
                    if (gs) gsUnavailable("远程关机");
                    else confirmPower("shutdown", "关闭计算机");
                }), gridLp(true));
        moreCard.addView(powerRow);
        if (!gs) {
            Button pairButton = smallButton("修改配对码", v -> {
                sp("stream").edit().putBoolean("viewOnly", false).apply();
                showPairCodeDialog(detailIp, detailName, false);
            });
            LinearLayout.LayoutParams pairLp = matchWrap();
            pairLp.topMargin = dp(10);
            moreCard.addView(pairButton, pairLp);
        }
        morePanel.addView(moreCard);
        detailPanel.addView(morePanel, withBottom(matchWrap(), 14));

        // 快速启动区：主机只提供桌面
        detailPanel.addView(sectionLabel("快速启动"), withBottom(matchWrap(), 8));
        LinearLayout quickCard = card();
        quickCard.addView(bigButton("🖥 进入桌面", false, v -> enterDesktop(false)),
                withBottom(matchWrap(), 8));
        quickCard.addView(text("主机目前仅提供桌面串流，未提供独立应用列表；"
                + "进入桌面后即可打开计算机上的程序。", 13, SUB, false));
        detailPanel.addView(quickCard, withBottom(matchWrap(), 10));
    }

    private LinearLayout gridRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout.LayoutParams gridLp(boolean withLeftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (withLeftMargin) lp.leftMargin = dp(10);
        return lp;
    }

    /** 详情功能按钮；unavailable=true 灰色标注（点了弹说明，不假装能用）。 */
    private Button detailButton(String label, boolean unavailable,
                                View.OnClickListener listener) {
        Button b = bigButton(label, false, listener);
        b.setTextSize(16);
        if (unavailable) {
            b.setTextColor(FAINT);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.rgb(241, 245, 249));
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), CARD_LINE);
            b.setBackground(bg);
        }
        return b;
    }

    private void gsUnavailable(String feature) {
        new AlertDialog.Builder(this)
                .setTitle(feature + "：星核不可用")
                .setMessage("「" + feature + "」是奇迹串流主机程序的功能，"
                        + "星核连接不支持此功能。如需使用，"
                        + "请在设备列表中选择同一台计算机的「奇迹串流」设备进行连接。")
                .setPositiveButton("确定", null)
                .show();
    }

    /** 进入桌面 / 观看模式：观看先写 stream/viewOnly=true，普通进入写 false。 */
    private void enterDesktop(boolean viewOnly) {
        sp("stream").edit().putBoolean("viewOnly", viewOnly).apply();
        if (detailGs) {
            connectGs(detailIp, detailName);
        } else {
            connect(detailIp, detailName, false, savedPairCode(detailIp));
        }
    }

    private void showTerminalDialog() {
        new AlertDialog.Builder(this)
                .setTitle("终端")
                .setMessage("暂不支持远程终端。如需操作计算机，请点击「进入桌面」，"
                        + "并在桌面中打开终端程序。")
                .setPositiveButton("确定", null)
                .show();
    }

    // ---------- 详情页自研专属：文件传输 / 电源 / 远程开机 ----------
    // HelperClient 独立连接：host=设备 IP，token=helper/token；
    // 没 token 说明还没配对过，提示先进入桌面连接配对。

    private String helperTokenOrToast() {
        String token = sp("helper").getString("token", "").trim();
        if (token.isEmpty()) {
            Toast.makeText(this, "尚未配对，请先点击「进入桌面」完成首次配对",
                    Toast.LENGTH_LONG).show();
            return null;
        }
        return token;
    }

    private HelperClient newDetailHelper(String host, String token) {
        return new HelperClient(host, token, this::appendLog,
                new HelperClient.Callback() {
                    @Override
                    public void onRoute(String routeLabel, String routeHost) {
                        transferRoute = routeLabel;
                        appendLog("文件/主机通道路线：" + routeLabel + " " + routeHost);
                        runOnUiThread(() -> updateTransferText(-1, -1, -1, -1));
                    }
                });
    }

    private void showFileDialog() {
        if (helperTokenOrToast() == null) return;
        new AlertDialog.Builder(this)
                .setTitle("文件传输")
                .setMessage("与「" + detailName + "」传输文件，优先使用局域网直连。")
                .setItems(new String[]{"发送文件至计算机", "从计算机接收文件"}, (d, which) -> {
                    if (which == 0) {
                        pendingFileIp = detailIp;
                        pendingFileName = detailName;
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
        String token = helperTokenOrToast();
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
            Toast.makeText(this, "计算机端暂无可接收文件", Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[files.size()];
        for (int i = 0; i < files.size(); i++) {
            labels[i] = files.get(i).name + "（" + formatBytes(files.get(i).size) + "）";
        }
        new AlertDialog.Builder(this)
                .setTitle("点击文件即可接收至手机")
                .setItems(labels, (d, which) -> {
                    String token = helperTokenOrToast();
                    if (token == null) return;
                    String name = files.get(which).name;
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = getFilesDir();
                    String safe = new File(name).getName(); // 防路径穿越
                    File dest = new File(dir, safe);
                    appendLog("接收文件 " + safe + " -> " + dest.getAbsolutePath());
                    HelperClient helper = newDetailHelper(host, token);
                    showTransferProgress("正在接收 " + safe);
                    helper.downloadFile(name, dest,
                            (done, total, percent, bps) ->
                                    runOnUiThread(() -> updateTransferText(
                                            done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override
                                public void onSuccess(String message) {
                                    helper.close();
                                    finishTransfer(true, message);
                                }

                                @Override
                                public void onError(String message) {
                                    helper.close();
                                    finishTransfer(false, message);
                                }
                            });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        String token = helperTokenOrToast();
        if (token == null) return;
        Uri uri = data.getData();
        String host = pendingFileIp.isEmpty() ? detailIp : pendingFileIp;
        Thread t = new Thread(() -> {
            InputStream in = null;
            try {
                String name = queryDisplayName(uri);
                long size = querySize(uri);
                if (size < 0) {
                    runOnUiThread(() -> Toast.makeText(this,
                            "无法获取该文件大小，无法发送，请更换文件后重试",
                            Toast.LENGTH_LONG).show());
                    return;
                }
                appendLog("发送文件 " + name + "（" + size + " 字节）到电脑 " + host);
                in = getContentResolver().openInputStream(uri);
                if (in == null) throw new IllegalStateException("无法打开该文件");
                final InputStream stream = in;
                HelperClient helper = newDetailHelper(host, token);
                runOnUiThread(() -> showTransferProgress("正在发送 " + name));
                // 流式发送，不整文件读进内存；流在回调里关闭
                helper.sendStream(name, size, stream,
                        (done, total, percent, bps) ->
                                runOnUiThread(() -> updateTransferText(
                                        done, total, percent, bps)),
                        new HelperClient.SimpleCallback() {
                            @Override
                            public void onSuccess(String message) {
                                closeQuietly(stream);
                                helper.close();
                                finishTransfer(true, message);
                            }

                            @Override
                            public void onError(String message) {
                                closeQuietly(stream);
                                helper.close();
                                finishTransfer(false, message);
                            }
                        });
            } catch (Exception e) {
                closeQuietly(in);
                appendLog("发送文件失败: " + e.getMessage());
                finishTransfer(false, "发送失败：" + e.getMessage());
            }
        }, "file-send");
        t.setDaemon(true);
        t.start();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) return c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return "miracle-file-" + System.currentTimeMillis();
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (Exception ignored) {
        }
    }

    // 传输进度弹窗：连接路线 + 百分比 + 已传/总量 + 速度 + 预计剩余
    private void showTransferProgress(String title) {
        dismissTransfer();
        transferRoute = "";
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);
        transferText = text("正在连接电脑…", 15, TEXT, false);
        box.addView(transferText);
        transferBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        transferBar.setMax(100);
        transferBar.setProgress(0);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(10);
        box.addView(transferBar, lp);
        transferDialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("后台继续", (d, w) -> dismissTransfer())
                .setCancelable(true)
                .show();
    }

    /** done<0 表示只刷新路线行（onRoute 回调）。 */
    private void updateTransferText(long done, long total, int percent, long bps) {
        if (transferDialog == null || !transferDialog.isShowing()
                || transferText == null) return;
        String route = transferRoute.isEmpty()
                ? "正在连接电脑…"
                : ("局域网直连".equals(transferRoute)
                        ? "🏠 局域网直连（同一 WiFi）" : "🌐 远程连接");
        if (done < 0) {
            transferText.setText(route);
            return;
        }
        if (transferBar != null) transferBar.setProgress(Math.max(0, percent));
        String eta = "";
        if (bps > 0 && total > done) {
            long sec = (total - done) / bps;
            eta = " · 还需约 " + (sec >= 60
                    ? (sec / 60) + " 分 " + (sec % 60) + " 秒" : sec + " 秒");
        }
        transferText.setText(route + "\n" + percent + "% · "
                + formatBytes(done) + " / " + formatBytes(total)
                + " · " + formatSpeed(bps) + eta);
    }

    private void finishTransfer(boolean ok, String message) {
        appendLog("文件传输" + (ok ? "完成 " : "失败 ") + message
                + (transferRoute.isEmpty() ? "" : "（" + transferRoute + "）"));
        runOnUiThread(() -> {
            dismissTransfer();
            Toast.makeText(this, (ok ? "" : "失败：") + message,
                    Toast.LENGTH_LONG).show();
        });
    }

    private void dismissTransfer() {
        if (transferDialog != null) {
            try {
                transferDialog.dismiss();
            } catch (Exception ignored) {
            }
            transferDialog = null;
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    private static String formatSpeed(long bps) {
        if (bps <= 0) return "测速中…";
        if (bps < 1024 * 1024) {
            return String.format(Locale.US, "%.0f KB/s", bps / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB/s", bps / 1048576.0);
    }

    /** 重启/关机：二次确认后 HelperClient.power 下达。 */
    private void confirmPower(String action, String label) {
        String token = helperTokenOrToast();
        if (token == null) return;
        String host = detailIp;
        new AlertDialog.Builder(this)
                .setTitle("远程" + label)
                .setMessage("确定要对「" + detailName + "」执行" + label + "操作吗？")
                .setPositiveButton("继续", (d, w) -> new AlertDialog.Builder(this)
                        .setTitle("再次确认")
                        .setMessage("执行后计算机将立即" + (label.startsWith("关闭") ? "关机" : "重启") + "，未保存的数据将会丢失。"
                                + "确定要执行吗？")
                        .setPositiveButton("确认" + label, (d2, w2) -> {
                            HelperClient helper = newDetailHelper(host, token);
                            helper.power(action, new HelperClient.SimpleCallback() {
                                @Override
                                public void onSuccess(String message) {
                                    helper.close();
                                    appendLog("远程" + label + "已下达：" + message);
                                    runOnUiThread(() -> Toast.makeText(
                                            MainActivity.this, message,
                                            Toast.LENGTH_LONG).show());
                                }

                                @Override
                                public void onError(String message) {
                                    helper.close();
                                    appendLog("远程" + label + "失败：" + message);
                                    runOnUiThread(() -> Toast.makeText(
                                            MainActivity.this,
                                            label + "失败：" + message,
                                            Toast.LENGTH_LONG).show());
                                }
                            });
                            Toast.makeText(this, "正在发送" + label + "指令…",
                                    Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("取消", null)
                        .show())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 远程开机：Wake-on-LAN 魔术包 UDP 广播。MAC 从 route/mac_<ip> 读，
     *  没记录就诚实提示先连一次（不编造）。 */
    private void wakeOnLan() {
        String mac = sp("route").getString("mac_" + detailIp, "").trim();
        byte[] macBytes = parseMac(mac);
        if (macBytes == null) {
            new AlertDialog.Builder(this)
                    .setTitle("远程开机")
                    .setMessage("尚未记录该设备的 MAC 地址，请先连接一次")
                    .setPositiveButton("确定", null)
                    .show();
            return;
        }
        String ip = detailIp;
        Thread t = new Thread(() -> {
            try {
                byte[] packet = new byte[6 + 16 * 6];
                for (int i = 0; i < 6; i++) packet[i] = (byte) 0xFF;
                for (int i = 0; i < 16; i++) {
                    System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6);
                }
                try (DatagramSocket socket = new DatagramSocket(null)) {
                    LanNetwork.bindLan(socket);
                    socket.bind(new InetSocketAddress(0));
                    socket.setBroadcast(true);
                    // 全网广播 + 本网段广播各发一份，提高到达率
                    socket.send(new DatagramPacket(packet, packet.length,
                            InetAddress.getByName("255.255.255.255"), 9));
                    String subnet = subnetBroadcast(ip);
                    if (subnet != null) {
                        socket.send(new DatagramPacket(packet, packet.length,
                                InetAddress.getByName(subnet), 9));
                    }
                }
                appendLog("已发送远程开机魔术包 MAC=" + mac + " ip=" + ip);
                runOnUiThread(() -> Toast.makeText(this,
                        "远程开机信号已发送（计算机需启用网络唤醒，请等待数十秒后重新搜索设备）",
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                appendLog("远程开机发送失败: " + e.getMessage());
                runOnUiThread(() -> Toast.makeText(this,
                        "远程开机发送失败：" + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }, "wol");
        t.setDaemon(true);
        t.start();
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
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private static String subnetBroadcast(String ip) {
        String[] parts = ip == null ? new String[0] : ip.split("\\.");
        if (parts.length != 4) return null;
        try {
            for (String p : parts) {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return parts[0] + "." + parts[1] + "." + parts[2] + ".255";
    }

    // ---------- 生命周期 / 返回键 ----------

    @Override
    protected void onPause() {
        super.onPause();
        scanGeneration++; // 作废本代扫描回调，防停扫描的 onDone 误判没发现/自动切远程
        scanning = false;
        stopScanners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从串流页回来：重新扫描，方便一键重连（启动模式关了自动找则不自动扫）
        if (streamedOnce && !busy) {
            streamedOnce = false;
            suppressAutoRemoteOnce = true; // 刚手动退出，别又自动连回去
            if (sp("stream").getBoolean("autoScan", true)) {
                setStatus("串流已断开，正在重新搜索设备…", true);
                startScan();
            } else {
                setStatus("串流已断开，点击「重新搜索」可再次查找设备", false);
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (detailPanel != null && detailPanel.getVisibility() == View.VISIBLE) {
            showTab(0); // 详情页返回键回设备列表
            return;
        }
        if (currentTab != 0) {
            showTab(0);
            return;
        }
        super.onBackPressed();
    }

    // ---------- 扫描 ----------

    private void stopScanners() {
        if (scanner != null && scanner.isRunning()) scanner.stop();
        if (gsScanner != null && gsScanner.isRunning()) gsScanner.stop();
    }

    private void startScan() {
        if (busy) return;
        final int gen = ++scanGeneration; // 先换代，旧扫描停掉触发的回调会被忽略
        stopScanners();
        seenIps.clear();
        hostList.removeAllViews();
        emptyView.setVisibility(View.GONE);
        scanning = true;
        pendingScans = 2; // 自研 + 星核，两个都结束才判定没发现/自动切远程
        scanFoundTotal = 0;
        scanCancelledAny = false;
        setStatus("正在搜索局域网设备…", true);
        scanner = new HostScanner(this, this::appendLog, new HostScanner.Callback() {
            @Override
            public void onFound(String ip, String hostname, String source) {
                runOnUiThread(() -> {
                    if (gen == scanGeneration) addHostCard(ip, hostname, false);
                });
            }

            @Override
            public void onDone(int foundCount, boolean cancelled) {
                onScanDone(gen, foundCount, cancelled);
            }
        });
        gsScanner = new GsHostScanner(this, this::appendLog, new GsHostScanner.Callback() {
            @Override
            public void onFound(String ip, String hostname, String source) {
                runOnUiThread(() -> {
                    if (gen == scanGeneration) addHostCard(ip, hostname, true);
                });
            }

            @Override
            public void onDone(int foundCount, boolean cancelled) {
                onScanDone(gen, foundCount, cancelled);
            }
        });
        scanner.start();
        gsScanner.start();
    }

    /** 两个扫描器 onDone 合并计数：都结束才判定结果（远程只走自研，保持原逻辑）。 */
    private void onScanDone(int gen, int foundCount, boolean cancelled) {
        runOnUiThread(() -> {
            if (gen != scanGeneration) return; // 旧代扫描（已被新扫描/连接/切后台作废）
            scanFoundTotal += foundCount;
            if (cancelled) scanCancelledAny = true;
            if (--pendingScans > 0) {
                if (scanFoundTotal > 0 && !busy) {
                    setStatus("已发现设备，点击卡片查看详情", true);
                }
                return;
            }
            scanning = false;
            if (busy) return;
            if (scanFoundTotal > 0) {
                setStatus("已发现 " + scanFoundTotal + " 台设备，点击卡片查看详情", false);
            } else if (!scanCancelledAny) {
                // 局域网扫不到：填过远程主机且开了自动切换，就直接切远程连接（自研）
                String remoteHost = sp("remote").getString("host", "").trim();
                boolean auto = sp("remote").getBoolean("auto", true);
                if (auto && !remoteHost.isEmpty() && !suppressAutoRemoteOnce) {
                    setStatus("局域网未发现设备，正在自动切换至远程连接…", true);
                    appendLog("局域网未发现主机，自动切远程 " + remoteHost);
                    sp("stream").edit().putBoolean("viewOnly", false).apply();
                    connect(remoteHost, "远程电脑", true,
                            sp("helper").getString("token", ""));
                } else {
                    emptyView.setVisibility(View.VISIBLE);
                    setStatus("未发现设备", false);
                }
            }
            suppressAutoRemoteOnce = false;
        });
    }

    private void addHostCard(String ip, String hostname, boolean gs) {
        // 去重键 = ip+类型：同一台电脑自研/星核两张卡都显示
        if (!seenIps.add(ip + "|" + (gs ? "gs" : "miracle"))) return;
        String name = hostname == null || hostname.trim().isEmpty()
                ? "电脑" : hostname.trim();
        LinearLayout card = card();
        card.setClickable(true);
        // 点卡片进设备详情（不直接连）；长按自研卡改配对码
        card.setOnClickListener(v -> showDetail(ip, name, gs));
        if (!gs) {
            card.setOnLongClickListener(v -> {
                sp("stream").edit().putBoolean("viewOnly", false).apply();
                showPairCodeDialog(ip, name, false);
                return true;
            });
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = text("🖥", 28, TEXT, false);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setColor(gs ? Color.rgb(219, 234, 254) : Color.rgb(209, 250, 229));
        iconBg.setCornerRadius(dp(16));
        icon.setBackground(iconBg);
        row.addView(icon, new LinearLayout.LayoutParams(dp(60), dp(60)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(14), 0, dp(10), 0);
        texts.addView(text(name, 20, TEXT, true));
        texts.addView(text("● 在线 · " + (gs ? "星核" : "奇迹串流") + " · " + ip,
                14, TEAL, false));
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 「连接」按钮直接进桌面（与点卡片进详情区分）
        Button go = new Button(this);
        go.setText("连接");
        go.setTextSize(16);
        go.setTextColor(Color.WHITE);
        go.setTypeface(Typeface.DEFAULT_BOLD);
        go.setAllCaps(false);
        GradientDrawable goBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{BLUE, TEAL});
        goBg.setCornerRadius(dp(999));
        go.setBackground(goBg);
        go.setPadding(dp(20), dp(10), dp(20), dp(10));
        go.setOnClickListener(v -> {
            sp("stream").edit().putBoolean("viewOnly", false).apply();
            if (gs) {
                connectGs(ip, name);
            } else {
                connect(ip, name, false, savedPairCode(ip));
            }
        });
        row.addView(go);
        card.addView(row);
        hostList.addView(card, withBottom(matchWrap(), 12));
        if (!busy) setStatus("已发现设备，点击卡片查看详情", scanning);
    }

    // ---------- 配对码 / 远程设置 ----------

    private String savedPairCode(String host) {
        return sp("pair").getString(host, "");
    }

    private void saveRemote(String host, String code) {
        sp("remote").edit().putString("host", host).apply();
        if (!code.isEmpty()) {
            sp("helper").edit().putString("token", code).apply();
            sp("pair").edit().putString(host, code).apply();
        }
    }

    private String autoRemoteLabel() {
        boolean on = sp("remote").getBoolean("auto", true);
        return "局域网未发现时自动连接：" + (on ? "开" : "关");
    }

    /** 首次连接/长按卡片：输入电脑主机程序上显示的配对码。 */
    private void showPairCodeDialog(String host, String name, boolean remote) {
        showPairCodeDialog(host, name, remote, null);
    }

    /** reason 非空 = 旧口令已被主机拒绝后的重新配对：不预填失效口令。 */
    private void showPairCodeDialog(String host, String name, boolean remote,
                                    String reason) {
        EditText input = new EditText(this);
        input.setHint("6 位连接码");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (reason == null) input.setText(savedPairCode(host));
        new AlertDialog.Builder(this)
                .setTitle(reason == null ? "输入连接码" : "重新配对")
                .setMessage(reason != null ? reason
                        : "连接码在计算机端任务栏托盘图标的右键菜单里，输入后即可连接「"
                        + name + "」，后续连接该设备无需再次输入。")
                .setView(input)
                .setPositiveButton("连接", (d, w) -> {
                    String code = input.getText().toString().trim();
                    if (code.isEmpty()) {
                        Toast.makeText(this, "请输入配对码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    connect(host, name, remote, code);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPortDialog() {
        String msg = "在路由器中配置端口转发，转发至计算机的内网 IP（如 192.168.1.31）：\n\n"
                + "• TCP " + PORT_CONTROL_TCP + "（控制通道：配对、键鼠与手柄输入、文件传输、剪贴板、电源管理）\n"
                + "• UDP " + PORT_VIDEO_UDP + "（视频画面）\n"
                + "• UDP " + PORT_AUDIO_UDP + "（声音）\n\n"
                + "共需转发以上三条规则。局域网发现使用 UDP " + PORT_DISCOVERY_UDP
                + " 广播，仅在局域网内使用，无需配置路由器转发。\n\n"
                + "其他说明：\n"
                + "1. 建议在路由器中为计算机内网 IP 设置 DHCP 静态绑定，避免转发规则失效。\n"
                + "2. 宽带需具备公网 IP；如无公网 IP，即使配置 DDNS 也无法连接，请先向运营商申请。"
                + "地址可填写 DDNS 域名，公网 IP 变化时将自动更新解析。\n\n"
                + "5G 连接时建议先降低一档画质，连接稳定后再逐步提高。";
        new AlertDialog.Builder(this)
                .setTitle("路由器端口说明")
                .setMessage(msg)
                .setPositiveButton("确定", null)
                .show();
    }

    // ---------- 一键连接：查主机 →（需要时）配对码鉴权 → 启动会话 ----------
    // Probe 为自研协议垫片：pair(String) 用计算机端显示的配对码鉴权并保存主机
    // 下发的持久口令；hasStoredServerCert() = 本地已存该主机口令，可免码直连。

    private void connect(String ip, String name, boolean remote, String pairCode) {
        if (busy) {
            Toast.makeText(this, "正在连接，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        String code = pairCode == null ? "" : pairCode.trim();
        if (code.isEmpty()) {
            // 没存过配对码：先让用户填计算机上显示的码，填完再连
            showPairCodeDialog(ip, name, remote);
            return;
        }
        scanGeneration++; // 作废扫描回调，防停扫描的 onDone 干扰连接状态
        scanning = false;
        stopScanners();
        sp("probe").edit().putString("ip", ip).apply();
        if (!remote) {
            // 记住局域网地址：文件传输同一 WiFi 时优先走它直连高速
            sp("route").edit().putString("lanHost", ip).apply();
        }
        busy = true;
        setStatus("正在连接 " + name + (remote ? "（远程）" : "") + "…", true);
        executor.execute(() -> {
            try {
                if (probe == null) throw new IllegalStateException("尚未就绪，请稍后重试");
                probe.host = ip;
                appendLog("=== 一键连接 " + name + " @ " + ip
                        + (remote ? "（远程直连）" : "（局域网）") + " ===");
                probe.serverInfo();

                boolean paired = false;
                if (probe.hasStoredServerCert() && code.equals(probe.credential())) {
                    // 已配对过：拉列表失败是网络/主机忙问题，绝不误判未配对重走配对码。
                    setStatus("已配对，正在准备画面…", true);
                    try {
                        probe.appList();
                    } catch (Probe.AuthRejectedException e) {
                        throw e; // 主机明确拒绝旧口令：走重新配对，不误报网络问题
                    } catch (Exception e) {
                        throw new IllegalStateException("已配对，但主机无响应（可能为主机繁忙或网络异常，请稍后重试，无需重新配对）："
                                + e.getMessage(), e);
                    }
                    paired = true;
                    appendLog("已配对（本地已保存主机凭据），跳过配对码验证");
                } else {
                    appendLog("本地无主机凭据，尚未配对，将进行配对码验证");
                }

                if (!paired) {
                    setStatus("正在使用配对码与计算机进行身份验证…", true);
                    probe.pair(code);
                    setStatus("配对成功", true);
                    probe.appList();
                }

                // 有效口令以 Probe 保存的持久口令为准：6 位配对码用过即轮换，
                // 存旧码会导致串流/文件通道下次鉴权失败。文件/剪贴板/麦克风/
                // 关机通道与串流共用同一口令。
                String effectiveCode = probe.credential().isEmpty()
                        ? code : probe.credential();
                sp("pair").edit().putString(ip, effectiveCode).apply();
                sp("helper").edit().putString("token", effectiveCode).apply();
                if (remote) saveRemote(ip, effectiveCode);

                if (probe.apps.isEmpty()) {
                    throw new IllegalStateException("主机程序无可启动的串流画面");
                }
                Probe.App target = probe.apps.get(0);
                for (Probe.App app : probe.apps) {
                    if (app.title != null
                            && app.title.toLowerCase(Locale.US).contains("desktop")) {
                        target = app;
                        break;
                    }
                }
                setStatus("正在启动「" + target.title + "」…", true);
                Probe.SessionParams params = probe.launch(target.id, chosenFps());
                appendLog("=== 会话已启动，打开串流页 ===");
                setStatus("会话已启动，正在打开画面…", true);
                streamedOnce = true;
                final String appTitle = target.title;
                runOnUiThread(() -> {
                    Intent intent = new Intent(this, StreamActivity.class);
                    intent.putExtra(StreamActivity.EXTRA_HOST, params.host);
                    // 自研协议：sessionUrl = miracle://host:port?code=持久口令，
                    // EXTRA_PAIRING_CODE 同样传持久口令（配对码用过即轮换）
                    String sessionUrl = params.sessionUrl;
                    if (sessionUrl == null || sessionUrl.isEmpty()
                            || (sessionUrl.contains("://")
                            && !sessionUrl.startsWith("miracle://"))) {
                        sessionUrl = effectiveCode;
                    }
                    intent.putExtra(StreamActivity.EXTRA_SESSION_URL, sessionUrl);
                    intent.putExtra(StreamActivity.EXTRA_PAIRING_CODE, effectiveCode);
                    intent.putExtra(StreamActivity.EXTRA_RIKEY_HEX,
                            params.riKey == null ? "" : Probe.hex(params.riKey));
                    intent.putExtra(StreamActivity.EXTRA_APP_TITLE, appTitle);
                    intent.putExtra(StreamActivity.EXTRA_FPS, chosenFps());
                    intent.putExtra(StreamActivity.EXTRA_BITRATE, chosenBitrateKbps());
                    intent.putExtra(StreamActivity.EXTRA_REMOTE, remote);
                    intent.putExtra(StreamActivity.EXTRA_MODE, "miracle");
                    startActivity(intent);
                });
            } catch (Probe.AuthRejectedException e) {
                appendLog("!!! 连接失败: " + e.getMessage());
                if (e.locked()) {
                    setStatus("连接码错误次数过多，请 60 秒后再试", false);
                } else {
                    // 旧口令失效/连接码错误：清掉失效凭据，自动弹重新配对，
                    // 不拿失效口令反复重试（会把 IP 锁 60 秒）。
                    if (probe != null) probe.clearCredential();
                    sp("pair").edit().remove(ip).apply();
                    if (code.equals(sp("helper").getString("token", ""))) {
                        sp("helper").edit().remove("token").apply();
                    }
                    setStatus("配对已失效，请重新输入连接码", false);
                    runOnUiThread(() -> showPairCodeDialog(ip, name, remote,
                            "已保存的配对口令已被计算机拒绝（可能计算机端更换或重装了主机程序）。\n\n"
                            + "请右键计算机任务栏托盘里的奇迹串流图标，"
                            + "把菜单里显示的 6 位连接码填进来重新配对。"));
                }
            } catch (Exception e) {
                appendLog("!!! 连接失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    appendLog("    原因: " + cause);
                    cause = cause.getCause();
                }
                setStatus("连接失败：检查配对码/主机程序/端口，去「我的」页复制诊断日志",
                        false);
            } finally {
                busy = false;
            }
        });
    }

    // ---------- 星核一键连接：查主机 →（未配对时）PIN 配对 → 启动会话 ----------

    private void showPin(String pin) {
        runOnUiThread(() -> {
            pinView.setText(pin);
            pinPanel.setVisibility(View.VISIBLE);
        });
    }

    private void hidePin() {
        runOnUiThread(() -> pinPanel.setVisibility(View.GONE));
    }

    private void connectGs(String ip, String name) {
        if (busy) {
            Toast.makeText(this, "正在连接，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        scanGeneration++; // 作废扫描回调，防停扫描的 onDone 干扰连接状态
        scanning = false;
        stopScanners();
        sp("probe").edit().putString("ip", ip).apply();
        busy = true;
        setStatus("正在连接星核 " + name + "…", true);
        executor.execute(() -> {
            try {
                if (gsProbe == null) gsProbe = new GsProbe(getFilesDir(), this::appendLog);
                gsProbe.host = ip;
                appendLog("=== 星核一键连接 " + name + " @ " + ip + " ===");
                gsProbe.serverInfo();

                if (gsProbe.hasStoredServerCert()) {
                    // 已配对过：拉列表失败是网络/主机忙问题，绝不误判未配对重走 PIN。
                    setStatus("已配对星核，正在准备画面…", true);
                    try {
                        gsProbe.appList();
                    } catch (Exception e) {
                        throw new IllegalStateException("已配对星核，但主机无响应（可能为主机繁忙或网络异常，请稍后重试，无需重新配对）："
                                + e.getMessage(), e);
                    }
                    appendLog("已配对星核（本地有证书），跳过 PIN");
                } else {
                    String pin = String.format(Locale.US, "%04d",
                            new SecureRandom().nextInt(10000));
                    appendLog("星核未配对，生成 PIN 等待计算机端输入");
                    showPin(pin);
                    setStatus("在电脑星核里输入 PIN…", true);
                    gsProbe.pair(pin);
                    hidePin();
                    setStatus("星核配对成功", true);
                    gsProbe.appList();
                }

                if (gsProbe.apps.isEmpty()) {
                    throw new IllegalStateException("星核没有可启动的画面");
                }
                GsProbe.App target = gsProbe.apps.get(0);
                for (GsProbe.App app : gsProbe.apps) {
                    if (app.title != null
                            && app.title.toLowerCase(Locale.US).contains("desktop")) {
                        target = app;
                        break;
                    }
                }
                setStatus("正在启动「" + target.title + "」…", true);
                GsProbe.SessionParams params = gsProbe.launch(target.id, chosenFps(),
                        sp("stream").getInt("width", 2340),
                        sp("stream").getInt("height", 1080));
                appendLog("=== 星核会话已启动，打开串流页 ===");
                setStatus("会话已启动，正在打开画面…", true);
                streamedOnce = true;
                final String appTitle = target.title;
                runOnUiThread(() -> {
                    Intent intent = new Intent(this, StreamActivity.class);
                    intent.putExtra(StreamActivity.EXTRA_HOST, params.host);
                    intent.putExtra(StreamActivity.EXTRA_SESSION_URL, params.sessionUrl);
                    intent.putExtra(StreamActivity.EXTRA_RIKEY_HEX,
                            GsProbe.hex(params.riKey));
                    intent.putExtra(StreamActivity.EXTRA_APP_TITLE, appTitle);
                    intent.putExtra(StreamActivity.EXTRA_FPS, chosenFps());
                    intent.putExtra(StreamActivity.EXTRA_BITRATE, chosenBitrateKbps());
                    intent.putExtra(StreamActivity.EXTRA_REMOTE, false);
                    intent.putExtra(StreamActivity.EXTRA_MODE, "gs");
                    startActivity(intent);
                });
            } catch (Exception e) {
                hidePin();
                appendLog("!!! 星核连接失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    appendLog("    原因: " + cause);
                    cause = cause.getCause();
                }
                String reason = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
                if (reason.length() > 90) reason = reason.substring(0, 90) + "…";
                setStatus("星核连接失败：" + reason
                        + "。请确认星核在计算机上运行、手机与计算机同一 WiFi，详情见诊断日志",
                        false);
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
                appendLog("断开失败: " + e.getMessage());
                setStatus("断开失败，看诊断日志", false);
            } finally {
                busy = false;
            }
        });
    }

    // ---------- 小工具 ----------

    private void setStatus(String text, boolean spinning) {
        runOnUiThread(() -> {
            statusView.setText(text);
            spinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        });
    }

    private int chosenFps() {
        return sp("stream").getInt("fps", 60);
    }

    private int chosenBitrateKbps() {
        int br = sp("stream").getInt("bitrate", 14000);
        return br == 0 ? 20000 : br; // 自动=给足上限，主机按画面内容自适应
    }

    private void appendLog(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            if (logView == null) return;
            logView.append("[" + time + "] " + line + "\n");
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), CARD_LINE);
        card.setBackground(bg);
        card.setElevation(dp(2));
        return card;
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 15, SUB, true);
        t.setPadding(dp(4), dp(6), 0, 0);
        return t;
    }

    private void styleInput(EditText input) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(248, 250, 252));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), CARD_LINE);
        input.setBackground(bg);
        input.setPadding(dp(16), dp(14), dp(16), dp(14));
        input.setTextSize(16);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button bigButton(String s, boolean primary,
                             View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(17);
        b.setTextColor(primary ? Color.WHITE : TEXT);
        if (primary) b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        GradientDrawable bg = primary
                ? new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        new int[]{BLUE, TEAL})
                : new GradientDrawable();
        if (!primary) bg.setColor(CARD);
        bg.setCornerRadius(dp(16));
        if (!primary) bg.setStroke(dp(1), CARD_LINE);
        b.setBackground(bg);
        b.setElevation(dp(2));
        b.setPadding(dp(16), dp(15), dp(16), dp(15));
        b.setOnClickListener(listener);
        return b;
    }

    private Button smallButton(String s, View.OnClickListener listener) {
        Button b = bigButton(s, false, listener);
        b.setTextSize(14);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams withBottom(LinearLayout.LayoutParams lp,
                                                 int bottomDp) {
        lp.bottomMargin = dp(bottomDp);
        return lp;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
