//go:build windows

package main

// Windows 原生 WASAPI Loopback 系统声音捕获（纯 Go syscall + COM，零 cgo）。
// 直接抓默认播放设备（音箱/耳机/显示器）正在播放的系统声音，无需安装任何
// 虚拟声卡或启用“立体声混音”，也不与 VB-CABLE 手机麦克风冲突。

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"runtime"
	"syscall"
	"time"
	"unsafe"
)

var (
	ole32                = syscall.NewLazyDLL("ole32.dll")
	procCoInitializeEx   = ole32.NewProc("CoInitializeEx")
	procCoUninitialize   = ole32.NewProc("CoUninitialize")
	procCoCreateInstance = ole32.NewProc("CoCreateInstance")
	procCoTaskMemFree    = ole32.NewProc("CoTaskMemFree")
)

type comGUID struct {
	Data1 uint32
	Data2 uint16
	Data3 uint16
	Data4 [8]byte
}

var (
	clsidMMDeviceEnumerator = comGUID{0xBCDE0395, 0xE52F, 0x467C, [8]byte{0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E}}
	iidIMMDeviceEnumerator  = comGUID{0xA95664D2, 0x9614, 0x4F35, [8]byte{0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6}}
	iidIAudioClient         = comGUID{0x1CB9AD4C, 0xDBFA, 0x4C32, [8]byte{0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2}}
	iidIAudioCaptureClient  = comGUID{0xC8ADBD64, 0xE71E, 0x48A0, [8]byte{0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17}}
)

const (
	clsctxAll                 = 0x17
	audclntSharemodeShared    = 0
	audclntStreamflagsLoopbak = 0x00020000
	audclntBufferflagsSilent  = 0x2
	waveFormatPCM             = 1
	waveFormatIEEEFloat       = 3
	waveFormatExtensible      = 0xFFFE
)

type wasapiLoopback struct {
	sampleFormat string // ffmpeg -f 参数：f32le 或 s16le
	sampleRate   int
	channels     int
	blockAlign   int
	reader       *io.PipeReader
}

func comVtbl(obj uintptr, index uintptr) uintptr {
	vtbl := *(*uintptr)(unsafe.Pointer(obj))
	return *(*uintptr)(unsafe.Pointer(vtbl + index*unsafe.Sizeof(uintptr(0))))
}

func comRelease(obj uintptr) {
	if obj != 0 {
		syscall.SyscallN(comVtbl(obj, 2), obj)
	}
}

// startWASAPILoopback 启动默认播放设备的 WASAPI 回环采集，返回 PCM 管道和格式参数。
func startWASAPILoopback(ctx context.Context) (*wasapiLoopback, error) {
	type initResult struct {
		lb  *wasapiLoopback
		err error
	}
	ready := make(chan initResult, 1)
	pr, pw := io.Pipe()

	go func() {
		runtime.LockOSThread()
		defer runtime.UnlockOSThread()
		defer pw.Close()

		hr, _, _ := procCoInitializeEx.Call(0, 0) // COINIT_MULTITHREADED
		// S_OK (0) or S_FALSE (1) or RPC_E_CHANGED_MODE (0x80010106)
		coInited := hr == 0 || hr == 1
		if coInited {
			defer procCoUninitialize.Call()
		}

		var enumPtr uintptr
		hr, _, _ = procCoCreateInstance.Call(
			uintptr(unsafe.Pointer(&clsidMMDeviceEnumerator)),
			0,
			clsctxAll,
			uintptr(unsafe.Pointer(&iidIMMDeviceEnumerator)),
			uintptr(unsafe.Pointer(&enumPtr)),
		)
		if int32(hr) < 0 || enumPtr == 0 {
			ready <- initResult{err: fmt.Errorf("CoCreateInstance IMMDeviceEnumerator 失败: 0x%x", uint32(hr))}
			return
		}
		defer comRelease(enumPtr)

		// IMMDeviceEnumerator::GetDefaultAudioEndpoint(eRender=0, eConsole=0, &devPtr)
		var devPtr uintptr
		hr, _, _ = syscall.SyscallN(comVtbl(enumPtr, 4), enumPtr, 0, 0, uintptr(unsafe.Pointer(&devPtr)))
		if int32(hr) < 0 || devPtr == 0 {
			ready <- initResult{err: fmt.Errorf("GetDefaultAudioEndpoint 失败: 0x%x", uint32(hr))}
			return
		}
		defer comRelease(devPtr)

		// IMMDevice::Activate(&iidIAudioClient, CLSCTX_ALL, nil, &clientPtr)
		var clientPtr uintptr
		hr, _, _ = syscall.SyscallN(comVtbl(devPtr, 3), devPtr,
			uintptr(unsafe.Pointer(&iidIAudioClient)), clsctxAll, 0, uintptr(unsafe.Pointer(&clientPtr)))
		if int32(hr) < 0 || clientPtr == 0 {
			ready <- initResult{err: fmt.Errorf("Activate IAudioClient 失败: 0x%x", uint32(hr))}
			return
		}
		defer comRelease(clientPtr)

		// IAudioClient::GetMixFormat(&fmtPtr)
		var fmtPtr uintptr
		hr, _, _ = syscall.SyscallN(comVtbl(clientPtr, 8), clientPtr, uintptr(unsafe.Pointer(&fmtPtr)))
		if int32(hr) < 0 || fmtPtr == 0 {
			ready <- initResult{err: fmt.Errorf("GetMixFormat 失败: 0x%x", uint32(hr))}
			return
		}
		defer procCoTaskMemFree.Call(fmtPtr)

		// 解析 WAVEFORMATEX / WAVEFORMATEXTENSIBLE
		rawFmt := unsafe.Slice((*byte)(unsafe.Pointer(fmtPtr)), 40)
		wFormatTag := binary.LittleEndian.Uint16(rawFmt[0:2])
		channels := int(binary.LittleEndian.Uint16(rawFmt[2:4]))
		sampleRate := int(binary.LittleEndian.Uint32(rawFmt[4:8]))
		blockAlign := int(binary.LittleEndian.Uint16(rawFmt[12:14]))
		bitsPerSample := int(binary.LittleEndian.Uint16(rawFmt[14:16]))
		cbSize := int(binary.LittleEndian.Uint16(rawFmt[16:18]))

		isFloat := wFormatTag == waveFormatIEEEFloat
		if wFormatTag == waveFormatExtensible && cbSize >= 22 {
			subTag := binary.LittleEndian.Uint32(rawFmt[24:28])
			isFloat = subTag == waveFormatIEEEFloat
		}
		var sampleFmt string
		if isFloat && bitsPerSample == 32 {
			sampleFmt = "f32le"
		} else if !isFloat && bitsPerSample == 16 {
			sampleFmt = "s16le"
		} else if !isFloat && bitsPerSample == 32 {
			sampleFmt = "s32le"
		} else {
			ready <- initResult{err: fmt.Errorf("不支持的混音格式 tag=0x%x bits=%d ch=%d rate=%d",
				wFormatTag, bitsPerSample, channels, sampleRate)}
			return
		}
		if channels <= 0 || sampleRate <= 0 || blockAlign <= 0 {
			ready <- initResult{err: fmt.Errorf("无效混音参数 ch=%d rate=%d align=%d", channels, sampleRate, blockAlign)}
			return
		}

		// IAudioClient::Initialize(SHARED, LOOPBACK, 50ms(500000 * 100ns), 0, fmtPtr, nil)
		const hnsBufferDuration uintptr = 500_000 // 50ms
		hr, _, _ = syscall.SyscallN(comVtbl(clientPtr, 3), clientPtr,
			audclntSharemodeShared, audclntStreamflagsLoopbak,
			hnsBufferDuration, 0, fmtPtr, 0)
		if int32(hr) < 0 {
			ready <- initResult{err: fmt.Errorf("IAudioClient::Initialize(LOOPBACK) 失败: 0x%x", uint32(hr))}
			return
		}

		// IAudioClient::GetService(&iidIAudioCaptureClient, &capPtr)
		var capPtr uintptr
		hr, _, _ = syscall.SyscallN(comVtbl(clientPtr, 14), clientPtr,
			uintptr(unsafe.Pointer(&iidIAudioCaptureClient)), uintptr(unsafe.Pointer(&capPtr)))
		if int32(hr) < 0 || capPtr == 0 {
			ready <- initResult{err: fmt.Errorf("GetService IAudioCaptureClient 失败: 0x%x", uint32(hr))}
			return
		}
		defer comRelease(capPtr)

		// IAudioClient::Start()
		hr, _, _ = syscall.SyscallN(comVtbl(clientPtr, 10), clientPtr)
		if int32(hr) < 0 {
			ready <- initResult{err: fmt.Errorf("IAudioClient::Start 失败: 0x%x", uint32(hr))}
			return
		}
		defer syscall.SyscallN(comVtbl(clientPtr, 11), clientPtr) // Stop()

		lb := &wasapiLoopback{
			sampleFormat: sampleFmt,
			sampleRate:   sampleRate,
			channels:     channels,
			blockAlign:   blockAlign,
			reader:       pr,
		}
		ready <- initResult{lb: lb}

		// 采集主循环：每 5ms 轮询一次，有数据立即写管道；
		// 系统静音时 WASAPI 回环不产生包，每 10ms 补静音保持 Opus 流不断。
		silence10ms := make([]byte, (sampleRate/100)*blockAlign)
		lastDataAt := time.Now()
		ticker := time.NewTicker(5 * time.Millisecond)
		defer ticker.Stop()

		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
			}
			gotAny := false
			for {
				var packetFrames uint32
				hr, _, _ = syscall.SyscallN(comVtbl(capPtr, 5), capPtr, uintptr(unsafe.Pointer(&packetFrames)))
				if int32(hr) < 0 {
					log.Printf("WASAPI GetNextPacketSize 失败: 0x%x", uint32(hr))
					return
				}
				if packetFrames == 0 {
					break
				}
				var dataPtr uintptr
				var numFrames uint32
				var flags uint32
				hr, _, _ = syscall.SyscallN(comVtbl(capPtr, 3), capPtr,
					uintptr(unsafe.Pointer(&dataPtr)),
					uintptr(unsafe.Pointer(&numFrames)),
					uintptr(unsafe.Pointer(&flags)),
					0, 0)
				if int32(hr) < 0 {
					log.Printf("WASAPI GetBuffer 失败: 0x%x", uint32(hr))
					return
				}
				byteCount := int(numFrames) * blockAlign
				var writeErr error
				if byteCount > 0 {
					gotAny = true
					lastDataAt = time.Now()
					if flags&audclntBufferflagsSilent != 0 || dataPtr == 0 {
						// 写入对应长度的静音
						rem := byteCount
						for rem > 0 {
							chunk := min(rem, len(silence10ms))
							if _, writeErr = pw.Write(silence10ms[:chunk]); writeErr != nil {
								break
							}
							rem -= chunk
						}
					} else {
						src := unsafe.Slice((*byte)(unsafe.Pointer(dataPtr)), byteCount)
						_, writeErr = pw.Write(src)
					}
				}
				syscall.SyscallN(comVtbl(capPtr, 4), capPtr, uintptr(numFrames))
				if writeErr != nil {
					return
				}
			}
			if !gotAny && time.Since(lastDataAt) >= 10*time.Millisecond {
				lastDataAt = time.Now()
				if _, err := pw.Write(silence10ms); err != nil {
					return
				}
			}
		}
	}()

	select {
	case res := <-ready:
		if res.err != nil {
			pr.Close()
			return nil, res.err
		}
		return res.lb, nil
	case <-time.After(3 * time.Second):
		pr.Close()
		return nil, fmt.Errorf("WASAPI 回环初始化超时")
	}
}
