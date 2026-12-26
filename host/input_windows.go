//go:build windows

package main

// Windows 键鼠注入：user32 SendInput（syscall，无 cgo）。
// ViGEm：动态加载 ViGEmClient.dll（用户装 ViGEmBus 驱动后把 DLL 放 exe 同目录）。

import (
	"fmt"
	"math"
	"path/filepath"
	"syscall"
	"unsafe"
)

var (
	user32               = syscall.NewLazyDLL("user32.dll")
	procSendInput        = user32.NewProc("SendInput")
	procMapVirtualKey    = user32.NewProc("MapVirtualKeyW")
	procGetSystemMetrics = user32.NewProc("GetSystemMetrics")
)

const (
	inputMouse    = 0
	inputKeyboard = 1

	mouseMoveFlag     = 0x0001
	mouseAbsoluteFlag = 0x8000 // MOUSEEVENTF_ABSOLUTE
	mouseLeftDown   = 0x0002
	mouseLeftUp     = 0x0004
	mouseRightDown  = 0x0008
	mouseRightUp    = 0x0010
	mouseMiddleDown = 0x0020
	mouseMiddleUp   = 0x0040
	mouseWheelFlag  = 0x0800
	mouseXDown      = 0x0080
	mouseXUp        = 0x0100

	keyUpFlag    = 0x0002
	keyUnicodeFl = 0x0004
	keyExtended  = 0x0001 // KEYEVENTF_EXTENDEDKEY
)

// INPUT 结构体：amd64 上 sizeof=40。union 用 32 字节填充，手动填字段。
type winInput struct {
	typ   uint32
	_     uint32
	union [32]byte
}

func sendInput(in *winInput) {
	procSendInput.Call(1, uintptr(unsafe.Pointer(in)),
		unsafe.Sizeof(*in))
}

func mouseInput(dx, dy int32, mouseData, flags uint32) {
	var in winInput
	in.typ = inputMouse
	*(*int32)(unsafe.Pointer(&in.union[0])) = dx
	*(*int32)(unsafe.Pointer(&in.union[4])) = dy
	*(*uint32)(unsafe.Pointer(&in.union[8])) = mouseData
	*(*uint32)(unsafe.Pointer(&in.union[12])) = flags
	sendInput(&in)
}

// Use physical pixels in the captured primary monitor. SendInput with
// VIRTUALDESK would stretch the primary image over all attached monitors.
var procSetCursorPos = user32.NewProc("SetCursorPos")

func setCursorPixel(x, y int) { procSetCursorPos.Call(uintptr(x), uintptr(y)) }

// injectMouseMove 移动电脑真实光标：SendInput 绝对坐标注入（系统级真实鼠标
// 事件，应用/游戏都认），坐标按主屏归一化到 0..65535；不用 SetCursorPos
// 单独挪位置（部分程序不认、且不产生鼠标移动事件）。
func injectMouseMove(x01, y01 float64) {
	mouseInput(int32(math.Round(clamp01(x01)*65535)),
		int32(math.Round(clamp01(y01)*65535)), 0,
		mouseMoveFlag|mouseAbsoluteFlag)
}

// desktopSize 主显示器像素尺寸（捕获 output_idx=0 即主屏）。
func desktopSize() (int, int) {
	w, _, _ := procGetSystemMetrics.Call(0) // SM_CXSCREEN
	h, _, _ := procGetSystemMetrics.Call(1) // SM_CYSCREEN
	return int(w), int(h)
}

type winPoint struct{ x, y int32 }

// cursorPos01 当前光标在主屏的分数坐标。
func cursorPos01() (float64, float64, bool) {
	var pt winPoint
	r, _, _ := procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	dw, dh := desktopSize()
	if r == 0 || dw <= 0 || dh <= 0 {
		return 0, 0, false
	}
	return clamp01(float64(pt.x) / float64(max(1, dw-1))), clamp01(float64(pt.y) / float64(max(1, dh-1))), true
}

// injectMouseMoveRel 相对移动改走绝对定位：读当前光标位置加位移再定位，
// 绕过 Windows 指针加速——位移与手机预期严格一致，虚拟光标不漂移、
// 滑动距离可预测（原相对注入受系统加速曲线影响，时快时慢）。
func injectMouseMoveRel(dx, dy int) {
	var pt winPoint
	r, _, _ := procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	dw, dh := desktopSize()
	if r == 0 || dw <= 0 || dh <= 0 {
		mouseInput(int32(dx), int32(dy), 0, mouseMoveFlag)
		return
	}
	nx := min(max(int(pt.x)+dx, 0), dw-1)
	ny := min(max(int(pt.y)+dy, 0), dh-1)
	injectMouseMove(float64(nx)/float64(max(1, dw-1)),
		float64(ny)/float64(max(1, dh-1)))
}

func injectMouseButton(button string, down bool) {
	if button == "x1" || button == "x2" {
		data := uint32(1)
		if button == "x2" {
			data = 2
		}
		flag := uint32(mouseXUp)
		if down {
			flag = mouseXDown
		}
		mouseInput(0, 0, data, flag)
		return
	}
	var flag uint32
	switch button {
	case "left":
		flag = mouseLeftUp
		if down {
			flag = mouseLeftDown
		}
	case "right":
		flag = mouseRightUp
		if down {
			flag = mouseRightDown
		}
	case "middle":
		flag = mouseMiddleUp
		if down {
			flag = mouseMiddleDown
		}
	default:
		return
	}
	mouseInput(0, 0, 0, flag)
}

func injectMouseWheel(delta int) {
	mouseInput(0, 0, uint32(int32(delta)), mouseWheelFlag)
}

func keyInput(vk, scan uint16, flags uint32) {
	var in winInput
	in.typ = inputKeyboard
	*(*uint16)(unsafe.Pointer(&in.union[0])) = vk
	*(*uint16)(unsafe.Pointer(&in.union[2])) = scan
	*(*uint32)(unsafe.Pointer(&in.union[4])) = flags
	sendInput(&in)
}

// isExtendedVK 扩展键（Win/方向键/Home 区/右 Ctrl/右 Alt 等）：
// 不带 KEYEVENTF_EXTENDEDKEY 时 Windows 外壳会忽略 Win+D、Win+Tab 等组合键。
func isExtendedVK(vk int) bool {
	switch vk {
	case 0x5B, 0x5C, 0x5D, // Win 左/右/Menu
		0xA3, 0xA5, // 右 Ctrl/右 Alt
		0x21, 0x22, 0x23, 0x24, // PgUp/PgDn/End/Home
		0x25, 0x26, 0x27, 0x28, // 方向键
		0x2D, 0x2E, // Insert/Delete
		0x6F, 0x90, 0x9D: // 小键盘除号/NumLock/Pause
		return true
	}
	return false
}

func injectKey(vk int, down bool) {
	var flags uint32
	if !down {
		flags = keyUpFlag
	}
	if isExtendedVK(vk) {
		flags |= keyExtended
	}
	// 带真实扫描码：只给 VK、扫描码为 0 时部分外壳快捷键不认
	scan, _, _ := procMapVirtualKey.Call(uintptr(vk), 0) // MAPVK_VK_TO_VSC
	keyInput(uint16(vk), uint16(scan), flags)
}

func injectUnicode(r rune) {
	// 超出 BMP 的字符按代理对发送
	if r > 0xFFFF {
		r -= 0x10000
		hi := 0xD800 + (r >> 10)
		lo := 0xDC00 + (r & 0x3FF)
		keyInput(0, uint16(hi), keyUnicodeFl)
		keyInput(0, uint16(hi), keyUnicodeFl|keyUpFlag)
		keyInput(0, uint16(lo), keyUnicodeFl)
		keyInput(0, uint16(lo), keyUnicodeFl|keyUpFlag)
		return
	}
	keyInput(0, uint16(r), keyUnicodeFl)
	keyInput(0, uint16(r), keyUnicodeFl|keyUpFlag)
}

// ---- ViGEm 可选虚拟手柄 ----

type vigemPad struct {
	dll        *syscall.LazyDLL
	client     uintptr
	target     uintptr
	update     *syscall.LazyProc
	remove     *syscall.LazyProc
	free       *syscall.LazyProc
	disconnect *syscall.LazyProc
}

type xusbReport struct {
	buttons      uint16
	leftTrigger  byte
	rightTrigger byte
	thumbLX      int16
	thumbLY      int16
	thumbRX      int16
	thumbRY      int16
}

func openViGEm() (*vigemPad, error) {
	dll := syscall.NewLazyDLL(filepath.Join(exeDir(), "ViGEmClient.dll"))
	if err := dll.Load(); err != nil {
		// 再试系统 PATH
		dll = syscall.NewLazyDLL("ViGEmClient.dll")
		if err := dll.Load(); err != nil {
			return nil, fmt.Errorf("未找到 ViGEmClient.dll（装 ViGEmBus 驱动后把 DLL 放主机同目录）")
		}
	}
	alloc := dll.NewProc("vigem_alloc")
	connect := dll.NewProc("vigem_connect")
	targetAlloc := dll.NewProc("vigem_target_x360_alloc")
	targetAdd := dll.NewProc("vigem_target_add")
	client, _, _ := alloc.Call()
	if client == 0 {
		return nil, fmt.Errorf("vigem_alloc 失败")
	}
	if ret, _, _ := connect.Call(client); ret != 0 {
		dll.NewProc("vigem_free").Call(client)
		return nil, fmt.Errorf("vigem_connect 失败（ViGEmBus 驱动未安装？）错误码 %d", ret)
	}
	target, _, _ := targetAlloc.Call()
	if target == 0 {
		return nil, fmt.Errorf("vigem_target_x360_alloc 失败")
	}
	if ret, _, _ := targetAdd.Call(client, target); ret != 0 {
		return nil, fmt.Errorf("vigem_target_add 失败，错误码 %d", ret)
	}
	return &vigemPad{dll: dll, client: client, target: target,
		update:     dll.NewProc("vigem_target_x360_update"),
		remove:     dll.NewProc("vigem_target_remove"),
		free:       dll.NewProc("vigem_target_free"),
		disconnect: dll.NewProc("vigem_disconnect"),
	}, nil
}

func (p *vigemPad) Update(buttons, lt, rt, lx, ly, rx, ry int) error {
	report := xusbReport{
		buttons:      uint16(buttons),
		leftTrigger:  byte(clampInt(lt, 0, 255)),
		rightTrigger: byte(clampInt(rt, 0, 255)),
		thumbLX:      int16(clampInt(lx, -32768, 32767)),
		thumbLY:      int16(clampInt(ly, -32768, 32767)),
		thumbRX:      int16(clampInt(rx, -32768, 32767)),
		thumbRY:      int16(clampInt(ry, -32768, 32767)),
	}
	// XUSB_REPORT 12 字节按值传递，x64 ABI 下等价于传指针
	ret, _, _ := p.update.Call(p.client, p.target,
		uintptr(unsafe.Pointer(&report)))
	if ret != 0 {
		return fmt.Errorf("vigem_target_x360_update 错误码 %d", ret)
	}
	return nil
}

func (p *vigemPad) Close() {
	if p.remove != nil {
		p.remove.Call(p.client, p.target)
	}
	if p.free != nil {
		p.free.Call(p.target)
	}
	if p.disconnect != nil {
		p.disconnect.Call(p.client)
	}
}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}
