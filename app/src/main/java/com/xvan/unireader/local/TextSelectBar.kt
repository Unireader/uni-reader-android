package com.xvan.unireader.local

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import com.xvan.unireader.R
import com.xvan.unireader.shared.HL_BOX
import com.xvan.unireader.shared.HL_FILL
import com.xvan.unireader.shared.HL_STRIKE
import com.xvan.unireader.shared.HL_UNDERLINE
import com.xvan.unireader.shared.PadConst
import com.xvan.unireader.shared.TextSelection
import com.xvan.unireader.shared.Ui
import com.xvan.unireader.shared.Ui.setActive
import com.xvan.unireader.shared.Ui.setBackgroundKeepPadding

/**
 * 划字之后浮出来的那条动作条：**三种画法 + 四色高亮 + 批注 + 复制**。
 *
 * 对应 Mac 的阅读区右键菜单（`ReaderView.readerContextMenu` 的选区分支：Add Note / 每种画法一个
 * Highlight 子菜单 / Copy）——平板上没有右键，选完直接把这几件事摆出来。画法是一个三选一开关，
 * 色点按当前画法落（同 Mac 的「按画法分子菜单再挑颜色」）；选过的画法记在本机，下次还是它。
 *
 * **贴屏幕底部居中，不跟着选区跑**：跟着选区的话，一边拖一边它就在指头底下乱窜，
 * 还会挡住正在划的那几行；而这条只在松手之后才有用。
 */
class TextSelectBar(private val ctx: Context) {

    /** 点了某个荧光色（第二个参数 = 当前画法 HL_*） */
    var onHighlight: (IntArray, Int) -> Unit = { _, _ -> }
    /** 点了「批注」 */
    var onAnnotate: () -> Unit = {}

    private var selection: TextSelection? = null

    private val prefs = ctx.getSharedPreferences("textSelect", Context.MODE_PRIVATE)
    /** 当前画法（本机偏好，同 Mac `quickHighlightColor` 那种「记住上次」） */
    private var style = prefs.getInt("hlStyle", HL_FILL).takeIf { it in HL_FILL..HL_STRIKE } ?: HL_FILL
    private val styleButtons = ArrayList<Pair<Int, ImageButton>>(4)

    /**
     * 这条浮条的视图。**由宿主自己 addView 定 z 序**（同 `ScratchController.barView` 的做法）——
     * 这里 `bringToFront` 的话它会盖到抽屉上面去。
     */
    val view: View by lazy { build() }

    /** 宿主用的布局参数：贴底居中，左右至少留 8dp（窄屏时浮条按这个宽度折行，见 [Bar]） */
    fun layoutParams(): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = Ui.dp(ctx, 24)
            leftMargin = Ui.dp(ctx, 8)
            rightMargin = Ui.dp(ctx, 8)
        }

    /** 横屏手机侧边的导航栏 / 挖孔：浮条左右让开它们，折行按让开后的宽度算 */
    fun setSideInsets(left: Int, right: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.leftMargin = Ui.dp(ctx, 8) + left
        lp.rightMargin = Ui.dp(ctx, 8) + right
        view.layoutParams = lp
    }

    fun show(sel: TextSelection?) {
        selection = sel
        view.visibility = if (sel == null || sel.isEmpty) View.GONE else View.VISIBLE
    }

    fun hide() = show(null)

    private fun build(): View {
        val styles = segment()
        for ((st, icon, desc) in listOf(
            Triple(HL_FILL, R.drawable.ic_hl_fill, "铺色"),
            Triple(HL_UNDERLINE, R.drawable.ic_hl_underline, "画线"),
            Triple(HL_BOX, R.drawable.ic_hl_box, "画框"),
            Triple(HL_STRIKE, R.drawable.ic_hl_strike, "删除线"),
        )) {
            val b = Ui.iconButton(ctx, icon, desc) { pickStyle(st) }
            styleButtons.add(st to b)
            styles.addView(b)
        }
        syncStyles()
        val swatches = segment()
        for ((name, rgb) in PadConst.HIGHLIGHT_PALETTE) swatches.addView(swatch(name, rgb))
        val actions = segment()
        actions.addView(Ui.textButton(ctx, "批注", primary = true) { onAnnotate() })
        actions.addView(Ui.textButton(ctx, "复制") { copy() })
        return Bar(ctx, styles, swatches, actions).apply {
            visibility = View.GONE
            val pad = Ui.dp(ctx, 8)
            setPadding(pad, pad, pad, pad)
            setBackgroundKeepPadding(Ui.round(Ui.container(ctx), 14, ctx, Ui.outline(ctx)))
        }
    }

    private fun segment() = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /**
     * 浮条的排法（2026-12-11 用户：手机上显示不全）：放得下就一行「画法 · 色点 · 批注 / 复制」；
     * 放不下（手机竖屏，一行要 ~450dp）折成两行——上行「画法 · 批注 / 复制」、下行色点；还放不下就三段各占一行。
     * 每行在浮条里居中。
     */
    @SuppressLint("ViewConstructor")
    private class Bar(
        c: Context,
        private val styles: View,
        private val swatches: View,
        private val actions: View,
    ) : ViewGroup(c) {
        private val gap = Ui.dp(c, 8)
        private val vGap = Ui.dp(c, 6)
        private var rows: List<List<View>> = emptyList()

        init {
            addView(styles); addView(swatches); addView(actions)
        }

        private fun rowW(r: List<View>) = r.sumOf { it.measuredWidth } + gap * (r.size - 1)
        private fun rowH(r: List<View>) = r.maxOf { it.measuredHeight }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            for (i in 0 until childCount) getChildAt(i).measure(unspec, unspec)
            val avail = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
                else MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
            val one = listOf(styles, swatches, actions)
            val two = listOf(listOf(styles, actions), listOf(swatches))
            rows = when {
                rowW(one) <= avail -> listOf(one)
                two.all { rowW(it) <= avail } -> two
                else -> one.map { listOf(it) }
            }
            val w = rows.maxOf { rowW(it) } + paddingLeft + paddingRight
            val h = rows.sumOf { rowH(it) } + vGap * (rows.size - 1) + paddingTop + paddingBottom
            setMeasuredDimension(resolveSize(w, widthSpec), resolveSize(h, heightSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val inner = r - l - paddingLeft - paddingRight
            var y = paddingTop
            for (row in rows) {
                val h = rowH(row)
                var x = paddingLeft + ((inner - rowW(row)) / 2).coerceAtLeast(0)
                for (v in row) {
                    val top = y + (h - v.measuredHeight) / 2
                    v.layout(x, top, x + v.measuredWidth, top + v.measuredHeight)
                    x += v.measuredWidth + gap
                }
                y += h + vGap
            }
        }
    }

    /** 一枚荧光色：**就画成那个颜色的圆点**，不写色名——四个色块一眼比四个字快 */
    private fun swatch(name: String, rgb: IntArray): View = View(ctx).apply {
        val d = Ui.dp(ctx, 28)
        layoutParams = LinearLayout.LayoutParams(d, d).apply { marginStart = Ui.dp(ctx, 3); marginEnd = Ui.dp(ctx, 3) }
        background = Ui.round(Color.rgb(rgb[0], rgb[1], rgb[2]), 14, ctx, Ui.outline(ctx))
        contentDescription = "高亮：$name"
        setOnClickListener { onHighlight(rgb, style) }
    }

    private fun pickStyle(st: Int) {
        style = st
        prefs.edit().putInt("hlStyle", st).apply()
        syncStyles()
    }

    private fun syncStyles() {
        for ((st, b) in styleButtons) b.setActive(st == style, Ui.onSurface(ctx), Ui.accent(ctx))
    }

    private fun copy() {
        val text = selection?.text.orEmpty()
        if (text.isEmpty()) return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("UniReader", text))
        Toast.makeText(ctx, "已复制 ${text.length} 字", Toast.LENGTH_SHORT).show()
    }
}
