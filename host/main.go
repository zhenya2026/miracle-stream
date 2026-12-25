// 奇迹串流 · 电脑端主机程序（两端自研协议，不依赖星核/Sunshine/Moonlight）
//
// 构建路线：Go 单 exe（无 cgo，Mac/Linux 可交叉编译 Windows）+ 外置 ffmpeg
// 做屏幕捕获与硬件编码。编码器厂商无关：NVENC / AMF / QSV 自动探测试编，
// libx264 软件兜底，配置可手动指定。协议见 PROTOCOL.md。
package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

const (
	protocolVersion = 1
	defaultControl  = 47990 // TCP 控制
	defaultVideo    = 47991 // UDP 视频（A 路协议）
	defaultAudio    = 47992 // UDP 音频（A 路协议）
	defaultDiscover = 47995 // UDP 局域网发现（47993/47994 是手机端本地口）
	defaultWeb      = 47996 // 本机网页界面（仅 127.0.0.1）
)

type Config struct {
	Host           string `json:"host"`
	ControlPort    int    `json:"control_port"`
	VideoPort      int    `json:"video_port"`
	AudioPort      int    `json:"audio_port"`
	DiscoveryPort  int    `json:"discovery_port"`
	WebPort        int    `json:"web_port"`
	ShareDir       string `json:"share_dir"`
	Token          string `json:"token"`
	Encoder        string `json:"encoder"` // auto|h264_nvenc|h264_amf|h264_qsv|libx264
	Capture        string `json:"capture"` // auto|ddagrab|gdigrab|testsrc（testsrc 仅自测）
	FFmpegPath     string `json:"ffmpeg_path"`
	AudioEnabled   bool   `json:"audio_enabled"`
	AudioDevice    string `json:"audio_device"` // dshow 设备名，空=自动探测
	MicSink        string `json:"mic_sink"`     // pyaudio|file
	MicDevice      string `json:"mic_device"`   // 虚拟声卡输出名，默认 CABLE Input
	MicPython      string `json:"mic_python"`
	MaxUploadBytes int64  `json:"max_upload_bytes"`
	DryRunPower    bool   `json:"dry_run_power"`
	GamepadMode    string `json:"gamepad_mode"` // auto|vigem|keyboard
}

func exeDir() string {
	exe, err := os.Executable()
	if err != nil {
		wd, _ := os.Getwd()
		return wd
	}
	return filepath.Dir(exe)
}

func defaultConfig() Config {
	home, _ := os.UserHomeDir()
	return Config{
		Host:           "0.0.0.0",
		ControlPort:    defaultControl,
		VideoPort:      defaultVideo,
		AudioPort:      defaultAudio,
		DiscoveryPort:  defaultDiscover,
		WebPort:        defaultWeb,
		ShareDir:       filepath.Join(home, "MiracleStreamFiles"),
		Encoder:        "auto",
		Capture:        "auto",
		AudioEnabled:   true,
		MicSink:        "pyaudio",
		MicDevice:      "CABLE Input",
		MicPython:      "python",
		MaxUploadBytes: 2 << 30,
		GamepadMode:    "auto",
	}
}

func loadConfig(path string) Config {
	cfg := defaultConfig()
	if data, err := os.ReadFile(path); err == nil {
		if err := json.Unmarshal(data, &cfg); err != nil {
			log.Printf("配置文件解析失败（%v），按默认配置启动", err)
			cfg = defaultConfig()
		}
	}
	if cfg.ShareDir == "" {
		cfg.ShareDir = defaultConfig().ShareDir
	}
	if cfg.Encoder == "" {
		cfg.Encoder = "auto"
	}
	if cfg.Capture == "" {
		cfg.Capture = "auto"
	}
	if cfg.MicSink == "" {
		cfg.MicSink = "pyaudio"
	}
	if cfg.MicDevice == "" {
		cfg.MicDevice = "CABLE Input"
	}
	if cfg.MicPython == "" {
		cfg.MicPython = "python"
	}
	if cfg.GamepadMode == "" {
		cfg.GamepadMode = "auto"
	}
	if cfg.MaxUploadBytes <= 0 {
		cfg.MaxUploadBytes = 2 << 30
	}
	return cfg
}

func saveConfig(path string, cfg Config) {
	data, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(path, data, 0o600); err != nil {
		log.Printf("保存配置失败：%v", err)
	}
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

// Host 是全局状态：配置、配对 PIN、推流、鉴权失败限速。
type Host struct {
	cfg     Config
	cfgPath string
	name    string

	mu        sync.Mutex
	pin       string
	pinExpiry time.Time
	fails     map[string]*failInfo

	stream   *StreamManager
	videoUDP *net.UDPConn
	audioUDP *net.UDPConn
	input    *InputInjector
}

type failInfo struct {
	count     int
	lockUntil time.Time
}

func (h *Host) newPIN() string {
	// 6 位数字 PIN，10 分钟有效，配对成功或过期后轮换
	b := make([]byte, 4)
	_, _ = rand.Read(b)
	n := (uint32(b[0])<<24 | uint32(b[1])<<16 | uint32(b[2])<<8 | uint32(b[3])) % 1000000
	h.mu.Lock()
	defer h.mu.Unlock()
	h.pin = fmt.Sprintf("%06d", n)
	h.pinExpiry = time.Now().Add(10 * time.Minute)
	return h.pin
}

func (h *Host) currentPIN() (string, time.Time) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.pin == "" || time.Now().After(h.pinExpiry) {
		h.mu.Unlock()
		p := h.newPIN()
		h.mu.Lock()
		return p, h.pinExpiry
	}
	return h.pin, h.pinExpiry
}

func (h *Host) authLocked(ip string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	f := h.fails[ip]
	return f != nil && time.Now().Before(f.lockUntil)
}

func (h *Host) authFailed(ip string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	f := h.fails[ip]
	if f == nil {
		f = &failInfo{}
		h.fails[ip] = f
	}
	f.count++
	if f.count >= 5 {
		f.lockUntil = time.Now().Add(60 * time.Second)
		f.count = 0
	}
}

func (h *Host) authOK(ip string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.fails, ip)
}

func localIPv4s() []string {
	var out []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return out
	}
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := ifc.Addrs()
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip4 := ip.To4(); ip4 != nil {
				out = append(out, ip4.String())
			}
		}
	}
	return out
}

func main() {
	log.SetFlags(log.Ltime)
	cfgFlag := flag.String("config", "", "配置文件路径（默认 exe 同目录 miracle-host.json）")
	encoderFlag := flag.String("encoder", "", "编码器 auto|h264_nvenc|h264_amf|h264_qsv|libx264")
	captureFlag := flag.String("capture", "", "捕获 auto|ddagrab|gdigrab|testsrc")
	shareFlag := flag.String("share-dir", "", "文件传输目录")
	dryPower := flag.Bool("dry-run-power", false, "电源操作仅模拟执行，不实际关机或重启")
	flag.Parse()

	cfgPath := *cfgFlag
	if cfgPath == "" {
		cfgPath = filepath.Join(exeDir(), "miracle-host.json")
	}
	cfg := loadConfig(cfgPath)
	if *encoderFlag != "" {
		cfg.Encoder = *encoderFlag
	}
	if *captureFlag != "" {
		cfg.Capture = *captureFlag
	}
	if *shareFlag != "" {
		cfg.ShareDir = *shareFlag
	}
	if *dryPower {
		cfg.DryRunPower = true
	}
	if cfg.Token == "" {
		cfg.Token = randomHex(8) // 16 位十六进制持久口令，配对后下发手机
	}
	saveConfig(cfgPath, cfg)
	if err := os.MkdirAll(cfg.ShareDir, 0o755); err != nil {
		log.Printf("创建共享目录失败：%v", err)
	}

	hostname, _ := os.Hostname()
	h := &Host{cfg: cfg, cfgPath: cfgPath, name: hostname,
		fails: make(map[string]*failInfo)}
	h.input = NewInputInjector(h)
	h.stream = NewStreamManager(h)

	// UDP 媒体口：视频 47991 / 音频 47992 分开（A 路协议），
	// 手机先 ping，主机把媒体回送到 ping 源地址，收到正确 session 前不推
	for _, m := range []struct {
		port int
		dst  **net.UDPConn
		kind string
	}{{cfg.VideoPort, &h.videoUDP, "视频"}, {cfg.AudioPort, &h.audioUDP, "音频"}} {
		conn, err := net.ListenUDP("udp",
			&net.UDPAddr{IP: net.ParseIP(cfg.Host), Port: m.port})
		if err != nil {
			log.Fatalf("%s UDP 端口 %d 监听失败：%v", m.kind, m.port, err)
		}
		*m.dst = conn
		go h.mediaReadLoop(conn, m.kind)
	}

	// TCP 控制口
	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", cfg.Host, cfg.ControlPort))
	if err != nil {
		log.Fatalf("控制 TCP 端口 %d 监听失败：%v", cfg.ControlPort, err)
	}
	go h.acceptLoop(ln)

	go h.discoveryLoop()
	go h.serveWeb()

	pin, expiry := h.currentPIN()
	ffmpeg := findFFmpeg(cfg)
	fmt.Println("==============================================")
	fmt.Println(" 奇迹串流 · 主机程序已启动（关闭窗口即停止运行）")
	fmt.Printf(" 本机 IP：%s\n", strings.Join(localIPv4s(), " / "))
	fmt.Printf(" 配对码：%s（有效期至 %s，请在手机端输入）\n", pin, expiry.Format("15:04"))
	fmt.Printf(" 持久访问令牌：%s\n", cfg.Token)
	fmt.Printf(" 控制 TCP %d / 视频 UDP %d / 音频 UDP %d / 发现 UDP %d\n",
		cfg.ControlPort, cfg.VideoPort, cfg.AudioPort, cfg.DiscoveryPort)
	fmt.Printf(" Web 管理界面：http://127.0.0.1:%d/（仅限本机访问）\n", cfg.WebPort)
	fmt.Printf(" 文件传输目录：%s\n", cfg.ShareDir)
	if ffmpeg == "" {
		fmt.Println(" 警告：未检测到 ffmpeg，串流功能不可用（文件传输、剪贴板与电源管理不受影响）。")
		fmt.Println(" 请将 ffmpeg.exe 置于本程序所在目录，或将其加入系统 PATH，详见 README.md")
	} else {
		fmt.Printf(" ffmpeg：%s\n", ffmpeg)
		fmt.Printf(" 编码器策略：%s（自动探测 NVENC/AMF/QSV，libx264 作为后备）\n", cfg.Encoder)
	}
	fmt.Printf(" 系统：%s/%s\n", runtime.GOOS, runtime.GOARCH)
	fmt.Println("==============================================")

	select {} // 常驻；Ctrl+C / 关窗口退出
}
