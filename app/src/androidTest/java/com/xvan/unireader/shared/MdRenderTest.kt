package com.xvan.unireader.shared

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.shared.anim.AnimBlockView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.markdownengine.MarkdownStaticView
import tech.xvanturing.markdownengine.MdLink
import tech.xvanturing.markdownengine.MdWikiInfo

/**
 * 笔记阅读态换成自家引擎后的界面测试（`../docs/ANDROID-MDCORE-PLAN.md` S1）：在 debug 包的空白页面 [ViewTestActivity] 里
 * 照两模式的摆法（竖排容器放进滚动视图）摆一篇样张，量引擎只读视图。
 *
 * 守住的几条：
 * - 整篇是一个引擎视图，高度 > 0；同一个容器再显示别的文字时复用同一个视图；
 * - ```anim 块变成跟着文字的演示视图（[AnimBlockView]）；
 * - 图异步到了以后视图重新要图、变高；拿不到的图不出错；
 * - 合并单元格（`<` / `^`）不当文字显示；
 * - `[[…]]` 问过宿主在不在；点链接给宿主的仍是 `uniwiki:` / `uniimg:` 显示用链接（两模式的跳转代码不变）。
 */
class MdRenderTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var scenario: ActivityScenario<ViewTestActivity>
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ViewTestActivity::class.java)
    }

    @After
    fun tearDown() = scenario.close()

    private class Page(val box: LinearLayout, val links: MutableList<String>, val asked: MutableList<String>, val images: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()))

    private fun dp(v: Int): Int = (v * inst.targetContext.resources.displayMetrics.density + 0.5f).toInt()

    private fun settle(ms: Long = 300) {
        inst.waitForIdleSync()
        Thread.sleep(ms)
        inst.waitForIdleSync()
    }

    /** 照两模式的摆法摆好，显示 [text]；图 [delayMs] 毫秒后在后台线程交回（[missing] 里的给 null） */
    private fun show(text: String, delayMs: Long = 400, missing: Set<String> = emptySet()): Page {
        lateinit var page: Page
        scenario.onActivity { act ->
            val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            val scroll = ScrollView(act).apply { addView(box) }
            act.host.removeAllViews()
            act.host.addView(scroll, FrameLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.MATCH_PARENT))
            page = Page(box, ArrayList(), ArrayList())
            render(act, page, text, delayMs, missing)
        }
        settle()
        return page
    }

    private fun render(act: ViewTestActivity, page: Page, text: String, delayMs: Long, missing: Set<String>) {
        MdRender.into(
            act, page.box, text,
            image = { target, done ->
                page.images += target
                Thread {
                    Thread.sleep(delayMs)
                    done(if (target in missing) null else Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888))
                }.start()
            },
            onLink = { page.links += it },
            wiki = { t -> page.asked += t; MdWikiInfo(exists = t == "已有") },
        )
    }

    private fun view(p: Page): MarkdownStaticView = p.box.getChildAt(0) as MarkdownStaticView

    private fun descendants(v: View): List<View> =
        if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else listOf(v)

    @Test
    fun wholeNoteIsOneEngineViewAndIsReused() {
        val p = show("# 标题\n\n正文 $\\xlongequal{u=x} y$ 一段。\n\n$$\\int_0^1 x\\,dx$$\n")
        val v = view(p)
        assertTrue("引擎视图有高度：${v.height}", v.height > dp(40))
        scenario.onActivity { render(it, p, "换一篇", 0, emptySet()) }
        settle()
        assertSame("同一个容器换文字时复用引擎视图", v, view(p))
        assertEquals("换一篇", v.markdown)
    }

    @Test
    fun animBlockBecomesAnimView() {
        val p = show("前面\n\n```anim\narray A = [5, 1, 4, 2]\nstep Compare\n  mark A[0..1] active\n  swap A[0] A[1]\n```\n\n后面\n")
        val anims = descendants(view(p)).filterIsInstance<AnimBlockView>()
        assertEquals("一个演示视图", 1, anims.size)
        assertTrue("演示视图有高度：${anims[0].height}", anims[0].height > dp(40))
    }

    @Test
    fun imagesArriveLaterAndGrowTheView() {
        val p = show("上面\n\n![[图.png]]\n\n![[没有.png]]\n\n下面\n", delayMs = 600, missing = setOf("没有.png"))
        val before = view(p).height
        settle(1200)
        val after = view(p).height
        assertTrue("宿主被要过图：${p.images}", p.images.containsAll(listOf("图.png", "没有.png")))
        assertTrue("图到了以后变高：$before → $after", after > before + dp(100))
    }

    @Test
    fun mergedCellsAreNotShownAsText() {
        val p = show("| 甲 | 乙 | 丙 |\n|---|---|---|\n| 合并 | < | 单独 |\n| 一 | 二 | 三 |\n")
        val readable = view(p).accessibleText
        assertTrue("表格读出来了：$readable", readable.contains("合并") && readable.contains("单独"))
        assertFalse("被合并的格子不读成 <：$readable", readable.contains(", <"))
    }

    @Test
    fun linksGoToHostAsDisplayLinks() {
        val p = show("见 [[已有]] 与 [[没有|别名]]，还有 [网页](https://example.com)。\n")
        assertTrue("问过宿主 [[…]] 在不在：${p.asked}", p.asked.containsAll(listOf("已有")) && p.asked.any { it.startsWith("没有") })
        scenario.onActivity {
            val v = view(p)
            v.onLinkClick!!(MdLink(true, "没有|别名"))
            v.onLinkClick!!(MdLink(false, "https://example.com"))
        }
        assertEquals(listOf(MdDisplay.WIKI_SCHEME + MdDisplay.encode("没有"), "https://example.com"), p.links)
    }
}
