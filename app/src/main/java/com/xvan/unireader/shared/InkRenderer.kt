package com.xvan.unireader.shared

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 笔迹绘制：与 Mac `inkDrawStroke`（`Sources/Views/InkLayers.swift`）逐分支对齐（静态层与活体层
 * 共用同一份，保证「正在写」和「写完」观感一致）。
 *
 * 两个分支不能合并（合了就是 bug，两端都踩过）：
 * - **marker 必须整条一次成 path** + 平头 + multiply 叠加。逐段 stroke 会让相邻段的线帽互相重叠，
 *   不透明笔看不出来，半透明的荧光笔就叠成一串圆斑。
 * - ballpoint/fountain/pencil 线宽随压感变，没法整条一次描边，只能逐段。
 *
 * ## 逐段描边 → 逐段轮廓 + 一次填充（性能与观感的同一处改动）
 *
 * 这里曾是「每段 `path.reset()` + `drawPath(STROKE)`」——一条 50 点的笔迹就是 50 次 drawPath，
 * 一页字几十条笔迹就是**每帧几千次**；而且 Path 建在**视口坐标**上，滚动一像素全部几何都变，
 * HWUI 的路径缓存 100% 落空，每帧从零 tessellate。用户报的「有笔迹时滚动很卡」就是这个
 * （只给笔迹层加可见页裁剪治不了：正在写字的那页恰恰就是可见页，一条都裁不掉）。
 *
 * 改法照抄 Mac 已经落地的那一版：每段的描边先用 [Paint.getFillPath] 转成**填充轮廓**攒进同一条
 * Path，整条笔迹收尾只 `drawPath(FILL)` 一次。顺带修掉一个观感 bug——逐段各自半透明合成会让
 * 相邻段共享的圆头越叠越黑（Mac 那边记的「黑点瑕疵」根因），攒成一条后重叠只是同一次填充里的
 * 自重叠，不再重复合成。
 *
 * ## 几何缓存
 *
 * 构建出来的轮廓存在 **页局部像素坐标**里（原点 = 页左上角，x∈[0,pw]、y∈[0,ph]），画的时候只
 * `translate` 到页的当前位置。于是滚动不改变任何几何：Path 对象原样复用，HWUI 的路径缓存也就能
 * 命中。缓存 key 直接用 [Stroke] 本身（data class，按内容比较）——模式2 每次回传都是新解码出来的
 * 对象，按对象身份做 key 会全部落空，按内容就能复用。
 *
 * 缩放会改变 pw/ph 从而使几何失效（线宽是屏幕 px、不随缩放变，所以轮廓必然跟着 zoom 走）。
 * 捏合进行中由 [deferRebuild] 挡住重建、改用 canvas 缩放近似（笔迹粗细跟手缩放一拍），
 * 松手后自然重建回精确几何——否则捏合每一帧都要把整页笔迹的轮廓重算一遍，比原来还卡。
 *
 * 线宽单位：`pen.w` 是 dp（≈ 网页 CSS px），画之前乘 density。
 */
class InkRenderer(private val density: Float) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /**
     * 「一段描边 → 该段的填充轮廓」的转换笔。**必须与 [paint] 分开**：`getFillPath` 读的是这支笔的
     * style/线宽/线帽，共用一支的话几何构建会顺手改掉画笔的状态（下一条笔画就继承了错的 style）。
     */
    private val outliner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val seg = Path()
    private val segFill = Path()

    /**
     * API 26~28 的兜底。**它与 `BlendMode.MULTIPLY` 不是一回事**——`PorterDuff.Mode.MULTIPLY` 是在
     * **预乘 alpha** 上做 `Sc×Dc` 的老式合成，而网页 Canvas 的 `globalCompositeOperation='multiply'`
     * 与 Mac 的 `.multiply` 是 W3C 规定的**混合模式**（先按 blend 公式混色，再按 alpha 走 source-over）。
     *
     * 差别在半透明笔上肉眼可见（`ANDROID-STANDALONE-PLAN.md §9.4`）：黄 40% 压白底，
     * 期望 `0.4×黄 + 0.6×白 = (255,239,169)` 的浅黄，PorterDuff 给的是 `0.4×黄 × 白 ≈ (102,86,16)`
     * 的深橄榄——荧光笔因此偏暗发浊。所以 29+ 一律走 [BlendMode.MULTIPLY]，
     * 这里只是老设备上「有总比没有好」的近似。
     */
    private val multiplyLegacy = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)

    /**
     * 开/关 multiply 叠加。**两条路必须由同一个函数管**：`xfermode` 与 `blendMode` 写的是 Paint 里
     * 同一处状态，一处设、另一处忘了清，下一条笔画就会继承上一条的混合模式（表现为「画着画着颜色变了」）。
     */
    private fun multiply(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            paint.blendMode = if (on) BlendMode.MULTIPLY else null   // null = 恢复 SRC_OVER
        } else {
            paint.xfermode = if (on) multiplyLegacy else null
        }
    }

    /**
     * 一条笔迹已构建好的几何（页局部像素坐标；草稿纸是「画布坐标 × zoom」的像素坐标）。
     *
     * `pw`/`ph` 是构建时的重建判据：页内 = 页显示尺寸，草稿纸 = zoom。画的时候不等就说明缩放变过，
     * 得重建（或按 [deferRebuild] 近似）。
     * `strokeW > 0` 表示这份几何是**描边中心线**（marker：恒宽，整条一次成 path 才不会在接缝出圆斑），
     * 否则是**填充轮廓**（压感变宽的三种笔）。
     */
    /**
     * 一「道」：几何 + 它相对 `pen.a` 的 alpha 倍率。
     *
     * 除铅笔外都只有一道（倍率 = [PadConst.opacityMultFor]）。**铅笔是三道**，各 0.34/0.16/0.16，
     * 叠出来等效 ≈0.53 —— 它因此不能与其余笔型共用「整条一个 alpha」的老结构（2026-09-07 改）。
     */
    private class Layer(val path: Path, val alphaMult: Float)

    private class Geom(val pw: Float, val ph: Float, val layers: List<Layer>, val strokeW: Float)

    /**
     * 内容 → 几何。**LRU 有上限**：擦除切段、框选移动都会造出新内容的 Stroke，旧条目没人再问，
     * 不设上限就是一路涨的内存。上限按「几页密密麻麻的字」估。
     */
    private val cache = object : LinkedHashMap<Stroke, Geom>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Stroke, Geom>) = size > MAX_CACHE
    }

    /** 捏合进行中：pw/ph 变了也别重建几何，用 canvas 缩放顶一拍（见类注释） */
    var deferRebuild = false

    /** 本轮重建了几条（诊断打点用，读完自己清零） */
    var rebuilt = 0

    /** 换文档之类的整体作废（几何本身按内容 key，不清也不会画错，只是白占内存） */
    fun clearCache() {
        cache.clear()
    }

    /** 几何缓存里有几条（内存审计打点用） */
    val cacheSize: Int get() = cache.size

    /**
     * 画一条**已成形**的笔迹（静态层，走几何缓存）。
     * `ox`/`oy` 是框选移动的乐观位移（页内归一化，默认 0）——数据本身不动，只在画的时候偏一下，
     * 避免「松手弹回原位、Mac 回传才跳到新位置」的闪烁。
     */
    /**
     * [xMargin] = 画板模式下每侧页边宽度（页宽的倍数）：页内归一化 x 的 clamp 范围随之放宽到
     * `-xMargin … 1+xMargin`，页边笔迹才画得到页外那片空白上（**不能靠 clamp 收边**——那会把
     * 页外的笔迹压成页边一条竖线；画不画得出来由调用方的 canvas clip 裁，同 Mac / web）。
     */
    fun drawStroke(c: Canvas, s: Stroke, m: PageMapper, ox: Float = 0f, oy: Float = 0f,
                   xMargin: Float = 0f) {
        if (s.pts.isEmpty()) return
        val page = s.page.toInt()
        val left = m.viewX(page, 0f)
        val pw = m.viewX(page, 1f) - left
        val top = m.viewY(page, 0f)
        val ph = m.viewY(page, 1f) - top
        if (pw <= 0f || ph <= 0f) return
        var g = cache[s]
        // 0.5px 的容差：几何是像素级的，比这更小的页宽变化重建了也看不出来
        if (g == null || (!deferRebuild && (abs(g.pw - pw) > 0.5f || abs(g.ph - ph) > 0.5f))) {
            g = buildPage(s.pen, s.pts, pw, ph, xMargin)
            cache[s] = g
            rebuilt++
        }
        render(c, g, s.pen, left + ox * pw, top + oy * ph, pw, ph)
    }

    /**
     * 画**正在写的这一笔**（活体层）。几何每帧都在变，进缓存只会把 LRU 冲垮，所以每帧重建——
     * 但走的是与静态层同一个 [build]，两者观感因此一致（这是整个类只有一份绘制代码的理由）。
     */
    fun drawLive(c: Canvas, page: Int, pen: Pen, pts: List<Pt3>, m: PageMapper, xMargin: Float = 0f) {
        if (pts.isEmpty()) return
        val left = m.viewX(page, 0f)
        val pw = m.viewX(page, 1f) - left
        val top = m.viewY(page, 0f)
        val ph = m.viewY(page, 1f) - top
        if (pw <= 0f || ph <= 0f) return
        render(c, buildPage(pen, pts, pw, ph, xMargin), pen, left, top, pw, ph)
    }

    // ---------- 草稿纸（画布坐标：dp 逻辑点、可负无界，契约见 SCRATCHPAD-ANDROID-HANDOFF §1） ----------

    /**
     * 画一条草稿纸上的**成形**笔迹（静态层，走几何缓存）。与页内 [drawStroke] 同一份几何构建/
     * 上色代码——差别只在映射与缓存键（同 Mac `inkDrawStroke(map:)` / web `buildGeomWith` 的拆法）：
     * - 页内：归一化点 × 页显示尺寸，键是页宽/页高；
     * - 草稿纸：**画布坐标 × zoom**（`ox`/`oy` = 视口原点对应的画布坐标，画的时候 translate 过去），
     *   键是 zoom——**平移只是 translate，缓存不失效**，只有缩放才重建。
     * 线宽同样乘 zoom（`wScale` 里）：放大就连笔迹一起放大，与页内「缩放变页宽→重建」的语义一致。
     */
    fun drawScratchStroke(c: Canvas, s: Stroke, ox: Float, oy: Float, zoom: Float) {
        if (s.pts.isEmpty() || zoom <= 0f) return
        var g = cache[s]
        // 画布几何与缩放成正比（坐标、线宽都 × zoom），按别的缩放建的几何整体缩放过去就是这个缩放下的样子，
        // 所以缩放后**不重建**（2026-09-26：重建 = 缩放松手那一刻把整屏笔迹的轮廓重算一遍，就是那一下卡顿）。
        // 只有放大超过 1.5 倍才重建：描边转轮廓的误差按建的那一刻的像素算，放得太大边缘会走样。
        if (g == null || (!deferRebuild && zoom > g.pw * 1.5f)) {
            g = buildScratch(s.pen, s.pts, zoom)
            cache[s] = g
            rebuilt++
        }
        render(c, g, s.pen, -ox * zoom * density, -oy * zoom * density, zoom, zoom, scaleStroke = true)
    }

    /** 草稿纸上**正在写的这一笔**（活体层，每帧重建——同 [drawLive] 不进缓存的理由） */
    fun drawScratchLive(c: Canvas, pen: Pen, pts: List<Pt3>, ox: Float, oy: Float, zoom: Float) {
        if (pts.isEmpty() || zoom <= 0f) return
        render(c, buildScratch(pen, pts, zoom), pen, -ox * zoom * density, -oy * zoom * density, zoom, zoom)
    }

    /** 画布坐标(dp) × zoom × density → 屏幕 px；线宽基准同步乘 zoom */
    private fun buildScratch(pen: Pen, pts: List<Pt3>, zoom: Float): Geom {
        val k = zoom * density
        return build(pen, pts, zoom, zoom, k, k, NO_CLAMP_LO, NO_CLAMP_HI, NO_CLAMP_LO, NO_CLAMP_HI, k)
    }

    // ---------- 几何构建（页局部像素坐标 / 草稿纸的「画布坐标×zoom」像素坐标） ----------

    /** 页内笔迹的映射：归一化点 × 页显示尺寸（clamp 回 [0,1]），线宽不随缩放变（屏幕 px） */
    private fun buildPage(pen: Pen, pts: List<Pt3>, pw: Float, ph: Float, xm: Float): Geom =
        build(pen, pts, pw, ph, pw, ph, -xm, 1f + xm, 0f, 1f, density)

    /**
     * 点集一次换算成三串数（`../docs/PACKED-POINTS-PLAN.md` 批 2）：原始 x / y（铅笔抖动的种子要原始坐标）、
     * 映射后的屏幕 x / y、压感。[PackedPts] 直接读底下那串数，普通列表逐点取一次；后面的循环全读数组，
     * 不再每用一次点就临时建一个 [Pt3]、也不再经装箱的映射函数。
     */
    private class Pts(val n: Int) {
        val rx = FloatArray(n); val ry = FloatArray(n)
        val sx = FloatArray(n); val sy = FloatArray(n)
        val p = FloatArray(n)
    }

    private fun mapped(
        pts: List<Pt3>, kx: Float, ky: Float, xlo: Float, xhi: Float, ylo: Float, yhi: Float,
    ): Pts {
        val n = pts.size
        val o = Pts(n)
        if (pts is PackedPts) {
            val d = pts.raw()
            for (i in 0 until n) {
                val k = i * 3
                o.rx[i] = d[k]; o.ry[i] = d[k + 1]; o.p[i] = d[k + 2]
            }
        } else {
            for (i in 0 until n) {
                val q = pts[i]
                o.rx[i] = q.x; o.ry[i] = q.y; o.p[i] = q.p
            }
        }
        for (i in 0 until n) {
            o.sx[i] = o.rx[i].coerceIn(xlo, xhi) * kx
            o.sy[i] = o.ry[i].coerceIn(ylo, yhi) * ky
        }
        return o
    }

    /**
     * 内容 → 几何。**坐标映射与线宽倍率由调用方给**（页内传「× 页宽」、草稿纸传「× zoom」），
     * 四种笔型的几何构建与上色因此只有一份实现——抄一份就会分叉（handoff §4.1）。
     *
     * @param keyW/keyH 这份几何的重建判据（页内 = 页宽/页高，草稿纸 = zoom）：[render] 画的时候
     *   与当前值不等说明缩放变过，捏合中按 [deferRebuild] 用 canvas 缩放近似顶一拍。
     * @param kx/ky、xlo..xhi / ylo..yhi 点 → 几何坐标的映射：先夹到范围里再乘倍率（页内 = 夹回页内再 × 页宽 / 页高，
     *   草稿纸 = 不夹、× zoom × density）。
     * @param wScale 线宽倍率（页内 = density；草稿纸 = zoom × density，放大即变粗）。
     */
    private fun build(
        pen: Pen,
        ptsIn: List<Pt3>,
        keyW: Float,
        keyH: Float,
        kx: Float,
        ky: Float,
        xlo: Float,
        xhi: Float,
        ylo: Float,
        yhi: Float,
        wScale: Float,
    ): Geom {
        val t = brushName(pen.brush)
        val path = Path()
        val pts = mapped(ptsIn, kx, ky, xlo, xhi, ylo, yhi)
        val sxs = pts.sx
        val sys = pts.sy
        val ps = pts.p

        // 🔴 `fountainTaper` 是 2026-09-07 补的（此前本端一行都没有，只有 Mac 有）：所以线宽
        // 除了压感还要吃**点在笔画中的位置**，`width` 因此多一个 index 参数。
        val n = pts.n
        fun width(p: Float, i: Int) =
            PadConst.strokeWidthFor(t, p, pen.w) * PadConst.fountainTaper(t, i, n) * wScale

        var lpx = sxs[0]
        var lpy = sys[0]

        val mult = PadConst.opacityMultFor(t)

        // 单点 = 一个圆点（同 Mac 单点分支）
        if (n == 1) {
            path.addCircle(lpx, lpy, width(ps[0], 0) / 2f, Path.Direction.CW)
            return Geom(keyW, keyH, listOf(Layer(path, mult)), 0f)
        }

        if (t == "marker") {
            path.moveTo(lpx, lpy)
            for (i in 1 until n) {
                val x = sxs[i]; val y = sys[i]
                path.quadTo(lpx, lpy, (lpx + x) / 2f, (lpy + y) / 2f)
                lpx = x; lpy = y
            }
            path.lineTo(lpx, lpy)   // 补末段（同下方分支：中点平滑链止于倒数两点的中点）
            // 下限护住「strokeW > 0 即描边中心线」这条判别式：w 万一是 0，几何会被当成填充轮廓画歪
            return Geom(keyW, keyH, listOf(Layer(path, mult)), (pen.w * wScale).coerceAtLeast(0.1f))
        }

        if (t == "pencil") return Geom(keyW, keyH, pencilLayers(pen, pts, wScale), 0f)

        // 压感变宽的两种笔：逐段描边转轮廓攒进同一条 path，收尾一次 FILL（见类注释）。
        //
        // 这里曾额外画一个「起笔圆点」，攒轮廓之后**不能再留**：填充按 WINDING 规则算，圆点的绕向
        // （`Path.Direction`）与 stroker 生成的轮廓绕向不一定同号，反号的重叠区 winding 会抵消成 0，
        // 起笔处于是破一个洞。Mac 的 default 分支本来也没有这个圆点——第一段从 pts[0] 起步，
        // ROUND 线帽天然在起点铺出半圆，两端就此对齐。
        var lmx = lpx
        var lmy = lpy
        for (i in 1 until n) {
            val x = sxs[i]; val y = sys[i]
            val mx = (lpx + x) / 2f
            val my = (lpy + y) / 2f
            seg.reset()
            seg.moveTo(lmx, lmy)
            seg.quadTo(lpx, lpy, mx, my)
            outliner.strokeWidth = width(ps[i], i)
            outliner.getFillPath(seg, segFill)
            path.addPath(segFill)
            lmx = mx; lmy = my; lpx = x; lpy = y
        }
        // 补末段：上面每步只画到「相邻两点的中点」，末点从来没被连上——长笔画差这半段看不出来，
        // 两点直线（尺子）就是整整少画一半（线尾追不上笔尖）。补一段 lastMid → 末点才落到笔尖。
        seg.reset()
        seg.moveTo(lmx, lmy)
        seg.lineTo(lpx, lpy)
        outliner.strokeWidth = width(ps[n - 1], n - 1)
        outliner.getFillPath(seg, segFill)
        path.addPath(segFill)
        return Geom(keyW, keyH, listOf(Layer(path, mult)), 0f)
    }

    /**
     * 铅笔：**三道半透明微波动叠加**，与 Mac `inkDrawStroke` 的 `.pencil` 分支同算法（2026-09-07 补齐）。
     *
     * 三条要点，抄的时候一个都不能少（少哪个哪个位置就跟 Mac 分叉）：
     * ① **波动相位按累计弧长推进，不按点序号**。运笔几乎都是收笔前减速，同一采样率下减速处点更密；
     *    按点序号走，稠密处波形在屏幕上被压成快速抖动的锯齿，笔画尾部全炸开。
     * ② **抖动种子用归一化坐标**（`inkJitter(原始点.x, 原始点.y + 相位)`），不是屏幕坐标——
     *    否则一缩放整条笔迹的颗粒就重新洗一遍，滚动时纹理会「爬」。
     * ③ **波幅里的线宽项要封顶**（[PadConst.PENCIL_WOBBLE_REF_W]），不封顶的话粗笔的摆动会显成锯齿尖刺。
     *
     * 每道逐段转填充轮廓攒进自己那条 Path、上色时一次 FILL——与本类其余笔型同一条路数，
     * 相邻段共享的端点因此不会重复合成。
     *
     * 🔴 **铅笔不吃 [PadConst.opacityMultFor]**：整体透明感由三道各自的 alpha 叠出来
     * （1−∏(1−aᵢ) ≈ 0.53），再乘 0.85 就是叠两遍。
     *
     * 成本是其余笔型的三倍，但几何进 [cache]（按 [Stroke] 内容 key），静态层只在缩放时重建；
     * 每帧三倍的只有活体层那一笔。
     */
    private fun pencilLayers(
        pen: Pen,
        pts: Pts,
        wScale: Float,
    ): List<Layer> {
        val n = pts.n
        val sx = pts.sx
        val sy = pts.sy
        // 累计弧长（屏幕坐标）——相位按它推进，见要点 ①
        val dist = FloatArray(n)
        for (i in 1 until n) {
            val dx = sx[i] - sx[i - 1]
            val dy = sy[i] - sy[i - 1]
            dist[i] = dist[i - 1] + kotlin.math.sqrt(dx * dx + dy * dy)
        }

        val out = ArrayList<Layer>(PadConst.PENCIL_PASSES.size)
        for (pass in PadConst.PENCIL_PASSES) {
            val path = Path()
            var lastX = 0f
            var lastY = 0f
            for (i in 0 until n) {
                val lw = PadConst.strokeWidthFor("pencil", pts.p[i], pen.w)
                // 垂线：用前后邻点估切线（同 Mac `InkRender.perp`）
                val a = if (i > 0) i - 1 else 0
                val b = if (i < n - 1) i + 1 else n - 1
                val tx = sx[b] - sx[a]
                val ty = sy[b] - sy[a]
                val len = maxOf(0.0001f, kotlin.math.sqrt(tx * tx + ty * ty))
                val nx = -ty / len
                val ny = tx / len
                val rnd = PadConst.inkJitter(pts.rx[i], pts.ry[i] + pass.phase)
                val wobW = minOf(lw, PadConst.PENCIL_WOBBLE_REF_W)
                val wob = (kotlin.math.sin(dist[i] * PadConst.PENCIL_WOBBLE_FREQ + pass.phase) * pass.amp +
                    rnd * pass.amp * 0.7f) * wobW * wScale
                val cx = sx[i] + nx * wob
                val cy = sy[i] + ny * wob
                if (i > 0) {
                    seg.reset()
                    seg.moveTo(lastX, lastY)
                    seg.lineTo(cx, cy)
                    outliner.strokeWidth = maxOf(0.7f, lw * pass.wScale) * wScale
                    outliner.getFillPath(seg, segFill)
                    path.addPath(segFill)
                }
                lastX = cx
                lastY = cy
            }
            out.add(Layer(path, pass.alpha))
        }
        return out
    }

    // ---------- 上色 ----------

    /**
     * [scaleStroke] = marker 的描边宽度也跟着 canvas 缩放走（草稿纸：线宽本来就 × zoom）；
     * 页内是 false（页内线宽是屏幕 px、不随缩放变，所以要把 canvas 的缩放除回去）。
     */
    private fun render(
        c: Canvas, g: Geom, pen: Pen, left: Float, top: Float, pw: Float, ph: Float,
        scaleStroke: Boolean = false,
    ) {
        // 缩放中（deferRebuild）几何还是旧尺寸的，用 canvas 缩放顶一拍；平时恒为 1
        val sx = pw / g.pw
        val sy = ph / g.ph
        c.save()
        c.translate(left, top)
        if (sx != 1f || sy != 1f) c.scale(sx, sy)
        // 逐道上色：alpha 倍率在 [build] 里就定好了（普通笔一道 = opacityMultFor，铅笔三道各自的 alpha）
        for (layer in g.layers) {
            val alpha = (pen.a * layer.alphaMult * 255f).roundToInt().coerceIn(0, 255)
            paint.color = Color.argb(alpha, pen.r, pen.g, pen.b)
            if (g.strokeW > 0f) {
                multiply(true)
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.SQUARE   // 平头：圆头会在起收笔处鼓出来
                paint.strokeWidth = if (scaleStroke) g.strokeW else g.strokeW / sx
                c.drawPath(layer.path, paint)
                multiply(false)
                paint.strokeCap = Paint.Cap.ROUND
            } else {
                paint.style = Paint.Style.FILL
                c.drawPath(layer.path, paint)
            }
        }
        c.restore()
    }

    private companion object {
        const val MAX_CACHE = 3000
        /** 草稿纸坐标不夹取：范围放到最大（coerceIn 在范围内原样返回，结果与不夹逐位相同） */
        const val NO_CLAMP_LO = -Float.MAX_VALUE
        const val NO_CLAMP_HI = Float.MAX_VALUE
    }
}
