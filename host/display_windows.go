//go:build windows

package main

// Windows 防窥息屏：广播 WM_SYSCOMMAND / SC_MONITORPOWER 关/开显示器。
// 只关显示器，桌面捕获与串流不受影响；电脑上动鼠标/键盘会唤醒（系统行为）。
// syscall 实现，无 cgo。user32 在 input_windows.go 定义。

var procSendMessageW = user32.NewProc("SendMessageW")

const (
	hwndBroadcast   = 0xFFFF // HWND_BROADCAST
	wmSysCommand    = 0x0112 // WM_SYSCOMMAND
	scMonitorPower  = 0xF170 // SC_MONITORPOWER
	monitorPowerOff = 2      // lParam: 2=关显示器
	monitorPowerOn  = -1     // lParam: -1=开显示器
)

// setDisplayPower 广播显示器电源命令。广播消息没有可靠回执，
// 发出即视为已下达（部分显示器唤醒还需一次鼠标/键盘活动，属系统行为）。
func setDisplayPower(on bool) error {
	lParam := uintptr(monitorPowerOff)
	if on {
		lParam = uintptr(^uint(0)) // -1 的全位模式
	}
	procSendMessageW.Call(hwndBroadcast, wmSysCommand, scMonitorPower, lParam)
	return nil
}

