# LADM 外業調查（Android App）

國立金門大學 LADM 測量平台的外業調查程式，包成 Android App。

- 畫面與功能來自 `app/src/main/assets/index.html`（由平台專案 `build.py` 產生，請不要手改）。
- `MainActivity.java`：WebView 外殼；用藍牙 SPP 連 RTK 接收機讀 NMEA；匯出檔存到「下載/LADM外業調查」。

## 編譯 APK

**方法一：GitHub 自動編譯（電腦不用裝任何東西）**
1. 在 GitHub 建一個新的 repository。
2. 把這個資料夾裡的所有檔案上傳（包含 `.github` 資料夾）。
3. 到 repository 的 **Actions** 分頁，等「Build APK」跑完（約 3–6 分鐘）。
4. 點進那次執行，在 **Artifacts** 下載「LADM外業調查-apk」，解壓得到 `LADM外業調查.apk`。

**方法二：Android Studio**
用 Android Studio 開啟這個資料夾，選 Build → Build App Bundle(s) / APK(s) → Build APK(s)。

## 安裝
把 APK 複製到手簿，點開安裝（第一次需要允許「安裝不明來源的應用程式」）。
