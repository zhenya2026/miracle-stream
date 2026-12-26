//go:build !windows

package main

import "fmt"

func openWaveMicSink(device string, sampleRate, channels int) (micSink, string, error) {
	return nil, "", fmt.Errorf("手机麦克风落点只支持 Windows（当前系统无虚拟声卡写入）")
}
