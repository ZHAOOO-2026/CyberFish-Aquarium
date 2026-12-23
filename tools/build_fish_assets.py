#!/usr/bin/env python3
"""Build compact, transparent 15-species sprites from the generated RGBA atlas.

Uses only Python's standard library. The source atlas is arranged in a 4x4 grid;
the first 15 cells correspond to the species IDs used by the Android app/firmware.
"""
from __future__ import annotations

import math
import struct
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ATLAS = ROOT / "firmware/assets/fish_sprite_atlas.png"
HEADER = ROOT / "firmware/idf_project/main/fish_sprites.h"
ANDROID = ROOT / "android_app/app/src/main/res/drawable-nodpi"
W, H, COUNT = 72, 64, 15


def read_rgba_png(path: Path):
    data = path.read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    pos, width, height, bit_depth, color_type, interlace = 8, 0, 0, 0, 0, 0
    compressed = bytearray()
    while pos < len(data):
        length = struct.unpack_from(">I", data, pos)[0]
        kind = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if kind == b"IHDR":
            width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(">IIBBBBB", chunk)
        elif kind == b"IDAT":
            compressed.extend(chunk)
        elif kind == b"IEND":
            break
    if bit_depth != 8 or color_type != 6 or interlace != 0:
        raise ValueError(f"expected non-interlaced 8-bit RGBA PNG, got {bit_depth}/{color_type}/{interlace}")
    raw = zlib.decompress(compressed)
    bpp, stride = 4, width * 4
    pixels = bytearray(height * stride)
    previous = bytearray(stride)
    source = 0
    for y in range(height):
        mode = raw[source]
        source += 1
        row = bytearray(raw[source:source + stride])
        source += stride
        for i in range(stride):
            a = row[i - bpp] if i >= bpp else 0
            b = previous[i]
            c = previous[i - bpp] if i >= bpp else 0
            if mode == 1:
                row[i] = (row[i] + a) & 255
            elif mode == 2:
                row[i] = (row[i] + b) & 255
            elif mode == 3:
                row[i] = (row[i] + ((a + b) // 2)) & 255
            elif mode == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                predictor = a if pa <= pb and pa <= pc else b if pb <= pc else c
                row[i] = (row[i] + predictor) & 255
            elif mode != 0:
                raise ValueError(f"unsupported PNG filter {mode}")
        pixels[y * stride:(y + 1) * stride] = row
        previous = row
    return width, height, pixels


def build_cell(src, sw, sh, index):
    col, row = index % 4, index // 4
    x0, x1 = col * sw // 4, (col + 1) * sw // 4
    y0, y1 = row * sh // 4, (row + 1) * sh // 4
    coords = []
    for y in range(y0, y1):
        for x in range(x0, x1):
            if src[(y * sw + x) * 4 + 3] > 20:
                coords.append((x, y))
    if not coords:
        raise ValueError(f"empty atlas cell {index}")
    bx0, by0 = min(x for x, _ in coords), min(y for _, y in coords)
    bx1, by1 = max(x for x, _ in coords) + 1, max(y for _, y in coords) + 1
    # Add a little antialiased margin without crossing the atlas cell.
    bx0, by0 = max(x0, bx0 - 2), max(y0, by0 - 2)
    bx1, by1 = min(x1, bx1 + 2), min(y1, by1 + 2)
    cw, ch = bx1 - bx0, by1 - by0
    scale = min((W - 4) / cw, (H - 4) / ch)
    rw, rh = max(1, round(cw * scale)), max(1, round(ch * scale))
    ox, oy = (W - rw) // 2, (H - rh) // 2
    out = bytearray(W * H * 4)
    # Bilinear resampling in premultiplied-alpha space avoids pale fringes.
    for dy in range(rh):
        fy = by0 + (dy + .5) * ch / rh - .5
        sy0 = max(by0, min(by1 - 1, math.floor(fy)))
        sy1 = min(by1 - 1, sy0 + 1)
        wy = max(0.0, min(1.0, fy - sy0))
        for dx in range(rw):
            fx = bx0 + (dx + .5) * cw / rw - .5
            sx0 = max(bx0, min(bx1 - 1, math.floor(fx)))
            sx1 = min(bx1 - 1, sx0 + 1)
            wx = max(0.0, min(1.0, fx - sx0))
            samples = []
            for sx, sy, weight in ((sx0, sy0, (1-wx)*(1-wy)), (sx1, sy0, wx*(1-wy)), (sx0, sy1, (1-wx)*wy), (sx1, sy1, wx*wy)):
                i = (sy * sw + sx) * 4
                a = src[i + 3] / 255.0
                samples.append((src[i] * a, src[i+1] * a, src[i+2] * a, src[i+3], weight))
            alpha = sum(s[3] * s[4] for s in samples)
            j = ((oy + dy) * W + ox + dx) * 4
            if alpha > 0:
                out[j:j+4] = bytes((
                    max(0, min(255, round(sum(s[0]*s[4] for s in samples) * 255 / alpha))),
                    max(0, min(255, round(sum(s[1]*s[4] for s in samples) * 255 / alpha))),
                    max(0, min(255, round(sum(s[2]*s[4] for s in samples) * 255 / alpha))),
                    max(0, min(255, round(alpha))),
                ))
    return out


def png_chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)


def write_png(path, pixels):
    rows = b"".join(b"\x00" + pixels[y * W * 4:(y + 1) * W * 4] for y in range(H))
    image = b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", struct.pack(">IIBBBBB", W, H, 8, 6, 0, 0, 0))
    image += png_chunk(b"IDAT", zlib.compress(rows, 9)) + png_chunk(b"IEND", b"")
    path.write_bytes(image)


def main():
    sw, sh, src = read_rgba_png(ATLAS)
    if abs(sw / 4 - round(sw / 4)) > .3 or abs(sh / 4 - round(sh / 4)) > .3:
        raise ValueError("atlas dimensions are not a 4x4 grid")
    ANDROID.mkdir(parents=True, exist_ok=True)
    rgb_species, alpha_species = [], []
    for species in range(COUNT):
        pixels = build_cell(src, sw, sh, species)
        write_png(ANDROID / f"fish_{species:02d}.png", pixels)
        rgb, alpha = [], []
        for i in range(0, len(pixels), 4):
            r, g, b, a = pixels[i:i+4]
            rgb.append(((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3))
            alpha.append(a)
        rgb_species.append(rgb)
        alpha_species.append(alpha)
    lines = ["#pragma once", "#include <stdint.h>", f"#define CF_FISH_W {W}", f"#define CF_FISH_H {H}", f"#define CF_FISH_COUNT {COUNT}", ""]
    for name, species_data, ctype, fmt in (("cf_fish_rgb", rgb_species, "uint16_t", lambda x: f"0x{x:04x}"), ("cf_fish_alpha", alpha_species, "uint8_t", lambda x: str(x))):
        lines.append(f"static const {ctype} {name}[CF_FISH_COUNT][CF_FISH_W*CF_FISH_H]={{")
        for values in species_data:
            lines.append("{")
            for start in range(0, len(values), 16):
                lines.append(",".join(fmt(v) for v in values[start:start+16]) + ",")
            lines.append("},")
        lines.append("};")
    HEADER.write_text("\n".join(lines) + "\n", encoding="ascii")
    print(f"Generated {COUNT} {W}x{H} PNG previews and firmware sprites from {sw}x{sh} atlas")


if __name__ == "__main__":
    main()
