package com.miracle.stream;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 阶段0探针界面：输 IP → serverinfo → PIN 配对 → applist → launch，全程日志可复制。 */
public class MainActivity extends Activity {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Probe probe;
    private EditText ipInput;
    private EditText appIdInput;
    private TextView pinView;
    private TextView logView;
    private ScrollView logScroll;
    private String pin;
    private volatile boolean busy;
    private HostScanner scanner;
    private Button scanButton;
    private LinearLayout hostList;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences prefs = getSharedPreferences("probe", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("串流探针（阶段0）");
        title.setTextSize(22);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("验证能否与电脑星核配对并启动会话。手机和电脑连同一局域网，星核保持运行。");
        root.addView(hint);

        ipInput = new EditText(this);
        ipInput.setHint("电脑 IP，如 192.168.1.100");
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setText(prefs.getString("ip", ""));
        root.addView(ipInput, matchWrap());

        LinearLayout scanRow = row();
        scanButton = button("扫描主机", v -> toggleScan());
        scanRow.addView(scanButton);
        root.addView(scanRow);

        hostList = new LinearLayout(this);
        hostList.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostList);

        pinView = new TextView(this);
        pinView.setTextSize(28);
        pinView.setTextColor(Color.rgb(0, 100, 0));
        newPin();
        root.addView(pinView);

        LinearLayout row1 = row();
        row1.addView(button("1 查主机", v -> run("serverinfo", () -> probe.serverInfo())));
        row1.addView(button("换PIN", v -> newPin()));
        row1.addView(button("2 配对", v -> run("配对", () -> probe.pair(pin))));
        root.addView(row1);

        LinearLayout row2 = row();
        row2.addView(button("3 应用列表", v -> run("applist", () -> {
            probe.appList();
            if (!probe.apps.isEmpty()) {
                runOnUiThread(() -> appIdInput.setText(probe.apps.get(0).id));
            }
        })));
        row2.addView(button("4 启动会话", v -> run("launch", () -> {
            String appId = appIdInput.getText().toString().trim();
            if (appId.isEmpty()) throw new IllegalArgumentException("先点应用列表，或手动填应用 ID");
            probe.launch(appId);
        })));
        row2.addView(button("取消会话", v -> run("cancel", () -> probe.cancel())));
        root.addView(row2);

        appIdInput = new EditText(this);
        appIdInput.setHint("应用 ID（点应用列表后自动填第一个）");
        appIdInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(appIdInput, matchWrap());

        LinearLayout row3 = row();
        row3.addView(button("复制日志", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("probe-log", logView.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        }));
        row3.addView(button("清空日志", v -> logView.setText("")));
        root.addView(row3);

        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        executor.execute(() -> {
            try {
                probe = new Probe(getFilesDir(), this::appendLog);
                appendLog("探针就绪。顺序：1查主机 → 2配对（在电脑星核界面输上面 PIN）→ 3应用列表 → 4启动会话");
            } catch (Exception e) {
                appendLog("初始化失败: " + e);
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (scanner != null && scanner.isRunning()) {
            scanner.stop();
            appendLog("切后台，已停止扫描");
        }
    }

    private void toggleScan() {
        if (scanner != null && scanner.isRunning()) {
            scanner.stop();
            return;
        }
        hostList.removeAllViews();
        scanButton.setText("停止扫描");
        scanner = new HostScanner(this, this::appendLog, new HostScanner.Callback() {
            @Override
            public void onFound(String ip, String hostname, String source) {
                runOnUiThread(() -> {
                    Button item = new Button(MainActivity.this);
                    item.setText(hostname + "  " + ip + "（" + source + "）");
                    item.setOnClickListener(v -> {
                        ipInput.setText(ip);
                        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).apply();
                        appendLog("已选主机 " + hostname + " @ " + ip + "，接着点 1 查主机");
                        Toast.makeText(MainActivity.this, "已填入 " + ip, Toast.LENGTH_SHORT).show();
                    });
                    hostList.addView(item, matchWrap());
                });
            }

            @Override
            public void onDone(int foundCount, boolean cancelled) {
                runOnUiThread(() -> scanButton.setText("扫描主机"));
            }
        });
        scanner.start();
    }

    private interface Task {
        void run() throws Exception;
    }

    private void run(String name, Task task) {
        if (busy) {
            Toast.makeText(this, "上一步还没跑完", Toast.LENGTH_SHORT).show();
            return;
        }
        String ip = ipInput.getText().toString().trim();
        if (ip.isEmpty()) {
            Toast.makeText(this, "先填电脑 IP", Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).apply();
        busy = true;
        executor.execute(() -> {
            try {
                if (probe == null) throw new IllegalStateException("探针还没初始化好");
                probe.host = ip;
                appendLog("=== " + name + " @ " + ip + " ===");
                task.run();
                appendLog("=== " + name + " 完成 ===");
            } catch (Exception e) {
                appendLog("!!! " + name + " 失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    appendLog("    原因: " + cause);
                    cause = cause.getCause();
                }
            } finally {
                busy = false;
            }
        });
    }

    private void newPin() {
        pin = String.format(Locale.US, "%04d", new Random().nextInt(10000));
        if (pinView != null) pinView.setText("PIN: " + pin);
    }

    private void appendLog(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            logView.append("[" + time + "] " + line + "\n");
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private Button button(String text, android.view.View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(listener);
        button.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return button;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
