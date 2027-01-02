# GarlicTransfer for Android (Kotlin port)

[中文版存档管理与离线校验指南](SAVE-LIBRARY.zh-CN.md)

A native Android port of GarlicTransfer: upload and download PS5 saves to a latest-firmware
console, without a jailbreak, from your phone.

The port is split into two Gradle modules:

- **`:core`** — a pure Kotlin/JVM implementation of the Data Transfer protocol stack, ported
  from the Python PoC in `../poc/`. Runs on any JVM and on Android (blocking IO; the app wraps
  it in coroutines). Covered by JVM unit/integration tests that emulate both ends of the
  protocol on loopback.
- **`:app`** — the Android application (Jetpack Compose, Material 3, dark theme).

## What is ported

- Console discovery over DDP (`SRCH`/`LAUNCH4`, UDP 1006), including directed-IP probes.
- The encrypted channel (64-byte AE handshake, AES-128-GCM record layer, command framing).
- Key derivation: local PSK KDF (IPv6 / emulation), the on-console kernel oracle client
  (TCP 9022), and the HTOS volunteer-worker oracle over HTTPS.
- Download flow: 0x91 power request (with the captured body layout, account-hash prefixes,
  hardware/product patching), 0xA0 prepare, 0xB2 metadata/entry transfer, GFP5 receive,
  per-entry + root manifests, `DisconnectPS5` (0x94).
- Metadata engine: SQLite schema safety rules, filtered/single-user metadata generation,
  external-save synthesis, send-time size re-sync (ported from `dt_metadata.py`).
- Upload path: the full source-console emulator (`dt_source.py`) — discovery responder,
  command channel (0x91 power flow, 0x92 echo, 0xA1, 0x93, 0x94, 0xB0-B3), data channel
  (0xA0 busy dance, 0xB2 metadata + save chunks, 0xB4/0xB5 registry reads).
- One-time pairing listener (`dt_pair.py`): captures the console's 0x91 approval prefix.
- The library and Upload share a private import library. Choose individual files within a
  folder or ZIP, export them, or replace one member in a new version of the import.
  Downloaded slots support local replacement, whole-game backups, and recovery.
- **Get users from PS5** on Upload reads the console directory before any game download.
  Account input in Discover and Upload accepts unsigned decimal, 16 hex digits, or Base64
  of eight little-endian bytes. Use `0x` for all-numeric hex. A PSN match is scoped to the
  selected PS5. The eight-digit local ID comes from its user table. Ambiguous matches
  require a selection. A verified local ID can be entered manually under advanced options
  when the phone has no console profiles.
- **Check selected files** verifies paths, sizes and hashes and reports detected formats.
  This works with imports even before reading a console. File checks and snapshot checks
  run offline without root or a GarlicSaves key. Tapping either transfer action with
  incomplete information explains what to fix and links to the first missing field.
- Upload checks the selected PS5 images against a complete downloaded game or creates a
  separate new entry after explicit confirmation. The offline check validates files, both
  manifests, and the SQLite snapshot without contacting a console. The foreground service
  uses the exact snapshot reviewed at transfer confirmation. For new downloads the private
  per-entry manifest stores the console game size and modification time when available.
  A changed catalog record requires a fresh download. Older manifests lack that check.
  Offline validation cannot detect progress made since the last console browse.
- Optional GarlicSaves HTTPS jobs support individual and batched decryption and same-account
  encryption. Sign in to a service authorized to process your saves. Review the endpoint and
  all files before sending. A selected workspace includes its metadata and account ID.
  Verified results appear as separate imports. Local file operations and offline snapshot
  checks do not submit jobs.
- The in-app file browser accepts direct paths. Shared storage access and root reading are
  opt-in. A rooted device and explicit authorization are usually required to browse `/data/`.
  Exports only create new files with ordinary app permissions.

Not ported: the read-only FTP front-end (`dt_ftp_server.py`) and the on-console oracle
payload deployer (the ELF binary in `poc/ncdt_oracle/` is used as-is by the desktop app;
on Android you point at an already-running oracle).

## Requirements

- JDK 17 or newer.
- Android SDK with platform `android-35` and build-tools 34 (set `sdk.dir` in
  `local.properties` or `ANDROID_HOME`).
- A PS5 and the phone on the same local network.
- A PPR oracle: HTOS volunteer worker key, or a jailbroken console running the oracle.
- For experimental high-port transfers, connect both devices to the same private IPv4 subnet.

## Build and test

```bash
cd android
./gradlew :core:test                       # JVM protocol tests (loopback emulation)
./gradlew :app:testDebugUnitTest           # import, selection and upload state tests
./gradlew :app:assembleDebug               # app-debug.apk
./gradlew :app:connectedDebugAndroidTest   # on-device loopback transfer test (needs a device/emulator)
```

Install and run on a connected device or emulator:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Transfer modes

Downloads connect to the PS5 on UDP 1006 and TCP 1004/1005. Use your PSN account ID,
a saved pairing, or the owner of a previously downloaded catalog. Pairing is optional.
Console connections prefer Wi-Fi or Ethernet. Online authorization uses the normal
Android network. The oracle requirements and save validation checks are unchanged.

Choose a mode in Settings and save it before starting a pairing or upload.

| Mode | Phone ports | Root access |
| --- | --- | --- |
| Auto (default) | Standard ports when available, otherwise experimental high ports | Never requested for transfers |
| Rootless (experimental) | TCP 11004/11005 and UDP 11006 | Never requested for transfers |
| Root compatibility | TCP 1004/1005 and UDP 1006 | Requested only when needed |

1. Leave the PS5 on its home screen and search for it, or enter its LAN IPv4 address.
2. For an upload, select the profile and saves. Check the backup and snapshot offline.
   Verify the destination IP and host ID before confirming. The app checks the current
   console again before hosting the approved snapshot in a foreground service.
3. On the PS5, open **Settings → System → System Software → Data Transfer**.
   Select **GarlicTransfer** for upload or **GarlicTransfer Pairing** for pairing.
   A pairing attempt does not start a save transfer.

High-port mode uses the [xcsave Android discovery approach](https://github.com/XingChenwa/xcsave/blob/f3263bbfb22f615bd2e6c6d148aeb2e88daf7ca9/docs/ANDROID-HIGH-PORTS.zh-CN.md).
The phone sends rate-limited discovery announcements to the selected PS5's dynamic
search ports on the local network. A direct search lets the phone address that port
alone. Announcements stop on connection, cancellation or after five minutes. This
limit does not interrupt an active transfer. For hardware 3, high-port IPv6 data
requires a known console IPv6 address. Otherwise the phone offers IPv4.

**Compatibility is experimental.** Loopback tests cannot establish whether a console
firmware accepts the advertised command port and adjacent data port. The network check
in Settings tests local binds only. If the phone is missing from the PS5 list, check
client isolation, the console IP and the session log. A rooted phone can use Root
compatibility. It temporarily lowers the unprivileged port threshold to 1004 or
installs forwarding rules and restores the previous state after the operation.
The optional root file browser is independent of the transfer mode.

## Layout

```text
android/
  core/    protocol library (no Android dependencies)
  app/     Compose application
```

App storage: `files/profiles/<console-host-id>/{metadata.db, manifest.json, <entryId>/…}`,
mirroring the desktop `dt_downloads` layout, so profiles can be copied between devices.
Private imports live in `no_backup/save-imports/<batch-id>/`. Export them before clearing
app data or uninstalling. Temporary ZIP expansions are discarded after review.
