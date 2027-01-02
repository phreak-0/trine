//go:build !windows && !darwin

package main

import "errors"

// Only for running the tests on Linux; the Linux app itself is in desktop/.

func canControl() (int, error) { return 1, nil }
func screenshot(screen int, bare bool) ([]byte, error) {
	return bmp(2, 1, []byte{1, 2, 3, 0, 4, 5, 6, 0}), nil
}
func act(a action) error {
	if a.text == "fail" {
		return errors.New("failed")
	}
	return nil
}

func activeScreen() int { return -1 }
