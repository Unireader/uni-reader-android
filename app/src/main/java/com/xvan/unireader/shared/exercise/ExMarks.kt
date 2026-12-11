package com.xvan.unireader.shared.exercise

import tech.xvanturing.markdownengine.MarkdownStaticView

/**
 * 题目上的高亮与可选中的正文（`../docs/EXERCISE-PLAN.md §32`，同 Mac `StaticMarkdownView.highlights` / `selectionMenu`）。
 *
 * 正文是自家引擎的只读视图（`../docs/ANDROID-MDCORE-PLAN.md` S2，2026-12-11 起；原来是 Markwon 的一串 TextView）。
 * 高亮的位置按**正文源码**数（同 Mac `plainText`，换引擎后两端一样）：找 `text` 在源码里的第 `nth` 处，交给引擎画底色。
 */
object ExMarks {

    /** 判完的题上那种荧光黄（原 `==高亮==` 插件的颜色） */
    const val MARK_COLOR = 0x66FFD60A

    /** 一处要上底色的字。 */
    data class Hl(val text: String, val nth: Int, val color: Int)

    /** 高亮的位置按它数：正文源码 */
    fun plain(v: MarkdownStaticView): String = v.markdown

    /** 同 Mac `ExerciseMark.locate`：[text] 在 [plain] 里第 [nth] 处（可重叠地数）；找不到 → null。 */
    fun locate(text: String, nth: Int, plain: String): IntRange? {
        if (text.isEmpty()) return null
        var from = 0
        var k = 0
        while (from < plain.length) {
            val i = plain.indexOf(text, from)
            if (i < 0) return null
            if (k == nth) return i until i + text.length
            k++
            from = i + 1
        }
        return null
    }

    /** 同 Mac `ExerciseMark.make`：[plain] 里 [start]..[end] 记成一处高亮；只选了空白 / 越界 → null。 */
    fun make(field: String, start: Int, end: Int, plain: String): ExMarkView? {
        if (start < 0 || end <= start || end > plain.length) return null
        val text = plain.substring(start, end)
        if (text.isBlank()) return null
        var nth = 0
        var from = 0
        while (true) {
            val i = plain.indexOf(text, from)
            if (i < 0 || i >= start) break
            nth++
            from = i + 1
        }
        return ExMarkView(field, text, nth)
    }

    /** 给 [v] 的文字重上底色（换掉上一次的）。 */
    fun apply(v: MarkdownStaticView, list: List<Hl>) {
        val plain = v.markdown
        v.setHighlights(list.mapNotNull { h -> locate(h.text, h.nth, plain)?.let { it to h.color } })
    }

    /** 视图像素 (x, y) 处最近的源码位置（只读视图不自己滚动，没有滚动偏移；同原来 `TextView.getOffsetForPosition`）。 */
    fun positionAt(v: MarkdownStaticView, x: Float, y: Float): Int {
        val d = v.resources.displayMetrics.density
        return v.engine.indexAt((x - v.paddingLeft) / d, (y - v.paddingTop) / d)
    }

    /** 选中一段文字后多给的菜单项：标题 + 点了做什么。 */
    class Item(val title: String, val run: () -> Unit)

    /**
     * 让 [v] 的文字能不能选中。[menu] 给了 = 能选（判完的题）：选中后浮出来的菜单多几项（[menu] 按选中的源码范围现算）；
     * 没给 = 不能选，触摸全交给父视图（作答时点选项正文就是点选，别让文字把触摸吃掉）。
     */
    fun setSelectable(v: MarkdownStaticView, menu: ((start: Int, end: Int) -> List<Item>)?) {
        v.selectable = menu != null
        v.selectionMenuItems = menu?.let { m -> { s: Int, e: Int -> m(s, e).map { it.title to it.run } } }
    }
}
