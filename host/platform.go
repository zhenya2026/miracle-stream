package main

// 平台杂项：剪贴板 / 电源 / 麦克风落点。Windows 为正式目标，
// 其余系统给可自测的兜底，失败一律明确报错、不假装成功。

import (
	"fmt"
	"log"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// ---- 剪贴板 ----
// Windows 走 PowerShell Get/Set-Clipboard（标准库无剪贴板 API；
// 频率低、文本量小，进程开销可接受）。

func clipboardGet() (string, error) {
	switch runtime.GOOS {
	case "windows":
		out, err := hiddenCommand("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
			"-Command",
			"[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard -Raw").Output()
		if err != nil {
			return "", fmt.Errorf("读电脑剪贴板失败：%v", err)
		}
		return string(out), nil
	case "darwin":
		out, err := hiddenCommand("pbpaste").Output()
		if err != nil {
			return "", fmt.Errorf("读剪贴板失败：%v", err)
		}
		return string(out), nil
	default:
		for _, cmd := range [][]string{
			{"wl-paste", "--no-newline"},
			{"xclip", "-selection", "clipboard", "-o"},
			{"xsel", "--clipboard", "--output"},
		} {
			if out, err := hiddenCommand(cmd[0], cmd[1:]...).Output(); err == nil {
				return string(out), nil
			}
		}
		return "", fmt.Errorf("本机没有可用的剪贴板读取方式")
	}
}

func clipboardSet(text string) error {
	run := func(name string, args ...string) error {
		cmd := hiddenCommand(name, args...)
		cmd.Stdin = strings.NewReader(text)
		return cmd.Run()
	}
	switch runtime.GOOS {
	case "windows":
		if err := run("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
			"-Command", "[Console]::InputEncoding=[Text.Encoding]::UTF8; $t=[Console]::In.ReadToEnd(); Set-Clipboard -Value $t"); err != nil {
			return fmt.Errorf("写电脑剪贴板失败：%v", err)
		}
		return nil
	case "darwin":
		return run("pbcopy")
	default:
		for _, cmd := range [][]string{
			{"wl-copy"},
			{"xclip", "-selection", "clipboard"},
			{"xsel", "--clipboard", "--input"},
		} {
			if run(cmd[0], cmd[1:]...) == nil {
				return nil
			}
		}
		return fmt.Errorf("本机没有可用的剪贴板写入方式")
	}
}

// ---- 电源 ----

func powerAction(action string, delaySeconds int, dryRun bool) error {
	if action != "shutdown" && action != "restart" {
		return fmt.Errorf("电源动作只支持 shutdown/restart，收到：%s", action)
	}
	delay := delaySeconds
	if delay < 0 {
		delay = 0
	}
	if delay > 3600 {
		delay = 3600
	}
	if dryRun {
		log.Printf("[演练] 本应执行 %s（延迟 %d 秒），dry_run 已开启，未真执行",
			action, delay)
		return nil
	}
	if runtime.GOOS != "windows" {
		return fmt.Errorf("远程关机/重启只在 Windows 上执行（当前 %s）", runtime.GOOS)
	}
	flag := "/s"
	if action == "restart" {
		flag = "/r"
	}
	// 不带 /f：给未保存程序留拦截机会；电脑上 shutdown /a 可取消
	cmd := hiddenCommand("shutdown", flag, "/t", fmt.Sprint(delay))
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("下达电源命令失败：%v", err)
	}
	log.Printf("已下达 %s，%d 秒后执行（shutdown /a 可取消）", action, delay)
	return nil
}

// ---- 手机麦克风落点 ----
// 现实限制：PCM 流本身不能变成系统麦克风，必须写进虚拟声卡的播放端
// （如 VB-CABLE 的 CABLE Input），系统录音选 CABLE Output 才有声。
// Windows 用 WinMM waveOut 直写（mic_windows.go），无 Python 依赖；
// 缺虚拟声卡时明确报错。mic_sink=file 只存 PCM 自测。

type micSink interface {
	Write(pcm []byte) error
	Close()
}

type fileMicSink struct{ f *os.File }

func (s *fileMicSink) Write(pcm []byte) error {
	_, err := s.f.Write(pcm)
	return err
}
func (s *fileMicSink) Close() { s.f.Close() }

func openMicSink(cfg Config, sampleRate, channels, bits int) (micSink, string, error) {
	if bits != 16 {
		return nil, "", fmt.Errorf("只支持 16 位 PCM，收到 %d 位", bits)
	}
	if sampleRate < 8000 || sampleRate > 48000 {
		return nil, "", fmt.Errorf("采样率不合法：%d", sampleRate)
	}
	if channels != 1 && channels != 2 {
		return nil, "", fmt.Errorf("声道数只支持 1/2，收到 %d", channels)
	}
	if cfg.MicSink == "file" {
		_ = os.MkdirAll(cfg.ShareDir, 0o755)
		name := fmt.Sprintf("mic-%s-%dHz-%dch.pcm",
			time.Now().Format("20060102-150405"), sampleRate, channels)
		f, err := os.Create(filepath.Join(cfg.ShareDir, name))
		if err != nil {
			return nil, "", err
		}
		return &fileMicSink{f}, "自测模式：PCM 存文件 " + name + "（未接虚拟声卡）", nil
	}
	return openWaveMicSink(cfg.MicDevice, sampleRate, channels)
}
