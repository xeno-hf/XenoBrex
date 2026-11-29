# XenoBrex

[繁體中文](README.md) | English

A tuning tool for aRacer RC X series ECUs, for the desktop (Windows / macOS / Linux) and the iPad: open tune files, view, edit and compare tables, and tune live over the ECU's Wi-Fi.

**Unofficial** third-party tool, not affiliated with aRacer. Changing the tuning password, restoring the stock tune and the QB full flash (experimental, off by default) happen only when you start and confirm them yourself.

![Map crosshair following live data](docs/screenshots/map-crosshair.png)

<sub>ReX on a phone, connected to the bike, sends live data to the computer; the crosshair follows the cell the engine is running in.</sub>

## Features

- Open, edit, compare and save tune files (AMX / ASX / AMX2…): add, subtract, multiply, divide, set, LINEAR, SMOOTH, undo; raw values can be edited directly
- Connect to the ECU: the whole calibration is read back first, and tuning writes open only after a complete read-back has been backed up (otherwise, with a file open, an "ECU read-only" dialog shows the reason and only offers Disconnect, and a connection made without a file is closed; a connection that drops during the read-back simply fails); edits are written about 1.2 s after you stop and read back to confirm; read/write whole tables; write the whole tune to the ECU; restore from the complete backup verified on this connection
- Connect to the ECU without opening a tune file: a new tune file is made for the ECU's model and version (from the XTune template you imported; no network needed)
- Restore the stock tune: gets the stock tune for this vehicle and version from aRacer's official server, writes the whole calibration to the ECU and reads it back to verify; the firmware is not touched, and tables the ECU refuses keep their current values
- Change the tuning password
- QB full flash (experimental; switch it on in Settings first): flashes aRacer's official firmware, IO configuration and stock tune into the ECU
- The map shows where the engine is running (live data from the ECU or from ReX on a phone)
- Function pages: idle, TPS learning, quick shifter, eBoost, backfire, auto warm-up, auto tune and more (depending on ECU model)
- Convert to another version or vehicle with the `xbrex convert` command: the target's stock file is downloaded from aRacer's official server as the baseline, and tables that need your decision are listed
- Sync server for [ReX](https://github.com/xeno-hf/ReX) on a phone: pairing code, encrypted connection; gives ReX tuning packs and receives recordings
- `.xbx` project files (tune + notes + change log + ECU backups) and `.xbl` ride recordings (inspect and export with `xbrex ride`)
- Command-line tool `xbrex` (English), installed together with the desktop app: version/vehicle conversion, `.xbl` inspection and export, ECU read-back and backups
- iPad version: opening and editing files, connecting to the ECU and the ECU-writing functions above are all there; no command-line tool and no phone sync server; definitions can only be imported from an XTune package (keys can also be pasted in Settings), and connection backups go to the XenoBrex folder in the Files app
- English, Traditional Chinese, Simplified Chinese, Japanese

| Traditional Chinese | Function page |
|---|---|
| ![Map crosshair, Traditional Chinese](docs/screenshots/map-crosshair-zh.png) | ![Idle function page](docs/screenshots/function-page.png) |

## Install

Download an installer from [Releases](https://github.com/xeno-hf/XenoBrex/releases/latest): Windows `.msi`, macOS (Apple Silicon) `.dmg`, Linux `.tar.gz` (unpack and run `install.sh`) or `.AppImage` (Linux x86-64; a single file: make it executable and run it, no install needed; where FUSE mounting is not available, run it with `--appimage-extract-and-run`).

iPad (iPadOS 15 or later): download `XenoBrex-<version>-ipad-unsigned.ipa` and sign and install it with your own Apple ID using a tool such as AltStore or Sideloadly; the IPA cannot be installed by opening it directly. You can also build it from source on a Mac: `./xb-ios/app/build.sh device`.

Or install from source (Linux; needs JDK 21):

```sh
git clone https://github.com/xeno-hf/XenoBrex.git
cd XenoBrex
./install.sh
```

The installers are not signed; Windows and macOS will ask you to allow them on first launch.

## Guides

[Getting started](docs/guides/getting-started.en.md), [Connect to the ECU and tune live](docs/guides/live-tuning.en.md), [FAQ](docs/guides/faq.en.md). Questions and ideas are welcome in [Discussions](https://github.com/xeno-hf/XenoBrex/discussions).

## Definition files and keys

XenoBrex ships no aRacer calibration definition files (ControlFile) or keys; use your own:

- Import them from your own XTune (Android) package (`.xapk` / `.apks`). The files are only read; nothing in the package is run.
- Or choose a definition folder (desktop) and paste the keys yourself.

The app does embed a monitoring-channel table (channel names, IDs, scaling, units and default channels) for live display, recording and playback only. It is not a calibration definition file and cannot be opened as one; see [NOTICE.md](NOTICE.md).

`sample/` has a hand-made demo set (not data from any ECU) to try the app:

```sh
XB_DEFINITIONS=sample/definitions ./gradlew :xb-app:run --args="sample/Demo.amx"
```

## Safety

- Connecting reads the whole calibration back first; tuning writes (table edits, whole-table writes, Write to ECU, backup restore, factory tune) open only after a complete read-back has been backed up and the backup checked. Nothing is written if the tune version or model differs from the ECU; tables the ECU refuses are no longer sent to it (edits to them stay in the file only); you can write back the complete backup verified on this connection.
- Changing tables changes how the engine runs. Tune somewhere safe with the vehicle stopped; you are responsible for your settings.
- **Everything that writes to the ECU (live tuning, whole-calibration write, backup restore, stock tune restore, tuning password change, QB flash) has not been tested on a real vehicle; use it at your own risk.** Before first use, confirm your backup and restore flow.
- The QB flash erases the ECU and then writes the official firmware and stock tune; the tuning password is expected to go back to the factory 888888 (the app does not check this). If it is interrupted or fails, the ECU may need to be flashed again before it will boot.
- The iPad version has not been run on a physical iPad and has never been connected to an ECU.

## Build

Requires JDK 21.

```sh
./gradlew build                # build and run tests
./gradlew :xb-app:run          # run
./gradlew :xb-app:packageMsi   # package; packageDmg on macOS, packageTarGz on Linux
```

## Modules

| Module | Contents |
|---|---|
| `xb-tune` | Tune core: reading, conversion, editing, saving, comparing, converting |
| `xb-container` | File layer: encryption, definitions, open/save, project files, official stock files |
| `xb-link` | ECU link: login, reads and writes, whole read-back and compare, live tuning |
| `xb-sync` | Sync with ReX |
| `xb-calui` | Function pages (shared with ReX) |
| `xb-cli` | Command-line tool `xbrex` |
| `xb-app` | Desktop and iPad app (Compose Multiplatform); the iPad entry point is in `xb-ios` |
| `rx-protocol`, `rx-defs`, `rx-session` | Protocol, live channels and sync shared with ReX |

## License

GPL-3.0; see [LICENSE](LICENSE). The Oxanium font is under the SIL Open Font License. See [NOTICE.md](NOTICE.md) for trademark notices.
