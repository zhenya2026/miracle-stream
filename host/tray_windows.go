//go:build windows

package main

// Windows 任务栏托盘常驻：纯 syscall 实现（无 cgo），配合 -H windowsgui
// 构建后双击无终端窗口。右键菜单：打开状态页 / 查看配对码 / 退出；
// 双击图标打开状态页。-console 参数可临时调出控制台看日志。

import (
	"fmt"
	"log"
	"os"
	"strings"
	"syscall"
	"unsafe"
)

var (
	shell32 = syscall.NewLazyDLL("shell32.dll")

	procRegisterClassExW    = user32.NewProc("RegisterClassExW")
	procCreateWindowExW     = user32.NewProc("CreateWindowExW")
	procDefWindowProcW      = user32.NewProc("DefWindowProcW")
	procGetMessageW         = user32.NewProc("GetMessageW")
	procTranslateMessage    = user32.NewProc("TranslateMessage")
	procDispatchMessageW    = user32.NewProc("DispatchMessageW")
	procLoadIconW           = user32.NewProc("LoadIconW")
	procCreatePopupMenu     = user32.NewProc("CreatePopupMenu")
	procAppendMenuW         = user32.NewProc("AppendMenuW")
	procTrackPopupMenu      = user32.NewProc("TrackPopupMenu")
	procDestroyMenu         = user32.NewProc("DestroyMenu")
	procGetCursorPos        = user32.NewProc("GetCursorPos")
	procSetForegroundWindow = user32.NewProc("SetForegroundWindow")
	procPostMessageW        = user32.NewProc("PostMessageW")
	procMessageBoxW         = user32.NewProc("MessageBoxW")
	procShellNotifyIconW    = shell32.NewProc("Shell_NotifyIconW")
	procShellExecuteW       = shell32.NewProc("ShellExecuteW")
	procGetModuleHandleW    = kernel32.NewProc("GetModuleHandleW")
	procAllocConsole        = kernel32.NewProc("AllocConsole")
)

const (
	wmAppTray    = 0x8001 // WM_APP+1 托盘回调
	wmCommand    = 0x0111
	wmDestroy    = 0x0002
	wmLButtonDbl = 0x0203
	wmRButtonUp  = 0x0205
	nimAdd       = 0x00000000
	nimDelete    = 0x00000002
	nifMessage   = 0x00000001
	nifIcon      = 0x00000002
	nifTip       = 0x00000004
	mfString     = 0x00000000
	mfSeparator  = 0x00000800
	tpmRightBtn  = 0x0002
	idOpenStatus = 1001
	idShowPIN    = 1002
	idExit       = 1003
)

var trayHost *Host
var trayHWND uintptr

func utf16Ptr(s string) *uint16 {
	p, _ := syscall.UTF16PtrFromString(s)
	return p
}

// showConsole：-console 时分配控制台窗口（默认 windowsgui 无窗口）。
func showConsole() {
	procAllocConsole.Call()
	if f, err := os.OpenFile("CONOUT$", os.O_WRONLY, 0); err == nil {
		os.Stdout = f
		os.Stderr = f
	}
}

// fatalNotify：无控制台时用消息框提示启动失败原因，避免静默退出。
func fatalNotify(msg string) {
	procMessageBoxW.Call(0, uintptr(unsafe.Pointer(utf16Ptr(msg+"\n\n详细日志见同目录 miracle-host.log"))),
		uintptr(unsafe.Pointer(utf16Ptr("奇迹串流主机启动失败"))), 0x10) // MB_ICONERROR
}

func openStatusPage() {
	if trayHost == nil {
		return
	}
	url := fmt.Sprintf("http://127.0.0.1:%d/", trayHost.cfg.WebPort)
	procShellExecuteW.Call(0, uintptr(unsafe.Pointer(utf16Ptr("open"))),
		uintptr(unsafe.Pointer(utf16Ptr(url))), 0, 0, 1) // SW_SHOWNORMAL
}

func showPINBox() {
	if trayHost == nil {
		return
	}
	pin, expiry := trayHost.currentPIN()
	text := fmt.Sprintf("本机 IP：%s\n配对码：%s（有效期至 %s）\n\n在手机端奇迹串流里点这台计算机，输入配对码即可（配对一次后免输）。",
		strings.Join(localIPv4s(), " / "), pin, expiry.Format("15:04"))
	procMessageBoxW.Call(0, uintptr(unsafe.Pointer(utf16Ptr(text))),
		uintptr(unsafe.Pointer(utf16Ptr("奇迹串流 · 配对码"))), 0x40) // MB_ICONINFORMATION
}

func showTrayMenu(hwnd uintptr) {
	menu, _, _ := procCreatePopupMenu.Call()
	if menu == 0 {
		return
	}
	defer procDestroyMenu.Call(menu)
	procAppendMenuW.Call(menu, mfString, idOpenStatus, uintptr(unsafe.Pointer(utf16Ptr("打开状态页"))))
	procAppendMenuW.Call(menu, mfString, idShowPIN, uintptr(unsafe.Pointer(utf16Ptr("查看配对码"))))
	procAppendMenuW.Call(menu, mfSeparator, 0, 0)
	procAppendMenuW.Call(menu, mfString, idExit, uintptr(unsafe.Pointer(utf16Ptr("退出"))))
	var pt struct{ X, Y int32 }
	procGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	procSetForegroundWindow.Call(hwnd)
	procTrackPopupMenu.Call(menu, tpmRightBtn, uintptr(pt.X), uintptr(pt.Y), 0, hwnd, 0)
	procPostMessageW.Call(hwnd, 0, 0, 0) // WM_NULL，菜单正常消失
}

func trayWndProc(hwnd, msg, wParam, lParam uintptr) uintptr {
	switch msg {
	case wmAppTray:
		switch lParam {
		case wmLButtonDbl:
			openStatusPage()
		case wmRButtonUp:
			showTrayMenu(hwnd)
		}
		return 0
	case wmCommand:
		switch wParam & 0xFFFF {
		case idOpenStatus:
			openStatusPage()
		case idShowPIN:
			showPINBox()
		case idExit:
			removeTrayIcon()
			log.Printf("用户从托盘菜单退出")
			os.Exit(0)
		}
		return 0
	case wmDestroy:
		removeTrayIcon()
		os.Exit(0)
	}
	r, _, _ := procDefWindowProcW.Call(hwnd, msg, wParam, lParam)
	return r
}

// notifyIconData 按 NOTIFYICONDATAW 布局手工填充（amd64 偏移）。
func notifyIconData(hwnd uintptr, tip string) []byte {
	buf := make([]byte, 976)
	put32 := func(off int, v uint32) {
		buf[off] = byte(v)
		buf[off+1] = byte(v >> 8)
		buf[off+2] = byte(v >> 16)
		buf[off+3] = byte(v >> 24)
	}
	putPtr := func(off int, v uintptr) {
		for i := 0; i < 8; i++ {
			buf[off+i] = byte(v >> (8 * i))
		}
	}
	put32(0, 976)                              // cbSize
	putPtr(8, hwnd)                            // hWnd
	put32(16, 1)                               // uID
	put32(20, nifMessage|nifIcon|nifTip)       // uFlags
	put32(24, wmAppTray)                       // uCallbackMessage
	icon, _, _ := procLoadIconW.Call(0, 32512) // IDI_APPLICATION
	putPtr(32, icon)                           // hIcon
	// szTip 偏移 40，128 个 wchar
	units := syscall.StringToUTF16(tip)
	for i, u := range units {
		if i >= 127 {
			break
		}
		buf[40+i*2] = byte(u)
		buf[41+i*2] = byte(u >> 8)
	}
	return buf
}

func removeTrayIcon() {
	if trayHWND == 0 {
		return
	}
	data := notifyIconData(trayHWND, "")
	procShellNotifyIconW.Call(nimDelete, uintptr(unsafe.Pointer(&data[0])))
	trayHWND = 0
}

// runTray 创建隐藏窗口+托盘图标并跑消息循环（阻塞主线程）。
// 托盘创建失败时退化为阻塞常驻，主机功能不受影响。
func runTray(h *Host) {
	trayHost = h
	hInstance, _, _ := procGetModuleHandleW.Call(0)
	className := utf16Ptr("MiracleStreamTray")
	// WNDCLASSEXW（80 字节）：cbSize, style, lpfnWndProc, cbClsExtra,
	// cbWndExtra, hInstance, hIcon, hCursor, hbrBackground, lpszMenuName,
	// lpszClassName, hIconSm
	var wc [80]byte
	put32 := func(off int, v uint32) {
		wc[off] = byte(v)
		wc[off+1] = byte(v >> 8)
		wc[off+2] = byte(v >> 16)
		wc[off+3] = byte(v >> 24)
	}
	putPtr := func(off int, v uintptr) {
		for i := 0; i < 8; i++ {
			wc[off+i] = byte(v >> (8 * i))
		}
	}
	put32(0, 80)
	putPtr(8, syscall.NewCallback(trayWndProc))
	putPtr(24, hInstance)
	putPtr(64, uintptr(unsafe.Pointer(className)))
	if r, _, err := procRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc[0]))); r == 0 {
		log.Printf("托盘窗口类注册失败（%v），退化为无托盘常驻", err)
		select {}
	}
	hwnd, _, err := procCreateWindowExW.Call(0, uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(utf16Ptr("奇迹串流主机"))), 0,
		0, 0, 0, 0, 0, 0, hInstance, 0)
	if hwnd == 0 {
		log.Printf("托盘窗口创建失败（%v），退化为无托盘常驻", err)
		select {}
	}
	trayHWND = hwnd
	data := notifyIconData(hwnd, "奇迹串流主机（右键菜单，双击打开状态页）")
	if r, _, _ := procShellNotifyIconW.Call(nimAdd, uintptr(unsafe.Pointer(&data[0]))); r == 0 {
		log.Printf("托盘图标添加失败，退化为无托盘常驻")
		select {}
	}
	log.Printf("托盘常驻已启动（右键菜单：状态页/配对码/退出）")
	var msg [48]byte
	for {
		r, _, _ := procGetMessageW.Call(uintptr(unsafe.Pointer(&msg[0])), 0, 0, 0)
		if int32(r) <= 0 {
			break
		}
		procTranslateMessage.Call(uintptr(unsafe.Pointer(&msg[0])))
		procDispatchMessageW.Call(uintptr(unsafe.Pointer(&msg[0])))
	}
	select {}
}
