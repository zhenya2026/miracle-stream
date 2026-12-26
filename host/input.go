package main

// 输入注入调度：键鼠直通；虚拟手柄优先 ViGEm（需用户装 ViGEmBus 驱动 +
// ViGEmClient.dll 放 exe 同目录），无驱动时降级为键鼠映射。
// ViGEm 评估见 README：驱动需管理员安装且涉及签名驱动分发，不能塞进单 exe，
// 所以做成可选增强，默认键鼠映射保证开箱能玩。

import (
	"log"
	"sync"
	"time"
)

// XInput 按钮位（手机端按此发送 gamepad.buttons）
const (
	btnDPadUp    = 0x0001
	btnDPadDown  = 0x0002
	btnDPadLeft  = 0x0004
	btnDPadRight = 0x0008
	btnStart     = 0x0010
	btnBack      = 0x0020
	btnLThumb    = 0x0040
	btnRThumb    = 0x0080
	btnLB        = 0x0100
	btnRB        = 0x0200
	btnA         = 0x1000
	btnB         = 0x2000
	btnX         = 0x4000
	btnY         = 0x8000
)

// Windows 虚拟键码（映射用到的子集）
const (
	vkBack    = 0x08
	vkTab     = 0x09
	vkReturn  = 0x0D
	vkShift   = 0x10
	vkControl = 0x11
	vkEscape  = 0x1B
	vkSpace   = 0x20
	vkLeft    = 0x25
	vkUp      = 0x26
	vkRight   = 0x27
	vkDown    = 0x28
)

// gamepadFallbackMap：无 ViGEm 时的默认键鼠映射（按钮位 -> VK）
var gamepadFallbackMap = map[int]int{
	btnA: vkSpace, btnB: vkEscape, btnX: 'F', btnY: 'R',
	btnLB: 'Q', btnRB: 'E', btnStart: vkReturn, btnBack: vkTab,
	btnLThumb: vkShift, btnRThumb: vkControl,
	btnDPadUp: vkUp, btnDPadDown: vkDown, btnDPadLeft: vkLeft, btnDPadRight: vkRight,
}

type InputInjector struct {
	h *Host

	mu             sync.Mutex
	pressedKeys    map[int]bool
	keyMods        map[int]int
	mouseDown      map[string]bool
	prevButtons    int
	triggerDown    map[string]bool
	stickX, stickY int
	stickTimer     *time.Timer
	stickExpiry    time.Time
	prevStick      map[string]bool // 左摇杆方向键状态（W/A/S/D）
	vigem          *vigemPad       // nil = 走键鼠映射
	vigemTried     bool
}

func NewInputInjector(h *Host) *InputInjector {
	return &InputInjector{h: h, pressedKeys: map[int]bool{}, keyMods: map[int]int{},
		mouseDown: map[string]bool{}, triggerDown: map[string]bool{}, prevStick: map[string]bool{}}
}

func (in *InputInjector) ensureViGEm() {
	if in.vigemTried {
		return
	}
	in.vigemTried = true
	if in.h.cfg.GamepadMode == "keyboard" {
		log.Printf("虚拟手柄：配置为键鼠映射模式")
		return
	}
	pad, err := openViGEm()
	if err != nil {
		log.Printf("虚拟手柄：ViGEm 不可用（%v），降级键鼠映射", err)
		return
	}
	in.vigem = pad
	log.Printf("虚拟手柄：ViGEm Xbox360 已创建")
}

// Handle 处理一条输入消息，格式按 A 路 Protocol.java：
// mouse_move_rel{dx,dy} / mouse_move_abs{x,y,width,height} /
// mouse_button{button:1左2中3右4侧5侧,down} / mouse_scroll{amount} /
// key{vk,down,modifiers:Shift1 Ctrl2 Alt4 Meta8} / text{text} /
// gamepad{buttons,lx,ly,rx,ry,lt,rt}
func (in *InputInjector) Handle(msg map[string]any) {
	in.mu.Lock()
	defer in.mu.Unlock()
	kind, _ := msg["type"].(string)
	if kind == "input" { // 兼容旧格式 {"type":"input","kind":...}
		kind, _ = msg["kind"].(string)
	}
	switch kind {
	case "mouse_move_rel":
		injectMouseMoveRel(int(numOr(msg, "dx", 0)), int(numOr(msg, "dy", 0)))
	case "mouse_move_abs":
		w := numOr(msg, "width", 0)
		hgt := numOr(msg, "height", 0)
		if w > 0 && hgt > 0 {
			// 手机坐标是串流帧坐标，桌面画面在帧内等比缩放+黑边填充：
			// 必须扣除黑边再映射，否则点击位置系统性偏移（越靠边越偏，
			// 表现为触屏点不准/时灵时不灵）。
			rx, ry := numOr(msg, "x", 0)/w, numOr(msg, "y", 0)/hgt
			p := in.h.stream.paramsSnapshot()
			padX, padY, cw, ch := contentRect(p)
			sx := rx * float64(p.Width)
			sy := ry * float64(p.Height)
			injectMouseMove(clamp01((sx-padX)/cw), clamp01((sy-padY)/ch))
		} else {
			injectMouseMove(clamp01(numOr(msg, "x", 0)),
				clamp01(numOr(msg, "y", 0)))
		}
	case "mouse_button":
		button := mouseButtonName(msg)
		down, _ := msg["down"].(bool)
		in.setButton(in.mouseDown, button, down)
	case "mouse_scroll", "mouse_wheel":
		amount := int(numOr(msg, "amount", numOr(msg, "delta", 0)))
		injectMouseWheel(amount)
	case "key":
		vk := int(numOr(msg, "vk", 0))
		down, _ := msg["down"].(bool)
		mods := int(numOr(msg, "modifiers", 0))
		if vk <= 0 {
			return
		}
		if down {
			// 手机端不单独发修饰键事件，按 modifiers 字段补按
			for _, m := range modifierOrder {
				bit, mvk := m.bit, m.vk
				if mods&bit != 0 && !in.pressedKeys[mvk] {
					in.pressedKeys[mvk] = true
					injectKey(mvk, true)
				}
			}
			if mods != 0 {
				// 修饰键先落地再按主键，Win+D/Win+Tab 等外壳快捷键才认
				time.Sleep(30 * time.Millisecond)
			}
			in.keyMods[vk] = mods
			in.pressedKeys[vk] = true
			injectKey(vk, true)
		} else {
			injectKey(vk, false)
			in.pressedKeys[vk] = false
			for i := len(modifierOrder) - 1; i >= 0; i-- {
				bit, mvk := modifierOrder[i].bit, modifierOrder[i].vk
				if in.keyMods[vk]&bit != 0 {
					in.pressedKeys[mvk] = false
					injectKey(mvk, false)
				}
			}
			delete(in.keyMods, vk)
		}
	case "text":
		text, _ := msg["text"].(string)
		for _, r := range text {
			injectUnicode(r)
		}
	case "gamepad":
		in.handleGamepad(msg)
	default:
		log.Printf("未知输入类型：%s", kind)
	}
}

// 修饰键必须用左侧具体键码（左Shift 0xA0/左Ctrl 0xA2/左Alt 0xA4）：
// 通用 VK_SHIFT/VK_CONTROL 注入后 Ctrl+Shift+Esc 等组合键不被外壳识别。
var modifierOrder = []struct{ bit, vk int }{{2, 0xA2}, {1, 0xA0}, {4, 0xA4}, {8, 0x5B}} // Ctrl->Shift->Alt->Win 顺序按下

func mouseButtonName(msg map[string]any) string {
	if name, ok := msg["button"].(string); ok {
		return name
	}
	switch int(numOr(msg, "button", 1)) {
	case 2:
		return "middle"
	case 3:
		return "right"
	case 4:
		return "x1"
	case 5:
		return "x2"
	default:
		return "left"
	}
}

func clamp01(v float64) float64 {
	if v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}

func (in *InputInjector) handleGamepad(msg map[string]any) {
	in.ensureViGEm()
	buttons := int(numOr(msg, "buttons", 0))
	lt := int(numOr(msg, "lt", 0))
	rt := int(numOr(msg, "rt", 0))
	lx := int(numOr(msg, "lx", 0))
	ly := int(numOr(msg, "ly", 0))
	rx := int(numOr(msg, "rx", 0))
	ry := int(numOr(msg, "ry", 0))
	if in.vigem != nil {
		if err := in.vigem.Update(buttons, lt, rt, lx, ly, rx, ry); err != nil {
			log.Printf("ViGEm 更新失败，降级键鼠映射：%v", err)
			in.vigem.Close()
			in.vigem = nil
		} else {
			return
		}
	}
	// 键鼠映射降级：按钮边沿 -> 按键；左摇杆 -> WASD；右摇杆 -> 鼠标；
	// RT -> 鼠标左键，LT -> 鼠标右键
	for bit, vk := range gamepadFallbackMap {
		was := in.prevButtons&bit != 0
		now := buttons&bit != 0
		if now != was {
			in.pressedKeys[vk] = now
			injectKey(vk, now)
		}
	}
	const dead = 12000
	stick := map[string]bool{
		"W": ly > dead, "S": ly < -dead, "A": lx < -dead, "D": lx > dead,
	}
	for key, now := range stick {
		if now != in.prevStick[key] {
			in.pressedKeys[int(key[0])] = now
			injectKey(int(key[0]), now)
		}
	}
	in.prevStick = stick
	in.stickX, in.stickY = 0, 0
	if abs(rx) > dead || abs(ry) > dead {
		in.stickX, in.stickY = rx/4000, -ry/4000
		in.stickExpiry = time.Now().Add(1500 * time.Millisecond)
		if in.stickTimer == nil {
			in.moveStickLocked()
		}
	}
	in.setButton(in.triggerDown, "left", rt > 128)
	in.setButton(in.triggerDown, "right", lt > 128)
	in.prevButtons = buttons
}

func (in *InputInjector) setButton(source map[string]bool, key string, down bool) {
	before := in.mouseDown[key] || in.triggerDown[key]
	source[key] = down
	if after := in.mouseDown[key] || in.triggerDown[key]; before != after {
		injectMouseButton(key, after)
	}
}

// A held analog stick describes velocity, not a single mouse displacement.
// The phone sends changes and a 1 s heartbeat. Stop if that heartbeat is lost.
func (in *InputInjector) moveStickLocked() {
	if (in.stickX == 0 && in.stickY == 0) || time.Now().After(in.stickExpiry) {
		in.stickTimer = nil
		return
	}
	injectMouseMoveRel(in.stickX, in.stickY)
	in.stickTimer = time.AfterFunc(16*time.Millisecond, func() {
		in.mu.Lock()
		defer in.mu.Unlock()
		in.moveStickLocked()
	})
}

func abs(v int) int {
	if v < 0 {
		return -v
	}
	return v
}

// ReleaseAll 断线/停流时释放所有按住的键鼠，防卡键。
func (in *InputInjector) ReleaseAll() {
	in.mu.Lock()
	defer in.mu.Unlock()
	for vk, down := range in.pressedKeys {
		if down {
			injectKey(vk, false)
		}
	}
	in.pressedKeys = map[int]bool{}
	in.keyMods = map[int]int{}
	in.stickX, in.stickY = 0, 0
	for key, down := range in.triggerDown {
		if down {
			in.mouseDown[key] = true
		}
	}
	in.triggerDown = map[string]bool{}
	for button, down := range in.mouseDown {
		if down {
			injectMouseButton(button, false)
		}
	}
	in.mouseDown = map[string]bool{}
	in.prevButtons = 0
	in.prevStick = map[string]bool{}
	if in.vigem != nil {
		_ = in.vigem.Update(0, 0, 0, 0, 0, 0, 0)
	}
}
