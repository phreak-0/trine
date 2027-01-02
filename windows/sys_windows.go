package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"syscall"
	"unsafe"
)

func hide(c *exec.Cmd) {
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
}

// kill also ends helpers that the tool started itself.
func kill(c *exec.Cmd) {
	if c.Process == nil {
		return
	}
	k := exec.Command("taskkill", "/T", "/F", "/PID", strconv.Itoa(c.Process.Pid))
	hide(k)
	if k.Run() != nil {
		c.Process.Kill()
	}
}

func openDefault(url string) error {
	return exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}

// openSetup shows a console window that installs the official helper and signs in.
func openSetup(script, name, out string) error {
	c := exec.Command("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script, name, out)
	c.SysProcAttr = &syscall.SysProcAttr{CreationFlags: 0x00000010} // CREATE_NEW_CONSOLE
	return c.Start()
}

func dataDir() string { return filepath.Join(os.Getenv("APPDATA"), "Trine") }

func programDirs() []string {
	return []string{filepath.Join(os.Getenv("USERPROFILE"), ".local", "bin"), filepath.Join(os.Getenv("APPDATA"), "npm"), filepath.Join(os.Getenv("LOCALAPPDATA"), "Antigravity")}
}

var suffixes = []string{".exe", ".cmd"}

// appBrowser finds an engine that can draw a page as a plain app window.
// Edge is part of Windows, so one is always there.
func appBrowser() string {
	for _, exe := range []string{`Microsoft\Edge\Application\msedge.exe`, `Google\Chrome\Application\chrome.exe`, `BraveSoftware\Brave-Browser\Application\brave.exe`} {
		for _, root := range []string{"ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"} {
			if r := os.Getenv(root); r != "" {
				if p := filepath.Join(r, exe); isFile(p) {
					return p
				}
			}
		}
	}
	return ""
}

// shortcuts adds Trine to the Start menu and the desktop.
func shortcuts() error {
	me, err := os.Executable()
	if err != nil {
		return err
	}
	const script = `$w = New-Object -ComObject WScript.Shell
foreach ($d in 'Programs', 'Desktop') {
  $s = $w.CreateShortcut((Join-Path ([Environment]::GetFolderPath($d)) 'Trine.lnk'))
  $s.TargetPath = $env:TRINE_EXE; $s.WorkingDirectory = Split-Path $env:TRINE_EXE; $s.Description = 'ChatGPT, Claude, Gemini and local AI in one place'; $s.Save()
}`
	c := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-Command", script)
	c.Env = append(os.Environ(), "TRINE_EXE="+me)
	hide(c)
	return c.Run()
}

const (
	engineURL  = "https://github.com/ggml-org/llama.cpp/releases/download/b13699/llama-b13699-bin-win-vulkan-x64.zip"
	engineSum  = "6414c2b8dcf2ec77f0b80e6694c16eeb69dafec75b7abc4ea9c7589bdd69d5e8"
	engineSize = 31190369
)

func engineFile() string { return filepath.Join(engineDir(), "llama-server.exe") }

// missingRuntime recognises STATUS_DLL_NOT_FOUND.
func missingRuntime(c *exec.Cmd) bool {
	return c.ProcessState != nil && uint32(c.ProcessState.ExitCode()) == 0xC0000135
}

var kernel = syscall.NewLazyDLL("kernel32.dll")

func memoryMB() uint64 {
	var m struct {
		length, load                                             uint32
		total, avail, totalPage, availPage, totalV, availV, extV uint64
	}
	m.length = uint32(unsafe.Sizeof(m))
	kernel.NewProc("GlobalMemoryStatusEx").Call(uintptr(unsafe.Pointer(&m)))
	return m.total >> 20
}

func freeSpace(dir string) int64 {
	p, err := syscall.UTF16PtrFromString(dir)
	if err != nil {
		return 0
	}
	var free int64
	kernel.NewProc("GetDiskFreeSpaceExW").Call(uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(&free)), 0, 0)
	return free
}

// tell shows a message from the system. The words travel as variables, so nothing in them can run.
func tell(title, more string) {
	c := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-Command", `Add-Type -AssemblyName System.Windows.Forms, System.Drawing
$n = New-Object System.Windows.Forms.NotifyIcon; $n.Icon = [System.Drawing.SystemIcons]::Information; $n.Text = 'Trine'; $n.Visible = $true
$n.ShowBalloonTip(6000, $env:TRINE_TITLE, $env:TRINE_TEXT + ' ', 'None'); Start-Sleep 7; $n.Dispose()`)
	c.Env = append(os.Environ(), "TRINE_TITLE="+title, "TRINE_TEXT="+more)
	hide(c)
	if c.Start() == nil {
		go c.Wait()
	}
}

const menuSuffix = ".lnk"

const setupFile = "setup.ps1"

func menuDirs() []string {
	return []string{filepath.Join(os.Getenv("APPDATA"), `Microsoft\Windows\Start Menu\Programs`), filepath.Join(os.Getenv("ProgramData"), `Microsoft\Windows\Start Menu\Programs`)}
}
