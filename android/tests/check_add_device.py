#!/usr/bin/env python3
"""Add Device (v1.0.9) source guards: Settings me Add
Device, Dashboard par plus nahi, same Wi-Fi/hotspot
asal connect flow, other network par relay-na-hone ka
saaf message (jhootha connect nahi), data encrypted.
Source-level checks only — device test rn ke phone par.
Run: python3 tests/check_add_device.py
"""
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/com/rn/twindesk"
main = (SRC / "MainActivity.kt").read_text()
add = (SRC / "AddDevice.kt").read_text()
hub = (SRC / "Hub.kt").read_text()
gradle = (ROOT / "app/build.gradle").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


check("versionName 1.0.9 unchanged",
      "versionName '1.0.9'" in gradle)

# Settings me Add Device row, Connected Devices ke baad
check("Settings Add Device row",
      'settingRow("➕", "Add Device"' in main)
settings = main.split("private fun buildSettings")[1]
check("Add Device row after Connected Devices",
      settings.index('"Connected Devices"')
      < settings.index('"Add Device"')
      < settings.index('"Show MacBook"'))
check("Add Device opens dialog",
      "showAddDeviceDialog()" in main
      and "fun showAddDeviceDialog" in main)

# Dashboard par plus/Add Device nahi (sirf Shelf ka
# dropPlus hai, wo Dashboard device-plus nahi)
home = main.split("private fun buildHome")[1].split(
    "private fun pcOfflineToast")[0]
check("no Add Device on Dashboard",
      "Add Device" not in home
      and "showAddDeviceDialog" not in home)

# Device + network choice, dono slot
check("choose MacBook or Windows PC",
      '"💻 MacBook$macState"' in main
      and '"🖥️ Windows PC$pcState"' in main)
check("network choices wifi/hotspot/other",
      '"Same Wi-Fi"' in main
      and '"This phone\'s hotspot"' in main
      and "Other network (different Wi-Fi" in main)
check("already connected is honest, no re-connect",
      "is already " in main and "connected. To connect" in main)

# Same Wi-Fi/hotspot = asal purana verified flow
check("local plan attempts connect",
      "attemptLocalConnect = true" in add)
check("add device uses real connectTap flow",
      "live(plan.message)" in main
      and main.index("live(plan.message)")
      < main.index("connectTap()",
                     main.index("live(plan.message)")))
check("selected slot only (wrong-device guard kept)",
      'selectedDevice = if (pc) "pc" else "mac"' in main)
check("hidden device shown on add",
      '"show_pc" else "show_mac"' in main)
check("discovery broadcasts all interfaces (hotspot)",
      "broadcastAddresses()" in hub
      and "iface.interfaceAddresses" in hub)
check("connect verified by ping before save",
      "Hub.pingAt(" in main and "saveConnection(pc," in main)

# Other network: relay nahi, koshish nahi, saaf message
check("relay marked unavailable",
      "RELAY_AVAILABLE = false" in add)
check("other network direct try both devices",
      "attemptDirectConnect = true" in add
      and "fun tryOtherNetwork" in main
      and "tryOtherNetwork(pc, devName, plan)" in main)
check("other network uses only own slot saved address",
      "val savedIp = if (pc) Hub.pcIp(this) else Hub.ip(this)" in main
      and "savedIp == otherIp" in main)
check("other network verified before save",
      "Hub.pingAt(" in main.split("fun tryOtherNetwork")[1]
      .split("fun showConnectedDevicesDialog")[0])
check("other network limit clear message",
      "have an internet relay yet" in add
      and "nothing was connected" in add
      and "noSavedAddressMessage" in add
      and "otherNetworkFailedMessage" in add)
check("no fake connected in add flow",
      "Connected ✓" not in add
      and "AppState.connected = true" not in
      main.split("fun showAddDeviceDialog")[1].split(
          "fun showConnectedDevicesDialog")[0])
check("misleading remote fallback removed",
      "remote fallback" not in main)
check("network row honest about relay",
      "other " in main
      and "networks need a relay (not available yet)" in main)

# Encryption har message me + asal crypto maujood
check("encrypted stated in all plans",
      add.count("AES-256-GCM") >= 3)
check("real AES-GCM in Hub",
      'Cipher.getInstance("AES/GCM/NoPadding")' in hub)

print()
if fails:
    print(f"{len(fails)} FAILED: {fails}")
    sys.exit(1)
print("ALL PASS")
