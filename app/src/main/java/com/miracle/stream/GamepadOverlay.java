package com.miracle.stream;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 虚拟手柄覆盖层（全套按键 + 双摇杆）。
 *
 * 核心规则（用户痛点）：手柄模式开启后，本层铺满全屏并吞掉全部触摸——
 * 点在按键外区域什么都不发生，绝不落到下层画面触发鼠标、绝不切键鼠模式。
 * 呼出菜单靠悬浮 ☰ 按钮（z 序在本层之上），退出手柄模式只能走菜单。
 *
 * 按键位掩码与 Protocol.BTN_* 一致（XInput 标准位）：
 *   十字上0x0001 下0x0002 左0x0004 右0x0008 Start0x0010 Select(Back)0x0020
 *   L3 0x0040 R3 0x0080 LB 0x0100 RB 0x0200 A 0x1000 B 0x2000 X 0x4000 Y 0x8000
 * 摇杆 lx/ly/rx/ry ∈ [-1,1]，右/上为正（XInput 约定，ly 向上推 = +1）；
 * LT/RT 为模拟量 lt/rt ∈ [0,1]，手指在扳机键内越靠下按得越深。
 *
 * 编辑模式：拖任意键改位置，松手即存 SharedPreferences（相对坐标，换分辨率不丢）；
 * 顶部「完成 / 恢复默认」在本层内绘制并处理点击。
 *
 * 样式三套（选择保存，每套各自保存拖拽布局，互不覆盖）：
 *   Xbox：ABXY（A下B右X左Y上）、LB/RB、LT/RT、View/Menu、非对称摇杆；
 *   PS：△○✕□（△上○右✕下□左）、L1/R1、L2/R2、Share/Options、对称双摇杆；
 *   Switch：ABXY 位置互换（A右B下X上Y左）、L/R、ZL/ZR、-/+、非对称摇杆。
 * 样式只改命名/配色/默认布局，按键位掩码不变（A 键永远发 BTN_A 等）。
 *
 * 按游戏自动切布局：计算机端上报前台进程，手机记住每个游戏的样式与键位位置
 * （在该游戏里切样式/拖键位即记录），下次进该游戏自动切换；
 * 没记录的游戏用默认样式与默认布局，桌面/系统进程按默认处理。
 *
 * 设置（prefs "gamepad"）：deadzone 摇杆死区（float，默认 0.12）、
 * vibrate 按键震动（bool，默认开）、swapAB A/B 位互换（bool，默认关）。
 * 构造时读取，菜单里改完调 reloadSettings() 立即生效。
 */
final class GamepadOverlay extends View {
    interface Listener {
        void onState(int buttons, float lx, float ly, float rx, float ry, float lt, float rt);
        void onEditDone();
    }

    // XInput 位掩码
    static final int BTN_DPAD_UP = 0x0001, BTN_DPAD_DOWN = 0x0002;
    static final int BTN_DPAD_LEFT = 0x0004, BTN_DPAD_RIGHT = 0x0008;
    static final int BTN_START = 0x0010, BTN_SELECT = 0x0020;
    static final int BTN_L3 = 0x0040, BTN_R3 = 0x0080;
    static final int BTN_LB = 0x0100, BTN_RB = 0x0200;
    static final int BTN_HOME = 0x0400;
    static final int BTN_A = 0x1000, BTN_B = 0x2000, BTN_X = 0x4000, BTN_Y = 0x8000;

    private enum Kind { BUTTON, TRIGGER, STICK }

    static final int SKIN_XBOX = 0, SKIN_PS = 1, SKIN_SWITCH = 2;
    static final String[] SKIN_NAMES = {"Xbox", "PS", "Switch"};
    private static final String[] SKIN_KEYS = {"xbox", "ps", "switch"};
    private int skin = SKIN_XBOX;

    // 外观设置（保存）：按钮颜色（0=跟随样式）、透明度 0.2..1、立体深度 0..1
    private String currentGame; // 当前前台游戏进程名（小写），null=默认档案
    private int btnColor;
    private float btnAlpha = 1f;
    private float btnDepth = 0.5f;

    private static final class Control {
        final String id;
        String label;           // 随样式变（ABXY/△○✕□/L1 等）
        final Kind kind;
        final int bit;          // BUTTON 用；TRIGGER/STICK 为 0
        final boolean leftSide; // TRIGGER/STICK 区分左右
        float defX, defY;       // 当前样式默认相对位置（占宽/高比例）
        int accent;             // 当前样式按下/标识色
        float x, y;             // 当前相对位置
        boolean pressed;
        float value;            // TRIGGER 模拟量
        float knobX, knobY;     // STICK 摇杆偏移（-1..1，已含死区处理前原始值）

        Control(String id, String label, Kind kind, int bit, boolean leftSide,
                float defX, float defY) {
            this.id = id;
            this.label = label;
            this.kind = kind;
            this.bit = bit;
            this.leftSide = leftSide;
            this.defX = defX;
            this.defY = defY;
            this.x = defX;
            this.y = defY;
        }
    }

    private float deadzoneSetting = 0.12f;
    private boolean vibrateSetting = true;
    private boolean swapABSetting;
    private final List<Control> controls = new ArrayList<>();
    private final Map<Integer, Control> pointerMap = new HashMap<>(); // pointerId -> 控件
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Listener listener;
    private boolean locked = true; // true=按键外吞触摸防误触；false=按键外透传给下层画面操作鼠标
    private boolean editMode;
    private Control editDrag;
    private float editOffX, editOffY;

    // 非中立状态周期重发，防丢包后主机端按键粘住（10Hz，量很小）
    private final Runnable repeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isNeutral()) {
                emit();
                handler.postDelayed(this, 100);
            }
        }
    };

    GamepadOverlay(Context context) {
        super(context);
        prefs = context.getSharedPreferences("gamepad", Context.MODE_PRIVATE);
        add("lt", "LT", Kind.TRIGGER, 0, true, 0.065f, 0.16f);
        add("rt", "RT", Kind.TRIGGER, 0, false, 0.935f, 0.16f);
        add("lb", "LB", Kind.BUTTON, BTN_LB, true, 0.065f, 0.34f);
        add("rb", "RB", Kind.BUTTON, BTN_RB, false, 0.935f, 0.34f);
        add("select", "Select", Kind.BUTTON, BTN_SELECT, true, 0.435f, 0.14f);
        add("start", "Start", Kind.BUTTON, BTN_START, false, 0.565f, 0.14f);
        add("home", "Home", Kind.BUTTON, BTN_HOME, false, 0.50f, 0.14f);
        add("dpad_up", "↑", Kind.BUTTON, BTN_DPAD_UP, true, 0.13f, 0.40f);
        add("dpad_down", "↓", Kind.BUTTON, BTN_DPAD_DOWN, true, 0.13f, 0.64f);
        add("dpad_left", "←", Kind.BUTTON, BTN_DPAD_LEFT, true, 0.075f, 0.52f);
        add("dpad_right", "→", Kind.BUTTON, BTN_DPAD_RIGHT, true, 0.185f, 0.52f);
        add("y", "Y", Kind.BUTTON, BTN_Y, false, 0.88f, 0.42f);
        add("a", "A", Kind.BUTTON, BTN_A, false, 0.88f, 0.68f);
        add("x", "X", Kind.BUTTON, BTN_X, false, 0.825f, 0.55f);
        add("b", "B", Kind.BUTTON, BTN_B, false, 0.935f, 0.55f);
        add("lstick", "L", Kind.STICK, 0, true, 0.16f, 0.84f);
        add("rstick", "R", Kind.STICK, 0, false, 0.70f, 0.84f);
        add("l3", "L3", Kind.BUTTON, BTN_L3, true, 0.265f, 0.92f);
        add("r3", "R3", Kind.BUTTON, BTN_R3, false, 0.805f, 0.92f);
        loadSettings();
        btnColor = prefs.getInt("btnColor", 0);
        btnAlpha = clamp(prefs.getFloat("btnAlpha", 1f), 0.2f, 1f);
        btnDepth = clamp(prefs.getFloat("btnDepth", 0.5f), 0f, 1f);
        skin = prefs.getInt("skin", SKIN_XBOX);
        if (skin < SKIN_XBOX || skin > SKIN_SWITCH) skin = SKIN_XBOX;
        applySkinDefaults();
        loadLayout();
        setVisibility(GONE);
    }

    private void add(String id, String label, Kind kind, int bit, boolean left,
                     float x, float y) {
        controls.add(new Control(id, label, kind, bit, left, x, y));
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    /** 读 gamepad/deadzone、vibrate、swapAB（构造与菜单改设置后调用）。 */
    void reloadSettings() {
        loadSettings();
        invalidate();
    }

    private void loadSettings() {
        deadzoneSetting = clamp(prefs.getFloat("deadzone", 0.12f), 0f, 0.5f);
        vibrateSetting = prefs.getBoolean("vibrate", true);
        swapABSetting = prefs.getBoolean("swapAB", false);
    }

    float deadzoneValue() { return deadzoneSetting; }
    boolean vibrateEnabled() { return vibrateSetting; }
    boolean swapABEnabled() { return swapABSetting; }

    void setLocked(boolean locked) {
        this.locked = locked;
    }

    boolean isLocked() {
        return locked;
    }

    boolean isEditMode() {
        return editMode;
    }

    void setEditMode(boolean edit) {
        editMode = edit;
        resetState();
        invalidate();
    }

    /** 全部回中立并发一帧中立状态（切模式/退出/切后台时调，防主机端粘键）。 */
    void resetState() {
        pointerMap.clear();
        editDrag = null;
        for (Control c : controls) {
            c.pressed = false;
            c.value = 0f;
            c.knobX = 0f;
            c.knobY = 0f;
        }
        handler.removeCallbacks(repeatRunnable);
        emit();
        invalidate();
    }

    void restoreDefaultLayout() {
        for (Control c : controls) {
            c.x = c.defX;
            c.y = c.defY;
        }
        saveLayout();
        invalidate();
    }

    int skin() {
        return skin;
    }

    String skinName() {
        return SKIN_NAMES[skin];
    }

    int btnColor() { return btnColor; }
    float btnAlpha() { return btnAlpha; }
    float btnDepth() { return btnDepth; }

    /** 外观设置保存并立即生效。color=0 跟随样式配色。 */
    void setAppearance(int color, float alpha, float depth) {
        btnColor = color;
        btnAlpha = clamp(alpha, 0.2f, 1f);
        btnDepth = clamp(depth, 0f, 1f);
        prefs.edit().putInt("btnColor", btnColor)
                .putFloat("btnAlpha", btnAlpha)
                .putFloat("btnDepth", btnDepth).apply();
        invalidate();
    }

    /** 实际标识色：用户选了颜色就用用户的，没选跟随样式。 */
    private int accentOf(Control c) {
        return btnColor != 0 ? btnColor : c.accent;
    }

    /** 按透明度设置缩放 alpha。 */
    private int scaledAlpha(int alpha) {
        return Math.round(alpha * btnAlpha);
    }

    /** 切样式：保存选择，换命名/配色/默认布局，载入该样式自己保存的拖拽位置。 */
    void setSkin(int newSkin) {
        if (newSkin < SKIN_XBOX || newSkin > SKIN_SWITCH || newSkin == skin) return;
        saveLayout(); // 先存当前样式布局
        skin = newSkin;
        if (currentGame != null) {
            // 在游戏里切样式 = 记住这个游戏用这套布局
            prefs.edit().putInt("game_skin_" + currentGame, skin).apply();
        } else {
            prefs.edit().putInt("skin", skin).apply();
        }
        applySkinDefaults();
        loadLayout();
        resetState();
        invalidate();
    }

    String currentGame() {
        return currentGame;
    }

    private static boolean isDesktopProcess(String process) {
        if (process == null || process.isEmpty()) return true;
        switch (process) {
            case "explorer.exe":
            case "searchhost.exe":
            case "startmenuexperiencehost.exe":
            case "shellexperiencehost.exe":
            case "textinputhost.exe":
            case "lockapp.exe":
            case "miracle-host.exe":
                return true;
            default:
                return false;
        }
    }

    /**
     * 前台游戏变化时调用。返回 true 表示布局发生了切换（界面可提示）。
     * 有记录的游戏切到它记住的样式+键位位置；没记录/桌面用默认。
     */
    boolean applyGameProfile(String process) {
        String game = isDesktopProcess(process) ? null
                : process.trim().toLowerCase(java.util.Locale.US);
        if (game == null ? currentGame == null : game.equals(currentGame)) {
            return false;
        }
        saveLayout(); // 先存离开的档案
        currentGame = game;
        int targetSkin;
        if (game != null && prefs.contains("game_skin_" + game)) {
            targetSkin = prefs.getInt("game_skin_" + game, SKIN_XBOX);
        } else {
            targetSkin = prefs.getInt("skin", SKIN_XBOX);
        }
        if (targetSkin < SKIN_XBOX || targetSkin > SKIN_SWITCH) {
            targetSkin = SKIN_XBOX;
        }
        skin = targetSkin;
        applySkinDefaults();
        loadLayout(); // 游戏档案有自己的键位位置，没有则用该样式默认位置
        resetState();
        invalidate();
        return true;
    }

    private Control byId(String id) {
        for (Control c : controls) if (c.id.equals(id)) return c;
        return null;
    }

    private void setCtl(String id, String label, float x, float y, int accent) {
        Control c = byId(id);
        if (c == null) return;
        c.label = label;
        c.defX = x;
        c.defY = y;
        c.accent = accent;
    }

    /** 三套样式的命名/配色/默认布局。坐标为相对比例。 */
    private void applySkinDefaults() {
        int green = Color.rgb(46, 204, 113);
        switch (skin) {
            case SKIN_PS: {
                int blue = Color.rgb(52, 120, 246);
                setCtl("lt", "L2", 0.065f, 0.16f, blue);
                setCtl("rt", "R2", 0.935f, 0.16f, blue);
                setCtl("lb", "L1", 0.065f, 0.34f, blue);
                setCtl("rb", "R1", 0.935f, 0.34f, blue);
                setCtl("select", "Share", 0.435f, 0.14f, blue);
                setCtl("start", "Options", 0.565f, 0.14f, blue);
                setCtl("home", "PS", 0.50f, 0.14f, blue);
                setCtl("dpad_up", "↑", 0.13f, 0.40f, blue);
                setCtl("dpad_down", "↓", 0.13f, 0.64f, blue);
                setCtl("dpad_left", "←", 0.075f, 0.52f, blue);
                setCtl("dpad_right", "→", 0.185f, 0.52f, blue);
                // △上 ○右 ✕下 □左（位掩码按位置对应 Y/B/A/X）
                setCtl("y", "△", 0.88f, 0.42f, Color.rgb(64, 199, 120));
                setCtl("b", "○", 0.935f, 0.55f, Color.rgb(235, 80, 90));
                setCtl("a", "✕", 0.88f, 0.68f, Color.rgb(90, 140, 250));
                setCtl("x", "□", 0.825f, 0.55f, Color.rgb(240, 140, 190));
                // PS 对称双摇杆
                setCtl("lstick", "L", 0.34f, 0.84f, blue);
                setCtl("rstick", "R", 0.66f, 0.84f, blue);
                setCtl("l3", "L3", 0.34f, 0.96f, blue);
                setCtl("r3", "R3", 0.66f, 0.96f, blue);
                break;
            }
            case SKIN_SWITCH: {
                int cyan = Color.rgb(0, 195, 227);
                int red = Color.rgb(255, 70, 60);
                setCtl("lt", "ZL", 0.065f, 0.16f, cyan);
                setCtl("rt", "ZR", 0.935f, 0.16f, red);
                setCtl("lb", "L", 0.065f, 0.34f, cyan);
                setCtl("rb", "R", 0.935f, 0.34f, red);
                setCtl("select", "−", 0.435f, 0.14f, cyan);
                setCtl("start", "+", 0.565f, 0.14f, red);
                setCtl("home", "Home", 0.50f, 0.14f, red);
                setCtl("dpad_up", "↑", 0.13f, 0.66f, cyan);
                setCtl("dpad_down", "↓", 0.13f, 0.90f, cyan);
                setCtl("dpad_left", "←", 0.075f, 0.78f, cyan);
                setCtl("dpad_right", "→", 0.185f, 0.78f, cyan);
                // Switch ABXY 位置互换：A右 B下 X上 Y左（字母发自己的位）
                setCtl("x", "X", 0.88f, 0.42f, red);
                setCtl("a", "A", 0.935f, 0.55f, red);
                setCtl("b", "B", 0.88f, 0.68f, red);
                setCtl("y", "Y", 0.825f, 0.55f, red);
                // Switch 非对称：左摇杆在上、右摇杆在下
                setCtl("lstick", "L", 0.13f, 0.44f, cyan);
                setCtl("rstick", "R", 0.80f, 0.84f, red);
                setCtl("l3", "L3", 0.24f, 0.30f, cyan);
                setCtl("r3", "R3", 0.91f, 0.92f, red);
                break;
            }
            default: { // Xbox
                setCtl("lt", "LT", 0.065f, 0.16f, green);
                setCtl("rt", "RT", 0.935f, 0.16f, green);
                setCtl("lb", "LB", 0.065f, 0.34f, green);
                setCtl("rb", "RB", 0.935f, 0.34f, green);
                setCtl("select", "View", 0.435f, 0.14f, green);
                setCtl("start", "Menu", 0.565f, 0.14f, green);
                setCtl("home", "Xbox", 0.50f, 0.14f, green);
                setCtl("dpad_up", "↑", 0.13f, 0.40f, green);
                setCtl("dpad_down", "↓", 0.13f, 0.64f, green);
                setCtl("dpad_left", "←", 0.075f, 0.52f, green);
                setCtl("dpad_right", "→", 0.185f, 0.52f, green);
                setCtl("y", "Y", 0.88f, 0.42f, Color.rgb(245, 200, 40));
                setCtl("b", "B", 0.935f, 0.55f, Color.rgb(235, 70, 70));
                setCtl("a", "A", 0.88f, 0.68f, green);
                setCtl("x", "X", 0.825f, 0.55f, Color.rgb(60, 130, 250));
                setCtl("lstick", "L", 0.16f, 0.84f, green);
                setCtl("rstick", "R", 0.70f, 0.84f, green);
                setCtl("l3", "L3", 0.265f, 0.92f, green);
                setCtl("r3", "R3", 0.805f, 0.92f, green);
                break;
            }
        }
    }

    private String layoutKey(String axis, Control c) {
        if (currentGame != null) {
            // 每游戏一套键位位置（按进程名哈希防特殊字符）
            return axis + "_g" + Integer.toHexString(currentGame.hashCode())
                    + "_" + SKIN_KEYS[skin] + "_" + c.id;
        }
        // 默认档案：Xbox 沿用旧键（已有拖拽布局不丢），PS/Switch 各自一套
        return skin == SKIN_XBOX ? axis + "_" + c.id
                : axis + "_" + SKIN_KEYS[skin] + "_" + c.id;
    }

    private void loadLayout() {
        for (Control c : controls) {
            c.x = prefs.getFloat(layoutKey("x", c), c.defX);
            c.y = prefs.getFloat(layoutKey("y", c), c.defY);
        }
    }

    private void saveLayout() {
        SharedPreferences.Editor e = prefs.edit();
        for (Control c : controls) {
            e.putFloat(layoutKey("x", c), c.x);
            e.putFloat(layoutKey("y", c), c.y);
        }
        e.apply();
    }

    // ---------- 几何 ----------

    private float radiusOf(Control c) {
        float base = Math.min(getWidth(), getHeight());
        switch (c.kind) {
            case STICK:
                return base * 0.115f;
            case TRIGGER:
                return base * 0.062f;
            default:
                return (c.id.equals("start") || c.id.equals("select")
                        || c.id.equals("l3") || c.id.equals("r3") || c.id.equals("home"))
                        ? base * 0.045f : base * 0.058f;
        }
    }

    private float cx(Control c) {
        return c.x * getWidth();
    }

    private float cy(Control c) {
        return c.y * getHeight();
    }

    private Control hit(float px, float py) {
        Control best = null;
        float bestDist = Float.MAX_VALUE;
        for (Control c : controls) {
            float dx = px - cx(c), dy = py - cy(c);
            float dist = (float) Math.hypot(dx, dy);
            if (dist <= radiusOf(c) * 1.3f && dist < bestDist) {
                best = c;
                bestDist = dist;
            }
        }
        return best;
    }

    // ---------- 触摸：全吞，绝不下漏 ----------

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        int idx = e.getActionIndex();
        int pointerId = e.getPointerId(idx);
        float px = e.getX(idx), py = e.getY(idx);

        if (editMode) {
            handleEditTouch(action, pointerId, px, py);
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                Control c = hit(px, py);
                if (c != null && !pointerMap.containsValue(c)) {
                    pointerMap.put(pointerId, c);
                    applyTouch(c, px, py, true);
                    vibrate();
                } else if (!locked) {
                    // 未锁定时，点在按键外区域透传给下层 SurfaceView 操作鼠标/触摸
                    return false;
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                Control c = hit(px, py);
                if (c != null && !pointerMap.containsValue(c)) {
                    pointerMap.put(pointerId, c);
                    applyTouch(c, px, py, true);
                    vibrate();
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < e.getPointerCount(); i++) {
                    Control c = pointerMap.get(e.getPointerId(i));
                    if (c != null) applyTouch(c, e.getX(i), e.getY(i), false);
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                Control c = pointerMap.remove(pointerId);
                if (c != null) release(c);
                if (action == MotionEvent.ACTION_CANCEL) resetState();
                break;
            }
            default:
                break;
        }
        emit();
        invalidate();
        return true; // 永远消费，手柄模式锁定
    }

    private void handleEditTouch(int action, int pointerId, float px, float py) {
        float w = getWidth(), h = getHeight();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                // 顶部按钮区：左「恢复默认」右「完成」
                if (py < h * 0.11f) {
                    if (px > w * 0.78f) {
                        saveLayout();
                        setEditMode(false);
                        if (listener != null) listener.onEditDone();
                    } else if (px < w * 0.22f) {
                        restoreDefaultLayout();
                    }
                    return;
                }
                editDrag = hit(px, py);
                if (editDrag != null) {
                    editOffX = px - cx(editDrag);
                    editOffY = py - cy(editDrag);
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (editDrag != null && w > 0 && h > 0) {
                    editDrag.x = clamp((px - editOffX) / w, 0.03f, 0.97f);
                    editDrag.y = clamp((py - editOffY) / h, 0.05f, 0.95f);
                    invalidate();
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (editDrag != null) {
                    editDrag = null;
                    saveLayout(); // 松手即存，杀进程不丢
                }
                break;
            }
            default:
                break;
        }
    }

    private void applyTouch(Control c, float px, float py, boolean isDown) {
        float r = radiusOf(c);
        switch (c.kind) {
            case BUTTON: {
                // 滑出按键 1.5 倍半径视为松开，滑回重新按下
                c.pressed = Math.hypot(px - cx(c), py - cy(c)) <= r * 1.5f;
                break;
            }
            case TRIGGER: {
                // 扳机内纵向位置 = 深度：顶部 0.2 起步，底部 1.0
                float t = (py - (cy(c) - r)) / (2f * r);
                c.value = clamp(0.2f + 0.8f * t, 0f, 1f);
                c.pressed = c.value > 0.05f;
                break;
            }
            case STICK: {
                float dx = (px - cx(c)) / r;
                float dy = (py - cy(c)) / r;
                float len = (float) Math.hypot(dx, dy);
                if (len > 1f) {
                    dx /= len;
                    dy /= len;
                }
                c.knobX = dx;
                c.knobY = dy;
                c.pressed = len > Math.max(0.05f, deadzoneSetting);
                break;
            }
        }
    }

    private void release(Control c) {
        c.pressed = false;
        c.value = 0f;
        c.knobX = 0f;
        c.knobY = 0f;
    }

    private void vibrate() {
        if (!vibrateSetting) return;
        try {
            Vibrator v = (Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) v.vibrate(12);
        } catch (Exception ignored) {
        }
    }

    // ---------- 状态合成 ----------

    private boolean isNeutral() {
        for (Control c : controls) {
            if (c.pressed || c.value > 0f || c.knobX != 0f || c.knobY != 0f) return false;
        }
        return true;
    }

    private void emit() {
        if (listener == null) return;
        int buttons = 0;
        float lx = 0, ly = 0, rx = 0, ry = 0, lt = 0, rt = 0;
        for (Control c : controls) {
            switch (c.kind) {
                case BUTTON:
                    if (c.pressed) buttons |= c.bit;
                    break;
                case TRIGGER:
                    if (c.leftSide) lt = c.value; else rt = c.value;
                    break;
                case STICK: {
                    float[] v = deadzone(c.knobX, -c.knobY); // 屏幕 y 向下，摇杆上推为正
                    if (c.leftSide) {
                        lx = v[0];
                        ly = v[1];
                    } else {
                        rx = v[0];
                        ry = v[1];
                    }
                    break;
                }
            }
        }
        if (swapABSetting) {
            // A/B 位互换：按下 A 发 B、按下 B 发 A（其余位不变）
            boolean a = (buttons & BTN_A) != 0;
            boolean b = (buttons & BTN_B) != 0;
            buttons &= ~(BTN_A | BTN_B);
            if (a) buttons |= BTN_B;
            if (b) buttons |= BTN_A;
        }
        listener.onState(buttons, lx, ly, rx, ry, lt, rt);
        handler.removeCallbacks(repeatRunnable);
        if (!isNeutral()) handler.postDelayed(repeatRunnable, 100);
    }

    /** 径向死区（gamepad/deadzone，默认 0.12），死区外重映射到 0..1。 */
    private float[] deadzone(float x, float y) {
        float len = (float) Math.hypot(x, y);
        float dz = deadzoneSetting;
        if (len <= dz) return new float[]{0f, 0f};
        float scaled = Math.min(1f, (len - dz) / (1f - dz));
        return new float[]{x / len * scaled, y / len * scaled};
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------- 绘制 ----------

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (editMode) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(70, 0, 0, 0));
            canvas.drawRect(0, 0, w, h, paint);
            drawTopButton(canvas, w * 0.11f, h * 0.055f, "恢复默认");
            drawTopButton(canvas, w * 0.89f, h * 0.055f, "完成");
            paint.setColor(Color.WHITE);
            paint.setTextSize(h * 0.032f);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(skinName() + " 样式"
                    + (currentGame != null ? " · " + currentGame : "")
                    + " · 拖动按键调整位置，松开后自动保存", w / 2f, h * 0.065f, paint);
        }

        for (Control c : controls) {
            float x = cx(c), y = cy(c), r = radiusOf(c);
            switch (c.kind) {
                case STICK: {
                    // 长方形浮雕摇杆座（不用圆形）：投影 + 面 + 描边
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.argb(scaledAlpha(90), 0, 0, 0));
                    canvas.drawRoundRect(x - r, y - r + r * 0.08f, x + r, y + r + r * 0.08f,
                            r * 0.22f, r * 0.22f, paint);
                    paint.setColor(Color.argb(scaledAlpha(70), 255, 255, 255));
                    canvas.drawRoundRect(x - r, y - r, x + r, y + r,
                            r * 0.22f, r * 0.22f, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setColor(Color.argb(scaledAlpha(160), 255, 255, 255));
                    canvas.drawRoundRect(x - r, y - r, x + r, y + r,
                            r * 0.22f, r * 0.22f, paint);
                    float kx = x + c.knobX * r * 0.62f;
                    float ky = y + c.knobY * r * 0.62f;
                    drawButtonFace(canvas, kx, ky, r * 0.42f,
                            c.pressed ? accentOf(c) : Color.rgb(230, 235, 240),
                            c.pressed);
                    drawLabel(canvas, c.label, kx, ky, r * 0.42f);
                    break;
                }
                case TRIGGER: {
                    // 竖胶囊 + 深度填充
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.argb(scaledAlpha(80), 255, 255, 255));
                    canvas.drawRoundRect(x - r * 0.85f, y - r, x + r * 0.85f, y + r,
                            r * 0.18f, r * 0.18f, paint);
                    if (c.value > 0f) {
                        paint.setColor(withAlpha(accentOf(c), scaledAlpha(210)));
                        float top = y + r - 2f * r * c.value;
                        canvas.drawRoundRect(x - r * 0.85f, top, x + r * 0.85f, y + r,
                                r * 0.18f, r * 0.18f, paint);
                    }
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setColor(Color.argb(scaledAlpha(170), 255, 255, 255));
                    canvas.drawRoundRect(x - r * 0.85f, y - r, x + r * 0.85f, y + r,
                            r * 0.18f, r * 0.18f, paint);
                    drawLabel(canvas, c.label, x, y, r * 0.7f);
                    break;
                }
                default: {
                    drawButtonFace(canvas, x, y, r,
                            c.pressed ? accentOf(c) : Color.rgb(30, 36, 44),
                            c.pressed);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(editMode ? 3f : 2f);
                    paint.setColor(editMode
                            ? Color.argb(230, 255, 200, 60)
                            : withAlpha(accentOf(c), scaledAlpha(190)));
                    canvas.drawRoundRect(x - r, y - r, x + r, y + r,
                            r * 0.28f, r * 0.28f, paint);
                    if (!c.pressed && isFaceButton(c)) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(withAlpha(accentOf(c),
                                Math.max(120, scaledAlpha(255))));
                        paint.setTextAlign(Paint.Align.CENTER);
                        paint.setTextSize(r * 0.72f);
                        Paint.FontMetrics fm2 = paint.getFontMetrics();
                        canvas.drawText(c.label, x,
                                y - (fm2.ascent + fm2.descent) / 2f, paint);
                    } else {
                        drawLabel(canvas, c.label, x, y, r);
                    }
                    break;
                }
            }
        }
    }

    /**
     * 长方形浮雕按钮面：底部投影（深度越大投影越深）+ 主色长方形 + 顶部高光条，
     * 按下时高光减弱、整体下沉，模拟真实按键。不用圆形。透明度设置统一缩放。
     */
    private void drawButtonFace(Canvas canvas, float x, float y, float r,
                                int baseColor, boolean pressed) {
        float depthPx = r * 0.16f * btnDepth;
        float sink = pressed ? depthPx * 0.7f : 0f;
        float rad = r * 0.28f;
        // 投影
        if (btnDepth > 0.02f) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(scaledAlpha(pressed ? 60 : 110), 0, 0, 0));
            canvas.drawRoundRect(x - r, y - r + depthPx, x + r, y + r + depthPx,
                    rad, rad, paint);
        }
        // 主色（按下时略暗）
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(withAlpha(pressed ? shade(baseColor, 0.82f) : baseColor,
                scaledAlpha(pressed ? 235 : 200)));
        canvas.drawRoundRect(x - r, y - r + sink, x + r, y + r + sink,
                rad, rad, paint);
        // 顶部高光条（浮雕立体感来源，深度越大越亮）
        if (btnDepth > 0.02f) {
            int hiAlpha = scaledAlpha(Math.round((pressed ? 40 : 90) * btnDepth));
            paint.setColor(Color.argb(hiAlpha, 255, 255, 255));
            canvas.drawRoundRect(x - r * 0.82f, y - r * 0.86f + sink,
                    x + r * 0.82f, y - r * 0.30f + sink,
                    rad * 0.7f, rad * 0.7f, paint);
        }
    }

    private static int shade(int color, float factor) {
        return Color.rgb(Math.round(Color.red(color) * factor),
                Math.round(Color.green(color) * factor),
                Math.round(Color.blue(color) * factor));
    }

    private void drawTopButton(Canvas canvas, float cx, float cy, String text) {
        float w = getWidth(), h = getHeight();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.argb(190, 22, 110, 62));
        paint.setColor(Color.argb(110, 0, 0, 0));
        canvas.drawRoundRect(cx - w * 0.085f, cy - h * 0.04f + h * 0.006f,
                cx + w * 0.085f, cy + h * 0.04f + h * 0.006f, h * 0.012f, h * 0.012f, paint);
        paint.setColor(Color.argb(210, 34, 150, 84));
        canvas.drawRoundRect(cx - w * 0.085f, cy - h * 0.04f,
                cx + w * 0.085f, cy + h * 0.04f, h * 0.012f, h * 0.012f, paint);
        paint.setColor(Color.WHITE);
        paint.setTextSize(h * 0.034f);
        paint.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fm = paint.getFontMetrics();
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) / 2f, paint);
    }

    private static boolean isFaceButton(Control c) {
        return c.id.equals("a") || c.id.equals("b")
                || c.id.equals("x") || c.id.equals("y");
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color),
                Color.blue(color));
    }

    private void drawLabel(Canvas canvas, String label, float x, float y, float r) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(label.length() > 2 ? r * 0.52f : r * 0.72f);
        Paint.FontMetrics fm = paint.getFontMetrics();
        canvas.drawText(label, x, y - (fm.ascent + fm.descent) / 2f, paint);
    }
}
