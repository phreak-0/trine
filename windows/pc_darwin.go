package main

import "errors"

// Using a Mac from the phone is not there yet. Everything else of the link works.
var errNoControl = errors.New("Controlling a Mac is not possible yet. Chats and AIs work from the phone.")

func canControl() (int, error)             { return 0, errNoControl }
func screenshot(int, bool) ([]byte, error) { return nil, errNoControl }
func act(action) error                     { return errNoControl }
func activeScreen() int                    { return -1 }
