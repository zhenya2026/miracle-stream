//go:build !windows

package main

import "fmt"

// 非 Windows 防窥息屏桩：正式目标 Windows，其余系统明确报错、不假装成功。
func setDisplayPower(on bool) error {
	return fmt.Errorf("防窥息屏只支持 Windows 电脑端，当前系统不支持")
}
