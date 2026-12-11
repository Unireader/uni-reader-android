package com.xvan.unireader.shared

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 叠层绘制：文字笔记标记 / 橡皮尺寸圆环 / 框选移动高亮 / 环形选笔盘 / 长按进度环。
 * 全部逐分支移植自 `web/src/lib/render.ts` 的对应函数。
 *
 * 环形盘与进度环的**判定全部在 Mac**（长按检测、扇区命中、选中提交），这里只照着下发状态画，
 * 不做任何判定；几何常量必须与 `PadConst.RD`/`PR`（进而与 Mac 的 `RadialLayout`）一致。
 */
class PadOverlays(private val density: Float) {

    private fun dp(v: Float) = v * density

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()
    private val rect = RectF()
    private val rect2 = RectF()   // 扇区内圈（onDraw 里不新建对象）
    // 图标画在扇区循环内部，必须用独立的 RectF——共用会把外圈那个 rect 冲掉，后续扇区的弧就画歪了
    private val rectIcon = RectF()

    /** 文字居中的基线偏移（Canvas 的 y 是基线，网页 textBaseline:middle 是视觉中线） */
    private fun centerBaseline(): Float {
        val fm = textPaint.fontMetrics
        return -(fm.ascent + fm.descent) / 2f
    }

    // ---------- 文字笔记标记 ----------

    /**
     * 文字笔记图钉：**扁平圆底 + 图标 + 0.5 描边**，逐项对齐 Mac `PageCellView.notePin`
     * （2026-09-04 用户要求「和 macOS 端对齐」）。
     *
     * 从前这里是「蓝底圆 + 正文首字」，跟 Mac 的「通用暖黄 / 类型色 + `note.text` 图标」
     * 完全不是一个东西；尺寸也从 `页宽×0.02` 改成固定 dp（见 [PadConst.PIN]）。
     *
     * [rgb] = 底色（通用暖黄或笔记类型色，调用方按 `type_id` 查好）；
     * [icon] = 画在圆里的图标，null = 通用（对应 Mac 的 SF Symbol `note.text`）。
     * **无渐变/高光/投影**（红线：不拟物）。
     */
    fun drawNoteMarker(c: Canvas, x: Float, y: Float, r: Float, rgb: IntArray, icon: Drawable? = null) {
        p.style = Paint.Style.FILL
        p.color = Color.rgb(rgb[0], rgb[1], rgb[2])
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.5f)
        p.color = Color.argb(38, 0, 0, 0)      // Mac：黑 0.15
        c.drawCircle(x, y, r, p)
        val s = r * 2f * PadConst.PIN.ICON
        if (icon != null) {
            // Mac 的图标是黑 0.75 —— 底色是浅的暖黄/类型色，深色图标才读得出
            icon.setTint(Color.argb(191, 0, 0, 0))
            icon.setBounds((x - s / 2f).toInt(), (y - s / 2f).toInt(), (x + s / 2f).toInt(), (y + s / 2f).toInt())
            icon.draw(c)
        } else {
            drawNoteGlyph(c, x - s / 2f, y - s / 2f, s)
        }
    }

    /**
     * 通用笔记图标（对应 Mac 的 SF Symbol `note.text`）：一张纸 + 三条横线。
     * **画出来的**，同 [drawEditIcon] 的理由——字符/emoji 的字形随系统字体走，各机器长得都不一样。
     * 坐标是 24 网格，与 `tools/icons/gen.py` 的口径一致（描边 1.8 round）。
     */
    private fun drawNoteGlyph(c: Canvas, x: Float, y: Float, s: Float) {
        val u = s / 24f
        fun px(v: Float) = x + v * u
        fun py(v: Float) = y + v * u
        p.style = Paint.Style.STROKE
        p.color = Color.argb(191, 0, 0, 0)
        p.strokeWidth = max(dp(0.6f), 1.8f * u)
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        rect.set(px(4f), py(3f), px(20f), py(21f))
        c.drawRoundRect(rect, 2.5f * u, 2.5f * u, p)
        c.drawLine(px(8f), py(8f), px(16f), py(8f), p)
        c.drawLine(px(8f), py(12f), px(16f), py(12f), p)
        c.drawLine(px(8f), py(16f), px(13f), py(16f), p)
        p.strokeCap = Paint.Cap.BUTT
        p.strokeJoin = Paint.Join.MITER
    }

    /**
     * 划字选区的铺色（选字模式拖动中/选好后）：系统选择蓝的半透明块，圆角同文字铺色。
     * 画在页图之上、墨迹之下 —— 盖在墨迹上就会挡住自己写的字（同 [drawTextFill] 的层序理由）。
     */
    fun drawTextSelection(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        rect.set(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        p.style = Paint.Style.FILL
        p.color = Color.argb(PadConst.TEXT_SEL_A, 31, 111, 235)
        val r = dp(2f)
        c.drawRoundRect(rect, r, r, p)
    }

    /** 全文搜索的命中框：琥珀色铺底（[strong] = 用户点的那一处，深一档）。夜间反色只作用于页图，这层照旧。 */
    fun drawSearchMark(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, strong: Boolean) {
        rect.set(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        p.style = Paint.Style.FILL
        p.color = if (strong) Color.argb(150, 255, 149, 0) else Color.argb(90, 255, 204, 0)
        val r = dp(2f)
        c.drawRoundRect(rect, r, r, p)
    }

    // ---------- 文字笔记展开气泡 ----------

    /**
     * 一条展开的笔记气泡：纸白底 + 发丝描边 + 深灰正文，右上角可选铅笔。
     * **无投影无渐变**（红线：不拟物）；夜间只反转页图那一层，故气泡照旧可读。
     *
     * 尺寸/位置由 [NoteBubbleGeom] 算好（页宽的比例，三端同一套数），这里只负责画。
     */
    fun drawNoteBubble(c: Canvas, b: NoteBubbleGeom.Box, text: tech.xvanturing.markdownengine.MdTextBlock) {
        drawBubbleFrame(c, b)

        // 正文：Markdown 渲染好的排版（见 NoteBubbleText），裁在内边距以内
        NoteBubbleText.draw(c, text, b.x + b.pad, b.y + b.pad, b.fs, b.h - b.pad * 2f)
        if (b.edit > 0f) {   // 右上角「编辑」图标（热区 = 这块方形，见 PageCanvasView.noteEditHit）
            val s = b.edit * NoteBubbleGeom.ICON
            drawEditIcon(
                c,
                b.x + b.w - b.edit / 2f - b.pad * 0.4f - s / 2f,
                b.y + b.edit / 2f + b.pad * 0.4f - s / 2f,
                s,
            )
        }
    }

    /** 气泡外框：浅纸色底 + 一圈淡描边（文字气泡与图片气泡共用） */
    fun drawBubbleFrame(c: Canvas, b: NoteBubbleGeom.Box) {
        rect.set(b.x, b.y, b.x + b.w, b.y + b.h)
        val rad = min(b.fs * NoteBubbleGeom.RADIUS, min(b.w, b.h) / 2f)
        p.style = Paint.Style.FILL
        p.color = Color.argb(247, 255, 253, 242)
        c.drawRoundRect(rect, rad, rad, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f)
        p.color = Color.argb(46, 0, 0, 0)
        c.drawRoundRect(rect, rad, rad, p)
    }

    /**
     * 「编辑」图标：**画出来的**（原先是 `✎` 字符，字形随系统字体走、各机器长得都不一样还飘基线）。
     * 形状照 macOS 的 SF Symbol `square.and.pencil`：右上角开口的方框 + 斜插出去的铅笔——
     * 裸铅笔在这个尺寸下读起来只是一道斜杠（2026-08-27 用户报「有点丑」）。
     * 坐标是 24 网格；**web `render.ts drawEditIcon` 是同一组数，改一边必须同步另一边**。
     */
    private fun drawEditIcon(c: Canvas, x: Float, y: Float, s: Float) {
        val u = s / 24f
        val col = Color.argb(140, 0, 0, 0)
        fun px(v: Float) = x + v * u
        fun py(v: Float) = y + v * u
        val r = 3f
        // 方框：右上角开口（缺口留给铅笔），另三角圆角 3
        path.reset()
        path.moveTo(px(14f), py(4.5f))
        path.lineTo(px(4.5f + r), py(4.5f))
        path.quadTo(px(4.5f), py(4.5f), px(4.5f), py(4.5f + r))
        path.lineTo(px(4.5f), py(19.5f - r))
        path.quadTo(px(4.5f), py(19.5f), px(4.5f + r), py(19.5f))
        path.lineTo(px(19.5f - r), py(19.5f))
        path.quadTo(px(19.5f), py(19.5f), px(19.5f), py(19.5f - r))
        path.lineTo(px(19.5f), py(10f))
        p.style = Paint.Style.STROKE
        p.color = col
        p.strokeWidth = maxOf(1f, 2f * u)
        p.strokeJoin = Paint.Join.ROUND
        p.strokeCap = Paint.Cap.ROUND
        c.drawPath(path, p)
        p.strokeJoin = Paint.Join.MITER
        p.strokeCap = Paint.Cap.BUTT

        // 铅笔：笔杆 + 笔尖（填充，小尺寸下比描边清楚）
        p.style = Paint.Style.FILL
        path.reset()
        path.moveTo(px(19.08f), py(3.08f))
        path.lineTo(px(20.92f), py(4.92f))
        path.lineTo(px(14.92f), py(10.92f))
        path.lineTo(px(13.08f), py(9.08f))
        path.close()
        path.moveTo(px(13.08f), py(9.08f))
        path.lineTo(px(14.92f), py(10.92f))
        path.lineTo(px(12.44f), py(11.56f))
        path.close()
        c.drawPath(path, p)
    }


    // ---------- 文字铺色（高亮 kind=3 / 选区注解 kind=0 的底色） ----------

    /**
     * 铺一行选区色。**画在页图之上、墨迹之下**，与 Mac `PageCellView` 的层序一致——
     * 反过来的话荧光色会盖住自己写的笔记。圆角 2dp 同 Mac 的 `fillNorm`。
     */
    fun drawTextFill(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, style: Int = HL_FILL) {
        rect.set(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        p.color = color
        val r = dp(2f)
        val pt = dp(1f)   // Mac 那几个量是「屏幕点」，这里换成 dp（同样不随缩放变）
        when (style) {
            // 画线：行框底边一条圆头线，线宽 max(1.5pt, 行高×0.07)，两头各外伸 1pt（同 Mac `PageMarksLayer`）
            HL_UNDERLINE -> {
                val w = maxOf(1.5f * pt, rect.height() * 0.07f)
                val y = rect.bottom + w * 0.5f
                p.style = Paint.Style.STROKE
                p.strokeWidth = w
                p.strokeCap = Paint.Cap.ROUND
                c.drawLine(rect.left - pt, y, rect.right + pt, y, p)
                p.strokeCap = Paint.Cap.BUTT
            }
            // 删除线：同画线的线宽与外伸，压在行框垂直中间
            HL_STRIKE -> {
                val w = maxOf(1.5f * pt, rect.height() * 0.07f)
                p.style = Paint.Style.STROKE
                p.strokeWidth = w
                p.strokeCap = Paint.Cap.ROUND
                c.drawLine(rect.left - pt, rect.centerY(), rect.right + pt, rect.centerY(), p)
                p.strokeCap = Paint.Cap.BUTT
            }
            // 画框：行框外扩 (1.5pt, 1pt)，1.5pt 描边、圆角 2pt
            HL_BOX -> {
                rect.inset(-1.5f * pt, -pt)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1.5f * pt
                c.drawRoundRect(rect, r, r, p)
            }
            else -> {
                p.style = Paint.Style.FILL
                c.drawRoundRect(rect, r, r, p)
            }
        }
    }

    // ---------- 橡皮尺寸圆环 ----------

    /** 双描边（外暗内亮）保证在白页/夜间反转页上都可读；半径 = eraserSize × 当前页显示宽 */
    fun drawEraserRing(c: Canvas, x: Float, y: Float, r: Float) {
        p.style = Paint.Style.STROKE
        p.color = Color.argb(128, 0, 0, 0)
        p.strokeWidth = dp(3f)
        c.drawCircle(x, y, r, p)
        p.color = Color.argb(230, 255, 255, 255)
        p.strokeWidth = dp(1.5f)
        c.drawCircle(x, y, r, p)
    }

    // ---------- 书签缎带（`../docs/REQUIREMENTS.md §1.9`） ----------

    /**
     * 贴页右缘的一面小红旗，右端切一个 V 口（真书里夹出来的那条丝带的样子）。
     * 扁平纯色 + 0.5 描边，**无渐变/高光/投影**（红线）。(x, y) = 缎带中心。
     *
     * 形状与尺寸逐项对齐 Mac 的 `BookmarkRibbon` + `ribbonW/H`——两端看到的是同一面旗；
     * 形状本身就是「这是书签」的信号，于是与另外两种圆形标记（文字注解 / 草稿纸图钉）
     * 一眼分得开，不必靠颜色去记（Mac 端首版做成圆图钉，用户根本没注意到）。
     */
    fun drawBookmarkRibbon(c: Canvas, x: Float, y: Float) {
        val w = dp(PadConst.BM.W)
        val h = dp(PadConst.BM.H)
        val notch = dp(PadConst.BM.NOTCH)
        val l = x - w / 2f
        val t = y - h / 2f
        path.reset()
        path.moveTo(l, t)
        path.lineTo(l + w, t)
        path.lineTo(l + w - notch, y)
        path.lineTo(l + w, t + h)
        path.lineTo(l, t + h)
        path.close()
        p.style = Paint.Style.FILL
        p.color = Color.argb(255, 214, 60, 60)          // 与 Mac 的缎带同色
        c.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.5f)
        p.color = Color.argb(46, 0, 0, 0)               // 0.18 黑，压在白页/深色页上都还看得出边
        c.drawPath(path, p)
    }

    /** 回顾点：淡紫圆底 + 深色循环箭头（与 Mac `ReaderMarkColors.reviewMarker` 同色），扁平、无渐变 */
    fun drawReviewDot(c: Canvas, x: Float, y: Float, d: Float) {
        val r = d / 2f
        p.style = Paint.Style.FILL
        p.color = Color.argb(255, 199, 179, 250)
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.5f)
        p.color = Color.argb(38, 0, 0, 0)
        c.drawCircle(x, y, r, p)
        // 循环箭头：一段 270° 的弧 + 末端一个小三角
        val a = r * 0.48f
        p.strokeWidth = dp(1.4f)
        p.strokeCap = Paint.Cap.ROUND
        p.color = Color.argb(191, 0, 0, 0)
        c.drawArc(x - a, y - a, x + a, y + a, -60f, 270f, false, p)
        p.strokeCap = Paint.Cap.BUTT
        val ang = Math.toRadians(-60.0)
        val ex = x + a * Math.cos(ang).toFloat()
        val ey = y + a * Math.sin(ang).toFloat()
        val t = dp(2.4f)
        path.reset()
        path.moveTo(ex - t, ey - t * 0.2f)
        path.lineTo(ex + t * 0.6f, ey - t)
        path.lineTo(ex + t * 0.4f, ey + t * 0.8f)
        path.close()
        p.style = Paint.Style.FILL
        c.drawPath(path, p)
    }

    // ---------- 框选（自由路径 / 光晕 / 高亮框 / 缩放手柄） ----------

    private val dash = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    private val dashSel = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)

    /** 框选蓝 rgba(31,111,235,·)：三端同一套色（Mac accent / web drawLasso），按透明度分档 */
    private fun lassoBlue(a: Int) = Color.argb(a, 31, 111, 235)

    /**
     * 进行中的自由框选虚线路径（`pts` = 视口坐标扁平数组 `[x0,y0,…]`，`n` = 点数）：
     * 淡蓝填充 + 蓝色虚线描边，自动闭合（同 web `drawLasso` 的 select 分支）。
     */
    fun drawLassoPath(c: Canvas, pts: FloatArray, n: Int) {
        if (n < 2) return
        path.reset()
        path.moveTo(pts[0], pts[1])
        for (i in 1 until n) path.lineTo(pts[i * 2], pts[i * 2 + 1])
        path.close()
        p.style = Paint.Style.FILL
        p.color = lassoBlue(15)            // 0.06
        c.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f)
        p.color = lassoBlue(230)           // 0.9
        p.pathEffect = dash
        c.drawPath(path, p)
        p.pathEffect = null
    }

    /**
     * 选中笔迹的光晕包边（所见即所选，同 Mac `lassoStrokeHalo` / web `drawLasso`）：
     * 半透明蓝描边，线宽 = 笔宽 + 5（与笔迹渲染同一尺度，调用方算好 px），圆头圆角。
     */
    fun drawLassoHalo(c: Canvas, pts: FloatArray, n: Int, widthPx: Float) {
        if (n < 2) return
        path.reset()
        path.moveTo(pts[0], pts[1])
        for (i in 1 until n) path.lineTo(pts[i * 2], pts[i * 2 + 1])
        p.style = Paint.Style.STROKE
        p.strokeWidth = widthPx
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = lassoBlue(89)            // 0.35
        c.drawPath(path, p)
        p.strokeCap = Paint.Cap.BUTT
        p.strokeJoin = Paint.Join.MITER
    }

    /** 单点笔迹的光晕：实心圆点（半径 = (笔宽+5)/2，同 web drawLasso 的单点分支） */
    fun drawLassoHaloDot(c: Canvas, x: Float, y: Float, r: Float) {
        p.style = Paint.Style.FILL
        p.color = lassoBlue(89)            // 0.35
        c.drawCircle(x, y, r, p)
    }

    /**
     * 选中集高亮框（圆角虚线）。**矩形由调用方算好**（内容包围盒外扩 + ghost 变换后的
     * 最终视口坐标）——框的几何只有 [PageCanvasView] 一份真源，这里只照画。
     */
    fun drawLassoSelection(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        rect.set(min(x0, x1), min(y0, y1), maxOf(x0, x1), maxOf(y0, y1))
        val r = dp(4f)
        p.style = Paint.Style.FILL
        p.color = lassoBlue(20)            // 0.08
        c.drawRoundRect(rect, r, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1.5f)
        p.color = lassoBlue(230)           // 0.9
        p.pathEffect = dashSel
        c.drawRoundRect(rect, r, r, p)
        p.pathEffect = null
    }

    /**
     * 8 个缩放手柄（`pts` = 视口坐标扁平数组 8×2，调用方算好——含 ghost 变换）：
     * 半透明蓝填充 + 蓝描边的小圆点（同 Mac `lassoHighlight` / web `drawLasso` 的手柄样式）。
     */
    fun drawLassoHandles(c: Canvas, pts: FloatArray) {
        val r = dp(4.5f)
        p.style = Paint.Style.FILL
        p.color = lassoBlue(64)            // 0.25
        for (i in 0 until 8) c.drawCircle(pts[i * 2], pts[i * 2 + 1], r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1.5f)
        p.color = lassoBlue(242)           // 0.95
        for (i in 0 until 8) c.drawCircle(pts[i * 2], pts[i * 2 + 1], r, p)
    }

    // ---------- 长按进度环 ----------

    /** 环展开成盘，两者互斥：盘开着时调用方不要画环 */
    fun drawPressRing(c: Canvas, x: Float, y: Float, elapsedMs: Float) {
        val prog = ((elapsedMs - PadConst.PR.DELAY_MS) / PadConst.PR.FILL_MS).coerceIn(0f, 1f)
        if (prog <= 0.001f) return   // 300ms 前不显示：轻点/快速书写不该闪一下环
        val r = dp(PadConst.PR.D) / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(PadConst.PR.LW)
        p.strokeCap = Paint.Cap.ROUND
        p.color = Color.argb(64, 255, 255, 255)          // 轨道
        c.drawCircle(x, y, r, p)
        p.color = Color.argb(255, 88, 166, 255)          // 进度（从正上方顺时针）
        rect.set(x - r, y - r, x + r, y + r)
        c.drawArc(rect, -90f, prog * 360f, false, p)
        p.strokeCap = Paint.Cap.BUTT
    }

    // ---------- 环形选笔盘 ----------

    private val toolLabel = mapOf(
        RK_ERASE to "橡皮",
        RK_PAGE to "翻页",
        RK_SCRATCH to "新建草稿纸",
        RK_TEXT to "新建文字笔记",
    )

    /** 选中扇区的填充色：笔用自身颜色但**丢掉透明度**（荧光笔 alpha 很低，照抄会看不见高亮） */
    private fun tintOf(item: RadialItem): Int = when (item.kind) {
        RK_ERASE -> Color.argb(235, 245, 140, 51)
        RK_PAGE -> Color.argb(235, 64, 184, 179)
        RK_SCRATCH -> Color.argb(235, 153, 115, 230)   // 同 Mac tint(.scratchAdd) rgb(0.60,0.45,0.90)
        RK_TEXT -> Color.argb(235, 77, 153, 242)       // 同 Mac tint(.textNote) rgb(0.30,0.60,0.95)
        else -> Color.argb(235, item.pen.r, item.pen.g, item.pen.b)
    }

    private fun penColor(pen: Pen) =
        Color.argb((pen.a * 255f).roundToInt().coerceIn(0, 255), pen.r, pen.g, pen.b)

    private fun contrastOn(pen: Pen): Int =
        if ((0.299f * pen.r + 0.587f * pen.g + 0.114f * pen.b) / 255f > 0.62f) Color.BLACK else Color.WHITE

    /** 画整个盘（盘心在 cx/cy）。items 为空 = 只有盘底，不画扇区。 */
    fun drawRadial(c: Canvas, cx: Float, cy: Float, highlight: Int, items: List<RadialItem>) {
        if (items.isEmpty()) return
        val outer = dp(PadConst.RD.OUTER)
        val inner = dp(PadConst.RD.INNER)
        val hub = dp(PadConst.RD.HUB)

        // 盘底（网页是毛玻璃 div，这里退化成一层平涂半透明底 + 细亮边——不做渐变/高光）
        p.style = Paint.Style.FILL
        p.color = Color.argb(150, 13, 17, 23)
        c.drawCircle(cx, cy, outer, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f)
        p.color = Color.argb(46, 255, 255, 255)
        c.drawCircle(cx, cy, outer, p)

        val n = items.size
        val step = 360f / n
        val gap = min(PadConst.RD.GAP_DEG, step / 4f)
        rect.set(cx - outer, cy - outer, cx + outer, cy + outer)
        rect2.set(cx - inner, cy - inner, cx + inner, cy + inner)

        // 扇区：整圆均分，第 0 项中心在正上方（12 点）顺时针；选中整块亮起
        for (i in 0 until n) {
            val on = highlight == i
            val a0 = i * step - step / 2f + gap - 90f
            val sweep = step - gap * 2f
            path.reset()
            path.arcTo(rect, a0, sweep)
            path.arcTo(rect2, a0 + sweep, -sweep)
            path.close()
            p.style = Paint.Style.FILL
            p.color = if (on) tintOf(items[i])
            else Color.argb((PadConst.RD.WEDGE_DIM * 255).roundToInt(), 0, 0, 0)
            c.drawPath(path, p)
            if (on) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.5f)
                p.color = Color.argb(166, 255, 255, 255)
                c.drawPath(path, p)
            }
            val ang = ((i * step - 90f) * Math.PI / 180.0)
            val ir = (inner + outer) / 2f
            drawIcon(c, cx + ir * cos(ang).toFloat(), cy + ir * sin(ang).toFloat(), items[i], on)
        }
        drawHub(c, cx, cy, hub, items.getOrNull(highlight))
    }

    /** 中心 hub：既是取消区，也回显当前指向项（下发的 items 没有笔名，故显示笔型 + 粗细） */
    private fun drawHub(c: Canvas, cx: Float, cy: Float, hub: Float, sel: RadialItem?) {
        p.style = Paint.Style.FILL
        p.color = Color.argb(
            ((if (sel != null) PadConst.RD.HUB_DIM else PadConst.RD.HUB_DIM + 0.06f) * 255).roundToInt(),
            0, 0, 0,
        )
        c.drawCircle(cx, cy, hub, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = if (sel != null) dp(1f) else dp(2f)
        p.color = if (sel != null) Color.argb(51, 255, 255, 255) else Color.argb(140, 255, 255, 255)
        c.drawCircle(cx, cy, hub, p)

        val title = when {
            sel == null -> "取消"
            sel.kind == RK_PEN -> PadConst.brushLabel(brushName(sel.pen.brush))
            else -> toolLabel[sel.kind] ?: ""
        }
        val sub = if (sel != null && sel.kind == RK_PEN)
            "${(sel.pen.w * 100).roundToInt() / 100f}pt" else ""

        // hub 底很淡，文字靠一层阴影保可读（功能性描边，不是装饰）
        textPaint.setShadowLayer(dp(3f), 0f, dp(1f), Color.argb(140, 0, 0, 0))
        textPaint.color = if (sel != null) Color.WHITE else Color.argb(217, 255, 255, 255)
        textPaint.textSize = dp(13f)
        textPaint.isFakeBoldText = true
        c.drawText(title, cx, (if (sub.isNotEmpty()) cy - dp(7f) else cy) + centerBaseline(), textPaint)
        textPaint.isFakeBoldText = false
        if (sub.isNotEmpty()) {
            textPaint.color = Color.argb(179, 255, 255, 255)
            textPaint.textSize = dp(10f)
            c.drawText(sub, cx, cy + dp(8f) + centerBaseline(), textPaint)
        }
        textPaint.clearShadowLayer()
    }

    /**
     * 扇区图标统一形制：一枚彩色圆片 + 符号（跟 Mac 端 `disc` 对齐）。
     * 盘底透着页面内容，裸符号会被白页吞掉，所以每个图标都自带底片。
     */
    private fun drawIcon(c: Canvas, x: Float, y: Float, item: RadialItem, on: Boolean) {
        val r = dp(if (on) 17f else 14f)
        val isPen = item.kind == RK_PEN
        p.style = Paint.Style.FILL
        p.color = if (isPen) penColor(item.pen) else tintOf(item)
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = if (on) dp(2f) else dp(1f)
        p.color = Color.argb(if (on) 230 else 140, 255, 255, 255)
        c.drawCircle(x, y, r, p)

        c.save()
        c.translate(x, y)
        p.style = Paint.Style.FILL
        p.color = if (isPen) contrastOn(item.pen) else Color.WHITE
        when {
            isPen -> {   // 笔尖剪影（笔杆 + 右端尖角），斜 45°
                c.rotate(-45f)
                val s = r * 0.62f
                val w = r * 0.26f
                path.reset()
                path.moveTo(-s, -w); path.lineTo(s * 0.25f, -w); path.lineTo(s, 0f)
                path.lineTo(s * 0.25f, w); path.lineTo(-s, w)
                path.close()
                c.drawPath(path, p)
            }
            item.kind == RK_ERASE -> {
                c.rotate(-36f)
                val k = r / 17f
                rectIcon.set(-9f * k, -5.5f * k, 9f * k, 5.5f * k)
                c.drawRoundRect(rectIcon, 2.5f * k, 2.5f * k, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1.2f * k
                p.color = Color.argb(77, 0, 0, 0)
                c.drawLine(-2f * k, -5.5f * k, -2f * k, 5.5f * k, p)
                p.style = Paint.Style.FILL
            }
            item.kind == RK_SCRATCH || item.kind == RK_TEXT -> {
                // 一页纸 + 右下角加号徽章，与 web `drawRadialIcon` 同一套几何
                //（对应 Mac 的 doc.badge.plus / note.text.badge.plus；textNote 纸上多两行字）
                val k = r / 17f
                val tint = tintOf(item)
                rectIcon.set(-8f * k, -8.5f * k, 4.5f * k, 7f * k)
                c.drawRoundRect(rectIcon, 2f * k, 2f * k, p)          // 纸（白）
                if (item.kind == RK_TEXT) {                           // 纸上两行字
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = 1.6f * k
                    p.strokeCap = Paint.Cap.ROUND
                    p.color = tint
                    c.drawLine(-5.2f * k, -3.4f * k, 1.4f * k, -3.4f * k, p)
                    c.drawLine(-5.2f * k, 0.6f * k, 1.4f * k, 0.6f * k, p)
                }
                // 加号徽章：扇区色圆片 + 白十字
                p.style = Paint.Style.FILL
                p.color = tint
                c.drawCircle(4.4f * k, 5.4f * k, 4.6f * k, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1.5f * k
                p.strokeCap = Paint.Cap.ROUND
                p.color = Color.WHITE
                c.drawLine(2f * k, 5.4f * k, 6.8f * k, 5.4f * k, p)
                c.drawLine(4.4f * k, 3f * k, 4.4f * k, 7.8f * k, p)
                p.style = Paint.Style.FILL
            }
            else -> {   // page：举起的手（掌 + 四指），对应 Mac 的 hand.raised.fill
                val k = r / 17f
                rectIcon.set(-6.5f * k, -1f * k, 6.5f * k, 8.5f * k)
                c.drawRoundRect(rectIcon, 3f * k, 3f * k, p)
                for (f in 0 until 4) {
                    val fx = (-6f + f * 3.2f) * k
                    rectIcon.set(fx, -8.5f * k, fx + 2.4f * k, 0f)
                    c.drawRoundRect(rectIcon, 1.2f * k, 1.2f * k, p)
                }
            }
        }
        c.restore()
    }
}
