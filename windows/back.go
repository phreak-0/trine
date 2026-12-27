package main

import (
	"os/exec"
	"path/filepath"
	"sync/atomic"
	"time"
)

// After the window closes, Trine still answers a linked phone. The page that does
// it runs without a window, and only while the phone is asking.

const backIdle = 90 * time.Second

var (
	stay, back atomic.Bool
	usedAt     atomic.Int64
)

func openBack() {
	if !stay.Load() || !back.CompareAndSwap(false, true) {
		return
	}
	go func() {
		if b := browser(); b != "" {
			c := exec.Command(b, "--headless=new", "--user-data-dir="+filepath.Join(dir, "back"), "--no-first-run", "--no-default-browser-check",
				"--disable-extensions", "--disable-sync", "--disable-background-networking", "--disable-gpu", "--mute-audio", "http://"+host+"/?k="+token+"&back=1")
			hide(c)
			if c.Start() == nil {
				ended := make(chan struct{})
				go func() { c.Wait(); close(ended) }()
				watchBack(c, ended)
			}
		}
		time.Sleep(2500 * time.Millisecond) // its last connection is noticed within two seconds
		back.Store(false)
		if windows.Load() == 0 && len(link.inbox) > 0 {
			openBack()
		}
	}()
}

// watchBack returns when the phone is done, a real window opened, or the page ended.
func watchBack(c *exec.Cmd, ended chan struct{}) {
	both := 0
	for {
		select {
		case <-ended:
			return
		case <-time.After(time.Second):
		}
		if both++; windows.Load() < 2 {
			both = 0
		}
		idle := time.Since(time.Unix(usedAt.Load(), 0)) > backIdle && link.busy.Load() == 0
		if both > 3 || idle || !link.on.Load() || !stay.Load() {
			kill(c)
			<-ended
			return
		}
	}
}

// answerWithoutWindow opens that page when a message waits and nobody is there to read it.
func answerWithoutWindow() {
	usedAt.Store(time.Now().Unix())
	for i := 0; i < 20 && len(link.inbox) > 0; i++ {
		if windows.Load() == 0 { // a window that was just closed still counts for a moment
			openBack()
			return
		}
		time.Sleep(200 * time.Millisecond)
	}
}
