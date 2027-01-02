package main

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

// talkDir is where Claude Code or Codex keeps its sessions on this computer.
func talkDir(kind string) string {
	at := func(env, name, sub string) string {
		d := os.Getenv(env)
		if d == "" {
			d = filepath.Join(home(), name)
		}
		return filepath.Join(d, sub)
	}
	switch kind {
	case "claude":
		return at("CLAUDE_CONFIG_DIR", ".claude", "projects")
	case "codex":
		return at("CODEX_HOME", ".codex", "sessions")
	}
	return ""
}

func isTalk(n string) bool {
	return (strings.HasSuffix(n, ".jsonl") || strings.HasSuffix(n, ".jsonl.zst")) && !strings.HasPrefix(n, "agent-")
}

// talkNames gives one line for each session, newest first: size, time and name.
func talkNames() string {
	type talk struct {
		at, size int64
		name     string
	}
	var l []talk
	// projects/<folder>/<session> and sessions/<year>/<month>/<day>/<session>
	for kind, deep := range map[string]string{"claude": "*/*", "codex": "*/*/*/*"} {
		dir := talkDir(kind)
		found, _ := filepath.Glob(filepath.Join(dir, filepath.FromSlash(deep)))
		for _, p := range found {
			i, err := os.Lstat(p)
			rel, err2 := filepath.Rel(dir, p)
			if err == nil && err2 == nil && i.Mode().IsRegular() && isTalk(filepath.Base(p)) && !strings.Contains(p, "\n") {
				l = append(l, talk{i.ModTime().UnixMilli(), i.Size(), kind + "/" + filepath.ToSlash(rel)})
			}
		}
	}
	sort.Slice(l, func(a, b int) bool { return l[a].at > l[b].at })
	var b strings.Builder
	for _, t := range l[:min(len(l), 2000)] {
		fmt.Fprintf(&b, "%d %d %s\n", t.size, t.at, t.name)
	}
	return b.String()
}

// readTalk gives one session, without the lines that only hold what a tool read or wrote. "names" gives the titles of Codex.
func readTalk(name string) ([]byte, error) {
	if name == "pins" {
		return talkPins(), nil
	}
	path := filepath.Join(filepath.Dir(talkDir("codex")), "session_index.jsonl")
	if name != "names" {
		kind, rest, _ := strings.Cut(name, "/")
		if talkDir(kind) == "" || !isTalk(rest) || !filepath.IsLocal(filepath.FromSlash(rest)) || strings.Contains(rest, "..") {
			return nil, errors.New("bad name")
		}
		path = filepath.Join(talkDir(kind), filepath.FromSlash(rest))
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if strings.HasSuffix(name, ".zst") {
		return io.ReadAll(io.LimitReader(f, 40e6))
	}
	var out bytes.Buffer
	for r := bufio.NewReaderSize(f, 1<<16); out.Len() < 40e6; {
		line, err := r.ReadBytes('\n')
		if keepLine(line) {
			out.Write(line)
		}
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, err
		}
	}
	return out.Bytes(), nil
}

// talkPins gives what the Claude app noted about its own sessions, for those that mention a pin or a star. One on each line.
func talkPins() []byte {
	var out bytes.Buffer
	base, err := os.UserConfigDir()
	if err != nil {
		return nil
	}
	found, _ := filepath.Glob(filepath.Join(base, "Claude", "claude-code-sessions", "*", "*", "*.json"))
	for _, p := range found {
		if i, err := os.Stat(p); err != nil || i.Size() > 500000 || out.Len() > 20e6 {
			continue
		}
		b, _ := os.ReadFile(p)
		if low := bytes.ToLower(b); bytes.Contains(low, []byte("pinned")) || bytes.Contains(low, []byte("starred")) {
			out.Write(bytes.ReplaceAll(bytes.ReplaceAll(b, []byte("\n"), []byte(" ")), []byte("\r"), []byte(" ")))
			out.WriteByte('\n')
		}
	}
	return out.Bytes()
}

func keepLine(l []byte) bool {
	if len(l) >= 400000 {
		return false
	}
	for _, t := range []string{`"type":"tool_result"`, `"isSidechain":true`, `"type":"function_call`, `"type":"file-history-snapshot"`} {
		if bytes.Contains(l, []byte(t)) {
			return false
		}
	}
	return true
}
