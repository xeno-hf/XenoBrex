# Getting started with XenoBrex

[繁體中文](getting-started.md)

This guide takes you from installing XenoBrex to opening your first tune file. You don't need the bike for any of it.

## 1. Install

Download the installer for your system from [Releases](https://github.com/xeno-hf/XenoBrex/releases/latest):

| System | File | First launch |
|---|---|---|
| Windows | `.msi` | The installer is not signed. When "Windows protected your PC" appears, click "More info" → "Run anyway" |
| macOS (Apple Silicon) | `.dmg` | If it is blocked the first time, go to System Settings → Privacy & Security and click "Open Anyway" |
| Linux | `.tar.gz` | Unpack it and run `install.sh` |
| Linux (x86-64) | `.AppImage` | Make it executable and run it, no install needed; the command-line tool is `./XenoBrex-<version>-linux-x64.AppImage xbrex help`; where FUSE mounting is not available, add `--appimage-extract-and-run` |
| iPad (iPadOS 15 or later) | `-ipad-unsigned.ipa` | Not signed and cannot be installed by opening it: sign and install it with your own Apple ID using a tool such as AltStore or Sideloadly |

## 2. Import the definitions and keys

XenoBrex does not include aRacer's definition files or keys, so the first launch shows this screen:

![First launch](images/xb-setup-en.png)

The easiest way is to import them from the **XTune (Android) installer**:

1. Download the XTune `.xapk` on your computer, for example [aRacer X Tune on APKPure](https://apkpure.com/aracer-x-tune/com.aracer.skycal/download) (click "Download XAPK", about 80 MB; you don't need to install it).
   - Or export `.apks` from the XTune installed on your own phone with a tool such as SAI (Split APKs Installer).
   - `base.apk` alone is not enough; use the complete `.xapk` / `.apks`.
2. Click "Import from XTune package…" and choose that file.
3. The definitions and keys are set up automatically. XenoBrex only reads the file and never runs anything in it. Don't open a second XenoBrex or run `xbrex` while importing.

One XTune installer contains the definitions for every model (Mini X, Super X, Mini XX, Super XX…), so you only need to import it once.

On the desktop, if you already have a definitions folder, you can click "Choose definitions folder…" instead, then paste your own keys in Settings → Manage keys…. On the iPad, definitions can only be imported from an XTune package; keys can still be pasted in Settings → Manage keys….

## 3. Open a tune file

Click "Open" in the toolbar and choose your tune file:

| ECU | Extension |
|---|---|
| Mini X | `.amx` |
| Super X | `.asx` |
| Mini XX | `.amx2` |
| Super XX | `.asx2` |

![Main window](images/xb-main-en.png)

<sub>The screenshots use the demo file `sample/Demo.amx` from this repository, not data from any ECU.</sub>

- **Left**: the table list. "Features" groups tables by purpose, "All tables" lists everything by the definition's groups. Search by table name or number at the top.
- **Right**: the table. Click a cell to select it, or drag to select an area, then use the tools above:
  - "Value" with + − × ÷ =: add, subtract, multiply, divide, or set to the value
  - "Step" with +step / −step: change by one step each press
  - LINEAR: select 3 or more cells in one row or column; keeps both ends and fills evenly in between
  - SMOOTH: select 3 or more cells to smooth them
  - "Revert table" goes back to the file's contents; "Undo" in the toolbar steps back one edit at a time
- Click "Save" when you are done. The first time you overwrite the original, a `.bak` copy is kept. "Save as" writes to another file.

## 4. Show advanced tables

XTune only shows some of the tables. Turn on Settings → Tables → "Show advanced tables" to also list the tables the official app only shows at advanced levels:

![Settings](images/xb-settings-en.png)

For example, on the Mini X the base ignition map `SA Base` and the VM base fuel map `D3Cyl1_VM` are always listed, while the RPM axes used by the fuel and ignition maps (such as `D2_Scale_RPM20C`, 800 rpm per cell) are advanced tables and only appear with this option on.

Please note:
- This option only lists **tables the definition already has for your model**. XenoBrex does not unlock paid functions or tables that aRacer has not enabled for your model.
- An axis is shared by several tables. Changing it changes every table that uses it, so think it through and back up first.

## 5. See the AFR in each cell of a ride

"AFR…" in the toolbar (or "Ride log AFR…" in the middle of the window when no file is open) opens a ride log and averages the measured AFR of the whole ride into each cell of the fuel map. You don't have to hold the throttle still.

- **A wideband O2 sensor is needed**: it uses `AFR_WBO2` from the log. If the sensor is missing or not warmed up, or the channel was not recorded, it says there is no usable measured AFR. Target AFR and the narrowband sensor are not used in its place.
- **Files it opens**: XTune's `.loga` (also the `.zip` XTune shares) and `.xbl` packed by ReX.
- **Cells**: "RPM × TPS" or "RPM × intake pressure". With a tune open, the axes come from that file's own fuel tables, and you can choose which table to match. Without one, built-in axes are used; the screen says so, and the cells may not match your table.
- **Pressure unit**: if XTune logged intake pressure in psi, it is converted to kPa and the screen says so. The file does not state the unit, so it is judged from the range of values.
- **Limits**: for example lower 12 and upper 13. Cells above the upper limit are marked ▲, cells below the lower limit ▼, and they are listed beside the grid.
- **Click a cell** for its average, target, difference, time and number of samples. Cells with too little time only show "·" and no average; "Shortest time in a cell" can be 0.3, 1 or 3 s.
- **Data left out**: engine not running, fuel cut, coasting with the throttle closed, the throttle changing quickly, and no valid wideband reading. The time left out for each is shown. If the throttle or fuel cut was not recorded, that data cannot be left out, and the screen says so.

An O2 sensor reacts a little later than the engine, so cells you pass through quickly are less accurate. The longer the time in a cell, the more you can rely on it.

This only shows measured data. It does not change the tune file and writes nothing to the ECU.

On the command line: `xbrex ride afr <log> --low 12 --high 13`; add `--tune <tune>` to use that file's axes.

## Next

- [Connect to the ECU and tune live](live-tuning.en.md)
- [FAQ](faq.en.md)
