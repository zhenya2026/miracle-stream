// 奇迹串流 · 电脑端主机程序（两端自研协议，不依赖星核/Sunshine/Moonlight）
//
// 构建路线：Go 单 exe（无 cgo，Mac/Linux 可交叉编译 Windows）+ 外置 ffmpeg
// 做屏幕捕获与硬件编码。编码器厂商无关：NVENC / AMF / QSV 自动探测试编，
// libx264 软件兜底，配置可手动指定。协议见 PROTOCOL.md。
package main

import (
	"bufio"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	protocolVersion = 1
	defaultControl  = 48990 // TCP 控制
	defaultVideo    = 48991 // UDP 视频（A 路协议）
	defaultAudio    = 48992 // UDP 音频（A 路协议）
	defaultDiscover = 48995 // UDP 局域网发现（48993/48994 是手机端本地口）
	defaultWeb      = 48996 // 本机网页界面（仅 127.0.0.1）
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

// setupLogging 把日志同时写到控制台和 exe 同目录 miracle-host.log，
// 双击闪退时也能事后看日志定位。
func setupLogging() string {
	logPath := filepath.Join(exeDir(), "miracle-host.log")
	f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		// 同目录不可写（如放在只读位置）时退到临时目录
		logPath = filepath.Join(os.TempDir(), "miracle-host.log")
		f, err = os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
		if err != nil {
			return ""
		}
	}
	log.SetOutput(io.MultiWriter(os.Stdout, f))
	return logPath
}

// waitKey 启动失败时停住窗口等用户按键，避免双击一闪而过看不到原因。
// 设置环境变量 MIRACLE_HOST_NO_PAUSE=1 可跳过（自动化/服务方式运行）。
func waitKey() {
	if os.Getenv("MIRACLE_HOST_NO_PAUSE") == "1" {
		return
	}
	fmt.Println()
	fmt.Print("按回车键关闭窗口……")
	_, err := bufio.NewReader(os.Stdin).ReadString('\n')
	if err != nil {
		// stdin 不是终端（无输入）时至少停留一会儿让用户看清
		time.Sleep(2 * time.Second) // 无控制台（托盘模式）不长时间挂住
	}
}

// fatalPause 打印中文错误原因、写日志、等按键后再退出，绝不闪退。
func fatalPause(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	fmt.Println("==============================================")
	fmt.Println(" 奇迹串流主机启动失败")
	fmt.Println(" 原因：" + msg)
	fmt.Println(" 详细日志见同目录 miracle-host.log")
	fmt.Println("==============================================")
	log.Printf("启动失败：%s", msg)
	fatalNotify(msg) // 无控制台时弹框提示，不静默退出
	waitKey()
	os.Exit(1)
}

// safeGo 启动带 panic recover 的 goroutine，单个子系统崩溃不拖垮整个程序。
func safeGo(name string, fn func()) {
	go func() {
		defer func() {
			if r := recover(); r != nil {
				log.Printf("%s 发生异常（已恢复，程序继续运行）：%v\n%s", name, r, debug.Stack())
			}
		}()
		fn()
	}()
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
			// 配置损坏也不能换令牌：尽量把旧 token 抢救回来，
			// 否则已配对手机全部被拒绝、被迫重新配对。
			if m := regexp.MustCompile(`"token"\s*:\s*"([0-9a-fA-F]{8,})"`).FindSubmatch(data); m != nil {
				cfg.Token = string(m[1])
				log.Printf("已从损坏配置中恢复原配对令牌")
			}
		}
	}
	// 端口迁移：旧版 47990 段紧贴 Sunshine/星核端口段（47984/47989/47998/
	// 47999/48000/48010），共存时冲突。旧默认端口自动迁到 48990 段，
	// 用户自定义的其他端口不动。
	for _, m := range []struct {
		p        *int
		old, new int
	}{
		{&cfg.ControlPort, 47990, 48990}, {&cfg.VideoPort, 47991, 48991},
		{&cfg.AudioPort, 47992, 48992}, {&cfg.DiscoveryPort, 47995, 48995},
		{&cfg.WebPort, 47996, 48996},
	} {
		if *m.p == m.old {
			*m.p = m.new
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
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	data, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(path, data, 0o600); err != nil {
		log.Printf("保存配置失败：%v", err)
	}
}

// stableConfigPath 配对令牌等配置的固定存放位置（%APPDATA%\MiracleStream\），
// 与 exe 所在目录无关。旧版配置放 exe 同目录，用户从微信文件目录/桌面等
// 不同位置运行新版时读不到旧配置、令牌被重新生成，已配对手机全部被拒绝。
func stableConfigPath() string {
	dir, err := os.UserConfigDir()
	if err != nil || dir == "" {
		home, _ := os.UserHomeDir()
		dir = filepath.Join(home, ".config")
	}
	return filepath.Join(dir, "MiracleStream", "miracle-host.json")
}

// resolveConfigPath 决定实际读写配置：显式 -config 优先；否则用固定位置，
// 固定位置还没有时把 exe 同目录的旧配置迁移过去（保留原令牌）。
func resolveConfigPath(explicit string) string {
	if explicit != "" {
		return explicit
	}
	stable := stableConfigPath()
	if _, err := os.Stat(stable); err == nil {
		return stable
	}
	legacy := filepath.Join(exeDir(), "miracle-host.json")
	if data, err := os.ReadFile(legacy); err == nil && len(data) > 0 {
		_ = os.MkdirAll(filepath.Dir(stable), 0o755)
		if err := os.WriteFile(stable, data, 0o600); err == nil {
			log.Printf("已把旧配置迁移到固定位置：%s（配对令牌不变）", stable)
			return stable
		}
		log.Printf("迁移旧配置失败，继续使用 exe 同目录配置：%s", legacy)
		return legacy
	}
	return stable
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
	log.SetFlags(log.LstdFlags)
	logPath := setupLogging()
	defer func() {
		if r := recover(); r != nil {
			fmt.Println("==============================================")
			fmt.Println(" 奇迹串流主机发生异常")
			fmt.Printf(" 原因：%v\n", r)
			fmt.Println(" 详细日志见同目录 miracle-host.log，请把该文件发给开发者定位")
			fmt.Println("==============================================")
			log.Printf("panic 已捕获：%v\n%s", r, debug.Stack())
			waitKey()
			os.Exit(1)
		}
	}()
	if logPath != "" {
		log.Printf("奇迹串流主机启动，日志文件：%s", logPath)
	}
	cfgFlag := flag.String("config", "", "配置文件路径（默认 %APPDATA%\\MiracleStream\\miracle-host.json，固定位置与 exe 目录无关）")
	encoderFlag := flag.String("encoder", "", "编码器 auto|h264_nvenc|h264_amf|h264_qsv|libx264")
	captureFlag := flag.String("capture", "", "捕获 auto|ddagrab|gdigrab|testsrc")
	shareFlag := flag.String("share-dir", "", "文件传输目录")
	dryPower := flag.Bool("dry-run-power", false, "电源操作仅模拟执行，不实际关机或重启")
	consoleFlag := flag.Bool("console", false, "显示控制台窗口（默认托盘常驻，无终端窗口）")
	flag.Parse()
	if *consoleFlag {
		showConsole()
	}

	cfgPath := resolveConfigPath(*cfgFlag)
	log.Printf("配置文件：%s", cfgPath)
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
	if *cfgFlag == "" {
		// 同步一份到 exe 同目录：回退旧版运行时也能读到同一令牌
		legacy := filepath.Join(exeDir(), "miracle-host.json")
		if legacy != cfgPath {
			saveConfig(legacy, cfg)
		}
	}
	if err := os.MkdirAll(cfg.ShareDir, 0o755); err != nil {
		log.Printf("创建共享目录失败：%v", err)
	}

	hostname, _ := os.Hostname()
	h := &Host{cfg: cfg, cfgPath: cfgPath, name: hostname,
		fails: make(map[string]*failInfo)}
	killOldInstances(cfg) // 单实例：双击新版自动结束旧进程
	h.input = NewInputInjector(h)
	h.stream = NewStreamManager(h)

	// UDP 媒体口：视频 48991 / 音频 48992 分开（A 路协议），
	// 手机先 ping，主机把媒体回送到 ping 源地址，收到正确 session 前不推
	for _, m := range []struct {
		port int
		dst  **net.UDPConn
		kind string
	}{{cfg.VideoPort, &h.videoUDP, "视频"}, {cfg.AudioPort, &h.audioUDP, "音频"}} {
		conn, err := net.ListenUDP("udp",
			&net.UDPAddr{IP: net.ParseIP(cfg.Host), Port: m.port})
		if err != nil {
			fatalPause("%s UDP 端口 %d 被占用或无法监听（%v）。多半是主机程序已经在运行，请先关闭旧窗口；或修改 miracle-host.json 中的端口后重试", m.kind, m.port, err)
		}
		_ = conn.SetWriteBuffer(4 << 20) // 发送缓冲调大，配合 pacing 抗突发
		_ = conn.SetReadBuffer(1 << 20)
		*m.dst = conn
		safeGo(m.kind+"媒体接收", func() { h.mediaReadLoop(conn, m.kind) })
	}

	// TCP 控制口
	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", cfg.Host, cfg.ControlPort))
	if err != nil {
		fatalPause("控制 TCP 端口 %d 被占用或无法监听（%v）。多半是主机程序已经在运行，请先关闭旧窗口；或修改 miracle-host.json 中的 control_port 后重试", cfg.ControlPort, err)
	}
	safeGo("控制连接", func() { h.acceptLoop(ln) })

	safeGo("局域网发现", h.discoveryLoop)
	safeGo("Web管理界面", h.serveWeb)

	pin, expiry := h.currentPIN()
	ffmpeg := ensureFFmpeg(cfg)
	fmt.Println("==============================================")
	fmt.Println(" 奇迹串流 · 主机程序已启动（任务栏托盘常驻，无终端窗口）")
	fmt.Printf(" 本机 IP：%s\n", strings.Join(localIPv4s(), " / "))
	fmt.Printf(" 配对码：%s（有效期至 %s，请在手机端输入）\n", pin, expiry.Format("15:04"))
	fmt.Printf(" 持久访问令牌：%s\n", cfg.Token)
	fmt.Printf(" 控制 TCP %d / 视频 UDP %d / 音频 UDP %d / 发现 UDP %d\n",
		cfg.ControlPort, cfg.VideoPort, cfg.AudioPort, cfg.DiscoveryPort)
	fmt.Printf(" Web 管理界面：http://127.0.0.1:%d/（仅限本机访问）\n", cfg.WebPort)
	fmt.Printf(" 文件传输目录：%s\n", cfg.ShareDir)
	if ffmpeg == "" {
		fmt.Println(" 警告：ffmpeg 不可用，串流画面暂不可用（程序保持运行，文件传输、剪贴板与电源管理不受影响）。")
		fmt.Printf(" 请检查网络后重启本程序自动重试，或手动下载 %s 解压后把 bin\\ffmpeg.exe 放到：%s\n", ffmpegDownloadURL, exeDir())
		log.Printf("未检测到 ffmpeg，已提示放置位置：%s", exeDir())
	} else {
		fmt.Printf(" ffmpeg：%s\n", ffmpeg)
		fmt.Printf(" 编码器策略：%s（自动探测 NVENC/AMF/QSV，libx264 作为后备）\n", cfg.Encoder)
	}
	fmt.Printf(" 系统：%s/%s\n", runtime.GOOS, runtime.GOARCH)
	fmt.Println("==============================================")

	// 托盘常驻：无终端窗口，右键菜单（状态页/连接码/开机自启/退出），双击打开状态页。
	// 非 Windows 或托盘失败时退化为阻塞常驻。
	runTray(h)
}
