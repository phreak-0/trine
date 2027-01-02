package main

import (
	"archive/tar"
	"compress/gzip"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

const updateFile = "trine-mac.tar.gz"

// appFolder is the Trine.app that this program sits in, or nothing when it was started on its own.
func appFolder(me string) string {
	if a := filepath.Dir(filepath.Dir(filepath.Dir(me))); strings.HasSuffix(a, ".app") {
		return a
	}
	return ""
}

func updateKind() string {
	me, err := os.Executable()
	app := appFolder(me)
	if err != nil || app == "" {
		return ""
	}
	os.RemoveAll(app + ".old") // left from the last update
	probe := filepath.Join(filepath.Dir(app), ".trine-"+strconv.Itoa(os.Getpid()))
	if os.WriteFile(probe, nil, 0o600) != nil {
		return ""
	}
	os.Remove(probe)
	return "mac"
}

// replace puts the new Trine.app in the place of this one.
func replace(me, part string) error {
	app := appFolder(me)
	next := app + ".new"
	os.RemoveAll(next)
	if err := unpackApp(part, next); err != nil {
		os.RemoveAll(next)
		return err
	}
	os.RemoveAll(app + ".old")
	if err := os.Rename(app, app+".old"); err != nil {
		os.RemoveAll(next)
		return errors.New("The folder of Trine cannot be written. Move Trine to your Applications folder.")
	}
	if err := os.Rename(next, app); err != nil {
		os.Rename(app+".old", app)
		return err
	}
	return nil
}

// unpackApp takes only what is inside Trine.app, and nothing that points out of it.
func unpackApp(from, to string) error {
	f, err := os.Open(from)
	if err != nil {
		return err
	}
	defer f.Close()
	g, err := gzip.NewReader(f)
	if err != nil {
		return err
	}
	found := false
	for t := tar.NewReader(g); ; {
		h, err := t.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		rel, ok := strings.CutPrefix(h.Name, "Trine.app/")
		if !ok || rel != "" && !filepath.IsLocal(rel) {
			continue
		}
		at := filepath.Join(to, rel)
		switch h.Typeflag {
		case tar.TypeDir:
			err = os.MkdirAll(at, 0o755)
		case tar.TypeReg:
			if err = os.MkdirAll(filepath.Dir(at), 0o755); err != nil {
				return err
			}
			var o *os.File
			if o, err = os.OpenFile(at, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, os.FileMode(h.Mode&0o755)); err == nil {
				_, err = io.Copy(o, t)
				err = errors.Join(err, o.Close())
			}
			found = found || strings.HasPrefix(rel, "Contents/MacOS/")
		}
		if err != nil {
			return err
		}
	}
	if !found {
		return errors.New("The update had an unexpected format.")
	}
	return nil
}
