//go:build !windows

package main

// 非 Windows 前台窗口桩：正式目标 Windows，其余系统不上报（手机端用默认布局）。
func foregroundWindow() (process string, title string) {
	return "", ""
}
