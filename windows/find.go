package main

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync/atomic"
	"time"
)

// A phone asks on the network for Trine, and this computer connects to it. The connection goes
// out from here, so that a firewall which blocks everything coming in is not in the way.

const phonePort = "47617"

var linkID = regexp.MustCompile(`^[A-Za-z0-9]{6,40}$`)
var notInName = regexp.MustCompile(`[^A-Za-z0-9 ._-]`)

// dialed hands connections that were made from here to the normal server.
type dialed chan net.Conn

func (d dialed) Accept() (net.Conn, error) { return <-d, nil }
func (d dialed) Close() error              { return nil }
func (d dialed) Addr() net.Addr            { return &net.TCPAddr{} }

type readFirst struct {
	net.Conn
	r *bufio.Reader
}

func (c readFirst) Read(b []byte) (int, error) { return c.r.Read(b) }

func linkFind() {
	mdns := &net.UDPAddr{IP: net.IPv4(224, 0, 0, 251), Port: 5353}
	listen := func(c *net.UDPConn) {
		b := make([]byte, 1500)
		for {
			n, from, err := c.ReadFromUDP(b)
			if err != nil {
				if errors.Is(err, net.ErrClosed) {
					return
				}
				time.Sleep(200 * time.Millisecond)
				continue
			}
			ip := from.IP.To4()
			if link.on.Load() && asksForTrine(b[:n]) && ip != nil && (ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLoopback()) {
				askedAt.Store(time.Now().Unix())
				linkCall(ip.String(), true)
			}
		}
	}
	if all, err := net.Interfaces(); err == nil {
		for _, i := range all {
			if i.Flags&net.FlagUp != 0 && i.Flags&net.FlagMulticast != 0 && i.Flags&net.FlagLoopback == 0 {
				if c, err := net.ListenMulticastUDP("udp4", &i, mdns); err == nil {
					go listen(c)
				}
			}
		}
	}
	if c, err := net.ListenPacket("udp4", "0.0.0.0:"+linkPort); err == nil {
		go listen(c.(*net.UDPConn))
	}
}

func asksForTrine(b []byte) bool {
	return len(b) > 12 && b[2]&0x80 == 0 && bytes.Contains(bytes.ToLower(b[12:]), []byte("\x06_trine\x04_tcp\x05local\x00"))
}

// linkCall keeps two connections open to a phone, ready for its next questions, until it hangs up.
// A phone that asks has no connection left. What this side still holds is then dead, and is replaced.
func linkCall(ip string, asked bool) {
	link.mu.Lock()
	defer link.mu.Unlock()
	if asked && time.Since(link.last) > 1500*time.Millisecond {
		link.turn++
		clear(link.phones)
	}
	turn := link.turn
	if link.phones[ip] < 2 {
		link.last = time.Now()
	}
	if len(link.phones) >= 4 && link.phones[ip] == 0 {
		return
	}
	for link.phones[ip] < 2 {
		link.phones[ip]++
		go func() {
			// A phone in use can be away for a moment, for example while its Wi-Fi changes.
			for missed := 0; missed <= 12 && link.on.Load() && now(turn); {
				if linkWait(ip, turn) {
					missed = 0
					continue
				}
				if missed++; time.Since(time.Unix(usedAt.Load(), 0)) > 40*time.Second {
					break
				}
				time.Sleep(400 * time.Millisecond)
			}
			link.mu.Lock()
			defer link.mu.Unlock()
			if link.turn != turn {
				return
			}
			if link.phones[ip]--; link.phones[ip] <= 0 {
				delete(link.phones, ip)
			}
		}()
	}
}

// linkWait is one connection. True when it was used, or only grew old.
func linkWait(ip string, turn int) bool {
	c, err := net.DialTimeout("tcp4", net.JoinHostPort(ip, phonePort), 2*time.Second)
	if err != nil {
		return false
	}
	name, _ := os.Hostname()
	if name = notInName.ReplaceAllString(name, ""); name == "" {
		name = "Computer"
	}
	link.mu.Lock()
	id := link.id
	link.mu.Unlock()
	if _, err = fmt.Fprintf(c, "TRINE 1 %s %.40s\n", id, name); err != nil {
		c.Close()
		return false
	}
	r := bufio.NewReader(c)
	for i := 0; i < 90 && link.on.Load(); i++ {
		c.SetReadDeadline(time.Now().Add(time.Second))
		_, err = r.Peek(1)
		if err == nil {
			c.SetReadDeadline(time.Time{})
			link.dialed <- readFirst{c, r}
			return true
		}
		if ne, ok := err.(net.Error); !ok || !ne.Timeout() || !now(turn) {
			c.Close()
			return false
		}
	}
	c.Close()
	return link.on.Load()
}

func now(turn int) bool {
	link.mu.Lock()
	defer link.mu.Unlock()
	return link.turn == turn
}

var askedAt atomic.Int64

func nearPhone(s string) bool {
	ip := net.ParseIP(strings.TrimSpace(s))
	return ip != nil && ip.To4() != nil && (ip.IsPrivate() || ip.IsLinkLocalUnicast())
}

func rememberPhone(ip string) {
	link.mu.Lock()
	defer link.mu.Unlock()
	if nearPhone(ip) && link.phone != ip {
		link.phone = ip
		os.WriteFile(filepath.Join(dir, "phone"), []byte(ip), 0o600)
	}
}

// linkSeek also looks where the phone was before, because not every network carries its question.
func linkSeek() {
	for n := 1; ; n++ {
		time.Sleep(3 * time.Second)
		link.mu.Lock()
		ip := link.phone
		link.mu.Unlock()
		busy := windows.Load() > 0 || time.Since(time.Unix(usedAt.Load(), 0)) < 10*time.Minute
		if link.on.Load() && ip != "" && (busy || n%5 == 0) {
			linkCall(ip, false)
		}
	}
}

// linkInfo says how long ago a phone asked, how long ago one was served, and where it is.
func linkInfo() string {
	ago := func(t int64) int64 {
		if t == 0 {
			return -1
		}
		return time.Now().Unix() - t
	}
	link.mu.Lock()
	defer link.mu.Unlock()
	return fmt.Sprintf("%d %d %s", ago(askedAt.Load()), ago(usedAt.Load()), link.phone)
}
