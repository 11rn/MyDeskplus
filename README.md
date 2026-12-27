# MyDesk Plus

MyDesk Plus connects your own phone, Mac and Windows PC on the same
Wi-Fi network so they work like one desk: send files and photos
between devices, sync clipboard text, see phone notifications and
storage on the computer, make calls from the computer through the
phone, control volume and Bluetooth, view live device status
(CPU/GPU/RAM/disk/battery), and use offline PDF and image tools.
Devices connect by tapping Connect and Allow on the other device —
there is no account and no pairing code.

- Mac and Windows app: Tauri 2 + Rust (`src/`, `src-tauri/`)
- Android app: Kotlin (`android/`)
- Releases: https://github.com/11rn/MyDeskplus/releases

## What is here

- `PROTOCOL.md` — shared local protocol v1: mDNS + UDP discovery,
  selected-device-only Connect + Allow, no pairing code, X25519 +
  AES-256-GCM sessions, message types, file transfer with resume
  and SHA-256, error codes.
- `protocol/test-vectors.json` — shared fixtures Kotlin and Rust
  implementations must both pass.
- `src/` — English HTML/CSS/JS UI reusing the confirmed dark-glass
  design tokens and logo. Dashboard with honest no-device state,
  Tools placeholder, Settings (Dark mode top, Storage row with
  Clean Cache, About bottom).
- `src-tauri/` — Rust backend. Real today: app info, storage
  measurement, own-cache cleaning, native file pick/save dialogs.
  Honest errors today: connect (Phase 3), PDF/Image tools
  (Phase 5). Device list is genuinely empty until Phase 3.
- `.github/workflows/build.yml` — macOS + Windows runner builds.
- `tests/validate.js` — Node-only validation (JSON, vectors,
  UI↔Rust command wiring, Settings order).

The bundle identifier is `com.rn.twindesk.tauri` on purpose, so the
prototype installs **beside** the current app. At cutover (Phase 8)
it switches to `com.rn.twindesk` with pairing/settings migration.

## Build status — read this first

This prototype was authored on a Linux VM with **no Rust toolchain**
(`cargo`/`rustc` not installed) and no macOS/Windows. Therefore:

- No Mac `.app`/`.dmg` or Windows installer has been produced yet.
- The Rust code has **not** been compiled. First compile happens on
  a Mac/Windows machine or the CI runners above; expect to fix
  small compile errors there.
- Validated here: JS syntax, JSON validity, TOML validity,
  protocol-vector self-consistency, UI structure/settings order
  (`npm run validate`).

Size/RAM figures are **estimates only, unmeasured**: a Tauri shell
of this shape typically lands around 10–30 MB installed and
40–90 MB idle RAM, versus the current Mac app at ~283 MB. Real
numbers come from the first build on rn's Mac/PC.

## Build on Mac (exact commands)

Prerequisites (one time): Xcode Command Line Tools, Rust, Node 20+.

```bash
xcode-select --install
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh
# install Node 20+ from https://nodejs.org if `node --version` fails

cd mydesk-tauri
npm install
npm run validate
npm run dev        # run the prototype window
npm run build      # produce .app + .dmg under src-tauri/target/release/bundle/
```

Unsigned build: first launch may need right-click → Open, or
`xattr -r -d com.apple.quarantine "/Applications/MyDesk Plus.app"`.
Signing/notarisation needs an Apple Developer ID (roadmap Phase 2
decision).

## Build on Windows (exact commands)

Prerequisites (one time): Microsoft C++ Build Tools, Rust
(MSVC toolchain), Node 20+, WebView2 runtime (preinstalled on
Windows 11).

```powershell
winget install Rustlang.Rustup
winget install OpenJS.NodeJS.LTS
# install "Desktop development with C++" from Visual Studio Build Tools

cd mydesk-tauri
npm install
npm run validate
npm run dev
npm run build      # produce .exe/.msi under src-tauri\target\release\bundle\
```

Unsigned build: SmartScreen may show "More info → Run anyway".

## CI alternative

Push this folder to a GitHub repo and run the
`Build MyDesk Plus (Tauri prototype)` workflow; it builds on
`macos-latest` (Apple Silicon) and `windows-latest` and uploads
the bundles as artifacts.

## Next phase

Phase 3 (Rust core connection engine) starts from `PROTOCOL.md`:
mDNS/UDP discovery, Connect + Allow with wrong-device rejection,
encrypted sessions, telemetry, clipboard, notifications. It needs
the Phase 2 shell compiling and measured on rn's Mac/PC first.

## Privacy

MyDesk Plus only connects devices that belong to the same user and
that the user has explicitly approved with Connect + Allow on the
same local Wi-Fi network. There is no account, no cloud service and
no server operated by this project: screen view, clipboard text,
notifications, calls, files and device status move directly
between the user's own phone, Mac and Windows PC over the local
network, and are never sent to the developer or to any third party.
Features such as notification access, clipboard sync and screen
view only work after the user grants the operating-system
permission for them, and can be turned off again in the system
settings or in the app. The app collects no analytics and no
personal data.

## Code signing policy

Free code signing provided by SignPath.io, certificate by SignPath Foundation

Windows release binaries are built from this repository by GitHub
Actions. Each release is reviewed and approved manually by the
project maintainer before signing. Only binaries built from the
public source code in this repository are signed.

## License

MyDesk Plus is open source software released under the
[MIT License](LICENSE).
