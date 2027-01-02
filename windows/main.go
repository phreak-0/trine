// Trine for Windows and macOS. Does the same job as the Rust shell in desktop/, with the
// same local interface, using only Go's standard library.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"trine/ui"
)

const (
	csp = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; " +
		"connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
	maxBody  = 256 << 20
	linkBody = 24 << 20
	linkPort = "47616"
	linkMax  = 16
)

var (
	token, host, dir string
	windows          atomic.Int32
	seenWindow       atomic.Bool
	jobs             sync.Map // id -> context.CancelFunc
	nameOK           = regexp.MustCompile(`^[A-Za-z0-9-]{1,79}$`)
	client           = &http.Client{
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Transport: &http.Transport{
			Proxy:               http.ProxyFromEnvironment,
			DialContext:         (&net.Dialer{Timeout: 15 * time.Second}).DialContext,
			TLSHandshakeTimeout: 15 * time.Second,
			ForceAttemptHTTP2:   true,
			DisableCompression:  true,
			IdleConnTimeout:     90 * time.Second,
		},
	}
)

func main() {
	dir = dataDir()
	if d := os.Getenv("TRINE_DATA"); d != "" {
		dir = d
	}
	if err := os.MkdirAll(filepath.Join(dir, "tmp", "cli"), 0o700); err != nil {
		fmt.Fprintln(os.Stderr, "Trine cannot create its data folder:", err)
		os.Exit(1)
	}
	resume := os.Getenv("TRINE_RESUME") // after an update the new version goes on with the same window
	os.Unsetenv("TRINE_RESUME")
	if u := running(); resume == "" && u != "" { // already open: show another window
		openApp(u)
		return
	}
	var l net.Listener
	var err error
	if resume != "" {
		l, err = resumeAt(resume)
		resume = resume[strings.LastIndex(resume, "/")+1:]
	} else {
		l, err = net.Listen("tcp4", "127.0.0.1:47615")
	}
	if err != nil {
		if l, err = net.Listen("tcp4", "127.0.0.1:0"); err != nil {
			os.Exit(1)
		}
	}
	host, token = l.Addr().String(), random()
	if resume != "" {
		token = resume
		seenWindow.Store(true)
	}
	writePrivate(filepath.Join(dir, "session"), []byte(host+"\n"+token))
	address := "http://" + host + "/?k=" + token
	if os.Getenv("TRINE_NO_WINDOW") != "" {
		fmt.Println(address)
	} else if resume != "" {
		go quitWhenClosed()
	} else {
		openApp(address)
		go quitWhenClosed()
	}
	http.Serve(l, http.HandlerFunc(handle))
}

func quitWhenClosed() {
	var empty time.Time
	resting, told := false, false
	for range time.Tick(time.Second) {
		if !seenWindow.Load() || windows.Load() > 0 {
			empty, resting = time.Time{}, false
			continue
		}
		if resting && !(link.on.Load() && stay.Load()) {
			resting = false
		}
		if empty.IsZero() {
			empty = time.Now()
		} else if time.Since(empty) > 6*time.Second && !resting {
			jobs.Range(func(_, stop any) bool { stop.(context.CancelFunc)(); return true })
			localStop()
			if link.on.Load() && stay.Load() && browser() != "" { // a linked phone may still reach this computer
				if resting = true; !told {
					told = true
					tell("Trine still answers your phone", "To change that, open Trine, then Settings, Your phone.")
				}
				continue
			}
			time.Sleep(300 * time.Millisecond)
			os.Remove(filepath.Join(dir, "session"))
			os.Exit(0)
		}
	}
}

func text(w http.ResponseWriter, status int, s string) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(status)
	io.WriteString(w, s)
}

func handle(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("Content-Security-Policy", csp)
	// Only this machine, by its literal address: blocks DNS-rebinding pages.
	if r.Host != host {
		text(w, 403, "wrong host")
		return
	}
	if kind := map[string]string{"/": "text/html", "/app.css": "text/css", "/core.js": "text/javascript", "/skills.js": "text/javascript", "/worker.js": "text/javascript", "/app.js": "text/javascript", "/icon.svg": "image/svg+xml", "/text.woff": "font/woff"}[r.URL.Path]; kind != "" && r.Method == "GET" {
		name := strings.TrimPrefix(r.URL.Path, "/")
		if name == "" {
			name = "index.html"
		}
		b, _ := ui.Files.ReadFile(name)
		if kind != "font/woff" {
			kind += "; charset=utf-8"
		}
		h.Set("Content-Type", kind)
		w.Write(b)
		return
	}
	// Everything else needs the per-launch secret that only our window has.
	if subtle.ConstantTimeCompare([]byte(r.Header.Get("X-Trine-Token")), []byte(token)) != 1 {
		text(w, 403, "bad token")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBody)
	body, err := io.ReadAll(r.Body)
	if err != nil {
		text(w, 413, "body too large")
		return
	}

	path := strings.TrimPrefix(r.URL.Path, "/api/")
	if name, ok := strings.CutPrefix(path, "data/"); ok {
		data(w, r.Method, name, body)
		return
	}
	if what, ok := strings.CutPrefix(path, "pc/"); ok && r.Method == "POST" {
		pcRequest(w, r, what, body)
		return
	}
	switch r.Method + " " + path {
	case "GET skills":
		text(w, 200, skillNames())
	case "GET talks":
		text(w, 200, filepath.Join(dir, "tmp", "cli")+"\n"+talkNames())
	case "POST talks/read":
		b, err := readTalk(string(body))
		answer(w, b, err)
	case "POST skills/read":
		b, err := readSkill(string(body))
		answer(w, b, err)
	case "GET ping":
		text(w, 200, "trine")
	case "GET alive":
		alive(w)
	case "GET clis":
		var found []string
		for _, n := range []string{"claude", "codex", "agy", "dsh"} {
			if find(n) != "" {
				found = append(found, n)
			}
		}
		text(w, 200, strings.Join(found, "\n"))
	case "POST http":
		relayHTTP(w, r, body)
	case "POST cli":
		relayCLI(w, r, string(body))
	case "POST setup":
		name := r.Header.Get("X-Cli")
		if name != "claude" && name != "codex" && name != "agy" && name != "dsh" {
			text(w, 400, "unknown")
			return
		}
		b, _ := ui.Files.ReadFile(setupFile)
		script := filepath.Join(dir, setupFile)
		err := writePrivate(script, b)
		if err == nil {
			err = openSetup(script, name, filepath.Join(dir, name+".path"))
		}
		if err != nil {
			text(w, 500, "The setup window could not open: "+err.Error())
			return
		}
		text(w, 200, "")
	case "POST signin":
		signIn(w, r)
	case "GET local":
		localInfo(w)
	case "POST local/get":
		localGet(w, r, string(body))
	case "POST local/start":
		file, context, _ := strings.Cut(string(body), "\n")
		n, err := strconv.Atoi(context)
		if err != nil {
			n = 8192
		}
		if s, err := localStart(file, n); err != nil {
			text(w, 500, err.Error())
		} else {
			text(w, 200, s)
		}
	case "POST local/stop":
		localStop()
		text(w, 200, "")
	case "POST local/remove":
		localRemove(string(body))
		text(w, 200, "")
	case "POST cancel":
		if stop, ok := jobs.LoadAndDelete(string(body)); ok {
			stop.(context.CancelFunc)()
		}
		text(w, 200, "")
	case "POST open":
		u, err := url.Parse(string(body))
		if err != nil || u.Scheme != "https" || u.Host == "" || strings.ContainsAny(string(body), "\" \r\n\t") {
			text(w, 400, "only https links can be opened")
			return
		}
		openDefault(string(body))
		text(w, 200, "")
	case "GET shortcut":
		if runtime.GOOS == "windows" {
			text(w, 200, "yes")
		} else {
			text(w, 200, "no")
		}
	case "POST shortcut":
		if err := shortcuts(); err != nil {
			text(w, 500, err.Error())
			return
		}
		text(w, 200, "")
	case "POST link/on":
		if a, err := linkOn(string(body)); err != nil {
			text(w, 500, err.Error())
		} else {
			text(w, 200, a)
		}
	case "GET link/info":
		text(w, 200, linkInfo())
	case "POST link/stay":
		stay.Store(string(body) == "1")
		text(w, 200, "")
	case "POST link/off":
		link.on.Store(false)
		link.closeAll()
		text(w, 200, "")
	case "GET update":
		text(w, 200, updateKind())
	case "POST update":
		update(w, r, string(body))
	case "POST restart":
		text(w, 200, "")
		http.NewResponseController(w).Flush()
		go restart()
	case "POST tell":
		title, more, _ := strings.Cut(string(body), "\n")
		tell(title, more)
		text(w, 200, "")
	case "GET link/next":
		linkNext(w, r)
	case "POST link/send":
		linkSend(w, r, body)
	default:
		text(w, 404, "not found")
	}
}

func data(w http.ResponseWriter, method, name string, body []byte) {
	if !nameOK.MatchString(name) {
		text(w, 400, "bad name")
		return
	}
	file := filepath.Join(dir, name+".json")
	switch method {
	case "GET":
		b, err := os.ReadFile(file)
		if err != nil {
			w.WriteHeader(204)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Write(b)
	case "PUT":
		if err := writePrivate(file, body); err != nil {
			text(w, 500, err.Error())
			return
		}
		text(w, 200, "")
	case "DELETE":
		os.Remove(file)
		text(w, 200, "")
	default:
		text(w, 405, "")
	}
}

// alive is held open by each window; when it drops, the window is gone.
func alive(w http.ResponseWriter) {
	windows.Add(1)
	defer windows.Add(-1)
	seenWindow.Store(true)
	startStream(w, 200)
	for {
		if _, err := io.WriteString(w, "."); err != nil {
			return
		}
		if http.NewResponseController(w).Flush() != nil {
			return
		}
		time.Sleep(2 * time.Second)
	}
}

func startStream(w http.ResponseWriter, upstream int) {
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("X-Upstream-Status", fmt.Sprint(upstream))
	w.WriteHeader(200)
	http.NewResponseController(w).Flush()
}

func copyStream(w http.ResponseWriter, r io.Reader) error {
	buf, c := make([]byte, 16<<10), http.NewResponseController(w)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			if _, e := w.Write(buf[:n]); e != nil {
				return e
			}
			c.Flush()
		}
		if err != nil {
			return err
		}
	}
}

func job(r *http.Request) (context.Context, func()) {
	ctx, cancel := context.WithCancel(r.Context())
	id := r.Header.Get("X-Job")
	jobs.Store(id, cancel)
	return ctx, func() { cancel(); jobs.Delete(id) }
}

// relayHTTP reads `METHOD URL\n`, header lines, a blank line, then the payload.
func relayHTTP(w http.ResponseWriter, r *http.Request, body []byte) {
	head, payload, ok := bytes.Cut(body, []byte("\n\n"))
	lines := strings.Split(string(head), "\n")
	method, target, _ := strings.Cut(lines[0], " ")
	if !ok || (method != "GET" && method != "POST") || !allowed(target) {
		text(w, 400, "This address is not allowed. Use https, or http on your own machine or network.")
		return
	}
	ctx, done := job(r)
	defer done()
	var send io.Reader
	if len(payload) > 0 {
		send = bytes.NewReader(payload)
	}
	q, err := http.NewRequestWithContext(ctx, method, target, send)
	if err != nil {
		text(w, 400, err.Error())
		return
	}
	for _, l := range lines[1:] {
		if k, v, ok := strings.Cut(l, ":"); ok {
			q.Header.Set(strings.TrimSpace(k), strings.TrimSpace(v))
		}
	}
	a, err := client.Do(q)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err // without the address
		}
		text(w, 502, "Could not connect to the service: "+err.Error())
		return
	}
	defer a.Body.Close()
	startStream(w, a.StatusCode)
	if err := copyStream(w, a.Body); err != io.EOF && ctx.Err() == nil {
		panic(http.ErrAbortHandler) // tells the window that the answer was cut off
	}
}

func allowed(s string) bool {
	u, err := url.Parse(s)
	if err != nil || u.User != nil || u.Host == "" {
		return false
	}
	if u.Scheme == "https" {
		return true
	}
	if u.Scheme != "http" {
		return false
	}
	if u.Hostname() == "localhost" {
		return true
	}
	ip, err := netip.ParseAddr(u.Hostname())
	return err == nil && (ip.IsLoopback() || (ip.Is4() && ip.IsPrivate()))
}

// withoutKey makes the tool use the user's plan instead of billing an API key.
func withoutKey() []string {
	var out []string
	for _, e := range os.Environ() {
		if !strings.HasPrefix(strings.ToUpper(e), "ANTHROPIC_API_KEY=") {
			out = append(out, e)
		}
	}
	return out
}

// noReports turns off what a tool reports about itself. Each has its own way: some take it from the environment, Codex as an option.
func noReports(name string) (env, args []string) {
	switch name {
	case "claude":
		env = []string{"DISABLE_TELEMETRY=1", "DISABLE_ERROR_REPORTING=1", "DISABLE_FEEDBACK_COMMAND=1", "CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY=1", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1"}
	case "codex":
		args = []string{"-c", "analytics.enabled=false"}
	case "dsh":
		env = []string{"DSH_TELEMETRY_DISABLED=1"}
	}
	return
}

// claudeArgs: "fast" is the small model, "swift" the large one with little thinking.
var modelName = regexp.MustCompile(`^m:([A-Za-z0-9._][A-Za-z0-9._-]{0,62})$`)

// chosen is a model that the user picked by name.
func chosen(tier string) string {
	if m := modelName.FindStringSubmatch(tier); m != nil {
		return m[1]
	}
	return ""
}

// deepseekBy says how DeepSeek Harness is signed in. Only the names in its file matter here, never the values.
func deepseekBy() string {
	home := os.Getenv("DSH_HOME")
	if home == "" {
		h, _ := os.UserHomeDir()
		home = filepath.Join(h, ".dsh")
	}
	b, _ := os.ReadFile(filepath.Join(home, ".credentials.yaml"))
	has := func(name string) bool {
		for _, l := range strings.Split(string(b), "\n") {
			if strings.HasPrefix(strings.TrimLeft(l, " \t\"'"), name) {
				return true
			}
		}
		return false
	}
	if has("deepseek-account-platform/default") {
		return "deepseek-account"
	}
	if has("DEEPSEEK_API_KEY") || os.Getenv("DEEPSEEK_API_KEY") != "" {
		return "deepseek-official"
	}
	return ""
}

func claudeArgs(tier string) []string {
	model, effort := "opus", "medium"
	if tier == "fast" {
		model = "haiku"
	}
	if m := chosen(tier); m != "" {
		model = m
	}
	if tier == "fast" || tier == "swift" {
		effort = "low"
	}
	return []string{"-p", "--output-format", "stream-json", "--include-partial-messages", "--verbose",
		"--no-session-persistence", "--strict-mcp-config", "--tools", "", "--thinking-display", "summarized", "--model", model,
		"--effort", effort, "--system-prompt", "You are answering in Trine, a chat app where several AI models share one conversation. Answer directly, in the language of the user, with Markdown where it helps."}
}

// spareTool is a started Claude that waits for its question, so that the next step does not wait for the start.
type spareTool struct {
	track bool
	tier  string
	c     *exec.Cmd
	in    io.WriteCloser
	out   io.Reader
	errs  bytes.Buffer
	end   *time.Timer
}

var (
	spareLock sync.Mutex
	spare     *spareTool
)

func dropSpare(s *spareTool) {
	s.end.Stop()
	kill(s.c)
	go s.c.Wait()
}

// takeSpare gives the waiting one, when it is of the right kind.
func takeSpare(tier string, track bool) *spareTool {
	spareLock.Lock()
	defer spareLock.Unlock()
	s := spare
	spare = nil
	if s == nil {
		return nil
	}
	if s.tier != tier || s.track != track || !s.end.Stop() {
		dropSpare(s)
		return nil
	}
	return s
}

// keepSpare starts one that waits for up to a minute.
func keepSpare(program, tier string, track bool) {
	spareLock.Lock()
	defer spareLock.Unlock()
	if spare != nil {
		if spare.tier == tier && spare.track == track && spare.end.Reset(time.Minute) {
			return
		}
		dropSpare(spare)
		spare = nil
	}
	s := &spareTool{tier: tier, track: track, c: exec.Command(program, append(claudeArgs(tier), "--input-format", "stream-json")...)}
	s.c.Dir, s.c.Env, s.c.Stderr, s.c.WaitDelay = filepath.Join(dir, "tmp", "cli"), withoutKey(), &s.errs, 2*time.Second
	if !track {
		quiet, _ := noReports("claude")
		s.c.Env = append(s.c.Env, quiet...)
	}
	hide(s.c)
	var err error
	if s.in, err = s.c.StdinPipe(); err != nil {
		return
	}
	if s.out, err = s.c.StdoutPipe(); err != nil || s.c.Start() != nil {
		return
	}
	s.end = time.AfterFunc(time.Minute, func() {
		spareLock.Lock()
		defer spareLock.Unlock()
		if spare == s {
			spare = nil
			dropSpare(s)
		}
	})
	spare = s
}

// openTalk is a Claude that stays open for a whole task. Only its first step has to start it and to explain the task.
type openTalk struct {
	*spareTool
	lines *bufio.Reader
	next  string
}

var (
	talkLock sync.Mutex
	talkOpen *openTalk
)

func takeTalk() *openTalk {
	talkLock.Lock()
	defer talkLock.Unlock()
	t := talkOpen
	talkOpen = nil
	return t
}

// talkStep is one step of a task. The body holds two lines: everything, for a Claude that starts now, and only what is new, for the open one.
func talkStep(ctx context.Context, w http.ResponseWriter, r *http.Request, program, tier string, track bool, body string) {
	all, news, _ := strings.Cut(body, "\n")
	prev, t := r.Header.Get("X-Prev"), takeTalk()
	if t != nil && (!t.end.Stop() || t.tier != tier || t.track != track || prev == "" || t.next != prev || strings.TrimSpace(news) == "") {
		dropSpare(t.spareTool)
		t = nil
	}
	for {
		known := t != nil
		if t == nil {
			s := takeSpare(tier, track)
			if s == nil {
				keepSpare(program, tier, track)
				s = takeSpare(tier, track)
			}
			if s == nil {
				text(w, 502, "Could not start the helper program.")
				return
			}
			t = &openTalk{spareTool: s, lines: bufio.NewReader(s.out)}
		}
		c := t.c
		stop := context.AfterFunc(ctx, func() { kill(c) })
		line := all
		if known {
			line = strings.TrimSpace(news)
		}
		go io.WriteString(t.in, line+"\n")
		started := false
		for {
			b, err := t.lines.ReadBytes('\n')
			if len(b) > 0 {
				if !started {
					started = true
					startStream(w, 200)
				}
				w.Write(b)
				http.NewResponseController(w).Flush()
				if bytes.Contains(b, []byte(`"type":"result"`)) {
					if !stop() {
						break // stopped in the same moment
					}
					t.next = r.Header.Get("X-Live")
					open := t
					t.end = time.AfterFunc(2*time.Minute, func() {
						talkLock.Lock()
						defer talkLock.Unlock()
						if talkOpen == open {
							talkOpen = nil
							dropSpare(open.spareTool)
						}
					})
					talkLock.Lock()
					old := talkOpen
					talkOpen = t
					talkLock.Unlock()
					if old != nil {
						dropSpare(old.spareTool)
					}
					return
				}
			}
			if err != nil {
				break
			}
		}
		stop()
		kill(t.c)
		t.c.Wait()
		if started {
			return
		}
		if known && ctx.Err() == nil {
			t = nil // it closed while nobody asked anything, so this step begins with a new one
			continue
		}
		m := []rune(strings.TrimSpace(t.errs.String()))
		if len(m) == 0 {
			m = []rune("No answer was received.")
		}
		text(w, 502, string(m[max(0, len(m)-600):]))
		return
	}
}

// pictures are for ChatGPT's tool, which wants files. Each is a line like "jpg:base64" before the question.
func pictures(body string, n int) (files []string, rest string) {
	for i := 0; i < min(n, 6); i++ {
		line, after, _ := strings.Cut(body, "\n")
		kind, data, _ := strings.Cut(line, ":")
		b, err := base64.StdEncoding.DecodeString(data)
		if kind != "jpg" && kind != "png" || err != nil {
			break
		}
		p := filepath.Join(dir, "tmp", "cli", fmt.Sprintf("p%d-%d.%s", time.Now().UnixNano(), i, kind))
		if writePrivate(p, b) != nil {
			break
		}
		files, body = append(files, p), after
	}
	return files, body
}

// relayCLI runs an official tool that the user installed and signed in to.
func relayCLI(w http.ResponseWriter, r *http.Request, prompt string) {
	name, program, tier := r.Header.Get("X-Cli"), "", r.Header.Get("X-Tier")
	ready := name == "claude" && r.Header.Get("X-Input") == "json"
	track := r.Header.Get("X-Track") != "" // the user can allow the reports of one tool under Privacy
	args, input := []string{}, prompt
	switch name {
	case "claude":
		args = claudeArgs(tier)
		if r.Header.Get("X-Input") == "json" {
			args = append(args, "--input-format", "stream-json")
		}
	case "codex":
		effort := "medium"
		if tier == "fast" || tier == "swift" {
			effort = "low"
		}
		n, _ := strconv.Atoi(r.Header.Get("X-Images"))
		files, rest := pictures(prompt, n)
		input = rest
		args = []string{"exec"}
		for _, f := range files {
			defer os.Remove(f)
			args = append(args, "--image", f)
		}
		args = append(args, "--skip-git-repo-check", "--sandbox", "read-only", "--json", "-c", `model_reasoning_summary="auto"`, "-c", `model_reasoning_effort="`+effort+`"`)
		if m := chosen(tier); m != "" {
			args = append(args, "-m", m)
		}
		args = append(args, "-")
	case "dsh":
		by, model := deepseekBy(), "deepseek-v4-pro"
		if by == "" {
			text(w, 502, "DeepSeek is not signed in.")
			return
		}
		if tier == "fast" {
			model = "deepseek-flash"
		}
		b, _ := ui.Files.ReadFile("deepseek.yml")
		patch := filepath.Join(dir, model+".yml")
		if err := writePrivate(patch, []byte(strings.NewReplacer("PROVIDER", by, "MODEL", model).Replace(string(b)))); err != nil {
			text(w, 500, err.Error())
			return
		}
		args = []string{"--profile", "headless", "--patch", patch, "--json", "--permission-mode", "read-only", "--approval-policy", "never"}
	case "agy":
		args, input = []string{"-p", prompt, "--output-format", "stream-json"}, ""
		if m := chosen(tier); m != "" {
			args = append(args, "--model", m)
		}
	default:
		text(w, 404, "unknown tool")
		return
	}
	if program = find(name); program == "" {
		text(w, 404, name+" is not installed")
		return
	}
	if ready && r.Header.Get("X-Warm") != "" {
		keepSpare(program, tier, track)
		text(w, 200, "")
		return
	}
	ctx, done := job(r)
	defer done()
	if ready && r.Header.Get("X-Live") != "" {
		talkStep(ctx, w, r, program, tier, track, prompt)
		return
	}
	if ready {
		s := takeSpare(tier, track)
		if r.Header.Get("X-Next") != "" {
			// The one that answers now comes first.
			time.AfterFunc(250*time.Millisecond, func() { keepSpare(program, tier, track) })
		}
		if s != nil {
			stop := context.AfterFunc(ctx, func() { kill(s.c) })
			defer stop()
			go func() {
				io.WriteString(s.in, input)
				s.in.Close()
			}()
			relayOutput(w, s.c, s.out, &s.errs)
			return
		}
	}
	env := withoutKey()
	if !track {
		quiet, first := noReports(name)
		env, args = append(env, quiet...), append(first, args...)
	}
	c := exec.CommandContext(ctx, program, args...)
	c.Dir, c.Env, c.Stdin = filepath.Join(dir, "tmp", "cli"), env, strings.NewReader(input)
	c.Cancel = func() error { kill(c); return nil }
	c.WaitDelay = 2 * time.Second
	hide(c)
	var errs bytes.Buffer
	c.Stderr = &errs
	out, err := c.StdoutPipe()
	if err == nil {
		err = c.Start()
	}
	if err != nil {
		text(w, 502, "Could not start the helper program: "+err.Error())
		return
	}
	relayOutput(w, c, out, &errs)
}

func relayOutput(w http.ResponseWriter, c *exec.Cmd, out io.Reader, errs *bytes.Buffer) {
	first := make([]byte, 16<<10)
	n, err := io.ReadAtLeast(out, first, 1)
	if n == 0 {
		c.Wait()
		m := []rune(strings.TrimSpace(errs.String()))
		if len(m) > 600 {
			m = m[len(m)-600:]
		}
		if len(m) == 0 {
			m = []rune("No answer was received.")
		}
		text(w, 502, string(m))
		return
	}
	startStream(w, 200)
	w.Write(first[:n])
	http.NewResponseController(w).Flush()
	if err == nil {
		copyStream(w, out)
	}
	c.Wait()
}

// signIn starts the tool's own sign-in, which opens the company's page.
// With X-Check it only reports whether the tool is signed in.
func signIn(w http.ResponseWriter, r *http.Request) {
	check, name := r.Header.Get("X-Check") != "", r.Header.Get("X-Cli")
	args := map[string][]string{"claude": {"auth", "login"}, "codex": {"login"}}[name]
	limit := 10 * time.Minute
	if name == "dsh" && check {
		text(w, 200, map[bool]string{true: "yes", false: "no"}[deepseekBy() != ""])
		return
	}
	if check {
		args = map[string][]string{"claude": {"auth", "status"}, "codex": {"login", "status"}}[name]
		limit = 20 * time.Second
	}
	program := find(name)
	if args == nil || program == "" {
		text(w, 404, "not installed")
		return
	}
	ctx, done := job(r)
	defer done()
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	quiet, first := noReports(name)
	c := exec.CommandContext(ctx, program, append(first, args...)...)
	c.Env = append(withoutKey(), quiet...)
	c.Cancel = func() error { kill(c); return nil }
	hide(c)
	if !check { // keep the input open: some versions treat a closed one as "cancel"
		in, err := c.StdinPipe()
		if err == nil {
			defer in.Close()
		}
	}
	if c.Run() == nil {
		text(w, 200, "yes")
	} else {
		text(w, 200, "no")
	}
}

// ---------------------------------------------------------------- phone link

type waiting struct {
	taken atomic.Bool
	w     http.ResponseWriter
	mu    sync.Mutex
	done  chan struct{}
	once  sync.Once
}

func (p *waiting) finish() { p.once.Do(func() { close(p.done) }) }

type mail struct {
	id   string
	body []byte
}

// link passes encrypted messages between a phone and the app window. The two
// interfaces hold the key; this process never sees the contents.
var link = struct {
	linkBox
}{linkBox{inbox: make(chan mail, linkMax), open: map[string]*waiting{}, dialed: make(dialed), phones: map[string]int{}}}

type linkBox struct {
	on     atomic.Bool
	mu     sync.Mutex
	server *http.Server
	id     string
	dialed dialed
	phones map[string]int
	turn   int       // a new one makes older connections to phones end
	last   time.Time // of the latest calls to a phone
	phone  string    // where the linked phone was
	inbox  chan mail
	open   map[string]*waiting
	busy   atomic.Int32
}

func (b *linkBox) closeAll() {
	b.mu.Lock()
	defer b.mu.Unlock()
	for id, p := range b.open {
		p.finish()
		delete(b.open, id)
	}
}

func linkOn(id string) (string, error) {
	link.mu.Lock()
	defer link.mu.Unlock()
	if linkID.MatchString(id) {
		link.id = id
	}
	if link.server == nil {
		l, err := net.Listen("tcp4", "0.0.0.0:"+linkPort)
		if err != nil {
			return "", err
		}
		link.server = &http.Server{Handler: http.HandlerFunc(linkReceive), ReadTimeout: 60 * time.Second, ReadHeaderTimeout: 10 * time.Second, MaxHeaderBytes: 16 << 10}
		go link.server.Serve(l)
		go link.server.Serve(link.dialed)
		if b, err := os.ReadFile(filepath.Join(dir, "phone")); err == nil && nearPhone(string(b)) {
			link.phone = string(b)
		}
		linkFind()
		go linkSeek()
	}
	link.on.Store(true)
	ip := "127.0.0.1"
	// "Connecting" a UDP socket sends nothing; it only picks the outgoing address.
	if c, err := net.Dial("udp4", "192.0.2.1:9"); err == nil {
		ip = c.LocalAddr().(*net.UDPAddr).IP.String()
		c.Close()
	}
	return ip + ":" + linkPort, nil
}

func linkReceive(w http.ResponseWriter, r *http.Request) {
	defer link.busy.Add(-1)
	if link.busy.Add(1) > linkMax || !link.on.Load() || r.Method != "POST" || r.URL.Path != "/link" {
		text(w, 404, "")
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, linkBody))
	if err != nil {
		text(w, 413, "")
		return
	}
	p, id := &waiting{w: w, done: make(chan struct{})}, random()
	link.mu.Lock()
	link.open[id] = p
	link.mu.Unlock()
	select {
	case link.inbox <- mail{id, body}:
		if ip, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
			rememberPhone(ip)
		}
		go answerWithoutWindow()
		late := time.After(11 * time.Second)
		for open := true; open; {
			select {
			case <-p.done:
				open = false
			case <-r.Context().Done():
				open = false
			case <-late: // nobody read it, so the phone should not wait for nothing
				if late = nil; !p.taken.Load() {
					p.mu.Lock()
					text(w, 503, "")
					p.mu.Unlock()
					open = false
				}
			}
		}
	default:
	}
	link.mu.Lock()
	delete(link.open, id)
	link.mu.Unlock()
	p.mu.Lock() // let a write in progress end before the connection is reused
	p.finish()
	p.mu.Unlock()
}

func linkNext(w http.ResponseWriter, r *http.Request) {
	var m mail
	end := time.After(20 * time.Second)
	for {
		select {
		case m = <-link.inbox:
			link.mu.Lock()
			p := link.open[m.id]
			link.mu.Unlock()
			if p == nil { // the phone gave up on this one
				continue
			}
			p.taken.Store(true)
		case <-end:
			w.WriteHeader(204)
			return
		case <-r.Context().Done():
			return
		}
		break
	}
	{
		w.Header().Set("X-Id", m.id)
		w.Write(m.body)
	}
}

func linkSend(w http.ResponseWriter, r *http.Request, body []byte) {
	link.mu.Lock()
	p := link.open[r.Header.Get("X-Id")]
	link.mu.Unlock()
	if p == nil {
		text(w, 410, "")
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	select {
	case <-p.done:
		text(w, 410, "")
		return
	default:
	}
	c := http.NewResponseController(p.w)
	c.SetWriteDeadline(time.Now().Add(15 * time.Second))
	if r.Header.Get("X-First") != "" {
		startStream(p.w, 200)
	}
	_, err := p.w.Write(body)
	if err == nil {
		err = c.Flush()
	}
	if err != nil || r.Header.Get("X-Last") != "" {
		p.finish()
	}
	if err != nil {
		text(w, 410, "")
		return
	}
	text(w, 200, "")
}

// ---------------------------------------------------------------- system

func random() string {
	b := make([]byte, 24)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func isFile(p string) bool { s, err := os.Stat(p); return err == nil && !s.IsDir() }

var parts atomic.Int64

// writePrivate replaces the file in one step, so a crash never leaves half of it.
func writePrivate(path string, b []byte) error {
	part := fmt.Sprintf("%s.part%d", path, parts.Add(1))
	f, err := os.OpenFile(part, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err == nil {
		err = f.Sync()
	}
	if e := f.Close(); err == nil {
		err = e
	}
	// Windows briefly locks a file that a virus scanner or another read has open.
	for i := 0; err == nil; i++ {
		if err = os.Rename(part, path); err == nil {
			return nil
		} else if i < 20 {
			err = nil
			time.Sleep(25 * time.Millisecond)
		}
	}
	os.Remove(part)
	return err
}

func running() string {
	b, err := os.ReadFile(filepath.Join(dir, "session"))
	h, t, ok := strings.Cut(string(b), "\n")
	if err != nil || !ok || !strings.HasPrefix(h, "127.0.0.1:") {
		return ""
	}
	q, err := http.NewRequest("GET", "http://"+h+"/api/ping", nil)
	if err != nil {
		return ""
	}
	q.Header.Set("X-Trine-Token", t)
	a, err := (&http.Client{Timeout: time.Second, Transport: &http.Transport{}}).Do(q)
	if err != nil {
		return ""
	}
	defer a.Body.Close()
	if s, _ := io.ReadAll(io.LimitReader(a.Body, 10)); string(s) != "trine" {
		return ""
	}
	return "http://" + h + "/?k=" + t
}

func find(name string) string {
	// The setup window writes down where an installer put the helper.
	if b, err := os.ReadFile(filepath.Join(dir, name+".path")); err == nil && filepath.IsAbs(string(b)) && isFile(string(b)) {
		return string(b)
	}
	for _, d := range append(filepath.SplitList(os.Getenv("PATH")), programDirs()...) {
		for _, x := range suffixes {
			if p := filepath.Join(d, name+x); filepath.IsAbs(p) && isFile(p) {
				return p
			}
		}
	}
	return ""
}

func browser() string {
	if b := os.Getenv("TRINE_BROWSER"); b != "" {
		return b
	}
	return appBrowser()
}

func openApp(address string) {
	b := browser()
	if b == "" || exec.Command(b, "--app="+address, "--window-size=1240,820").Start() != nil {
		openDefault(address)
	}
	time.Sleep(300 * time.Millisecond)
}
