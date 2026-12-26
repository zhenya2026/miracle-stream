package com.miracle.stream;

import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Log;
import android.util.Rational;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.tabs.TabLayout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 串流页（Material 3 + XML 布局重构）：
 * 全屏横屏 SurfaceView + MediaCodec H.264 低延迟硬解 + 右侧滑出式控制抽屉。
 * 所有开关均使用真实 MaterialSwitch，无假开关；支持真·手柄锁定、实时画质/码率/帧率/分辨率调节、
 * 画中画小窗、文件传输、剪贴板同步、麦克风上行与隐私息屏。
 */
public class StreamActivity extends AppCompatActivity {
    static final String EXTRA_HOST = "host";
    static final String EXTRA_SESSION_URL = "sessionUrl";
    static final String EXTRA_PAIRING_CODE = "pairingCode";
    static final String EXTRA_APP_TITLE = "appTitle";
    static final String EXTRA_FPS = "fps";
    static final String EXTRA_BITRATE = "bitrateKbps";
    static final String EXTRA_REMOTE = "remote";
    static final String EXTRA_WIDTH = "width";
    static final String EXTRA_HEIGHT = "height";

    static final int MODE_MOUSE = 0;
    static final int MODE_TOUCH = 1;
    static final int MODE_GAMEPAD = 2;

    private static final int REQ_PICK_FILE = 41;
    private static final int REQ_MIC_PERMISSION = 42;
    private static final int MIC_SAMPLE_RATE = 48000;
    private static final long MAX_SEND_FILE_BYTES = 32L * 1024 * 1024;

    private static final int[] FPS_CHOICES = {30, 60, 90, 120, 144, 0};
    private static final int[] QUALITY_KBPS = {0, 8000, 14000, 30000};
    private static final int[][] RESOLUTION_CHOICES = {{1280, 720}, {1920, 1080}, {2560, 1440}, {2340, 1080}};
    private static final String[] RESOLUTION_LABELS = {"720P", "1080P", "2K", "全面屏"};
    private static final float[] MOUSE_SPEEDS = {0.6f, 1.0f, 1.5f};
    private static final String[] MOUSE_SPEED_LABELS = {"慢", "中", "快"};

    private int WIDTH = 1920;
    private int HEIGHT = 1080;
    private int sessionFps = 60;
    private int sessionBitrateKbps = 14000;
    private int inputMode = MODE_MOUSE;
    private int displayMode;
    private int mouseSpeedIdx = 1;
    private boolean viewOnly;
    private boolean perfOverlayOn = true;
    private boolean lowLatency = true;
    private boolean preferHevc = true;
    private boolean preferHdr;
    private volatile String activeCodec = "h264";
    private volatile boolean activeHdr;
    private boolean muted;
    private boolean gamepadLocked = true;
    private boolean lockOnExit;
    private boolean lockSent;
    private boolean remoteMuted;
    private boolean displayOff;
    private boolean displayRestoreSent;
    private boolean inPip;
    private boolean menuVisibleState = true;
    private boolean drawerShown;
    private boolean chromeSuppressed;
    private boolean pickingFile;
    private boolean wasBackground;
    private boolean syncingSwitches;

    private String host = "";
    private boolean remote;
    private String appTitle = "";
    private StreamControl session;
    private volatile boolean sessionStarted;
    private volatile boolean finishingSession;
    private volatile String sessionStatus = "正在连接…";
    private volatile String errorStatus;

    private FrameLayout rootLayout;
    private SurfaceView surfaceView;
    private GamepadOverlay gamepadOverlay;
    private TextView tvPerfOverlay, tvStreamStatus, tvTraffic, tvStreamLog;
    private ScrollView streamLogScroll, menuDrawer;
    private View panelStreamLog, menuScrim;
    private MaterialButton btnFloatMenu, btnModeMouse, btnModeTouch;
    private MaterialButton btnPadSkin, btnPadDeadzone, btnMouseSpeed, btnClipboard;
    private final MaterialButton[] fpsButtons = new MaterialButton[6];
    private final MaterialButton[] qualityButtons = new MaterialButton[5];
    private final MaterialButton[] resolutionButtons = new MaterialButton[RESOLUTION_CHOICES.length];
    private final MaterialButton[] displayModeButtons = new MaterialButton[3];
    private final View[] tabPages = new View[5];

    private MaterialSwitch swGamepad, swViewOnly, swPerfOverlay, swLowLatency;
    private MaterialSwitch swPadLock, swPadVibrate, swPadSwapAB, swSound, swMic;
    private MaterialSwitch swLockExit, swRemoteMute, swDisplayOff;

    private KeyboardCaptureView keyboardCapture;
    private boolean keyboardOpen;
    private int stickyModifiers;
    private int drawerWidthPx;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final PointerPosition pointer = new PointerPosition();
    private int desktopW, desktopH;

    // 解码器状态
    private final Object codecLock = new Object();
    private MediaCodec codec;
    private Surface surface;
    private boolean surfaceReady;
    private byte[] sps;
    private byte[] pps;
    private byte[] pendingFrame;
    private boolean awaitingIdr = true;
    private long awaitingIdrSinceMs;
    private long codecCreatedAtMs;
    private volatile boolean outputRunning;
    private Thread outputThread;

    // Helper 通道（文件 / 剪贴板 / 麦克风 / 电源 / 息屏）
    private HelperClient helper;
    private String helperKey = "";
    private TransferUiHelper transferUi;
    private boolean clipboardAuto;
    private String lastSyncedClipboard;
    private boolean expectingClipboardPull;
    private volatile boolean micOn;
    private AudioRecord audioRecord;
    private Thread micThread;

    // 统计
    private volatile long renderedFrames;
    private volatile boolean firstRendered;
    private long fedFrames;
    private long droppedNoBuffer;
    private long droppedPreCodec;
    private long lastPreCodecLogMs;
    private long lastRenderedSnapshot;
    private long lastStatsMs;

    private final Runnable backgroundDisconnect = () -> {
        appendLog("切后台超过宽限期，断开串流防发热");
        stopAndFinish(true);
    };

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
        LanNetwork.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestMaxRefreshRate();
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        setContentView(R.layout.activity_stream);
        transferUi = new TransferUiHelper(this);

        loadPreferencesAndIntent();
        bindViews();
        setupSurfaceAndGamepad();
        setupDrawerControls();
        setupKeyboardView();

        hideSystemBars();
        setInputMode(inputMode);
        refreshMenuUi();
        updateChrome();

        if (viewOnly) {
            Toast.makeText(this, "观看模式：仅观看不控制，打开菜单可退出", Toast.LENGTH_LONG).show();
        }
        if (clipboardAuto) startClipboardPoll();

        startStreamSession();
    }

    private void requestMaxRefreshRate() {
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
    }

    private void loadPreferencesAndIntent() {
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null) host = "";
        remote = getIntent().getBooleanExtra(EXTRA_REMOTE, false);
        appTitle = getIntent().getStringExtra(EXTRA_APP_TITLE);
        if (appTitle == null) appTitle = "";

        SharedPreferences prefs = getSharedPreferences("stream", MODE_PRIVATE);
        mouseSpeedIdx = Math.max(0, Math.min(2, prefs.getInt("mouseSpeedIdx", 1)));
        inputMode = prefs.getInt("inputMode", MODE_MOUSE);
        if (inputMode < MODE_MOUSE || inputMode > MODE_GAMEPAD) inputMode = MODE_MOUSE;
        muted = prefs.getBoolean("muted", false);
        viewOnly = prefs.getBoolean("viewOnly", false);
        perfOverlayOn = prefs.getBoolean("perfOverlay", true);
        lowLatency = prefs.getBoolean("lowLatency", true);
        preferHevc = prefs.getBoolean("preferHevc", true);
        preferHdr = prefs.getBoolean("preferHdr", false);
        gamepadLocked = prefs.getBoolean("gamepadLocked", true);
        displayMode = Math.max(0, Math.min(2, prefs.getInt("displayMode", 0)));

        WIDTH = getIntent().getIntExtra(EXTRA_WIDTH, 0);
        HEIGHT = getIntent().getIntExtra(EXTRA_HEIGHT, 0);
        if (WIDTH <= 0) WIDTH = prefs.getInt("width", 1920);
        if (HEIGHT <= 0) HEIGHT = prefs.getInt("height", 1080);
        WIDTH = saneDimension(WIDTH, 1920);
        HEIGHT = saneDimension(HEIGHT, 1080);

        SharedPreferences helperPrefs = getSharedPreferences("helper", MODE_PRIVATE);
        clipboardAuto = helperPrefs.getBoolean("clipboardAuto", false);
        lockOnExit = helperPrefs.getBoolean("lockOnExit", false);
    }

    private void bindViews() {
        rootLayout = findViewById(R.id.stream_root);
        surfaceView = findViewById(R.id.stream_surface);
        tvPerfOverlay = findViewById(R.id.tv_perf_overlay);
        btnFloatMenu = findViewById(R.id.btn_float_menu);
        panelStreamLog = findViewById(R.id.panel_stream_log);
        tvStreamLog = findViewById(R.id.tv_stream_log);
        streamLogScroll = findViewById(R.id.stream_log_scroll);
        menuScrim = findViewById(R.id.menu_scrim);
        menuDrawer = findViewById(R.id.menu_drawer);
        tvStreamStatus = findViewById(R.id.tv_stream_status);
        tvTraffic = findViewById(R.id.tv_traffic);

        tabPages[0] = findViewById(R.id.tab_page_op);
        tabPages[1] = findViewById(R.id.tab_page_disp);
        tabPages[2] = findViewById(R.id.tab_page_dev);
        tabPages[3] = findViewById(R.id.tab_page_sec);
        tabPages[4] = findViewById(R.id.tab_page_more);

        btnModeMouse = findViewById(R.id.btn_mode_mouse);
        btnModeTouch = findViewById(R.id.btn_mode_touch);
        btnPadSkin = findViewById(R.id.btn_pad_skin);
        btnPadDeadzone = findViewById(R.id.btn_pad_deadzone);
        btnMouseSpeed = findViewById(R.id.btn_mouse_speed);
        btnClipboard = findViewById(R.id.btn_clipboard);

        swGamepad = findViewById(R.id.sw_gamepad);
        swViewOnly = findViewById(R.id.sw_view_only);
        swPerfOverlay = findViewById(R.id.sw_perf_overlay);
        swLowLatency = findViewById(R.id.sw_low_latency);
        swPadLock = findViewById(R.id.sw_pad_lock);
        swPadVibrate = findViewById(R.id.sw_pad_vibrate);
        swPadSwapAB = findViewById(R.id.sw_pad_swap_ab);
        swSound = findViewById(R.id.sw_sound);
        swMic = findViewById(R.id.sw_mic);
        swLockExit = findViewById(R.id.sw_lock_exit);
        swRemoteMute = findViewById(R.id.sw_remote_mute);
        swDisplayOff = findViewById(R.id.sw_display_off);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        drawerWidthPx = Math.min(dp(420), Math.max(dp(300), (int) (screenW * 0.44f)));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) menuDrawer.getLayoutParams();
        lp.width = drawerWidthPx;
        menuDrawer.setLayoutParams(lp);
        menuDrawer.setTranslationX(drawerWidthPx);
    }

    private void setupSurfaceAndGamepad() {
        surfaceView.getHolder().setFixedSize(WIDTH, HEIGHT);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                synchronized (codecLock) {
                    surface = holder.getSurface();
                    surfaceReady = surface != null && surface.isValid();
                    applySurfaceFrameRate();
                    maybeCreateCodecLocked();
                    feedPendingLocked();
                }
                appendLog("Surface 就绪");
                if (wasBackground && session != null) session.requestIdrThrottled();
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                synchronized (codecLock) {
                    Surface cur = holder.getSurface();
                    if (cur != surface || cur == null || !cur.isValid()) {
                        surface = cur;
                        surfaceReady = cur != null && cur.isValid();
                        releaseCodecLocked();
                        awaitingIdr = true;
                        pendingFrame = null;
                        applySurfaceFrameRate();
                        maybeCreateCodecLocked();
                    }
                }
                if (wasBackground && session != null) session.requestIdrThrottled();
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

        rootLayout.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyDisplayLayout());
        surfaceView.setOnTouchListener(this::onStreamTouch);

        gamepadOverlay = new GamepadOverlay(this);
        gamepadOverlay.setLocked(gamepadLocked);
        gamepadOverlay.setListener(new GamepadOverlay.Listener() {
            @Override
            public void onState(int buttons, float lx, float ly,
                                float rx, float ry, float lt, float rt) {
                if (viewOnly || session == null) return;
                session.gamepadState(buttons, lx, ly, rx, ry, lt, rt);
            }

            @Override
            public void onEditDone() {
                Toast.makeText(StreamActivity.this, "键位已保存", Toast.LENGTH_SHORT).show();
                chromeSuppressed = false;
                setMenuVisible(true);
            }
        });
        FrameLayout padContainer = findViewById(R.id.gamepad_container);
        padContainer.addView(gamepadOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void applySurfaceFrameRate() {
        if (Build.VERSION.SDK_INT >= 30 && surface != null && surface.isValid()) {
            try {
                surface.setFrameRate(sessionFps > 0 ? sessionFps : 60,
                        Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            } catch (Exception ignored) {
            }
        }
    }

    private void setupDrawerControls() {
        btnFloatMenu.setOnClickListener(v -> setMenuVisible(true));
        findViewById(R.id.btn_drawer_close).setOnClickListener(v -> setMenuVisible(false));
        menuScrim.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) setMenuVisible(false);
            return true;
        });

        findViewById(R.id.btn_stream_log_copy).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("stream-log", tvStreamLog.getText()));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btn_stream_log_close).setOnClickListener(v ->
                panelStreamLog.setVisibility(View.GONE));

        // 顶部快捷
        findViewById(R.id.btn_quick_keyboard).setOnClickListener(v -> {
            setMenuVisible(false);
            setKeyboardOpen(!keyboardOpen);
        });
        findViewById(R.id.btn_quick_files).setOnClickListener(v -> {
            setMenuVisible(false);
            showFileDialog();
        });
        findViewById(R.id.btn_quick_desktop).setOnClickListener(v -> {
            setMenuVisible(false);
            shortcut(0x44, 8, "显示桌面 Win+D");
        });
        findViewById(R.id.btn_quick_windows).setOnClickListener(v -> {
            setMenuVisible(false);
            shortcut(0x09, 8, "所有窗口 Win+Tab");
        });

        // 五页签
        TabLayout tabs = findViewById(R.id.drawer_tabs);
        String[] tabNames = {"操作", "显示", "外设", "安全", "更多"};
        for (String name : tabNames) tabs.addTab(tabs.newTab().setText(name));
        tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) {
                int pos = tab.getPosition();
                for (int i = 0; i < tabPages.length; i++) {
                    tabPages[i].setVisibility(i == pos ? View.VISIBLE : View.GONE);
                }
                menuDrawer.scrollTo(0, 0);
            }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });

        // 页 0：操作
        btnModeMouse.setOnClickListener(v -> setInputMode(MODE_MOUSE));
        btnModeTouch.setOnClickListener(v -> setInputMode(MODE_TOUCH));
        swGamepad.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            setInputMode(checked ? MODE_GAMEPAD : MODE_MOUSE);
            if (checked) {
                setMenuVisible(false);
                Toast.makeText(this, "虚拟手柄已开启", Toast.LENGTH_SHORT).show();
            }
        });
        swViewOnly.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            toggleViewOnly();
        });
        findViewById(R.id.btn_op_taskmgr).setOnClickListener(v -> shortcut(0x1B, 3, "任务管理器 Ctrl+Shift+Esc"));
        findViewById(R.id.btn_op_lock).setOnClickListener(v -> shortcut(0x4C, 8, "锁定桌面 Win+L"));
        findViewById(R.id.btn_op_restart).setOnClickListener(v -> {
            setMenuVisible(false);
            confirmPower("restart", "重启计算机");
        });
        findViewById(R.id.btn_op_shutdown).setOnClickListener(v -> {
            setMenuVisible(false);
            confirmPower("shutdown", "关闭计算机");
        });
        findViewById(R.id.btn_op_help).setOnClickListener(v -> showGestureHelp());

        // 页 1：显示（动态填装选项行）
        LinearLayout rowFps1 = findViewById(R.id.row_fps_1);
        LinearLayout rowFps2 = findViewById(R.id.row_fps_2);
        for (int i = 0; i < FPS_CHOICES.length; i++) {
            final int choice = FPS_CHOICES[i];
            MaterialButton btn = makeChip(choice <= 0 ? "不限制" : choice + "帧");
            btn.setOnClickListener(v -> {
                getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("fps", choice).apply();
                int eff = effectiveFps(choice);
                sessionFps = eff;
                applySurfaceFrameRate();
                boolean live = session != null && session.reconfigure(0, 0, eff, 0);
                Toast.makeText(this, "帧率已设为 " + (choice <= 0 ? "不限制(" + eff + "帧)" : eff + "帧")
                        + (live ? "，实时生效" : "，重连生效"), Toast.LENGTH_SHORT).show();
                refreshMenuUi();
            });
            fpsButtons[i] = btn;
            addChipToRow(i < 3 ? rowFps1 : rowFps2, btn, i % 3 > 0);
        }

        LinearLayout rowQ1 = findViewById(R.id.row_quality_1);
        LinearLayout rowQ2 = findViewById(R.id.row_quality_2);
        String[] qNames = {"自动", "高清8M", "超清14M", "原画30M", "自定义"};
        for (int i = 0; i < qNames.length; i++) {
            final int idx = i;
            MaterialButton btn = makeChip(qNames[i]);
            btn.setOnClickListener(v -> {
                if (idx == qNames.length - 1) {
                    setMenuVisible(false);
                    showCustomBitrateDialog();
                    return;
                }
                int prefKbps = QUALITY_KBPS[idx];
                int wireKbps = prefKbps == 0 ? 20000 : prefKbps; // 自动=20Mbps上限，确保实时生效
                getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("bitrate", prefKbps).apply();
                sessionBitrateKbps = wireKbps;
                boolean live = session != null && session.reconfigure(0, 0, 0, wireKbps);
                Toast.makeText(this, "画质已切换为「" + qNames[idx] + "」"
                        + (live ? "，实时生效" : "，重连生效"), Toast.LENGTH_SHORT).show();
                refreshMenuUi();
            });
            qualityButtons[i] = btn;
            addChipToRow(i < 3 ? rowQ1 : rowQ2, btn, (i < 3 ? i : i - 3) > 0);
        }

        LinearLayout rowRes = findViewById(R.id.row_res);
        for (int i = 0; i < RESOLUTION_CHOICES.length; i++) {
            final int w = RESOLUTION_CHOICES[i][0];
            final int h = RESOLUTION_CHOICES[i][1];
            MaterialButton btn = makeChip(RESOLUTION_LABELS[i]);
            btn.setOnClickListener(v -> {
                getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("width", w).putInt("height", h).apply();
                applyStreamResolution(w, h);
                boolean live = session != null && session.reconfigure(w, h, 0, 0);
                Toast.makeText(this, "串流分辨率已调整为 " + w + "×" + h + (live ? "，实时生效" : "，重连生效"), Toast.LENGTH_SHORT).show();
                refreshMenuUi();
            });
            resolutionButtons[i] = btn;
            addChipToRow(rowRes, btn, i > 0);
        }

        findViewById(R.id.btn_desktop_res).setOnClickListener(v -> {
            if (session == null || !session.requestDesktopResolutions()) {
                Toast.makeText(this, "尚未连接到电脑", Toast.LENGTH_SHORT).show();
                return;
            }
            setMenuVisible(false);
            Toast.makeText(this, "正在读取电脑显示器支持的分辨率…", Toast.LENGTH_SHORT).show();
        });

        LinearLayout rowDisp = findViewById(R.id.row_disp_mode);
        String[] dNames = {"完整等比", "铺满裁切", "拉伸铺满"};
        for (int i = 0; i < dNames.length; i++) {
            final int mode = i;
            MaterialButton btn = makeChip(dNames[i]);
            btn.setOnClickListener(v -> {
                displayMode = mode;
                getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("displayMode", mode).apply();
                applyDisplayLayout();
                refreshMenuUi();
            });
            displayModeButtons[i] = btn;
            addChipToRow(rowDisp, btn, i > 0);
        }

        swPerfOverlay.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            perfOverlayOn = checked;
            getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("perfOverlay", checked).apply();
            updateChrome();
        });
        swLowLatency.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            lowLatency = checked;
            getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("lowLatency", checked).apply();
            Toast.makeText(this, "低延迟硬解已" + (checked ? "开启" : "关闭") + "，重连后生效", Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btn_pip).setOnClickListener(v -> enterPip());

        // 页 2：外设
        findViewById(R.id.btn_pad_edit).setOnClickListener(v -> {
            setInputMode(MODE_GAMEPAD);
            gamepadOverlay.setEditMode(true);
            chromeSuppressed = true;
            setMenuVisible(false);
            Toast.makeText(this, "拖动按键调整位置，点击右上角「完成」保存", Toast.LENGTH_LONG).show();
        });
        btnPadSkin.setOnClickListener(v -> {
            int next = (gamepadOverlay.skin() + 1) % GamepadOverlay.SKIN_NAMES.length;
            gamepadOverlay.setSkin(next);
            setInputMode(MODE_GAMEPAD);
            refreshMenuUi();
            Toast.makeText(this, "手柄样式已切换为 " + gamepadOverlay.skinName(), Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btn_pad_appear).setOnClickListener(v -> {
            setMenuVisible(false);
            showGamepadAppearanceDialog();
        });
        btnPadDeadzone.setOnClickListener(v -> {
            float[] choices = {0f, 0.06f, 0.12f, 0.20f};
            float cur = gamepadOverlay.deadzoneValue();
            int nextIdx = 0;
            for (int i = 0; i < choices.length; i++) {
                if (Math.abs(choices[i] - cur) < 0.001f) nextIdx = (i + 1) % choices.length;
            }
            getSharedPreferences("gamepad", MODE_PRIVATE).edit().putFloat("deadzone", choices[nextIdx]).apply();
            gamepadOverlay.reloadSettings();
            refreshMenuUi();
        });
        btnMouseSpeed.setOnClickListener(v -> {
            mouseSpeedIdx = (mouseSpeedIdx + 1) % 3;
            getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("mouseSpeedIdx", mouseSpeedIdx).apply();
            refreshMenuUi();
        });
        swPadLock.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            gamepadLocked = checked;
            gamepadOverlay.setLocked(checked);
            getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("gamepadLocked", checked).apply();
            Toast.makeText(this, checked
                    ? "手柄锁定已开启：点击按键外不触发鼠标"
                    : "手柄锁定已关闭：点击按键外可操作鼠标", Toast.LENGTH_SHORT).show();
        });
        swPadVibrate.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            getSharedPreferences("gamepad", MODE_PRIVATE).edit().putBoolean("vibrate", checked).apply();
            gamepadOverlay.reloadSettings();
        });
        swPadSwapAB.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            getSharedPreferences("gamepad", MODE_PRIVATE).edit().putBoolean("swapAB", checked).apply();
            gamepadOverlay.reloadSettings();
        });
        swSound.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            muted = !checked;
            getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("muted", muted).apply();
            if (session != null) session.setMuted(muted);
        });
        swMic.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            toggleMic();
        });

        // 页 3：安全
        swLockExit.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            lockOnExit = checked;
            getSharedPreferences("helper", MODE_PRIVATE).edit().putBoolean("lockOnExit", checked).apply();
        });
        swRemoteMute.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            if (viewOnly || session == null) {
                Toast.makeText(this, viewOnly ? "观看模式无法控制" : "尚未连接", Toast.LENGTH_SHORT).show();
                refreshMenuUi();
                return;
            }
            session.keyTap(0xAD, 0);
            remoteMuted = checked;
        });
        swDisplayOff.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSwitches) return;
            if (viewOnly) {
                Toast.makeText(this, "观看模式下无法控制", Toast.LENGTH_SHORT).show();
                refreshMenuUi();
                return;
            }
            if (!ensureHelper()) {
                refreshMenuUi();
                return;
            }
            displayOff = checked;
            displayRestoreSent = false;
            helper.displayPower(!checked);
        });
        btnClipboard.setOnClickListener(v -> {
            setMenuVisible(false);
            showClipboardDialog();
        });

        // 页 4：更多
        findViewById(R.id.btn_more_files).setOnClickListener(v -> {
            setMenuVisible(false);
            showFileDialog();
        });
        findViewById(R.id.btn_more_token).setOnClickListener(v -> {
            setMenuVisible(false);
            showTokenDialog();
        });
        findViewById(R.id.btn_more_log).setOnClickListener(v -> {
            boolean show = panelStreamLog.getVisibility() != View.VISIBLE;
            panelStreamLog.setVisibility(show ? View.VISIBLE : View.GONE);
            setMenuVisible(false);
        });
        findViewById(R.id.btn_more_help).setOnClickListener(v -> showGestureHelp());
        findViewById(R.id.btn_disconnect).setOnClickListener(v -> stopAndFinish(true));
    }

    private MaterialButton makeChip(String text) {
        MaterialButton btn = new MaterialButton(this);
        btn.setText(text);
        btn.setTextSize(12);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setInsetTop(0);
        btn.setInsetBottom(0);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setCornerRadius(dp(10));
        btn.setPadding(dp(6), 0, dp(6), 0);
        return btn;
    }

    private void addChipToRow(LinearLayout row, MaterialButton btn, boolean withMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        if (withMargin) lp.leftMargin = dp(6);
        row.addView(btn, lp);
    }

    private void styleChip(MaterialButton btn, boolean selected) {
        if (btn == null) return;
        int bg = selected ? ContextCompat.getColor(this, R.color.brand_primary)
                : ContextCompat.getColor(this, R.color.stream_card_bg);
        int fg = selected ? Color.WHITE
                : ContextCompat.getColor(this, R.color.stream_text_primary);
        btn.setBackgroundTintList(ColorStateList.valueOf(bg));
        btn.setTextColor(fg);
    }

    private void refreshMenuUi() {
        syncingSwitches = true;
        try {
            styleChip(btnModeMouse, inputMode == MODE_MOUSE);
            styleChip(btnModeTouch, inputMode == MODE_TOUCH);
            swGamepad.setChecked(inputMode == MODE_GAMEPAD);
            swViewOnly.setChecked(viewOnly);
            swPerfOverlay.setChecked(perfOverlayOn);
            swLowLatency.setChecked(lowLatency);
            swPadLock.setChecked(gamepadLocked);
            swPadVibrate.setChecked(gamepadOverlay.vibrateEnabled());
            swPadSwapAB.setChecked(gamepadOverlay.swapABEnabled());
            swSound.setChecked(!muted);
            swMic.setChecked(micOn);
            swLockExit.setChecked(lockOnExit);
            swRemoteMute.setChecked(remoteMuted);
            swDisplayOff.setChecked(displayOff);

            btnPadSkin.setText("样式：" + gamepadOverlay.skinName());
            btnPadDeadzone.setText("死区：" + Math.round(gamepadOverlay.deadzoneValue() * 100) + "%");
            btnMouseSpeed.setText("光标：" + MOUSE_SPEED_LABELS[mouseSpeedIdx]);
            btnClipboard.setText(clipboardAuto ? "剪贴板同步（自动同步：开）" : "剪贴板双向同步");

            SharedPreferences prefs = getSharedPreferences("stream", MODE_PRIVATE);
            int prefFps = prefs.getInt("fps", 60);
            for (int i = 0; i < fpsButtons.length; i++) {
                styleChip(fpsButtons[i], FPS_CHOICES[i] == prefFps);
            }
            int prefBr = prefs.getInt("bitrate", 14000);
            boolean custom = prefBr > 0 && prefBr != 8000 && prefBr != 14000 && prefBr != 30000;
            for (int i = 0; i < qualityButtons.length; i++) {
                boolean sel = i < QUALITY_KBPS.length ? QUALITY_KBPS[i] == prefBr : custom;
                styleChip(qualityButtons[i], sel);
            }
            qualityButtons[4].setText(custom
                    ? String.format(Locale.US, "%.1fM", prefBr / 1000f) : "自定义");

            if (prefBr == 0) {
                tvTraffic.setText("流量预估：自动码率（上限 20Mbps），按画面动态调节");
            } else {
                double mbPerHour = prefBr * 0.45;
                tvTraffic.setText(String.format(Locale.US, "流量预估：约 %.0f MB/小时（%.1f GB/小时）",
                        mbPerHour, mbPerHour / 1024.0));
            }
            int prefW = prefs.getInt("width", WIDTH);
            int prefH = prefs.getInt("height", HEIGHT);
            for (int i = 0; i < resolutionButtons.length; i++) {
                styleChip(resolutionButtons[i],
                        RESOLUTION_CHOICES[i][0] == prefW && RESOLUTION_CHOICES[i][1] == prefH);
            }
            for (int i = 0; i < displayModeButtons.length; i++) {
                styleChip(displayModeButtons[i], i == displayMode);
            }
        } finally {
            syncingSwitches = false;
        }
    }

    private void setupKeyboardView() {
        keyboardCapture = new KeyboardCaptureView(this);
        keyboardCapture.setFocusable(true);
        keyboardCapture.setFocusableInTouchMode(true);
        rootLayout.addView(keyboardCapture, new FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM));
    }

    // ---------- 会话启动与生命周期 ----------

    private void startStreamSession() {
        String pairingCode = getIntent().getStringExtra(EXTRA_PAIRING_CODE);
        String sessionUrl = getIntent().getStringExtra(EXTRA_SESSION_URL);
        String effectiveCode = pairingCode != null && !pairingCode.isEmpty() ? pairingCode
                : (sessionUrl != null && !sessionUrl.isEmpty() ? sessionUrl : resolveHostToken());
        if (host.isEmpty() || effectiveCode.isEmpty()) {
            sessionStatus = "启动参数缺失，无法开始串流";
            return;
        }
        sessionFps = effectiveFps(getIntent().getIntExtra(EXTRA_FPS, 60));
        sessionBitrateKbps = getIntent().getIntExtra(EXTRA_BITRATE, 14000);
        if (sessionBitrateKbps <= 0) sessionBitrateKbps = 20000;

        StreamControl.Callback callback = new StreamControl.Callback() {
            @Override public void onStatus(String status) { sessionStatus = status; }
            @Override public void onFrame(byte[] annexB, long frameIndex, boolean containsIdr) {
                feedFrame(annexB, containsIdr);
            }
            @Override public void onVideoFormat(String codec, boolean hdr) {
                activeCodec = "hevc".equalsIgnoreCase(codec) ? "hevc" : "h264";
                activeHdr = "hevc".equals(activeCodec) && hdr;
                appendLog("协商视频格式：" + activeCodec.toUpperCase(Locale.US) + (activeHdr ? " HDR10" : " SDR"));
                if (activeHdr && Build.VERSION.SDK_INT >= 26) {
                    runOnUiThread(() -> {
                        try {
                            WindowManager.LayoutParams lp = getWindow().getAttributes();
                            lp.setColorMode(android.content.pm.ActivityInfo.COLOR_MODE_HDR);
                            getWindow().setAttributes(lp);
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
            @Override public void onVideoLoss() {
                synchronized (codecLock) {
                    // 丢帧后短暂等待 IDR 清残影（带超时保护，绝不永久卡死）
                    if (!awaitingIdr) {
                        awaitingIdr = true;
                        awaitingIdrSinceMs = System.currentTimeMillis();
                    }
                }
            }
            @Override public void onCursorSync(double x01, double y01, int dw, int dh) {
                runOnUiThread(() -> {
                    if (dw > 0 && dh > 0) {
                        desktopW = dw;
                        desktopH = dh;
                        pointer.fit(WIDTH, HEIGHT, dw, dh);
                        applyDisplayLayout();
                    }
                    if (maxPointers == 0 && !leftDown
                            && SystemClock.uptimeMillis() - lastMoveSentMs > 500) {
                        pointer.set(x01, y01);
                    }
                });
            }
            @Override public void onError(String message) {
                errorStatus = message;
                appendLog("会话错误: " + message);
                runOnUiThread(() -> {
                    if (finishingSession) return;
                    Toast.makeText(StreamActivity.this, message, Toast.LENGTH_LONG).show();
                    stopAndFinish(false);
                });
            }
            @Override public void onTerminated(String message) {
                appendLog(message);
                runOnUiThread(() -> {
                    Toast.makeText(StreamActivity.this, message, Toast.LENGTH_LONG).show();
                    handler.postDelayed(() -> stopAndFinish(false), 1000);
                });
            }
        };

        boolean reqHevc = preferHevc && deviceSupportsHevc();
        boolean reqHdr = reqHevc && preferHdr && deviceSupportsHdr10();
        StreamSession s = new StreamSession(host, effectiveCode, WIDTH, HEIGHT,
                this::appendLog, callback, sessionFps, sessionBitrateKbps, reqHevc, reqHdr);
        s.setControlListener(msg -> {
            String type = msg.optString("type", "");
            if ("stream_reconfigured".equals(type)) {
                int nw = msg.optInt("width", 0);
                int nh = msg.optInt("height", 0);
                int nfps = msg.optInt("fps", 0);
                int nbr = msg.optInt("bitrate_kbps", 0);
                runOnUiThread(() -> {
                    if (nfps > 0) {
                        sessionFps = nfps;
                        applySurfaceFrameRate();
                    }
                    if (nbr > 0) sessionBitrateKbps = nbr;
                    if (nw > 0 && nh > 0) {
                        applyStreamResolution(nw, nh);
                        appendLog("主机确认分辨率已切换为 " + nw + "×" + nh);
                    }
                    refreshMenuUi();
                });
                return;
            }
            if ("resolutions".equals(type)) {
                org.json.JSONArray arr = msg.optJSONArray("resolutions");
                int curW = msg.optInt("desktop_w", desktopW);
                int curH = msg.optInt("desktop_h", desktopH);
                runOnUiThread(() -> showDesktopResolutionPicker(arr, curW, curH));
                return;
            }
            if (Protocol.MSG_ERROR.equals(type) && "desktop_res_failed".equals(msg.optString("code"))) {
                String errMsg = msg.optString("message", "切换电脑分辨率失败");
                runOnUiThread(() -> Toast.makeText(this, errMsg, Toast.LENGTH_LONG).show());
                return;
            }
            if (!Protocol.MSG_FOREGROUND.equals(type)) return;
            String process = msg.optString("process", "");
            String title = msg.optString("title", "");
            runOnUiThread(() -> {
                if (gamepadOverlay.applyGameProfile(process)) {
                    refreshMenuUi();
                    if (inputMode == MODE_GAMEPAD) {
                        String label = title.isEmpty() ? process : title;
                        Toast.makeText(this, label + " · 手柄已切至 " + gamepadOverlay.skinName(),
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
        });
        session = s;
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
                    errorStatus = "串流启动失败：" + e.getMessage();
                    session.stop(true);
                }
            }
        }, "stream-start");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(backgroundDisconnect);
        hideSystemBars();
        if (wasBackground && sessionStarted && !finishingSession) {
            wasBackground = false;
            synchronized (codecLock) {
                Surface cur = surfaceView.getHolder().getSurface();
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
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelPointer();
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD) gamepadOverlay.resetState();
        if (inPip || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode())) return;
        if (!isFinishing() && sessionStarted) {
            wasBackground = true;
            if (pickingFile) return;
            handler.removeCallbacks(backgroundDisconnect);
            handler.postDelayed(backgroundDisconnect, 5000);
        }
    }

    @Override
    protected void onDestroy() {
        maybeLockOnExit();
        boolean needRestore = maybeRestoreDisplay();
        cleanupExtras(needRestore);
        handler.removeCallbacks(statsRunnable);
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

    private void stopAndFinish(boolean cancelSession) {
        if (finishingSession) return;
        finishingSession = true;
        maybeLockOnExit();
        boolean needRestore = maybeRestoreDisplay();
        cleanupExtras(needRestore);
        if (session != null) session.stop(cancelSession);
        synchronized (codecLock) {
            releaseCodecLocked();
        }
        finish();
    }

    private void maybeLockOnExit() {
        if (!lockOnExit || lockSent || session == null) return;
        lockSent = true;
        session.keyTap(0x4C, 8);
    }

    private boolean maybeRestoreDisplay() {
        if (!displayOff || displayRestoreSent || helper == null) return false;
        displayRestoreSent = true;
        displayOff = false;
        helper.displayPower(true);
        return true;
    }

    private void cleanupExtras(boolean delayHelperClose) {
        stopMic();
        handler.removeCallbacks(clipboardPollRunnable);
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD) gamepadOverlay.resetState();
        final HelperClient toClose = helper;
        helper = null;
        helperKey = "";
        if (toClose != null) {
            if (delayHelperClose) {
                handler.postDelayed(toClose::close, 1200);
            } else {
                toClose.close();
            }
        }
    }

    // ---------- MediaCodec 低延迟硬解（防堆积丢旧帧） ----------

    private void feedFrame(byte[] annexB, boolean containsIdr) {
        synchronized (codecLock) {
            if (finishingSession) return;
            if (codec == null) {
                if ("hevc".equals(activeCodec)) {
                    // HEVC AnnexB：带 VPS(32)/SPS(33)/PPS(34) 与 IDR 即可直接创建解码器
                    if (containsIdr) {
                        pendingFrame = annexB;
                        maybeCreateCodecLocked();
                        if (codec != null) awaitingIdr = false;
                        feedPendingLocked();
                    } else {
                        droppedPreCodec++;
                        if (session != null) session.requestIdrThrottled();
                    }
                    return;
                }
                byte[] foundSps = extractNal(annexB, 7);
                byte[] foundPps = extractNal(annexB, 8);
                if (foundSps != null) sps = foundSps;
                if (foundPps != null) pps = foundPps;
                if (sps != null && pps != null) {
                    if (containsIdr) {
                        pendingFrame = annexB;
                        maybeCreateCodecLocked();
                        if (codec != null) awaitingIdr = false;
                        feedPendingLocked();
                    } else {
                        maybeCreateCodecLocked();
                    }
                } else {
                    droppedPreCodec++;
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastPreCodecLogMs >= 2000) {
                        lastPreCodecLogMs = nowMs;
                        appendLog("等待 SPS/PPS 解码参数…");
                    }
                    if (session != null) session.requestIdrThrottled();
                }
                return;
            }
            if (awaitingIdr && !containsIdr) {
                long now = System.currentTimeMillis();
                long waitStart = awaitingIdrSinceMs > 0 ? awaitingIdrSinceMs : codecCreatedAtMs;
                // 最多等待 1000ms 关键帧，超时自动放行，彻底杜绝丢包后画面永久卡死
                if (now - waitStart < 1000) {
                    droppedPreCodec++;
                    if (session != null && now - waitStart >= 200) {
                        session.requestIdrThrottled();
                    }
                    return;
                }
                awaitingIdr = false;
                awaitingIdrSinceMs = 0;
            }
            if (containsIdr) {
                awaitingIdr = false;
                awaitingIdrSinceMs = 0;
            }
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
                return;
            }
            buf.clear();
            buf.put(annexB);
            codec.queueInputBuffer(index, 0, annexB.length, System.nanoTime() / 1000L, 0);
            fedFrames++;
        } catch (Exception e) {
            appendLog("喂帧异常: " + e + "，重建解码器");
            releaseCodecLocked();
            awaitingIdr = true;
            pendingFrame = null;
            maybeCreateCodecLocked();
        }
    }

    private void maybeCreateCodecLocked() {
        boolean isHevc = "hevc".equals(activeCodec);
        if (codec != null || !surfaceReady || surface == null) return;
        if (!isHevc && (sps == null || pps == null)) return;
        String mime = isHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        for (int mode = 0; mode < 3; mode++) {
            MediaCodec candidate = null;
            try {
                MediaFormat format = MediaFormat.createVideoFormat(mime, WIDTH, HEIGHT);
                if (!isHevc) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                }
                if (isHevc && activeHdr) {
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
                    format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                }
                format.setInteger(MediaFormat.KEY_FRAME_RATE, sessionFps > 0 ? sessionFps : 60);
                if (mode == 0) {
                    if (lowLatency && Build.VERSION.SDK_INT >= 30) {
                        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    }
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, sessionFps > 0 ? sessionFps : 60);
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
                } else if (mode == 1) {
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
                }
                candidate = MediaCodec.createDecoderByType(mime);
                candidate.configure(format, surface, null, 0);
                candidate.start();
                codec = candidate;
                codecCreatedAtMs = System.currentTimeMillis();
                appendLog("解码器启动 " + codec.getName() + " " + activeCodec.toUpperCase(Locale.US)
                        + (activeHdr ? " HDR10" : "") + " mode=" + mode);
                startOutputThreadLocked();
                return;
            } catch (Exception e) {
                if (candidate != null) {
                    try { candidate.release(); } catch (Exception ignored) {}
                }
            }
        }
        errorStatus = "解码器启动失败";
    }

    private boolean deviceSupportsHevc() {
        try {
            android.media.MediaCodecList list = new android.media.MediaCodecList(
                    android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(t)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean deviceSupportsHdr10() {
        if (Build.VERSION.SDK_INT < 24) return false;
        try {
            android.view.Display.HdrCapabilities caps =
                    getWindowManager().getDefaultDisplay().getHdrCapabilities();
            if (caps == null) return false;
            for (int t : caps.getSupportedHdrTypes()) {
                if (t == android.view.Display.HdrCapabilities.HDR_TYPE_HDR10) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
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
                        // 排空堆积的旧输出帧，只渲染最新一帧，彻底杜绝解码队列攒延迟
                        int latest = index;
                        while (outputRunning) {
                            int next = activeCodec.dequeueOutputBuffer(info, 0);
                            if (next >= 0) {
                                activeCodec.releaseOutputBuffer(latest, false);
                                latest = next;
                            } else {
                                break;
                            }
                        }
                        activeCodec.releaseOutputBuffer(latest, true);
                        renderedFrames++;
                        if (!firstRendered) {
                            firstRendered = true;
                            appendLog("首帧渲染成功");
                        }
                    }
                } catch (IllegalStateException e) {
                    break;
                } catch (Exception e) {
                    appendLog("解码输出异常: " + e);
                    break;
                }
            }
        }, "codec-output");
        outputThread.setDaemon(true);
        outputThread.setPriority(Thread.MAX_PRIORITY);
        outputThread.start();
    }

    private void releaseCodecLocked() {
        outputRunning = false;
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
    }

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

    // ---------- 触控与鼠标手势 ----------

    private float lastX, lastY, downX, downY;
    private long downMs, lastTapUpMs, lastMoveSentMs;
    private float lastTapX, lastTapY, lastScrollY, scrollAccum, scrollDistance;
    private boolean movedFar, leftDown, scrolled, rightFired, longPressFired, ignoreGesture;
    private int maxPointers, tapping;
    private int primaryPointerId = -1;

    private final Runnable releaseTap = () -> {
        if (tapping != 0 && session != null) session.mouseButton(false, tapping);
        tapping = 0;
    };

    private final Runnable longPressRunnable = () -> {
        if (viewOnly || ignoreGesture || maxPointers != 1 || movedFar || session == null) return;
        longPressFired = true;
        if (inputMode == MODE_TOUCH) {
            click(3);
        } else {
            session.mouseButton(true, 1);
            leftDown = true;
        }
    };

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

    private boolean onStreamTouch(View view, MotionEvent e) {
        if (inputMode == MODE_GAMEPAD && gamepadLocked) return true;
        if (session == null || !session.isControlConnected() || viewOnly) return true;
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float x = e.getX(), y = e.getY();
                finishTap();
                ignoreGesture = false;
                if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(true);
                downX = lastX = x;
                downY = lastY = y;
                downMs = System.currentTimeMillis();
                movedFar = false; scrolled = false; rightFired = false;
                longPressFired = false; maxPointers = 1; scrollAccum = scrollDistance = 0;
                primaryPointerId = e.getPointerId(0);
                handler.removeCallbacks(longPressRunnable);
                handler.postDelayed(longPressRunnable, 500);
                if (inputMode == MODE_TOUCH) {
                    sendAbs(x, y);
                } else if (downMs - lastTapUpMs < 350
                        && Math.abs(x - lastTapX) + Math.abs(y - lastTapY) < dp(48)) {
                    handler.removeCallbacks(longPressRunnable);
                    session.mouseButton(true, 1);
                    leftDown = true;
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
                    if (maxPointers < 3) {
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
                    idx = 0;
                    primaryPointerId = e.getPointerId(0);
                    lastX = downX = e.getX(0);
                    lastY = downY = e.getY(0);
                }
                moveSinglePointer(e.getX(idx), e.getY(idx));
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (ignoreGesture) return true;
                long held = System.currentTimeMillis() - downMs;
                if (maxPointers == 2 && !scrolled && !rightFired && held < 600 && !movedFar) {
                    click(3);
                    rightFired = true;
                }
                int upIdx = e.getActionIndex();
                for (int i = 0; i < e.getPointerCount(); i++) {
                    if (i == upIdx) continue;
                    primaryPointerId = e.getPointerId(i);
                    lastX = downX = e.getX(i);
                    lastY = downY = e.getY(i);
                    movedFar = true;
                    break;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(longPressRunnable);
                if (ignoreGesture) { ignoreGesture = false; break; }
                if (action == MotionEvent.ACTION_UP && maxPointers == 1) {
                    moveSinglePointer(e.getX(), e.getY());
                }
                boolean wasLeftDown = leftDown;
                if (leftDown) { session.mouseButton(false, 1); leftDown = false; }
                long held = System.currentTimeMillis() - downMs;
                if (action != MotionEvent.ACTION_UP) {
                    maxPointers = 0;
                    primaryPointerId = -1;
                    break;
                }
                if (maxPointers >= 3) {
                    if (!scrolled && held < 600) setKeyboardOpen(!keyboardOpen);
                } else if (maxPointers == 2) {
                    if (!rightFired && !scrolled && held < 400) click(3);
                } else if (!movedFar && !longPressFired && !wasLeftDown && held < 500) {
                    if (inputMode == MODE_TOUCH) sendAbs(e.getX(), e.getY());
                    click(1);
                    lastTapUpMs = System.currentTimeMillis();
                    lastTapX = downX;
                    lastTapY = downY;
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

    private void click(int button) {
        finishTap();
        tapping = button;
        session.mouseButton(true, button);
        handler.postDelayed(releaseTap, 60);
    }

    private void moveSinglePointer(float x, float y) {
        if (!movedFar) {
            float slop = ViewConfiguration.get(this).getScaledTouchSlop();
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
        lastMoveSentMs = SystemClock.uptimeMillis();
        session.mouseMoveAbs(pointer.wireX(), pointer.wireY(),
                PointerPosition.UNITS, PointerPosition.UNITS);
    }

    // ---------- 画面布局 / 菜单显隐 / 状态 ----------

    private void applyDisplayLayout() {
        if (rootLayout == null || surfaceView == null) return;
        int w = rootLayout.getWidth();
        int h = rootLayout.getHeight();
        if (w <= 0 || h <= 0) return;
        double contentAspect = (desktopW > 0 && desktopH > 0)
                ? desktopW / (double) desktopH : WIDTH / (double) HEIGHT;
        double frameAspect = WIDTH / (double) HEIGHT;
        double contentWFrac = contentAspect >= frameAspect ? 1.0 : contentAspect / frameAspect;
        double contentHFrac = contentAspect >= frameAspect ? frameAspect / contentAspect : 1.0;

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        int newW, newH;
        if (displayMode == 1) {
            double scale = Math.max(w / (WIDTH * contentWFrac), h / (HEIGHT * contentHFrac));
            newW = (int) Math.round(WIDTH * scale);
            newH = (int) Math.round(HEIGHT * scale);
        } else if (displayMode == 2) {
            newW = (int) Math.round(w / contentWFrac);
            newH = (int) Math.round(h / contentHFrac);
        } else {
            float scale = Math.min(w / (float) WIDTH, h / (float) HEIGHT);
            newW = Math.round(WIDTH * scale);
            newH = Math.round(HEIGHT * scale);
        }
        if (lp.width != newW || lp.height != newH) {
            lp.width = newW;
            lp.height = newH;
            lp.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(lp);
        }
    }

    private void setInputMode(int mode) {
        if (mode == MODE_GAMEPAD && keyboardOpen) setKeyboardOpen(false);
        if (mode != inputMode) cancelPointer();
        if (gamepadOverlay != null && inputMode == MODE_GAMEPAD && mode != MODE_GAMEPAD) {
            gamepadOverlay.setEditMode(false);
            gamepadOverlay.resetState();
        }
        inputMode = mode;
        getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("inputMode", mode).apply();
        if (gamepadOverlay != null) {
            gamepadOverlay.setVisibility(mode == MODE_GAMEPAD ? View.VISIBLE : View.GONE);
            gamepadOverlay.setLocked(gamepadLocked);
        }
        refreshMenuUi();
        updateChrome();
    }

    private void toggleViewOnly() {
        if (!viewOnly) {
            cancelPointer();
            if (gamepadOverlay != null) gamepadOverlay.resetState();
            if (keyboardOpen) setKeyboardOpen(false);
            viewOnly = true;
            Toast.makeText(this, "观看模式已开启：禁用所有输入", Toast.LENGTH_SHORT).show();
        } else {
            viewOnly = false;
            if (clipboardAuto) startClipboardPoll();
            Toast.makeText(this, "已退出观看模式", Toast.LENGTH_SHORT).show();
        }
        getSharedPreferences("stream", MODE_PRIVATE).edit().putBoolean("viewOnly", viewOnly).apply();
        refreshMenuUi();
    }

    private void setMenuVisible(boolean visible) {
        menuVisibleState = visible;
        runOnUiThread(this::updateChrome);
    }

    private void updateChrome() {
        if (menuDrawer == null) return;
        boolean menu = menuVisibleState && !inPip && !chromeSuppressed;
        if (menu && !drawerShown) {
            drawerShown = true;
            menuDrawer.animate().cancel();
            menuDrawer.setVisibility(View.VISIBLE);
            menuDrawer.setTranslationX(drawerWidthPx);
            menuDrawer.animate().translationX(0f).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } else if (!menu && drawerShown) {
            drawerShown = false;
            menuDrawer.animate().cancel();
            if (inPip) {
                menuDrawer.setVisibility(View.GONE);
                menuDrawer.setTranslationX(drawerWidthPx);
            } else {
                menuDrawer.animate().translationX(drawerWidthPx).setDuration(180)
                        .setInterpolator(new AccelerateInterpolator())
                        .withEndAction(() -> {
                            if (!drawerShown) menuDrawer.setVisibility(View.GONE);
                        }).start();
            }
        }
        menuScrim.setVisibility(menu ? View.VISIBLE : View.GONE);
        btnFloatMenu.setVisibility(!menu && !chromeSuppressed && !inPip ? View.VISIBLE : View.GONE);
        tvPerfOverlay.setVisibility(perfOverlayOn && !menu && !chromeSuppressed && !inPip
                ? View.VISIBLE : View.GONE);
    }

    private void updateStatus() {
        long now = System.currentTimeMillis();
        long elapsed = Math.max(1, now - lastStatsMs);
        long fps = (renderedFrames - lastRenderedSnapshot) * 1000 / elapsed;
        lastRenderedSnapshot = renderedFrames;
        lastStatsMs = now;

        StringBuilder sb = new StringBuilder();
        if (errorStatus != null) {
            sb.append(errorStatus);
        } else if (firstRendered) {
            sb.append(fps).append(" fps");
            if (session != null) {
                sb.append(" · 丢").append(session.videoDropped())
                        .append(" · 音").append(session.audioPackets());
            }
        } else {
            sb.append(sessionStatus);
        }
        if (viewOnly) sb.append(" · 观看");
        tvStreamStatus.setText(sb.toString());

        String fmtTag = "hevc".equals(activeCodec)
                ? (activeHdr ? "HEVC HDR" : "HEVC") : "H264";
        tvPerfOverlay.setText(WIDTH + "×" + HEIGHT + " · " + fps + "fps · " + fmtTag + " · "
                + String.format(Locale.US, "%.1fM", sessionBitrateKbps / 1000f)
                + " · 丢" + (session != null ? session.videoDropped() : 0)
                + (viewOnly ? " · 观看" : ""));
    }

    private void applyStreamResolution(int w, int h) {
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
    }

    private void showDesktopResolutionPicker(org.json.JSONArray arr, int curW, int curH) {
        if (arr == null || arr.length() == 0) {
            Toast.makeText(this, "未获取到电脑支持的分辨率列表", Toast.LENGTH_LONG).show();
            return;
        }
        int limit = Math.min(arr.length(), 12);
        String[] labels = new String[limit];
        int[] ws = new int[limit];
        int[] hs = new int[limit];
        for (int i = 0; i < limit; i++) {
            org.json.JSONObject item = arr.optJSONObject(i);
            int w = item != null ? item.optInt("width", 1920) : 1920;
            int h = item != null ? item.optInt("height", 1080) : 1080;
            int hz = item != null ? item.optInt("hz", 60) : 60;
            ws[i] = w;
            hs[i] = h;
            boolean cur = (w == curW && h == curH);
            labels[i] = w + " × " + h + " @" + hz + "Hz" + (cur ? "（当前）" : "");
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("切换电脑真实分辨率")
                .setItems(labels, (d, which) -> {
                    int w = ws[which];
                    int h = hs[which];
                    getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("width", w).putInt("height", h).apply();
                    if (session != null && session.setDesktopResolution(w, h)) {
                        Toast.makeText(this, "正在切换电脑分辨率至 " + w + "×" + h + "（断连自动恢复）…",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void enterPip() {
        if (Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "当前系统不支持画中画", Toast.LENGTH_SHORT).show();
            return;
        }
        if (keyboardOpen) setKeyboardOpen(false);
        setMenuVisible(false);
        try {
            boolean ok = enterPictureInPictureMode(new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(16, 9)).build());
            if (ok) {
                inPip = true;
                updateChrome();
            } else {
                Toast.makeText(this, "未授予画中画权限", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "画中画失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        inPip = isInPip;
        if (!isInPip) hideSystemBars();
        updateChrome();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    // ---------- Helper 通道（按当前主机隔离 Token + 正确释放） ----------

    private String resolveHostToken() {
        String t = Probe.storedCredential(getFilesDir(), host);
        if (!t.isEmpty()) return t;
        t = getSharedPreferences("pair", MODE_PRIVATE).getString(host, "").trim();
        if (!t.isEmpty()) return t;
        return getSharedPreferences("helper", MODE_PRIVATE).getString("token", "").trim();
    }

    private final HelperClient.Callback helperCallback = new HelperClient.Callback() {
        @Override
        public void onResult(String action, boolean ok, String message) {
            appendLog("主机通道 " + action + (ok ? " 成功 " : " 失败 ") + message);
            runOnUiThread(() -> {
                if ("隐私息屏".equals(action) && !ok) {
                    displayOff = !displayOff;
                    refreshMenuUi();
                }
                if ("麦克风".equals(action) && !ok && micOn) {
                    stopMic();
                }
                Toast.makeText(StreamActivity.this, (ok ? "" : "失败：") + message, Toast.LENGTH_SHORT).show();
            });
        }

        @Override
        public void onRoute(String routeLabel, String routeHost) {
            transferUi.setRoute(routeLabel);
            if ("局域网直连".equals(routeLabel)) {
                getSharedPreferences("route", MODE_PRIVATE).edit().putString("lanHost", routeHost).apply();
            }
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
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("miracle-clip", text));
                }
                if (expectingClipboardPull) {
                    expectingClipboardPull = false;
                    Toast.makeText(StreamActivity.this, "已获取计算机剪贴板", Toast.LENGTH_SHORT).show();
                }
            });
        }
    };

    private boolean ensureHelper() {
        String token = resolveHostToken();
        if (token.isEmpty()) {
            Toast.makeText(this, "尚未配对，请先设置配对口令", Toast.LENGTH_LONG).show();
            showTokenDialog();
            return false;
        }
        List<String> candidates = new ArrayList<>();
        if (!host.isEmpty()) candidates.add(host);
        String lanHost = getSharedPreferences("route", MODE_PRIVATE).getString("lanHost", "").trim();
        if (!lanHost.isEmpty() && !candidates.contains(lanHost)) candidates.add(lanHost);
        String remoteHost = getSharedPreferences("remote", MODE_PRIVATE).getString("host", "").trim();
        if (!remoteHost.isEmpty() && !candidates.contains(remoteHost)) candidates.add(remoteHost);

        String key = token + "|" + candidates;
        if (helper == null || !key.equals(helperKey)) {
            if (helper != null) helper.close();
            helperKey = key;
            helper = new HelperClient(candidates, token, this::appendLog, helperCallback);
        }
        return true;
    }

    private boolean ensureHelperQuiet() {
        return !resolveHostToken().isEmpty() && ensureHelper();
    }

    // ---------- 弹窗与工具操作 ----------

    private void shortcut(int vk, int modifiers, String label) {
        if (viewOnly || session == null) {
            Toast.makeText(this, viewOnly ? "观看模式无法控制" : "尚未连接", Toast.LENGTH_SHORT).show();
            return;
        }
        session.keyTap(vk, modifiers);
        appendLog("快捷操作 " + label);
    }

    private void showCustomBitrateDialog() {
        EditText input = new EditText(this);
        input.setHint("例如 20 表示 20Mbps");
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        int cur = getSharedPreferences("stream", MODE_PRIVATE).getInt("bitrate", 14000);
        if (cur > 0) input.setText(String.valueOf(cur / 1000));
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle("自定义码率（Mbps）")
                .setMessage("范围 0.5 ～ 100 Mbps，保存后实时生效。")
                .setView(box)
                .setPositiveButton("应用", (d, w) -> {
                    try {
                        double mbps = Double.parseDouble(input.getText().toString().trim());
                        if (mbps < 0.5 || mbps > 100) {
                            Toast.makeText(this, "码率范围为 0.5 至 100 Mbps", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int kbps = (int) Math.round(mbps * 1000);
                        getSharedPreferences("stream", MODE_PRIVATE).edit().putInt("bitrate", kbps).apply();
                        sessionBitrateKbps = kbps;
                        boolean live = session != null && session.reconfigure(0, 0, 0, kbps);
                        Toast.makeText(this, "码率已设为 " + mbps + "Mbps" + (live ? "，实时生效" : "，重连生效"),
                                Toast.LENGTH_SHORT).show();
                        refreshMenuUi();
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "请输入有效数字", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showTokenDialog() {
        EditText input = new EditText(this);
        input.setHint("电脑主机显示的配对码/口令");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setText(resolveHostToken());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle("配对口令")
                .setView(box)
                .setPositiveButton("保存并测试", (d, w) -> {
                    String token = input.getText().toString().trim();
                    getSharedPreferences("pair", MODE_PRIVATE).edit().putString(host, token).apply();
                    getSharedPreferences("helper", MODE_PRIVATE).edit().putString("token", token).apply();
                    if (helper != null) helper.close();
                    helper = null;
                    helperKey = "";
                    if (ensureHelper()) {
                        helper.ping();
                        Toast.makeText(this, "正在测试连接…", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGamepadAppearanceDialog() {
        final String[] colorNames = {"跟随", "绿", "蓝", "红", "紫", "橙", "白"};
        final int[] colorValues = {0, Color.rgb(46, 204, 113), Color.rgb(52, 120, 246),
                Color.rgb(235, 70, 70), Color.rgb(160, 90, 240),
                Color.rgb(245, 150, 40), Color.rgb(235, 238, 242)};
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);

        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < colorNames.length; i++) {
            final int c = colorValues[i];
            Button b = makeChip(colorNames[i]);
            b.setOnClickListener(v -> applyAppearance(c, -1, -1));
            addChipToRow(colorRow, (MaterialButton) b, i > 0);
        }
        box.addView(colorRow);

        TextView alphaLabel = new TextView(this);
        alphaLabel.setPadding(0, dp(12), 0, 0);
        box.addView(alphaLabel);
        SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(80);
        alphaBar.setProgress(Math.round(gamepadOverlay.btnAlpha() * 100) - 20);
        alphaLabel.setText("透明度：" + (alphaBar.getProgress() + 20) + "%");
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                alphaLabel.setText("透明度：" + (p + 20) + "%");
                if (fromUser) applyAppearance(null, (p + 20) / 100f, -1);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        box.addView(alphaBar);

        TextView depthLabel = new TextView(this);
        depthLabel.setPadding(0, dp(10), 0, 0);
        box.addView(depthLabel);
        SeekBar depthBar = new SeekBar(this);
        depthBar.setMax(100);
        depthBar.setProgress(Math.round(gamepadOverlay.btnDepth() * 100));
        depthLabel.setText("立体深度：" + depthBar.getProgress() + "%");
        depthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                depthLabel.setText("立体深度：" + p + "%");
                if (fromUser) applyAppearance(null, -1, p / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        box.addView(depthBar);

        setInputMode(MODE_GAMEPAD);
        new MaterialAlertDialogBuilder(this)
                .setTitle("手柄外观（" + gamepadOverlay.skinName() + "）")
                .setView(box)
                .setPositiveButton("完成", null)
                .show();
    }

    private void applyAppearance(Integer color, float alpha, float depth) {
        gamepadOverlay.setAppearance(
                color != null ? color : gamepadOverlay.btnColor(),
                alpha >= 0 ? alpha : gamepadOverlay.btnAlpha(),
                depth >= 0 ? depth : gamepadOverlay.btnDepth());
    }

    private void showFileDialog() {
        if (!ensureHelper()) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle("文件传输")
                .setItems(new String[]{"发送文件至计算机", "从计算机接收文件"}, (d, which) -> {
                    if (which == 0) {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        pickingFile = true;
                        startActivityForResult(intent, REQ_PICK_FILE);
                    } else {
                        Toast.makeText(this, "正在获取文件列表…", Toast.LENGTH_SHORT).show();
                        helper.listFiles();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRemoteFileList(List<String> files) {
        if (files == null || files.isEmpty()) {
            Toast.makeText(this, "计算机共享目录暂无文件", Toast.LENGTH_LONG).show();
            return;
        }
        String[] names = files.toArray(new String[0]);
        new MaterialAlertDialogBuilder(this)
                .setTitle("选择要接收的文件")
                .setItems(names, (d, which) -> {
                    if (!ensureHelper()) return;
                    String name = names[which];
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = getFilesDir();
                    String safe = new File(name).getName();
                    File dest = new File(dir, safe);
                    transferUi.show("正在接收 " + safe);
                    helper.downloadFile(name, dest,
                            (done, total, percent, bps) -> runOnUiThread(() -> transferUi.update(done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override public void onSuccess(String message) {
                                    String saved = saveToDownloads(dest, safe);
                                    transferUi.finish(true, message + "，已保存到" + saved);
                                }
                                @Override public void onError(String message) {
                                    transferUi.finish(false, message);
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
                String name = TransferUiHelper.queryDisplayName(this, uri);
                long size = TransferUiHelper.querySize(this, uri);
                runOnUiThread(() -> transferUi.show("正在发送 " + name));
                if (size >= 0) {
                    InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new IllegalStateException("无法打开文件");
                    helper.sendStream(name, size, in,
                            (done, total, percent, bps) -> runOnUiThread(() -> transferUi.update(done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override public void onSuccess(String msg) {
                                    TransferUiHelper.closeQuietly(in);
                                    transferUi.finish(true, msg);
                                }
                                @Override public void onError(String msg) {
                                    TransferUiHelper.closeQuietly(in);
                                    transferUi.finish(false, msg);
                                }
                            });
                } else {
                    byte[] bytes = readAllBytes(uri);
                    helper.sendStream(name, bytes.length, new ByteArrayInputStream(bytes),
                            (done, total, percent, bps) -> runOnUiThread(() -> transferUi.update(done, total, percent, bps)),
                            new HelperClient.SimpleCallback() {
                                @Override public void onSuccess(String msg) { transferUi.finish(true, msg); }
                                @Override public void onError(String msg) { transferUi.finish(false, msg); }
                            });
                }
            } catch (Exception e) {
                transferUi.finish(false, "发送失败：" + e.getMessage());
            }
        }, "file-send");
        t.setDaemon(true);
        t.start();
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
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    return "下载目录/" + name;
                }
            } catch (Exception ignored) {
            }
        }
        return src.getAbsolutePath();
    }

    private byte[] readAllBytes(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("无法打开文件");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_SEND_FILE_BYTES) {
                    throw new IllegalStateException("文件超过 32MB");
                }
            }
            return out.toByteArray();
        }
    }

    // ---------- 剪贴板 / 麦克风 / 电源 ----------

    private final Runnable clipboardPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!clipboardAuto || finishingSession || viewOnly) return;
            if (ensureHelperQuiet()) {
                String local = readLocalClipboard();
                if (local != null && !local.equals(lastSyncedClipboard)) {
                    lastSyncedClipboard = local;
                    helper.setClipboard(local);
                }
                helper.getClipboard();
            }
            handler.postDelayed(this, 2500);
        }
    };

    private void startClipboardPoll() {
        handler.removeCallbacks(clipboardPollRunnable);
        handler.postDelayed(clipboardPollRunnable, 800);
    }

    private String readLocalClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                return t == null ? null : t.toString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void showClipboardDialog() {
        String[] items = {
                "自动同步：" + (clipboardAuto ? "开（点此关闭）" : "关（点此开启）"),
                "发送手机剪贴板至计算机",
                "获取计算机剪贴板至手机"};
        new MaterialAlertDialogBuilder(this)
                .setTitle("剪贴板同步")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        clipboardAuto = !clipboardAuto;
                        getSharedPreferences("helper", MODE_PRIVATE).edit()
                                .putBoolean("clipboardAuto", clipboardAuto).apply();
                        if (clipboardAuto && ensureHelper()) {
                            startClipboardPoll();
                        } else {
                            clipboardAuto = false;
                            handler.removeCallbacks(clipboardPollRunnable);
                        }
                        refreshMenuUi();
                    } else if (which == 1) {
                        if (!ensureHelper()) return;
                        String local = readLocalClipboard();
                        if (local == null || local.isEmpty()) {
                            Toast.makeText(this, "手机剪贴板为空", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        lastSyncedClipboard = local;
                        helper.setClipboard(local);
                    } else {
                        if (!ensureHelper()) return;
                        expectingClipboardPull = true;
                        helper.getClipboard();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleMic() {
        if (viewOnly && !micOn) {
            Toast.makeText(this, "观看模式下无法开启麦克风", Toast.LENGTH_SHORT).show();
            refreshMenuUi();
            return;
        }
        if (micOn) {
            stopMic();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC_PERMISSION);
            refreshMenuUi();
            return;
        }
        startMic();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_PERMISSION && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startMic();
        } else {
            refreshMenuUi();
        }
    }

    private void startMic() {
        if (micOn || !ensureHelper()) {
            refreshMenuUi();
            return;
        }
        int minBuf = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 1920 * 4));
        } catch (SecurityException e) {
            Toast.makeText(this, "录音权限被拒绝", Toast.LENGTH_SHORT).show();
            refreshMenuUi();
            return;
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release();
            audioRecord = null;
            Toast.makeText(this, "麦克风初始化失败", Toast.LENGTH_SHORT).show();
            refreshMenuUi();
            return;
        }
        helper.micStart(MIC_SAMPLE_RATE);
        audioRecord.startRecording();
        micOn = true;
        refreshMenuUi();
        micThread = new Thread(() -> {
            byte[] buf = new byte[1920];
            while (micOn && audioRecord != null) {
                int n = audioRecord.read(buf, 0, buf.length);
                if (n > 0 && helper != null) {
                    helper.micSendPcm(Arrays.copyOf(buf, n), n);
                } else if (n < 0) {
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
            try { audioRecord.stop(); } catch (Exception ignored) {}
            audioRecord.release();
            audioRecord = null;
        }
        if (helper != null) helper.micStop();
        refreshMenuUi();
    }

    private void confirmPower(String action, String label) {
        if (viewOnly || !ensureHelper()) {
            if (viewOnly) Toast.makeText(this, "观看模式无法控制", Toast.LENGTH_SHORT).show();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("远程" + label)
                .setMessage("确定要对计算机执行" + label + "吗？")
                .setPositiveButton("继续", (d, w) -> new MaterialAlertDialogBuilder(this)
                        .setTitle("再次确认")
                        .setMessage("执行后计算机将立即" + (action.equals("shutdown") ? "关机" : "重启") + "。")
                        .setPositiveButton("确认" + label, (d2, w2) -> helper.power(action))
                        .setNegativeButton("取消", null)
                        .show())
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGestureHelp() {
        new MaterialAlertDialogBuilder(this)
                .setTitle("触控与手势说明")
                .setMessage("【鼠标指针模式】\n"
                        + "• 单指滑动：移动光标\n"
                        + "• 单指轻点：左键\n"
                        + "• 按住一指 + 第二指轻点 / 双指轻点：右键\n"
                        + "• 长按 0.5 秒或双击按住滑动：拖拽\n"
                        + "• 双指上下滑动：滚轮\n"
                        + "• 三指轻点：呼出/收起键盘\n\n"
                        + "【屏幕触控模式】\n"
                        + "• 轻点：定位并左键\n"
                        + "• 按住滑动：拖拽\n"
                        + "• 长按：右键\n"
                        + "• 双指滑动：滚轮\n"
                        + "• 三指轻点：呼出/收起键盘")
                .setPositiveButton("知道了", null)
                .show();
    }

    // ---------- 键盘 IME ----------

    private void setKeyboardOpen(boolean open) {
        if (open && inputMode == MODE_GAMEPAD) {
            Toast.makeText(this, "手柄模式下已禁用键盘，请先切换为鼠标或触控模式", Toast.LENGTH_SHORT).show();
            return;
        }
        if (open && viewOnly) {
            Toast.makeText(this, "观看模式下无法输入", Toast.LENGTH_SHORT).show();
            return;
        }
        keyboardOpen = open;
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (open) {
            keyboardCapture.requestFocus();
            imm.showSoftInput(keyboardCapture, InputMethodManager.SHOW_IMPLICIT);
        } else {
            imm.hideSoftInputFromWindow(keyboardCapture.getWindowToken(), 0);
            stickyModifiers = 0;
            hideSystemBars();
        }
    }

    static int androidToVk(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) return 0x41 + (keyCode - KeyEvent.KEYCODE_A);
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) return 0x30 + (keyCode - KeyEvent.KEYCODE_0);
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) return 0x70 + (keyCode - KeyEvent.KEYCODE_F1);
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

    private class KeyboardCaptureView extends View {
        KeyboardCaptureView(Context context) { super(context); }
        @Override public boolean onCheckIsTextEditor() { return true; }
        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN;
            return new BaseInputConnection(this, false) {
                @Override public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (viewOnly || session == null || text == null || text.length() == 0) return true;
                    if (text.length() == 1 && text.charAt(0) == '\n') {
                        session.keyTap(0x0D, stickyModifiers);
                        stickyModifiers = 0;
                    } else {
                        session.sendUtf8Text(text.toString());
                    }
                    return true;
                }
                @Override public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (viewOnly || session == null) return true;
                    for (int i = 0; i < beforeLength; i++) session.keyTap(0x08, 0);
                    return true;
                }
                @Override public boolean sendKeyEvent(KeyEvent event) {
                    if (viewOnly || session == null) return true;
                    int vk = androidToVk(event.getKeyCode());
                    if (vk != 0) {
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
    }

    // ---------- 辅助 ----------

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

    private int effectiveFps(int choice) {
        int cap = displayMaxFps();
        return choice <= 0 ? cap : Math.min(choice, cap);
    }

    private static int saneDimension(int v, int fallback) {
        if (v < 320 || v > 7680) return fallback;
        return v - (v % 2);
    }

    private void appendLog(String line) {
        Log.i("MiracleStream", line);
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            if (tvStreamLog == null) return;
            tvStreamLog.append("[" + time + "] " + line + "\n");
            if (tvStreamLog.length() > 40000) {
                tvStreamLog.setText(tvStreamLog.getText().subSequence(20000, tvStreamLog.length()));
            }
            if (panelStreamLog.getVisibility() == View.VISIBLE) {
                streamLogScroll.post(() -> streamLogScroll.fullScroll(ScrollView.FOCUS_DOWN));
            }
        });
    }

    private int dp(int value) {
        return TransferUiHelper.dp(this, value);
    }
}
