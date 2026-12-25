//go:build windows

package main

// Windows 前台窗口上报：GetForegroundWindow + 进程名 + 窗口标题，
// 供手机端按游戏自动切换手柄布局。syscall 实现，无 cgo。

import (
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"
)

var (
	procGetForegroundWindow        = user32.NewProc("GetForegroundWindow")
	procGetWindowThreadProcessId   = user32.NewProc("GetWindowThreadProcessId")
	procGetWindowTextW             = user32.NewProc("GetWindowTextW")
	kernel32                       = syscall.NewLazyDLL("kernel32.dll")
	procOpenProcess                = kernel32.NewProc("OpenProcess")
	procQueryFullProcessImageNameW = kernel32.NewProc("QueryFullProcessImageNameW")
	procCloseHandle                = kernel32.NewProc("CloseHandle")
)

const processQueryLimitedInformation = 0x1000

// foregroundWindow 返回前台进程 exe 名（如 "eldenring.exe"）与窗口标题；
// 拿不到返回空字符串。
func foregroundWindow() (process string, title string) {
	hwnd, _, _ := procGetForegroundWindow.Call()
	if hwnd == 0 {
		return "", ""
	}
	var pid uint32
	procGetWindowThreadProcessId.Call(hwnd, uintptr(unsafe.Pointer(&pid)))
	if pid != 0 {
		handle, _, _ := procOpenProcess.Call(
			processQueryLimitedInformation, 0, uintptr(pid))
		if handle != 0 {
			buf := make([]uint16, 1024)
			size := uint32(len(buf))
			r, _, _ := procQueryFullProcessImageNameW.Call(handle, 0,
				uintptr(unsafe.Pointer(&buf[0])),
				uintptr(unsafe.Pointer(&size)))
			if r != 0 && size > 0 {
				process = filepath.Base(syscall.UTF16ToString(buf[:size]))
			}
			procCloseHandle.Call(handle)
		}
	}
	tbuf := make([]uint16, 512)
	n, _, _ := procGetWindowTextW.Call(hwnd,
		uintptr(unsafe.Pointer(&tbuf[0])), uintptr(len(tbuf)))
	if n > 0 {
		title = strings.TrimSpace(syscall.UTF16ToString(tbuf[:n]))
	}
	return process, title
}
