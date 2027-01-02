package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
)

// A group of its own, so that what the tool starts ends with it.
func hide(c *exec.Cmd) { c.SysProcAttr = &syscall.SysProcAttr{Setpgid: true} }

func kill(c *exec.Cmd) {
	if c.Process != nil && syscall.Kill(-c.Process.Pid, syscall.SIGKILL) != nil {
		c.Process.Kill()
	}
}

func openDefault(url string) error { return exec.Command("/usr/bin/open", url).Start() }

const setupFile = "setup.sh"

// openSetup shows a Terminal window that installs the official helper and signs in.
func openSetup(script, name, out string) error {
	q := func(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }
	file := filepath.Join(filepath.Dir(script), "Trine setup.command")
	if err := os.WriteFile(file, []byte("#!/bin/bash\nclear\nexec /bin/bash "+q(script)+" "+q(name)+" "+q(out)+"\n"), 0o700); err != nil {
		return err
	}
	return exec.Command("/usr/bin/open", "-a", "Terminal", file).Run()
}

func dataDir() string { return filepath.Join(home(), "Library", "Application Support", "Trine") }

// programDirs: an app that is opened from the Finder does not get the folders of the Terminal.
func programDirs() []string {
	h := home()
	return []string{filepath.Join(h, ".local", "bin"), filepath.Join(h, ".codex", "bin"), "/opt/homebrew/bin", "/usr/local/bin", filepath.Join(h, ".npm-global", "bin"), filepath.Join(h, ".bun", "bin")}
}

var suffixes = []string{""}

// appBrowser finds a browser that can draw a page as a plain app window. Safari cannot, so without one of these it opens a tab.
func appBrowser() string {
	for _, app := range []string{"Google Chrome", "Microsoft Edge", "Brave Browser", "Chromium", "Vivaldi"} {
		for _, root := range []string{"/Applications", filepath.Join(home(), "Applications")} {
			if p := filepath.Join(root, app+".app", "Contents", "MacOS", app); isFile(p) {
				return p
			}
		}
	}
	return ""
}

func shortcuts() error { return errors.New("not on this system") }

// The engine for Apple silicon. Macs with an Intel processor can use Ollama or LM Studio.
var engineURL = map[bool]string{true: "https://github.com/ggml-org/llama.cpp/releases/download/b13699/llama-b13699-bin-macos-arm64.tar.gz"}[runtime.GOARCH == "arm64"]

const (
	engineSum  = "cc675b0ccfb2d361e8098de3af1179b7cf9cf50ac35eef3cd5b51f3caf0bdec7"
	engineSize = 17924719
)

func engineFile() string            { return filepath.Join(engineDir(), "llama-server") }
func missingRuntime(*exec.Cmd) bool { return false }

func memoryMB() uint64 {
	b, _ := exec.Command("/usr/sbin/sysctl", "-n", "hw.memsize").Output()
	n, _ := strconv.ParseUint(strings.TrimSpace(string(b)), 10, 64)
	return n >> 20
}

func freeSpace(dir string) int64 {
	var s syscall.Statfs_t
	if syscall.Statfs(dir, &s) != nil {
		return 0
	}
	return int64(s.Bavail) * int64(s.Bsize)
}

// tell shows a message from the system. The words travel as arguments, so nothing in them can run.
func tell(title, more string) {
	c := exec.Command("/usr/bin/osascript", "-e", "on run a", "-e", "display notification (item 2 of a) with title (item 1 of a)", "-e", "end run", title, more)
	if c.Start() == nil {
		go c.Wait()
	}
}

const menuSuffix = ".app"

func menuDirs() []string { return []string{"/Applications", "/System/Applications"} }
