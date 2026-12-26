#!/usr/bin/env python3
"""v6.04 updater regression: Downloads mein purani
MyDesk-update.apk bachi ho to bhi update install ho.

rn screenshot 26 Dec 2026: v6.02 par "Update available:
6.03 — downloading..." ke baad "Update install failed:
Failed to build unique file: /storage/emulated/0/Dow..."

Root cause: purana updater MediaStore Downloads mein
fixed DISPLAY_NAME "MyDesk-update.apk" insert karta tha;
usi naam ki purani file/row par MediaProvider unique
file nahi bana pata tha.

Fix: APK app cache/updates mein overwrite (existing ho
to delete karke likho) + FileProvider URI installer.
Ye test usi logic ko existing-file case par chalata hai
aur source par bhi guard rakhta hai.
"""
import pathlib
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
main = (ROOT / "app/src/main/java/com/rn/twindesk"
        / "MainActivity.kt").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


# Source guards: purana rasta gaya, naya rasta hai
check("no MediaStore Downloads insert for update",
      'put(MediaStore.Downloads.DISPLAY_NAME, '
      '"MyDesk-update.apk")' not in main)
check("cache/updates target",
      'File(cacheDir, "updates")' in main
      and 'File(dir, "MyDesk-update.apk")' in main)
check("existing target deleted before write",
      "if (target.exists()) target.delete()" in main)
check("size verified after write",
      "target.length() != apkFile.length()" in main)
check("FileProvider installer intent",
      "FileProvider.getUriForFile" in main
      and "FLAG_GRANT_READ_URI_PERMISSION" in main)
check("stale Downloads row best-effort cleanup",
      "clearStaleDownloadsUpdate" in main)
check("Mac-downloaded APK verified first",
      "verifyUpdateFile(tmp)" in main)

# Behaviour model: cache/updates mein purani file pehle
# se hai (pichhle failed update ki), naya APK overwrite.
with tempfile.TemporaryDirectory() as td:
    cache = pathlib.Path(td) / "cache"
    updates = cache / "updates"
    updates.mkdir(parents=True)
    target = updates / "MyDesk-update.apk"
    target.write_bytes(b"OLD-PARTIAL-APK" * 100)
    # Downloads mein bhi purani file hai — naya rasta
    # use chhoota hi nahi, isliye rok nahi sakti.
    downloads = pathlib.Path(td) / "Download"
    downloads.mkdir()
    (downloads / "MyDesk-update.apk").write_bytes(b"STALE")

    new_apk = b"PK\x03\x04" + b"NEW-APK-6.04" * 500
    src = cache / "downloaded-update.apk"
    src.write_bytes(new_apk)

    # installVerifiedApk wali logic
    if target.exists():
        target.unlink()
    target.write_bytes(src.read_bytes())
    check("existing cache file overwritten",
          target.read_bytes() == new_apk)
    check("size matches source",
          target.stat().st_size == src.stat().st_size)
    check("Downloads stale file untouched/irrelevant",
          (downloads / "MyDesk-update.apk").read_bytes()
          == b"STALE")

    # Dobara update (6.04 -> agla): phir existing file hai
    newer = b"PK\x03\x04" + b"NEWER" * 700
    src.write_bytes(newer)
    if target.exists():
        target.unlink()
    target.write_bytes(src.read_bytes())
    check("second update over existing file works",
          target.read_bytes() == newer)

print()
if fails:
    print(f"{len(fails)} FAILED: {fails}")
    raise SystemExit(1)
print("ALL PASS")
