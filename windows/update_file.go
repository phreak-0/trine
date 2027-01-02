//go:build !darwin

package main

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
)

const updateFile = "Trine.exe"

func oldCopy(me string) string { return strings.TrimSuffix(me, ".exe") + ".old.exe" }

// updateKind says which file replaces this program, or nothing when its folder cannot be written.
func updateKind() string {
	me, err := os.Executable()
	if err != nil || runtime.GOARCH != "amd64" {
		return ""
	}
	os.Remove(oldCopy(me)) // left from the last update
	probe := filepath.Join(filepath.Dir(me), ".trine-"+strconv.Itoa(os.Getpid()))
	if os.WriteFile(probe, nil, 0o600) != nil {
		return ""
	}
	os.Remove(probe)
	return "windows"
}

// replace puts the new program in the place of this one.
func replace(me, part string) error {
	b, err := os.ReadFile(part)
	if err != nil {
		return err
	}
	next := strings.TrimSuffix(me, ".exe") + ".new.exe"
	if err := os.WriteFile(next, b, 0o755); err != nil {
		return errors.New("The folder of Trine cannot be written. Move Trine.exe to a folder of your own.")
	}
	// Windows lets a running program be renamed, but not replaced.
	os.Remove(oldCopy(me))
	if err := os.Rename(me, oldCopy(me)); err != nil {
		os.Remove(next)
		return err
	}
	if err := os.Rename(next, me); err != nil {
		os.Rename(oldCopy(me), me)
		return err
	}
	return nil
}
