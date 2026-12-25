package main

import (
	"fmt"
	"log"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// 单实例：双击新版时自动结束旧主机进程，避免端口占用启动失败。
// 旧进程名可能是 miracle-host.exe，也可能是用户改名的「电脑主机.exe」等，
// 因此以占用控制端口的进程为准，并核对进程名像本程序才结束，不误杀其他软件。
func killOldInstances(cfg Config) {
	self := os.Getpid()
	pids := map[int]bool{}

	// 1) pid 文件记录的旧进程
	pidPath := filepath.Join(exeDir(), "miracle-host.pid")
	if data, err := os.ReadFile(pidPath); err == nil {
		if pid, err := strconv.Atoi(strings.TrimSpace(string(data))); err == nil && pid > 0 && pid != self {
			pids[pid] = true
		}
	}

	// 2) 占用本程序端口的进程（Windows 用 netstat 查）
	if runtime.GOOS == "windows" {
		for _, port := range []int{cfg.ControlPort, cfg.VideoPort, cfg.AudioPort, cfg.DiscoveryPort, cfg.WebPort} {
			for _, pid := range windowsPortOwners(port) {
				if pid > 0 && pid != self {
					pids[pid] = true
				}
			}
		}
	}

	killed := false
	for pid := range pids {
		if runtime.GOOS == "windows" && !looksLikeHostProcess(pid) {
			continue // 端口被别的软件占用，不误杀，交给后面的端口报错提示
		}
		if killProcess(pid) {
			log.Printf("检测到旧主机进程（PID %d），已自动结束，继续启动新版", pid)
			killed = true
		}
	}
	if killed {
		// 等端口释放
		for i := 0; i < 30; i++ {
			if portsFree(cfg) {
				break
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	_ = os.WriteFile(pidPath, []byte(strconv.Itoa(self)), 0o644)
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

func windowsPortOwners(port int) []int {
	out, err := exec.Command("netstat", "-ano").Output()
	if err != nil {
		return nil
	}
	suffix := ":" + strconv.Itoa(port)
	var pids []int
	for _, line := range strings.Split(string(out), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 4 {
			continue
		}
		// TCP: proto local foreign state pid；UDP: proto local foreign pid
		if !strings.HasSuffix(fields[1], suffix) {
			continue
		}
		pid, err := strconv.Atoi(fields[len(fields)-1])
		if err == nil {
			pids = append(pids, pid)
		}
	}
	return pids
}

func looksLikeHostProcess(pid int) bool {
	out, err := exec.Command("tasklist", "/FI", "PID eq "+strconv.Itoa(pid), "/FO", "CSV", "/NH").Output()
	if err != nil {
		return false
	}
	name := strings.ToLower(string(out))
	for _, kw := range []string{"miracle", "电脑主机", "host"} {
		if strings.Contains(name, kw) {
			return true
		}
	}
	return false
}

func killProcess(pid int) bool {
	if runtime.GOOS == "windows" {
		return exec.Command("taskkill", "/PID", strconv.Itoa(pid), "/F").Run() == nil
	}
	p, err := os.FindProcess(pid)
	if err != nil {
		return false
	}
	return p.Kill() == nil
}
