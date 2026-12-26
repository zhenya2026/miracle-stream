package main

// TCP 控制服务：PIN 配对 / 口令 HMAC 鉴权后，一条连接可连续发多条命令。
// 建议手机端：推流+输入走一条长连接，文件/剪贴板/麦克风各开新连接，
// 避免大文件传输堵住键鼠输入。命令与帧格式见 PROTOCOL.md。

import (
	"bufio"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const maxLineBytes = 4 << 20 // 单行 JSON 上限（剪贴板文本）

type connHandler struct {
	h        *Host
	conn     net.Conn
	peer     string
	peerIP   string
	reader   *bufio.Reader
	writer   *bufio.Writer
	sendMu   sync.Mutex
	done     chan struct{}
	watching bool
}

func (h *Host) acceptLoop(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			log.Printf("控制口接受连接失败：%v", err)
			return
		}
		go h.handleConn(conn)
	}
}

func (h *Host) handleConn(conn net.Conn) {
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetNoDelay(true)
	}
	peerIP, _, _ := net.SplitHostPort(conn.RemoteAddr().String())
	c := &connHandler{h: h, conn: conn, peer: conn.RemoteAddr().String(),
		peerIP: peerIP, reader: bufio.NewReaderSize(conn, 64*1024),
		writer: bufio.NewWriterSize(conn, 64*1024), done: make(chan struct{})}
	defer func() {
		close(c.done)
		// 推流的归属连接断开 = 手机走了，停流并释放键鼠
		h.stream.stopIf("手机控制连接断开", nil, conn)
		conn.Close()
	}()
	if !c.auth() {
		return
	}
	for {
		_ = conn.SetReadDeadline(time.Time{}) // 长连接不设读超时，靠手机 ping 保活
		msg, err := c.readJSON()
		if err != nil {
			return
		}
		if !c.dispatch(msg) {
			return
		}
	}
}

func (c *connHandler) send(obj map[string]any) {
	data, _ := json.Marshal(obj)
	c.sendMu.Lock()
	defer c.sendMu.Unlock()
	c.writer.Write(data)
	c.writer.WriteByte('\n')
	c.writer.Flush()
}

// watchForeground 每秒查前台窗口，进程变化时上报手机端
// （手机按游戏自动切手柄布局）。连接断开自动停。
func (c *connHandler) watchForeground() {
	if c.watching {
		return
	}
	c.watching = true
	go func() {
		last := "\x00"
		for {
			process, title := foregroundWindow()
			if process != last {
				last = process
				c.send(map[string]any{"type": "foreground",
					"process": process, "title": title})
			}
			select {
			case <-c.done:
				return
			case <-time.After(time.Second):
			}
		}
	}()
}

func (c *connHandler) sendErr(code, message string) {
	c.send(map[string]any{"type": "error", "code": code, "message": message})
}

func (c *connHandler) readJSON() (map[string]any, error) {
	line, err := c.reader.ReadBytes('\n')
	if err != nil {
		return nil, err
	}
	if len(line) > maxLineBytes {
		return nil, fmt.Errorf("单行消息过大")
	}
	var obj map[string]any
	if err := json.Unmarshal(line, &obj); err != nil {
		return nil, fmt.Errorf("消息不是合法 JSON")
	}
	return obj, nil
}

func hmacHex(key, msg string) string {
	mac := hmac.New(sha256.New, []byte(key))
	mac.Write([]byte(msg))
	return hex.EncodeToString(mac.Sum(nil))
}

// auth：服务端发随机 nonce；手机二选一回
//   - {"type":"auth","kind":"token","hmac":HMAC(持久口令,nonce)} 已配对设备
//   - {"type":"auth","kind":"pin","hmac":HMAC(PIN,nonce)} 输连接码配对，成功下发持久口令
//   - {"type":"pair","pin_hmac":HMAC(PIN,nonce)} 旧版首次配对
//
// 限速只针对 PIN 猜测：持久口令是 64 位随机数，猜不出来；手机存的旧口令
// 失效（主机换过配置等）时反复重试绝不能把 IP 锁 60 秒，连正确连接码都进不去。
// kind=token 时只验口令、不验 PIN，防止拿 kind 字段绕过 PIN 限速。
func (c *connHandler) auth() bool {
	h := c.h
	nonce := randomHex(16)
	c.send(map[string]any{"type": "hello", "version": protocolVersion,
		"nonce": nonce, "host_name": h.name})
	_ = c.conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	msg, err := c.readJSON()
	if err != nil {
		return false
	}
	kind, _ := msg["kind"].(string)
	switch msg["type"] {
	case "auth":
		given, _ := msg["hmac"].(string)
		if hmac.Equal([]byte(given), []byte(hmacHex(h.cfg.Token, nonce))) {
			h.authOK(c.peerIP)
			c.send(map[string]any{"type": "auth_ok", "version": protocolVersion,
				"host_name": h.name})
			log.Printf("%s 鉴权通过（持久口令）", c.peer)
			return true
		}
		if kind == "token" {
			// 已配对口令失效：明确告诉手机重新输连接码，不计数、不锁 IP
			c.send(map[string]any{"type": "error", "code": "auth_failed",
				"need_pair": true,
				"message":   "已保存的配对口令已失效，请重新输入计算机端显示的连接码"})
			log.Printf("%s 已保存口令失效，已提示重新配对（不计入限速）", c.peer)
			return false
		}
		if h.authLocked(c.peerIP) {
			c.sendErr("auth_locked", "连接码错误次数过多，请 60 秒后再试")
			return false
		}
		// 手机端填 6 位配对码也行：校验当前 PIN，通过后下发持久口令并轮换 PIN
		pin, _ := h.currentPIN()
		if hmac.Equal([]byte(given), []byte(hmacHex(pin, nonce))) {
			h.authOK(c.peerIP)
			c.send(map[string]any{"type": "auth_ok", "version": protocolVersion,
				"host_name": h.name, "token": h.cfg.Token})
			log.Printf("%s 鉴权通过（配对码），已下发持久口令", c.peer)
			h.newPIN()
			return true
		}
	case "pair":
		if h.authLocked(c.peerIP) {
			c.sendErr("auth_locked", "连接码错误次数过多，请 60 秒后再试")
			return false
		}
		pin, _ := h.currentPIN()
		given, _ := msg["pin_hmac"].(string)
		if hmac.Equal([]byte(given), []byte(hmacHex(pin, nonce))) {
			h.authOK(c.peerIP)
			c.send(map[string]any{"type": "pair_ok", "version": protocolVersion,
				"host_name": h.name, "token": h.cfg.Token})
			log.Printf("%s 配对成功（PIN），已下发持久口令", c.peer)
			h.newPIN() // 用过的 PIN 立即轮换
			return true
		}
	default:
		c.sendErr("auth_failed", "鉴权方式不正确，已拒绝连接")
		return false
	}
	h.authFailed(c.peerIP)
	c.send(map[string]any{"type": "error", "code": "auth_failed",
		"need_pair": true,
		"message":   "连接码错误，请核对计算机端托盘菜单里显示的连接码"})
	log.Printf("%s 连接码鉴权失败，已拒绝", c.peer)
	return false
}

// dispatch 返回 false 表示关闭连接。
func (c *connHandler) dispatch(msg map[string]any) bool {
	h := c.h
	switch msg["type"] {
	case "ping":
		c.send(map[string]any{"type": "pong", "version": protocolVersion,
			"time": time.Now().Unix(), "host_name": h.name,
			"stream": h.stream.Status(), "message": "电脑主机在线", "cursor": cursorStreamFraction(h.stream.paramsSnapshot())})
	case "stats", "status":
		c.send(map[string]any{"type": msg["type"], "host_name": h.name,
			"stream": h.stream.Status(), "share_dir": h.cfg.ShareDir,
			"encoder_config": h.cfg.Encoder, "capture_config": h.cfg.Capture,
			"ffmpeg_found": findFFmpeg(h.cfg) != ""})
	case "start_stream", "stream_start":
		params := StreamParams{
			Width: int(numOr(msg, "width", 0)), Height: int(numOr(msg, "height", 0)),
			FPS: int(numOr(msg, "fps", 0)), BitrateKbps: int(numOr(msg, "bitrate_kbps", 0)),
			Audio: true, AudioFrameMs: 10, MaxFrag: mediaPayloadMax, Codec: "h264",
		}
		if v, ok := msg["video"].(map[string]any); ok {
			params.MaxFrag = int(numOr(v, "max_frag_payload", mediaPayloadMax))
			if c, ok := v["codec"].(string); ok && c != "" {
				params.Codec = strings.ToLower(strings.TrimSpace(c))
			}
			if hdr, ok := v["hdr"].(bool); ok {
				params.HDR = hdr
			}
		}
		if a, ok := msg["audio"].(map[string]any); ok {
			params.AudioFrameMs = int(numOr(a, "frame_ms", 10))
		}
		if v, ok := msg["audio_enabled"].(bool); ok {
			params.Audio = v
		}
		res, err := h.stream.Start(c.conn, params)
		if err != nil {
			c.sendErr("stream_failed", err.Error())
		} else {
			c.send(res)
		}
	case "stop_stream", "stream_stop":
		h.stream.Stop("手机请求停止")
		c.send(map[string]any{"type": "stream_ended", "reason": "已停止"})
	case "reconfigure":
		params := StreamParams{Width: int(numOr(msg, "width", 0)),
			Height: int(numOr(msg, "height", 0)), FPS: int(numOr(msg, "fps", 0)),
			BitrateKbps: int(numOr(msg, "bitrate_kbps", 0))}
		if changeDesk, _ := msg["change_desktop"].(bool); changeDesk && params.Width > 0 && params.Height > 0 {
			if err := setDesktopResolution(params.Width, params.Height); err != nil {
				log.Printf("切换电脑桌面分辨率失败（继续仅调串流分辨率）：%v", err)
			}
		}
		res, err := h.stream.Reconfigure(params)
		if err != nil {
			c.sendErr("reconfigure_failed", err.Error())
		} else {
			c.send(res)
		}
	case "list_resolutions":
		dw, dh := desktopSize()
		c.send(map[string]any{
			"type":        "resolutions",
			"desktop_w":   dw,
			"desktop_h":   dh,
			"resolutions": listDesktopResolutions(),
		})
	case "set_desktop_res":
		w := int(numOr(msg, "width", 0))
		hgt := int(numOr(msg, "height", 0))
		if err := setDesktopResolution(w, hgt); err != nil {
			c.sendErr("desktop_res_failed", err.Error())
		} else {
			res, err := h.stream.Reconfigure(StreamParams{Width: w, Height: hgt})
			if err != nil {
				dw, dh := desktopSize()
				c.send(map[string]any{"type": "ok", "desktop_w": dw, "desktop_h": dh, "message": fmt.Sprintf("电脑分辨率已切换为 %dx%d", w, hgt)})
			} else {
				c.send(res)
			}
		}
	case "request_idr":
		h.stream.RequestIDR()
	case "watch_foreground":
		// 手机订阅前台窗口变化（按游戏自动切手柄布局）
		c.watchForeground()
	case "bye":
		return false
	case "mouse_move_rel", "mouse_move_abs", "mouse_button", "mouse_scroll",
		"key", "text", "gamepad", "input":
		h.input.Handle(msg)
		// 输入不回执，省延迟
	case "list_files":
		c.listFiles()
	case "upload":
		return c.upload(msg)
	case "download":
		return c.download(msg)
	case "get_clipboard":
		text, err := clipboardGet()
		if err != nil {
			c.sendErr("clipboard_failed", err.Error())
		} else {
			c.send(map[string]any{"type": "clipboard", "text": text})
			log.Printf("%s 读取电脑剪贴板（%d 字）", c.peer, len([]rune(text)))
		}
	case "set_clipboard":
		text, _ := msg["text"].(string)
		if err := clipboardSet(text); err != nil {
			c.sendErr("clipboard_failed", err.Error())
		} else {
			c.send(map[string]any{"type": "ok", "message": "已写入电脑剪贴板"})
			log.Printf("%s 写入电脑剪贴板（%d 字）", c.peer, len([]rune(text)))
		}
	case "power":
		action, _ := msg["action"].(string)
		delay := 5
		if d, ok := msg["delay_seconds"].(float64); ok {
			delay = int(d)
		}
		if err := powerAction(action, delay, h.cfg.DryRunPower); err != nil {
			c.sendErr("power_failed", err.Error())
		} else {
			name := "关机"
			if action == "restart" {
				name = "重启"
			}
			c.send(map[string]any{"type": "ok", "message": "已下达" + name + "命令"})
		}
	case "display":
		// 防窥息屏：{"type":"display","on":false} 关显示器，on=true 恢复。
		// 只关显示器不影响串流捕获；非 Windows 明确报错。
		on, ok := msg["on"].(bool)
		if !ok {
			c.sendErr("bad_command", "display 命令需要 on 布尔字段（true 恢复显示，false 息屏）")
			break
		}
		if err := setDisplayPower(on); err != nil {
			c.sendErr("display_failed", err.Error())
		} else {
			message := "电脑显示器已息屏（防窥）"
			if on {
				message = "电脑显示器已恢复"
			}
			c.send(map[string]any{"type": "ok", "on": on, "message": message})
			log.Printf("%s 防窥息屏 on=%v", c.peer, on)
		}
	case "mic_start":
		return c.mic(msg)
	default:
		c.sendErr("bad_command", fmt.Sprintf("不认识的命令：%v", msg["type"]))
	}
	return true
}

// ---- 文件互传 ----

func safeBasename(name string) (string, error) {
	name = strings.ReplaceAll(strings.TrimSpace(name), "\\", "/")
	base := name[strings.LastIndex(name, "/")+1:]
	base = strings.TrimSpace(base)
	if base == "" || base == "." || base == ".." || strings.ContainsRune(base, 0) {
		return "", fmt.Errorf("文件名不合法")
	}
	for _, ch := range `<>:"|?*` {
		base = strings.ReplaceAll(base, string(ch), "_")
	}
	return base, nil
}

func (c *connHandler) listFiles() {
	share := c.h.cfg.ShareDir
	_ = os.MkdirAll(share, 0o755)
	entries, err := os.ReadDir(share)
	if err != nil {
		c.sendErr("list_failed", err.Error())
		return
	}
	files := []map[string]any{}
	for _, e := range entries {
		if e.IsDir() || strings.HasSuffix(e.Name(), ".part") {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		files = append(files, map[string]any{"name": e.Name(),
			"size": info.Size(), "mtime": info.ModTime().Unix()})
	}
	sort.Slice(files, func(i, j int) bool {
		return files[i]["name"].(string) < files[j]["name"].(string)
	})
	c.send(map[string]any{"type": "file_list", "files": files})
}

// Reserve before replying ready. A concurrent transfer may already be
// writing the same name even when the final file is not yet visible.
func reserveUpload(dir, name string) (*os.File, string, error) {
	ext := filepath.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	for i := 0; ; i++ {
		candidate := name
		if i > 0 {
			candidate = fmt.Sprintf("%s (%d)%s", stem, i, ext)
		}
		final := filepath.Join(dir, candidate)
		part := final + ".part"
		f, err := os.OpenFile(part, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0644)
		if os.IsExist(err) {
			continue
		}
		if err != nil {
			return nil, "", err
		}
		// Recheck after obtaining the reservation, including a completed rename.
		_, err = os.Lstat(final)
		if os.IsNotExist(err) {
			return f, final, nil
		}
		f.Close()
		os.Remove(part)
		if err != nil {
			return nil, "", err
		}
	}
}

func (c *connHandler) upload(msg map[string]any) bool {
	nameRaw, _ := msg["name"].(string)
	name, err := safeBasename(nameRaw)
	if err != nil {
		c.sendErr("bad_name", err.Error())
		return true
	}
	sizeF, _ := msg["size"].(float64)
	size := int64(sizeF)
	if size < 0 || size > c.h.cfg.MaxUploadBytes {
		c.sendErr("bad_size", fmt.Sprintf("文件大小不合法或超过上限 %d 字节",
			c.h.cfg.MaxUploadBytes))
		return true
	}
	share := c.h.cfg.ShareDir
	_ = os.MkdirAll(share, 0o755)
	f, final, err := reserveUpload(share, name)
	if err != nil {
		c.sendErr("upload_failed", err.Error())
		return false
	}
	part := f.Name()
	committed := false
	defer func() {
		if !committed {
			os.Remove(part)
		}
	}()
	c.send(map[string]any{"type": "ready", "name": filepath.Base(final)})
	_ = c.conn.SetReadDeadline(time.Now().Add(10 * time.Minute))
	sha := sha256.New()
	written, copyErr := io.CopyN(io.MultiWriter(f, sha), c.reader, size)
	closeErr := f.Close()
	if copyErr != nil || written != size {
		log.Printf("%s 上传中断 %s：%d/%d %v", c.peer, name, written, size, copyErr)
		return false
	}
	if closeErr != nil {
		c.sendErr("upload_failed", closeErr.Error())
		return true
	}
	if err := os.Rename(part, final); err != nil {
		c.sendErr("upload_failed", err.Error())
		return true
	}
	committed = true
	c.send(map[string]any{"type": "upload_ok", "name": filepath.Base(final),
		"size": size, "sha256": hex.EncodeToString(sha.Sum(nil)),
		"message": "已保存到电脑：" + filepath.Base(final)})
	log.Printf("%s 上传完成 %s（%d 字节）", c.peer, filepath.Base(final), size)
	return true
}

func (c *connHandler) download(msg map[string]any) bool {
	nameRaw, _ := msg["name"].(string)
	name, err := safeBasename(nameRaw)
	if err != nil {
		c.sendErr("bad_name", err.Error())
		return true
	}
	path := filepath.Join(c.h.cfg.ShareDir, name)
	f, err := os.Open(path)
	if err != nil {
		c.sendErr("not_found", "电脑共享目录里没有这个文件："+name)
		return true
	}
	defer f.Close()
	info, _ := f.Stat()
	c.send(map[string]any{"type": "download_start", "name": name,
		"size": info.Size()})
	sha := sha256.New()
	c.sendMu.Lock()
	_, copyErr := io.Copy(io.MultiWriter(c.writer, sha), f)
	if copyErr == nil {
		copyErr = c.writer.Flush()
	}
	c.sendMu.Unlock()
	if copyErr != nil {
		log.Printf("%s 下载中断 %s：%v", c.peer, name, copyErr)
		return false
	}
	c.send(map[string]any{"type": "download_end", "name": name,
		"size": info.Size(), "sha256": hex.EncodeToString(sha.Sum(nil))})
	log.Printf("%s 下载 %s（%d 字节）", c.peer, name, info.Size())
	return true
}

// ---- 手机麦克风上行 ----

func (c *connHandler) mic(msg map[string]any) bool {
	sampleRate := int(numOr(msg, "sample_rate", 16000))
	channels := int(numOr(msg, "channels", 1))
	bits := int(numOr(msg, "bits", 16))
	type micOpen struct { sink micSink; note string; err error }
	openCh := make(chan micOpen, 1)
	go func() { sk, nt, er := openMicSink(c.h.cfg, sampleRate, channels, bits); openCh <- micOpen{sk, nt, er} }()
	var sink micSink; var note string; var err error
	select {
	case r := <-openCh:
		sink, note, err = r.sink, r.note, r.err
	case <-time.After(3 * time.Second):
		err = fmt.Errorf("打开虚拟声卡超时：请确认已安装 VB-CABLE 并重启电脑主机程序")
		go func() {
			if r := <-openCh; r.sink != nil {
				r.sink.Close()
			}
		}()
	}
	if err != nil {
		c.sendErr("mic_unavailable", err.Error())
		log.Printf("%s 麦克风上行被拒绝：%v", c.peer, err)
		return true
	}
	c.send(map[string]any{"type": "mic_ready", "message": note})
	var total int64
	head := make([]byte, 4)
	for {
		_ = c.conn.SetReadDeadline(time.Now().Add(30 * time.Second))
		if _, err := io.ReadFull(c.reader, head); err != nil {
			break
		}
		length := int64(head[0])<<24 | int64(head[1])<<16 |
			int64(head[2])<<8 | int64(head[3])
		if length == 0 {
			break
		}
		if length > 1<<20 {
			log.Printf("%s 麦克风帧过大 %d，断开", c.peer, length)
			break
		}
		pcm := make([]byte, length)
		if _, err := io.ReadFull(c.reader, pcm); err != nil {
			break
		}
		if err := sink.Write(pcm); err != nil {
			log.Printf("麦克风写入失败：%v", err)
			break
		}
		total += length
	}
	sink.Close()
	c.send(map[string]any{"type": "mic_stopped", "bytes": total,
		"message": "麦克风上行已结束"})
	log.Printf("%s 麦克风上行结束，共 %d 字节 PCM", c.peer, total)
	return true
}

func numOr(msg map[string]any, key string, def float64) float64 {
	if v, ok := msg[key].(float64); ok {
		return v
	}
	return def
}
