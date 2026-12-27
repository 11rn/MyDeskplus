#!/usr/bin/env python3
"""Restore binary assets stored as base64 text (*.png.b64 -> *.png,
*.ico.b64 -> *.ico).

The source snapshot is pushed as UTF-8 text only, so exact binary
icons/symbols (Tauri + Android) travel as base64 and are decoded
here before validation/build on every runner.
"""
import base64
import pathlib
import sys

MAGIC = {
    ".png": b"\x89PNG",
    ".ico": b"\x00\x00\x01\x00",
    # blueutil (bundled macOS Bluetooth helper): Mach-O 64-bit
    "": b"\xcf\xfa\xed\xfe",
}

ROOT = pathlib.Path(__file__).resolve().parent.parent
found = sorted(ROOT.rglob("*.b64"))
if not found:
    print("no .b64 files found", file=sys.stderr)
    sys.exit(1)
for src in found:
    dst = src.with_suffix("")  # strip .b64 -> .png / .ico
    data = base64.b64decode(src.read_text())
    magic = MAGIC.get(dst.suffix)
    if magic is None or not data.startswith(magic):
        print(f"not a valid {dst.suffix} after decode: {src}", file=sys.stderr)
        sys.exit(1)
    dst.write_bytes(data)
    if dst.suffix == "":
        dst.chmod(0o755)
    # Remove the .b64 source: Android resource merging rejects any
    # file in res/drawable* that does not end in .xml/.png.
    src.unlink()
    print(f"restored {dst.relative_to(ROOT)} ({len(data)} bytes)")
