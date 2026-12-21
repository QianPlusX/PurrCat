package main

import (
	"fmt"
	"html"
	"strings"
	"sync"
)

var (
	qrSvgCacheMu sync.RWMutex
	qrSvgCache   = make(map[string]string)
)

// Pure-Go ISO/IEC 18004 QR Code (Byte mode, ECC Level L, Versions 1..16) SVG encoder.
// Zero external dependencies so pc-agent-native stays stdlib-only across all targets.

type qrVersionSpec struct {
	ver         int
	size        int
	dataCW      int
	ecPerBlock  int
	g1Blocks    int
	g1DataCW    int
	g2Blocks    int
	g2DataCW    int
	alignCoords []int
}

// Standard ISO/IEC 18004 Level-L tables for Versions 1..16 (up to 586 bytes).
var qrLevelLSpecs = []qrVersionSpec{
	{1, 21, 19, 7, 1, 19, 0, 0, nil},
	{2, 25, 34, 10, 1, 34, 0, 0, []int{6, 18}},
	{3, 29, 55, 15, 1, 55, 0, 0, []int{6, 22}},
	{4, 33, 80, 20, 1, 80, 0, 0, []int{6, 26}},
	{5, 37, 108, 26, 1, 108, 0, 0, []int{6, 30}},
	{6, 41, 136, 18, 2, 68, 0, 0, []int{6, 34}},
	{7, 45, 156, 20, 2, 78, 0, 0, []int{6, 22, 38}},
	{8, 49, 194, 24, 2, 97, 0, 0, []int{6, 24, 42}},
	{9, 53, 232, 30, 2, 116, 0, 0, []int{6, 26, 46}},
	{10, 57, 274, 18, 2, 68, 2, 69, []int{6, 28, 50}},
	{11, 61, 324, 20, 4, 81, 0, 0, []int{6, 30, 54}},
	{12, 65, 370, 24, 2, 92, 2, 93, []int{6, 32, 58}},
	{13, 69, 428, 26, 4, 107, 0, 0, []int{6, 34, 62}},
	{14, 73, 461, 30, 3, 115, 1, 116, []int{6, 26, 46, 66}},
	{15, 77, 523, 22, 5, 87, 1, 88, []int{6, 26, 48, 70}},
	{16, 81, 589, 24, 5, 98, 1, 99, []int{6, 26, 50, 74}},
}

var (
	qrGFExp [512]byte
	qrGFLog [256]byte
)

func init() {
	x := 1
	for i := 0; i < 255; i++ {
		qrGFExp[i] = byte(x)
		qrGFLog[x] = byte(i)
		x <<= 1
		if x&0x100 != 0 {
			x ^= 0x11d
		}
	}
	for i := 255; i < 512; i++ {
		qrGFExp[i] = qrGFExp[i-255]
	}
}

func qrGFMul(a, b byte) byte {
	if a == 0 || b == 0 {
		return 0
	}
	return qrGFExp[int(qrGFLog[a])+int(qrGFLog[b])]
}

func qrRSGenerator(degree int) []byte {
	gen := []byte{1}
	for i := 0; i < degree; i++ {
		next := make([]byte, len(gen)+1)
		root := qrGFExp[i]
		for j := range gen {
			next[j] ^= gen[j]
			next[j+1] ^= qrGFMul(gen[j], root)
		}
		gen = next
	}
	return gen
}

func qrRSRemainder(data []byte, ecLen int) []byte {
	gen := qrRSGenerator(ecLen)
	rem := make([]byte, ecLen)
	for _, b := range data {
		factor := b ^ rem[0]
		copy(rem, rem[1:])
		rem[ecLen-1] = 0
		if factor != 0 {
			for j := 0; j < ecLen; j++ {
				rem[j] ^= qrGFMul(gen[j+1], factor)
			}
		}
	}
	return rem
}

type qrBitBuf struct {
	bits []bool
}

func (b *qrBitBuf) appendBits(val uint32, n int) {
	for i := n - 1; i >= 0; i-- {
		b.bits = append(b.bits, ((val>>uint(i))&1) == 1)
	}
}

func encodeQRMatrix(payload string) ([][]bool, error) {
	raw := []byte(payload)
	var spec *qrVersionSpec
	for i := range qrLevelLSpecs {
		s := &qrLevelLSpecs[i]
		ccBits := 8
		if s.ver >= 10 {
			ccBits = 16
		}
		if 4+ccBits+len(raw)*8 <= s.dataCW*8 {
			spec = s
			break
		}
	}
	if spec == nil {
		return nil, fmt.Errorf("QR payload too large (%d bytes)", len(raw))
	}

	var bb qrBitBuf
	bb.appendBits(0b0100, 4) // Byte mode
	if spec.ver >= 10 {
		bb.appendBits(uint32(len(raw)), 16)
	} else {
		bb.appendBits(uint32(len(raw)), 8)
	}
	for _, c := range raw {
		bb.appendBits(uint32(c), 8)
	}
	capBits := spec.dataCW * 8
	term := capBits - len(bb.bits)
	if term > 4 {
		term = 4
	}
	bb.appendBits(0, term)
	if pad := (8 - (len(bb.bits) % 8)) % 8; pad > 0 {
		bb.appendBits(0, pad)
	}
	padBytes := []byte{0xEC, 0x11}
	for pi := 0; len(bb.bits) < capBits; pi++ {
		bb.appendBits(uint32(padBytes[pi%2]), 8)
	}
	dataCW := make([]byte, spec.dataCW)
	for i := 0; i < spec.dataCW; i++ {
		var v byte
		for bit := 0; bit < 8; bit++ {
			v <<= 1
			if bb.bits[i*8+bit] {
				v |= 1
			}
		}
		dataCW[i] = v
	}

	// Split into RS blocks & interleave.
	totalBlocks := spec.g1Blocks + spec.g2Blocks
	dataBlocks := make([][]byte, 0, totalBlocks)
	ecBlocks := make([][]byte, 0, totalBlocks)
	off := 0
	for i := 0; i < spec.g1Blocks; i++ {
		blk := dataCW[off : off+spec.g1DataCW]
		off += spec.g1DataCW
		dataBlocks = append(dataBlocks, blk)
		ecBlocks = append(ecBlocks, qrRSRemainder(blk, spec.ecPerBlock))
	}
	for i := 0; i < spec.g2Blocks; i++ {
		blk := dataCW[off : off+spec.g2DataCW]
		off += spec.g2DataCW
		dataBlocks = append(dataBlocks, blk)
		ecBlocks = append(ecBlocks, qrRSRemainder(blk, spec.ecPerBlock))
	}
	maxDataLen := spec.g1DataCW
	if spec.g2Blocks > 0 && spec.g2DataCW > maxDataLen {
		maxDataLen = spec.g2DataCW
	}
	finalCW := make([]byte, 0, spec.dataCW+totalBlocks*spec.ecPerBlock)
	for i := 0; i < maxDataLen; i++ {
		for _, blk := range dataBlocks {
			if i < len(blk) {
				finalCW = append(finalCW, blk[i])
			}
		}
	}
	for i := 0; i < spec.ecPerBlock; i++ {
		for _, blk := range ecBlocks {
			finalCW = append(finalCW, blk[i])
		}
	}

	n := spec.size
	modules := make([][]bool, n)
	isFunc := make([][]bool, n)
	for y := 0; y < n; y++ {
		modules[y] = make([]bool, n)
		isFunc[y] = make([]bool, n)
	}
	setFunc := func(x, y int, dark bool) {
		if x >= 0 && x < n && y >= 0 && y < n {
			modules[y][x] = dark
			isFunc[y][x] = true
		}
	}

	// Finder patterns + separators.
	drawFinder := func(cx, cy int) {
		for dy := -4; dy <= 4; dy++ {
			for dx := -4; dx <= 4; dx++ {
				dist := maxInt(absInt(dx), absInt(dy))
				dark := dist != 2 && dist != 4
				setFunc(cx+dx, cy+dy, dark)
			}
		}
	}
	drawFinder(3, 3)
	drawFinder(n-4, 3)
	drawFinder(3, n-4)

	// Timing patterns.
	for i := 8; i < n-8; i++ {
		setFunc(i, 6, i%2 == 0)
		setFunc(6, i, i%2 == 0)
	}

	// Alignment patterns.
	for i, ay := range spec.alignCoords {
		for j, ax := range spec.alignCoords {
			if (i == 0 && j == 0) || (i == 0 && j == len(spec.alignCoords)-1) || (i == len(spec.alignCoords)-1 && j == 0) {
				continue
			}
			for dy := -2; dy <= 2; dy++ {
				for dx := -2; dx <= 2; dx++ {
					dist := maxInt(absInt(dx), absInt(dy))
					setFunc(ax+dx, ay+dy, dist != 1)
				}
			}
		}
	}

	// Reserve format info + dark module.
	for i := 0; i < 9; i++ {
		if i != 6 {
			setFunc(8, i, false)
			setFunc(i, 8, false)
		}
	}
	for i := 0; i < 8; i++ {
		setFunc(n-1-i, 8, false)
		setFunc(8, n-1-i, false)
	}
	setFunc(8, n-8, true)

	// Version info for Version >= 7.
	if spec.ver >= 7 {
		rem := spec.ver
		for i := 0; i < 12; i++ {
			rem = (rem << 1) ^ ((rem >> 11) * 0x1F25)
		}
		bits := (spec.ver << 12) | rem
		for i := 0; i < 18; i++ {
			dark := ((bits >> uint(i)) & 1) == 1
			a := n - 11 + i%3
			b := i / 3
			setFunc(a, b, dark)
			setFunc(b, a, dark)
		}
	}

	// Place data bits in zigzag columns.
	bitIdx := 0
	totalBits := len(finalCW) * 8
	for right := n - 1; right >= 1; right -= 2 {
		if right == 6 {
			right = 5
		}
		upward := ((right + 1) & 2) == 0
		for vert := 0; vert < n; vert++ {
			y := vert
			if upward {
				y = n - 1 - vert
			}
			for j := 0; j < 2; j++ {
				x := right - j
				if !isFunc[y][x] {
					dark := false
					if bitIdx < totalBits {
						dark = ((finalCW[bitIdx>>3] >> uint(7-(bitIdx&7))) & 1) == 1
						bitIdx++
					}
					modules[y][x] = dark
				}
			}
		}
	}

	// Choose lowest-penalty mask (0..7).
	bestMask := 0
	bestPenalty := int(^uint(0) >> 1)
	var bestGrid [][]bool
	for mask := 0; mask < 8; mask++ {
		cand := make([][]bool, n)
		for y := 0; y < n; y++ {
			cand[y] = make([]bool, n)
			for x := 0; x < n; x++ {
				v := modules[y][x]
				if !isFunc[y][x] && qrMaskBit(mask, x, y) {
					v = !v
				}
				cand[y][x] = v
			}
		}
		qrWriteFormatBits(cand, mask)
		p := qrPenalty(cand)
		if p < bestPenalty {
			bestPenalty = p
			bestMask = mask
			bestGrid = cand
		}
	}
	_ = bestMask
	return bestGrid, nil
}

func qrMaskBit(mask, x, y int) bool {
	switch mask {
	case 0:
		return (x+y)%2 == 0
	case 1:
		return y%2 == 0
	case 2:
		return x%3 == 0
	case 3:
		return (x+y)%3 == 0
	case 4:
		return (y/2+x/3)%2 == 0
	case 5:
		return (x*y)%2+(x*y)%3 == 0
	case 6:
		return ((x*y)%2+(x*y)%3)%2 == 0
	default:
		return ((x+y)%2+(x*y)%3)%2 == 0
	}
}

func qrWriteFormatBits(m [][]bool, mask int) {
	// ECC Level L format indicator = 01.
	data := (0b01 << 3) | mask
	rem := data
	for i := 0; i < 10; i++ {
		rem = (rem << 1) ^ ((rem >> 9) * 0x537)
	}
	bits := ((data << 10) | rem) ^ 0x5412
	n := len(m)
	for i := 0; i <= 5; i++ {
		m[i][8] = ((bits >> uint(i)) & 1) == 1
	}
	m[7][8] = ((bits >> 6) & 1) == 1
	m[8][8] = ((bits >> 7) & 1) == 1
	m[8][7] = ((bits >> 8) & 1) == 1
	for i := 9; i < 15; i++ {
		m[8][14-i] = ((bits >> uint(i)) & 1) == 1
	}
	for i := 0; i < 8; i++ {
		m[8][n-1-i] = ((bits >> uint(i)) & 1) == 1
	}
	for i := 8; i < 15; i++ {
		m[n-15+i][8] = ((bits >> uint(i)) & 1) == 1
	}
	m[n-8][8] = true
}

func qrPenalty(m [][]bool) int {
	n := len(m)
	score := 0
	// Adjacent runs in rows & cols.
	for y := 0; y < n; y++ {
		runH, runV := 1, 1
		for x := 1; x < n; x++ {
			if m[y][x] == m[y][x-1] {
				runH++
				if runH == 5 {
					score += 3
				} else if runH > 5 {
					score++
				}
			} else {
				runH = 1
			}
			if m[x][y] == m[x-1][y] {
				runV++
				if runV == 5 {
					score += 3
				} else if runV > 5 {
					score++
				}
			} else {
				runV = 1
			}
		}
	}
	// 2x2 blocks + balance.
	dark := 0
	for y := 0; y < n; y++ {
		for x := 0; x < n; x++ {
			if m[y][x] {
				dark++
			}
			if y < n-1 && x < n-1 {
				c := m[y][x]
				if c == m[y][x+1] && c == m[y+1][x] && c == m[y+1][x+1] {
					score += 3
				}
			}
		}
	}
	total := n * n
	k := absInt(dark*20-total*10) / total
	score += k * 10
	return score
}

func absInt(v int) int {
	if v < 0 {
		return -v
	}
	return v
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}

// renderQRSVG encodes payload into a crisp, self-contained inline SVG QR code with 4-module quiet zone.
// Contiguous horizontal runs are merged to halve SVG size and results are cached in memory.
func renderQRSVG(payload, ariaLabel string) string {
	cacheKey := ariaLabel + "\x00" + payload
	qrSvgCacheMu.RLock()
	if cached, ok := qrSvgCache[cacheKey]; ok {
		qrSvgCacheMu.RUnlock()
		return cached
	}
	qrSvgCacheMu.RUnlock()

	grid, err := encodeQRMatrix(payload)
	if err != nil || len(grid) == 0 {
		return ""
	}
	const quiet = 4
	n := len(grid)
	dim := n + quiet*2
	var path strings.Builder
	for y := 0; y < n; y++ {
		for x := 0; x < n; {
			if !grid[y][x] {
				x++
				continue
			}
			run := 1
			for x+run < n && grid[y][x+run] {
				run++
			}
			fmt.Fprintf(&path, "M%d,%dh%dv1h-%dz", x+quiet, y+quiet, run, run)
			x += run
		}
	}
	svg := fmt.Sprintf(
		`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %d %d" role="img" aria-label="%s" shape-rendering="crispEdges"><rect width="%d" height="%d" fill="#ffffff"/><path fill="#111111" d="%s"/></svg>`,
		dim, dim, html.EscapeString(ariaLabel), dim, dim, path.String(),
	)
	qrSvgCacheMu.Lock()
	if len(qrSvgCache) >= 32 {
		qrSvgCache = make(map[string]string)
	}
	qrSvgCache[cacheKey] = svg
	qrSvgCacheMu.Unlock()
	return svg
}
