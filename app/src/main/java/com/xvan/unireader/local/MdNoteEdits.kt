package com.xvan.unireader.local

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.xvan.unireader.R
import com.xvan.unireader.shared.MdLook
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui
import tech.xvanturing.markdownengine.MarkdownStaticView
import tech.xvanturing.markdownengine.MarkdownView
import tech.xvanturing.markdownengine.MdEngine
import tech.xvanturing.markdownengine.MdLinkUrlClick
import tech.xvanturing.markdownengine.MdMathClick

/**
 * 笔记编辑区里两个弹出框（同 Mac `LinkURLPopover` / `MathPopover`，`../docs/MARKDOWN-NOTES-PLAN.md §29`、`§30`）：
 * - 编辑时收成图标的**链接地址**，点图标改（引擎 `collapseLinkUrls` / `onLinkUrlClick`）；
 * - 编辑时照样显示成公式的**长公式**，点它（或选中按回车）改，框里实时预览、写错有提示（引擎 `collapseLongMath` / `onMathClick` / `replaceMath`）。
 * 两个都可以在笔记的「⋯」菜单里关（[collapseLinks] / [collapseMath]，默认开，同 Mac 设置 › Markdown）。
 * 写回的判断（[linkUrl] / [tex] / [stillThere]）是纯函数，JVM 单测 `MdNoteEditsTest`。
 */
object MdNoteEdits {
    private const val PREFS = "markdown"
    private const val KEY_LINKS = "collapseLinkUrls"
    private const val KEY_MATH = "collapseLongMath"

    /** 多长算长公式（TeX 字符数，不算 `$`；同 Mac `MathPopover.longLength`）。 */
    const val LONG_MATH = 40

    fun collapseLinks(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LINKS, true)
    fun collapseMath(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MATH, true)
    fun setCollapseLinks(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_LINKS, on).apply()
    fun setCollapseMath(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MATH, on).apply()

    // ---------- 写回的判断（纯函数） ----------

    /** 要写回的新地址：去掉首尾空白、空格写成 `%20`（`[文字](地址)` 的地址里不能有空格）；空的 / 没变 = null（不写）。同 Mac `LinkURLPopover.apply`。 */
    fun linkUrl(input: String, old: String): String? {
        val url = input.trim().replace(" ", "%20")
        return if (url.isEmpty() || url == old) null else url
    }

    /** 要写回的新公式：去掉首尾空白；空的 / 没变 = null。同 Mac `MathPopover.apply`。 */
    fun tex(input: String, old: String): String? {
        val t = input.trim()
        return if (t.isEmpty() || t == old.trim()) null else t
    }

    /** 弹框打开时那一段原文还在原处（弹框开着时别处改了正文，范围就不是它了，不写）。 */
    fun stillThere(text: String, start: Int, length: Int, old: String): Boolean =
        start >= 0 && start + length <= text.length && text.regionMatches(start, old, 0, old.length) && old.length == length

    // ---------- 弹出框 ----------

    /** 链接地址：一个能折行看全的地址框 +「取消」「确定」。 */
    fun editLinkUrl(a: Activity, view: MarkdownView, click: MdLinkUrlClick) {
        val field = EditText(a).apply {
            setText(click.url)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Ui.onSurface(a))
            maxLines = 5
            setSelection(text.length)
        }
        Sheet(a).size(560, 0.6f).title(a.getString(R.string.md_link_address)).content(field)
            .action(a.getString(R.string.act_cancel))
            .action(a.getString(R.string.act_ok), primary = true) {
                val url = linkUrl(field.text.toString(), click.url) ?: return@action
                if (!stillThere(view.text, click.urlStart, click.urlLength, click.url)) return@action gone(a)
                view.replace(click.urlStart, click.urlLength, url)
            }
            .show()
        field.requestFocus()
    }

    /** 长公式：等宽源码框 + 实时预览（引擎只读视图，只排这一个公式）+ 写错时的提示 +「取消」「确定」。 */
    fun editMath(a: Activity, view: MarkdownView, click: MdMathClick) {
        val original = view.text.let { t -> if (click.start + click.length <= t.length) t.substring(click.start, click.start + click.length) else "" }
        val field = EditText(a).apply {
            setText(click.tex)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(Ui.onSurface(a))
            maxLines = 6
            setSelection(text.length)
        }
        val preview = MarkdownStaticView(a).apply { MdLook.system(engine, a) }
        val error = Ui.body(a, "").apply {
            textSize = 13f
            setTextColor(Ui.col(a, R.color.danger))
            visibility = View.GONE
        }
        fun refresh() {
            val t = field.text.toString()
            preview.markdown = if (click.block) "$$\n$t\n$$" else "$$t$"
            val err = if (t.isBlank()) null else MdEngine.mathError(t, click.block)
            error.text = err.orEmpty()
            error.visibility = if (err == null) View.GONE else View.VISIBLE
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        refresh()
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(field, LinearLayout.LayoutParams(-1, -2))
            addView(preview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(a, 12) })
            addView(error, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(a, 6) })
        }
        val title = a.getString(if (click.block) R.string.md_display_formula else R.string.md_formula)
        Sheet(a).size(640, 0.8f).title(title).content(box)
            .action(a.getString(R.string.act_cancel))
            .action(a.getString(R.string.act_ok), primary = true) {
                val tex = tex(field.text.toString(), click.tex) ?: return@action
                if (!stillThere(view.text, click.start, click.length, original)) return@action gone(a)
                view.replaceMath(click, tex)
            }
            .show()
        field.requestFocus()
    }

    /** 弹框开着时那一段被别处改掉了：不写，说一句。 */
    private fun gone(a: Activity) = Toast.makeText(a, a.getString(R.string.md_edit_target_changed), Toast.LENGTH_SHORT).show()
}
