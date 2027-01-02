package main

import (
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Tests build with another address here.
var releases = "https://github.com/phreak-0/trine/releases/download"

var updateOK = regexp.MustCompile(`^(\d+(?:\.\d+){1,2})\n(\d{1,9})\n([0-9a-f]{64})$`)

// update gets a version from the project's own page, checks it and puts it in the place of this program.
// The window has already checked the signature of the note that the size and checksum come from.
func update(w http.ResponseWriter, r *http.Request, body string) {
	m := updateOK.FindStringSubmatch(body)
	if m == nil {
		text(w, 400, "This update is not valid.")
		return
	}
	ctx, end := job(r)
	defer end()
	startStream(w, 200)
	say := sayTo(w)
	size, _ := strconv.ParseInt(m[2], 10, 64)
	err := func() error {
		me, err := os.Executable()
		if err != nil {
			return err
		}
		part := filepath.Join(dir, "update-"+m[1]+".part")
		old, _ := filepath.Glob(filepath.Join(dir, "update-*.part"))
		for _, f := range old {
			if f != part {
				os.Remove(f)
			}
		}
		if err := fetch(ctx, releases+"/v"+m[1]+"/"+updateFile, part, "the update", size, m[3], say); err != nil {
			return err
		}
		if err := replace(me, part); err != nil {
			return err
		}
		os.Remove(part)
		program = me
		return nil
	}()
	if err != nil {
		s := err.Error()
		if ctx.Err() != nil {
			s = "Stopped"
		}
		say(map[string]any{"error": s})
	}
}

var program string

func restart() {
	time.Sleep(250 * time.Millisecond)
	localStop()
	if program == "" {
		program, _ = os.Executable()
	}
	c := exec.Command(program)
	c.Env = append(os.Environ(), "TRINE_RESUME="+host+"/"+token)
	c.Stdout, c.Stderr = os.Stdout, os.Stderr
	if c.Start() == nil {
		os.Exit(0)
	}
}

// resumeAt takes the address of the version before, which needs a moment to end.
func resumeAt(where string) (l net.Listener, err error) {
	at, _, _ := strings.Cut(where, "/")
	if !strings.HasPrefix(at, "127.0.0.1:") {
		return nil, fmt.Errorf("not an address of Trine")
	}
	for range 40 {
		if l, err = net.Listen("tcp4", at); err == nil {
			return
		}
		time.Sleep(250 * time.Millisecond)
	}
	return
}
