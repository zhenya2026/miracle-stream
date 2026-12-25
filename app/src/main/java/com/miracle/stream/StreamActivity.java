package com.miracle.stream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 串流页：全屏横屏 SurfaceView + MediaCodec H.264 硬解低延迟。双模式共用本页：
 * 自研（StreamSession）与星核（GsStreamSession）都走 {@link StreamControl} 接口，
 * EXTRA_MODE="gs" 为星核。星核模式下手柄/编辑键位、麦克风、文件互传、剪贴板、
 * 配对口令、远程关机/重启、声音不可用（菜单按钮带 ✕，点了弹说明不执行假动作）。
 * 2340x1080 完整等比显示不裁切不变形；顶部状态提示（协商中/等待第一帧/已出画面+帧率包数），
 * 退出按钮/返回键干净退出，切后台（onPause）立即断开防发热。
 */
public class StreamActivity extends Activity {
    static final String EXTRA_HOST = "host";
    static final String EXTRA_SESSION_URL = "sessionUrl"; // 旧参数保留兼容，新代码用 EXTRA_PAIRING_CODE
    static final String EXTRA_PAIRING_CODE = "pairingCode"; // 电脑主机程序显示的配对口令，鉴权用
    static final String EXTRA_RIKEY_HEX = "rikeyHex";
    static final String EXTRA_APP_TITLE = "appTitle";
    static final String EXTRA_FPS = "fps";
    static final String EXTRA_BITRATE = "bitrateKbps";
    static final String EXTRA_REMOTE = "remote"; // true=5G/外网直连，false=局域网
    static final String EXTRA_MODE = "mode"; // "gs"=星核，"miracle"/缺省=自研主机

    // 输入模式：菜单三选一。手柄模式锁定——覆盖层吞全部触摸，点按键外绝不切键鼠。
    static final int MODE_MOUSE = 0;
    static final int MODE_TOUCH = 1;
    static final int MODE_GAMEPAD = 2;
    private static final int REQ_PICK_FILE = 41;
    private static final int REQ_MIC_PERMISSION = 42;
    private static final int MIC_SAMPLE_RATE = 16000; // PCM16 单声道，20ms=640字节/帧
    private static final long MAX_SEND_FILE_BYTES = 32L * 1024 * 1024;

    private static final int WIDTH = 2340;
    private static final int HEIGHT = 1080;

    private StreamControl session;
    private boolean gsMode; // true=星核模式
    private String appTitle = "";
    private volatile boolean sessionStarted;
    private volatile boolean finishingSession;
    private volatile String sessionStatus = "正在连接…";
    private volatile String errorStatus;

    private SurfaceView surfaceView;
    private TextView statusView;
    private LinearLayout logPanel;
    private TextView logView;
    private ScrollView logScroll;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // 解码器状态（codecLock 保护 codec 的创建/喂帧/释放）
    private final Object codecLock = new Object();
    private MediaCodec codec;
    private Surface surface;
    private boolean surfaceReady;
    private byte[] sps;
    private byte[] pps;
    private byte[] pendingFrame;
    private boolean awaitingIdr = true;
    private volatile boolean outputRunning;
    private Thread outputThread;

    private int inputMode = MODE_MOUSE;
    private String host = "";
    private boolean remote;
    private GamepadOverlay gamepadOverlay;
    private final Button[] modeButtons = new Button[3];
    private Button soundButton;
    private Button micButton;
    private Button clipboardButton;
    private boolean muted;
    // 电脑主机程序通道（文件/剪贴板/麦克风/关机），接口见 ensureHelper 处注释
    private HelperClient helper;
    private String helperToken = "";
    private String helperKey = "";
    private volatile String transferRoute = "";
    private AlertDialog transferDialog;
    private TextView transferText;
    private ProgressBar transferBar;
    private boolean clipboardAuto;
    private String lastSyncedClipboard;
    private boolean expectingClipboardPull;
    private volatile boolean micOn;
    private AudioRecord audioRecord;
    private Thread micThread;
    // 画面：只保留完整模式，等比显示不裁切（用户定版）
    // 鼠标速度档：默认中档 0.8（旧版 1.6 太快，用户反馈）
    private int mouseSpeedIdx = 1;
    private static final float[] MOUSE_SPEEDS = {0.5f, 0.8f, 1.2f};
    private static final String[] MOUSE_SPEED_LABELS = {"慢", "中", "快"};
    private FrameLayout rootLayout;
    private LinearLayout menuPanel;
    private Button floatButton;
    private LinearLayout specialKeyBar;
    private KeyboardCaptureView keyboardCapture;
    private boolean keyboardOpen;
    private int stickyModifiers; // Shift1 Ctrl2 Alt4 Meta8
    private final java.util.Map<Integer, Button> modifierButtons = new java.util.HashMap<>();
    private Button mouseSpeedButton;
    private Button skinButton;
    private Button fpsButton;
    private Button bitrateButton;
    private final Runnable hideMenuRunnable = () -> setMenuVisible(false);

    private volatile long renderedFrames;
    private volatile boolean firstRendered;
    private long fedFrames;
    private long droppedNoBuffer;
    private long droppedPreCodec;
    private long lastRenderedSnapshot;
    private long lastStatsMs;

    private final Runnable statsRunnable = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) host = "";
        remote = getIntent().getBooleanExtra(EXTRA_REMOTE, false);
        gsMode = "gs".equals(getIntent().getStringExtra(EXTRA_MODE));
        String sessionUrl = getIntent().getStringExtra(EXTRA_SESSION_URL);
        String pairingCode = getIntent().getStringExtra(EXTRA_PAIRING_CODE);
        String riKeyHex = getIntent().getStringExtra(EXTRA_RIKEY_HEX);
        appTitle = getIntent().getStringExtra(EXTRA_APP_TITLE);
        if (appTitle == null) appTitle = "";
        SharedPreferences prefs = getSharedPreferences("stream", MODE_PRIVATE);
        mouseSpeedIdx = prefs.getInt("mouseSpeedIdx", 1);
        if (mouseSpeedIdx < 0 || mouseSpeedIdx > 2) mouseSpeedIdx = 1;
        inputMode = prefs.getInt("inputMode", MODE_MOUSE);
        if (inputMode < MODE_MOUSE || inputMode > MODE_GAMEPAD) inputMode = MODE_MOUSE;
        // 星核不支持虚拟手柄：存的是手柄模式也强制切回鼠标（不覆盖存档，回自研仍是手柄）
        if (gsMode && inputMode == MODE_GAMEPAD) inputMode = MODE_MOUSE;
        muted = prefs.getBoolean("muted", false);
        clipboardAuto = getSharedPreferences("helper", MODE_PRIVATE)
                .getBoolean("clipboardAuto", false);

        FrameLayout root = new FrameLayout(this);
        rootLayout = root;
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().setFixedSize(WIDTH, HEIGHT);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                synchronized (codecLock) {
                    surface = holder.getSurface();
                    surfaceReady = true;
                    maybeCreateCodecLocked();
                    feedPendingLocked();
                }
                appendLog("Surface 就绪");
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                appendLog("Surface 尺寸 " + w + "x" + h);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                synchronized (codecLock) {
                    surfaceReady = false;
                    surface = null;
                    releaseCodecLocked();
                    awaitingIdr = true;
                    pendingFrame = null;
                }
                appendLog("Surface 销毁，解码器已释放");
            }
        });
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        // 完整模式：SurfaceView 按 2340:1080 等比塞进屏幕，不裁切、不拉伸，黑边居中
        root.addOnLayoutChangeListener((v, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) return;
            float scale = Math.min(w / (float) WIDTH, h / (float) HEIGHT);
            int vw = Math.round(WIDTH * scale);
            int vh = Math.round(HEIGHT * scale);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
            if (lp.width != vw || lp.height != vh) {
                lp.width = vw;
                lp.height = vh;
                lp.gravity = Gravity.CENTER;
                surfaceView.setLayoutParams(lp);
            }
        });

        // 虚拟手柄覆盖层：手柄模式时铺满并吞全部触摸（锁定），菜单/悬浮按钮在其上层
        gamepadOverlay = new GamepadOverlay(this);
        gamepadOverlay.setListener(new GamepadOverlay.Listener() {
            @Override
            public void onState(int buttons, float lx, float ly,
                                float rx, float ry, float lt, float rt) {
                if (session != null) {
                    session.gamepadState(buttons, lx, ly, rx, ry, lt, rt);
                }
            }

            @Override
            public void onEditDone() {
                Toast.makeText(StreamActivity.this, "键位已保存", Toast.LENGTH_SHORT).show();
                appendLog("虚拟手柄键位已保存");
                setMenuVisible(true);
            }
        });
        root.addView(gamepadOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 菜单面板：半透明圆角浮动面板（非全屏色块），分组排版；默认隐藏，4 秒无操作自动收起
        menuPanel = new LinearLayout(this);
        menuPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable menuBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(225, 24, 33, 47), Color.argb(225, 14, 20, 29)});
        menuBg.setCornerRadius(dp(24));
        menuBg.setStroke(dp(1), Color.argb(120, 90, 110, 140));
        menuPanel.setBackground(menuBg);
        menuPanel.setElevation(dp(10));
        menuPanel.setPadding(dp(16), dp(12), dp(16), dp(14));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(15);
        statusView.setText(sessionStatus);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusRow.addView(overlayButton("收起 ▴", v -> setMenuVisible(false)));
        menuPanel.addView(statusRow);

        menuPanel.addView(menuGroupLabel("操作方式"));
        LinearLayout row1 = menuRow();
        modeButtons[MODE_MOUSE] = overlayButton("🖱 鼠标", v -> { setInputMode(MODE_MOUSE); pokeMenu(); });
        modeButtons[MODE_TOUCH] = overlayButton("👆 触摸", v -> { setInputMode(MODE_TOUCH); pokeMenu(); });
        modeButtons[MODE_GAMEPAD] = overlayButton(gsMode ? "🎮 手柄✕" : "🎮 手柄", v -> {
            if (gsUnsupported("手柄")) return;
            setInputMode(MODE_GAMEPAD); pokeMenu();
        });
        row1.addView(modeButtons[MODE_MOUSE]);
        row1.addView(modeButtons[MODE_TOUCH]);
        row1.addView(modeButtons[MODE_GAMEPAD]);
        row1.addView(overlayButton(gsMode ? "手柄按键✕" : "手柄按键", v -> {
            if (gsUnsupported("编辑键位")) return;
            setInputMode(MODE_GAMEPAD);
            gamepadOverlay.setEditMode(true);
            setMenuVisible(false);
            floatButton.setVisibility(View.GONE); // 别挡编辑模式右上「完成」
            Toast.makeText(this, "拖动按键改位置，点右上「完成」保存", Toast.LENGTH_LONG).show();
        }));
        skinButton = overlayButton(gsMode ? "手柄皮肤✕"
                : "手柄皮肤:" + gamepadOverlay.skinName(), v -> {
            if (gsUnsupported("手柄皮肤")) return;
            int next = (gamepadOverlay.skin() + 1) % GamepadOverlay.SKIN_NAMES.length;
            gamepadOverlay.setSkin(next);
            skinButton.setText("手柄皮肤:" + gamepadOverlay.skinName());
            setInputMode(MODE_GAMEPAD);
            Toast.makeText(this, "已切 " + gamepadOverlay.skinName() + " 皮肤"
                    + (gamepadOverlay.currentGame() != null
                            ? "（已记住，下次进这个游戏自动切）"
                            : "（键位可拖拽自定义，各皮肤分别保存）"),
                    Toast.LENGTH_SHORT).show();
            appendLog("手柄皮肤=" + gamepadOverlay.skinName());
            pokeMenu();
        });
        row1.addView(skinButton);
        row1.addView(overlayButton(gsMode ? "手柄外观✕" : "手柄外观", v -> {
            if (gsUnsupported("手柄外观")) return;
            setMenuVisible(false);
            showGamepadAppearanceDialog();
        }));
        row1.addView(overlayButton("⌨ 键盘", v -> {
            setMenuVisible(false);
            setKeyboardOpen(!keyboardOpen);
        }));
        equalizeRow(row1);
        menuPanel.addView(row1);

        menuPanel.addView(menuGroupLabel("声音和工具"));
        LinearLayout row2 = menuRow();
        row2.addView(overlayButton("操作说明", v -> { showGestureHelp(); pokeMenu(); }));
        soundButton = overlayButton("", v -> {
            if (gsUnsupported("声音")) return;
            toggleMuted(); pokeMenu();
        });
        row2.addView(soundButton);
        micButton = overlayButton("", v -> {
            if (gsUnsupported("麦克风")) return;
            toggleMic(); pokeMenu();
        });
        row2.addView(micButton);
        mouseSpeedButton = overlayButton("光标速度:" + MOUSE_SPEED_LABELS[mouseSpeedIdx], v -> {
            mouseSpeedIdx = (mouseSpeedIdx + 1) % 3;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putInt("mouseSpeedIdx", mouseSpeedIdx).apply();
            mouseSpeedButton.setText("光标速度:" + MOUSE_SPEED_LABELS[mouseSpeedIdx]);
            appendLog("光标速度=" + MOUSE_SPEED_LABELS[mouseSpeedIdx] + "（倍率 " + MOUSE_SPEEDS[mouseSpeedIdx] + "）");
            pokeMenu();
        });
        row2.addView(mouseSpeedButton);
        equalizeRow(row2);
        menuPanel.addView(row2);

        menuPanel.addView(menuGroupLabel("画面"));
        LinearLayout row3 = menuRow();
        fpsButton = overlayButton(presetLabel(), v -> {
            int cur = currentPresetIdx();
            int next = (cur + 1) % MainActivity.PRESET_NAMES.length;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putInt("fps", MainActivity.PRESET_FPS[next])
                    .putInt("bitrate", MainActivity.PRESET_BR[next]).apply();
            fpsButton.setText(presetLabel());
            Toast.makeText(this, "画面效果已改「" + MainActivity.PRESET_NAMES[next]
                    + "」，断开重连后生效", Toast.LENGTH_SHORT).show();
            appendLog("画面效果=" + MainActivity.PRESET_NAMES[next] + "（重连生效）");
            pokeMenu();
        });
        row3.addView(fpsButton);
        row3.addView(overlayButton(gsMode ? "传文件✕" : "传文件", v -> {
            if (gsUnsupported("文件互传")) return;
            setMenuVisible(false); showFileDialog();
        }));
        clipboardButton = overlayButton("", v -> {
            if (gsUnsupported("剪贴板")) return;
            setMenuVisible(false); showClipboardDialog();
        });
        row3.addView(clipboardButton);
        equalizeRow(row3);
        menuPanel.addView(row3);

        menuPanel.addView(menuGroupLabel("更多"));
        LinearLayout row4 = menuRow();
        row4.addView(overlayButton(gsMode ? "配对码✕" : "配对码", v -> {
            if (gsUnsupported("配对码")) return;
            setMenuVisible(false); showTokenDialog();
        }));
        row4.addView(overlayButton(gsMode ? "关电脑✕" : "关电脑", v -> {
            if (gsUnsupported("关电脑")) return;
            setMenuVisible(false); confirmPower("shutdown", "关机");
        }));
        row4.addView(overlayButton(gsMode ? "重启电脑✕" : "重启电脑", v -> {
            if (gsUnsupported("重启电脑")) return;
            setMenuVisible(false); confirmPower("restart", "重启");
        }));
        row4.addView(overlayButton("问题日志", v -> {
            boolean show = logPanel.getVisibility() != View.VISIBLE;
            logPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            pokeMenu();
        }));
        row4.addView(overlayButton("断开", v -> stopAndFinish(true)));
        equalizeRow(row4);
        menuPanel.addView(row4);

        ScrollView menuScroll = new ScrollView(this);
        menuScroll.setVerticalScrollBarEnabled(false);
        menuScroll.addView(menuPanel);
        FrameLayout.LayoutParams menuLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        menuLp.setMargins(dp(14), dp(12), dp(14), 0);
        root.addView(menuScroll, menuLp);
        menuScroll.setVisibility(View.VISIBLE);
        menuPanel.setTag(menuScroll);

        // 悬浮小按钮：菜单隐藏时常驻右上角，半透明不挡画面
        floatButton = new Button(this);
        floatButton.setText("☰");
        floatButton.setTextSize(16);
        floatButton.setTextColor(Color.argb(200, 255, 255, 255));
        floatButton.setAllCaps(false);
        GradientDrawable floatBg = new GradientDrawable();
        floatBg.setColor(Color.argb(90, 20, 24, 30));
        floatBg.setCornerRadius(dp(20));
        floatButton.setBackground(floatBg);
        floatButton.setPadding(0, 0, 0, 0);
        floatButton.setVisibility(View.GONE);
        floatButton.setOnClickListener(v -> setMenuVisible(true));
        FrameLayout.LayoutParams floatLp = new FrameLayout.LayoutParams(dp(44), dp(44),
                Gravity.TOP | Gravity.END);
        floatLp.topMargin = dp(10);
        floatLp.rightMargin = dp(10);
        root.addView(floatButton, floatLp);

        // 日志面板（高级区，验收复制用）
        logPanel = new LinearLayout(this);
        logPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.argb(230, 14, 20, 29));
        logBg.setCornerRadius(dp(20));
        logBg.setStroke(dp(1), Color.argb(100, 90, 110, 140));
        logPanel.setBackground(logBg);
        logPanel.setPadding(dp(12), dp(8), dp(12), dp(8));
        logPanel.setVisibility(View.GONE);
        Button copyLog = overlayButton("复制日志", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("stream-log", logView.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        });
        logPanel.addView(copyLog, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        logView = new TextView(this);
        logView.setTextColor(Color.rgb(180, 190, 200));
        logView.setTextSize(11);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        logPanel.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(240)));
        FrameLayout.LayoutParams logLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(logPanel, logLp);

        // 特殊键条：键盘打开时显示在系统键盘上方
        specialKeyBar = new LinearLayout(this);
        specialKeyBar.setOrientation(LinearLayout.HORIZONTAL);
        specialKeyBar.setGravity(Gravity.CENTER_VERTICAL);
        specialKeyBar.setBackgroundColor(Color.argb(220, 16, 19, 25));
        specialKeyBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        specialKeyBar.setVisibility(View.GONE);
        addSpecialKey("Esc", 0x1B, 0);
        addSpecialKey("Tab", 0x09, 0);
        addModifierKey("Ctrl", 0x02);
        addModifierKey("Alt", 0x04);
        addModifierKey("Win", 0x08);
        addModifierKey("Shift", 0x01);
        addSpecialKey("←", 0x25, 0);
        addSpecialKey("↑", 0x26, 0);
        addSpecialKey("↓", 0x28, 0);
        addSpecialKey("→", 0x27, 0);
        addSpecialKey("⌫", 0x08, 0);
        addSpecialKey("回车", 0x0D, 0);
        specialKeyBar.addView(overlayButton("收键盘", v -> setKeyboardOpen(false)));
        HorizontalScrollView specialScroll = new HorizontalScrollView(this);
        specialScroll.setHorizontalScrollBarEnabled(false);
        specialScroll.addView(specialKeyBar);
        specialScroll.setVisibility(View.GONE);
        specialKeyBar.setTag(specialScroll);
        root.addView(specialScroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        // 键盘捕获视图：不可见，承接系统键盘/中文 IME 上屏文字
        keyboardCapture = new KeyboardCaptureView(this);
        keyboardCapture.setFocusable(true);
        keyboardCapture.setFocusableInTouchMode(true);
        root.addView(keyboardCapture, new FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM));

        setContentView(root);
        hideSystemBars();
        setInputMode(inputMode);
        refreshMenuLabels();
        if (remote) appendLog("远程直连主机 " + host + "（5G/外网）");
        if (clipboardAuto && !gsMode) startClipboardPoll(); // 星核无剪贴板通道，不轮询
        pokeMenu(); // 菜单先显示，4 秒无操作自动隐藏
        surfaceView.setOnTouchListener(this::onStreamTouch);

        // 自研：配对口令 EXTRA_PAIRING_CODE 优先，旧 sessionUrl/已存口令兜底，没有口令鉴权必被拒。
        // 星核：不要求配对口令，sessionUrl 是 launch 下发的 rtspenc 地址，riKeyHex 解 hex 传入。
        String effectiveSessionUrl;
        if (gsMode) {
            effectiveSessionUrl = sessionUrl;
        } else if (pairingCode != null && !pairingCode.isEmpty()) {
            effectiveSessionUrl = pairingCode;
        } else if (sessionUrl != null && !sessionUrl.isEmpty()) {
            effectiveSessionUrl = sessionUrl;
        } else {
            effectiveSessionUrl = getSharedPreferences("helper", MODE_PRIVATE)
                    .getString("token", "");
        }
        if (host.isEmpty() || effectiveSessionUrl == null || effectiveSessionUrl.isEmpty()) {
            sessionStatus = "参数缺失，无法串流";
            appendLog("启动参数缺失 host=" + host + (gsMode
                    ? " 星核 sessionUrl 为空" : " 配对口令为空"));
            return;
        }

        int fps = getIntent().getIntExtra(EXTRA_FPS, 60);
        int bitrate = getIntent().getIntExtra(EXTRA_BITRATE, 14000);
        appendLog((gsMode ? "星核模式" : "自研模式") + "串流 请求画面=" + WIDTH + "x" + HEIGHT
                + "x" + fps + " 码率=" + bitrate + "Kbps");
        StreamControl.Callback callback = new StreamControl.Callback() {
            @Override
            public void onStatus(String status) {
                sessionStatus = status;
            }

            @Override
            public void onFrame(byte[] annexB, long frameIndex, boolean containsIdr) {
                feedFrame(annexB, containsIdr);
            }

            @Override
            public void onError(String message) {
                errorStatus = message;
                appendLog("会话错误: " + message);
            }

            @Override
            public void onTerminated(String message) {
                appendLog(message);
                runOnUiThread(() -> {
                    Toast.makeText(StreamActivity.this, message, Toast.LENGTH_LONG).show();
                    handler.postDelayed(() -> stopAndFinish(false), 1200);
                });
            }
        };
        session = gsMode
                ? new GsStreamSession(getFilesDir(), host, effectiveSessionUrl,
                        Probe.unhex(riKeyHex), this::appendLog, callback, fps, bitrate)
                : new StreamSession(host, effectiveSessionUrl, WIDTH, HEIGHT,
                        this::appendLog, callback, fps, bitrate);

        if (session instanceof StreamSession) {
            // 电脑上报前台游戏 -> 按游戏自动切手柄布局（皮肤+键位位置）
            ((StreamSession) session).setControlListener(msg -> {
                if (!Protocol.MSG_FOREGROUND.equals(msg.optString("type"))) return;
                String process = msg.optString("process", "");
                String title = msg.optString("title", "");
                runOnUiThread(() -> {
                    if (gamepadOverlay.applyGameProfile(process)) {
                        if (skinButton != null) {
                            skinButton.setText("手柄皮肤:"
                                    + gamepadOverlay.skinName());
                        }
                        String label = title.isEmpty() ? process : title;
                        appendLog("前台游戏 " + process + "（" + label
                                + "），手柄布局切到 "
                                + gamepadOverlay.skinName());
                        if (inputMode == MODE_GAMEPAD) {
                            Toast.makeText(this, label + " · 手柄布局 "
                                    + gamepadOverlay.skinName(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            });
        }
        session.setMuted(!gsMode && muted); // 星核声音开关不可用，别让存档静音把声音关死
        sessionStarted = true;
        lastStatsMs = System.currentTimeMillis();
        handler.postDelayed(statsRunnable, 500);
        Thread t = new Thread(() -> {
            try {
                session.start();
            } catch (Exception e) {
                if (!finishingSession) {
                    appendLog("串流启动失败: " + e);
                    errorStatus = "串流启动失败，点「日志」看原因";
                    session.stop(true); // 清理主机端已 launch 的会话
                }
            }
        }, "stream-start");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 切后台立即断开防发热（月光后台未停的教训）；正常退出走 isFinishing 不重复处理
        if (!isFinishing() && sessionStarted) {
            appendLog("切到后台，立即断开串流");
            stopAndFinish(true);
        }
    }

    @Override
    protected void onDestroy() {
        cleanupExtras();
        handler.removeCallbacks(statsRunnable);
        handler.removeCallbacks(hideMenuRunnable);
        if (session != null) session.stop(true);
        synchronized (codecLock) {
            releaseCodecLocked();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (gamepadOverlay != null && gamepadOverlay.isEditMode()) {
            gamepadOverlay.setEditMode(false);
            setMenuVisible(true);
            Toast.makeText(this, "键位已保存", Toast.LENGTH_SHORT).show();
            return;
        }
        if (keyboardOpen) {
            setKeyboardOpen(false);
            return;
        }
        if (menuPanel != null && ((View) menuPanel.getTag()).getVisibility() == View.VISIBLE) {
            setMenuVisible(false);
            return;
        }
        stopAndFinish(true);
    }

    private void stopAndFinish(boolean cancelSession) {
        if (finishingSession) return;
        finishingSession = true;
        cleanupExtras();
        appendLog("退出串流 cancel=" + cancelSession
                + " 渲染帧=" + renderedFrames + " 喂帧=" + fedFrames
                + " 无缓冲丢=" + droppedNoBuffer + " 解码前丢=" + droppedPreCodec);
        if (session != null) session.stop(cancelSession);
        synchronized (codecLock) {
            releaseCodecLocked();
        }
        finish();
    }

    // ---------- 解码 ----------

    private void feedFrame(byte[] annexB, boolean containsIdr) {
        synchronized (codecLock) {
            if (finishingSession) return;
            if (codec == null) {
                byte[] foundSps = extractNal(annexB, 7);
                byte[] foundPps = extractNal(annexB, 8);
                if (foundSps != null) sps = foundSps;
                if (foundPps != null) pps = foundPps;
                if (sps != null && pps != null && containsIdr) {
                    pendingFrame = annexB;
                    maybeCreateCodecLocked();
                    feedPendingLocked();
                } else {
                    droppedPreCodec++;
                    if (session != null) session.requestIdrThrottled();
                }
                return;
            }
            if (awaitingIdr && !containsIdr) {
                droppedPreCodec++;
                if (session != null) session.requestIdrThrottled();
                return;
            }
            if (containsIdr) awaitingIdr = false;
            feedLocked(annexB);
        }
    }

    private void feedPendingLocked() {
        if (codec != null && pendingFrame != null) {
            byte[] frame = pendingFrame;
            pendingFrame = null;
            awaitingIdr = false;
            feedLocked(frame);
        }
    }

    private void feedLocked(byte[] annexB) {
        try {
            int index = codec.dequeueInputBuffer(0);
            if (index < 0) {
                droppedNoBuffer++;
                return;
            }
            ByteBuffer buf = codec.getInputBuffer(index);
            if (buf == null || annexB.length > buf.capacity()) {
                codec.queueInputBuffer(index, 0, 0, 0, 0);
                droppedNoBuffer++;
                appendLog("帧过大丢弃 " + annexB.length + " 字节");
                return;
            }
            buf.clear();
            buf.put(annexB);
            long ptsUs = System.nanoTime() / 1000L;
            codec.queueInputBuffer(index, 0, annexB.length, ptsUs, 0);
            fedFrames++;
        } catch (Exception e) {
            appendLog("喂帧异常: " + e);
        }
    }

    private void maybeCreateCodecLocked() {
        if (codec != null || !surfaceReady || surface == null || sps == null || pps == null) {
            return;
        }
        // 三档尝试：低延迟全开 → 只留最大输入 → 最简格式，任一成功即可
        for (int mode = 0; mode < 3; mode++) {
            MediaCodec candidate = null;
            try {
                MediaFormat format = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT);
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
                if (mode == 0) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    }
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
                } else if (mode == 1) {
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
                }
                candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                candidate.configure(format, surface, null, 0);
                candidate.start();
                codec = candidate;
                appendLog("解码器已启动 " + codec.getName() + " mode=" + mode
                        + " SPS=" + sps.length + " PPS=" + pps.length);
                startOutputThreadLocked();
                return;
            } catch (Exception e) {
                appendLog("解码器启动失败 mode=" + mode + ": " + e);
                if (candidate != null) {
                    try {
                        candidate.release();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        errorStatus = "解码器启动失败，点「日志」看原因";
    }

    private void startOutputThreadLocked() {
        outputRunning = true;
        final MediaCodec activeCodec = codec;
        outputThread = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (outputRunning) {
                try {
                    int index = activeCodec.dequeueOutputBuffer(info, 10000);
                    if (index >= 0) {
                        activeCodec.releaseOutputBuffer(index, true);
                        renderedFrames++;
                        if (!firstRendered) {
                            firstRendered = true;
                            appendLog("第一帧已渲染，出画面了");
                            runOnUiThread(() -> handler.postDelayed(
                                    () -> setMenuVisible(false), 2000));
                        }
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        android.media.MediaFormat fmt = activeCodec.getOutputFormat();
                        appendLog("实际出图=" + fmt.getInteger(android.media.MediaFormat.KEY_WIDTH)
                                + "x" + fmt.getInteger(android.media.MediaFormat.KEY_HEIGHT)
                                + "（请求 " + WIDTH + "x" + HEIGHT + "）格式=" + fmt);
                    }
                } catch (IllegalStateException e) {
                    break; // codec 已释放
                } catch (Exception e) {
                    appendLog("解码输出异常: " + e);
                    break;
                }
            }
        }, "codec-output");
        outputThread.setDaemon(true);
        outputThread.start();
    }

    private void releaseCodecLocked() {
        outputRunning = false;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = null;
        }
    }

    /** 从 AnnexB 里抽指定类型的 NAL（含 4 字节起始码），找不到返回 null。 */
    private static byte[] extractNal(byte[] annexB, int nalType) {
        int limit = Math.min(annexB.length - 4, 256 * 1024);
        for (int i = 0; i < limit; i++) {
            int nalPos = startCodeNalPos(annexB, i);
            if (nalPos < 0 || nalPos >= annexB.length) continue;
            if ((annexB[nalPos] & 0x1F) != nalType) continue;
            int end = annexB.length;
            for (int j = nalPos; j < annexB.length - 3; j++) {
                if (startCodeNalPos(annexB, j) >= 0) {
                    end = j;
                    break;
                }
            }
            byte[] out = new byte[4 + (end - nalPos)];
            out[3] = 1;
            System.arraycopy(annexB, nalPos, out, 4, end - nalPos);
            return out;
        }
        return null;
    }

    private static int startCodeNalPos(byte[] data, int i) {
        if (i + 3 >= data.length) return -1;
        if (data[i] != 0 || data[i + 1] != 0) return -1;
        if (data[i + 2] == 1) return i + 3;
        if (data[i + 2] == 0 && data[i + 3] == 1) return i + 4;
        return -1;
    }

    // ---------- 状态/日志/UI 小工具 ----------

    // ---------- 触控/鼠标（Moonlight 原版手势） ----------
    // 触控板模式：单指滑动移光标；单指轻点=左键；按住一指+第二指轻点=右键（双指轻点亦可）；
    //   长按约0.5秒后滑动=按住左键拖拽（双击后按住滑动同样拖拽）；双指上下滑动=滚轮；
    //   三指轻点=呼出/收起键盘。
    // 触摸屏模式：点哪光标到哪并左键；点住滑动=拖拽；长按=右键；双指滑动=滚轮；三指轻点=键盘。
    // 双模式（自研/星核）共用本状态机，走 StreamControl 接口。
    private float lastX, lastY, downX, downY;
    private long downMs;
    private boolean movedFar;
    private boolean leftDown;
    private float lastScrollY;
    private float scrollAccum;
    private boolean scrolled;
    private int maxPointers;
    private boolean rightFired;
    private boolean longPressFired;
    private boolean ignoreGesture;
    private int primaryPointerId = -1;
    private long lastTapUpMs;
    private float lastTapX, lastTapY;
    private long lastMoveSentMs;
    private float pendingDx, pendingDy;
    private final Runnable longPressRunnable = () -> {
        if (ignoreGesture || maxPointers != 1 || movedFar || session == null) return;
        longPressFired = true;
        if (inputMode == MODE_TOUCH) {
            click(3); // 触摸屏长按=右键（左键未发出，不会误点）
            appendLog("手势：触摸屏长按=右键");
        } else {
            session.mouseButton(true, 1); leftDown = true; // 触控板长按=按住左键，滑动即拖拽
            appendLog("手势：触控板长按=按住左键拖拽");
        }
    };

    private boolean onStreamTouch(View view, MotionEvent e) {
        // 手柄模式锁定：覆盖层已吞触摸，这里再兜底，绝不触发鼠标/切模式
        if (inputMode == MODE_GAMEPAD) return true;
        if (session == null) return true;
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float x = e.getX(), y = e.getY();
                // 点屏幕上边缘呼出菜单（不发给电脑，整段手势忽略）
                if (y < dp(28)) {
                    ignoreGesture = true;
                    setMenuVisible(true);
                    return true;
                }
                ignoreGesture = false;
                downX = lastX = x; downY = lastY = y;
                downMs = System.currentTimeMillis();
                movedFar = false; scrolled = false; rightFired = false;
                longPressFired = false; maxPointers = 1; scrollAccum = 0;
                primaryPointerId = e.getPointerId(0);
                handler.removeCallbacks(longPressRunnable);
                handler.postDelayed(longPressRunnable, 500);
                if (inputMode == MODE_TOUCH) {
                    sendAbs(x, y); // 点哪到哪；左键等轻点松开或拖动开始再发，长按走右键
                } else if (downMs - lastTapUpMs < 350
                        && Math.abs(x - lastTapX) + Math.abs(y - lastTapY) < dp(48)) {
                    // 双击后按住：立即按住左键，滑动拖拽；快速松开即第二次点击（双击）
                    handler.removeCallbacks(longPressRunnable);
                    session.mouseButton(true, 1); leftDown = true;
                    longPressFired = true;
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (ignoreGesture) return true;
                maxPointers = Math.max(maxPointers, e.getPointerCount());
                handler.removeCallbacks(longPressRunnable);
                if (e.getPointerCount() >= 2) {
                    lastScrollY = centroidY(e);
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (ignoreGesture) return true;
                if (e.getPointerCount() >= 2) {
                    if (maxPointers < 3) { // 三指手势不滚动
                        float cy = centroidY(e);
                        scrollAccum += (cy - lastScrollY) * 2f;
                        lastScrollY = cy;
                        int amount = (int) scrollAccum;
                        if (amount != 0) {
                            session.mouseScroll(amount);
                            scrollAccum -= amount;
                            if (Math.abs(amount) >= 8) scrolled = true;
                        }
                    }
                    break;
                }
                int idx = e.findPointerIndex(primaryPointerId);
                if (idx < 0) idx = 0;
                float x = e.getX(idx), y = e.getY(idx);
                if (Math.abs(x - downX) + Math.abs(y - downY) > dp(12)) {
                    if (!movedFar) {
                        movedFar = true;
                        handler.removeCallbacks(longPressRunnable);
                        // 触摸屏点住滑动=拖拽：移动开始才按下左键
                        if (inputMode == MODE_TOUCH && !leftDown && !longPressFired) {
                            sendAbs(downX, downY);
                            session.mouseButton(true, 1); leftDown = true;
                        }
                    }
                }
                if (inputMode == MODE_TOUCH) {
                    sendAbs(x, y);
                } else {
                    float speed = MOUSE_SPEEDS[mouseSpeedIdx];
                    pendingDx += (x - lastX) * speed;
                    pendingDy += (y - lastY) * speed;
                    long now = System.currentTimeMillis();
                    if (now - lastMoveSentMs >= 8
                            && (Math.abs(pendingDx) >= 1 || Math.abs(pendingDy) >= 1)) {
                        int dx = Math.round(pendingDx);
                        int dy = Math.round(pendingDy);
                        session.mouseMoveRel(dx, dy);
                        pendingDx -= dx; pendingDy -= dy; lastMoveSentMs = now;
                    }
                }
                lastX = x; lastY = y;
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (ignoreGesture) return true;
                // 按住一指、第二指轻点=右键（Moonlight 原版）；双指同落同起在 ACTION_UP 处理
                long held = System.currentTimeMillis() - downMs;
                if (maxPointers == 2 && !scrolled && !rightFired && held < 600) {
                    click(3);
                    rightFired = true;
                    appendLog("手势：按住+第二指轻点=右键");
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(longPressRunnable);
                if (ignoreGesture) { ignoreGesture = false; break; }
                if (Math.abs(pendingDx) >= 1 || Math.abs(pendingDy) >= 1) {
                    session.mouseMoveRel(Math.round(pendingDx), Math.round(pendingDy));
                }
                pendingDx = 0; pendingDy = 0;
                boolean wasLeftDown = leftDown;
                if (leftDown) { session.mouseButton(false, 1); leftDown = false; }
                long held = System.currentTimeMillis() - downMs;
                if (action != MotionEvent.ACTION_UP) break;
                if (maxPointers >= 3) {
                    // 三指轻点=键盘（Moonlight 原版，非中键）
                    if (!scrolled && held < 600) {
                        setKeyboardOpen(!keyboardOpen);
                        appendLog("手势：三指轻点=" + (keyboardOpen ? "呼出键盘" : "收起键盘"));
                    }
                } else if (maxPointers == 2) {
                    if (!rightFired && !scrolled && held < 400) {
                        click(3); // 双指轻点=右键（兼容手势）
                        appendLog("手势：双指轻点=右键");
                    }
                } else if (!movedFar && !longPressFired && !wasLeftDown && held < 500) {
                    click(1); // 单指轻点=左键（触摸屏已先把光标移到点处）
                    lastTapUpMs = System.currentTimeMillis();
                    lastTapX = downX; lastTapY = downY;
                }
                maxPointers = 0;
                break;
            }
        }
        return true;
    }

    private float centroidY(MotionEvent e) {
        float sum = 0;
        for (int i = 0; i < e.getPointerCount(); i++) sum += e.getY(i);
        return sum / e.getPointerCount();
    }

    private void showGestureHelp() {
        new AlertDialog.Builder(this)
                .setTitle("手势说明（Moonlight 原版）")
                .setMessage("【触控板】\n"
                        + "单指滑动：移动光标\n"
                        + "单指轻点：左键\n"
                        + "按住一指 + 第二指轻点：右键（双指轻点也可以）\n"
                        + "长按约0.5秒后滑动：按住左键拖拽\n"
                        + "双击后按住滑动：拖拽\n"
                        + "双指上下滑动：滚轮滚动\n"
                        + "三指轻点：呼出/收起键盘\n\n"
                        + "【触摸屏】\n"
                        + "轻点：光标到该处并左键\n"
                        + "点住滑动：拖拽\n"
                        + "长按：右键\n"
                        + "双指上下滑动：滚轮滚动\n"
                        + "三指轻点：呼出/收起键盘\n\n"
                        + "画面为完整等比显示，不裁切。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void click(int button) {
        session.mouseButton(true, button);
        handler.postDelayed(() -> { if (session != null) session.mouseButton(false, button); }, 60);
    }

    private void sendAbs(float x, float y) {
        int w = surfaceView.getWidth(), h = surfaceView.getHeight();
        if (w <= 0 || h <= 0) return;
        int ax = Math.round(x / w * (WIDTH - 1));
        int ay = Math.round(y / h * (HEIGHT - 1));
        session.mouseMoveAbs(ax, ay, WIDTH, HEIGHT);
    }

    private void updateStatus() {
        long now = System.currentTimeMillis();
        long elapsed = Math.max(1, now - lastStatsMs);
        long fps = (renderedFrames - lastRenderedSnapshot) * 1000 / elapsed;
        lastRenderedSnapshot = renderedFrames;
        lastStatsMs = now;

        if (!firstRendered && session != null && session.isControlConnected()) {
            session.requestIdrThrottled(); // 等首帧期间周期要 IDR
        }

        StringBuilder sb = new StringBuilder();
        if (errorStatus != null) {
            sb.append(errorStatus);
        } else if (firstRendered) {
            sb.append("已出画面");
            if (!appTitle.isEmpty()) sb.append(" · ").append(appTitle);
            sb.append(" · ").append(fps).append("fps");
        } else {
            sb.append(sessionStatus);
        }
        if (session != null) {
            sb.append(" · 包").append(session.videoPackets())
                    .append(" 帧").append(session.videoFrames())
                    .append(" 丢").append(session.videoDropped())
                    .append(" 音频包").append(session.audioPackets());
        }
        statusView.setText(sb.toString());
    }

    private void appendLog(String line) {
        Log.i("MiracleStream", line);
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            if (logView == null) return;
            logView.append("[" + time + "] " + line + "\n");
            if (logView.length() > 40000) {
                logView.setText(logView.getText().subSequence(20000, logView.length()));
            }
            if (logPanel.getVisibility() == View.VISIBLE) {
                logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
            }
        });
    }


    // ---------- 输入模式 / 声音 ----------

    /** 星核模式不支持的功能：弹说明、不执行假动作。返回 true 表示已拦截。 */
    private boolean gsUnsupported(String feature) {
        if (!gsMode) return false;
        Toast.makeText(this, "星核模式不支持" + feature + "，连自研主机才有",
                Toast.LENGTH_LONG).show();
        appendLog("星核模式不支持" + feature + "（连自研主机才有）");
        pokeMenu();
        return true;
    }

    private void setInputMode(int mode) {
        if (gsMode && mode == MODE_GAMEPAD) mode = MODE_MOUSE; // 星核无虚拟手柄，兜底
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD && mode != MODE_GAMEPAD) {
            gamepadOverlay.setEditMode(false);
            gamepadOverlay.resetState(); // 先发中立帧再切走，防主机端粘键
        }
        inputMode = mode;
        // 星核模式不写存档：强制鼠标/临时切换不覆盖自研模式的手柄偏好
        if (!gsMode) {
            getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("inputMode", mode).apply();
        }
        if (gamepadOverlay != null) {
            gamepadOverlay.setVisibility(mode == MODE_GAMEPAD ? View.VISIBLE : View.GONE);
        }
        for (int i = 0; i < modeButtons.length; i++) {
            if (modeButtons[i] != null) {
                GradientDrawable chip = i == mode
                        ? new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                                new int[]{Color.rgb(45, 212, 191), Color.rgb(16, 140, 96)})
                        : new GradientDrawable();
                if (i != mode) {
                    chip.setColor(Color.argb(140, 44, 57, 76));
                    chip.setStroke(dp(1), Color.argb(90, 110, 130, 160));
                }
                chip.setCornerRadius(dp(999));
                modeButtons[i].setBackground(chip);
            }
        }
        appendLog("输入模式=" + (mode == MODE_GAMEPAD
                ? "虚拟手柄（已锁定，点按键外不切键鼠；☰呼出菜单切换）"
                : mode == MODE_TOUCH ? "触摸屏（点哪到哪，长按右键，三指轻点键盘）"
                : "触控板（滑动移光标，轻点左键，按住+第二指轻点右键，长按拖拽，双指滚动，三指轻点键盘）"));
    }

    private void toggleMuted() {
        muted = !muted;
        getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("muted", muted).apply();
        if (session != null) session.setMuted(muted);
        refreshMenuLabels();
        appendLog("声音=" + (muted ? "静音" : "开"));
    }

    private void refreshMenuLabels() {
        String mark = gsMode ? "✕" : ""; // 星核不支持项带 ✕，点了弹说明
        if (soundButton != null) soundButton.setText((muted ? "🔇 声音:关" : "🔊 声音:开") + mark);
        if (micButton != null) micButton.setText((micOn ? "🎤 麦克风:开" : "🎤 麦克风:关") + mark);
        if (clipboardButton != null) {
            clipboardButton.setText((clipboardAuto ? "📋 剪贴板:自动" : "📋 剪贴板") + mark);
        }
    }

    // ---------- 电脑主机程序通道（HelperClient） ----------
    // HelperClient 界面适配接口（已与 HelperClient 实现对齐）：
    //   new HelperClient(String host, String token, Probe.Logger logger, Callback cb)
    //   token = 电脑主机程序显示的配对码/口令（与 MainActivity 配对共用一份，存 prefs helper/token）
    //   void sendFile(String fileName, byte[] data)
    //   void listFiles()                       -> cb.onFileList(List<String> 电脑端文件名)
    //   void downloadFile(String name, File destFile)
    //   void getClipboard()                    -> cb.onClipboardText(String)
    //   void setClipboard(String text)
    //   void micStart(int sampleRate) / micSendPcm(byte[] pcm16le, int length) / micStop()
    //   void power(String action)              // "shutdown" / "restart"
    //   void ping()
    //   Callback: onResult(String action, boolean ok, String message)
    //             onFileList(List<String> files) / onClipboardText(String text)
    //   约定：方法内部自开线程异步执行、不阻塞 UI；回调可在任意线程（本文件自行切 UI 线程）。
    //   传输走自研协议控制通道 TCP 47990（与 Protocol.TCP_CONTROL_PORT 一致）。
    private final HelperClient.Callback helperCallback = new HelperClient.Callback() {
        @Override
        public void onResult(String action, boolean ok, String message) {
            appendLog("主机通道 " + action + (ok ? " 成功 " : " 失败 ") + message);
            runOnUiThread(() -> Toast.makeText(StreamActivity.this,
                    (ok ? "" : "失败：") + message, Toast.LENGTH_SHORT).show());
        }

        @Override
        public void onRoute(String routeLabel, String routeHost) {
            transferRoute = routeLabel;
            appendLog("文件/主机通道路线：" + routeLabel + " " + routeHost);
            if ("局域网直连".equals(routeLabel)) {
                getSharedPreferences("route", MODE_PRIVATE).edit()
                        .putString("lanHost", routeHost).apply();
            }
            runOnUiThread(() -> updateTransferText(-1, -1, -1, -1));
        }

        @Override
        public void onFileList(List<String> files) {
            runOnUiThread(() -> showRemoteFileList(files));
        }

        @Override
        public void onClipboardText(String text) {
            if (text == null) return;
            runOnUiThread(() -> {
                if (!text.equals(lastSyncedClipboard)) {
                    lastSyncedClipboard = text;
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("miracle-clip", text));
                    appendLog("剪贴板已从电脑同步到手机（" + text.length() + " 字）");
                }
                if (expectingClipboardPull) {
                    expectingClipboardPull = false;
                    Toast.makeText(StreamActivity.this,
                            "已拉取电脑剪贴板", Toast.LENGTH_SHORT).show();
                }
            });
        }
    };

    /** 拿到可用 HelperClient；没填口令时弹设置框并返回 false。 */
    private boolean ensureHelper() {
        String token = getSharedPreferences("helper", MODE_PRIVATE)
                .getString("token", "").trim();
        if (token.isEmpty()) {
            Toast.makeText(this, "先填电脑主机程序显示的配对码/口令", Toast.LENGTH_LONG).show();
            showTokenDialog();
            return false;
        }
        // 路由候选：记住的局域网地址 + 当前会话地址 + 记住的远程地址。
        // HelperClient 自动局域网优先（同一 WiFi 高速直传），不通切远程。
        java.util.List<String> candidates = new java.util.ArrayList<>();
        String lanHost = getSharedPreferences("route", MODE_PRIVATE)
                .getString("lanHost", "").trim();
        if (lanHost.isEmpty()) {
            String probeIp = getSharedPreferences("probe", MODE_PRIVATE)
                    .getString("ip", "").trim();
            if (HelperClient.looksLan(probeIp)) lanHost = probeIp;
        }
        if (!lanHost.isEmpty()) candidates.add(lanHost);
        if (!host.isEmpty() && !candidates.contains(host)) candidates.add(host);
        String remoteHost = getSharedPreferences("remote", MODE_PRIVATE)
                .getString("host", "").trim();
        if (!remoteHost.isEmpty() && !candidates.contains(remoteHost)) {
            candidates.add(remoteHost);
        }
        String key = token + "|" + candidates;
        if (helper == null || !key.equals(helperKey)) {
            helperToken = token;
            helperKey = key;
            helper = new HelperClient(candidates, token, this::appendLog,
                    helperCallback);
            appendLog("主机通道已创建 候选地址=" + candidates
                    + "（局域网优先，不通自动切远程）");
        }
        return true;
    }

    private void showTokenDialog() {
        EditText input = new EditText(this);
        input.setHint("电脑主机程序上显示的配对码/口令");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setText(getSharedPreferences("helper", MODE_PRIVATE).getString("token", ""));
        new AlertDialog.Builder(this)
                .setTitle("配对口令")
                .setMessage("和电脑端主机程序里显示的配对码/口令填一样，文件互传、剪贴板、"
                        + "麦克风、远程关机都走它鉴权。")
                .setView(input)
                .setPositiveButton("保存并测试连接", (d, w) -> {
                    String token = input.getText().toString().trim();
                    getSharedPreferences("helper", MODE_PRIVATE).edit()
                            .putString("token", token).apply();
                    helper = null;
                    helperKey = "";
                    if (ensureHelper()) {
                        helper.ping();
                        Toast.makeText(this, "口令已保存，正在测试连接…",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 文件互传 ----------

    /** 手柄外观：按钮颜色 / 透明度 / 立体深度，拖动即时预览并保存；
     *  键位位置在「手柄按键」编辑模式里拖拽挪动。 */
    private void showGamepadAppearanceDialog() {
        final String[] colorNames = {"跟随皮肤", "绿色", "蓝色", "红色", "紫色", "橙色", "白色"};
        final int[] colorValues = {0, Color.rgb(46, 204, 113), Color.rgb(52, 120, 246),
                Color.rgb(235, 70, 70), Color.rgb(160, 90, 240),
                Color.rgb(245, 150, 40), Color.rgb(235, 238, 242)};
        int curColor = gamepadOverlay.btnColor();
        int colorIdx = 0;
        for (int i = 0; i < colorValues.length; i++) {
            if (colorValues[i] == curColor) colorIdx = i;
        }
        final int[] chosenColor = {colorIdx};

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(8), pad, 0);

        TextView colorLabel = new TextView(this);
        colorLabel.setText("按钮颜色：" + colorNames[colorIdx]);
        colorLabel.setTextSize(15);
        box.addView(colorLabel);
        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < colorNames.length; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(colorNames[i]);
            b.setTextSize(12);
            b.setAllCaps(false);
            b.setOnClickListener(v -> {
                chosenColor[0] = idx;
                colorLabel.setText("按钮颜色：" + colorNames[idx]);
                applyAppearance(colorValues[idx], -1, -1);
            });
            colorRow.addView(b, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        box.addView(colorRow);

        TextView alphaLabel = new TextView(this);
        alphaLabel.setTextSize(15);
        box.addView(alphaLabel);
        SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(80); // 20%..100%
        alphaBar.setProgress(Math.round(gamepadOverlay.btnAlpha() * 100) - 20);
        alphaLabel.setText("透明度：" + (alphaBar.getProgress() + 20) + "%");
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                alphaLabel.setText("透明度：" + (progress + 20) + "%");
                if (fromUser) applyAppearance(-1, (progress + 20) / 100f, -1);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        box.addView(alphaBar);

        TextView depthLabel = new TextView(this);
        depthLabel.setTextSize(15);
        box.addView(depthLabel);
        SeekBar depthBar = new SeekBar(this);
        depthBar.setMax(100);
        depthBar.setProgress(Math.round(gamepadOverlay.btnDepth() * 100));
        depthLabel.setText("立体深度：" + depthBar.getProgress() + "%");
        depthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                depthLabel.setText("立体深度：" + progress + "%");
                if (fromUser) applyAppearance(-1, -1, progress / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        box.addView(depthBar);

        TextView hint = new TextView(this);
        hint.setText("键位位置：菜单「手柄按键」进入编辑模式，拖动任意按键挪位置，松手自动保存。");
        hint.setTextSize(13);
        box.addView(hint);

        // 预览：切到手柄模式让覆盖层露出来（菜单已收起）
        setInputMode(MODE_GAMEPAD);
        new AlertDialog.Builder(this)
                .setTitle("手柄外观（" + gamepadOverlay.skinName() + " 皮肤）")
                .setView(box)
                .setPositiveButton("完成", null)
                .setNeutralButton("拖拽挪键位", (d, w) -> {
                    gamepadOverlay.setEditMode(true);
                    floatButton.setVisibility(View.GONE);
                    Toast.makeText(this, "拖动按键改位置，点右上「完成」保存",
                            Toast.LENGTH_LONG).show();
                })
                .show();
    }

    /** color=-1/alpha<0/depth<0 表示该项不变。 */
    private void applyAppearance(int color, float alpha, float depth) {
        gamepadOverlay.setAppearance(
                color >= 0 || color == 0 ? color : gamepadOverlay.btnColor(),
                alpha >= 0 ? alpha : gamepadOverlay.btnAlpha(),
                depth >= 0 ? depth : gamepadOverlay.btnDepth());
    }

    private void showFileDialog() {
        if (!ensureHelper()) return;
        new AlertDialog.Builder(this)
                .setTitle("文件互传")
                .setMessage("同一 WiFi 自动走局域网高速直传；"
                        + "不在同一 WiFi 自动走远程连接。")
                .setItems(new String[]{"发送文件到电脑", "从电脑接收文件"}, (d, which) -> {
                    if (which == 0) {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        startActivityForResult(intent, REQ_PICK_FILE);
                    } else {
                        Toast.makeText(this, "正在拉电脑文件列表…", Toast.LENGTH_SHORT).show();
                        helper.listFiles();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRemoteFileList(List<String> files) {
        if (files == null || files.isEmpty()) {
            Toast.makeText(this, "电脑端没有可接收的文件", Toast.LENGTH_LONG).show();
            return;
        }
        String[] names = files.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("点文件接收到手机")
                .setItems(names, (d, which) -> {
                    if (!ensureHelper()) return;
                    String name = names[which];
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = getFilesDir();
                    // 防路径穿越：只取文件名部分
                    String safe = new File(name).getName();
                    File dest = new File(dir, safe);
                    appendLog("接收文件 " + safe + " -> " + dest.getAbsolutePath());
                    showTransferProgress("正在接收 " + safe);
                    helper.downloadFile(name, dest,
                            (done, total, percent, bps) ->
                                    runOnUiThread(() -> updateTransferText(
                                            done, total, percent, bps)),
                            transferCallback());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        if (!ensureHelper()) return;
        Uri uri = data.getData();
        Thread t = new Thread(() -> {
            try {
                String name = queryDisplayName(uri);
                long size = querySize(uri);
                appendLog("发送文件 " + name + "（" + size + " 字节）到电脑");
                runOnUiThread(() -> showTransferProgress("正在发送 " + name));
                if (size >= 0) {
                    InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new IllegalStateException("打不开这个文件");
                    helper.sendStream(name, size, in,
                            (done, total, percent, bps) ->
                                    runOnUiThread(() -> updateTransferText(
                                            done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override
                                public void onSuccess(String message) {
                                    closeQuietly(in);
                                    finishTransfer(true, message);
                                }

                                @Override
                                public void onError(String message) {
                                    closeQuietly(in);
                                    finishTransfer(false, message);
                                }
                            });
                } else {
                    // 拿不到大小才整读内存（32MB 上限），正常文件走流式不限大小
                    byte[] bytes = readAllBytes(uri);
                    helper.sendFile(name, bytes);
                }
            } catch (Exception e) {
                appendLog("发送文件失败: " + e.getMessage());
                finishTransfer(false, "发送失败：" + e.getMessage());
            }
        }, "file-send");
        t.setDaemon(true);
        t.start();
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
        try {
            in.close();
        } catch (Exception ignored) {
        }
    }

    // ---------- 传输进度弹窗（路线 + 进度 + 速度） ----------

    private HelperClient.SimpleCallback transferCallback() {
        return new HelperClient.SimpleCallback() {
            @Override
            public void onSuccess(String message) {
                finishTransfer(true, message);
            }

            @Override
            public void onError(String message) {
                finishTransfer(false, message);
            }
        };
    }

    private void showTransferProgress(String title) {
        dismissTransfer();
        transferRoute = "";
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        transferText = new TextView(this);
        transferText.setText("正在选择路线：优先局域网直连，不通自动切远程…");
        transferText.setTextSize(15);
        box.addView(transferText);
        transferBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        transferBar.setMax(100);
        transferBar.setProgress(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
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
                ? "正在选择路线：优先局域网直连，不通自动切远程…"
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
            eta = " · 还需约 " + (sec >= 60 ? (sec / 60) + " 分 " + (sec % 60) + " 秒"
                    : sec + " 秒");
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
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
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

    private byte[] readAllBytes(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("打不开这个文件");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_SEND_FILE_BYTES) {
                    throw new IllegalStateException("文件超过 32MB，暂不支持发送");
                }
            }
            return out.toByteArray();
        }
    }

    // ---------- 剪贴板同步 ----------

    private final Runnable clipboardPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!clipboardAuto || finishingSession || gsMode) return;
            if (ensureHelperQuiet()) {
                String local = readLocalClipboard();
                if (local != null && !local.equals(lastSyncedClipboard)) {
                    lastSyncedClipboard = local;
                    helper.setClipboard(local);
                    appendLog("剪贴板已从手机同步到电脑（" + local.length() + " 字）");
                }
                helper.getClipboard();
            }
            handler.postDelayed(this, 2500);
        }
    };

    /** 轮询用：没口令不弹窗打扰。 */
    private boolean ensureHelperQuiet() {
        String token = getSharedPreferences("helper", MODE_PRIVATE)
                .getString("token", "").trim();
        if (token.isEmpty()) return false;
        return ensureHelper();
    }

    private void startClipboardPoll() {
        handler.removeCallbacks(clipboardPollRunnable);
        handler.postDelayed(clipboardPollRunnable, 800);
    }

    private String readLocalClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                return text == null ? null : text.toString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void showClipboardDialog() {
        String[] items = {
                "自动同步：" + (clipboardAuto ? "开（点此关闭）" : "关（点此开启）"),
                "手机剪贴板发到电脑",
                "电脑剪贴板拉到手机"};
        new AlertDialog.Builder(this)
                .setTitle("剪贴板同步")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        clipboardAuto = !clipboardAuto;
                        getSharedPreferences("helper", MODE_PRIVATE).edit()
                                .putBoolean("clipboardAuto", clipboardAuto).apply();
                        refreshMenuLabels();
                        if (clipboardAuto) {
                            if (ensureHelper()) {
                                startClipboardPoll();
                                Toast.makeText(this, "剪贴板自动同步已开",
                                        Toast.LENGTH_SHORT).show();
                            } else {
                                clipboardAuto = false;
                                refreshMenuLabels();
                            }
                        } else {
                            handler.removeCallbacks(clipboardPollRunnable);
                            Toast.makeText(this, "剪贴板自动同步已关",
                                    Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 1) {
                        if (!ensureHelper()) return;
                        String local = readLocalClipboard();
                        if (local == null || local.isEmpty()) {
                            Toast.makeText(this, "手机剪贴板是空的", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        lastSyncedClipboard = local;
                        helper.setClipboard(local);
                        Toast.makeText(this, "已发送到电脑", Toast.LENGTH_SHORT).show();
                    } else {
                        if (!ensureHelper()) return;
                        expectingClipboardPull = true;
                        helper.getClipboard();
                        Toast.makeText(this, "正在拉取…", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 麦克风上行 ----------

    private void toggleMic() {
        if (micOn) {
            stopMic();
            Toast.makeText(this, "麦克风已关", Toast.LENGTH_SHORT).show();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},
                    REQ_MIC_PERMISSION);
            return;
        }
        startMic();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_PERMISSION) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startMic();
            } else {
                Toast.makeText(this, "没给录音权限，麦克风开不了", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startMic() {
        if (micOn) return;
        if (!ensureHelper()) return;
        int minBuf = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, 640 * 4);
        try {
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize);
        } catch (SecurityException e) {
            Toast.makeText(this, "录音权限被拒", Toast.LENGTH_LONG).show();
            return;
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            Toast.makeText(this, "麦克风初始化失败", Toast.LENGTH_LONG).show();
            audioRecord.release();
            audioRecord = null;
            return;
        }
        helper.micStart(MIC_SAMPLE_RATE);
        audioRecord.startRecording();
        micOn = true;
        refreshMenuLabels();
        appendLog("麦克风已开 " + MIC_SAMPLE_RATE + "Hz PCM 上行（建议戴耳机防回声）");
        Toast.makeText(this, "麦克风已开，建议戴耳机", Toast.LENGTH_SHORT).show();
        micThread = new Thread(() -> {
            byte[] buf = new byte[640]; // 20ms
            while (micOn && audioRecord != null) {
                int n = audioRecord.read(buf, 0, buf.length);
                if (n > 0 && helper != null) {
                    helper.micSendPcm(Arrays.copyOf(buf, n), n);
                } else if (n < 0) {
                    appendLog("麦克风读取异常 code=" + n);
                    break;
                }
            }
        }, "mic-uplink");
        micThread.setDaemon(true);
        micThread.start();
    }

    private void stopMic() {
        if (!micOn && audioRecord == null) return;
        micOn = false;
        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (Exception ignored) {
            }
            audioRecord.release();
            audioRecord = null;
        }
        if (helper != null) helper.micStop();
        refreshMenuLabels();
        appendLog("麦克风已关");
    }

    // ---------- 远程关机/重启（二次确认） ----------

    private void confirmPower(String action, String label) {
        if (!ensureHelper()) return;
        new AlertDialog.Builder(this)
                .setTitle("远程" + label)
                .setMessage("确定要让电脑" + label + "吗？串流会立刻断开。")
                .setPositiveButton("继续", (d, w) -> new AlertDialog.Builder(this)
                        .setTitle("再次确认")
                        .setMessage("电脑将立即" + label + "，没保存的东西会丢。真的" + label + "？")
                        .setPositiveButton("确认" + label, (d2, w2) -> {
                            helper.power(action);
                            appendLog("已发送远程" + label + "指令 action=" + action);
                            Toast.makeText(this, "已发送" + label + "指令",
                                    Toast.LENGTH_LONG).show();
                        })
                        .setNegativeButton("取消", null)
                        .show())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 退出/切后台统一清理：麦克风、剪贴板轮询、手柄中立帧。幂等。 */
    private void cleanupExtras() {
        stopMic();
        handler.removeCallbacks(clipboardPollRunnable);
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD) {
            gamepadOverlay.resetState();
        }
    }

    // ---------- 菜单显隐 / 键盘 ----------

    private LinearLayout menuRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, 0);
        return row;
    }

    /** 菜单行按钮等宽，避免长标签溢出屏幕。 */
    private void equalizeRow(LinearLayout row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
            if (i > 0) lp.leftMargin = dp(8);
            child.setLayoutParams(lp);
        }
    }

    private void setMenuVisible(boolean visible) {
        runOnUiThread(() -> {
            View scroll = (View) menuPanel.getTag();
            scroll.setVisibility(visible ? View.VISIBLE : View.GONE);
            floatButton.setVisibility(visible ? View.GONE : View.VISIBLE);
            handler.removeCallbacks(hideMenuRunnable);
            if (visible) handler.postDelayed(hideMenuRunnable, 4000);
        });
    }

    /** 菜单有操作就重置自动隐藏计时。 */
    private void pokeMenu() {
        handler.removeCallbacks(hideMenuRunnable);
        handler.postDelayed(hideMenuRunnable, 4000);
    }

    private int currentPresetIdx() {
        int fps = getSharedPreferences("stream", MODE_PRIVATE).getInt("fps", 60);
        int br = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
        for (int i = 0; i < MainActivity.PRESET_NAMES.length; i++) {
            if (MainActivity.PRESET_FPS[i] == fps && MainActivity.PRESET_BR[i] == br) return i;
        }
        return 1; // 对不上档位按均衡显示，点一下切到清晰并落档
    }

    private String presetLabel() {
        return "画面效果:" + MainActivity.PRESET_NAMES[currentPresetIdx()];
    }

    private TextView menuGroupLabel(String s) {
        TextView label = new TextView(this);
        label.setText(s);
        label.setTextSize(12);
        label.setTextColor(Color.argb(200, 154, 168, 188));
        label.setPadding(dp(4), dp(10), 0, 0);
        return label;
    }

    private void setKeyboardOpen(boolean open) {
        keyboardOpen = open;
        specialKeyBar.setVisibility(View.VISIBLE);
        ((View) specialKeyBar.getTag()).setVisibility(open ? View.VISIBLE : View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (open) {
            keyboardCapture.requestFocus();
            imm.showSoftInput(keyboardCapture, InputMethodManager.SHOW_IMPLICIT);
            appendLog("键盘已打开，输入文字发送到电脑");
        } else {
            imm.hideSoftInputFromWindow(keyboardCapture.getWindowToken(), 0);
            stickyModifiers = 0;
            refreshModifierButtons();
            hideSystemBars();
        }
    }

    private void addSpecialKey(String label, int vk, int ignored) {
        specialKeyBar.addView(overlayButton(label, v -> {
            if (session != null) session.keyTap(vk, stickyModifiers);
            appendLog("按键 " + label + (stickyModifiers != 0 ? "（修饰=" + stickyModifiers + "）" : ""));
            stickyModifiers = 0;
            refreshModifierButtons();
        }));
    }

    private void addModifierKey(String label, int flag) {
        Button b = overlayButton(label, v -> {
            stickyModifiers ^= flag;
            refreshModifierButtons();
        });
        modifierButtons.put(flag, b);
        specialKeyBar.addView(b);
    }

    private void refreshModifierButtons() {
        for (java.util.Map.Entry<Integer, Button> e : modifierButtons.entrySet()) {
            boolean on = (stickyModifiers & e.getKey()) != 0;
            e.getValue().setBackgroundColor(on
                    ? Color.argb(200, 46, 140, 80) : Color.argb(120, 40, 90, 60));
        }
    }

    /** Android KeyEvent 键码 → Windows VK（协议笔记键码表）。找不到返回 0。 */
    static int androidToVk(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return 0x41 + (keyCode - KeyEvent.KEYCODE_A);
        }
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return 0x30 + (keyCode - KeyEvent.KEYCODE_0);
        }
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) {
            return 0x70 + (keyCode - KeyEvent.KEYCODE_F1);
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL: return 0x08;
            case KeyEvent.KEYCODE_TAB: return 0x09;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x0D;
            case KeyEvent.KEYCODE_ESCAPE: return 0x1B;
            case KeyEvent.KEYCODE_SPACE: return 0x20;
            case KeyEvent.KEYCODE_PAGE_UP: return 0x21;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 0x22;
            case KeyEvent.KEYCODE_MOVE_END: return 0x23;
            case KeyEvent.KEYCODE_MOVE_HOME: return 0x24;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x25;
            case KeyEvent.KEYCODE_DPAD_UP: return 0x26;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x27;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x28;
            case KeyEvent.KEYCODE_INSERT: return 0x2D;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x2E;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return 0xA0;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xA1;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 0xA2;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xA3;
            case KeyEvent.KEYCODE_ALT_LEFT: return 0xA4;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 0xA5;
            case KeyEvent.KEYCODE_META_LEFT: return 0x5B;
            case KeyEvent.KEYCODE_META_RIGHT: return 0x5C;
            case KeyEvent.KEYCODE_SEMICOLON: return 0xBA;
            case KeyEvent.KEYCODE_EQUALS: return 0xBB;
            case KeyEvent.KEYCODE_COMMA: return 0xBC;
            case KeyEvent.KEYCODE_MINUS: return 0xBD;
            case KeyEvent.KEYCODE_PERIOD: return 0xBE;
            case KeyEvent.KEYCODE_SLASH: return 0xBF;
            case KeyEvent.KEYCODE_GRAVE: return 0xC0;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 0xDB;
            case KeyEvent.KEYCODE_BACKSLASH: return 0xDC;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 0xDD;
            case KeyEvent.KEYCODE_APOSTROPHE: return 0xDE;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 0x14;
            default: return 0;
        }
    }

    static int metaToModifiers(KeyEvent e) {
        int m = 0;
        if (e.isShiftPressed()) m |= 0x01;
        if (e.isCtrlPressed()) m |= 0x02;
        if (e.isAltPressed()) m |= 0x04;
        if (e.isMetaPressed()) m |= 0x08;
        return m;
    }

    /** 承接系统键盘：IME 上屏文字走 UTF8_TEXT，退格/回车等走键盘包。 */
    private class KeyboardCaptureView extends View {
        KeyboardCaptureView(Context context) {
            super(context);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_FULLSCREEN;
            return new BaseInputConnection(this, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (session != null && text != null && text.length() > 0) {
                        // 单个换行按回车键发，其余整段 UTF8（含中文上屏）
                        if (text.length() == 1 && text.charAt(0) == '\n') {
                            session.keyTap(0x0D, stickyModifiers);
                            stickyModifiers = 0;
                            refreshModifierButtons();
                        } else {
                            session.sendUtf8Text(text.toString());
                        }
                    }
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (session != null) {
                        for (int i = 0; i < beforeLength; i++) session.keyTap(0x08, 0);
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    int vk = androidToVk(event.getKeyCode());
                    if (vk != 0 && session != null) {
                        if (event.getAction() == KeyEvent.ACTION_DOWN) {
                            session.keyEvent(vk, true, metaToModifiers(event) | stickyModifiers);
                        } else if (event.getAction() == KeyEvent.ACTION_UP) {
                            session.keyEvent(vk, false, metaToModifiers(event));
                        }
                        return true;
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            int vk = androidToVk(keyCode);
            if (vk != 0 && session != null) {
                session.keyEvent(vk, true, metaToModifiers(event) | stickyModifiers);
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public boolean onKeyUp(int keyCode, KeyEvent event) {
            int vk = androidToVk(keyCode);
            if (vk != 0 && session != null) {
                session.keyEvent(vk, false, metaToModifiers(event));
                return true;
            }
            return super.onKeyUp(keyCode, event);
        }
    }

    private Button overlayButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTextColor(Color.rgb(235, 240, 247));
        b.setAllCaps(false);
        GradientDrawable chip = new GradientDrawable();
        chip.setColor(Color.argb(140, 44, 57, 76));
        chip.setCornerRadius(dp(999));
        chip.setStroke(dp(1), Color.argb(90, 110, 130, 160));
        b.setBackground(chip);
        b.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(listener);
        return b;
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
