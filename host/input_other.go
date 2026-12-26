//go:build !windows

package main

// 非 Windows 输入桩：只记日志（正式目标 Windows；Linux 上用于协议自测）。

import (
	"fmt"
	"log"
)

type vigemPad struct{}

func openViGEm() (*vigemPad, error) {
	return nil, fmt.Errorf("ViGEm 仅 Windows 可用")
}
func (p *vigemPad) Update(buttons, lt, rt, lx, ly, rx, ry int) error {
	return fmt.Errorf("ViGEm 仅 Windows 可用")
}
func (p *vigemPad) Close() {}

var inputLogCount int

func logInput(format string, args ...any) {
	inputLogCount++
	if inputLogCount <= 20 || inputLogCount%100 == 0 {
		log.Printf("[输入演练] "+format, args...)
	}
}

func injectMouseMove(x01, y01 float64) { logInput("鼠标绝对 %.3f,%.3f", x01, y01) }
func injectMouseMoveRel(dx, dy int)    { logInput("鼠标相对 %d,%d", dx, dy) }
func injectMouseButton(button string, down bool) {
	logInput("鼠标键 %s down=%v", button, down)
}
func injectMouseWheel(delta int)  { logInput("滚轮 %d", delta) }
func injectKey(vk int, down bool) { logInput("按键 vk=%d down=%v", vk, down) }
func injectUnicode(r rune)        { logInput("文本 %q", r) }

func desktopSize() (int, int)               { return 0, 0 }
func cursorPos01() (float64, float64, bool) { return 0, 0, false }
