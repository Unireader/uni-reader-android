# STRUCTURE.md — UniReader Android 结构要点

> 本文从 `android/AGENTS.md` 拆出（2026-12-01），是安卓模块结构全文的唯一维护处；`AGENTS.md` 只留速览。
> 路径约定：本文在 `android/docs/agents/`，文中 `../../../` 指向**主仓库根**（`docs/`、`Sources/`、`spike/` 都在那里）；
> 不带 `../` 前缀的路径相对 `android/`。改代码前先读本文对应条目 + 该模块方案文档。

## 结构要点

- **两模式只差一个注入口 + 一层子类**：`shared/PageCanvasView`（连续页流：几何+输入+渲染，**不含「提交给谁」**）
  被 `pad/PadView` 与 `local/LocalCanvasView` 继承；页图来源走 `shared/PageImageSource`
  （`pad/PageFetcher` = HTTP 从 Mac 取 `/page.png?i=N`／`local/PdfSource` = 本机 Pdfium）。
  「本地乐观预览 + 真源回推」两模式同一条路径，只是模式1 的真源就在进程内。
- `shared/` 改一处两模式同时受益——这是「同一个 App」的全部意义，别在 `pad/`、`local/` 各抄一份。
- **导航三件套 2026-08-28 起也共用**：`shared/TopBar`（顶栏，早就是）+ `shared/ReaderDrawer`
  （左侧抽屉：目录 / 书库）+ `shared/DocTabsBar`（标签页栏）。数据走中立模型 `shared/ReaderNav.kt`
  （`TocItem`/`LibItem`）：模式2 从 Mac 的 `toc`/`library`/`docs` 广播转一层，模式1 从
  `PdfSource.toc`（Pdfium 书签）与工作区 SQLite 读。**`shared/` 一行都不许认识 `WireCodec`。**
  两模式的差异只由开关表达，不分叉代码：`DocTabsBar.canClose`（模式2 = false，「开着哪几篇」
  真源在 Mac，关窗要在 Mac 上做）。**工作区芯片两模式同义**（`⌄` 切工作区，2026-09-06 起；
  此前模式2 点它是开书库）：模式1 切本机的 `.unrd`，模式2 在 **Mac 已开着的工作区**之间切
  ——`docs` 广播每项带 `ws`（`../../../docs/PROTOCOL.md §4.2`），标签页栏**只列当前工作区那几篇**、
  芯片下拉按 `ws` 分组，点一行就对那个工作区里上次待过的那篇发 `selectDoc`。
  🔴 当前工作区取 **`docs` 里 selected 那项的 `ws`**，不取 `library` 广播的 wsName：
  两条广播的先后没有保证（同 `layout`/`toc` 那个坑），拿另一条的字段分组会在切档瞬间错位一拍。
  **模式1 的目录只能跳到页顶**：pdfiumandroid 的书签 API 只给页号不给页内位置，故 `TocItem.frac` 恒 0。
- **撤销/重做 + 剪贴板（2026-09-02）**：入口在 `shared/PageCanvasView`（`requestUndo` /
  `requestClipCopy` / `requestClipPaste`），实现由两模式各自注入（`onUndoRequested` / `onClipCommit`）。
  **模式2 只发帧**（`undo` 0x4F / `clip` 0x51，栈与剪贴板都在 Mac）；**模式1 本机就是真源**：
  `LocalCanvasView` 自带一条撤销栈 + 进程级剪贴板 `local/InkClipLocal.kt`。
  模式1 的栈存**整份可见笔迹的快照**而不是 id 级增量——`Stroke` 不可变，一份快照只是一串引用；
  🔴 恢复走 `LibraryStore.restoreStrokes`（删多的、**按原 id 插回**少的、改写挪过的），**别用擦除那条 `reconcileStrokes`**：
  它只会删 / 切短，撤销整条擦除、撤销框选移动（点数没变）都做不到（2026-10-29 修过）。「隐藏图层一条都不碰」照旧。
  **注解也进栈**（2026-10-29）：文字笔记 / 高亮 / 图片笔记的库行整行拍一份（`UndoStep.rows`，`LibraryStore.undoNoteRows` /
  `restoreUndoNoteRows`），拍在**库队列上、紧挨着那次写之前**（队列先进先出 = 拍到的一定是动手之前）。新加一种注解写口要先
  `pushNoteUndo()`。画板另有一条栈（`BoardController.undo`：笔迹快照 + 图片行，页操作清栈）。
  选中集有无变化经 `onLassoSelChanged` 回调给顶栏（灰掉/亮起剪切与复制）——它写在
  `lassoSelection` 的 setter 里，那个字段有七八处赋值点，逐个补调用迟早漏一处。
- `local/store/` = Mac 定的**跨平台 schema 契约**的 Kotlin 版（裸 `SQLiteDatabase`，不用 Room）；
  **写库一律经 `StoreQueue`**（单线程 executor 独占 `LibraryStore`），主线程只 submit 参数、拿快照刷界面。
  **建表 / 迁移语句只有 `local/store/Schema.kt` 一处**，逐字对应 Mac 的 `LibraryStore.migrate()`
  （`Schema.VERSION = 29`——v28 / v29 都不改表，只为新旧版本不混着同步，`../../../docs/EXERCISE-PLAN.md §33.2`；v29 = 默认图层在库里的行 id 改成所属文档 id，读写图层只经 `LibraryStore.inkLayerRowId` 换算，`../../../docs/REQUIREMENTS.md §8`；新建库走 `createLibrary`，**可写**打开已有库时 `LibraryStore.open` 调 `Schema.migrate`：
  `CREATE … IF NOT EXISTS` 补齐到 v27 的全部表（含 v15 `md_doc`——2026-10-29 起本端也读写，见「Markdown 笔记」；v20 习题两张表
  `exercise` / `exercise_attempt` 2026-10-11 起本端也读写，见下面「习题」一条；v21 `exercise_attempt` 表尾三列
  `ink` / `judged_by` / `feedback`（`judged_by` 本端写 `'self'`，填空自己判定用）、v22 `exercise.note`（题目笔记）本端只建不用；v23 `agent_context`（Agent 上下文，
  `../../../docs/ACP-AGENT-PLAN.md §12`）2026-11-16 起本端 Agent 也读写（存 / 带上，删除没做），随离线镜像 / 服务器同步（`MirrorFp` 向量 #34）、回收站认得 Mac 建的
  `agentContexts` 条目并能恢复）；v25 `agent_memory` / `agent_turn`（Agent 记忆与对话记录，`../../../docs/ACP-AGENT-PLAN.md §21–22`）建表、`agent_memory` 2026-11-15 起本端 Agent 也读写，
  随同步（向量 #36 / #37）、回收站认得 `agentMemories`，2026-11-16 起本端 Agent `delete_memory` 也建这种条目；`agent_turn` 同日起本端 Agent 面板也写）；v26 `schedule_plan` / `schedule_item`（日程：计划 + 事项，`../../../docs/SCHEDULE-PLAN.md`）
  本端没有日程界面，2026-11-16 起 Agent 工具读写（`../../../docs/ANDROID-AGENT-PLAN.md §5.9`），随同步（向量 #38 / #39；`MirrorFp.needsMigrate` 认 `schedule_` 前缀）、回收站认得 Mac 建的 `schedule`
  条目（manifest 计数键 `schedulePlan` / `scheduleItem`）并能恢复）+ 与 Mac 同序的 `ADD COLUMN` +
  写 `meta.schema_version`；库里版本比本端新时不往回写。只读打开不迁移。唯一没抄的是 Mac 私有缓存表 `page_geom`）。
  🔴 **2026-09-26 用户撤销了「安卓不改表结构」的旧规定**：安卓可以像 Mac 一样迁移老库（`CREATE … IF NOT EXISTS`
  补表、`ADD COLUMN` 补列、写 `meta.schema_version`），也可以提出新的表 / 列。剩下的纪律只有一条——
  **schema 是两端共同的契约**：任何一端改结构，另一端同一次一起改，DDL 逐字相同、版本号同步，
  并同步 `../../../docs/REQUIREMENTS.md §8` 与相关方案文档；不许出现「只有一端认识」的表或列。
  （历史：此前只在全新库建表、老库一个字 DDL 不写，例外是 `page_align` 镜像补表与 v16 画板两张表补建，
  现在这些都并入正常迁移。）
- **扫描页对齐（模式1 只读，2026-09-17，`../../../docs/SCAN-ALIGN-PLAN.md`）**：开关与测量只在 Mac；本端按**打开的那个文件**的
  内容 hash 读 `page_align`（`LibraryStore.activePageAlign`，老库没表 → 按没开），交给 `PdfSource`。开着时
  `PdfSource.pageSizes` 报对齐后的 `(W, sh)`、`request` 出转正平移过的图——几何层 / 草稿纸垫页 / 参考窗都只经这两处
  认识页面，所以不必各改；库里的批注坐标本来就是按对齐页面写的，**一个不换算**。页图缓存键带 `displayKey`（`hash~a戳`）。
  出图**没用** pdfiumandroid 2.0.1 的带矩阵 `renderPageBitmap`：它把 `Matrix` 的两个斜切项互换着传给 PDFium，旋转会反向
  （原因写在 `PdfSource.renderAligned`）；现在是「原页出中间图 + `Canvas.drawBitmap(Matrix)`」。
  离线镜像另有一条 `page_align` 通道（`MirrorDiff.alignPlan` / `MirrorApply.fillAlign`，按 `updated_at` 取新、不进基线）。
- **模式1 可以本机建库、本机加书**（2026-08-30）：`Workspace.create`（建 `<名字>.unrd` 骨架 + 空库，
  重名不覆盖、失败连文件夹一起删）+ `local/PdfImport.kt`（探页数 → SHA-256 → 拷进 `PDFs/` → 入库；
  **内容 hash 是文档身份**，同一份内容入两次只多一条 location）。入口：启动页「新建」/ 书库右上「＋」。
- `local/FileBrowser.kt` = 唯一的目录浏览器（先列存储卷再逐级点进），按 `Mode` 分三用：
  `WORKSPACE`（只有 `.unrd` 能选中）/ `FOLDER`（选存放位置）/ `PDF`（挑文件，点一个加一本、不关窗）。
  **别再各处抄一份**——异步令牌、卷枚举、慢卷上的后台列目录都在里面。
- `local/mirror/` = **离线镜像**（`../../../docs/OFFLINE-MIRROR-PLAN.md`）：`MirrorStore`（`sync_base` 基线表 +
  血缘 meta + 借出记录编解码）+ `MirrorBuilder`（建镜像：`VACUUM INTO` → 拷 PDF → 内化外部文件 →
  算基线 → 源库记一笔借出）。**必须跑在 `StoreQueue` 的独占线程上**——慢卷上是分钟级（主线程做必 ANR），
  且老机器的「整文件拷」兜底路径正是靠「拷的时候进程内没人在写」才安全。
- **划字（模式1 专属，2026-09-04）** = 顶栏模式键的**第五档「选字」**（`MODE_TEXT`）+
  `shared/OcrText.kt`（`TextRun`/`OcrTextSelect`/`OcrFlow`/`OcrWatermark`）+ `shared/TextSelect.kt`
  （选区装配）+ `local/TextSelectBar.kt`（划完浮出来的「四色高亮 / 批注 / 复制」）。
  文本层来自工作区库的 `ocr_page`——**Mac 跑的 OCR，本机一行都不跑**（随离线镜像同步过来，
  见 `../../../docs/OFFLINE-MIRROR-PLAN.md §4.1`）；没同步过来的书在平板上就是划不动，切进选字模式会有一句提示。
  🔴 **`MODE_TEXT=4` 不进 `PadConst.MODE_LABELS`**：那张表是线上契约（`../../../docs/PROTOCOL.md §4.1` 的
  `mode` u8 只有 0..3），模式1 用 `LOCAL_MODE_LABELS`，模式2 循环碰不到第五档。
  **模式2 的划字刻意没做，方案已备**——要做先读 `../../../docs/ANDROID-MODE2-PLAN.md §9`
  （选定「平板本地判定、Mac 只执行动作」；方案里预留的 `0x52 textLayer`/`0x53 textAct` 已被画板的 `boards`/`boardOpen` 占用，做时要另选编号）。
  `notes` 补 `aw`/类型色那半 2026-12-01 已做（方案 §10）：`notes` 列表之后的可选尾部，`WireCodec.decodeNotesTail` 解、
  `PadActivity.onNotes` 照模式1 调 `setNoteTypes`；🔴 带列表的消息加字段只许加在整张列表之后（逐条追加旧端会错位）。
- 模式1 的阅读界面 = 「一个工作区」的多标签页（`ReaderActivity` + `DocTabsBar` + `TabSet`）：
  一个工作区一份 `LibraryStore`+`StoreQueue` 全部标签页共用，标签页懒装载、LRU 只保活 3 篇。
- **画板笔记（v16，2026-09-26，`../../../docs/BOARD-NOTE-PLAN.md`）**＝工作区里独立的无限白板，整页就是一张草稿纸
  （画布坐标 / 笔宽 / 橡皮 ×800 / 网格全按 `../../../docs/PROTOCOL.md §4.4`）。
  · 模式1：标签页 docId 存 `board:<id>`（`TabSet.BOARD_PREFIX`，于是标签页组存取一行没改）；画板标签**没有**
  阅读画布，整页是 `local/BoardController` 那块 `ScratchCanvas`（照 `ScratchController` 写，读写 `board_note` /
  `board_item`：笔迹 kind=1，payload 同草稿纸 kind=4 但**不写 padId**）。工具状态挂在一块不显示的
  `LocalCanvasView`（`ReaderActivity.boardTools`）上，顶栏模式 / 笔 / 尺子、笔设置面板（长按「切换笔」；左下角的笔 / 图层胶囊 2026-11-14 已去掉）、侧键都经 `toolCanvas()`。
  入口：抽屉「书库 → 画板」（`ReaderDrawer.setBoards`，模式2 不设 = 不显示）、「+」、⋯、画板浮条最左键（书库页 2026-11-20 已去掉）。
  🔴 **新 id 一律大写 UUID**（`newBoardId()`）：Mac 把这两张表的 id 解析成 `UUID` 再按 `uuidString`（大写）写回，
  小写 id 会让 Mac 那边 `ON CONFLICT(id)` 对不上、多出重复行。
  · 模式2：`boards`(0x52) / `boardImages`(0x55) 下行、`boardOpen`(0x53) / `boardAdd`(0x54) 上行；笔迹仍走草稿纸
  那几条（画板会话里那张纸永远开着）。`PadScratch.boardMode` 收起关闭 / 页面底图 / 其它草稿纸 / 删除；
  kind=1 时盖一层「Mac 正在看 Markdown 笔记」。图片按 `GET /image?h=<sha>` 取（`pad/BoardImageFetcher`）。
  · 图片（kind=2）画在底纹之上、笔迹之下（`ScratchCanvas.setPics`）。**模式1 能编辑**（`ScratchCanvas.picsEditable`，2026-10-29）：
  随框选一起挪 / 缩放（`LassoEdit.picsAfter` → `updateBoardImageRect`，分页按上沿重新归页）、长按一张 → 看原图 / 删除、⋯「插入图片…」
  （最长边 400 画布点，同 Mac）；模式2 仍只显示（线格式没有改图片的消息）。分页画板在页上长按弹页菜单 2026-11-27 已去掉（用户：容易误触），页操作只走工具条「页面」键。
  · **分页画板（v17，`../../../docs/BOARD-NOTE-PLAN.md §9`）**：有 `board_page` 行 = 分页。契约（布局 `(-W/2, i×(H+24), W, H)`、
  模板 u8 与几何、尺寸预设）只在 `shared/BoardPaging.kt`（↔ Mac `BoardModel.swift`，`BoardPagingTest` ↔ `spike/board-store-test.swift`）；
  画法与视口（页宽适配 / 横向夹页宽 / 到底上拉加页 / 页码）只在 `ScratchCanvas.setPages` 那一份，两模式共用。
  模式1 **提前加页**（2026-11-27）：看到倒数 2 页内、且末尾 2 页上写过东西 → 先补 2 页（`BoardController.maybeAutoAppend`）；只是打开看一眼不加。
  末尾追加**不重读内容、不清撤销栈**（前面的页布局没变），只换页表——原先走 `pageOp` 整篇重读，页多字多时一加页就卡。
  画布上一律画布坐标；模式1 落库时按「第一个点（图片按上沿）所在页」换成**页内坐标** + payload `page`
  （换算只在 `local/store/BoardPageSet`）。插页 / 删页 / 改尺寸**只写 `board_page`**（删页连同 `page` 指向它的条目删行），
  写完整篇重读——页内坐标不变，重读时按新布局自然挪位，没变的条目一行不重写。模式2 收 `boardPages`(0x56)，
  到底上拉发 `boardPageAdd`(0x57)、改当前页背景发 `boardPageTemplate`(0x58)；插页 / 删页 / 批量 / 改尺寸只在 Mac 与模式1。
  新建画板两模式都先弹 `shared/NewBoardSheet`（选模式 / 尺寸 / 横竖 / 背景 / 页数），模式2 分页时 `boardAdd` 带可选尾部。
- **草稿纸 / 画板笔迹走分块位图（2026-09-26，用户报画板多了拖动掉帧）**：`shared/ScratchTiles` 把成形笔迹按
  「块缩放下 512px 网格」在后台线程池里用软件画进位图，`ScratchCanvas.onDraw` 只贴图；缺块时笔迹少才直接画
  （`DIRECT_MAX_PTS`），多了宁可先空着等块。🔴 `ScratchCanvas.strokes` 的每一处增删都要经 `strokesChanged(removed, added)`，
  漏一处那一处改了就看不见。草稿纸几何与缩放成正比，`InkRenderer.drawScratchStroke` 缩放后**不重建**、按比例缩放已有轮廓
  （放大超过 1.5 倍才重建）。计时打点 logcat `UniReader/Tiles`；画板卡顿看 `UniReader/BoardPerf`（逐帧计时按手势汇总一行 + 整表替换 / 收笔 / 落笔写库 / 加页耗时，2026-11-27）。
  🔴 **别拿 `Stroke` 整体做哈希 / 比较**（data class，哈希要算完全部点）：`setStrokes` 原先两份 HashSet 比增删，8800 条 56 万点在 Pad 6 上主线程 420~530ms；
  现按 id 比（`diffById`，同 id 只比笔 / 点数 / 首中尾三点）。收笔时的「末尾页有没有内容」也只扫表尾新加的几条（`ScratchCanvas.strokesEpoch`）。
  点集连续存储 `shared/PackedPts`（`../../../docs/PACKED-POINTS-PLAN.md`）：库里读出来、新写的画板笔迹都是它；热路径判 `is PackedPts` 直接读数，🔴 建好后不许改底下的数组。
  擦除落库走增量（`BoardController.commitErase`：开始 / 结束两份按对象同一性比，只写改了的几行，不整篇读、不整篇重读；对不上才退回 `commitEraseFull`）。
  服务器工作区：拉取只把**真改了本机库**的行交给界面（`PullReport.changed`），本机自己推上去又拉回来的行不再触发画板整篇重读（2026-11-28）。
  当时实测 38 页 6533 条笔迹（41.7 万点）滚动平均 0.9ms/帧、打开约 1 秒（解析占 0.6 秒）→ 暂不做按页动态加载；以后打开变慢先优化解析。
- **笔迹点集二进制（schema v18，2026-09-26，`../../../docs/BINARY-INK-PLAN.md`）**：`note` / `board_item` 多两列 `points`（`InkPointsBlob`，
  u8 版本 + f32 x/y/z 小端，跨端向量 `../../../spike/ink-blob-vectors.txt`）+ `points_at`（= 写时的 `updated_at`，不相等 = 旧版改过、读 JSON）。
  读一律经 `InkPayload.readStroke(payload, id, page, points, pointsValid)`（四条规则与 Mac `InkStrokePayload.read` 同一份）；
  写口都要带 `points = InkPointsBlob.encode(...)`；payload 里的 JSON 点一律摘成 `[]`（只在 `LibraryStore.inkPayloadForWrite`）。
  开工作区后分步整理老行（`compactInkPointsStep`，一批一个 `StoreQueue` 任务）；用户定默认清掉 JSON 点、不留兼容副本。
  🔴 本端不用 SQL 的 `json_*` 函数（API 26 不保证有 JSON1）。
- **草稿纸 / 画板上的框选（2026-09-26）**：`ScratchCanvas` 自带一份（`Tools.lassoTool` = 顶栏框选模式），两模式共用：
  圈选（笔迹任一点落多边形内）/ 拖框内移动 / 拖手柄缩放，**只作用于笔迹**。移动 / 缩放**本地立刻生效**，经
  `onLassoEdit` 交给宿主：模式1 `updateScratchStrokes` / `updateBoardStrokes` 写回点 + 线宽（🔴 不能走擦除那条
  reconcile：它按「点数没变 = 没改」跳过，平移过的笔迹点数恰好不变）；模式2 发 `lassoMove` / `lassoScale`，
  纸开着时坐标按**画布坐标**解释（`../../../docs/PROTOCOL.md §4.4`，Mac `AppModel+Scratch.applyScratchLasso` 复判）。
  选中集按**多边形**记，表一换就重判（模式2 的笔迹没有 id）；拖动时选中那几条从 `strokes` 里拿出来单独画，松手放回。
  顶栏剪切 / 复制 / 粘贴在画板标签或纸开着时作用在纸上：模式1 走 `InkClipLocal.putCanvas/takeCanvas`（画布空间，
  跨空间折算同 Mac `InkClipboard.scaled`），模式2 发 `clip`（画布坐标，粘贴落点 = 视口正中）。
- **可自由编组的工具栏（2026-09-26 用户定，像 macOS 那样配置）**：`shared/Toolbox.kt`（摆放 / 拖动 / 顶栏排不下收进 ⋯）+
  `shared/ToolLayout.kt`（纯数据：组 = 名字 + key 列表 + 在顶栏 / 浮动 + 位置；记在 SharedPreferences `toolbars` 的 `layout`，
  **两模式共用一份**）+ `shared/ToolbarEditor.kt`（编辑面板）。每颗键是一颗「工具」，只在一个地方：某一组里，或哪组都不在 = 在 ⋯ 里。
  顶栏四段：「固定在左」的组（`TopBar.pinArea`）/ 中间其余并在顶栏里的组（横向滚动，**不往 ⋯ 里收**）/「固定在右」的组
  （`pinRightArea`）/ 最右的 ⋯（组属性 `pin`：固定的没有把手、不能拖、不滚动）。只有固定组放不下时才把按钮收进 ⋯（读数不收）；
  「编辑工具栏…」常驻 ⋯（固定组没有把手，编辑入口靠它）。页码（`pageLabel`）与模式2 的延迟读数（`latency`）也是工具，
  默认在右侧固定的「状态」组。
  · 顶栏的键经 `TopBar.icon(key, …)` 登记（原先 ⋯ 里的低频项也是 `icon`，带 `toggle` / `available`）；画板 / 草稿纸控制栏由宿主
  `bar.tools.adopt(barView, Toolbox.*_BAR_KEYS)` 整排交出去——两边同名的键（适应内容、纸样…）在布局里是同一颗。
  控制栏 `barView` 本身不再上屏，Controller 照旧设它的 visibility，那只当「这些键此刻能不能用」的信号（改了调 `onBarShown`）。
  · 宿主改键的状态照旧 `bar.setActive / setVisible / setTint / setEnabled`，刷完 HUD 调 `bar.tools.refresh()`（没变不重量）。
  `setVisible(false)` 与 `available` 为假是同一个意思 =「此刻不能用」，**不直接改按钮的 visibility**，交给 `Toolbox`：
  默认拿走；编辑面板勾了「显示暂时不能用的按钮」（`Toolbox.showDisabled`，prefs `toolbars` 的 `showDisabled`）时
  灰着显示、点了没反应（包层 `ItemWrap.blocked` 吃掉触摸，不碰按钮自己的 enabled / alpha），⋯ 里也灰着列出。
  · 🔴 新加一颗键：`icon()` 登记 + 在 `ToolLayout.defaults()` 里给它一个默认位置（或进 `MENU_KEYS`），合并逻辑会把它放进老用户的布局；
  图标照例改 `tools/icons/gen.py`。浮着的组插在 `tools.below` 之下（抽屉永远最上层），位置归 `Toolbox`，宿主别改它们的 LayoutParams。
- **界面文案资源（2026-09-26 起）**：从画板笔记开始，新文案进 `res/values/strings.xml`（英文）+
  `res/values-zh/strings.xml`（中文），两份一起加；更早的文案仍直接写在代码里（中文），没有搬。
- **书写锁定 + 相对粗细模式（2026-09-26）**：锁的是**切笔本身**（09-27 用户纠正）：`PageCanvasView.writingLocked`
  锁定后 `cyclePen` 笔记档不轮替、`selectPen` 只认当前笔、`cycleMode`/`setModeLocal` 只在 笔记/擦除 间来回；
  顶栏「writeLock」键在**笔组**里紧跟 mode/pen（图标 `ic_write_lock` = 笔 + 小锁，别再和「锁定缩放」的 `ic_lock`
  共用——用户报两个锁分不清；老布局经 `ToolLayout.MOVED` 一次性挪过来）；模式1 本机独立判定
  （`RadialController` 长按盘只剩当前笔+橡皮），模式2 双向发 `../../../docs/PROTOCOL.md` `lock` 0x59（`MacClient.Callback
  .onLock`/`PadView.onLockChanged`，同 `eraser` 一个 opcode 两个方向都用）。相对粗细模式在共用层
  `PageCanvasView.relativeInkWidth`（落笔时 `strokePen()` 按本机 `zoom` 折算 `curStrokePen`），草稿纸 / 画板经
  `ScratchCanvas.Tools.relativeInk` 按画布缩放折算；**折算在 pad 上做**，模式2 上行的 `pen.w` 已是折算后的值、
  Mac 原样用（Mac 拿不到 pad 的缩放）。开关模式1 存 `ToolPrefs`，模式2 与 Mac 双向同步 `relInk` 0x5A
  （`onRelInkChanged`/`setRelativeInkWidthLocal`，同 lock）。
- **画板笔记记住上次滚动位置（schema v19，2026-09-26，`../../../docs/BOARD-NOTE-PLAN.md §10`）**：`board_note` 加
  `viewport_x/y/zoom`（`viewport_zoom<=0` = 没存过，按老规矩摆），**刻意不进 `MirrorFp`**（同 `last_opened_at`）。
  `ScratchCanvas.openSession(restore:)`/`currentViewport()`，`BoardController` 停手 0.6s 节流写回、
  `close()`/宿主 `onPause()` 立即 flush。**模式2 经协议读写同一份**（2026-10-07，`../../../docs/BOARD-NOTE-PLAN.md §10.1`）：
  `boardViewport` 0x5B 双向带画板 id，Mac 紧跟 `boards` 下发库里那份，`PadScratch` 打开时复位一次、**用户动过视口**
  （`ScratchCanvas.viewportTouched`）才停手 0.6s 回传，换篇 / 回 PDF / `onPause` 立即补发。
  🔴 `ScratchCanvas.restoreHold`：复位后、用户动手前，每次夹取都从复位原值重算（页 / 笔迹晚到也不会把位置夹回原点或首页顶），
  `setPages` 也不再摆回首页顶；手 / 笔落下、回中、适应内容、跳页才放手。新加挪视口的公开入口要先调 `takeOverViewport()`。
  · **分页画板改为与 Mac 同步滚动**（2026-10-07，`../../../docs/BOARD-NOTE-PLAN.md §12`，协议 `boardScroll` 0x5C）：同 PDF，谁滚谁领头；
  只同步竖向位置（`ScratchCanvas.pageAnchor`：锚线 = 视图顶下 `PAGED_TOP`，折成「页 + 页内比例」），缩放各自独立。
  `followPageAnchor` 在手指 / 笔落着或惯性中不跟；跟过去那一下 `followApplying` 为真、不回发；用户没动过视口不发。
  分页画板因此**不再走 `boardViewport`**（不复位、不回传），那条只剩无限画布在用。
- **习题（v20，2026-10-11，`../../../docs/EXERCISE-PLAN.md §10`）**：两模式共用一份界面 `shared/exercise/ExerciseScreen`
  （顶栏 范围名 / 进度 / 全部重做 / 重做上次做错的 / 只看没做过 / 练习·列表；练习页一次一题、左右划翻题；列表页长按多选）+ 抽屉第三页「习题」
  （`ReaderDrawer.setExercises`，有题才出现）；~~模式1 书库页（`LibraryActivity`）末尾也有一组「习题」~~（2026-11-20 书库页整个去掉，下面这段只留作记录；2026-10-30，有题才出现，
  只列第一级：全部 / 错题本 / 收藏 / 每本书，章节在抽屉里选；点一行带 `ex:<范围键>` 进阅读界面，同 `openExercises` 就地换公用习题标签）。界面只认中立数据 `ExDeckView` / `ExCard`，操作交给 `ExHost`：
  「哪一组题」都在抽屉里选（错题本、收藏都按书 → 章展开），顶栏的筛选是「重做上次做错的」「只看没做过」两个开关（至多开一个），
  `ExDeckView.noFilter` 为真（错题本那一支）时不显示——模式2 由 Mac 在 `exDeck` 尾部告诉，平板不去解析范围键。
  · 模式1 = `local/ExerciseController`：纯逻辑 `local/exercise/Exercise.kt`（逐条照抄 Mac `Exercise.swift`，JVM 单测 `ExerciseTest`）+
    数据升级 `local/DataUpgradeUi.kt` + `local/exercise/ExLinkUpgrade.kt`（习题长链接改短，逐条照抄 Mac `ExerciseLinkUpgrade`，单测 `ExLinkUpgradeTest`）+
    习题链接解析 `local/exercise/ExLink.kt`（笔记 / 网页里点 `unireader://…&ex=<id 或前 8 位>[&redo=1|0]`，`../docs/URL-SCHEME-PLAN.md §7`）+
  一组题的进度 `LocalExerciseDeck`（照 Mac `ExerciseDeck`：快照、这一轮的作答、再做一次、筛选）+ `LibraryStore` 的习题一节（SQL 照抄 Mac）。
  标签页 docId 存 `ex:<范围键>`（公用，错题本一支另一个）/ `exs:<范围键>`（长按「在新标签页中打开」），同 Mac `StoredTab`。
  看原题 = 本机 Pdfium 出整页再裁框；设章节读 `PdfSource.toc`。删除界面还没做（回收站已有 `trashArchiveExercises`，见「回收站」）。
  · 模式2 = `pad/RemoteExHost`：题目与作答只在 Mac，操作编成 `exAct` / `exIndex` 发过去，Mac 回 `exDeck`（`../../../docs/PROTOCOL.md §4.9`）。
  平板可以自己开一组（标签栏末尾一个能关的标签，`DocTabsBar.closable`），Mac 不跟着换；Mac 当前标签是习题（`boards.kind = 3`）时跟随显示。
  两边开着同一组时用的是 Mac 上**同一份**进度，作答 / 第几题 / 筛选天然同步。原题图 `GET /exercise.png?id=&w=`。
  · 题干 / 选项 / 解析的 Markdown + 公式：自家引擎的只读视图 `MarkdownStaticView`（2026-12-11 起，`../../../docs/ANDROID-MDCORE-PLAN.md` S2；
  `ExerciseScreen.blocks`）。默认 `selectable = false`：触摸全交给父视图（点选项正文 = 点选），判完由 `ExMarks.setSelectable` 打开；
  高亮按**源码**位置（同 Mac）交给引擎 `setHighlights`，选中菜单项走 `selectionMenuItems`，完形填空点空号用 `ExMarks.positionAt` 换回源码位置。测试 `ExMarksTest`。
  · 离线镜像：两张表进 `MirrorFp.specs`（向量 #30/#31，v21 加的三列见 #31 改 / #32，v22 笔记列见 #30 改 / #33），`MirrorApply.livingExercises` 挡掉「题已删、作答还要写」的孤儿。
  · **答对自动下一题**（2026-11-02，同 Mac）：练习页底部上一题 / 下一题中间一个开关，本机记住（prefs `exercise` 的 `autoNext`，默认关），两模式共用。
  只认这一轮刚交的那次：交卷时记下那道题，宿主交回的那一份里它判完了才看对错，对了停 0.8 秒再翻（最后一题不翻）；翻走 / 重做 / 切走标签作废。
  模式2 也由平板自己翻（Mac 不替平板翻），Mac 后来重推同一份不会再触发。
  · **进度显示 + 手机适配**（2026-11-02，同 Mac 侧栏「已做 / 共」，`../../../docs/EXERCISE-PLAN.md §16`）：抽屉 / 书库页习题行尾 `已做/共`
  （`ExGroup.done`，null = 只显示题数，错题本那一支）。模式1 `LibraryStore.exerciseDoneCounts` + `ExDoneSummary` + `ExGroupNode.withDone`（照抄 Mac，
  `ExerciseTest.doneSummaryAndGroups`），答对一道新题只重读这几个数（`refreshDone`）；模式2 读 `exGroups` 可选尾部 `n × u16 done`（`0xFFFF` = 不显示，
  向量 #122）。练习页顶栏 `已做 x / 共 y`（`tries > 0` 现算）+ 系统水平进度条。
  视图宽 < 600dp（手机 / 窄分屏）走紧凑排法（`ExerciseScreen.setCompact`，在根视图 `onMeasure` 里随尺寸切、不重建题目）：「全部重做」收进 ⋯（两个筛选开关 2026-11-10 起单独一行）、
  进度另起一行；底部 `NavRow` 两个按钮等分宽度（≥48dp），一行放不下勾选框挪到上面一行；正文边距 16、选项间距 8 / 最小高 48、列表题号列 40。
  系统栏：`ReaderActivity` 原先只让了顶部，习题页铺到屏幕底、底部按钮压在手势条下 → 改用 `onSystemInsets`（四边，左右并上挖孔）
  经 `ExerciseScreen.setSystemInsets` 给习题页左 / 右 / 下内边距。⚠️ Markdown 笔记页（`md.view`）同样铺到底，底边没让，暂未改。
  · **填空题模式1 可作答（2026-11-04，`../../../docs/EXERCISE-PLAN.md §11` 安卓一轮）**：练习页每空一个输入框（草稿按题暂存、
  回车跳下一空、最后一空回车交卷）；全对得上参考答案（规整规则同 Mac `normalizeBlank`，逐条照抄）→ 直接判对，
  有对不上的 → 亮参考答案、用户点「答对了 / 答错了」自己判（写回那条作答的 `correct` + `judged_by='self'`，
  `LibraryStore.judgeExerciseAttempt`，判错进错题本）；作答 / 判定经 `exercise_attempt` 列随镜像 / 服务器同步回 Mac。
  **主观题模式1 也能作答了（2026-11-10）**：与填空走同一条路（`Exercise.isTyped` / `ExCard.isTyped`）——一个多行输入框当「一格」，
  `answer` 列存**原文**（不是 JSON，`LocalExerciseDeck.typedAnswerString`，同 Mac），一律记成没判、自己判；参考答案几段并成一段 Markdown。
  作答统计多带评语 / 手写标记（`ExAttemptStats.lastFeedback` / `lastHasInk`…）：练习页显示「Agent 评语」，Mac 上手写的那次只提示一句。
  模式2 的填空 / 主观题仍只显示题干（`ExCard.macOnly`，`exDeck` 不发它们的作答数据）；手写（`ink` 列）本端不做。
  · **重做上次做错的（2026-11-10，两模式，`../../../docs/EXERCISE-PLAN.md §21`）**：顶栏开关，规则逐条照 Mac（`Exercise.lastResultWrong`、
  `ExFilter.LAST_WRONG = 4`、`LocalExerciseDeck.applyLastWrongRound` = Mac `startLastWrongRound`、`lastWrongCount`）；与「只看没做过」至多开一个，
  错题本那一支也有。手机（紧凑排法）两个开关在标题下面单独一行（`ExerciseScreen.filterRow`），⋯ 里只剩「全部重做」。
  开着时「全部重做」= 再挑一遍（`ExHost.restartLastWrong`）：模式1 重读库；模式2 协议没改，先发 `exAct` 4 带 `0` 再带 `4`。
  模式2 不知道有几道上次做错的（`ExDeckView.lastWrong = null`），开关一直能点。
  · **题目笔记 + 删题（2026-11-10，只有模式1）**：笔记判完才显示（同解析），「添加笔记 / 编辑笔记」开弹层、点「保存」才写
  （Mac 是页内边写边存，本端没照做）；`LibraryStore.setExerciseNote` 同时改 `updated_at`。列表长按多选 →「删除」，
  🔴 先归档再删：`Trash.deleteExercises`（归档到的题数对不上就不删，同 Mac）。两样都经 `ExHost.canEditNote` / `canDelete` 开关，
  模式2 线格式不带笔记、没有删题动作 → 不显示。插桩测试 `ExerciseStoreTest`（题目行用裸 SQL 造）。
  · **每道题一张草稿纸（2026-11-14，只有模式2，`../../../docs/EXERCISE-PLAN.md §29`）**：`ExerciseScreen` 宿主接了 `onScratchCard` 才有「草稿纸」开关；平时不显示，点了 `scratchSlot` 盖满练习区（关闭键 / 返回键收起）；
  `PadActivity.placeScratchCanvas` 把**原来那块草稿纸画布**（`PadScratch.canvas`）挪进去 / 挪回根上，`PadScratch.exerciseTitle` 非空 = 习题模式（同画板：纸固定）。
  线格式没改：Mac 在平板开着习题页时把 `scratchpads` / `scratchStrokes` 换成眼前这道题的那张（id = 题目 id），平板对不上 id 就盖着「正在打开…」不让写。
  模式1（同日）：`BoardController(exercise = true)` 第二份接在 `ReaderActivity.showExerciseScratch`，工具状态共用 `boardTools`，本机库 `boards()` 滤掉 `group_name = exercise`。
  🔴 别再给习题另做写字区（用户 2026-11-14 否决过：笔架用不了、和草稿纸两套）。
- **模式1 追平 Mac 第二轮（2026-11-10，`../../../docs/TODO.md` 差距清单 F2 / F3 / G1 / G2 / G3）**：
  · **文档分组**（`document.group_name`）：`LibDocument.group`；分段规则只在 `shared/DocGroups.sections`（同 Mac 侧栏：没有分组不分段，
  有则「未分组」在前、其余按名字；`DocGroupsTest`），2026-11-20 起只剩抽屉用。抽屉「书库 → 文档」长按一本书「移动到分组…」（现有 / 新建），长按分组标题改名 / 解散（`WorkspaceActions`）。
  模式2 的 `library` 广播不带分组 → 抽屉照旧一整段。
  · **跳转历史**：规则只在 `shared/JumpHistory`（逐条照 Mac `JumpHistory.swift`，`JumpHistoryTest`），一个 PDF 标签一份（`Tab.jumps`，不落库）。
  🔴 模式1 里凡是「跳到别处」的入口都走 `ReaderActivity.jumpTo`（目录 / 书签 / 搜索）或自己 `record`（跳页、习题原页），别直接 `scrollToPageFrac`，
  否则那一跳退不回来。顶栏 `jumpBack` / `jumpForward`（导航组，直箭头图标；不能退 / 进时灰着），长按 = 整条来路。
  · **全文搜索**：纯逻辑 `shared/TextSearch`（去空白 + 折大小写后找、OCR 命中的页不再报自带文字层、摘要，照 Mac `TextSearch.swift`，`TextSearchTest`）；
  OCR 层用画布里已装好的整本可见行（`PageCanvasView.textLayer()`），自带文字层 `PdfSource.pageText` / `charTopFrac`（与出图共用 `docLock`，
  插桩 `PdfTextTest`）；面板 `local/SearchSheet`（⋯ 里的「搜索」，停手 300ms 才搜、上一轮作废，最多 500 处）。页面上的命中框 = `PageCanvasView.setSearchMarks`
  （只是显示；OCR 层 `OcrTextSelect.clip` 按字符裁，自带文字层 `PdfSource.charRects`，开着扫描页对齐时后者不换算）。
- **扫描页增强（模式1，2026-11-10，`../../../docs/SCAN-ENHANCE-PLAN.md §2.1`）**：⋯「增强扫描页」（`scanEnhance`，按内容哈希记在本机 `ScanEnhancePrefs`）。
  像素算法只在 `shared/ScanEnhance`（纯 Kotlin，不认识 Bitmap；步骤与色调曲线照 Mac `ScanEnhance.swift`，`ScanEnhanceTest`），
  位图那层 `PdfSource.setEnhance` / `applyEnhance`（分条读写，条之间互相看的是**原图**邻居——上一条写回前留一份边距，别改成读已处理的行）。
  🔴 `processStrip` 是逐像素热循环：别在里面建数组 / 用闭包。只作用于 `request` 出的页图，`renderRegion`（节选）不增强。
- **笔记对齐 Mac（2026-10-29，`../../../docs/TODO.md` 差距清单 A 组）**：
  · 高亮 / 选区注解三种画法 `HL_FILL/UNDERLINE/BOX`（payload `style`）+ 注解显式颜色，画法只在 `PadOverlays.drawTextFill`；
  手指点中高亮 → `local/NoteSheets.showHighlight`（换色 / 换画法 / 转批注 / 删除，`PageCanvasView.onFingerTapLate` 排在笔记图钉之后）。
  · 模式1 的笔记编辑器 = `local/NoteSheets.showEditor`（类型 / 标记色 / 画法 / 展开方式）+ 类型管理（`meta.note_types` 整表写回，
  键 `id/name/color_key/icon_name`，新 id 大写）；模式2 仍用 `PadPanels.showNoteEditor`。图钉图标 16 个全在 `NoteTypeIcons`。
  · 气泡正文 = `shared/NoteBubbleText`（自家引擎 `MdTextBlock` 直接画到画布上，两模式共用，2026-12-11 起）：在固定参考字号下排版再整体缩放
  （宽字比不随缩放变，捏合不重排）；超过行数由引擎截断加「…」；公式排版时同步排完。测试 `NoteBubbleTextTest`。
  · 卡片（payload `card`，Mac `NoteCard`）：`NoteBubbleGeom.layout(card=…)`，存的数 × 页宽÷`REF_PAGE_W`(933) 换算，压住图钉就挪开。
  **模式1 能拖（2026-11-10）**：纯函数 `shared/NoteCardDrag`（逐条照 Mac `NoteCardZone` / `NoteCardDrag`，手指的角 / 边命中区比鼠标大：26 / 12dp）；
  手势借拖草稿纸图钉那条路（`LocalCanvasView.fingerPinHit` → `cardDragAt`，过死区才算拖、没过仍是轻点），拖动中只改内存里那条的 `card`，
  松手 `LibraryStore.setNoteCard`（就地改 JSON、先 `pushNoteUndo()`）；笔悬停出来的只读预览不能拖。模式2 没有（线上 `notes` 不带 `card`）。
  · 图片笔记（kind=6，`../../../docs/IMAGE-NOTE-PLAN.md`）：存图 `local/ImageAssets`（同 Mac：四种格式原样、其它 / 超 4096 转 PNG、EXIF 转正）、
  画在 `LocalCanvasView`（图钉 + 气泡 + 缩略图缓存）、截取 = `beginSnip` 拖框 → `PdfSource.renderRegion`（按页重渲染，不截屏）。
  引用计数数 note kind=6 + board_item kind=2（本端解 payload，不用 `json_extract`），开工作区对账 + 清 30 天（回收站引用着的不清）。
- **Markdown 笔记（2026-10-29，`../../../docs/MARKDOWN-NOTES-PLAN.md`）**：可写的只有内建 `Notes/`；Mac 引用的外部目录存的是 Mac 绝对路径，
  服务器工作区里看它的只读镜像（2026-12-01，见下一条「引用目录镜像」），连镜像都没有的只在抽屉里提一句名字。
  纯逻辑 `local/MdNotes`（扫描跳过 `.` 开头与 `trash`、多级树、`[[…]]` 解析次序同 Mac `NoteIndex`、显示用转换：`[[目标|别名]]` →
  `[别名](uniwiki:目标)`，单独一行的 `![[图]]` 画成图）；界面 `local/MdNoteController`（2026-12-14 起整页是引擎的编辑区 `MarkdownView`，边看边改、镜像笔记只读，停手 0.8 秒 / 切走 / 退后台存；
  标题行「⋯」：查找（引擎 `MdFindBar`）、遮住的内容全部显示 / 遮住、两个弹框的开关；弹框 `local/MdNoteEdits`（链接地址、长公式带预览，写回判断是纯函数、JVM 单测 `MdNoteEditsTest`）；
  习题链接前的做题状态 `local/ExLinkMarks`（口径 `Exercise.progress`）；界面测试 `MdNoteEditorTest`，只在 iQOO 跑）；
  标签 docId = `md:<相对路径>`（`TabSet.MD_PREFIX`）；`md_doc` 只当扫描缓存对账。🔴 **只写用户在编辑框里改的**（红线 9），文件已不在就不存；
  删除 = 挪进 `Notes/.trash/`（Obsidian 的回收站目录，两端扫描都跳过），不进 `Trash/`（Mac 不认那种条目）。
- **引用目录的服务器镜像（2026-12-01，`../../../docs/MARKDOWN-NOTES-PLAN.md §26`，↔ Mac `ServerNoteSync.publishMirror / subscribeMirror`）**：
  同步在 `local/server/NoteSync.syncMirror`（完整一轮里，引用源从库里 `meta.note_sources` 只读短连接读：某条路径在平板上是目录 → 发布，否则订阅，
  拉到 `<工作区>/NotesMirror/<源 id>/`，只拉不推）；界面 `MdNotes.scanMirrors` → `MdNoteController.mirrors`，抽屉里每个源一组
  「名字 ↗（服务器镜像，只读）」（`NoteNode.readOnly`：没有「更多」）。镜像笔记的身份 = `MdNotes.MIRROR_REL` 前缀 `../NotesMirror/<id>/<源内路径>`
  （标签 docId 照旧 `md:` + 它）；文件一律走 `MdNotes.file`（别拼 `File(Notes, rel)`：工作区里没有 `Notes/` 时 `..` 解析不了）。
  打开的镜像笔记没有编辑键、顶上写「服务器镜像 · 只读」；存盘 / 改名 / 删除 / Agent 整份替换在 `MdNoteController` 里一律拒绝。
  `[[…]]` 解析表 `MdNotes.Index(scan, mirrors)`：镜像排在内建后面（重名内建优先），另认镜像的源内相对路径。
  Agent 工具（`list_markdown_notes` 等）与全局搜索只看内建 `Notes/`，看不到镜像。
  引用源列表 `meta.note_sources` 同日起跟着同步（`MirrorFp.syncedMetaKeys`，两端都改 `MirrorDiff.mergeNoteSources` 按目录合并、照 Mac 的 JSON 写法输出）；
  老缓存第一次同步以服务器为准：没基线不推（`SyncClient.holdBack`）、拉到就采用（`noteSourcesAdoption`）、一次都没拉到就专门拉一遍（`adoptNoteSources`，
  关闭后那一轮推之前 / 开着时 `ServerSync.adoptNoteSourcesWhileOpen`）；拉到它时 `ReaderActivity.onRemoteRows` 重扫笔记。测试 `NoteSourcesSyncTest`。
- **笔记阅读态（两模式）**：`shared/MdRender` 把整篇交给自家引擎的 `MarkdownStaticView`（2026-12-11 起，`../../../docs/ANDROID-MDCORE-PLAN.md` S1）：
  callout、引用里的块公式、表格（含合并单元格）、`==高亮==` 都由引擎画、和 Mac 一致；```anim 是引擎的自定义块（`AnimBlockView`）；
  图一律异步，到了用 `reloadImages`；点链接给宿主的仍是 `uniwiki:` / `uniimg:` 显示用链接（`MdDisplay`）。测试 `MdRenderTest`。
  这套配置（图、点链接、`[[…]]`、anim 块、遮住的内容）在 `MdRender.wire`，笔记编辑区也用它。遮住的内容（`hideContent`）只读视图、习题、Agent 回复、笔记都开着；
  页面上的文字批注气泡也开（引擎 v0.47.0 `MdTextBlock.tap`：`NoteBubbleText.layout(hide = true)` / `tap`，点在气泡正文上先认小眼睛，`PageCanvasView.noteEyeTap`；
  测试 `NoteBubbleTextTest.hiddenContentOpensWithATapOnTheEye`）；图片说明的气泡不开（照原文显示）。
  Agent 回复同一种视图，流式碎片经 `shared/MdStream` 按 80ms 并流（测试 `MdStreamTest`）。
- **模式2 显示高亮 / 选区批注底色（2026-11-15）**：Mac 的页图只画 PDF，这一层平板自己画：收 `marks`(0x64，`../../../docs/PROTOCOL.md §4.11`)
  → `PadActivity.onMarks` → `setTextFills`（共用的 `TextFill` / `PadOverlays.drawTextFill`），透明度口径同模式1 读库那段。
  批注带 `noteId`（框选挪动时底色跟着图钉走）；高亮不填 `highlightId`，模式2 点中高亮没有操作面板。
- **阅读理解 / 完形填空 + 题目上的高亮（2026-11-16，模式1，`../../../docs/EXERCISE-PLAN.md §32`）**：文章在每道题的 payload（`ExPassage`，完形填空的空 `{{21}}`），
  `ExerciseScreen.practiceSplit` 宽 ≥ 820dp 文章在左、否则在上；点文章里的 (21) 跳题（按点到的字认）。高亮 = v27 `exercise.marks`（`ExMark` ↔ Mac `ExerciseMark`，
  按显示出来的文字 + 第几处记），判完后正文可长按选中、菜单多「高亮 / 去掉高亮」（`shared/exercise/ExMarks`），`ExHost.canMark` / `setMarks` 只有模式1；
  模式2 由 Mac 把文章拼进题干发过来，没有高亮。MirrorFp 向量 #40（v27 `marks` 列，#30/#33/#35 随列规格变）。
  · **不关联 PDF 的题 + 分组**（2026-11-16，`../../../docs/EXERCISE-PLAN.md §33`）：`document_id` 为空、章节路径第一级 = 分组名；范围里占一个固定的
  「文档 id」`ExScope.LOOSE_ID = "-"`（同 Mac `ExerciseScope.looseId`，`documentId` 对这一支返回 null，原样的用 `ownerId`）；抽屉里每个分组一行、排在书后面
  （`ExGroupNode.looseGroups`）。本端能看能练，解除关联 / 移到分组 / 改名只在 Mac。🔴 **删 PDF 不删题**：`Trash.deleteDocument` 归档后先
  `LibraryStore.detachExercises` 再删行；`MirrorApply.write` 删文档前先把题摘下来（否则作答被外键级联删掉、还会同步出去）。
- **清除做题记录（2026-11-15，模式1，`../../../docs/EXERCISE-PLAN.md §31`）**：列表多选操作条 + 练习页 ⋯；`ExHost.canClearRecords` / `clearRecords`，
  `Trash.clearExerciseAttempts`（先归档再清，书上的作答留着，错题本重算），库层照抄 Mac。
- **模式2 阅读 Markdown 笔记（2026-11-14，只读，`../../../docs/MARKDOWN-NOTES-PLAN.md §21`）**：Mac 标签是 Markdown 笔记时收 `mdNote`（0x63，`../../../docs/PROTOCOL.md §4.10`），
  界面 `pad/PadMdReader`（盖在页面视图上，没收到过正文才显示老的空状态 `mdEmpty`）；图片按 sha 走 `/image?h=`，与画板的图共用 `BoardImageFetcher`。
  显示用的解析 `shared/MdDisplay` 与阅读态排版 `shared/MdRender` 两模式共用（原在 `local/MdNotes` / `MdNoteController`，`MdNotes.linkTarget` 转调过去）。
- **笔记里的分步演示 ```anim（2026-11-14，`../../../docs/ANIM-BLOCK-PLAN.md §11`）**：模式1 Markdown 笔记阅读态里，```anim 块（`MdNotes.Segment.Anim`）
  画成能逐步播放的 `shared/anim/AnimBlockView`（画布 + 上一步 / 播放 / 下一步 / 进度条，点画布 = 下一步）。编辑态照旧是文字。
  `shared/anim/` 是 Mac `Sources/Anim/` 的 Kotlin 版：`AnimText`（解析）/ `AnimKits`（一行套件）/ `AnimEngine`（执行 + 链表树图表竖式指针）/ `AnimBTree`（B 树元素，§17；本端状态就地改，每个动作先校验完再动手）
  逐条照抄，🔴 **同一算法两份实现**，跨端向量 `../../../spike/anim-vectors.txt`（Mac `spike/anim-vectors.swift` 生成，本端 `AnimVectorsTest` 逐行比：
  展开后的文字、报错原文、每一步的状态摘要）——改了 Swift 的解析 / 套件 / 执行，重生成向量、这边跟着改到测试过。
  `AnimLayout`（布局）/ `AnimPainter`（插值绘制）规则照抄、坐标不进向量（两端字体不同），观感真机看。颜色只走语义色（新加 `anim_new` 橙）。
  整块按 `AnimBlockView.SCALE`（1.3）放大画：演示正文 12 ≈ Mac 的点，原样在平板上比笔记正文（16sp）小一号（用户 11-14 报字小）。
  🔴 `TextPaint(...).apply { }` 里别写裸 `density`——`TextPaint` 自己有个 `density` 字段（默认 1），会先认它，字小好几倍（11-14 踩过）。
- **回收站 + 定时备份（2026-10-29，`../../../docs/BACKUP-PLAN.md`）**：`local/Trash`（目录名 / manifest 键 / 时间格式与 Mac 同，Mac 代码实测能恢复本端建的条目）
  + `local/store/TrashStore`（快照**单独开库**逐行复制，不用 ATTACH——本端主库 WAL 连接池里 ATTACH 只挂在一条连接上）+ `local/TrashSheet`。
  🔴 先归档再删（红线 11）：删画板、删文档（抽屉长按，`WorkspaceActions`）都走 `Trash.delete*`，归档失败就什么都不删。
  备份 `local/Backups`：`library-yyyyMMdd-HHmmss.sqlite`（本地时间）、稀释规则逐条照抄 Mac（`BackupsTest` ↔ `../../../spike/backup-retention-test.swift`）；
  还原 = 存还原点 → `closeWorkspace { … }` 等连接真关（`StoreQueue.close(then)`）→ 换库连 `-wal/-shm` → 重新打开。
- **连接服务器（S3 第一轮，2026-10-29，`../../../docs/SERVER-MODE-PLAN.md §13.7`）** 全在 `local/server/`，照 Mac 的 S2 做：
  · 线格式 `SyncWire`（↔ `../../../Sources/Sync/SyncWire.swift`，契约 `../../../docs/PROTOCOL.md §9`）+ 一行的读写 `SyncRows` + 客户端算法 `SyncClient`
  （↔ `../../../Sources/Sync/SyncClient.swift`，逐条照抄；冲突规则不另写，复用 `local/mirror/` 的 `MirrorDiff` / `MirrorApply`，基线沿用 `sync_base`）；
  `ServerClient`（OkHttp，阻塞，**一律不走代理**，`Cancel` 断开正在飞的请求）、`ServerAccounts`（连过的服务器，本机 prefs）、
  `ServerSyncIO`（一轮 / 建缓存 / 上传 / 下 PDF，纯 IO）、`ServerSync`（时机与状态）、`ServerUi`（几块界面）、`ServerDiscovery`（`_unireader-srv._tcp`）。
  · 有 `meta.srv_url` = 服务器工作区。**时机**：打开前**只拉**（`ServerSyncIO.openRound`，2026-11-21 用户定：原先打开前完整一轮，整库扫描 + 笔记文件
  要 2.5～3 秒、常常等满 3 秒被取消；现在只拉 → 应用 → 补图片 / 网页文件）。启动页 `openWorkspace` 与阅读界面开库前各最多等 3 秒，超时照常开本机这份；
  启动页刚同步过 60 秒内阅读界面不再同步，启动页那一轮还在跑就接着等它。本机没推的改动打开后由**另一条只读连接**在后台整库扫描找出
  （`ServerSyncIO.unpushedRows` → `SyncDirty.putBack`，不占库队列）再推；笔记文件、补拉也在打开后（`watch`）。关掉工作区那一轮仍是完整一轮。
  每轮写一行分步计时日志（`UniReader/Server`「打开前只拉 / 完整一轮 共 …ms：开库 · 找改动 · 推 · 拉 · 应用 · … · 笔记文件」）；阅读界面开着时（`ServerSync.sessionStart`，**S4 起能收了**，`../../../docs/SERVER-MODE-PLAN.md §13.12`）：
  · **推**：**停手满 2 秒**（至少隔 5 秒；每分钟兜底；`onPause` 不等停手马上推）才找改动推，基线逐行写不开事务。
    **只查改过的行**（2026-11-21，`SyncDirty`）：会话开头在主连接上挂 TEMP 触发器，参与同步的表 + OCR / 图片 / 对齐 + `sync_base` 每写一行记进
    `temp.sync_dirty`（行 id + 写入时刻）；找改动只对这几行算指纹（`SyncClient.localChanges(db, folder, dirty)`，结果与整库扫描逐字节相同，`SyncDirtyTest`），
    停手按记下的写入时刻算、满 2 秒那一刻就查（`Session.wake`），不再要求两次推送隔 5 秒（`MIN_PUSH_MS` 只留给整库扫描）。
    会话开头、触发器丢了时整库扫描一次；开库前那一轮刚完整做完（`freshRound`）就不扫。阅读界面开库前若启动页那一轮还在后台跑，**接着等它**、不取消重来
    （原先两轮各 3 秒多，打开要七秒半）。整库扫描本身 2026-11-21 也提速了：`MirrorFp.fingerprint` 复用摘要对象、查表转十六进制
    （原先每行 8 次 `String.format`，占了七八成），`MirrorStore.fingerprints` 只读指纹用得到的列——301 工作区 2.8 万行 3.1 秒 → 1.3 秒，指纹逐字不变；
    没推成把这批行放回记录。拉取 / 补拉写的行 `SyncDirty.settle` 成「不算用户在写」。没挂上触发器 → 退回原来的 `total_changes()` + 整库扫描。
    🔴 触发器体里只许「先删再插 / 不在才插」：外层语句带 `OR ABORT` 之类冲突策略时会顶掉触发器里的 `OR REPLACE`，一冲突连用户的写入一起失败。
  · 🔴 **开着 WAL 的库，`total_changes()` / TEMP 表一律在事务里读**（`Db.totalChanges()`、`SyncDirty` 每个函数都自己开事务）：安卓给它配的是连接池，
    写入走主连接，事务外的单条 SELECT 会落到池里的只读连接上——`total_changes()` 永远是 0、TEMP 表根本不存在。2026-11-21 服务器工作区开着时平板写的笔迹
    **一笔都不推**（关掉工作区那一轮才推上去）就是这个；`SyncDirtyTest.主连接上读total_changes看得见写入` 在真机上量到「主连接 0→1，直接 SELECT 0→0」。
  · **收**：`watch` 线程挂着等服务器通知（`ServerClient.waitForChange`，长轮询 `GET wait`，`../../../docs/PROTOCOL.md §9.6`，最多 25 秒一轮）；有动静 →
    网络线程 `SyncClient.fetchPulled` 攒齐所有页 → 在**库队列**上 `applyPulled` + 记修订号（和用户自己的写入排一条队，内存快照对得上）→ 主线程回调
    `ReaderActivity.onRemoteRows`：按受影响的表刷新书库 / 画板 / 习题，开着的文档 `reloadStrokes` / `reloadNotes` / `reloadImageNotes`（库队列先进先出，读到的是应用之后的状态）。
    与推送互斥（`pushing` / `pulling`）；出错退避重试（5 秒起、最多 60 秒）；服务器程序太旧（`wait` 不带说明的 404 / 405，`Failure.isUnsupportedRoute`）→ 不再挂、退回只推。
  · **2026-11-10 收尾（`../../../docs/SERVER-MODE-PLAN.md §13.13`）**：开着的画板 / 练习页跟着拉到的行重读（`BoardController.reloadFromRemote` /
    `ExerciseController.reloadFromRemote`）；删得太多先问（`SyncDeleteGuard` ↔ Mac `Sources/Sync/SyncDeleteGuard.swift`，状态 `NeedsConfirm`，抽屉「书库 → 文档」表头下同步那一行点一下确认）；
    **笔记文件同步** `NoteSync`（↔ Mac `SyncNotes.swift` + `ServerNoteSync.swift` 的内建 `Notes/` 那一半，判定表 `NoteSync.decide` 逐行照抄、`NoteSyncTest`；
    基线 `UniReader/note-sync.json`；完整一轮接在 `ServerSyncIO.closedRound` 后面，开着时 `ServerSync.noteSaved` → 只推、`watch` 见笔记修订号变了 → 完整一轮，
    `MdNoteController.unsavedSyncPaths` 里那篇绕开）。🔴 红线 9 照旧：冲突时两份都留，别处删了的挪进 `Notes/.trash/`。
    引用目录镜像 2026-12-01 补上（上面「引用目录的服务器镜像」一条）；网络操作经接口 `NoteSync.Remote`（`ServerClient` 实现，`NoteSyncTest` 用内存假服务器）。
    启动页长按服务器上的工作区 = `ServerUi.workspaceMenu`（下载到本机 / 重命名 / 从服务器删除，删除确认两次、本机那份不动）。
  · 🔴 **要当成单个文件传出去的临时库别开 WAL**（`Db.open(file, wal = false)`）：开着 WAL 时安卓配的是连接池，之后 `PRAGMA journal_mode=DELETE`
    必报 `database is locked`——「上传到服务器…」从写出来起就因此一直失败，2026-11-10 端到端测试第一次真跑才发现（`ServerSyncE2ETest` 现在三条全过）。
  · **同步冲突报告（2026-12-01，`local/server/SyncConflicts`，↔ Mac 工作区菜单「同步冲突（N）…」/ `ServerSyncCoordinator.conflicts`）**：
    来源 ① 推送回应的 `conflicts`（`fromPush`）② 拉取三方判定的冲突（`SyncClient.PullReport.conflictList` → `fromPull`，`Side.SOURCE` = 服务器那份）
    ③ 笔记正文冲突副本（`NoteSync.Report.conflictPairs` → `fromNoteCopy`；Mac 只写日志）。挂在 `ServerSyncIO.openRound / closedRound`、
    `ServerSync` 开着时的推送记基线 / 拉取应用 / 补拉 / `pullNotes` 这几处，**都在库还开着时**查好「哪本书 / 哪篇笔记」（`SyncConflicts.label`）一起存下。
    存 `<工作区>/UniReader/sync-conflicts.json`（本机私有，不进库不同步，最多 200 条；Mac 只放内存，平板进程随时被收所以落盘）。
    界面在 `WorkspaceActions`：抽屉同步那一行（及顶栏同步键的提示）末尾「N 处同步冲突（点这里看）」= 没看过的条数，点一下 = `showConflicts`
    （删得太多要确认时仍先弹确认）；工作区「更多」里有记录就多一项「同步冲突（N）…」。报告新的在上、每条一句人话 + 时间（没看过的标「新」），
    打开即把显示的记成已读，「清除已读」清掉它们；记下 / 看过 / 清除都经 `ServerSync.notifyListeners` 让抽屉那一行跟上。
  · 没做：草稿纸内容不实时更新。
- **选区批注的图钉位置（2026-11-10）**：payload 可选键 `pin: [x, y]`（页内归一化的图钉中心，Mac 上拖图钉写的；`anchor` / `rects` 含义不变）。
  本端只读：`TextNotePayload.pin` → `TextNote.pin` → `PageCanvasView.noteViewPos`；框选挪 / 缩放选区批注时 `TextNotePayload.mapPin` 让它跟着走。模式2 线上没有。
  · **后台下载 PDF（2026-11-04，`PdfDownloadService`）**：阅读界面点「从服务器下载」走**前台服务**（`dataSync` 类型 + 通知），退到后台 / 锁屏照下，
    通知显进度、带「取消」（取消 = 全部停）；连着点几本排队下、同一篇重复点并成一份；下完各界面照常回调（界面已死就丢弃）。小 PDF 自动预取仍走普通线程、不经这里。
    文案 `srv_dl_*`（strings 两份）；33+ 通知抽屉显示要 POST_NOTIFICATIONS（点下载会先弹授权，不授予照下、只是通知抽屉里看不到）。
  阅读界面关库之后完整一轮（`closeWorkspace` → `ServerSync.workspaceClosed`）。
  🔴 **阅读界面开着它的时候不跑完整一轮**（另一条连接写用户数据，内存里的笔迹快照就对不上了）——`prepareToOpen` / `syncNow` 见到开着的会话只叫它推一次；
  还原备份关库时不同步（`closeWorkspace(syncAfter = false)`，要换库文件）。完整一轮之后后台下小 PDF（默认 ≤50MB，只写 `location`）。
  · 缓存放 `/storage/emulated/0/Documents/UniReader/Servers/<主机-端口>/<名字>.unrd`；入口：启动页「本机工作区」页「连接服务器…」+ 每台服务器一段
  （2026-10-29 用户定放这一页）；抽屉「书库 → 文档」表头「工作区操作」：「上传到服务器…」（原文件夹就地成为缓存）/「立即同步」/「变回本地工作区…」（只给不在缓存目录里的；这两样做完关了再开工作区，`reopenWorkspace`）；
  没下载的书在抽屉行尾标「未下载」，点开问要不要下载。离线副本与服务器工作区互斥（副本不能上传、有借出不能上传、服务器工作区不再做副本）。
- **安卓 Agent（模式1，2026-11-15，`../../../docs/ANDROID-AGENT-PLAN.md`）** 全在 `local/agent/`：`AgentConfig`（地址 / Key / 模型，本机、Key 经 Keystore 加密）、
  `AgentEngine`（Koog 的 OpenAI 兼容客户端 + 自己的工具循环）、`AgentTools`（`AgentHost` 宿主接口 + 第一批工具，名字参数照 Mac MCP）、`AgentPanel`（阅读界面右侧一栏，或可拖动 / 改大小 / 收起的悬浮小窗，§9.1；位置按比例记在 prefs `agent`）。
  🔴 工具只经 `AgentHost`（`ReaderActivity.agentHost`）碰阅读界面，读写库经 `StoreQueue.read`；新工具别直接摸 Activity 字段。
  记忆读写 `LibraryStore.agentMemories` / `upsertAgentMemory`（SQL 照抄 Mac）；对话记录 `insertAgentTurn` / `agentTurns` / `recentAgentConversations`（面板一轮答完记一行）。
  Agent 上下文 `agentContexts` / `upsertAgentContext`（工具三个 + 面板 ⋯ 菜单存 / 带上，文字规则 `AgentContextText` 照 Mac）。
  全工作区搜索 `local/search/`：`SearchText` 逐条照抄 Mac `Sources/Search/SearchText.swift`（🔴 两份实现，`SearchTextTest` ↔ `../../../spike/search-test.swift`），
  `WorkspaceSearch` 现场取内容、不建索引，PDF 的 OCR 块按 hash 缓存在进程里。
  **语义一路**（2026-11-16，`../../../docs/SEMANTIC-SYNC-PLAN.md §4 / §8.2`）：本端**不算块向量**，块向量是 Mac 算好经服务器同步来的，按块正文 SHA-256 认
  （`SearchChunk.hashHex`）——🔴 所以 `SearchText` 切块与 Mac 差一个字就查不到（不会挂错，只是 `matched` 变少）。只算查询向量（`QueryEmbedder` + `EmbedNative`），
  纯规则 `Semantic`（量化 / 排序 / 融合，`SemanticTest`）；缓存与拉取 `SemanticVectors`（`noBackupFilesDir/search-vec/`，派生数据），`ServerSync` 一轮结束后调；
  模型文件 `EmbedModel`（外部私有目录 `models/`）；设置 `SemanticSearchSheet`（Agent 面板 ⋯「搜索设置…」）。只对服务器工作区。
  日程工具（`local/schedule/Schedule.kt` 纯规则 + `LibraryStore` 日程一节，SQL 照 Mac；删除走 `Trash.deleteSchedule`）。
  习题工具（列题 / 读作答 / 批改 / 打开 / 清除做题记录，后者走 `Trash.clearExerciseAttempts` 先归档）：作答一页 `LibraryStore.exerciseAttemptPage`（SQL 照 Mac），批改 `judgeExerciseAttempt(by = "agent", feedback)`，
  停在某道题 `ExerciseController.focus`。改批注 `update_annotations` 只动 payload 里要改的键。
  删除（`delete_annotations` / `delete_memory`）只经 `Trash.deleteAnnotations` / `deleteAgentMemories`：先归档、条数对上才删（红线 11）。插桩测试 `AgentEngineTest`（假 SSE 服务，不要 Key）+ `AgentToolsTest`（真工作区 + 假宿主）。
  写入：批注 / 高亮写进开着的那篇走 `LocalCanvasView.writeNotesExternally`（先进撤销栈，同界面新建）；`edit_markdown` 改的是编辑器里的字
  （`MdNoteController.liveText` / `applyExternalText`，用户没存的输入保留），规则 `MdEdit` 逐条照 Mac `MCPMarkdownText`（`MdEditTest`）。
- **自建目录 + 回顾点（2026-11-26，`../../../docs/TOC-REVIEW-PLAN.md §6`）**：note kind=7 / 8（不改表），库层 `LibraryStore` 一节、界面全在 `local/TocReviewController`
  （抽屉目录页「自建目录 ⌄」一行 + 长按自建条目、抽屉「回顾」页签 `ReaderDrawer.buildReviews`、页左缘回顾点 `PageCanvasView.setReviewMarks`）；
  生效目录 = 自建优先（`effectiveToc`，`pushDrawerToc` 的去重键带上它）。Agent 五个工具同 Mac。🔴 删除走 `Trash.deleteAnnotations`（先归档）。
- **网页（静态 HTML 课件，2026-11-19，`../../../docs/WEB-DOC-PLAN.md §9`）** 全在 `local/web/`：`WebAssets`（文件层 `Web/<sha256>` + 清单，逐条照 Mac
  `Sources/Store/WebAssets.swift`）、`WebKV`（`window.unireader` 的读写规则，照 Mac `WorkspaceManager.webKV`）、`WebPageController`（整页：`WebView` +
  `shouldInterceptRequest` 从 `Web/` 读，地址 `https://<id>.unireader-web.invalid/…`，注入脚本 `WebBridge`）。标签 `web:<id>`；表 `web_doc` / `web_kv`。
  🔴 `addJavascriptInterface` 对页面里所有框架可见：调用必须带注入脚本里的随机口令，别去掉这道检查。同步补文件在网络线程做（`ServerSync.pullWhileOpen`），别挪进库队列。
- **手机小屏（2026-11-20，`../../../docs/ANDROID-STANDALONE-PLAN.md §17`）**：窄屏 = `Ui.isCompact`（`screenWidthDp < 600`），平板排法不动。
  · **书库页（`LibraryActivity`）同日整个去掉**（用户：「打开就是工作区」）：启动页点工作区直接 `ReaderActivity.start(dir, "")`，没有标签 = 留在工作区、
  打开抽屉书库（`showNoTabs`，关掉最后一个标签也是）；原书库页的操作在 `local/WorkspaceActions`（写库走阅读界面的队列），入口是抽屉「书库 → 文档」
  表头（添加 PDF / 工作区操作 / 同步状态一行）与长按（书：改名 / 分组 / 删除；分组标题：改名 / 解散）。「+」选择框 = 文档 / 画板 / 网页 / 笔记（按目录折叠）/ 添加 PDF。
  · 抽屉文档分组能收起（`Ui.foldHeader`；状态 `local/LibFoldState`，prefs `libFolds`，键 `DocGroups.foldKey`）。
  · 下载弹层「取消下载」只停这一本（`PdfDownloadService.cancel`）、「后台下载」收起照下；回调 `(ok, hidden)`。
  · 标签栏窄屏排法 `[📁⌄] │ [当前那篇] [N] +`（`DocTabsBar.compact`，按条宽 `onSizeChanged` 切），点开 `shared/TabOverview` 卡片总览；
  宿主给 `TabInfo`（图标 + 小字）、`thumbOf`、`beforeOverview`（模式1 `captureThumb` 用 `PixelCopy` 截顶栏以下），返回键先 `tabsBar.closeOverview()`。
  · 抽屉「书库」二级页签 `libSub`（文档 / 画板 / 笔记 / 网页，只列宿主设过的几类）；`pageKind` 的 `KIND_BOARD / NOTE / WEB` 让抽屉直接停对应那类。
- **快速打开（2026-12-14，`../../../docs/QUICK-OPEN-PLAN.md §10`，同 Mac ⌘P）**：「打开文档」弹层（工具栏「打开另一篇」、标签栏「+」）
  = `local/QuickOpenSheet`：顶上搜索框（`Sheet.header`，不随列表滚）；没输入列「最近打开」5 条（文件按库里 `last_opened_at`；笔记是 `md_doc`，
  `MdNoteController.open` 记）+ 原来的整份列表（`ReaderActivity.fillDocPickerBrowse`）；输入了 = 分组结果（最佳匹配 / PDF / 笔记 / 画板 / 网页 / 习题，
  每组 5 条、「显示全部」展开，输入法「前往」= 打开第一条）。条目由 `ReaderActivity.quickOpenEntries` 给，习题各组 `ExerciseController.quickOpenGroups`
  （章节那一级只比章节名、书名只缩小范围，同 Mac）。匹配 `shared/QuickOpenMatch`（与 Mac 同款，见 PITFALLS「同款算法」），拼音 `shared/Pinyin`
  （系统 ICU「Han-Latin」，逐字转、进程内缓存；第一次加载转写表要几百毫秒，所以规整在后台做）。
  还没接：目录项、单道题、正文命中（Mac 有）。
- **检查更新（2026-12-01，用户定「只给跳转、用户自己下载安装」）** 全在 `update/`：`UpdateCheck`（纯函数，JVM 单测 `UpdateCheckTest`：
  附件名 `UniReader-android-<版本>.apk` 取版本、点分数字逐段比较、release 说明挑中文 / 英文那段——先认 `<!-- lang:zh/en -->` 标记，再认「中文 / English」标题行，
  再按空行分段看有没有汉字，都不行整段显示；24 小时节流判定）+ `UpdateChecker`（OkHttp 匿名 `GET api.github.com/repos/Unireader/uni-reader-android/releases/latest`，
  超时 10 秒、`User-Agent: UniReader-Android`，`org.json` 解析；prefs `update_check`：`last_check_ms` / `skip_version`）。
  入口：启动页 `onCreate` 自动查（每 24 小时最多一次、发请求就记时间、失败静默、跳过的版本不提示）+ 版本号旁「检查更新」（不节流、不看跳过、结果都有一句反馈）。
  弹窗走 `Sheet`：标题「发现新版本 x.y.z」+ 说明（限高可滚）+「跳过这个版本 / 以后再说 / 去下载」；「去下载」用系统浏览器开 release 的 `html_url`
  （只认 `https://github.com/` 开头，否则开 `releases/latest`）。App 里不下载、不申请安装权限。
- UI 是**经典 View，零 Compose 依赖**：语义色板（深浅两套）+ `shared/Ui.kt` 设计系统 +
  `shared/TopBar.kt` 两模式共用顶栏 + `shared/Sheet.kt` 统一弹层。
- **图标是生成物**：`res/drawable/ic_*.xml` 全部由 `tools/icons/gen.py` 一份几何源码生成，
  **不许手改 XML**（改了下次生成就没了）。加/改图标 = 改 `gen.py` 里的 `ICONS()` 再重跑。
  规格：24 画布 / 内容活动区 20 / 描边 1.8 round / 只有圆点这类元素允许填充。
  生成前逐个量 bbox，超出安全区、重心偏出 12±0.4、尺寸不在区间、或与代码里的
  `R.drawable.ic_*` 引用对不上（画了没人用 / 用了没画 / res 里有手工残留），**当场报错不写盘**。
  **App 图标不归 `gen.py` 管**（2026-10-10，复用 Mac 图标）：`res/mipmap-anydpi/ic_launcher.xml`（自适应图标）+
  `res/drawable/launcher_background.xml` / `launcher_foreground.xml`，几何照抄 `../../../design/icon/UniReader-icon.svg`
  （换算写在 foreground 文件头），Mac 图标改了这里手动同步；文件名刻意不用 `ic_` 开头，免得被 `--check` 当成手工残留。

