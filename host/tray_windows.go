//go:build windows

package main

// Windows 任务栏托盘常驻：纯 syscall 实现（无 cgo），配合 -H windowsgui
// 构建后双击无终端窗口。右键菜单直接显示连接码，并提供打开状态页、
// 开机自启开关与退出；双击图标打开状态页。-console 仅供开发调试。

import (
	"fmt"
	"log"
	"os"
	"runtime"
	"strings"
	"syscall"
	"unsafe"
)

var (
	shell32  = syscall.NewLazyDLL("shell32.dll")
	advapi32 = syscall.NewLazyDLL("advapi32.dll")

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
	procRegOpenKeyExW       = advapi32.NewProc("RegOpenKeyExW")
	procRegQueryValueExW    = advapi32.NewProc("RegQueryValueExW")
	procRegSetValueExW      = advapi32.NewProc("RegSetValueExW")
	procRegDeleteValueW     = advapi32.NewProc("RegDeleteValueW")
	procRegCloseKey         = advapi32.NewProc("RegCloseKey")
)

const (
	wmAppTray    = 0x8001 // WM_APP+1 托盘回调
	wmCommand    = 0x0111
	wmDestroy    = 0x0002
	wmLButtonUp  = 0x0202
	wmLButtonDbl = 0x0203
	wmRButtonUp  = 0x0205
	nimAdd       = 0x00000000
	nimDelete    = 0x00000002
	nifMessage   = 0x00000001
	nifIcon      = 0x00000002
	nifTip       = 0x00000004
	mfString     = 0x00000000
	mfChecked    = 0x00000008
	mfSeparator  = 0x00000800
	tpmRightBtn  = 0x0002
	idOpenStatus   = 1001
	idShowPIN      = 1002
	idAutoStart    = 1003
	idExit         = 1004
	idOpenShareDir = 1005

	hkeyCurrentUser = 0x80000001
	keyQueryValue   = 0x0001
	keySetValue     = 0x0002
	regSZ           = 1
	autoStartName   = "MiracleStreamHost"
	autoStartSubKey = `Software\Microsoft\Windows\CurrentVersion\Run`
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

func openShareDir() {
	if trayHost == nil {
		return
	}
	dir := trayHost.cfg.ShareDir
	_ = os.MkdirAll(dir, 0o755)
	procShellExecuteW.Call(0, uintptr(unsafe.Pointer(utf16Ptr("open"))),
		uintptr(unsafe.Pointer(utf16Ptr(dir))), 0, 0, 1)
}

func showPINBox() {
	if trayHost == nil {
		return
	}
	pin, expiry := trayHost.currentPIN()
	text := fmt.Sprintf("本机 IP：%s\n连接码：%s（有效期至 %s）\n\n在手机端奇迹串流里点这台计算机，输入连接码即可（配对一次后免输）。",
		strings.Join(localIPv4s(), " / "), pin, expiry.Format("15:04"))
	procMessageBoxW.Call(0, uintptr(unsafe.Pointer(utf16Ptr(text))),
		uintptr(unsafe.Pointer(utf16Ptr("奇迹串流 · 连接码"))), 0x40) // MB_ICONINFORMATION
}

// autoStartCommand 是写入当前用户 Run 注册表项的启动命令。
// 只写 exe 的带引号绝对路径；程序本身为 windowsgui，开机启动也不会弹终端。
func autoStartCommand() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	return `"` + exe + `"`, nil
}

func openAutoStartKey(access uintptr) (uintptr, error) {
	var key uintptr
	r, _, _ := procRegOpenKeyExW.Call(hkeyCurrentUser,
		uintptr(unsafe.Pointer(utf16Ptr(autoStartSubKey))), 0, access,
		uintptr(unsafe.Pointer(&key)))
	if r != 0 {
		return 0, fmt.Errorf("打开开机自启注册表项失败（错误码 %d）", r)
	}
	return key, nil
}

// autoStartEnabled 只认指向当前 exe 的自启项。exe 换目录后旧路径
// 不再显示为已开启，用户点一次即可更新为新版路径。
func autoStartEnabled() bool {
	want, err := autoStartCommand()
	if err != nil {
		return false
	}
	key, err := openAutoStartKey(keyQueryValue)
	if err != nil {
		return false
	}
	defer procRegCloseKey.Call(key)
	var valueType uint32
	var size uint32
	r, _, _ := procRegQueryValueExW.Call(key,
		uintptr(unsafe.Pointer(utf16Ptr(autoStartName))), 0,
		uintptr(unsafe.Pointer(&valueType)), 0,
		uintptr(unsafe.Pointer(&size)))
	if r != 0 || size == 0 || size > 32768 {
		return false
	}
	buf := make([]uint16, (size+1)/2)
	r, _, _ = procRegQueryValueExW.Call(key,
		uintptr(unsafe.Pointer(utf16Ptr(autoStartName))), 0,
		uintptr(unsafe.Pointer(&valueType)),
		uintptr(unsafe.Pointer(&buf[0])),
		uintptr(unsafe.Pointer(&size)))
	if r != 0 {
		return false
	}
	got := syscall.UTF16ToString(buf)
	return strings.EqualFold(strings.TrimSpace(got), want)
}

func setAutoStart(enabled bool) error {
	key, err := openAutoStartKey(keyQueryValue | keySetValue)
	if err != nil {
		return err
	}
	defer procRegCloseKey.Call(key)
	if !enabled {
		r, _, _ := procRegDeleteValueW.Call(key,
			uintptr(unsafe.Pointer(utf16Ptr(autoStartName))))
		if r != 0 && r != 2 { // 2=值不存在，视为已关闭
			return fmt.Errorf("关闭开机自启失败（错误码 %d）", r)
		}
		return nil
	}
	command, err := autoStartCommand()
	if err != nil {
		return err
	}
	units, err := syscall.UTF16FromString(command)
	if err != nil {
		return err
	}
	r, _, _ := procRegSetValueExW.Call(key,
		uintptr(unsafe.Pointer(utf16Ptr(autoStartName))), 0, regSZ,
		uintptr(unsafe.Pointer(&units[0])), uintptr(len(units)*2))
	if r != 0 {
		return fmt.Errorf("开启开机自启失败（错误码 %d）", r)
	}
	return nil
}

func toggleAutoStart() {
	enabled := !autoStartEnabled()
	if err := setAutoStart(enabled); err != nil {
		log.Printf("%v", err)
		procMessageBoxW.Call(0, uintptr(unsafe.Pointer(utf16Ptr(err.Error()))),
			uintptr(unsafe.Pointer(utf16Ptr("奇迹串流 · 开机自启"))), 0x10)
		return
	}
	if enabled {
		log.Printf("已开启开机自启（托盘常驻，无终端窗口）")
	} else {
		log.Printf("已关闭开机自启")
	}
}

func showTrayMenu(hwnd uintptr) {
	menu, _, _ := procCreatePopupMenu.Call()
	if menu == 0 {
		return
	}
	defer procDestroyMenu.Call(menu)
	pin, expiry := "", ""
	if trayHost != nil {
		code, until := trayHost.currentPIN()
		pin, expiry = code, until.Format("15:04")
	}
	procAppendMenuW.Call(menu, mfString, idOpenStatus, uintptr(unsafe.Pointer(utf16Ptr("打开状态页"))))
	procAppendMenuW.Call(menu, mfString, idOpenShareDir, uintptr(unsafe.Pointer(utf16Ptr("打开文件互传共享目录"))))
	procAppendMenuW.Call(menu, mfString, idShowPIN,
		uintptr(unsafe.Pointer(utf16Ptr(fmt.Sprintf("连接码：%s（有效期至 %s）", pin, expiry)))))
	autoStartFlags := uintptr(mfString)
	if autoStartEnabled() {
		autoStartFlags |= mfChecked
	}
	procAppendMenuW.Call(menu, autoStartFlags, idAutoStart, uintptr(unsafe.Pointer(utf16Ptr("开机自启"))))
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
		case wmLButtonUp, wmRButtonUp:
			showTrayMenu(hwnd)
		}
		return 0
	case wmCommand:
		switch wParam & 0xFFFF {
		case idOpenStatus:
			openStatusPage()
		case idOpenShareDir:
			openShareDir()
		case idShowPIN:
			showPINBox()
		case idAutoStart:
			toggleAutoStart()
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

// rsrc assigns the DPI manifest ID 1 and the first icon group ID 2.
func applicationIcon() uintptr {
	module, _, _ := procGetModuleHandleW.Call(0)
	icon, _, _ := procLoadIconW.Call(module, 2)
	if icon == 0 {
		icon, _, _ = procLoadIconW.Call(0, 32512)
	}
	return icon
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
	put32(0, 976)                        // cbSize
	putPtr(8, hwnd)                      // hWnd
	put32(16, 1)                         // uID
	put32(20, nifMessage|nifIcon|nifTip) // uFlags
	put32(24, wmAppTray)                 // uCallbackMessage
	icon := applicationIcon()
	putPtr(32, icon) // hIcon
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
	runtime.LockOSThread()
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
	putPtr(32, applicationIcon())
	putPtr(72, applicationIcon())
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
	log.Printf("托盘常驻已启动（右键菜单：状态页/连接码/开机自启/退出）")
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
