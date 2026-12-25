package main

// 局域网发现：UDP 47995。
// - 手机发查询 "MIRACLE_DISCOVER"（广播或单播）-> 主机单播回 JSON 主机信息
// - 主机每 3 秒广播一次同样的 JSON，手机被动监听也能发现

import (
	"encoding/json"
	"fmt"
	"log"
	"net"
	"time"
)

func (h *Host) discoveryPayload() []byte {
	data, _ := json.Marshal(map[string]any{
		"magic":        "MIRACLE_STREAM",
		"version":      protocolVersion,
		"name":         h.name,
		"ips":          localIPv4s(),
		"mac":          primaryMAC(),
		"control_port": h.cfg.ControlPort,
		"video_port":   h.cfg.VideoPort,
		"audio_port":   h.cfg.AudioPort,
	})
	return data
}

func (h *Host) discoveryLoop() {
	addr := &net.UDPAddr{IP: net.IPv4zero, Port: h.cfg.DiscoveryPort}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		log.Printf("发现 UDP 端口 %d 监听失败：%v（手动填 IP 仍可用）",
			h.cfg.DiscoveryPort, err)
		return
	}
	defer conn.Close()
	go func() { // 周期广播
		bcast := &net.UDPAddr{IP: net.IPv4bcast, Port: h.cfg.DiscoveryPort}
		for {
			_, _ = conn.WriteToUDP(h.discoveryPayload(), bcast)
			time.Sleep(3 * time.Second)
		}
	}()
	buf := make([]byte, 512)
	for {
		n, src, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if string(buf[:n]) == "MIRACLE_DISCOVER" {
			_, _ = conn.WriteToUDP(h.discoveryPayload(), src)
			log.Printf("发现查询来自 %s，已回复主机信息", src)
		}
	}
}

var _ = fmt.Sprint

// primaryMAC 返回首个 up 且非 loopback 网卡的 MAC（小写冒号格式），
// 供手机端识别主机/唤醒等用途；没有可用网卡返回空字符串。
func primaryMAC() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return ""
	}
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		if len(ifc.HardwareAddr) == 0 {
			continue
		}
		return ifc.HardwareAddr.String()
	}
	return ""
}
