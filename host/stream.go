package main

// 推流管线：ffmpeg 子进程捕获+编码 -> 解析 AnnexB AU / Ogg Opus -> UDP 分片。
// 包格式严格按 A 路 Protocol.java：视频 'MV' 24B 小端头、音频 'MA' 20B 小端头，
// session_id 非零 u32，手机先 ping 登记源地址，收到正确 session 的 ping 前不推媒体。
// 编码器厂商无关：NVENC -> AMF -> QSV -> libx264 逐个试编，配置可手动指定。

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	videoHeaderLen  = 24
	audioHeaderLen  = 20
	mediaPayloadMax = 1200
	flagKeyframe    = 0x01
	flagConfig      = 0x02
	flagPing        = 0x80
	flagParity      = 0x04 // FEC 校验包
	flagRsFec       = 0x08 // Reed-Solomon RS(k+2,k) 双校验包（frag_index 高字节=校验序号 0/1，低字节=组号）
	flagNack        = 0x10 // 手机→主机丢片重传请求：负载为缺片位图
	fecGroupSize    = 8
)

type StreamParams struct {
	Width        int
	Height       int
	FPS          int
	BitrateKbps  int
	Audio        bool
	AudioFrameMs int
	MaxFrag      int
	Codec        string // "hevc" | "h264"
	HDR          bool   // true=10-bit HDR10 (HEVC Main10 + P010)
}

func (p *StreamParams) normalize() {
	if p.Width <= 0 || p.Width > 3840 {
		p.Width = 2340
	}
	if p.Height <= 0 || p.Height > 2160 {
		p.Height = 1080
	}
	p.Width &^= 1
	p.Height &^= 1
	if p.FPS <= 0 || p.FPS > 144 {
		p.FPS = 60
	}
	if p.BitrateKbps <= 0 || p.BitrateKbps > 100000 {
		p.BitrateKbps = 14000
	}
	if p.AudioFrameMs != 10 && p.AudioFrameMs != 20 {
		p.AudioFrameMs = 10
	}
	if p.MaxFrag <= 0 || p.MaxFrag > mediaPayloadMax {
		p.MaxFrag = mediaPayloadMax
	}
}

type StreamManager struct {
	h *Host

	mu            sync.Mutex
	running       bool
	sessionID     uint32
	owner         net.Conn
	videoDst      *net.UDPAddr // ping 登记的回送地址，未登记为 nil（不推）
	audioDst      *net.UDPAddr
	params        StreamParams
	encoderActual string
	captureActual string
	audioActual   string
	codecActual   string
	hdrActual     bool
	nativeEng     *nativeVideoEngine
	startedAt     time.Time
	cancel        context.CancelFunc
	videoCancel   context.CancelFunc
	lastIDR       time.Time
	lastKeyframe  time.Time
	paceNext      time.Time // UDP pacing 下一包最早发送时刻

	cacheMu    sync.Mutex
	pktCache   map[uint32][][]byte // 近期帧分片缓存，NACK 重传用
	pktOrder   []uint32
	nackResent atomic.Uint64

	frameID   atomic.Uint32
	audioSeq  atomic.Uint32
	frames    atomic.Uint64
	audioPkts atomic.Uint64
	bytesSent atomic.Uint64

	probeOnce   sync.Once
	probeResult string
	probeErr    error
}

func NewStreamManager(h *Host) *StreamManager {
	return &StreamManager{h: h}
}

// findFFmpeg 依次搜索：配置指定路径、exe 同目录、当前目录、系统 PATH、
// 常见安装位置（C:\\ffmpeg、Program Files、Scoop、Chocolatey、winget 包目录等）。
func findFFmpeg(cfg Config) string {
	name := "ffmpeg"
	if runtime.GOOS == "windows" {
		name = "ffmpeg.exe"
	}
	var candidates []string
	if cfg.FFmpegPath != "" {
		candidates = append(candidates, cfg.FFmpegPath)
	}
	candidates = append(candidates, filepath.Join(exeDir(), name))
	if wd, err := os.Getwd(); err == nil {
		candidates = append(candidates, filepath.Join(wd, name))
	}
	if p, err := exec.LookPath("ffmpeg"); err == nil {
		candidates = append(candidates, p)
	}
	if runtime.GOOS == "windows" {
		dirs := []string{
			`C:\ffmpeg\bin`, `D:\ffmpeg\bin`, `C:\ffmpeg`, `D:\ffmpeg`,
			`C:\ProgramData\chocolatey\bin`,
		}
		for _, env := range []string{"ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA", "USERPROFILE"} {
			if v := os.Getenv(env); v != "" {
				dirs = append(dirs,
					filepath.Join(v, "ffmpeg", "bin"),
					filepath.Join(v, "ffmpeg"),
				)
			}
		}
		if v := os.Getenv("USERPROFILE"); v != "" {
			dirs = append(dirs, filepath.Join(v, "scoop", "shims"))
		}
		for _, d := range dirs {
			candidates = append(candidates, filepath.Join(d, name))
		}
		// winget 安装的 ffmpeg 在 Packages 子目录里，层级不固定，通配查找
		if v := os.Getenv("LOCALAPPDATA"); v != "" {
			for _, pattern := range []string{
				filepath.Join(v, "Microsoft", "WinGet", "Packages", "*", "bin", name),
				filepath.Join(v, "Microsoft", "WinGet", "Packages", "*", name),
				filepath.Join(v, "Microsoft", "WinGet", "Links", name),
			} {
				if hits, err := filepath.Glob(pattern); err == nil {
					candidates = append(candidates, hits...)
				}
			}
		}
	}
	for _, c := range candidates {
		if c == "" {
			continue
		}
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c
		}
	}
	return ""
}

func encoderArgs(enc string, p StreamParams) []string {
	br := fmt.Sprintf("%dk", p.BitrateKbps)
	// VBV 给约 8 帧：2 帧在游戏大画面变化时饿死关键帧，灰白马赛克崩坏
	// （真机 45fps 丢24）；8 帧约 67ms@120fps，画质与延迟平衡。
	buf := fmt.Sprintf("%dk", max(500, p.BitrateKbps*8/max(1, p.FPS)))
	gop := fmt.Sprintf("%d", max(15, p.FPS/2))           // 0.5 秒一个自然关键帧，残影最长挂半秒
	common := []string{"-b:v", br, "-maxrate", br, "-bufsize", buf,
		"-g", gop, "-bf", "0", "-refs", "1", "-profile:v", "high"}
	switch enc {
	case "h264_nvenc": // N 卡
		return append([]string{"-c:v", enc, "-preset", "p1", "-tune", "ull",
			"-rc", "cbr", "-zerolatency", "1", "-rc-lookahead", "0",
			"-delay", "0", "-spatial-aq", "0", "-temporal-aq", "0"}, common...)
	case "h264_amf": // A 卡（用户 9060XT）
		return append([]string{"-c:v", enc, "-usage", "lowlatency",
			"-quality", "balanced", "-rc", "cbr", "-preanalysis", "0",
			"-preencode", "0", "-latency", "1"}, common...)
	case "h264_qsv": // Intel 核显
		return append([]string{"-c:v", enc, "-preset", "veryfast",
			"-async_depth", "1", "-look_ahead", "0", "-low_power", "1"}, common...)
	default: // libx264 软件兜底
		return append([]string{"-c:v", "libx264", "-preset", "ultrafast",
			"-tune", "zerolatency"}, common...)
	}
}

// probeEncoder 试编选编码器（缓存）。手动指定优先，失败自动兜底并记录。
func (s *StreamManager) probeEncoder(ffmpeg string) (string, error) {
	s.probeOnce.Do(func() {
		order := []string{"h264_nvenc", "h264_amf", "h264_qsv", "libx264"}
		want := strings.ToLower(strings.TrimSpace(s.h.cfg.Encoder))
		if want != "" && want != "auto" {
			rest := []string{}
			for _, e := range order {
				if e != want {
					rest = append(rest, e)
				}
			}
			order = append([]string{want}, rest...)
		}
		available := map[string]bool{}
		if out, err := hiddenCommand(ffmpeg, "-hide_banner", "-encoders").Output(); err == nil {
			for _, e := range order {
				if bytes.Contains(out, []byte(" "+e+" ")) {
					available[e] = true
				}
			}
		}
		testParams := StreamParams{Width: 640, Height: 360, FPS: 30, BitrateKbps: 2000}
		var lastErr error
		for _, enc := range order {
			if len(available) > 0 && !available[enc] {
				log.Printf("编码器 %s：ffmpeg 未编译，跳过", enc)
				continue
			}
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			args := []string{"-hide_banner", "-loglevel", "error",
				"-f", "lavfi", "-i", "testsrc=size=640x360:rate=30",
				"-frames:v", "5", "-vf", "format=nv12"}
			args = append(args, encoderArgs(enc, testParams)...)
			args = append(args, "-f", "null", "-")
			out, err := hiddenCommandContext(ctx, ffmpeg, args...).CombinedOutput()
			cancel()
			if err == nil {
				s.probeResult = enc
				if want != "" && want != "auto" && enc != want {
					log.Printf("警告：手动指定编码器 %s 不可用，已兜底为 %s", want, enc)
				} else {
					log.Printf("编码器探测：选用 %s", enc)
				}
				return
			}
			lastErr = fmt.Errorf("%s 试编失败：%s", enc, tail(string(out), 200))
			log.Printf("编码器 %s 不可用：%v", enc, lastErr)
		}
		s.probeErr = fmt.Errorf("没有可用 H264 编码器（NVENC/AMF/QSV/x264 全失败）：%v", lastErr)
	})
	return s.probeResult, s.probeErr
}

func tail(s string, n int) string {
	s = strings.TrimSpace(s)
	if len(s) > n {
		return s[len(s)-n:]
	}
	return s
}

func captureArgs(capture string, p StreamParams) ([]string, string) {
	scale := fmt.Sprintf("scale=%d:%d:force_original_aspect_ratio=decrease:flags=fast_bilinear,pad=%d:%d:(ow-iw)/2:(oh-ih)/2,format=nv12", p.Width, p.Height, p.Width, p.Height)
	switch capture {
	case "testsrc":
		return []string{"-re", "-f", "lavfi", "-i",
			fmt.Sprintf("testsrc2=size=%dx%d:rate=%d", p.Width, p.Height, p.FPS),
			"-vf", "format=nv12"}, "testsrc"
	case "gdigrab":
		args := []string{"-f", "gdigrab", "-framerate", fmt.Sprint(p.FPS), "-draw_mouse", "1"}
		// Match DXGI and the input coordinate system on multi-monitor desktops.
		if w, h := desktopSize(); w > 0 && h > 0 {
			args = append(args, "-offset_x", "0", "-offset_y", "0", "-video_size", fmt.Sprintf("%dx%d", w, h))
		}
		return append(args, "-i", "desktop", "-vf", scale), "gdigrab"
	default: // ddagrab：DXGI Desktop Duplication
		return []string{"-f", "lavfi", "-i",
			fmt.Sprintf("ddagrab=output_idx=0:framerate=%d:draw_mouse=1", p.FPS),
			"-vf", "hwdownload,format=bgra," + scale}, "ddagrab"
	}
}

// detectAudioDevice 找系统声音回环设备。原生 ffmpeg 无 WASAPI loopback 输入；
// 可用路径：virtual-audio-capturer / VB-CABLE 的 CABLE Output / Stereo Mix。
func detectAudioDevice(ffmpeg string, cfg Config) string {
	if cfg.AudioDevice != "" {
		return cfg.AudioDevice
	}
	if runtime.GOOS != "windows" {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	out, _ := hiddenCommandContext(ctx, ffmpeg, "-hide_banner",
		"-list_devices", "true", "-f", "dshow", "-i", "dummy").CombinedOutput()
	text := string(out)
	known := []string{"virtual-audio-capturer", "CABLE Output", "Stereo Mix",
		"立体声混音", "Voicemeeter Out"}
	for _, k := range known {
		for _, line := range strings.Split(text, "\n") {
			if strings.Contains(line, k) {
				if i := strings.Index(line, `"`); i >= 0 {
					if j := strings.Index(line[i+1:], `"`); j >= 0 {
						return line[i+1 : i+1+j]
					}
				}
				return k
			}
		}
	}
	return ""
}

func randomSessionID() uint32 {
	for {
		b := make([]byte, 4)
		_, _ = rand.Read(b)
		if id := binary.LittleEndian.Uint32(b); id != 0 {
			return id
		}
	}
}

func (s *StreamManager) Start(owner net.Conn, p StreamParams) (map[string]any, error) {
	p.normalize()
	if p.Codec != "hevc" {
		p.Codec = "h264"
	}
	capture := strings.ToLower(s.h.cfg.Capture)
	if capture == "auto" {
		if runtime.GOOS == "windows" {
			capture = "dxgi_zero_copy"
		} else {
			capture = "testsrc"
		}
	}

	// Windows 优先尝试原生 D3D11 + Media Foundation 零拷贝 GPU 引擎（支持 HEVC/HDR10 + 0ms forceIDR）
	var nativeEng *nativeVideoEngine
	var nativeInfo nativeEngineInfo
	var ffmpeg, enc string
	if runtime.GOOS == "windows" && (capture == "dxgi_zero_copy" || capture == "ddagrab") {
		eng, info, err := openNativeEngine(p.Width, p.Height, p.FPS, p.BitrateKbps, p.Codec == "hevc", p.HDR)
		if err == nil {
			nativeEng = eng
			nativeInfo = info
			enc = info.Encoder
			capture = "dxgi_zero_copy"
		} else {
			log.Printf("原生 GPU 引擎不可用（%v），自动降级 ffmpeg 管线", err)
			capture = "ddagrab"
		}
	}
	if nativeEng == nil {
		ffmpeg = findFFmpeg(s.h.cfg)
		if ffmpeg == "" {
			return nil, fmt.Errorf("原生 GPU 引擎与 ffmpeg 均不可用，无法开始串流")
		}
		var err error
		enc, err = s.probeEncoder(ffmpeg)
		if err != nil {
			return nil, err
		}
		nativeInfo = nativeEngineInfo{Codec: "h264", HDR: false, Encoder: enc}
	} else {
		ffmpeg = findFFmpeg(s.h.cfg) // 音频 Opus 编码仍使用 ffmpeg（无则仅视频）
	}

	s.mu.Lock()
	if s.running {
		s.mu.Unlock()
		if nativeEng != nil {
			nativeEng.Close()
		}
		return nil, fmt.Errorf("串流已在进行中，请先停止后再重新开始")
	}
	ctx, cancel := context.WithCancel(context.Background())
	s.running = true
	s.sessionID = randomSessionID()
	s.owner = owner
	s.videoDst, s.audioDst = nil, nil // 等手机 ping 登记后才推媒体
	s.params = p
	s.encoderActual = enc
	s.codecActual = nativeInfo.Codec
	s.hdrActual = nativeInfo.HDR
	s.nativeEng = nativeEng
	s.startedAt = time.Now()
	s.lastKeyframe, s.lastIDR, s.paceNext = time.Time{}, s.startedAt, time.Time{}
	s.videoCancel = nil
	s.cancel = cancel
	sessionID := s.sessionID
	s.captureActual = capture
	s.mu.Unlock()

	if nativeEng != nil {
		go s.nativeVideoLoop(ctx, nativeEng)
	} else {
		go s.videoLoop(ctx, ffmpeg, enc, capture, p)
	}
	audioNote := "音频未启用"
	if p.Audio && s.h.cfg.AudioEnabled && ffmpeg != "" {
		audioNote = s.startAudio(ctx, ffmpeg, capture, p)
	} else if p.Audio && s.h.cfg.AudioEnabled && ffmpeg == "" {
		audioNote = "未检测到 ffmpeg，暂仅传输视频"
	}
	s.mu.Lock()
	if sessionID == s.sessionID {
		s.audioActual = audioNote
		capture = s.captureActual
	}
	s.mu.Unlock()

	log.Printf("开始推流：%dx%d@%d %dkbps codec=%s hdr=%v 编码器=%s 捕获=%s 音频=%s session=%d",
		p.Width, p.Height, p.FPS, p.BitrateKbps, nativeInfo.Codec, nativeInfo.HDR, enc, capture, audioNote, sessionID)
	return map[string]any{
		"type": "stream_started", "session_id": sessionID,
		"width": p.Width, "height": p.Height, "fps": p.FPS,
		"bitrate_kbps": p.BitrateKbps, "codec": nativeInfo.Codec, "hdr": nativeInfo.HDR,
		"encoder": enc, "capture": capture,
		"audio": map[string]any{"sample_rate": 48000, "channels": 2,
			"frame_ms": p.AudioFrameMs, "device": audioNote},
		"cursor":  cursorStreamFraction(p),
		"message": "串流已开始：" + enc + " (" + nativeInfo.Codec + ")",
	}, nil
}

// nativeVideoLoop 从原生 D3D11 + Media Foundation GPU 引擎零拷贝拉取完整 AnnexB 帧发往手机。
func (s *StreamManager) nativeVideoLoop(ctx context.Context, first *nativeVideoEngine) {
	eng := first
	buf := make([]byte, 4<<20) // 4MB 单帧缓冲
	for {
		s.mu.Lock()
		if ctx.Err() != nil {
			s.mu.Unlock()
			if eng != nil {
				eng.Close()
			}
			return
		}
		vctx, vcancel := context.WithCancel(ctx)
		s.videoCancel = vcancel
		s.nativeEng = eng
		p := s.params
		s.mu.Unlock()

		for vctx.Err() == nil {
			n, flags, tsMs := eng.ReadFrame(buf, 50)
			if n > 0 {
				frame := make([]byte, n)
				copy(frame, buf[:n])
				s.sendVideo(flags, s.frameID.Add(1), tsMs, frame)
				s.frames.Add(1)
			} else if n < 0 {
				break
			}
		}
		restarting := vctx.Err() != nil && ctx.Err() == nil
		vcancel()
		eng.Close()
		s.mu.Lock()
		if s.nativeEng == eng {
			s.nativeEng = nil
		}
		s.mu.Unlock()
		if ctx.Err() != nil {
			return
		}
		if restarting {
			// 分辨率或帧率变化：平滑重建原生引擎
			s.mu.Lock()
			p = s.params
			s.mu.Unlock()
			newEng, info, err := openNativeEngine(p.Width, p.Height, p.FPS, p.BitrateKbps, p.Codec == "hevc", p.HDR)
			if err == nil {
				eng = newEng
				s.mu.Lock()
				s.codecActual = info.Codec
				s.hdrActual = info.HDR
				s.encoderActual = info.Encoder
				s.mu.Unlock()
				log.Printf("原生 GPU 引擎已按新参数重建：%dx%d@%d %dkbps", p.Width, p.Height, p.FPS, p.BitrateKbps)
				continue
			}
			log.Printf("重建原生 GPU 引擎失败：%v", err)
		}
		if owner := s.stopIf("原生视频管线退出", ctx, nil); owner != nil {
			owner.Close()
		}
		return
	}
}

// videoLoop 管理视频 ffmpeg 进程：ddagrab 快速失败降级 gdigrab；
// request_idr 通过取消当前进程重启管线实现（新进程首帧即 IDR+SPS/PPS）。
func (s *StreamManager) videoLoop(ctx context.Context, ffmpeg, enc, capture string, p StreamParams) {
	allowFallback := capture == "ddagrab"
	for {
		s.mu.Lock()
		if ctx.Err() != nil {
			s.mu.Unlock()
			return
		}
		p = s.params
		vctx, vcancel := context.WithCancel(ctx)
		s.videoCancel = vcancel
		s.mu.Unlock()
		start := time.Now()
		err := s.runVideoOnce(vctx, ffmpeg, enc, capture, p)
		// Inspect the reason before calling our own cleanup function.
		restarting := vctx.Err() != nil
		vcancel()
		if ctx.Err() != nil {
			return
		}
		if restarting {
			// 被 request_idr 取消：重启管线出 IDR
			log.Printf("重启视频管线（请求关键帧或调整画质）")
			continue
		}
		log.Printf("ffmpeg 视频进程退出：%v", err)
		if allowFallback && time.Since(start) < 3*time.Second {
			log.Printf("ddagrab 捕获失败，自动降级 gdigrab 重试")
			capture = "gdigrab"
			allowFallback = false
			s.mu.Lock()
			if ctx.Err() == nil {
				s.captureActual = capture
			}
			s.mu.Unlock()
			continue
		}
		// Stop only the failed session. The client must also leave its read loop.
		if owner := s.stopIf("视频管线退出", ctx, nil); owner != nil {
			owner.Close()
		}
		return
	}
}

func (s *StreamManager) runVideoOnce(ctx context.Context, ffmpeg, enc, capture string, p StreamParams) error {
	args := []string{"-hide_banner", "-loglevel", "warning",
		"-fflags", "nobuffer", "-flags", "low_delay"}
	capArgs, _ := captureArgs(capture, p)
	args = append(args, capArgs...)
		// 不用 -r 做 CFR 帧率转换（vsync 会攒帧等调度）：抓屏端已按 FPS 出帧，
	// passthrough 抓到一帧编码一帧；flush_packets 让每帧立即进管道。
	args = append(args, "-fps_mode", "passthrough", "-an")
	args = append(args, encoderArgs(enc, p)...)
	args = append(args, "-flush_packets", "1", "-f", "h264", "pipe:1")
	cmd := hiddenCommandContext(ctx, ffmpeg, args...)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		return err
	}
	s.pumpH264(stdout)
	if err := cmd.Wait(); err != nil {
		return fmt.Errorf("%v %s", err, tail(stderr.String(), 300))
	}
	return nil
}

// RequestIDR：原生 GPU 引擎直接通过 ICodecAPI 0ms 瞬发 IDR（零中断）；
// ffmpeg 兜底管线仅在超过 2 秒无关键帧时才重启。
func (s *StreamManager) RequestIDR() {
	s.mu.Lock()
	if !s.running {
		s.mu.Unlock()
		return
	}
	if s.nativeEng != nil {
		if time.Since(s.lastIDR) < 300*time.Millisecond {
			s.mu.Unlock()
			return
		}
		s.lastIDR = time.Now()
		eng := s.nativeEng
		s.mu.Unlock()
		eng.ForceIDR()
		return
	}
	defer s.mu.Unlock()
	if time.Since(s.lastIDR) < 4*time.Second {
		return
	}
	if !s.lastKeyframe.IsZero() && time.Since(s.lastKeyframe) < 2*time.Second {
		return
	}
	s.lastIDR = time.Now()
	log.Printf("长时间无关键帧，重启视频管线请求 IDR")
	if s.videoCancel != nil {
		s.videoCancel()
	}
}

func (s *StreamManager) startAudio(ctx context.Context, ffmpeg, capture string, p StreamParams) string {
	var input []string
	var note string
	var stdinReader io.ReadCloser
	if capture == "testsrc" {
		input = []string{"-re", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"}
		note = "自测正弦音"
	} else {
		// Windows 优先使用原生 WASAPI Loopback 捕获默认播放设备的真实系统声音，
		// 无需安装虚拟声卡或启用立体声混音，也不与 VB-CABLE 手机麦克风冲突。
		if runtime.GOOS == "windows" && s.h.cfg.AudioDevice == "" {
			if lb, err := startWASAPILoopback(ctx); err == nil {
				input = []string{
					"-f", lb.sampleFormat,
					"-ar", fmt.Sprint(lb.sampleRate),
					"-ac", fmt.Sprint(lb.channels),
					"-i", "pipe:0",
				}
				stdinReader = lb.reader
				note = fmt.Sprintf("WASAPI系统回环(%dHz/%dch)", lb.sampleRate, lb.channels)
			} else {
				log.Printf("WASAPI 回环初始化失败（%v），尝试 dshow 回环设备兜底", err)
			}
		}
		if len(input) == 0 {
			dev := detectAudioDevice(ffmpeg, s.h.cfg)
			if dev == "" {
				log.Printf("未检测到系统音频回环设备，将仅传输视频")
				return "无音频回环设备，仅视频"
			}
			input = []string{"-f", "dshow", "-i", "audio=" + dev}
			note = dev
		}
	}
	args := []string{"-hide_banner", "-loglevel", "warning", "-fflags", "nobuffer"}
	args = append(args, input...)
	args = append(args, "-vn", "-c:a", "libopus", "-b:a", "128k",
		"-ar", "48000", "-ac", "2",
		"-frame_duration", fmt.Sprint(p.AudioFrameMs),
		"-application", "lowdelay", "-f", "ogg",
		"-page_duration", fmt.Sprint(p.AudioFrameMs*1000), "-flush_packets", "1", "pipe:1")
	cmd := hiddenCommandContext(ctx, ffmpeg, args...)
	if stdinReader != nil {
		cmd.Stdin = stdinReader
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		if stdinReader != nil {
			stdinReader.Close()
		}
		return "音频启动失败：" + err.Error()
	}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		if stdinReader != nil {
			stdinReader.Close()
		}
		return "音频启动失败：" + err.Error()
	}
	go func() {
		defer func() {
			if stdinReader != nil {
				stdinReader.Close()
			}
		}()
		s.pumpOggOpus(stdout, p.AudioFrameMs)
		if err := cmd.Wait(); err != nil && ctx.Err() == nil {
			log.Printf("ffmpeg 音频进程退出：%v %s", err, tail(stderr.String(), 300))
		}
	}()
	return note
}

// Reconfigure 实时改帧率/分辨率/码率：更新参数并重启视频管线（约数百毫秒），
// 会话/UDP 登记/音频不动，手机不断开。
func (s *StreamManager) Reconfigure(p StreamParams) (map[string]any, error) {
	s.mu.Lock()
	if !s.running {
		s.mu.Unlock()
		return nil, fmt.Errorf("串流未在进行中")
	}
	cur := s.params
	onlyBitrate := (p.Width <= 0 || p.Width == cur.Width) &&
		(p.Height <= 0 || p.Height == cur.Height) &&
		(p.FPS <= 0 || p.FPS == cur.FPS) && p.BitrateKbps > 0
	if p.Width > 0 {
		cur.Width = p.Width
	}
	if p.Height > 0 {
		cur.Height = p.Height
	}
	if p.FPS > 0 {
		cur.FPS = p.FPS
	}
	if p.BitrateKbps > 0 {
		cur.BitrateKbps = p.BitrateKbps
	}
	cur.normalize()
	s.params = cur
	s.paceNext = time.Time{}
	eng := s.nativeEng
	vc := s.videoCancel
	s.mu.Unlock()
	log.Printf("实时调整推流：%dx%d@%d %dkbps", cur.Width, cur.Height, cur.FPS, cur.BitrateKbps)
	if eng != nil && onlyBitrate {
		// 原生 GPU 引擎 0ms 动态调整码率，不断流、不重启
		eng.SetBitrate(cur.BitrateKbps)
	} else if vc != nil {
		vc()
	}
	return map[string]any{
		"type": "stream_reconfigured", "width": cur.Width,
		"height": cur.Height, "fps": cur.FPS, "bitrate_kbps": cur.BitrateKbps,
		"cursor": cursorStreamFraction(cur),
	}, nil
}

func (s *StreamManager) Stop(reason string) {
	s.stopIf(reason, nil, nil)
}

// Match and cancel under the same lock so a stale handler cannot stop a new session.
func (s *StreamManager) stopIf(reason string, ctx context.Context, conn net.Conn) net.Conn {
	s.mu.Lock()
	if !s.running || (ctx != nil && ctx.Err() != nil) || (conn != nil && s.owner != conn) {
		s.mu.Unlock()
		return nil
	}
	owner := s.owner
	if s.cancel != nil {
		s.cancel()
	}
	s.running = false
	s.sessionID = 0
	s.owner = nil
	s.videoDst, s.audioDst = nil, nil
	s.lastKeyframe, s.lastIDR, s.paceNext = time.Time{}, time.Time{}, time.Time{}
	s.mu.Unlock()
	s.cacheMu.Lock()
	s.pktCache = nil
	s.pktOrder = nil
	s.cacheMu.Unlock()
	log.Printf("停止推流：%s", reason)
	s.h.input.ReleaseAll()
	restoreDesktopResolution()
	return owner
}

func (s *StreamManager) Status() map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := map[string]any{
		"running": s.running, "encoder": s.encoderActual,
		"capture": s.captureActual, "audio": s.audioActual,
		"frames": s.frames.Load(), "audio_packets": s.audioPkts.Load(),
		"bytes_sent": s.bytesSent.Load(),
	}
	if s.running {
		st["session_id"] = s.sessionID
		st["width"] = s.params.Width
		st["height"] = s.params.Height
		st["fps"] = s.params.FPS
		st["bitrate_kbps"] = s.params.BitrateKbps
		st["uptime_sec"] = int(time.Since(s.startedAt).Seconds())
		if s.videoDst != nil {
			st["client_video_udp"] = s.videoDst.String()
		}
		if s.audioDst != nil {
			st["client_audio_udp"] = s.audioDst.String()
		}
	}
	return st
}

// ---- UDP ping 登记 + 媒体发送（A 路包格式） ----

func (h *Host) mediaReadLoop(conn *net.UDPConn, kind string) {
	buf := make([]byte, 2048)
	for {
		n, addr, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if n < 8 || buf[0] != 'M' || buf[2] != protocolVersion {
			continue
		}
		if buf[3]&flagNack != 0 {
			if kind == "视频" && buf[1] == 'V' {
				h.stream.handleNack(buf[:n], addr)
			}
			continue
		}
		if buf[3]&flagPing == 0 {
			continue
		}
		session := binary.LittleEndian.Uint32(buf[4:8])
		s := h.stream
		s.mu.Lock()
		ok := s.running && session != 0 && session == s.sessionID
		if ok {
			if kind == "视频" && buf[1] == 'V' {
				s.videoDst = addr
			} else if kind == "音频" && buf[1] == 'A' {
				s.audioDst = addr
			} else {
				ok = false
			}
		}
		s.mu.Unlock()
		if ok { // 回送一个 ping 包作确认（手机端忽略即可）
			pong := make([]byte, n)
			copy(pong, buf[:n])
			_, _ = conn.WriteToUDP(pong, addr)
		}
	}
}

func (s *StreamManager) sendVideo(flags byte, frameID, tsMs uint32, au []byte) {
	s.mu.Lock()
	dst, session, maxFrag := s.videoDst, s.sessionID, s.params.MaxFrag
	bitrateKbps := s.params.BitrateKbps
	if flags&flagKeyframe != 0 {
		s.lastKeyframe = time.Now()
	}
	s.mu.Unlock()
	if dst == nil || session == 0 {
		return // 手机还没 ping 登记，不推媒体
	}
	// Pacing：小帧（≤16片）直接发完零等待；超大关键帧每 12 包小平滑（≤2ms），
	// 配合 Windows timeBeginPeriod(1) 避免 15.6ms 定时器拖慢整帧发包。
	rate := float64(bitrateKbps) * 1000 / 8 * 4 // 字节/秒
	if rate < 400_000 {
		rate = 400_000
	}
	pkts := buildVideoPackets(session, flags, frameID, tsMs, au, maxFrag)
	s.cachePackets(frameID, pkts)
	needPace := len(pkts) > 16
	paceNext := time.Now()
	for i, pkt := range pkts {
		if needPace && i > 0 && i%12 == 0 {
			if wait := time.Until(paceNext); wait > 0 {
				if wait > 2*time.Millisecond {
					wait = 2 * time.Millisecond
				}
				time.Sleep(wait)
			}
		}
		if _, err := s.h.videoUDP.WriteToUDP(pkt, dst); err == nil {
			s.bytesSent.Add(uint64(len(pkt)))
		}
		if needPace {
			now := time.Now()
			if paceNext.Before(now.Add(-10 * time.Millisecond)) {
				paceNext = now
			}
			paceNext = paceNext.Add(time.Duration(float64(len(pkt)) / rate * float64(time.Second)))
		}
	}
}

// buildVideoPackets 按 A 路格式组视频分片包（纯函数，便于单测）。
func buildVideoPackets(session uint32, flags byte, frameID, tsMs uint32, au []byte, maxFrag int) [][]byte {
	if maxFrag <= 0 || maxFrag > mediaPayloadMax {
		maxFrag = mediaPayloadMax
	}
	fragCount := (len(au) + maxFrag - 1) / maxFrag
	if fragCount == 0 {
		fragCount = 1
	}
	pkts := make([][]byte, 0, fragCount+fragCount/fecGroupSize+1)
	for i := 0; i < fragCount; i++ {
		start := i * maxFrag
		end := min(start+maxFrag, len(au))
		chunk := au[start:end]
		pkt := make([]byte, videoHeaderLen+len(chunk))
		pkt[0], pkt[1], pkt[2], pkt[3] = 'M', 'V', protocolVersion, flags
		binary.LittleEndian.PutUint32(pkt[4:8], session)
		binary.LittleEndian.PutUint32(pkt[8:12], frameID)
		binary.LittleEndian.PutUint16(pkt[12:14], uint16(i))
		binary.LittleEndian.PutUint16(pkt[14:16], uint16(fragCount))
		binary.LittleEndian.PutUint32(pkt[16:20], tsMs)
		binary.LittleEndian.PutUint16(pkt[20:22], uint16(len(chunk)))
		copy(pkt[videoHeaderLen:], chunk)
		pkts = append(pkts, pkt)
	}
	// Reed-Solomon RS(k+2, k) FEC：每组 8 片生成 2 个校验包（P0/P1），
	// 手机端同组任意丢 1 片或连续丢 2 片均可 0 延迟当场闭式恢复。
	// 校验包头：flags|flagParity|flagRsFec，frag_index=(校验序号<<8)|组号，
	// 20:22=校验负载长，22:24=该组最后一片原始长度。
	if fragCount >= 2 {
		for g := 0; g*fecGroupSize < fragCount; g++ {
			start := g * fecGroupSize
			end := min(start+fecGroupSize, fragCount)
			shards := make([][]byte, end-start)
			for i := start; i < end; i++ {
				shards[i-start] = pkts[i][videoHeaderLen:]
			}
			p0, p1 := rsEncode2(shards)
			lastOrigLen := uint16(len(shards[len(shards)-1]))
			for pIdx, par := range [][]byte{p0, p1} {
				pkt := make([]byte, videoHeaderLen+len(par))
				pkt[0], pkt[1], pkt[2], pkt[3] = 'M', 'V', protocolVersion, flags|flagParity|flagRsFec
				binary.LittleEndian.PutUint32(pkt[4:8], session)
				binary.LittleEndian.PutUint32(pkt[8:12], frameID)
				binary.LittleEndian.PutUint16(pkt[12:14], uint16((pIdx<<8)|g))
				binary.LittleEndian.PutUint16(pkt[14:16], uint16(fragCount))
				binary.LittleEndian.PutUint32(pkt[16:20], tsMs)
				binary.LittleEndian.PutUint16(pkt[20:22], uint16(len(par)))
				binary.LittleEndian.PutUint16(pkt[22:24], lastOrigLen)
				copy(pkt[videoHeaderLen:], par)
				pkts = append(pkts, pkt)
			}
		}
	}
	return pkts
}

func (s *StreamManager) sendAudio(opus []byte, tsSamples uint32, durationSamples int) {
	s.mu.Lock()
	dst, session := s.audioDst, s.sessionID
	s.mu.Unlock()
	if dst == nil || session == 0 {
		return
	}
	pkt := buildAudioPacket(session, s.audioSeq.Add(1), tsSamples, opus, durationSamples)
	if _, err := s.h.audioUDP.WriteToUDP(pkt, dst); err == nil {
		s.bytesSent.Add(uint64(len(pkt)))
		s.audioPkts.Add(1)
	}
}

// buildAudioPacket 按 A 路格式组音频包（纯函数，便于单测）。
func buildAudioPacket(session, seq, tsSamples uint32, opus []byte, durationSamples int) []byte {
	pkt := make([]byte, audioHeaderLen+len(opus))
	pkt[0], pkt[1], pkt[2], pkt[3] = 'M', 'A', protocolVersion, 0
	binary.LittleEndian.PutUint32(pkt[4:8], session)
	binary.LittleEndian.PutUint32(pkt[8:12], seq)
	binary.LittleEndian.PutUint32(pkt[12:16], tsSamples)
	binary.LittleEndian.PutUint16(pkt[16:18], uint16(len(opus)))
	binary.LittleEndian.PutUint16(pkt[18:20], uint16(durationSamples))
	copy(pkt[audioHeaderLen:], opus)
	return pkt
}

// ---- H264 AnnexB -> AU ----

func (s *StreamManager) pumpH264(r io.Reader) {
	// 严格按 AnnexB 起始码切分完整 NAL 并组装 AU：绝不做超时截断（旧版
	// idleFlush 在大关键帧写入间隙超过 10ms 时会把 IDR 拦腰砍断导致花屏）。
	reader := bufio.NewReaderSize(r, 256*1024)
	chunk := make([]byte, 64*1024)
	buf := make([]byte, 0, 256*1024)
	var au bytes.Buffer
	auHasSlice, auKey, auConfig := false, false, false
	flush := func() {
		if au.Len() == 0 {
			return
		}
		var flags byte
		if auKey {
			flags |= flagKeyframe
		}
		if auConfig {
			flags |= flagConfig
		}
		s.mu.Lock()
		ts := uint32(time.Since(s.startedAt).Milliseconds())
		s.mu.Unlock()
		s.sendVideo(flags, s.frameID.Add(1), ts, au.Bytes())
		s.frames.Add(1)
		au.Reset()
		auHasSlice, auKey, auConfig = false, false, false
	}
	flushTail := func() {
		if start, startLen := findStartCode(buf, 0); start >= 0 {
			nal := buf[start+startLen:]
			for len(nal) > 0 && nal[len(nal)-1] == 0 {
				nal = nal[:len(nal)-1]
			}
			if len(nal) > 0 {
				nalType := nal[0] & 0x1F
				if nalType == 5 {
					auKey = true
				}
				if nalType == 7 || nalType == 8 {
					auConfig = true
				}
				au.Write([]byte{0, 0, 0, 1})
				au.Write(nal)
			}
		}
		buf = buf[:0]
		flush()
	}
	for {
		n, err := reader.Read(chunk)
		if n > 0 {
			buf = append(buf, chunk[:n]...)
			for {
				nal, rest, ok := extractNAL(buf)
				if !ok {
					break
				}
				if len(nal) > 0 {
					nalType := nal[0] & 0x1F
					isSlice := nalType == 1 || nalType == 5
					if auHasSlice && (nalType == 9 || nalType == 7 ||
						(isSlice && firstMBInSlice(nal) == 0)) {
						flush()
					}
					au.Write([]byte{0, 0, 0, 1})
					au.Write(nal)
					if isSlice {
						auHasSlice = true
					}
					if nalType == 5 {
						auKey = true
					}
					if nalType == 7 || nalType == 8 {
						auConfig = true
					}
				}
				// 搬移残余字节到 buf 开头，防止底层数组持续扩容占内存
				copy(buf, rest)
				buf = buf[:len(rest)]
			}
			if len(buf) > 8<<20 {
				buf = buf[:0]
			}
		}
		if err != nil {
			flushTail()
			return
		}
	}
}

func extractNAL(buf []byte) (nal, rest []byte, ok bool) {
	start, startLen := findStartCode(buf, 0)
	if start < 0 {
		return nil, buf, false
	}
	next, _ := findStartCode(buf, start+startLen)
	if next < 0 {
		return nil, buf, false
	}
	end := next
	for end > start+startLen && buf[end-1] == 0 {
		end--
	}
	return buf[start+startLen : end], buf[next:], true
}

func findStartCode(buf []byte, from int) (pos, length int) {
	for i := from; i+2 < len(buf); i++ {
		if buf[i] == 0 && buf[i+1] == 0 {
			if buf[i+2] == 1 {
				return i, 3
			}
			if i+3 < len(buf) && buf[i+2] == 0 && buf[i+3] == 1 {
				return i, 4
			}
		}
	}
	return -1, 0
}

func firstMBInSlice(nal []byte) int {
	if len(nal) < 2 {
		return -1
	}
	rbsp := make([]byte, 0, len(nal)-1)
	zeros := 0
	for _, b := range nal[1:] {
		if zeros >= 2 && b == 3 {
			zeros = 0
			continue
		}
		rbsp = append(rbsp, b)
		if b == 0 {
			zeros++
		} else {
			zeros = 0
		}
	}
	bitPos := 0
	readBit := func() int {
		if bitPos/8 >= len(rbsp) {
			return 0
		}
		bit := (rbsp[bitPos/8] >> (7 - uint(bitPos%8))) & 1
		bitPos++
		return int(bit)
	}
	leadingZeros := 0
	for readBit() == 0 && leadingZeros < 32 {
		leadingZeros++
	}
	value := (1 << leadingZeros) - 1
	for i := 0; i < leadingZeros; i++ {
		value += readBit() << (leadingZeros - 1 - i)
	}
	return value
}

// ---- Ogg Opus -> 裸 Opus 帧 ----

func (s *StreamManager) pumpOggOpus(r io.Reader, frameMs int) {
	reader := bufio.NewReaderSize(r, 64*1024)
	var packet []byte
	skippedHeaders := 0
	duration := 48 * frameMs // 48kHz 下每帧采样数（10ms=480）
	var tsSamples uint32
	for {
		header := make([]byte, 27)
		if _, err := io.ReadFull(reader, header); err != nil {
			return
		}
		if string(header[0:4]) != "OggS" {
			return
		}
		segCount := int(header[26])
		segTable := make([]byte, segCount)
		if _, err := io.ReadFull(reader, segTable); err != nil {
			return
		}
		for _, segLen := range segTable {
			seg := make([]byte, int(segLen))
			if _, err := io.ReadFull(reader, seg); err != nil {
				return
			}
			packet = append(packet, seg...)
			if segLen < 255 {
				if skippedHeaders < 2 {
					skippedHeaders++
				} else if len(packet) > 0 {
					s.sendAudio(packet, tsSamples, duration)
					tsSamples += uint32(duration)
				}
				packet = packet[:0]
			}
		}
	}
}

// cachePackets 缓存近期帧的数据分片（不含校验包），供手机 NACK 重传。
// 局域网 RTT 仅数毫秒，重传恢复远快于等下一关键帧，是治拖影的主力。
func (s *StreamManager) cachePackets(frameID uint32, pkts [][]byte) {
	data := pkts
	for i, pkt := range pkts {
		if pkt[3]&flagParity != 0 {
			data = pkts[:i]
			break
		}
	}
	s.cacheMu.Lock()
	if s.pktCache == nil {
		s.pktCache = map[uint32][][]byte{}
	}
	if _, dup := s.pktCache[frameID]; !dup {
		s.pktOrder = append(s.pktOrder, frameID)
	}
	s.pktCache[frameID] = data
	for len(s.pktOrder) > 240 { // 约 4 秒 @60fps，足够覆盖重传窗口
		delete(s.pktCache, s.pktOrder[0])
		s.pktOrder = s.pktOrder[1:]
	}
	s.cacheMu.Unlock()
}

// handleNack 处理手机丢片重传请求：包头同视频包，负载为缺片位图（bit i=缺第 i 片）。
func (s *StreamManager) handleNack(buf []byte, addr *net.UDPAddr) {
	if len(buf) < videoHeaderLen {
		return
	}
	session := binary.LittleEndian.Uint32(buf[4:8])
	frameID := binary.LittleEndian.Uint32(buf[8:12])
	payloadLen := int(binary.LittleEndian.Uint16(buf[20:22]))
	if payloadLen <= 0 || videoHeaderLen+payloadLen > len(buf) || payloadLen > 64 {
		return
	}
	s.mu.Lock()
	ok := s.running && session != 0 && session == s.sessionID
	dst := s.videoDst
	s.mu.Unlock()
	if !ok || dst == nil || !dst.IP.Equal(addr.IP) || dst.Port != addr.Port {
		return // 只给已登记的手机地址重传
	}
	s.cacheMu.Lock()
	pkts := s.pktCache[frameID]
	s.cacheMu.Unlock()
	if pkts == nil {
		return
	}
	bitmap := buf[videoHeaderLen : videoHeaderLen+payloadLen]
	for i := 0; i < len(pkts) && i < payloadLen*8; i++ {
		if bitmap[i/8]&(1<<uint(i%8)) != 0 {
			if _, err := s.h.videoUDP.WriteToUDP(pkts[i], addr); err == nil {
				s.nackResent.Add(1)
				s.bytesSent.Add(uint64(len(pkts[i])))
			}
		}
	}
}

// contentRect 计算桌面画面在串流帧中的实际区域（等比缩放+黑边填充后）。
// 返回内容区左上角与宽高（串流坐标）。桌面尺寸未知时退化为整帧。
func contentRect(p StreamParams) (padX, padY, contentW, contentH float64) {
	dw, dh := desktopSize()
	if dw <= 0 || dh <= 0 {
		return 0, 0, float64(p.Width), float64(p.Height)
	}
	scale := min(float64(p.Width)/float64(dw), float64(p.Height)/float64(dh))
	contentW, contentH = float64(dw)*scale, float64(dh)*scale
	return (float64(p.Width) - contentW) / 2, (float64(p.Height) - contentH) / 2,
		contentW, contentH
}

// cursorStreamFraction 当前光标位置换算为串流帧分数坐标，供手机虚拟光标对齐。
func cursorStreamFraction(p StreamParams) map[string]any {
	cx, cy, ok := cursorPos01()
	if !ok {
		return map[string]any{"x": 0.5, "y": 0.5}
	}
	padX, padY, cw, ch := contentRect(p)
	dw, dh := desktopSize()
	return map[string]any{
		"x":         (padX + cx*cw) / float64(p.Width),
		"y":         (padY + cy*ch) / float64(p.Height),
		"desktop_w": dw, "desktop_h": dh,
	}
}

func (s *StreamManager) paramsSnapshot() StreamParams {
	s.mu.Lock()
	defer s.mu.Unlock()
	p := s.params
	p.normalize()
	return p
}
