package com.miracle.stream;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.res.Configuration;
import android.util.Rational;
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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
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
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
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
 * 串流页：全屏横屏 SurfaceView + MediaCodec H.264 硬解低延迟，只连自研主机
 * （StreamSession，走 {@link StreamControl} 接口）。
 * 切出应用再回来（宽限期内）重建 Surface/解码器并请求关键帧恢复画面，不黑屏。
 * 分辨率读 stream/width,height（intent extra 优先，默认 2340x1080）完整等比显示不裁切不变形；
 * 单菜单一体：右上角悬浮按钮打开右侧半屏抽屉（快捷操作在面板顶部），点空白关闭；
 * 性能叠加（fps/码率/丢帧）由 stream/perfOverlay 控制；stream/viewOnly 观看模式禁用全部输入发送；
 * 画中画小窗时切后台不断开，非画中画切后台 5 秒宽限后断开防发热。
 * 菜单/按钮/开关全部长方形浮雕阴影（小圆角、渐变、投影），不用圆形/胶囊。
 */
public class StreamActivity extends Activity {
    static final String EXTRA_HOST = "host";
    static final String EXTRA_SESSION_URL = "sessionUrl"; // 旧参数保留兼容，新代码用 EXTRA_PAIRING_CODE
    static final String EXTRA_PAIRING_CODE = "pairingCode"; // 电脑主机程序显示的配对口令，鉴权用
    static final String EXTRA_APP_TITLE = "appTitle";
    static final String EXTRA_FPS = "fps";
    static final String EXTRA_BITRATE = "bitrateKbps";
    static final String EXTRA_REMOTE = "remote"; // true=5G/外网直连，false=局域网
    static final String EXTRA_WIDTH = "width"; // 可选：本次串流宽，优先于 prefs stream/width
    static final String EXTRA_HEIGHT = "height"; // 可选：本次串流高，优先于 prefs stream/height

    // 输入模式：菜单三选一。手柄模式锁定——覆盖层吞全部触摸，点按键外绝不切键鼠。
    static final int MODE_MOUSE = 0;
    static final int MODE_TOUCH = 1;
    static final int MODE_GAMEPAD = 2;
    private static final int REQ_PICK_FILE = 41;
    private static final int REQ_MIC_PERMISSION = 42;
    private static final int MIC_SAMPLE_RATE = 48000; // PCM16 单声道，VB-CABLE原生采样率，20ms=1920字节/帧
    private static final long MAX_SEND_FILE_BYTES = 32L * 1024 * 1024;

    // 本次串流分辨率（实例字段）：intent extra 优先，其次 prefs stream/width,height，默认 2340x1080
    private int WIDTH = 2340;
    private int HEIGHT = 1080;
    private int sessionFps = 60;
    private int sessionBitrateKbps = 14000;
    private boolean viewOnly; // stream/viewOnly：观看模式，禁用全部输入发送
    private boolean perfOverlayOn = true; // stream/perfOverlay：性能叠加显隐
    private boolean lowLatency = true; // stream/lowLatency：关时解码不设 KEY_LOW_LATENCY
    private boolean lockOnExit; // helper/lockOnExit：退出串流发 Win+L
    private boolean lockSent;
    private boolean remoteMuted; // 被控端静音本地状态记录（0xAD 切换，可能与电脑实际状态不同步）
    private boolean displayOff; // 隐私息屏本地状态记录
    private boolean displayRestoreSent;
    private boolean inPip;
    private boolean menuVisibleState = true;
    private boolean chromeSuppressed; // 手柄键位编辑时隐藏悬浮按钮，防挡「完成」
    private int currentTab;
    private final Button[] tabButtons = new Button[5];
    private final LinearLayout[] tabPages = new LinearLayout[5];
    private final Button[] fpsButtons = new Button[6];
    private final Button[] qualityButtons = new Button[5];
    private final Button[] resolutionButtons = new Button[3];
    private final Button[] displayModeButtons = new Button[3];
    // 0=不限制（按手机屏幕最高刷新率封顶，如 120Hz 屏最高 120 帧）
    private static final int[] FPS_CHOICES = {30, 60, 90, 120, 144, 0};
    private static final int[] QUALITY_KBPS = {0, 8000, 14000, 30000}; // 自动/高清/超清/原画，第5个为自定义
    private static final int[][] RESOLUTION_CHOICES = {{2340, 1080}, {1950, 900}, {1560, 720}};
    private View menuScrim; // 菜单打开时的全屏透明遮罩：点菜单外空白关闭
    private TextView perfOverlayView;
    private TextView trafficView;
    private Button viewOnlyButton;
    private Button perfButton;
    private Button lowLatencyButton;
    private Button lockButton;
    private Button remoteMuteButton;
    private Button displayButton;
    private Button deadzoneButton;
    private Button vibrateButton;
    private Button swapABButton;

    private StreamControl session;
    private boolean wasBackground; // 切出过应用：回来时重建解码恢复画面
    private String appTitle = "";
    private volatile boolean sessionStarted;
    private volatile boolean finishingSession;
    private volatile String sessionStatus = "正在连接…";
    private volatile String errorStatus;

    private SurfaceView surfaceView;
    // 虚拟光标：电脑光标在画面里太小/捕获不稳，手机端叠加绘制跟随位置
    private View cursorView;
    private final PointerPosition pointer = new PointerPosition();
    private int desktopW, desktopH;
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
    private Button gamepadLockButton;
    private boolean gamepadLocked = true;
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
    // 中档下，画面内指针与手指移动相同距离。
    private int mouseSpeedIdx = 1;
    private static final float[] MOUSE_SPEEDS = {0.6f, 1f, 1.5f};
    private static final String[] MOUSE_SPEED_LABELS = {"慢", "中", "快"};
    private FrameLayout rootLayout;
    private int displayMode; // 0完整等比 1铺满裁切 2拉伸铺满
    private Button displayModeButton;
    private boolean pickingFile;
    private final Runnable backgroundDisconnect = () -> {
        appendLog("切后台超过宽限期，断开串流防发热");
        stopAndFinish(true);
    };
    private LinearLayout menuPanel;
    private ScrollView menuScroll; // 右侧半屏抽屉容器
    private int drawerWidthPx;
    private boolean drawerShown; // 抽屉当前是否处于打开（或滑入中）状态
    private Button floatButton;
    private KeyboardCaptureView keyboardCapture;
    private boolean keyboardOpen;
    private int stickyModifiers; // Shift1 Ctrl2 Alt4 Meta8
    private Button mouseSpeedButton;
    private Button skinButton;
    private final Runnable hideMenuRunnable = () -> setMenuVisible(false);

    private volatile long renderedFrames;
    private volatile boolean firstRendered;
    private long fedFrames;
    private long droppedNoBuffer;
    private long droppedPreCodec;
    private long lastPreCodecLogMs;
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
        LanNetwork.init(this); // 局域网串流绕过 VPN 走 WiFi 物理网络
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 请求屏幕最高刷新率：默认可能停在 60Hz，120 帧串流被 vsync 砍半加延迟
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            float maxHz = d.getRefreshRate();
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                maxHz = Math.max(maxHz, m.getRefreshRate());
            }
            WindowManager.LayoutParams wlp = getWindow().getAttributes();
            wlp.preferredRefreshRate = maxHz;
            getWindow().setAttributes(wlp);
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) host = "";
        remote = getIntent().getBooleanExtra(EXTRA_REMOTE, false);
        String sessionUrl = getIntent().getStringExtra(EXTRA_SESSION_URL);
        String pairingCode = getIntent().getStringExtra(EXTRA_PAIRING_CODE);
        appTitle = getIntent().getStringExtra(EXTRA_APP_TITLE);
        if (appTitle == null) appTitle = "";
        SharedPreferences prefs = getSharedPreferences("stream", MODE_PRIVATE);
        mouseSpeedIdx = prefs.getInt("mouseSpeedIdx", 1);
        if (mouseSpeedIdx < 0 || mouseSpeedIdx > 2) mouseSpeedIdx = 1;
        inputMode = prefs.getInt("inputMode", MODE_MOUSE);
        if (inputMode < MODE_MOUSE || inputMode > MODE_GAMEPAD) inputMode = MODE_MOUSE;
        muted = prefs.getBoolean("muted", false);
        clipboardAuto = getSharedPreferences("helper", MODE_PRIVATE)
                .getBoolean("clipboardAuto", false);
        // 分辨率：intent extra 优先，否则 prefs stream/width,height，默认 2340x1080
        WIDTH = getIntent().getIntExtra(EXTRA_WIDTH, 0);
        HEIGHT = getIntent().getIntExtra(EXTRA_HEIGHT, 0);
        if (WIDTH <= 0) WIDTH = prefs.getInt("width", 2340);
        if (HEIGHT <= 0) HEIGHT = prefs.getInt("height", 1080);
        WIDTH = saneDimension(WIDTH, 2340);
        HEIGHT = saneDimension(HEIGHT, 1080);
        viewOnly = prefs.getBoolean("viewOnly", false);
        perfOverlayOn = prefs.getBoolean("perfOverlay", true);
        lowLatency = prefs.getBoolean("lowLatency", true);
        displayMode = prefs.getInt("displayMode", 0);
        if (displayMode < 0 || displayMode > 2) displayMode = 0;
        lockOnExit = getSharedPreferences("helper", MODE_PRIVATE)
                .getBoolean("lockOnExit", false);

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
                    surfaceReady = surface != null && surface.isValid();
                    maybeCreateCodecLocked();
                    feedPendingLocked();
                }
                appendLog("Surface 就绪");
                // 切回来 Surface 重建：主动要关键帧，画面尽快恢复不黑屏
                if (wasBackground && session != null) {
                    session.requestIdrThrottled();
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                appendLog("Surface 尺寸 " + w + "x" + h);
                // 切回前台时 Surface 可能已换新但没走 destroyed/created：
                // 发现 Surface 变了或失效就重建解码器，防黑屏
                synchronized (codecLock) {
                    Surface cur = holder.getSurface();
                    if (cur != surface || cur == null || !cur.isValid()) {
                        surface = cur;
                        surfaceReady = cur != null && cur.isValid();
                        releaseCodecLocked();
                        awaitingIdr = true;
                        pendingFrame = null;
                        maybeCreateCodecLocked();
                    }
                }
                if (wasBackground && session != null) {
                    session.requestIdrThrottled();
                }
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
            float scale = displayMode == 1
                    ? Math.max(w / (float) WIDTH, h / (float) HEIGHT)
                    : Math.min(w / (float) WIDTH, h / (float) HEIGHT);
            int vw = displayMode == 2 ? w : Math.round(WIDTH * scale);
            int vh = displayMode == 2 ? h : Math.round(HEIGHT * scale);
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
                if (viewOnly) return; // 观看模式不发手柄输入
                if (session != null) {
                    session.gamepadState(buttons, lx, ly, rx, ry, lt, rt);
                }
            }

            @Override
            public void onEditDone() {
                Toast.makeText(StreamActivity.this, "键位已保存", Toast.LENGTH_SHORT).show();
                appendLog("虚拟手柄键位已保存");
                chromeSuppressed = false;
                setMenuVisible(true);
            }
        });
        root.addView(gamepadOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        cursorView = new View(this) {
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path arrow = new Path();
            {
                fill.setColor(Color.WHITE);
                fill.setStyle(Paint.Style.FILL);
                fill.setShadowLayer(dp(3), dp(1), dp(2), Color.argb(160, 0, 0, 0));
                stroke.setColor(Color.BLACK);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(Math.max(1.5f, dp(1)));
                stroke.setStrokeJoin(Paint.Join.ROUND);
            }
            @Override
            protected void onDraw(Canvas canvas) {
                if (surfaceView == null || surfaceView.getWidth() <= 0) return;
                float x = surfaceView.getLeft() + (float) pointer.x * surfaceView.getWidth();
                float y = surfaceView.getTop() + (float) pointer.y * surfaceView.getHeight();
                float u = dp(1);
                arrow.reset();
                arrow.moveTo(x, y);
                arrow.lineTo(x, y + 19 * u);
                arrow.lineTo(x + 5.5f * u, y + 14 * u);
                arrow.lineTo(x + 8.5f * u, y + 21 * u);
                arrow.lineTo(x + 11.5f * u, y + 19.5f * u);
                arrow.lineTo(x + 8.5f * u, y + 13 * u);
                arrow.lineTo(x + 14 * u, y + 13 * u);
                arrow.close();
                canvas.drawPath(arrow, fill);
                canvas.drawPath(arrow, stroke);
            }
        };
        cursorView.setClickable(false);
        cursorView.setFocusable(false);
        root.addView(cursorView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 菜单抽屉：右侧半屏滑出面板，左侧串流画面可见；半透明深色、仅左侧圆角。
        // 打开后不自动隐藏，手动点「收起」才滑回右侧。
        menuPanel = new LinearLayout(this);
        menuPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable menuBg = new GradientDrawable();
        menuBg.setColor(0xfa101e33);
        float corner = dp(20);
        // 圆角顺序：左上、右上、右下、左下（每角 x/y）；贴右边缘的两角为直角
        menuBg.setCornerRadii(new float[]{corner, corner, 0, 0, 0, 0, corner, corner});
        menuBg.setStroke(dp(1), Color.argb(66, 255, 255, 255));
        menuPanel.setBackground(menuBg);
        menuPanel.setElevation(dp(16));
        if (Build.VERSION.SDK_INT >= 28) {
            menuPanel.setOutlineAmbientShadowColor(Color.argb(90, 0, 0, 0));
            menuPanel.setOutlineSpotShadowColor(Color.argb(90, 0, 0, 0));
        }
        menuPanel.setPadding(dp(14), dp(12), dp(14), dp(14));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusView = new TextView(this);
        statusView.setTextColor(0xff8af5dc);
        statusView.setTextSize(12);
        statusView.setText(sessionStatus);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusRow.addView(overlayButton("收起 ›", v -> setMenuVisible(false)));
        menuPanel.addView(statusRow);

        // 快捷操作（原右侧竖排快捷栏并入面板，单菜单一体）：键盘/显示桌面/所有窗口
        LinearLayout quickRow = menuRow();
        quickRow.addView(overlayButton("⌨ 键盘", v -> {
            setMenuVisible(false);
            setKeyboardOpen(!keyboardOpen);
        }));
        quickRow.addView(overlayButton("显示桌面", v -> {
            setMenuVisible(false);
            shortcut(0x44, 8, "显示桌面 Win+D");
        }));
        quickRow.addView(overlayButton("所有窗口", v -> {
            setMenuVisible(false);
            shortcut(0x09, 8, "所有窗口 Win+Tab");
        }));
        equalizeRow(quickRow);
        menuPanel.addView(quickRow);

        // 五页签：操作 / 显示 / 外设 / 安全 / 更多（原创排版，分类参考常见远程工具）
        LinearLayout tabRow = menuRow();
        String[] tabNames = {"操作", "显示", "外设", "安全", "更多"};
        for (int t = 0; t < tabNames.length; t++) {
            final int tab = t;
            tabButtons[t] = overlayButton(tabNames[t], v -> {
                selectTab(tab);
                pokeMenu();
            });
            tabRow.addView(tabButtons[t]);
        }
        equalizeRow(tabRow);
        menuPanel.addView(tabRow);
        for (int t = 0; t < tabPages.length; t++) {
            tabPages[t] = new LinearLayout(this);
            tabPages[t].setOrientation(LinearLayout.VERTICAL);
            tabPages[t].setVisibility(t == 0 ? View.VISIBLE : View.GONE);
            menuPanel.addView(tabPages[t]);
        }

        // ---- 操作页（UU 式扁平列表：顶部分段切换 + 分组卡片列表行）----
        LinearLayout opPage = tabPages[0];
        // 顶部分段：屏幕触控 | 鼠标指针
        LinearLayout segRow = menuRow();
        segRow.setBackground(frostedBg(false));
        segRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        modeButtons[MODE_TOUCH] = overlayButton("屏幕触控", v -> {
            setInputMode(MODE_TOUCH); refreshMenuLabels(); pokeMenu();
        });
        modeButtons[MODE_MOUSE] = overlayButton("鼠标指针", v -> {
            setInputMode(MODE_MOUSE); refreshMenuLabels(); pokeMenu();
        });
        segRow.addView(modeButtons[MODE_TOUCH]);
        segRow.addView(modeButtons[MODE_MOUSE]);
        equalizeRow(segRow);
        opPage.addView(segRow);
        // 列表行：按键映射（虚拟手柄开关）/ 平板触控 / 虚拟鼠标 / 观看模式
        modeButtons[MODE_GAMEPAD] = overlayButton("", v -> {
            boolean toGamepad = inputMode != MODE_GAMEPAD;
            setInputMode(toGamepad ? MODE_GAMEPAD : MODE_MOUSE);
            refreshMenuLabels();
            if (toGamepad) {
                setMenuVisible(false);
                Toast.makeText(this, "虚拟手柄已开启（已锁定，点击按键外不切换；在菜单的外设页可调整手柄）",
                        Toast.LENGTH_SHORT).show();
            } else pokeMenu();
        });
        opPage.addView(listRow("✦", modeButtons[MODE_GAMEPAD]));
        opPage.addView(listRow("?", overlayButton("手势说明", v -> showGestureHelp())));
        viewOnlyButton = overlayButton("", v -> { toggleViewOnly(); pokeMenu(); });
        opPage.addView(listRow("◉", viewOnlyButton));
        // 系统快捷操作列表行
        opPage.addView(menuGroupLabel("系统快捷操作"));
        opPage.addView(listRow("☰", overlayButton("任务管理器", v -> shortcut(0x1B, 3, "任务管理器 Ctrl+Shift+Esc"))));
        opPage.addView(listRow("⚿", overlayButton("锁定桌面", v -> shortcut(0x4C, 8, "锁定桌面 Win+L"))));
        opPage.addView(listRow("↻", overlayButton("重新启动计算机", v -> {
            setMenuVisible(false); confirmPower("restart", "重新启动计算机");
        })));
        opPage.addView(listRow("⏻", overlayButton("关闭计算机", v -> {
            setMenuVisible(false); confirmPower("shutdown", "关闭计算机");
        })));

        // ---- 显示页：帧率 / 画质 / 流量 / 分辨率 / 缩放 / 性能 ----
        LinearLayout dispPage = tabPages[1];
        dispPage.addView(menuGroupLabel("帧率（实时生效）"));
        LinearLayout fpsRow = menuRow();
        for (int i = 0; i < FPS_CHOICES.length; i++) {
            final int fpsChoice = FPS_CHOICES[i];
            fpsButtons[i] = overlayButton(
                    fpsChoice <= 0 ? "不限制" : fpsChoice + "帧", v -> {
                getSharedPreferences("stream", MODE_PRIVATE).edit()
                        .putInt("fps", fpsChoice).apply();
                int eff = effectiveFps(fpsChoice);
                sessionFps = eff;
                boolean live = session != null
                        && session.reconfigure(0, 0, eff, 0);
                Toast.makeText(this, "帧率已调整为 "
                        + (fpsChoice <= 0 ? "不限制（屏幕上限 " + eff + " 帧）"
                                : eff + " 帧")
                        + (live ? "，实时生效" : "，重新连接后生效"),
                        Toast.LENGTH_SHORT).show();
                appendLog("帧率设置=" + fpsChoice + " 实际=" + eff
                        + (live ? "（实时）" : "（重连）"));
                refreshMenuLabels();
                pokeMenu();
            });
            fpsRow.addView(fpsButtons[i]);
        }
        equalizeRow(fpsRow);
        dispPage.addView(fpsRow);
        dispPage.addView(menuGroupLabel("预设画质（实时生效）"));
        LinearLayout qualityRow = menuRow();
        String[] qualityNames = {"自动", "高清8M", "超清14M", "原画30M", "自定义"};
        for (int i = 0; i < qualityNames.length; i++) {
            final int idx = i;
            qualityButtons[i] = overlayButton(qualityNames[i], v -> {
                if (idx == qualityNames.length - 1) {
                    setMenuVisible(false);
                    showCustomBitrateDialog();
                    return;
                }
                int kbps = QUALITY_KBPS[idx];
                getSharedPreferences("stream", MODE_PRIVATE).edit()
                        .putInt("bitrate", kbps).apply();
                sessionBitrateKbps = kbps;
                boolean live = session != null
                        && session.reconfigure(0, 0, 0, kbps);
                Toast.makeText(this, "画质已调整为「" + qualityNames[idx]
                        + (live ? "」，实时生效" : "」，重新连接后生效"),
                        Toast.LENGTH_SHORT).show();
                appendLog("画质设置=" + qualityNames[idx] + " bitrate=" + kbps
                        + "Kbps" + (live ? "（实时）" : "（重连）"));
                refreshMenuLabels();
                pokeMenu();
            });
            qualityRow.addView(qualityButtons[i]);
        }
        equalizeRow(qualityRow);
        dispPage.addView(qualityRow);
        trafficView = new TextView(this);
        trafficView.setTextSize(13);
        trafficView.setTextColor(Color.argb(220, 180, 200, 220));
        trafficView.setPadding(dp(4), dp(8), 0, 0);
        dispPage.addView(trafficView);
        dispPage.addView(menuGroupLabel("分辨率（实时生效）"));
        LinearLayout resRow = menuRow();
        for (int i = 0; i < RESOLUTION_CHOICES.length; i++) {
            final int w = RESOLUTION_CHOICES[i][0];
            final int h = RESOLUTION_CHOICES[i][1];
            resolutionButtons[i] = overlayButton(w + "×" + h, v -> {
                getSharedPreferences("stream", MODE_PRIVATE).edit()
                        .putInt("width", w).putInt("height", h).apply();
                WIDTH = w;
                HEIGHT = h;
                pointer.fit(w, h, desktopW, desktopH);
                surfaceView.getHolder().setFixedSize(w, h);
                synchronized (codecLock) {
                    releaseCodecLocked();
                    sps = null;
                    pps = null;
                    awaitingIdr = true;
                    pendingFrame = null;
                    firstRendered = false;
                }
                applyDisplayLayout();
                boolean live = session != null
                        && session.reconfigure(w, h, 0, 0);
                Toast.makeText(this, "分辨率已调整为 " + w + "×" + h
                        + (live ? "，实时生效" : "，重新连接后生效"),
                        Toast.LENGTH_SHORT).show();
                appendLog("分辨率设置=" + w + "x" + h
                        + (live ? "（实时，主机重启视频管线）" : "（重连生效）"));
                refreshMenuLabels();
                pokeMenu();
            });
            resRow.addView(resolutionButtons[i]);
        }
        equalizeRow(resRow);
        dispPage.addView(resRow);
        dispPage.addView(menuGroupLabel("显示方式（实时生效）"));
        LinearLayout dispModeRow = menuRow();
        String[] dispModeNames = {"完整等比", "铺满裁切", "拉伸铺满"};
        for (int i = 0; i < dispModeNames.length; i++) {
            final int mode = i;
            displayModeButtons[i] = overlayButton(dispModeNames[i], v -> {
                displayMode = mode;
                getSharedPreferences("stream", MODE_PRIVATE).edit()
                        .putInt("displayMode", displayMode).apply();
                applyDisplayLayout();
                Toast.makeText(this, displayModeLabel() + "，实时生效",
                        Toast.LENGTH_SHORT).show();
                appendLog("显示方式=" + displayModeLabel());
                refreshMenuLabels();
                pokeMenu();
            });
            dispModeRow.addView(displayModeButtons[i]);
        }
        equalizeRow(dispModeRow);
        dispPage.addView(dispModeRow);
        LinearLayout dispRow = menuRow();
        perfButton = overlayButton("", v -> {
            perfOverlayOn = !perfOverlayOn;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putBoolean("perfOverlay", perfOverlayOn).apply();
            refreshMenuLabels();
            updateChrome();
            pokeMenu();
        });
        dispRow.addView(perfButton);
        lowLatencyButton = overlayButton("", v -> {
            lowLatency = !lowLatency;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putBoolean("lowLatency", lowLatency).apply();
            Toast.makeText(this, "低延迟解码已" + (lowLatency ? "开" : "关")
                    + "，重新连接后生效", Toast.LENGTH_SHORT).show();
            refreshMenuLabels();
            pokeMenu();
        });
        equalizeRow(dispRow);
        dispPage.addView(dispRow);
        dispRow = menuRow();
        dispRow.addView(lowLatencyButton);
        dispRow.addView(overlayButton("画中画小窗", v -> enterPip()));
        equalizeRow(dispRow);
        dispPage.addView(dispRow);

        // ---- 外设页：手柄 / 键盘 / 鼠标 / 麦克风 ----
        LinearLayout devPage = tabPages[2];
        devPage.addView(menuGroupLabel("手柄"));
        LinearLayout devRow1 = menuRow();
        devRow1.addView(overlayButton("编辑键位", v -> {
            setInputMode(MODE_GAMEPAD);
            gamepadOverlay.setEditMode(true);
            chromeSuppressed = true; // 别挡编辑模式右上「完成」
            setMenuVisible(false);
            Toast.makeText(this, "拖动按键调整位置，点击右上角「完成」保存", Toast.LENGTH_LONG).show();
        }));
        skinButton = overlayButton("手柄样式：" + gamepadOverlay.skinName(), v -> {
            int next = (gamepadOverlay.skin() + 1) % GamepadOverlay.SKIN_NAMES.length;
            gamepadOverlay.setSkin(next);
            skinButton.setText("手柄样式：" + gamepadOverlay.skinName());
            setInputMode(MODE_GAMEPAD);
            Toast.makeText(this, "已切换为 " + gamepadOverlay.skinName() + " 样式"
                    + (gamepadOverlay.currentGame() != null
                            ? "（已保存，下次进入该游戏将自动切换）"
                            : "（键位可拖拽自定义，各样式分别保存）"),
                    Toast.LENGTH_SHORT).show();
            appendLog("手柄样式=" + gamepadOverlay.skinName());
            refreshMenuLabels();
            pokeMenu();
        });
        devRow1.addView(skinButton);
        devRow1.addView(overlayButton("手柄外观", v -> {
            setMenuVisible(false);
            showGamepadAppearanceDialog();
        }));
        equalizeRow(devRow1);
        devPage.addView(devRow1);
        LinearLayout devRow2 = menuRow();
        deadzoneButton = overlayButton("", v -> {
            float[] choices = {0f, 0.06f, 0.12f, 0.20f};
            float cur = gamepadOverlay.deadzoneValue();
            int nextIdx = 0;
            for (int i = 0; i < choices.length; i++) {
                if (Math.abs(choices[i] - cur) < 0.001f) nextIdx = (i + 1) % choices.length;
            }
            getSharedPreferences("gamepad", MODE_PRIVATE).edit()
                    .putFloat("deadzone", choices[nextIdx]).apply();
            gamepadOverlay.reloadSettings();
            appendLog("摇杆死区=" + choices[nextIdx]);
            refreshMenuLabels();
            pokeMenu();
        });
        devRow2.addView(deadzoneButton);
        vibrateButton = overlayButton("", v -> {
            boolean on = !gamepadOverlay.vibrateEnabled();
            getSharedPreferences("gamepad", MODE_PRIVATE).edit()
                    .putBoolean("vibrate", on).apply();
            gamepadOverlay.reloadSettings();
            refreshMenuLabels();
            pokeMenu();
        });
        devRow2.addView(vibrateButton);
        swapABButton = overlayButton("", v -> {
            boolean on = !gamepadOverlay.swapABEnabled();
            getSharedPreferences("gamepad", MODE_PRIVATE).edit()
                    .putBoolean("swapAB", on).apply();
            gamepadOverlay.reloadSettings();
            refreshMenuLabels();
            pokeMenu();
        });
        devRow2.addView(swapABButton);
        equalizeRow(devRow2);
        devPage.addView(devRow2);
        LinearLayout devRowLock = menuRow();
        devRowLock.addView(overlayButton("开启虚拟手柄", v -> {
            setInputMode(MODE_GAMEPAD); refreshMenuLabels(); setMenuVisible(false);
        }));
        gamepadLocked = getSharedPreferences("stream", MODE_PRIVATE)
                .getBoolean("gamepadLocked", true);
        gamepadLockButton = overlayButton("", v -> {
            gamepadLocked = !gamepadLocked;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putBoolean("gamepadLocked", gamepadLocked).apply();
            refreshMenuLabels(); pokeMenu();
            Toast.makeText(this, gamepadLocked
                    ? "手柄锁定已开启：点击按键外区域不会切换至键鼠模式"
                    : "手柄锁定已关闭", Toast.LENGTH_SHORT).show();
        });
        devRowLock.addView(gamepadLockButton);
        equalizeRow(devRowLock);
        devPage.addView(devRowLock);
        devPage.addView(menuGroupLabel("键盘 / 鼠标 / 声音"));
        LinearLayout devRow3 = menuRow();
        devRow3.addView(overlayButton("⌨ 键盘", v -> {
            setMenuVisible(false);
            setKeyboardOpen(!keyboardOpen);
        }));
        mouseSpeedButton = overlayButton("光标速度:" + MOUSE_SPEED_LABELS[mouseSpeedIdx], v -> {
            mouseSpeedIdx = (mouseSpeedIdx + 1) % 3;
            getSharedPreferences("stream", MODE_PRIVATE).edit()
                    .putInt("mouseSpeedIdx", mouseSpeedIdx).apply();
            mouseSpeedButton.setText("光标速度:" + MOUSE_SPEED_LABELS[mouseSpeedIdx]);
            appendLog("光标速度=" + MOUSE_SPEED_LABELS[mouseSpeedIdx] + "（倍率 " + MOUSE_SPEEDS[mouseSpeedIdx] + "）");
            pokeMenu();
        });
        devRow3.addView(mouseSpeedButton);
        soundButton = overlayButton("", v -> {
            toggleMuted(); pokeMenu();
        });
        equalizeRow(devRow3);
        devPage.addView(devRow3);
        devRow3 = menuRow();
        devRow3.addView(soundButton);
        micButton = overlayButton("", v -> {
            toggleMic(); pokeMenu();
        });
        devRow3.addView(micButton);
        equalizeRow(devRow3);
        devPage.addView(devRow3);

        // ---- 安全页：锁屏 / 被控端静音 / 防窥 / 剪贴板 ----
        LinearLayout secPage = tabPages[3];
        secPage.addView(menuGroupLabel("安全"));
        LinearLayout secRow1 = menuRow();
        lockButton = overlayButton("", v -> {
            lockOnExit = !lockOnExit;
            getSharedPreferences("helper", MODE_PRIVATE).edit()
                    .putBoolean("lockOnExit", lockOnExit).apply();
            Toast.makeText(this, lockOnExit
                    ? "已开启：退出串流时自动锁定计算机桌面（Win+L）"
                    : "已关闭：退出串流时不再自动锁屏", Toast.LENGTH_SHORT).show();
            appendLog("远程结束锁屏=" + (lockOnExit ? "开" : "关"));
            refreshMenuLabels();
            pokeMenu();
        });
        secRow1.addView(lockButton);
        remoteMuteButton = overlayButton("", v -> {
            if (viewOnly) {
                Toast.makeText(this, "观看模式下无法控制计算机，请先退出观看模式",
                        Toast.LENGTH_SHORT).show();
                pokeMenu();
                return;
            }
            if (session == null) {
                Toast.makeText(this, "尚未连接计算机", Toast.LENGTH_SHORT).show();
                pokeMenu();
                return;
            }
            session.keyTap(0xAD, 0); // 音量静音键切换
            remoteMuted = !remoteMuted;
            appendLog("被控端静音切换 -> 本地记录=" + (remoteMuted ? "静音" : "有声")
                    + "（如已在计算机上调整音量，可能与此记录不一致）");
            refreshMenuLabels();
            pokeMenu();
        });
        secRow1.addView(remoteMuteButton);
        equalizeRow(secRow1);
        secPage.addView(secRow1);
        LinearLayout secRow2 = menuRow();
        displayButton = overlayButton("", v -> {
            if (viewOnly) {
                Toast.makeText(this, "观看模式下无法控制计算机，请先退出观看模式",
                        Toast.LENGTH_SHORT).show();
                pokeMenu();
                return;
            }
            if (!ensureHelper()) return;
            boolean targetOff = !displayOff;
            displayOff = targetOff;
            displayRestoreSent = false;
            helper.displayPower(!targetOff);
            appendLog("隐私息屏" + (targetOff ? "开（电脑显示器息屏）" : "关（恢复显示）"));
            refreshMenuLabels();
            pokeMenu();
        });
        secRow2.addView(displayButton);
        clipboardButton = overlayButton("", v -> {
            setMenuVisible(false); showClipboardDialog();
        });
        secRow2.addView(clipboardButton);
        equalizeRow(secRow2);
        secPage.addView(secRow2);
        TextView secNote = new TextView(this);
        secNote.setText("隐私息屏只关闭计算机显示器，串流画面照常；计算机上动鼠标/键盘会唤醒显示器。"
                + "退出串流时如显示器仍处于息屏状态，将自动恢复显示。");
        secNote.setTextSize(12);
        secNote.setTextColor(Color.argb(200, 154, 168, 188));
        secNote.setPadding(dp(4), dp(8), 0, 0);
        secPage.addView(secNote);

        // ---- 更多页 ----
        LinearLayout morePage = tabPages[4];
        morePage.addView(menuGroupLabel("更多"));
        LinearLayout moreRow = menuRow();
        moreRow.addView(overlayButton("文件传输", v -> {
            setMenuVisible(false); showFileDialog();
        }));
        moreRow.addView(overlayButton("配对码", v -> {
            setMenuVisible(false); showTokenDialog();
        }));
        equalizeRow(moreRow);
        morePage.addView(moreRow);
        LinearLayout diagnostics = menuRow();
        diagnostics.addView(overlayButton("诊断日志", v -> {
            boolean show = logPanel.getVisibility() != View.VISIBLE;
            logPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            pokeMenu();
        }));
        diagnostics.addView(overlayButton("操作说明", v -> { showGestureHelp(); pokeMenu(); }));
        equalizeRow(diagnostics);
        morePage.addView(diagnostics);
        Button leave = overlayButton("断开串流", v -> stopAndFinish(true));
        leave.setTextColor(0xffffa9a9);
        morePage.addView(leave, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        menuScroll = new ScrollView(this);
        menuScroll.setVerticalScrollBarEnabled(false);
        menuScroll.setFillViewport(true);
        menuScroll.addView(menuPanel, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        // 抽屉宽约占屏宽 46%（300~430dp），全高贴右；左侧画面保持可见、可操作
        int screenW = getResources().getDisplayMetrics().widthPixels;
        drawerWidthPx = Math.min(dp(430), Math.max(dp(300), (int) (screenW * 0.46f)));
        FrameLayout.LayoutParams menuLp = new FrameLayout.LayoutParams(
                drawerWidthPx, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        menuLp.rightMargin = 0; // 单菜单贴右边缘（快捷栏已并入面板）
        // 全屏透明遮罩垫在面板下层：菜单打开时点面板外空白即关闭，
        // 触摸不穿透到串流画面/手柄层，避免误操作电脑
        menuScrim = new View(this);
        menuScrim.setBackgroundColor(0x28051020);
        menuScrim.setVisibility(View.GONE);
        menuScrim.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                setMenuVisible(false);
            }
            return true;
        });
        root.addView(menuScrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(menuScroll, menuLp);
        menuScroll.setTranslationX(drawerWidthPx); // 先藏在右边缘外，updateChrome 滑入
        menuScroll.setVisibility(View.INVISIBLE);
        menuPanel.setTag(menuScroll);

        // 悬浮小按钮：菜单唯一入口，菜单关闭时常驻右上角，点开菜单
        floatButton = new Button(this);
        floatButton.setText("菜单");
        floatButton.setTextSize(16);
        floatButton.setTextColor(Color.argb(200, 255, 255, 255));
        floatButton.setAllCaps(false);
        GradientDrawable floatBg = new GradientDrawable();
        floatBg.setColor(0xe4102037);
        floatBg.setCornerRadius(dp(14));
        floatBg.setStroke(dp(1), 0x9053e5da);
        floatButton.setBackground(floatBg);
        floatButton.setElevation(dp(6));
        floatButton.setStateListAnimator(null);
        floatButton.setPadding(0, 0, 0, 0);
        floatButton.setVisibility(View.GONE);
        floatButton.setOnClickListener(v -> setMenuVisible(true));
        floatButton.setContentDescription("打开操作面板");
        FrameLayout.LayoutParams floatLp = new FrameLayout.LayoutParams(dp(56), dp(44),
                Gravity.TOP | Gravity.END);
        floatLp.topMargin = dp(10);
        floatLp.rightMargin = dp(10);
        root.addView(floatButton, floatLp);

        // 性能叠加：左上角小字 fps/码率/丢帧，stream/perfOverlay 控制显隐
        perfOverlayView = new TextView(this);
        perfOverlayView.setTextColor(Color.argb(230, 220, 240, 230));
        perfOverlayView.setTextSize(12);
        GradientDrawable perfBg = new GradientDrawable();
        perfBg.setColor(Color.argb(120, 10, 16, 22));
        perfBg.setCornerRadius(dp(4));
        perfOverlayView.setBackground(perfBg);
        perfOverlayView.setPadding(dp(10), dp(5), dp(10), dp(5));
        perfOverlayView.setVisibility(View.GONE);
        FrameLayout.LayoutParams perfLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        perfLp.topMargin = dp(10);
        perfLp.leftMargin = dp(10);
        root.addView(perfOverlayView, perfLp);

        // 日志面板（高级区，验收复制用）
        logPanel = new LinearLayout(this);
        logPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.argb(230, 14, 20, 29));
        logBg.setCornerRadius(dp(6));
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

        // 键盘只弹手机系统键盘，不再显示常用按键条（用户要求）
        // 键盘捕获视图：不可见，承接系统键盘/中文 IME 上屏文字
        keyboardCapture = new KeyboardCaptureView(this);
        keyboardCapture.setFocusable(true);
        keyboardCapture.setFocusableInTouchMode(true);
        root.addView(keyboardCapture, new FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM));

        setContentView(root);
        hideSystemBars();
        selectTab(0);
        setInputMode(inputMode);
        refreshMenuLabels();
        if (viewOnly) {
            appendLog("观看模式已开启：仅显示画面，不发送任何输入；可在菜单「操作」页退出");
            Toast.makeText(this, "观看模式：仅观看不控制，点击右上角按钮打开菜单可退出",
                    Toast.LENGTH_LONG).show();
        }
        if (remote) appendLog("远程直连主机 " + host + "（5G/外网）");
        if (clipboardAuto) startClipboardPoll();
        pokeMenu(); // 菜单先显示，不自动隐藏，手动收起
        surfaceView.setOnTouchListener(this::onStreamTouch);

        // 配对口令 EXTRA_PAIRING_CODE 优先，旧 sessionUrl/已存口令兜底，没有口令鉴权必被拒。
        String effectiveSessionUrl;
        if (pairingCode != null && !pairingCode.isEmpty()) {
            effectiveSessionUrl = pairingCode;
        } else if (sessionUrl != null && !sessionUrl.isEmpty()) {
            effectiveSessionUrl = sessionUrl;
        } else {
            effectiveSessionUrl = getSharedPreferences("helper", MODE_PRIVATE)
                    .getString("token", "");
        }
        if (host.isEmpty() || effectiveSessionUrl == null || effectiveSessionUrl.isEmpty()) {
            sessionStatus = "启动参数缺失，无法开始串流";
            appendLog("启动参数缺失 host=" + host + " 配对口令为空");
            return;
        }

        sessionFps = effectiveFps(getIntent().getIntExtra(EXTRA_FPS, 60));
        sessionBitrateKbps = getIntent().getIntExtra(EXTRA_BITRATE, 14000);
        appendLog("串流 请求画面=" + WIDTH + "x" + HEIGHT
                + "x" + sessionFps + " 码率=" + sessionBitrateKbps + "Kbps"
                + (viewOnly ? " 观看模式" : "") + (lowLatency ? " 低延迟解码" : " 普通解码"));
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
            public void onCursorSync(double x01, double y01, int dw, int dh) {
                runOnUiThread(() -> {
                    if (dw > 0 && dh > 0) {
                        desktopW = dw;
                        desktopH = dh;
                        pointer.fit(WIDTH, HEIGHT, dw, dh);
                    }
                    // Ignore stale heartbeats while moving or dragging.
                    if (maxPointers == 0 && !leftDown
                            && android.os.SystemClock.uptimeMillis() - lastMoveSentMs > 500) {
                        pointer.set(x01, y01);
                        cursorView.invalidate();
                    }
                });
            }

            @Override
            public void onError(String message) {
                errorStatus = message;
                appendLog("会话错误: " + message);
                runOnUiThread(() -> {
                    if (finishingSession) return;
                    Toast.makeText(StreamActivity.this, message, Toast.LENGTH_LONG).show();
                    stopAndFinish(false);
                });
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
        session = new StreamSession(host, effectiveSessionUrl, WIDTH, HEIGHT,
                this::appendLog, callback, sessionFps, sessionBitrateKbps);

        if (session instanceof StreamSession) {
            // 计算机上报前台游戏 -> 按游戏自动切手柄布局（样式+键位位置）
            ((StreamSession) session).setControlListener(msg -> {
                if (!Protocol.MSG_FOREGROUND.equals(msg.optString("type"))) return;
                String process = msg.optString("process", "");
                String title = msg.optString("title", "");
                runOnUiThread(() -> {
                    if (gamepadOverlay.applyGameProfile(process)) {
                        if (skinButton != null) {
                            skinButton.setText("手柄样式："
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
        session.setMuted(muted);
        sessionStarted = true;
        lastStatsMs = System.currentTimeMillis();
        handler.postDelayed(statsRunnable, 500);
        Thread t = new Thread(() -> {
            try {
                session.start();
            } catch (Exception e) {
                if (!finishingSession) {
                    appendLog("串流启动失败: " + e);
                    errorStatus = "串流启动失败，请查看诊断日志";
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

    /** 手机屏幕最高刷新率（封顶帧率用）。 */
    private int displayMaxFps() {
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            float max = d.getRefreshRate();
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                max = Math.max(max, m.getRefreshRate());
            }
            return Math.max(30, Math.round(max));
        } catch (Exception e) {
            return 120;
        }
    }

    /** 帧率选择换算实际帧率：不限制/144 都不超过屏幕最高刷新率。 */
    private int effectiveFps(int choice) {
        int cap = displayMaxFps();
        return choice <= 0 ? cap : Math.min(choice, cap);
    }

    private String displayModeLabel() {
        return displayMode == 1 ? "显示：铺满裁切"
                : displayMode == 2 ? "显示：拉伸铺满" : "显示：完整等比";
    }

    /** 按当前显示方式立即重排画面（实时生效）。 */
    private void applyDisplayLayout() {
        if (rootLayout == null || surfaceView == null) return;
        int w = rootLayout.getWidth();
        int h = rootLayout.getHeight();
        if (w <= 0 || h <= 0) return;
        // 串流帧内含黑边（桌面 16:9 等比填充进 2340x1080），显示方式必须按
        // 桌面内容区算，否则帧与屏幕同宽高比时三档看起来一模一样（点了没变化）。
        double contentAspect = (desktopW > 0 && desktopH > 0)
                ? desktopW / (double) desktopH : WIDTH / (double) HEIGHT;
        double frameAspect = WIDTH / (double) HEIGHT;
        // 内容区在帧内的占比
        double contentWFrac = contentAspect >= frameAspect
                ? 1.0 : contentAspect / frameAspect;
        double contentHFrac = contentAspect >= frameAspect
                ? frameAspect / contentAspect : 1.0;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (displayMode == 1) {
            // 铺满裁切：内容区等比放大铺满屏幕，黑边和超出部分裁掉
            double scale = Math.max(w / (WIDTH * contentWFrac),
                    h / (HEIGHT * contentHFrac));
            lp.width = (int) Math.round(WIDTH * scale);
            lp.height = (int) Math.round(HEIGHT * scale);
        } else if (displayMode == 2) {
            // 拉伸铺满：内容区拉伸到整屏（黑边推出屏幕外）
            lp.width = (int) Math.round(w / contentWFrac);
            lp.height = (int) Math.round(h / contentHFrac);
        } else {
            float scale = Math.min(w / (float) WIDTH, h / (float) HEIGHT);
            lp.width = Math.round(WIDTH * scale);
            lp.height = Math.round(HEIGHT * scale);
        }
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(backgroundDisconnect);
        hideSystemBars();
        if (wasBackground && sessionStarted && !finishingSession) {
            // 切出再回来黑屏修复：宽限期内连接还在，但 Surface/解码器可能已失效
            //（渲染到死 Surface 或输出线程已停）。强制重建解码器并请求关键帧，
            // 不等下一帧自然关键帧干等黑屏。
            wasBackground = false;
            appendLog("回到前台，重建解码器并请求关键帧恢复画面");
            synchronized (codecLock) {
                Surface cur = surfaceView != null
                        ? surfaceView.getHolder().getSurface() : null;
                if (cur != null && cur.isValid()) {
                    surface = cur;
                    surfaceReady = true;
                }
                releaseCodecLocked();
                awaitingIdr = true;
                pendingFrame = null;
                firstRendered = false;
                maybeCreateCodecLocked();
            }
            if (session != null) session.requestIdrThrottled();
            // 兜底：1.5 秒后还没出画，再要一次关键帧（节流已过）
            handler.postDelayed(() -> {
                if (!finishingSession && sessionStarted && !firstRendered
                        && session != null) {
                    appendLog("恢复画面兜底：再次请求关键帧");
                    synchronized (codecLock) {
                        if (codec == null) maybeCreateCodecLocked();
                    }
                    session.requestIdrThrottled();
                }
            }, 1500);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelPointer();
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD) gamepadOverlay.resetState();
        // 画中画小窗中不结束串流（小窗继续出画面）；非画中画切后台立即断开防发热
        //（月光后台未停的教训）；正常退出走 isFinishing 不重复处理
        if (inPip || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode())) {
            appendLog("画中画模式下保持串流连接");
            return;
        }
        if (!isFinishing() && sessionStarted) {
            wasBackground = true; // 回来时 onResume 重建解码恢复画面
            if (pickingFile) {
                appendLog("正在选择文件，保持串流连接");
                return;
            }
            // 系统弹窗/权限框/键盘切换也会触发 onPause，宽限 5 秒内回来不断开；
            // 真切后台超过宽限才断，防发热。
            appendLog("应用切换至后台，5 秒宽限后断开");
            handler.removeCallbacks(backgroundDisconnect);
            handler.postDelayed(backgroundDisconnect, 5000);
        }
    }

    /** 进入画中画小窗（16:9）。系统不支持/未允许时诚实提示，不假装成功。 */
    private void enterPip() {
        if (Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "当前系统版本不支持画中画",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (keyboardOpen) setKeyboardOpen(false);
        setMenuVisible(false);
        try {
            PictureInPictureParams params = new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9))
                    .build();
            boolean ok = enterPictureInPictureMode(params);
            if (ok) {
                inPip = true; // onPause 先于回调时也认得自己在小窗里
                appendLog("已进入画中画模式（16:9），串流保持连接");
                updateChrome();
            } else {
                Toast.makeText(this, "画中画开启失败：系统未授予权限",
                        Toast.LENGTH_LONG).show();
                appendLog("画中画开启失败：enterPictureInPictureMode 返回 false");
            }
        } catch (Exception e) {
            Toast.makeText(this, "画中画开启失败：" + e.getMessage(),
                    Toast.LENGTH_LONG).show();
            appendLog("画中画开启异常: " + e);
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode,
                                               Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        inPip = isInPictureInPictureMode;
        appendLog(isInPictureInPictureMode
                ? "已进入画中画，隐藏菜单，串流继续"
                : "已退出画中画，恢复全屏串流界面");
        if (!isInPictureInPictureMode) hideSystemBars();
        updateChrome();
    }

    @Override
    protected void onDestroy() {
        maybeLockOnExit();
        maybeRestoreDisplay();
        cleanupExtras();
        handler.removeCallbacks(statsRunnable);
        handler.removeCallbacks(hideMenuRunnable);
        handler.removeCallbacks(longPressRunnable);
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
            chromeSuppressed = false;
            setMenuVisible(true);
            Toast.makeText(this, "键位已保存", Toast.LENGTH_SHORT).show();
            return;
        }
        if (keyboardOpen) {
            setKeyboardOpen(false);
            return;
        }
        if (menuVisibleState) {
            setMenuVisible(false);
            return;
        }
        stopAndFinish(true);
    }

    /** 远程结束锁屏：helper/lockOnExit 开时，退出串流先发 Win+L 再断开（只发一次）。 */
    private void maybeLockOnExit() {
        if (!lockOnExit || lockSent || session == null) return;
        lockSent = true;
        try {
            session.keyTap(0x4C, 8); // Win+L
            appendLog("退出串流：已发 Win+L 锁定电脑桌面（远程结束锁屏）");
        } catch (Exception e) {
            appendLog("退出锁屏发送失败: " + e);
        }
    }

    /** 隐私息屏还开着就退出时，恢复电脑显示器（只发一次，独立连接异步执行）。 */
    private void maybeRestoreDisplay() {
        if (!displayOff || displayRestoreSent || helper == null) return;
        displayRestoreSent = true;
        displayOff = false;
        try {
            helper.displayPower(true);
            appendLog("退出串流：已请求恢复电脑显示器（隐私息屏关闭）");
        } catch (Exception e) {
            appendLog("恢复显示发送失败: " + e);
        }
    }

    private void stopAndFinish(boolean cancelSession) {
        if (finishingSession) return;
        finishingSession = true;
        maybeLockOnExit();
        maybeRestoreDisplay();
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
                if (sps != null && pps != null) {
                    // 不等完整 IDR 才建解码器：关键帧大包丢一片就会黑屏干等。
                    // 有 SPS/PPS 就启动并喂帧，解码器错误隐藏先出画面，
                    // 1 秒内自然关键帧到来后画面完全恢复。
                    pendingFrame = annexB;
                    maybeCreateCodecLocked();
                    if (codec != null) awaitingIdr = false;
                    feedPendingLocked();
                } else {
                    droppedPreCodec++;
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastPreCodecLogMs >= 2000) {
                        lastPreCodecLogMs = nowMs;
                        appendLog("等待解码参数 SPS=" + (sps != null) + " PPS=" + (pps != null)
                                + " 本帧IDR=" + containsIdr + " Surface=" + surfaceReady
                                + " 解码前丢=" + droppedPreCodec);
                    }
                    if (session != null) session.requestIdrThrottled();
                }
                return;
            }
            if (awaitingIdr && !containsIdr && !firstRendered) {
                // 首帧前不丢 P 帧（见上）；已出过画面的重连等待仍等 IDR 保画质
                // 这里直接喂帧让解码器先出图
            } else if (awaitingIdr && !containsIdr) {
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
            appendLog("喂帧异常: " + e + "，重建解码器恢复画面");
            releaseCodecLocked();
            awaitingIdr = true;
            pendingFrame = null;
            maybeCreateCodecLocked();
            if (session != null) session.requestIdrThrottled();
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
                format.setInteger(MediaFormat.KEY_FRAME_RATE,
                        sessionFps > 0 ? sessionFps : 60);
                if (mode == 0) {
                    // stream/lowLatency 关时不设 KEY_LOW_LATENCY（普通解码，延迟略高）
                    if (lowLatency && Build.VERSION.SDK_INT >= 30) {
                        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    }
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE,
                            sessionFps > 0 ? sessionFps : 60);
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
                } else if (mode == 1) {
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
                }
                candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                candidate.configure(format, surface, null, 0);
                candidate.start();
                codec = candidate;
                appendLog("解码器已启动 " + codec.getName() + " mode=" + mode
                        + (lowLatency ? " 低延迟" : " 普通延迟")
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
        errorStatus = "解码器启动失败，请查看诊断日志";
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
                            appendLog("首帧已渲染，画面输出正常");
                            // 首帧后不自动收菜单，手动关闭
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
            // 输出线程意外结束（非主动释放）：标记需重建，下次喂帧/回前台时恢复
            if (outputRunning && !finishingSession) {
                appendLog("解码输出线程结束，等待重建解码器");
                handler.post(() -> {
                    synchronized (codecLock) {
                        if (codec == activeCodec) {
                            releaseCodecLocked();
                            awaitingIdr = true;
                            maybeCreateCodecLocked();
                        }
                    }
                    if (session != null) session.requestIdrThrottled();
                });
            }
        }, "codec-output");
        outputThread.setDaemon(true);
        outputThread.setPriority(Thread.MAX_PRIORITY); // 解码出图不排队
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
    // 输入状态机，走 StreamControl 接口。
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
    private float scrollDistance;
    private int tapping;
    private final Runnable releaseTap = () -> {
        if (tapping != 0 && session != null) session.mouseButton(false, tapping);
        tapping = 0;
    };
    private final Runnable hidePrediction = () -> cursorView.setVisibility(View.INVISIBLE);

    private void finishTap() {
        handler.removeCallbacks(releaseTap);
        releaseTap.run();
    }

    private void cancelPointer() {
        handler.removeCallbacks(longPressRunnable);
        finishTap();
        if (leftDown && session != null) session.mouseButton(false, 1);
        leftDown = false;
        maxPointers = 0;
        primaryPointerId = -1;
        lastTapUpMs = 0;
        ignoreGesture = true;
    }

    private final Runnable longPressRunnable = () -> {
        if (viewOnly || ignoreGesture || maxPointers != 1 || movedFar || session == null) return;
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
        if (session == null || !session.isControlConnected()) return true;
        if (viewOnly) {
            // 观看模式：触摸不发给电脑；菜单只由右上角悬浮按钮打开（退出观看走菜单）
            return true;
        }
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float x = e.getX(), y = e.getY();
                // 屏幕上方不再是菜单热区（横屏误触）：菜单只由右上角悬浮按钮打开
                finishTap();
                ignoreGesture = false;
                // 滑动中途不让父容器/系统手势抢走触摸（防断触）
                if (view.getParent() != null) {
                    view.getParent().requestDisallowInterceptTouchEvent(true);
                }
                downX = lastX = x; downY = lastY = y;
                downMs = System.currentTimeMillis();
                movedFar = false; scrolled = false; rightFired = false;
                longPressFired = false; maxPointers = 1; scrollAccum = scrollDistance = 0;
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
                    // 多指期间单指锚点跟随主指，回到单指时不跳变不断触
                    int pIdx = e.findPointerIndex(primaryPointerId);
                    if (pIdx >= 0) { lastX = e.getX(pIdx); lastY = e.getY(pIdx); }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (ignoreGesture) return true;
                if (e.getPointerCount() >= 2) {
                    int pIdx = e.findPointerIndex(primaryPointerId);
                    if (pIdx >= 0) { lastX = e.getX(pIdx); lastY = e.getY(pIdx); }
                    if (maxPointers < 3) { // 三指手势不滚动
                        float cy = centroidY(e);
                        scrollDistance += cy - lastScrollY;
                        if (Math.abs(scrollDistance) >= dp(4)) scrolled = true;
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
                if (idx < 0) {
                    // 主指已抬起但手势未结束：接管剩余手指并重置锚点，防坐标跳变断触
                    idx = 0;
                    primaryPointerId = e.getPointerId(0);
                    lastX = downX = e.getX(0);
                    lastY = downY = e.getY(0);
                }
                float x = e.getX(idx), y = e.getY(idx);
                moveSinglePointer(x, y);
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (ignoreGesture) return true;
                // 按住一指、第二指轻点=右键（Moonlight 原版）；双指同落同起在 ACTION_UP 处理
                long held = System.currentTimeMillis() - downMs;
                if (maxPointers == 2 && !scrolled && !rightFired && held < 600
                        && !movedFar) {
                    click(3);
                    rightFired = true;
                    appendLog("手势：按住+第二指轻点=右键");
                }
                // 剩余手指接管为单指滑动：重置锚点防跳变，滑动不断触
                int upIdx = e.getActionIndex();
                for (int i = 0; i < e.getPointerCount(); i++) {
                    if (i == upIdx) continue;
                    primaryPointerId = e.getPointerId(i);
                    lastX = downX = e.getX(i);
                    lastY = downY = e.getY(i);
                    movedFar = true; // 已是多指手势，松开不误发左键
                    break;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (action == MotionEvent.ACTION_CANCEL) {
                    appendLog("触摸被系统取消（ACTION_CANCEL），手势结束");
                    maxPointers = 0;
                    primaryPointerId = -1;
                }
                handler.removeCallbacks(longPressRunnable);
                if (ignoreGesture) { ignoreGesture = false; break; }
                if (action == MotionEvent.ACTION_UP && maxPointers == 1) {
                    moveSinglePointer(e.getX(), e.getY());
                }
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
                    if (inputMode == MODE_TOUCH) sendAbs(e.getX(), e.getY());
                    click(1); // 单指轻点=左键（触摸屏先把光标移到松手处再点）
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
                .setTitle("操作手势说明")
                .setMessage("【触控板】\n"
                        + "单指滑动：移动光标\n"
                        + "单指轻点：左键\n"
                        + "按住一指 + 第二指轻点：右键（双指轻点也可以）\n"
                        + "长按约0.5秒后滑动：按住左键拖拽\n"
                        + "双击后按住滑动：拖拽\n"
                        + "双指上下滑动：滚轮滚动\n"
                        + "三指轻点：呼出/收起键盘\n\n"
                        + "【触摸屏】\n"
                        + "轻点：光标移动至该位置并执行左键点击\n"
                        + "按住滑动：拖拽\n"
                        + "长按：右键\n"
                        + "双指上下滑动：滚轮滚动\n"
                        + "三指轻点：呼出/收起键盘\n\n"
                        + "【菜单】\n"
                        + "点击右上角  打开菜单（键盘/显示桌面/所有窗口都在菜单顶部）；"
                        + "点击菜单外空白处或「收起」关闭菜单。\n"
                        + "操作面板分为操作、显示、外设、安全、更多五个页面；帧率、画质与分辨率修改后重新连接生效。\n"
                        + "观看模式下仅可观看，在「操作」页退出；画中画位于「显示」页，启用后串流保持连接。\n\n"
                        + "画面为完整等比显示，不裁切。")
                .setPositiveButton("确定", null)
                .show();
    }

    private void click(int button) {
        finishTap();
        tapping = button;
        session.mouseButton(true, button);
        handler.postDelayed(releaseTap, 60);
    }

    private void moveSinglePointer(float x, float y) {
        if (!movedFar) {
            float slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
            if (!leftDown && Math.hypot(x - downX, y - downY) <= slop) return;
            movedFar = true;
            handler.removeCallbacks(longPressRunnable);
            if (inputMode == MODE_TOUCH && !leftDown && !longPressFired) {
                sendAbs(downX, downY);
                session.mouseButton(true, 1);
                leftDown = true;
            }
        }
        if (inputMode == MODE_TOUCH) {
            sendAbs(x, y);
        } else if (x != lastX || y != lastY) {
            // The difference of endpoints includes historical samples. Track the
            // visible surface, preserving fast swipes and sub-pixel movement.
            pointer.move(x - lastX, y - lastY, surfaceView.getWidth(),
                    surfaceView.getHeight(), MOUSE_SPEEDS[mouseSpeedIdx]);
            sendPointer();
        }
        lastX = x;
        lastY = y;
    }

    private void sendAbs(float x, float y) {
        int w = surfaceView.getWidth(), h = surfaceView.getHeight();
        if (w <= 0 || h <= 0) return;
        pointer.set(x / w, y / h);
        sendPointer();
    }

    private void sendPointer() {
        lastMoveSentMs = android.os.SystemClock.uptimeMillis();
        // 只显示电脑真实光标：主机 SendInput 移动真实光标，抓屏 draw_mouse=1
        // 把真实光标画进画面。手机不再叠加预测箭头，避免双光标/假鼠标感。
        cursorView.setVisibility(View.INVISIBLE);
        session.mouseMoveAbs(pointer.wireX(), pointer.wireY(),
                PointerPosition.UNITS, PointerPosition.UNITS);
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
            sb.append("画面输出中");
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
        if (sessionBitrateKbps > 0) {
            sb.append(" · ").append(String.format(Locale.US, "%.1fMbps",
                    sessionBitrateKbps / 1000f));
        }
        if (viewOnly) sb.append(" · 观看模式");
        statusView.setText(sb.toString());
        if (perfOverlayView != null) {
            // 性能叠加：fps / 码率 / 丢帧（与状态行同源，perfOverlay 控制显隐）
            perfOverlayView.setText(fps + "fps · "
                    + (sessionBitrateKbps > 0
                            ? String.format(Locale.US, "%.1fMbps",
                                    sessionBitrateKbps / 1000f)
                            : "自动码率")
                    + " · 丢" + (session != null ? session.videoDropped() : 0)
                    + (viewOnly ? " · 观看" : ""));
        }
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

    private void setInputMode(int mode) {
        if (mode == MODE_GAMEPAD && keyboardOpen) setKeyboardOpen(false);
        if (mode != inputMode) cancelPointer();
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD && mode != MODE_GAMEPAD) {
            gamepadOverlay.setEditMode(false);
            gamepadOverlay.resetState(); // 先发中立帧再切走，防主机端粘键
        }
        inputMode = mode;
        getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("inputMode", mode).apply();
        if (gamepadOverlay != null) {
            gamepadOverlay.setVisibility(mode == MODE_GAMEPAD ? View.VISIBLE : View.GONE);
        }
        if (cursorView != null) {
            cursorView.setVisibility(View.INVISIBLE);
            cursorView.invalidate();
        }
        for (int i = 0; i < modeButtons.length; i++) {
            setChipSelected(modeButtons[i], i == mode);
        }
        updateChrome(); // 手柄模式悬浮按钮为菜单入口
        appendLog("输入模式=" + (mode == MODE_GAMEPAD
                ? "虚拟手柄（已锁定，点击按键外区域不切换至键鼠模式；点击  打开菜单）"
                : mode == MODE_TOUCH ? "触摸屏（点击定位，长按右键，三指轻点呼出键盘）"
                : "触控板（滑动移动光标，轻点左键，按住并以第二指轻点为右键，长按拖拽，双指滚动，三指轻点呼出键盘）"));
        refreshMenuLabels();
    }

    private void toggleMuted() {
        muted = !muted;
        getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("muted", muted).apply();
        if (session != null) session.setMuted(muted);
        refreshMenuLabels();
        appendLog("声音=" + (muted ? "静音" : "开"));
    }

    private GradientDrawable frostedBg(boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(selected ? 0xff205ae2 : 0xff213550);
        bg.setCornerRadius(dp(11));
        return bg;
    }

    private GradientDrawable switchBg(boolean checked) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(checked ? 0xff047760 : 0xff445772);
        bg.setCornerRadius(dp(12));
        return bg;
    }

    private void setChipSelected(Button b, boolean selected) {
        if (b == null) return;
        b.setSelected(selected);
        b.setBackground(frostedBg(selected));
    }

    private void refreshMenuLabels() {
        String mark = "";
        if (soundButton != null) soundButton.setText((muted ? " 声音:关" : " 声音:开") + mark);
        if (micButton != null) micButton.setText((micOn ? " 麦克风:开" : " 麦克风:关") + mark);
        if (gamepadLockButton != null) {
            gamepadLockButton.setText(gamepadLocked ? "手柄锁定：已开启" : "手柄锁定：已关闭");
            setChipSelected(gamepadLockButton, gamepadLocked);
        }
        if (clipboardButton != null) {
            clipboardButton.setText((clipboardAuto ? " 同步剪贴板:开" : " 同步剪贴板:关") + mark);
        }
        if (modeButtons[MODE_GAMEPAD] != null) {
            modeButtons[MODE_GAMEPAD].setText(
                    inputMode == MODE_GAMEPAD ? " 虚拟手柄:开" : " 虚拟手柄");
        }
        setChipSelected(modeButtons[MODE_TOUCH], inputMode == MODE_TOUCH);
        setChipSelected(modeButtons[MODE_MOUSE], inputMode == MODE_MOUSE);
        syncSwitch(modeButtons[MODE_GAMEPAD], inputMode == MODE_GAMEPAD);
        syncSwitch(viewOnlyButton, viewOnly);
        if (viewOnlyButton != null) {
            viewOnlyButton.setText(viewOnly ? " 退出观看模式" : " 观看模式:关");
            setChipSelected(viewOnlyButton, viewOnly);
        }
        if (perfButton != null) {
            perfButton.setText(perfOverlayOn ? "性能信息:开" : "性能信息:关");
            setChipSelected(perfButton, perfOverlayOn);
        }
        if (lowLatencyButton != null) {
            lowLatencyButton.setText(lowLatency ? "低延迟:开" : "低延迟:关");
            setChipSelected(lowLatencyButton, lowLatency);
        }
        if (lockButton != null) {
            lockButton.setText(lockOnExit ? " 结束锁屏:开" : " 结束锁屏:关");
            setChipSelected(lockButton, lockOnExit);
        }
        if (remoteMuteButton != null) {
            remoteMuteButton.setText(remoteMuted ? " 电脑静音:开" : " 电脑静音:关");
            setChipSelected(remoteMuteButton, remoteMuted);
        }
        if (displayButton != null) {
            displayButton.setText(displayOff ? " 隐私息屏:开" : " 隐私息屏:关");
            setChipSelected(displayButton, displayOff);
        }
        if (gamepadOverlay != null) {
            if (deadzoneButton != null) {
                deadzoneButton.setText("摇杆死区:"
                        + String.format(Locale.US, "%.2f", gamepadOverlay.deadzoneValue()) + mark);
            }
            if (vibrateButton != null) {
                vibrateButton.setText((gamepadOverlay.vibrateEnabled()
                        ? "按键震动:开" : "按键震动:关") + mark);
                setChipSelected(vibrateButton, gamepadOverlay.vibrateEnabled());
            }
            if (swapABButton != null) {
                swapABButton.setText((gamepadOverlay.swapABEnabled()
                        ? "A/B互换:开" : "A/B互换:关") + mark);
                setChipSelected(swapABButton, gamepadOverlay.swapABEnabled());
            }
        }
        // 显示页选中态按 prefs（下次重连生效的值），不是本次会话值
        SharedPreferences prefs = getSharedPreferences("stream", MODE_PRIVATE);
        int prefFps = prefs.getInt("fps", 60);
        for (int i = 0; i < fpsButtons.length; i++) {
            setChipSelected(fpsButtons[i], FPS_CHOICES[i] == prefFps);
        }
        int prefBr = prefs.getInt("bitrate", 14000);
        for (int i = 0; i < qualityButtons.length; i++) {
            boolean selected = i < QUALITY_KBPS.length
                    ? QUALITY_KBPS[i] == prefBr
                    : prefBr > 0 && prefBr != 8000 && prefBr != 14000 && prefBr != 30000;
            setChipSelected(qualityButtons[i], selected);
        }
        if (qualityButtons[4] != null) {
            boolean custom = prefBr > 0 && prefBr != 8000 && prefBr != 14000
                    && prefBr != 30000;
            qualityButtons[4].setText(custom
                    ? "自定义" + String.format(Locale.US, "%.1fM", prefBr / 1000f)
                    : "自定义");
        }
        if (trafficView != null) {
            if (prefBr == 0) {
                trafficView.setText("流量预估：自动码率（上限约20Mbps）最高约 9000 MB/小时"
                        + "（8.8 GB/小时），实际消耗将根据画面内容自适应调整，通常低于此数值");
            } else {
                double mbPerHour = prefBr * 0.45; // Kbps*3600s/8/1000
                trafficView.setText("流量预估：当前 "
                        + String.format(Locale.US, "%.1fMbps", prefBr / 1000f)
                        + " 约 " + Math.round(mbPerHour) + " MB/小时（"
                        + String.format(Locale.US, "%.1f GB/小时", mbPerHour / 1024)
                        + "），使用移动网络时请注意流量消耗");
            }
        }
        int prefW = prefs.getInt("width", WIDTH);
        int prefH = prefs.getInt("height", HEIGHT);
        for (int i = 0; i < resolutionButtons.length; i++) {
            setChipSelected(resolutionButtons[i],
                    RESOLUTION_CHOICES[i][0] == prefW && RESOLUTION_CHOICES[i][1] == prefH);
        }
        for (int i = 0; i < displayModeButtons.length; i++) {
            setChipSelected(displayModeButtons[i], i == displayMode);
        }
        for (int i = 0; i < tabButtons.length; i++) {
            setChipSelected(tabButtons[i], i == currentTab);
        }
    }

    /** 页签切换：只显示选中页。 */
    private void selectTab(int tab) {
        if (tab < 0 || tab >= tabPages.length) return;
        currentTab = tab;
        if (menuScroll != null) menuScroll.scrollTo(0, 0);
        for (int i = 0; i < tabPages.length; i++) {
            if (tabPages[i] != null) tabPages[i].setVisibility(i == currentTab ? View.VISIBLE : View.GONE);
        }
        refreshMenuLabels();
    }

    /** 系统快捷键：session.keyTap(vk, modifiers)，Win=8，Ctrl+Shift=3。 */
    private void shortcut(int vk, int modifiers, String label) {
        if (viewOnly) {
            Toast.makeText(this, "观看模式下无法控制计算机，请先退出观看模式",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (session == null) {
            Toast.makeText(this, "尚未连接计算机", Toast.LENGTH_SHORT).show();
            return;
        }
        session.keyTap(vk, modifiers);
        appendLog("快捷操作 " + label);
        pokeMenu();
    }

    /** 观看模式开关：开时先发中立帧/松开左键再拦截，防计算机端粘键。 */
    private void toggleViewOnly() {
        if (!viewOnly) {
            cancelPointer();
            if (gamepadOverlay != null) gamepadOverlay.resetState();
            if (keyboardOpen) setKeyboardOpen(false);
            viewOnly = true;
            Toast.makeText(this, "观看模式已开启：仅显示画面，不发送输入",
                    Toast.LENGTH_SHORT).show();
        } else {
            viewOnly = false;
            if (clipboardAuto) startClipboardPoll();
            Toast.makeText(this, "已退出观看模式，可恢复控制计算机",
                    Toast.LENGTH_SHORT).show();
        }
        getSharedPreferences("stream", MODE_PRIVATE).edit()
                .putBoolean("viewOnly", viewOnly).apply();
        appendLog("观看模式=" + (viewOnly ? "开" : "关"));
        refreshMenuLabels();
    }

    /** 自定义码率：弹窗输入 Mbps，写 stream/bitrate（Kbps），重连生效。 */
    private void showCustomBitrateDialog() {
        EditText input = new EditText(this);
        input.setHint("例如 20 表示 20Mbps");
        input.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        int cur = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
        if (cur > 0) input.setText(String.valueOf(cur / 1000));
        new AlertDialog.Builder(this)
                .setTitle("自定义码率（Mbps）")
                .setMessage("码率越高，画面越清晰，流量消耗越大。1Mbps 约消耗 450MB/小时。"
                        + "修改后重新连接生效。")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    try {
                        double mbps = Double.parseDouble(
                                input.getText().toString().trim());
                        if (mbps < 0.5 || mbps > 100) {
                            Toast.makeText(this, "码率范围为 0.5 至 100 Mbps",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        int kbps = (int) Math.round(mbps * 1000);
                        getSharedPreferences("stream", MODE_PRIVATE).edit()
                                .putInt("bitrate", kbps).apply();
                        Toast.makeText(this, "自定义码率 " + mbps
                                + "Mbps 已保存，重新连接后生效", Toast.LENGTH_SHORT).show();
                        appendLog("自定义码率=" + kbps + "Kbps（重连生效）");
                        refreshMenuLabels();
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "请输入数字，例如 20",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 分辨率边长合理性：320..7680 且为偶数（H.264 要求），不合法用默认值。 */
    private static int saneDimension(int v, int fallback) {
        if (v < 320 || v > 7680) return fallback;
        return v - (v % 2);
    }

    // ---------- 电脑主机程序通道（HelperClient） ----------
    // HelperClient 界面适配接口（已与 HelperClient 实现对齐）：
    //   new HelperClient(String host, String token, Probe.Logger logger, Callback cb)
    //   token = 电脑主机程序显示的配对码/口令（与 MainActivity 配对共用一份，存 prefs helper/token）
    //   void sendFile(String fileName, byte[] data)
    //   void listFiles()                       -> cb.onFileList(List<String> 计算机端文件名)
    //   void downloadFile(String name, File destFile)
    //   void getClipboard()                    -> cb.onClipboardText(String)
    //   void setClipboard(String text)
    //   void micStart(int sampleRate) / micSendPcm(byte[] pcm16le, int length) / micStop()
    //   void power(String action)              // "shutdown" / "restart"
    //   void ping()
    //   Callback: onResult(String action, boolean ok, String message)
    //             onFileList(List<String> files) / onClipboardText(String text)
    //   约定：方法内部自开线程异步执行、不阻塞 UI；回调可在任意线程（本文件自行切 UI 线程）。
    //   传输走自研协议控制通道 TCP 48990（与 Protocol.TCP_CONTROL_PORT 一致）。
    private final HelperClient.Callback helperCallback = new HelperClient.Callback() {
        @Override
        public void onResult(String action, boolean ok, String message) {
            appendLog("主机通道 " + action + (ok ? " 成功 " : " 失败 ") + message);
            runOnUiThread(() -> {
                if ("隐私息屏".equals(action) && !ok) {
                    displayOff = !displayOff; // 电脑没执行，本地状态回滚不假装
                    refreshMenuLabels();
                }
                if ("麦克风".equals(action) && !ok && micOn) {
                    stopMic(); // 主机未接通，本地录音状态回滚
                }
                Toast.makeText(StreamActivity.this,
                        (ok ? "" : "失败：") + message, Toast.LENGTH_SHORT).show();
            });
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
                    appendLog("剪贴板已由计算机同步至手机（" + text.length() + " 字）");
                }
                if (expectingClipboardPull) {
                    expectingClipboardPull = false;
                    Toast.makeText(StreamActivity.this,
                           "已获取计算机剪贴板内容", Toast.LENGTH_SHORT).show();
                }
            });
        }
    };

    /** 拿到可用 HelperClient；没填口令时弹设置框并返回 false。 */
    private boolean ensureHelper() {
        String token = getSharedPreferences("helper", MODE_PRIVATE)
                .getString("token", "").trim();
        if (token.isEmpty()) {
            // 与串流共用配对口令：已配对就直接用，不再单独填一遍
            token = Probe.storedCredential(getFilesDir(), host);
        }
        if (token.isEmpty()) {
            Toast.makeText(this, "尚未配对，请先完成首次配对", Toast.LENGTH_LONG).show();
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
        if (!host.isEmpty()) candidates.add(host); // 当前串流主机优先，麦克风/文件不再先等旧地址超时
        if (!lanHost.isEmpty() && !candidates.contains(lanHost)) candidates.add(lanHost);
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
                    + "（优先局域网连接，不可用时自动切换远程连接）");
        }
        return true;
    }

    private void showTokenDialog() {
        EditText input = new EditText(this);
        input.setHint("主机程序显示的配对码");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setText(getSharedPreferences("helper", MODE_PRIVATE).getString("token", ""));
        new AlertDialog.Builder(this)
                .setTitle("配对口令")
                .setMessage("请输入与计算机端主机程序一致的配对码。文件传输、剪贴板、"
                        + "麦克风与远程电源管理均通过该配对码进行身份验证。")
                .setView(input)
                .setPositiveButton("保存并测试连接", (d, w) -> {
                    String token = input.getText().toString().trim();
                    getSharedPreferences("helper", MODE_PRIVATE).edit()
                            .putString("token", token).apply();
                    helper = null;
                    helperKey = "";
                    if (ensureHelper()) {
                        helper.ping();
                        Toast.makeText(this, "配对码已保存，正在测试连接…",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 文件传输 ----------

    /** 手柄外观：按钮颜色 / 透明度 / 立体深度，拖动即时预览并保存；
     *  键位位置在「手柄按键」编辑模式里拖拽挪动。 */
    private void showGamepadAppearanceDialog() {
        final String[] colorNames = {"跟随样式", "绿色", "蓝色", "红色", "紫色", "橙色", "白色"};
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
                if (fromUser) applyAppearance(null, (progress + 20) / 100f, -1);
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
                if (fromUser) applyAppearance(null, -1, progress / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        box.addView(depthBar);

        TextView hint = new TextView(this);
        hint.setText("键位位置：在菜单「手柄按键」中进入编辑模式，拖动按键调整位置，松开后自动保存。");
        hint.setTextSize(13);
        box.addView(hint);

        // 预览：切到手柄模式让覆盖层露出来（菜单已收起）
        setInputMode(MODE_GAMEPAD);
        new AlertDialog.Builder(this)
                .setTitle("手柄外观（" + gamepadOverlay.skinName() + " 样式）")
                .setView(box)
                .setPositiveButton("完成", null)
                .setNeutralButton("拖拽调整键位", (d, w) -> {
                    gamepadOverlay.setEditMode(true);
                    chromeSuppressed = true;
                    updateChrome();
                    Toast.makeText(this, "拖动按键调整位置，点击右上角「完成」保存",
                            Toast.LENGTH_LONG).show();
                })
                .show();
    }

    /** color=null/alpha<0/depth<0 表示该项不变。 */
    private void applyAppearance(Integer color, float alpha, float depth) {
        gamepadOverlay.setAppearance(
                color != null ? color : gamepadOverlay.btnColor(),
                alpha >= 0 ? alpha : gamepadOverlay.btnAlpha(),
                depth >= 0 ? depth : gamepadOverlay.btnDepth());
    }

    private void showFileDialog() {
        if (!ensureHelper()) return;
        new AlertDialog.Builder(this)
                .setTitle("文件传输")
                .setMessage("同一 WiFi 网络下自动使用局域网高速直连；"
                        + "不在同一 WiFi 网络下自动使用远程连接。")
                .setItems(new String[]{"发送文件至计算机", "从计算机接收文件"}, (d, which) -> {
                    if (which == 0) {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        pickingFile = true;
                        startActivityForResult(intent, REQ_PICK_FILE);
                    } else {
                        Toast.makeText(this, "正在获取计算机文件列表…", Toast.LENGTH_SHORT).show();
                        helper.listFiles();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRemoteFileList(List<String> files) {
        if (files == null || files.isEmpty()) {
            Toast.makeText(this, "计算机端暂无可接收文件", Toast.LENGTH_LONG).show();
            return;
        }
        String[] names = files.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("点击文件即可接收至手机")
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
                            new HelperClient.SimpleCallback() {
                                @Override
                                public void onSuccess(String message) {
                                    String saved = saveToDownloads(dest, safe);
                                    finishTransfer(true, message
                                            + "，已保存到" + saved);
                                }

                                @Override
                                public void onError(String message) {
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
        pickingFile = false;
        handler.removeCallbacks(backgroundDisconnect);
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
                    if (in == null) throw new IllegalStateException("无法打开该文件");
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
                    helper.sendStream(name, bytes.length, new java.io.ByteArrayInputStream(bytes),
                            (done, total, percent, bps) -> runOnUiThread(() ->
                                    updateTransferText(done, total, percent, bps)), transferCallback());
                }
            } catch (Exception e) {
                appendLog("发送文件失败: " + e.getMessage());
                finishTransfer(false, "发送失败：" + e.getMessage());
            }
        }, "file-send");
        t.setDaemon(true);
        t.start();
    }

    /** 接收文件另存到系统「下载」目录，文件管理器里能直接找到。 */
    private String saveToDownloads(File src, String name) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                android.content.ContentValues cv =
                        new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                Uri uri = getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cv);
                if (uri != null) {
                    try (InputStream in = new java.io.FileInputStream(src);
                         java.io.OutputStream out =
                                 getContentResolver().openOutputStream(uri)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    return "下载目录/" + name;
                }
            } catch (Exception e) {
                appendLog("保存到下载目录失败: " + e);
            }
        }
        return src.getAbsolutePath();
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

    // ---------- 传输进度弹窗（连接路线 + 进度 + 速度） ----------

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
        transferText.setText("正在选择连接路线：优先局域网直连，不可用时自动切换远程连接…");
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
                ? "正在选择连接路线：优先局域网直连，不可用时自动切换远程连接…"
                : ("局域网直连".equals(transferRoute)
                        ? " 局域网直连（同一 WiFi）" : " 远程连接");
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
            if (in == null) throw new IllegalStateException("无法打开该文件");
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
            if (!clipboardAuto || finishingSession || viewOnly) return;
            if (ensureHelperQuiet()) {
                String local = readLocalClipboard();
                if (local != null && !local.equals(lastSyncedClipboard)) {
                    lastSyncedClipboard = local;
                    helper.setClipboard(local);
                    appendLog("剪贴板已由手机同步至计算机（" + local.length() + " 字）");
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
               "自动同步：" + (clipboardAuto ? "已开启（点击关闭）" : "已关闭（点击开启）"),
               "发送手机剪贴板至计算机",
               "获取计算机剪贴板至手机"};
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
                                Toast.makeText(this, "剪贴板自动同步已开启",
                                        Toast.LENGTH_SHORT).show();
                            } else {
                                clipboardAuto = false;
                                refreshMenuLabels();
                            }
                        } else {
                            handler.removeCallbacks(clipboardPollRunnable);
                            Toast.makeText(this, "剪贴板自动同步已关闭",
                                    Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 1) {
                        if (!ensureHelper()) return;
                        String local = readLocalClipboard();
                        if (local == null || local.isEmpty()) {
                            Toast.makeText(this, "手机剪贴板为空", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        lastSyncedClipboard = local;
                        helper.setClipboard(local);
                        Toast.makeText(this, "已发送至计算机", Toast.LENGTH_SHORT).show();
                    } else {
                        if (!ensureHelper()) return;
                        expectingClipboardPull = true;
                        helper.getClipboard();
                        Toast.makeText(this, "正在获取…", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 麦克风上行 ----------

    private void toggleMic() {
        if (viewOnly && !micOn) {
            Toast.makeText(this, "观看模式下无法开启麦克风，请先退出观看模式",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (micOn) {
            stopMic();
            Toast.makeText(this, "麦克风已关闭", Toast.LENGTH_SHORT).show();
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
                Toast.makeText(this, "未授予录音权限，无法开启麦克风", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startMic() {
        if (micOn) return;
        if (!ensureHelper()) return;
        int minBuf = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, 1920 * 4);
        try {
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize);
        } catch (SecurityException e) {
            Toast.makeText(this, "录音权限已被拒绝", Toast.LENGTH_LONG).show();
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
        appendLog("麦克风已开启 " + MIC_SAMPLE_RATE + "Hz PCM 上行（建议佩戴耳机以避免回声）");
        Toast.makeText(this, "麦克风已开启，建议佩戴耳机", Toast.LENGTH_SHORT).show();
        micThread = new Thread(() -> {
            byte[] buf = new byte[1920]; // 20ms@48k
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
        appendLog("麦克风已关闭");
    }

    // ---------- 远程关机/重启（二次确认） ----------

    private void confirmPower(String action, String label) {
        if (viewOnly) {
            Toast.makeText(this, "观看模式下无法控制计算机，请先退出观看模式",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureHelper()) return;
        new AlertDialog.Builder(this)
                .setTitle("远程" + label)
                .setMessage("确定要对计算机执行" + label + "操作吗？串流将立即断开。")
                .setPositiveButton("继续", (d, w) -> new AlertDialog.Builder(this)
                        .setTitle("再次确认")
                        .setMessage("执行后计算机将立即" + (label.startsWith("关闭") ? "关机" : "重启") + "，未保存的数据将会丢失。确定要执行吗？")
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

    /** UU 式列表行：图标 + 标题（按钮左对齐透明底）+ 右侧箭头，分组卡片毛玻璃。 */
    private LinearLayout listRow(String icon, Button btn) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(frostedBg(false));
        row.setElevation(0);
        row.setPadding(dp(12), dp(2), dp(10), dp(2));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        rlp.topMargin = dp(6);
        row.setLayoutParams(rlp);
        TextView ic = new TextView(this);
        ic.setText(icon);
        ic.setTextColor(0xff8af5dc);
        ic.setTextSize(17);
        row.addView(ic, new LinearLayout.LayoutParams(dp(28), LinearLayout.LayoutParams.WRAP_CONTENT));
        btn.setBackgroundColor(Color.TRANSPARENT);
        btn.setElevation(0);
        btn.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        btn.setTextSize(15);
        row.addView(btn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        // 开关类行（标题含 开/关）右侧显示长方形浮雕开关，其余显示箭头
        String t = btn.getText() == null ? "" : btn.getText().toString();
        if (t.contains(":开") || t.contains(":关") || t.contains("观看模式")) {
            boolean checked = t.contains(":开") || t.contains("退出观看");
            Button sw = new Button(this);
            sw.setText(checked ? "开" : "关");
            sw.setTextSize(13);
            sw.setTextColor(Color.WHITE);
            sw.setAllCaps(false);
            sw.setMinWidth(0);
            sw.setMinimumWidth(0);
            sw.setBackground(switchBg(checked));
            sw.setElevation(dp(3));
            sw.setStateListAnimator(null);
            sw.setPadding(dp(18), dp(4), dp(18), dp(4));
            sw.setOnClickListener(v -> btn.performClick());
            btn.setTag(sw);
            row.addView(sw);
            return row;
        }
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(18);
        arrow.setTextColor(Color.argb(160, 255, 255, 255));
        row.addView(arrow);
        row.setOnClickListener(v -> btn.performClick());
        return row;
    }

    private void syncSwitch(Button b, boolean checked) {
        if (b != null && b.getTag() instanceof Button) {
            Button sw = (Button) b.getTag();
            sw.setText(checked ? "开" : "关");
            sw.setBackground(switchBg(checked));
        }
    }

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
            if (i > 0) lp.leftMargin = dp(6);
            child.setLayoutParams(lp);
        }
    }

    private void setMenuVisible(boolean visible) {
        menuVisibleState = visible;
        runOnUiThread(() -> {
            updateChrome();
            handler.removeCallbacks(hideMenuRunnable);
            // 菜单不自动隐藏：打开后一直停留，手动点「收起」才关闭
        });
    }

    /**
     * 悬浮层显隐总控：菜单面板 / 空白遮罩 / 悬浮按钮 / 性能叠加。
     * 单菜单一体：打开显示面板+遮罩（点空白关闭），关闭只留悬浮按钮入口；
     * 画中画与手柄键位编辑时全部隐藏。性能叠加在菜单关时按 perfOverlay 显示。
     */
    private void updateChrome() {
        if (menuPanel == null || menuScroll == null) return;
        boolean menu = menuVisibleState && !inPip && !chromeSuppressed; // 键位编辑时面板+遮罩全隐，不挡拖拽
        if (menu && !drawerShown) {
            drawerShown = true;
            menuScroll.animate().cancel();
            menuScroll.setVisibility(View.VISIBLE);
            menuScroll.setTranslationX(drawerWidthPx);
            menuScroll.animate().translationX(0f).setDuration(240)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } else if (!menu && drawerShown) {
            drawerShown = false;
            menuScroll.animate().cancel();
            if (inPip) {
                menuScroll.setVisibility(View.GONE);
                menuScroll.setTranslationX(drawerWidthPx);
            } else {
                menuScroll.animate().translationX(drawerWidthPx).setDuration(200)
                        .setInterpolator(new AccelerateInterpolator())
                        .withEndAction(() -> {
                            if (!drawerShown) menuScroll.setVisibility(View.GONE);
                        }).start();
            }
        }
        if (menuScrim != null) {
            menuScrim.setVisibility(menu ? View.VISIBLE : View.GONE);
        }
        if (floatButton != null) {
            // 菜单唯一入口：关闭时显示悬浮按钮，打开时隐藏
            boolean showFloat = !menu && !chromeSuppressed && !inPip;
            floatButton.setVisibility(showFloat ? View.VISIBLE : View.GONE);
        }
        if (perfOverlayView != null) {
            perfOverlayView.setVisibility(perfOverlayOn && !menu
                    && !chromeSuppressed && !inPip ? View.VISIBLE : View.GONE);
        }
    }

    /** 菜单不自动隐藏（手动关闭），保留此方法兼容各按钮调用。 */
    private void pokeMenu() {
        handler.removeCallbacks(hideMenuRunnable);
    }

    private TextView menuGroupLabel(String s) {
        TextView label = new TextView(this);
        label.setText(s);
        label.setTextSize(12);
        label.setTextColor(0xffa9bfdc);
        label.setPadding(dp(4), dp(10), 0, 0);
        return label;
    }

    private void setKeyboardOpen(boolean open) {
        if (open && inputMode == MODE_GAMEPAD) return; // 手柄模式不弹输入法
        if (open && viewOnly) {
            Toast.makeText(this, "观看模式下无法输入，请先退出观看模式",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        keyboardOpen = open;
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (open) {
            keyboardCapture.requestFocus();
            imm.showSoftInput(keyboardCapture, InputMethodManager.SHOW_IMPLICIT);
            appendLog("键盘已打开，输入的文字将发送至计算机");
        } else {
            imm.hideSoftInputFromWindow(keyboardCapture.getWindowToken(), 0);
            stickyModifiers = 0;
            hideSystemBars();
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
                    if (viewOnly) return true;
                    if (session != null && text != null && text.length() > 0) {
                        // 单个换行按回车键发，其余整段 UTF8（含中文上屏）
                        if (text.length() == 1 && text.charAt(0) == '\n') {
                            session.keyTap(0x0D, stickyModifiers);
                            stickyModifiers = 0;
                                        } else {
                            session.sendUtf8Text(text.toString());
                        }
                    }
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (viewOnly) return true;
                    if (session != null) {
                        for (int i = 0; i < beforeLength; i++) session.keyTap(0x08, 0);
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (viewOnly) return true;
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
            if (viewOnly) return true;
            int vk = androidToVk(keyCode);
            if (vk != 0 && session != null) {
                session.keyEvent(vk, true, metaToModifiers(event) | stickyModifiers);
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public boolean onKeyUp(int keyCode, KeyEvent event) {
            if (viewOnly) return true;
            int vk = androidToVk(keyCode);
            if (vk != 0 && session != null) {
                session.keyEvent(vk, false, metaToModifiers(event));
                return true;
            }
            return super.onKeyUp(keyCode, event);
        }
    }

    /** 抽屉内按钮允许换行，在窄屏上按可用宽度调整文字。 */
    private Button overlayButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(Color.rgb(235, 240, 247));
        b.setAllCaps(false);
        b.setMaxLines(2);
        b.setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1,
                android.util.TypedValue.COMPLEX_UNIT_SP);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setBackground(frostedBg(false));
        b.setStateListAnimator(null); // 去掉默认按压抬升，保持毛玻璃柔和阴影
        b.setElevation(0);
        b.setPadding(dp(3), dp(4), dp(3), dp(4));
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
