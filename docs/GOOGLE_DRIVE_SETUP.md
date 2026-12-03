# 設定 Google 雲端硬碟工作區

這份說明給「繁體中文 + Google 雲端硬碟」版本使用。應用程式以 **OAuth 2.0 安裝式應用程式（Desktop）+ PKCE** 登入，**沒有用戶端密鑰（client secret）**。權杖只存在手機的應用程式私有目錄，不會寫進 git，也不會傳給網頁介面。

預設範圍是 `https://www.googleapis.com/auth/drive`，因此可以瀏覽、開啟並同步你自己的資料夾。這是個人工作區同步，不是公開檔案空間。

Google Cloud 主控台的按鈕名稱以下用英文標出，因為主控台介面經常是英文。

## 1. 建立或選擇 Google Cloud 專案

1. 開啟 [Google Cloud Console](https://console.cloud.google.com/)。
2. 在頂端專案選擇器建立一個專案，或選取你已經在用的專案。
3. 確認計費帳戶不是必須項目：雲端硬碟 API 的 OAuth 登入本身不需要啟用計費。

## 2. 啟用 Google Drive API

1. 開啟 [API 程式庫](https://console.cloud.google.com/apis/library)。
2. 搜尋 **Google Drive API**。
3. 按 **Enable**。

只啟用 Drive API。不要另外建立 API key，這個版本不使用 API key。

## 3. 設定 OAuth 同意畫面

1. 開啟 **APIs & Services → OAuth consent screen**。
2. User type 選 **External**（個人 Gmail 用這個）。
3. 填應用程式名稱，例如 `Antigravity 繁中版`。
4. 填上你的支援電子郵件與開發者聯絡信箱。
5. 在 Scopes 加入：
   - `https://www.googleapis.com/auth/drive`
6. 在 Test users 加入你會用來登入的 Google 帳戶。

`drive` 是受限制範圍。應用程式維持在 **Testing** 時，只有測試使用者（最多 100 人）可以登入，而且不需要通過 Google 的應用程式審查。個人使用請保持 Testing，並把自己的帳戶加進測試使用者。不要為了略過審查而去發布應用程式。

若同意畫面沒有列出 `drive`，授權時 Google 會拒絕核發重新整理權杖，應用程式會顯示「無法換取 Google 授權」。

## 4. 建立桌面應用程式用戶端 ID

1. 開啟 **APIs & Services → Credentials**。
2. **Create credentials → OAuth client ID**。
3. Application type 選 **Desktop app**。
4. 名稱可填 `Antigravity Android`。
5. 建立後複製 **Client ID**。它的形式類似：

   ```text
   123456789012-abcdefghijklmnopqrstuvwxyz012345.apps.googleusercontent.com
   ```

6. 主控台可能同時顯示 **Client secret**。不要複製它，不要放進專案，也不要傳給別人。此版本使用 PKCE，權杖交換不會送出密鑰。

Desktop 用戶端使用迴圈位址重新導向（`http://127.0.0.1:<隨機埠>`）。不需要事先登記這個網址，也不要改成自訂網域。

## 5. 在建置時注入用戶端 ID

在專案根目錄建立 `config/local.env`（這個檔案已列入 `.gitignore`）：

```bash
DRIVE_OAUTH_CLIENT_ID=你的用戶端ID.apps.googleusercontent.com
```

或者只在這次建置的環境變數提供，不必寫進檔案：

```bash
export AGY_DRIVE_CLIENT_ID='你的用戶端ID.apps.googleusercontent.com'
bash build.sh
```

環境變數的優先順序高於 `config/local.env`，兩者都高於 `config/app.env` 裡的空值。`config/app.env` 必須維持 `DRIVE_OAUTH_CLIENT_ID=` 空白。

建置完成後，用戶端 ID 會寫進 APK 的 `BuildConfig.DRIVE_CLIENT_ID`。用戶端 ID 不是密鑰，但仍然不要把真實的 ID 提交到 git，這樣這份公開分支才不會綁定你的 Cloud 專案。

## 6. 安裝後怎麼用

1. 安裝 `com.agy.zhtw`。它可以和上游的 `com.agy` 同時存在。
2. 開啟應用程式，點右上角 **Google 雲端硬碟**，或在介面裡執行原本的「開啟資料夾」。
3. 選擇 **連結 Google 雲端硬碟**。系統瀏覽器會打開 Google 同意畫面。完成後瀏覽器會顯示「登入完成」，回到應用程式即可。
4. **新增雲端硬碟工作區** 會在你的雲端硬碟裡建立 `Antigravity/<名稱>` 資料夾，並把它同步到應用程式私有目錄。
5. **瀏覽雲端硬碟** 可以進入「我的雲端硬碟」的既有資料夾，再按 **使用此資料夾**。代理與終端機看到的是本機鏡像路徑，讀寫完成後按 **立即同步**，或等待約 90 秒的自動同步。
6. **開啟本機資料夾** 會改走原本的系統資料夾選擇器，並停止把上一個雲端工作區當成同步目標。本機工作區不會被上傳。

同步規則：

- 只有一邊變更時，變更的那一邊勝出。
- 兩邊都改過時，本機檔案會上傳，雲端版本另外存成同資料夾裡的 `<檔名>.drive-conflict`。
- 單檔上限 8 MB。`.git`、`node_modules`、`.gradle`、`__pycache__` 不會同步。
- Google 文件、試算表、簡報不會被轉成一般檔案，同步時會略過。
- 一次最多處理 1500 個檔案。超過時這次不會刪除或上傳，避免不完整的清單清掉工作區。
- 刪除是移到雲端硬碟垃圾桶，不是永久刪除。

鏡像位於應用程式私有儲存空間的 `files/drive/workspaces/`。解除安裝或清除資料會刪掉手機上的複本，不會刪掉雲端硬碟上的檔案。

## 7. 若要縮小授權範圍

把範圍改成只限本應用程式建立或開啟的檔案：

```bash
# config/local.env
DRIVE_OAUTH_SCOPES=https://www.googleapis.com/auth/drive.file
```

`drive.file` 可以建立 `Antigravity/` 底下的新工作區，但**不能**瀏覽你原本就有的資料夾。需要瀏覽既有專案時，請維持預設的 `drive` 範圍。改範圍之後要重新登入。

## 8. 登入失敗時怎麼查

| 畫面上的訊息 | 常見原因 |
|---|---|
| 尚未設定 Google 雲端硬碟 | 建置時沒有注入用戶端 ID |
| 無法換取 Google 授權 | 用戶端不是 Desktop app、同意畫面沒有 `drive` 範圍，或帳戶不在測試使用者名單 |
| Google 授權未完成或已取消 | 在瀏覽器按了取消，或重新導向被攔截 |
| 登入逾時 | 五分鐘內沒有完成瀏覽器授權 |
| Google 拒絕存取 | Drive API 沒有啟用，或範圍與同意畫面不一致 |
| Google 授權已失效 | 你在 Google 帳戶裡撤銷了授權，請重新登入 |
| 找不到可用的瀏覽器 | 手機沒有可處理 https 的瀏覽器 |

授權與重新整理權杖保存在 `files/drive/tokens/account.json`，檔案權限是只有應用程式可讀。不要把這個檔案複製出來或貼到問題回報裡。

## 9. 這個版本不會做的事

- 不會把雲端硬碟變成公開下載站。
- 不會在儲存庫裡放簽章金鑰、用戶端密鑰或權杖。釋出簽章仍沿用上游的環境變數（`AGY_RELEASE_KEYSTORE` 等），偵錯建置才使用已存在的 `tools/debug.keystore`。
- 不會改動上游預設關閉的區域檢查旗標。一般建置維持原本的帳戶資格檢查。
