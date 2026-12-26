//go:build windows

package main

// Windows 防窥息屏 + 主显示器真实分辨率切换（断连自动恢复）。
// 纯 syscall 实现，无 cgo。user32 在 input_windows.go 定义。

import (
	"fmt"
	"log"
	"sort"
	"sync"
	"unsafe"
)

var (
	procSendMessageW            = user32.NewProc("SendMessageW")
	procEnumDisplaySettingsW    = user32.NewProc("EnumDisplaySettingsW")
	procChangeDisplaySettingsEx = user32.NewProc("ChangeDisplaySettingsExW")
)

const (
	hwndBroadcast       = 0xFFFF
	wmSysCommand        = 0x0112
	scMonitorPower      = 0xF170
	monitorPowerOff     = 2
	monitorPowerOn      = -1
	enumCurrentSettings = ^uint32(0) // (DWORD)-1
	dmPelsWidth         = 0x00080000
	dmPelsHeight        = 0x00100000
	dmDisplayFrequency  = 0x00400000
	dispChangeSuccess   = 0
)

// setDisplayPower 广播显示器电源命令（防窥息屏）。
func setDisplayPower(on bool) error {
	lParam := uintptr(monitorPowerOff)
	if on {
		lParam = uintptr(^uint(0)) // -1 的全位模式
	}
	procSendMessageW.Call(hwndBroadcast, wmSysCommand, scMonitorPower, lParam)
	return nil
}

// DEVMODEW (Windows amd64, sizeof = 220 bytes)
type devModeW struct {
	dmDeviceName       [32]uint16
	dmSpecVersion      uint16
	dmDriverVersion    uint16
	dmSize             uint16
	dmDriverExtra      uint16
	dmFields           uint32
	dmPositionX        int32
	dmPositionY        int32
	dmDisplayOrient    uint32
	dmDisplayFixedOut  uint32
	dmColor            int16
	dmDuplex           int16
	dmYResolution      int16
	dmTTOption         int16
	dmCollate          int16
	dmFormName         [32]uint16
	dmLogPixels        uint16
	dmBitsPerPel       uint32
	dmPelsWidth        uint32
	dmPelsHeight       uint32
	dmDisplayFlags     uint32
	dmDisplayFrequency uint32
	dmICMMethod        uint32
	dmICMIntent        uint32
	dmMediaType        uint32
	dmDitherType       uint32
	dmReserved1        uint32
	dmReserved2        uint32
	dmPanningWidth     uint32
	dmPanningHeight    uint32
}

var (
	dispMu      sync.Mutex
	origDevMode *devModeW
)

func getCurrentDevMode() (*devModeW, bool) {
	var dm devModeW
	dm.dmSize = uint16(unsafe.Sizeof(dm))
	r, _, _ := procEnumDisplaySettingsW.Call(0, uintptr(enumCurrentSettings), uintptr(unsafe.Pointer(&dm)))
	if r == 0 {
		return nil, false
	}
	return &dm, true
}

func listDesktopResolutions() []map[string]any {
	type resKey struct{ w, h uint32 }
	seen := map[resKey]uint32{}
	var dm devModeW
	dm.dmSize = uint16(unsafe.Sizeof(dm))
	for i := uint32(0); i < 512; i++ {
		r, _, _ := procEnumDisplaySettingsW.Call(0, uintptr(i), uintptr(unsafe.Pointer(&dm)))
		if r == 0 {
			break
		}
		if dm.dmBitsPerPel < 32 || dm.dmPelsWidth < 800 || dm.dmPelsHeight < 600 {
			continue
		}
		k := resKey{dm.dmPelsWidth, dm.dmPelsHeight}
		if dm.dmDisplayFrequency > seen[k] {
			seen[k] = dm.dmDisplayFrequency
		}
	}
	keys := make([]resKey, 0, len(seen))
	for k := range seen {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		if keys[i].w != keys[j].w {
			return keys[i].w > keys[j].w
		}
		return keys[i].h > keys[j].h
	})
	out := make([]map[string]any, 0, len(keys))
	for _, k := range keys {
		out = append(out, map[string]any{
			"width":  int(k.w),
			"height": int(k.h),
			"hz":     int(seen[k]),
		})
	}
	return out
}

// setDesktopResolution 真实修改 Windows 主显示器分辨率（断开串流时自动恢复原始分辨率）。
func setDesktopResolution(w, h int) error {
	if w < 800 || h < 600 {
		return fmt.Errorf("不支持过小分辨率 %dx%d", w, h)
	}
	dispMu.Lock()
	defer dispMu.Unlock()

	cur, ok := getCurrentDevMode()
	if !ok {
		return fmt.Errorf("读取当前显示器模式失败")
	}
	if int(cur.dmPelsWidth) == w && int(cur.dmPelsHeight) == h {
		return nil
	}
	if origDevMode == nil {
		cp := *cur
		origDevMode = &cp
	}

	var best *devModeW
	var dm devModeW
	dm.dmSize = uint16(unsafe.Sizeof(dm))
	for i := uint32(0); i < 512; i++ {
		r, _, _ := procEnumDisplaySettingsW.Call(0, uintptr(i), uintptr(unsafe.Pointer(&dm)))
		if r == 0 {
			break
		}
		if int(dm.dmPelsWidth) == w && int(dm.dmPelsHeight) == h && dm.dmBitsPerPel >= 32 {
			if best == nil || dm.dmDisplayFrequency > best.dmDisplayFrequency {
				cp := dm
				best = &cp
			}
		}
	}
	if best == nil {
		return fmt.Errorf("当前显示器不支持 %dx%d 分辨率", w, h)
	}
	best.dmFields = dmPelsWidth | dmPelsHeight | dmDisplayFrequency
	ret, _, _ := procChangeDisplaySettingsEx.Call(0, uintptr(unsafe.Pointer(best)), 0, 0, 0)
	if int32(ret) != dispChangeSuccess {
		return fmt.Errorf("切换桌面分辨率失败（错误码 %d）", int32(ret))
	}
	log.Printf("已切换电脑主屏分辨率：%dx%d@%dHz（原始 %dx%d，断连自动恢复）",
		best.dmPelsWidth, best.dmPelsHeight, best.dmDisplayFrequency,
		origDevMode.dmPelsWidth, origDevMode.dmPelsHeight)
	return nil
}

// restoreDesktopResolution 在断开串流或退出时恢复原始桌面分辨率。
func restoreDesktopResolution() {
	dispMu.Lock()
	orig := origDevMode
	origDevMode = nil
	dispMu.Unlock()
	if orig == nil {
		return
	}
	orig.dmFields = dmPelsWidth | dmPelsHeight | dmDisplayFrequency
	ret, _, _ := procChangeDisplaySettingsEx.Call(0, uintptr(unsafe.Pointer(orig)), 0, 0, 0)
	if int32(ret) == dispChangeSuccess {
		log.Printf("已自动恢复电脑原始分辨率：%dx%d@%dHz",
			orig.dmPelsWidth, orig.dmPelsHeight, orig.dmDisplayFrequency)
	}
}
