#!/usr/bin/env python3
"""Pure-stdlib pixel-level gate verifier for macOS .icns and iOS 1024x1024 PNG app icons."""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import math
from pathlib import Path
import struct
import sys
import zlib

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
ICNS_MAGIC = b"icns"
ICNS_METADATA_TYPES = frozenset({b"TOC ", b"icnV", b"name", b"info", b"sbtp", b"slct"})

ICNS_CHUNK_DIMENSIONS: dict[bytes, tuple[int, int]] = {
    b"icp4": (16, 16),
    b"icp5": (32, 32),
    b"icp6": (64, 64),
    b"ic04": (16, 16),
    b"ic05": (32, 32),
    b"ic07": (128, 128),
    b"ic08": (256, 256),
    b"ic09": (512, 512),
    b"ic10": (1024, 1024),
    b"ic11": (32, 32),
    b"ic12": (64, 64),
    b"ic13": (256, 256),
    b"ic14": (512, 512),
}


@dataclass(frozen=True)
class DecodedImage:
    width: int
    height: int
    rgba: bytes  # Flat R, G, B, A bytes of length width * height * 4

    def pixel_stats(self) -> tuple[float, int, float]:
        """Return (nonzero_alpha_ratio, fully_opaque_count, opaque_luma_stddev)."""
        total_pixels = self.width * self.height
        if total_pixels <= 0:
            raise ValueError("decoded image has zero pixels")

        buf = self.rgba
        nonzero_alpha = 0
        fully_opaque = 0
        # Welford online variance over opaque pixels (A == 255; fallback A > 0 if none == 255)
        opaque_n = 0
        mean = 0.0
        m2 = 0.0

        for offset in range(0, len(buf), 4):
            a = buf[offset + 3]
            if a > 0:
                nonzero_alpha += 1
            if a == 255:
                fully_opaque += 1
                r = buf[offset]
                g = buf[offset + 1]
                b = buf[offset + 2]
                luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                opaque_n += 1
                delta = luma - mean
                mean += delta / opaque_n
                m2 += delta * (luma - mean)

        stddev = math.sqrt(m2 / opaque_n) if opaque_n > 0 else 0.0
        return nonzero_alpha / total_pixels, fully_opaque, stddev


def decode_png(data: bytes) -> DecodedImage:
    """Decode an 8-bit non-interlaced RGB (color_type=2) or RGBA (color_type=6) PNG."""
    if len(data) < 33 or data[:8] != PNG_SIGNATURE:
        raise ValueError("invalid PNG signature")

    pos = 8
    width = 0
    height = 0
    bpp = 0
    color_type = -1
    seen_ihdr = False
    seen_iend = False
    idat_parts: list[bytes] = []

    while pos < len(data):
        if pos + 8 > len(data):
            raise ValueError("truncated PNG chunk header")
        length, chunk_type = struct.unpack(">I4s", data[pos : pos + 8])
        chunk_end = pos + 8 + length
        if chunk_end + 4 > len(data):
            raise ValueError(f"truncated PNG chunk {chunk_type!r}")
        chunk_data = data[pos + 8 : chunk_end]
        (expected_crc,) = struct.unpack(">I", data[chunk_end : chunk_end + 4])
        actual_crc = zlib.crc32(chunk_type)
        actual_crc = zlib.crc32(chunk_data, actual_crc) & 0xFFFFFFFF
        if actual_crc != expected_crc:
            raise ValueError(f"PNG CRC mismatch in chunk {chunk_type!r}")
        pos = chunk_end + 4

        if chunk_type == b"IHDR":
            if seen_ihdr or len(chunk_data) != 13:
                raise ValueError("invalid PNG IHDR chunk")
            width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(
                ">IIBBBBB", chunk_data
            )
            if width <= 0 or height <= 0:
                raise ValueError(f"invalid PNG dimensions {width}x{height}")
            if bit_depth != 8 or color_type not in (2, 6):
                raise ValueError(
                    f"unsupported PNG format bit_depth={bit_depth} color_type={color_type} (expected 8-bit RGB/RGBA)"
                )
            if comp != 0 or filt != 0 or interlace != 0:
                raise ValueError("unsupported PNG compression/filter/interlace method")
            bpp = 3 if color_type == 2 else 4
            seen_ihdr = True
        elif chunk_type == b"IDAT":
            if not seen_ihdr:
                raise ValueError("PNG IDAT appeared before IHDR")
            idat_parts.append(chunk_data)
        elif chunk_type == b"IEND":
            seen_iend = True
            break

    if not seen_ihdr or not seen_iend or not idat_parts:
        raise ValueError("incomplete PNG stream (missing IHDR, IDAT, or IEND)")

    try:
        raw = zlib.decompress(b"".join(idat_parts))
    except zlib.error as exc:
        raise ValueError(f"failed to decompress PNG IDAT: {exc}") from exc

    stride = width * bpp
    expected_len = height * (1 + stride)
    if len(raw) != expected_len:
        raise ValueError(f"decompressed PNG size {len(raw)} != expected {expected_len}")

    prev_row = bytearray(stride)
    cur_row = bytearray(stride)
    rgba_out = bytearray(width * height * 4)
    out_pos = 0

    for row_idx in range(height):
        row_start = row_idx * (1 + stride)
        ftype = raw[row_start]
        scan = raw[row_start + 1 : row_start + 1 + stride]

        if ftype == 0:  # None
            cur_row[:] = scan
        elif ftype == 1:  # Sub
            for i in range(stride):
                a = cur_row[i - bpp] if i >= bpp else 0
                cur_row[i] = (scan[i] + a) & 0xFF
        elif ftype == 2:  # Up
            for i in range(stride):
                cur_row[i] = (scan[i] + prev_row[i]) & 0xFF
        elif ftype == 3:  # Average
            for i in range(stride):
                a = cur_row[i - bpp] if i >= bpp else 0
                b = prev_row[i]
                cur_row[i] = (scan[i] + ((a + b) >> 1)) & 0xFF
        elif ftype == 4:  # Paeth
            for i in range(stride):
                a = cur_row[i - bpp] if i >= bpp else 0
                b = prev_row[i]
                c = prev_row[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa = p - a if p >= a else a - p
                pb = p - b if p >= b else b - p
                pc = p - c if p >= c else c - p
                if pa <= pb and pa <= pc:
                    pr = a
                elif pb <= pc:
                    pr = b
                else:
                    pr = c
                cur_row[i] = (scan[i] + pr) & 0xFF
        else:
            raise ValueError(f"unknown PNG scanline filter {ftype}")

        if bpp == 4:
            rgba_out[out_pos : out_pos + stride] = cur_row
            out_pos += stride
        else:
            for px in range(0, stride, 3):
                rgba_out[out_pos] = cur_row[px]
                rgba_out[out_pos + 1] = cur_row[px + 1]
                rgba_out[out_pos + 2] = cur_row[px + 2]
                rgba_out[out_pos + 3] = 255
                out_pos += 4

        prev_row, cur_row = cur_row, prev_row

    return DecodedImage(width=width, height=height, rgba=bytes(rgba_out))


def decode_icns_argb(payload: bytes, width: int, height: int) -> DecodedImage:
    """Decode an Apple 'ARGB' PackBits RLE compressed ICNS image block."""
    if len(payload) < 4 or payload[:4] != b"ARGB":
        raise ValueError("invalid ICNS ARGB header")

    pixel_count = width * height
    target_len = pixel_count * 4
    channels = bytearray()
    idx = 4
    end = len(payload)

    while idx < end and len(channels) < target_len:
        ctrl = payload[idx]
        idx += 1
        if ctrl < 0x80:
            run_len = ctrl + 1
            if idx + run_len > end:
                raise ValueError("truncated literal run in ICNS ARGB block")
            channels.extend(payload[idx : idx + run_len])
            idx += run_len
        else:
            run_len = ctrl - 125
            if idx >= end:
                raise ValueError("truncated repeat run in ICNS ARGB block")
            channels.extend(bytes([payload[idx]]) * run_len)
            idx += 1

    if len(channels) != target_len:
        raise ValueError(
            f"ICNS ARGB decoded channel length {len(channels)} != expected {target_len}"
        )

    a_plane = channels[0:pixel_count]
    r_plane = channels[pixel_count : pixel_count * 2]
    g_plane = channels[pixel_count * 2 : pixel_count * 3]
    b_plane = channels[pixel_count * 3 : pixel_count * 4]

    rgba = bytearray(target_len)
    for i in range(pixel_count):
        base = i * 4
        rgba[base] = r_plane[i]
        rgba[base + 1] = g_plane[i]
        rgba[base + 2] = b_plane[i]
        rgba[base + 3] = a_plane[i]

    return DecodedImage(width=width, height=height, rgba=bytes(rgba))


def verify_macos_icns(icns_path: Path) -> dict[str, DecodedImage]:
    data = icns_path.read_bytes()
    if len(data) < 16 or data[:4] != ICNS_MAGIC:
        raise ValueError(f"{icns_path}: invalid icns magic header")

    (total_len,) = struct.unpack(">I", data[4:8])
    if total_len != len(data):
        raise ValueError(f"{icns_path}: icns header length {total_len} != file size {len(data)}")

    pos = 8
    decoded_blocks: dict[str, DecodedImage] = {}

    while pos < total_len:
        if pos + 8 > total_len:
            raise ValueError(f"{icns_path}: truncated icns chunk header at offset {pos}")
        chunk_type, chunk_len = struct.unpack(">4sI", data[pos : pos + 8])
        if chunk_len < 8 or pos + chunk_len > total_len:
            raise ValueError(f"{icns_path}: invalid chunk length {chunk_len} for {chunk_type!r}")
        payload = data[pos + 8 : pos + chunk_len]
        pos += chunk_len

        if chunk_type in ICNS_METADATA_TYPES:
            continue

        expected_dims = ICNS_CHUNK_DIMENSIONS.get(chunk_type)
        if expected_dims is None:
            raise ValueError(f"{icns_path}: unsupported icns chunk type {chunk_type!r}")

        if payload.startswith(PNG_SIGNATURE):
            img = decode_png(payload)
            if (img.width, img.height) != expected_dims:
                raise ValueError(
                    f"{icns_path}: chunk {chunk_type.decode('ascii')} dimensions {img.width}x{img.height} != expected {expected_dims[0]}x{expected_dims[1]}"
                )
        elif payload.startswith(b"ARGB"):
            img = decode_icns_argb(payload, expected_dims[0], expected_dims[1])
        else:
            raise ValueError(
                f"{icns_path}: unrecognized payload encoding in chunk {chunk_type!r}"
            )

        alpha_ratio, opaque_count, luma_std = img.pixel_stats()
        tag = chunk_type.decode("ascii")
        if alpha_ratio < 0.50:
            raise ValueError(
                f"{icns_path}: chunk {tag} ({img.width}x{img.height}) non-zero alpha ratio {alpha_ratio:.3f} < 0.50"
            )
        if opaque_count == 0 or luma_std < 12.0:
            raise ValueError(
                f"{icns_path}: chunk {tag} ({img.width}x{img.height}) opaque luma std {luma_std:.2f} < 12.0"
            )
        decoded_blocks[tag] = img

    if len(decoded_blocks) < 8:
        raise ValueError(
            f"{icns_path}: expected at least 8 valid image blocks, found {len(decoded_blocks)}"
        )
    if "ic10" not in decoded_blocks:
        raise ValueError(f"{icns_path}: missing required 1024x1024 'ic10' block")

    return decoded_blocks


def verify_ios_png(png_path: Path) -> DecodedImage:
    img = decode_png(png_path.read_bytes())
    if (img.width, img.height) != (1024, 1024):
        raise ValueError(
            f"{png_path}: expected exact 1024x1024 iOS icon, got {img.width}x{img.height}"
        )

    _, fully_opaque, luma_std = img.pixel_stats()
    total_pixels = img.width * img.height
    if fully_opaque != total_pixels:
        transparent_px = total_pixels - fully_opaque
        raise ValueError(
            f"{png_path}: iOS icon must be 100% opaque (A==255), found {transparent_px} non-opaque pixels"
        )
    if luma_std < 12.0:
        raise ValueError(
            f"{png_path}: iOS icon luma std {luma_std:.2f} < 12.0 (flat solid fill detected)"
        )
    return img


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify CloudTune macOS .icns and iOS PNG icons.")
    parser.add_argument("--macos", type=Path, help="Path to macOS AppIcon.icns")
    parser.add_argument("--ios", type=Path, help="Path to iOS AppIcon-1024.png")
    args = parser.parse_args(argv)

    if args.macos is None and args.ios is None:
        parser.error("at least one of --macos or --ios must be provided")

    try:
        if args.macos is not None:
            blocks = verify_macos_icns(args.macos.resolve(strict=True))
            ic10_ratio, _, ic10_std = blocks["ic10"].pixel_stats()
            print(
                f"PASS: macOS icon {args.macos} ({len(blocks)} blocks, ic10 alpha={ic10_ratio:.3f}, luma_std={ic10_std:.1f})"
            )
        if args.ios is not None:
            ios_img = verify_ios_png(args.ios.resolve(strict=True))
            _, _, ios_std = ios_img.pixel_stats()
            print(
                f"PASS: iOS icon {args.ios} (1024x1024, 100% opaque, luma_std={ios_std:.1f})"
            )
    except Exception as err:
        print(f"FAIL: {err}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
