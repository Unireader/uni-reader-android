package com.xvan.unireader.local

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xvan.unireader.R
import com.xvan.unireader.local.store.Iso
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.PadPanels
import com.xvan.unireader.shared.Pinyin
import com.xvan.unireader.shared.QuickOpenMatch
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui

/**
 * 快速打开（Mac ⌘P 的安卓版，`../docs/QUICK-OPEN-PLAN.md §10`）：「打开文档」弹层（工具栏「打开另一篇」、标签栏「+」）顶上一个搜索框。
 * - 没输入：「最近打开」几条，下面是原来那份整列表（宿主现建，[show] 的 `browse`，带新建 / 导入那几行）；
 * - 输入了：按类别分组的结果（最佳匹配 / PDF / 笔记 / 画板 / 网页 / 习题），每组先列 [PER_GROUP] 条、组尾「显示全部」展开；
 *   匹配规则在 `shared/QuickOpenMatch`（与 Mac 同一套，跨端向量对着）：多段都要中、拼音全拼 / 首字母、跳字模糊、`kind:` / `name:`。
 * 只搜名字（文件、习题组）；目录项、单道题、正文还没接（`../docs/TODO.md`）。
 */
class QuickOpenSheet(private val a: Activity) {

    /** 一条能打开的东西。[lastOpened] = ISO 时间（库里那列），null = 没打开过；[open] 由宿主给（关弹层之后调）。 */
    class Entry(
        val kind: QuickOpenMatch.Kind,
        val title: String,
        val detail: String,
        val icon: Int,
        val opened: Boolean,
        val lastOpened: String?,
        /** 所在位置（PDF 分组、笔记文件夹、习题的书名 · 上级章节）：只用来缩小范围 */
        val context: String = "",
        /** 拿来比的名字（null = [title]）：章节那一级习题只比章节名 */
        val matchName: String? = null,
        val open: () -> Unit,
    ) {
        /** 至少要中在自己的字上（章节那一级习题，同 Mac `needsOwnHit`） */
        val needsOwnHit: Boolean get() = matchName != null
    }

    companion object {
        /** 没输入时「最近打开」列几条（下面还有整份列表，列多了把它挤下去） */
        const val RECENT = 5
        /** 有输入时每组先列几条（同 Mac） */
        const val PER_GROUP = 5

        /** 「最近打开」：文件按上次打开排（新的在前），没打开过的不列。 */
        fun recent(entries: List<Entry>, n: Int = RECENT): List<Entry> =
            entries.filter { it.kind in QuickOpenMatch.Mode.FILES.kinds && it.lastOpened != null }
                .mapNotNull { e -> Iso.instant(e.lastOpened)?.let { e to it } }
                .sortedByDescending { it.second }
                .take(n)
                .map { it.first }

        /** 规整好的可搜内容（拼音要转写，第一次会慢一点：在后台算）。 */
        fun fields(entries: List<Entry>): List<QuickOpenMatch.Fields> = entries.map { e ->
            val name = e.matchName ?: e.title
            QuickOpenMatch.Fields(e.kind, name, e.context, pinyin = Pinyin.of(name), needsOwnHit = e.needsOwnHit)
        }
    }

    private var dlg: AlertDialog? = null
    private var fields: List<QuickOpenMatch.Fields>? = null
    private val expanded = HashSet<QuickOpenMatch.Section>()

    /** 测试看结果用：当前列着的条目（按显示顺序） */
    val shown = ArrayList<Entry>()

    lateinit var edit: android.widget.EditText
        private set
    private lateinit var results: LinearLayout
    private lateinit var browseBox: LinearLayout

    /**
     * 弹出来。[browse] 往给的盒子里填没输入时的整份列表（点了里面的行自己调 `dismiss`）；[title] 弹层标题。
     */
    fun show(title: String, entries: List<Entry>, browse: (LinearLayout, () -> Unit) -> Unit): AlertDialog {
        edit = PadPanels.inputBox(a, a.getString(R.string.qo_hint)).apply {
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_GO) { shown.firstOrNull()?.let(::pick); true } else false
            }
        }
        results = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        browseBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(results)
            addView(browseBox)
        }
        val sheet = Sheet(a).title(title).header(edit).content(body)
        sheet.action(a.getString(R.string.act_cancel))
        browse(browseBox) { dlg?.dismiss() }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                expanded.clear()
                render(entries)
                sheet.scroller.scrollTo(0, 0)
            }
        })
        render(entries)
        dlg = sheet.show()
        Bg.submit("快速打开：规整条目") {
            val f = fields(entries)
            a.runOnUiThread {
                fields = f
                if (edit.text.isNotBlank()) render(entries)
            }
        }
        return dlg!!
    }

    private fun pick(e: Entry) {
        dlg?.dismiss()
        e.open()
    }

    private fun render(entries: List<Entry>) {
        results.removeAllViews()
        shown.clear()
        val q = QuickOpenMatch.parse(edit.text.toString())
        if (q.isEmpty && QuickOpenMatch.itemKinds(q, null) == null) {
            browseBox.visibility = View.VISIBLE
            val r = recent(entries)
            if (r.isNotEmpty()) {
                results.addView(Ui.groupTitle(a, a.getString(R.string.qo_recent), top = 4))
                for (e in r) addRow(e)
                results.addView(Ui.divider(a), LinearLayout.LayoutParams(-1, 1).apply { topMargin = Ui.dp(a, 8) })
            }
            return
        }
        browseBox.visibility = View.GONE
        val f = fields
        if (f == null && !q.isEmpty) {   // 拼音还在算（第一次几百毫秒）：算完会再进来
            results.addView(Ui.body(a, a.getString(R.string.qo_loading)).apply { setPadding(0, Ui.dp(a, 8), 0, 0) })
            return
        }
        val groups = if (f == null || q.isEmpty) browseKinds(entries, q) else QuickOpenMatch.groups(f, q, null, topHit = true) { sec ->
            if (sec == QuickOpenMatch.Section.TOP) 1 else if (sec in expanded) Int.MAX_VALUE else PER_GROUP
        }
        if (groups.isEmpty()) {
            results.addView(Ui.body(a, a.getString(R.string.qo_none)).apply { setPadding(0, Ui.dp(a, 8), 0, 0) })
            return
        }
        for ((n, g) in groups.withIndex()) {
            results.addView(Ui.groupTitle(a, sectionTitle(g.section), top = if (n == 0) 4 else 16))
            for (i in g.items) addRow(entries[i])
            if (g.total > g.items.size && g.section != QuickOpenMatch.Section.TOP) {
                results.addView(
                    Ui.textButton(a, a.getString(R.string.qo_more, g.total)) {
                        expanded.add(g.section)
                        render(entries)
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
        }
    }

    /** 只写了 `kind:`（没别的字）：那几类全列，按原顺序（同 Mac 选了范围不输入）。 */
    private fun browseKinds(entries: List<Entry>, q: QuickOpenMatch.Query): List<QuickOpenMatch.Group> {
        val kinds = QuickOpenMatch.itemKinds(q, null) ?: return emptyList()
        return entries.indices.filter { entries[it].kind in kinds }
            .groupBy { QuickOpenMatch.Section.of(entries[it].kind) }
            .toSortedMap()
            .map { (sec, idx) -> QuickOpenMatch.Group(sec, idx, idx.size) }
    }

    private fun sectionTitle(s: QuickOpenMatch.Section): String = a.getString(
        when (s) {
            QuickOpenMatch.Section.TOP -> R.string.qo_top
            QuickOpenMatch.Section.RECENT -> R.string.qo_recent
            QuickOpenMatch.Section.PDF -> R.string.qo_pdf
            QuickOpenMatch.Section.MARKDOWN -> R.string.md_group
            QuickOpenMatch.Section.BOARD -> R.string.board_group
            QuickOpenMatch.Section.WEB -> R.string.web_group
            QuickOpenMatch.Section.EXERCISES -> R.string.ex_title
            QuickOpenMatch.Section.TOC, QuickOpenMatch.Section.CONTENT -> R.string.qo_pdf   // 这两类还没接，不会出现
        },
    )

    /** 一行：图标 + 名字（已在标签页里的用强调色）+ 第二行小字（哪一类、在哪）。 */
    private fun addRow(e: Entry) {
        shown += e
        val tint = if (e.opened) Ui.accent(a) else Ui.onSurface(a)
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.onSurface(a))
            setPadding(Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10))
            setOnClickListener { pick(e) }
            addView(
                ImageView(a).apply {
                    setImageResource(e.icon)
                    imageTintList = android.content.res.ColorStateList.valueOf(tint)
                },
                LinearLayout.LayoutParams(Ui.dp(a, 20), Ui.dp(a, 20)).apply { marginEnd = Ui.dp(a, 12) },
            )
            addView(
                LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(a).apply {
                        text = e.title
                        textSize = 15f
                        setTextColor(tint)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    if (e.detail.isNotEmpty()) {
                        addView(Ui.body(a, e.detail).apply {
                            textSize = 12f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                    }
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        results.addView(row)
    }
}
