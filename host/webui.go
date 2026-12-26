package main

// 本机网页界面：仅绑 127.0.0.1，显示 IP / 配对码 / 编码器 / 推流状态。
// 配对码只在本机页面与控制台出现，不对局域网暴露。

import (
	"encoding/json"
	"fmt"
	"html"
	"log"
	"net/http"
	"os"
	"strings"
	"time"
)

func (h *Host) serveWeb() {
	mux := http.NewServeMux()
	mux.HandleFunc("/", h.webIndex)
	mux.HandleFunc("/api/identity", func(w http.ResponseWriter, r *http.Request) {
		// 单实例探针：新版双击时靠它确认占端口的是本程序旧实例
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"app": "miracle-stream-host", "name": h.name,
			"control_port": h.cfg.ControlPort,
		})
	})
	mux.HandleFunc("/api/shutdown", func(w http.ResponseWriter, r *http.Request) {
		// 仅本机网页界面（127.0.0.1）可达；新版双击时请旧实例优雅退出
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		log.Printf("收到本机退出请求（新版主机启动），旧实例退出")
		w.WriteHeader(http.StatusOK)
		go func() {
			time.Sleep(200 * time.Millisecond)
			os.Exit(0)
		}()
	})
	mux.HandleFunc("/api/status", h.webStatus)
	mux.HandleFunc("/api/pin/regen", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		pin := h.newPIN()
		log.Printf("网页界面刷新配对 PIN：%s", pin)
		http.Redirect(w, r, "/", http.StatusSeeOther)
	})
	mux.HandleFunc("/api/stream/stop", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		h.stream.Stop("网页界面停止")
		http.Redirect(w, r, "/", http.StatusSeeOther)
	})
	addr := fmt.Sprintf("127.0.0.1:%d", h.cfg.WebPort)
	log.Printf("网页界面 http://%s/", addr)
	if err := http.ListenAndServe(addr, mux); err != nil {
		log.Printf("网页界面启动失败：%v", err)
	}
}

func (h *Host) statusMap() map[string]any {
	pin, expiry := h.currentPIN()
	enc, encErr := "", ""
	if ffmpeg := findFFmpeg(h.cfg); ffmpeg != "" {
		if e, err := h.stream.probeEncoder(ffmpeg); err != nil {
			encErr = err.Error()
		} else {
			enc = e
		}
	}
	return map[string]any{
		"name": h.name, "ips": localIPv4s(), "pin": pin,
		"pin_expiry": expiry.Format("15:04"), "token": h.cfg.Token,
		"control_port": h.cfg.ControlPort, "video_port": h.cfg.VideoPort,
		"audio_port": h.cfg.AudioPort, "share_dir": h.cfg.ShareDir,
		"ffmpeg_found":   findFFmpeg(h.cfg) != "",
		"encoder_config": h.cfg.Encoder, "encoder_actual": enc,
		"encoder_error": encErr, "capture_config": h.cfg.Capture,
		"stream": h.stream.Status(), "time": time.Now().Format("15:04:05"),
	}
}

func (h *Host) webStatus(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(h.statusMap())
}

func (h *Host) webIndex(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		http.NotFound(w, r)
		return
	}
	st := h.statusMap()
	stream := st["stream"].(map[string]any)
	running, _ := stream["running"].(bool)
	streamText := "未在串流"
	if running {
		streamText = fmt.Sprintf("串流中：%v×%v @ %v fps，%v Kbps，编码器 %v，捕获 %v，音频 %v，已发送 %v 帧",
			stream["width"], stream["height"], stream["fps"],
			stream["bitrate_kbps"], stream["encoder"], stream["capture"],
			stream["audio"], stream["frames"])
	}
	ffmpegText := "已检测到"
	if st["ffmpeg_found"] == false {
		ffmpegText = "未检测到（串流不可用，请将 ffmpeg.exe 置于本程序所在目录）"
	}
	encText := fmt.Sprint(st["encoder_actual"])
	if encText == "" {
		encText = "探测失败：" + fmt.Sprint(st["encoder_error"])
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	fmt.Fprintf(w, `<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<meta http-equiv="refresh" content="3"><title>奇迹串流主机程序</title>
<style>body{font-family:system-ui,sans-serif;max-width:640px;margin:40px auto;padding:0 16px;line-height:1.7}
.pin{font-size:44px;font-weight:700;letter-spacing:8px}
.card{border:1px solid #ccc;border-radius:12px;padding:16px 20px;margin:14px 0}
button{padding:8px 16px;font-size:15px}</style></head><body>
<h1>奇迹串流 · 主机程序</h1>
<div class="card"><div>本机 IP 地址：<b>%s</b></div>
<div>配对码（有效期至 %s）：</div><div class="pin">%s</div>
<div>持久访问令牌：<code>%s</code></div>
<form method="post" action="/api/pin/regen"><button>重新生成配对码</button></form></div>
<div class="card">
<div>状态：<b>%s</b></div>
<div>ffmpeg：%s</div>
<div>编码器：配置 %s，实际使用 %s（自动探测 NVENC/AMF/QSV，libx264 作为后备）</div>
<div>画面捕获：%s（auto 为 DXGI，失败时自动降级为 GDI）</div>
<div>端口：控制 TCP %d / 视频 UDP %d / 音频 UDP %d</div>
<div>文件传输目录：%s</div>
<form method="post" action="/api/stream/stop"><button>停止串流</button></form>
</div><p>页面每 3 秒自动刷新 · %s</p></body></html>`,
		html.EscapeString(strings.Join(localIPv4s(), " / ")),
		html.EscapeString(fmt.Sprint(st["pin_expiry"])),
		html.EscapeString(fmt.Sprint(st["pin"])),
		html.EscapeString(fmt.Sprint(st["token"])),
		html.EscapeString(streamText),
		html.EscapeString(ffmpegText),
		html.EscapeString(fmt.Sprint(st["encoder_config"])),
		html.EscapeString(encText),
		html.EscapeString(fmt.Sprint(st["capture_config"])),
		h.cfg.ControlPort, h.cfg.VideoPort, h.cfg.AudioPort,
		html.EscapeString(fmt.Sprint(st["share_dir"])),
		html.EscapeString(fmt.Sprint(st["time"])))
}
