# Logseq OG SE

> 本專案分叉自 [logseq/og](https://github.com/logseq/og)（Logseq 檔案版）。Logseq 本身的介紹與使用方式，請見[上游的 README](https://github.com/logseq/og/blob/master/README.md)。

Logseq OG 的個人客製化版本，沿用以 Markdown／Org 檔案儲存筆記的做法，只提供 Windows x64 桌面版。本文件說明它與上游的差異，不重複上游已有的內容。

主要差異：

- **[Git 版本控制](#git-版本控制模組)**：圖表綁定到既有的 git 儲藏庫，提交寫入獨立的 ref，不動到你的分支與工作目錄。
- **[MCP server](#mcp-工具)**：讓 AI client 讀取圖表、寫入日誌與新增頁面。
- **[頁面屬性](#頁面屬性)**：改存在 frontmatter，顯示在標題下方的面板，不再是頁面的第一個區塊。
- **[頁面預覽](#頁面預覽)**：出現更快，且不會被捲動誤觸。
- **[停用 Logseq Sync](#logseq-sync)**：官方同步與登入一律關閉。



## 功能變遷

相較於原版 [logseq-og](https://github.com/logseq/og)，logseq-og-se 專為**程式開發者的工作流**訂做功能，將版本存到 已初始化的 git 儲藏庫上的專用 ref，並以 mcp 提供可指定的內容給 agent。

### Git 版本控制模組

- 不再使用 dugite，依賴使用者電腦自己裝的 git CLI。
- 不再自動 `git init` 或搬移 `.git` 並新增指標檔。在「設定 > 版本控制」指定 git 目錄並綁定至既有的 git 儲藏庫。圖表不能是儲藏庫根目錄。
- 如果圖表位於儲藏庫內，會在該在儲藏庫的 `info/exclude` 加入圖表目錄。但圖表若已被分支追蹤，須由使用者從原本所在的分支執行 `git rm -r --cached "<圖表資料夾>"`。
- 圖表的提交寫入已綁定儲藏庫的 `refs/logseq-og-se/<圖表ref名稱>`，不動到分支、HEAD、索引與工作目錄。`圖表ref名稱`預設由圖表名稱(資料夾名稱)清理，也可以自行指定。
- 外掛不能再執行 git 指令：`logseq.Git.execCommand` 固定回傳失敗結果（`exitCode` 128），`logseq.App.execGitCommand` 固定 reject。讀寫 `.gitignore` 的外掛 API 不受影響。
- 缺少身分時，設定視窗改為寫入綁定儲藏庫的 `--local` 設定，不再寫入全域設定。
- 工具列新增 git 圖示。
  - 在有綁定儲藏庫的狀態下，可以選擇遠端進行 push 或 pull (圖表的 ref)。
  - **pull 一律 rebase**，拉取前先自動提交；文字衝突以 union 合併保留兩邊內容。無法合併的檔案（如二進位、刪改衝突）會中止 rebase 並列出檔案，圖表維持原狀。

### HTTP API server

- 連線必須帶 token，**沒有 token 就拒絕**。未設定任何授權 token 時，`/` 說明頁以外的請求一律 401（原版是直接跳過驗證）。
- **連線限制**：帶 `Origin` 的請求只接受本機來源（`127.0.0.1`、`localhost`、`[::1]`，不限 port），其他網頁一律 403；不在瀏覽器的 client 不送 `Origin`，不受影響。
- 啟動時一併提供 `/mcp`，共用 port 與授權 token。
  - 請求的 Host 標頭需與設定的監聽位址一致（預設 `127.0.0.1:12315`）。
  - 不認識的 session id 回 404（client 看到則重新 initialize），沒帶 session id 則回 400。
  - 閒置 1 小時且沒有開著的 SSE 串流的 session 會被關閉。
  - API server 停止時關閉全部 session。

#### MCP 工具

只作用於主視窗開啟的圖表。相同功能也以 `mcp_` 開頭的方法開放給 `/api` 與外掛。

| 工具 | 用途 |
|---|---|
| `getGraphInfo` | 取得圖表路徑、檔名規則、今日日誌檔與綁定的 git 位置 |
| `getPageList` | 列出有檔案的頁面的檔名、別名、上次更新時間，可依名稱或別名搜尋、篩選出非日誌 |
| `getTaggedContent` | 查看 frontmatter 有特定標籤的所有頁面內容，經過清洗（去掉 frontmatter 與 `key::` 行），可展開 `#` 連結的頁面一起回傳 |
| `getJournal` | 查看特定日期的日誌 |
| `appendToTodayJournal` | 向當天日誌末尾追加巢狀區塊 |
| `createPage` | 新增完整頁面；頁面、檔案或同名別名已存在時拒絕 |

#### 用標籤對 MCP 隱藏內容

指定自訂字串，讓貼有該標籤的頁面（frontmatter 的 `tags`）或區塊（`tags::` 屬性）從 mcp 的回傳內容中排除，預設標籤是 `whisper`。可以用在只寫給使用者看的內容上，減少傳給 agent 的雜訊。
- 在頂端列 API 圖示選單開啟「Hidden tags」設定視窗，可設多個或0個。
- 不影響 `createPage` 的檢查：隱藏頁仍視為已存在，會拒絕建立同名頁面，但不會說明它是隱藏的。

> [!WARNING]
> 這不是保密機制：client 仍可直接讀圖表資料夾的檔案。

### 頁面屬性

Markdown 頁面的屬性改存在檔案開頭的 YAML frontmatter（Org 檔案不變）：

```markdown
---
tags: [專案, 讀書 筆記]
status: draft
---

- 內文
```

- 屬性顯示在標題下方的面板（日誌、右側欄與頁面預覽亦同），不再是第一個區塊。
  - 點屬性名稱或值的空白處可變更，Ctrl／Cmd＋點名稱開啟該屬性的頁面，「新增屬性」按鈕加入其他屬性；頁面預覽、發布與行動版為唯讀。
  - 頁面還沒有屬性時，以標題上方的「設定屬性」新增。
  - 緊接在 frontmatter 後、沒有 `- ` 的內文仍顯示為第一個區塊；編輯該區塊時會看到 frontmatter 原文。
  - 任何區塊都不能移到 frontmatter 之前或之下，全選刪除也不會刪掉它。
  - 頁面嵌入、連結引用、查詢與 Org 頁面的顯示不變。
- 在第一個區塊輸入 `key:: value` 只會成為該區塊的屬性，不再被移到檔案第一行作為頁面屬性。
- **頁面標籤只認 frontmatter 的 `tags`**，接受 `a, b`、`[a, b]` 與 `- a` 列表三種寫法。只解讀最上層的單一值與列表；巢狀物件與多行文字會原樣保留，但不會成為屬性。
- 檔案開頭既有的 `key:: value`（`tags::`、`title::`、`alias::` 等）讀入時會自動轉成 frontmatter，標籤照常生效。磁碟上的檔案在下次編輯該頁存檔時才寫成新格式。
- 從舊版升級後要對圖表「重新索引」一次：沒變動的檔案會沿用資料庫快取，不會重新讀入。

### 頁面預覽

- 當滑鼠停在頁面連結或 hashtag 上，預覽浮窗的出現延遲由 1 秒縮短為 330 毫秒；區塊引用的預覽維持 1 秒。
- 優化指標離開連結後關閉浮窗的條件判定。
  - 滑鼠在連結與浮窗間的空隙不算離開。
  - 捲動把連結帶離指標時立即關閉。

### 左右側欄分隔線

- 主畫面與左、右側欄之間的分隔線更容易用滑鼠抓到：可見的線維持 3px，另加透明的感應區。
  - 右側欄：向側欄內多延伸 8px（合計 11px）。不向左延伸，以免蓋到主畫面的捲軸；頂端列的按鈕緊貼分隔線，該段不延伸。
  - 左側欄：向主畫面多延伸 4px（合計 7px）。不向左延伸，以免蓋到側欄的捲軸；寬版模式與窄視窗的摺疊箭頭圖示緊接在感應區之後，因此不再加寬。側欄關閉或小螢幕（側欄為覆蓋式）時不延伸。
- 拖曳時以按下的位置為基準，側欄不會在起拖瞬間跳動。
- 拖曳左側欄分隔線時，不會誤啟動側欄清單項目的拖放而中斷。

### 名稱與識別

- 凡字面含 `logseq-og` 的識別碼一律改為 `logseq-og-se`。
- icon 色調調整，與原版可同時安裝、使用，不致混淆。

| 項目 | 上游 | 本分支 |
|---|---|---|
| 產品名稱（安裝檔、zip、exe 檔名與 Windows 顯示名稱） | `Logseq-OG` | `Logseq-OG-SE` |
| 執行期名稱與「關於」標題 | `Logseq OG` | `Logseq OG SE` |
| 深層連結 | `logseq-og://` | `logseq-og-se://` |
| 設定資料夾 | `~/.logseq-og` | `~/.logseq-og-se` |
| Release 檔名前綴 | `Logseq-OG-` | `Logseq-OG-SE-` |

### Logseq Sync

官方 Logseq Sync 一律停用（開發版亦同），設定中的登入／登出與 Beta 同步開關隱藏；程式碼保留，未刪除。

## 安裝

從 [Releases](https://github.com/k-s-studio/logseq-og-se/releases) 下載安裝檔，或免安裝的 zip。

- **git**：版本控制功能使用 PATH 上的系統 git（需 2.31 以上），App 不自帶。
- **從官方版轉移**：AppData 使用者資料夾與 `~/.logseq-og` 都已更名，舊設定不會自動遷移；後者需要時請自行複製到 `~/.logseq-og-se`。
- **更新**：手動檢查與啟動時的自動更新都指向本 repo 的 GitHub Releases，不查詢上游。

## 授權

沿用上游的授權條款，見 [LICENSE.md](LICENSE.md)。
