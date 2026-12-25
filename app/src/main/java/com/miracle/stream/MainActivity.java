package com.miracle.stream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 傻瓜式界面：打开自动发现 → 点电脑卡片 → 输配对码（首次）→ 启动串流。日志收进高级区。
 * 双模式：自研主机（奇迹串流主机程序）与星核（Gs* 栈）同时扫描、各自出卡片，
 * 同一台电脑两张卡都显示；远程/手动 IP 默认自研，高级区另有星核手动连接。
 *
 * 两端自研协议端口（与 Protocol.java 对齐，改端口必须两端同步）：
 *   控制 TCP 47990：配对鉴权/输入/文件/剪贴板/麦克风/关机（与电脑小助手共用）。
 *   视频 UDP 47991、音频 UDP 47992：电脑→手机，手机先 ping 电脑据源地址回送。
 *   发现 UDP 47995：手机广播 MIRACLE_DISCOVER、主机单播回复 JSON（名称+IP），
 *                   与 host/discovery.go 对齐；仅局域网，路由器不用转发。实现收在
 *                   HostScanner 内部，本界面只收 Callback 结果。
 * 5G/外网直连时路由器转发 TCP 47990 + UDP 47991 + UDP 47992 到电脑内网 IP。
 */
public class MainActivity extends Activity {
    static final int PORT_DISCOVERY_UDP = 47995; // 与 host/discovery.go 对齐
    static final int PORT_CONTROL_TCP = 47990;
    static final int PORT_VIDEO_UDP = 47991;
    static final int PORT_AUDIO_UDP = 47992;
    private static final int BG = Color.rgb(10, 14, 20);
    private static final int CARD = Color.rgb(24, 31, 43);
    private static final int CARD_LINE = Color.rgb(48, 61, 82);
    private static final int TEXT = Color.rgb(243, 246, 250);
    private static final int SUB = Color.rgb(154, 168, 188);
    private static final int ACCENT = Color.rgb(52, 211, 153);
    private static final int ACCENT_DARK = Color.rgb(16, 140, 96);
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

    private TextView statusView;
    private ProgressBar spinner;
    private LinearLayout pinPanel;
    private TextView pinView;
    private LinearLayout hostList;
    private TextView emptyView;
    private Button rescanButton;
    private LinearLayout advancedPanel;
    private EditText remoteHostInput;
    private EditText remoteCodeInput;
    private Button autoRemoteButton;
    private EditText ipInput;
    private TextView logView;
    private LinearLayout mainPanel;
    private LinearLayout settingsPanel;
    private final java.util.List<Button> presetButtons = new java.util.ArrayList<>();
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView page = new ScrollView(this);
        GradientDrawable pageBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(13, 22, 36), BG, Color.rgb(8, 18, 16)});
        page.setBackground(pageBg);
        page.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(30), dp(20), dp(30));
        page.addView(root, matchWrap());

        // 主页极简：标题 + 状态 + 电脑大卡片 + 重新扫描/设置，其余全收二级页
        mainPanel = new LinearLayout(this);
        mainPanel.setOrientation(LinearLayout.VERTICAL);
        root.addView(mainPanel, matchWrap());
        settingsPanel = new LinearLayout(this);
        settingsPanel.setOrientation(LinearLayout.VERTICAL);
        settingsPanel.setVisibility(View.GONE);
        root.addView(settingsPanel, matchWrap());

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView logo = text("▶", 24, Color.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.rgb(45, 212, 191), ACCENT_DARK});
        logoBg.setCornerRadius(dp(18));
        logo.setBackground(logoBg);
        header.addView(logo, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout headerTexts = new LinearLayout(this);
        headerTexts.setOrientation(LinearLayout.VERTICAL);
        headerTexts.setPadding(dp(14), 0, 0, 0);
        headerTexts.addView(text("奇迹串流", 28, TEXT, true));
        headerTexts.addView(text("点一下电脑，就能用手机看和操作它", 14, SUB, false));
        header.addView(headerTexts);
        mainPanel.addView(header, withBottom(matchWrap(), 22));

        // 设置二级页页头
        LinearLayout setHeader = new LinearLayout(this);
        setHeader.setOrientation(LinearLayout.HORIZONTAL);
        setHeader.setGravity(Gravity.CENTER_VERTICAL);
        Button backButton = smallButton("‹ 返回", v -> showSettings(false));
        backButton.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setHeader.addView(backButton);
        TextView setTitle = text("  设置", 24, TEXT, true);
        setHeader.addView(setTitle);
        settingsPanel.addView(setHeader, withBottom(matchWrap(), 18));

        LinearLayout statusCard = card();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        spinner = new ProgressBar(this);
        statusRow.addView(spinner, new LinearLayout.LayoutParams(dp(26), dp(26)));
        statusView = text("正在准备…", 17, TEXT, true);
        statusView.setPadding(dp(12), 0, 0, 0);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(statusRow);
        mainPanel.addView(statusCard, withBottom(matchWrap(), 16));

        // 星核配对 PIN 面板：未配对连星核时大字显示，电脑端输入后自动继续
        pinPanel = card();
        pinPanel.setVisibility(View.GONE);
        TextView pinTitle = text("在电脑星核里输入这个 PIN", 17, TEXT, true);
        pinTitle.setGravity(Gravity.CENTER);
        pinPanel.addView(pinTitle);
        pinView = text("", 48, ACCENT, true);
        pinView.setGravity(Gravity.CENTER);
        pinView.setPadding(0, dp(6), 0, dp(2));
        pinPanel.addView(pinView);
        TextView pinHint = text("输完点电脑上的确认，手机这边会自动继续连接", 13, SUB, false);
        pinHint.setGravity(Gravity.CENTER);
        pinPanel.addView(pinHint);
        mainPanel.addView(pinPanel, withBottom(matchWrap(), 16));

        hostList = new LinearLayout(this);
        hostList.setOrientation(LinearLayout.VERTICAL);
        mainPanel.addView(hostList);

        emptyView = text("还没找到电脑\n确认电脑开着、串流程序开着，手机和电脑连同一个 WiFi", 15, SUB, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(8), dp(18), dp(8), dp(18));
        emptyView.setVisibility(View.GONE);
        mainPanel.addView(emptyView);

        // 5G/外网直连卡：域名或公网 IP + 配对码，记住；局域网扫不到自动切这里
        LinearLayout remoteCard = card();
        remoteCard.addView(text("🌐 5G / 在外面连接", 18, TEXT, true));
        TextView remoteHint = text("不在家时用手机流量连家里电脑，填家里电脑的地址和配对码", 13, SUB, false);
        remoteHint.setPadding(0, dp(4), 0, dp(8));
        remoteCard.addView(remoteHint);
        remoteHostInput = new EditText(this);
        remoteHostInput.setHint("家里电脑的地址（域名或公网 IP）");
        remoteHostInput.setHintTextColor(SUB);
        remoteHostInput.setTextColor(TEXT);
        remoteHostInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        remoteHostInput.setText(getSharedPreferences("remote", MODE_PRIVATE)
                .getString("host", ""));
        styleInput(remoteHostInput);
        remoteCard.addView(remoteHostInput, withBottom(matchWrap(), 10));
        remoteCodeInput = new EditText(this);
        remoteCodeInput.setHint("配对码（电脑上显示的那串）");
        remoteCodeInput.setHintTextColor(SUB);
        remoteCodeInput.setTextColor(TEXT);
        remoteCodeInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        remoteCodeInput.setText(getSharedPreferences("helper", MODE_PRIVATE)
                .getString("token", ""));
        styleInput(remoteCodeInput);
        remoteCard.addView(remoteCodeInput, withBottom(matchWrap(), 12));
        remoteCard.addView(bigButton("连接家里电脑", true, v -> {
            String host = remoteHostInput.getText().toString().trim();
            String code = remoteCodeInput.getText().toString().trim();
            if (host.isEmpty()) {
                Toast.makeText(this, "先填域名或公网 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            saveRemote(host, code);
            connect(host, "远程电脑", true, code);
        }), withBottom(matchWrap(), 8));
        LinearLayout remoteRow = new LinearLayout(this);
        remoteRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRemoteButton = smallButton(autoRemoteLabel(), v -> {
            boolean on = !getSharedPreferences("remote", MODE_PRIVATE)
                    .getBoolean("auto", true);
            getSharedPreferences("remote", MODE_PRIVATE).edit()
                    .putBoolean("auto", on).apply();
            autoRemoteButton.setText(autoRemoteLabel());
        });
        remoteRow.addView(autoRemoteButton);
        remoteRow.addView(smallButton("需要先设置路由器，点这里看", v -> showPortDialog()));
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
        settingsPanel.addView(sectionLabel("在外面连家里电脑"), withBottom(matchWrap(), 8));
        settingsPanel.addView(remoteCard, withBottom(matchWrap(), 16));

        settingsPanel.addView(sectionLabel("画面效果（选一个就行）"), withBottom(matchWrap(), 8));
        LinearLayout setRow = new LinearLayout(this);
        setRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] presetDesc = {"省流量 · 不卡", "推荐 · 清楚流畅", "最清楚 · 费流量"};
        for (int i = 0; i < PRESET_NAMES.length; i++) {
            final int idx = i;
            Button pb = bigButton(PRESET_NAMES[i] + "\n" + presetDesc[i], false, v -> {
                getSharedPreferences("stream", MODE_PRIVATE).edit()
                        .putInt("fps", PRESET_FPS[idx])
                        .putInt("bitrate", PRESET_BR[idx]).apply();
                refreshPresetButtons();
                Toast.makeText(this, "已选「" + PRESET_NAMES[idx] + "」", Toast.LENGTH_SHORT).show();
            });
            pb.setTextSize(16);
            presetButtons.add(pb);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) plp.leftMargin = dp(10);
            setRow.addView(pb, plp);
        }
        refreshPresetButtons();
        settingsPanel.addView(setRow, withBottom(matchWrap(), 16));
        rescanButton = bigButton("🔍 重新找电脑", true, v -> { suppressAutoRemoteOnce = false; startScan(); });
        mainPanel.addView(rescanButton, withBottom(matchWrap(), 10));
        mainPanel.addView(bigButton("⚙ 设置", false, v -> showSettings(true)),
                withBottom(matchWrap(), 10));

        Button advancedToggle = bigButton("手动连接 / 问题日志 ▾", false, v -> {
            boolean show = advancedPanel.getVisibility() != View.VISIBLE;
            advancedPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            ((Button) v).setText(show ? "手动连接 / 问题日志 ▴" : "手动连接 / 问题日志 ▾");
        });
        settingsPanel.addView(advancedToggle, withBottom(matchWrap(), 10));

        advancedPanel = card();
        advancedPanel.setVisibility(View.GONE);
        TextView manualHint = text("扫不到时，手动填电脑地址", 14, SUB, false);
        advancedPanel.addView(manualHint);
        ipInput = new EditText(this);
        ipInput.setHint("如 192.168.1.31");
        ipInput.setHintTextColor(SUB);
        ipInput.setTextColor(TEXT);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setText(getSharedPreferences("probe", MODE_PRIVATE).getString("ip", ""));
        styleInput(ipInput);
        advancedPanel.addView(ipInput, withBottom(matchWrap(), 10));
        advancedPanel.addView(bigButton("连接这台电脑（自研主机）", true, v -> {
            String ip = ipInput.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "先填电脑 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            connect(ip, ip, false, savedPairCode(ip));
        }), withBottom(matchWrap(), 8));
        advancedPanel.addView(bigButton("连接星核（手动IP）", false, v -> {
            String ip = ipInput.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "先填电脑 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            connectGs(ip, ip);
        }), withBottom(matchWrap(), 8));
        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        logRow.addView(smallButton("复制日志", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("probe-log", logView.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        }));
        logRow.addView(smallButton("清空日志", v -> logView.setText("")));
        logRow.addView(smallButton("断开连接", v -> cancelSession()));
        advancedPanel.addView(logRow);
        logView = text("", 11, SUB, false);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        advancedPanel.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        settingsPanel.addView(advancedPanel);

        setContentView(page);

        executor.execute(() -> {
            try {
                probe = new Probe(getFilesDir(), this::appendLog);
                appendLog("探针就绪");
            } catch (Exception e) {
                appendLog("初始化失败: " + e);
                setStatus("初始化失败，去设置里看问题日志", false);
            }
        });
        startScan();
    }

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
        // 从串流页回来：重新扫描，方便一键重连
        if (streamedOnce && !busy) {
            streamedOnce = false;
            suppressAutoRemoteOnce = true; // 刚手动退出，别又自动连回去
            setStatus("已断开串流，重新扫描电脑…", true);
            startScan();
        }
    }

    @Override
    public void onBackPressed() {
        if (settingsPanel != null && settingsPanel.getVisibility() == View.VISIBLE) {
            showSettings(false);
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
        setStatus("正在发现局域网里的电脑…", true);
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
                    setStatus("发现电脑，点卡片连接", true);
                }
                return;
            }
            scanning = false;
            if (busy) return;
            if (scanFoundTotal > 0) {
                setStatus("发现 " + scanFoundTotal + " 台电脑，点卡片连接", false);
            } else if (!scanCancelledAny) {
                // 局域网扫不到：填过远程主机且开了自动切换，就直接切远程连接（自研）
                String remoteHost = getSharedPreferences("remote", MODE_PRIVATE)
                        .getString("host", "").trim();
                boolean auto = getSharedPreferences("remote", MODE_PRIVATE)
                        .getBoolean("auto", true);
                if (auto && !remoteHost.isEmpty() && !suppressAutoRemoteOnce) {
                    setStatus("局域网没发现电脑，自动切远程连接…", true);
                    appendLog("局域网未发现主机，自动切远程 " + remoteHost);
                    connect(remoteHost, "远程电脑", true,
                            getSharedPreferences("helper", MODE_PRIVATE)
                                    .getString("token", ""));
                } else {
                    emptyView.setVisibility(View.VISIBLE);
                    setStatus("没发现电脑", false);
                }
            }
            suppressAutoRemoteOnce = false;
        });
    }

    private void addHostCard(String ip, String hostname, boolean gs) {
        // 去重键 = ip+类型：同一台电脑自研/星核两张卡都显示
        if (!seenIps.add(ip + "|" + (gs ? "gs" : "miracle"))) return;
        String name = hostname == null || hostname.trim().isEmpty() ? "电脑" : hostname.trim();
        LinearLayout card = card();
        card.setClickable(true);
        if (gs) {
            card.setOnClickListener(v -> connectGs(ip, name));
        } else {
            card.setOnClickListener(v -> connect(ip, name, false, savedPairCode(ip)));
            card.setOnLongClickListener(v -> {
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
        iconBg.setColor(gs ? Color.rgb(43, 52, 84) : Color.rgb(18, 64, 54));
        iconBg.setCornerRadius(dp(16));
        icon.setBackground(iconBg);
        row.addView(icon, new LinearLayout.LayoutParams(dp(60), dp(60)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(14), 0, dp(10), 0);
        texts.addView(text(name, 20, TEXT, true));
        texts.addView(text("● 在线 · " + (gs ? "星核" : "奇迹串流") + " · " + ip, 14, ACCENT, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView go = text("连接", 16, Color.WHITE, true);
        go.setGravity(Gravity.CENTER);
        GradientDrawable goBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.rgb(45, 212, 191), ACCENT_DARK});
        goBg.setCornerRadius(dp(999));
        go.setBackground(goBg);
        go.setPadding(dp(18), dp(10), dp(18), dp(10));
        row.addView(go);
        card.addView(row);
        hostList.addView(card, withBottom(matchWrap(), 12));
        if (!busy) setStatus("发现电脑，点卡片连接", scanning);
    }

    // ---------- 配对码 / 远程设置 ----------

    private String savedPairCode(String host) {
        return getSharedPreferences("pair", MODE_PRIVATE).getString(host, "");
    }

    private void saveRemote(String host, String code) {
        getSharedPreferences("remote", MODE_PRIVATE).edit().putString("host", host).apply();
        if (!code.isEmpty()) {
            getSharedPreferences("helper", MODE_PRIVATE).edit()
                    .putString("token", code).apply();
            getSharedPreferences("pair", MODE_PRIVATE).edit()
                    .putString(host, code).apply();
        }
    }

    private String autoRemoteLabel() {
        boolean on = getSharedPreferences("remote", MODE_PRIVATE).getBoolean("auto", true);
        return "家里没扫到时自动连：" + (on ? "开" : "关");
    }

    /** 首次连接/长按卡片：输入电脑主机程序上显示的配对码。 */
    private void showPairCodeDialog(String host, String name, boolean remote) {
        EditText input = new EditText(this);
        input.setHint("配对码/口令");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setText(savedPairCode(host));
        new AlertDialog.Builder(this)
                .setTitle("输入配对码")
                .setMessage("配对码在电脑端主机程序界面上显示，填进来就能连「" + name
                        + "」，以后这台电脑不用再填。")
                .setView(input)
                .setPositiveButton("连接", (d, w) -> {
                    String code = input.getText().toString().trim();
                    if (code.isEmpty()) {
                        Toast.makeText(this, "先填配对码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    connect(host, name, remote, code);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPortDialog() {
        String msg = "在家里路由器里做端口转发，转发到电脑的内网 IP（如 192.168.1.31）：\n\n"
                + "• TCP " + PORT_CONTROL_TCP + "（控制：配对/键鼠手柄/文件/剪贴板/关机）\n"
                + "• UDP " + PORT_VIDEO_UDP + "（视频画面）\n"
                + "• UDP " + PORT_AUDIO_UDP + "（声音）\n\n"
                + "就这三条。局域网发现走 UDP " + PORT_DISCOVERY_UDP
                + " 广播，只在家里 WiFi 内用，路由器不用转发。\n\n"
                + "另外两件事：\n"
                + "1. 电脑内网 IP 最好在路由器里固定（DHCP 静态绑定），免得转发失效。\n"
                + "2. 家里宽带要有公网 IP；没有的话开 DDNS 也连不上，先找运营商要公网 IP。"
                + "域名填 DDNS 域名即可，IP 变了自动跟上。\n\n"
                + "5G 下建议画质先降一档，稳了再往上加。";
        new AlertDialog.Builder(this)
                .setTitle("路由器端口说明")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show();
    }

    // ---------- 一键连接：查主机 →（需要时）配对码鉴权 → 启动会话 ----------
    // Probe 为自研协议垫片：pair(String) 用电脑端显示的配对码鉴权并保存主机
    // 下发的持久口令；hasStoredServerCert() = 本地已存该主机口令，可免码直连。

    private void connect(String ip, String name, boolean remote, String pairCode) {
        if (busy) {
            Toast.makeText(this, "正在连接，稍等", Toast.LENGTH_SHORT).show();
            return;
        }
        String code = pairCode == null ? "" : pairCode.trim();
        if (code.isEmpty()) {
            // 没存过配对码：先让用户填电脑上显示的码，填完再连
            showPairCodeDialog(ip, name, remote);
            return;
        }
        scanGeneration++; // 作废扫描回调，防停扫描的 onDone 干扰连接状态
        scanning = false;
        stopScanners();
        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).apply();
        if (!remote) {
            // 记住局域网地址：文件互传同一 WiFi 时优先走它直连高速
            getSharedPreferences("route", MODE_PRIVATE).edit()
                    .putString("lanHost", ip).apply();
        }
        busy = true;
        setStatus("正在连接 " + name + (remote ? "（远程）" : "") + "…", true);
        executor.execute(() -> {
            try {
                if (probe == null) throw new IllegalStateException("还没准备好，稍后再试");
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
                    } catch (Exception e) {
                        throw new IllegalStateException("已配对，但主机没响应（多半主机忙或网络问题，稍后重试，不要重新配对）: "
                                + e.getMessage(), e);
                    }
                    paired = true;
                    appendLog("已配对（本地有主机凭据），跳过配对码");
                } else {
                    appendLog("本地无主机凭据，确定未配对，走配对码");
                }

                if (!paired) {
                    setStatus("正在用配对码和电脑鉴权…", true);
                    probe.pair(code);
                    setStatus("配对成功", true);
                    probe.appList();
                }

                // 有效口令以 Probe 保存的持久口令为准：6 位配对码用过即轮换，
                // 存旧码会导致串流/文件通道下次鉴权失败。文件/剪贴板/麦克风/
                // 关机通道与串流共用同一口令。
                String effectiveCode = probe.credential().isEmpty()
                        ? code : probe.credential();
                getSharedPreferences("pair", MODE_PRIVATE).edit()
                        .putString(ip, effectiveCode).apply();
                getSharedPreferences("helper", MODE_PRIVATE).edit()
                        .putString("token", effectiveCode).apply();
                if (remote) saveRemote(ip, effectiveCode);

                if (probe.apps.isEmpty()) throw new IllegalStateException("电脑主机程序没有可启动的画面");
                Probe.App target = probe.apps.get(0);
                for (Probe.App app : probe.apps) {
                    if (app.title != null && app.title.toLowerCase(Locale.US).contains("desktop")) {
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
            } catch (Exception e) {
                appendLog("!!! 连接失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    appendLog("    原因: " + cause);
                    cause = cause.getCause();
                }
                setStatus("连接失败：检查配对码/主机程序/端口，展开「高级」复制日志", false);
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
            Toast.makeText(this, "正在连接，稍等", Toast.LENGTH_SHORT).show();
            return;
        }
        scanGeneration++; // 作废扫描回调，防停扫描的 onDone 干扰连接状态
        scanning = false;
        stopScanners();
        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).apply();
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
                        throw new IllegalStateException("已配对星核，但主机没响应（多半主机忙或网络问题，稍后重试，不要重新配对）: "
                                + e.getMessage(), e);
                    }
                    appendLog("已配对星核（本地有证书），跳过 PIN");
                } else {
                    String pin = String.format(Locale.US, "%04d",
                            new SecureRandom().nextInt(10000));
                    appendLog("星核未配对，生成 PIN 等待电脑端输入");
                    showPin(pin);
                    setStatus("在电脑星核里输入 PIN…", true);
                    gsProbe.pair(pin);
                    hidePin();
                    setStatus("星核配对成功", true);
                    gsProbe.appList();
                }

                if (gsProbe.apps.isEmpty()) throw new IllegalStateException("星核没有可启动的画面");
                GsProbe.App target = gsProbe.apps.get(0);
                for (GsProbe.App app : gsProbe.apps) {
                    if (app.title != null && app.title.toLowerCase(Locale.US).contains("desktop")) {
                        target = app;
                        break;
                    }
                }
                setStatus("正在启动「" + target.title + "」…", true);
                GsProbe.SessionParams params = gsProbe.launch(target.id, chosenFps());
                appendLog("=== 星核会话已启动，打开串流页 ===");
                setStatus("会话已启动，正在打开画面…", true);
                streamedOnce = true;
                final String appTitle = target.title;
                runOnUiThread(() -> {
                    Intent intent = new Intent(this, StreamActivity.class);
                    intent.putExtra(StreamActivity.EXTRA_HOST, params.host);
                    intent.putExtra(StreamActivity.EXTRA_SESSION_URL, params.sessionUrl);
                    intent.putExtra(StreamActivity.EXTRA_RIKEY_HEX, GsProbe.hex(params.riKey));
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
                setStatus("星核连接失败：检查星核是否开着、PIN 是否输对，展开「高级」复制日志", false);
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
                setStatus("断开失败，看高级日志", false);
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

    private String fpsLabel() {
        return "帧率 " + getSharedPreferences("stream", MODE_PRIVATE).getInt("fps", 60);
    }
    private String bitrateLabel() {
        int br = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
        return br == 0 ? "画质 自动" : "画质 " + (br / 1000) + "M";
    }
    private int chosenFps() { return getSharedPreferences("stream", MODE_PRIVATE).getInt("fps", 60); }
    private int chosenBitrateKbps() {
        int br = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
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
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(30, 39, 54), CARD});
        bg.setCornerRadius(dp(24));
        bg.setStroke(dp(1), CARD_LINE);
        card.setBackground(bg);
        card.setElevation(dp(4));
        return card;
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 15, SUB, true);
        t.setPadding(dp(4), dp(6), 0, 0);
        return t;
    }

    private void styleInput(EditText input) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(16, 22, 32));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), CARD_LINE);
        input.setBackground(bg);
        input.setPadding(dp(16), dp(14), dp(16), dp(14));
        input.setTextSize(16);
    }

    private void showSettings(boolean show) {
        mainPanel.setVisibility(show ? View.GONE : View.VISIBLE);
        settingsPanel.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void refreshPresetButtons() {
        int fps = getSharedPreferences("stream", MODE_PRIVATE).getInt("fps", 60);
        int br = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
        for (int i = 0; i < presetButtons.size(); i++) {
            boolean sel = PRESET_FPS[i] == fps && PRESET_BR[i] == br;
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    sel ? new int[]{Color.rgb(45, 212, 191), ACCENT_DARK}
                            : new int[]{CARD, CARD});
            bg.setCornerRadius(dp(18));
            if (!sel) bg.setStroke(dp(1), CARD_LINE);
            presetButtons.get(i).setBackground(bg);
            presetButtons.get(i).setTextColor(sel ? Color.WHITE : TEXT);
        }
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button bigButton(String s, boolean primary, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(17);
        b.setTextColor(primary ? Color.WHITE : TEXT);
        b.setAllCaps(false);
        GradientDrawable bg = primary
                ? new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        new int[]{Color.rgb(45, 212, 191), ACCENT_DARK})
                : new GradientDrawable();
        if (!primary) bg.setColor(CARD);
        bg.setCornerRadius(dp(18));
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
        b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams withBottom(LinearLayout.LayoutParams lp, int bottomDp) {
        lp.bottomMargin = dp(bottomDp);
        return lp;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
