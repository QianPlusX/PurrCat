//go:build windows

package main

import (
	"fmt"
	"os"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"unicode/utf16"
	"unsafe"
)

var (
	modShell32 = syscall.NewLazyDLL("shell32.dll")

	pShellNotifyIconW       = modShell32.NewProc("Shell_NotifyIconW")
	pGetModuleHandleW       = modKernel32.NewProc("GetModuleHandleW")
	pRegisterClassExW       = modUser32.NewProc("RegisterClassExW")
	pCreateWindowExW        = modUser32.NewProc("CreateWindowExW")
	pDefWindowProcW         = modUser32.NewProc("DefWindowProcW")
	pDestroyWindow          = modUser32.NewProc("DestroyWindow")
	pGetMessageW            = modUser32.NewProc("GetMessageW")
	pTranslateMessage       = modUser32.NewProc("TranslateMessage")
	pDispatchMessageW       = modUser32.NewProc("DispatchMessageW")
	pPostQuitMessage        = modUser32.NewProc("PostQuitMessage")
	pRegisterWindowMessageW = modUser32.NewProc("RegisterWindowMessageW")
	pCreatePopupMenu        = modUser32.NewProc("CreatePopupMenu")
	pDestroyMenu            = modUser32.NewProc("DestroyMenu")
	pAppendMenuW            = modUser32.NewProc("AppendMenuW")
	pTrackPopupMenuEx       = modUser32.NewProc("TrackPopupMenuEx")
	pGetCursorPos           = modUser32.NewProc("GetCursorPos")
	pLoadIconW              = modUser32.NewProc("LoadIconW")
	pCreateIconIndirect     = modUser32.NewProc("CreateIconIndirect")
	pDestroyIcon            = modUser32.NewProc("DestroyIcon")
	pCreateDIBSection       = modGdi32.NewProc("CreateDIBSection")
	pCreateBitmap           = modGdi32.NewProc("CreateBitmap")
)

const (
	wmDestroy     = 0x0002
	wmCommand     = 0x0111
	wmNull        = 0x0000
	wmApp         = 0x8000
	wmTrayIcon    = wmApp + 1
	wmTrayRefresh = wmApp + 2
	wmTrayBalloon = wmApp + 3
	wmTrayQuit    = wmApp + 4

	wmLButtonDblClk = 0x0203
	wmRButtonUp     = 0x0205
	wmContextMenu   = 0x007B

	nimAdd    = 0x00000000
	nimModify = 0x00000001
	nimDelete = 0x00000002

	nifMessage = 0x00000001
	nifIcon    = 0x00000002
	nifTip     = 0x00000004
	nifInfo    = 0x00000010

	niifInfo = 0x00000001

	mfString    = 0x00000000
	mfSeparator = 0x00000800
	mfGrayed    = 0x00000001
	mfChecked   = 0x00000008

	tpmLeftAlign   = 0x0000
	tpmBottomAlign = 0x0020
	tpmRightButton = 0x0002

	idiApplication = 32512

	cfUnicodeText = 13
	gmemMoveable  = 0x0002

	menuIDCopyPair      = 1001
	menuIDOpenPairUI    = 1002
	menuIDRescanUSB     = 1003
	menuIDToggleStop    = 1004
	menuIDToggleStartup = 1005
	menuIDOpenCfgDir    = 1006
	menuIDToggleConsole = 1007
	menuIDCopyToken     = 1008
	menuIDQuit          = 1099
)

type trayPoint struct {
	X, Y int32
}

type trayMsg struct {
	HWnd    uintptr
	Message uint32
	WParam  uintptr
	LParam  uintptr
	Time    uint32
	Pt      trayPoint
}

type trayWndClassExW struct {
	CbSize        uint32
	Style         uint32
	LpfnWndProc   uintptr
	CbClsExtra    int32
	CbWndExtra    int32
	HInstance     uintptr
	HIcon         uintptr
	HCursor       uintptr
	HbrBackground uintptr
	LpszMenuName  *uint16
	LpszClassName *uint16
	HIconSm       uintptr
}

type trayGUID struct {
	Data1 uint32
	Data2 uint16
	Data3 uint16
	Data4 [8]byte
}

type trayNotifyIconDataW struct {
	CbSize           uint32
	HWnd             uintptr
	UID              uint32
	UFlags           uint32
	UCallbackMessage uint32
	HIcon            uintptr
	SzTip            [128]uint16
	DwState          uint32
	DwStateMask      uint32
	SzInfo           [256]uint16
	UVersion         uint32
	SzInfoTitle      [64]uint16
	DwInfoFlags      uint32
	GuidItem         trayGUID
	HBalloonIcon     uintptr
}

type trayBitmapInfoHeader struct {
	BiSize          uint32
	BiWidth         int32
	BiHeight        int32
	BiPlanes        uint16
	BiBitCount      uint16
	BiCompression   uint32
	BiSizeImage     uint32
	BiXPelsPerMeter int32
	BiYPelsPerMeter int32
	BiClrUsed       uint32
	BiClrImportant  uint32
}

type trayBitmapInfo struct {
	BmiHeader trayBitmapInfoHeader
	BmiColors [1]uint32
}

type trayIconInfo struct {
	FIcon    int32
	XHotspot uint32
	YHotspot uint32
	HbmMask  uintptr
	HbmColor uintptr
}

// TrayController abstracts the OS system tray icon & desktop notifications.
type TrayController struct {
	agent           *DesktopAgent
	onQuit          func()
	mu              sync.Mutex
	hwnd            uintptr
	iconIdle        uintptr
	iconConnected   uintptr
	active          bool
	consoleVisible  bool
	pendingTitle    string
	pendingBody     string
	wmTaskbarCreate uint32
	doneCh          chan struct{}
}

var (
	activeTrayMu sync.RWMutex
	activeTray   *TrayController
)

func startSystemTray(agent *DesktopAgent, consoleVisible bool, onQuit func()) *TrayController {
	tc := &TrayController{
		agent:          agent,
		onQuit:         onQuit,
		consoleVisible: consoleVisible,
		doneCh:         make(chan struct{}),
	}
	ready := make(chan bool, 1)
	go tc.runMessageLoop(ready)
	ok := <-ready
	if !ok {
		return nil
	}
	return tc
}

func (t *TrayController) Active() bool {
	if t == nil {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.active
}

func (t *TrayController) Refresh() {
	if t == nil {
		return
	}
	t.mu.Lock()
	hwnd := t.hwnd
	t.mu.Unlock()
	if hwnd != 0 {
		pPostMessageW.Call(hwnd, wmTrayRefresh, 0, 0)
	}
}

func (t *TrayController) Notify(title, body string) {
	if t == nil {
		return
	}
	t.mu.Lock()
	t.pendingTitle = title
	t.pendingBody = body
	hwnd := t.hwnd
	t.mu.Unlock()
	if hwnd != 0 {
		pPostMessageW.Call(hwnd, wmTrayBalloon, 0, 0)
	}
}

func (t *TrayController) Stop() {
	if t == nil {
		return
	}
	t.mu.Lock()
	hwnd := t.hwnd
	t.mu.Unlock()
	if hwnd != 0 {
		pPostMessageW.Call(hwnd, wmTrayQuit, 0, 0)
	}
	<-t.doneCh
}

func sendNonWinOrNoopNotify(title, body string) {}

func (t *TrayController) runMessageLoop(ready chan<- bool) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	defer close(t.doneCh)

	hInst, _, _ := pGetModuleHandleW.Call(0)
	className, _ := syscall.UTF16PtrFromString("GaliaisDesktopTrayWindowClass")
	tbName, _ := syscall.UTF16PtrFromString("TaskbarCreated")
	tbMsg, _, _ := pRegisterWindowMessageW.Call(uintptr(unsafe.Pointer(tbName)))
	t.wmTaskbarCreate = uint32(tbMsg)

	activeTrayMu.Lock()
	activeTray = t
	activeTrayMu.Unlock()
	defer func() {
		activeTrayMu.Lock()
		if activeTray == t {
			activeTray = nil
		}
		activeTrayMu.Unlock()
	}()

	wc := trayWndClassExW{
		CbSize:        uint32(unsafe.Sizeof(trayWndClassExW{})),
		LpfnWndProc:   syscall.NewCallback(trayWndProc),
		HInstance:     hInst,
		LpszClassName: className,
	}
	pRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))

	winTitle, _ := syscall.UTF16PtrFromString("PurrCat Desktop Agent")
	hwnd, _, _ := pCreateWindowExW.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(winTitle)),
		0,
		0, 0, 0, 0,
		0, 0, hInst, 0,
	)
	if hwnd == 0 {
		ready <- false
		return
	}

	t.iconIdle = createGaliaisTrayIcon(false)
	t.iconConnected = createGaliaisTrayIcon(true)
	if t.iconIdle == 0 {
		t.iconIdle, _, _ = pLoadIconW.Call(0, idiApplication)
	}
	if t.iconConnected == 0 {
		t.iconConnected = t.iconIdle
	}

	t.mu.Lock()
	t.hwnd = hwnd
	t.mu.Unlock()

	added := t.addOrUpdateIcon(nimAdd, "", "")
	t.mu.Lock()
	t.active = added
	t.mu.Unlock()
	ready <- added
	if !added {
		pDestroyWindow.Call(hwnd)
	}

	var msg trayMsg
	for added {
		ret, _, _ := pGetMessageW.Call(uintptr(unsafe.Pointer(&msg)), 0, 0, 0)
		if int32(ret) <= 0 {
			break
		}
		pTranslateMessage.Call(uintptr(unsafe.Pointer(&msg)))
		pDispatchMessageW.Call(uintptr(unsafe.Pointer(&msg)))
	}

	if added {
		t.removeIcon()
	}
	if t.iconConnected != 0 && t.iconConnected != t.iconIdle {
		pDestroyIcon.Call(t.iconConnected)
	}
	if t.iconIdle != 0 {
		pDestroyIcon.Call(t.iconIdle)
	}
	t.mu.Lock()
	t.active = false
	t.hwnd = 0
	t.mu.Unlock()
}

func trayWndProc(hwnd uintptr, msg uint32, wParam, lParam uintptr) uintptr {
	activeTrayMu.RLock()
	t := activeTray
	activeTrayMu.RUnlock()
	if t == nil {
		r, _, _ := pDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
		return r
	}

	if t.wmTaskbarCreate != 0 && msg == t.wmTaskbarCreate {
		if !t.addOrUpdateIcon(nimAdd, "", "") {
			pPostMessageW.Call(hwnd, wmTrayQuit, 0, 0)
		}
		return 0
	}

	switch msg {
	case wmTrayIcon:
		ev := uint32(lParam & 0xffff)
		if ev == wmRButtonUp || ev == wmContextMenu {
			t.showContextMenu()
			return 0
		}
		if ev == wmLButtonDblClk {
			openURLInBrowser(t.agent.localPairUIURL())
			return 0
		}
	case wmTrayRefresh:
		t.addOrUpdateIcon(nimModify, "", "")
		return 0
	case wmTrayBalloon:
		t.mu.Lock()
		title := t.pendingTitle
		body := t.pendingBody
		t.mu.Unlock()
		t.addOrUpdateIcon(nimModify, title, body)
		return 0
	case wmTrayQuit:
		pDestroyWindow.Call(hwnd)
		return 0
	case wmCommand:
		t.handleMenuCommand(uint32(wParam & 0xffff))
		return 0
	case wmDestroy:
		pPostQuitMessage.Call(0)
		return 0
	}
	r, _, _ := pDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
	return r
}

func (t *TrayController) buildTooltip() string {
	a := t.agent
	status := a.surfaceStatus()
	usbCount := a.usbReadyCount()
	if usbCount > 0 {
		return fmt.Sprintf("PurrCat 电脑代理 · %s · :%d · USB 已连接 %d 台手机", status, a.cfg.Port, usbCount)
	}
	return fmt.Sprintf("PurrCat 电脑代理 · %s · :%d · 等待 USB/局域网连接", status, a.cfg.Port)
}

func (t *TrayController) addOrUpdateIcon(action uint32, balloonTitle, balloonBody string) bool {
	icon := t.iconIdle
	if t.agent.usbReadyCount() > 0 {
		icon = t.iconConnected
	}
	var nid trayNotifyIconDataW
	nid.CbSize = uint32(unsafe.Sizeof(nid))
	nid.HWnd = t.hwnd
	nid.UID = 1
	nid.UFlags = nifMessage | nifIcon | nifTip
	nid.UCallbackMessage = wmTrayIcon
	nid.HIcon = icon
	copyUTF16Fixed(nid.SzTip[:], t.buildTooltip())
	if balloonTitle != "" || balloonBody != "" {
		nid.UFlags |= nifInfo
		nid.DwInfoFlags = niifInfo
		copyUTF16Fixed(nid.SzInfoTitle[:], balloonTitle)
		copyUTF16Fixed(nid.SzInfo[:], balloonBody)
	}
	ok, _, _ := pShellNotifyIconW.Call(uintptr(action), uintptr(unsafe.Pointer(&nid)))
	return ok != 0
}

func (t *TrayController) removeIcon() {
	var nid trayNotifyIconDataW
	nid.CbSize = uint32(unsafe.Sizeof(nid))
	nid.HWnd = t.hwnd
	nid.UID = 1
	pShellNotifyIconW.Call(nimDelete, uintptr(unsafe.Pointer(&nid)))
}

func (t *TrayController) showContextMenu() {
	hMenu, _, _ := pCreatePopupMenu.Call()
	if hMenu == 0 {
		return
	}
	defer pDestroyMenu.Call(hMenu)

	a := t.agent
	scheme := "http"
	if a.cfg.TLS {
		scheme = "https"
	}
	statusLine := fmt.Sprintf("PurrCat 电脑代理 · %s://%s:%d", scheme, a.cfg.Host, a.cfg.Port)
	appendTrayMenuItem(hMenu, mfString|mfGrayed, 0, statusLine)

	usbDevs := a.usbDevicesSnapshot()
	usbSummary := "等待连接 USB 手机"
	if len(usbDevs) > 0 {
		var labels []string
		for _, d := range usbDevs {
			name := d.Model
			if name == "" {
				name = d.Serial
			}
			if d.GaliaisRunning && d.Reversed {
				labels = append(labels, name+" · PurrCat 运行中")
			} else if d.GaliaisInstalled && d.Reversed {
				labels = append(labels, name+" · 已就绪")
			} else if d.Reversed {
				labels = append(labels, name+" · USB 通道已通")
			} else {
				labels = append(labels, name+" ("+d.State+")")
			}
		}
		usbSummary = "USB 手机：" + strings.Join(labels, ", ")
	}
	appendTrayMenuItem(hMenu, mfString|mfGrayed, 0, usbSummary)
	appendTrayMenuItem(hMenu, mfSeparator, 0, "")

	appendTrayMenuItem(hMenu, mfString, menuIDCopyToken, "复制配对令牌")
	appendTrayMenuItem(hMenu, mfString, menuIDCopyPair, "复制配对 JSON")
	appendTrayMenuItem(hMenu, mfString, menuIDOpenPairUI, "打开配对与状态页，查看完整令牌")
	appendTrayMenuItem(hMenu, mfString, menuIDRescanUSB, "立即重新识别 USB 手机")
	appendTrayMenuItem(hMenu, mfSeparator, 0, "")

	stopFlags := uintptr(mfString)
	if a.stopFileExists() {
		stopFlags |= mfChecked
	}
	appendTrayMenuItem(hMenu, stopFlags, menuIDToggleStop, "急停，暂停手机操控")

	autostartFlags := uintptr(mfString)
	if isAutostartInstalled() {
		autostartFlags |= mfChecked
	}
	appendTrayMenuItem(hMenu, autostartFlags, menuIDToggleStartup, "开机自动启动")
	appendTrayMenuItem(hMenu, mfString, menuIDOpenCfgDir, "打开配置与日志目录")
	if getConsoleHwnd() != 0 {
		label := "显示运行日志窗口"
		if t.consoleVisible {
			label = "最小化隐藏日志窗口"
		}
		appendTrayMenuItem(hMenu, mfString, menuIDToggleConsole, label)
	}
	appendTrayMenuItem(hMenu, mfSeparator, 0, "")
	appendTrayMenuItem(hMenu, mfString, menuIDQuit, "停止并退出 PurrCat 电脑代理")

	var pt trayPoint
	pGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
	pSetForegroundWindow.Call(t.hwnd)
	pTrackPopupMenuEx.Call(
		hMenu,
		tpmLeftAlign|tpmBottomAlign|tpmRightButton,
		uintptr(pt.X),
		uintptr(pt.Y),
		t.hwnd,
		0,
	)
	pPostMessageW.Call(t.hwnd, wmNull, 0, 0)
}

func (t *TrayController) handleMenuCommand(id uint32) {
	a := t.agent
	switch id {
	case menuIDCopyToken:
		if err := writeWindowsClipboard(a.cfg.Token); err == nil {
			t.Notify("配对令牌已复制", "已复制 64 位配对令牌，可直接粘贴到手机「配对令牌」输入框。")
		} else {
			t.Notify("复制失败", "请从托盘打开配对页手动复制")
		}
	case menuIDCopyPair:
		pairJSON := buildPairingJSON(a.cfg, a.tlsFingerprint)
		if err := writeWindowsClipboard(pairJSON); err == nil {
			t.Notify("配对 JSON 已复制", "请在手机 PurrCat「电脑操控 → 粘贴配对 JSON」中导入。")
		} else {
			t.Notify("复制失败", "请从托盘打开配对页手动复制")
		}
	case menuIDOpenPairUI:
		openURLInBrowser(a.localPairUIURL())
	case menuIDRescanUSB:
		if a.usbWatcher != nil {
			a.usbWatcher.ForceRescan()
			t.Notify("正在识别 USB 手机", "已触发 ADB 通道刷新，运行 PurrCat 的手机将自动连接。")
		}
	case menuIDToggleStop:
		if a.stopFileExists() {
			if err := os.Remove(a.stopFile); err != nil {
				t.Notify("未恢复电脑控制", "请检查急停文件权限")
				return
			}
			t.Notify("已恢复电脑控制", "急停保护已解除，已配对手机可继续操控。")
		} else {
			if err := os.WriteFile(a.stopFile, []byte("stopped from tray\n"), 0o600); err != nil {
				t.Notify("未开启急停", "请立即退出电脑代理并检查目录权限")
				return
			}
			t.Notify("已开启急停保护", "所有远程操控请求已被拦截，可随时从托盘恢复。")
		}
		t.addOrUpdateIcon(nimModify, "", "")
	case menuIDToggleStartup:
		if isAutostartInstalled() {
			if err := manageAutostartService("uninstall", a.cfg); err == nil {
				t.Notify("已关闭开机自启", "PurrCat 电脑代理不再随系统登录启动。")
			} else {
				t.Notify("关闭开机自启失败", err.Error())
			}
		} else {
			if err := manageAutostartService("install", a.cfg); err == nil {
				t.Notify("已开启开机自启", "系统登录时将自动后台驻留并显示托盘图标。")
			} else {
				t.Notify("开启开机自启失败", err.Error())
			}
		}
	case menuIDOpenCfgDir:
		openDirectoryInShell(a.cfgDir)
	case menuIDToggleConsole:
		t.consoleVisible = !t.consoleVisible
		setConsoleVisible(t.consoleVisible)
	case menuIDQuit:
		if t.onQuit != nil {
			go t.onQuit()
		}
		pDestroyWindow.Call(t.hwnd)
	}
}

func appendTrayMenuItem(hMenu uintptr, flags uintptr, id uint32, text string) {
	if flags&mfSeparator != 0 {
		pAppendMenuW.Call(hMenu, flags, 0, 0)
		return
	}
	ptr, _ := syscall.UTF16PtrFromString(text)
	pAppendMenuW.Call(hMenu, flags, uintptr(id), uintptr(unsafe.Pointer(ptr)))
}

func copyUTF16Fixed(dst []uint16, s string) {
	u := utf16.Encode([]rune(s))
	max := len(dst) - 1
	if len(u) > max {
		u = u[:max]
	}
	copy(dst, u)
	dst[len(u)] = 0
}

// createGaliaisTrayIcon synthesizes a crisp 32x32 terracotta rounded-square tray icon
// with a "P" monogram and optional live green connection dot, requiring zero external .ico files.
func createGaliaisTrayIcon(usbConnected bool) uintptr {
	const size = 32
	var bi trayBitmapInfo
	bi.BmiHeader.BiSize = uint32(unsafe.Sizeof(bi.BmiHeader))
	bi.BmiHeader.BiWidth = size
	bi.BmiHeader.BiHeight = -size // top-down DIB
	bi.BmiHeader.BiPlanes = 1
	bi.BmiHeader.BiBitCount = 32

	var bits unsafe.Pointer
	hColor, _, _ := pCreateDIBSection.Call(0, uintptr(unsafe.Pointer(&bi)), 0, uintptr(unsafe.Pointer(&bits)), 0, 0)
	if hColor == 0 || bits == nil {
		return 0
	}
	defer pDeleteObject.Call(hColor)

	pixels := unsafe.Slice((*uint32)(bits), size*size)
	// Terracotta brand palette: #D4603C (BGRA: 0xFFD4603C in uint32 little-endian = A<<24 | R<<16 | G<<8 | B)
	const (
		bgTerracotta = uint32(0xFFD4603C)
		borderWarm   = uint32(0xFFAE4626)
		inkWhite     = uint32(0xFFFFFCF7)
		dotGreen     = uint32(0xFF28A745)
	)
	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			// Rounded square mask with 7px corner radius inside 2..29.
			inRect := x >= 2 && x <= 29 && y >= 2 && y <= 29
			if !inRect {
				continue
			}
			dx := 0
			if x < 9 {
				dx = 9 - x
			} else if x > 22 {
				dx = x - 22
			}
			dy := 0
			if y < 9 {
				dy = 9 - y
			} else if y > 22 {
				dy = y - 22
			}
			distSq := dx*dx + dy*dy
			if distSq > 49 {
				continue
			}
			col := bgTerracotta
			if distSq >= 36 || x == 2 || x == 29 || y == 2 || y == 29 {
				col = borderWarm
			}
			// Keep the P legible when Windows scales the icon down to 16 px.
			stem := x >= 10 && x <= 13 && y >= 8 && y <= 23
			bars := x >= 14 && x <= 18 && (y >= 8 && y <= 10 || y >= 16 && y <= 18)
			bx, by := x-17, y-13
			radiusSq := bx*bx + by*by
			bowl := bx >= 0 && radiusSq <= 30 && radiusSq >= 6
			if stem || bars || bowl {
				col = inkWhite
			}
			pixels[y*size+x] = col
		}
	}

	// Overlay a crisp live green status dot in bottom-right when a USB PurrCat phone is connected.
	if usbConnected {
		cx, cy := 25, 25
		for y := 19; y <= 31; y++ {
			for x := 19; x <= 31; x++ {
				d2 := (x-cx)*(x-cx) + (y-cy)*(y-cy)
				if d2 <= 20 {
					pixels[y*size+x] = dotGreen
				} else if d2 <= 30 {
					pixels[y*size+x] = inkWhite
				}
			}
		}
	}

	hMask, _, _ := pCreateBitmap.Call(size, size, 1, 1, 0)
	if hMask == 0 {
		return 0
	}
	defer pDeleteObject.Call(hMask)

	ii := trayIconInfo{
		FIcon:    1,
		HbmMask:  hMask,
		HbmColor: hColor,
	}
	hIcon, _, _ := pCreateIconIndirect.Call(uintptr(unsafe.Pointer(&ii)))
	return hIcon
}

func sendDesktopNotification(title, body string) error {
	activeTrayMu.RLock()
	tray := activeTray
	activeTrayMu.RUnlock()
	if tray == nil || !tray.Active() {
		return fmt.Errorf("system tray is not active")
	}
	tray.Notify(title, body)
	return nil
}
