#!/usr/bin/env python3
"""Restore binary assets stored as base64 text (*.png.b64 -> *.png).

The source snapshot is pushed as UTF-8 text only, so exact PNG
icons/symbols (Tauri + Android) travel as base64 and are decoded
here before validation/build on every runner.
"""
import base64
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
found = sorted(ROOT.rglob("*.png.b64"))
if not found:
    print("no .png.b64 files found", file=sys.stderr)
    sys.exit(1)
for src in found:
    dst = src.with_suffix("")  # strip .b64 -> .png
    data = base64.b64decode(src.read_text())
    if not data.startswith(b"\x89PNG"):
        print(f"not a PNG after decode: {src}", file=sys.stderr)
        sys.exit(1)
    dst.write_bytes(data)
    # Remove the .b64 source: Android resource merging rejects any
    # file in res/drawable* that does not end in .xml/.png.
    src.unlink()
    print(f"restored {dst.relative_to(ROOT)} ({len(data)} bytes)")
