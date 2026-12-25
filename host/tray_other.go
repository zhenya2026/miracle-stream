//go:build !windows

package main

import "log"

// 非 Windows 无托盘：阻塞常驻（Ctrl+C 退出），控制台照常显示。
func showConsole() {}

func fatalNotify(msg string) { log.Printf("启动失败：%s", msg) }

func runTray(h *Host) { select {} }
