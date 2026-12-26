//go:build windows

package main

// 手机麦克风落点（Windows）：WinMM waveOut 直接写虚拟声卡播放端
// （VB-CABLE 的 CABLE Input），纯 syscall，无 Python/pyaudio 依赖。
// 虚拟声卡驱动本身仍需用户装 VB-CABLE（系统麦克风必须有驱动设备）。

import (
	"encoding/binary"
	"fmt"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

var (
	winmm               = syscall.NewLazyDLL("winmm.dll")
	procWaveOutGetNum   = winmm.NewProc("waveOutGetNumDevs")
	procWaveOutGetCaps  = winmm.NewProc("waveOutGetDevCapsW")
	procWaveOutOpen     = winmm.NewProc("waveOutOpen")
	procWaveOutPrepare  = winmm.NewProc("waveOutPrepareHeader")
	procWaveOutUnprep   = winmm.NewProc("waveOutUnprepareHeader")
	procWaveOutWrite    = winmm.NewProc("waveOutWrite")
	procWaveOutReset    = winmm.NewProc("waveOutReset")
	procWaveOutClose    = winmm.NewProc("waveOutClose")
)

const whdrDone = 0x00000001

type waveBuffer struct {
	data []byte
	hdr  []byte // WAVEHDR 48 字节（amd64）
}

type waveMicSink struct {
	handle  uintptr
	mu      sync.Mutex
	buffers []*waveBuffer
	next    int
	closed  bool
}

func waveOutDeviceName(id uint) string {
	caps := make([]byte, 88) // WAVEOUTCAPS
	r, _, _ := procWaveOutGetCaps.Call(uintptr(id),
		uintptr(unsafe.Pointer(&caps[0])), uintptr(len(caps)))
	if r != 0 {
		return ""
	}
	// szPname 在偏移 8，32 个 UTF-16 字符
	var runes []rune
	for i := 0; i < 32; i++ {
		c := binary.LittleEndian.Uint16(caps[8+i*2:])
		if c == 0 {
			break
		}
		runes = append(runes, rune(c))
	}
	return string(runes)
}

func openWaveMicSink(device string, sampleRate, channels int) (micSink, string, error) {
	num, _, _ := procWaveOutGetNum.Call()
	want := strings.ToLower(device)
	devID := -1
	devName := ""
	for i := uint(0); i < uint(num); i++ {
		name := waveOutDeviceName(i)
		lower := strings.ToLower(name)
		if want != "" && strings.Contains(lower, want) {
			devID, devName = int(i), name
			break
		}
		if devID < 0 && (strings.Contains(lower, "cable") || strings.Contains(lower, "vb-audio") || strings.Contains(lower, "virtual")) {
			devID, devName = int(i), name
		}
	}
	if devID < 0 {
		return nil, "", fmt.Errorf(
			"找不到虚拟声卡输出设备「%s」：手机麦克风需要先装 VB-CABLE（免费驱动），不用装 Python", device)
	}
	// WAVEFORMATEX：PCM 16 位
	format := make([]byte, 18)
	binary.LittleEndian.PutUint16(format[0:], 1) // WAVE_FORMAT_PCM
	binary.LittleEndian.PutUint16(format[2:], uint16(channels))
	binary.LittleEndian.PutUint32(format[4:], uint32(sampleRate))
	blockAlign := channels * 2
	binary.LittleEndian.PutUint32(format[8:], uint32(sampleRate*blockAlign))
	binary.LittleEndian.PutUint16(format[12:], uint16(blockAlign))
	binary.LittleEndian.PutUint16(format[14:], 16)
	var handle uintptr
	r, _, _ := procWaveOutOpen.Call(
		uintptr(unsafe.Pointer(&handle)), uintptr(devID),
		uintptr(unsafe.Pointer(&format[0])), 0, 0, 0)
	if r != 0 {
		return nil, "", fmt.Errorf("打开虚拟声卡 %s 失败（waveOutOpen=%d）", devName, r)
	}
	s := &waveMicSink{handle: handle}
	// 8 个约 40ms 缓冲轮转
	bufSize := sampleRate * blockAlign / 25
	for i := 0; i < 8; i++ {
		s.buffers = append(s.buffers, &waveBuffer{
			data: make([]byte, bufSize), hdr: make([]byte, 48)})
	}
	return s, "已接通虚拟声卡输出：" + devName + "（WinMM 直写，无 Python）", nil
}

func (s *waveMicSink) Write(pcm []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return fmt.Errorf("麦克风已关闭")
	}
	for len(pcm) > 0 {
		b := s.buffers[s.next]
		s.next = (s.next + 1) % len(s.buffers)
		// 等该缓冲播完（WHDR_DONE），最多等 1 秒防死锁
		deadline := time.Now().Add(time.Second)
		for binary.LittleEndian.Uint32(b.hdr[24:])&whdrDone == 0 &&
			binary.LittleEndian.Uint32(b.hdr[24:]) != 0 &&
			time.Now().Before(deadline) {
			time.Sleep(2 * time.Millisecond)
		}
		procWaveOutUnprep.Call(s.handle,
			uintptr(unsafe.Pointer(&b.hdr[0])), uintptr(len(b.hdr)))
		n := min(len(pcm), len(b.data))
		copy(b.data, pcm[:n])
		for i := range b.hdr {
			b.hdr[i] = 0
		}
		binary.LittleEndian.PutUint64(b.hdr[0:],
			uint64(uintptr(unsafe.Pointer(&b.data[0]))))
		binary.LittleEndian.PutUint32(b.hdr[8:], uint32(n))
		if r, _, _ := procWaveOutPrepare.Call(s.handle,
			uintptr(unsafe.Pointer(&b.hdr[0])), uintptr(len(b.hdr))); r != 0 {
			return fmt.Errorf("waveOutPrepareHeader=%d", r)
		}
		if r, _, _ := procWaveOutWrite.Call(s.handle,
			uintptr(unsafe.Pointer(&b.hdr[0])), uintptr(len(b.hdr))); r != 0 {
			return fmt.Errorf("waveOutWrite=%d", r)
		}
		pcm = pcm[n:]
	}
	return nil
}

func (s *waveMicSink) Close() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return
	}
	s.closed = true
	procWaveOutReset.Call(s.handle)
	for _, b := range s.buffers {
		procWaveOutUnprep.Call(s.handle,
			uintptr(unsafe.Pointer(&b.hdr[0])), uintptr(len(b.hdr)))
	}
	procWaveOutClose.Call(s.handle)
}
