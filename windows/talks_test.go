package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestTalks(t *testing.T) {
	d := t.TempDir()
	t.Setenv("CLAUDE_CONFIG_DIR", filepath.Join(d, "c"))
	t.Setenv("CODEX_HOME", filepath.Join(d, "x"))
	for n, v := range map[string]string{"c/projects/-a/one.jsonl": "{\"type\":\"user\"}\n{\"type\":\"tool_result\"}\n{\"type\":\"assistant\"}", "c/projects/-a/agent-x.jsonl": "x", "c/projects/-a/one/subagents/two.jsonl": "x", "x/sessions/2026/12/29/rollout-1.jsonl": "y", "x/session_index.jsonl": "n", "c/secret.jsonl": "s"} {
		os.MkdirAll(filepath.Dir(filepath.Join(d, n)), 0o755)
		os.WriteFile(filepath.Join(d, n), []byte(v), 0o644)
	}
	l := talkNames()
	if strings.Count(l, "\n") != 2 || !strings.Contains(l, " claude/-a/one.jsonl\n") || !strings.Contains(l, " codex/2026/12/29/rollout-1.jsonl\n") {
		t.Error(l)
	}
	if b, err := readTalk("claude/-a/one.jsonl"); err != nil || string(b) != "{\"type\":\"user\"}\n{\"type\":\"assistant\"}" {
		t.Error(string(b), err)
	}
	if b, _ := readTalk("names"); string(b) != "n" {
		t.Error(string(b))
	}
	for _, bad := range []string{"claude/../secret.jsonl", "claude//etc/x.jsonl", "other/one.jsonl", "claude/-a/one", "one.jsonl", ""} {
		if _, err := readTalk(bad); err == nil {
			t.Error("read", bad)
		}
	}
}
