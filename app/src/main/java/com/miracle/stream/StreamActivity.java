package com.miracle.stream;

import android.app.Activity;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 串流页（阶段1）：全屏横屏 SurfaceView + MediaCodec H.264 硬解低延迟。
 * 2340x1080 等比铺满不变形；顶部状态提示（协商中/等待第一帧/已出画面+帧率包数），
 * 退出按钮/返回键干净退出，切后台（onPause）立即断开防发热。
 */
public class StreamActivity extends Activity {
    static final String EXTRA_HOST = "host";
    static final String EXTRA_SESSION_URL = "sessionUrl";
    static final String EXTRA_RIKEY_HEX = "rikeyHex";
    static final String EXTRA_APP_TITLE = "appTitle";
    static final String EXTRA_FPS = "fps";
    static final String EXTRA_BITRATE = "bitrateKbps";

    private static final int WIDTH = 2340;
    private static final int HEIGHT = 1080;

    private StreamSession session;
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

    private boolean absoluteTouch; // false=鼠标相对模式，true=绝对触控
    private boolean fillCrop = true; // true=裁切铺满无黑边，false=完整画面
    private FrameLayout rootLayout;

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

        String host = getIntent().getStringExtra(EXTRA_HOST);
        String sessionUrl = getIntent().getStringExtra(EXTRA_SESSION_URL);
        String riKeyHex = getIntent().getStringExtra(EXTRA_RIKEY_HEX);
        appTitle = getIntent().getStringExtra(EXTRA_APP_TITLE);
        if (appTitle == null) appTitle = "";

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

        // 等比铺满：SurfaceView 尺寸按 2340:1080 比例塞进屏幕，不拉伸变形
        root.addOnLayoutChangeListener((v, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) return;
            float scale = fillCrop
                    ? Math.max(w / (float) WIDTH, h / (float) HEIGHT) * 1.22f // 裁掉主机补的左右黑边
                    : Math.min(w / (float) WIDTH, h / (float) HEIGHT);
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

        // 顶部状态栏：状态文字 + 日志 + 退出
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.argb(150, 0, 0, 0));
        topBar.setPadding(dp(14), dp(8), dp(10), dp(8));
        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(15);
        statusView.setText(sessionStatus);
        topBar.addView(statusView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(overlayButton("鼠标", v -> {
            absoluteTouch = !absoluteTouch;
            ((Button) v).setText(absoluteTouch ? "触控" : "鼠标");
            appendLog("输入模式=" + (absoluteTouch ? "绝对触控（点哪到哪）" : "鼠标相对（滑动移光标，轻点左键，长按右键，双指滚动）"));
        }));
        topBar.addView(overlayButton("铺满", v -> {
            fillCrop = !fillCrop;
            ((Button) v).setText(fillCrop ? "铺满" : "完整");
            rootLayout.requestLayout();
            appendLog("画面模式=" + (fillCrop ? "裁切铺满（无黑边，边缘略裁）" : "完整画面（可能有黑边）"));
        }));
        topBar.addView(overlayButton("日志", v -> {
            boolean show = logPanel.getVisibility() != View.VISIBLE;
            logPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        }));
        topBar.addView(overlayButton("退出", v -> stopAndFinish(true)));
        root.addView(topBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // 日志面板（高级区，验收复制用）
        logPanel = new LinearLayout(this);
        logPanel.setOrientation(LinearLayout.VERTICAL);
        logPanel.setBackgroundColor(Color.argb(200, 10, 12, 16));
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

        setContentView(root);
        hideSystemBars();
        surfaceView.setOnTouchListener(this::onStreamTouch);

        if (host == null || sessionUrl == null || riKeyHex == null) {
            sessionStatus = "参数缺失，无法串流";
            appendLog("启动参数缺失 host=" + host + " sessionUrl=" + sessionUrl);
            return;
        }

        byte[] riKey = Probe.unhex(riKeyHex);
        int fps = getIntent().getIntExtra(EXTRA_FPS, 60);
        int bitrate = getIntent().getIntExtra(EXTRA_BITRATE, 14000);
        appendLog("串流设置 请求画面=" + WIDTH + "x" + HEIGHT + "x" + fps + " 码率=" + bitrate + "Kbps");
        session = new StreamSession(getFilesDir(), host, sessionUrl, riKey, this::appendLog,
                new StreamSession.Callback() {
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
                }, fps, bitrate);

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
        handler.removeCallbacks(statsRunnable);
        if (session != null) session.stop(true);
        synchronized (codecLock) {
            releaseCodecLocked();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        stopAndFinish(true);
    }

    private void stopAndFinish(boolean cancelSession) {
        if (finishingSession) return;
        finishingSession = true;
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

    // ---------- 触控/鼠标 ----------
    private float lastX, lastY, downX, downY;
    private long downMs;
    private boolean movedFar;
    private boolean leftDown;
    private float lastScrollY;
    private boolean twoFinger;
    private long lastMoveSentMs;
    private int pendingDx, pendingDy;

    private boolean onStreamTouch(View view, MotionEvent e) {
        if (session == null) return true;
        int action = e.getActionMasked();
        float x = e.getX(), y = e.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y;
                downMs = System.currentTimeMillis();
                movedFar = false; twoFinger = false;
                if (absoluteTouch) {
                    sendAbs(x, y);
                    session.mouseButton(true, 1); leftDown = true;
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                twoFinger = true;
                lastScrollY = (e.getY(0) + e.getY(1)) / 2f;
                if (leftDown) { session.mouseButton(false, 1); leftDown = false; }
                break;
            case MotionEvent.ACTION_MOVE:
                if (twoFinger && e.getPointerCount() >= 2) {
                    float cy = (e.getY(0) + e.getY(1)) / 2f;
                    int amount = Math.round((cy - lastScrollY) * 2f);
                    if (amount != 0) { session.mouseScroll(amount); lastScrollY = cy; }
                    break;
                }
                if (Math.abs(x - downX) + Math.abs(y - downY) > 24) movedFar = true;
                if (absoluteTouch) {
                    sendAbs(x, y);
                } else {
                    pendingDx += Math.round((x - lastX) * 1.6f);
                    pendingDy += Math.round((y - lastY) * 1.6f);
                    long now = System.currentTimeMillis();
                    if (now - lastMoveSentMs >= 8 && (pendingDx != 0 || pendingDy != 0)) {
                        session.mouseMoveRel(pendingDx, pendingDy);
                        pendingDx = 0; pendingDy = 0; lastMoveSentMs = now;
                    }
                }
                lastX = x; lastY = y;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (pendingDx != 0 || pendingDy != 0) {
                    session.mouseMoveRel(pendingDx, pendingDy);
                    pendingDx = 0; pendingDy = 0;
                }
                if (leftDown) { session.mouseButton(false, 1); leftDown = false; }
                long held = System.currentTimeMillis() - downMs;
                if (!twoFinger && !movedFar && action == MotionEvent.ACTION_UP) {
                    if (absoluteTouch) {
                        if (held >= 500) click(3); // 绝对模式长按=右键（左键已在按下时发出，补右键）
                    } else if (held >= 500) {
                        click(3); // 长按右键
                    } else {
                        click(1); // 轻点左键
                    }
                } else if (twoFinger && !movedFar && held < 300
                        && action == MotionEvent.ACTION_UP) {
                    click(3); // 双指轻点右键
                }
                twoFinger = false;
                break;
        }
        return true;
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
        if (session != null && session.video() != null) {
            VideoReceiver v = session.video();
            sb.append(" · 包").append(v.packets)
                    .append(" 帧").append(v.framesComplete)
                    .append(" 丢").append(v.framesDropped)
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

    private Button overlayButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setBackgroundColor(Color.argb(120, 40, 90, 60));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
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
