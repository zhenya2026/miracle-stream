//go:build !windows

package main

import (
	"context"
	"fmt"
	"io"
)

type wasapiLoopback struct {
	sampleFormat string
	sampleRate   int
	channels     int
	blockAlign   int
	reader       *io.PipeReader
}

func startWASAPILoopback(ctx context.Context) (*wasapiLoopback, error) {
	return nil, fmt.Errorf("WASAPI 仅支持 Windows")
}
