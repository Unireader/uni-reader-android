package com.xvan.unireader.shared

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.shared.anim.AnimBlockView
import com.xvan.unireader.shared.exercise.ExCard
import com.xvan.unireader.shared.exercise.ExDeckView
import com.xvan.unireader.shared.exercise.ExHost
import com.xvan.unireader.shared.exercise.ExJudge
import com.xvan.unireader.shared.exercise.ExMarkView
import com.xvan.unireader.shared.exercise.ExShown
import com.xvan.unireader.shared.exercise.ExerciseScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.markdownengine.MarkdownStaticView
import tech.xvanturing.markdownengine.MdTextBlock
import java.io.File

/**
 * 换引擎后「显示对不对」的自查（用户 2026-12-11：公式、合并单元格、图片、anim 块、习题要自己测，`../docs/ANDROID-MDCORE-PLAN.md`）。
 * 在设备上真的排出来，能度量的逐项断言；画面另存 PNG（`files/mdcheck/`，用 `run-as` 拉回来看）。
 *
 * - 公式真排成了公式：排出来比原文窄得多（排不出来时引擎退回原文，宽度和原文一样）；
 * - 图片的像素画出来了（纯红图，数红点）；anim 块是演示视图、有画面；合并单元格不读成 `<` / `^`；
 * - 习题页：作答时点选项正文 = 交卷；判完能选中、高亮画得出来；完形填空点空号跳到那一题。
 */
class MdVisualCheckTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(90)

    private lateinit var scenario: ActivityScenario<ViewTestActivity>
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ViewTestActivity::class.java)
    }

    @After
    fun tearDown() = scenario.close()

    private fun settle(ms: Long = 400) {
        inst.waitForIdleSync()
        Thread.sleep(ms)
        inst.waitForIdleSync()
    }

    /** App 的页面底色（深浅色跟系统走）：截图垫这个，和真机上看到的一样 */
    private val surface get() = Ui.surface(ctx)

    private fun snap(v: View, bg: Int = surface): Bitmap {
        lateinit var b: Bitmap
        scenario.onActivity {
            b = Bitmap.createBitmap(v.width.coerceAtLeast(1), v.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(bg)
            v.draw(c)
        }
        return b
    }

    private fun save(name: String, b: Bitmap) {
        val dir = File(ctx.filesDir, "mdcheck").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 和底色 [bg] 明显不同的像素的横向范围 */
    private fun inkWidth(b: Bitmap, bg: Int = Color.WHITE): Int {
        var lo = b.width
        var hi = -1
        for (y in 0 until b.height) for (x in 0 until b.width) {
            val p = b.getPixel(x, y)
            val diff = Math.abs(Color.red(p) - Color.red(bg)) + Math.abs(Color.green(p) - Color.green(bg)) + Math.abs(Color.blue(p) - Color.blue(bg))
            if (diff > 90) {
                if (x < lo) lo = x
                if (x > hi) hi = x
            }
        }
        return if (hi < 0) 0 else hi - lo + 1
    }

    private fun blockBitmap(md: String): Bitmap {
        val block = MdTextBlock(2000f, 20f)
        block.markdown = md
        val h = block.height.toInt().coerceAtLeast(1)
        val b = Bitmap.createBitmap(2000, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.WHITE)
        block.draw(c)
        block.close()
        return b
    }

    // ---------------- 公式 ----------------

    @Test
    fun formulasAreTypesetNotRawSource() {
        val inline = listOf(
            "\\xlongequal{u=\\cos x}", "\\frac{a+b}{c}", "\\overset{u=\\cos x}{=}", "\\boxed{x^2}",
            "\\underbrace{a+b}_{n}", "\\xrightarrow{f}", "\\lVert v \\rVert", "\\sqrt[3]{x}",
        )
        val display = listOf(
            "f(x)=\\left\\{\\begin{aligned} x^2,& x\\ge0\\\\ -x,& x<0\\end{aligned}\\right.",
            "\\begin{cases} a, & x>0 \\\\ b, & x\\le 0 \\end{cases}",
            "\\sum_{k=1}^{n} k^2 = \\frac{n(n+1)(2n+1)}{6}",
        )
        val bad = ArrayList<String>()
        for (t in inline) {
            val typeset = inkWidth(blockBitmap("\$$t\$"))
            val raw = inkWidth(blockBitmap("`$t`"))
            if (!(typeset > 0 && typeset < raw * 0.75)) bad += "行内 $t：排出 $typeset px，原文 $raw px"
        }
        for (t in display) {
            val typeset = inkWidth(blockBitmap("\$\$\n$t\n\$\$"))
            val raw = inkWidth(blockBitmap("`$t`"))
            if (!(typeset > 0 && typeset < raw * 0.75)) bad += "块 $t：排出 $typeset px，原文 $raw px"
        }
        assertTrue("这些公式像是没排出来（和原文一样宽）：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    // ---------------- 笔记样张 ----------------

    private val note = """
        # 一级标题

        正文段落，行内公式 ${'$'}\xlongequal{u=\cos x}${'$'} 与 ${'$'}\frac{a}{b}${'$'}，还有 ==高亮== 和 [[已有笔记]]。

        ${'$'}${'$'}
        f(x)=\left\{\begin{aligned} x^2,& x\ge0\\ -x,& x<0\end{aligned}\right.
        ${'$'}${'$'}

        | 甲 | 乙 | 丙 |
        |---|---|---|
        | 合并区 | < | 单独 |
        | ^ | ^ | 三 |
        | 一 | 二 | 三 |

        ![[红.png]]

        ```anim
        array A = [5, 1, 4, 2]
        step Compare
          mark A[0..1] active
          swap A[0] A[1]
        ```

        > [!tip] 提示
        > callout 正文，里面有 ${'$'}x^2${'$'}。
    """.trimIndent()

    @Test
    fun noteSampleRendersEveryPart() {
        lateinit var box: LinearLayout
        lateinit var scroll: ScrollView
        val red = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        scenario.onActivity { act ->
            box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.surface(act)) }
            scroll = ScrollView(act).apply { addView(box) }
            act.host.removeAllViews()
            act.host.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            MdRender.into(act, box, note, image = { _, done -> Thread { done(red) }.start() }, onLink = {})
        }
        settle(1200)
        val v = box.getChildAt(0) as MarkdownStaticView
        val shot = snap(box)
        save("note", shot)

        // 图：纯红像素（引擎按图的像素尺寸 = 点画，缩到栏宽以内）
        var reds = 0
        for (y in 0 until shot.height) for (x in 0 until shot.width) if (shot.getPixel(x, y) == Color.RED) reds++
        val d = ctx.resources.displayMetrics.density
        assertTrue("图画出来了：红点 $reds（应约 ${(120 * 80 * d * d).toInt()}）", reds > 120 * 80 * d * d * 0.6f)

        // anim 块：演示视图在引擎视图里、有画面
        val anims = mutableListOf<AnimBlockView>()
        fun walk(x: View) { if (x is AnimBlockView) anims += x; if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i)) }
        walk(v)
        assertEquals("一个演示视图", 1, anims.size)
        val anim = anims[0]
        assertTrue("演示视图在正文里：${anim.top}..${anim.bottom} / ${v.height}", anim.top >= 0 && anim.bottom <= v.height && anim.height > 0)
        assertTrue("演示视图有画面", inkWidth(snap(anim), surface) > anim.width / 4)
        // 正文字和底色分得开（深色模式下是浅色字、浅色模式下是深色字）：标题那一块要有足够的字迹
        val head = Bitmap.createBitmap(shot, 0, 0, shot.width, (60 * d).toInt().coerceAtMost(shot.height))
        assertTrue("标题看得见（和底色差得够大）", inkWidth(head, surface) > (60 * d).toInt())

        // 合并单元格
        val readable = v.accessibleText
        assertTrue("表格读出来了：$readable", readable.contains("合并区") && readable.contains("单独"))
        assertFalse("被合并的格子不读成 < 或 ^：$readable", Regex("(^|, )[<^](,|$)", RegexOption.MULTILINE).containsMatchIn(readable))
        // callout 与高亮不露标记
        assertFalse("callout 标记不露出来：$readable", readable.contains("[!tip]"))
        assertFalse("==高亮== 的等号不露出来：$readable", readable.contains("==高亮=="))
    }

    // ---------------- 习题页 ----------------

    private class FakeHost : ExHost {
        val submits = ArrayList<String>()
        val gos = ArrayList<Int>()
        override fun submit(id: String, keys: String, elapsedMs: Long) { submits += "$id:$keys" }
        override fun setStarred(id: String, on: Boolean) {}
        override fun removeFromMistakes(id: String) {}
        override fun redo(ids: List<String>, from: Int) {}
        override fun setFilter(filter: Int) {}
        override fun restartLastWrong() {}
        override fun go(index: Int) { gos += index }
        override fun openSource(id: String) {}
        override fun loadOriginal(id: String, widthPx: Int, done: (Bitmap?) -> Unit) = done(null)
        override val canMark: Boolean get() = true
    }

    private fun card(
        id: String, stem: String, options: List<Pair<String, String>>, answer: String = "B",
        shown: Int = ExShown.NONE, chosen: String = "", correct: Int = ExJudge.NONE, explanation: String = "",
        marks: List<ExMarkView> = emptyList(), passageText: String = "", blank: String = "",
    ) = ExCard(
        id = id, number = id, page = 0, multiple = false, starred = false, wrong = false, figure = false, hasOriginal = false,
        agentAnswer = false, chapter = "", section = "", stem = stem, options = options, answer = answer, explanation = explanation,
        shown = shown, chosen = chosen, correct = correct, lastAt = 0, tries = 0, rights = 0, marked = "", markedCorrect = 0,
        marks = marks, passageKey = if (passageText.isEmpty()) "" else "p1", passageCloze = passageText.isNotEmpty(),
        passageText = passageText, blank = blank,
    )

    private val stem = "已知 \$f(x)=x^2\$，求 \$f'(1)\$。\n\n| x | 1 | 2 |\n|---|---|---|\n| f | 1 | 4 |"
    private val options = listOf("A" to "\$1\$", "B" to "\$2\$", "C" to "\$\\frac{1}{2}\$", "D" to "以上都不对")

    private fun screen(host: FakeHost, deck: ExDeckView): ExerciseScreen {
        lateinit var s: ExerciseScreen
        scenario.onActivity { act ->
            s = ExerciseScreen(act, host)
            act.host.removeAllViews()
            act.host.addView(s.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            s.show(deck)
        }
        settle(800)
        return s
    }

    private fun engineViews(root: View): List<MarkdownStaticView> {
        val out = ArrayList<MarkdownStaticView>()
        fun walk(x: View) { if (x is MarkdownStaticView) out += x; if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i)) }
        walk(root)
        return out
    }

    private fun tap(target: View, x: Float, y: Float) {
        scenario.onActivity {
            // 从窗口根往下发，和手指一样经过父视图
            val root = target.rootView
            val loc = IntArray(2).also { target.getLocationInWindow(it) }
            val rx = loc[0] + x
            val ry = loc[1] + y
            val t = SystemClock.uptimeMillis()
            root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, rx, ry, 0))
            root.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, rx, ry, 0))
        }
        settle(300)
    }

    @Test
    fun exerciseAnsweringTapOnOptionTextSubmits() {
        val host = FakeHost()
        val s = screen(host, ExDeckView("s", "测试", 0, 0, 0, 0, listOf(card("1", stem, options))))
        save("exercise-answering", snap(s.view))
        val views = engineViews(s.view)
        val optB = views.firstOrNull { it.markdown == "\$2\$" }
        assertNotNull("选项 B 是引擎视图：${views.map { it.markdown }}", optB)
        assertTrue("题干排出来了", views.any { it.markdown == stem && it.height > 0 })
        assertFalse("作答时正文不能选中", optB!!.selectable)
        tap(optB, optB.width / 4f, optB.height / 2f)
        assertEquals("点选项 B 的正文 = 交卷 B", listOf("1:B"), host.submits)
    }

    @Test
    fun exerciseJudgedIsSelectableAndHighlighted() {
        val host = FakeHost()
        val plain = card("1", stem, options, explanation = "因为 \$f'(x)=2x\$，所以 \$f'(1)=2\$。",
            shown = ExShown.ROUND, chosen = "B", correct = ExJudge.RIGHT)
        val s0 = screen(host, ExDeckView("s", "测试", 0, 0, 1, 1, listOf(plain)))
        val stemView0 = engineViews(s0.view).first { it.markdown == stem }
        val before = snap(stemView0)
        val marked = plain.copy(marks = listOf(ExMarkView(ExMarkView.STEM, "求", 0)))
        scenario.onActivity { s0.show(ExDeckView("s", "测试", 0, 0, 1, 1, listOf(marked))) }
        settle(500)
        save("exercise-judged", snap(s0.view))
        val stemView = engineViews(s0.view).first { it.markdown == stem }
        assertTrue("判完题干能选中", stemView.selectable)
        assertNotNull("判完有选中菜单", stemView.selectionMenuItems)
        val after = snap(stemView)
        var diff = 0
        if (before.width == after.width && before.height == after.height) {
            for (y in 0 until after.height) for (x in 0 until after.width) if (before.getPixel(x, y) != after.getPixel(x, y)) diff++
        }
        assertTrue("「求」上画出了高亮底色（变了 $diff 个像素）", diff > 50)
        assertTrue("解析排出来了", engineViews(s0.view).any { it.markdown.startsWith("因为") && it.height > 0 })
    }

    @Test
    fun clozeTapOnBlankNumberGoesThere() {
        val host = FakeHost()
        val passage = "短文第一句 ( 21 ) 接着说，第二处 ( 22 ) 结束。"
        val cards = listOf(
            card("21", "", listOf("A" to "is", "B" to "are"), passageText = passage, blank = "21"),
            card("22", "", listOf("A" to "was", "B" to "were"), passageText = passage, blank = "22"),
        )
        val s = screen(host, ExDeckView("s", "完形", 0, 0, 0, 0, cards))
        save("exercise-cloze", snap(s.view))
        val pv = engineViews(s.view).firstOrNull { it.markdown == passage }
        assertNotNull("文章是引擎视图", pv)
        assertTrue("文章显示着：${pv!!.isShown} 高 ${pv.height}", pv.isShown && pv.height > 0)
        var x = 0f
        var y = 0f
        scenario.onActivity {
            val at = passage.indexOf("22")
            val r = pv.engine.firstRect(at, 2)!!
            val d = pv.resources.displayMetrics.density
            x = pv.paddingLeft + r.centerX() * d
            y = pv.paddingTop + r.centerY() * d
        }
        tap(pv, x, y)
        assertEquals("点空号 22 跳到第 2 题", listOf(1), host.gos)
    }
}
