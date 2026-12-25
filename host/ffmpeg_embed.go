package main

// ffmpeg 内嵌与自动获取：构建时（Codemagic / build-windows 脚本）下载
// gyan.dev 的 ffmpeg-release-essentials Windows 构建，把 bin/ffmpeg.exe
// 放到 assets/ffmpeg.exe 后 go:embed 进单 exe；首次运行自动释放到同目录，
// 用户双击即用、零下载等待。仓库里 assets/ffmpeg.exe 只是占位文本，
// 若内嵌的是占位（本地未下载就编译），运行时自动下载兜底。
//
// 许可证：gyan.dev essentials 构建为 GPLv3（含 libx264 等），ffmpeg 以
// 独立子进程方式调用，许可证文本随程序释放为 FFMPEG-LICENSE.txt，
// 源码见 https://ffmpeg.org/download.html 与 https://www.gyan.dev/ffmpeg/builds/

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

//go:embed assets/ffmpeg.exe
var embeddedFFmpeg []byte

//go:embed assets/LICENSE-ffmpeg.txt
var embeddedFFmpegLicense []byte

const ffmpegDownloadURL = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"

// embeddedFFmpegValid 判断内嵌的是否为真实 ffmpeg（占位文本很小且无 MZ 头）。
func embeddedFFmpegValid() bool {
	return len(embeddedFFmpeg) > 5<<20 &&
		len(embeddedFFmpeg) >= 2 && embeddedFFmpeg[0] == 'M' && embeddedFFmpeg[1] == 'Z'
}

// ensureFFmpeg 保证 ffmpeg 可用：已存在直接用；否则释放内嵌版；
// 内嵌不可用时自动下载。全部失败返回空字符串（程序保持运行）。
func ensureFFmpeg(cfg Config) string {
	if p := findFFmpeg(cfg); p != "" {
		return p
	}
	if runtime.GOOS != "windows" {
		return ""
	}
	dst := filepath.Join(exeDir(), "ffmpeg.exe")
	if embeddedFFmpegValid() {
		fmt.Println("首次运行：正在释放内嵌的 ffmpeg 组件……")
		if err := writeFileAtomic(dst, embeddedFFmpeg); err != nil {
			log.Printf("释放内嵌 ffmpeg 失败：%v", err)
		} else {
			writeFFmpegLicense()
			log.Printf("内嵌 ffmpeg 已释放到 %s（%d 字节）", dst, len(embeddedFFmpeg))
			return dst
		}
	}
	if os.Getenv("MIRACLE_HOST_NO_DOWNLOAD") == "1" {
		return ""
	}
	fmt.Println("未检测到 ffmpeg，正在自动下载（约 110MB，仅首次需要，请稍候）……")
	if err := downloadFFmpeg(dst); err != nil {
		fmt.Printf("自动下载 ffmpeg 失败：%v\n", err)
		fmt.Printf("可手动下载 %s ，解压后把 bin\\ffmpeg.exe 放到 %s\n", ffmpegDownloadURL, exeDir())
		log.Printf("自动下载 ffmpeg 失败：%v", err)
		return ""
	}
	writeFFmpegLicense()
	fmt.Println("ffmpeg 下载完成。")
	return dst
}

func writeFileAtomic(dst string, data []byte) error {
	tmp := dst + ".part"
	if err := os.WriteFile(tmp, data, 0o755); err != nil {
		return err
	}
	return os.Rename(tmp, dst)
}

func writeFFmpegLicense() {
	p := filepath.Join(exeDir(), "FFMPEG-LICENSE.txt")
	if _, err := os.Stat(p); err == nil {
		return
	}
	if len(embeddedFFmpegLicense) > 0 {
		_ = os.WriteFile(p, embeddedFFmpegLicense, 0o644)
	}
}

type progressWriter struct {
	total   int64
	written int64
	lastPct int64
}

func (w *progressWriter) Write(p []byte) (int, error) {
	n := len(p)
	w.written += int64(n)
	if w.total > 0 {
		pct := w.written * 100 / w.total
		if pct >= w.lastPct+5 || pct == 100 {
			w.lastPct = pct
			fmt.Printf("\r下载进度：%d%%（%.1f / %.1f MB）", pct,
				float64(w.written)/(1<<20), float64(w.total)/(1<<20))
			if pct == 100 {
				fmt.Println()
			}
		}
	}
	return n, nil
}

// downloadFFmpeg 下载 gyan.dev essentials zip，校验 SHA-256（校验文件
// 获取失败时跳过校验但记录日志），只解出 bin/ffmpeg.exe 到 dst。
func downloadFFmpeg(dst string) error {
	client := &http.Client{Timeout: 15 * time.Minute}
	var zipData []byte
	var lastErr error
	for attempt := 1; attempt <= 2; attempt++ {
		resp, err := client.Get(ffmpegDownloadURL)
		if err != nil {
			lastErr = err
			continue
		}
		func() {
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				lastErr = fmt.Errorf("下载服务器返回 %s", resp.Status)
				return
			}
			var buf bytes.Buffer
			pw := &progressWriter{total: resp.ContentLength, lastPct: -5}
			if _, err := io.Copy(io.MultiWriter(&buf, pw), resp.Body); err != nil {
				lastErr = err
				return
			}
			zipData = buf.Bytes()
			lastErr = nil
		}()
		if lastErr == nil {
			break
		}
		log.Printf("ffmpeg 下载第 %d 次失败：%v", attempt, lastErr)
	}
	if lastErr != nil {
		return lastErr
	}
	// SHA-256 校验（与官网 .sha256 文件比对）
	if resp, err := client.Get(ffmpegDownloadURL + ".sha256"); err == nil {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		resp.Body.Close()
		fields := strings.Fields(string(body))
		if len(fields) > 0 {
			sum := sha256.Sum256(zipData)
			if !strings.EqualFold(hex.EncodeToString(sum[:]), fields[0]) {
				return fmt.Errorf("下载文件 SHA-256 校验不通过，已放弃使用")
			}
			log.Printf("ffmpeg 下载包 SHA-256 校验通过")
		}
	} else {
		log.Printf("获取 ffmpeg SHA-256 校验文件失败（%v），跳过校验", err)
	}
	zr, err := zip.NewReader(bytes.NewReader(zipData), int64(len(zipData)))
	if err != nil {
		return fmt.Errorf("解压下载包失败：%w", err)
	}
	for _, f := range zr.File {
		name := strings.ReplaceAll(f.Name, "\\", "/")
		if strings.HasSuffix(name, "/bin/ffmpeg.exe") || name == "bin/ffmpeg.exe" {
			rc, err := f.Open()
			if err != nil {
				return err
			}
			data, err := io.ReadAll(rc)
			rc.Close()
			if err != nil {
				return err
			}
			return writeFileAtomic(dst, data)
		}
	}
	return fmt.Errorf("下载包内未找到 bin/ffmpeg.exe")
}
