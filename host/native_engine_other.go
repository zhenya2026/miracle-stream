//go:build !windows

package main

import "fmt"

type nativeVideoEngine struct{}

type nativeEngineInfo struct {
	Codec   string
	HDR     bool
	Encoder string
}

func openNativeEngine(width, height, fps, bitrateKbps int, wantHevc, wantHdr bool) (*nativeVideoEngine, nativeEngineInfo, error) {
	return nil, nativeEngineInfo{}, fmt.Errorf("原生 GPU 引擎仅支持 Windows")
}

func (e *nativeVideoEngine) ReadFrame(buf []byte, timeoutMs int) (int, byte, uint32) { return -1, 0, 0 }
func (e *nativeVideoEngine) ForceIDR()                                               {}
func (e *nativeVideoEngine) SetBitrate(kbps int)                                     {}
func (e *nativeVideoEngine) Close()                                                  {}
