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
- **For Upload: root access on most devices** (see below).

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

## Upload and root (low port bindings)

Upload turns the phone into the transfer *source*: the console connects back to
**TCP 1004** and **TCP 1005**, and discovery listens on **UDP 1006**. These ports are below
1024, and Android's default `net.ipv4.ip_unprivileged_port_start` is 1024, so a normal app
cannot bind them.

After confirming the snapshot for transfer, the app checks port access. If permission
is needed, it offers these choices unless you already saved a preference.

- **Continue with root** — via libsu, the app runs
  `sysctl -w net.ipv4.ip_unprivileged_port_start=1004`, which opens exactly ports
  1004-1023 for unprivileged binding (and nothing below). The default is restored when the
  transfer stops. Works with Magisk/KernelSU; if root is denied, the transfer aborts.
- **Try without root** — some kernels (and some emulators) allow low ports directly; if the
  bind fails, the app reports it.
- **Cancel.**

The Upload engine runs in a foreground service while hosting a transfer.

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
