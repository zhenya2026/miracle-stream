//go:build !windows

package main

import (
	"context"
	"os/exec"
)

// 非 Windows 无控制台窗口问题，保持普通子进程行为。
func hiddenCommand(name string, args ...string) *exec.Cmd {
	return exec.Command(name, args...)
}

func hiddenCommandContext(ctx context.Context, name string, args ...string) *exec.Cmd {
	return exec.CommandContext(ctx, name, args...)
}
