package main

// 平台杂项：剪贴板 / 电源 / 麦克风落点。Windows 为正式目标，
// 其余系统给可自测的兜底，失败一律明确报错、不假装成功。

import (
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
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
			"-Command", "$t=[Console]::In.ReadToEnd(); Set-Clipboard -Value $t"); err != nil {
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
// Go 标准库无 WASAPI 渲染，故默认拉起内嵌的 Python+pyaudio 小脚本写设备；
// 缺 Python/pyaudio/虚拟声卡时明确报错。mic_sink=file 只存 PCM 自测。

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

type pipeMicSink struct {
	cmd   *exec.Cmd
	stdin io.WriteCloser
}

func (s *pipeMicSink) Write(pcm []byte) error {
	_, err := s.stdin.Write(pcm)
	return err
}
func (s *pipeMicSink) Close() {
	s.stdin.Close()
	_ = s.cmd.Wait()
}

const micSinkPy = `
import sys
try:
    import pyaudio
except ImportError:
    print("NO_PYAUDIO", flush=True)
    sys.exit(3)
rate, channels, device = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
pa = pyaudio.PyAudio()
index = None
for i in range(pa.get_device_count()):
    info = pa.get_device_info_by_index(i)
    if info.get("maxOutputChannels", 0) > 0 and device.lower() in str(info.get("name", "")).lower():
        index = i
        break
if index is None:
    for i in range(pa.get_device_count()):
        info = pa.get_device_info_by_index(i)
        if info.get("maxOutputChannels", 0) > 0 and "cable" in str(info.get("name", "")).lower():
            index = i
            break
if index is None:
    print("NO_DEVICE", flush=True)
    sys.exit(4)
stream = pa.open(format=pyaudio.paInt16, channels=channels, rate=rate,
                 output=True, output_device_index=index, frames_per_buffer=1024)
print("READY", flush=True)
while True:
    data = sys.stdin.buffer.read(4096)
    if not data:
        break
    stream.write(data)
stream.stop_stream(); stream.close(); pa.terminate()
`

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
	// pyaudio 模式：把内嵌脚本写到配置目录旁再拉起
	script := filepath.Join(exeDir(), "mic_sink.py")
	if err := os.WriteFile(script, []byte(micSinkPy), 0o644); err != nil {
		return nil, "", fmt.Errorf("写麦克风脚本失败：%v", err)
	}
	cmd := hiddenCommand(cfg.MicPython, script,
		fmt.Sprint(sampleRate), fmt.Sprint(channels), cfg.MicDevice)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, "", err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, "", err
	}
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		return nil, "", fmt.Errorf(
			"启动 Python 失败（%v）：手机麦克风需要电脑装 Python + pyaudio + VB-CABLE，见 README", err)
	}
	// 等脚本报告 READY / NO_PYAUDIO / NO_DEVICE，最多 8 秒
	lineCh := make(chan string, 1)
	go func() {
		buf := make([]byte, 128)
		n, _ := stdout.Read(buf)
		lineCh <- strings.TrimSpace(string(buf[:n]))
		io.Copy(io.Discard, stdout)
	}()
	select {
	case line := <-lineCh:
		switch {
		case strings.Contains(line, "READY"):
			return &pipeMicSink{cmd, stdin},
				"已接通虚拟声卡输出：" + cfg.MicDevice, nil
		case strings.Contains(line, "NO_PYAUDIO"):
			stdin.Close()
			_ = cmd.Wait()
			return nil, "", fmt.Errorf(
				"电脑未装 pyaudio，无法把手机麦克风送进虚拟声卡：请装 VB-CABLE 后执行 pip install pyaudio，见 README")
		case strings.Contains(line, "NO_DEVICE"):
			stdin.Close()
			_ = cmd.Wait()
			return nil, "", fmt.Errorf(
				"找不到虚拟声卡输出设备「%s」：请先安装 VB-CABLE，或改配置 mic_device", cfg.MicDevice)
		default:
			stdin.Close()
			_ = cmd.Wait()
			return nil, "", fmt.Errorf("麦克风脚本异常：%s", line)
		}
	case <-time.After(8 * time.Second):
		stdin.Close()
		_ = cmd.Process.Kill()
		return nil, "", fmt.Errorf("麦克风脚本启动超时")
	}
}
