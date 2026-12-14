package com.xvan.unireader.shared

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import tech.xvanturing.markdownengine.MdTextBlock
import tech.xvanturing.markdownengine.MdThemeColor
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 笔记气泡的正文：**按 Markdown 渲染**（含 `$…$` / `$$…$$` 公式），对齐 Mac 气泡的只读 Markdown 引擎。两模式共用。
 * 2026-12-11 起用自家引擎的 [MdTextBlock] 排版、直接画到页面画布上（`../docs/ANDROID-MDCORE-PLAN.md` S3；原来是 Markwon + StaticLayout）。
 *
 * 排版在一个**固定的参考字号**（[REF_FS]）下做，画的时候整体缩放到气泡字号：气泡宽和字号都与页宽成正比
 * （[NoteBubbleGeom]），所以「宽 ÷ 字号」不随缩放变，捏合缩放时同一份排版结果一直能用，不用每帧重排。
 * 引擎的「点」在这里就是参考字号下的 px：块宽、字号、高度都是这个单位，画时缩放 `fs / REF_FS`。
 *
 * 超过最多行数由引擎截断：最后一行是文字时末尾加「…」，是公式 / 表格行 / 图片时直接截掉（引擎 v0.38.0 `setMaxLines`）。
 * 公式在排版时同步排完，不再有「公式排好后重画」；[register] 留给以后图晚到时（`onChange`）叫画布重画。
 *
 * 缓存按「正文 + 宽字比 + 最多行数」记，挤出缓存的块释放引擎。
 */
object NoteBubbleText {
    /** 参考字号（px）：排版都在这个字号下做 */
    const val REF_FS = 40f
    /** 正文颜色（气泡底色是固定的浅纸色，不跟深浅色走，见 `PadOverlays.drawNoteBubble`） */
    private val TEXT_COLOR = Color.rgb(31, 31, 33)

    private val cache = object : LinkedHashMap<String, MdTextBlock>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MdTextBlock>): Boolean {
            if (size <= 200) return false
            eldest.value.close()
            return true
        }
    }
    private val views = WeakHashMap<View, Unit>()
    private val main = Handler(Looper.getMainLooper())

    /** 画气泡的画布登记一下：块的高度 / 画面变了（图晚到）时叫它重画 */
    fun register(v: View) { views[v] = Unit }

    private fun key(text: String, refW: Int, maxLines: Int, hide: Boolean) = "$refW|$maxLines|${if (hide) 1 else 0}|$text"

    /**
     * 按参考字号排好的块（[contentW] / [fs] 是屏上的排版宽与字号）。气泡底色是固定的浅纸色，不跟深浅色走，
     * 所以一律用引擎的浅色主题 + 固定的深灰正文；标题用小尺度（[MdLook.compact]，同 Mac 气泡）。
     */
    @Suppress("UNUSED_PARAMETER")
    fun layout(ctx: Context, text: String, contentW: Float, fs: Float, maxLines: Int, hide: Boolean = false): MdTextBlock {
        val refW = (contentW / fs * REF_FS).roundToInt().coerceAtLeast(1)
        return cache.getOrPut(key(text, refW, maxLines, hide)) {
            MdTextBlock(refW.toFloat(), REF_FS, maxLines, dark = false).apply {
                MdLook.compact(engine)
                engine.setThemeColor(MdThemeColor.TEXT, TEXT_COLOR)
                hideContent = hide
                markdown = text
                onChange = { main.post { for (v in views.keys) v.invalidate() } }
            }
        }
    }

    /** 排完占多高（屏上 px） */
    fun height(ctx: Context, text: String, contentW: Float, fs: Float, maxLines: Int, hide: Boolean = false): Float =
        layout(ctx, text, contentW, fs, maxLines, hide).height * fs / REF_FS

    /**
     * 点在气泡正文上：点到遮住内容的小眼睛就显示 / 遮住（引擎 v0.47.0 `MdTextBlock.tap`，块自己 `onChange` 叫画布重画，
     * 高度下一次画时按新的算），返回 true；没点到返回 false。[x] / [y] 是相对正文左上角的屏上 px（同 [draw] 的原点）。
     */
    fun tap(b: MdTextBlock, x: Float, y: Float, fs: Float): Boolean {
        val s = fs / REF_FS
        return b.tap(x / s, y / s)
    }

    /** 把正文画到 (x, y)（屏上 px，正文左上角），超出 [clipH] 的部分裁掉 */
    fun draw(c: Canvas, b: MdTextBlock, x: Float, y: Float, fs: Float, clipH: Float) {
        val s = fs / REF_FS
        c.save()
        c.translate(x, y)
        c.clipRect(0f, 0f, b.width * s, clipH)
        c.scale(s, s)
        b.draw(c)
        c.restore()
    }
}
