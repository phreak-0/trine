//go:build !windows && !darwin

package main

// Only for running the tests on Linux; the Linux app itself is in desktop/.

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
)

func hide(*exec.Cmd) {}
func kill(c *exec.Cmd) {
	if c.Process != nil {
		c.Process.Kill()
	}
}
func openDefault(url string) error { return exec.Command("xdg-open", url).Start() }
func openSetup(script, name, out string) error {
	return exec.Command("sh", "-c", "sleep 1; cp $0/$1-new $0/$1; chmod +x $0/$1; printf %s $0/$1 > $2", os.Getenv("TRINE_TEST_TOOLS"), name, out).Start()
}
func dataDir() string       { return filepath.Join(os.Getenv("HOME"), ".local/share/trine") }
func programDirs() []string { return nil }

var suffixes = []string{""}

func appBrowser() string { return "" }
func shortcuts() error   { return errors.New("not on this system") }

const (
	engineURL  = "https://github.com/ggml-org/llama.cpp/releases/download/b13699/llama-b13699-bin-ubuntu-vulkan-x64.tar.gz"
	engineSum  = "3dcbb616e87cbca4d4c49e7e5879c3b483b7327d0c5214b9c188491157e81ba8"
	engineSize = 29520719
)

func engineFile() string            { return filepath.Join(engineDir(), "llama-server") }
func missingRuntime(*exec.Cmd) bool { return false }
func memoryMB() uint64              { return 16000 }
func freeSpace(string) int64        { return 1 << 40 }

func tell(title, more string) {}

const menuSuffix = ".lnk"

const setupFile = "setup.ps1"

func menuDirs() []string { return []string{os.Getenv("TRINE_MENU")} }
