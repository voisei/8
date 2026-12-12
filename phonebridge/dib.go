package main

// Conversions between Windows clipboard bitmaps (CF_DIB) and Go images.
// Kept platform independent so they can be unit tested anywhere.

import (
	"bytes"
	"encoding/binary"
	"errors"
	"image"
	"image/color"
	"image/png"
	"math/bits"
)

var errDIB = errors.New("unsupported clipboard bitmap")

// dibToImage decodes a CF_DIB / CF_DIBV5 memory block (BITMAPINFOHEADER or larger + pixels).
// Supports 24- and 32-bit, BI_RGB and BI_BITFIELDS, bottom-up and top-down.
func dibToImage(b []byte) (image.Image, error) {
	le := binary.LittleEndian
	if len(b) < 40 {
		return nil, errDIB
	}
	hdrSize := int(le.Uint32(b[0:]))
	w := int(int32(le.Uint32(b[4:])))
	h := int(int32(le.Uint32(b[8:])))
	bpp := int(le.Uint16(b[14:]))
	comp := le.Uint32(b[16:])
	clrUsed := int(le.Uint32(b[32:]))
	if hdrSize < 40 || hdrSize > len(b) {
		return nil, errDIB
	}
	topDown := h < 0
	if topDown {
		h = -h
	}
	if w <= 0 || h <= 0 || w > 30000 || h > 30000 || (bpp != 24 && bpp != 32) {
		return nil, errDIB
	}
	if comp != 0 && comp != 3 { // BI_RGB, BI_BITFIELDS
		return nil, errDIB
	}

	rMask, gMask, bMask, aMask := uint32(0x00ff0000), uint32(0x0000ff00), uint32(0x000000ff), uint32(0xff000000)
	off := hdrSize
	if comp == 3 {
		if hdrSize == 40 {
			if len(b) < 52 {
				return nil, errDIB
			}
			rMask, gMask, bMask = le.Uint32(b[40:]), le.Uint32(b[44:]), le.Uint32(b[48:])
			aMask = 0
			off += 12
		} else if hdrSize >= 56 {
			rMask, gMask, bMask, aMask = le.Uint32(b[40:]), le.Uint32(b[44:]), le.Uint32(b[48:]), le.Uint32(b[52:])
		}
	}
	if clrUsed > 0 && clrUsed < 1<<16 {
		off += clrUsed * 4
	}
	stride := ((w*bpp + 31) / 32) * 4
	if off+stride*h > len(b) {
		return nil, errDIB
	}

	pixel := func(row []byte, x int) uint32 {
		if bpp == 24 {
			i := x * 3
			return uint32(row[i]) | uint32(row[i+1])<<8 | uint32(row[i+2])<<16
		}
		return le.Uint32(row[x*4:])
	}
	// Many programs leave the 4th byte at zero; then the image is really opaque.
	useAlpha := false
	if bpp == 32 && aMask != 0 {
		for y := 0; y < h && !useAlpha; y++ {
			row := b[off+y*stride:]
			for x := 0; x < w; x++ {
				if pixel(row, x)&aMask != 0 {
					useAlpha = true
					break
				}
			}
		}
	}
	chn := func(v, m uint32) uint8 {
		if m == 0 {
			return 0
		}
		v = (v & m) >> uint(bits.TrailingZeros32(m))
		width := bits.OnesCount32(m)
		if width >= 8 {
			return uint8(v >> uint(width-8))
		}
		return uint8(v * 255 / (1<<uint(width) - 1))
	}

	img := image.NewNRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		dstY := h - 1 - y
		if topDown {
			dstY = y
		}
		row := b[off+y*stride:]
		for x := 0; x < w; x++ {
			v := pixel(row, x)
			c := color.NRGBA{chn(v, rMask), chn(v, gMask), chn(v, bMask), 255}
			if useAlpha {
				c.A = chn(v, aMask)
			}
			img.SetNRGBA(x, dstY, c)
		}
	}
	return img, nil
}

// imageToDIB encodes an image as a 24-bit bottom-up CF_DIB (the format every Windows
// program can paste). Transparent parts are put on a white background.
func imageToDIB(img image.Image) []byte {
	bnd := img.Bounds()
	w, h := bnd.Dx(), bnd.Dy()
	stride := ((w*24 + 31) / 32) * 4
	out := make([]byte, 40+stride*h)
	le := binary.LittleEndian
	le.PutUint32(out[0:], 40)
	le.PutUint32(out[4:], uint32(w))
	le.PutUint32(out[8:], uint32(h))
	le.PutUint16(out[12:], 1)
	le.PutUint16(out[14:], 24)
	le.PutUint32(out[16:], 0)
	le.PutUint32(out[20:], uint32(stride*h))
	le.PutUint32(out[24:], 2835) // 72 DPI
	le.PutUint32(out[28:], 2835)
	for y := 0; y < h; y++ {
		row := out[40+(h-1-y)*stride:]
		for x := 0; x < w; x++ {
			c := color.NRGBAModel.Convert(img.At(bnd.Min.X+x, bnd.Min.Y+y)).(color.NRGBA)
			a := uint32(c.A)
			blend := func(v uint8) byte { return byte((uint32(v)*a + 255*(255-a)) / 255) }
			row[x*3] = blend(c.B)
			row[x*3+1] = blend(c.G)
			row[x*3+2] = blend(c.R)
		}
	}
	return out
}

func encodePNG(img image.Image) ([]byte, error) {
	var buf bytes.Buffer
	enc := png.Encoder{CompressionLevel: png.BestSpeed}
	if err := enc.Encode(&buf, img); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// trimPNG drops bytes after the IEND chunk (clipboard memory blocks are often padded).
func trimPNG(b []byte) []byte {
	if i := bytes.LastIndex(b, []byte("IEND")); i >= 0 && i+8 <= len(b) {
		return b[:i+8]
	}
	return b
}
