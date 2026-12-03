<div align="center">

  <p>
    <a href="README.md">English</a> &nbsp;&bull;&nbsp; <b>繁體中文</b> &nbsp;&bull;&nbsp; <a href="README.ru.md">Русский</a>
  </p>

  <br/>

  <img src="docs/assets/logo.png" alt="Antigravity" width="88" height="88" style="border-radius: 20px;" />

  # Antigravity Android 繁體中文版

**在 Android 與 ARM64 上原生執行的自主 AI 開發環境，介面預設為繁體中文，並可把 Google 雲端硬碟當作工作區。**

  [![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
  [![Arch](https://img.shields.io/badge/ARM64-v8.0--A%2B-blue?style=flat-square)](https://arm.com)
  [![Release](https://img.shields.io/badge/Version-2.4.1-blueviolet?style=flat-square)](https://github.com/werdio325-png/antigravity-android/releases)
  [![License](https://img.shields.io/badge/License-Apache_2.0-orange?style=flat-square)](LICENSE)

</div>

---

這個儲存庫是 [werdio325-png/antigravity-android](https://github.com/werdio325-png/antigravity-android) 的分支，授權為 [Apache 2.0](LICENSE)。上游版本是 Google Antigravity Standalone for Android v2.4.1：以 Android Bionic 使用者空間直接執行核心，介面放在 WebView 的 `web/`，沒有 PRoot 或虛擬機。

此版本做了三件與上游不同的事：

- 介面預設 **繁體中文**。可以在雲端硬碟面板改回英文，選擇會記在這台裝置上。
- 可以用 Google 帳戶連結 **Google 雲端硬碟**，瀏覽、開啟、儲存並同步工作區。本機資料夾仍然可用。
- 應用程式 ID 是 `com.agy.zhtw`，連接埠是 `45177`，可以和原來的 `com.agy` 同時安裝。

這是個人工作區同步，不是公開檔案空間。設定步驟見 [Google 雲端硬碟設定](docs/GOOGLE_DRIVE_SETUP.md)。儲存庫裡沒有用戶端密鑰、API 金鑰或登入權杖。

---

### 這版保留的上游能力

* **自主代理：** 規劃工作、修改專案裡的多個檔案、執行殼層工具，並在裝置上修正建置錯誤。
* **Shizuku：** 不需 root，就能以 `uid=2000` 做安裝套件與系統診斷。
* **內建 `pkg`：** 從套件庫安裝 `git`、`python`、`node`、`clang` 等開發工具。
* **手機與桌面版面：** 預設適合觸控，外觀設定可以改成桌面模式。
* **原本的本機資料夾：** 系統的「所有檔案存取權」與資料夾選擇器仍然使用。雲端硬碟工作區放在應用程式私有目錄，不需要額外的檔案權限。

一般建置維持上游原本的帳戶資格檢查。上游那個選用的檢查旗標沒有改成預設，也沒有在這個版本另外擴充。

---

### 開始使用

1. 依 [雲端硬碟設定](docs/GOOGLE_DRIVE_SETUP.md) 建立你自己的 Google Cloud OAuth 桌面用戶端，並在建置時注入用戶端 ID。
2. 建置並安裝 APK（見下方）。此版本不附已簽章的釋出 APK，簽章金鑰也不在儲存庫裡。
3. 開啟應用程式。介面為繁體中文。
4. 點 **Google 雲端硬碟** 連結帳戶，建立新工作區或選一個既有資料夾。代理會讀寫同步下來的本機複本；按 **立即同步** 或等待自動同步，變更會回到雲端硬碟。
5. 若只要本機專案，在同一個面板選 **開啟本機資料夾**。

開發工具仍用終端機或代理安裝：

```bash
pkg update && pkg install git python nodejs
```

---

### 建置與測試

```bash
# 用戶端 ID 放在不會被提交的檔案
printf 'DRIVE_OAUTH_CLIENT_ID=%s\n' '你的用戶端ID.apps.googleusercontent.com' > config/local.env

# 標準版本（dist/antigravity.apk，com.agy.zhtw，連接埠 45177）
bash build.sh

# 偵錯版（com.agy.zhtw.dev，連接埠 45178）
bash build.sh --dev

# 測試
bash test_all_modules.sh
bash web/tests/selftest.sh
```

`config/local.env` 已在 `.gitignore`。沒有用戶端 ID 也可以建置，雲端硬碟按鈕會說明尚未設定，本機工作區與代理流程不受影響。

---

### 目錄

```text
antigravity/
├── config/             # 應用程式常數。Drive 用戶端 ID 只放 local.env
├── app/                # Android 主程式，含 com.agy.drive
├── web/                # 介面。繁中翻譯與雲端硬碟面板在 web/src/patches/
├── docs/GOOGLE_DRIVE_SETUP.md
├── modules/            # 核心、修補、I/O、環境、打包、執行
├── env/                # Bionic 使用者空間與 pkg
└── build.sh
```

`app/`、`web/`、`modules/*`、`env/` 各自的 `README.md` 有實作細節。

---

<div align="center">
  <sub>以 <a href="LICENSE">Apache 2.0</a> 授權。上游為 <a href="https://github.com/werdio325-png/antigravity-android">werdio325-png/antigravity-android</a>。</sub>
</div>
