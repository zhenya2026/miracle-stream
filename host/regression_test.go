//go:build linux

package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestCaptureFallback(t *testing.T) {
	dir := t.TempDir()
	logFile := dir + "/capture"
	fake := dir + "/mockFFmpeg"
	t.Setenv("TEST_CAPTURE_LOG", logFile)
	if err := os.WriteFile(fake, []byte("#!/bin/sh\necho \"$*\" >> \"$TEST_CAPTURE_LOG\"\nexit 1\n"), 0755); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	h := &Host{}
	h.input = NewInputInjector(h)
	s := NewStreamManager(h)
	s.running = true
	s.cancel = cancel
	done := make(chan struct{})
	go func() { defer close(done); s.videoLoop(ctx, fake, "libx264", "ddagrab", StreamParams{}) }()
	for i := 0; i < 1000; i++ {
		b, _ := os.ReadFile(logFile)
		if strings.Count(string(b), "ddagrab") >= 4 || strings.Contains(string(b), "gdigrab") {
			break
		}
		time.Sleep(time.Millisecond)
	}
	cancel()
	<-done
	b, _ := os.ReadFile(logFile)
	t.Logf("ddagrab calls=%d gdigrab calls=%d", strings.Count(string(b), "ddagrab"), strings.Count(string(b), "gdigrab"))
	if strings.Count(string(b), "ddagrab") != 1 || strings.Count(string(b), "gdigrab") != 1 {
		t.Error("missing fallback")
	}
}

func TestAudioPacing(t *testing.T) {
	if os.Getenv("MIRACLE_TEST_AUDIO") != "1" {
		t.Skip("set MIRACLE_TEST_AUDIO=1 for FFmpeg loopback test")
	}
	dst, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer dst.Close()
	src, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	h := &Host{audioUDP: src}
	s := NewStreamManager(h)
	s.audioDst = dst.LocalAddr().(*net.UDPAddr)
	s.sessionID = 1
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	start := time.Now()
	t.Log(s.startAudio(ctx, "/usr/bin/ffmpeg", "testsrc", StreamParams{AudioFrameMs: 10}))
	dst.SetReadDeadline(start.Add(4700 * time.Millisecond))
	b := make([]byte, 2048)
	prev := start
	count := 0
	for i := 0; i < 201; i++ {
		_, _, err := dst.ReadFromUDP(b)
		if err != nil {
			t.Fatal(err)
		}
		now := time.Now()
		if i > 0 && now.Sub(prev) > 500*time.Millisecond {
			t.Fatalf("unexpected audio gap %v", now.Sub(prev))
		}
		if now.Sub(prev) > 100*time.Millisecond {
			t.Logf("packet %d at %v gap %v previous batch %d", i+1, now.Sub(start), now.Sub(prev), count)
			count = 0
		}
		prev = now
		count++
	}
}

func TestMouseDragSurvivesGamepadHeartbeat(t *testing.T) {
	h := &Host{}
	h.cfg.GamepadMode = "keyboard"
	in := NewInputInjector(h)
	idle := map[string]any{"type": "gamepad", "rt": float64(0)}
	in.Handle(idle)
	in.Handle(map[string]any{"type": "mouse_button", "button": float64(1), "down": true})
	in.Handle(idle)
	if !in.mouseDown["left"] {
		t.Error("neutral gamepad packet released mouse drag")
	}
}

type readingUpload struct {
	io.Reader
	ready chan struct{}
}

func (r *readingUpload) Read(p []byte) (int, error) {
	if r.ready != nil {
		close(r.ready)
		r.ready = nil
	}
	return r.Reader.Read(p)
}

func TestConcurrentUploads(t *testing.T) {
	h := &Host{}
	h.cfg.ShareDir = t.TempDir()
	h.cfg.MaxUploadBytes = 1000
	newUpload := func() (net.Conn, *bufio.Reader) {
		a, b := net.Pipe()
		entered := make(chan struct{})
		c := &connHandler{h: h, conn: a, reader: bufio.NewReader(&readingUpload{a, entered}), writer: bufio.NewWriter(a)}
		go func() { defer a.Close(); c.upload(map[string]any{"name": "same.txt", "size": float64(3)}) }()
		r := bufio.NewReader(b)
		ready, _ := r.ReadString('\n')
		t.Log(ready)
		select {
		case <-entered:
		case <-time.After(time.Second):
			t.Fatal("upload did not start")
		}
		return b, r
	}
	a, ar := newUpload()
	defer a.Close()
	b, br := newUpload()
	defer b.Close()
	fmt.Fprint(a, "AAA")
	ra, _ := io.ReadAll(ar)
	fmt.Fprint(b, "BBB")
	rb, _ := io.ReadAll(br)
	for _, response := range [][]byte{ra, rb} {
		if !strings.Contains(string(response), "upload_ok") {
			t.Fatalf("upload failed: %s", response)
		}
	}
	fs, _ := os.ReadDir(h.cfg.ShareDir)
	for file, want := range map[string]string{"same.txt": "AAA", "same (1).txt": "BBB"} {
		got, err := os.ReadFile(filepath.Join(h.cfg.ShareDir, file))
		if err != nil || string(got) != want {
			t.Errorf("file=%s got=%s err=%v", file, got, err)
		}
	}
	if len(fs) != 2 {
		t.Error("missing upload")
	}
}
