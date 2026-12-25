package main

import (
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// 单实例：双击新版时自动结束旧主机进程，避免端口占用启动失败。
//
// 旧版识别失败的根因：中文 Windows 下 tasklist 输出是 GBK 编码，
// Go 里拿到的字节与 UTF-8 的「电脑主机」永远匹配不上，用户改名
// 「电脑主机.exe」后就认不出来；pid 文件又写在 exe 同目录，
// 新旧 exe 不在同一文件夹（桌面 vs 微信文件目录）时也读不到。
//
// 现在三重确认，任一命中即结束占用端口的进程：
//  1. 行为探针：本机网页界面能返回「奇迹串流」标题/身份接口，
//     证明占端口的就是本程序旧实例（与进程名无关，改名也认）；
//  2. PowerShell 以 UTF-8 查进程名/路径/命令行，含 miracle、
//     电脑主机、奇迹、host 等特征；
//  3. tasklist 原始字节按 GBK 字节序列匹配中文名兜底。
//
// 都不命中才不杀（避免误杀其他软件），并把查到的进程信息写日志。
func killOldInstances(cfg Config) {
	self := os.Getpid()
	pids := map[int]bool{}

	// 1) pid 文件：全局临时目录（与 exe 所在文件夹无关）+ exe 同目录旧位置
	for _, pidPath := range pidFilePaths() {
		if data, err := os.ReadFile(pidPath); err == nil {
			if pid, err := strconv.Atoi(strings.TrimSpace(string(data))); err == nil && pid > 0 && pid != self {
				pids[pid] = true
			}
		}
	}

	// 2) 占用本程序端口的进程（Windows 用 netstat 一次查全部端口）
	portOwners := map[int][]int{} // pid -> 占用的端口
	if runtime.GOOS == "windows" {
		ports := []int{cfg.ControlPort, cfg.VideoPort, cfg.AudioPort, cfg.DiscoveryPort, cfg.WebPort}
		for pid, owned := range windowsPortOwners(ports) {
			if pid > 0 && pid != self {
				pids[pid] = true
				portOwners[pid] = owned
			}
		}
	}
	if len(pids) == 0 {
		writePidFiles(self)
		return
	}

	// 3) 行为探针：旧实例的本机网页界面是否在应答
	probeOK := probeOldHost(cfg)
	if probeOK {
		// 先礼后兵：新版旧实例支持 /api/shutdown 优雅退出（旧版没有，忽略失败）
		requestOldHostShutdown(cfg)
	}

	killed := false
	for pid := range pids {
		ownsPorts := len(portOwners[pid]) > 0
		info := processInfo(pid)
		confirmed := probeOK && ownsPorts // 探针确认 + 确实占着本程序端口
		if !confirmed && runtime.GOOS == "windows" {
			confirmed = looksLikeHost(info)
		}
		if !confirmed && runtime.GOOS != "windows" {
			confirmed = true // 非 Windows 只认 pid 文件记录的进程
		}
		if !confirmed {
			log.Printf("端口被进程 PID %d 占用，但未确认是本程序旧实例，不自动结束。进程信息：%s", pid, info)
			continue
		}
		if killProcess(pid) {
			log.Printf("检测到旧主机进程（PID %d，占用端口 %v，进程信息：%s），已自动结束，继续启动新版", pid, portOwners[pid], info)
			killed = true
		} else {
			log.Printf("结束旧主机进程 PID %d 失败，进程信息：%s", pid, info)
		}
	}
	if killed {
		// 等端口释放，最多 5 秒；中途再补杀一次防进程树残留
		for i := 0; i < 50; i++ {
			if portsFree(cfg) {
				break
			}
			if i == 25 && runtime.GOOS == "windows" {
				for pid := range windowsPortOwners([]int{cfg.ControlPort}) {
					if pid != self && (probeOK || looksLikeHost(processInfo(pid))) {
						killProcess(pid)
					}
				}
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	writePidFiles(self)
}

func pidFilePaths() []string {
	return []string{
		filepath.Join(os.TempDir(), "miracle-host.pid"),
		filepath.Join(exeDir(), "miracle-host.pid"),
	}
}

func writePidFiles(self int) {
	for _, p := range pidFilePaths() {
		_ = os.WriteFile(p, []byte(strconv.Itoa(self)), 0o644)
	}
}

func portsFree(cfg Config) bool {
	// 只探控制 TCP 口，最能代表旧实例是否已退出
	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", cfg.Host, cfg.ControlPort))
	if err != nil {
		return false
	}
	_ = ln.Close()
	return true
}

// probeOldHost 请求旧实例的本机网页界面确认身份。
// 新版有轻量 /api/identity；旧版没有，退回首页标题「奇迹串流」
// （首页要探编码器可能慢，给足超时，只读前 8KB）。
func probeOldHost(cfg Config) bool {
	client := &http.Client{Timeout: 4 * time.Second}
	base := fmt.Sprintf("http://127.0.0.1:%d", cfg.WebPort)
	if resp, err := client.Get(base + "/api/identity"); err == nil {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		resp.Body.Close()
		if strings.Contains(string(body), "miracle-stream-host") {
			return true
		}
	}
	if resp, err := client.Get(base + "/"); err == nil {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		resp.Body.Close()
		if strings.Contains(string(body), "奇迹串流") {
			return true
		}
	}
	return false
}

func requestOldHostShutdown(cfg Config) {
	client := &http.Client{Timeout: 2 * time.Second}
	resp, err := client.Post(fmt.Sprintf("http://127.0.0.1:%d/api/shutdown", cfg.WebPort), "text/plain", nil)
	if err == nil {
		resp.Body.Close()
		time.Sleep(300 * time.Millisecond)
	}
}

// windowsPortOwners 一次 netstat 查全部目标端口，返回 pid -> 占用端口列表。
func windowsPortOwners(ports []int) map[int][]int {
	want := map[int]bool{}
	for _, p := range ports {
		want[p] = true
	}
	out, err := hiddenCommand("netstat", "-ano").Output()
	if err != nil {
		log.Printf("netstat 查询端口占用失败：%v", err)
		return nil
	}
	owners := map[int][]int{}
	for _, line := range strings.Split(string(out), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 4 {
			continue
		}
		// TCP: proto local foreign state pid；UDP: proto local foreign pid
		local := fields[1]
		idx := strings.LastIndex(local, ":")
		if idx < 0 {
			continue
		}
		port, err := strconv.Atoi(local[idx+1:])
		if err != nil || !want[port] {
			continue
		}
		// TCP 只认 LISTENING，连接中的临时端口不算占用
		if strings.EqualFold(fields[0], "TCP") && len(fields) >= 5 &&
			!strings.EqualFold(fields[3], "LISTENING") {
			continue
		}
		pid, err := strconv.Atoi(fields[len(fields)-1])
		if err == nil && pid > 0 {
			owners[pid] = append(owners[pid], port)
		}
	}
	return owners
}

// processInfo 取进程名/路径/命令行。PowerShell 强制 UTF-8 输出，
// 中文进程名「电脑主机.exe」和微信文件目录路径都能正确读到；
// PowerShell 不可用时退回 tasklist 原始字节（GBK）。
func processInfo(pid int) string {
	if runtime.GOOS != "windows" {
		return fmt.Sprintf("PID %d", pid)
	}
	script := fmt.Sprintf(
		"[Console]::OutputEncoding=[Text.Encoding]::UTF8; "+
			"$p=Get-CimInstance Win32_Process -Filter 'ProcessId=%d'; "+
			"if($p){$p.Name+' | '+$p.ExecutablePath+' | '+$p.CommandLine}", pid)
	out, err := hiddenCommand("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script).Output()
	if err == nil && len(strings.TrimSpace(string(out))) > 0 {
		return strings.TrimSpace(string(out))
	}
	out, err = hiddenCommand("tasklist", "/FI", "PID eq "+strconv.Itoa(pid), "/FO", "CSV", "/NH").Output()
	if err == nil {
		return strings.TrimSpace(string(out))
	}
	return fmt.Sprintf("PID %d（进程信息查询失败）", pid)
}

func looksLikeHost(info string) bool {
	lower := strings.ToLower(info)
	for _, kw := range []string{"miracle", "电脑主机", "奇迹串流", "奇迹", "host"} {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	// tasklist 兜底输出是 GBK 字节，与 UTF-8 关键词比不上，按 GBK 字节序列匹配
	for _, kw := range []string{"\xb5\xe7\xc4\xd4\xd6\xf7\xbb\xfa", "\xc6\xe6\xbc\xa3"} { // 电脑主机 / 奇迹
		if strings.Contains(info, kw) {
			return true
		}
	}
	return false
}

func killProcess(pid int) bool {
	if runtime.GOOS == "windows" {
		// /T 连进程树一起结束（旧实例拉起的 ffmpeg 子进程一并清理）
		return hiddenCommand("taskkill", "/PID", strconv.Itoa(pid), "/T", "/F").Run() == nil
	}
	p, err := os.FindProcess(pid)
	if err != nil {
		return false
	}
	return p.Kill() == nil
}
