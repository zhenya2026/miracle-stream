package main

// GF(2^8) Reed-Solomon FEC（RS(k+2, k)，不可约多项式 0x11D）：
// 每组最多 8 个数据分片生成 2 个校验包 P0、P1：
//   P0 = XOR(D_i)
//   P1 = XOR(alpha^i * D_i), alpha = 2
// 任意丢失 1 片或 2 片（含 WiFi 常见连续丢包）均可 0 延迟当场闭式恢复。

var (
	gfExp [512]byte
	gfLog [256]byte
)

func init() {
	x := 1
	for i := 0; i < 255; i++ {
		gfExp[i] = byte(x)
		gfLog[x] = byte(i)
		x <<= 1
		if x&0x100 != 0 {
			x ^= 0x11D
		}
	}
	for i := 255; i < 512; i++ {
		gfExp[i] = gfExp[i-255]
	}
}

func gfMul(a, b byte) byte {
	if a == 0 || b == 0 {
		return 0
	}
	return gfExp[int(gfLog[a])+int(gfLog[b])]
}

// rsEncode2 为一组数据切片生成 2 个 RS 校验分片（P0 与 P1），长度均为组内最大长度。
func rsEncode2(shards [][]byte) (p0, p1 []byte) {
	maxLen := 0
	for _, s := range shards {
		if len(s) > maxLen {
			maxLen = len(s)
		}
	}
	p0 = make([]byte, maxLen)
	p1 = make([]byte, maxLen)
	for i, s := range shards {
		coeff := gfExp[i] // alpha^i
		for j, b := range s {
			p0[j] ^= b
			if b != 0 {
				p1[j] ^= gfMul(coeff, b)
			}
		}
	}
	return p0, p1
}
