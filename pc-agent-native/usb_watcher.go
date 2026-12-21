package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	galiaisAndroidPackage  = "com.galiais.agent"
	galiaisUsbAttachAction = "com.galiais.agent.ACTION_PC_USB_ATTACHED"
	galiaisUsbReceiverComp = "com.galiais.agent/.engine.UsbPcBridgeReceiver"
	defaultAdbServerAddr    = "127.0.0.1:5037"
)

// UsbPhoneInfo describes an Android phone detected over USB via ADB.
type UsbPhoneInfo struct {
	Serial            string `json:"serial"`
	State             string `json:"state"`
	Model             string `json:"model,omitempty"`
	GaliaisInstalled bool   `json:"galiaisInstalled"`
	GaliaisRunning   bool   `json:"galiaisRunning"`
	Reversed          bool   `json:"reversed"`
	ConnectedAt       int64  `json:"connectedAt"`
	LastSyncedAt      int64  `json:"lastSyncedAt"`
}

// UsbPhoneWatcher monitors plugged-in Android devices via ADB host:track-devices
// (event-driven, zero polling), automatically sets up `adb reverse` to the local
// Galiais PC Agent port, detects phones running Galiais, and wakes them immediately.
type UsbPhoneWatcher struct {
	port       int
	adbAddr    string
	onChange   func(devices []UsbPhoneInfo, newlyDetected *UsbPhoneInfo)
	mu         sync.RWMutex
	devices    map[string]*UsbPhoneInfo
	rescanCh   chan struct{}
	lastErr    string
	adbFound   string
	adbChecked bool
}

func newUsbPhoneWatcher(port int, onChange func([]UsbPhoneInfo, *UsbPhoneInfo)) *UsbPhoneWatcher {
	return &UsbPhoneWatcher{
		port:     port,
		adbAddr:  defaultAdbServerAddr,
		onChange: onChange,
		devices:  make(map[string]*UsbPhoneInfo),
		rescanCh: make(chan struct{}, 1),
	}
}

// Snapshot returns a stable sorted copy of all currently attached USB phones.
func (w *UsbPhoneWatcher) Snapshot() []UsbPhoneInfo {
	if w == nil {
		return nil
	}
	w.mu.RLock()
	defer w.mu.RUnlock()
	out := make([]UsbPhoneInfo, 0, len(w.devices))
	for _, d := range w.devices {
		out = append(out, *d)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Serial < out[j].Serial })
	return out
}

// ReadyGaliaisCount returns the number of connected USB phones with Galiais installed and reverse tunnel active.
func (w *UsbPhoneWatcher) ReadyGaliaisCount() int {
	if w == nil {
		return 0
	}
	w.mu.RLock()
	defer w.mu.RUnlock()
	n := 0
	for _, d := range w.devices {
		if d.Reversed && (d.GaliaisInstalled || d.GaliaisRunning) {
			n++
		}
	}
	return n
}

// ForceRescan triggers an immediate ADB probe & reverse re-sync across all connected phones.
func (w *UsbPhoneWatcher) ForceRescan() {
	if w == nil {
		return
	}
	select {
	case w.rescanCh <- struct{}{}:
	default:
	}
}

// Run blocks until ctx is cancelled, continuously tracking USB devices over ADB.
func (w *UsbPhoneWatcher) Run(ctx context.Context) {
	if w == nil {
		return
	}
	backoff := 4 * time.Second
	for {
		if ctx.Err() != nil {
			return
		}
		err := w.trackOnce(ctx)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			w.mu.Lock()
			w.lastErr = err.Error()
			w.mu.Unlock()
			// If ADB daemon isn't running yet, try starting it silently once per cycle.
			if adbBin := w.resolveAdbBinary(); adbBin != "" {
				w.tryStartAdbServer(ctx, adbBin)
				// Retry promptly once after starting ADB server.
				if err2 := w.trackOnce(ctx); err2 == nil || ctx.Err() != nil {
					backoff = 4 * time.Second
					continue
				}
			}
		} else {
			backoff = 4 * time.Second
		}

		select {
		case <-ctx.Done():
			return
		case <-w.rescanCh:
			backoff = 4 * time.Second
		case <-time.After(backoff):
			if backoff < 30*time.Second {
				backoff = backoff * 2
				if backoff > 30*time.Second {
					backoff = 30 * time.Second
				}
			}
		}
	}
}

func (w *UsbPhoneWatcher) trackOnce(ctx context.Context) error {
	dialer := &net.Dialer{Timeout: 2 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", w.adbAddr)
	if err != nil {
		return err
	}
	defer conn.Close()

	// Cancel blocking reads promptly on context cancellation or forced rescan.
	done := make(chan struct{})
	defer close(done)
	go func() {
		select {
		case <-ctx.Done():
			_ = conn.Close()
		case <-w.rescanCh:
			// Trigger immediate re-sync of known devices without tearing down if possible;
			// closing the track socket causes a clean immediate reconnect + full resync.
			_ = conn.Close()
		case <-done:
		}
	}()

	if err := writeAdbMessage(conn, "host:track-devices"); err != nil {
		return err
	}
	if err := readAdbStatus(conn); err != nil {
		return err
	}

	w.mu.Lock()
	w.lastErr = ""
	w.mu.Unlock()

	for {
		payload, err := readAdbLengthPrefixed(conn)
		if err != nil {
			return err
		}
		w.handleTrackUpdate(ctx, parseAdbTrackDevices(payload))
	}
}

// parseAdbTrackDevices parses the newline-separated `<serial>\t<state>` payload from host:track-devices.
func parseAdbTrackDevices(payload string) map[string]string {
	res := make(map[string]string)
	for _, rawLine := range strings.Split(strings.ReplaceAll(payload, "\r\n", "\n"), "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		serial := strings.TrimSpace(fields[0])
		state := strings.TrimSpace(fields[1])
		if serial != "" && state != "" {
			res[serial] = state
		}
	}
	return res
}

func (w *UsbPhoneWatcher) handleTrackUpdate(ctx context.Context, current map[string]string) {
	var toProvision []string
	changed := false

	w.mu.Lock()
	// Remove unplugged devices.
	for serial := range w.devices {
		if _, ok := current[serial]; !ok {
			delete(w.devices, serial)
			changed = true
		}
	}
	// Track new or transitioned devices.
	now := time.Now().UnixMilli()
	for serial, state := range current {
		existing, ok := w.devices[serial]
		if !ok {
			existing = &UsbPhoneInfo{
				Serial:      serial,
				State:       state,
				ConnectedAt: now,
			}
			w.devices[serial] = existing
			changed = true
			if state == "device" {
				toProvision = append(toProvision, serial)
			}
		} else if existing.State != state {
			existing.State = state
			if state != "device" {
				existing.Reversed = false
			} else {
				toProvision = append(toProvision, serial)
			}
			changed = true
		} else if state == "device" && !existing.Reversed {
			toProvision = append(toProvision, serial)
		}
	}
	w.mu.Unlock()

	if changed {
		w.notify(nil)
	}
	for _, serial := range toProvision {
		s := serial
		go w.provisionDevice(ctx, s)
	}
}

func (w *UsbPhoneWatcher) provisionDevice(ctx context.Context, serial string) {
	subCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()

	// 1. Inspect device model & whether Galiais is installed / actively running.
	model := strings.TrimSpace(w.adbShell(subCtx, serial, "getprop ro.product.model"))
	pmOut := strings.TrimSpace(w.adbShell(subCtx, serial, "pm path "+galiaisAndroidPackage))
	installed := strings.Contains(pmOut, "package:")
	running := false
	if installed {
		pidOut := strings.TrimSpace(w.adbShell(subCtx, serial, "pidof "+galiaisAndroidPackage+" 2>/dev/null || ps -A 2>/dev/null | grep -F "+galiaisAndroidPackage))
		running = pidOut != ""
	}

	// 2. Establish `adb reverse tcp:<port> tcp:<port>` so the phone reaches this PC on 127.0.0.1:<port>.
	reversed := false
	if installed || w.port > 0 {
		if err := w.setupReverse(subCtx, serial, w.port); err == nil {
			reversed = true
		}
	}

	// 3. If Galiais is running on the phone, send a zero-secret wake trigger so it auto-recognizes this PC immediately!
	if reversed && running {
		_ = w.adbShell(subCtx, serial, "am broadcast -a "+galiaisUsbAttachAction+" -n "+galiaisUsbReceiverComp+" >/dev/null 2>&1")
	}

	now := time.Now().UnixMilli()
	var newlyDetected *UsbPhoneInfo
	w.mu.Lock()
	if dev, ok := w.devices[serial]; ok && dev.State == "device" {
		wasReady := dev.Reversed && (dev.GaliaisInstalled || dev.GaliaisRunning)
		dev.Model = model
		dev.GaliaisInstalled = installed
		dev.GaliaisRunning = running
		dev.Reversed = reversed
		dev.LastSyncedAt = now
		if reversed && (installed || running) && !wasReady {
			cp := *dev
			newlyDetected = &cp
		}
	}
	w.mu.Unlock()

	w.notify(newlyDetected)
}

func (w *UsbPhoneWatcher) notify(newlyDetected *UsbPhoneInfo) {
	if w.onChange != nil {
		w.onChange(w.Snapshot(), newlyDetected)
	}
}

// setupReverse configures `reverse:forward:tcp:<port>;tcp:<port>` directly over ADB TCP (no popup window),
// falling back to the `adb` executable if needed.
func (w *UsbPhoneWatcher) setupReverse(ctx context.Context, serial string, port int) error {
	if port <= 0 {
		return fmt.Errorf("invalid port %d", port)
	}
	if err := w.setupReverseWire(ctx, serial, port); err == nil {
		return nil
	}
	adbBin := w.resolveAdbBinary()
	if adbBin == "" {
		return fmt.Errorf("adb reverse failed and adb binary not found")
	}
	spec := fmt.Sprintf("tcp:%d", port)
	cmd := exec.CommandContext(ctx, adbBin, "-s", serial, "reverse", spec, spec)
	configureHiddenCmd(cmd)
	return cmd.Run()
}

func (w *UsbPhoneWatcher) setupReverseWire(ctx context.Context, serial string, port int) error {
	conn, err := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp", w.adbAddr)
	if err != nil {
		return err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(4 * time.Second))

	if err := writeAdbMessage(conn, "host:transport:"+serial); err != nil {
		return err
	}
	if err := readAdbStatus(conn); err != nil {
		return err
	}
	revCmd := fmt.Sprintf("reverse:forward:tcp:%d;tcp:%d", port, port)
	if err := writeAdbMessage(conn, revCmd); err != nil {
		return err
	}
	if err := readAdbStatus(conn); err != nil {
		return err
	}
	// adbd sends a second OKAY/FAIL after actually binding the reverse listener on the phone.
	_ = conn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
	if err := readAdbStatus(conn); err != nil {
		// Some older ADB servers only emit one OKAY before EOF.
		if err != io.EOF {
			return err
		}
	}
	return nil
}

func (w *UsbPhoneWatcher) adbShell(ctx context.Context, serial, shellCmd string) string {
	conn, err := (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp", w.adbAddr)
	if err != nil {
		return ""
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(4 * time.Second))

	if err := writeAdbMessage(conn, "host:transport:"+serial); err != nil {
		return ""
	}
	if err := readAdbStatus(conn); err != nil {
		return ""
	}
	if err := writeAdbMessage(conn, "shell:"+shellCmd); err != nil {
		return ""
	}
	if err := readAdbStatus(conn); err != nil {
		return ""
	}
	out, _ := io.ReadAll(io.LimitReader(conn, 16*1024))
	return string(out)
}

func (w *UsbPhoneWatcher) resolveAdbBinary() string {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.adbChecked && w.adbFound != "" {
		return w.adbFound
	}
	w.adbChecked = true
	w.adbFound = findAdbBinary()
	return w.adbFound
}

func (w *UsbPhoneWatcher) tryStartAdbServer(ctx context.Context, adbBin string) {
	subCtx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	cmd := exec.CommandContext(subCtx, adbBin, "start-server")
	configureHiddenCmd(cmd)
	_ = cmd.Run()
}

// findAdbBinary locates `adb` in PATH or standard Android SDK installation directories.
func findAdbBinary() string {
	exeName := "adb"
	if runtime.GOOS == "windows" {
		exeName = "adb.exe"
	}
	if p, err := exec.LookPath(exeName); err == nil && p != "" {
		return p
	}
	home, _ := os.UserHomeDir()
	var candidates []string
	for _, envKey := range []string{"ANDROID_HOME", "ANDROID_SDK_ROOT"} {
		if v := strings.TrimSpace(os.Getenv(envKey)); v != "" {
			candidates = append(candidates, filepath.Join(v, "platform-tools", exeName))
		}
	}
	switch runtime.GOOS {
	case "windows":
		if localAppData := strings.TrimSpace(os.Getenv("LOCALAPPDATA")); localAppData != "" {
			candidates = append(candidates, filepath.Join(localAppData, "Android", "Sdk", "platform-tools", exeName))
		}
		if home != "" {
			candidates = append(candidates,
				filepath.Join(home, "AppData", "Local", "Android", "Sdk", "platform-tools", exeName),
				filepath.Join(home, "scoop", "shims", exeName),
			)
		}
		candidates = append(candidates,
			`C:\Android\platform-tools\adb.exe`,
			`C:\platform-tools\adb.exe`,
			`D:\Android\Sdk\platform-tools\adb.exe`,
			`E:\Android\Sdk\platform-tools\adb.exe`,
			`E:\WorkSpace\android_sdk\platform-tools\adb.exe`,
			`D:\WorkSpace\android_sdk\platform-tools\adb.exe`,
		)
	case "darwin":
		if home != "" {
			candidates = append(candidates, filepath.Join(home, "Library", "Android", "sdk", "platform-tools", exeName))
		}
		candidates = append(candidates, "/opt/homebrew/bin/adb", "/usr/local/bin/adb")
	default:
		if home != "" {
			candidates = append(candidates, filepath.Join(home, "Android", "Sdk", "platform-tools", exeName))
		}
		candidates = append(candidates, "/usr/bin/adb", "/usr/local/bin/adb")
	}
	for _, c := range candidates {
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c
		}
	}
	return ""
}

func writeAdbMessage(w io.Writer, msg string) error {
	framed := fmt.Sprintf("%04x%s", len(msg), msg)
	_, err := io.WriteString(w, framed)
	return err
}

func readAdbStatus(r io.Reader) error {
	var hdr [4]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return err
	}
	status := string(hdr[:])
	if status == "OKAY" {
		return nil
	}
	if status == "FAIL" {
		msg, err := readAdbLengthPrefixed(r)
		if err != nil {
			return fmt.Errorf("adb FAIL")
		}
		return fmt.Errorf("adb FAIL: %s", msg)
	}
	return fmt.Errorf("unexpected adb status: %q", status)
}

func readAdbLengthPrefixed(r io.Reader) (string, error) {
	var lenBuf [4]byte
	if _, err := io.ReadFull(r, lenBuf[:]); err != nil {
		return "", err
	}
	n, err := strconv.ParseInt(string(lenBuf[:]), 16, 32)
	if err != nil || n < 0 || n > 1024*1024 {
		return "", fmt.Errorf("invalid adb length %q", string(lenBuf[:]))
	}
	if n == 0 {
		return "", nil
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(r, buf); err != nil {
		return "", err
	}
	return string(buf), nil
}
