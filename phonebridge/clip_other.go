//go:build !windows

package main

import (
	"errors"
	"image"

	"github.com/atotto/clipboard"
)

// Image clipboard support is only implemented for Windows.
func sysClipSeq() uint32                                   { return 0 }
func sysReadText() (string, error)                         { return clipboard.ReadAll() }
func sysWriteText(s string) error                          { return clipboard.WriteAll(s) }
func sysImageSupported() bool                              { return false }
func sysReadImage() ([]byte, error)                        { return nil, nil }
func sysWriteImage(pngBytes []byte, img image.Image) error { return errors.New("not supported") }
