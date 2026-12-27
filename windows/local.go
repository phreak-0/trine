package main

// Local AI: runs an open model on this computer with the llama.cpp engine.

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const engineName = "llama-b13699"

type localAI struct {
	cmd       *exec.Cmd
	done      chan struct{}
	file, key string
	port      int
}

var (
	localMu, localStarting sync.Mutex
	localNow               *localAI
	modelOK                = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\.gguf$`)
	modelURL               = regexp.MustCompile(`^https://huggingface\.co/[A-Za-z0-9_-][A-Za-z0-9._-]*/[A-Za-z0-9_-][A-Za-z0-9._-]*/resolve/main/([A-Za-z0-9._-]+)$`)
)

func engineDir() string { return filepath.Join(dir, engineName) }

func (l *localAI) alive() bool {
	select {
	case <-l.done:
		return false
	default:
		return true
	}
}

func localInfo(w http.ResponseWriter) {
	files := map[string]int64{}
	list, _ := os.ReadDir(filepath.Join(dir, "models"))
	for _, f := range list {
		if i, err := f.Info(); err == nil && modelOK.MatchString(f.Name()) {
			files[f.Name()] = i.Size()
		}
	}
	on := ""
	localMu.Lock()
	if localNow != nil && localNow.alive() {
		on = localNow.file
	}
	localMu.Unlock()
	b, _ := json.Marshal(map[string]any{"ram": memoryMB(), "free": freeSpace(dir) / 1000000, "files": files, "on": on, "can": engineURL != ""})
	text(w, 200, string(b))
}

func sayTo(w http.ResponseWriter) func(map[string]any) {
	return func(v map[string]any) {
		b, _ := json.Marshal(v)
		w.Write(append(b, '\n'))
		http.NewResponseController(w).Flush()
	}
}

func localGet(w http.ResponseWriter, r *http.Request, body string) {
	file, address, _ := strings.Cut(body, "\n")
	if m := modelURL.FindStringSubmatch(address); m == nil || m[1] != file || !modelOK.MatchString(file) {
		text(w, 400, "This model address is not allowed.")
		return
	}
	ctx, done := job(r)
	defer done()
	startStream(w, 200)
	say := sayTo(w)
	if err := getModel(ctx, file, address, say); err != nil {
		m := err.Error()
		if ctx.Err() != nil {
			m = "Stopped"
		}
		say(map[string]any{"error": m})
	}
}

func getModel(ctx context.Context, file, address string, say func(map[string]any)) error {
	models := filepath.Join(dir, "models")
	if err := os.MkdirAll(models, 0o700); err != nil {
		return err
	}
	if !isFile(engineFile()) {
		part := filepath.Join(dir, "engine.part")
		if err := fetch(ctx, engineURL, part, "the engine", engineSize, engineSum, say); err != nil {
			return err
		}
		err := unpack(part, strings.HasSuffix(engineURL, ".zip"))
		os.Remove(part)
		if err != nil {
			os.RemoveAll(engineDir())
			return fmt.Errorf("the engine could not be unpacked: %w", err)
		}
	}
	// Hugging Face states the size and checksum before it redirects to the download.
	q, _ := http.NewRequestWithContext(ctx, "HEAD", address, nil)
	a, err := client.Do(q)
	if err != nil {
		return errors.New("The model page did not answer. Check the internet connection and try again.")
	}
	a.Body.Close()
	sum := strings.Trim(a.Header.Get("X-Linked-Etag"), `"`)
	size, _ := strconv.ParseInt(a.Header.Get("X-Linked-Size"), 10, 64)
	if len(sum) != 64 || size == 0 {
		return errors.New("The model page did not answer. Check the internet connection and try again.")
	}
	part := filepath.Join(models, file+".part")
	var have int64
	if i, err := os.Stat(part); err == nil {
		have = i.Size()
	}
	if freeSpace(dir) < size-have+300e6 {
		return fmt.Errorf("Not enough space. This model needs %.1f GB free.", float64(size)/1e9)
	}
	if err := fetch(ctx, address, part, "the model", size, sum, say); err != nil {
		return err
	}
	return os.Rename(part, filepath.Join(models, file))
}

// fetch continues an earlier part and checks the result.
func fetch(ctx context.Context, address, to, label string, size int64, sum string, say func(map[string]any)) error {
	var last error
	for try := 0; try < 6; try++ {
		have, err := fetchPart(ctx, address, to, label, size, say)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if have >= size {
			last = nil
			break
		}
		last = err
		time.Sleep(time.Duration(try+1) * time.Second)
	}
	if last != nil {
		return fmt.Errorf("The download of %s stopped. Try again and it continues from there. %w", label, last)
	}
	say(map[string]any{"what": "Checking " + label, "have": 0, "total": 0})
	f, err := os.Open(to)
	if err != nil {
		return err
	}
	h := sha256.New()
	_, err = io.Copy(h, f)
	f.Close()
	if err != nil {
		return err
	}
	if hex.EncodeToString(h.Sum(nil)) != sum {
		os.Remove(to)
		return fmt.Errorf("The download of %s was damaged. Try again.", label)
	}
	return nil
}

var downloader = &http.Client{
	Transport: client.Transport,
	CheckRedirect: func(q *http.Request, via []*http.Request) error {
		if q.URL.Scheme != "https" || len(via) > 6 {
			return errors.New("unsafe address")
		}
		return nil
	},
}

func fetchPart(ctx context.Context, address, to, label string, size int64, say func(map[string]any)) (int64, error) {
	f, err := os.OpenFile(to, os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	have, err := f.Seek(0, io.SeekEnd)
	if err != nil || have >= size {
		return have, err
	}
	q, err := http.NewRequestWithContext(ctx, "GET", address, nil)
	if err != nil {
		return have, err
	}
	if have > 0 {
		q.Header.Set("Range", fmt.Sprintf("bytes=%d-", have))
	}
	a, err := downloader.Do(q)
	if err != nil {
		return have, err
	}
	defer a.Body.Close()
	if a.StatusCode == 200 {
		have = 0
		f.Truncate(0)
		f.Seek(0, io.SeekStart)
	} else if a.StatusCode != 206 {
		return have, fmt.Errorf("(%d)", a.StatusCode)
	}
	b := make([]byte, 256<<10)
	var shown time.Time
	for {
		n, err := a.Body.Read(b)
		if n > 0 {
			if _, e := f.Write(b[:n]); e != nil {
				return have, e
			}
			have += int64(n)
			if time.Since(shown) > 400*time.Millisecond {
				shown = time.Now()
				say(map[string]any{"what": "Downloading " + label, "have": have, "total": size})
			}
		}
		if err == io.EOF {
			return have, io.ErrUnexpectedEOF
		}
		if err != nil {
			return have, err
		}
	}
}

// unpack writes the engine's files into engineDir. Only plain names are taken, so nothing can land elsewhere.
func unpack(from string, zipped bool) error {
	out := engineDir()
	if err := os.MkdirAll(out, 0o700); err != nil {
		return err
	}
	put := func(name string, r io.Reader) error {
		f, err := os.OpenFile(filepath.Join(out, filepath.Base(filepath.FromSlash(name))), os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o700)
		if err != nil {
			return err
		}
		_, err = io.Copy(f, r)
		return errors.Join(err, f.Close())
	}
	if zipped {
		z, err := zip.OpenReader(from)
		if err != nil {
			return err
		}
		defer z.Close()
		for _, e := range z.File {
			if e.FileInfo().IsDir() {
				continue
			}
			r, err := e.Open()
			if err != nil {
				return err
			}
			err = put(e.Name, r)
			r.Close()
			if err != nil {
				return err
			}
		}
		return nil
	}
	f, err := os.Open(from)
	if err != nil {
		return err
	}
	defer f.Close()
	g, err := gzip.NewReader(f)
	if err != nil {
		return err
	}
	for t := tar.NewReader(g); ; {
		h, err := t.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		switch h.Typeflag {
		case tar.TypeReg:
			err = put(h.Name, t)
		case tar.TypeSymlink:
			err = os.Symlink(filepath.Base(h.Linkname), filepath.Join(out, filepath.Base(h.Name)))
		}
		if err != nil {
			return err
		}
	}
}

func localStop() {
	localMu.Lock()
	l := localNow
	localNow = nil
	localMu.Unlock()
	if l != nil {
		l.cmd.Process.Kill()
		<-l.done
	}
}

func localRemove(file string) {
	if !modelOK.MatchString(file) {
		return
	}
	localMu.Lock()
	open := localNow != nil && localNow.file == file
	localMu.Unlock()
	if open {
		localStop()
	}
	os.Remove(filepath.Join(dir, "models", file))
	os.Remove(filepath.Join(dir, "models", file+".part"))
}

// localStart opens the model if it is not open yet, and returns its address and the key that only Trine knows.
func localStart(file string, context int) (string, error) {
	localStarting.Lock()
	defer localStarting.Unlock()
	answer := func(l *localAI) (string, error) {
		return fmt.Sprintf(`{"url":"http://127.0.0.1:%d/v1","key":"%s"}`, l.port, l.key), nil
	}
	localMu.Lock()
	l := localNow
	localMu.Unlock()
	if l != nil && l.file == file && l.alive() {
		return answer(l)
	}
	localStop()
	model := filepath.Join(dir, "models", file)
	if !modelOK.MatchString(file) || !isFile(model) || !isFile(engineFile()) {
		return "", errors.New("This model is not on this computer any more. Download it again in Settings, Local AI.")
	}
	// The graphics card first. Without a working one, the processor does it.
	for _, cpu := range []bool{false, true} {
		free, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			return "", err
		}
		l := &localAI{file: file, key: random(), port: free.Addr().(*net.TCPAddr).Port, done: make(chan struct{})}
		free.Close()
		args := []string{"-m", model, "--host", "127.0.0.1", "--port", strconv.Itoa(l.port), "-c", strconv.Itoa(context),
			"-np", "1", "--poll", "0", "--cache-ram", "0", "--no-ui", "--no-slots", "--offline", "--sleep-idle-seconds", "300"}
		if cpu {
			args = append(args, "--device", "none")
		}
		log, err := os.Create(filepath.Join(dir, "engine-log.txt"))
		if err != nil {
			return "", err
		}
		l.cmd = exec.Command(engineFile(), args...)
		l.cmd.Env = append(os.Environ(), "LLAMA_API_KEY="+l.key)
		l.cmd.Stdout, l.cmd.Stderr = log, log
		hide(l.cmd)
		if err := l.cmd.Start(); err != nil {
			log.Close()
			return "", fmt.Errorf("The engine could not start: %w", err)
		}
		go func() {
			l.cmd.Wait()
			log.Close()
			close(l.done)
		}()
		localMu.Lock()
		localNow = l
		localMu.Unlock()
		for i := 0; i < 3000 && l.alive(); i++ {
			if healthy(l.port) {
				return answer(l)
			}
			time.Sleep(100 * time.Millisecond)
		}
		localMu.Lock()
		stopped := localNow != l
		localMu.Unlock()
		if stopped {
			return "", errors.New("Stopped")
		}
		localStop()
		if missingRuntime(l.cmd) {
			return "", errors.New("Windows needs Microsoft’s free Visual C++ Runtime for this. Install it from aka.ms/vs/17/release/vc_redist.x64.exe, then try again.")
		}
	}
	b, _ := os.ReadFile(filepath.Join(dir, "engine-log.txt"))
	lines := strings.Split(strings.TrimSpace(string(b)), "\n")
	last := lines[len(lines)-1]
	for i := len(lines) - 1; i >= 0; i-- {
		if strings.Contains(lines[i], " E ") || strings.Contains(lines[i], "error") {
			last = lines[i]
			break
		}
	}
	if last == "" {
		last = "It may need more free memory."
	}
	return "", errors.New("The model could not be opened. " + strings.TrimSpace(last))
}

var healthClient = &http.Client{Timeout: 2 * time.Second, Transport: &http.Transport{DisableKeepAlives: true}}

func healthy(port int) bool {
	a, err := healthClient.Get(fmt.Sprintf("http://127.0.0.1:%d/health", port))
	if err != nil {
		return false
	}
	a.Body.Close()
	return a.StatusCode == 200
}
