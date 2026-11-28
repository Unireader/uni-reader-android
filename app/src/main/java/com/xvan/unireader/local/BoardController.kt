package com.xvan.unireader.local

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xvan.unireader.R
import com.xvan.unireader.local.store.BoardItem
import com.xvan.unireader.local.store.BoardNote
import com.xvan.unireader.local.store.BoardPage
import com.xvan.unireader.local.store.BoardPageSet
import com.xvan.unireader.local.store.Iso
import com.xvan.unireader.local.store.LibraryStore
import com.xvan.unireader.local.store.StoreQueue
import com.xvan.unireader.local.store.newBoardId
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.BoardPaging
import com.xvan.unireader.shared.NewBoardSheet
import com.xvan.unireader.shared.PadPanels
import com.xvan.unireader.shared.Pen
import com.xvan.unireader.shared.Pt3
import com.xvan.unireader.shared.ScratchCanvas
import com.xvan.unireader.shared.ScratchGeom
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Stroke
import com.xvan.unireader.shared.Ui
import com.xvan.unireader.shared.Ui.setActive
import com.xvan.unireader.shared.setTextIfChanged
import com.xvan.unireader.shared.showAlert
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import org.json.JSONObject

/**
 * 模式1 的画板笔记（`../docs/BOARD-NOTE-PLAN.md §5`）：`ScratchCanvas`（几何/输入/渲染）↔ `LibraryStore`
 * 的 `board_note` / `board_item` / `board_page` 三张表。照 [ScratchController] 写，差别只在：
 *
 * - **整页就是这张纸**：画板标签激活时画布铺满内容区，没有「关闭」、没有页面底图、没有图钉；
 * - 读写换成 board_note / board_item：笔迹落 kind=1（payload 与草稿纸 kind=4 同一份 JSON 但**不写 padId**，
 *   x/y/w/h = 包围盒），改纸样 / 改名写 board_note 并更新 updated_at；
 * - 图片（kind=2）从 `<工作区>/Images/<sha>.<ext>` 读来显示，**本轮只显示不编辑**（与平板一致）。
 *
 * **分页画板（v17，§9）**：有 `board_page` 行就是分页。画布上一律是画布坐标（页按布局契约竖排），
 * 条目落库时按「第一个点 / 矩形上沿落在哪页」换成**页内坐标** + payload `page`（换算只在 [BoardPageSet]）。
 * 插页 / 删页 / 改尺寸只写 `board_page`（删页连同页上的条目删行），写完**重读**一遍——库里的页内坐标不变，
 * 重读时按新布局换算，受影响的条目自然就挪到了新位置，一行没变的条目都不重写（同 Mac 的纪律）。
 * 本端画板没有撤销栈（Mac 那边改结构后清栈），所以这里不涉及。
 *
 * 数据纪律同 [ScratchController]：写库全走 [StoreQueue]，回主线程先核对「还是不是这一篇」；
 * 落笔乐观落地，写失败才撤掉并重读；擦除收尾一次 reconcile。
 * 视口不落库不上线，打开一律回画布原点 / 分页停在第一页顶（三端契约）。
 */
class BoardController(
    private val a: Activity,
    /**
     * 题目草稿纸（`../docs/EXERCISE-PLAN.md §29`，习题页上盖着的那张，同 Mac `ExerciseScratchHost`）：一道题一篇画板，
     * id = 题目 id、`group_name` = [LibraryStore.EXERCISE_SCRATCH_GROUP]。这一份控制栏没有「画板列表」、多一颗「关闭」；
     * 名字固定显示 [exerciseTitle]、不能改名；永远是无限画布；`board_note` 那一行等第一笔 / 第一张图 / 改纸样时才建。
     */
    val exercise: Boolean = false,
) {

    companion object {
        const val TAG = "UniReader/Board"

        /** 卡顿排查打点（与画布的逐帧汇总同一个标签） */
        const val PERF = "UniReader/BoardPerf"

        /** 图片文件的扩展名兜底顺序（`image` 表没登记时逐个试；同 Mac `ImageAssets.passthroughExts`） */
        val IMAGE_EXTS = listOf("png", "jpg", "gif", "webp", "jpeg")

        /** 看到倒数第几页起提前加页 */
        const val AUTO_AHEAD = 2

        /** 提前加页一次加几页 */
        const val AUTO_BATCH = 2

        /**
         * 新建一篇画板（书库页 / 阅读界面共用）：写 `board_note`，分页再写初始页（sort_key 1…N，整本同尺寸同背景）。
         * 在队列线程上调；一个事务，失败什么都不留。
         */
        fun createBoard(s: LibraryStore, b: BoardNote, spec: NewBoardSheet.Spec?) {
            s.transaction {
                s.upsertBoard(b)
                if (spec != null && spec.paged) {
                    val n = spec.count.coerceIn(BoardPaging.MIN_PAGES, BoardPaging.MAX_PAGES)
                    for (i in 0 until n) {
                        s.upsertBoardPage(
                            BoardPage(
                                id = newBoardId(), boardId = b.id, sortKey = (i + 1).toDouble(),
                                width = spec.w.toDouble(), height = spec.h.toDouble(),
                                template = BoardPaging.templateRaw(spec.template),
                                createdAt = b.createdAt, updatedAt = b.createdAt,
                            ),
                        )
                    }
                }
            }
        }
    }

    val canvas = ScratchCanvas(a)

    /** 浮在画板上的工具条（ReaderActivity 加进 root、贴 chrome 下方居中；画板标签激活时才 VISIBLE） */
    val barView: View

    /** 宿主给：当前工具快照（笔 / 橡皮 / 尺子；每次落笔现取） */
    var toolsProvider: (() -> ScratchCanvas.Tools?)? = null

    /** 工具条最左那颗键：画板笔记列表（宿主接：切换 / 新建） */
    var onBoardList: (() -> Unit)? = null

    /** 题目草稿纸：工具条上显示的名字（「草稿纸 · 第 3 题」） */
    var exerciseTitle: String = ""
        set(v) { field = v; updateBar() }

    /** 题目草稿纸：关闭键（宿主把它收起来） */
    var onExerciseClose: (() -> Unit)? = null

    /** 标题 / 纸样写库成功后回调（宿主刷新标签页标题、抽屉列表） */
    var onBoardChanged: ((BoardNote) -> Unit)? = null

    /**
     * 控制栏显隐变了（开 / 关画板）→ 宿主刷新工具栏。控制栏的每颗键由宿主交给 `Toolbox` 摆放，
     * [barView] 本身不再上屏，它的 visibility 只当「这些键此刻能不能用」的信号。
     */
    var onBarShown: (() -> Unit)? = null

    private var queue: StoreQueue? = null
    private var workspace: File? = null

    /** 当前开着的那篇；null = 没开（画板标签没激活） */
    var board: BoardNote? = null
        private set

    /** 当前这篇的页（界面上显示的那份；空 = 无限画布）。落库换算、判「哪页有内容」都以它为准 */
    private var pageSet: BoardPageSet = BoardPageSet.NONE

    /** 页结构每重读一次 +1：落笔排队期间页变了，收尾时要按新布局重读一遍笔迹（见 [commitInk]） */
    private var layoutGen = 0

    private val barName: TextView
    private val barZoom: TextView
    private val barPage: TextView
    private val mapBtn: ImageButton
    private val pagesBtn: ImageButton

    init {
        canvas.visibility = View.GONE
        canvas.emptyHintTitle = a.getString(R.string.board_empty_hint)
        canvas.pullHintText = a.getString(R.string.board_pull_hint)
        canvas.onStrokeEnd = { pen, pts ->
            val t0 = System.nanoTime()
            pushUndo(); commitInk(pen, pts); maybeAutoAppend()
            val ms = (System.nanoTime() - t0) / 1e6
            if (ms > 2) Log.i(PERF, "收笔主线程 ${"%.1f".format(ms)}ms（撤销快照 + 乐观落地 + 提前加页判断）")
        }
        canvas.onEraseBegin = { before -> pushUndo(before); eraseBefore = before; eraseApplyGen = applyGen }
        canvas.onEraseFinish = { snapshot -> commitErase(snapshot) }
        // 框选生效时画布上已经是新位置：撤销要的是改之前的那份 = 现状里把改过的几条换回 before
        canvas.onLassoEdit = { e ->
            val back = e.before.associateBy { it.id }
            pushUndo(canvas.strokeList().map { back[it.id] ?: it })
            if (e.after.isNotEmpty()) commitLassoEdit(e.after)
            if (e.picsAfter.isNotEmpty()) commitPicEdit(e.picsAfter)
        }
        // 图片（模式1）：跟笔迹一起被框选挪 / 缩放；长按一张 → 看大图 / 删除（同 Mac 双击看大图、右键删）
        canvas.picsEditable = true
        canvas.onPicLongPress = { p -> showPicMenu(p) }
        canvas.onViewportChanged = { updateBar(); scheduleViewportSave(); maybeAutoAppend() }
        canvas.onPullAddPage = { appendPages(1) }
        // 在页上长按弹页菜单 2026-11-27 去掉（用户：容易误触）；页操作只走工具条的「页面」键
        canvas.tools = { toolsProvider?.invoke() }
        canvas.picSource = ScratchCanvas.BoardPicSource { key, cb -> loadImage(key, cb) }

        // 工具条：与草稿纸同款悬浮胶囊（对比度同 handoff §7.2：不透明 surface + outline 描边）
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.round(Ui.surface(a), Ui.PILL, a, Ui.outline(a))
            val h = Ui.dp(a, 2)
            setPadding(Ui.dp(a, 6), h, Ui.dp(a, 6), h)
        }
        val on = Ui.onSurface(a)
        row.addView(Ui.iconButton(a, R.drawable.ic_list, a.getString(R.string.board_list), on) { onBoardList?.invoke() }.apply {
            if (exercise) visibility = View.GONE   // 题目草稿纸没有列表可开
        })
        barName = Ui.title(a, "", 14f).apply {
            maxLines = 1
            setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0)
        }
        row.addView(barName)
        // 分页：页码读数（「第 i / N 页」，字号区分层级，颜色照常 onSurface）
        barPage = Ui.body(a, "", variant = false).apply {
            textSize = 12f
            setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0)
            visibility = View.GONE
        }
        row.addView(barPage)
        row.addView(Ui.iconButton(a, R.drawable.ic_scope, "回中", on) { canvas.recenter() })
        row.addView(Ui.iconButton(a, R.drawable.ic_fit, "适应内容", on) { canvas.fitContent() })
        mapBtn = Ui.iconButton(a, R.drawable.ic_map, "缩略图", on) {
            canvas.minimapOn = !canvas.minimapOn
            updateBar()
        }
        row.addView(mapBtn)
        // 分页：「页面」弹层（插页 / 删页 / 背景 / 多选 / 整本尺寸）
        pagesBtn = Ui.iconButton(a, R.drawable.ic_doc, a.getString(R.string.board_pages), on) { showPagesPanel() }
        pagesBtn.visibility = View.GONE
        row.addView(pagesBtn)
        row.addView(Ui.iconButton(a, R.drawable.ic_paper, "纸样", on) { showPaperPanel() })
        barZoom = Ui.body(a, "", variant = false).apply {
            textSize = 12f
            setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0)
        }
        row.addView(barZoom)
        if (exercise) row.addView(Ui.iconButton(a, R.drawable.ic_close, a.getString(R.string.ex_scratch_close), on) { onExerciseClose?.invoke() })
        barView = row
        barView.visibility = View.GONE
    }

    /** 题目草稿纸：库里还没有这一行就先建（`board_item` 的外键要它）。队列线程上调。 */
    private fun ensureRow(s: LibraryStore, b: BoardNote) {
        if (exercise && s.board(b.id) == null) s.upsertBoard(b)
    }

    /** 切工作区 / 开库之后绑一次（[q] = null 表示工作区关了） */
    fun bind(q: StoreQueue?, ws: File?) {
        queue = q
        workspace = ws
        if (q == null) close()
    }

    fun displayName(b: BoardNote): String = b.title.ifEmpty { a.getString(R.string.board_untitled) }

    // ---------- 开 / 关 ----------

    /**
     * 打开一篇（画板标签激活时调）：先按手上的行 + 页立刻铺纸（分页按页宽适配、停在首页顶；无限画布回中），
     * 再在队列上读笔迹 + 图片 + 记「最近打开」。[pages] 由宿主与画板行一起读好（分页的首屏不闪一下无限画布）。
     * 已经开着同一篇就只把画布显示出来（切回标签页不回中——视口是这一篇在本机的状态）。
     */
    fun open(b: BoardNote, pages: List<BoardPage>) {
        val q = queue ?: return
        val same = board?.id == b.id
        if (!same) { undoStack.clear(); redoStack.clear(); writesInFlight = 0; staleDeferred = false }   // 撤销栈属于「这一篇」
        board = b
        canvas.setPaper(b.bg, b.pattern)
        canvas.visibility = View.VISIBLE
        barView.visibility = View.VISIBLE
        onBarShown?.invoke()
        if (same) { updateBar(); return }
        applyPages(BoardPageSet(pages))
        canvas.setPics(emptyList())
        // 存过视口就回到离开那一刻（「记住上次滚动位置」），没存过才回中 / 首页顶（老规矩）
        val restore = floatArrayOf(b.viewportX.toFloat(), b.viewportY.toFloat(), b.viewportZoom.toFloat())
        canvas.openSession(restore)
        updateBar()
        Log.i(TAG, "打开画板 ${b.id.take(8)}《${b.title}》页数=${pages.size}")
        val id = b.id
        val ps = pageSet
        val tOpen = android.os.SystemClock.uptimeMillis()
        q.submit("读画板 ${id.take(8)}", { s ->
            val tStart = android.os.SystemClock.uptimeMillis()
            runCatching { s.touchBoardOpened(id) }.onFailure { Log.w(TAG, "记最近打开失败", it) }
            val c = readContents(s, id, ps)
            Log.i(TAG, "读画板 排队 ${tStart - tOpen}ms，记最近 + 读库解析 ${android.os.SystemClock.uptimeMillis() - tStart}ms")
            c
        }, { c ->
            if (board?.id != id) return@submit   // 排队期间换了一篇 / 关了
            val tApply = android.os.SystemClock.uptimeMillis()
            applyContents(c)
            val now = android.os.SystemClock.uptimeMillis()
            Log.i(TAG, "画板 ${id.take(8)} 笔迹 ${c.strokes.size} 条（${c.strokes.sumOf { it.pts.size }} 点），" +
                "图片 ${c.pics.size} 张；上屏 ${now - tApply}ms，从打开起共 ${now - tOpen}ms")
        })
    }

    /** 退到背景中（[park] 过、还没 [resume]）：画布藏着，这一篇的数据、视口、撤销栈都还在 */
    var parked = false
        private set

    /** 退到背景期间别处改了这一篇（服务器拉到的改动）：切回来补读一遍 */
    private var staleWhileParked = false

    /**
     * 切到别的标签页（2026-11-28 起切标签不销毁，宿主最多留 3 份）：只藏起来，笔迹 / 图片 / 页 / 视口 / 撤销栈原样留着，
     * 分块位图只留视口里那几块（[ScratchCanvas.trimForBackground]）。在飞的写库照常收尾（回调核对的是 [board]，仍是这一篇）。
     */
    fun park() {
        if (board == null || parked) return
        flushViewportSave()
        parked = true
        canvas.visibility = View.GONE
        barView.visibility = View.GONE
        onBarShown?.invoke()
        canvas.trimForBackground()
    }

    /** 切回来：直接显示（不读库），缺的块按需补画；退到背景期间别处改过就补读一遍。没开着 = false */
    fun resume(): Boolean {
        if (board == null) return false
        parked = false
        canvas.visibility = View.VISIBLE
        barView.visibility = View.VISIBLE
        onBarShown?.invoke()
        updateBar()
        if (staleWhileParked) {
            staleWhileParked = false
            Log.i(TAG, "画板 ${board?.id?.take(8)} 退到背景期间别处改过：补读")
            reloadFromRemote()
        }
        return true
    }

    /** 宿主：别处改了画板、而这一篇此刻在背景里 → 记下，切回来再读（[resume]） */
    fun markStale() {
        if (board != null) staleWhileParked = true
    }

    /** 收起并放掉这一篇（关掉画板标签 / 保活名额让给别的画板 / 关工作区）。离开前把节流中的视口立即写一次，别等 0.6s */
    fun close() {
        if (board == null) return
        parked = false
        staleWhileParked = false
        flushViewportSave()
        writesInFlight = 0
        staleDeferred = false
        board = null
        canvas.visibility = View.GONE
        barView.visibility = View.GONE
        onBarShown?.invoke()
        canvas.setPics(emptyList())
        canvas.setStrokes(emptyList())
        applyPages(BoardPageSet.NONE)
        // 2026-11-28 内存审计：撤销栈（每步一份整表引用）与几何缓存原先要等下次打开别的画板才清
        undoStack.clear()
        redoStack.clear()
        eraseBefore = null
        canvas.releaseAll()
    }

    // ---------- 视口持久化（「记住上次滚动位置」，节流到停手 0.6s 后一次） ----------

    private var viewportSaveWork: Runnable? = null

    private fun scheduleViewportSave() {
        val work = viewportSaveWork
        if (work != null) canvas.removeCallbacks(work)
        val next = Runnable { flushViewportSave() }
        viewportSaveWork = next
        canvas.postDelayed(next, 600)
    }

    /** 立即写一次（[close] 与宿主 `onPause` 都调，进程随时可能被杀，别等节流的 0.6s） */
    fun flushViewportSave() {
        viewportSaveWork?.let { canvas.removeCallbacks(it) }
        viewportSaveWork = null
        val q = queue ?: return
        val id = board?.id ?: return
        val v = canvas.currentViewport()
        q.submit("存画板视口 ${id.take(8)}") { s ->
            runCatching { s.saveBoardViewport(id, v[0].toDouble(), v[1].toDouble(), v[2].toDouble()) }
                .onFailure { Log.w(TAG, "存视口失败", it) }
        }
    }

    /** 宿主在别处（书库 / 抽屉）改了名或删掉了当前这篇：跟着库走 */
    fun applyExternal(b: BoardNote?) {
        val cur = board ?: return
        if (b == null) { close(); return }
        if (b.id != cur.id) return
        board = b
        canvas.setPaper(b.bg, b.pattern)
        updateBar()
    }

    /**
     * 开着服务器工作区时别的设备改了画板（行已经在库队列上写进库，`../docs/SERVER-MODE-PLAN.md §13.13`）：
     * 这一篇的页、笔迹、图片整篇重读（排在同一条队列上，读到的是应用之后的状态）。页没变就不重排页（视口不动）。
     * 这一篇被别处删了 → 留着眼前这份，不替用户关。撤销栈清空（快照对不上库了）。
     */
    fun reloadFromRemote(fromRemote: Boolean = true) {
        val q = queue ?: return
        val b = board ?: return
        q.submit("别处改了画板，重读 ${b.id.take(8)}", { s ->
            val ps = BoardPageSet(s.boardPages(b.id))
            Triple(s.board(b.id), ps, readContents(s, b.id, ps))
        }, { (row, ps, c) ->
            if (board?.id != b.id || row == null) return@submit
            if (staleNow("别处改了")) return@submit
            board = row
            canvas.setPaper(row.bg, row.pattern)
            if (ps.pages != pageSet.pages) applyPages(ps)
            applyContents(c, "别处改了")
            if (fromRemote) {   // 别处改了的快照对不上：撤销栈清空；本机写完补的那次重读不动栈
                undoStack.clear()
                redoStack.clear()
            }
            updateBar()
        })
    }

    // ---------- 读内容（队列线程）/ 上屏（主线程） ----------

    private class Contents(
        val pages: BoardPageSet,
        val strokes: List<Stroke>,
        val pics: List<ScratchCanvas.BoardPic>,
        val exts: Map<String, String>,
    )

    /** 按 [ps] 把一篇的笔迹与图片读成画布坐标（队列线程） */
    private fun readContents(s: LibraryStore, id: String, ps: BoardPageSet): Contents {
        val t0 = android.os.SystemClock.uptimeMillis()
        val items = s.boardItems(id)
        val t1 = android.os.SystemClock.uptimeMillis()
        val exts = HashMap<String, String>()
        val pics = items.filter { it.kind == BoardItem.KIND_IMAGE }.mapNotNull { it.toPic(ps) }
        for (p in pics) if (p.key !in exts) s.imageExt(p.key)?.let { exts[p.key] = it }
        val t2 = android.os.SystemClock.uptimeMillis()
        val strokes = s.boardStrokesOf(id, items, ps)
        val t3 = android.os.SystemClock.uptimeMillis()
        Log.i(TAG, "读画板内容：board_item ${items.size} 行 ${t1 - t0}ms，图片 ${t2 - t1}ms，" +
            "笔迹解析 ${t3 - t2}ms")
        return Contents(ps, strokes, pics, exts)
    }

    private fun applyContents(c: Contents, tag: String = "整篇重读") {
        if (staleNow(tag)) return
        imageExts.clear()
        imageExts.putAll(c.exts)
        applyStrokes(tag, c.strokes)
        canvas.setPics(c.pics)
        updateBar()
    }

    /** 换一份页：画布按新布局排页（分页 ↔ 无限的切换由画布自己重新摆放） */
    private fun applyPages(ps: BoardPageSet, append: Boolean = false) {
        pageSet = ps
        if (!append) layoutGen++   // 只在末尾追加：前面的页没挪，排队中的落笔归页仍然对
        val t = IntArray(ps.pages.size) { BoardPaging.templateCode(ps.pages[it].template) }
        canvas.setPages(ps.layout.width, ps.layout.height, t)
    }

    // ---------- 图片（只显示不编辑） ----------

    /** sha → 扩展名（开画板时从 `image` 表查好；查不到的按 [IMAGE_EXTS] 逐个试） */
    private val imageExts = HashMap<String, String>()

    /**
     * kind=2 条目 → 画布上的一张图。payload `{image, caption, source[, page]}`，位置在 x/y/w/h 列；
     * 带 `page` 的是页内坐标，加上那页的左上角；那页不在（孤儿）→ 不显示（同 Mac `BoardImage(item:origin:)`）。
     */
    private fun BoardItem.toPic(ps: BoardPageSet): ScratchCanvas.BoardPic? {
        val o = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        } ?: return null
        val sha = o.optString("image")
        if (sha.isEmpty() || w <= 0 || h <= 0) return null
        var dx = 0f
        var dy = 0f
        val pg = o.optString("page")
        if (pg.isNotEmpty()) {
            val r = ps.originOf(pg) ?: return null
            dx = r.ox; dy = r.oy
        }
        return ScratchCanvas.BoardPic(id, sha, x.toFloat() + dx, y.toFloat() + dy, w.toFloat(), h.toFloat())
    }

    /** 从 `<工作区>/Images/<sha>.<ext>` 读图（后台线程；慢卷上读文件 + 解码都不该在主线程） */
    private fun loadImage(sha: String, cb: (android.graphics.Bitmap?) -> Unit) {
        val ws = workspace ?: run { cb(null); return }
        val known = imageExts[sha]
        Bg.submit("读画板图片 ${sha.take(8)}") {
            val dir = File(ws, "Images")
            val exts = (listOfNotNull(known) + IMAGE_EXTS).distinct()
            val f = exts.map { File(dir, "$sha.$it") }.firstOrNull { it.isFile }
            val bmp = f?.let { runCatching { ScratchCanvas.decodePic(it.readBytes()) }.getOrNull() }
            if (bmp == null) Log.w(TAG, "画板图片读不到 ${sha.take(8)}（${f?.name ?: "文件不在 Images/ 里"}）")
            cb(bmp)
        }
    }

    // ---------- 纸样面板（底纹三选一 + 纸色六选一 + 改名） ----------

    fun showPaperPanel() {
        val b = board ?: return
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        val sheet = Sheet(a).title(displayName(b))

        // 分页画板的页底是纸色、背景走页模板，无限画布的底纹在这里没有意义
        if (!pageSet.paged) {
            root.addView(Ui.groupTitle(a, "底纹", top = 0))
            for ((key, label) in ScratchController.PATTERN_LABELS) {
                root.addView(optionRow(label, b.pattern == key) {
                    setPaper(bg = null, pattern = key)
                    dlg?.dismiss()
                })
            }
        }

        root.addView(Ui.groupTitle(a, "纸色", top = if (pageSet.paged) 0 else 16))
        val swatches = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        for ((name, css) in ScratchController.PALETTE) {
            val cur = ScratchController.sameColor(b.bg, css)
            val c = ScratchGeom.parseCssRgba(css)!!
            val v = View(a).apply {
                background = Ui.round(
                    Color.argb(c[3], c[0], c[1], c[2]), 8, a,
                    if (cur) Ui.accent(a) else Ui.outline(a),
                )
                contentDescription = name
                isClickable = true
                setOnClickListener {
                    setPaper(bg = css, pattern = null)
                    dlg?.dismiss()
                }
            }
            swatches.addView(v, LinearLayout.LayoutParams(Ui.dp(a, 36), Ui.dp(a, 36)).apply {
                marginEnd = Ui.dp(a, 10)
            })
        }
        root.addView(swatches)

        if (!exercise) root.addView(Ui.groupTitle(a, "管理"))
        if (!exercise) root.addView(
            PadPanels.iconRow(a, R.drawable.ic_text, a.getString(R.string.board_rename)) {
                dlg?.dismiss()
                showRename()
            },
        )

        sheet.content(root)
        sheet.action(a.getString(R.string.common_done), primary = true)
        dlg = sheet.show()
    }

    private fun optionRow(label: String, cur: Boolean, onClick: () -> Unit): View =
        LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.onSurface(a))
            setPadding(Ui.dp(a, 8), Ui.dp(a, 12), Ui.dp(a, 8), Ui.dp(a, 12))
            setOnClickListener { onClick() }
            addView(
                TextView(a).apply {
                    text = label
                    textSize = 15f
                    setTextColor(Ui.onSurface(a))
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            if (cur) {
                addView(
                    ImageView(a).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(Ui.accent(a))
                    },
                    LinearLayout.LayoutParams(Ui.dp(a, 18), Ui.dp(a, 18)),
                )
            }
        }

    private fun showRename() {
        val b = board ?: return
        val edit = PadPanels.inputBox(a, a.getString(R.string.board_name_hint)).apply {
            setText(b.title)
            setSelection(text.length)
        }
        Sheet(a).title(a.getString(R.string.board_rename_title))
            .content(edit)
            .action(a.getString(R.string.common_cancel))
            .action(a.getString(R.string.common_save), primary = true) { rename(edit.text.toString().trim()) }
            .show()
    }

    // ---------- 页面弹层（分页画板：当前页 = 视口中心所在页） ----------

    /** [at] = 哪一页（长按在那页上）；null = 视口中心那页（工具条「页面」键） */
    fun showPagesPanel(at: Int? = null) {
        if (!pageSet.paged) return
        val pages = pageSet.pages
        val i = (at ?: canvas.currentPageIndex()).coerceIn(0, pages.size - 1)
        val cur = pages[i]
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null

        root.addView(Ui.groupTitle(a, a.getString(R.string.board_this_page, i + 1), top = 0))
        root.addView(PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.board_insert_before)) {
            dlg?.dismiss(); insertPage(cur.id, after = false)
        })
        root.addView(PadPanels.iconRow(a, R.drawable.ic_plus, a.getString(R.string.board_insert_after)) {
            dlg?.dismiss(); insertPage(cur.id, after = true)
        })
        root.addView(PadPanels.iconRow(a, R.drawable.ic_paper, a.getString(R.string.board_page_background)) {
            dlg?.dismiss(); pickTemplate(a.getString(R.string.board_page_bg_current, i + 1), setOf(cur.id))
        })
        root.addView(
            PadPanels.iconRow(a, R.drawable.ic_delete, a.getString(R.string.board_delete_page), Ui.col(a, R.color.danger)) {
                dlg?.dismiss(); confirmDeletePages(setOf(i))
            },
        )

        root.addView(Ui.groupTitle(a, a.getString(R.string.board_pages)))
        root.addView(PadPanels.iconRow(a, R.drawable.ic_paper, a.getString(R.string.board_all_pages_bg)) {
            dlg?.dismiss(); pickTemplate(a.getString(R.string.board_all_pages_bg), pages.map { it.id }.toSet())
        })
        root.addView(PadPanels.iconRow(a, R.drawable.ic_list, a.getString(R.string.board_select_pages)) {
            dlg?.dismiss(); showSelectPages()
        })
        root.addView(PadPanels.iconRow(a, R.drawable.ic_doc, a.getString(R.string.board_page_size_all)) {
            dlg?.dismiss(); showPageSize()
        })

        dlg = Sheet(a).title(a.getString(R.string.board_pages))
            .content(root)
            .action(a.getString(R.string.common_done), primary = true)
            .show()
    }

    /** 背景模板六选一（[ids] 这几页一起改；它们现在都是同一个模板时打勾） */
    private fun pickTemplate(title: String, ids: Set<String>) {
        val cur = pageSet.pages.filter { it.id in ids }.map { BoardPaging.templateCode(it.template) }.toSet()
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        NewBoardSheet.templateLabels(a).forEachIndexed { t, label ->
            root.addView(optionRow(label, cur.size == 1 && t in cur) {
                dlg?.dismiss(); setTemplates(ids, t)
            })
        }
        dlg = Sheet(a).title(title).content(root).action(a.getString(R.string.common_cancel)).show()
    }

    /** 多选页：勾几页 → 一起设背景 / 一起删除（同 Mac 页面弹层的页列表多选） */
    private fun showSelectPages() {
        val pages = pageSet.pages
        if (pages.isEmpty()) return
        val labels = NewBoardSheet.templateLabels(a)
        val chosen = LinkedHashSet<Int>()
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        pages.forEachIndexed { i, p ->
            val label = a.getString(R.string.board_this_page, i + 1) + " · " +
                labels.getOrElse(BoardPaging.templateCode(p.template)) { labels[0] }
            root.addView(
                CheckBox(a).apply {
                    text = label
                    textSize = 15f
                    setTextColor(Ui.onSurface(a))
                    setPadding(Ui.dp(a, 8), Ui.dp(a, 8), Ui.dp(a, 8), Ui.dp(a, 8))
                    setOnCheckedChangeListener { _, on -> if (on) chosen.add(i) else chosen.remove(i) }
                },
            )
        }
        Sheet(a).title(a.getString(R.string.board_select_pages))
            .content(root)
            .action(a.getString(R.string.common_cancel))
            .action(a.getString(R.string.common_delete)) {
                if (chosen.isNotEmpty()) confirmDeletePages(chosen.toSet())
            }
            .action(a.getString(R.string.board_background), primary = true) {
                if (chosen.isEmpty()) return@action
                val ids = chosen.mapNotNull { pages.getOrNull(it)?.id }.toSet()
                pickTemplate(a.getString(R.string.board_selected_n, ids.size), ids)
            }
            .show()
    }

    /** 整本页面大小：四个预设 + 横竖（当前尺寸对得上哪个预设就亮哪个） */
    private fun showPageSize() {
        val l = pageSet.layout
        val scr = NewBoardSheet.screenDp(a)
        var size = -1
        var landscape = l.width > l.height
        for (k in 0..3) {
            for (land in listOf(false, true)) {
                val wh = BoardPaging.pageSize(k, land, scr[0], scr[1])
                if (abs(wh[0] - l.width) < 0.5f && abs(wh[1] - l.height) < 0.5f && size < 0) {
                    size = k; landscape = land
                }
            }
        }
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val sizeRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = ArrayList<TextView>()
        lateinit var sync: () -> Unit
        NewBoardSheet.sizeLabels(a).forEachIndexed { k, label ->
            val b = PadPanels.segButton(a, label) { size = k; sync() }
            btns.add(b)
            sizeRow.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (k < 3) marginEnd = Ui.dp(a, 8) })
        }
        root.addView(sizeRow)
        val orientRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(a, 8), 0, 0)
        }
        val port = PadPanels.segButton(a, a.getString(R.string.board_portrait)) { landscape = false; sync() }
        val land = PadPanels.segButton(a, a.getString(R.string.board_landscape)) { landscape = true; sync() }
        orientRow.addView(port, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = Ui.dp(a, 8) })
        orientRow.addView(land, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(orientRow)
        sync = {
            btns.forEachIndexed { k, b -> PadPanels.setSegActive(a, b, k == size) }
            PadPanels.setSegActive(a, port, !landscape)
            PadPanels.setSegActive(a, land, landscape)
        }
        sync()
        Sheet(a).title(a.getString(R.string.board_page_size_all))
            .content(root)
            .action(a.getString(R.string.common_cancel))
            .action(a.getString(R.string.common_done), primary = true) {
                val k = if (size < 0) BoardPaging.SIZE_A4 else size
                val wh = BoardPaging.pageSize(k, landscape, scr[0], scr[1])
                setPageSize(wh[0].toDouble(), wh[1].toDouble())
            }
            .show()
    }

    /** 删页：至少留一页；页上有内容先问一句（没内容直接删，同 Mac `confirmDeletePages`） */
    private fun confirmDeletePages(indices: Set<Int>) {
        val pages = pageSet.pages
        val del = indices.filter { it in pages.indices }.toSet()
        if (del.isEmpty()) return
        if (del.size >= pages.size) {
            a.showAlert(a.getString(R.string.board_pages), a.getString(R.string.board_keep_one_page))
            return
        }
        val l = pageSet.layout
        val hasContent = canvas.strokeList().any { s -> s.pts.isNotEmpty() && l.indexForY(s.pts[0].y) in del } ||
            canvas.picList().any { p -> l.indexForY(p.y) in del }
        val ids = del.map { pages[it].id }.toSet()
        if (!hasContent) { deletePages(ids); return }
        Sheet(a)
            .title(
                if (del.size == 1) a.getString(R.string.board_delete_page_confirm)
                else a.getString(R.string.board_delete_pages_confirm, del.size),
            )
            .subtitle(a.getString(R.string.board_delete_pages_msg))
            .action(a.getString(R.string.common_cancel))
            .action(a.getString(R.string.common_delete), primary = true) { deletePages(ids) }
            .show()
    }

    // ---------- 页操作（写 board_page → 重读；按页 id 做，别拿下标——排队期间下标可能已经变了） ----------

    /**
     * 在末尾加 [count] 页（沿用末页的尺寸与背景；到底上拉加页、提前加页都走这里）。
     * 只追加不动前面的页：已有页的布局一点不变，笔迹 / 图片的画布坐标和撤销栈都还对，
     * 所以**不重读内容、不清撤销栈**，只把页表读回来换上（原先走 [pageOp] 整篇重读，页多字多时一加页就卡一下）。
     */
    fun appendPages(count: Int, done: (() -> Unit)? = null) {
        val q = queue
        val b = board
        if (q == null || b == null || !pageSet.paged) { done?.invoke(); return }
        val n = count.coerceIn(1, BoardPaging.MAX_PAGES)
        val tAdd = android.os.SystemClock.uptimeMillis()
        submitWrite(q, "画板加页 ×$n ${b.id.take(8)}", { s ->
            runCatching {
                s.transaction {
                    val last = s.boardPages(b.id).lastOrNull() ?: return@transaction
                    val now = Iso.now()
                    for (k in 0 until n) {
                        s.upsertBoardPage(
                            BoardPage(newBoardId(), b.id, last.sortKey + k + 1, last.width, last.height, last.template, now, now),
                        )
                    }
                }
            }.onFailure { Log.e(TAG, "画板加页写库失败", it) }
            BoardPageSet(s.boardPages(b.id))
        }, { ps ->
            done?.invoke()
            if (board?.id != b.id) return@submitWrite
            val tApply = System.nanoTime()
            applyPages(ps, append = true)
            updateBar()
            Log.i(PERF, "加页 ×$n：写库到回主线程 ${android.os.SystemClock.uptimeMillis() - tAdd}ms，" +
                "换页表 ${"%.1f".format((System.nanoTime() - tApply) / 1e6)}ms，现 ${ps.pages.size} 页")
        })
    }

    // ---------- 提前加页：看到末尾几页、且末尾已经写过东西，就先在后面补几页，不用拖到底再上拉 ----------

    private var autoAppending = false
    private var tailProbeN = -1
    private var tailProbeEpoch = -1L
    private var tailProbeY0 = Float.NaN
    private var tailProbeSize = 0
    private var tailProbeStrokeHit = false

    private fun maybeAutoAppend() {
        if (autoAppending || !pageSet.paged || !canvas.paged) return
        if (!canvas.viewportTouched) return   // 只是打开看一眼不加页（加页会写库、随同步出去）
        val n = canvas.pageCount
        if (n <= 0 || canvas.lastVisiblePageIndex() < n - AUTO_AHEAD) return
        if (!tailHasContent(n)) return
        autoAppending = true
        Log.i(TAG, "提前加页：看到第 ${canvas.lastVisiblePageIndex() + 1}/$n 页，补 $AUTO_BATCH 页")
        appendPages(AUTO_BATCH) { autoAppending = false }
    }

    /**
     * 末尾 [AUTO_AHEAD] 页上有没有笔迹 / 图片。每次收笔都调：原先条数一变就整表逐点重扫（8800 条 56 万点，
     * 每笔 15~18ms，2026-11-28 实测），现在页数和画布的 [ScratchCanvas.strokesEpoch] 没变时只扫新接在表尾的几条
     */
    private fun tailHasContent(n: Int): Boolean {
        val list = canvas.strokeList()
        val y0 = BoardPaging.Layout(pageSet.layout.width, pageSet.layout.height, n).originY(max(0, n - AUTO_AHEAD))
        val epoch = canvas.strokesEpoch
        val from = if (n == tailProbeN && epoch == tailProbeEpoch && y0 == tailProbeY0 && list.size >= tailProbeSize) {
            if (tailProbeStrokeHit) return true   // 只加不删：有过就一直有
            tailProbeSize
        } else 0
        var hit = false
        for (i in from until list.size) {
            val pts = list[i].pts
            for (j in pts.indices) if (pts[j].y >= y0) { hit = true; break }
            if (hit) break
        }
        tailProbeN = n
        tailProbeEpoch = epoch
        tailProbeY0 = y0
        tailProbeSize = list.size
        tailProbeStrokeHit = hit
        return hit || canvas.picList().any { it.y + it.h >= y0 }
    }

    /** 在 [anchorId] 那页的前 / 后插一页：sort_key 取前后两页的中点，背景沿用前一页（同 Mac `insertBoardPage`） */
    private fun insertPage(anchorId: String, after: Boolean) {
        pageOp("画板插页") { s, b, pages ->
            val i = pages.indexOfFirst { it.id == anchorId }
            if (i < 0) return@pageOp
            val k = if (after) i + 1 else i   // 插到第 k 页前面
            val now = Iso.now()
            if (k >= pages.size) {
                val last = pages.last()
                s.upsertBoardPage(
                    BoardPage(newBoardId(), b.id, last.sortKey + 1, last.width, last.height, last.template, now, now),
                )
                return@pageOp
            }
            val ref = pages[k]
            val prev = if (k > 0) pages[k - 1].sortKey else ref.sortKey - 1
            val tpl = (if (k > 0) pages[k - 1] else ref).template
            s.upsertBoardPage(
                BoardPage(newBoardId(), b.id, (prev + ref.sortKey) / 2, ref.width, ref.height, tpl, now, now),
            )
        }
    }

    /** 删几页连同上面的条目（至少留一页，分页画板不会变成无限画布） */
    private fun deletePages(ids: Set<String>) {
        pageOp("画板删页 ×${ids.size}") { s, b, pages ->
            val del = pages.filter { it.id in ids }
            if (del.isEmpty() || del.size >= pages.size) return@pageOp
            val n = s.deleteBoardItemsOnPages(b.id, del.map { it.id }.toSet())
            for (p in del) s.deleteBoardPage(p.id)
            Log.i(TAG, "画板删页 ${del.size} 页，连带条目 $n 条")
        }
    }

    /** 改几页的背景（不变的页不写，免得白白 bump updated_at） */
    private fun setTemplates(ids: Set<String>, template: Int) {
        val raw = BoardPaging.templateRaw(template)
        pageOp("画板改背景 ×${ids.size}") { s, _, pages ->
            val now = Iso.now()
            for (p in pages) if (p.id in ids && p.template != raw) s.upsertBoardPage(p.copy(template = raw, updatedAt = now))
        }
    }

    /** 改整本页面尺寸：每页一起改；条目存的是页内坐标，重读后自然跟着各自那页的左上角走 */
    private fun setPageSize(w: Double, h: Double) {
        if (w <= 1 || h <= 1) return
        pageOp("画板改页面尺寸") { s, _, pages ->
            val now = Iso.now()
            for (p in pages) {
                if (abs(p.width - w) > 0.01 || abs(p.height - h) > 0.01) {
                    s.upsertBoardPage(p.copy(width = w, height = h, updatedAt = now))
                }
            }
        }
    }

    /**
     * 页操作的共用骨架：在队列上读**库里此刻的**页 → [op] 写（一个事务）→ 重读页与内容 → 上屏。
     * 写失败回退到库里的样子（重读照样做）。
     */
    private fun pageOp(what: String, op: (LibraryStore, BoardNote, List<BoardPage>) -> Unit) {
        // 页结构一变，栈里那些画布坐标的快照就对不上新布局了（归页会错）：清掉，不撤到错的地方去
        undoStack.clear()
        redoStack.clear()
        val q = queue ?: return
        val b = board ?: return
        if (!pageSet.paged) return
        submitWrite(q, "$what ${b.id.take(8)}", { s ->
            runCatching { s.transaction { op(s, b, s.boardPages(b.id)) } }
                .onFailure { Log.e(TAG, "$what 写库失败", it) }
            val ps = BoardPageSet(s.boardPages(b.id))
            readContents(s, b.id, ps)
        }, { c ->
            if (board?.id != b.id) return@submitWrite
            applyPages(c.pages)
            applyContents(c, "页操作")
        })
    }

    // ---------- 写库（全部走 StoreQueue；回主线程先核对画板 id） ----------

    // ---------- 写操作进行中：期间到达的库回读一律过期 ----------
    //
    // 擦除 / 框选 / 撤销 / 改图 / 页操作都是「先改画布、再排队写库」。队列先进先出，回调按同一顺序回到主线程：
    // 一次库回读（同步拉到数据触发的整篇重读、写完补的重读）若在这类写操作提交之前就排上了，它的结果里没有这次写，
    // 回调又先于写操作自己的回调到达——这时上屏会把已经擦掉的笔放回来、把挪过的笔放回原位（「擦掉又恢复」，2026-11-22 用户报）。
    // 所以进行中的写操作 > 0 时到达的回读直接丢弃，等全部写完补一次最新的重读。落笔另有 [pendingInk] 保护，不算在内。

    private var writesInFlight = 0
    private var staleDeferred = false

    /** 提交一次写操作；无论成败都会回到主线程收计数（失败 = 以库为准补一次重读） */
    private fun <T> submitWrite(q: StoreQueue, what: String, work: (LibraryStore) -> T, then: (T) -> Unit) {
        writesInFlight++
        q.submit(what, { s -> runCatching { work(s) } }, { r ->
            endWrite()
            r.fold({ then(it) }, { Log.e(TAG, "$what 失败，重读以库为准", it); reloadFromRemote(false) })
        })
    }

    private fun endWrite() {
        if (writesInFlight > 0) writesInFlight--
        if (writesInFlight == 0 && staleDeferred) {
            staleDeferred = false
            reloadFromRemote(false)
        }
    }

    /** 此刻到达的库回读是否已过期（有写操作在途）；过期的记一笔，写完补重读 */
    private fun staleNow(tag: String): Boolean {
        if (writesInFlight == 0) return false
        staleDeferred = true
        Log.i(TAG, "库回读[$tag]到达时有 $writesInFlight 次写操作在途：丢弃，写完补一次重读")
        return true
    }

    /** 落了笔、还没等到写库回执的笔迹 id */
    private val pendingInk = HashSet<String>()

    /** 排查「刚写的笔消失」：最近落笔的 id → 时刻；整表替换画布时查有没有被换掉（打点 UniReader/Board） */
    private val recentInk = HashMap<String, Long>()

    /**
     * 🔴 库回读上屏的**唯一出口**（整篇重读 / 擦除 / 撤销 / 图片 / 页操作 / 别处改了，一律经这里）。
     * 回读是在库队列上读的、主线程回调才上屏；读的那一刻还没写进库的本地笔（[pendingInk]）不在结果里，
     * 整表替换会把它们从画布上顶掉，直到下一次重读才「恢复」（2026-11-22 用户报）。
     * 队列先进先出、回调按同一顺序回到主线程，所以回读回调执行时 [pendingInk] 里的笔一定不在这次结果里：留下。
     * 新增的回读路径不许绕过它直接 `canvas.setStrokes`。
     */
    private fun applyStrokes(tag: String, list: List<Stroke>) {
        val have = HashSet<String>(list.size * 2)
        for (st in list) have.add(st.id)
        val keep = if (pendingInk.isEmpty()) emptyList()
            else canvas.strokeList().filter { it.id in pendingInk && it.id !in have }
        val now = android.os.SystemClock.uptimeMillis()
        recentInk.entries.removeAll { now - it.value > 60_000 }
        val kept = HashSet<String>().also { for (st in keep) it.add(st.id) }
        val lost = canvas.strokeList().filter { recentInk.containsKey(it.id) && it.id !in have && it.id !in kept }
        if (lost.isNotEmpty()) {
            // 排查打点：刚写的笔被换掉了（正常情况只有用户自己擦掉 / 撤销的）
            Log.w(TAG, "整表替换[$tag]换掉了刚写的 ${lost.size} 笔：" +
                lost.joinToString { "${it.id.take(8)}(${now - (recentInk[it.id] ?: now)}ms前)" })
        } else {
            Log.i(TAG, "整表替换[$tag]：新表 ${list.size} 条，保留未落库 ${keep.size} 条")
        }
        applyGen++
        canvas.setStrokes(list, keep)
    }

    /**
     * 收笔：乐观落地，写失败才撤掉并重读真源纠偏（同 ScratchController.commitInk）。
     * 分页画板按**落笔时界面上的那份页**归页换算（用户是照着那份布局写的）；排队期间页结构变了
     * （插页 / 删页 / 改尺寸的重读先回来了），收尾时再按新布局重读一次笔迹，免得这一笔停在旧位置上。
     */
    private fun commitInk(pen: Pen, pts: List<Pt3>) {
        val q = queue ?: return
        val b = board ?: return
        val id = newBoardId()
        val ps = pageSet
        val gen = layoutGen
        canvas.addCommitted(Stroke(0, pen, com.xvan.unireader.shared.PackedPts.of(pts), id))
        pendingInk.add(id)
        recentInk[id] = android.os.SystemClock.uptimeMillis()
        val tSubmit = android.os.SystemClock.uptimeMillis()
        q.submit("画板落笔 点数=${pts.size}", { s ->
            val tRun = android.os.SystemClock.uptimeMillis()
            runCatching { ensureRow(s, b); s.insertBoardStroke(b.id, pen, pts, id, ps) }
                .onSuccess {
                    Log.i(TAG, "画板落笔 点数=${pts.size} id=${id.take(8)}")
                    Log.i(PERF, "落笔写库：排队 ${tRun - tSubmit}ms，写 ${android.os.SystemClock.uptimeMillis() - tRun}ms")
                }
                .onFailure { Log.e(TAG, "画板落笔写库失败（这一笔会丢）", it) }
                .isSuccess
        }, { ok ->
            pendingInk.remove(id)
            if (!ok) {
                canvas.removeStroke(id)
                reloadStrokes()
            } else if (gen != layoutGen && board?.id == b.id) {
                reloadStrokes()
            }
            updateBar()
        })
    }

    /**
     * 框选移动 / 缩放：画布上已经生效，把改过的那几条写回（点 + 线宽；分页画板按新位置重新归页）。
     * 写失败、或写的时候页布局变了（插页 / 删页 / 改尺寸）→ 整篇重读，以库为准。
     */
    private fun commitLassoEdit(changed: List<Stroke>) {
        val q = queue ?: return
        val b = board ?: return
        val ps = pageSet
        val gen = layoutGen
        submitWrite(q, "画板框选落库 ${changed.size} 条", { s ->
            runCatching { s.updateBoardStrokes(changed, ps) }
                .onFailure { Log.e(TAG, "画板框选写库失败，回退到库里的状态", it) }
                .isSuccess
        }, { ok ->
            if ((!ok || gen != layoutGen) && board?.id == b.id) reloadStrokes()
        })
    }

    // ---------- 撤销 / 重做（画板，同 Mac 画板会话的撤销栈；做法同模式1 页面那条：整份笔迹快照） ----------
    //
    // 一步 = 动手之前画布上的全部笔迹（`Stroke` 不可变，一份快照只是一串引用）。恢复走
    // `LibraryStore.restoreBoardStrokes`（删多的、按原 id 插回少的、改写挪过的），再按库重读。
    // 图片（kind=2 行）也进这条栈：每步在库队列上、紧挨着那次写之前拍一份图片行（同页面那条栈的注解行做法）。
    // 页操作（插页 / 删页 / 改尺寸）不进（Mac 那边页操作也不进），做了页操作就清栈（见 [pageOp]）。

    private class BoardStep(val strokes: List<Stroke>) {
        @Volatile var images: List<BoardItem>? = null
    }

    private val undoStack = ArrayDeque<BoardStep>()
    private val redoStack = ArrayDeque<BoardStep>()

    private fun pushUndo(before: List<Stroke> = ArrayList(canvas.strokeList())) {
        val step = BoardStep(before)
        val b = board
        if (b != null) queue?.submit("记画板撤销：图片") { s -> step.images = s.boardImageRows(b.id) }
        undoStack.addLast(step)
        while (undoStack.size > 40) undoStack.removeFirst()
        redoStack.clear()
        updateBar()
    }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /**
     * 顶栏撤销 / 重做在画板标签里走这里。
     *
     * 画面**立刻**换成目标那份（原先等写库 + 整篇重读回来才换：一步 ~750ms，连按几下时中间的结果都因
     * 「还有写操作在途」被丢掉，屏幕要等全部做完才动，存进重做栈的「撤销前」也就取成了旧画面——
     * 2026-11-28 用户报「撤销和重做好像失效了」）。库里只按 id 比现状与目标、写差的那几行（[undoDiff]）；
     * 有空 id / 重复 id 比不了才退回整篇对账。图片照旧整份恢复，但只读图片那几行。
     */
    fun undo(redo: Boolean) {
        val q = queue ?: return
        val b = board ?: return
        val from = if (redo) redoStack else undoStack
        Log.i(TAG, "按了${if (redo) "重做" else "撤销"}：撤销栈 ${undoStack.size} 步，重做栈 ${redoStack.size} 步")
        val target = from.removeLastOrNull() ?: return
        val cur = canvas.strokeList()
        val back = BoardStep(ArrayList(cur))
        (if (redo) undoStack else redoStack).addLast(back)
        val ps = pageSet
        val what = "画板${if (redo) "重做" else "撤销"}"
        val diff = undoDiff(cur, target.strokes)
        if (diff == null) {
            Log.i(TAG, "$what：现状 / 目标有空 id 或重复 id，走整篇对账")
            undoFull(q, b, ps, what, target, back)
            return
        }
        applyGen++
        canvas.setStrokes(target.strokes)   // 乐观：画面立刻是目标那份，写失败 submitWrite 会按库重读
        val t0 = android.os.SystemClock.uptimeMillis()
        submitWrite(q, what, { s ->
            val d = s.applyBoardStrokeDiff(b.id, diff.first, diff.second, diff.third, ps)
            back.images = s.boardImageRows(b.id)
            val pics = target.images?.let { rows ->
                runCatching { s.restoreBoardImageRows(b.id, rows) }.onFailure { Log.e(TAG, "画板图片恢复失败", it) }
                    .getOrNull()?.takeIf { it > 0 }
                    ?.let { s.boardImageRows(b.id).mapNotNull { it.toPic(ps) } }
            }
            d to pics
        }, { (d, pics) ->
            Log.i(TAG, "$what（增量）：删 ${d.deleted} 改 ${d.updated} 插回 ${d.inserted}，" +
                "提交到写完 ${android.os.SystemClock.uptimeMillis() - t0}ms")
            if (pics != null && board?.id == b.id) canvas.setPics(pics)
            updateBar()
        })
        updateBar()
    }

    /** 现状 [cur] → 目标 [want] 要写的库：(删的 id, 改的, 插回的)。有空 id 或重复 id → null */
    private fun undoDiff(cur: List<Stroke>, want: List<Stroke>): Triple<List<String>, List<Stroke>, List<Stroke>>? {
        val curById = HashMap<String, Stroke>(cur.size * 2)
        for (st in cur) if (st.id.isEmpty() || curById.put(st.id, st) != null) return null
        val wantById = HashMap<String, Stroke>(want.size * 2)
        for (st in want) if (st.id.isEmpty() || wantById.put(st.id, st) != null) return null
        val deletes = cur.filter { it.id !in wantById }.map { it.id }
        val updates = ArrayList<Stroke>()
        val inserts = ArrayList<Stroke>()
        for (w in want) {
            val c = curById[w.id]
            when {
                c == null -> inserts.add(w)
                c === w -> {}
                c.pts != w.pts || c.pen.w != w.pen.w -> updates.add(w)
            }
        }
        return Triple(deletes, updates, inserts)
    }

    /** 老路：整篇对账 + 整篇重读（[undo] 比不了 id 时才走） */
    private fun undoFull(q: StoreQueue, b: BoardNote, ps: BoardPageSet, what: String, target: BoardStep, back: BoardStep) {
        submitWrite(q, what, { s ->
            runCatching { s.restoreBoardStrokes(b.id, target.strokes, ps) }
                .onSuccess { Log.i(TAG, "$what：删 ${it.deleted} 改 ${it.updated} 插回 ${it.inserted}") }
                .onFailure { Log.e(TAG, "画板撤销写库失败，回退到库里的状态", it) }
            back.images = s.boardImageRows(b.id)
            target.images?.let { rows ->
                runCatching { s.restoreBoardImageRows(b.id, rows) }.onFailure { Log.e(TAG, "画板图片恢复失败", it) }
            }
            readContents(s, b.id, BoardPageSet(s.boardPages(b.id)))
        }, { c ->
            if (board?.id == b.id) applyContents(c)
            updateBar()
        })
    }

    // ---------- 图片（kind=2） ----------

    /** 框选挪 / 缩放过的图写回（画布坐标；分页画板按新位置重新归页），写完以库为准重读 */
    private fun commitPicEdit(after: List<ScratchCanvas.BoardPic>) {
        val q = queue ?: return
        val b = board ?: return
        val ps = pageSet
        submitWrite(q, "画板图片落库 ${after.size} 张", { s ->
            runCatching { s.transaction { for (p in after) s.updateBoardImageRect(p.id, p.x, p.y, p.w, p.h, ps) } }
                .onFailure { Log.e(TAG, "画板图片写库失败，回退到库里的状态", it) }
            readContents(s, b.id, BoardPageSet(s.boardPages(b.id)))
        }, { c -> if (board?.id == b.id) applyContents(c) })
    }

    /**
     * 「插入图片…」：挑一张图，摆在视口正中（最长边 400 画布点，同 Mac `BoardImage.placed`）。
     * 存图规则同图片笔记（`ImageAssets`：按内容寻址、超 4096 缩小 / 转 PNG）。
     */
    fun insertImage() {
        val b = board ?: return
        val ws = workspace ?: return
        FileBrowser(a, FileBrowser.Mode.IMAGE, a.getString(R.string.img_import)) { f ->
            val center = canvas.viewportCenterCanvas()
            com.xvan.unireader.shared.Bg.submit("整理画板图片") {
                val p = runCatching { ImageAssets.prepare(f.readBytes())?.also { ImageAssets.write(it, ws) } }
                    .onFailure { Log.w(TAG, "整理图片失败", it) }.getOrNull()
                a.runOnUiThread {
                    if (p == null) {
                        android.widget.Toast.makeText(a, a.getString(R.string.img_not_image), android.widget.Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    if (board?.id != b.id) return@runOnUiThread
                    val sc = minOf(1f, 400f / maxOf(p.width, p.height, 1))
                    val w = p.width * sc
                    val h = p.height * sc
                    val ps = pageSet
                    pushUndo()
                    submitWrite(queue ?: return@runOnUiThread, "画板插图", { s ->
                        ensureRow(s, b)
                        s.insertImageIfAbsent(
                            com.xvan.unireader.local.store.LibImage(p.sha256, p.ext, p.width, p.height, p.data.size.toLong(), com.xvan.unireader.local.store.Iso.now(), null),
                        )
                        s.insertBoardImage(b.id, newBoardId(), p.sha256, center[0] - w / 2, center[1] - h / 2, w, h, f.name, ps)
                        readContents(s, b.id, BoardPageSet(s.boardPages(b.id)))
                    }, { c -> if (board?.id == b.id) applyContents(c) })
                }
            }
        }.show()
    }

    /** 长按一张图：看大图 / 删除 */
    private fun showPicMenu(p: ScratchCanvas.BoardPic) {
        Sheet(a).title(a.getString(R.string.board_image))
            .action(a.getString(R.string.act_delete)) { deletePic(p) }
            .action(a.getString(R.string.board_view_image)) { viewPic(p) }
            .action(a.getString(R.string.act_done), primary = true)
            .show()
    }

    private fun viewPic(p: ScratchCanvas.BoardPic) {
        val ws = workspace ?: return
        val ext = imageExts[p.key]
        com.xvan.unireader.shared.Bg.submit("读画板大图") {
            val bmp = ImageAssets.find(ws, p.key, ext)?.let { ImageAssets.load(it, 2048) }
            a.runOnUiThread {
                val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
                if (bmp != null) root.addView(android.widget.ImageView(a).apply { setImageBitmap(bmp); adjustViewBounds = true })
                else root.addView(Ui.body(a, a.getString(R.string.img_missing)))
                Sheet(a).size(720, 0.8f).title(a.getString(R.string.board_image)).content(root)
                    .action(a.getString(R.string.act_done), primary = true).show()
            }
        }
    }

    private fun deletePic(p: ScratchCanvas.BoardPic) {
        val q = queue ?: return
        val b = board ?: return
        canvas.clearLasso()
        pushUndo()
        submitWrite(q, "删画板图片", { s ->
            runCatching { s.deleteBoardImage(p.id) }.onFailure { Log.e(TAG, "删画板图片失败", it) }
            readContents(s, b.id, BoardPageSet(s.boardPages(b.id)))
        }, { c -> if (board?.id == b.id) applyContents(c) })
    }

    /** 顶栏「剪切 / 复制」在画板上：选中的笔迹进本机剪贴板（画布坐标）；剪切连带删除并落库 */
    fun clipCopy(cut: Boolean) {
        val sel = canvas.lassoSelectedStrokes()
        if (sel.isEmpty()) return
        InkClipLocal.putCanvas(sel)
        if (!cut) return
        pushUndo()
        canvas.deleteLassoSelection()
        commitErase(ArrayList(canvas.strokeList()))   // 期望状态少了这几条 → reconcile 删行
    }

    /** 顶栏「粘贴」在画板上：落到视口正中，逐条当新笔落库 */
    fun clipPaste() {
        if (board == null) return
        val c = canvas.viewportCenterCanvas()
        val list = InkClipLocal.takeCanvas(c[0], c[1])
        if (list.isEmpty()) return
        pushUndo()   // 一次粘贴一步（不是每条一步）
        for (st in list) commitInk(st.pen, st.pts)
    }

    /** 一次擦除手势收尾：期望状态交给队列 reconcile（同 ScratchController.commitErase） */
    /** 这次擦除手势开始时画布上的整份（按对象同一性和收尾时比，见 [commitErase]） */
    private var eraseBefore: List<Stroke>? = null
    /** 擦除开始时的 [applyGen]：手势中途画布被库回读整表换过 → 同一性比不了，走老的整篇对账 */
    private var eraseApplyGen = 0
    /** [applyStrokes] 每上屏一次 +1 */
    private var applyGen = 0

    /**
     * 擦除收尾：画布开始 / 结束两份按**对象同一性**比，直接得出删了哪几条、哪几条被切成了几段——
     * 擦除只会摘掉原有的对象、放进新切出来的段，没动的条还是同一个对象。只写这几行，不读整篇、也不整篇重读
     * （原先对账读一遍 + 写完重读一遍，9200 条时一次擦除 ~800ms，2026-11-28）。
     * 切出来的第 2 段起当场换上新 id（同库里），画布与库保持一致。
     */
    private fun commitErase(snapshot: List<Stroke>) {
        val before = eraseBefore
        eraseBefore = null
        val q = queue ?: return
        val b = board ?: return
        val ps = pageSet
        if (before != null && eraseApplyGen == applyGen) {
            val inBefore = java.util.IdentityHashMap<Stroke, Boolean>(before.size * 2)
            for (st in before) inBefore[st] = true
            val inAfter = java.util.IdentityHashMap<Stroke, Boolean>(snapshot.size * 2)
            for (st in snapshot) inAfter[st] = true
            val gone = before.filter { it !in inAfter }
            val segsById = LinkedHashMap<String, MutableList<Stroke>>()
            for (st in snapshot) if (st !in inBefore) segsById.getOrPut(st.id) { ArrayList() }.add(st)
            val goneIds = HashSet<String>()
            val clean = gone.all { it.id.isNotEmpty() && goneIds.add(it.id) } && segsById.keys.all { it in goneIds }
            if (clean) {
                if (gone.isEmpty()) return
                val deletes = ArrayList<String>()
                val updates = ArrayList<Stroke>()
                val inserts = ArrayList<Stroke>()
                val renames = ArrayList<Pair<Stroke, Stroke>>()
                for (g in gone) {
                    val segs = segsById[g.id]
                    if (segs.isNullOrEmpty()) { deletes.add(g.id); continue }
                    updates.add(segs[0])
                    for (i in 1 until segs.size) {
                        val fresh = segs[i].copy(id = newBoardId())
                        renames.add(segs[i] to fresh)
                        inserts.add(fresh)
                    }
                }
                canvas.replaceStrokes(renames)
                val t0 = android.os.SystemClock.uptimeMillis()
                submitWrite(q, "画板擦除落库", { s -> s.applyBoardStrokeDiff(b.id, deletes, updates, inserts, ps) }, { d ->
                    Log.i(TAG, "画板擦除落库（增量）：删 ${d.deleted} 条，改 ${d.updated} 条，插 ${d.inserted} 段，" +
                        "提交到写完 ${android.os.SystemClock.uptimeMillis() - t0}ms")
                })
                return
            }
            Log.i(TAG, "擦除前后对不上（空 id / 重复 id / 来历不明的段）：走整篇对账")
        } else if (before != null) {
            Log.i(TAG, "擦除中途画布被库回读换过：走整篇对账")
        }
        commitEraseFull(q, b, ps, snapshot)
    }

    /** 老路：整篇读出来与画布对账，写完整篇重读（[commitErase] 判不了增量时才走） */
    private fun commitEraseFull(q: StoreQueue, b: BoardNote, ps: BoardPageSet, snapshot: List<Stroke>) {
        // 必须在这里就 groupBy 定格：画布的 strokes 随后还会被回推整体换掉
        val local = snapshot.filter { it.id.isNotEmpty() }.groupBy { it.id }
        submitWrite(q, "画板擦除落库", { s ->
            val d = runCatching { s.reconcileBoardStrokes(b.id, local, ps) }
                .onSuccess {
                    if (it.changed) Log.i(TAG, "画板擦除落库：删 ${it.deleted} 条，改 ${it.updated} 条，插 ${it.inserted} 段")
                }
                .onFailure { Log.e(TAG, "画板擦除写库失败，回退到库里的状态", it) }
                .getOrNull()
            if (d != null && !d.changed) null else s.boardStrokes(b.id, BoardPageSet(s.boardPages(b.id)))
        }, { list ->
            if (list != null && board?.id == b.id && !staleNow("擦除落库")) applyStrokes("擦除落库", list)
        })
    }

    private fun reloadStrokes() {
        val q = queue ?: return
        val b = board ?: return
        q.submit("重读画板笔迹", { s -> s.boardStrokes(b.id, BoardPageSet(s.boardPages(b.id))) }, { list ->
            if (board?.id == b.id && !staleNow("重读笔迹")) applyStrokes("重读笔迹", list)
        })
    }


    /** 改纸样（不变则不写，免得白白 bump updated_at——同 Mac setPaper） */
    private fun setPaper(bg: String?, pattern: String?) {
        val b = board ?: return
        val newBg = bg ?: b.bg
        val newPattern = pattern ?: b.pattern
        if (newBg == b.bg && newPattern == b.pattern) return
        canvas.setPaper(newBg, newPattern)   // 乐观生效，真源回推为准
        write("改画板纸样", b.copy(bg = newBg, pattern = newPattern, updatedAt = Iso.now()))
    }

    private fun rename(newTitle: String) {
        val b = board ?: return
        if (newTitle == b.title) return
        write("画板改名", b.copy(title = newTitle, updatedAt = Iso.now()))
    }

    /** 写 board_note 再读回来：界面以库为准（写失败就退回库里的样子） */
    private fun write(what: String, updated: BoardNote) {
        val q = queue ?: return
        board = updated
        updateBar()
        q.submit("$what ${updated.id.take(8)}", { s ->
            runCatching { s.upsertBoard(updated) }.onFailure { Log.e(TAG, "$what 写库失败", it) }
            s.board(updated.id)
        }, { fresh ->
            if (board?.id != updated.id) return@submit
            if (fresh != null) {
                board = fresh
                canvas.setPaper(fresh.bg, fresh.pattern)
                onBoardChanged?.invoke(fresh)
            }
            updateBar()
        })
    }

    /** 顶栏页码：分页画板 =「当前页/总页数」，无限画布 =「—」（两模式同一套格式，见 PageCanvasView.hudPage） */
    fun hudPage(): String = if (canvas.paged) "${canvas.currentPageIndex() + 1}/${canvas.pageCount}" else "—"

    fun hudZoom(): String = "${canvas.zoomPct()}%"

    /** 分页画板有几页（不是分页 / 没开 = 0；「跳到第…页」用） */
    val pageCount: Int get() = if (board != null) canvas.pageCount else 0

    /** 跳到第 [page1Based] 页页顶（按页宽适配，同 Mac pageTop） */
    fun gotoPage(page1Based: Int) {
        if (canvas.paged) canvas.placeAtPageTop(page1Based - 1)
    }

    /** 视口变了（平移 / 缩放 / 加页）→ 宿主刷新顶栏页码 */
    var onHudChanged: (() -> Unit)? = null

    private fun updateBar() {
        onHudChanged?.invoke()
        val b = board ?: return
        barName.setTextIfChanged(if (exercise) exerciseTitle else displayName(b))
        val pct = canvas.zoomPct()
        barZoom.setTextIfChanged(if (pct == 100) "" else "$pct%")
        val paged = pageSet.paged
        mapBtn.visibility = if (paged) View.GONE else View.VISIBLE   // 分页有页码，没有 minimap（同 Mac）
        pagesBtn.visibility = if (paged) View.VISIBLE else View.GONE
        barPage.visibility = if (paged) View.VISIBLE else View.GONE
        if (paged) {
            barPage.setTextIfChanged(
                a.getString(R.string.board_page_of, canvas.currentPageIndex() + 1, pageSet.pages.size),
            )
        }
        mapBtn.setActive(canvas.minimapOn, Ui.onSurface(a), Ui.accent(a))
    }
}
