package com.xvan.unireader.shared

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * 页面上的批注气泡正文（[NoteBubbleText]，`../docs/ANDROID-MDCORE-PLAN.md` S3）：引擎 [tech.xvanturing.markdownengine.MdTextBlock]
 * 在参考字号下排一次、缩放着画。守住的几条（原来 StaticLayout 版的规矩，换引擎后照旧）：
 * - 捏合缩放（宽与字号同比变）用的是同一个排好的块，不重排；高度与字号成正比；
 * - 超过最多行数截断，高度到那一行为止；占满一行的块公式不算放不下；
 * - 画的时候按给的裁剪高度裁，裁剪区外不落一个像素。
 */
class NoteBubbleTextTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private val long = (1..40).joinToString("") { "第 $it 句话，用来把气泡撑到很多行。" }

    /**
     * 遮住的内容（`> [!hide]`，2026-12-14 用户定所有地方一直打开；引擎 v0.47.0 `MdTextBlock.tap`）：气泡里遮住时矮，
     * 点到小眼睛展开、变高、通知重画，再点一次收回；不开遮住的块（图片说明）照原文排。
     */
    @Test
    fun hiddenContentOpensWithATapOnTheEye() {
        val text = "> [!hide] 答案\n" + (1..6).joinToString("\n") { "> 第 $it 行答案" }
        val fs = 20f
        val b = NoteBubbleText.layout(ctx, text, 300f, fs, 0, hide = true)
        val plain = NoteBubbleText.layout(ctx, text, 300f, fs, 0)
        val hidden = b.height
        assertTrue("遮住时只剩标题行：$hidden vs 不遮 ${plain.height}", hidden * 2 < plain.height)
        var changes = 0
        val old = b.onChange
        b.onChange = { changes++; old?.invoke() }
        // 在正文范围里逐点找小眼睛（屏上 px，原点 = 正文左上角，同画的地方）
        val hPx = hidden * fs / NoteBubbleText.REF_FS
        var at: Pair<Float, Float>? = null
        var y = 1f
        while (at == null && y < hPx) {
            var x = 1f
            while (x < 300f) {
                if (NoteBubbleText.tap(b, x, y, fs)) { at = x to y; break }
                x += 3f
            }
            y += 3f
        }
        val (ex, ey) = at ?: throw AssertionError("正文里没找到能点开的小眼睛")
        assertTrue("点开：变高 $hidden → ${b.height}", b.height > hidden * 2)
        assertTrue("点开时通知重画", changes >= 1)
        assertTrue("再点一次", NoteBubbleText.tap(b, ex, ey, fs))
        assertEquals("收回去", hidden, b.height, 0.5f)
        assertFalse("点在别处不算", NoteBubbleText.tap(b, 299f, hPx - 1f, fs))
        b.onChange = old
    }

    @Test
    fun pinchReusesTheSameLayoutAndHeightScales() {
        val a = NoteBubbleText.layout(ctx, "缩放用例 **粗体** 与 \$x^2\$", 200f, 20f, 10)
        val b = NoteBubbleText.layout(ctx, "缩放用例 **粗体** 与 \$x^2\$", 400f, 40f, 10)
        assertSame("宽字比不变就是同一个排好的块", a, b)
        val h1 = NoteBubbleText.height(ctx, "缩放用例 **粗体** 与 \$x^2\$", 200f, 20f, 10)
        val h2 = NoteBubbleText.height(ctx, "缩放用例 **粗体** 与 \$x^2\$", 400f, 40f, 10)
        assertTrue("有高度：$h1", h1 > 0f)
        assertEquals("高度与字号成正比", h1 * 2f, h2, 0.01f)
    }

    @Test
    fun maxLinesTruncates() {
        val cut = NoteBubbleText.layout(ctx, long, 300f, 20f, 3)
        val full = NoteBubbleText.layout(ctx, long, 300f, 20f, 0)
        assertTrue("超了三行就截", cut.truncated)
        assertFalse("不限行不截", full.truncated)
        assertTrue("截过的矮得多：${cut.height} vs ${full.height}", cut.height * 3 < full.height)
        val one = NoteBubbleText.layout(ctx, "一行", 300f, 20f, 3)
        assertTrue("三行高大约是一行的三倍：${cut.height} vs ${one.height}", cut.height > one.height * 2.2f && cut.height < one.height * 4f)
    }

    @Test
    fun fullWidthBlockFormulaIsNotCutAway() {
        val f = NoteBubbleText.layout(ctx, "\$\$\\sum_{k=1}^{n} k^2 = \\frac{n(n+1)(2n+1)}{6}\$\$", 120f, 20f, 1)
        assertFalse("一行就是这个公式，不算超", f.truncated)
        assertTrue("公式有高度：${f.height}", f.height > NoteBubbleText.REF_FS)
    }

    @Test
    fun headingsUseTheCompactScale() {
        val compact = NoteBubbleText.layout(ctx, "# 一级标题", 600f, 20f, 0).height
        val plain = tech.xvanturing.markdownengine.MdTextBlock(600f / 20f * NoteBubbleText.REF_FS, NoteBubbleText.REF_FS).use {
            it.markdown = "# 一级标题"
            it.height
        }
        assertTrue("气泡里的一级标题用小尺度，比引擎默认（2 倍字号）矮：$compact vs $plain", compact < plain * 0.85f)
    }

    @Test
    fun drawRespectsClip() {
        val fs = 20f
        val block = NoteBubbleText.layout(ctx, long, 300f, fs, 0)
        val bmp = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        val clipH = 100f
        NoteBubbleText.draw(Canvas(bmp), block, 10f, 20f, fs, clipH)
        fun inked(y0: Int, y1: Int): Int {
            var n = 0
            for (y in y0 until y1) for (x in 0 until bmp.width) if (Color.alpha(bmp.getPixel(x, y)) > 0) n++
            return n
        }
        assertTrue("裁剪区里画出了字", inked(20, 120) > 50)
        assertEquals("裁剪区外一个像素都没有", 0, inked(121, 800) + inked(0, 19))
    }
}
