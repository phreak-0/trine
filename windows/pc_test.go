package main

import (
	"os"
	"path/filepath"
	"testing"
	"unsafe"
)

func TestActions(t *testing.T) {
	a, err := parseAction("click 0 7 0.25 right 2")
	if err != nil || a.x != 1 || a.y != .25 || a.button != "right" || a.times != 2 {
		t.Fatal(a, err)
	}
	if a, err = parseAction("key 0 Ctrl+Shift+T"); err != nil || len(a.keys) != 3 {
		t.Fatal(a, err)
	}
	if a, err = parseAction("type 0\nHi\nthere"); err != nil || a.text != "Hi\nthere" {
		t.Fatal(a, err)
	}
	if a, err = parseAction("glide 0 0 0 1 0.5 9999"); err != nil || a.toX != 1 || a.times != 1500 {
		t.Fatal(a, err)
	}
	for _, bad := range []string{"", "run 0 ls", "click", "click 0 NaN 1", "key 0 ctrl+nope", "key 0 fx", "scroll 0 1 1"} {
		if _, err := parseAction(bad); err == nil {
			t.Error("accepted", bad)
		}
	}
	_ = unsafe.Sizeof(a)
}

func TestFilesStayInside(t *testing.T) {
	h := t.TempDir()
	t.Setenv("HOME", h)
	dir = h
	os.MkdirAll(filepath.Join(h, "Docs", ".secret"), 0o700)
	os.MkdirAll(filepath.Join(h, "AppData", "Local"), 0o700)
	os.MkdirAll(filepath.Join(h, ".ssh"), 0o700)
	os.MkdirAll(filepath.Join(h, "tmp"), 0o700)
	os.WriteFile(filepath.Join(h, "Docs", "a.txt"), []byte("hello"), 0o600)
	os.WriteFile(filepath.Join(h, ".ssh", "id"), []byte("key"), 0o600)
	os.Symlink("/etc", filepath.Join(h, "out"))
	os.Symlink(filepath.Join(h, ".ssh"), filepath.Join(h, "keys"))
	if b, err := readFile("~/Docs/a.txt", 1); err != nil || string(b) != "ello" {
		t.Fatal(string(b), err)
	}
	for _, bad := range []string{"../..", "out/passwd", ".ssh/id", "keys/id", "Docs/.secret", "Docs/../.ssh/id", "AppData/Local", "appdata"} {
		if p, err := place(bad); err == nil {
			t.Error("opened", bad, p)
		}
	}
	writeFile("x1", "../a b?.txt", []byte("one"), true, false)
	if n, err := writeFile("x1", "../a b?.txt", []byte("two"), false, true); n != "a b.txt" || err != nil {
		t.Fatal(n, err)
	}
	if n, _ := writeFile("x2", "../a b?.txt", []byte("3"), true, true); n != "a b 2.txt" {
		t.Fatal(n)
	}
	if _, err := readSkill("../../etc"); err == nil {
		t.Error("skill name")
	}
}
