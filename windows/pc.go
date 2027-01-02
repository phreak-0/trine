package main

// Lets a linked phone see and use this computer: the screen, the mouse, the keyboard and the user's files.
// Nothing here runs unless the user switched it on in this window. There is no way to run a command.

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

var (
	control atomic.Bool
	idOK    = regexp.MustCompile(`^[A-Za-z0-9-]{1,40}$`)
)

// action is one thing to do. Places are parts of the screen, from 0 to 1.
type action struct {
	screen   int
	kind     string
	x, y     float64
	toX, toY float64
	button   string
	times    int
	text     string
	keys     []string
}

var errAction = errors.New("This action is not known.")

// parseAction reads the same lines as the Linux app; see desktop/src/pc.rs.
func parseAction(body string) (action, error) {
	head, rest, _ := strings.Cut(body, "\n")
	w := strings.Split(head, " ")
	a := action{kind: w[0], button: "left", times: 1}
	if len(w) < 2 {
		return a, errAction
	}
	n, err := strconv.ParseUint(w[1], 10, 8)
	if err != nil {
		return a, errAction
	}
	a.screen = int(n)
	places := map[string]int{"move": 2, "click": 2, "scroll": 2, "drag": 4, "glide": 4}[a.kind]
	if len(w) < 2+places {
		return a, errAction
	}
	for i, to := range []*float64{&a.x, &a.y, &a.toX, &a.toY}[:places] {
		v, err := strconv.ParseFloat(w[2+i], 64)
		if err != nil || math.IsNaN(v) || math.IsInf(v, 0) {
			return a, errAction
		}
		*to = min(1, max(0, v))
	}
	switch a.kind {
	case "move", "drag", "close":
	case "glide":
		// From one place to another in so many milliseconds, so that people can follow it.
		a.times = 400
		if len(w) > 6 {
			n, _ := strconv.Atoi(w[6])
			a.times = min(1500, max(0, n))
		}
	case "click":
		if len(w) > 4 {
			a.button = w[4]
		}
		if a.button != "left" && a.button != "right" && a.button != "middle" {
			return a, errAction
		}
		if len(w) > 5 {
			n, _ := strconv.Atoi(w[5])
			a.times = min(3, max(1, n))
		}
	case "scroll":
		if len(w) < 5 {
			return a, errAction
		}
		n, err := strconv.Atoi(w[4])
		if err != nil {
			return a, errAction
		}
		a.times = min(30, max(-30, n))
	case "type":
		a.text = strings.ReplaceAll(rest, "\r", "")
		if len([]rune(a.text)) > 5000 {
			return a, errAction
		}
	case "key":
		if len(w) < 3 {
			return a, errAction
		}
		a.keys = strings.Split(strings.ToLower(w[2]), "+")
		for _, k := range a.keys {
			if _, ok := keyCode(k); !ok || len(a.keys) > 5 {
				return a, fmt.Errorf("The key “%s” is not known.", w[2])
			}
		}
	default:
		return a, errAction
	}
	return a, nil
}

// keyCode gives the Windows number of a key.
func keyCode(name string) (uint16, bool) {
	if len(name) == 1 {
		c := name[0]
		if c >= 'a' && c <= 'z' {
			return uint16(c - 32), true
		}
		if c >= '0' && c <= '9' {
			return uint16(c), true
		}
		v, ok := map[byte]uint16{'-': 0xBD, '=': 0xBB, '[': 0xDB, ']': 0xDD, ';': 0xBA, '\'': 0xDE, '`': 0xC0, '\\': 0xDC, ',': 0xBC, '.': 0xBE, '/': 0xBF}[c]
		return v, ok
	}
	if n, err := strconv.Atoi(strings.TrimPrefix(name, "f")); err == nil && name[:1] == "f" && n >= 1 && n <= 12 {
		return uint16(0x6F + n), true
	}
	v, ok := map[string]uint16{"ctrl": 0x11, "control": 0x11, "shift": 0x10, "alt": 0x12, "super": 0x5B, "win": 0x5B, "meta": 0x5B, "cmd": 0x5B, "enter": 0x0D, "return": 0x0D, "tab": 9,
		"esc": 0x1B, "escape": 0x1B, "space": 0x20, "backspace": 8, "delete": 0x2E, "del": 0x2E, "insert": 0x2D, "home": 0x24, "end": 0x23, "pageup": 0x21, "pagedown": 0x22,
		"left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28, "plus": 0xBB,
		"mute": 0xAD, "volumedown": 0xAE, "volumeup": 0xAF, "nextsong": 0xB0, "lastsong": 0xB1, "playpause": 0xB3}[name]
	return v, ok
}

// bmp adds the header of an uncompressed picture, with rows from the top.
func bmp(width, height int, pixels []byte) []byte {
	b := make([]byte, 54, 54+len(pixels))
	copy(b, "BM")
	le := binary.LittleEndian
	le.PutUint32(b[2:], uint32(54+len(pixels)))
	le.PutUint32(b[10:], 54)
	le.PutUint32(b[14:], 40)
	le.PutUint32(b[18:], uint32(width))
	le.PutUint32(b[22:], uint32(-int32(height)))
	le.PutUint16(b[26:], 1)
	le.PutUint16(b[28:], 32)
	return append(b, pixels...)
}

var errPlace = errors.New("Trine can only open your own files, and no hidden folders.")

func home() string { h, _ := os.UserHomeDir(); return h }

// place finds a path inside the user's own folder. Hidden folders, which hold keys and passwords, are never shown.
func place(path string) (string, error) {
	root, err := filepath.EvalSymlinks(home())
	if err != nil {
		return "", errPlace
	}
	path = strings.TrimPrefix(strings.TrimPrefix(strings.TrimSpace(filepath.ToSlash(path)), "~"), "/")
	full, err := filepath.EvalSymlinks(filepath.Join(root, filepath.FromSlash(path)))
	if err != nil {
		return "", errors.New("There is no such file.")
	}
	in, err := filepath.Rel(root, full)
	if err != nil || !filepath.IsLocal(in) {
		return "", errPlace
	}
	for i, n := range strings.Split(filepath.ToSlash(in), "/") {
		if n != "." && strings.HasPrefix(n, ".") || i == 0 && strings.EqualFold(n, "AppData") {
			return "", errPlace
		}
	}
	return full, nil
}

func listFiles(path string) ([]byte, error) {
	p, err := place(path)
	if err != nil {
		return nil, err
	}
	l, err := os.ReadDir(p)
	if err != nil {
		return nil, err
	}
	var out strings.Builder
	for _, e := range l[:min(len(l), 3000)] {
		m, err := os.Stat(filepath.Join(p, e.Name()))
		if err != nil || strings.HasPrefix(e.Name(), ".") || !m.IsDir() && !m.Mode().IsRegular() {
			continue
		}
		if _, err := place(filepath.Join(path, e.Name())); err != nil {
			continue
		}
		kind := "f"
		if m.IsDir() {
			kind = "d"
		}
		fmt.Fprintf(&out, "%s\t%d\t%d\t%s\n", kind, m.Size(), m.ModTime().UnixMilli(), e.Name())
	}
	return []byte(out.String()), nil
}

func readFile(path string, from int64) ([]byte, error) {
	p, err := place(path)
	if err != nil {
		return nil, err
	}
	f, err := os.Open(p)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if _, err = f.Seek(from, io.SeekStart); err != nil {
		return nil, err
	}
	return io.ReadAll(io.LimitReader(f, 768<<10))
}

var unsafeName = regexp.MustCompile(`[\x00-\x1f\x7f/\\:*?"<>|]`)

// writeFile adds a piece to a file that the phone sends. The last piece gives it its name in Downloads.
func writeFile(id, name string, b []byte, first, last bool) (string, error) {
	if !idOK.MatchString(id) {
		return "", errors.New("bad id")
	}
	os.MkdirAll(filepath.Join(dir, "tmp"), 0o700)
	part, mode := filepath.Join(dir, "tmp", id+".in"), os.O_WRONLY|os.O_APPEND
	if first {
		mode = os.O_WRONLY | os.O_CREATE | os.O_TRUNC
	}
	f, err := os.OpenFile(part, mode, 0o600)
	if err != nil {
		return "", err
	}
	_, err = f.Write(b)
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil || !last {
		return "", err
	}
	name = strings.TrimLeft(strings.Trim(unsafeName.ReplaceAllString(name, ""), " "), ".")
	if name = strings.TrimRight(name, ". "); name == "" {
		name = "File"
	}
	to := filepath.Join(home(), "Downloads")
	if err := os.MkdirAll(to, 0o755); err != nil {
		return "", err
	}
	end := filepath.Ext(name)
	for n := 1; n < 1000; n++ {
		file := name
		if n > 1 {
			file = fmt.Sprintf("%s %d%s", strings.TrimSuffix(name, end), n, end)
		}
		p := filepath.Join(to, file)
		if _, err := os.Lstat(p); err == nil {
			continue
		}
		if os.Rename(part, p) == nil {
			return file, nil
		}
		// Another drive.
		b, err := os.ReadFile(part)
		if err == nil {
			err = os.WriteFile(p, b, 0o644)
		}
		os.Remove(part)
		return file, err
	}
	return "", errors.New("The file could not be saved in Downloads.")
}

// openProgram opens a program from the start menu by its name. A "=" in front wants the exact name, or its beginning.
func openProgram(name string) (string, error) {
	only := strings.HasPrefix(name, "?") // only asks whether it is there
	name = strings.TrimPrefix(name, "?")
	exact := strings.HasPrefix(name, "=")
	want := strings.ToLower(strings.TrimSpace(strings.TrimLeft(name, "=")))
	best, path, title := 0, "", ""
	far, nearPath, nearTitle := 9, "", ""
	for _, d := range menuDirs() {
		filepath.WalkDir(d, func(p string, e os.DirEntry, err error) error {
			ext := strings.ToLower(filepath.Ext(p))
			if err != nil || e.IsDir() || ext != menuSuffix {
				return nil
			}
			t := strings.TrimSuffix(e.Name(), filepath.Ext(p))
			low, score := strings.ToLower(t), 0
			switch {
			case strings.HasPrefix(low, "uninstall"):
			case low == want:
				score = 3
			case strings.HasPrefix(low, want):
				score = 2
			case strings.Contains(low, want) && !exact:
				score = 1
			}
			if score > best {
				best, path, title = score, p, t
			}
			first, _, _ := strings.Cut(low, " ")
			if n := min(typos(low, want), typos(first, want)); score == 0 && n < far && want != "" && low != "" && []rune(low)[0] == []rune(want)[0] && !strings.HasPrefix(low, "uninstall") {
				far, nearPath, nearTitle = n, p, t
			}
			return nil
		})
	}
	most := 1
	if len([]rune(want)) > 7 {
		most = 2
	}
	if best == 0 && len([]rune(want)) > 4 && far <= most {
		best, path, title = 1, nearPath, nearTitle
	}
	if want == "" || best == 0 {
		return "", fmt.Errorf("No installed app is called “%s”.", strings.TrimLeft(name, "="))
	}
	if only {
		return title, nil
	}
	return title, openDefault(path)
}

// typos counts the typing mistakes between two words. Two letters in the wrong order count as one.
func typos(one, two string) int {
	a, b := []rune(one), []rune(two)
	if len(a)-len(b) > 2 || len(b)-len(a) > 2 {
		return 9
	}
	d := make([][]int, len(a)+1)
	for i := range d {
		d[i] = make([]int, len(b)+1)
		for j := range d[i] {
			if i == 0 || j == 0 {
				d[i][j] = i + j
				continue
			}
			same := 1
			if a[i-1] == b[j-1] {
				same = 0
			}
			n := min(d[i-1][j]+1, d[i][j-1]+1, d[i-1][j-1]+same)
			if i > 1 && j > 1 && a[i-1] == b[j-2] && a[i-2] == b[j-1] {
				n = min(n, d[i-2][j-2]+1)
			}
			d[i][j] = n
		}
	}
	return d[len(a)][len(b)]
}

// runCommand runs what the user said yes to, in their own folder. It gives the exit code and the end of what it printed.
func runCommand(line string) (string, error) {
	// A file and not a pipe: a program that stays open in the background would hold a pipe for ever.
	out, err := os.CreateTemp(filepath.Join(dir, "tmp"), "run-")
	if err != nil {
		return "", err
	}
	defer os.Remove(out.Name())
	defer out.Close()
	c := exec.Command("sh", "-c", line)
	if runtime.GOOS == "windows" {
		c = exec.Command("powershell", "-NoProfile", "-NonInteractive", "-Command", "[Console]::OutputEncoding=[Text.Encoding]::UTF8; "+line)
	}
	c.Dir, c.Env, c.Stdout, c.Stderr = home(), withoutKey(), out, out
	hide(c)
	if err := c.Start(); err != nil {
		return "", err
	}
	late := false
	t := time.AfterFunc(time.Minute, func() { late = true; kill(c) })
	c.Wait()
	t.Stop()
	code := strconv.Itoa(c.ProcessState.ExitCode())
	if late {
		code = "stopped after 60 seconds"
	}
	b, _ := os.ReadFile(out.Name())
	return code + "\n" + strings.TrimSpace(strings.ToValidUTF8(string(b[max(0, len(b)-12000):]), "")), nil
}

func pcRequest(w http.ResponseWriter, r *http.Request, what string, body []byte) {
	// Opening a program and running a command that the user said yes to need no look at the screen.
	if what != "on" && what != "off" && what != "app" && what != "run" && !control.Load() {
		text(w, 403, "Control of this computer is off.")
		return
	}
	var out []byte
	var err error
	switch what {
	case "on":
		var n int
		if n, err = canControl(); err == nil {
			control.Store(true)
			out = []byte(strconv.Itoa(n))
		}
	case "off":
		control.Store(false)
	case "screen":
		n, more, _ := strings.Cut(string(body), " ")
		i, _ := strconv.Atoi(n)
		out, err = screenshot(i, more == "bare")
	case "where":
		out = []byte(strconv.Itoa(activeScreen()))
	case "app":
		var s string
		s, err = openProgram(string(body))
		out = []byte(s)
	case "run":
		var s string
		s, err = runCommand(string(body))
		out = []byte(s)
	case "act":
		var a action
		if a, err = parseAction(string(body)); err == nil {
			if a.kind == "close" {
				a.kind, a.keys = "key", []string{"alt", "f4"}
			}
			err = act(a)
		}
	case "list":
		out, err = listFiles(string(body))
	case "size":
		var p string
		if p, err = place(string(body)); err == nil {
			var m os.FileInfo
			if m, err = os.Stat(p); err == nil && !m.Mode().IsRegular() {
				err = errors.New("This is not a file.")
			}
			if err == nil {
				out = fmt.Appendf(nil, "%d\t%s", m.Size(), m.Name())
			}
		}
	case "read":
		n, p, _ := strings.Cut(string(body), "\n")
		from, _ := strconv.ParseInt(n, 10, 64)
		out, err = readFile(p, max(0, from))
	case "write":
		var s, name string
		if name, err = url.PathUnescape(r.Header.Get("X-Name")); err == nil {
			s, err = writeFile(r.Header.Get("X-Id"), name, body, r.Header.Get("X-First") != "", r.Header.Get("X-Last") != "")
			out = []byte(s)
		}
	default:
		text(w, 404, "not found")
		return
	}
	answer(w, out, err)
}

func answer(w http.ResponseWriter, b []byte, err error) {
	if err != nil {
		text(w, 500, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Write(b)
}

// skillNames lists the skills that the user already has in Claude Code.
func skillNames() string {
	l, _ := os.ReadDir(filepath.Join(home(), ".claude", "skills"))
	var n []string
	for _, e := range l {
		if isFile(filepath.Join(home(), ".claude", "skills", e.Name(), "SKILL.md")) {
			n = append(n, e.Name())
		}
	}
	return strings.Join(n, "\n")
}

func readSkill(name string) ([]byte, error) {
	if name == "" || strings.HasPrefix(name, ".") || strings.ContainsAny(name, `/\:`) {
		return nil, errors.New("bad name")
	}
	f, err := os.Open(filepath.Join(home(), ".claude", "skills", name, "SKILL.md"))
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return io.ReadAll(io.LimitReader(f, 400000))
}
