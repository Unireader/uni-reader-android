package com.xvan.unireader.local

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.xvan.unireader.Launcher
import com.xvan.unireader.R
import com.xvan.unireader.local.exercise.ExScope
import com.xvan.unireader.local.store.BoardNote
import com.xvan.unireader.local.store.Iso
import com.xvan.unireader.local.store.LibDocument
import com.xvan.unireader.local.store.LibInkLayer
import com.xvan.unireader.local.store.newBoardId
import com.xvan.unireader.local.store.LibraryStore
import com.xvan.unireader.local.store.ScratchPad
import com.xvan.unireader.local.store.NoteTypeDef
import com.xvan.unireader.local.store.StoreQueue
import com.xvan.unireader.local.server.ServerSync
import com.xvan.unireader.local.server.ServerUi
import com.xvan.unireader.local.server.SyncClient
import org.json.JSONObject
import com.xvan.unireader.local.store.LibImageNote
import com.xvan.unireader.local.store.LibImage
import com.xvan.unireader.local.store.toUiLayers
import com.xvan.unireader.shared.BookmarkItem
import com.xvan.unireader.shared.CanvasMargin
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.DocTabsBar
import com.xvan.unireader.shared.LibItem
import com.xvan.unireader.shared.MODE_ERASE
import com.xvan.unireader.shared.MODE_LASSO
import com.xvan.unireader.shared.MODE_NOTE
import com.xvan.unireader.shared.MODE_PAGE
import com.xvan.unireader.shared.MODE_TEXT
import com.xvan.unireader.shared.NOTE_TAP
import com.xvan.unireader.shared.NewBoardSheet
import com.xvan.unireader.shared.PadConst
import com.xvan.unireader.shared.PalmSettings
import com.xvan.unireader.shared.PadPanels
import com.xvan.unireader.shared.StylusGameMode
import com.xvan.unireader.shared.StylusSideKeys
import com.xvan.unireader.shared.PageCanvasView
import com.xvan.unireader.shared.ReaderDrawer
import com.xvan.unireader.shared.RefWindow
import com.xvan.unireader.shared.ScanAlignTable
import com.xvan.unireader.shared.ScratchCanvas
import com.xvan.unireader.shared.QuickOpenMatch
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Stroke
import com.xvan.unireader.shared.HL_FILL
import com.xvan.unireader.shared.TextFill
import com.xvan.unireader.shared.TextNote
import com.xvan.unireader.shared.TocItem
import com.xvan.unireader.shared.TopBar
import com.xvan.unireader.shared.Toolbox
import com.xvan.unireader.shared.Ui
import com.xvan.unireader.shared.onSystemInsets
import com.xvan.unireader.shared.runInBackground
import com.xvan.unireader.shared.setTextIfChanged
import com.xvan.unireader.shared.showAlert
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 模式1 的阅读界面：本机 Pdfium 出图 + `LocalCanvasView`（与模式2 同一套几何/手势）。
 *
 * **它是「一个工作区」的界面，不是「一篇文档」的界面**（2026-08-05 起，见
 * `ANDROID-STANDALONE-PLAN.md §13`）：一条标签页栏可以同时开着这个工作区里的多篇 PDF，
 * 栏最左的工作区芯片可以整组换到另一个工作区。**标签页组属于工作区**——切走时整组收起、
 * 切回来原样恢复（存在 [TabSet]，只存开着哪几篇，进度照旧在库里）。
 *
 * 三条由此定下来的架构约束：
 * - **一个工作区一个库**：`library.sqlite` 只开一份，全部标签页共用同一条 [StoreQueue]
 *   （§9.2 单写者；同时开两个库还会各挂一份 WAL）。切工作区 = 关掉这一份再开另一份。
 * - **懒装载**：标签页只有被激活过才装载（Pdfium 开文档 + 读**全部**页尺寸表 + 读笔迹，
 *   几百页的文档是秒级）。没装载的标签页在内存里只有 id 和标题。
 * - **LRU 保活 [MAX_LIVE] 篇**：装载过的留着（切回来是瞬间的），超出就把最久没看的那篇卸掉；
 *   退到背景的那几篇页图只留视口那几页（[PageCanvasView.trimToVisible]）并把 Pdfium 缓存缩额
 *   （[PdfSource.setForeground]），否则三份各按堆的 1/3 分配必然 OOM。
 *
 * 进度**双向续接**（`§11.3`）：打开时按 `document` 的四列复原（先缩放再滚——顺序反了 offY 还是
 * 旧的，滚到的位置会偏），切走标签页/退出/切后台时写回。**卸载再回来也照样复原**——进度在卸载前
 * 已经落库，重新装载时就是一次普通的打开。
 *
 * 打开的那一串 I/O 全在后台（§9.5），且**分两跳**：先在库队列上读文档行/路径/笔迹，回到主线程再
 * 甩给 [Bg] 开 Pdfium。不合成一跳是因为开 PDF 是这里最慢的一步，压在库队列上会连带堵住别的
 * 标签页的落笔与进度写入。
 */
class ReaderActivity : Activity() {

    companion object {
        const val TAG = "UniReader/Reader"
        const val EXTRA_WORKSPACE = "workspace"
        const val EXTRA_DOC_ID = "docId"

        /** 进度落库节流：滚动上报是 16ms 一次，直接写库等于一秒几十次事务 */
        const val SAVE_INTERVAL_MS = 2000L
        /** 退出工作区：两次返回的最长间隔（ms） */
        const val BACK_EXIT_MS = 2000L

        /** 标签页数量上限。再多就成了"栏上找不到那一篇"，且每篇都占一份库读写的份额 */
        const val MAX_TABS = 8

        /** 同时保活（装载着）的标签页上限，见类注释里的内存账 */
        const val MAX_LIVE = 3

        /**
         * @param documentId 要打开/切到的那一篇；空串 = 只开工作区（恢复上次的标签页，一个都没有就摆出抽屉的书库）。
         *   工作区与当前开着的不同 = 顺带切工作区。
         *
         * 2026-11-20 起启动页点工作区直接到这里（书库页去掉了，用户：「打开就是工作区」），返回键回启动页。
         */
        fun start(ctx: Context, workspaceDir: File, documentId: String) {
            ctx.startActivity(
                Intent(ctx, ReaderActivity::class.java)
                    .putExtra(EXTRA_WORKSPACE, workspaceDir.absolutePath)
                    .putExtra(EXTRA_DOC_ID, documentId)
                    // 已经开着就把这个实例调到前台走 [onNewIntent]（加一个标签页 / 切工作区），别叠第二个实例——
                    // 标签页的画布、Pdfium 句柄、库队列全在实例里，叠一个等于同一个库开两份。
                    // 用 REORDER_TO_FRONT 而不是 CLEAR_TOP：栈底的启动页要留着，返回键才回得去。
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    /**
     * 一个标签页。**[canvas]/[pdf] 可能为 null**：没装载过、或被 LRU 卸掉了（见类注释）。
     * 那时它在内存里只剩 [docId] 与 [title]，重新激活时按库里的进度整份装回来。
     */
    private class Tab(val docId: String, var title: String) {
        /** 跳转历史（后退 / 前进，同 Mac；不落库，关标签就忘）。只有 PDF 标签用。 */
        val jumps = com.xvan.unireader.shared.JumpHistory()
        /**
         * 画板笔记标签（`../docs/BOARD-NOTE-PLAN.md §5`）：[docId] 存成 `board:<id>`（[TabSet.BOARD_PREFIX]），
         * 于是标签页组的存取、「已打开」判定这些按 docId 走的地方一行不改就认得它，也不会与文档 id 撞。
         * 画板标签**没有** [canvas]/[pdf]：整页是 [BoardController] 那块 `ScratchCanvas`。
         */
        val isBoard: Boolean get() = TabSet.isBoard(docId)
        val boardId: String get() = TabSet.boardIdOf(docId)

        /**
         * 习题标签（`../docs/EXERCISE-PLAN.md §10.2`）：[docId] 存成 `ex:<范围键>`（公用）/ `exs:<范围键>`（单独开的），
         * 同画板一样没有 [canvas]/[pdf]：整页是 [ExerciseController.screen]。
         */
        val isExercise: Boolean get() = TabSet.isExercise(docId)
        /** Markdown 笔记标签（`md:<相对路径>`）：没有 [canvas]/[pdf]，整页是 [MdNoteController.view] */
        val isMarkdown: Boolean get() = TabSet.isMarkdown(docId)
        /** 网页标签（`web:<id>`）：没有 [canvas]/[pdf]，整页是 [WebPageController.view] */
        val isWeb: Boolean get() = TabSet.isWeb(docId)
        val exerciseScope: ExScope? get() = ExScope.parse(TabSet.exerciseKeyOf(docId))

        var canvas: LocalCanvasView? = null
        var pdf: PdfSource? = null
        /** 画板标签分到的那一份（[boardPool]）；null = 没打开过 / 保活名额让给别的画板了 */
        var boardCtl: BoardController? = null
        /** 标签总览（手机排法）卡片上的缩略图：离开这一篇 / 打开总览时截的（[captureThumb]），关标签就丢 */
        var thumb: android.graphics.Bitmap? = null
        /** 打开的那个文件的内容哈希（扫描页增强按它记开关）。 */
        var contentHash = ""

        /** 这一篇的图层表（`ink_layer` 的内存镜像）。改完一律重读，不本地推算 */
        var layers = listOf<LibInkLayer>()

        /** 这一篇的草稿纸列表（`scratch_pad` 的内存镜像，created_at ASC）。改完一律重读 */
        var pads = listOf<ScratchPad>()

        // 待落库的进度（只有主线程写）
        var curPage = 0
        var curFrac = 0f
        var dirty = false

        /** 装载在飞：别因为连点两下同一个标签页装两遍 */
        var loading = false

        /** 最后一次被激活的时刻（LRU 卸载按它挑） */
        var usedAt = 0L
    }

    /** 库队列上一趟读齐的开档数据。[reason] 非空 = 打不开，其余字段无意义 */
    private class DocData(
        val doc: LibDocument?,
        val file: File?,
        val layers: List<LibInkLayer>,
        val strokes: List<Stroke>,
        val notes: List<TextNote>,
        val fills: List<TextFill>,
        val pads: List<ScratchPad>,
        /**
         * **打开的那个文件**的内容 hash（划字按它查 `ocr_page`、扫描页对齐按它查 `page_align`）；
         * 没有可打开的版本时空串
         */
        val contentHash: String = "",
        /** 这份内容开着的扫描页对齐参数（`../docs/SCAN-ALIGN-PLAN.md`）；没开 / 解不开 = null */
        val align: ScanAlignTable? = null,
        /** 笔记类型的图钉配色与图标名（`meta.note_types`），key = 大写 type_id */
        val typeRgb: Map<String, IntArray> = emptyMap(),
        val typeIcons: Map<String, String> = emptyMap(),
        val reason: String?,
        /** 文档在、只是本机没有能打开的 PDF（服务器工作区据此问要不要从服务器下载） */
        val noPdf: Boolean = false,
    )

    /** 参考窗在库队列上读齐的那一份：文档行 + 能打开的文件 + 它的内容 hash + 开着的对齐参数 */
    private class RefDoc(val doc: LibDocument, val file: File, val hash: String, val align: ScanAlignTable?)

    /** 后台一趟开好的工作区库（顺带把书库列表读出来：标签页栏要标题，"+"要文档列表） */
    private class WsOpened(
        val store: LibraryStore,
        val name: String,
        val docs: List<LibDocument>,
        val boards: List<BoardNote>,
        /** 服务器工作区（`meta.srv_url`，`../docs/SERVER-MODE-PLAN.md`）：开着时定时推送、关掉后同步一轮 */
        val onServer: Boolean = false,
        /** 网页列表（恢复 `web:` 标签要拿标题，见 [tabTitleOf]） */
        val webs: List<com.xvan.unireader.local.store.LibWebDoc> = emptyList(),
    )

    /** 当前工作区是不是服务器工作区（[attachWorkspace] 定，[closeWorkspace] 清） */
    private var onServer = false

    private lateinit var canvasHost: FrameLayout
    private lateinit var bar: TopBar
    private lateinit var tabsBar: DocTabsBar

    /** 左侧拉抽屉（目录 / 书库），与模式2 共用一份。目录由 [PdfSource.toc] 喂，书库由库队列读 */
    private lateinit var drawer: ReaderDrawer

    /** 自建目录 + 回顾点（`../docs/TOC-REVIEW-PLAN.md`）：逻辑与弹层都在 [TocReviewController]，这里只接线 */
    private val tocReview by lazy {
        TocReviewController(
            this, drawer,
            queue = { queue },
            workspace = { workspace },
            currentDoc = { curTab()?.takeIf { it.pdf != null }?.docId },
            currentPos = { cur()?.let { it.topVisiblePage() to it.topFrac() } },
            pdfToc = { curTab()?.pdf?.toc },
            docTitles = { libTitles },
            jump = { page, frac, label -> jumpTo(page, frac, com.xvan.unireader.shared.JumpKind.LIST, label) },
            openAt = { docId, page, frac -> openExerciseSource(docId, page, frac) },
            onTocChanged = { docId -> if (curTab()?.docId == docId) pushDrawerToc() },
            onMarks = { docId, marks -> tabs.filter { it.docId == docId }.forEach { it.canvas?.setReviewMarks(marks) } },
        )
    }
    private lateinit var openingLabel: TextView

    /** 草稿纸（模式1 全链路）：覆盖层画布 + 浮条 + 列表/纸样面板 + 库读写 */
    private lateinit var scratch: ScratchController

    /**
     * 画板笔记（`../docs/BOARD-NOTE-PLAN.md §5`）：每份 = 铺满内容区的一块画布 + 浮条 + 库读写。
     * 2026-11-28 起**切标签不销毁**：一个画板标签占一份（[Tab.boardCtl]），切走只藏起来（[BoardController.park]），
     * 切回来直接显示、缺的块补画；最多同时留 [MAX_LIVE] 份，再开新的就把最久没看的那篇放掉（[takeBoardCtl]）。
     * 份数固定、开界面时一次建好：浮条的键要在 `Toolbox.attach` 之前登记（同名键一颗，哪份开着就是哪份）。
     */
    private val boardPool = ArrayList<BoardController>()

    /** 当前画板标签那一份；当前不是画板（或还没分到）时给第一份——只用于不看具体哪篇的调用（[BoardController.displayName]） */
    private val board: BoardController get() = curTab()?.boardCtl ?: boardPool[0]

    /**
     * 画板标签的**工具状态**（笔 / 橡皮 / 模式 / 尺子 / 双指滚动）。工具在模式1 是挂在每块阅读画布上的，
     * 而画板标签没有阅读画布——于是单独留一块**不显示**的 [LocalCanvasView] 只当工具状态的容器，
     * 顶栏的模式 / 笔 / 尺子、笔设置面板、侧键都照旧对它操作（[toolCanvas]），面板一行不用改。
     * 它加在 [canvasHost] 里但一直是 GONE（不画、不收触摸；退出时随界面一起拆，定时器跟着收）。
     */
    private var boardTools: LocalCanvasView? = null
    /** 习题页上盖着的题目草稿纸（`../docs/EXERCISE-PLAN.md §29`；同画板一份控制器，存成 group_name = exercise 的画板）。 */
    private lateinit var exScratch: BoardController

    /** 习题标签上草稿纸开着（笔、撤销、剪贴板都对着它，工具状态用 [boardTools]）。 */
    private fun exScratchOpen(): Boolean = curTab()?.isExercise == true && exScratch.board != null

    /** 工作区的画板笔记列表（`board_note`，最近打开在前）：抽屉 / 「+」/ 标签标题都用它 */
    private var libBoards = listOf<BoardNote>()

    /** 习题（`../docs/EXERCISE-PLAN.md §10.2`）：习题标签激活时铺满内容区的那一页 + 抽屉分组 + 库读写 */
    private lateinit var exercise: ExerciseController
    private lateinit var md: MdNoteController
    /** 网页标签的整页（`../docs/WEB-DOC-PLAN.md §9`） */
    private lateinit var webPage: com.xvan.unireader.local.web.WebPageController
    private var libWebs = listOf<com.xvan.unireader.local.store.LibWebDoc>()

    /**
     * 工作区一级的操作（添加 PDF、书的改名 / 分组 / 删除、同步 / 上传 / 离线副本…）：2026-11-20 书库页去掉后搬来，
     * 入口在抽屉「书库 → 文档」的表头与长按。写库走本界面这条 [queue]。
     */
    private val wsActions by lazy {
        WorkspaceActions(this, object : WorkspaceActions.Host {
            override val workspace: File? get() = this@ReaderActivity.workspace
            override val queue: StoreQueue? get() = this@ReaderActivity.queue
            override fun libraryChanged() = refreshDrawerLibrary()
            override fun closeTabsOf(documentId: String) {
                for (i in tabs.indices.reversed()) if (tabs[i].docId == documentId) closeTab(i)
            }
            override fun reopen() = reopenWorkspace()
            override fun showTrash() = this@ReaderActivity.showTrash()
            override fun upgradeData() {
                val dir = workspace ?: return
                val q = queue ?: return
                DataUpgradeUi.run(this@ReaderActivity, dir, q, md)
            }
        })
    }

    /** 服务器同步状态变了：抽屉表头那一行跟上（`onResume` / `onPause` 里挂 / 摘） */
    private val syncListener: () -> Unit = {
        drawer.setLibStatus(wsActions.statusLine())
        refreshSyncKey()
        wsActions.promptDeletesIfNeeded()   // 卡在「删得太多要确认」：直接弹确认框
    }

    /** 顶栏同步键：按当前状态换图标 / 颜色（打开时不等服务器，状态全靠它看，2026-11-24） */
    private fun refreshSyncKey() {
        val ws = workspace
        val st = if (ws != null && onServer) ServerSync.status(ws) else null
        val (icon, tint) = when (st) {
            is ServerSync.Status.Synced, null -> R.drawable.ic_sync_ok to null
            is ServerSync.Status.Syncing -> R.drawable.ic_sync_busy to null
            is ServerSync.Status.Offline, is ServerSync.Status.NoAccount -> R.drawable.ic_sync_off to null
            is ServerSync.Status.Failed, is ServerSync.Status.NeedsConfirm -> R.drawable.ic_warn to Ui.col(this, R.color.danger)
        }
        bar.setIcon("sync", icon)
        bar.setTint("sync", tint)
        bar.tools.refresh()
    }

    /** 「到 PDF 原页」要跳的地方（文档 id、页、页内比例）：那篇还没装载完时先记着，几何就绪再跳 */
    private var pendingJump: Triple<String, Int, Float>? = null

    /** 划字之后那条「四色高亮 / 批注 / 复制」的浮条（选字模式，见 [TextSelectBar]） */
    private val selectBar by lazy {
        TextSelectBar(this).apply {
            onHighlight = { rgb, style -> cur()?.commitHighlight(rgb, style); hide() }
            onAnnotate = { cur()?.beginSelectionNote(); hide() }
        }
    }

    /**
     * Agent 碰阅读界面的唯一入口（`../docs/ANDROID-AGENT-PLAN.md §4`，同 Mac 的 `MCPFacade`）。
     * 工具只认这个接口，全部在主线程调。
     */
    private val agentHost = object : com.xvan.unireader.local.agent.AgentHost {
        override val appContext: android.content.Context get() = applicationContext
        override val workspaceDir: File? get() = workspace
        override val workspaceName: String get() = this@ReaderActivity.workspaceName
        override fun storeQueue(): StoreQueue? = queue

        override fun currentView(): com.xvan.unireader.local.agent.AgentView? {
            val t = curTab() ?: return null
            val kind = when {
                t.isBoard -> "board"
                t.isMarkdown -> "markdown"
                t.isWeb -> "web"
                t.isExercise -> "exercise"
                else -> "pdf"
            }
            return com.xvan.unireader.local.agent.AgentView(
                kind, t.docId, t.title, t.canvas?.topVisiblePage() ?: 0, t.pdf?.pageCount ?: 0,
            )
        }

        override fun loadedPdf(documentId: String): com.xvan.unireader.local.agent.AgentPdf? {
            val t = tabs.firstOrNull { it.docId == documentId } ?: return null
            val pdf = t.pdf ?: return null
            val c = t.canvas ?: return null
            return com.xvan.unireader.local.agent.AgentPdf(pdf, c.textLayer())
        }

        override fun openDocument(documentId: String) {
            if (documentId in libTitles) openDoc(documentId)
        }

        // 同习题的「到 PDF 原页」：切过去，几何就绪再跳（记进跳转历史，能退回来）
        override fun gotoPage(documentId: String, page: Int, frac: Float) =
            openExerciseSource(documentId, page, frac)

        override fun writeNotes(documentId: String, what: String, work: (LibraryStore) -> Unit, done: (Throwable?) -> Unit) {
            val c = tabs.firstOrNull { it.docId == documentId }?.canvas
            if (c != null) { c.writeNotesExternally(what, work, done); return }
            val q = queue ?: return done(IllegalStateException("No workspace is open."))
            q.submit(what, { s -> runCatching { work(s) }.exceptionOrNull() }, done)
        }

        override fun bookmarksChanged() = pushDrawerBookmarks()

        override fun markdownLiveText(rel: String): String? = md.liveText(rel)

        override fun markdownApply(rel: String, text: String): Boolean = md.applyExternalText(rel, text)

        override fun markdownTreeChanged(then: () -> Unit) = md.refresh { pushDrawerLibrary(); then() }

        override fun openMarkdown(rel: String) = openDoc(TabSet.mdKey(rel))

        override fun annotationsChanged(documentId: String) {
            tabs.filter { it.docId == documentId }.forEach { t -> t.canvas?.let { it.reloadNotes(); it.reloadImageNotes() } }
            pushDrawerBookmarks()
        }

        override fun tocReviewChanged() = tocReview.reloadAll(tabs.filter { it.pdf != null }.map { it.docId })

        override fun string(id: Int, vararg args: Any): String = getString(id, *args)

        override fun webPagesChanged() = refreshWebPages { if (curTab()?.isWeb == true) webPage.refreshFromRemote() }

        override fun openWebPage(id: String, path: String?) {
            refreshWebPages {
                openDoc(TabSet.webKey(id))
                if (path != null) webPage.open(id, path)
            }
        }

        override fun closeWebPage(id: String) {
            val i = tabs.indexOfFirst { it.docId == TabSet.webKey(id) }
            if (i >= 0) closeTab(i)
        }

        override fun webDataChanged() = webPage.dataChangedRemotely()

        override fun exercisesChanged() = exercise.reloadFromRemote()

        override fun exerciseRecordsCleared(ids: List<String>) = exercise.recordsCleared(ids)

        override fun markdownRename(rel: String, name: String, folder: String?, then: (String?) -> Unit) =
            renameMarkdown(rel, name, folder, quiet = true, then = then)

        override fun markdownDelete(rel: String, then: (Boolean) -> Unit) = deleteMarkdown(rel, then)

        override fun libraryChanged() {
            val q = queue ?: return
            q.submit("读书库列表（Agent 改了书名 / 分组）", { s -> s.allDocuments() }, { docs ->
                libDocs = docs
                libTitles = docs.associate { it.id to it.title }
                for (t in tabs) libTitles[t.docId]?.let { t.title = it }   // 开着的那篇标签上的名字跟着换
                refreshTabsBar()
                pushDrawerLibrary()
            })
        }

        override fun documentToc(documentId: String): List<com.xvan.unireader.shared.TocItem>? =
            tabs.firstOrNull { it.docId == documentId }?.pdf?.toc

        override fun openExercises(scopeKey: String, exerciseId: String?) {
            exerciseId?.let { exercise.focus(it) }
            openExercises(scopeKey, newTab = false)
        }
    }

    /** 右侧 Agent 面板（`../docs/ANDROID-AGENT-PLAN.md §6`）：顶栏「agent」键开关，不盖遮罩 */
    private val agent by lazy {
        com.xvan.unireader.local.agent.AgentPanel(this, agentHost).apply { onClosed = { refreshHud() } }
    }

    /** 当前工作区。切工作区时整个换掉 */
    private var workspace: File? = null

    /** 这个工作区的库队列，**全部标签页共用**（§9.5 的独占线程） */
    private var queue: StoreQueue? = null

    /** 库里全部文档的 id→标题（"+"的列表与新标签页的初始标题用它，省一次读库） */
    private var libTitles = mapOf<String, String>()

    /** 参考窗那一份 Pdfium 实例（**第二份**，与正文各标签页的互不相干）。换书/关窗当场关掉。 */
    private var refSource: PdfSource? = null

    /**
     * 参考窗（只读小窗，`../../../../../../../docs/REF-WINDOW-PLAN.md`）。模式1 三件事全在本机：
     * 文档列表 = 工作区书库、进度 = 库里的 read_page/read_frac、页图 = 第二个 `PdfSource`。
     */
    private val refWin by lazy {
        RefWindow(
            this,
            object : RefWindow.Host {
                override fun refPickDoc(cb: (String) -> Unit) {
                    if (libTitles.isEmpty()) return
                    val ll = LinearLayout(this@ReaderActivity).apply { orientation = LinearLayout.VERTICAL }
                    var dlg: android.app.AlertDialog? = null
                    for ((id, title) in libTitles) {
                        ll.addView(
                            Ui.textButton(this@ReaderActivity, title) { dlg?.dismiss(); cb(id) },
                            LinearLayout.LayoutParams(-1, -2),
                        )
                    }
                    dlg = Sheet(this@ReaderActivity).title("参考哪本")
                        .content(android.widget.ScrollView(this@ReaderActivity).apply { addView(ll) })
                        .action("取消").show()
                }

                override fun refDefaultDoc(): String =
                    // 当前标签那本优先（对照同一本书的不同页是常见用法），否则书库第一本
                    curTab()?.docId ?: libTitles.keys.firstOrNull() ?: ""

                override fun refOpen(id: String, cb: (RefWindow.Info?) -> Unit) {
                    val q = queue ?: run { cb(null); return }
                    val ws = workspace ?: run { cb(null); return }
                    // 两跳，与正文打开文档同一条路数：库队列只读行（别让开 Pdfium 堵住别人落笔），
                    // 读页尺寸表那步甩给 Bg。
                    q.submit(
                        "参考窗读文档 ${id.take(8)}",
                        { s ->
                            s.document(id)?.let { d ->
                                Workspace.firstOpenablePdfWithHash(ws, s, id)?.let { (f, hash) ->
                                    // 参考窗的页图 / 页尺寸同样按对齐后的页面来（同 Mac `RefDocInfo.align`）
                                    RefDoc(d, f, hash, s.activePageAlign(hash))
                                }
                            }
                        },
                        { rd ->
                            if (rd == null) { cb(null); return@submit }
                            val doc = rd.doc
                            val file = rd.file
                            runInBackground(
                                what = "参考窗开 PDF ${file.name}",
                                work = { PdfSource(applicationContext, file, cacheBytes = com.xvan.unireader.shared.PageWidths.SIDE_CACHE_BYTES, contentHash = rd.hash, align = rd.align) },
                                ok = { src ->
                                    refSource?.close()   // 换书 = 当场放掉上一本（它吊着一个文件）
                                    refSource = src
                                    cb(
                                        RefWindow.Info(
                                            doc.title,
                                            src.pageSizes.map { it[0] to it[1] },
                                            doc.readPage, doc.readFrac.toFloat(), src,
                                        ),
                                    )
                                },
                                fail = { cb(null) },
                                discard = { it.close() },
                            )
                        },
                    )
                }

                override fun refRelease() {
                    refSource?.close()
                    refSource = null
                }
            },
        )
    }

    /** 当前工作区显示名（标签页栏的工作区芯片、抽屉书库页的分组标题都用它） */
    private var workspaceName = ""

    private val tabs = ArrayList<Tab>()
    private var active = -1

    /** 「正在打开…」的模态（切工作区时压着，防连点开出两个） */
    private var busyDlg: AlertDialog? = null

    /** 顶栏高度（含状态栏让位）。画布要让开的是它 + 标签页栏 */
    private var barH = 0

    private val handler = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 当前标签页的画布。没有标签页/还没装载完时是 null，**所有用它的地方都得受得住 null** */
    private fun cur(): LocalCanvasView? = tabs.getOrNull(active)?.canvas

    private fun curTab(): Tab? = tabs.getOrNull(active)

    /**
     * 工具状态从哪块画布读写：文档标签 = 它自己的阅读画布；画板标签 = [boardTools]。
     * 模式 / 笔 / 尺子 / 笔设置面板 / 侧键走这里；翻页、撤销、框选剪贴板这些「页面上的事」仍只认 [cur]。
     */
    private fun toolCanvas(): LocalCanvasView? =
        cur() ?: if (curTab()?.isBoard == true || exScratchOpen()) boardTools else null

    /** 顶栏「剪切 / 复制」：画板标签 → 画板；草稿纸开着 → 纸；否则页里的选中集 */
    private fun clipCopy(cut: Boolean) {
        when {
            curTab()?.isBoard == true -> board.clipCopy(cut)
            exScratchOpen() -> exScratch.clipCopy(cut)
            scratch.isOpen -> scratch.clipCopy(cut)
            else -> cur()?.requestClipCopy(cut)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 重建（转屏/进程被杀后恢复）优先用存下来的那一对，**不能用 intent 里的**：
        // intent 记的是「当初从书库点进来的那一篇」和那时的工作区，中途切过标签页/切过工作区之后
        // 它就是旧的了——照它走会在转一下屏幕之后跳回第一篇（甚至跳回上一个工作区）。
        val wsPath = savedInstanceState?.getString(EXTRA_WORKSPACE)
            ?: intent.getStringExtra(EXTRA_WORKSPACE)
        if (wsPath == null) {
            Log.e(TAG, "缺 workspace 参数")
            finish()
            return
        }
        val docId = (savedInstanceState?.getString(EXTRA_DOC_ID) ?: intent.getStringExtra(EXTRA_DOC_ID))
            ?.takeIf { it.isNotEmpty() }
        PalmSettings.load(this)
        buildUi()
        openWorkspace(File(wsPath), docId)
    }

    /** 转屏/被回收时记住「当前是哪个工作区的哪一篇」，见 [onCreate] */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        workspace?.let { outState.putString(EXTRA_WORKSPACE, it.absolutePath) }
        curTab()?.let { outState.putString(EXTRA_DOC_ID, it.docId) }
    }

    /**
     * 从书库（或别处）又点了一篇。同一个工作区 = 加/切一个标签页；换了工作区 = 整组换掉。
     * 走到这里说明实例还活着（见 [start] 的 flag），**不能重新走 onCreate 那一套**。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val path = intent.getStringExtra(EXTRA_WORKSPACE) ?: return
        val docId = intent.getStringExtra(EXTRA_DOC_ID)?.takeIf { it.isNotEmpty() }
        if (workspace?.absolutePath == path) {
            // 书库点的一组习题（公用标签 `ex:`）：同 [openExercises]，就地换掉同一支的公用习题标签，不多开一个
            if (docId != null && TabSet.isExercise(docId) && !TabSet.isSeparateExercise(docId)) {
                openExercises(TabSet.exerciseKeyOf(docId), newTab = false)
            } else if (docId != null) {
                openDoc(docId)
            }
        } else {
            switchWorkspace(File(path), docId)
        }
    }

    // ---------- 界面骨架 ----------

    /**
     * 上一次已经处理掉的按键序列。`KeyEvent.getDownTime()` 对一次按下的 DOWN 与它配对的 UP 是**同一个值**，
     * 拿它去重比时间窗精确：既不会把同一次按键触发两遍，也不会误吞快速连按的第二下。
     */
    private var lastHandledKeyDown = 0L

    /**
     * 笔身侧键：单击 = 切模式（上）/ 切笔（下），按下就切；长按 = 倒计时环走满弹工具选择窗（上）/ 笔选择窗（下）；
     * 笔压在屏幕上时不认（`shared/SideKeyGlue`，同模式2）。画板标签对它那份工具状态操作
     */
    private val sideKeys = com.xvan.unireader.shared.SideKeyGlue(
        this,
        onShort = { code ->
            toolCanvas()?.let { c ->
                if (code == KeyEvent.KEYCODE_PAGE_UP) c.cycleMode() else c.cyclePen()
                refreshHud()
            }
        },
        onLong = { code ->
            toolCanvas()?.let { c ->
                if (code == KeyEvent.KEYCODE_PAGE_UP) PadPanels.showToolPicker(this, c) { refreshHud() }
                else PadPanels.showPenPicker(this, c) { refreshHud() }
            }
        },
        snapshot = {
            toolCanvas()?.let { c ->
                val m = c.mode
                val p = c.penIndex
                { c.restoreTool(m, p); refreshHud() }
            }
        },
    )

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        sideKeys.onTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        sideKeys.onGeneric(ev)
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * 笔身侧键与键盘快捷键——与模式2（`PadActivity.dispatchKeyEvent`）同一套约定（`REQUIREMENTS.md §1.5`）。
     * 上 / 下键的单击与长按交给 [sideKeys]（`ANDROID-STANDALONE-PLAN.md §9.12`）；Esc 清框选与键盘快捷键走下面老的判定：
     *
     * **DOWN 与 UP 谁先到就认谁**，而不是只认 ACTION_DOWN——小米智能触控笔实测（真机日志，
     * 见 `ANDROID-STANDALONE-PLAN.md §9.10`）：书写期间按侧键，有些次数只有 `action=1(UP)` 到达应用，
     * `DOWN` 被上游整个吞掉。只认 DOWN 的话那一次就静默失效，表现正是「按了没反应，要多按好几次」。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 笔身上 / 下键：单击切模式 / 切笔，长按弹选择窗（判定在 shared/StylusSideKeys，同模式2）
        if (StylusSideKeys.isSideKey(event.keyCode)) {
            val verdict = sideKeys.keys.handle(event)
            Log.i(
                PageCanvasView.TAG,
                "侧键 keyCode=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)}) " +
                    "action=${event.action}(0=DOWN 1=UP) repeat=${event.repeatCount} " +
                    "笔在纸上=${sideKeys.penOnScreen} → $verdict " +
                    "送达 ${android.os.SystemClock.uptimeMillis() - event.eventTime}ms",
            )
            return true
        }
        val side = event.keyCode == KeyEvent.KEYCODE_ESCAPE
        // 键盘快捷键（硬件键盘，与 Mac/web 同约定）：e 橡皮来回切 / 1-9 直选笔 / n 笔记 / v 翻页 / l 框选。
        // 文本框焦点（重命名/文字笔记编辑）或带修饰键时一律放行，不抢输入。
        val shortcut = !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed &&
            currentFocus !is EditText &&
            (
                event.keyCode == KeyEvent.KEYCODE_E || event.keyCode == KeyEvent.KEYCODE_N ||
                    event.keyCode == KeyEvent.KEYCODE_V || event.keyCode == KeyEvent.KEYCODE_L ||
                    event.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9
                )
        if (!side && !shortcut) return super.dispatchKeyEvent(event)

        // 长按重复不算新的一次按键；同一次按键的另一半（DOWN 已处理过就轮到 UP）直接吃掉
        val fresh = event.repeatCount == 0 && event.downTime != lastHandledKeyDown
        Log.i(
            PageCanvasView.TAG,
            "侧键 keyCode=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)}) " +
                "action=${event.action}(0=DOWN 1=UP) repeat=${event.repeatCount} " +
                "书写中=${cur()?.isPenDown() == true} 生效=$fresh " +
                // 系统记下按键的时刻 → App 主线程拿到：大 = 主线程当时被占着（或按键本身送得晚），用来分清是不是硬件延迟
                "送达 ${android.os.SystemClock.uptimeMillis() - event.eventTime}ms",
        )
        if (!fresh) return true
        lastHandledKeyDown = event.downTime
        val canvas = toolCanvas() ?: return true   // 画板标签：切的是画板那份工具状态
        when (event.keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> canvas.clearLasso()
            KeyEvent.KEYCODE_E -> canvas.toggleEraser()
            KeyEvent.KEYCODE_N -> canvas.setModeLocal(MODE_NOTE)
            KeyEvent.KEYCODE_V -> canvas.setModeLocal(if (canvas.mode == MODE_PAGE) MODE_NOTE else MODE_PAGE)
            KeyEvent.KEYCODE_L -> canvas.setModeLocal(if (canvas.mode == MODE_LASSO) MODE_NOTE else MODE_LASSO)
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> canvas.selectPen(event.keyCode - KeyEvent.KEYCODE_1)
        }
        refreshHud()
        return true
    }

    private fun buildUi() {
        canvasHost = FrameLayout(this)
        // 顶栏与模式2 是同一份（shared/TopBar）：这里只声明有哪几个键、按下去干什么，
        // 形状/间距/开关态的表达/溢出菜单的行为都由它统一。
        // **每个键都要受得住"当前没有画布"**（标签页还在装载、或刚关掉最后一篇）。
        bar = TopBar(this).apply {
            // 「目录 / 书库」与模式2 同一颗键、同一个位置、同一份抽屉（shared/ReaderDrawer）。
            // 开之前先刷一次书库（模式2 的 `library` 是 Mac 主动广播的，模式1 得自己去库里读）
            icon("toc", R.drawable.ic_list, "目录 / 书库") {
                if (!drawer.isOpen) {
                    refreshDrawerLibrary()
                    exercise.refreshGroups()
                    // 手机排法：开抽屉前先给当前这篇截缩略图（从抽屉切到别篇时屏幕上是抽屉，那时截不了）
                    if (tabsBar.compact) captureThumb(curTab()) {}
                }
                drawer.toggle()
            }
            icon("prev", R.drawable.ic_chevron_left, "上一页", spillFirst = true) { cur()?.turn(prev = true) }
            icon("next", R.drawable.ic_chevron_right, "下一页", spillFirst = true) { cur()?.turn(prev = false) }
            // 跳转历史（同 Mac）：目录 / 书签 / 跳页 / 习题原页这类跳转之后能退回来；长按 = 看整条来路
            icon("jumpBack", R.drawable.ic_jump_back, getString(R.string.jump_back), spillFirst = true, available = { cur() != null }) {
                jumpStep(back = true)
            }.setOnLongClickListener { showJumpHistory(); true }
            icon("jumpForward", R.drawable.ic_jump_forward, getString(R.string.jump_forward), spillFirst = true, available = { cur() != null }) {
                jumpStep(back = false)
            }.setOnLongClickListener { showJumpHistory(); true }
            // 模式键：只在 写字 ⇄ 橡皮 间切；翻页 / 框选 / 选字是下面各自独立的开关（2026-12-11 用户：手机上轮一圈太绕）。
            // 在那几档里时它显示上一次的书写档、按一下回去（环形盘 / 侧键 / 快捷键仍各自有效，侧键短按照旧轮全部模式）
            // （模式 / 笔 / 尺子走 toolCanvas：画板标签里切的是画板那份工具状态）
            icon("mode", TopBar.modeIcon(MODE_NOTE), getString(R.string.tools_write_mode)) {
                toolCanvas()?.toggleWriteMode()
                refreshHud()
            }
            val anyCanvas = { toolCanvas() != null }
            icon("pageMode", TopBar.modeIcon(MODE_PAGE), getString(R.string.tools_page_mode), toggle = true, available = anyCanvas) {
                toolCanvas()?.toggleTool(MODE_PAGE)
                refreshHud()
            }
            icon("lassoMode", TopBar.modeIcon(MODE_LASSO), getString(R.string.tools_lasso_mode), toggle = true, available = anyCanvas) {
                toolCanvas()?.toggleTool(MODE_LASSO)
                refreshHud()
            }
            // 选字（划字高亮 / 批注 / 复制）只对 PDF 有意义：画板 / 草稿纸没有文本层
            icon("textSel", TopBar.modeIcon(MODE_TEXT), getString(R.string.tools_text_select), toggle = true, available = { cur() != null }) {
                cur()?.toggleTool(MODE_TEXT)
                refreshHud()
                warnIfNoTextLayer()
            }
            // 「切换笔」只在笔模式下出现且染当前笔色（refreshHud() 维护），其余模式占位纯属误导
            // 长按 = 笔 / 橡皮设置面板（含「相对粗细」）——左下角的笔胶囊 2026-11-14 去掉了，设置都从这里进。
            // 面板改完即时生效（基类自己管），这里只负责存下来（模式1 没有 Mac，不存退出即丢，见 ToolPrefs）
            icon("pen", R.drawable.ic_pen, "切换笔") { toolCanvas()?.cyclePen(); refreshHud() }.setOnLongClickListener {
                val c = toolCanvas() ?: return@setOnLongClickListener true
                val save = { ToolPrefs.save(this@ReaderActivity, c) }
                PadPanels.showPenPanel(this@ReaderActivity, c, onPenset = save, onEraser = save, onRelInk = save)
                true
            }
            // 尺子（45° 吸附，首版范围 §3）：走基类的 toggleRuler，吸附算法与两端同源（PadConst.rulerSnap）
            icon("ruler", R.drawable.ic_ruler, "尺子") { toolCanvas()?.toggleRuler(); refreshHud() }
            // 撤销/重做：模式1 本机就是真源，栈在 `LocalCanvasView`（**只管笔迹**，见那里的注释）
            // 画板标签有自己的撤销栈（BoardController.undo），PDF 标签走画布那条
            icon("undo", R.drawable.ic_undo, "撤销") {
                if (curTab()?.isBoard == true) board.undo(redo = false)
                else if (exScratchOpen()) exScratch.undo(redo = false)
                else cur()?.requestUndo(redo = false)
            }
            icon("redo", R.drawable.ic_redo, "重做") {
                if (curTab()?.isBoard == true) board.undo(redo = true)
                else if (exScratchOpen()) exScratch.undo(redo = true)
                else cur()?.requestUndo(redo = true)
            }
            // 剪贴板三件：只在框选模式下出现（对象就是选中集，见 refreshHud）。剪贴板是**进程级**的
            // （`InkClipLocal`），于是跨标签页、跨文档都能粘。
            // 画板标签 / 草稿纸开着时三键作用在那块画布上（画布坐标，见 InkClipLocal）
            icon("clipCut", R.drawable.ic_cut, "剪切选中笔迹") { clipCopy(cut = true) }
            icon("clipCopy", R.drawable.ic_copy, "复制选中笔迹") { clipCopy(cut = false) }
            icon("clipPaste", R.drawable.ic_paste, "粘贴到视口中央") {
                when {
                    curTab()?.isBoard == true -> board.clipPaste()
                    exScratchOpen() -> exScratch.clipPaste()
                    scratch.isOpen -> scratch.clipPaste()
                    else -> cur()?.requestClipPaste()
                }
            }
            // 初始先收起来：`setVisible` 的默认是「可见」，而开局一定不在框选模式
            for (k in arrayOf("clipCut", "clipCopy", "clipPaste")) setVisible(k, false)
            // 文字笔记从环形盘进（RK_TEXT），顶栏不再放开关：它只翻一个 noteMode 标志，
            // 点下去界面毫无变化，用户无法预期笔落下会变成「开编辑器」
            // 草稿纸：盖在 PDF 之上的无限白板（列表 + 「在当前位置新建」，见 ScratchController）
            icon("scratch", R.drawable.ic_scratch, "草稿纸") { scratch.showList() }
            // 锁缩放：本来在 ⋯ 里，2026-08-12 用户要求提上来常驻——写字时误缩放是**当场**要止住的事，
            // 翻两级菜单已经晚了。窄屏排不下时 TopBar 会自己把它收回 ⋯（desc 就是那一行的标题）。
            icon("lock", R.drawable.ic_lock, "锁定缩放") { cur()?.toggleZoomLock(); saveTools() }
            // 画板模式（逐文档，存库里的 canvas_mode）：页面两侧的空白也能写字。
            // 常驻顶栏而不是进 ⋯——它是写字过程中会来回切的开关（同锁缩放的理由）。
            icon("canvas", R.drawable.ic_canvas, "画板模式") { cur()?.toggleCanvasMode(); refreshHud() }
            // 参考窗：另开一本书摆在旁边对照（只读，不落库、不上线）
            icon("ref", R.drawable.ic_doc, "参考窗") { refWin.toggle() }
            pageLabel.setOnClickListener { showGotoPage() }
            // 原先只在 ⋯ 里的低频项：2026-09-26 起也是可自由编组的工具（默认布局照旧收在 ⋯ 里，见 ToolLayout.MENU_KEYS）。
            // available = 此刻有没有意义（画板标签里只留对画板有意义的几项）；开关态在 refreshHud 里按 setActive 维护
            val pdf = { cur() != null }
            val anyTab = { toolCanvas() != null }
            icon("boardList", R.drawable.ic_grid4, getString(R.string.board_title), available = anyTab) {
                showBoardPicker()
            }
            icon("night", R.drawable.ic_moon, getString(R.string.tools_night), toggle = true, available = pdf) {
                cur()?.toggleNight(); saveTools(); refreshHud()
            }
            // 扫描页增强（同 Mac「视图 › 增强扫描页」）：按文档记在本机，只改显示、不改 PDF
            icon("scanEnhance", R.drawable.ic_enhance, getString(R.string.tools_scan_enhance), toggle = true, available = pdf) {
                val t = curTab()
                val src = t?.pdf
                if (t != null && src != null && t.contentHash.isNotEmpty()) {
                    val on = ScanEnhancePrefs.toggle(this@ReaderActivity, t.contentHash)
                    src.setEnhance(if (on) com.xvan.unireader.shared.ScanEnhance.Params() else null)
                    t.canvas?.reloadImages()
                    refreshHud()
                }
            }
            icon("showPage", R.drawable.ic_eye, getString(R.string.tools_show_page), toggle = true, available = pdf) {
                cur()?.toggleShowPage(); refreshHud()
            }
            // 防误触：开了之后单指划动不再平移，滚动/缩放一律双指（基类 twoFingerScroll）
            icon("twoFinger", R.drawable.ic_two_finger, getString(R.string.tools_two_finger), toggle = true, available = anyTab) {
                toolCanvas()?.toggleTwoFingerScroll(); saveTools(); refreshHud()
            }
            // 另外三条防误触 + 左手书写：本机偏好、两模式共用一份（PalmSettings），与开着哪个标签无关
            PalmSettings.icons(this, this@ReaderActivity) { refreshHud() }
            // 小手：手指此刻能不能用（不能用变灰，点了说原因），默认在右侧「状态」组
            PalmSettings.fingerIcon(this, this@ReaderActivity)
            // 锁横向：放大了看 / 画板模式下在页边写字时，竖着划一道很难不带横向分量
            // 画板 / 草稿纸同样生效（ScratchCanvas.hLocked 跟着这边的开关走），所以按 anyTab
            icon("hLock", R.drawable.ic_h_lock, getString(R.string.tools_h_lock), toggle = true, available = anyTab) {
                toolCanvas()?.toggleHLock(); saveTools(); refreshHud()
            }
            // 书写锁定：锁定后模式键只在 笔记/擦除 间来回、长按环形盘也只剩这两项（本机独立判定，
            // 见 RadialController）——PDF 与画板/草稿纸都能写字，所以跟 twoFinger/hLock 一样按 anyTab 生效
            icon("writeLock", R.drawable.ic_write_lock, getString(R.string.tools_write_lock), toggle = true, available = anyTab) {
                toolCanvas()?.toggleWritingLock(); saveTools(); refreshHud()
            }
            // 相对粗细：按本机当前缩放折算笔宽；PDF 页内与画板/草稿纸（按画布缩放）都生效，所以按 anyTab
            icon(
                "relativeInk", R.drawable.ic_relative_width,
                getString(R.string.tools_relative_ink), toggle = true, available = anyTab,
            ) {
                toolCanvas()?.toggleRelativeInkWidth(); saveTools(); refreshHud()
            }
            icon("layers", R.drawable.ic_layers, getString(R.string.tools_layers), available = pdf) { showLayers() }
            icon("search", R.drawable.ic_search, getString(R.string.search_title), available = pdf) {
                val t = curTab()
                val c = cur()
                val src = t?.pdf
                if (t != null && c != null && src != null) {
                    SearchSheet.show(this@ReaderActivity, src, c.textLayer(), { marks, focus ->
                        c.setSearchMarks(marks, focus?.let { it.page to it.rects })
                    }) { hit, query ->
                        jumpTo(hit.page, (hit.frac - 0.04f).coerceAtLeast(0f), com.xvan.unireader.shared.JumpKind.SEARCH, query)
                    }
                }
            }
            icon("gotoPage", R.drawable.ic_hash, getString(R.string.tools_goto_page), available = {
                cur() != null || (curTab()?.isBoard == true && board.pageCount > 0)   // 分页画板也能跳页
            }) { showGotoPage() }
            icon("openDoc", R.drawable.ic_book, getString(R.string.tools_open_doc), available = anyTab) { showDocPicker() }
            // 图片笔记（`../docs/IMAGE-NOTE-PLAN.md §4`）：从文件插入（落在视口中央）/ 在页面上框一块存成图
            // 画板标签里是「往画板上插一张图」（BoardController.insertImage）
            icon("imageNote", R.drawable.ic_image, getString(R.string.img_import), available = {
                cur() != null || curTab()?.isBoard == true
            }) { if (curTab()?.isBoard == true) board.insertImage() else importImageNote() }
            icon("snipImage", R.drawable.ic_snip, getString(R.string.img_snip), available = pdf) { snipImageNote() }
            // Agent（`../docs/ANDROID-AGENT-PLAN.md`）：右侧面板，OpenAI 兼容接口 + 本机工具
            icon("agent", R.drawable.ic_agent, getString(R.string.agent_toolbar), toggle = true) {
                agent.toggle(); refreshHud()
            }
            // 同步状态（服务器工作区才有）：图标跟着状态换，点一下说一句现在怎样，再照抽屉那一行办（要确认就弹确认框，否则立即同步）
            icon("sync", R.drawable.ic_sync_ok, getString(R.string.tools_sync), available = { onServer }) {
                wsActions.statusLine()?.let { Toast.makeText(this@ReaderActivity, it, Toast.LENGTH_SHORT).show() }
                wsActions.statusClicked()
            }
            icon("workspace", R.drawable.ic_folder, getString(R.string.tools_workspace)) { showWorkspaceSwitcher() }
            icon("trash", R.drawable.ic_delete, getString(R.string.trash_open)) { showTrash() }
            icon("backups", R.drawable.ic_copy, getString(R.string.backup_open)) { showBackups() }
        }
        tabsBar = DocTabsBar(this).apply {
            onSwitchWorkspace = { showWorkspaceSwitcher() }
            onSelect = { i -> if (i != active) activate(i) }
            onClose = { i -> closeTab(i) }
            onAdd = { showDocPicker() }
            // 手机上的标签总览（浏览器那种卡片）：卡片缩略图 = 那一篇最后的样子；开总览前先截当前这篇、刷新页码
            thumbOf = { i -> tabs.getOrNull(i)?.thumb }
            beforeOverview = { done ->
                refreshTabsBar()
                captureThumb(curTab(), done)
            }
        }
        // 左侧拉抽屉（目录 / 书库），与模式2 共用一份。目录来自本机 Pdfium 书签、书库来自工作区库，
        // 两样都在这里转成中立模型喂给它（shared/ 不认识 SQLite 也不认识线格式）。
        drawer = ReaderDrawer(this).apply {
            // 没有目录的标签（习题 / 画板 / 笔记 / 没开着标签）打开抽屉时直接停在对应那一页
            pageKind = {
                val t = curTab()
                when {
                    t == null -> ReaderDrawer.KIND_OTHER
                    t.isBoard -> ReaderDrawer.KIND_BOARD
                    t.isMarkdown -> ReaderDrawer.KIND_NOTE
                    t.isWeb -> ReaderDrawer.KIND_WEB
                    t.isExercise -> ReaderDrawer.KIND_EXERCISE
                    else -> ReaderDrawer.KIND_PDF
                }
            }
            onJump = { page, frac ->
                // frac 恒 0（Pdfium 只给页号，见 PdfSource.toc），所以这一跳落在页顶
                jumpTo(page, frac, com.xvan.unireader.shared.JumpKind.TOC)
            }
            onOpenDoc = { id -> openDoc(id) }
            // 书签（`../docs/REQUIREMENTS.md §1.9`）：模式1 的真源就是本机库，写完读回来再喂抽屉
            // （模式2 那边是 Mac 落库后广播回推——两模式都是「不乐观改本地表」）。
            // 落点 = 当前视口顶那一页那一处，与 Mac 的 ⌘D 同口径。
            onAddBookmark = { title ->
                val c = cur()
                val t = curTab()
                if (c != null && t != null) {
                    writeBookmark("加书签") { s -> s.insertBookmark(t.docId, c.topVisiblePage(), c.topFrac(), title) }
                }
            }
            onRenameBookmark = { id, title -> writeBookmark("书签改名") { s -> s.renameBookmark(id, title) } }
            onDeleteBookmark = { id -> writeBookmark("删书签") { s -> s.deleteNote(id) } }
            // 书库页的「画板笔记」一组（模式1 才有；模式2 不设 = 不显示这一组）
            onOpenBoard = { id -> openDoc(TabSet.boardKey(id)) }
            onAddBoard = { createBoard() }
            onBoardMore = { id -> showBoardMenu(id) }
            // 网页（`../docs/WEB-DOC-PLAN.md §9`）：书库页「网页」一组
            onOpenWeb = { id -> openDoc(TabSet.webKey(id)) }
            onImportWeb = { importWebFolder() }
            onWebMore = { id -> showWebMenu(id) }
            // 习题（`../docs/EXERCISE-PLAN.md §10.2`）：点一组 = 在公用习题标签里换；长按 = 「在新标签页中打开」（同 Mac 右键）
            onOpenExercises = { key -> openExercises(key, newTab = false) }
            // 自建目录（目录页最上面一行 + 长按自建的目录行）与「回顾」页（`../docs/TOC-REVIEW-PLAN.md`）
            onTocMenu = { tocReview.showTocMenu() }
            onTocLongPress = { i -> tocReview.onTocLongPress(i) }
            buildReviews = { box -> tocReview.buildReviewPage(box) }
            onExercisesLongPress = { key -> showExerciseGroupMenu(key) }
            // Markdown 笔记（`../docs/MARKDOWN-NOTES-PLAN.md`）：书库页「笔记」一组
            onOpenNote = { rel -> openDoc(TabSet.mdKey(rel)) }
            onAddNote = { newMdNote() }
            onNoteMore = { rel -> showMdNoteMenu(rel) }
            // 「书库 → 文档」表头与长按：原先书库页上的那些操作（2026-11-20 书库页去掉，`WorkspaceActions`）
            onAddPdf = { wsActions.addPdf() }
            onLibMore = { wsActions.showMore() }
            onLibStatusClick = { wsActions.statusClicked() }
            onDocLongPress = { id ->
                libDocs.firstOrNull { it.id == id }?.let { d ->
                    wsActions.showDocMenu(d, libDocs.map { it.group }.filter { it.isNotEmpty() }.distinct().sorted())
                }
            }
            onGroupLongPress = { g -> wsActions.showGroupMenu(g) }
        }
        md = MdNoteController(this).apply {
            onOpenNote = { rel -> openDoc(TabSet.mdKey(rel)) }
            onOpenExercise = { l -> openExerciseById(l.exerciseId, l.redo) }
            onTreeChanged = { pushDrawerLibrary(); refreshMdTitles() }
        }
        webPage = com.xvan.unireader.local.web.WebPageController(this).apply { onOpenExercise = { l -> openExerciseById(l.exerciseId, l.redo) } }
        exercise = ExerciseController(this).apply {
            onGroups = { drawer.setExercises(it) }
            onDataChanged = { webPage.exercisesChanged() }
            onOpenSource = { docId, page, frac -> openExerciseSource(docId, page, frac) }
            screen.view.visibility = View.GONE
        }
        openingLabel = Ui.body(this, "正在打开…").apply { textSize = 15f }
        // 草稿纸：覆盖层画布 + 浮条 + 回调（数据读写全在 ScratchController，这里只接线）
        scratch = ScratchController(this).apply {
            anchorProvider = { cur()?.viewportCenterAnchor() }
            onPinsChanged = { pins -> cur()?.setScratchPins(pins) }
            onOpenChanged = { refreshHud() }
            canvas.onLassoSelChanged = { refreshHud() }   // 顶栏剪切 / 复制跟着灰掉或亮起
            // 工具快照现取当前画布：纸开着时改笔/改橡皮/切尺子即时生效（尺子走 45° 吸附，同页内）
            toolsProvider = {
                cur()?.let { c ->
                    ScratchCanvas.Tools(
                        inkTool = c.mode == MODE_NOTE && !c.noteMode,
                        eraseTool = c.mode == MODE_ERASE,
                        pen = c.curPenOrNull() ?: PageCanvasView.FALLBACK_PENS[0],
                        eraserSize = c.eraserSize,
                        eraserMode = c.eraserMode,
                        eraserRing = c.eraserRing,
                        rulerOn = c.rulerOn,
                        lassoTool = c.mode == MODE_LASSO,
                        relativeInk = c.relativeInkWidth,
                    )
                }
            }
        }
        // 画板笔记：整页一块画布 + 浮条（数据读写全在 BoardController，这里只接线）
        val boardTools0: () -> ScratchCanvas.Tools? = {
                toolCanvas()?.let { c ->
                    ScratchCanvas.Tools(
                        inkTool = c.mode == MODE_NOTE && !c.noteMode,
                        eraseTool = c.mode == MODE_ERASE,
                        pen = c.curPenOrNull() ?: PageCanvasView.FALLBACK_PENS[0],
                        eraserSize = c.eraserSize,
                        eraserMode = c.eraserMode,
                        eraserRing = c.eraserRing,
                        rulerOn = c.rulerOn,
                        lassoTool = c.mode == MODE_LASSO,
                        relativeInk = c.relativeInkWidth,
                    )
                }
        }
        repeat(MAX_LIVE) {
            boardPool.add(BoardController(this).apply {
                toolsProvider = boardTools0
                onBoardList = { showBoardPicker() }
                onBoardChanged = { b -> onBoardRowChanged(b) }
                canvas.onLassoSelChanged = { if (curTab()?.boardCtl === this) refreshHud() }
            })
        }
        exScratch = BoardController(this, exercise = true).apply {
            toolsProvider = boardTools0   // 同一份工具状态（boardTools）
            onExerciseClose = { this@ReaderActivity.exercise.screen.setScratchShown(false) }
            canvas.onLassoSelChanged = { refreshHud() }
            onHudChanged = { if (exScratchOpen()) refreshHud() }
        }
        // 习题页「草稿纸」：眼前这道题的那张盖在练习区上（null = 收起 / 换走）
        exercise.screen.onScratchCard = { id, title -> showExerciseScratch(id, title) }
        // 顶栏 + 标签页栏是一整块"上边的壳"：画布在它下面铺满，靠 setBarHeight 让开这块高度
        val chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar.view, LinearLayout.LayoutParams(-1, -2))
            addView(tabsBar.view, LinearLayout.LayoutParams(-1, -2))
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Ui.col(this@ReaderActivity, R.color.surface_dim))
            addView(canvasHost, FrameLayout.LayoutParams(-1, -1))
            // 草稿纸覆盖层：在 chrome **之下**（顶栏/标签页栏自带底色，纸不铺进那条带子——
            // handoff §7.1 的白压白坑），在标签页画布之上（纸开着时吃掉全部指针事件，
            // PDF 上一笔都落不下——这是这个功能的定义）。topMargin 由 applyChromeHeight 让开 chrome。
            addView(scratch.canvas, FrameLayout.LayoutParams(-1, -1))
            // 画板标签的整页画布：与草稿纸同一层级（chrome 之下，topMargin 同由 applyChromeHeight 给）
            for (bc in boardPool) addView(bc.canvas, FrameLayout.LayoutParams(-1, -1))
            // 习题标签的整页（同画板：chrome 之下，topMargin 由 applyChromeHeight 给）
            addView(exercise.screen.view, FrameLayout.LayoutParams(-1, -1))
            addView(md.view, FrameLayout.LayoutParams(-1, -1))   // Markdown 笔记标签的整页（同习题）
            addView(webPage.view, FrameLayout.LayoutParams(-1, -1))   // 网页标签的整页（同 Markdown）
            addView(refWin.view, FrameLayout.LayoutParams(-1, -1))
            addView(chrome, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(openingLabel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            // 划字动作条：贴屏幕底部居中，只在有选区时显形（见 TextSelectBar）
            addView(selectBar.view, selectBar.layoutParams())
            // Agent 面板：盖在 chrome 与浮层之上、抽屉之下；覆盖层本身不吃触摸，面板外照常翻书写字
            addView(agent.view, FrameLayout.LayoutParams(-1, -1))
            // 抽屉加在最后 = 盖在最上层（含 chrome 与全部浮层）：开着时下面一律不响应（同模式2）
            addView(drawer.view, FrameLayout.LayoutParams(-1, -1))
            addView(sideKeys.ring, FrameLayout.LayoutParams(-1, -1))   // 侧键长按倒计时环：最上层、不吃触摸
        }
        // 可自由编组的工具栏（shared/Toolbox，两模式同一套、布局共用一份）：草稿纸与画板控制栏的每颗键也是工具，
        // 两边同名的键（适应内容、纸样…）在布局里是同一颗，此刻哪边开着就是哪边那份。
        // 浮着的组插在划字动作条之下（抽屉永远在最上层）
        bar.tools.apply {
            minTop = { chromeHeight() }
            below = selectBar.view
            adopt(scratch.barView as LinearLayout, Toolbox.SCRATCH_BAR_KEYS) { scratch.barView.visibility == View.VISIBLE }
            for (bc in boardPool) adopt(bc.barView as LinearLayout, Toolbox.BOARD_BAR_KEYS) { bc.barView.visibility == View.VISIBLE }
            adopt(exScratch.barView as LinearLayout, Toolbox.BOARD_BAR_KEYS + "padClose") { exScratch.barView.visibility == View.VISIBLE }
            attach(root)
        }
        scratch.onBarShown = { bar.tools.refresh() }
        for (bc in boardPool) bc.onBarShown = { bar.tools.refresh() }
        exScratch.onBarShown = { bar.tools.refresh() }
        for (bc in boardPool) bc.onHudChanged = { if (curTab()?.boardCtl === bc) refreshHud() }   // 画板滚动 / 加页 → 顶栏页码跟着变
        setContentView(root)
        barH = bar.height()
        applyChromeHeight()
        refreshHud()
        // 进度落库的心跳**只起一条**，由它自己认当前是哪个标签页（每装载一篇就起一条的话，
        // 开到第三篇时一秒钟要写三次库）
        handler.postDelayed(saver, SAVE_INTERVAL_MS)
        handler.postDelayed(memTicker, 30_000L)
        // 顶栏避开状态栏：不处理的话按钮压在时钟上，点击会被系统栏吃掉（见 shared/Insets.kt）。
        root.onSystemInsets { left, top, right, bottom ->
            barH = bar.applyTopInset(top)
            applyChromeHeight()
            // 习题页铺到屏幕底：底部「上一题 / 下一题」那条要让开手势条 / 导航栏（手机上才明显，平板底边一直有余量），
            // 横屏手机侧边的导航栏 / 挖孔同理
            exercise.screen.setSystemInsets(left, right, bottom)
            selectBar.setSideInsets(left, right)   // 划字浮条：横屏手机左右让开导航栏 / 挖孔
        }
    }

    /** 画布要让开的上边高度 = 顶栏（含状态栏让位）+ 标签页栏 */
    private fun chromeHeight(): Int = barH + tabsBar.height()

    private fun applyChromeHeight() {
        val h = chromeHeight().toFloat()
        for (t in tabs) t.canvas?.setBarHeight(h)
        // 覆盖层与浮条让开顶栏+标签页栏（纸不铺进 chrome 那条带子，§7.1）
        (scratch.canvas.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = h.toInt()
            scratch.canvas.layoutParams = it
        }
        for (bc in boardPool) (bc.canvas.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = h.toInt()
            bc.canvas.layoutParams = it
        }
        (exercise.screen.view.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = h.toInt()
            exercise.screen.view.layoutParams = it
        }
        (md.view.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = h.toInt()
            md.view.layoutParams = it
        }
        (webPage.view.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.topMargin = h.toInt()
            webPage.view.layoutParams = it
        }
        // 浮着的工具组：没挪过的贴 chrome 下方，挪过的不许钻进 chrome（Toolbox.minTop 现读 chromeHeight）
        bar.tools.relayout()
    }

    // ---------- 工作区 ----------

    /**
     * 开一个工作区：开库 + 读书库列表（一趟后台做完），然后恢复它自己的标签页组。
     *
     * @param initialDoc 非空 = 恢复完标签页组后再确保这一篇开着并激活（从书库点进来的那一篇）。
     */
    private fun openWorkspace(dir: File, initialDoc: String?) {
        workspace = dir
        workspaceName = dir.name
        tabsBar.setWorkspace(dir.name)
        title = dir.name
        showOpening("正在打开 ${dir.name}…")
        runInBackground(
            what = "开工作区库 ${dir.name}",
            work = {
                // 服务器工作区：不等服务器，直接开本机这份（2026-11-24 用户定）；拉取由开着时的同步做、状态在顶栏同步键上。
                // 只等上一轮（关工作区后那一轮）写完库，最多 3 秒（`ServerSync.beforeOpen`）
                ServerSync.beforeOpen(applicationContext, dir)
                val s = LibraryStore.open(dir)
                try {
                    WsOpened(
                        s, s.workspaceName(), s.allDocuments(), s.boards(),
                        onServer = !s.meta(SyncClient.META_SERVER_URL).isNullOrEmpty(),
                        webs = s.webDocs(),
                    )
                } catch (e: Throwable) {
                    // 只抛不关的话，这个库连接（带 WAL）就悬在后台了（同 §9.5 的 discard 理由）
                    runCatching { s.close() }
                    throw e
                }
            },
            ok = { attachWorkspace(dir, it, initialDoc) },
            fail = { failWorkspace(dir, it.message ?: it.javaClass.simpleName) },
            discard = { o -> Bg.submit("丢弃工作区库 ${dir.name}") { o.store.close() } },
        )
    }

    private fun attachWorkspace(dir: File, o: WsOpened, initialDoc: String?) {
        val q = StoreQueue(o.store)
        queue = q
        onServer = o.onServer
        refreshSyncKey()   // 同步键只在服务器工作区出现
        // 开着时：本机改动停手 2 秒后推（退到后台马上推）；服务器有动静就拉，拉下来的让界面跟上（`onRemoteRows`）
        if (o.onServer) ServerSync.sessionStart(
            this, dir, q,
            noteSkip = { md.unsavedSyncPaths() },
            onNotes = { md.onRemoteFilesChanged() },
        ) { rows -> onRemoteRows(rows) }
        libTitles = o.docs.associate { it.id to it.title }
        agent.workspaceChanged()   // 对话挂在工作区上（工具读的是它）：换了就清空重来
        workspaceName = o.name.ifEmpty { dir.name }
        tabsBar.setWorkspace(workspaceName)
        libDocs = o.docs
        libBoards = o.boards
        libWebs = o.webs
        for (bc in boardPool) bc.bind(q, dir)
        exScratch.bind(q, dir)
        // 习题：书名先给一份（恢复习题标签时要拿范围名），抽屉的分组随后从库里读
        exercise.bind(q, dir)
        md.bind(q, dir)   // 扫 Notes/ + md_doc 对账，扫完刷抽屉
        // 笔记目录默认收起、记住展开了哪几个（与书库页共用一份，`MdFolderState`）
        drawer.noteExpanded = MdFolderState.load(this, dir.absolutePath)
        drawer.onNoteFoldChanged = { set -> MdFolderState.save(this, dir.absolutePath, set) }
        // 文档分组的收起状态同理（与书库页共用，`LibFoldState`；每次开抽屉在 refreshDrawerLibrary 里重读）。
        // 抽屉只管 `doc:` 开头的键，存回去时书库页的其它段（画板 / 笔记…）按 prefs 里现在的值原样留着
        drawer.docCollapsed = LibFoldState.load(this, dir.absolutePath)
        drawer.onDocFoldChanged = { set ->
            val all = LibFoldState.load(this, dir.absolutePath)
            all.removeAll { it.startsWith(LibFoldState.doc("")) }
            all.addAll(set.filter { it.startsWith(LibFoldState.doc("")) })
            LibFoldState.save(this, dir.absolutePath, all)
        }
        webPage.bind(q, dir)
        refreshWebPages()
        exercise.setDocTitles(libTitles)
        exercise.refreshGroups()
        pushDrawerLibrary()
        // 老的默认图层行（v29 前全库共用一个 id，见 LibraryStore.inkLayerRowId）改成所属文档的 id，同步带给别的设备
        q.submit("默认图层按文档区分") { s -> runCatching { s.normalizeDefaultInkLayers() }.onFailure { Log.w(TAG, "默认图层改名失败", it) } }
        // 笔迹整理（转二进制、摘 JSON 点，`../docs/BINARY-INK-PLAN.md §5`）：延后 15 秒再扫。早就整理完的库也要全表扫一遍
        // （同步下来的行可能还带 JSON 点，不能记「做完了」就不扫），9400 行的画板一扫 ~290ms，紧跟在打开后面会让
        // 开画板 / 同步的读库排队等它（2026-11-28 实测「同步：读已拉修订号 等 615ms」）
        window.decorView.postDelayed({ compactInkPoints(q, LibraryStore.InkCompactCursor(0, ""), 0) }, 15_000L)
        // 图片：开工作区时先对账再清掉待删除满 30 天的（同 Mac `WorkspaceManager.open`，`../docs/IMAGE-NOTE-PLAN.md §3`）
        window.decorView.post { purgeImages(q, dir) }
        // 定时备份：8 秒后先来一份（别和开标签页抢那几秒），之后每 6 小时（节流 30 分钟）
        handler.removeCallbacks(backupTick)
        handler.postDelayed(backupTick, 8_000L)

        // 这个卷建不起 WAL（FAT32/exFAT 的 U 盘，§9.3）：不是错误，但得说一声——退出时的
        // checkpoint 会变成空操作，「搬运前先把 -wal 合并回主库」那层保险在这里没有。
        if (!q.walEnabled) {
            Log.w(TAG, "这个卷不支持 WAL：笔迹照常落库，但 wal_checkpoint 是空操作")
            Toast.makeText(
                this,
                "这个卷不支持 WAL（多半是 FAT32/exFAT 的 U 盘）：笔迹照常保存，" +
                    "搬回 Mac 前请把整个 .unrd 文件夹一起拷",
                Toast.LENGTH_LONG,
            ).show()
        }

        // 恢复上次的标签页组。**库里没有的 id 直接丢掉**（Mac 上删过文档），
        // 不然栏上会挂一个点开就报错的标签页。
        val saved = TabSet.load(this, dir.absolutePath)
        tabs.clear()
        active = -1
        for (id in saved.docIds) {
            if (tabs.size >= MAX_TABS) break
            // 画板标签（`board:<id>`）按画板表认，文档标签按书库认；都查不到的（别处删过）丢掉
            val t = tabTitleOf(id) ?: continue
            if (tabs.none { it.docId == id }) tabs.add(Tab(id, t))
        }
        var want = saved.active.coerceIn(0, max(0, tabs.size - 1))
        if (initialDoc != null) {
            val i = tabs.indexOfFirst { it.docId == initialDoc }
            // 书库点的一组习题：已开着这一组（公用或单独开的）→ 切过去；否则同一支的公用习题标签就地换组（同 [openExercises]）
            val exScope = if (i < 0 && TabSet.isExercise(initialDoc)) ExScope.parse(TabSet.exerciseKeyOf(initialDoc)) else null
            val exSame = if (exScope == null) -1 else tabs.indexOfFirst { it.isExercise && TabSet.exerciseKeyOf(it.docId) == exScope.key }
            val exShared = if (exScope == null || exSame >= 0) -1 else tabs.indexOfFirst {
                it.isExercise && !TabSet.isSeparateExercise(it.docId) && it.exerciseScope?.isMistakes == exScope.isMistakes
            }
            when {
                i >= 0 -> want = i
                exSame >= 0 -> want = exSame
                exShared >= 0 && tabTitleOf(initialDoc) != null -> {
                    tabs[exShared] = Tab(initialDoc, tabTitleOf(initialDoc) ?: getString(R.string.ex_title))
                        .also { it.usedAt = tabs[exShared].usedAt }
                    want = exShared
                }
                tabTitleOf(initialDoc) != null && tabs.size < MAX_TABS -> {
                    tabs.add(Tab(initialDoc, tabTitleOf(initialDoc) ?: "文档"))
                    want = tabs.size - 1
                }
                else -> Log.w(TAG, "要打开的文档不在库里/标签页已满：$initialDoc")
            }
        }
        Log.i(TAG, "工作区《${o.name.ifEmpty { dir.name }}》${o.docs.size} 篇文档，恢复标签页 ${tabs.size} 个")
        refreshDrawerLibrary()   // 工作区信息（同步状态、哪几本没下载）随后到
        if (tabs.isEmpty()) {
            showNoTabs()
            return
        }
        activate(want)
    }

    /**
     * 一个标签都没有（第一次开这个工作区、存的几篇都被删了、或把最后一个关了）：留在工作区里、打开抽屉的书库，
     * 别停在一块空白上让人猜下一步点哪儿（2026-11-20 书库页去掉后，这里就是原来的「书库页」）。
     */
    private fun showNoTabs() {
        showOpening(getString(R.string.tabs_none_short))
        refreshTabsBar()
        refreshHud()
        if (!drawer.isOpen) {
            exercise.refreshGroups()
            drawer.open(ReaderDrawer.TAB_LIB)
        }
    }

    /**
     * 工作区关了再开（上传到服务器 / 变回本地之后：「是不是服务器工作区」变了，同步会话要按新身份重建）。
     * 标签页组照常记下、重开后恢复，停在原来那篇。
     */
    private fun reopenWorkspace() {
        val dir = workspace ?: return
        val doc = curTab()?.docId
        closeWorkspace(syncAfter = false) { if (!isFinishing && workspace == null) openWorkspace(dir, doc) }
    }

    private fun purgeImages(q: StoreQueue, dir: File) {
        if (queue !== q) return
        q.submit("图片对账清理", { s ->
            runCatching {
                // 回收站先清到期的（30 天），再算图片：还被回收站条目引用着的图一张都不删（方案 §2.6）
                val trashGone = Trash.purgeExpired(s, dir)
                if (trashGone > 0) Log.i(TAG, "回收站清掉到期条目 $trashGone 条")
                s.reconcileImageOrphans()
                val keep = Trash.protectedImages(dir)
                val before = Iso.string(java.time.Instant.now().minus(java.time.Duration.ofDays(30)))
                val gone = s.purgeableImages(before).filter { it.sha256 !in keep }
                for (im in gone) {
                    ImageAssets.remove(dir, im.sha256, im.ext)   // 文件不在也照删行（幂等）
                    s.deleteImage(im.sha256)
                }
                if (gone.isNotEmpty()) Log.i(TAG, "清掉待删除满 30 天的图片 ${gone.size} 张")
                // 网页文件（`../docs/WEB-DOC-PLAN.md §6`）：库里的网页与回收站都不用、且一天前就在的删掉
                val webGone = com.xvan.unireader.local.web.WebAssets.purge(
                    dir, s.webFileHashes() + Trash.protectedWebFiles(dir), System.currentTimeMillis() - 86_400_000L,
                )
                if (webGone > 0) Log.i(TAG, "清掉没人用的网页文件 $webGone 个")
            }.onFailure { Log.w(TAG, "图片对账清理失败（下次打开再来）", it) }
        })
    }

    /**
     * 一批一个队列任务地整理笔迹行（点集转二进制、摘掉 JSON 点；updated_at 不动）：
     * 这期间用户落的笔照常插队进来，不用等整个工作区整理完。换了工作区（队列换了）就停，下次打开接着整理。
     */
    private fun compactInkPoints(q: StoreQueue, cur: LibraryStore.InkCompactCursor, done: Int) {
        if (queue !== q) return
        q.submit("笔迹转二进制", { s ->
            runCatching { s.compactInkPointsStep(cur) }
                .onFailure { Log.w(TAG, "笔迹转二进制中断（下次打开接着整理）", it) }
                .getOrNull()
        }, { r ->
            val (n, next) = r ?: return@submit
            if (next != null) compactInkPoints(q, next, done + n)
            else if (done + n > 0) Log.i(TAG, "笔迹转二进制完成：整理了 ${done + n} 行")
        })
    }

    private fun failWorkspace(dir: File, reason: String) {
        openingLabel.text = "打不开这个工作区"
        Sheet(this)
            .title("打不开这个工作区")
            .subtitle("${dir.name}：$reason")
            .cancelable(false)
            .action("返回", primary = true)
            .show()
            .setOnDismissListener { if (tabs.isEmpty()) finish() }
    }

    /**
     * 切到另一个工作区。**先校验、后拆**：校验不过就什么都不动（原地不动比"关掉了又开不了新的、
     * 落在一片空白上"强）。校验走后台——`Workspace.check` 在慢卷冷缓存下实测 2.1 秒（§9.5）。
     */
    private fun switchWorkspace(dir: File, initialDoc: String?) {
        if (workspace?.absolutePath == dir.absolutePath) {
            if (initialDoc != null) openDoc(initialDoc)
            return
        }
        if (busyDlg != null) return
        Log.i(TAG, "切换工作区 → ${dir.absolutePath}")
        busyDlg = Sheet(this).busy("正在打开 ${dir.name}…")
        runInBackground(
            what = "校验工作区 ${dir.name}",
            work = { Workspace.check(dir) },
            ok = { c ->
                dismissBusy()
                when (c) {
                    is Workspace.Check.Bad -> {
                        Workspace.forget(this, dir.absolutePath)   // 失效的最近项别再留着
                        showAlert("打不开这个工作区", c.reason)
                    }
                    is Workspace.Check.OK -> {
                        // 同 Launcher.openWorkspace：换成 ext4 映射时旧路径拿掉
                        if (c.dir.absolutePath != dir.absolutePath) Workspace.forget(this, dir.absolutePath)
                        Workspace.remember(this, c.dir.absolutePath)
                        if (c.readOnly) Log.w(TAG, "库文件只读：${c.db.absolutePath}")
                        closeWorkspace()
                        openWorkspace(c.dir, initialDoc)
                    }
                }
            },
            fail = {
                dismissBusy()
                showAlert("打不开这个工作区", "校验时出错：${it.message}")
            },
        )
    }

    /**
     * 收掉当前工作区：进度落库 → 记下标签页组 → 卸载全部标签页 → 关库。
     *
     * 顺序不能乱：[saveTabSet] 必须在 [tabs] 清空之前（空列表等于把这个工作区的记录删掉），
     * 关库必须最后（它排在队尾，前面攒的写才落得下去，见 [StoreQueue.close]）。
     *
     * @param syncAfter 服务器工作区关掉后同步一轮（还原备份要换库文件，那次传 false：不能有别的连接开着它）
     */
    private fun closeWorkspace(syncAfter: Boolean = true, onClosed: (() -> Unit)? = null) {
        scratch.close()   // 开着的草稿纸属于这个工作区的文档，随它一起收
        scratch.bind(null, "", emptyList())
        for (bc in boardPool) bc.bind(null, null)   // 画板同理（bind(null) 顺带收起）
        for (t in tabs) t.boardCtl = null
        exercise.screen.setScratchShown(false)
        exScratch.bind(null, null)
        libBoards = emptyList()
        exercise.close()
        exercise.screen.view.visibility = View.GONE
        exercise.bind(null, null)
        md.close()
        md.bind(null, null)
        webPage.close()
        webPage.bind(null, null)
        libWebs = emptyList()
        pendingJump = null
        tocReview.clear()
        for (t in tabs) saveProgress(t)
        saveTabSet()
        for (t in tabs) unload(t)
        tabs.clear()
        active = -1
        libTitles = emptyMap()
        tabsBar.setTabs(emptyList(), -1)
        handler.removeCallbacks(backupTick)
        val q = queue
        val closing = workspace
        val wasOnServer = onServer
        if (wasOnServer && closing != null) ServerSync.sessionStop(closing)
        onServer = false
        refreshSyncKey()
        queue = null
        workspace = null
        // 服务器工作区：连接真关了之后再完整同步一轮（关掉之前跑就是两条连接同时写，见 ServerSync 类注释）
        val app = applicationContext
        val after: (() -> Unit)? = if (wasOnServer && closing != null && syncAfter) {
            { ServerSync.workspaceClosed(app, closing); onClosed?.invoke() }
        } else {
            onClosed
        }
        if (q != null) q.close(after) else after?.invoke()
        refreshHud()
    }

    // ---------- 工作区备份（`../docs/BACKUP-PLAN.md §3`） ----------

    /** 开着工作区时每 6 小时一份（节流 30 分钟），开工作区 8 秒后先来一份（同 Mac `scheduleOpenBackup`） */
    private val backupTick = object : Runnable {
        override fun run() {
            backupNow(force = false)
            handler.postDelayed(this, Backups.INTERVAL_MS)
        }
    }

    private fun backupNow(force: Boolean, then: ((File?) -> Unit)? = null) {
        val ws = workspace ?: return
        val q = queue ?: return
        q.submit("工作区备份", { s -> runCatching { Backups.run(s, ws, force) }.getOrNull() }, { f -> then?.invoke(f) })
    }

    private fun showBackups() {
        val ws = workspace ?: return
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        fun render() {
            list.removeAllViews()
            list.addView(Ui.tip(this, getString(R.string.backup_hint)))
            val items = Backups.items(ws)
            if (items.isEmpty()) list.addView(Ui.body(this, getString(R.string.backup_none)))
            val fmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            for (it in items) {
                val label = fmt.format(it.date) + "　" + (it.bytes / 1024).let { kb -> if (kb >= 1024) "%.1f MB".format(kb / 1024.0) else "$kb KB" } +
                    if (it.isRestorePoint) "　" + getString(R.string.backup_restore_point) else ""
                list.addView(
                    PadPanels.iconRow(this, R.drawable.ic_doc, label, trailing = Ui.textButton(this, getString(R.string.backup_restore)) {
                        dlg?.dismiss()
                        confirmRestore(it, fmt.format(it.date))
                    }) {},
                )
            }
        }
        render()
        dlg = Sheet(this).title(getString(R.string.backup_title)).content(list)
            .action(getString(R.string.backup_now), dismiss = false) {
                backupNow(force = true) { f ->
                    Toast.makeText(this, getString(if (f != null) R.string.backup_done else R.string.backup_failed), Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            .action(getString(R.string.act_done), primary = true)
            .show()
    }

    /**
     * 还原（低频高危，流程笨一点才安全，同 Mac）：当前库先存还原点 → 关掉这个工作区（等连接真关了）→
     * 换库文件（连 `-wal` / `-shm`）→ 重新打开。Mac 是退出 App，本端关了再开就是同一个效果（全部状态重建）。
     */
    private fun confirmRestore(item: Backups.Item, label: String) {
        Sheet(this).title(getString(R.string.backup_restore_confirm, label))
            .subtitle(getString(R.string.backup_restore_msg))
            .action(getString(R.string.act_cancel))
            .action(getString(R.string.backup_restore), primary = true) {
                val ws = workspace ?: return@action
                val q = queue ?: return@action
                q.submit("还原前存还原点", { s -> runCatching { Backups.saveRestorePoint(s, ws) }.getOrNull() }, { point ->
                    if (point == null) {
                        showAlert(getString(R.string.backup_title), getString(R.string.backup_failed))
                        return@submit
                    }
                    val busy = Sheet(this).busy(getString(R.string.backup_restoring))
                    closeWorkspace(syncAfter = false) {
                        Bg.submit("换库文件") {
                            val err = runCatching { Backups.replaceLibrary(ws, item.file) }.exceptionOrNull()
                            runOnUiThread {
                                busy.dismiss()
                                if (err != null) showAlert(getString(R.string.backup_title), err.message ?: "")
                                openWorkspace(ws, null)
                            }
                        }
                    }
                })
            }
            .show()
    }

    /**
     * 「快捷切换工作区」的入口（标签页栏最左的芯片，2026-08-05 用户定的形态）。
     * 列的是**已经知道的那些**：最近打开 + 上次扫描到的。找新的走「打开其它 .unrd…」——
     * 目录浏览器与扫描都在启动页，不在这儿再实现一遍。
     */
    private fun showWorkspaceSwitcher() {
        val curPath = workspace?.absolutePath
        val recents = Workspace.recents(this)
        val scanned = Workspace.scanned(this).filter { it !in recents }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        val sheet = Sheet(this).title("切换工作区")
        for (path in recents + scanned) {
            val dir = File(path)
            val isCur = path == curPath
            list.addView(
                PadPanels.iconRow(
                    this,
                    R.drawable.ic_doc,
                    dir.name.ifEmpty { path },
                    if (isCur) Ui.accent(this) else Ui.onVariant(this),
                    // 当前这个打一个勾（纯标记，不是按钮——点它和点整行是同一件事）
                    trailing = if (!isCur) {
                        null
                    } else {
                        ImageView(this).apply {
                            setImageResource(R.drawable.ic_check)
                            imageTintList = ColorStateList.valueOf(Ui.accent(this@ReaderActivity))
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                        }
                    },
                ) {
                    dlg?.dismiss()
                    if (!isCur) switchWorkspace(dir, null)
                },
            )
        }
        if (recents.isEmpty() && scanned.isEmpty()) {
            sheet.subtitle("还没有别的工作区。用下面的「打开其它 .unrd…」去找。")
        }
        sheet.content(list)
        sheet.action("取消")
        sheet.action("打开其它 .unrd…", primary = true) {
            // 启动页有目录浏览器 + 扫描；从那儿开的工作区会把这个实例调回前台（见 [start]）。
            // REORDER_TO_FRONT：栈底本来就有一个启动页（App 是从它进来的），复用它而不是再叠一个——
            // 否则每切一次工作区，栈里就多一对「启动页 + 书库」，返回键要按好几下才退得出去。
            startActivity(
                Intent(this, Launcher::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        dlg = sheet.show()
    }

    // ---------- 标签页 ----------

    private fun saveTabSet() {
        val ws = workspace ?: return
        TabSet.save(this, ws.absolutePath, tabs.map { it.docId }, max(0, active))
    }

    private fun refreshTabsBar() {
        tabsBar.setTabInfos(tabs.map(::tabInfo), active)
    }

    /** 标签的类型图标 + 一行小字（标签总览卡片上用；横排标签只显示标题） */
    private fun tabInfo(t: Tab): DocTabsBar.TabInfo = when {
        t.isBoard -> DocTabsBar.TabInfo(t.title, R.drawable.ic_scratch, getString(R.string.tab_kind_board))
        t.isMarkdown -> DocTabsBar.TabInfo(t.title, R.drawable.ic_note, getString(R.string.tab_kind_note))
        t.isWeb -> DocTabsBar.TabInfo(t.title, R.drawable.ic_globe, getString(R.string.tab_kind_web))
        t.isExercise -> DocTabsBar.TabInfo(t.title, R.drawable.ic_exercise, getString(R.string.tab_kind_exercise))
        else -> DocTabsBar.TabInfo(t.title, R.drawable.ic_doc, if (t.canvas != null) getString(R.string.tab_kind_pdf_page, t.curPage + 1) else "")
    }

    /**
     * 截眼前这一篇（顶栏 + 标签栏以下）当它在标签总览里的缩略图。只在手机排法下用得上。
     * 用 `PixelCopy` 取窗口里真正显示着的像素：PDF 页图、画板、网页一个办法，不用各自出图；
     * 只截上面一截（卡片是竖的、上对齐），缩到卡片那么宽，一张一两 MB。截不了就算了，卡片显示类型图标。
     */
    private fun captureThumb(t: Tab?, done: () -> Unit) {
        val root = window.decorView
        val w = root.width
        val top = chromeHeight()
        val h = root.height - top
        if (t == null || w <= 0 || h <= 0) {
            done()
            return
        }
        val srcH = min(h, (w * 1.3f).toInt())
        val scale = min(1f, Ui.dp(this, 170).toFloat() / w)
        val bmp = try {
            android.graphics.Bitmap.createBitmap(max(1, (w * scale).toInt()), max(1, (srcH * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            done()
            return
        }
        try {
            android.view.PixelCopy.request(window, android.graphics.Rect(0, top, w, top + srcH), bmp, { rc ->
                if (rc == android.view.PixelCopy.SUCCESS) t.thumb = bmp
                done()
            }, handler)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "截标签缩略图失败", e)
            done()
        }
    }

    // ---------- 抽屉（目录 / 书库），与模式2 共用 shared/ReaderDrawer ----------

    /**
     * 已经把**装载完**那一份目录推给抽屉的是哪一篇（空 = 还没推过真目录）。
     * 拿它挡重复推送：[ReaderDrawer.setToc] 会清掉用户手动折叠的分支，同一篇不该反复清。
     */
    private var drawerTocId = ""

    /** 工作区当前的书库快照（顺序与书库页一致）；`open` 标记由 [tabs] 现算 */
    private var libDocs = listOf<LibDocument>()

    /**
     * 把当前标签页的目录喂给抽屉。模式2 的目录是 Mac 的 `toc` 广播，模式1 就在 [PdfSource.toc]
     * 里现成放着——两边最后都变成同一份 [TocItem] 表交给同一个抽屉画。
     *
     * 标签页还在装载时 `pdf` 是空的，[ReaderDrawer] 会显示「本文档没有目录」；装载完
     * [attachTab] 再推一次就补上了。
     */
    private fun pushDrawerToc() {
        val t = curTab()
        val id = t?.docId ?: ""
        val pdf = t?.pdf?.toc                     // 还在装载时是 null：先推空的占位，装载完再推真的
        // 自建目录优先（`../docs/TOC-REVIEW-PLAN.md §2`）；去重键带上它，切换 / 改了才重推
        val toc = if (t?.pdf != null) tocReview.effectiveToc(id, pdf) else pdf
        val key = if (toc != null) "$id#${tocReview.tocKey(id)}" else ""
        drawer.tocMenuLabel = if (t?.pdf != null) tocReview.menuLabel(id) else ""
        drawer.onTocMenu = if (t?.pdf != null) ({ tocReview.showTocMenu() }) else null
        if (toc != null && key == drawerTocId) { drawer.refreshTocPage(); return }
        drawer.setDocV(id)                        // 与 setToc 的 docId 对上才敢渲染（同模式2 的核对）
        drawer.setToc(id, toc ?: emptyList())
        drawerTocId = key
        pushDrawerBookmarks()
    }

    /**
     * 去库里读一次书签喂抽屉（异步，同 [refreshDrawerLibrary] 的套路）。
     * 模式2 那边这一步是 Mac 的 `bookmarks` 广播；模式1 的真源就在本机库里。
     */
    private fun pushDrawerBookmarks() {
        val id = curTab()?.docId ?: run { drawer.setBookmarks("", emptyList()); return }
        val q = queue ?: return
        q.submit("读书签（抽屉）", { s -> s.bookmarks(id) }, { list ->
            // 库里已按「页 → 页内位置 → 建立时刻」排好，这里原样转一层
            drawer.setBookmarks(id, list.map { BookmarkItem(it.id, it.page, it.frac, it.title) })
            // 页面上的红缎带（贴页右缘）：与 Mac / 模式2 同形同色
            cur()?.setBookmarkMarks(
                list.map { PageCanvasView.BookmarkMark(it.id, it.page, it.frac, it.title) },
            )
        })
    }

    /** 书签的三种写（加/改名/删）：写库 → 读回来 → 喂抽屉。本地表一个字不改（同模式2 的纪律）。 */
    private fun writeBookmark(what: String, body: (LibraryStore) -> Unit) {
        val q = queue ?: return
        q.submit(what, { s -> body(s) }, { pushDrawerBookmarks() })
    }

    /** 去库里读一次书库列表喂抽屉（异步；模式2 那边是 Mac 主动广播 `library`） */
    private fun refreshDrawerLibrary() {
        val q = queue ?: return
        val ws = workspace ?: return
        workspace?.let { drawer.docCollapsed = LibFoldState.load(this, it.absolutePath) }
        // 顺带读工作区信息（服务器 / 离线副本 / 哪几本本机没有 PDF），抽屉表头与「未下载」小字用
        q.submit("读书库列表（抽屉）", { s ->
            val docs = s.allDocuments()
            docs to runCatching { wsActions.load(s, ws, docs) }.getOrNull()
        }, { (docs, info) ->
            libDocs = docs
            libTitles = docs.associate { it.id to it.title }   // 抽屉里点开的那篇要拿得到标题
            if (workspace == ws) wsActions.setInfo(info)
            // 改过书名的：标签上的标题跟着换
            var renamed = false
            for (t in tabs) libTitles[t.docId]?.let { if (it != t.title) { t.title = it; renamed = true } }
            if (renamed) refreshTabsBar()
            pushDrawerLibrary()
        })
    }

    /** 用手上这份快照重推书库（`open` 标记随标签页增删变，不必再去库里读一遍） */
    private fun pushDrawerLibrary() {
        val opened = tabs.map { it.docId }.toSet()
        val info = wsActions.info
        val missing = info?.missing.orEmpty()
        // 本机没有 PDF 的书：服务器工作区 = 还没下载（点开会问要不要下）；离线副本 = 当初没带；别的 = 文件找不到了
        val notDl = getString(
            when {
                info?.serverUrl != null -> R.string.srv_pdf_not_downloaded_short
                info?.isMirror == true -> R.string.lib_pdf_not_in_mirror
                else -> R.string.lib_pdf_missing
            },
        )
        drawer.setLibrary(
            workspaceName,
            libDocs.map { LibItem(it.id, it.title, opened.contains(it.id), it.group, if (it.id in missing) notDl else "") },
        )
        drawer.setLibStatus(wsActions.statusLine())
        drawer.setBoards(
            libBoards.map { LibItem(it.id, board.displayName(it), opened.contains(TabSet.boardKey(it.id))) },
        )
        drawer.setWebPages(
            if (queue == null) null else libWebs.map { LibItem(it.id, it.title, opened.contains(TabSet.webKey(it.id))) },
        )
        if (queue != null) {
            drawer.setNotes(
                md.nodes(tabs.filter { it.isMarkdown }.map { TabSet.mdRelOf(it.docId) }.toSet()),
                md.referenced,
            )
        } else {
            drawer.setNotes(null)
        }
    }

    // ---------- Markdown 笔记（`../docs/MARKDOWN-NOTES-PLAN.md`） ----------

    /** 扫完一遍后：已经不在的笔记标签收掉（Mac 上删了 / 改了名），在的刷一下标题 */
    private fun refreshMdTitles() {
        if (md.scan == null) return
        var changed = false
        for (i in tabs.indices.reversed()) {
            val t = tabs[i]
            if (!t.isMarkdown) continue
            val rel = TabSet.mdRelOf(t.docId)
            if (!md.exists(rel)) {
                if (i == active) continue   // 正在看的那篇不硬关，编辑器那边会说「已经不在了」
                dropTab(i)
                if (active > i) active--
                changed = true
            } else if (t.title != md.titleOf(rel)) {
                t.title = md.titleOf(rel)
                changed = true
            }
        }
        if (changed) { refreshTabsBar(); saveTabSet() }
    }

    private fun newMdNote() {
        val edit = PadPanels.inputBox(this, getString(R.string.md_name_hint))
        Sheet(this).title(getString(R.string.md_new_title)).content(edit)
            .action(getString(R.string.act_cancel))
            .action(getString(R.string.act_save), primary = true) {
                md.create(edit.text.toString()) { rel -> openDoc(TabSet.mdKey(rel)) }
            }
            .show()
    }

    private fun showMdNoteMenu(rel: String) {
        if (MdNotes.isMirror(rel)) {   // 服务器镜像只读：没有改名 / 删除（抽屉里本来也不给「更多」）
            Toast.makeText(this, getString(R.string.md_mirror_tip), Toast.LENGTH_SHORT).show()
            return
        }
        Sheet(this).title(md.titleOf(rel))
            .action(getString(R.string.md_delete)) {
                Sheet(this).title(getString(R.string.md_delete_confirm, md.titleOf(rel)))
                    .subtitle(getString(R.string.md_delete_msg))
                    .action(getString(R.string.act_cancel))
                    .action(getString(R.string.act_delete), primary = true) {
                        deleteMarkdown(rel) {}
                    }
                    .show()
            }
            .action(getString(R.string.act_cancel))
            .action(getString(R.string.md_rename), primary = true) {
                val edit = PadPanels.inputBox(this, getString(R.string.md_name_hint)).apply {
                    setText(md.titleOf(rel))
                    setSelection(text.length)
                }
                Sheet(this).title(getString(R.string.md_rename_title)).content(edit)
                    .action(getString(R.string.act_cancel))
                    .action(getString(R.string.act_save), primary = true) {
                        renameMarkdown(rel, edit.text.toString(), null, quiet = false) {}
                    }
                    .show()
            }
            .show()
    }

    private fun activateMarkdown(t: Tab) {
        hideOpening()
        md.open(TabSet.mdRelOf(t.docId))
        refreshHud()
    }

    /** 打开（或切到）本工作区的某一篇（[docId] 为 `board:<id>` 时是画板笔记） */
    private fun openDoc(docId: String) {
        val i = tabs.indexOfFirst { it.docId == docId }
        if (i >= 0) {
            if (i != active) activate(i) else Log.i(TAG, "《${tabs[i].title}》已经是当前标签页")
            return
        }
        if (tabs.size >= MAX_TABS) {
            showAlert("标签页太多了", "最多同时开 $MAX_TABS 篇，先关掉一个再开。")
            return
        }
        val fallback = when {
            TabSet.isBoard(docId) -> getString(R.string.board_untitled)
            TabSet.isExercise(docId) -> getString(R.string.ex_title)
            TabSet.isMarkdown(docId) -> md.titleOf(TabSet.mdRelOf(docId))
            TabSet.isWeb(docId) -> getString(R.string.web_page)
            else -> "文档"
        }
        tabs.add(Tab(docId, tabTitleOf(docId) ?: fallback))
        activate(tabs.size - 1)
    }

    /** 标签页标题：文档按书库、画板按画板表、习题按范围名；都查不到 = null（库里没有了） */
    private fun tabTitleOf(docId: String): String? = when {
        TabSet.isBoard(docId) -> libBoards.firstOrNull { it.id == TabSet.boardIdOf(docId) }?.let { board.displayName(it) }
        // Markdown 笔记：还没扫完（刚开工作区恢复标签时）先按路径留着，扫完由 refreshMdTitles 收掉不在的
        TabSet.isMarkdown(docId) -> TabSet.mdRelOf(docId).let { rel ->
            if (md.scan == null || md.exists(rel)) md.titleOf(rel) else null
        }
        TabSet.isWeb(docId) -> libWebs.firstOrNull { it.id == TabSet.webIdOf(docId) }?.title
        TabSet.isExercise(docId) -> {
            val sc = ExScope.parse(TabSet.exerciseKeyOf(docId))
            // 某本书（或它某一章）的习题：那本书不在了 → 这个标签也不留（同 Mac `closeExercisesIfGone`）
            if (sc == null || (sc.documentId != null && sc.documentId !in libTitles)) null else exercise.scopeTitle(sc)
        }
        else -> libTitles[docId]
    }

    /** 删一篇 Markdown 笔记（挪进 `Notes/.trash/`），开着的标签关掉。抽屉菜单与 Agent `delete_markdown` 共用。 */
    private fun deleteMarkdown(rel: String, then: (Boolean) -> Unit) {
        md.delete(rel) { ok ->
            if (ok) {
                val i = tabs.indexOfFirst { it.docId == TabSet.mdKey(rel) }
                if (i >= 0) closeTab(i)
                pushDrawerLibrary()
            }
            then(ok)
        }
    }

    /** 改名 / 挪目录，开着的标签跟着换身份（路径就是身份）。抽屉菜单与 Agent `rename_markdown` 共用；[then] 拿到新路径（失败 null）。 */
    private fun renameMarkdown(rel: String, name: String, folder: String?, quiet: Boolean, then: (String?) -> Unit) {
        md.rename(rel, name, folder, quiet) { newRel ->
            if (newRel != null && newRel != rel) {
                tabs.firstOrNull { it.docId == TabSet.mdKey(rel) }?.let { t ->
                    val i = tabs.indexOf(t)
                    tabs[i] = Tab(TabSet.mdKey(newRel), md.titleOf(newRel))
                }
                refreshTabsBar()
                saveTabSet()
                pushDrawerLibrary()
            }
            then(newRel)
        }
    }

    // ---------- 习题（`../docs/EXERCISE-PLAN.md §10.2`，同 Mac `TabsModel.openExercises`） ----------

    /**
     * 开一组题。默认只用一个公用习题标签（错题本那一支另一个）：
     * ① 已经有标签开着这一组 → 切过去（`newTab` 且它是公用的 → 就地改成单独开的，不开一个重复的）；
     * ② 否则不要新标签 → 同一支的公用标签就地换成这一组；③ 都没有 → 新开（`newTab` = 单独开的）。
     */
    /**
     * 网页 / 笔记里点了 `unireader://open?…&ex=<id 或前 8 位>`：找到这道题 → 开它所在的那一组、停在它上面（同 Agent `open_exercises` 只给 exercise_id）；
     * 错题或链接写了 `redo=1` 时以前的作答先不显示（同 Mac，2026-12-12）。
     */
    private fun openExerciseById(id: String, redo: Boolean? = null) {
        val q = queue ?: return
        q.submit("网页打开习题 ${id.take(8)}", { s -> s.exercise(id) }, { e ->
            if (e == null) {
                Toast.makeText(this, getString(R.string.web_ex_missing), Toast.LENGTH_SHORT).show()
                return@submit
            }
            val scope = e.documentId?.let { ExScope.Document(it) } ?: ExScope.Chapter(ExScope.LOOSE_ID, listOfNotNull(e.group))
            exercise.focus(e.id, fromLink = true, redo = redo)
            openExercises(scope.key, newTab = false)
        })
    }

    private fun openExercises(key: String, newTab: Boolean) {
        val scope = ExScope.parse(key) ?: return
        val i = tabs.indexOfFirst { it.isExercise && TabSet.exerciseKeyOf(it.docId) == key }
        if (i >= 0) {
            if (newTab && !TabSet.isSeparateExercise(tabs[i].docId)) replaceTab(i, TabSet.exerciseTab(key, separate = true))
            if (i != active) activate(i) else saveTabSet()
            return
        }
        if (!newTab) {
            val j = tabs.indexOfFirst {
                it.isExercise && !TabSet.isSeparateExercise(it.docId) && it.exerciseScope?.isMistakes == scope.isMistakes
            }
            if (j >= 0) {
                val wasActive = j == active
                if (wasActive) deactivate(tabs[j])
                replaceTab(j, TabSet.exerciseTab(key, separate = false))
                if (wasActive) active = -1
                activate(j)
                return
            }
        }
        openDoc(TabSet.exerciseTab(key, separate = newTab))
    }

    /** 习题标签换一组 / 改成单独开的：标签对象整个换掉（习题标签没有画布状态要搬），位置不变。 */
    private fun replaceTab(i: Int, docId: String) {
        val old = tabs[i]
        tabs[i] = Tab(docId, tabTitleOf(docId) ?: getString(R.string.ex_title)).also { it.usedAt = old.usedAt }
        refreshTabsBar()
        saveTabSet()
    }

    /** 抽屉里长按一组：「在新标签页中打开」（同 Mac 右键菜单；错题本那一行抽屉不会调过来）。 */
    private fun showExerciseGroupMenu(key: String) {
        var dlg: AlertDialog? = null
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.ex_open_new_tab)) {
                dlg?.dismiss()
                drawer.close()
                openExercises(key, newTab = true)
            },
        )
        val sc = ExScope.parse(key) ?: return
        dlg = Sheet(this).title(exercise.scopeTitle(sc)).content(col).action(getString(R.string.common_cancel)).show()
    }

    /** 习题标签激活：铺开习题页、读那一组。 */
    private fun activateExercise(t: Tab) {
        val sc = t.exerciseScope ?: run { failToOpen(t, getString(R.string.ex_closed)); return }
        hideOpening()
        exercise.screen.view.visibility = View.VISIBLE
        exercise.open(sc)
        drawer.setExerciseCurrent(sc.key)
        refreshHud()
    }

    /** 习题的「到 PDF 原页」：开（或切到）那一篇，几何就绪后跳到那一页那一处。 */
    private fun openExerciseSource(docId: String, page: Int, frac: Float) {
        if (docId !in libTitles) return
        pendingJump = Triple(docId, page, frac)
        openDoc(docId)
        // 已经装载着（切过去就有画布）→ 当场跳；没装载的等 attachTab 的 onFirstGeometry
        curTab()?.takeIf { it.docId == docId }?.canvas?.let { applyPendingJump(docId, it) }
    }

    private fun applyPendingJump(docId: String, c: LocalCanvasView) {
        val j = pendingJump ?: return
        if (j.first != docId) return
        pendingJump = null
        val t = tabs.firstOrNull { it.canvas === c }
        val from = jumpHere(c)
        if (c.scrollToPageFrac(j.second, j.third)) {
            t?.jumps?.record(from, com.xvan.unireader.shared.JumpMark(j.second, j.third, com.xvan.unireader.shared.JumpKind.LIST))
        }
        refreshHud()
    }

    // ---------- 跳转历史（后退 / 前进，规则在 shared/JumpHistory，同 Mac） ----------

    private fun jumpHere(c: LocalCanvasView) =
        com.xvan.unireader.shared.JumpMark(c.topVisiblePage(), c.topFrac(), com.xvan.unireader.shared.JumpKind.READING)

    /** 当前 PDF 标签跳到某页某处，并记进它的跳转历史。 */
    private fun jumpTo(page: Int, frac: Float, kind: com.xvan.unireader.shared.JumpKind, label: String = "") {
        val t = curTab() ?: return
        val c = cur() ?: return
        val from = jumpHere(c)
        if (c.scrollToPageFrac(page, frac)) t.jumps.record(from, com.xvan.unireader.shared.JumpMark(page, frac, kind, label))
        refreshHud()
    }

    private fun jumpStep(back: Boolean) {
        val t = curTab() ?: return
        val c = cur() ?: return
        val m = (if (back) t.jumps.back() else t.jumps.forward()) ?: return
        c.scrollToPageFrac(m.page, m.frac)
        refreshHud()
    }

    /** 长按后退 / 前进：整条来路，点一行直接过去（当前那条标成强调色）。 */
    private fun showJumpHistory() {
        val t = curTab() ?: return
        val c = cur() ?: return
        if (t.jumps.marks.isEmpty()) {
            Toast.makeText(this, R.string.jump_empty, Toast.LENGTH_SHORT).show()
            return
        }
        var dlg: android.app.AlertDialog? = null
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (m in t.jumps.marks.reversed()) {   // 最近的在上
            val what = getString(
                when (m.kind) {
                    com.xvan.unireader.shared.JumpKind.READING -> R.string.jump_kind_reading
                    com.xvan.unireader.shared.JumpKind.TOC -> R.string.jump_kind_toc
                    com.xvan.unireader.shared.JumpKind.SEARCH -> R.string.jump_kind_search
                    com.xvan.unireader.shared.JumpKind.LIST -> R.string.jump_kind_list
                },
            )
            val line = getString(R.string.jump_row, m.page + 1, m.label.ifEmpty { what })
            box.addView(
                Ui.row(this) {
                    dlg?.dismiss()
                    t.jumps.goTo(m.id)?.let { c.scrollToPageFrac(it.page, it.frac) }
                    refreshHud()
                }.apply {
                    addView(Ui.title(this@ReaderActivity, line, 16f).apply {
                        if (m.id == t.jumps.current?.id) setTextColor(Ui.accent(this@ReaderActivity))
                    })
                },
            )
        }
        dlg = Sheet(this).title(getString(R.string.jump_history))
            .content(android.widget.ScrollView(this).apply { addView(box) })
            .action(getString(R.string.act_cancel))
            .show()
    }

    // ---------- 网页（静态 HTML 课件，`../docs/WEB-DOC-PLAN.md §9`） ----------

    /** 重读网页列表，刷新抽屉与标签标题；已经不在的网页标签收掉（别处删了） */
    private fun refreshWebPages(then: (() -> Unit)? = null) {
        val q = queue ?: return
        q.submit("读网页列表", { s -> s.webDocs() }, { list ->
            libWebs = list
            var changed = false
            for (i in tabs.indices.reversed()) {
                val t = tabs[i]
                if (!t.isWeb) continue
                val w = list.firstOrNull { it.id == TabSet.webIdOf(t.docId) }
                if (w == null) {
                    if (i == active) continue   // 正在看的不硬关，页面上会说「已经不在了」
                    dropTab(i)
                    if (active > i) active--
                    changed = true
                } else if (t.title != w.title) {
                    t.title = w.title
                    changed = true
                }
            }
            if (changed) { refreshTabsBar(); saveTabSet() }
            pushDrawerLibrary()
            then?.invoke()
        })
    }

    private fun activateWeb(t: Tab) {
        hideOpening()
        webPage.open(TabSet.webIdOf(t.docId))
        refreshHud()
    }

    /** 选一个文件夹导入成网页（目录浏览器 FOLDER 模式：点进课件文件夹，按右下「导入这个文件夹」） */
    private fun importWebFolder(replacing: String? = null) {
        val ws = workspace ?: return
        FileBrowser(
            a = this,
            mode = FileBrowser.Mode.FOLDER,
            title = getString(R.string.web_import_title),
            tipText = getString(R.string.web_import_tip),
            primary = getString(R.string.web_import_here) to { dir: File?, dlg ->
                if (dir == null) {
                    showAlert(getString(R.string.web_import_title), getString(R.string.web_import_pick))
                } else {
                    dlg.dismiss()
                    runWebImport(ws, dir, replacing)
                }
            },
            onPick = { },
        ).show()
    }

    private fun runWebImport(ws: File, dir: File, replacing: String?) {
        val q = queue ?: return
        android.widget.Toast.makeText(this, getString(R.string.web_importing), android.widget.Toast.LENGTH_SHORT).show()
        // 哈希 + 拷文件在后台线程（课件里可能有视频），写库再排进库队列
        runInBackground(
            what = "导入网页 ${dir.name}",
            work = { com.xvan.unireader.local.web.WebAssets.importFolder(dir, ws) },
            ok = { entries ->
                q.submit("写网页行", { s ->
                    val W = com.xvan.unireader.local.web.WebAssets
                    val now = Iso.now()
                    val old = replacing?.let { s.webDoc(it) }
                    val paths = entries.map { it.p }.toSet()
                    val entry = if (old != null && old.entry in paths) old.entry else W.defaultEntry(entries) ?: entries.first().p
                    val w = old?.copy(manifest = W.encode(entries), entry = entry, bytes = entries.sumOf { it.n }, updatedAt = now)
                        ?: com.xvan.unireader.local.store.LibWebDoc(
                            id = java.util.UUID.randomUUID().toString().uppercase(),
                            title = htmlTitle(File(dir, entry)) ?: dir.name,
                            entry = entry, manifest = W.encode(entries), bytes = entries.sumOf { it.n },
                            createdAt = now, updatedAt = now, lastOpenedAt = now,
                        )
                    s.upsertWebDoc(w)
                    w.id
                }, { id -> refreshWebPages { openDoc(TabSet.webKey(id)); if (replacing != null) webPage.refreshFromRemote() } })
            },
            fail = { e ->
                val k = (e as? com.xvan.unireader.local.web.WebAssets.ImportError)?.kind
                val msg = when (k) {
                    com.xvan.unireader.local.web.WebAssets.ImportError.Kind.EMPTY -> getString(R.string.web_err_empty)
                    com.xvan.unireader.local.web.WebAssets.ImportError.Kind.NO_HTML -> getString(R.string.web_err_no_html)
                    com.xvan.unireader.local.web.WebAssets.ImportError.Kind.TOO_MANY_FILES,
                    com.xvan.unireader.local.web.WebAssets.ImportError.Kind.TOO_LARGE -> getString(R.string.web_err_too_big)
                    else -> e.message ?: e.javaClass.simpleName
                }
                showAlert(getString(R.string.web_import_failed), msg)
            },
        )
    }

    /** 入口页的 `<title>`（没有 = null，用文件夹名）。 */
    private fun htmlTitle(f: File): String? = runCatching {
        val head = f.inputStream().use { i -> String(i.readNBytesCompat(64 * 1024), Charsets.UTF_8) }
        val m = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(head) ?: return@runCatching null
        m.groupValues[1].replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").take(120).ifEmpty { null }
    }.getOrNull()

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = read(buf, off, n - off)
            if (r <= 0) break
            off += r
        }
        return buf.copyOf(off)
    }

    /** 网页那一行的「更多」：改名 / 换首页 / 从文件夹重新导入 / 删除（进回收站） */
    private fun showWebMenu(id: String) {
        val w = libWebs.firstOrNull { it.id == id } ?: return
        var dlg: AlertDialog? = null
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_text, getString(R.string.web_rename)) {
                dlg?.dismiss()
                val edit = PadPanels.inputBox(this, getString(R.string.web_name_hint)).apply {
                    setText(w.title)
                    setSelection(text.length)
                }
                Sheet(this).title(getString(R.string.web_rename)).content(edit)
                    .action(getString(R.string.common_cancel))
                    .action(getString(R.string.common_save), primary = true) {
                        val t = edit.text.toString().trim()
                        if (t.isNotEmpty() && t != w.title) {
                            queue?.submit("网页改名", { s -> s.upsertWebDoc(w.copy(title = t, updatedAt = Iso.now())) }, { refreshWebPages() })
                        }
                    }
                    .show()
            },
        )
        val htmls = w.entries.map { it.p }.filter { com.xvan.unireader.local.web.WebAssets.isHtml(it) }.sorted()
        if (htmls.size > 1) {
            col.addView(
                PadPanels.iconRow(this, R.drawable.ic_globe, getString(R.string.web_start_page)) {
                    dlg?.dismiss()
                    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    var pick: AlertDialog? = null
                    for (p in htmls.take(60)) {
                        list.addView(PadPanels.iconRow(this, R.drawable.ic_doc, if (p == w.entry) "✓ $p" else p) {
                            pick?.dismiss()
                            if (p != w.entry) {
                                queue?.submit("换网页首页", { s -> s.upsertWebDoc(w.copy(entry = p, updatedAt = Iso.now())) }, { refreshWebPages() })
                            }
                        })
                    }
                    pick = Sheet(this).title(getString(R.string.web_start_page)).content(android.widget.ScrollView(this).apply { addView(list) })
                        .action(getString(R.string.common_cancel)).show()
                },
            )
        }
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.web_reimport)) {
                dlg?.dismiss()
                importWebFolder(replacing = w.id)
            },
        )
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_delete, getString(R.string.web_delete), Ui.col(this, R.color.danger)) {
                dlg?.dismiss()
                Sheet(this)
                    .title(getString(R.string.web_delete_confirm, w.title))
                    .subtitle(getString(R.string.board_delete_msg))
                    .action(getString(R.string.common_cancel))
                    .action(getString(R.string.common_delete), primary = true) { deleteWebPage(w) }
                    .show()
            },
        )
        dlg = Sheet(this).title(w.title).content(col).action(getString(R.string.common_cancel)).show()
    }

    /** 删一份网页：先关开着它的标签，再归档进回收站、成了才删行（红线 11） */
    private fun deleteWebPage(w: com.xvan.unireader.local.store.LibWebDoc) {
        val ws = workspace ?: return
        val q = queue ?: return
        val i = tabs.indexOfFirst { it.docId == TabSet.webKey(w.id) }
        if (i >= 0) closeTab(i)
        q.submit("删网页", { s -> runCatching { Trash.deleteWebDoc(s, ws, w.id, w.title) }.exceptionOrNull() }, { e ->
            if (e != null) showAlert(getString(R.string.web_delete), e.message ?: e.javaClass.simpleName)
            refreshWebPages()
        })
    }

    // ---------- 画板笔记（`../docs/BOARD-NOTE-PLAN.md §5`） ----------

    /** 重读画板列表，刷新抽屉与标签标题（增删改之后都走这里，本地列表不自己推算） */
    private fun refreshBoards(then: (() -> Unit)? = null) {
        val q = queue ?: return
        q.submit("读画板笔记列表", { s -> s.boards() }, { list ->
            libBoards = list
            var titled = false
            for (t in tabs) {
                if (!t.isBoard) continue
                val b = list.firstOrNull { it.id == t.boardId } ?: continue
                val name = board.displayName(b)
                if (t.title != name) { t.title = name; titled = true }
            }
            if (titled) refreshTabsBar()
            curTab()?.takeIf { it.isBoard }?.let { title = it.title }
            pushDrawerLibrary()
            then?.invoke()
        })
    }

    /** 画板那边改名 / 改纸样写库成功：同步到列表与标签标题 */
    private fun onBoardRowChanged(b: BoardNote) {
        libBoards = libBoards.map { if (it.id == b.id) b else it }
        val name = board.displayName(b)
        var titled = false
        for (t in tabs) if (t.isBoard && t.boardId == b.id && t.title != name) { t.title = name; titled = true }
        if (titled) refreshTabsBar()
        curTab()?.takeIf { it.isBoard && it.boardId == b.id }?.let { title = name }
        pushDrawerLibrary()
    }

    /**
     * 画板笔记列表（画板浮条最左那颗键 / ⋯ 菜单）：点一篇打开（已开就切过去），末尾「新建」。
     * 每次弹之前先重读一次，别拿着过期的列表（书库页那边可能刚新建 / 改名过）。
     */
    private fun showBoardPicker() {
        refreshBoards {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            var dlg: AlertDialog? = null
            val sheet = Sheet(this).title(getString(R.string.board_title))
            if (libBoards.isEmpty()) sheet.subtitle(getString(R.string.board_none))
            val curId = curTab()?.takeIf { it.isBoard }?.boardId
            for (b in libBoards) {
                val isCur = b.id == curId
                list.addView(
                    PadPanels.iconRow(
                        this, R.drawable.ic_scratch, board.displayName(b),
                        if (isCur) Ui.accent(this) else Ui.onSurface(this),
                        trailing = if (!isCur) {
                            null
                        } else {
                            ImageView(this).apply {
                                setImageResource(R.drawable.ic_check)
                                imageTintList = ColorStateList.valueOf(Ui.accent(this@ReaderActivity))
                                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                            }
                        },
                    ) {
                        dlg?.dismiss()
                        openDoc(TabSet.boardKey(b.id))
                    },
                )
            }
            if (libBoards.isNotEmpty()) list.addView(Ui.divider(this))
            list.addView(
                PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.board_new)) {
                    dlg?.dismiss()
                    createBoard()
                },
            )
            sheet.content(list)
            sheet.action(getString(R.string.common_cancel))
            dlg = sheet.show()
        }
    }

    /**
     * 新建一篇画板并在新标签里打开：先选模式（无限画布 / 分页，`../docs/BOARD-NOTE-PLAN.md §9.4`），
     * 分页连初始页一起写（表不存在且补不上 = 建不了，说一句）。
     */
    private fun createBoard() {
        if (queue == null) return
        NewBoardSheet.show(this) { spec -> createBoard(spec) }
    }

    private fun createBoard(spec: NewBoardSheet.Spec) {
        val q = queue ?: return
        val now = Iso.now()
        val b = BoardNote(
            id = newBoardId(), title = "", bg = ScratchPad.DEFAULT_BG, pattern = ScratchPad.DEFAULT_PATTERN,
            groupName = "", createdAt = now, updatedAt = now, lastOpenedAt = now,
        )
        q.submit("新建画板 ${b.id.take(8)}", { s ->
            val ok = runCatching { BoardController.createBoard(s, b, spec) }
                .onFailure { Log.e(TAG, "新建画板写库失败", it) }
                .isSuccess
            ok to s.boards()
        }, { (ok, list) ->
            libBoards = list
            pushDrawerLibrary()
            if (!ok || list.none { it.id == b.id }) {
                showAlert(getString(R.string.board_create_failed), getString(R.string.board_create_failed_msg))
                return@submit
            }
            Log.i(TAG, "新建画板 ${b.id.take(8)}")
            openDoc(TabSet.boardKey(b.id))
        })
    }

    /** 抽屉里画板那一行的「更多」：改名 / 删除 */
    private fun showBoardMenu(id: String) {
        val b = libBoards.firstOrNull { it.id == id } ?: return
        var dlg: AlertDialog? = null
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_text, getString(R.string.board_rename)) {
                dlg?.dismiss()
                val edit = PadPanels.inputBox(this, getString(R.string.board_name_hint)).apply {
                    setText(b.title)
                    setSelection(text.length)
                }
                Sheet(this).title(getString(R.string.board_rename_title))
                    .content(edit)
                    .action(getString(R.string.common_cancel))
                    .action(getString(R.string.common_save), primary = true) {
                        writeBoard("画板改名") { s ->
                            val t = edit.text.toString().trim()
                            if (t != b.title) s.upsertBoard(b.copy(title = t, updatedAt = Iso.now()))
                        }
                    }
                    .show()
            },
        )
        col.addView(
            PadPanels.iconRow(this, R.drawable.ic_delete, getString(R.string.board_delete), Ui.col(this, R.color.danger)) {
                dlg?.dismiss()
                Sheet(this)
                    .title(getString(R.string.board_delete_confirm, board.displayName(b)))
                    .subtitle(getString(R.string.board_delete_msg))
                    .action(getString(R.string.common_cancel))
                    .action(getString(R.string.common_delete), primary = true) { deleteBoard(b.id) }
                    .show()
            },
        )
        dlg = Sheet(this).title(board.displayName(b)).content(col).action(getString(R.string.common_cancel)).show()
    }

    /** 画板的写（改名）：写库 → 重读列表 → 开着的那篇跟着库走 */
    private fun writeBoard(what: String, body: (LibraryStore) -> Unit) {
        val q = queue ?: return
        q.submit(what, { s -> runCatching { body(s) }.onFailure { Log.e(TAG, "$what 写库失败", it) } }, {
            refreshBoards {
                applyExternalBoards()
            }
        })
    }

    /**
     * 删一篇画板：删 board_note 行，board_item 随外键 CASCADE 一起走。开着它的标签页一并关掉
     * （先关标签再删库：关标签会收起画布，免得删到一半还在往这篇上落笔）。
     */
    private fun deleteBoard(id: String) {
        val key = TabSet.boardKey(id)
        val i = tabs.indexOfFirst { it.docId == key }
        val ws = workspace ?: return
        val b = libBoards.firstOrNull { it.id == id } ?: return
        val name = board.displayName(b)
        // 关掉的若是最后一个标签，界面会退出；删库照样排进队列（队列在 onDestroy 里才关，排在它后面）
        if (i >= 0) closeTab(i)
        // 先归档进回收站、成了才删（红线 11）；归档失败 = 什么都不删
        writeBoard("删除画板 ${id.take(8)}") { s ->
            runCatching { Trash.deleteBoard(s, ws, b, name) }.onFailure {
                Log.e(TAG, "画板归档失败，没删", it)
                runOnUiThread { Toast.makeText(this, getString(R.string.trash_failed), Toast.LENGTH_LONG).show() }
            }
        }
    }

    /**
     * 开着服务器工作区时拉到了别的设备的改动，已经在库队列上写进库（`ServerSync.pullWhileOpen`，主线程回调）：
     * 书库 / 画板 / 习题 / 笔记列表刷新；开着的文档把笔迹、注解、图片笔记重读一遍（库队列先进先出，
     * 读到的一定是应用之后的状态，也包括用户自己刚写的）。不动阅读位置。
     */
    private fun onRemoteRows(rows: List<com.xvan.unireader.local.server.SyncWire.PulledRow>) {
        if (queue == null || workspace == null) return
        val tables = rows.map { it.table }.toSet()
        if (tables.any { it in setOf("document", "variant", "location", "meta") }) refreshDrawerLibrary()
        // 引用的笔记目录列表变了：重扫笔记（服务器镜像那几组跟着变，`../docs/MARKDOWN-NOTES-PLAN.md §26`）
        if (rows.any { it.table == "meta" && it.rowId == com.xvan.unireader.local.mirror.MirrorDiff.NOTE_SOURCES_KEY }) md.refresh { pushDrawerLibrary() }
        if (tables.any { it.startsWith("board_") }) {
            refreshBoards()
            // 眼前这篇整篇重读；背景里留着的那几份记下，切回来再读
            for (bc in boardPool) if (curTab()?.boardCtl === bc) bc.reloadFromRemote() else bc.markStale()
        }
        if (tables.any { it.startsWith("exercise") }) exercise.reloadFromRemote()   // 开着的练习页就地刷新
        // 网页：列表重读、开着的那份跟上（清单变了重载 / 文件下完收提示）；页面存的数据变了 → 页面收到 unireader:change
        if ("web_doc" in tables) refreshWebPages { if (curTab()?.isWeb == true) webPage.refreshFromRemote() }
        if ("web_kv" in tables) webPage.dataChangedRemotely()
        if (tables.any { it == "note" || it == "ink_layer" }) {
            for (t in tabs) t.canvas?.let { c -> c.reloadStrokes(); c.reloadNotes(); c.reloadImageNotes() }
        }
        if ("note" in tables) tocReview.reloadAll(tabs.filter { it.pdf != null }.map { it.docId })
    }

    /** 回收站面板（⋯ 里）：恢复 / 彻底删除走这条队列；恢复完把书库、画板、开着的标签刷一遍 */
    private fun showTrash() {
        val ws = workspace ?: return
        val q = queue ?: return
        TrashSheet(this, ws, { what, work, then -> q.submit(what, { st -> runCatching { work(st) }.getOrNull() }, then) }) {
            refreshDrawerLibrary()
            refreshBoards()
            for (t in tabs) t.canvas?.let { c -> c.reloadStrokes(); c.reloadNotes(); c.reloadImageNotes() }
            tocReview.reloadAll(tabs.filter { it.pdf != null }.map { it.docId })
        }.show()
    }

    /**
     * 画板标签激活：工具容器就位 → 去库里读这一篇（书库页那条连接可能刚建 / 刚改过，别信手上的列表）→ 铺开。
     * 读不到（别处删了）按「打不开」摘掉这个标签。
     */
    private fun activateBoard(t: Tab) {
        ensureBoardTools()
        // 留着的那份还开着这一篇：直接显示，不读库（缺的块按需补画，背景期间别处改过的那份自己补读）
        val kept = t.boardCtl
        if (kept != null && kept.board?.id == t.boardId && kept.resume()) {
            Log.i(TAG, "切回画板《${t.title}》：留着的那份直接显示")
            hideOpening()
            refreshHud()
            return
        }
        val ctl = takeBoardCtl(t)
        showOpening("正在打开《${t.title}》…")
        val q = queue ?: return
        val id = t.boardId
        // 页与画板行一起读（分页画板首屏就按页宽适配，不先闪一下无限画布）
        q.submit("读画板行 ${id.take(8)}", { s -> s.board(id) to s.boardPages(id) }, { (b, pages) ->
            if (curTab() !== t || t.boardCtl !== ctl) return@submit   // 排队期间切走了 / 那份让给了别的画板
            if (b == null) {
                failToOpen(t, getString(R.string.board_open_failed))
                return@submit
            }
            val name = ctl.displayName(b)
            if (t.title != name) { t.title = name; refreshTabsBar() }
            title = name
            ctl.open(b, pages)
            hideOpening()
            refreshHud()
            if (libBoards.none { it.id == b.id }) refreshBoards()
        })
    }

    /**
     * 给画板标签 [t] 分一份控制器：已经有就用它；否则先找没人用的，都占着就把最久没看的那个画板标签的那份放掉
     * （它的视口在 [BoardController.close] 里落库，再切回去就是一次普通的打开）。
     */
    private fun takeBoardCtl(t: Tab): BoardController {
        t.boardCtl?.let { return it }
        val owners = tabs.filter { it.boardCtl != null }
        val free = boardPool.firstOrNull { bc -> owners.none { it.boardCtl === bc } }
        val ctl = free ?: run {
            val victim = owners.filter { it !== t }.minByOrNull { it.usedAt }!!
            Log.i(TAG, "画板保活上限 $MAX_LIVE 篇：放掉《${victim.title}》（最久没看）")
            val v = victim.boardCtl!!
            victim.boardCtl = null
            v
        }
        ctl.close()
        t.boardCtl = ctl
        return ctl
    }

    /** 画板行在别处改了名 / 删了（书库、抽屉、回到前台）：留着的每一份都跟着库走 */
    private fun applyExternalBoards() {
        for (bc in boardPool) {
            val cur = bc.board ?: continue
            bc.applyExternal(libBoards.firstOrNull { it.id == cur.id })
        }
    }

    /**
     * 习题页上的题目草稿纸（`../docs/EXERCISE-PLAN.md §29`）：[id] = 眼前这道题（null = 收起）。画布挪进习题页那一块，
     * 读这道题的画板（没有就用一份新的，第一笔落下才建库里那一行）。工具状态用 [boardTools]（同画板标签）。
     */
    private var exScratchWant: String? = null

    private fun showExerciseScratch(id: String?, title: String) {
        exScratchWant = id
        val slot = exercise.screen.scratchSlot
        val c = exScratch.canvas
        if (id == null) {
            exScratch.close()
            (c.parent as? ViewGroup)?.removeView(c)
            refreshHud()
            return
        }
        ensureBoardTools()
        exScratch.exerciseTitle = title
        if (c.parent !== slot) {
            (c.parent as? ViewGroup)?.removeView(c)
            slot.addView(c, 0, FrameLayout.LayoutParams(-1, -1))
        }
        exercise.screen.setScratchReady(true)
        val q = queue ?: return
        if (exScratch.board?.id.equals(id, ignoreCase = true)) { refreshHud(); return }
        exScratch.close()
        q.submit("读题目草稿纸 ${id.take(8)}", { s -> s.board(id.uppercase()) }, { row ->
            if (exScratchWant != id || !exercise.screen.scratchShown) return@submit   // 读的时候已经收起 / 换走了
            val now = com.xvan.unireader.local.store.Iso.now()
            val b = row ?: BoardNote(
                id = id.uppercase(), title = "", bg = "rgba(255,255,255,1.0)", pattern = "grid",
                groupName = LibraryStore.EXERCISE_SCRATCH_GROUP, createdAt = now, updatedAt = now, lastOpenedAt = null,
            )
            exScratch.open(b, emptyList())
            refreshHud()
        })
    }

    /**
     * 画板那份工具状态第一次要用时建出来：有开着的文档画布就照它抄（笔 / 橡皮 / 夜间…同 [attachTab]
     * 的 donor 口径），否则从 [ToolPrefs] 复原。画板是用来写的：抄过来如果是翻页 / 选字模式就切到笔。
     */
    private fun ensureBoardTools() {
        if (boardTools != null) return
        val c = LocalCanvasView(this).apply { visibility = View.GONE }
        canvasHost.addView(c, FrameLayout.LayoutParams(1, 1))
        val donor = tabs.firstOrNull { it.canvas != null }?.canvas
        if (donor != null) copyTools(donor, c) else ToolPrefs.load(this, c)
        if (c.mode != MODE_NOTE && c.mode != MODE_ERASE) c.setModeLocal(MODE_NOTE)
        c.onHud = { if (curTab()?.isBoard == true || exScratchOpen()) refreshHud() }
        boardTools = c
    }

    /**
     * 激活第 [i] 个标签页。已装载的就是"换个 View 显示"（滚动/缩放/笔迹都还在它自己的画布上），
     * 没装载的走 [loadTab]。
     */
    /** 这一篇的页纵横比（页高/页宽，Pdfium 报的显示尺寸）——草稿纸页面底图按它定页矩形的高 */
    private fun pageAspectOf(t: Tab): (Int) -> Float = { i ->
        val wh = t.pdf?.pageSizes?.getOrNull(i)
        if (wh != null && wh[0] > 0f) wh[1] / wh[0] else 0f
    }

    private val memAfterSwitch = Runnable { logMem("切换后 2 秒") }

    private fun activate(i: Int) {
        val t = tabs.getOrNull(i) ?: return
        val prev = curTab()
        // 手机排法：离开的那篇截一张缩略图给标签总览（PixelCopy 取的是这一帧还在屏幕上的样子）。
        // 抽屉 / 总览盖着（或刚收起）时不截——截到的是它们；这两条路在打开前已经截过当前这篇
        if (tabsBar.compact && prev != null && prev !== t && !drawer.onScreen() && !tabsBar.overviewOnScreen()) {
            captureThumb(prev) {}
        }
        if (prev != null && prev !== t) deactivate(prev)
        active = i
        t.usedAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(memAfterSwitch)
        handler.postDelayed(memAfterSwitch, 2000L)
        if (t.isBoard || t.isExercise || t.isMarkdown || t.isWeb) {
            // 画板 / 习题 / Markdown 标签：没有 PDF、没有草稿纸，草稿纸绑空（入口列不出别篇的纸）
            scratch.bind(queue, "", emptyList())
            refreshTabsBar()
            pushDrawerToc()      // 目录 / 书签清空（画板、习题都没有）
            pushDrawerLibrary()
            title = t.title
            saveTabSet()
            when {
                t.isBoard -> { drawer.setExerciseCurrent(""); activateBoard(t) }
                t.isMarkdown -> { drawer.setExerciseCurrent(""); activateMarkdown(t) }
                t.isWeb -> { drawer.setExerciseCurrent(""); activateWeb(t) }
                else -> activateExercise(t)
            }
            return
        }
        drawer.setExerciseCurrent("")
        // 草稿纸立刻绑到这一篇（哪怕还没装载完：装载中 docId 就该是它的，否则入口会列出别篇的纸；
        // 装载完 attachTab 会带着读好的纸列表再绑一次）
        scratch.bind(queue, t.docId, t.pads, t.pdf, pageAspectOf(t))
        refreshTabsBar()
        pushDrawerToc()      // 换篇 = 换目录
        pushDrawerLibrary()  // 「已打开」标记跟着标签页集合走
        title = t.title
        saveTabSet()
        val c = t.canvas
        if (c == null) {
            loadTab(t)
            return
        }
        c.visibility = View.VISIBLE
        t.pdf?.setForeground(true)
        c.refreshImages()   // 背景期间把位图丢了，这里补回来（见 PageCanvasView.refreshImages）
        hideOpening()
        applyPendingJump(t.docId, c)   // 习题「到 PDF 原页」切过来的
        refreshHud()
        trimLive()
    }

    /** 退到背景：进度先落库（随时可能被 LRU 卸掉），再把这一屏的位图与缓存额度让出来 */
    private fun deactivate(t: Tab) {
        if (t.isBoard) t.boardCtl?.let { bc ->   // 画板标签切走只藏起来（2026-11-28 起不销毁，最多留 MAX_LIVE 份）
            val n0 = android.os.Debug.getNativeHeapAllocatedSize()
            bc.park()
            Log.i("UniReader/Mem", "画板《${t.title.take(12)}》退到背景：原生 ${(n0 - android.os.Debug.getNativeHeapAllocatedSize()) / 1048576}MB 放掉，剩 ${bc.canvas.memStats()}")
        }
        if (t.isExercise) {
            exercise.screen.setScratchShown(false)   // 题目草稿纸跟着收起（下次进来先看题）
            exercise.close()           // 练到哪了在 LocalExerciseDeck 里，切回来接着练
            exercise.screen.view.visibility = View.GONE
        }
        if (t.isMarkdown) md.close()   // 先存再收（停手 0.8 秒那次还没到也立即写）
        if (t.isWeb) webPage.close()
        saveProgress(t)
        scratch.close()   // 草稿纸属于「当前这篇」：切走即关（视口不落库，重开回中，三端契约）
        selectBar.hide()  // 划字浮条同理：它指着的是刚切走那一篇的选区
        val n0 = android.os.Debug.getNativeHeapAllocatedSize()
        t.canvas?.let { c ->
            c.clearTransient()   // 环形盘/压感环/划字选区留在背景标签页上没有意义
            c.visibility = View.GONE
            c.trimToVisible()   // 只留视口那几页：切回来当场有图，不再白一下重出（2026-11-28）
        }
        t.pdf?.setForeground(false)
        if (t.pdf != null) Log.i("UniReader/Mem", "PDF《${t.title.take(12)}》退到背景：原生 ${(n0 - android.os.Debug.getNativeHeapAllocatedSize()) / 1048576}MB 放掉，剩 ${t.pdf?.memStats()}")
    }

    /**
     * 打开一篇：库队列上先只「定位 PDF」（很快），拿到文件立刻在后台开 Pdfium（读整本页尺寸表，几百页不便宜），
     * **同时**库队列接着读笔迹 / 批注 / 图层；两边都到了才 [attachTab]。
     * 2026-11-24 起并行（原先读完库才开 PDF，两段串着，301 工作区那本 309 页要多等约 0.4 秒）。
     */
    private fun loadTab(t: Tab) {
        val q = queue ?: return
        val ws = workspace ?: return
        if (t.loading) return
        t.loading = true
        showOpening("正在打开《${t.title}》…")
        q.submitFirst(   // 纯读，插队头：别排在开工作区那一串初始化后面
            "定位 PDF ${t.docId.take(8)}",
            { s ->
                val doc = s.document(t.docId)
                val opened = if (doc == null) null else Workspace.firstOpenablePdfWithHash(ws, s, t.docId)
                when {
                    doc == null -> DocData(
                        null, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                        reason = "库里没有这个文档：${t.docId}",
                    )
                    opened == null -> DocData(
                        doc, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                        reason = "《${doc.title}》没有能打开的 PDF——需要在 Mac 上把文件拷进工作区",
                        noPdf = true,
                    )
                    else -> {
                        // 内容 hash 取**真正打开的那个文件**所属的版本（同 Mac `openTarget`）：文本层的行框与对齐参数
                        // 都是「这个文件画出来的页面」上的坐标，一篇有多个版本时拿错一个就整页错位。
                        // 从前划字取的是「第一个版本」，单版本的书（绝大多数）两种取法是同一个
                        val hash = opened.second.ifEmpty { s.variants(t.docId).firstOrNull()?.contentHash.orEmpty() }
                        DocData(
                            doc, opened.first, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                            contentHash = hash,
                            // 扫描页对齐（只读 Mac 写的；老库没这张表 → null）。页数那道闸在 PdfSource 里补
                            align = s.activePageAlign(hash),
                            reason = null,
                        )
                    }
                }
            },
            { loc -> onPdfLocated(t, loc) },
        )
    }

    /** 第二跳（主线程）：PDF 定位好了 → 后台开 Pdfium 与库队列读内容同时进行 */
    private fun onPdfLocated(t: Tab, loc: DocData) {
        val ws = workspace
        val q = queue
        if (loc.noPdf && onServer && loc.doc != null && ws != null) {
            // 服务器工作区里还没下载的书（大 PDF 用到才下，方案 §4.1）：问一句，下完重新装这一篇
            // 转到后台下的也一样：下完时还停在这个标签上就装上，切走了就等下次点它再装
            ServerUi.offerPdfDownload(this, ws, loc.doc.id, loc.doc.title) { ok, _ ->
                t.loading = false
                if (!ok) failToOpen(t, loc.reason ?: "打不开这个文档")
                else if (workspace == ws && t in tabs && curTab() === t) loadTab(t)
            }
            return
        }
        if (loc.reason != null || loc.doc == null || loc.file == null || q == null) {
            t.loading = false
            failToOpen(t, loc.reason ?: "打不开这个文档")
            return
        }
        if (t.title != loc.doc.title) {
            t.title = loc.doc.title
            refreshTabsBar()
        }
        val file = loc.file
        // 两路汇合：都到了才装；任一路失败 = 打不开（另一路的产物收掉）
        var data: DocData? = null
        var src: PdfSource? = null
        var failed = false
        fun fail(msg: String) {
            if (failed) return
            failed = true
            t.loading = false
            src?.let { s -> Bg.submit("关闭 PDF ${t.docId.take(8)}") { s.close() } }
            src = null
            failToOpen(t, msg)
        }
        fun join() {
            val d = data ?: return
            val p = src ?: return
            attachTab(t, d, p)
        }
        runInBackground(
            what = "开 PDF ${file.name}",
            work = {
                PdfSource(applicationContext, file, contentHash = loc.contentHash, align = loc.align).also {
                    it.logPageSizes()   // §9.1 的比对凭据：与 tools/dump-page-sizes.swift 的输出逐行 diff
                }
            },
            ok = { p ->
                if (failed) Bg.submit("丢弃 PDF ${t.docId.take(8)}") { p.close() }
                else { src = p; join() }
            },
            fail = { fail(it.message ?: it.javaClass.simpleName) },
            discard = { p ->
                t.loading = false
                Bg.submit("丢弃 PDF ${t.docId.take(8)}") { p.close() }
            },
        )
        // 两处写（补默认图层、记最近打开）照常排队尾；读内容是纯读，插队头
        q.submit("记打开 ${t.docId.take(8)}") { s ->
            // 老文档可能没有图层行，补一条默认层（同 Mac 的行为）
            s.ensureDefaultLayer(t.docId)
            s.updateLastOpened(t.docId)
        }
        q.submitFirst(
            "读文档 ${t.docId.take(8)}",
            { s ->
                runCatching {
                    val c0 = SystemClock.uptimeMillis()
                    // 一层都没有：先按默认层显示（库里那一行由上面「记打开」补，排在后面）
                    val layers = s.inkLayers(t.docId).ifEmpty {
                        listOf(
                            LibInkLayer(
                                id = LibInkLayer.DEFAULT_ID, documentId = t.docId, name = "Layer 1",
                                colorKey = com.xvan.unireader.local.store.Palette.rotatingKey(0), sortOrder = 0,
                                visible = true, createdAt = "",
                            ),
                        )
                    }
                    val c1 = SystemClock.uptimeMillis()
                    val strokes = s.strokes(t.docId)
                    val c2 = SystemClock.uptimeMillis()
                    val notes = s.textNotes(t.docId)
                    val fills = s.textFills(t.docId)
                    val c3 = SystemClock.uptimeMillis()
                    val pads = s.scratchPads(t.docId)   // v7 老库没有这张表 → 空列表，不炸（handoff §2.3①）
                    val rgb = s.noteTypeColors()
                    val icons = s.noteTypeIcons()
                    val c4 = SystemClock.uptimeMillis()
                    Log.i(TAG, "读文档 ${t.docId.take(8)} 分段：图层 ${c1 - c0}ms · 笔迹 ${strokes.size} 条 ${c2 - c1}ms · " +
                        "注解 / 铺色 ${c3 - c2}ms · 草稿纸 / 笔记类型 ${c4 - c3}ms")
                    DocData(
                        loc.doc, file, layers, strokes, notes, fills, pads,
                        contentHash = loc.contentHash,
                        align = loc.align,
                        typeRgb = rgb,
                        typeIcons = icons,
                        reason = null,
                    )
                }
            },
            { r ->
                r.fold(
                    onSuccess = { d -> if (!failed) { data = d; join() } },
                    onFailure = { e ->
                        Log.e(TAG, "读文档 ${t.docId.take(8)} 失败", e)
                        fail(e.message ?: e.javaClass.simpleName)
                    },
                )
            },
        )
    }

    /** 主线程：把两跳读好的东西一次性装成一块画布。这里一行 I/O 都不做。 */
    private fun attachTab(t: Tab, d: DocData, src: PdfSource) {
        t.loading = false
        val q = queue
        // 装载途中用户可能切走了、关掉了这个标签页、甚至换了工作区：句柄在这儿收，别让它挂着
        if (q == null || curTab() !== t || t !in tabs) {
            Log.i(TAG, "《${t.title}》装载完成时已不是当前标签页，丢弃")
            Bg.submit("关闭 PDF ${t.docId.take(8)}") { src.close() }
            return
        }
        val doc = d.doc ?: return
        val c = newCanvas(t)
        t.canvas = c
        t.pdf = src
        t.contentHash = d.contentHash
        if (ScanEnhancePrefs.isOn(this, d.contentHash)) src.setEnhance(com.xvan.unireader.shared.ScanEnhance.Params())
        pushDrawerToc()   // 装载完才有 PdfSource，目录到这一步才拿得到（activate 那次是空的）
        tocReview.load(t.docId)   // 自建目录 + 回顾点（到了再重推目录、给画布标记）
        t.layers = d.layers
        t.pads = d.pads
        canvasHost.addView(c, FrameLayout.LayoutParams(-1, -1))

        // 工具（笔/橡皮/夜间/模式…）是**设备级**的，不跟文档走：已经有别的标签页开着就照它来，
        // 不然每开一篇都跳回默认笔、夜间模式还会闪一下白。没有别的标签页才从 ToolPrefs 复原。
        // 只开过画板标签时，画板那份工具状态也算 donor（它同样是这台设备上的工具）
        val donor = tabs.firstOrNull { it !== t && it.canvas != null }?.canvas ?: boardTools
        if (donor != null) {
            copyTools(donor, c)
        } else {
            ToolPrefs.load(this, c)
            c.setMode(MODE_PAGE)   // 新开一篇先是翻页模式，别一上手就往书上写字
        }

        // 进度复原：等**几何首次就绪**之后再做（否则 offY 还是 width=0 时算的，滚过去等于滚到页顶），
        // 且顺序必须是先缩放再滚——反了 offY 是旧内容宽下的值，落点会偏。
        // **这个钩子必须挂在 setPages 之前**：此刻视口早就布局好了（打开是异步的），页表一到
        // 就地回调，挂晚一步就永远等不到第二次机会。
        t.curPage = doc.readPage
        t.curFrac = doc.readFrac.toFloat()
        c.onFirstGeometry = {
            if (doc.readZoom > 0) c.applyZoom(doc.readZoom.toFloat())
            c.applyHFrac(doc.readHFrac.toFloat())
            val ok = c.scrollToPageFrac(doc.readPage, doc.readFrac.toFloat())
            Log.i(TAG, "复原滚动 → 第 ${doc.readPage + 1} 页 ${"%.3f".format(doc.readFrac)} ok=$ok")
            applyPendingJump(t.docId, c)   // 从习题「到 PDF 原页」打开的：复原之后再跳到题目那一处
            refreshHud()
        }
        // 画板模式（逐文档，库里的 canvas_mode）：**必须赶在几何首次就绪之前**定好页边宽度，
        // 否则 onFirstGeometry 里的 applyHFrac 用的还是没有页边的内容宽，上次的横向位置会落偏。
        // 模式1 本机就是页边宽度的真源，按这篇已读出来的笔迹算（同 `refreshCanvasMargin`）。
        c.presetCanvas(
            doc.canvasMode,
            if (doc.canvasMode) CanvasMargin.marginFor(CanvasMargin.overflow(d.strokes)) else 0f,
        )
        c.imageSource = src
        c.setPages(src.pageCount, src.pageSizes.map { it[0] to it[1] }, reset = true)
        c.store = q
        c.documentId = t.docId
        c.activeLayerId = d.layers.firstOrNull()?.id ?: LibInkLayer.DEFAULT_ID
        c.applyStrokes(d.strokes, hiddenLayerIds(t))
        // 图钉的底色/图标按笔记类型走（同 Mac）；SF Symbol 名 → 本端 ic_* 的映射见 NoteTypeIcons
        c.setNoteTypes(d.typeRgb, NoteTypeIcons.resolve(this, d.typeIcons))
        c.applyNotes(d.notes, d.fills)
        c.workspace = workspace
        c.reloadImageNotes()
        // 划字用的文本层（`ocr_page`，Mac 跑的 OCR 同步过来的）——整本一次读好，划字时零 I/O
        c.loadTextLayer(d.contentHash)
        scratch.bind(queue, t.docId, t.pads, src, pageAspectOf(t))   // 装载完成：纸列表到位，图钉上页
        hideOpening()
        refreshHud()
        trimLive()
        Log.i(
            TAG,
            "打开《${doc.title}》${src.pageCount} 页 笔迹 ${d.strokes.size} 条 " +
                "注解 ${d.notes.size} 条 铺色 ${d.fills.size} 片，" +
                "复原到 第 ${doc.readPage + 1} 页 ${"%.3f".format(doc.readFrac)} " +
                "zoom=${doc.readZoom} hfrac=${doc.readHFrac}（标签页 ${tabs.indexOf(t) + 1}/${tabs.size}）",
        )
    }

    private fun newCanvas(tab: Tab): LocalCanvasView = LocalCanvasView(this).apply {
        setBarHeight(chromeHeight().toFloat())
        onProgress = { page, frac ->
            tab.curPage = page
            tab.curFrac = frac
            tab.dirty = true
        }
        // 背景标签页也可能回调（落库后回推）：不是当前这篇就别去刷顶栏，那会显示别人的页码
        onHud = { if (curTab() === tab) refreshHud() }
        // 文字笔记：编辑器面板与模式2 是同一份（shared/PadPanels），只是保存去处不同——
        // 那边编帧发给 Mac，这边直接落 note 表（kind=0）
        onNoteEditor = { id, page, nx, ny, text, isNew, display ->
            editNote(tab, id, page, nx, ny, text, isNew, display)
        }
        // 手指点页面上的书签缎带 → 改名/删除（写本机库，写完读回来再喂画布与抽屉）
        onBookmarkTap = { b ->
            PadPanels.showBookmarkMenu(
                this@ReaderActivity, b.title, b.page,
                onRename = { t -> writeBookmark("书签改名") { s -> s.renameBookmark(b.id, t) } },
                onDelete = { writeBookmark("删书签") { s -> s.deleteNote(b.id) } },
            )
        }
        // 回顾点（页左缘淡紫圆点）：手指点 → 看完后推 / 编辑 / 删除
        onReviewTap = { m -> tocReview.onMarkTap(m.id) }
        // 草稿纸图钉：手指单击打开对应那张纸（笔点不算——笔是用来写字的，见 PageCanvasView.onFingerTap）
        onPinTap = { padId -> scratch.openById(padId) }
        // 框选选中集有无变化 → 顶栏那两颗剪切/复制跟着灰掉或亮起（背景标签页不刷，同 onHud）
        onLassoSelChanged = { if (curTab() === tab) refreshHud() }
        // 划字：选区一变就更新那条「四色高亮 / 批注 / 复制」的浮条（背景标签页不刷，同 onHud）
        onTextSelectionChanged = { sel -> if (curTab() === tab) selectBar.show(sel) }
        // 划字「批注」：保存了才真落库（同 Mac 两段式）。选区批注允许空正文（= 纯标记，同 Mac `commitNote`）
        onSelectionNote = { pending ->
            withNoteTypes { types ->
                NoteSheets.showEditor(
                    this@ReaderActivity,
                    NoteSheets.EditorCfg(
                        isNew = true, text = "", quote = pending.quote, hasRects = true, display = NOTE_TAP,
                        typeId = null, color = null, style = HL_FILL, types = types,
                        onSave = { s, d, marks -> tab.canvas?.saveSelectionNote(pending, s, d, marks) },
                        onDelete = null,
                        onManageTypes = { done -> manageNoteTypes(done) },
                    ),
                )
            }
        }
        // 手指点中高亮：换色 / 换画法 / 转批注 / 删除（同 Mac 高亮气泡）
        onHighlightTap = { f -> showHighlightPanel(tab, f) }
        // 图片笔记：点缩略图看大图、点图钉（非点击展开的两种）进编辑器
        onImageNoteView = { n -> viewImageNote(tab, n) }
        onImageNoteEdit = { n -> editImageNote(tab, n) }
        // 图钉拖动松手：只挪锚点（页不变），落库由 ScratchController 走 StoreQueue
        onPinMove = { padId, nx, ny -> scratch.movePadAnchor(padId, nx, ny) }
        // 环形盘新扇区：盘心即锚点（等价「在当前位置新建」，只是位置用长按那一处）
        onRadialScratchAdd = { page, nx, ny -> scratch.createAt(page, nx, ny) }
        onRadialTextNote = { page, nx, ny ->
            editNote(tab, java.util.UUID.randomUUID().toString().uppercase(), page, nx, ny, "", true, NOTE_TAP)
        }
    }

    /**
     * 把工具状态从一块画布抄到另一块（新开标签页时）。
     *
     * 基类的开关只给了 `toggleX()`（两模式都是按键切的），所以这里按目标值补差——同
     * [ToolPrefs.load] 里对 night 的做法。**不走"存一遍再读一遍"**：那要多一次 SharedPreferences
     * 往返，而且 ToolPrefs 只管笔/橡皮/夜间/锁缩放/双指滚动，模式与尺子/文字/页图会丢。
     */
    private fun copyTools(from: LocalCanvasView, to: LocalCanvasView) {
        to.setPens(from.penList(), from.penIndex)
        to.setEraserLocal(from.eraserSize, from.eraserMode, from.eraserRing)
        if (to.night != from.night) to.toggleNight()
        if (to.showPage != from.showPage) to.toggleShowPage()
        if (to.zoomLocked != from.zoomLocked) to.toggleZoomLock()
        if (to.twoFingerScroll != from.twoFingerScroll) to.toggleTwoFingerScroll()
        if (to.hLocked != from.hLocked) to.toggleHLock()
        if (to.writingLocked != from.writingLocked) to.toggleWritingLock()
        if (to.relativeInkWidth != from.relativeInkWidth) to.toggleRelativeInkWidth()
        if (to.rulerOn != from.rulerOn) to.toggleRuler()
        if (to.noteMode != from.noteMode) to.toggleNoteMode()
        to.setMode(from.mode)
    }

    /**
     * 打不开就把原因摆出来，并把这个标签页摘掉——留一个点开就报错的标签页在栏上没有意义。
     * 全关光了（本来就只开着这一篇）才退出界面，回书库。
     */
    private fun failToOpen(t: Tab, reason: String) {
        Log.e(TAG, "打不开《${t.title}》：$reason")
        val i = tabs.indexOf(t)
        if (i >= 0) {
            dropTab(i)
            if (tabs.isEmpty()) {
                openingLabel.text = "打不开这个文档"
                Sheet(this)
                    .title("打不开这个文档")
                    .subtitle(reason)
                    .cancelable(false)
                    .action("返回", primary = true)
                    .show()
                    .setOnDismissListener { finish() }
                return
            }
            val next = if (i == active) i.coerceAtMost(tabs.size - 1) else if (i < active) active - 1 else active
            active = -1
            activate(next)
        }
        showAlert("打不开这个文档", reason)
    }

    /** 从列表里摘掉一个标签页并释放资源。**不管接下来激活谁**，也不 finish——那是调用方的事 */
    private fun dropTab(i: Int): Tab? {
        val t = tabs.getOrNull(i) ?: return null
        saveProgress(t)
        if (i == active) scratch.close()   // 正开着的草稿纸属于这篇，随它一起收
        t.boardCtl?.close()   // 背景里留着的那份也一起放掉
        t.boardCtl = null
        if (i == active && t.isExercise) {
            exercise.close()
            exercise.screen.view.visibility = View.GONE
        }
        if (i == active && t.isMarkdown) md.close()
        if (i == active && t.isWeb) webPage.close()
        unload(t)
        tabs.removeAt(i)
        return t
    }

    private fun closeTab(i: Int) {
        val t = tabs.getOrNull(i) ?: return
        Log.i(TAG, "关标签页《${t.title}》（${i + 1}/${tabs.size}）")
        val wasActive = i == active
        dropTab(i)
        if (tabs.isEmpty()) {
            // 关掉最后一个：留在工作区里、摆出书库（2026-11-20 起没有书库页可退了；返回键才回启动页）
            saveTabSet()
            active = -1
            // 页面已在 dropTab 里收掉（画布卸载、画板 / 习题 / 笔记 / 网页 close）；草稿纸与目录跟着清空
            scratch.bind(queue, "", emptyList())
            pushDrawerToc()
            title = workspaceName
            showNoTabs()
            pushDrawerLibrary()
            return
        }
        val next = when {
            wasActive -> i.coerceAtMost(tabs.size - 1)
            i < active -> active - 1
            else -> active
        }
        active = -1   // 强制走一遍 activate：下标变了，栏和标题都要重画
        activate(next)
    }

    /** 卸载（不从 [tabs] 里摘）：画布、Pdfium 句柄都还回去，标签页本身还在栏上 */
    private fun unload(t: Tab) {
        t.canvas?.let { c ->
            c.store = null
            c.imageSource = null
            canvasHost.removeView(c)
        }
        t.canvas = null
        t.layers = emptyList()
        val p = t.pdf
        t.pdf = null
        // 关 Pdfium 会等渲染线程停下来，不该在主线程做（同 §9.5 的口径）
        if (p != null) Bg.submit("关闭 PDF ${t.docId.take(8)}") { p.close() }
    }

    /** 装载着的超过 [MAX_LIVE] 就把最久没看的那篇卸掉（当前这篇永远留着） */
    private fun trimLive() {
        while (true) {
            val live = tabs.filter { it.canvas != null }
            if (live.size <= MAX_LIVE) return
            val victim = live.filter { it !== curTab() }.minByOrNull { it.usedAt } ?: return
            Log.i(TAG, "保活上限 $MAX_LIVE 篇：卸载《${victim.title}》（最久没看）")
            saveProgress(victim)
            unload(victim)
        }
    }

    /**
     * 「+」/ 工具栏「打开另一篇」：在本工作区里再开一篇。顶上是快速打开的搜索框（[QuickOpenSheet]，同 Mac ⌘P），
     * 没输入时先列最近打开的几篇，下面是整份列表（书库那一份，`allDocuments` 的顺序与 Mac 一致）。
     * 已经开着的标出来、点它就是切过去——用户记不住哪几篇开着，让他点了才发现"原来已经开了"比直接切过去更烦。
     */
    private fun showDocPicker() {
        val q = queue ?: return
        q.submit("读书库列表", { s -> PickerData(s.allDocuments(), s.boards(), s.webDocs(), s.allMdDocs().associate { it.relPath to it.lastOpenedAt }) }, { d ->
            libBoards = d.boards
            libWebs = d.webs
            renderDocPicker(d)
        })
    }

    private class PickerData(
        val docs: List<LibDocument>,
        val boards: List<BoardNote>,
        val webs: List<com.xvan.unireader.local.store.LibWebDoc>,
        /** 笔记的上次打开（源内相对路径 → ISO 时间） */
        val mdOpened: Map<String, String>,
    )

    /** 快速打开能搜到的全部：PDF、笔记、画板、网页、习题各组（同 Mac `QuickOpenItem.all`）。 */
    private fun quickOpenEntries(d: PickerData): List<QuickOpenSheet.Entry> {
        val open = tabs.map { it.docId }.toSet()
        val out = ArrayList<QuickOpenSheet.Entry>()
        for (doc in d.docs) {
            out += QuickOpenSheet.Entry(
                QuickOpenMatch.Kind.PDF, doc.title, listOf("PDF", doc.group).filter { it.isNotEmpty() }.joinToString(" · "),
                R.drawable.ic_doc, doc.id in open, doc.lastOpenedAt, context = doc.group,
            ) { openDoc(doc.id) }
        }
        for (n in md.nodes(tabs.filter { it.isMarkdown }.map { TabSet.mdRelOf(it.docId) }.toSet())) {
            if (n.isFolder) continue
            val mirror = md.mirrors.firstOrNull { n.path.startsWith(it.prefix) }
            val folder = (mirror?.let { n.path.removePrefix(it.prefix) } ?: n.path).substringBeforeLast('/', "")
            val place = listOfNotNull(mirror?.name, folder.ifEmpty { null }).joinToString(" / ")
            out += QuickOpenSheet.Entry(
                QuickOpenMatch.Kind.MARKDOWN, n.title,
                listOf(getString(R.string.qo_md_detail), place).filter { it.isNotEmpty() }.joinToString(" · "),
                R.drawable.ic_note, n.open, d.mdOpened[n.path], context = folder,
            ) { openDoc(TabSet.mdKey(n.path)) }
        }
        for (b in d.boards) {
            out += QuickOpenSheet.Entry(
                QuickOpenMatch.Kind.BOARD, board.displayName(b), getString(R.string.qo_board_detail),
                R.drawable.ic_scratch, TabSet.boardKey(b.id) in open, b.lastOpenedAt,
            ) { openDoc(TabSet.boardKey(b.id)) }
        }
        for (w in d.webs) {
            out += QuickOpenSheet.Entry(
                QuickOpenMatch.Kind.WEB, w.title.ifEmpty { getString(R.string.web_page) },
                listOf(getString(R.string.web_page), w.groupName).filter { it.isNotEmpty() }.joinToString(" · "),
                R.drawable.ic_globe, TabSet.webKey(w.id) in open, w.lastOpenedAt, context = w.groupName,
            ) { openDoc(TabSet.webKey(w.id)) }
        }
        val openEx = tabs.filter { it.isExercise }.map { TabSet.exerciseKeyOf(it.docId) }.toSet()
        for (g in exercise.quickOpenGroups()) {
            out += QuickOpenSheet.Entry(
                QuickOpenMatch.Kind.EXERCISE_GROUP, g.title, getString(R.string.qo_ex_detail, g.count),
                R.drawable.ic_exercise, g.key in openEx, null, context = g.context, matchName = g.matchName,
            ) { openExercises(g.key, newTab = false) }
        }
        return out
    }

    private fun renderDocPicker(d: PickerData) {
        val docs = d.docs
        libTitles = docs.associate { it.id to it.title }
        QuickOpenSheet(this).show(getString(R.string.qo_title), quickOpenEntries(d)) { list, dismiss ->
            fillDocPickerBrowse(list, docs, dismiss)
        }
    }

    /** 快速打开没输入时下面那份整列表：文档、画板、网页、笔记（按目录折叠），各组末尾是新建 / 导入。 */
    private fun fillDocPickerBrowse(list: LinearLayout, docs: List<LibDocument>, dismiss: () -> Unit) {
        if (docs.isEmpty()) {
            list.addView(Ui.body(this, "这个工作区还没有文档——用下面的「添加 PDF…」加进来。").apply { setPadding(0, 0, 0, dp(8)) })
        }
        for (d in docs) {
            val opened = tabs.any { it.docId == d.id }
            val ratio = if (d.pageCount > 0) ((d.readPage + d.readFrac) / d.pageCount).toFloat() else 0f
            val started = d.readPage > 0 || d.readFrac > 0
            list.addView(
                Ui.row(this) {
                    dismiss()
                    openDoc(d.id)
                }.apply {
                    addView(
                        Ui.title(this@ReaderActivity, d.title, 15f).apply {
                            if (opened) setTextColor(Ui.accent(this@ReaderActivity))
                        },
                    )
                    addView(
                        Ui.body(
                            this@ReaderActivity,
                            buildString {
                                append("${d.pageCount} 页")
                                if (started) append("　读到第 ${d.readPage + 1} 页（${(ratio * 100).toInt()}%）")
                                if (opened) append("　已在标签页里")
                            },
                        ).apply { textSize = 12f },
                    )
                },
            )
        }
        // 画板笔记一组：与文档平级，在标签页里打开（`../docs/BOARD-NOTE-PLAN.md §5`）
        list.addView(Ui.groupTitle(this, getString(R.string.board_group)))
        for (b in libBoards) {
            val opened = tabs.any { it.docId == TabSet.boardKey(b.id) }
            list.addView(
                Ui.row(this) {
                    dismiss()
                    openDoc(TabSet.boardKey(b.id))
                }.apply {
                    addView(
                        Ui.title(this@ReaderActivity, board.displayName(b), 15f).apply {
                            if (opened) setTextColor(Ui.accent(this@ReaderActivity))
                        },
                    )
                },
            )
        }
        list.addView(
            PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.board_new)) {
                dismiss()
                createBoard()
            },
        )
        // 网页一组（用户 2026-11-20：「+」里没有网页）：同画板，点开 = 在标签页里打开，末尾「导入网页文件夹…」（同抽屉）
        list.addView(Ui.groupTitle(this, getString(R.string.web_group)))
        for (w in libWebs) {
            val opened = tabs.any { it.docId == TabSet.webKey(w.id) }
            list.addView(
                Ui.row(this) {
                    dismiss()
                    openDoc(TabSet.webKey(w.id))
                }.apply {
                    addView(
                        Ui.title(this@ReaderActivity, w.title, 15f).apply {
                            if (opened) setTextColor(Ui.accent(this@ReaderActivity))
                        },
                    )
                },
            )
        }
        list.addView(
            PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.web_import)) {
                dismiss()
                importWebFolder()
            },
        )
        // Markdown 笔记一组（用户 2026-11-20）：按目录折叠，展开了哪几个与抽屉 / 书库共用一份（`MdFolderState`）
        if (queue != null) {
            list.addView(Ui.groupTitle(this, getString(R.string.md_group)))
            val notesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            list.addView(notesBox)
            fillPickerNotes(notesBox) { dismiss() }
            list.addView(
                PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.md_new)) {
                    dismiss()
                    newMdNote()
                },
            )
        }
        // 添加 PDF（原先只在书库页右上角，2026-11-20 书库页去掉）
        if (queue != null) {
            list.addView(Ui.divider(this))
            list.addView(
                PadPanels.iconRow(this, R.drawable.ic_plus, getString(R.string.lib_add_pdf)) {
                    dismiss()
                    wsActions.addPdf()
                },
            )
        }
    }

    /**
     * 「+」里的笔记树：目录点一下展开 / 收起（只重画这一块），笔记点开 = 在标签页里打开。
     * 展开状态就是抽屉那份（[ReaderDrawer.noteExpanded]），改了经 `onNoteFoldChanged` 存回去。
     */
    private fun fillPickerNotes(box: LinearLayout, dismiss: () -> Unit) {
        box.removeAllViews()
        val openNotes = tabs.filter { it.isMarkdown }.map { TabSet.mdRelOf(it.docId) }.toSet()
        val nodes = md.nodes(openNotes)
        if (nodes.isEmpty()) {
            box.addView(Ui.body(this, getString(R.string.md_none)).apply { setPadding(dp(14), 0, 0, dp(6)) })
            return
        }
        val expanded = drawer.noteExpanded
        var hideBelow = Int.MAX_VALUE   // 收起的目录：比它深的行都跳过
        for (n in nodes) {
            if (n.depth > hideBelow) continue
            hideBelow = Int.MAX_VALUE
            val collapsed = n.isFolder && n.path !in expanded
            if (collapsed) hideBelow = n.depth
            val row = if (n.isFolder) {
                PadPanels.iconRow(
                    this, if (collapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, n.title, Ui.onVariant(this),
                ) {
                    if (!expanded.remove(n.path)) expanded.add(n.path)
                    drawer.onNoteFoldChanged(expanded.toSet())
                    fillPickerNotes(box, dismiss)
                }
            } else {
                PadPanels.iconRow(this, R.drawable.ic_note, n.title, if (n.open) Ui.accent(this) else Ui.onSurface(this)) {
                    dismiss()
                    openDoc(TabSet.mdKey(n.path))
                }
            }
            row.setPadding(row.paddingLeft + dp(16) * n.depth, row.paddingTop, row.paddingRight, row.paddingBottom)
            box.addView(row)
        }
    }

    // ---------- HUD ----------

    private fun showOpening(msg: String) {
        openingLabel.text = msg
        openingLabel.visibility = View.VISIBLE
    }

    private fun hideOpening() {
        openingLabel.visibility = View.GONE
    }

    /**
     * 每帧都会调（滚动/缩放都触发），文本一律走 `setTextIfChanged`——见 shared/Widgets.kt。
     * 图标那几个是幂等的 setter，同值重设不触发 layout，不必额外挡。
     */
    private fun refreshHud() {
        refreshHudInner()
        bar.tools.refresh()   // 哪些工具此刻能用（画板 / 草稿纸开没开、是不是 PDF 标签）变了就重排
    }

    private fun refreshHudInner() {
        val canvas = cur()
        bar.setActive("scratch", scratch.isOpen)
        bar.setActive("agent", agent.isOpen)
        PalmSettings.setActive(bar)
        // 只对 PDF 页面有意义的键：画板标签里收起来（翻页 / 草稿纸 / 锁缩放 / 画板模式）；
        // 撤销重做画板也有（BoardController 自己一条栈），只有习题 / Markdown 标签收起来
        val isBoard = curTab()?.isBoard == true
        val isEx = curTab()?.isExercise == true || curTab()?.isMarkdown == true || curTab()?.isWeb == true
        for (k in arrayOf("prev", "next", "scratch", "lock", "canvas")) bar.setVisible(k, !isBoard && !isEx)
        bar.setEnabled("jumpBack", curTab()?.jumps?.canGoBack == true)
        bar.setEnabled("jumpForward", curTab()?.jumps?.canGoForward == true)
        val exPaper = exScratchOpen()
        for (k in arrayOf("undo", "redo")) bar.setVisible(k, !isEx || exPaper)   // 画板也能撤销（2026-10-29）
        if (isBoard) {
            refreshBoardHud(board)
            return
        }
        if (exPaper) {   // 习题页上开着草稿纸：同画板（笔 / 尺子 / 剪贴板对着这张纸）
            refreshBoardHud(exScratch)
            return
        }
        if (isEx) {
            // 习题标签：没有页、没有笔——页码处一道横线，笔 / 剪贴板都收起来
            bar.setPageLabel("—", "")
            bar.setVisible("pen", false)
            for (k in arrayOf("clipCut", "clipCopy", "clipPaste")) bar.setVisible(k, false)
            return
        }
        if (canvas == null) {
            // 没有当前画布（还在装载 / 刚关掉最后一篇）：笔键收起来
            bar.setPageLabel("—/—", "100%")
            bar.setVisible("pen", false)
            return
        }
        bar.setPageLabel(canvas.hudPage(), canvas.hudZoom())
        drawer.setCurrentPage(canvas.topVisiblePage())   // 目录的「当前章节」追踪（同模式2）
        // 模式键的图标随当前模式变，开关键按下去是 accent 底色——两模式同一套表达（shared/TopBar）
        // 翻页模式不点亮：它是"没在写字"的常态，常态不该一直亮着
        setModeKeys(canvas)
        bar.setActive("textSel", canvas.mode == MODE_TEXT)
        bar.setActive("ruler", canvas.rulerOn)
        bar.setActive("lock", canvas.zoomLocked)
        bar.setActive("canvas", canvas.canvasModeOn())
        bar.setActive("night", canvas.night)
        bar.setActive("scanEnhance", curTab()?.contentHash?.let { ScanEnhancePrefs.isOn(this, it) } == true)
        bar.setActive("showPage", canvas.showPage)
        bar.setActive("twoFinger", canvas.twoFingerScroll)
        bar.setActive("hLock", canvas.hLocked)
        bar.setActive("writeLock", canvas.writingLocked)
        bar.setActive("relativeInk", canvas.relativeInkWidth)
        // 「切换笔」只在笔模式下出现，并染当前笔的颜色（与模式2 同一套表达）
        bar.setVisible("pen", canvas.mode == MODE_NOTE)
        // 剪贴板三件只在框选模式露面；剪切/复制没选中就灰掉（粘贴常亮——剪贴板空时点了是空操作）
        val lasso = canvas.mode == MODE_LASSO
        for (k in arrayOf("clipCut", "clipCopy", "clipPaste")) bar.setVisible(k, lasso)
        if (!lasso) scratch.canvas.clearLasso()   // 离开框选：纸上的选中集同页内一样作废
        val hasSel = if (scratch.isOpen) scratch.canvas.hasLassoSelection() else canvas.hasLassoSelection()
        bar.setEnabled("clipCut", hasSel)
        bar.setEnabled("clipCopy", hasSel)
        bar.setTint("pen", canvas.curPenOrNull()?.let { Ui.penArgb(it) })
        // 防误触是一个模式、不是两个：草稿纸那块画布跟着页内画布走（幂等赋值，不触发重绘）
        scratch.canvas.twoFingerScroll = canvas.twoFingerScroll
        scratch.canvas.hLocked = canvas.hLocked
    }

    /**
     * 模式键与翻页 / 框选两颗开关的显示（PDF 与画板同一套）：模式键显示当前书写档（在别的档里显示上一次的书写档），
     * 只在书写档里点亮；翻页 / 框选在各自的档里点亮。
     */
    private fun setModeKeys(c: LocalCanvasView) {
        val writing = c.mode == MODE_NOTE || c.mode == MODE_ERASE
        bar.setIcon("mode", TopBar.modeIcon(if (writing) c.mode else c.writeMode))
        bar.setActive("mode", writing)
        bar.setActive("pageMode", c.mode == MODE_PAGE)
        bar.setActive("lassoMode", c.mode == MODE_LASSO)
    }

    /**
     * 画板标签的顶栏：模式键、笔、尺子照常（对 [boardTools]），页码处显示「—」与画板缩放，
     * 框选模式下剪贴板三件作用在画板上（[BoardController.clipCopy]）。
     */
    private fun refreshBoardHud(board: BoardController) {
        val c = boardTools
        bar.setPageLabel(board.hudPage(), board.hudZoom())   // 分页画板显示「当前页/总页数」，无限画布「—」
        val lasso = c?.mode == MODE_LASSO
        for (k in arrayOf("clipCut", "clipCopy", "clipPaste")) bar.setVisible(k, lasso)
        if (!lasso) board.canvas.clearLasso()
        bar.setEnabled("clipCut", board.canvas.hasLassoSelection())
        bar.setEnabled("clipCopy", board.canvas.hasLassoSelection())
        if (c == null) {
            bar.setVisible("pen", false)
            return
        }
        setModeKeys(c)
        bar.setActive("ruler", c.rulerOn)
        bar.setActive("twoFinger", c.twoFingerScroll)
        bar.setActive("writeLock", c.writingLocked)
        bar.setActive("relativeInk", c.relativeInkWidth)
        bar.setVisible("pen", c.mode == MODE_NOTE)
        bar.setTint("pen", c.curPenOrNull()?.let { Ui.penArgb(it) })
        board.canvas.twoFingerScroll = c.twoFingerScroll
        board.canvas.hLocked = c.hLocked
        bar.setActive("hLock", c.hLocked)
    }

    // ---------- 图层（面板与模式2 共用一份，见 shared/PadPanels.kt） ----------

    private fun activeLayer(): LibInkLayer? {
        val t = curTab() ?: return null
        return t.layers.firstOrNull { it.id == t.canvas?.activeLayerId }
    }

    private fun hiddenLayerIds(t: Tab): Set<String> =
        t.layers.filter { !it.visible }.map { it.id.uppercase() }.toSet()   // 大写：比较不分大小写（见 LocalCanvasView.applyStrokes）

    /**
     * 模式2 里这三件事只是「请求」，由 Mac 判定后广播权威状态回来；模式1 的真源就在进程内，
     * 所以**直接写 `ink_layer` 表再整表重读**——不本地推算列表，避免内存镜像与库里悄悄分叉。
     * 写与重读在同一个队列作业里做完，回主线程时 `layers` 与笔迹一起换掉；写失败也照读，
     * 界面于是退回库里的状态，不会显示一个没存进去的开关。
     *
     * 面板按**下标**回调（线格式就是按下标发的），这里用下标换 id。
     *
     * 多标签页之后队列是**全工作区共用**的，所以每个作业都得认准自己那一篇（闭包里捏着 `t`
     * 和它的 `docId`）：作业排在队列里等的时候，用户完全可能已经切到别的标签页了。
     */
    private fun showLayers() {
        val q = queue ?: return
        val t = curTab() ?: return
        val c = t.canvas ?: return
        val docId = t.docId
        PadPanels.showLayerPanel(
            this, t.layers.toUiLayers(), t.layers.indexOfFirst { it.id == c.activeLayerId },
            onSelect = { i ->
                t.layers.getOrNull(i)?.let {
                    c.activeLayerId = it.id
                    Log.i(TAG, "作画图层 → ${it.name}")
                    refreshHud()
                }
            },
            onToggleVisible = { i, visible ->
                t.layers.getOrNull(i)?.let { l ->
                    q.submit(
                        "切图层可见性 ${l.name}",
                        { s ->
                            runCatching { s.upsertInkLayer(l.copy(visible = visible)) }
                                .onFailure { Log.e(TAG, "写图层可见性失败", it) }
                            s.inkLayers(docId) to s.strokes(docId)
                        },
                        { (ls, all) ->
                            t.layers = ls
                            // 隐藏的图层数据一条不动，只是不画（同 Mac 的 broadcastStrokes 过滤口径）
                            t.canvas?.applyStrokes(all, hiddenLayerIds(t))
                            if (curTab() === t) refreshHud()
                        },
                    )
                }
            },
            onAdd = {
                q.submit(
                    "新建图层",
                    { s ->
                        val l = runCatching { s.addInkLayer(docId) }
                            .onFailure { Log.e(TAG, "新建图层失败", it) }
                            .getOrNull()
                        l to s.inkLayers(docId)
                    },
                    { (l, ls) ->
                        t.layers = ls
                        if (l != null) {
                            t.canvas?.activeLayerId = l.id   // 新建即切过去（同 Mac 的 layerAdd）
                            Log.i(TAG, "新建图层 ${l.name}，已设为作画图层")
                        }
                        if (curTab() === t) refreshHud()
                    },
                )
            },
        )
    }

    // ---------- 文字注解（编辑器面板与模式2 共用，见 shared/PadPanels.kt） ----------

    /**
     * 打开笔记编辑器。**空文本的处理与 Mac 一致**：新建时空文本 = 什么都不发生（不建空注解），
     * 已有的改成空 = 删除（Mac `applyTextNote` 里空 upsert 就是删）。落库走画布的钩子，
     * 由它落完再整表回推——这里不直接碰 store，免得内存与库分叉。
     */
    private fun editNote(
        t: Tab, id: String, page: Int, nx: Float, ny: Float, text: String, isNew: Boolean, display: Int,
    ) {
        val n = if (isNew) null else t.canvas?.noteFor(id)
        val hasRects = (n?.aw ?: 0f) > 0f
        withNoteTypes { types ->
            NoteSheets.showEditor(
                this,
                NoteSheets.EditorCfg(
                    isNew = isNew, text = text, quote = n?.quote.orEmpty(), hasRects = hasRects, display = display,
                    typeId = n?.typeId, color = n?.color, style = n?.style ?: HL_FILL, types = types,
                    onSave = { s, d, marks ->
                        // 点注解空正文 = 删除（同 Mac 丢弃空点注解）；选区注解空正文照存（= 纯标记）
                        if (s.isEmpty() && !hasRects) { if (!isNew) t.canvas?.deleteNote(id, page, nx, ny) }
                        else t.canvas?.upsertNoteFull(id, page, nx, ny, s, d, marks)
                    },
                    onDelete = if (isNew) null else ({ t.canvas?.deleteNote(id, page, nx, ny) }),
                    onManageTypes = { done -> manageNoteTypes(done) },
                ),
            )
        }
    }

    /** 读一次工作区笔记类型再干活（类型是工作区级的，可能刚在别的标签页里改过，现读最稳） */
    private fun withNoteTypes(then: (List<NoteTypeDef>) -> Unit) {
        val q = queue ?: return then(emptyList())
        q.submit("读笔记类型", { s -> s.noteTypes() }, then)
    }

    /**
     * 「管理类型…」：改一次存一次（整表写回 `meta.note_types`，同 Mac `saveNoteTypes`），存完把所有开着的
     * 标签页的图钉配色 / 图标 / 选区底色刷一遍（类型色会变），再把新列表交给编辑器（[done]）。
     */
    private fun manageNoteTypes(done: (List<NoteTypeDef>) -> Unit) {
        withNoteTypes { types ->
            NoteSheets.showTypeManager(
                this, types,
                usage = { id, cb -> queue?.submit("笔记类型用量", { s -> s.noteTypeUsage(id) }, cb) },
                onChange = { list ->
                    queue?.submit(
                        "存笔记类型 ${list.size} 个",
                        { s -> s.saveNoteTypes(list); s.noteTypeColors() to s.noteTypeIcons() },
                        { (rgb, icons) ->
                            val drawables = NoteTypeIcons.resolve(this, icons)
                            for (tab in tabs) tab.canvas?.let { c -> c.setNoteTypes(rgb, drawables); c.reloadNotes() }
                            done(list)
                        },
                    )
                },
            )
        }
    }

    // ---------- 图片笔记（`../docs/IMAGE-NOTE-PLAN.md`） ----------

    /** 「插入图片…」：挑一张图，落在当前视口中央（点锚，同 Mac ⌘V 不在页面上时的落点） */
    private fun importImageNote() {
        val t = curTab() ?: return
        val c = t.canvas ?: return
        FileBrowser(this, FileBrowser.Mode.IMAGE, getString(R.string.img_import)) { f ->
            val (page, nx, ny) = c.viewportCenterAnchor()
            addImageNote(t, page, floatArrayOf(nx, ny, 0f, 0f), JSONObject().put("kind", "file").put("name", f.name)) {
                ImageAssets.prepare(f.readBytes())
            }
        }.show()
    }

    /** 「截取为图片笔记」：在页面上拖一个框，按页重渲染那一块（不截屏）存成 PNG（Mac ⌥⇧ 拖） */
    private fun snipImageNote() {
        val t = curTab() ?: return
        val c = t.canvas ?: return
        Toast.makeText(this, getString(R.string.img_snip_hint), Toast.LENGTH_SHORT).show()
        c.beginSnip { page, rect ->
            val src = t.pdf ?: return@beginSnip
            val source = JSONObject().put("kind", "pdf").put("page", page).put("pages", 1)
                .put("rect", org.json.JSONArray().put(rect[0].toDouble()).put(rect[1].toDouble()).put(rect[2].toDouble()).put(rect[3].toDouble()))
            addImageNote(t, page, rect, source, failText = R.string.img_snip_failed) {
                src.renderRegion(page, rect)?.let { bmp -> ImageAssets.prepare(bmp).also { bmp.recycle() } }
            }
        }
    }

    /**
     * 建一条图片笔记：后台把图整理好落进 `Images/`（[prepare]），再经库队列登记 `image` 行 + 写 note。
     * 新 id 用大写 UUID（Mac 按 UUID 解析后以 `uuidString` 写回）。
     */
    private fun addImageNote(
        t: Tab, page: Int, anchor: FloatArray, source: JSONObject, failText: Int = R.string.img_not_image,
        prepare: () -> ImageAssets.Prepared?,
    ) {
        val ws = workspace ?: return
        val q = queue ?: return
        Bg.submit("整理图片") {
            val p = runCatching { prepare()?.also { ImageAssets.write(it, ws) } }
                .onFailure { Log.w(TAG, "整理图片失败", it) }.getOrNull()
            runOnUiThread {
                if (p == null) {
                    Toast.makeText(this, getString(failText), Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                t.canvas?.pushNoteUndo()   // 新建也能撤（撤掉 = 那张图没人引用了，进待删除）
                q.submit("新建图片笔记", { s ->
                    s.insertImageIfAbsent(LibImage(p.sha256, p.ext, p.width, p.height, p.data.size.toLong(), Iso.now(), null))
                    s.insertImageNote(t.docId, newBoardId(), page, anchor, p.sha256, "", NOTE_TAP, source)
                    Log.i(TAG, "图片笔记 ${p.sha256.take(8)}.${p.ext} ${p.width}×${p.height} → 第 ${page + 1} 页")
                }, { t.canvas?.reloadImageNotes() })
            }
        }
    }

    private fun imageSourceLabel(n: LibImageNote): String =
        if (n.sourceKind == "pdf") getString(R.string.img_from_page, n.sourcePage + 1) else n.sourceName

    /** 在后台读一张图（看大图 / 编辑器缩略图），读好回主线程 */
    private fun loadImage(n: LibImageNote, maxSide: Int, then: (android.graphics.Bitmap?) -> Unit) {
        val ws = workspace ?: return then(null)
        val q = queue ?: return then(null)
        q.submit("查图片扩展名", { s -> s.imageExt(n.image) }, { ext ->
            Bg.submit("读图片 ${n.image.take(8)}") {
                val bmp = ImageAssets.find(ws, n.image, ext)?.let { ImageAssets.load(it, maxSide) }
                runOnUiThread { then(bmp) }
            }
        })
    }

    private fun viewImageNote(t: Tab, n: LibImageNote) {
        loadImage(n, 2048) { bmp ->
            NoteSheets.showImageViewer(
                this, bmp, imageSourceLabel(n),
                onEdit = { editImageNote(t, n) },
                onDelete = { t.canvas?.deleteImageNote(n.id) },
            )
        }
    }

    private fun editImageNote(t: Tab, n: LibImageNote) {
        loadImage(n, 720) { bmp ->
            NoteSheets.showImageEditor(
                this, bmp, n.caption, n.display,
                onSave = { cap, d -> t.canvas?.updateImageNote(n.id, cap, d) },
                onDelete = { t.canvas?.deleteImageNote(n.id) },
            )
        }
    }

    /** 点中高亮的操作面板：原文要从库里读（铺色只带了行框与颜色） */
    private fun showHighlightPanel(t: Tab, f: TextFill) {
        val q = queue ?: return
        val id = f.highlightId
        q.submit("读高亮", { s -> s.noteById(id) }, { row ->
            row ?: return@submit
            val p = com.xvan.unireader.local.store.TextNotePayload.parse(row.payload) ?: return@submit
            val rgb = intArrayOf(f.r, f.g, f.b)
            NoteSheets.showHighlight(
                this, p.quote, row.page, rgb, f.style,
                onColor = { c -> t.canvas?.updateHighlight(id, c, null) },
                onStyle = { st -> t.canvas?.updateHighlight(id, null, st) },
                onAddNote = {
                    // 高亮转批注：编辑器按了保存才换（同 Mac `beginNoteFromHighlight`，取消什么都不动）。
                    // 颜色 / 画法带过去——转完页面上看着一样，只是多了一枚图钉
                    withNoteTypes { types ->
                        NoteSheets.showEditor(
                            this,
                            NoteSheets.EditorCfg(
                                isNew = true, text = "", quote = p.quote, hasRects = true, display = NOTE_TAP,
                                typeId = null, color = rgb, style = f.style, types = types,
                                onSave = { s, d, marks -> t.canvas?.highlightToNote(id, s, d, marks) },
                                onDelete = null,
                                onManageTypes = { done -> manageNoteTypes(done) },
                            ),
                        )
                    }
                },
                onDelete = { t.canvas?.deleteHighlight(id) },
            )
        })
    }

    /**
     * 切进「选字」但这本书没有文本层 → 说一句人话。
     *
     * 不说的话表现就是「划了没反应」，而原因（这本书还没在 Mac 上跑过 OCR）在平板上
     * 无论如何猜不到。一句话说完，不摆技术说明（红线：界面上不许出现大段技术说明）。
     */
    private fun warnIfNoTextLayer() {
        val c = cur() ?: return
        if (c.mode != MODE_TEXT || c.hasTextLayer()) return
        Toast.makeText(this, "这本书还没识别过文字，先在 Mac 上跑一次 OCR", Toast.LENGTH_LONG).show()
    }

    private fun showGotoPage() {
        if (curTab()?.isBoard == true) {   // 画板标签：分页画板跳到那一页页顶；无限画布没有页
            val n = board.pageCount
            if (n > 0) PadPanels.showGotoPage(this, n) { board.gotoPage(it) }
            return
        }
        val c = cur() ?: return
        val n = c.pageCountOrZero()
        if (n <= 0) return
        PadPanels.showGotoPage(this, n) { p ->
            if (p in 1..n) {
                val from = jumpHere(c)
                c.gotoPage(p)
                curTab()?.jumps?.record(from, com.xvan.unireader.shared.JumpMark(p - 1, 0f, com.xvan.unireader.shared.JumpKind.LIST))
                refreshHud()
            }
        }
    }

    // ---------- 进度落库 ----------

    /**
     * 内存审计打点（2026-11-28，logcat `UniReader/Mem`）：App 自己申请的内存 + 每个标签手上的大头。
     * 页图 / 分块位图的像素都算在「原生」里；几何缓存是系统路径对象，只能数条数。
     */
    private fun logMem(reason: String) {
        val nat = android.os.Debug.getNativeHeapAllocatedSize() / 1048576
        val rt = Runtime.getRuntime()
        val java = (rt.totalMemory() - rt.freeMemory()) / 1048576
        val sb = StringBuilder("【$reason】原生 ${nat}MB · Java ${java}MB · 标签 ${tabs.size} 个")
        for ((i, t) in tabs.withIndex()) {
            val mark = if (i == active) "▶" else " "
            val kind = when { t.isBoard -> "画板"; t.isExercise -> "习题"; t.isMarkdown -> "笔记"; t.isWeb -> "网页"; else -> "PDF" }
            sb.append("\n  $mark${i + 1} $kind《${t.title.take(12)}》")
            val c = t.canvas
            val p = t.pdf
            val bc = t.boardCtl
            when {
                c != null || p != null -> sb.append(" ${p?.memStats() ?: "-"} · ${c?.memStats() ?: "-"}")
                bc != null && bc.board?.id == t.boardId -> sb.append(if (bc.parked) " 背景 " else " 前台 ").append(bc.canvas.memStats())
                t.isBoard || (!t.isExercise && !t.isMarkdown && !t.isWeb) -> sb.append(" 未装载")
            }
        }
        if (exScratch.board != null) sb.append("\n  题目草稿纸 ${exScratch.canvas.memStats()}")
        if (scratch.isOpen) sb.append("\n  草稿纸 ${scratch.canvas.memStats()}")
        Log.i("UniReader/Mem", sb.toString())
    }

    /** 每 30 秒记一次内存账（审计期间；只写日志） */
    private val memTicker = object : Runnable {
        override fun run() {
            logMem("定时")
            handler.postDelayed(this, 30_000L)
        }
    }

    private val saver = object : Runnable {
        override fun run() {
            curTab()?.let { saveProgress(it) }
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    /**
     * 四个数在主线程取好再丢进队列——`zoomLevel()`/`hFrac()` 是视图状态，队列线程不许读。
     * 写失败只留日志：下一次滚动会再置脏、两秒后重来一遍。
     *
     * 没装载的标签页没有进度可写（它压根没被看过，库里那份就是最新的）。
     */
    private fun saveProgress(t: Tab) {
        val c = t.canvas ?: return
        if (!t.dirty) return
        val q = queue ?: return
        t.dirty = false
        val docId = t.docId
        val page = t.curPage
        val frac = t.curFrac.toDouble()
        val zoom = c.zoomLevel().toDouble()
        val hfrac = c.hFrac().toDouble()
        q.submit("写进度 第${page + 1}页 ${t.title.take(8)}") { it.updateProgress(docId, page, frac, zoom, hfrac) }
    }

    private fun dismissBusy() {
        busyDlg?.dismiss()
        busyDlg = null
    }

    /**
     * 顶栏/菜单上那几个**开关**改完就存（不等 [onPause]）：锁缩放、双指滚动、夜间这类是「设一次
     * 用很久」的偏好，被系统杀在后台就白设了。`apply()` 是异步落盘，点一下的开销可以忽略。
     */
    private fun saveTools() {
        val c = toolCanvas() ?: return
        ToolPrefs.save(this, c)
        refreshHud()
    }

    override fun onPause() {
        super.onPause()
        sideKeys.keys.reset()
        StylusGameMode.leave(this)   // 改回 gb_boosting（只改自己设过的）
        ServerSync.removeListener(syncListener)
        // 切后台立刻落盘：进程随时可能被杀。背景标签页的进度在切走时已经存过了，这里只管当前这篇
        curTab()?.let { saveProgress(it) }
        // 顶栏切的夜间、环形盘/切笔键换的笔——都在这一刻存下来（面板改的已经即时存过了）
        toolCanvas()?.let { ToolPrefs.save(this, it) }
        exScratch.flushViewportSave()
        curTab()?.boardCtl?.flushViewportSave()   // 画板视口同理（背景里的那几份切走时已经写过）：节流中的那次立即写一次，没开画板时空操作
        md.flush()                  // Markdown 笔记：没存的输入立即写盘（同 Mac「App 退出」那条）
        backupNow(force = false)    // 退到后台也备份一次（节流 30 分钟；同 Mac「退出前」那条）
        if (onServer) workspace?.let { ServerSync.pushNow(it) }   // 服务器工作区：退到后台推一次（进程随时可能被杀）
    }

    /**
     * 系统要内存了（`ComponentCallbacks2`）。页图额度按设备总内存给（可到 384MB/篇），而位图
     * 住在 native 堆（API 26+）——超支不抛 OOM，是**整个进程被 lowmemorykiller 干掉**，
     * 回来就是冷启 + 重开 Pdfium。所以主动还：
     *
     * - `UI_HIDDEN`(20) 及以上 = 界面已不可见 → **所有**活着的标签页（含当前这篇）缩到背景额度；
     *   位图（`images`）不动，回前台立刻还能画，避免「切回来白一下」。
     * - `RUNNING_LOW`(10)/`RUNNING_CRITICAL`(15) = **还在前台**但系统吃紧 → 只有背景标签页让，
     *   当前这篇照旧（把正在看的这一屏丢了才是最糟的体验）。
     * - `COMPLETE`(80) = 快被杀了 → 背景标签页连位图一起丢。
     *
     * ⚠️ 常量值不是一条单调刻度（15 < 20），判据顺序别写反。回前台由 [onResume] 复原。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val cur = curTab()
        for (t in tabs) {
            val bg = t !== cur
            if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || bg) t.pdf?.setForeground(false)
            if (bg && level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) t.canvas?.trimImages()
        }
        // 2026-11-28 内存审计：原先只管 PDF 标签。系统吃紧时搜索模型（约 1GB）、搜索缓存、画板、习题 / 参考窗那两份 PDF 一起让
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.xvan.unireader.local.search.QueryEmbedder.unload()
            com.xvan.unireader.local.search.WorkspaceSearch.dropMemory()
            com.xvan.unireader.local.search.SemanticVectors.dropMemory()
            exercise.trimMemory()
            refSource?.setForeground(false)
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            cur?.boardCtl?.canvas?.trimForBackground()   // 界面看不见了：眼前这块画板也只留视口那几块
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            // 快被系统杀了：背景里留着的画板整份放掉（视口已落库，切回去是一次普通的打开）
            for (t in tabs) if (t !== cur) t.boardCtl?.let { bc -> bc.close(); t.boardCtl = null }
        }
        Log.i(TAG, "系统要内存 level=$level：活着的标签页 ${tabs.count { it.pdf != null }} 篇已让出额度")
    }

    override fun onResume() {
        super.onResume()
        StylusGameMode.enter(this)   // 笔侧键长按不被系统截走（要 adb 授过 WRITE_SECURE_SETTINGS，没授予不做事）
        ServerSync.addListener(syncListener)
        syncListener()
        curTab()?.pdf?.setForeground(true)   // 退后台时让出去的额度，回来复原
        // 画板可能在书库页（另一条连接）被改名 / 删掉了：回来时跟着库走，删掉的那几个标签摘掉
        if (tabs.any { it.isBoard }) {
            refreshBoards {
                val live = libBoards.map { it.id }.toSet()
                val gone = tabs.filter { it.isBoard && it.boardId !in live }
                for (t in gone) {
                    val i = tabs.indexOf(t)
                    if (i >= 0) closeTab(i)
                    if (isFinishing) return@refreshBoards
                }
                applyExternalBoards()
            }
        }
    }

    /** 返回键先关草稿纸（同 Mac 的 Esc），没开着才走正常返回 */
    override fun onBackPressed() {
        if (tabsBar.closeOverview()) return   // 标签总览盖在最上面：先收它
        // 抽屉开着先关抽屉（同系统抽屉惯例，与模式2 逐条一致）
        if (drawer.isOpen) {
            drawer.close()
            return
        }
        if (agent.isOpen) {
            agent.close()
            return
        }
        if (scratch.isOpen) {
            scratch.close()
            return
        }
        if (curTab()?.isExercise == true && exercise.screen.scratchShown) {   // 题目草稿纸：收起来
            exercise.screen.setScratchShown(false)
            return
        }
        if (curTab()?.isWeb == true && webPage.goBack()) return   // 网页里能退就退
        if (cur()?.snipping == true) {   // 正在框一块存图片笔记：返回 = 不框了
            cur()?.cancelSnip()
            return
        }
        // 退出工作区要连按两次（2 秒内），防误触：返回手势在平板侧边很容易蹭到
        val now = SystemClock.uptimeMillis()
        if (now - backArmedAt > BACK_EXIT_MS) {
            backArmedAt = now
            Toast.makeText(this, getString(R.string.back_again_to_exit), Toast.LENGTH_SHORT).show()
            return
        }
        super.onBackPressed()
    }

    /** 上一次「再按一次退出」的时刻（uptime）；0 = 没按过 */
    private var backArmedAt = 0L

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        agent.destroy()   // 停掉在飞的请求
        refSource?.close()   // 参考窗那份 Pdfium 也要放，否则文件一直吊着（同 closeWorkspace 的理由）
        refSource = null
        // 校验还没回来就退出：窗口先收掉，否则 WindowLeaked
        dismissBusy()
        // 收尾不在主线程：进度排进队列、关库（含 wal_checkpoint(TRUNCATE)）排在队尾由队列自己做，
        // Pdfium 那半边甩给 Bg（§9.5——慢卷上这几步会卡住整个返回动画）
        closeWorkspace()
        webPage.destroy()   // WebView 握着界面的引用（2026-11-28 内存审计）；放在关工作区之后，那边还要用它
        super.onDestroy()
    }
}
