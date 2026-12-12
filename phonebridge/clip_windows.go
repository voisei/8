//go:build windows

package main

import (
	"errors"
	"image"
	"runtime"
	"syscall"
	"time"
	"unsafe"

	"github.com/atotto/clipboard"
)

var (
	user32             = syscall.NewLazyDLL("user32.dll")
	kernel32           = syscall.NewLazyDLL("kernel32.dll")
	procOpenClipboard  = user32.NewProc("OpenClipboard")
	procCloseClipboard = user32.NewProc("CloseClipboard")
	procEmptyClipboard = user32.NewProc("EmptyClipboard")
	procGetData        = user32.NewProc("GetClipboardData")
	procSetData        = user32.NewProc("SetClipboardData")
	procIsAvailable    = user32.NewProc("IsClipboardFormatAvailable")
	procRegisterFormat = user32.NewProc("RegisterClipboardFormatW")
	procSequence       = user32.NewProc("GetClipboardSequenceNumber")
	procGlobalAlloc    = kernel32.NewProc("GlobalAlloc")
	procGlobalFree     = kernel32.NewProc("GlobalFree")
	procGlobalLock     = kernel32.NewProc("GlobalLock")
	procGlobalUnlock   = kernel32.NewProc("GlobalUnlock")
	procGlobalSize     = kernel32.NewProc("GlobalSize")
)

const (
	cfDIB        = 8
	gmemMoveable = 0x0002
)

func sysClipSeq() uint32 {
	r, _, _ := procSequence.Call()
	return uint32(r)
}

func sysReadText() (string, error)       { return clipboard.ReadAll() }
func sysWriteText(s string) error        { return clipboard.WriteAll(s) }
func sysImageSupported() bool            { return true }
func toPointer(p uintptr) unsafe.Pointer { return *(*unsafe.Pointer)(unsafe.Pointer(&p)) }

// The "PNG" clipboard format is what browsers, Office, Paint and the Snipping Tool use
// for lossless images with transparency.
func pngFormat() uintptr {
	name, _ := syscall.UTF16PtrFromString("PNG")
	r, _, _ := procRegisterFormat.Call(uintptr(unsafe.Pointer(name)))
	return r
}

func openClipboard() error {
	for i := 0; i < 20; i++ {
		if r, _, _ := procOpenClipboard.Call(0); r != 0 {
			return nil
		}
		time.Sleep(50 * time.Millisecond)
	}
	return errors.New("clipboard is busy")
}

func globalBytes(h uintptr) []byte {
	p, _, _ := procGlobalLock.Call(h)
	if p == 0 {
		return nil
	}
	defer procGlobalUnlock.Call(h)
	n, _, _ := procGlobalSize.Call(h)
	if n == 0 {
		return nil
	}
	out := make([]byte, int(n))
	copy(out, unsafe.Slice((*byte)(toPointer(p)), int(n)))
	return out
}

// sysReadImage returns the clipboard image as PNG, or nil when there is no image.
func sysReadImage() ([]byte, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if err := openClipboard(); err != nil {
		return nil, err
	}
	defer procCloseClipboard.Call()

	if f := pngFormat(); f != 0 {
		if r, _, _ := procIsAvailable.Call(f); r != 0 {
			if h, _, _ := procGetData.Call(f); h != 0 {
				if b := globalBytes(h); len(b) > 8 && string(b[1:4]) == "PNG" {
					return trimPNG(b), nil
				}
			}
		}
	}
	if r, _, _ := procIsAvailable.Call(cfDIB); r == 0 {
		return nil, nil
	}
	h, _, _ := procGetData.Call(cfDIB)
	if h == 0 {
		return nil, nil
	}
	img, err := dibToImage(globalBytes(h))
	if err != nil {
		return nil, err
	}
	return encodePNG(img)
}

func setGlobal(format uintptr, data []byte) error {
	h, _, _ := procGlobalAlloc.Call(gmemMoveable, uintptr(len(data)))
	if h == 0 {
		return errors.New("out of memory")
	}
	p, _, _ := procGlobalLock.Call(h)
	if p == 0 {
		procGlobalFree.Call(h)
		return errors.New("cannot lock memory")
	}
	copy(unsafe.Slice((*byte)(toPointer(p)), len(data)), data)
	procGlobalUnlock.Call(h)
	if r, _, _ := procSetData.Call(format, h); r == 0 {
		procGlobalFree.Call(h)
		return errors.New("cannot set clipboard data")
	}
	return nil // the clipboard owns the memory now
}

// sysWriteImage puts the image on the clipboard as both a bitmap (for every program)
// and PNG (keeps transparency for programs that understand it).
func sysWriteImage(pngBytes []byte, img image.Image) error {
	dib := imageToDIB(img)
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if err := openClipboard(); err != nil {
		return err
	}
	defer procCloseClipboard.Call()
	procEmptyClipboard.Call()
	if err := setGlobal(cfDIB, dib); err != nil {
		return err
	}
	if f := pngFormat(); f != 0 {
		_ = setGlobal(f, pngBytes)
	}
	return nil
}
