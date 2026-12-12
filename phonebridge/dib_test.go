package main

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"testing"
)

func testImage(w, h int, alpha uint8) *image.NRGBA {
	img := image.NewNRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.SetNRGBA(x, y, color.NRGBA{uint8(x * 40), uint8(y * 50), uint8(x*7 + y), alpha})
		}
	}
	return img
}

func TestDIBRoundTrip24(t *testing.T) {
	src := testImage(5, 3, 255) // odd width -> row padding
	got, err := dibToImage(imageToDIB(src))
	if err != nil {
		t.Fatal(err)
	}
	for y := 0; y < 3; y++ {
		for x := 0; x < 5; x++ {
			if got.At(x, y) != src.At(x, y) {
				t.Fatalf("pixel %d,%d: got %v want %v", x, y, got.At(x, y), src.At(x, y))
			}
		}
	}
}

// build32 makes a 32-bit DIB like Windows programs put on the clipboard.
func build32(w, h int, topDown bool, hdrSize int, comp uint32, px func(x, y int) [4]byte) []byte {
	le := binary.LittleEndian
	extra := 0
	if comp == 3 && hdrSize == 40 {
		extra = 12
	}
	b := make([]byte, hdrSize+extra+w*h*4)
	le.PutUint32(b[0:], uint32(hdrSize))
	le.PutUint32(b[4:], uint32(w))
	hh := int32(h)
	if topDown {
		hh = -hh
	}
	le.PutUint32(b[8:], uint32(hh))
	le.PutUint16(b[12:], 1)
	le.PutUint16(b[14:], 32)
	le.PutUint32(b[16:], comp)
	if comp == 3 {
		le.PutUint32(b[40:], 0x00ff0000)
		le.PutUint32(b[44:], 0x0000ff00)
		le.PutUint32(b[48:], 0x000000ff)
		if hdrSize >= 56 {
			le.PutUint32(b[52:], 0xff000000)
		}
	}
	off := hdrSize + extra
	for y := 0; y < h; y++ {
		row := y
		if !topDown {
			row = h - 1 - y
		}
		for x := 0; x < w; x++ {
			p := px(x, y) // B G R A
			copy(b[off+(row*w+x)*4:], p[:])
		}
	}
	return b
}

func TestDIB32ZeroAlphaIsOpaque(t *testing.T) {
	dib := build32(3, 2, false, 40, 0, func(x, y int) [4]byte { return [4]byte{10, 20, 30, 0} })
	img, err := dibToImage(dib)
	if err != nil {
		t.Fatal(err)
	}
	if c := img.At(1, 1).(color.NRGBA); c != (color.NRGBA{30, 20, 10, 255}) {
		t.Fatalf("got %v", c)
	}
}

func TestDIB32AlphaV5TopDown(t *testing.T) {
	dib := build32(2, 2, true, 124, 3, func(x, y int) [4]byte {
		if x == 0 && y == 0 {
			return [4]byte{0, 0, 255, 128}
		}
		return [4]byte{255, 0, 0, 255}
	})
	img, err := dibToImage(dib)
	if err != nil {
		t.Fatal(err)
	}
	if c := img.At(0, 0).(color.NRGBA); c != (color.NRGBA{255, 0, 0, 128}) {
		t.Fatalf("top-left got %v", c)
	}
	if c := img.At(1, 1).(color.NRGBA); c != (color.NRGBA{0, 0, 255, 255}) {
		t.Fatalf("bottom-right got %v", c)
	}
}

func TestDIBBitfields40(t *testing.T) {
	dib := build32(2, 1, false, 40, 3, func(x, y int) [4]byte { return [4]byte{1, 2, 3, 0} })
	img, err := dibToImage(dib)
	if err != nil {
		t.Fatal(err)
	}
	if c := img.At(0, 0).(color.NRGBA); c != (color.NRGBA{3, 2, 1, 255}) {
		t.Fatalf("got %v", c)
	}
}

func TestDIBRejectsGarbage(t *testing.T) {
	for _, b := range [][]byte{nil, make([]byte, 10), make([]byte, 60)} {
		if _, err := dibToImage(b); err == nil {
			t.Fatal("expected error")
		}
	}
}

func TestTransparentBecomesWhiteInDIB(t *testing.T) {
	src := testImage(1, 1, 0)
	got, _ := dibToImage(imageToDIB(src))
	if c := got.At(0, 0).(color.NRGBA); c != (color.NRGBA{255, 255, 255, 255}) {
		t.Fatalf("got %v", c)
	}
}

func TestTrimPNG(t *testing.T) {
	var buf bytes.Buffer
	png.Encode(&buf, testImage(2, 2, 255))
	padded := append(append([]byte{}, buf.Bytes()...), 0, 0, 0, 0, 0)
	if !bytes.Equal(trimPNG(padded), buf.Bytes()) {
		t.Fatal("trim failed")
	}
}
