# XenoBrex

[繁體中文](README.md) | English

A tuning tool for aRacer RC X series ECUs, for the desktop (Windows / macOS / Linux) and the iPad: open tune files, view, edit and compare tables, and tune live over the ECU's Wi-Fi.

**Unofficial** third-party tool, not affiliated with aRacer. Once connected with writes enabled, a table edit is written to the ECU about 1.2 s after you stop; whole-tune writes, restores, the password change and the QB flash happen only when you press and confirm them yourself.

![Map crosshair following live data](docs/screenshots/map-crosshair.png)

<sub>ReX on a phone, connected to the bike, sends live data to the computer; the crosshair follows the cell the engine is running in.</sub>

## Features

- Open, edit, compare and save tune files (AMX / ASX / AMX2 …)
- Live tuning over the ECU's Wi-Fi: writes are enabled only after the whole calibration is read back and a backup saved; the map shows where the engine is running
- Connect without a tune file and get a new one made from the ECU
- Restore the stock tune, change the tuning password, restore from a backup
- QB full flash (experimental, off by default)
- Function pages for idle, TPS learning, quick shifter and more
- Command-line tool `xbrex` (desktop): convert versions / vehicles, read back and back up the ECU, troubleshooting
- Sync server for the phone app [ReX](https://github.com/xeno-hf/ReX) (desktop): sends ReX the tuning pack and receives recordings
- English, Traditional Chinese, Simplified Chinese, Japanese

| Map crosshair (Traditional Chinese) | Function page |
|---|---|
| ![Map crosshair, Traditional Chinese](docs/screenshots/map-crosshair-zh.png) | ![Idle function page](docs/screenshots/function-page.png) |

## Download

From [Releases](https://github.com/xeno-hf/XenoBrex/releases/latest):

- **Windows**: `.msi`
- **macOS (Apple Silicon)**: `.dmg`
- **Linux**: `.AppImage` (x86-64; make it executable and run it), or `.tar.gz` (unpack and run `install.sh`)
- **iPad (iPadOS 15+)**: `-ipad-unsigned.ipa`; sign and install it with your own Apple ID using Sideloadly, AltStore or similar

The installers are unsigned; allow the app by hand the first time on Windows and macOS.

XenoBrex ships no aRacer definition files or keys; on first use, import your own XTune (Android) package (the files are only read, nothing in it is run). The built-in monitoring-channel table is for live display, recording and playback only; see [NOTICE.md](NOTICE.md).

**Every function that writes to the ECU is untested on a real vehicle; use it at your own risk.** The iPad version has not run on a real iPad or been connected to an ECU.

## Guides

- [Getting started](docs/guides/getting-started.en.md)
- [Connect to the ECU and tune live](docs/guides/live-tuning.en.md)
- [Write protection and limits](docs/safety.en.md)
- [FAQ](docs/guides/faq.en.md)
- Questions and ideas: [Discussions](https://github.com/xeno-hf/XenoBrex/discussions)

## Build

Requires JDK 21.

```sh
./gradlew build                # build and run tests
./gradlew :xb-app:run          # run
./gradlew :xb-app:packageMsi   # package; packageDmg on macOS, packageTarGz on Linux
```

`sample/` has a hand-made demo set (not data from any ECU): `XB_DEFINITIONS=sample/definitions ./gradlew :xb-app:run --args="sample/Demo.amx"`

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
