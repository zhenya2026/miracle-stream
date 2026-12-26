//go:build windows

package main

// Windows 定时器精度：默认系统时钟粒度 15.6ms，会导致 time.Sleep(2ms)
// 实际睡满 15.6ms 拖爆串流发包延迟。启动时调用 timeBeginPeriod(1)
// 提到 1ms，退出时恢复。

var (
	procTimeBeginPeriod              = winmm.NewProc("timeBeginPeriod")
	procTimeEndPeriod                = winmm.NewProc("timeEndPeriod")
	procSetProcessDpiAwarenessCtx    = user32.NewProc("SetProcessDpiAwarenessContext")
	procSetProcessDPIAware           = user32.NewProc("SetProcessDPIAware")
)

func initHighResTimer() func() {
	// 开启 Per-Monitor DPI Awareness v2 (-4)，确保 GetSystemMetrics/GetCursorPos/GetCursorInfo
	// 返回物理像素坐标，与 DXGI Desktop Duplication 1:1 对齐（彻底解决 125%/150% 缩放下鼠标偏位）。
	if procSetProcessDpiAwarenessCtx.Find() == nil {
		// DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = (DPI_AWARENESS_CONTEXT)-4
		r, _, _ := procSetProcessDpiAwarenessCtx.Call(^uintptr(3))
		if r == 0 && procSetProcessDPIAware.Find() == nil {
			procSetProcessDPIAware.Call()
		}
	} else if procSetProcessDPIAware.Find() == nil {
		procSetProcessDPIAware.Call()
	}

	procTimeBeginPeriod.Call(1)
	return func() {
		procTimeEndPeriod.Call(1)
	}
}
