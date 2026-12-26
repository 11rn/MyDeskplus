# MyDesk Plus Local Protocol Specification

Version: 1.0-draft (protocol version `1`)
Date: 26 December 2026
Status: Phase 1 specification for the Tauri + Rust desktop apps and the Kotlin Android app. Not yet implemented end to end.

## 1. Goals and non-goals

Goals:

- One versioned protocol implemented identically by Android (Kotlin), Mac (Rust), and Windows (Rust).
- Local-first: full function on the same Wi-Fi/LAN with no internet, no account, and no cloud relay.
- End-to-end encrypted sessions between paired devices only.
- Selected-device-only connection: a Connect request goes to exactly the device the user selected, never to another discovered device.
- No pairing code anywhere (removed by product decision, 26 Dec 2026). Pairing is Connect + Allow on the other device. QR is retained only on Android/Windows as an optional shortcut that carries the same signed pairing request; Mac has no QR.

Non-goals for protocol v1: remote/internet relay, multi-account, cloud sync. If remote access is added later it must be a new protocol version negotiation, not a silent extension.

## 2. Identity

Each installation generates on first launch and stores in OS-protected storage (Keychain / Credential Manager / Android Keystore):

- `device_id`: UUIDv4, stable for the installation.
- Identity key pair: Ed25519 (signing) — proves "this is the same device you paired with".
- The public identity key fingerprint (SHA-256, first 16 bytes hex) is shown in Settings > Connected Devices for manual comparison.

A device record contains: `device_id`, display name, platform (`android` | `macos` | `windows`), model (optional), identity public key, paired-at timestamp, last-seen timestamp, granted permissions.

## 3. Discovery

Two mechanisms, both local:

1. **mDNS/DNS-SD** (primary): service type `_mydesk._tcp.local`. TXT records:
   - `v=1` protocol version (highest supported)
   - `id=<device_id>`
   - `name=<display name>`
   - `platform=android|macos|windows`
   - `fp=<identity key fingerprint>`
   - `port=<tcp port>`
2. **UDP broadcast fallback** (for networks where mDNS is blocked): broadcast to `255.255.255.255:47820` and the subnet broadcast address, JSON `{"type":"discover","v":1,"id":...,"name":...,"platform":...,"fp":...,"port":...}`. Responders reply unicast with the same shape and `"type":"announce"`.

Rules:

- Discovery results are **untrusted hints**. Identity is only proven during the handshake (Section 5).
- A discovered entry expires after 15 s without refresh; expired entries are shown as offline, never auto-connected.
- If two live entries claim the same `device_id` with different fingerprints, both are marked `identity_conflict` and Connect is refused with error `IDENTITY_CONFLICT` until the user removes the device.
- Discovery never triggers a connection by itself. Auto-connect is allowed only to already-paired devices (Section 6).

## 4. Transport

| Feature | Transport | Why |
|---|---|---|
| Discovery | mDNS + UDP broadcast | Zero-config LAN, no server |
| Pairing, commands, clipboard, notifications, telemetry subscription | TCP, length-prefixed frames | Reliable, ordered, simple |
| File transfer | TCP, same connection, chunked frames | Resume + integrity need reliability |
| Telemetry (battery/CPU/RAM/latency) | TCP frames on the session connection, 1 s interval | Avoids a second socket; values are small |
| Screen frames (future phase) | UDP with sequence numbers, or QUIC datagrams if measured better | Loss-tolerant, latency-sensitive |

QUIC is **not** adopted in v1. It may be evaluated in the screen phase only if measurements on the user's Wi-Fi show TCP head-of-line blocking or UDP loss handling is the bottleneck. Latency claims must come from measurement (median + p95), never from the transport choice alone.

TCP framing: 4-byte big-endian unsigned length, then that many bytes of UTF-8 JSON for control messages, or a binary chunk frame for file data:

```
Control frame:  [u32 length][JSON object]
Chunk frame:    [u32 length][0x01][transfer_id 16 bytes][u64 offset][payload]
```

Maximum control frame: 1 MiB. Maximum chunk payload: 256 KiB.

## 5. Handshake and session encryption

Every TCP session (paired or pairing) runs:

1. **Hello** (both sides, plaintext JSON):
   `{"type":"hello","v":[1],"device_id":...,"name":...,"platform":...,"fp":...,"nonce":"<base64 32 random bytes>"}`
   `v` is the list of supported protocol versions. The session uses the highest common version. If none: reply `{"type":"error","code":"VERSION_MISMATCH"}` and close. Never guess or downgrade silently.
2. **Key exchange**: each side sends an ephemeral X25519 public key, signed with its Ed25519 identity key over `hello_nonce_peer || ephemeral_pub || device_id`.
   `{"type":"key","eph":"<base64>","sig":"<base64>"}`
3. Both sides compute X25519 shared secret, then HKDF-SHA256:
   - salt = SHA-256(initiator_nonce || responder_nonce)
   - info = `"mydesk-plus session v1"` || initiator_device_id || responder_device_id
   - output 64 bytes: first 32 = initiator→responder key, last 32 = responder→initiator key.
4. **Encryption**: AES-256-GCM. Nonce = 4-byte direction constant (`0x00000001` initiator, `0x00000002` responder) || 8-byte big-endian per-direction counter starting at 0. Counter reuse is a fatal protocol error; rekey by reconnecting before 2^32 frames.
   ChaCha20-Poly1305 with the same nonce scheme is the approved alternative if a platform lacks fast AES; the choice is negotiated in Hello as `"cipher":["aes-256-gcm","chacha20-poly1305"]`, AES preferred.
5. **Finished**: each side sends `{"type":"finished"}` encrypted. A side that cannot decrypt it closes with `HANDSHAKE_FAILED`.

Wrong-device protection: the initiator must verify the responder's `device_id` **and** fingerprint equal the device the user selected (for pairing: the discovered entry tapped; for reconnect: the stored paired record). Mismatch → close immediately, error `WRONG_DEVICE`, no Allow prompt shown, no data sent. This is the protocol-level fix for "tapped Windows PC, Mac connected".

Stale-device protection: Hello nonces are single-use; a replayed Hello/key from an earlier session fails Finished decryption. Paired records with a changed identity key are treated as a new, unpaired device.

## 6. Pairing (Connect + Allow)

1. User selects a discovered device and taps **Connect**.
2. Initiator opens TCP to that device only, runs handshake with `"intent":"pair"` in Hello.
3. Responder shows an Allow prompt naming the initiator (name + platform + fingerprint). Prompt times out after 30 s → `PAIRING_TIMEOUT`.
4. On Allow, both sides store the peer device record and reply `{"type":"paired","device_id":...}`. On Deny: `{"type":"error","code":"PAIRING_DENIED"}` and close.
5. No pairing code is requested or displayed on any platform.
6. QR (Android/Windows only, optional): encodes `mydesk://pair?id=...&fp=...&host=...&port=...`. Scanning only pre-selects the target; the Allow prompt on the other device is still required.
7. Reconnect: paired devices may auto-connect on the same network after discovery, handshake with `"intent":"reconnect"`, identity verified against the stored record, no prompt. Either side can revoke pairing in Settings; revocation deletes the record and closes sessions (`PAIRING_REVOKED`).

Rate limits: max 3 pairing prompts per initiator per 5 minutes; excess is auto-denied with `PAIRING_RATE_LIMITED` and no prompt.

## 7. Message types (encrypted, JSON)

Every message: `{"type":..., "id":"<uuid>", "ts":<unix ms>, ...}`. Requests that need a reply carry `id`; replies echo it as `"reply_to"`.

| Type | Direction | Payload |
|---|---|---|
| `telemetry` | both, 1 s while connected | `battery_pct`, `charging`, `storage_free_bytes`, `storage_total_bytes`, `cpu_pct`, `ram_used_bytes`, `ram_total_bytes`, `gpu_pct` (nullable), `latency_ms` (measured by ping) |
| `ping` / `pong` | both | `seq`; latency = round trip / 2, displayed as measured |
| `clipboard_set` | both | `text` (max 256 KiB), `origin` device_id; only if Auto Clipboard Sync is on for the receiving side |
| `clipboard_history` | request/reply | last 50 entries, newest first |
| `notification` | phone → desktop | `app`, `title`, `body`, `ts`, `can_reply`, `reply_token` (opaque, single use) |
| `notification_reply` | desktop → phone | `reply_token`, `text`; only for WhatsApp/Instagram/Telegram per product rule |
| `command` | both | `action`: `lock`, `unlock`, `mute`, `unmute`, `volume_set`, `brightness_set`, `restart`, `shutdown`, `open_url`, `ring` (only actions the product currently approves; removed actions such as Sleep/Wake/Lock Phone must return `UNSUPPORTED_ACTION`) |
| `command_result` | reply | `ok`, `error` code if not |
| `file_offer` | sender → receiver | `transfer_id`, `name`, `size`, `sha256`, `mime`, `kind` (`file`/`photo`/`folder_zip`) |
| `file_accept` / `file_reject` | receiver → sender | `transfer_id`, `resume_offset` (bytes already held, 0 if none) |
| `file_chunk` | binary frame | see Section 4 |
| `file_progress` | receiver → sender | `transfer_id`, `received_bytes` (throttled to 4/s) |
| `file_complete` | receiver → sender | `transfer_id`, `sha256_ok` |
| `file_cancel` | both | `transfer_id` |
| `tool_request` | both | `tool` (`pdf_compress`, `image_compress`, ...), parameters incl. `target_kb`; tools also work fully offline locally |
| `update_offer` | Mac → phone/PC | `platform`, `version`, `size`, `sha256` |
| `update_request` | phone/PC → Mac | `platform`, `current_version` |
| `error` | both | `code`, `message` (English, user-safe) |

File transfer rules:

- Receiver writes to a staging file, verifies SHA-256 of the complete file, then moves it into **Downloads** only. A hash mismatch deletes staging and returns `HASH_MISMATCH`; the partial file is never presented as complete.
- Resume: `file_accept.resume_offset` must be a multiple of the chunk size the sender used; sender seeks and continues. Staging older than 24 h is deleted by cleanup.
- Duplicate names in Downloads get `name (1).ext` suffixes; never overwrite silently.
- Progress + Cancel must be visible on both sides.

Update rules:

- Update payloads are transferred with the same file mechanism and SHA-256 verified before install.
- The Mac stores exactly one current payload per platform; superseded payloads and old backups are deleted by storage cleanup.
- Updates install over the existing app; pairing/settings survive; uninstall is never required.

## 8. Error codes

`VERSION_MISMATCH`, `WRONG_DEVICE`, `IDENTITY_CONFLICT`, `HANDSHAKE_FAILED`, `PAIRING_DENIED`, `PAIRING_TIMEOUT`, `PAIRING_RATE_LIMITED`, `PAIRING_REVOKED`, `NOT_PAIRED`, `UNSUPPORTED_ACTION`, `PERMISSION_DENIED`, `HASH_MISMATCH`, `TRANSFER_CANCELLED`, `STORAGE_FULL`, `FILE_TOO_LARGE`, `INTERNAL`.

Errors are shown to the user in plain English with the code available in logs. A failed action must never be reported as success.

## 9. Permissions

Pairing grants connection only. Each capability (file transfer, clipboard, notifications, commands, screen) is a separate per-device permission, requested automatically when first needed, remembered after one Allow, and changeable in Settings. Denied permission → `PERMISSION_DENIED`, feature disabled in UI, no repeated prompts.

## 10. Test vectors

`protocol/test-vectors.json` contains shared fixtures every implementation must pass before release:

- X25519 (RFC 7748), HKDF-SHA256 (RFC 5869), AES-256-GCM (NIST), SHA-256 file-chunk hash, frame encoding, wrong-device rejection case, version-mismatch case.

Kotlin and Rust test suites load the same JSON file; a vector failure blocks release.

## 11. Versioning

- Protocol version is an integer negotiated in Hello.
- Adding optional message types/fields is compatible within a version; removing or changing semantics requires a new version.
- Apps must display a clear "update required" state on `VERSION_MISMATCH`, never a generic connection failure.
