package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

// A download that breaks off half way continues, and is checked against the stated checksum.
func TestModelDownload(t *testing.T) {
	dir = t.TempDir()
	os.MkdirAll(engineDir(), 0o700)
	os.WriteFile(engineFile(), nil, 0o700)
	model := bytes.Repeat([]byte("trine"), 300000)
	sum := sha256.Sum256(model)
	stated, tries := hex.EncodeToString(sum[:]), 0
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Linked-Etag", `"`+stated+`"`)
		w.Header().Set("X-Linked-Size", strconv.Itoa(len(model)))
		if r.Method == "HEAD" {
			w.Header().Set("Location", "https://elsewhere.example/")
			w.WriteHeader(302)
			return
		}
		if tries++; tries == 1 {
			w.Header().Set("Content-Length", strconv.Itoa(len(model)))
			w.Write(model[:len(model)/2])
			panic(http.ErrAbortHandler)
		}
		if tries == 2 && r.Header.Get("Range") == "" {
			t.Error("started over")
		}
		http.ServeContent(w, r, "", time.Time{}, bytes.NewReader(model))
	}))
	defer s.Close()
	say := func(map[string]any) {}
	if err := getModel(context.Background(), "a.gguf", s.URL, say); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(filepath.Join(dir, "models", "a.gguf")); !bytes.Equal(b, model) {
		t.Fatal("different file")
	}
	stated = hex.EncodeToString(make([]byte, 32))
	if err := getModel(context.Background(), "b.gguf", s.URL, say); err == nil || isFile(filepath.Join(dir, "models", "b.gguf")) {
		t.Fatal("a damaged file was accepted")
	}
}

func TestUnpackWindowsEngine(t *testing.T) {
	z := os.Getenv("TRINE_ENGINE_ZIP")
	if z == "" {
		t.Skip()
	}
	dir = t.TempDir()
	if err := unpack(z, true); err != nil {
		t.Fatal(err)
	}
	for _, f := range []string{"llama-server.exe", "ggml-vulkan.dll", "llama-server-impl.dll"} {
		if !isFile(filepath.Join(engineDir(), f)) {
			t.Error("missing", f)
		}
	}
}
