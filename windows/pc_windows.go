package main

import (
	"errors"
	"math"
	"runtime"
	"slices"
	"sync"
	"time"
	"unicode/utf16"
	"unsafe"

	"syscall"
)

var (
	user32, gdi32 = syscall.NewLazyDLL("user32.dll"), syscall.NewLazyDLL("gdi32.dll")
	metrics       = user32.NewProc("GetSystemMetrics")
	sendInput     = user32.NewProc("SendInput")
)

type rect struct{ left, top, right, bottom int32 }

// The list is made anew each time, because monitors come and go. The main one is first.
var (
	screensMu   sync.Mutex
	screensNow  []rect
	screensCall = syscall.NewCallback(func(monitor, dc, r, data uintptr) uintptr {
		screensNow = append(screensNow, **(**rect)(unsafe.Pointer(&r)))
		return 1
	})
)

func monitors() []rect {
	screensMu.Lock()
	defer screensMu.Unlock()
	screensNow = nil
	user32.NewProc("EnumDisplayMonitors").Call(0, 0, screensCall, 0)
	list := slices.Clone(screensNow)
	slices.SortStableFunc(list, func(a, b rect) int {
		first := func(r rect) int {
			if r.left == 0 && r.top == 0 {
				return 0
			}
			return 1
		}
		return first(a) - first(b)
	})
	if len(list) == 0 {
		w, _, _ := metrics.Call(0)
		h, _, _ := metrics.Call(1)
		list = []rect{{0, 0, int32(w), int32(h)}}
	}
	return list
}

func monitor(n int) rect {
	l := monitors()
	if n < 0 || n >= len(l) {
		n = 0
	}
	return l[n]
}

func canControl() (int, error) {
	// Real pixels, also when Windows makes everything bigger.
	if p := user32.NewProc("SetProcessDpiAwarenessContext"); p.Find() == nil {
		p.Call(^uintptr(3)) // per monitor, version 2
	} else {
		user32.NewProc("SetProcessDPIAware").Call()
	}
	_, err := screenshot(0, true)
	return len(monitors()), err
}

// bare leaves the mouse out, for when the phone draws it.
func screenshot(n int, bare bool) ([]byte, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	failed := errors.New("The screen could not be read. Is the computer locked?")
	m := monitor(n)
	w, h := uintptr(m.right-m.left), uintptr(m.bottom-m.top)
	screen, _, _ := user32.NewProc("GetDC").Call(0)
	if screen == 0 || w == 0 || h == 0 {
		return nil, failed
	}
	defer user32.NewProc("ReleaseDC").Call(0, screen)
	dc, _, _ := gdi32.NewProc("CreateCompatibleDC").Call(screen)
	defer gdi32.NewProc("DeleteDC").Call(dc)
	picture, _, _ := gdi32.NewProc("CreateCompatibleBitmap").Call(screen, w, h)
	defer gdi32.NewProc("DeleteObject").Call(picture)
	before, _, _ := gdi32.NewProc("SelectObject").Call(dc, picture)
	ok, _, _ := gdi32.NewProc("BitBlt").Call(dc, 0, 0, w, h, screen, uintptr(m.left), uintptr(m.top), 0x00CC0020|0x40000000)
	if ok == 0 {
		gdi32.NewProc("SelectObject").Call(dc, before)
		return nil, failed
	}
	var c struct {
		size, flags uint32
		cursor      uintptr
		x, y        int32
	}
	c.size = uint32(unsafe.Sizeof(c))
	if ok, _, _ := user32.NewProc("GetCursorInfo").Call(uintptr(unsafe.Pointer(&c))); !bare && ok != 0 && c.flags&1 != 0 {
		user32.NewProc("DrawIconEx").Call(dc, uintptr(c.x-m.left), uintptr(c.y-m.top), c.cursor, 0, 0, 0, 0, 3)
	}
	gdi32.NewProc("SelectObject").Call(dc, before)
	info := struct {
		size          uint32
		width, height int32
		planes, bits  uint16
		rest          [6]uint32
		colors        [3]uint32
	}{size: 40, width: int32(w), height: -int32(h), planes: 1, bits: 32}
	pixels := make([]byte, w*h*4)
	lines, _, _ := gdi32.NewProc("GetDIBits").Call(dc, picture, 0, h, uintptr(unsafe.Pointer(&pixels[0])), uintptr(unsafe.Pointer(&info)), 0)
	if lines == 0 {
		return nil, failed
	}
	return bmp(int(w), int(h), pixels), nil
}

// The two shapes of Windows' INPUT, 40 bytes each on 64-bit Windows.
type mouseInput struct {
	kind              uint32
	_                 uint32
	dx, dy            int32
	data, flags, time uint32
	_                 uint32
	extra             uintptr
}
type keyInput struct {
	kind        uint32
	_           uint32
	code, scan  uint16
	flags, time uint32
	_           uint32
	extra       uintptr
	_           [8]byte
}

var errInput = errors.New("Windows did not accept this. Apps that run as administrator cannot be controlled.")

func send(p unsafe.Pointer) error {
	if n, _, _ := sendInput.Call(1, uintptr(p), 40); n != 1 {
		return errInput
	}
	return nil
}

func mouse(flags uint32, data int32) error {
	i := mouseInput{data: uint32(data), flags: flags}
	return send(unsafe.Pointer(&i))
}

// move takes parts of one monitor. Windows wants parts of the area that all of them form together.
func move(m rect, x, y float64) error {
	at := func(n uintptr) float64 { v, _, _ := metrics.Call(n); return float64(int32(v)) }
	left, top, w, h := at(76), at(77), at(78), at(79)
	px, py := float64(m.left)+x*float64(m.right-m.left-1), float64(m.top)+y*float64(m.bottom-m.top-1)
	i := mouseInput{dx: int32(math.Ceil((px - left) * 65536 / w)), dy: int32(math.Ceil((py - top) * 65536 / h)), flags: 0xC001}
	return send(unsafe.Pointer(&i))
}

func press(code uint16, up bool) error {
	i := keyInput{kind: 1, code: code}
	if code >= 0x21 && code <= 0x2E || code == 0x5B {
		i.flags = 1 // the keys beside the number block
	}
	if up {
		i.flags |= 2
	}
	return send(unsafe.Pointer(&i))
}

func act(a action) error {
	pause := func(ms int) { time.Sleep(time.Duration(ms) * time.Millisecond) }
	var m rect
	if a.kind != "type" && a.kind != "key" {
		m = monitor(a.screen)
		if err := move(m, a.x, a.y); err != nil {
			return err
		}
		pause(20)
	}
	switch a.kind {
	case "click":
		down := map[string]uint32{"left": 2, "right": 8, "middle": 32}[a.button]
		for range a.times {
			if err := mouse(down, 0); err != nil {
				return err
			}
			pause(20)
			mouse(down*2, 0)
			pause(40)
		}
	case "glide":
		n := max(1, a.times/12)
		for i := 1; i <= n; i++ {
			k := 1 - math.Pow(1-float64(i)/float64(n), 3)
			if err := move(m, a.x+(a.toX-a.x)*k, a.y+(a.toY-a.y)*k); err != nil {
				return err
			}
			pause(12)
		}
	case "drag":
		if err := mouse(2, 0); err != nil {
			return err
		}
		for i := 1; i <= 16; i++ {
			k := float64(i) / 16
			move(m, a.x+(a.toX-a.x)*k, a.y+(a.toY-a.y)*k)
			pause(16)
		}
		return mouse(4, 0)
	case "scroll":
		step := int32(-120)
		if a.times < 0 {
			step, a.times = 120, -a.times
		}
		for range a.times {
			if err := mouse(0x800, step); err != nil {
				return err
			}
			pause(10)
		}
	case "key":
		for i, k := range a.keys {
			c, _ := keyCode(k)
			if err := press(c, false); err != nil {
				for _, k := range a.keys[:i] {
					c, _ := keyCode(k)
					press(c, true)
				}
				return err
			}
		}
		pause(20)
		for i := len(a.keys) - 1; i >= 0; i-- {
			c, _ := keyCode(a.keys[i])
			press(c, true)
		}
	case "type":
		for _, r := range a.text {
			if r == '\n' || r == '\t' {
				c := map[rune]uint16{'\n': 13, '\t': 9}[r]
				if err := press(c, false); err != nil {
					return err
				}
				press(c, true)
				pause(6)
				continue
			}
			for _, u := range utf16.Encode([]rune{r}) {
				for _, flags := range []uint32{4, 6} {
					i := keyInput{kind: 1, scan: u, flags: flags}
					if err := send(unsafe.Pointer(&i)); err != nil {
						return err
					}
				}
			}
			pause(3)
		}
	}
	pause(20)
	return nil
}

// activeScreen is the one that holds the middle of the window in front.
func activeScreen() int {
	w, _, _ := user32.NewProc("GetForegroundWindow").Call()
	var r rect
	if w == 0 {
		return -1
	}
	if ok, _, _ := user32.NewProc("GetWindowRect").Call(w, uintptr(unsafe.Pointer(&r))); ok == 0 {
		return -1
	}
	x, y := (r.left+r.right)/2, (r.top+r.bottom)/2
	for i, m := range monitors() {
		if x >= m.left && x < m.right && y >= m.top && y < m.bottom {
			return i
		}
	}
	return -1
}
