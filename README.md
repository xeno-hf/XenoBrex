# XenoBrex

繁體中文 | [English](README.en.md)

aRacer RC X 系列 ECU 的調校工具，有桌面版（Windows／macOS／Linux）和 iPad 版：開調校檔、看表、改表、比較，也能用 Wi-Fi 連上 ECU 即時調校。

**非官方**第三方工具，與 aRacer 無關。改調校密碼、還原原廠調校、QB 整顆燒錄（實驗功能，預設關閉）都要自己按、自己確認才會做。

![油圖準星跟著即時資料移動](docs/screenshots/map-crosshair-zh.png)

<sub>手機 ReX 連著車、把即時資料傳到電腦，油圖上的準星跟著引擎目前所在的格子走。</sub>

## 功能

- 開啟、編輯、比較、另存調校檔（AMX／ASX／AMX2…）：加減乘除、設值、LINEAR、SMOOTH、復原；可改原始值
- 連上 ECU：先整份讀回，讀完整、備份存好才開放調校寫入（否則開著檔案時顯示「ECU 唯讀」和原因、只能中斷連線，沒開檔直接連線時中斷連線；讀到一半斷線就是連線失敗）；改表停手約 1.2 秒寫入並讀回確認；全讀／全寫；把整份調校寫回 ECU；用這次連線驗證過的完整備份還原
- 不開調校檔直接連 ECU：照 ECU 的型號與版本產生一份新調校檔（用匯入的 XTune 版型，不需要網路）
- 還原原廠調校：向 aRacer 官方伺服器取這台車、這個版本的原廠調校，整份寫進 ECU 並讀回驗證，不動韌體；ECU 拒絕寫入的表保留現值
- 改調校密碼
- QB 整顆燒錄（實驗功能，要先在設定裡打開）：把 aRacer 官方的韌體、IO 設定與原廠調校燒進 ECU
- 油圖上顯示引擎目前的位置（ECU 或手機 ReX 的即時資料）
- 功能專頁：怠速、TPS 學習、快排、eBoost、回火、自動暖車、自動調校等（依 ECU 型號）
- 用命令列 `xbrex convert` 轉換到其他版本或車種：先從 aRacer 官方伺服器下載目標的原廠檔當基準，列出需要確認的表
- 當手機 [ReX](https://github.com/xeno-hf/ReX) 的同步伺服器：配對碼配對、加密連線；給 ReX 調校包、收錄製檔
- `.xbx` 專案包（調校檔＋備註＋修改紀錄＋ECU 備份）、`.xbl` 騎乘紀錄（命令列 `xbrex ride` 檢視與匯出）
- 命令列工具 `xbrex`（英文），和桌面版裝在一起：轉換版本／車種、檢查與匯出 `.xbl`、連線讀回與備份
- iPad 版：開檔、編輯、連 ECU 與上面寫進 ECU 的功能都有；沒有命令列工具和手機同步伺服器，定義檔只能從 XTune 安裝檔匯入（金鑰也可以在設定裡貼上），連線備份放在「檔案」App 的 XenoBrex 資料夾
- 介面：English、繁體中文、简体中文、日本語

| 油圖與準星（English） | 功能專頁 |
|---|---|
| ![油圖準星（英文介面）](docs/screenshots/map-crosshair.png) | ![怠速功能專頁](docs/screenshots/function-page.png) |

## 安裝

到 [Releases](https://github.com/xeno-hf/XenoBrex/releases/latest) 下載安裝檔：Windows `.msi`、macOS（Apple Silicon）`.dmg`、Linux `.tar.gz`（解開後執行 `install.sh`）或 `.AppImage`（Linux x86-64；單一檔案，加上執行權限就能直接開，不用安裝；無法用 FUSE 掛載的環境加 `--appimage-extract-and-run` 執行）。

或從原始碼安裝（Linux；需要 JDK 21）：

```sh
git clone https://github.com/xeno-hf/XenoBrex.git
cd XenoBrex
./install.sh
```

安裝檔沒有簽章，Windows 和 macOS 第一次開啟要手動放行。

iPad 版（iPadOS 15 以上）：下載 `XenoBrex-<版本>-ipad-unsigned.ipa`，用 AltStore、Sideloadly 等工具以自己的 Apple ID 簽署安裝；IPA 不能直接點開安裝。也可以在 Mac 上從原始碼建：`./xb-ios/app/build.sh device`。

## 使用教學

[第一次使用](docs/guides/getting-started.md)、[連線 ECU 即時調校](docs/guides/live-tuning.md)、[常見問題](docs/guides/faq.md)。問題與想法歡迎到 [Discussions](https://github.com/xeno-hf/XenoBrex/discussions)。

## 定義檔與金鑰

XenoBrex 不附 aRacer 的校正定義檔（ControlFile）和金鑰，要用自己的：

- 從自己的 XTune（Android 版）安裝檔（`.xapk`／`.apks`）匯入：程式只讀檔案，不執行裡面的程式。
- 或自己選定義檔資料夾（桌面版）、貼上金鑰。

程式另外內建一份監控通道表（通道名稱、編號、換算、單位與預設頻道），只供即時顯示、記錄與重播使用，不能當校正定義檔開檔；詳見 [NOTICE.md](NOTICE.md)。

`sample/` 有一組人工編的示範檔（不是任何 ECU 的資料），可以先拿來試：

```sh
XB_DEFINITIONS=sample/definitions ./gradlew :xb-app:run --args="sample/Demo.amx"
```

## 安全

- 連上 ECU 會先整份讀回，讀完整、備份存好並核對過才開放調校寫入（改表、全寫、存進 ECU、備份還原、原廠調校）；調校檔的版本或型號跟 ECU 不同就不寫；ECU 拒絕的表不再送進 ECU（改了只留在檔案裡）；可以用這次連線驗證過的完整備份寫回。
- 改表會直接改變引擎的行為。請在安全的地方、停車狀態下調校，改過的設定自己負責。
- **所有會寫進 ECU 的功能（即時調校、整份寫回、備份還原、還原原廠調校、改調校密碼、QB 燒錄）都未經實車實測，風險自負**；第一次使用前請先確認備份與還原流程。
- QB 燒錄會抹除 ECU 再寫入官方韌體與原廠調校，調校密碼預期會回到出廠的 888888（程式不會另外確認）；中斷或失敗的話，ECU 可能要再燒一次才能開機。
- iPad 版沒有在實機 iPad 上執行過，也沒有接過 ECU。

## 建置

需要 JDK 21。

```sh
./gradlew build                # 建置並跑測試
./gradlew :xb-app:run          # 執行
./gradlew :xb-app:packageMsi   # 打包；macOS 用 packageDmg，Linux 用 packageTarGz
```

## 模組

| 模組 | 內容 |
|---|---|
| `xb-tune` | 調校檔核心：讀檔、換算、編輯、存檔、比較、轉換 |
| `xb-container` | 檔案層：加解密、定義檔、開檔與存檔、專案包、官方原廠檔 |
| `xb-link` | 連 ECU：登入、讀寫、整份讀回與比對、即時調校 |
| `xb-sync` | 跟 ReX 同步 |
| `xb-calui` | 功能專頁（ReX 也用同一份） |
| `xb-cli` | 命令列工具 `xbrex` |
| `xb-app` | 桌面版與 iPad 版（Compose Multiplatform）；iPad 的進入點在 `xb-ios` |
| `rx-protocol`、`rx-defs`、`rx-session` | 與 ReX 共用的協定、即時通道與同步 |

## 授權

GPL-3.0，見 [LICENSE](LICENSE)。字型 Oxanium 採 SIL Open Font License。商標聲明見 [NOTICE.md](NOTICE.md)。
