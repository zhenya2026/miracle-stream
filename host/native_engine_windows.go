//go:build windows

package main

// 内嵌并加载原生 C++ GPU 零拷贝引擎（miracle-engine.dll）：
// DXGI Desktop Duplication -> D3D11 VideoProcessor (NV12/P010)
// -> Media Foundation 硬件 MFT (H.264 / HEVC Main10 HDR10) + 0ms forceIDR。

import (
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"unsafe"
)

//go:embed assets/miracle-engine.dll
var embeddedEngineDLL []byte

var (
	engineLoadOnce sync.Once
	engineLoadErr  error
	procEngOpen    *syscall.LazyProc
	procEngRead    *syscall.LazyProc
	procEngIDR     *syscall.LazyProc
	procEngBitrate *syscall.LazyProc
	procEngClose   *syscall.LazyProc
)

func loadNativeEngineDLL() error {
	engineLoadOnce.Do(func() {
		if len(embeddedEngineDLL) < 64*1024 || embeddedEngineDLL[0] != 'M' || embeddedEngineDLL[1] != 'Z' {
			engineLoadErr = fmt.Errorf("未内嵌原生 GPU 引擎 DLL")
			return
		}
		sum := sha256.Sum256(embeddedEngineDLL)
		tag := hex.EncodeToString(sum[:4])
		dllPath := filepath.Join(os.TempDir(), "miracle-engine-"+tag+".dll")
		if st, err := os.Stat(dllPath); err != nil || st.Size() != int64(len(embeddedEngineDLL)) {
			tmp := dllPath + ".part"
			if err := os.WriteFile(tmp, embeddedEngineDLL, 0o755); err != nil {
				engineLoadErr = fmt.Errorf("释放原生引擎失败：%v", err)
				return
			}
			_ = os.Rename(tmp, dllPath)
		}
		dll := syscall.NewLazyDLL(dllPath)
		if err := dll.Load(); err != nil {
			engineLoadErr = fmt.Errorf("加载 miracle-engine.dll 失败：%v", err)
			return
		}
		procEngOpen = dll.NewProc("engine_open")
		procEngRead = dll.NewProc("engine_read_frame")
		procEngIDR = dll.NewProc("engine_force_idr")
		procEngBitrate = dll.NewProc("engine_set_bitrate")
		procEngClose = dll.NewProc("engine_close")
	})
	return engineLoadErr
}

type nativeVideoEngine struct {
	mu     sync.Mutex
	handle uintptr
}

type nativeEngineInfo struct {
	Codec   string
	HDR     bool
	Encoder string
}

func openNativeEngine(width, height, fps, bitrateKbps int, wantHevc, wantHdr bool) (*nativeVideoEngine, nativeEngineInfo, error) {
	if err := loadNativeEngineDLL(); err != nil {
		return nil, nativeEngineInfo{}, err
	}
	errBuf := make([]byte, 256)
	infoBuf := make([]byte, 256)
	hevcFlag := uintptr(0)
	if wantHevc {
		hevcFlag = 1
	}
	hdrFlag := uintptr(0)
	if wantHdr {
		hdrFlag = 1
	}
	h, _, _ := procEngOpen.Call(
		uintptr(width),
		uintptr(height),
		uintptr(fps),
		uintptr(bitrateKbps),
		hevcFlag,
		hdrFlag,
		uintptr(unsafe.Pointer(&errBuf[0])),
		uintptr(len(errBuf)),
		uintptr(unsafe.Pointer(&infoBuf[0])),
		uintptr(len(infoBuf)),
	)
	if h == 0 {
		return nil, nativeEngineInfo{}, fmt.Errorf("原生 GPU 引擎启动失败：%s", cString(errBuf))
	}
	info := parseNativeInfo(cString(infoBuf))
	return &nativeVideoEngine{handle: h}, info, nil
}

func (e *nativeVideoEngine) ReadFrame(buf []byte, timeoutMs int) (n int, flags byte, tsMs uint32) {
	e.mu.Lock()
	h := e.handle
	e.mu.Unlock()
	if h == 0 {
		return -1, 0, 0
	}
	var fl byte
	var ts uint32
	r, _, _ := procEngRead.Call(
		h,
		uintptr(unsafe.Pointer(&buf[0])),
		uintptr(len(buf)),
		uintptr(unsafe.Pointer(&fl)),
		uintptr(unsafe.Pointer(&ts)),
		uintptr(timeoutMs),
	)
	return int(int32(r)), fl, ts
}

func (e *nativeVideoEngine) ForceIDR() {
	e.mu.Lock()
	h := e.handle
	e.mu.Unlock()
	if h != 0 {
		procEngIDR.Call(h)
	}
}

func (e *nativeVideoEngine) SetBitrate(kbps int) {
	e.mu.Lock()
	h := e.handle
	e.mu.Unlock()
	if h != 0 && kbps > 0 {
		procEngBitrate.Call(h, uintptr(kbps))
	}
}

func (e *nativeVideoEngine) Close() {
	e.mu.Lock()
	h := e.handle
	e.handle = 0
	e.mu.Unlock()
	if h != 0 {
		procEngClose.Call(h)
	}
}

func cString(b []byte) string {
	for i, c := range b {
		if c == 0 {
			return string(b[:i])
		}
	}
	return string(b)
}

func parseNativeInfo(s string) nativeEngineInfo {
	info := nativeEngineInfo{Codec: "h264", Encoder: "mf_hw"}
	for _, part := range strings.Split(s, ";") {
		kv := strings.SplitN(part, "=", 2)
		if len(kv) != 2 {
			continue
		}
		switch kv[0] {
		case "codec":
			info.Codec = kv[1]
		case "hdr":
			info.HDR = kv[1] == "1"
		case "encoder":
			info.Encoder = kv[1]
		}
	}
	return info
}
