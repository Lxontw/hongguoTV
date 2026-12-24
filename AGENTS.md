# hongguoTV 專案代理規範

## 更新說明（Release Notes）撰寫規範

凡是在本專案建立或更新版本說明（包含 `docs/RELEASE_*.md`、GitHub Release 公告與 OTA `update.json` 提示文字），必須嚴格遵守以下準則：

1. **語言與排版**：強制使用**繁體中文**（台灣用語），並分點、分段完整編排。
2. **語氣與對象**：採用**自然、口語化且得體**的說明方式（面向一般電視觀眾與家人），著重於說明「解決了什麼播放或操作問題」、「帶來什麼觀影體驗提升」。
3. **禁止生硬術語與過度直白**：
   - **禁止**在更新說明中堆砌底層技術名詞（如 `bytevc2`、`force_fids`、`X-Argus`、`GET/POST`、API 端點路徑、加解密演算法或變數名稱）。
   - **避免**像工程日誌般過於簡略或生硬直白，應轉化為使用者好理解的日常描述。

## 參考源優先順序

日後查詢外部更新、比對介面或借鏡修復策略時，一律依下列順序優先參考：

1. **第一優先：`jackotom/hongguo-drama`（紅果短劇桌面版／macOS 版）**
   - `https://github.com/jackotom/hongguo-drama`
   - 使用者日常使用其 macOS 版，評價更新品質佳；優先關注其匿名裝置註冊、搜尋回退冷卻、海外短劇（ReelShort / DramaBox）與雲端同步修復。
2. **第二優先：`pan8664716/HGTV`（Android / TV 端）**
   - `https://github.com/pan8664716/HGTV`
   - 僅參考其 Release 思路與 TV 體驗優化（留意其倉庫含友盟 APM，不直接引入封閉元件）。
3. **第三優先：`N3urda/hongguoTV`（Git `upstream`）**
   - `https://github.com/N3urda/hongguoTV`
   - 參考 Android TV 底層相容性、解碼器與網路出口（如僅 IPv4）修復。

