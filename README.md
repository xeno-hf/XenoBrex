# XenoBrex

繁體中文 | [English](README.en.md)

aRacer RC X 系列 ECU 的調校工具，有桌面版（Windows／macOS／Linux）和 iPad 版：開調校檔、看表、改表、比較，也能用 Wi-Fi 連上 ECU 即時調校。

**非官方**第三方工具，與 aRacer 無關。連上 ECU 開放寫入後，改表停手約 1.2 秒就會寫進 ECU；整份寫入、還原、改密碼與 QB 燒錄要你自己按下並確認。

![油圖準星跟著即時資料移動](docs/screenshots/map-crosshair-zh.png)

<sub>手機 ReX 連著車、把即時資料傳到電腦，油圖上的準星跟著引擎目前所在的格子走。</sub>

## 功能

- 開啟、編輯、比較、另存調校檔（AMX／ASX／AMX2…）
- Wi-Fi 連 ECU 即時調校：先整份讀回並存好備份才開放寫入，油圖上顯示引擎目前位置
- 不開檔直接連 ECU，自動產生一份調校檔
- 還原原廠調校、改調校密碼、用備份還原
- QB 整顆燒錄（實驗功能，預設關閉）
- 怠速、TPS 學習、快排等功能專頁
- 命令列工具 `xbrex`（桌面版）：轉換版本／車種、連線讀回與備份、疑難排解
- 當手機 [ReX](https://github.com/xeno-hf/ReX) 的同步伺服器（桌面版）：給 ReX 調校包、收錄製檔
- 介面：English、繁體中文、简体中文、日本語

| 油圖與準星（English） | 功能專頁 |
|---|---|
| ![油圖準星（英文介面）](docs/screenshots/map-crosshair.png) | ![怠速功能專頁](docs/screenshots/function-page.png) |

## 下載

到 [Releases](https://github.com/xeno-hf/XenoBrex/releases/latest) 下載：

- **Windows**：`.msi`
- **macOS（Apple Silicon）**：`.dmg`
- **Linux**：`.AppImage`（x86-64，加上執行權限直接開），或 `.tar.gz`（解開後執行 `install.sh`）
- **iPad（iPadOS 15+）**：`-ipad-unsigned.ipa`，要用 Sideloadly、AltStore 等工具以自己的 Apple ID 簽署安裝

安裝檔沒有簽章，Windows 和 macOS 第一次開要手動允許。

XenoBrex 不附 aRacer 的定義檔與金鑰，第一次使用時匯入自己的 XTune（Android 版）安裝檔即可（只讀檔案，不執行裡面的程式）。程式內建的監控通道表只供即時顯示、記錄與重播，見 [NOTICE.md](NOTICE.md)。

**寫入 ECU 的功能都未經實車實測，風險自負。** iPad 版沒有在實機上執行過，也沒有接過 ECU。

## 使用教學

- [第一次使用](docs/guides/getting-started.md)
- [連線 ECU 即時調校](docs/guides/live-tuning.md)
- [寫入 ECU 的保護與限制](docs/safety.md)
- [常見問題](docs/guides/faq.md)
- 問題與想法：[Discussions](https://github.com/xeno-hf/XenoBrex/discussions)

## 建置

需要 JDK 21。

```sh
./gradlew build                # 建置並跑測試
./gradlew :xb-app:run          # 執行
./gradlew :xb-app:packageMsi   # 打包；macOS 用 packageDmg，Linux 用 packageTarGz
```

`sample/` 有一組人工編的示範檔（不是任何 ECU 的資料）：`XB_DEFINITIONS=sample/definitions ./gradlew :xb-app:run --args="sample/Demo.amx"`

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
