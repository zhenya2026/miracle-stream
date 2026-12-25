//go:build windows

package main

import (
	"context"
	"os/exec"
	"syscall"
)

// Windows 子进程统一隐藏控制台窗口。主机本身以 windowsgui 构建，
// 但 ffmpeg、PowerShell、netstat、tasklist、taskkill 等控制台程序
// 若直接启动，仍可能在桌面闪出黑窗口；CREATE_NO_WINDOW + HideWindow
// 双保险，确保双击、单实例清理、推流和剪贴板操作全程无终端窗口。
const createNoWindow = 0x08000000

func hideCommandWindow(cmd *exec.Cmd) *exec.Cmd {
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: createNoWindow,
	}
	return cmd
}

func hiddenCommand(name string, args ...string) *exec.Cmd {
	return hideCommandWindow(exec.Command(name, args...))
}

func hiddenCommandContext(ctx context.Context, name string, args ...string) *exec.Cmd {
	return hideCommandWindow(exec.CommandContext(ctx, name, args...))
}
