package com.xvan.unireader.shared

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xvan.unireader.R
import kotlin.math.min

/**
 * 左侧拉抽屉，**模式1 与模式2 共用这一份**：「目录」= 当前文档的 PDF 目录（可折叠树，
 * 点条目跳到章节标题那一行）；「书库」= 工作区全部文档，点它打开。
 *
 * 它原先只有模式2 有（住在 `pad/`，直接吃 `WireCodec.TocEntry`/`LibEntry`）。2026-08-28
 * 用户要「模式1 也要有目录」，于是搬进 `shared/` 并把数据换成中立模型（[TocItem]/[LibItem]）：
 * 模式2 从 Mac 的 `toc`/`library` 广播转一层，模式1 从本机 Pdfium 书签与工作区 SQLite 读。
 * **依赖方向仍是单向的**（`pad`/`local` → `shared`），这边一行都不认识 `WireCodec`。
 *
 * 目录数据是**先序拍平 + depth**（`../docs/PROTOCOL.md §4.2`），树结构在这里按 depth 就地重建：
 * 前一项 depth 更小者即父。线上不必编码嵌套，这边也不必递归。
 *
 * 用自绘覆盖层而不是 [Sheet]：抽屉要贴着左边缘满高滑出，而 Sheet 是居中卡片。
 * 它直接加进 Activity 的 root FrameLayout，显示时盖住画布（抽屉开着时不该还能在下面写字）。
 */
class ReaderDrawer(private val a: Activity) {

    companion object {
        const val TAG = "UniReader/Drawer"

        /** 打开时停在哪一页（[open] 的参数） */
        const val TAB_TOC = 0
        const val TAB_LIB = 1
        /** 习题（`../docs/EXERCISE-PLAN.md §10.1`）：工作区里有题才出现这一页 */
        const val TAB_EX = 2
        /** 回顾（`../docs/TOC-REVIEW-PLAN.md §3`，模式1 专属：宿主设了 [buildReviews] 才有这一页） */
        const val TAB_REVIEW = 3

        /** 当前标签页是哪一类（[pageKind]）：决定点开抽屉时默认停在哪一页 */
        const val KIND_PDF = 0
        /** 习题标签：默认停「习题」 */
        const val KIND_EXERCISE = 1
        /** 画板 / Markdown 笔记 / 没有开着的标签：没有目录，默认停「书库」 */
        const val KIND_OTHER = 2
        /** 画板 / Markdown 笔记 / 网页标签：同 [KIND_OTHER] 停「书库」，并且直接停在书库里对应的那一类 */
        const val KIND_BOARD = 3
        const val KIND_NOTE = 4
        const val KIND_WEB = 5

        /**
         * 「书库」里的第二级（用户 2026-11-20：手机上书库一页从文档拉到网页太长）：文档 / 画板 / 笔记 / 网页各一页，
         * 页签在顶上一排（只有一类时不显示）。模式2 只有文档与画板（笔记 / 网页没设 = 不出现）。
         */
        const val LIB_DOCS = 0
        const val LIB_BOARDS = 1
        const val LIB_NOTES = 2
        const val LIB_WEB = 3

        private const val MAX_W = 340        // 面板最宽（dp）：平板上不让它占掉半屏
        private const val WIDTH_RATIO = 0.82f
    }

    private var tab = TAB_TOC
    /** 在 PDF 标签上用户自己选过的那一页（只有 PDF 有目录，别的标签不改它） */
    private var pdfTab = TAB_TOC

    /** 面板宽（px）：屏宽的一定比例，平板上封顶 [MAX_W] */
    private val panelW: Int = a.resources.displayMetrics.let { min((it.widthPixels * WIDTH_RATIO).toInt(), Ui.dp(a, MAX_W)) }
    /** 书库里停在哪一类（LIB_*）。画板 / 笔记 / 网页标签打开抽屉时换成对应那类，PDF 标签沿用上次 */
    private var libSub = LIB_DOCS

    /**
     * 收起了的文档分组（[DocGroups.foldKey]）。模式1 宿主开工作区时换成记下的那份（与书库页共用），
     * 改了经 [onDocFoldChanged] 存回去；模式2 不分组，用不上。
     */
    var docCollapsed: MutableSet<String> = HashSet()
    var onDocFoldChanged: (Set<String>) -> Unit = {}

    // —— 「书库 → 文档」的表头与长按（模式1，2026-11-20 书库页去掉后搬到这里；模式2 不设 = 不显示）——
    /** 表头右边「添加 PDF」，列表末尾也有一行 */
    var onAddPdf: (() -> Unit)? = null
    /** 表头右边「更多」（立即同步 / 上传到服务器 / 离线副本 / 回收站…） */
    var onLibMore: (() -> Unit)? = null
    /** 表头下一行灰字（服务器工作区的同步状态、离线副本…）；null = 不显示 */
    private var libStatus: String? = null
    var onLibStatusClick: (() -> Unit)? = null
    /** 长按一本书（改名 / 移到分组 / 删除）、长按分组标题（改名 / 解散） */
    var onDocLongPress: ((String) -> Unit)? = null
    var onGroupLongPress: ((String) -> Unit)? = null

    /** 正显示着的状态那一行（同步中状态变得勤：就地换字，不整页重建） */
    private var statusView: TextView? = null

    fun setLibStatus(s: String?) {
        if (libStatus == s) return
        val hadLine = libStatus != null
        libStatus = s
        val v = statusView
        if (v != null && v.isAttachedToWindow && s != null && hadLine) {
            v.text = s
        } else if (isOpen && tab == TAB_LIB && libSub == LIB_DOCS) {
            rebuild()
        }
    }

    /** 宿主告诉抽屉当前标签是哪一类（KIND_*），[toggle] 打开时按它挑默认页 */
    var pageKind: () -> Int = { KIND_PDF }
    private var toc: List<TocItem> = emptyList()
    private var tocDocId = ""
    private var docV = ""
    private var lib: List<LibItem> = emptyList()
    private var wsName = ""
    private var curPage = 0
    private val expanded = HashSet<Int>()
    private var bookmarks: List<BookmarkItem> = emptyList()
    private var bmDocId = ""
    /** 已经为哪一份书签集自动展开过（`docId#条数`）；见 [buildToc] 里那段 */
    private var bmExpandedKey = ""

    /** 点目录条目：0-based 页 + 页内纵向比例 */
    var onJump: (Int, Float) -> Unit = { _, _ -> }

    /** 点书库条目：库文档 id */
    var onOpenDoc: (String) -> Unit = {}

    // —— 书签（`../docs/REQUIREMENTS.md §1.9`）。三个都只是**请求**：模式2 发给 Mac、模式1 落本机库，
    // 两边都由各自的真源回推后再 [setBookmarks]，本类不改自己的表。
    /** 加一枚：参数 = 名字（落点由调用方定，两模式都取「当前视口顶」，与 Mac ⌘D 同口径） */
    var onAddBookmark: (String) -> Unit = {}
    var onRenameBookmark: (String, String) -> Unit = { _, _ -> }
    var onDeleteBookmark: (String) -> Unit = {}

    // —— 画板笔记（`../docs/BOARD-NOTE-PLAN.md §5`）：书库页的第二组。**[setBoards] 没被调过 = 整组不显示**。
    // 两个模式都用：模式1 读本机库，模式2 用 Mac 的 `boards` 镜像。[LibItem.id] 是画板 id，
    // [LibItem.open] = 模式1 已在标签页里 / 模式2 是 Mac 正开着的那篇。
    private var boards: List<LibItem>? = null
    /** 每行右侧的「更多」（改名 / 删除）。模式2 关掉：平板只能改**当前**那篇的名字、删画板只在 Mac 上做。 */
    var boardMoreEnabled = true

    /** 点一篇画板：画板 id */
    var onOpenBoard: (String) -> Unit = {}
    var onAddBoard: () -> Unit = {}
    /** 画板那一行右侧的「更多」（改名 / 删除，由宿主弹） */
    var onBoardMore: (String) -> Unit = {}

    // —— 网页（静态 HTML 课件，`../docs/WEB-DOC-PLAN.md §9`，模式1）：null = 不显示这一组 ——
    private var webPages: List<LibItem>? = null
    var onOpenWeb: (String) -> Unit = {}
    var onImportWeb: () -> Unit = {}
    /** 网页那一行右侧的「更多」（改名 / 首页 / 重新导入 / 删除，由宿主弹） */
    var onWebMore: (String) -> Unit = {}

    // —— Markdown 笔记（`../docs/MARKDOWN-NOTES-PLAN.md`，模式1）：null = 不显示这一组 ——
    private var notes: List<NoteNode>? = null
    /** Mac 上引用的外部目录的名字（平板上打不开，只列出来说一声） */
    private var noteRefs: List<String> = emptyList()
    /**
     * 展开了的笔记目录（默认全收起，用户 2026-11-19）。宿主开工作区时换成记下的那份，改了经 [onNoteFoldChanged] 存回去。
     */
    var noteExpanded: MutableSet<String> = HashSet()
    var onNoteFoldChanged: (Set<String>) -> Unit = {}
    var onOpenNote: (String) -> Unit = {}
    var onAddNote: () -> Unit = {}
    /** 笔记那一行右侧的「更多」（改名…，由宿主弹） */
    var onNoteMore: (String) -> Unit = {}

    // —— 习题（`../docs/EXERCISE-PLAN.md §10.1`）：Mac 侧栏「习题」一段的同一份分组（全部 / 错题本 → 书 → 章 / 收藏 /
    // 每本书 → 章节树），摊平成「一行一个范围 + 缩进层级」。模式1 本机算、模式2 是 Mac 的 `exGroups`。
    // **空表 = 这一页不出现**（同 Mac：有题才有这一段）。
    private var exGroups: List<com.xvan.unireader.shared.exercise.ExGroup> = emptyList()
    /** 当前标签开着的那一组（高亮 + 自动展开它的上级）。 */
    private var exCurrent = ""
    private val exExpanded = HashSet<String>()

    /** 点一组：范围键。 */
    var onOpenExercises: (String) -> Unit = {}
    /** 长按一组（模式1：「在新标签页中打开」）；null = 不支持长按。错题本那一行不会调（同 Mac 右键菜单）。 */
    var onExercisesLongPress: ((String) -> Unit)? = null

    /**
     * 目录页最上面一行「目录操作」（自建目录：显示哪份 / 加一项 / 复制 PDF 目录 / 清空，`../docs/TOC-REVIEW-PLAN.md §2`）。
     * 模式1 设，模式2 不设 = 没有这一行。[tocMenuLabel] 是那一行的字（如「自建目录」）。
     */
    var onTocMenu: (() -> Unit)? = null
    var tocMenuLabel: String = ""

    /** 长按目录一行（参数 = 它在 [setToc] 那份表里的下标）。宿主自己判断是不是自建的那几项；不设 = 不能长按 */
    var onTocLongPress: ((Int) -> Unit)? = null

    /** 「回顾」页的内容由宿主现建（筛选 + 列表都在宿主那边）；不设 = 没有这一页 */
    var buildReviews: ((LinearLayout) -> Unit)? = null
        set(v) {
            field = v
            revTab.visibility = if (v == null) View.GONE else View.VISIBLE
        }

    /** 回顾数据变了：正显示着回顾页就重建 */
    fun refreshReviews() {
        if (isOpen && tab == TAB_REVIEW) rebuild()
    }

    /** 自建目录的行显示 / 菜单字样变了（不换目录数据）：正显示着目录页就重建 */
    fun refreshTocPage() {
        if (isOpen && tab == TAB_TOC) rebuild()
    }

    private val tocTab = tabButton("目录", R.drawable.ic_list) { switchTo(TAB_TOC) }
    private val libTab = tabButton("书库", R.drawable.ic_book) { switchTo(TAB_LIB) }
    private val exTab = tabButton(a.getString(R.string.ex_title), R.drawable.ic_exercise) { switchTo(TAB_EX) }.apply {
        visibility = View.GONE
    }
    private val revTab = tabButton(a.getString(R.string.review_title), R.drawable.ic_review) { switchTo(TAB_REVIEW) }.apply {
        visibility = View.GONE
    }

    /** 书库的第二级页签那一排（[LIB_DOCS] 等，横向放不下时可以滑） */
    private val subRow = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(a.dp(10), 0, a.dp(10), a.dp(8))
    }
    private val subBar = android.widget.HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
        addView(subRow, FrameLayout.LayoutParams(-2, -2))
    }

    private val bodyBox = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(16))
    }

    private val scroll = ScrollView(a).apply {
        isFillViewport = false
        addView(bodyBox, FrameLayout.LayoutParams(-1, -2))
    }

    private val panel = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Ui.surface(a))
        isClickable = true          // 吃掉点击，别穿到下面的遮罩把自己关掉
        addView(
            LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8))
                // 页签放不下时横向滑（四个页签 + 关闭键在窄面板里排不开：最后那个被挤得只剩图标、关闭键被挤出去，2026-11-26 用户截图）；
                // 关闭键在滑动区外面，永远在最右
                val tabsRow = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(tocTab)
                    addView(libTab, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
                    addView(exTab, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
                    addView(revTab, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
                }
                addView(
                    android.widget.HorizontalScrollView(a).apply {
                        isHorizontalScrollBarEnabled = false
                        isFillViewport = false
                        addView(tabsRow, FrameLayout.LayoutParams(-2, -2))
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(Ui.iconButton(a, R.drawable.ic_close, "关闭", Ui.onSurface(a)) { close() })
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        addView(subBar, LinearLayout.LayoutParams(-1, -2))
        // ⚠️ 分隔线**不许再传一份 LayoutParams**：[Ui.divider] 自带 `(MATCH_PARENT, 1)`，
        // 而这里从前传的是 `(-1, -2)`——裸 View 的 `onMeasure` 走 `getDefaultSize`，
        // **wrap_content 会被当成「撑满 AT_MOST」**，于是这条 1px 的线在竖向 LinearLayout 里
        // 长成 900+px，把 weight=1 的 [scroll] 挤成 0 高。表现就是「目录/书库两个页签都是空白」
        // （数据全在、行也建好了，只是没地方画；那片"空白"其实是 outline 色的分隔线本身）。
        addView(Ui.divider(a))
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        // 避开系统栏（edge-to-edge，见 Insets.kt）：页签那一行压在状态栏下面的话点不着——系统栏会吃掉那块的点击。
        // 模式2 整屏沉浸时 inset 是 0，不受影响
        onSystemBarInsets { top, bottom -> setPadding(0, top, 0, bottom) }
    }

    /** 整个覆盖层：遮罩 + 面板。加进 Activity 的 root，初始隐藏。 */
    val view: FrameLayout = FrameLayout(a).apply {
        visibility = View.GONE
        setBackgroundColor(Color.argb(0x47, 0, 0, 0))
        isClickable = true
        setOnClickListener { close() }   // 点遮罩关抽屉
        val w = panelW
        addView(panel, FrameLayout.LayoutParams(w, -1, Gravity.START))
    }

    val isOpen: Boolean get() = view.visibility == View.VISIBLE

    fun toggle() {
        if (isOpen) {
            close()
            return
        }
        // 画板 / 笔记 / 网页标签：书库直接停在对应那一类（那一类没有就退回文档，见 [buildLib]）
        when (pageKind()) {
            KIND_BOARD -> libSub = LIB_BOARDS
            KIND_NOTE -> libSub = LIB_NOTES
            KIND_WEB -> libSub = LIB_WEB
        }
        open(defaultTab())
    }

    /** PDF 标签沿用上次选的页；习题标签停「习题」；画板 / 笔记 / 网页 / 没有标签停「书库」 */
    private fun defaultTab(): Int = when (pageKind()) {
        KIND_EXERCISE -> if (exGroups.isNotEmpty()) TAB_EX else TAB_LIB
        KIND_OTHER, KIND_BOARD, KIND_NOTE, KIND_WEB -> TAB_LIB
        else -> if (pdfTab == TAB_EX && exGroups.isEmpty()) TAB_LIB else pdfTab
    }

    fun open(which: Int = tab) {
        tab = which
        view.visibility = View.VISIBLE
        rebuild()
    }

    fun close() {
        if (isOpen) closedAt = android.os.SystemClock.uptimeMillis()
        view.visibility = View.GONE
    }

    /** 上次收起的时刻（宿主截屏用：收起后的头一两帧屏幕上还是抽屉） */
    var closedAt = 0L
        private set

    /** 抽屉此刻（或刚收起、屏幕还没换下来时）盖在界面上 */
    fun onScreen(): Boolean = isOpen || android.os.SystemClock.uptimeMillis() - closedAt < 400

    private fun switchTo(which: Int) {
        tab = which
        if (pageKind() == KIND_PDF) pdfTab = which
        rebuild()
    }

    /**
     * 目录到货。**不在这里核对 [docId]**，只记下来——切档时 `layout` 与 `toc` 两条广播的先后
     * 没有保证，核对留到渲染时（见 [tocReady]），不然先到的那条会被白白丢掉。
     */
    fun setToc(docId: String, list: List<TocItem>) {
        tocDocId = docId
        toc = list
        expanded.clear()
        Log.i(TAG, "收到目录 ${list.size} 条 docId=$docId（当前显示 docV=$docV）")
        if (isOpen && tab == TAB_TOC) rebuild()
    }

    /**
     * 书签到货（模式2 = Mac 的 `bookmarks` 广播；模式1 = 本机库读出来后调）。
     * 与 [setToc] 同一条纪律：**不在这里核对 [docId]**，留到渲染时（[bmReady]）。
     */
    fun setBookmarks(docId: String, list: List<BookmarkItem>) {
        bmDocId = docId
        bookmarks = list
        Log.i(TAG, "收到书签 ${list.size} 枚 docId=$docId（当前显示 docV=$docV）")
        if (isOpen && tab == TAB_TOC) rebuild()
    }

    fun setLibrary(ws: String, list: List<LibItem>) {
        wsName = ws
        lib = list
        Log.i(TAG, "收到书库 ${list.size} 条，工作区「$ws」")
        if (isOpen && tab == TAB_LIB) rebuild()
    }

    /** 画板笔记一组（null = 不显示这一组） */
    fun setBoards(list: List<LibItem>?) {
        boards = list
        if (isOpen && tab == TAB_LIB) rebuild()
    }

    /** 网页一组（null = 不显示这一组） */
    fun setWebPages(list: List<LibItem>?) {
        webPages = list
        if (isOpen && tab == TAB_LIB) rebuild()
    }

    /** 笔记树（先序摊平）+ Mac 引用目录名；null = 不显示「笔记」这一组 */
    fun setNotes(list: List<NoteNode>?, referenced: List<String> = emptyList()) {
        notes = list
        noteRefs = referenced
        if (isOpen && tab == TAB_LIB) rebuild()
    }

    /** 习题分组（空 = 没有题，「习题」这一页收起来）。 */
    fun setExercises(list: List<com.xvan.unireader.shared.exercise.ExGroup>) {
        exGroups = list
        exTab.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        if (list.isEmpty() && tab == TAB_EX) tab = TAB_LIB
        if (isOpen) rebuild()
    }

    /** 当前标签开着哪一组（空 = 不是习题标签）。 */
    fun setExerciseCurrent(key: String) {
        if (exCurrent == key) return
        exCurrent = key
        if (isOpen && tab == TAB_EX) rebuild()
    }

    /** 当前显示文档的内容哈希（`layout` 广播带来）：与目录的 docId 一致才敢渲染 */
    fun setDocV(v: String) {
        if (docV == v) return
        docV = v
        if (isOpen && tab == TAB_TOC) rebuild()
    }

    /** 当前页（0-based）：目录的「当前章节」高亮与自动展开用 */
    fun setCurrentPage(p: Int) {
        if (curPage == p) return
        curPage = p
        if (isOpen && tab == TAB_TOC) rebuild()
    }

    private val tocReady: Boolean get() = toc.isNotEmpty() && tocDocId == docV
    private val bmReady: Boolean get() = bookmarks.isNotEmpty() && bmDocId == docV

    /** 一行：目录项（[bm] = null）或书签。[i] 只对目录行有意义（折叠态按它记）。 */
    private class Row(
        val i: Int,
        val depth: Int,
        val page: Int,
        val frac: Float,
        val label: String,
        val kids: Boolean,
        val parents: List<Int>,
        val bm: BookmarkItem? = null,
    )

    /** 纯目录的先序拍平（合并书签之前的那一份）。 */
    private fun tocRows(): List<Row> {
        if (!tocReady) return emptyList()
        val out = ArrayList<Row>(toc.size)
        val stack = ArrayList<Int>()          // stack[d] = 深度 d 的最近一项下标
        for (i in toc.indices) {
            val e = toc[i]
            while (stack.size > e.depth) stack.removeAt(stack.size - 1)
            out.add(
                Row(
                    i, e.depth, e.page, e.frac, e.label,
                    kids = i + 1 < toc.size && toc[i + 1].depth > e.depth,
                    parents = ArrayList(stack),
                ),
            )
            while (stack.size <= e.depth) stack.add(0)
            stack[e.depth] = i
        }
        return out
    }

    /** 目录 + 书签合并（规则在 [TocMerge]，与 Mac `TOCMerge.swift` / web `tocMerge.ts` 同源）。 */
    private fun rows(): List<Row> {
        val base = tocRows()
        val bms = if (bmReady) bookmarks else emptyList()
        if (bms.isEmpty()) return base
        val slots = TocMerge.place(base.map { TocMerge.Row(it.depth, it.page) }, bms.map { it.page })
        val ins = HashMap<Int, MutableList<Row>>()
        for ((k, b) in bms.withIndex()) {
            val s = slots[k]
            val owner = if (s.owner >= 0) base[s.owner] else null
            val parents = if (owner != null) owner.parents + owner.i else emptyList()
            ins.getOrPut(s.insertBefore) { ArrayList() }
                .add(Row(-1, s.depth, b.page, b.frac, b.title, kids = false, parents = parents, bm = b))
        }
        val out = ArrayList<Row>(base.size + bms.size)
        for (i in base.indices) {
            ins[i]?.let { out.addAll(it) }
            out.add(base[i])
        }
        ins[base.size]?.let { out.addAll(it) }
        return out
    }

    /**
     * 当前章节：起点不晚于当前页的项里页码最大的那个，并列取先序靠后（更深一层）的。
     *
     * 不能简单取「最后一个 page <= curPage」——真实 PDF 的书签先序页码常常不单调（Mac 端
     * `TOCListView` 同款注释：整本书末尾挂两个空 destination 的项，一旦当成第 0 页，高亮就
     * 永远钉在最后一项）。取 argmax 对乱序书签同样免疫。
     */
    private fun currentIndex(rs: List<Row>): Int {
        var best = -1
        var bestPage = -1
        for (r in rs) {
            // 只认目录行：追踪回答的是「我在第几章」，跳到书签行上没有意义（同 Mac / web）
            if (r.bm != null || r.page < 0 || r.page > curPage) continue
            if (r.page >= bestPage) { bestPage = r.page; best = r.i }
        }
        return best
    }

    private fun rebuild() {
        tocTab.isSelected = tab == TAB_TOC
        libTab.isSelected = tab == TAB_LIB
        exTab.isSelected = tab == TAB_EX
        revTab.isSelected = tab == TAB_REVIEW
        paintTab(revTab, tab == TAB_REVIEW)
        paintTab(tocTab, tab == TAB_TOC)
        paintTab(libTab, tab == TAB_LIB)
        paintTab(exTab, tab == TAB_EX)
        layoutTabs()
        rebuildSubBar()
        bodyBox.removeAllViews()
        when (tab) {
            TAB_TOC -> buildToc()
            TAB_EX -> buildExercises()
            TAB_REVIEW -> buildReviews?.invoke(bodyBox) ?: buildLib()
            else -> buildLib()
        }
    }

    // ---------- 习题（`../docs/EXERCISE-PLAN.md §10.1`） ----------

    /**
     * 分组树：按 depth 就地还原（同目录那一页的做法），有下级的行带折叠箭头（默认收起，同 Mac 侧栏），
     * 当前那组高亮、它的上级自动展开。行尾是数（错题本那一支数的是错题）。
     */
    private fun buildExercises() {
        val rows = exGroups
        // 每行的上级（按 depth 还原）
        val parents = ArrayList<List<String>>(rows.size)
        val stack = ArrayList<String>()
        for (g in rows) {
            while (stack.size > g.depth) stack.removeAt(stack.size - 1)
            parents += ArrayList(stack)
            while (stack.size <= g.depth) stack.add("")
            stack[g.depth] = g.key
        }
        val curIdx = rows.indexOfFirst { it.key == exCurrent }
        if (curIdx >= 0) exExpanded.addAll(parents[curIdx])
        for ((i, g) in rows.withIndex()) {
            if (!parents[i].all { exExpanded.contains(it) }) continue
            val kids = i + 1 < rows.size && rows[i + 1].depth > g.depth
            bodyBox.addView(exRow(g, kids, i == curIdx), LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun exRow(g: com.xvan.unireader.shared.exercise.ExGroup, kids: Boolean, isCur: Boolean): LinearLayout =
        LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(g.depth * a.dp(14), 0, 0, 0)
            addView(
                if (kids) {
                    Ui.iconButton(a, R.drawable.ic_chevron_right, "展开/折叠", Ui.onVariant(a)) {
                        if (!exExpanded.remove(g.key)) exExpanded.add(g.key)
                        rebuild()
                    }.apply { rotation = if (exExpanded.contains(g.key)) 90f else 0f }
                } else {
                    View(a)
                },
                LinearLayout.LayoutParams(a.dp(30), a.dp(30)),
            )
            val label = TextView(a).apply {
                text = g.title
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (isCur) Ui.accent(a) else Ui.onSurface(a))
            }
            // 行尾「已做 / 共」（同 Mac 侧栏 `countCell`）；不显示进度的行（错题本那一支）只有题数
            val count = TextView(a).apply {
                text = g.done?.let { "$it/${g.count}" } ?: "${g.count}"
                g.done?.let { contentDescription = a.getString(R.string.ex_done_of, it, g.count) }
                fontFeatureSettings = "tnum"
                textSize = 12f
                setTextColor(if (isCur) Ui.accent(a) else Ui.onVariant(a))
            }
            val hit = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(a.dp(6), a.dp(9), a.dp(8), a.dp(9))
                val face = if (isCur) Ui.round(Ui.col(a, R.color.accent_container), Ui.RADIUS, a) else null
                background = Ui.rippleOver(a, face, Ui.RADIUS, Ui.onSurface(a))
                isClickable = true
                addView(label, LinearLayout.LayoutParams(0, -2, 1f))
                addView(count, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
                setOnClickListener {
                    onOpenExercises(g.key)
                    close()
                }
                val lp = onExercisesLongPress
                if (lp != null && g.key != "wrong") {
                    setOnLongClickListener {
                        lp(g.key)
                        true
                    }
                }
            }
            addView(hit, LinearLayout.LayoutParams(0, -2, 1f))
        }

    private fun buildToc() {
        // 「目录操作」（自建目录，模式1）在最上面
        onTocMenu?.let { menu ->
            bodyBox.addView(
                PadPanels.iconRow(a, R.drawable.ic_list, tocMenuLabel, tint = Ui.onSurface(a),
                    trailing = ImageView(a).apply {
                        setImageResource(R.drawable.ic_chevron_down)
                        imageTintList = ColorStateList.valueOf(Ui.onVariant(a))
                    }) { menu() },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        // 「添加书签」常驻在最上面：没目录的书也得能加（落点 = 当前视口顶，与 Mac ⌘D 同口径）
        bodyBox.addView(addBookmarkRow(), LinearLayout.LayoutParams(-1, -2))
        if (!tocReady && !bmReady) {
            bodyBox.addView(Ui.body(a, "本文档没有目录"))
            return
        }
        val rs = rows()
        val cur = currentIndex(rs)
        // 自动追踪：展开当前章节的祖先链（只增展开，不动用户手动折叠的其它分支）
        if (cur >= 0) rs.firstOrNull { it.bm == null && it.i == cur }?.let { expanded.addAll(it.parents) }
        // 🔴 **带书签的那些组也要自动展开一次**：书签是按页号挂进一级组的，而一级组默认收着——
        // 不展开的话「加完书签在目录里找不到」（2026-09-02 用户实测：485 条目录的书，加了一枚
        // 死活看不见，日志里 `收到书签 1 枚` 且 docId 对得上，就是被折叠挡住了）。
        // 只在**书签集变了**时展一次（键带条数），之后用户手动折叠仍然收得住。
        val key = "$bmDocId#${bookmarks.size}"
        if (bmReady && key != bmExpandedKey) {
            bmExpandedKey = key
            for (r in rs) if (r.bm != null) expanded.addAll(r.parents)
        }
        var curView: View? = null
        for (r in rs) {
            if (!r.parents.all { expanded.contains(it) }) continue
            val row = if (r.bm != null) bookmarkRow(r, r.bm) else tocRow(r, r.i == cur)
            bodyBox.addView(row, LinearLayout.LayoutParams(-1, -2))
            if (r.bm == null && r.i == cur) curView = row
        }
        // 展开后把当前章节滚到视野中间
        val target = curView ?: return
        scroll.post { scroll.smoothScrollTo(0, (target.top - scroll.height / 2).coerceAtLeast(0)) }
    }

    private fun tocRow(r: Row, isCur: Boolean): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(r.depth * a.dp(14), 0, 0, 0)
        // 折叠箭头：有子项才是按钮，没有也占同样宽度，标题才不会左右跳
        addView(
            if (r.kids) {
                Ui.iconButton(a, R.drawable.ic_chevron_right, "展开/折叠", Ui.onVariant(a)) {
                    if (!expanded.remove(r.i)) expanded.add(r.i)
                    rebuild()
                }.apply { rotation = if (expanded.contains(r.i)) 90f else 0f }
            } else {
                View(a)
            },
            LinearLayout.LayoutParams(a.dp(30), a.dp(30)),
        )
        val dead = r.page < 0
        val label = TextView(a).apply {
            text = r.label.ifEmpty { "—" }
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(if (isCur) Ui.accent(a) else if (dead) Ui.onVariant(a) else Ui.onSurface(a))
        }
        val pageNo = TextView(a).apply {
            // 坏书签留空而不是显示「1」：配合不可点表达「跳不过去」（同 Mac 端 TOCListView）
            text = if (dead) "" else "${r.page + 1}"
            textSize = 12f
            setTextColor(if (isCur) Ui.accent(a) else Ui.onVariant(a))
        }
        val hit = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(a.dp(6), a.dp(9), a.dp(8), a.dp(9))
            if (isCur) background = Ui.round(Ui.col(a, R.color.accent_container), Ui.RADIUS, a)
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pageNo, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
            if (!dead) {
                isClickable = true
                background = Ui.rippleOver(a, background, Ui.RADIUS, Ui.onSurface(a))
                setOnClickListener {
                    onJump(r.page, r.frac)
                    close()          // 跳完就收起，让出画布
                }
            }
            onTocLongPress?.let { lp ->
                isLongClickable = true
                setOnLongClickListener { lp(r.i); true }
            }
        }
        addView(hit, LinearLayout.LayoutParams(0, -2, 1f))
    }

    // ---------- 书签（`../docs/REQUIREMENTS.md §1.9`） ----------

    /** 顶上那条「添加书签」。名字必填 → 先弹输入框，输完才发请求。 */
    private fun addBookmarkRow(): View = PadPanels.iconRow(a, R.drawable.ic_bookmark, "添加书签",
        tint = Ui.onSurface(a)) {
        val edit = PadPanels.inputBox(a, "书签名字")
        Sheet(a).title("添加书签")
            .content(edit)
            .action("取消")
            .action("添加", primary = true) {
                val t = edit.text.toString().trim()
                if (t.isNotEmpty()) onAddBookmark(t)   // 名字必填：本端也守一遍
            }
            .show()
    }

    /**
     * 一行书签：缎带图标 + 名字 + 页码，行尾两枚键（改名 / 删除）。
     * 缩进与目录行同一套（挂在一级组下时 depth=1），于是它读起来就是那一组里的一项。
     */
    private fun bookmarkRow(r: Row, b: BookmarkItem): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(r.depth * a.dp(14), 0, 0, 0)
        // 纯标记，不可点（可点的是右边两枚键与整行）
        addView(
            ImageView(a).apply {
                setImageResource(R.drawable.ic_bookmark)
                imageTintList = ColorStateList.valueOf(Ui.col(a, R.color.bookmark))
                scaleType = ImageView.ScaleType.FIT_CENTER
                val p = a.dp(8)
                setPadding(p, p, p, p)
            },
            LinearLayout.LayoutParams(a.dp(30), a.dp(30)),
        )
        val label = TextView(a).apply {
            text = b.title
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Ui.onSurface(a))
        }
        val pageNo = TextView(a).apply {
            text = "${b.page + 1}"
            textSize = 12f
            setTextColor(Ui.onVariant(a))
        }
        val hit = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(a.dp(6), a.dp(9), a.dp(8), a.dp(9))
            isClickable = true
            background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.onSurface(a))
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pageNo, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
            setOnClickListener { onJump(b.page, b.frac); close() }
        }
        addView(hit, LinearLayout.LayoutParams(0, -2, 1f))
        addView(
            // 改名用 ic_text（草稿纸的「改名…」也是它，别为这一处新造图标）
            Ui.iconButton(a, R.drawable.ic_text, "重命名", Ui.onVariant(a)) { showRenameBookmark(b) },
            LinearLayout.LayoutParams(a.dp(30), a.dp(30)),
        )
        addView(
            Ui.iconButton(a, R.drawable.ic_close, "删除", Ui.onVariant(a)) { onDeleteBookmark(b.id) },
            LinearLayout.LayoutParams(a.dp(30), a.dp(30)),
        )
    }

    private fun showRenameBookmark(b: BookmarkItem) {
        val edit = PadPanels.inputBox(a, "书签名字").apply {
            setText(b.title)
            setSelection(text.length)
        }
        Sheet(a).title("重命名")
            .content(edit)
            .action("取消")
            .action("保存", primary = true) {
                val t = edit.text.toString().trim()
                if (t.isNotEmpty()) onRenameBookmark(b.id, t)
            }
            .show()
    }

    /** 书库里有哪几类（[LIB_DOCS] 恒有；其余宿主设过才有）+ 各自的条数 */
    private fun libCats(): List<Triple<Int, String, Int>> = buildList {
        add(Triple(LIB_DOCS, a.getString(R.string.lib_docs), lib.size))
        boards?.let { add(Triple(LIB_BOARDS, a.getString(R.string.lib_sub_boards), it.size)) }
        notes?.let { n -> add(Triple(LIB_NOTES, a.getString(R.string.lib_sub_notes), n.count { !it.isFolder })) }
        webPages?.let { add(Triple(LIB_WEB, a.getString(R.string.web_group), it.size)) }
    }

    /** 书库第二级页签那一排：只在「书库」页、且不止一类时显示 */
    private fun rebuildSubBar() {
        val cats = libCats()
        if (tab != TAB_LIB || cats.size < 2) {
            subBar.visibility = View.GONE
            return
        }
        if (cats.none { it.first == libSub }) libSub = LIB_DOCS
        subBar.visibility = View.VISIBLE
        subRow.removeAllViews()
        for ((i, c) in cats.withIndex()) {
            val (id, label, count) = c
            val on = id == libSub
            val fg = if (on) Ui.accent(a) else Ui.onSurface(a)
            val bg = if (on) Ui.col(a, R.color.accent_container) else Ui.container(a)
            subRow.addView(
                TextView(a).apply {
                    text = a.getString(R.string.lib_sub_label, label, count)
                    textSize = 13f
                    maxLines = 1
                    gravity = Gravity.CENTER
                    setTextColor(fg)
                    setPadding(a.dp(12), 0, a.dp(12), 0)
                    background = Ui.rippleOver(a, Ui.round(bg, Ui.PILL, a), Ui.PILL, fg)
                    isClickable = true
                    isSelected = on
                    setOnClickListener {
                        if (libSub != id) {
                            libSub = id
                            rebuild()
                            scroll.scrollTo(0, 0)
                        }
                    }
                },
                LinearLayout.LayoutParams(-2, a.dp(32)).apply { if (i > 0) marginStart = a.dp(6) },
            )
        }
    }

    private fun buildLib() {
        if (libCats().none { it.first == libSub }) libSub = LIB_DOCS
        when (libSub) {
            LIB_BOARDS -> buildBoards()
            LIB_NOTES -> buildNotes()
            LIB_WEB -> buildWebPages()
            else -> buildDocs()
        }
    }

    /**
     * 书库里的「文档」：有分组就分段（同 Mac 侧栏：未分组在前，其余按名字），每段标题点一下收起 / 展开
     * （与书库页共用一份收起状态，[docCollapsed]）；一个分组都没有 = 照旧一整段、没有标题。
     */
    private fun buildDocs() {
        statusView = null
        buildDocsHeader()
        if (lib.isEmpty()) {
            bodyBox.addView(Ui.body(a, "工作区里还没有文档"))
        }
        for ((n, sec) in DocGroups.sections(lib) { it.group }.withIndex()) {
            val (group, docs) = sec
            if (group != null) {
                val key = DocGroups.foldKey(group)
                val folded = key in docCollapsed
                val name = group.ifEmpty { a.getString(R.string.doc_ungrouped) }
                bodyBox.addView(
                    Ui.foldHeader(a, name, docs.size, folded, top = if (n == 0) 0 else 6) {
                        if (!docCollapsed.remove(key)) docCollapsed.add(key)
                        onDocFoldChanged(docCollapsed.toSet())
                        rebuild()
                    }.apply {
                        val lp = onGroupLongPress
                        if (lp != null && group.isNotEmpty()) setOnLongClickListener { lp(group); true }
                    },
                )
                if (folded) continue
            }
            for (d in docs) {
                val trailing = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (d.note.isNotEmpty()) {
                        addView(TextView(a).apply {
                            text = d.note
                            textSize = 11f
                            setTextColor(Ui.onVariant(a))
                        })
                    }
                    openBadge(d.open)?.let {
                        addView(it, LinearLayout.LayoutParams(-2, -2).apply { if (d.note.isNotEmpty()) marginStart = a.dp(6) })
                    }
                }
                bodyBox.addView(
                    libRow(d, trailing.takeIf { it.childCount > 0 }).apply {
                        val lp = onDocLongPress
                        if (lp != null) setOnLongClickListener { lp(d.id); true }
                    },
                )
            }
        }
        onAddPdf?.let { add ->
            bodyBox.addView(
                PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.lib_add_pdf)) {
                    close()
                    add()
                },
            )
        }
    }

    /**
     * 文档页的表头：工作区名 + 右边「添加 PDF」「更多」（宿主设了才有）+ 下一行状态（同步状态 / 离线副本，点一下 = 宿主处理）。
     * 2026-11-20 书库页去掉后它就是原来书库页顶上那一块。
     */
    private fun buildDocsHeader() {
        if (wsName.isEmpty() && onAddPdf == null && onLibMore == null) return
        bodyBox.addView(
            LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(a.dp(4), 0, 0, 0)
                addView(
                    TextView(a).apply {
                        text = wsName
                        textSize = 17f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(Ui.onSurface(a))
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                onAddPdf?.let { add ->
                    addView(Ui.iconButton(a, R.drawable.ic_plus, a.getString(R.string.lib_add_pdf), Ui.onSurface(a)) { close(); add() })
                }
                onLibMore?.let { more ->
                    addView(Ui.iconButton(a, R.drawable.ic_more, a.getString(R.string.lib_more), Ui.onSurface(a)) { more() })
                }
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        val s = libStatus ?: return
        bodyBox.addView(
            TextView(a).apply {
                text = s
                textSize = 13f
                setTextColor(Ui.onVariant(a))
                setPadding(a.dp(4), 0, a.dp(4), a.dp(6))
                onLibStatusClick?.let { click ->
                    isClickable = true
                    background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.onSurface(a))
                    setOnClickListener { click() }
                }
                statusView = this
            },
            LinearLayout.LayoutParams(-1, -2),
        )
    }

    /** 网页一类：每份一行（点开 / 右侧「更多」）+ 末尾「导入网页文件夹…」 */
    private fun buildWebPages() {
        val list = webPages ?: return
        if (list.isEmpty()) bodyBox.addView(Ui.body(a, a.getString(R.string.web_none_drawer)))
        for (w in list) {
            val trailing = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                openBadge(w.open)?.let { addView(it) }
                addView(Ui.iconButton(a, R.drawable.ic_more, a.getString(R.string.web_more), Ui.onVariant(a)) { onWebMore(w.id) })
            }
            bodyBox.addView(
                libRow(w, trailing, R.drawable.ic_globe) {
                    onOpenWeb(w.id)
                    close()
                },
            )
        }
        bodyBox.addView(
            PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.web_import)) {
                close()
                onImportWeb()
            },
        )
    }

    /** 笔记一类：按目录层级缩进，目录点一下展开 / 收起；笔记点开、右侧「更多」；末尾「新建」 */
    private fun buildNotes() {
        val list = notes ?: return
        var hideBelow = Int.MAX_VALUE   // 收起的目录：比它深的行都跳过
        for (n in list) {
            if (n.depth > hideBelow) continue
            hideBelow = Int.MAX_VALUE
            val collapsed = n.isFolder && n.path !in noteExpanded
            if (collapsed) hideBelow = n.depth
            val row = if (n.isFolder) {
                PadPanels.iconRow(
                    a, if (collapsed) R.drawable.ic_chevron_right else R.drawable.ic_chevron_down, n.title, Ui.onVariant(a),
                ) {
                    if (!noteExpanded.remove(n.path)) noteExpanded.add(n.path)
                    onNoteFoldChanged(noteExpanded.toSet())
                    rebuild()
                }
            } else {
                val trailing = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    openBadge(n.open)?.let { addView(it) }
                    if (!n.readOnly) {
                        addView(Ui.iconButton(a, R.drawable.ic_more, a.getString(R.string.md_more), Ui.onVariant(a)) {
                            onNoteMore(n.path)
                        })
                    }
                }
                PadPanels.iconRow(a, R.drawable.ic_note, n.title, Ui.onSurface(a), trailing) {
                    onOpenNote(n.path)
                    close()
                }
            }
            row.setPadding(row.paddingLeft + a.dp(16) * n.depth, row.paddingTop, row.paddingRight, row.paddingBottom)
            bodyBox.addView(row)
        }
        if (list.isEmpty()) bodyBox.addView(Ui.body(a, a.getString(R.string.md_none)))
        bodyBox.addView(
            PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.md_new)) {
                close()
                onAddNote()
            },
        )
        if (noteRefs.isNotEmpty()) {
            bodyBox.addView(Ui.tip(a, a.getString(R.string.md_refs_elsewhere, noteRefs.joinToString("、"))))
        }
    }

    /** 「已打开」小标（文档与画板两组共用） */
    private fun openBadge(open: Boolean): View? = if (!open) {
        null
    } else {
        TextView(a).apply {
            text = "已打开"
            textSize = 11f
            setTextColor(Ui.accent(a))
            setPadding(a.dp(7), a.dp(1), a.dp(7), a.dp(1))
            background = Ui.round(Ui.col(a, R.color.accent_container), Ui.PILL, a)
        }
    }

    /** 画板笔记一类：每篇一行（点开 / 右侧「更多」改名删除）+ 末尾「新建」 */
    private fun buildBoards() {
        val list = boards ?: return
        for (b in list) {
            val trailing = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                openBadge(b.open)?.let { addView(it) }
                if (boardMoreEnabled) {
                    addView(Ui.iconButton(a, R.drawable.ic_more, a.getString(R.string.board_more), Ui.onVariant(a)) {
                        onBoardMore(b.id)
                    })
                }
            }
            bodyBox.addView(
                libRow(b, trailing, R.drawable.ic_scratch) {
                    onOpenBoard(b.id)
                    close()
                },
            )
        }
        bodyBox.addView(
            PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.board_new)) {
                close()
                onAddBoard()
            },
        )
    }

    private fun libRow(
        d: LibItem,
        badge: View?,
        icon: Int = R.drawable.ic_doc,
        onClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.onSurface(a))
        setPadding(a.dp(8), a.dp(12), a.dp(8), a.dp(12))
        setOnClickListener {
            if (onClick != null) { onClick(); return@setOnClickListener }
            // 已打开的也照发：两模式的接收端都会自己识别并切过去，而不是重复开一份
            // （模式2 = Mac `openPadDoc`，见 `../docs/PROTOCOL.md §4.1`；模式1 = `openDoc` 切到那个标签页）
            onOpenDoc(d.id)
            close()
        }
        addView(
            ImageView(a).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(Ui.onVariant(a))
            },
            LinearLayout.LayoutParams(a.dp(20), a.dp(20)).apply { marginEnd = a.dp(12) },
        )
        addView(
            TextView(a).apply {
                text = d.title
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Ui.onSurface(a))
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        if (badge != null) addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = a.dp(8) })
    }

    private fun tabButton(text: String, icon: Int, onClick: () -> Unit): TextView = TextView(a).apply {
        this.text = text
        tag = text                      // 完整文字（窄排时没选中的页签只留图标，见 [layoutTabs]）
        contentDescription = text
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawablePadding = a.dp(6)
        setPadding(a.dp(12), a.dp(7), a.dp(14), a.dp(7))
        isClickable = true
        setOnClickListener { onClick() }
        paintTab(this, false)
    }

    /**
     * 页签一行排不下时（四个页签 + 关闭键，2026-11-26 用户：要滑动才看得到不好）：没选中的只留图标、选中的照旧图标 + 文字；
     * 排得下就全部带文字。按面板宽度现算，不靠滑动。
     */
    private fun layoutTabs() {
        val tabs = listOf(tocTab, libTab, exTab, revTab).filter { it.visibility == View.VISIBLE }
        val avail = panelW - a.dp(20) - a.dp(Ui.TOUCH) - a.dp(8) * (tabs.size - 1)
        fun fullW(v: TextView): Int {
            v.text = v.tag as String
            v.setPadding(a.dp(12), a.dp(7), a.dp(14), a.dp(7))
            v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            return v.measuredWidth
        }
        val compact = tabs.sumOf { fullW(it) } > avail
        for (v in tabs) {
            if (compact && !v.isSelected) {
                v.text = ""
                v.compoundDrawablePadding = 0
                v.setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7))
            } else {
                v.compoundDrawablePadding = a.dp(6)
            }
        }
    }

    private fun paintTab(v: TextView, on: Boolean) {
        val fg = if (on) Ui.col(a, R.color.on_accent) else Ui.onSurface(a)
        val bg = if (on) Ui.accent(a) else Ui.container(a)
        v.setTextColor(fg)
        v.compoundDrawableTintList = ColorStateList.valueOf(fg)
        v.background = Ui.rippleOver(a, Ui.round(bg, Ui.PILL, a), Ui.PILL, fg)
    }

    private fun Activity.dp(v: Int) = Ui.dp(this, v)
}
