package com.miracle.stream;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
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

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 傻瓜式界面：打开自动扫描 → 点电脑卡片 → 自动配对/启动会话。日志收进高级区。 */
public class MainActivity extends Activity {
    private static final int BG = Color.rgb(15, 17, 21);
    private static final int CARD = Color.rgb(28, 32, 39);
    private static final int CARD_LINE = Color.rgb(52, 58, 68);
    private static final int TEXT = Color.rgb(240, 242, 245);
    private static final int SUB = Color.rgb(160, 168, 180);
    private static final int ACCENT = Color.rgb(46, 204, 113);
    private static final int ACCENT_DARK = Color.rgb(22, 110, 62);

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Set<String> seenIps = new HashSet<>();
    private Probe probe;
    private HostScanner scanner;
    private volatile boolean busy;
    private volatile boolean scanning;
    private boolean streamedOnce;
    private String pin;

    private TextView statusView;
    private ProgressBar spinner;
    private LinearLayout hostList;
    private TextView emptyView;
    private Button rescanButton;
    private LinearLayout pinPanel;
    private TextView pinView;
    private LinearLayout advancedPanel;
    private EditText ipInput;
    private TextView logView;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        newPin();

        ScrollView page = new ScrollView(this);
        page.setBackgroundColor(BG);
        page.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        page.addView(root, matchWrap());

        TextView title = text("连接电脑", 30, TEXT, true);
        root.addView(title);
        TextView sub = text("手机和电脑连同一个 WiFi，电脑上星核开着就行", 14, SUB, false);
        sub.setPadding(0, dp(6), 0, dp(22));
        root.addView(sub);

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
        root.addView(statusCard, withBottom(matchWrap(), 16));

        pinPanel = card();
        pinPanel.setVisibility(View.GONE);
        TextView pinHint = text("在电脑星核里输入这个 PIN", 15, SUB, false);
        pinHint.setGravity(Gravity.CENTER);
        pinPanel.addView(pinHint);
        pinView = text(pin, 56, ACCENT, true);
        pinView.setGravity(Gravity.CENTER);
        pinView.setLetterSpacing(0.25f);
        pinPanel.addView(pinView);
        root.addView(pinPanel, withBottom(matchWrap(), 16));

        hostList = new LinearLayout(this);
        hostList.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostList);

        emptyView = text("还没发现电脑，确认星核开着、连的是同一个 WiFi", 15, SUB, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(dp(8), dp(18), dp(8), dp(18));
        emptyView.setVisibility(View.GONE);
        root.addView(emptyView);

        LinearLayout setRow = new LinearLayout(this);
        setRow.setOrientation(LinearLayout.HORIZONTAL);
        Button fpsBtn = bigButton(fpsLabel(), false, v -> {
            int[] opts = {30, 60, 90, 144};
            int cur = getSharedPreferences("stream", MODE_PRIVATE).getInt("fps", 60);
            int next = opts[0];
            for (int i = 0; i < opts.length; i++) if (opts[i] == cur) next = opts[(i + 1) % opts.length];
            getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("fps", next).apply();
            ((Button) v).setText(fpsLabel());
        });
        Button brBtn = bigButton(bitrateLabel(), false, v -> {
            int[] opts = {0, 8000, 14000, 30000};
            int cur = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
            int next = opts[0];
            for (int i = 0; i < opts.length; i++) if (opts[i] == cur) next = opts[(i + 1) % opts.length];
            getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("bitrate", next).apply();
            ((Button) v).setText(bitrateLabel());
        });
        setRow.addView(fpsBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        brLp.leftMargin = dp(10);
        setRow.addView(brBtn, brLp);
        root.addView(setRow, withBottom(matchWrap(), 10));

        rescanButton = bigButton("重新扫描", false, v -> startScan());
        root.addView(rescanButton, withBottom(matchWrap(), 10));

        Button advancedToggle = bigButton("高级 ▾", false, v -> {
            boolean show = advancedPanel.getVisibility() != View.VISIBLE;
            advancedPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            ((Button) v).setText(show ? "高级 ▴" : "高级 ▾");
        });
        root.addView(advancedToggle, withBottom(matchWrap(), 10));

        advancedPanel = card();
        advancedPanel.setVisibility(View.GONE);
        TextView manualHint = text("手动输入电脑 IP", 14, SUB, false);
        advancedPanel.addView(manualHint);
        ipInput = new EditText(this);
        ipInput.setHint("如 192.168.1.31");
        ipInput.setHintTextColor(SUB);
        ipInput.setTextColor(TEXT);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setText(getSharedPreferences("probe", MODE_PRIVATE).getString("ip", ""));
        advancedPanel.addView(ipInput, matchWrap());
        advancedPanel.addView(bigButton("连接这台电脑", true, v -> {
            String ip = ipInput.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "先填电脑 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            connect(ip, ip);
        }), withBottom(matchWrap(), 8));
        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        logRow.addView(smallButton("复制日志", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("probe-log", logView.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        }));
        logRow.addView(smallButton("清空日志", v -> logView.setText("")));
        logRow.addView(smallButton("断开会话", v -> cancelSession()));
        advancedPanel.addView(logRow);
        logView = text("", 11, SUB, false);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        advancedPanel.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        root.addView(advancedPanel);

        setContentView(page);

        executor.execute(() -> {
            try {
                probe = new Probe(getFilesDir(), this::appendLog);
                appendLog("探针就绪");
            } catch (Exception e) {
                appendLog("初始化失败: " + e);
                setStatus("初始化失败，展开高级看日志", false);
            }
        });
        startScan();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (scanner != null && scanner.isRunning()) scanner.stop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从串流页回来：重新扫描，方便一键重连
        if (streamedOnce && !busy) {
            streamedOnce = false;
            setStatus("已断开串流，重新扫描电脑…", true);
            startScan();
        }
    }

    // ---------- 扫描 ----------

    private void startScan() {
        if (busy) return;
        if (scanner != null && scanner.isRunning()) scanner.stop();
        seenIps.clear();
        hostList.removeAllViews();
        emptyView.setVisibility(View.GONE);
        scanning = true;
        setStatus("正在扫描局域网里的电脑…", true);
        scanner = new HostScanner(this, this::appendLog, new HostScanner.Callback() {
            @Override
            public void onFound(String ip, String hostname, String source) {
                runOnUiThread(() -> addHostCard(ip, hostname));
            }

            @Override
            public void onDone(int foundCount, boolean cancelled) {
                runOnUiThread(() -> {
                    scanning = false;
                    if (busy) return;
                    if (foundCount > 0) {
                        setStatus("发现 " + foundCount + " 台电脑，点卡片连接", false);
                    } else if (!cancelled) {
                        emptyView.setVisibility(View.VISIBLE);
                        setStatus("没发现电脑", false);
                    }
                });
            }
        });
        scanner.start();
    }

    private void addHostCard(String ip, String hostname) {
        if (!seenIps.add(ip)) return;
        String name = hostname == null || hostname.trim().isEmpty() ? "电脑" : hostname.trim();
        LinearLayout card = card();
        card.setClickable(true);
        card.setOnClickListener(v -> connect(ip, name));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = text("🖥", 30, TEXT, false);
        row.addView(icon);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(14), 0, dp(10), 0);
        texts.addView(text(name, 19, TEXT, true));
        texts.addView(text(ip + " · 在线", 14, ACCENT, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView go = text("连接 ›", 17, ACCENT, true);
        row.addView(go);
        card.addView(row);
        hostList.addView(card, withBottom(matchWrap(), 12));
        if (!busy) setStatus("发现电脑，点卡片连接", scanning);
    }

    // ---------- 一键连接：查主机 →（需要时）配对 → 应用列表 → 启动会话 ----------

    private void connect(String ip, String name) {
        if (busy) {
            Toast.makeText(this, "正在连接，稍等", Toast.LENGTH_SHORT).show();
            return;
        }
        if (scanner != null && scanner.isRunning()) scanner.stop();
        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).apply();
        busy = true;
        newPin();
        setStatus("正在连接 " + name + "…", true);
        executor.execute(() -> {
            try {
                if (probe == null) throw new IllegalStateException("还没准备好，稍后再试");
                probe.host = ip;
                appendLog("=== 一键连接 " + name + " @ " + ip + " ===");
                probe.serverInfo();

                boolean paired = false;
                if (probe.hasStoredServerCert()) {
                    // 有已存主机证书就认已配对：applist 超时/失败是网络或主机忙问题，
                    // 绝不误判未配对重走 PIN（真机日志实测的坑）。
                    setStatus("已配对，正在拉应用列表…", true);
                    try {
                        probe.appList();
                    } catch (Exception e) {
                        throw new IllegalStateException("已配对，但拉应用列表失败（多半主机忙或网络问题，稍后重试，不要重新配对）: "
                                + e.getMessage(), e);
                    }
                    paired = true;
                    appendLog("已配对（本地有主机证书），跳过 PIN");
                } else {
                    appendLog("本地无主机证书，确定未配对，走 PIN 配对");
                }

                if (!paired) {
                    runOnUiThread(() -> {
                        pinView.setText(pin);
                        pinPanel.setVisibility(View.VISIBLE);
                    });
                    setStatus("等待你在电脑星核输入 PIN…", true);
                    probe.pair(pin);
                    runOnUiThread(() -> pinPanel.setVisibility(View.GONE));
                    setStatus("配对成功", true);
                    probe.appList();
                }

                if (probe.apps.isEmpty()) throw new IllegalStateException("电脑上没有可启动的应用");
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
                    intent.putExtra(StreamActivity.EXTRA_SESSION_URL, params.sessionUrl);
                    intent.putExtra(StreamActivity.EXTRA_RIKEY_HEX, Probe.hex(params.riKey));
                    intent.putExtra(StreamActivity.EXTRA_APP_TITLE, appTitle);
                    intent.putExtra(StreamActivity.EXTRA_FPS, chosenFps());
                    intent.putExtra(StreamActivity.EXTRA_BITRATE, chosenBitrateKbps());
                    startActivity(intent);
                });
            } catch (Exception e) {
                appendLog("!!! 连接失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    appendLog("    原因: " + cause);
                    cause = cause.getCause();
                }
                runOnUiThread(() -> pinPanel.setVisibility(View.GONE));
                setStatus("连接失败，展开「高级」复制日志发我", false);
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

    private void newPin() {
        pin = String.format(Locale.US, "%04d", new Random().nextInt(10000));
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
        return card;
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
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? ACCENT_DARK : CARD);
        bg.setCornerRadius(dp(16));
        if (!primary) bg.setStroke(dp(1), CARD_LINE);
        b.setBackground(bg);
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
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
