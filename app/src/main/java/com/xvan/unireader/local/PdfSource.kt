package com.xvan.unireader.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import com.xvan.unireader.shared.PageAlign
import com.xvan.unireader.shared.PageImageSource
import com.xvan.unireader.shared.PageWidths
import com.xvan.unireader.shared.ScanAlignTable
import com.xvan.unireader.shared.TocItem
import com.xvan.unireader.shared.ScanEnhance
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.Bookmark
import java.io.Closeable
import java.io.File
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 本机 PDF 渲染（模式1）：Pdfium 出图 + 按字节数的 LRU 缓存 + 单后台线程（后进先出）。
 *
 * 选 Pdfium 而非内置 `PdfRenderer` 的理由见 `ANDROID-STANDALONE-PLAN.md §4`：后者只能出图，
 * 没有文字层也没有书签，下一版的搜索/选择/目录会全部卡死。
 *
 * **扫描页对齐**（`../docs/SCAN-ALIGN-PLAN.md`）：传了 [align] 且页数对得上，这份文档的「页面」就是对齐后的那张——
 * [pageSizes] 报 `(W, sh)`、[request] 出的是转正平移过的图。几何层、草稿纸垫页、参考窗全都只经
 * [pageSizes] + [request] 认识页面，所以一处换掉处处一致；库里的批注坐标本来就是 Mac 按对齐页面写的，一个不换算。
 */
class PdfSource(
    ctx: Context,
    private val file: File,
    /** 位图缓存上限（字节）。默认按**设备总内存**算（见 [PageWidths.cacheBytes]，两模式同一口径） */
    cacheBytes: Int = minOf(PageWidths.cacheBytes(ctx), PageWidths.LOCAL_CACHE_MAX),
    /** 这个文件的内容 hash（页图缓存键的显示身份要用它，见 [displayKey]）。不知道就空串 */
    contentHash: String = "",
    /** 库里**开着**的对齐参数表（[com.xvan.unireader.local.store.LibraryStore.activePageAlign]）；没开 = null */
    align: ScanAlignTable? = null,
) : PageImageSource, Closeable {

    companion object {
        const val TAG = "UniReader/Pdf"

        /** 档位与缓存额度**两模式共用**，见 [PageWidths]（模式2 把档位随 `?w=` 报给 Mac） */
        fun defaultCacheBytes(ctx: Context): Int = PageWidths.cacheBytes(ctx)

        /**
         * 背景标签页的缓存上限（`ANDROID-STANDALONE-PLAN.md §13`）。
         *
         * 多标签页之后同时活着的 `PdfSource` 最多 3 个，各按 [defaultCacheBytes] 分配就是三倍
         * 全额。所以只有**当前标签页**拿全额，退到背景就缩到这个数：够留住刚才那一屏的几页
         * （切回来是缓存命中，不闪白），又不至于三份加起来撑爆。**两模式同一个数**，故定义在
         * [PageWidths]（模式2 退到后台也缩到它，见 `PageFetcher.setForeground`）。
         */
        const val BACKGROUND_CACHE_BYTES = PageWidths.BACKGROUND_CACHE_BYTES

        /** 载入过的页估计超过这么多字节就重开文档（见 [loadedSinceOpen]） */
        const val REOPEN_BYTES = 64L * 1024 * 1024

        /** 核对模式：两种取尺寸的办法都跑、逐页比（只在验证时打开；开着就又会逐页载入、吃内存） */
        const val VERIFY_SIZES = false

        /** 书签递归上限（防循环书签把栈吃穿；Pdfium 自己那层也有同类上限） */
        const val MAX_TOC_DEPTH = 16

        /**
         * 只探一下页数（导入时用）：开文档 → 读页数 → 立刻关掉。
         *
         * 不复用构造函数是因为那条路会顺带读**整份页尺寸表**和书签（千页文档在慢卷上是秒级），
         * 而导入只需要一个页数 + 「Pdfium 认不认这个文件」这一条结论。打不开就抛，
         * 由调用方翻成人话——半个字节的坏文件也别放进库里。后台线程调用。
         */
        fun probePageCount(ctx: Context, file: File): Int {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return try {
                val d = PdfiumCore(ctx).newDocument(pfd)
                try {
                    d.getPageCount()
                } finally {
                    runCatching { d.close() }
                }
            } finally {
                runCatching { pfd.close() }
            }
        }

        /**
         * 页的显示尺寸（pt，已含旋转换边），**逐字对齐 Mac 端 `PageBitmap.displaySize`**：
         * CropBox 宽高都 >0 就用 CropBox，否则用 MediaBox；再按页旋转换边。
         *
         * 这是 §9.1 那条「最要命」的一致性要求：两端若取了不同的 box，同一份 PDF 算出的宽高比
         * 就不同 → 归一化坐标换算出的位置不同 → **Mac 上写的笔迹在平板上整体偏移/缩放**，
         * 而且是「看着差一点点、说不清哪错了」的那种 bug。所以这里不用 Pdfium 的
         * `getPageWidthPoint()`（它的口径是它自己的事），而是自己读 box 算。
         */
        fun displaySize(crop: RectF?, media: RectF?, rotation: Int): FloatArray {
            fun w(r: RectF?) = if (r == null) 0f else abs(r.right - r.left)
            fun h(r: RectF?) = if (r == null) 0f else abs(r.bottom - r.top)
            var pw = w(crop)
            var ph = h(crop)
            if (pw <= 0f || ph <= 0f) { pw = w(media); ph = h(media) }
            val rot = ((rotation % 360) + 360) % 360
            return if (rot % 180 == 0) floatArrayOf(pw, ph) else floatArrayOf(ph, pw)
        }
    }

    private val core = PdfiumCore(ctx)
    private var pfd: ParcelFileDescriptor =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private var doc = core.newDocument(pfd)

    /** Pdfium 的文档/页对象跨线程要串行化访问；渲染本身也是 CPU 密集，一条工作线程足够 */
    private val docLock = Any()

    // 注意是函数不是属性：pdfiumandroid 里声明的是 `fun getPageCount()`，openPage 也返回可空
    val pageCount: Int = synchronized(docLock) { doc.getPageCount() }

    /**
     * 载入过的页（自上次开文档起）。**Pdfium 载入一页时解析出的内容挂在文档上，关页也不放**（扫描书一页就是一整张图的数据，
     * 虚拟机实测高数 18 讲翻 160 页原生内存 188 → 483MB），只有关文档才还。于是按「载入过的页 × 文件平均每页字节」估，
     * 超过 [REOPEN_BYTES] 就悄悄关掉重开一次（页尺寸已不靠逐页载入，重开只是几毫秒）。2026-11-28 内存审计。
     */
    private val loadedSinceOpen = HashSet<Int>()
    private val bytesPerPage: Long = file.length() / max(1, pageCount)
    private var reopens = 0

    /** 载入一页（**调用方已持 [docLock]**、且手上没有别的页开着）。必要时先重开文档 */
    private fun loadPage(page: Int) = run {
        if (page !in loadedSinceOpen && (loadedSinceOpen.size + 1) * bytesPerPage > REOPEN_BYTES) reopenDoc()
        loadedSinceOpen.add(page)
        doc.openPage(page)
    }

    private fun reopenDoc() {
        val t0 = android.os.SystemClock.uptimeMillis()
        val n0 = android.os.Debug.getNativeHeapAllocatedSize()
        runCatching { doc.close() }
        runCatching { pfd.close() }
        pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        doc = core.newDocument(pfd)
        reopens++
        Log.i(TAG, "${file.name} 载入过 ${loadedSinceOpen.size} 页（估 ${loadedSinceOpen.size * bytesPerPage / 1048576}MB）→ 重开文档第 $reopens 次，" +
            "${android.os.SystemClock.uptimeMillis() - t0}ms，原生内存 ${(android.os.Debug.getNativeHeapAllocatedSize() - n0) / 1048576}MB")
        loadedSinceOpen.clear()
    }

    /** 逐页**原始**显示尺寸（pt，[displaySize] 口径）。出图时 Pdfium 按它画原页，对外不露 */
    private val rawSizes: List<FloatArray> = readAllPageSizes()

    /**
     * 生效的扫描页对齐表：传进来的表页数与**本 PDF** 对不上就不用（同 Mac `scanAlign(contentHash:pageCount:)`
     * 的 `row.pageCount == pdf.pageCount` 那道闸——读表时 Pdfium 还没开，这道闸只能在这里补）。
     */
    val scanAlign: ScanAlignTable? = align?.takeIf { it.pageCount == pageCount }.also {
        if (align != null && it == null) {
            Log.w(TAG, "${file.name} 对齐参数 ${align.pageCount} 页 ≠ PDF $pageCount 页，按没开处理")
        }
    }

    /** 显示身份（`../docs/SCAN-ALIGN-PLAN.md §3.1`）：没开 = 内容 hash；开着 = `hash~a戳`。页图缓存键带它 */
    val displayKey: String = ScanAlignTable.displayKey(contentHash, scanAlign)

    /**
     * 逐页显示尺寸（pt）——**对外的「页面」**。打开时一次性取全（同 §7：塞进同一个 pagesWH）。
     * 开着对齐时是 `(W, sh)`（取表里的值，与 Mac `PageAlign.alignedSize` 同源），否则就是 [rawSizes]。
     */
    val pageSizes: List<FloatArray> = scanAlign?.let { t ->
        List(pageCount) { i -> floatArrayOf(t.width.toFloat(), t.pages[i].sh.toFloat()) }
    } ?: rawSizes

    init {
        scanAlign?.let { t ->
            // 表里的原始页尺寸应当与本端按 box 算的逐页相等（都是 CropBox/MediaBox + 旋转换边）；
            // 对不上说明两端取 box 的口径又分叉了（§9.1 那类），先留痕，出图仍照表里的变换走
            val off = t.pages.indices.count { i ->
                abs(t.pages[i].sw - rawSizes[i][0]) > 0.5 || abs(t.pages[i].sh - rawSizes[i][1]) > 0.5
            }
            Log.i(TAG, "${file.name} 扫描页对齐已开：W=${t.width} 戳=${t.stamp}，原始页尺寸与表不符 $off 页")
        }
    }

    /**
     * PDF 书签 → [TocItem] 先序拍平表（与 Mac `toc` 广播、与 [ReaderDrawer] 吃的是同一形状）。
     *
     * 打开时一次性取全：书签表就几百条，取一次几毫秒，比每次开抽屉再算省事得多。
     *
     * **`frac` 恒 0**：pdfiumandroid 的书签 API 只给 `pageIdx`（`FPDFDest_GetDestPageIndex`），
     * 页内位置要 `FPDFDest_GetLocationInPage` 才有，那个没暴露出来。所以模式1 的目录跳转只到页顶，
     * 章节从页中部起时会落在上一节末尾附近——这是 API 的限制，不是漏做（见 [TocItem.frac]）。
     *
     * `pageIdx` 为负 = destination 解不出目标页（真实 PDF 里很常见），照 [TocItem.page] 的约定
     * 原样留成 -1，交给抽屉渲染成不可点的灰行。
     */
    val toc: List<TocItem> = readToc()

    private fun readToc(): List<TocItem> = try {
        val out = ArrayList<TocItem>()
        synchronized(docLock) { flattenToc(doc.getTableOfContents(), 0, out) }
        Log.i(TAG, "${file.name} 目录 ${out.size} 条")
        out
    } catch (e: Exception) {
        // 目录取不到只是没有目录，不该挡住开文档（同 §9 的一贯口径）
        Log.w(TAG, "${file.name} 目录读取失败，按无目录走", e)
        emptyList()
    }

    private fun flattenToc(list: List<Bookmark>, depth: Int, out: MutableList<TocItem>) {
        if (depth > MAX_TOC_DEPTH) return   // 循环书签的兜底（Pdfium 自己也有递归上限）
        for (b in list) {
            val page = b.pageIdx
            out.add(
                TocItem(
                    depth = depth,
                    page = if (page in 0 until pageCount) page.toInt() else -1,
                    frac = 0f,
                    label = b.title.orEmpty(),
                ),
            )
            if (b.children.isNotEmpty()) flattenToc(b.children, depth + 1, out)
        }
    }

    // ---------- 缓存与工作线程 ----------

    /** 前台时的缓存上限（[setForeground] 切回来时用它复原） */
    private val fullCacheBytes = cacheBytes

    private val cache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 切前台/背景（多标签页，§13）。背景时把缓存缩到 [BACKGROUND_CACHE_BYTES]——`resize` 会顺手
     * 按 LRU 淘汰超出的部分，留下的正是最近看过的那几页，切回来时 [request] 直接命中、不重渲。
     *
     * **只动缓存不动句柄**：Pdfium 的文档句柄与页尺寸表要留着，关掉再开等于重读一遍全部页尺寸
     * （几百页的文档是秒级，§9.5）。真正要收句柄是标签页被卸载时的 [close]。
     */
    fun setForeground(fg: Boolean) {
        val want = if (fg) fullCacheBytes else min(BACKGROUND_CACHE_BYTES, fullCacheBytes)
        if (cache.maxSize() == want) return
        cache.resize(want)
        Log.i(TAG, "${file.name} 缓存上限 → ${want / 1024 / 1024}MB（前台=$fg）")
    }

    /** 内存审计打点：页图缓存 已用 / 上限 */
    fun memStats(): String = "页图缓存 ${cache.size() / 1048576}/${cache.maxSize() / 1048576}MB ${cache.snapshot().size}张"

    private class Req(val page: Int, val widthPx: Int, val gen: Int, val cb: (Bitmap?) -> Unit)

    private val queue = ArrayDeque<Req>()
    private var generation = 0
    private var closed = false

    /**
     * 后进先出：用户快速滚动时，最新请求的那页才是他正在看的。先进先出会让屏幕等着把
     * 一串已经滚过去的页渲完（Mac 端缩放掉帧那次的同类教训，见 HISTORY.md 0.1.5）。
     */
    private val worker = Thread({ workLoop() }, "pdf-render").apply {
        priority = Thread.NORM_PRIORITY - 1
        isDaemon = true
        start()
    }

    override fun request(page: Int, widthPx: Int, cb: (Bitmap?) -> Unit) {
        if (page < 0 || page >= pageCount) { cb(null); return }
        val w = PageWidths.snap(widthPx)
        cache.get(key(page, w))?.let { cb(it); return }   // 命中即同步返回，不排队
        synchronized(queue) {
            if (closed) { cb(null); return }
            // 同页同档位的重复请求去掉旧的那条（滚动时同一页会被反复请求）
            queue.removeAll { it.page == page && it.widthPx == w }
            queue.addLast(Req(page, w, generation, cb))
            (queue as Object).notifyAll()
        }
    }

    override fun clear() {
        synchronized(queue) {
            generation++          // 在途结果作废
            queue.clear()
        }
        cache.evictAll()
    }

    // ---------- 自带文字层（全文搜索，`shared/TextSearch`） ----------

    private val pageTexts = HashMap<Int, String>()

    /** 一页自带文字层的全文（没有 / 取不到 = 空串）。一页只取一次；在后台线程调（与出图共用 [docLock]，一页一锁）。 */
    fun pageText(page: Int): String {
        synchronized(pageTexts) { pageTexts[page]?.let { return it } }
        val t = synchronized(docLock) {
            if (closed || page !in 0 until pageCount) return ""
            runCatching {
                loadPage(page)?.use { p ->
                    p.openTextPage().use { tp ->
                        val n = tp.textPageCountChars()
                        if (n <= 0) "" else tp.textPageGetText(0, n) ?: ""
                    }
                } ?: ""
            }.getOrElse { Log.w(TAG, "取第 $page 页文字失败", it); "" }
        }
        synchronized(pageTexts) { pageTexts[page] = t }
        return t
    }

    /**
     * 第 [charIndex] 个字的上沿在页内的纵向比例（0 顶 1 底）；取不到 → 0（页顶）。
     * Pdfium 的字符框是 PDF 坐标（原点在页左下、y 向上），按**原始**页高折算；开着扫描页对齐时差的那点平移不管（只用来定跳到哪）。
     */
    fun charTopFrac(page: Int, charIndex: Int): Float = synchronized(docLock) {
        if (closed || page !in 0 until pageCount) return 0f
        val h = rawSizes.getOrNull(page)?.getOrNull(1) ?: return 0f
        if (h <= 0f) return 0f
        runCatching {
            loadPage(page)?.use { p ->
                p.openTextPage().use { tp ->
                    val box = tp.textPageGetCharBox(charIndex) ?: return@use 0f
                    (1f - maxOf(box.top, box.bottom) / h).coerceIn(0f, 1f)
                }
            } ?: 0f
        }.getOrDefault(0f)
    }

    /**
     * 自带文字层里从第 [start] 个字起 [count] 个字的行框（归一化 x,y,w,h，按**原始**页面；一行一个）。取不到 = 空表。
     * 开着扫描页对齐时不换算（差一点旋转 / 平移），只当「大概在这儿」的标记。
     */
    fun charRects(page: Int, start: Int, count: Int): List<FloatArray> = synchronized(docLock) {
        if (closed || page !in 0 until pageCount || count <= 0) return emptyList()
        val sz = rawSizes.getOrNull(page) ?: return emptyList()
        val w = sz[0]
        val h = sz[1]
        if (w <= 0f || h <= 0f) return emptyList()
        runCatching {
            loadPage(page)?.use { p ->
                p.openTextPage().use { tp ->
                    val n = tp.textPageCountRects(start, count)
                    (0 until n).mapNotNull { i ->
                        val r = tp.textPageGetRect(i) ?: return@mapNotNull null
                        val top = maxOf(r.top, r.bottom)
                        val bottom = minOf(r.top, r.bottom)
                        floatArrayOf(minOf(r.left, r.right) / w, 1f - top / h, kotlin.math.abs(r.right - r.left) / w, (top - bottom) / h)
                    }
                }
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    override fun close() {
        synchronized(queue) {
            closed = true
            queue.clear()
            (queue as Object).notifyAll()
        }
        cache.evictAll()
        worker.interrupt()
        synchronized(docLock) {
            runCatching { doc.close() }
            runCatching { pfd.close() }
        }
        Log.i(TAG, "关闭 ${file.name}")
    }

    /**
     * 键里带 [displayKey]：一个实例的对齐表开档后不再变，按理只用页号+档位就够；带上是守住
     * 「这份内容画出来长什么样的缓存一律按显示身份记」这条三端规矩（方案 §3.1），将来缓存
     * 跨实例共享（或落盘）时不会把对齐前后的两张图当成一张。
     */
    private fun key(page: Int, widthPx: Int) = "$displayKey/$page@$widthPx"

    private fun workLoop() {
        while (true) {
            val r: Req = synchronized(queue) {
                while (queue.isEmpty() && !closed) {
                    try {
                        (queue as Object).wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (closed) return
                queue.removeLast()      // LIFO
            }
            if (r.gen != generation) { r.cb(null); continue }
            val bmp = runCatching { render(r.page, r.widthPx) }
                .onFailure { Log.w(TAG, "第 ${r.page} 页渲染失败", it) }
                .getOrNull()
            if (bmp != null && r.gen == generation) cache.put(key(r.page, r.widthPx), bmp)
            r.cb(if (r.gen == generation) bmp else null)
        }
    }

    // ---------- 渲染 ----------

    /** 某页在给定像素宽度下的位图高度（几何层排版要先知道高度，不必等位图渲出来） */
    fun pixelHeight(page: Int, widthPx: Int): Int {
        val s = pageSizes.getOrNull(page) ?: return 0
        if (s[0] <= 0f) return 0
        return (widthPx * s[1] / s[0]).roundToInt().coerceAtLeast(1)
    }

    private fun render(page: Int, widthPx: Int): Bitmap? {
        val bmp = scanAlign?.page(page)?.let { renderAligned(page, widthPx, it) } ?: run {
            val h = pixelHeight(page, widthPx)
            if (h <= 0) return null
            renderRaw(page, widthPx, h)
        } ?: return null
        enhance?.let { p ->
            val t0 = android.os.SystemClock.uptimeMillis()
            runCatching { applyEnhance(bmp, page, p) }.onFailure { Log.w(TAG, "第 $page 页增强失败，显示原图", it) }
            Log.d(TAG, "增强第 $page 页 ${bmp.width}×${bmp.height} ${android.os.SystemClock.uptimeMillis() - t0}ms")
        }
        return bmp
    }

    // ---------- 扫描页增强（`shared/ScanEnhance`，只作用于 [request] 出的页图；节选 / 文字层不受影响） ----------

    @Volatile private var enhance: ScanEnhance.Params? = null

    /** 开 / 关 / 换参数：页图缓存全部作废（调用方接着让画布重取）。null = 关。 */
    fun setEnhance(p: ScanEnhance.Params?) {
        if (enhance == p) return
        enhance = p
        clear()
    }

    /**
     * 就地增强一张页图。纸色在缩小的图上估一次；正文按 128 行一条处理（上下各多读几行给降噪 / 锐化看邻居），
     * 不把整页像素一次搬进 Java 堆（一张 2880 宽的页图是 47MB）。在出图线程上跑。
     */
    private fun applyEnhance(bmp: Bitmap, page: Int, p: ScanEnhance.Params) {
        val w = bmp.width
        val h = bmp.height
        val ptW = pageSizes.getOrNull(page)?.get(0)?.takeIf { it > 0f } ?: return
        val pxPerPt = w / ptW
        val scale = ScanEnhance.paperScale(pxPerPt)
        val sw = (w / scale).coerceAtLeast(1)
        val sh = (h / scale).coerceAtLeast(1)
        val smallPx = IntArray(sw * sh)
        val small = if (scale == 1) bmp else Bitmap.createScaledBitmap(bmp, sw, sh, true)
        small.getPixels(smallPx, 0, sw, 0, 0, sw, sh)
        if (small !== bmp) small.recycle()
        val k = pxPerPt * sw / w   // 缩小图上的像素 / pt
        val paper = ScanEnhance.estimatePaper(
            smallPx, sw, sh,
            maxR = (ScanEnhance.MAX_RADIUS_PT * k).roundToInt().coerceAtLeast(1),
            blurR = (ScanEnhance.BLUR_RADIUS_PT * k).roundToInt().coerceAtLeast(1),
        )
        val lut = ScanEnhance.toneLut(p)
        val sharpR = pxPerPt.roundToInt().coerceAtLeast(1)
        val m = sharpR + 1
        val step = 128
        val buf = IntArray(w * (step + 2 * m))
        // 自下而上？不行——条与条之间互相看的是**原图**的邻居，所以先把每条要的行读出来再写回会读到已处理的行。
        // 做法：一条一条从上往下，下一条的上边距（m 行原图）在写回之前先留一份。
        var carry = IntArray(0)   // 上一条写回之前留下的、紧挨着下一条上沿的 m 行原图
        var y = 0
        while (y < h) {
            val rows = minOf(step, h - y)
            val top = y - carry.size / w
            val bot = minOf(h, y + rows + m)
            val n = bot - top
            System.arraycopy(carry, 0, buf, 0, carry.size)
            bmp.getPixels(buf, carry.size, w, 0, y, w, bot - y)
            // 留下这一条最后 m 行的原图给下一条当上边距
            val keep = minOf(m, rows)
            val nextCarry = IntArray(keep * w)
            System.arraycopy(buf, (y + rows - keep - top) * w, nextCarry, 0, keep * w)
            ScanEnhance.processStrip(buf, w, n, top, h, paper, lut, p, sharpR)
            bmp.setPixels(buf, (y - top) * w, w, 0, y, w, rows)
            carry = nextCarry
            y += rows
        }
    }

    /**
     * 从页面上框出来的一块重新渲染成图（图片笔记的「PDF 节选」，Mac `PageSnip.render` 同一口径）：
     * 倍率 = 长边 2000px ÷ 这块的长边（pt），夹在 1.5~4 倍；**按页重渲、不截屏**，与当前缩放无关。
     * [rect] 是页内归一化 `[x, y, w, h]`（显示坐标——开着扫描页对齐时就是对齐后的页面）。**在后台线程调**。
     */
    fun renderRegion(page: Int, rect: FloatArray): Bitmap? {
        val s = pageSizes.getOrNull(page) ?: return null
        val ptW = rect[2] * s[0]
        val ptH = rect[3] * s[1]
        if (ptW <= 0f || ptH <= 0f) return null
        val scale = (2000f / maxOf(ptW, ptH)).coerceIn(1.5f, 4f)
        val outW = (ptW * scale).roundToInt().coerceAtLeast(1)
        val outH = (ptH * scale).roundToInt().coerceAtLeast(1)
        val pageW = (s[0] * scale).roundToInt().coerceAtLeast(1)
        val pageH = pixelHeight(page, pageW)
        val ox = (rect[0] * pageW).roundToInt()
        val oy = (rect[1] * pageH).roundToInt()
        // 开着对齐：整页按对齐出一张再裁（对齐的变换在整页上做）；没开：直接把整页按偏移画进这一块大小的图里
        scanAlign?.page(page)?.let { a ->
            val full = renderAligned(page, pageW, a) ?: return null
            val out = Bitmap.createBitmap(
                full, ox.coerceIn(0, full.width - 1), oy.coerceIn(0, full.height - 1),
                outW.coerceAtMost(full.width - ox.coerceIn(0, full.width - 1)),
                outH.coerceAtMost(full.height - oy.coerceIn(0, full.height - 1)),
            )
            if (out !== full) full.recycle()
            return out
        }
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.WHITE)
        synchronized(docLock) {
            val p = loadPage(page) ?: run { bmp.recycle(); return null }
            p.use { it.renderPageBitmap(bmp, -ox, -oy, pageW, pageH, true, false) }
        }
        return bmp
    }

    /** 原页铺满 `w×h` 像素（白底）。没开对齐时就是成品；开着时是 [renderAligned] 的中间图 */
    private fun renderRaw(page: Int, w: Int, h: Int): Bitmap? {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // PDF 页面本身是透明底，白底要自己铺——不铺的话夜间反色与叠墨迹都会出鬼影
        Canvas(bmp).drawColor(Color.WHITE)
        synchronized(docLock) {
            val p = loadPage(page) ?: run {
                Log.w(TAG, "openPage($page) 返回 null")
                bmp.recycle()
                return null
            }
            p.use { it.renderPageBitmap(bmp, 0, 0, w, h, true, false) }
        }
        return bmp
    }

    /**
     * 扫描页对齐出图（`../docs/SCAN-ALIGN-PLAN.md §2.2`）：成品 `widthPx × round(widthPx·sh/W)`，先铺白底，
     * 再把**原页**按「像素/pt = widthPx / W」画成中间图，用 §2.2 的 `Matrix` 画进来——转出页外的角被裁掉、
     * 页内空出来的角是白的（同 Mac `PageBitmap.draw` 的 `cgTransform`）。
     *
     * **为什么不用 pdfiumandroid 2.0.1 的带矩阵出图**（`renderPageBitmap(bitmap, Matrix, RectF)`，按理可以
     * 直接矢量出图、省一张中间图）：它的 `matrixToFloatArray` 把 `MSKEW_X`/`MSKEW_Y` 原样塞进 PDFium
     * `FS_MATRIX` 的 `b`/`c`（看过 2.0.1 的 Kotlin 与 JNI 源码），而 PDFium 的 `b` 是 y′ 里 x 的系数、
     * `Matrix.MSKEW_X` 是 x′ 里 y 的系数——两个斜切项互换，旋转方向整个反过来；再加上它底下那份 PDFium
     * 把页面折成「pt 空间」时是否取整随版本而变，都只有真机才验得出来。这里走的两段
     * （`renderRaw` = 本来就在真机上对过尺寸的那条路 + `Canvas` 的 `Matrix` 语义）都是确定的。
     * 代价：多一张与成品差不多大的中间图（单工作线程，同一时刻只有一张，画完即回收），外加一次双线性重采样。
     */
    private fun renderAligned(page: Int, widthPx: Int, a: PageAlign): Bitmap? {
        val raw = rawSizes.getOrNull(page) ?: return null
        if (a.w <= 0 || raw[0] <= 0f || raw[1] <= 0f) return null
        val outH = pixelHeight(page, widthPx)
        if (outH <= 0) return null
        val k = widthPx / a.w                                   // 像素 / pt（对齐页宽铺满 widthPx）
        val rawW = (raw[0] * k).roundToInt().coerceAtLeast(1)
        val rawH = (raw[1] * k).roundToInt().coerceAtLeast(1)
        val src = renderRaw(page, rawW, rawH) ?: return null
        val out = try {
            Bitmap.createBitmap(widthPx, outH, Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            src.recycle()
            throw e
        }
        val v = a.matrixValues()
        val m = Matrix().apply {
            // 原始 pt → 对齐 pt（§2.2 那组系数）→ ×k 成像素
            setValues(
                floatArrayOf(
                    v[0].toFloat(), v[1].toFloat(), v[2].toFloat(),
                    v[3].toFloat(), v[4].toFloat(), v[5].toFloat(),
                    0f, 0f, 1f,
                ),
            )
            // 中间图像素 → 原始 pt（取整后的宽高与 pt 尺寸的精确比例，别直接用 1/k）
            preScale(raw[0] / rawW, raw[1] / rawH)
            postScale(k.toFloat(), k.toFloat())
        }
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        src.recycle()
        return out
    }

    /**
     * 逐页尺寸，**不载入页面**（2026-11-28 内存审计）：原先逐页 `openPage` 取页框，Pdfium 载入页面时会解析整页内容
     * （扫描书 = 那一页的整张图的数据），而且解析出的对象挂在文档上、关页也不放——打开 371MB 的书原生内存就涨 371MB，
     * 三本大书同时开着近 1GB（虚拟机实测「尺寸表已就绪 … 原生内存 +371MB，文件 371MB」）。
     * 改用 `FPDF_GetPageSizeByIndex`：只读页字典（页框顺着继承找、裁切框 ∩ 媒体框、按旋转换边），不碰内容。
     * pdfiumandroid 2.0.1 只在内部类上露了它（`NativePage.getPageSizeByIndex(文档指针, 页号, dpi)`，返回整数像素），
     * 文档指针要反射取；按 7200 dpi 取再除 100 = 0.01pt 精度。取不到（接口变了 / 某页读不出）→ 那一页回老路。
     */
    private fun pageSizesByIndex(): List<FloatArray?>? = runCatching {
        // 这两个类在 pdfiumandroid-core 里，编译期看不到，全走反射（正式包不混淆；将来开混淆要给这三个类加保留规则）
        val du = doc.javaClass.getMethod("getDocument\$pdfiumandroid").invoke(doc)!!
        val ptr = du.javaClass.getMethod("getMNativeDocPtr").invoke(du) as Long
        val npClass = Class.forName("io.legere.pdfiumandroid.core.jni.NativePage")
        val np = npClass.getConstructor().newInstance()
        val m = npClass.getMethod("getPageSizeByIndex", java.lang.Long.TYPE, Integer.TYPE, Integer.TYPE)
        List<FloatArray?>(pageCount) { i ->
            val wh = m.invoke(np, ptr, i, 7200) as IntArray
            val w: Int = wh[0]
            val h: Int = wh[1]
            if (w > 0 && h > 0) floatArrayOf(w / 100f, h / 100f) else null
        }
    }.onFailure { Log.w(TAG, "按页号取尺寸不可用，逐页载入", it) }.getOrNull()

    private fun readAllPageSizes(): List<FloatArray> = synchronized(docLock) {
        val n0 = android.os.Debug.getNativeHeapAllocatedSize()
        val t0 = android.os.SystemClock.uptimeMillis()
        val fast = pageSizesByIndex()
        val out = ArrayList<FloatArray>(pageCount)
        var slow = 0
        var diff = 0
        for (i in 0 until pageCount) {
            val f = fast?.getOrNull(i)
            if (f != null && !VERIFY_SIZES) { out.add(f); continue }
            slow++
            val s = runCatching {
                loadPage(i)?.use { p ->
                    val rot = runCatching { p.getPageRotation() }.getOrDefault(0)
                    val own = displaySize(
                        crop = runCatching { p.getPageCropBox() }.getOrNull(),
                        media = runCatching { p.getPageMediaBox() }.getOrNull(),
                        rotation = rot,
                    )
                    // 页框写在上级 Pages 节点、各页继承的 PDF（Mac「打印为 PDF」就是这样）：Pdfium 取页框的接口只看本页字典，
                    // 读出来是 0 → 整页空白。这时改用 Pdfium 算出来的有效页框（会顺着继承找，= 媒体框与裁切框的交集，
                    // 与 Mac「CropBox 有效用 CropBox、否则 MediaBox」同一个结果），再不行才用它的整数点尺寸。
                    if (own[0] > 0f && own[1] > 0f) own
                    else {
                        val bb = displaySize(null, runCatching { p.getPageBoundingBox() }.getOrNull(), rot)
                        if (bb[0] > 0f && bb[1] > 0f) bb
                        else floatArrayOf(p.getPageWidthPoint().toFloat(), p.getPageHeightPoint().toFloat())
                    }
                }
            }.onFailure { Log.w(TAG, "第 $i 页取尺寸失败，按 0 记", it) }.getOrNull()
            if (f != null && s != null && (abs(f[0] - s[0]) > 0.02f || abs(f[1] - s[1]) > 0.02f)) {
                if (diff < 5) Log.w(TAG, "第 $i 页尺寸两种取法不一致：按页号 ${f[0]}×${f[1]}，载入页面 ${s[0]}×${s[1]}")
                diff++
            }
            out.add(s ?: f ?: floatArrayOf(0f, 0f))
        }
        if (VERIFY_SIZES) Log.i(TAG, "${file.name}：尺寸核对 $pageCount 页，不一致 $diff 页")
        Log.i(TAG, "${file.name}：$pageCount 页，尺寸表已就绪（${android.os.SystemClock.uptimeMillis() - t0}ms，" +
            "原生内存 +${(android.os.Debug.getNativeHeapAllocatedSize() - n0) / 1048576}MB，文件 ${file.length() / 1048576}MB，逐页载入 $slow 页）")
        return out
    }

    /**
     * 逐页打印 `宽×高 / 宽高比`，用来和 Mac 端比对（§9.1 的硬验收项）。
     * Mac 侧对照脚本：`tools/dump-page-sizes.swift`。
     * 打的是**对外的** [pageSizes]：开着扫描页对齐时就是对齐后的 `(W, sh)`，与 Mac 端开着对齐时的页面口径一致。
     */
    fun logPageSizes(tag: String = TAG) {
        if (scanAlign != null) Log.i(tag, "PAGESIZE（扫描页对齐已开，下面是对齐后的页面，displayKey=$displayKey）")
        for ((i, s) in pageSizes.withIndex()) {
            val ratio = if (s[0] > 0f) s[1] / s[0] else 0f
            Log.i(tag, "PAGESIZE $i ${"%.4f".format(s[0])} ${"%.4f".format(s[1])} ${"%.6f".format(ratio)}")
        }
    }
}
