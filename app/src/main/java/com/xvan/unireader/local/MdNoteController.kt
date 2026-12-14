package com.xvan.unireader.local

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import com.xvan.unireader.R
import com.xvan.unireader.local.store.StoreQueue
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.MdDisplay
import com.xvan.unireader.shared.MdRender
import com.xvan.unireader.shared.NoteNode
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui
import java.io.File
import tech.xvanturing.markdownengine.MarkdownView
import tech.xvanturing.markdownengine.MdFindBar
import tech.xvanturing.markdownengine.MdWikiInfo

/**
 * Markdown 笔记标签页的整页（`../docs/MARKDOWN-NOTES-PLAN.md`，模式1；同 [ExerciseController] 那样铺在 chrome 之下）。
 *
 * - **边看边改**（2026-12-14 用户定，`../docs/ANDROID-MDCORE-PLAN.md` S5）：整页是引擎的编辑区 [MarkdownView]，同 Mac：排好版显示、
 *   光标所在处露出标记；`[[…]]` 可点（按名字解析，见 [MdNotes.Index]），单独一行的 `![[图]]` 画成图（配置同只读视图，[MdRender.wire]）。
 *   停手 0.8 秒自动保存、切走 / 退到后台立即保存（同 Mac 三条）。原来分「阅读 / 编辑」两种：阅读用引擎、编辑是原文输入框。
 * - 编辑时链接地址收成图标、长公式照样显示成公式，点了弹框改（[MdNoteEdits]）；习题链接前面画做题状态（[ExLinkMarks]）；
 *   遮住的内容（`||答案||` / `> [!hide]`）。标题行「⋯」：查找、全部显示 / 遮住、两个弹框的开关（同 Mac 显示菜单 / 右键菜单 / 设置）。
 * - 🔴 **只有用户在编辑框里改的才写回**（红线 9）；显示用的转换只在内存里。文件已不在就**不保存**
 *   （否则被删 / 被改名的笔记会在旧路径上被凭空建回来，同 Mac `MarkdownDocView.save`）。
 * - 每次切到这篇都重读文件（Mac 那边经离线镜像改过也能看到）；本地还有没存的输入时以本地为准。
 * - 目录扫描 + `md_doc` 对账在 [refresh]（后台扫目录，库队列上对账，同 Mac `refreshNotes`）。
 * - 引用目录的服务器镜像（[mirrors]，`../docs/MARKDOWN-NOTES-PLAN.md §26`）：抽屉里各占一组「名字 ↗（服务器镜像，只读）」，
 *   打开的笔记**不给编辑**（同 Mac `isEditable: false`：能看、能点链接），存盘 / 改名 / 删除 / 新建在这里一律拒绝。
 */
class MdNoteController(private val a: Activity) {

    companion object {
        const val TAG = "UniReader/Md"
        private const val SAVE_DELAY_MS = 800L
    }

    val view = FrameLayout(a).apply {
        setBackgroundColor(Ui.surface(a))
        visibility = View.GONE
    }

    private val titleView = Ui.title(a, "", 20f).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val menuButton = Ui.iconButton(a, R.drawable.ic_more, a.getString(R.string.md_more), Ui.onVariant(a)) { showMenu() }
    /** 镜像笔记：顶上那一行在编辑键的位置写「服务器镜像 · 只读」 */
    private val readOnlyTag = Ui.body(a, a.getString(R.string.md_mirror_readonly)).apply {
        textSize = 13f
        visibility = View.GONE
    }
    /** 整页的编辑区（自己滚动）。镜像笔记设成只读（能看、能点链接）。 */
    val editor = MarkdownView(a)
    /** 引擎自带的查找 / 替换栏（「⋯」→ 查找，或实体键盘 Ctrl+F）。 */
    private val findBar = MdFindBar(a).apply { visibility = View.GONE }
    private val marks = ExLinkMarks(a, editor)

    // 要在 init 之前建好：编辑区在 init 里就可能回调 onTextChange
    private val handler = Handler(Looper.getMainLooper())
    private val saveLater = Runnable { save() }
    /** 上次读进来 / 存下的正文：只改显示方式（遮住、收起地址）时引擎也会报一次改动，正文没变就不算没存的改动。 */
    private var savedText: String? = null

    init {
        val column = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(a, 20)
            setPadding(p, Ui.dp(a, 12), p, 0)
        }
        column.addView(
            LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
                addView(readOnlyTag)
                addView(menuButton)
            },
        )
        column.addView(findBar, LinearLayout.LayoutParams(-1, -2))
        column.addView(editor, LinearLayout.LayoutParams(-1, 0, 1f))
        // 平板上一行太长读起来累：正文栏最宽 760dp，居中
        view.addView(
            column,
            FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL),
        )
        view.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val maxW = Ui.dp(a, 760)
            val w = r - l
            val lp = column.layoutParams as FrameLayout.LayoutParams
            val want = if (w > maxW) maxW else -1
            if (lp.width != want) { lp.width = want; column.layoutParams = lp }
        }
        editor.onTextChange = { text ->
            if (!loading && text != savedText) {
                dirty = true
                handler.removeCallbacks(saveLater)
                handler.postDelayed(saveLater, SAVE_DELAY_MS)
            }
        }
        MdRender.wire(a, editor, ::loadImage, ::onLink, ::wikiInfo)
        editor.resolveLink = marks::resolve
        editor.longMathLength = MdNoteEdits.LONG_MATH
        applyEditPrefs()
        editor.onLinkUrlClick = { click -> MdNoteEdits.editLinkUrl(a, editor, click); true }
        editor.onMathClick = { click -> MdNoteEdits.editMath(a, editor, click); true }
        findBar.attach(editor)
    }

    /** 「⋯」里两个开关的当前值推给编辑区。 */
    private fun applyEditPrefs() {
        editor.collapseLinkUrls = MdNoteEdits.collapseLinks(a)
        editor.collapseLongMath = MdNoteEdits.collapseMath(a)
    }

    /** 标题行「⋯」：查找、遮住的内容全部显示 / 遮住（只对这一篇）、两个弹框的开关。 */
    private fun showMenu() {
        val menu = PopupMenu(a, menuButton, Gravity.END)
        val items = listOf<Pair<String, () -> Unit>>(
            a.getString(R.string.md_find) to { findBar.show() },
            a.getString(R.string.md_show_hidden) to { editor.showAllHidden(true) },
            a.getString(R.string.md_hide_hidden) to { editor.showAllHidden(false) },
            a.getString(R.string.md_collapse_links) to { MdNoteEdits.setCollapseLinks(a, !MdNoteEdits.collapseLinks(a)); applyEditPrefs() },
            a.getString(R.string.md_collapse_math) to { MdNoteEdits.setCollapseMath(a, !MdNoteEdits.collapseMath(a)); applyEditPrefs() },
        )
        items.forEachIndexed { i, (title, _) ->
            val mi = menu.menu.add(Menu.NONE, i, i, title)
            when (i) {
                3 -> { mi.isCheckable = true; mi.isChecked = MdNoteEdits.collapseLinks(a) }
                4 -> { mi.isCheckable = true; mi.isChecked = MdNoteEdits.collapseMath(a) }
            }
        }
        menu.setOnMenuItemClickListener { mi -> items.getOrNull(mi.itemId)?.second?.invoke(); true }
        menu.show()
    }

    private var ws: File? = null
    private var queue: StoreQueue? = null

    /** 最近一次扫描（null = 还没扫 / 没开工作区） */
    var scan: MdNotes.Scan? = null
        private set
    private var index: MdNotes.Index? = null

    /** Mac 上引用的外部目录名里，平板上连镜像都没有的那些（抽屉里提一句） */
    var referenced: List<String> = emptyList()
        private set

    /** 引用目录的服务器镜像（只读），扫完一遍才有 */
    var mirrors: List<MdNotes.Mirror> = emptyList()
        private set

    /** 当前开着的那篇（源内相对路径） */
    var current: String? = null
        private set
    private var dirty = false
    private var loading = false

    /** 点 `[[…]]` 解析到一篇笔记：宿主开它（已开着就切过去） */
    var onOpenNote: (String) -> Unit = {}
    /** 笔记里点了习题链接 `unireader://…&ex=`（安卓没注册这个 scheme，交给系统打不开；2026-12-12 起本端自己开那道题）。 */
    var onOpenExercise: (com.xvan.unireader.local.exercise.ExLink) -> Unit = {}
    /** 目录树变了（扫完一遍）：宿主刷抽屉 / 标签标题 */
    var onTreeChanged: () -> Unit = {}

    fun bind(q: StoreQueue?, dir: File?) {
        flush()
        queue = q
        marks.queue = q
        ws = dir
        scan = null
        index = null
        mirrors = emptyList()
        current = null
        shown = null
        if (dir != null) refresh()
    }

    /** 后台扫一遍 `Notes/`，库队列上与 `md_doc` 对账，回主线程换上新树 */
    fun refresh(then: (() -> Unit)? = null) {
        val dir = ws ?: return
        val q = queue
        Bg.submit("扫 Markdown 笔记") {
            val s = MdNotes.scan(dir)
            val idx = MdNotes.Index(s)
            a.runOnUiThread {
                if (ws !== dir) return@runOnUiThread
                // 有库时等镜像也扫完再一起换上（中间那一刻 [exists] 认不出镜像里的笔记，会把开着的镜像标签当成没了）
                if (q == null) { scan = s; index = idx; onTreeChanged(); then?.invoke(); return@runOnUiThread }
                q.submit("md_doc 对账 ${s.notes.size} 篇", { st ->
                    runCatching { st.reconcileMdDocs(s.notes.associate { it.relPath to it.title }) }
                        .onFailure { Log.w(TAG, "md_doc 对账失败", it) }
                    st.meta("note_sources")
                }, { meta ->
                    // 引用目录：有服务器镜像的扫出来（只读一组），没有的只列名字
                    val sources = com.xvan.unireader.local.server.NoteSync.parseReferenceSources(meta)
                    Bg.submit("扫引用目录镜像 ${sources.size} 个") {
                        val ms = MdNotes.scanMirrors(dir, sources)
                        val full = MdNotes.Index(s, ms)
                        a.runOnUiThread {
                            if (ws !== dir) return@runOnUiThread
                            scan = s
                            mirrors = ms
                            index = full
                            val have = ms.map { it.id }.toSet()
                            referenced = sources.filter { it.id !in have }.map { src -> src.name.ifEmpty { src.paths.firstOrNull().orEmpty() } }
                                .filter { it.isNotEmpty() }
                            onTreeChanged()
                            then?.invoke()
                        }
                    }
                })
            }
        }
    }

    fun exists(rel: String): Boolean {
        if (!MdNotes.isMirror(rel)) return scan?.notes?.any { it.relPath == rel } == true
        val m = mirrors.firstOrNull { rel.startsWith(it.prefix) } ?: return false
        val inner = rel.removePrefix(m.prefix)
        return m.scan.notes.any { it.relPath == inner }
    }

    fun titleOf(rel: String): String = MdNotes.Item(rel).title

    /** 抽屉要的先序摊平树（目录在前、笔记在后），[openRels] = 已在标签页里开着的 */
    fun nodes(openRels: Set<String>): List<NoteNode> {
        val root = scan?.root ?: return emptyList()
        val out = ArrayList<NoteNode>()
        fun walk(f: MdNotes.Folder, depth: Int) {
            for (sub in f.folders) {
                out.add(NoteNode(sub.path, sub.name, depth, true, false))
                walk(sub, depth + 1)
            }
            for (n in f.notes) out.add(NoteNode(n.relPath, n.title, depth, false, n.relPath in openRels))
        }
        walk(root, 0)
        // 镜像：每个引用目录一组（目录行 = 源名字 + 只读说明），里面照样按目录层级，路径带镜像前缀
        for (m in mirrors) {
            out.add(NoteNode(MdNotes.mirrorRel(m.id), a.getString(R.string.md_mirror_group, m.name), 0, true, false, readOnly = true))
            fun walkM(f: MdNotes.Folder, depth: Int) {
                for (sub in f.folders) {
                    out.add(NoteNode(m.prefix + sub.path, sub.name, depth, true, false, readOnly = true))
                    walkM(sub, depth + 1)
                }
                for (n in f.notes) {
                    val rel = m.prefix + n.relPath
                    out.add(NoteNode(rel, n.title, depth, false, rel in openRels, readOnly = true))
                }
            }
            walkM(m.scan.root, 1)
        }
        return out
    }

    // ---------- 打开 / 关上 ----------

    /** 开一篇（每次都重读文件；本地有没存的输入且是同一篇时以本地为准） */
    fun open(rel: String) {
        if (current != rel) flush()
        val dir = ws ?: return
        val keepLocal = current == rel && dirty
        current = rel
        titleView.text = titleOf(rel)
        view.visibility = View.VISIBLE
        val readOnly = MdNotes.isMirror(rel)
        readOnlyTag.visibility = if (readOnly) View.VISIBLE else View.GONE
        if (editor.editable == readOnly) editor.editable = !readOnly
        marks.reset()   // 可能刚在习题页做了题：链接前的状态重查
        if (keepLocal) return
        // 「上次打开」（快速打开的「最近打开」按它排，同 Mac `updateMarkdownLastOpened`）；镜像里的笔记没有库里那行
        if (!readOnly) queue?.submit("记笔记打开时间 $rel") { s -> runCatching { s.mdDocOpened(rel) } }
        Bg.submit("读笔记 $rel") {
            val f = MdNotes.file(dir, rel)
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
            a.runOnUiThread {
                if (current != rel) return@runOnUiThread
                if (text == null) {
                    Toast.makeText(a, a.getString(R.string.md_gone), Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                loading = true
                findBar.close()
                editor.setText(text)
                savedText = text
                loading = false
                dirty = false
                shown = rel
            }
        }
        queue?.submit("记上次打开 $rel") { s -> runCatching { s.mdDocOpened(rel) } }
    }

    // ---------- 服务器同步（`server/NoteSync`） ----------

    /** 编辑器里还有没存的输入的那篇（同步这一轮不许碰它：盖了就丢），`Notes/…` 路径。 */
    fun unsavedSyncPaths(): Set<String> {
        val rel = current ?: return emptySet()
        return if (dirty) setOf(com.xvan.unireader.local.server.NoteSync.PREFIX + com.xvan.unireader.local.server.NoteSync.normalize(rel)) else emptySet()
    }

    /** 同步把别的设备的笔记文件换到了本机：重扫目录树；开着的那篇没有没存的输入就按新内容重读。 */
    fun onRemoteFilesChanged() {
        refresh()
        val rel = current ?: return
        if (!dirty) open(rel)
    }

    /** 编辑器里装着的是哪一篇（读文件回来才设；[current] 先变、这个后变，两者之间编辑器里还是旧的） */
    private var shown: String? = null

    /**
     * 这篇此刻编辑器里的正文（含没存的输入）；没开着 / 还没读进来 = null，调用方读文件。
     * 安卓 Agent 的 `edit_markdown` 在它上面改（同 Mac「改的是编辑器里的字，用户没存的输入保留」）。
     */
    fun liveText(rel: String): String? = if (current == rel && shown == rel) editor.text else null

    /**
     * 界面以外改了这篇的整份正文（Agent）：开着就换掉编辑器里的字并马上存，返回 true；
     * 没开着返回 false，调用方直接写文件。
     */
    fun applyExternalText(rel: String, text: String): Boolean {
        if (current != rel || shown != rel || MdNotes.isMirror(rel)) return false
        loading = true
        editor.setText(text)
        loading = false
        dirty = true
        flush()
        return true
    }

    /** 切走 / 关掉：先存，再收起 */
    fun close() {
        flush()
        current = null
        shown = null
        findBar.close()
        hideKeyboard()
        view.visibility = View.GONE
    }

    /** 有没存的立刻存（切标签 / 退到后台 / 关工作区都走这里） */
    fun flush() {
        handler.removeCallbacks(saveLater)
        if (dirty) save()
    }

    private fun save() {
        val dir = ws ?: return
        val rel = current ?: return
        if (!dirty) return
        if (MdNotes.isMirror(rel)) {   // 服务器镜像只读：不写（同 Mac `saveNoteBody` 拒绝）
            dirty = false
            return
        }
        val f = MdNotes.file(dir, rel)
        if (!f.isFile) {   // 文件已不在：不在旧路径上把它建回来
            Log.w(TAG, "笔记已不在，不保存：$rel")
            dirty = false
            return
        }
        val text = editor.text
        runCatching { MdNotes.write(f, text) }
            .onSuccess {
                dirty = false
                savedText = text
                com.xvan.unireader.local.server.ServerSync.noteSaved(dir)   // 服务器工作区：马上把这篇推上去
                queue?.submit("笔记存盘时间戳 $rel") { s -> runCatching { s.touchMdDoc(rel) } }
            }
            .onFailure { Log.e(TAG, "存笔记失败 $rel", it) }
    }

    private fun hideKeyboard() {
        val imm = a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(editor.windowToken, 0)
    }

    /** 笔记里的图（`![[图]]` / `![](路径)`）：按附件解析（同 Obsidian：先相对路径、再按文件名全库找），后台解码 */
    private fun loadImage(target: String, done: (Bitmap?) -> Unit) {
        val dir = ws
        val rel = index?.let { it.file(target) ?: it.file(MdDisplay.decode(target)) }
        if (dir == null || rel == null) return done(null)
        Bg.submit("读笔记附件 $rel") { done(ImageAssets.load(MdNotes.file(dir, rel), 2048)) }
    }

    /** `[[…]]` 在不在：不在的画成灰色（同 Mac `WorkspaceWikiIndex.wikiInfo`） */
    private fun wikiInfo(target: String): MdWikiInfo {
        val idx = index ?: return MdWikiInfo()
        if (target.contains("#page=")) return MdWikiInfo()   // 书页链接：本端索引只有笔记与附件，不判（点了照旧提示）
        val t = MdDisplay.linkTarget(target)
        return MdWikiInfo(exists = idx.note(t) != null || idx.file(t) != null)
    }

    private fun onLink(link: String) {
        when {
            link.startsWith(MdDisplay.WIKI_SCHEME) -> {
                val target = MdDisplay.decode(link.removePrefix(MdDisplay.WIKI_SCHEME))
                val rel = index?.note(target)
                if (rel == null) Toast.makeText(a, a.getString(R.string.md_not_found, target), Toast.LENGTH_SHORT).show()
                else onOpenNote(rel)
            }
            link.startsWith(MdDisplay.IMG_SCHEME) -> {
                val target = MdDisplay.decode(link.removePrefix(MdDisplay.IMG_SCHEME))
                val rel = index?.file(target)
                if (rel == null) Toast.makeText(a, a.getString(R.string.md_not_found, target), Toast.LENGTH_SHORT).show()
                else showAttachment(rel)
            }
            com.xvan.unireader.local.exercise.ExLink.parse(link) != null ->
                onOpenExercise(com.xvan.unireader.local.exercise.ExLink.parse(link)!!)
            else -> runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                .onFailure { Log.w(TAG, "打不开链接 $link", it) }
        }
    }

    /** 附件：是图就看大图，别的文件交给系统 */
    private fun showAttachment(rel: String) {
        val dir = ws ?: return
        val f = MdNotes.file(dir, rel)
        if (f.extension.lowercase() !in ImageAssets.PICKABLE) {
            Toast.makeText(a, rel, Toast.LENGTH_SHORT).show()
            return
        }
        Bg.submit("读附件大图 $rel") {
            val bmp = ImageAssets.load(f, 2048)
            a.runOnUiThread {
                val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
                if (bmp != null) {
                    root.addView(ImageView(a).apply {
                        setImageBitmap(bmp)
                        adjustViewBounds = true
                    })
                } else {
                    root.addView(Ui.body(a, a.getString(R.string.img_missing)))
                }
                Sheet(a).size(720, 0.8f).title(f.name).content(root)
                    .action(a.getString(R.string.act_done), primary = true).show()
            }
        }
    }

    // ---------- 删除（进 `Notes/.trash/`） ----------

    /**
     * 删一篇 = 把文件**挪进** `Notes/.trash/`（Obsidian 自己的回收站目录；Mac 与本端扫描都跳过 `.` 开头的目录），
     * 不抹掉（红线 11：删除类操作先归档）。同名已在就加 -2。成功后重扫。
     */
    fun delete(rel: String, then: (Boolean) -> Unit) {
        val dir = ws ?: return then(false)
        if (MdNotes.isMirror(rel)) return then(false)      // 服务器镜像只读
        if (rel == current) { handler.removeCallbacks(saveLater); dirty = false }
        val src = MdNotes.file(dir, rel)
        val bin = File(MdNotes.root(dir), ".trash").apply { mkdirs() }
        val used = bin.list()?.toSet().orEmpty()
        val name = MdNotes.availablePath(src.name, used)
        val ok = src.isFile && src.renameTo(File(bin, name))
        Log.i(TAG, "删笔记 $rel → .trash/$name ok=$ok")
        if (ok) { com.xvan.unireader.local.server.ServerSync.noteSaved(dir); refresh { then(true) } } else then(false)
    }

    // ---------- 新建 / 改名 ----------

    /** 新建一篇空笔记（落在 `Notes/` 根，撞名加 -2），扫完交回相对路径（同 Mac `createNote`） */
    fun create(name: String, then: (String) -> Unit) {
        val dir = ws ?: return
        val clean = name.trim().ifEmpty { a.getString(R.string.md_untitled) }
        val used = scan?.notes?.map { it.relPath }?.toSet().orEmpty()
        val rel = MdNotes.availablePath(MdNotes.safeFileName(clean) + ".md", used)
        Bg.submit("新建笔记 $rel") {
            val ok = runCatching { MdNotes.write(MdNotes.file(dir, rel), "") }
                .onFailure { Log.e(TAG, "新建笔记失败 $rel", it) }.isSuccess
            a.runOnUiThread { if (ok) { com.xvan.unireader.local.server.ServerSync.noteSaved(dir); refresh { then(rel) } } }
        }
    }

    /**
     * 改名 = 改文件名（同 Mac `renameNote`）。🔴 指向它的 `[[旧名字]]` 会断链——不改别人的正文（红线 9），
     * 这是用户明确接受的代价。目标已存在就不改。成功交回新相对路径。
     */
    fun rename(rel: String, name: String, then: (String?) -> Unit) = rename(rel, name, null, quiet = false, then = then)

    /**
     * 同上，另可挪到 `Notes/` 里的另一个目录（[folder]：相对 `Notes/`，空串 = 根；null = 原目录；没有就建）。
     * [quiet] = 撞名不弹提示（Agent 调用，原因由工具报给模型）。
     */
    fun rename(rel: String, name: String, folder: String?, quiet: Boolean, then: (String?) -> Unit) {
        val dir = ws ?: return
        val clean = name.trim()
        if (clean.isEmpty() || MdNotes.isMirror(rel)) return then(null)     // 服务器镜像只读
        if (rel == current) flush()
        val item = MdNotes.Item(rel)
        val ext = rel.substringAfterLast('.', "md")
        val toFolder = folder?.trim('/')?.split('/')?.filter { it.isNotBlank() }?.joinToString("/") { MdNotes.safeFileName(it) } ?: item.folder
        val newRel = (if (toFolder.isEmpty()) "" else "$toFolder/") + MdNotes.safeFileName(clean) + "." + ext
        if (newRel == rel) return then(rel)
        val dst = MdNotes.file(dir, newRel)
        if (dst.exists()) {
            if (!quiet) Toast.makeText(a, a.getString(R.string.md_name_taken), Toast.LENGTH_SHORT).show()
            return then(null)
        }
        dst.parentFile?.mkdirs()
        val ok = MdNotes.file(dir, rel).renameTo(dst)
        if (!ok) return then(null)
        if (current == rel) {
            current = newRel
            titleView.text = titleOf(newRel)
        }
        com.xvan.unireader.local.server.ServerSync.noteSaved(dir)
        refresh { then(newRel) }
    }
}
