//go:build !windows

package main

import "fmt"

func setDisplayPower(on bool) error {
	return fmt.Errorf("防窥息屏只支持 Windows 电脑端，当前系统不支持")
}

func listDesktopResolutions() []map[string]any { return nil }
func setDesktopResolution(w, h int) error      { return fmt.Errorf("当前平台不支持切换桌面分辨率") }
func restoreDesktopResolution()                {}
