package main

import (
	"bytes"
	"encoding/binary"
	"strings"
	"testing"
)

// A 路视频包格式：'MV' 24B 小端头，分片 ≤1200 + RS(k+2,k) 双校验包
func TestBuildVideoPackets(t *testing.T) {
	au := bytes.Repeat([]byte{0xAB}, 2500)
	pkts := buildVideoPackets(0x11223344, flagKeyframe|flagConfig, 7, 123456, au, 1200)
	// 3 数据分片 + 2 RS FEC 校验包（任意丢 2 片均可恢复）
	if len(pkts) != 5 {
		t.Fatalf("分片数=%d 期望5（3数据+2RS校验）", len(pkts))
	}
	if pkts[3][3]&(flagParity|flagRsFec) != (flagParity|flagRsFec) ||
		pkts[4][3]&(flagParity|flagRsFec) != (flagParity|flagRsFec) {
		t.Fatalf("第4/5包应为 RS FEC 校验包 flags=%d,%d", pkts[3][3], pkts[4][3])
	}
	pkts = pkts[:3]
	var reassembled []byte
	for i, pkt := range pkts {
		if pkt[0] != 'M' || pkt[1] != 'V' || pkt[2] != 1 {
			t.Fatalf("包头 magic/version 错：%v", pkt[:4])
		}
		if pkt[3] != flagKeyframe|flagConfig {
			t.Fatalf("flags=%d", pkt[3])
		}
		if got := binary.LittleEndian.Uint32(pkt[4:8]); got != 0x11223344 {
			t.Fatalf("session=%x", got)
		}
		if got := binary.LittleEndian.Uint32(pkt[8:12]); got != 7 {
			t.Fatalf("frame_id=%d", got)
		}
		if got := binary.LittleEndian.Uint16(pkt[12:14]); int(got) != i {
			t.Fatalf("frag_index=%d 期望%d", got, i)
		}
		if got := binary.LittleEndian.Uint16(pkt[14:16]); got != 3 {
			t.Fatalf("frag_count=%d", got)
		}
		if got := binary.LittleEndian.Uint32(pkt[16:20]); got != 123456 {
			t.Fatalf("timestamp=%d", got)
		}
		plen := int(binary.LittleEndian.Uint16(pkt[20:22]))
		if plen != len(pkt)-24 || plen > 1200 {
			t.Fatalf("payload_len=%d 包长=%d", plen, len(pkt))
		}
		reassembled = append(reassembled, pkt[24:]...)
	}
	if !bytes.Equal(reassembled, au) {
		t.Fatal("重组 AU 与原数据不一致")
	}
}

// A 路音频包格式：'MA' 20B 小端头，10ms 帧 duration=480
func TestBuildAudioPacket(t *testing.T) {
	opus := []byte{1, 2, 3, 4, 5}
	pkt := buildAudioPacket(99, 42, 4800, opus, 480)
	if pkt[0] != 'M' || pkt[1] != 'A' || pkt[2] != 1 || pkt[3] != 0 {
		t.Fatalf("包头错：%v", pkt[:4])
	}
	if binary.LittleEndian.Uint32(pkt[4:8]) != 99 ||
		binary.LittleEndian.Uint32(pkt[8:12]) != 42 ||
		binary.LittleEndian.Uint32(pkt[12:16]) != 4800 ||
		binary.LittleEndian.Uint16(pkt[16:18]) != 5 ||
		binary.LittleEndian.Uint16(pkt[18:20]) != 480 {
		t.Fatalf("字段错：%v", pkt[:20])
	}
	if !bytes.Equal(pkt[20:], opus) {
		t.Fatal("Opus 载荷不一致")
	}
}

func TestExtractNAL(t *testing.T) {
	stream := []byte{0, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68, 0xCE,
		0, 0, 0, 1, 0x65, 0x88}
	nal, rest, ok := extractNAL(stream)
	if !ok || !bytes.Equal(nal, []byte{0x67, 0x42}) {
		t.Fatalf("NAL1=%v ok=%v", nal, ok)
	}
	nal, rest, ok = extractNAL(rest)
	if !ok || !bytes.Equal(nal, []byte{0x68, 0xCE}) {
		t.Fatalf("NAL2=%v ok=%v", nal, ok)
	}
	if _, _, ok = extractNAL(rest); ok {
		t.Fatal("最后一个不完整 NAL 不应切出")
	}
}

func TestFirstMBInSlice(t *testing.T) {
	// ue(0) = '1' -> 0x80；ue(1) = '010' -> 0x40
	if got := firstMBInSlice([]byte{0x65, 0x80}); got != 0 {
		t.Fatalf("first_mb=%d 期望0", got)
	}
	if got := firstMBInSlice([]byte{0x41, 0x40}); got != 1 {
		t.Fatalf("first_mb=%d 期望1", got)
	}
}

// 编码器厂商无关：四种编码器参数都齐全
func TestEncoderArgs(t *testing.T) {
	p := StreamParams{Width: 1920, Height: 1080, FPS: 60, BitrateKbps: 14000}
	for _, enc := range []string{"h264_nvenc", "h264_amf", "h264_qsv", "libx264"} {
		args := strings.Join(encoderArgs(enc, p), " ")
		if !strings.Contains(args, "-c:v "+enc) {
			t.Fatalf("%s 参数缺编码器：%s", enc, args)
		}
		if !strings.Contains(args, "14000k") {
			t.Fatalf("%s 参数缺码率：%s", enc, args)
		}
	}
}

func TestSafeBasename(t *testing.T) {
	if name, err := safeBasename("../../etc/passwd"); err != nil || name != "passwd" {
		t.Fatalf("穿越路径处理：%q %v", name, err)
	}
	if name, err := safeBasename(`C:\Users\x\a<b>.jpg`); err != nil || name != "a_b_.jpg" {
		t.Fatalf("Windows 路径处理：%q %v", name, err)
	}
	if _, err := safeBasename(".."); err == nil {
		t.Fatal(".. 应被拒绝")
	}
}

func TestRandomSessionIDNonZero(t *testing.T) {
	for i := 0; i < 100; i++ {
		if randomSessionID() == 0 {
			t.Fatal("session_id 不能为 0")
		}
	}
}
