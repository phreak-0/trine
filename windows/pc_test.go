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

func TestOpenProgram(t *testing.T) {
	d := t.TempDir()
	t.Setenv("TRINE_MENU", d)
	t.Setenv("PATH", d)
	os.WriteFile(filepath.Join(d, "xdg-open"), []byte("#!/bin/sh\n"), 0o755)
	os.MkdirAll(filepath.Join(d, "Office"), 0o755)
	for _, n := range []string{"Spotify.lnk", "Uninstall Spotify.lnk", "Office/Microsoft Word.lnk", "notes.txt"} {
		os.WriteFile(filepath.Join(d, n), nil, 0o644)
	}
	for name, want := range map[string]string{"=spotify": "Spotify", "word": "Microsoft Word", "=word": "", "notes": "", "=": "", "": ""} {
		if got, err := openProgram(name); got != want || (err == nil) != (want != "") {
			t.Errorf("%q opened %q, %v", name, got, err)
		}
	}
}

func TestCommands(t *testing.T) {
	dir = t.TempDir()
	os.MkdirAll(filepath.Join(dir, "tmp"), 0o700)
	if s, err := runCommand("echo hi; echo no >&2; exit 3"); s != "3\nhi\nno" || err != nil {
		t.Errorf("%q %v", s, err)
	}
	if n := []int{typos("brave", "brvae"), typos("brave", "brave"), typos("firefox", "fierfox")}; n[0] != 1 || n[1] != 0 || n[2] != 1 {
		t.Error(n)
	}
	if a, err := parseAction("close 0"); a.kind != "close" || err != nil {
		t.Error(a, err)
	}
}
