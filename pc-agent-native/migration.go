package main

import (
	"fmt"
	"os"
	"path/filepath"
)

const previousName = "solbraid"
const previousDesktop = "." + previousName + "-pc-agent"
const desktopDir = ".galiais-pc-agent"

// Import the old pairing only once. Never move an installed executable, lock or audit log.
func importDesktopState(home string) error {
	old, current := filepath.Join(home, previousDesktop), filepath.Join(home, desktopDir)
	info, err := os.Lstat(old)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return fmt.Errorf("旧电脑端配置目录无效")
	}
	if err := os.MkdirAll(current, 0700); err != nil {
		return err
	}
	if info, err := os.Lstat(current); err != nil || !info.IsDir() {
		return fmt.Errorf("电脑端配置目录无效")
	}
	if _, err := os.Lstat(filepath.Join(current, "config.json")); !os.IsNotExist(err) {
		return err
	}
	// Create STOP first. A partial upgrade must never expose an active desktop.
	for _, name := range []string{"STOP", "tls", "config.json"} {
		source := filepath.Join(old, name)
		info, err := os.Lstat(source)
		if os.IsNotExist(err) {
			continue
		}
		if err != nil {
			return err
		}
		if name == "tls" {
			if !info.IsDir() {
				return fmt.Errorf("旧证书目录无效")
			}
			dst := filepath.Join(current, name)
			if err := os.MkdirAll(dst, 0700); err != nil {
				return err
			}
			if info, err := os.Lstat(dst); err != nil || !info.IsDir() {
				return fmt.Errorf("证书目录无效")
			}
			for _, file := range []string{"server.key", "server.crt"} {
				if err := copyDesktopSetting(filepath.Join(source, file), filepath.Join(dst, file)); err != nil {
					return err
				}
			}
		} else if err := copyDesktopSetting(source, filepath.Join(current, name)); err != nil {
			return err
		}
	}
	return nil
}

func copyDesktopSetting(source, target string) error {
	info, err := os.Lstat(source)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() > 4<<20 {
		return fmt.Errorf("电脑端配置文件无效")
	}
	data, err := os.ReadFile(source)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(target), ".upgrade-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, writeErr := tmp.Write(data)
	if err := tmp.Close(); err != nil {
		return err
	}
	if writeErr != nil {
		return writeErr
	}
	if err := os.Link(tmp.Name(), target); !os.IsExist(err) {
		return err
	}
	return nil
}
