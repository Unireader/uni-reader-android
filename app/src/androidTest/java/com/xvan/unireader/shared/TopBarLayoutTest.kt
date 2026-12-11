package com.xvan.unireader.shared

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * 顶栏排法的界面测试（2026-12-11 用户：「先做测试吧」——多行 / 折叠改出过「浮着的组变胖」「拖进顶栏的组被压成竖条、
 * 页码截断」两次）。在 debug 包的空白页面 [ViewTestActivity] 里按给定宽度摆一条真顶栏（真 [TopBar] + [Toolbox]），
 * 量每颗键的位置与尺寸。布局记在单独一份本机记录 [PREFS]，不碰用户的工具栏布局。
 *
 * 守住的几条：
 * - 不压扁、不截断：每颗显示着的键都是原尺寸、整颗落在顶栏（浮着的组：落在屏幕）里；
 * - 顶栏**永远一行高**（不挤占页面）；展开时第一行放不下的组在紧贴顶栏下沿、盖在内容上的浮层里折行，
 *   **所有键都在**（不收进 ⋯），露出折叠键；折叠 = 浮层收起；
 * - 放得下一整行的组不拆到两行；
 * - 浮着的组永远一行（贴近屏幕右边也不折）；
 * - 宽屏放得下时一行、不露折叠键。
 */
class TopBarLayoutTest {

    /** 卡住的用例一分钟就判失败，别让整轮测试挂着（2026-12-11 卡过十分钟） */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var scenario: ActivityScenario<ViewTestActivity>
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ViewTestActivity::class.java)
    }

    @After
    fun tearDown() {
        scenario.onActivity { it.getSharedPreferences(PREFS, 0).edit().clear().commit() }
        scenario.close()
    }

    /** 摆好的一条顶栏：[keys] = 登记过的每颗键（按钮 + 页码） */
    private class Bar(val bar: TopBar, val root: FrameLayout, val keys: Map<String, View>, val layout: ToolLayout)

    private fun dp(v: Int): Int = (v * inst.targetContext.resources.displayMetrics.density + 0.5f).toInt()

    /** 按 [widthDp] 宽摆一条顶栏（[layout] 先写进测试用的那份记录），等它排稳 */
    private fun build(widthDp: Int, layout: ToolLayout, expanded: Boolean): Bar {
        lateinit var out: Bar
        scenario.onActivity { act ->
            act.getSharedPreferences(PREFS, 0).edit().clear()
                .putString("layout", layout.toJson()).putBoolean("multiRow", expanded).commit()
            val bar = TopBar(act, PREFS)
            val keys = LinkedHashMap<String, View>()
            for (g in layout.groups) for (k in g.keys) {
                if (k == "pageLabel" || k.startsWith("pad")) continue
                keys[k] = bar.icon(k, R.drawable.ic_more, k) {}
            }
            keys["pageLabel"] = bar.pageLabel
            bar.setPageLabel("10/17", "139%")
            val root = FrameLayout(act)
            act.host.removeAllViews()
            act.host.addView(root, FrameLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.MATCH_PARENT))
            root.addView(bar.view, FrameLayout.LayoutParams(-1, -2))
            bar.tools.attach(root)
            out = Bar(bar, root, keys, layout)
        }
        settle()
        return out
    }

    /**
     * 顶栏的排法要几拍才稳（量宽 → 收进 ⋯ / 折行 → 露折叠键 → 再排），多等几轮；然后**数 600ms 内还排了几次**，
     * 应为 0（排不稳 = 每帧来回重排，真机上就是一直耗电、等测试的 `waitForIdleSync` 也永远等不到，2026-12-11 卡过一次）。
     * 等主线程用带时限的投递，不用 `waitForIdleSync`（主线程停不下来时它会一直等）。
     */
    private fun settle() {
        repeat(8) {
            mainTurn()
            Thread.sleep(40)
        }
        val passes = java.util.concurrent.atomic.AtomicInteger()
        val l = android.view.ViewTreeObserver.OnGlobalLayoutListener { passes.incrementAndGet() }
        scenario.onActivity { it.host.viewTreeObserver.addOnGlobalLayoutListener(l) }
        Thread.sleep(600)
        scenario.onActivity { it.host.viewTreeObserver.removeOnGlobalLayoutListener(l) }
        assertEquals("顶栏排不稳，600ms 里还在重排", 0, passes.get())
    }

    /** 等主线程把眼前的活干完一轮（最多 2 秒） */
    private fun mainTurn() {
        val latch = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post { latch.countDown() }
        assertTrue("主线程 2 秒没空出来", latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
    }

    /** [v] 在 [root] 里的框 [左, 上, 右, 下] */
    private fun box(v: View, root: View): IntArray {
        val a = IntArray(2).also { v.getLocationInWindow(it) }
        val r = IntArray(2).also { root.getLocationInWindow(it) }
        val x = a[0] - r[0]
        val y = a[1] - r[1]
        return intArrayOf(x, y, x + v.width, y + v.height)
    }

    private fun shown(b: Bar): Map<String, View> = b.keys.filterValues { it.isShown && it.width > 0 }

    /** 不压扁：按钮原尺寸；页码不窄于它一行字的宽 */
    private fun assertFullSize(b: Bar, keys: Collection<String>) {
        for (k in keys) {
            val v = b.keys.getValue(k)
            if (k == "pageLabel") {
                val natural = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    .let { spec -> v.measure(spec, spec); v.measuredWidth }
                assertTrue("页码被截断：宽 ${v.width} < 一行字 $natural", v.width >= natural)
            } else {
                assertEquals("$k 被压扁（宽）", dp(Ui.TOUCH), v.width)
                assertEquals("$k 被压扁（高）", dp(Ui.TOUCH), v.height)
            }
        }
    }

    /** 整颗落在 [containers] 之一的框里 */
    private fun assertInside(b: Bar, keys: Collection<String>, vararg containers: View, what: String) {
        val cs = containers.filter { it.isShown }.map { box(it, b.root) }
        for (k in keys) {
            val v = box(b.keys.getValue(k), b.root)
            assertTrue(
                "$k 伸出$what：键 ${v.toList()} / $what ${cs.map { it.toList() }}",
                cs.any { c -> v[0] >= c[0] && v[2] <= c[2] && v[1] >= c[1] && v[3] <= c[3] },
            )
        }
    }

    /** 顶栏一行高；浮层（有的话）紧贴顶栏下沿、与顶栏同宽 */
    private fun assertBarOneLineOverlayBelow(b: Bar, expectOverlay: Boolean) {
        assertEquals("顶栏不是一行高（多出来的行该盖在内容上，不挤占页面）", oneLineHeight(), b.bar.height())
        assertEquals("顶栏视图实际高度不是一行", oneLineHeight(), b.bar.view.height)
        val panel = b.bar.extraPanel
        assertEquals("浮层显示与否不对", expectOverlay, panel.isShown)
        if (expectOverlay) {
            val bar = box(b.bar.view, b.root)
            val p = box(panel, b.root)
            assertEquals("浮层没贴着顶栏下沿", bar[3], p[1])
            assertEquals("浮层左边没对齐顶栏", bar[0], p[0])
            assertEquals("浮层右边没对齐顶栏", bar[2], p[2])
        }
    }

    private fun dockedKeys(b: Bar): List<String> =
        b.layout.groups.filter { it.docked }.flatMap { it.keys }.filter { it in b.keys }

    /** 放得下一整行（顶栏内宽减去 ⋯ 与折叠键）的组，各键在同一行 */
    private fun assertGroupsNotSplit(b: Bar) {
        val line = b.bar.view.width - b.bar.view.paddingLeft - b.bar.view.paddingRight - 2 * dp(Ui.TOUCH)
        for (g in b.layout.groups.filter { it.docked && it.pin != ToolLayout.PIN_RIGHT }) {
            val ks = g.keys.filter { it in b.keys && b.keys.getValue(it).isShown }
            val need = ks.sumOf { b.keys.getValue(it).width } + if (g.pinned) 0 else dp(Toolbox.GRIP_W)
            if (ks.isEmpty() || need > line) continue
            // 比竖直中线（页码比按钮矮，居中后上边不齐，但在同一行）
            val mids = ks.map { k -> box(b.keys.getValue(k), b.root).let { (it[1] + it[3]) / 2 } }
            assertEquals("「${g.id}」组放得下一行却被拆开：${ks.zip(mids)}", 1, mids.toSet().size)
        }
    }

    private fun oneLineHeight(): Int = dp(TopBar.BAR_H) + 1

    // ---------- 用例 ----------

    /** 用户手机上的布局：三组都固定在左、「状态」拖进了顶栏中间。展开 = 全部键都在、原尺寸、折成几行 */
    @Test
    fun phone_expanded_userLayout_allKeysFullSizeAndWrapped() {
        val b = build(360, userLayout(statusDocked = true), expanded = true)
        scenario.onActivity {
            val docked = dockedKeys(b)
            val missing = docked.filter { it !in shown(b) }
            assertTrue("展开时有键没显示（被收进 ⋯？）：$missing", missing.isEmpty())
            assertFullSize(b, docked)
            assertInside(b, docked, b.bar.view, b.bar.extraPanel, what = "顶栏 / 浮层")
            assertGroupsNotSplit(b)
            assertBarOneLineOverlayBelow(b, expectOverlay = true)
            assertTrue("排不下却没露折叠键", b.bar.foldShown())
        }
    }

    /** 同一布局折叠：一行高，显示着的键原尺寸、不伸出顶栏，露折叠键（好再展开） */
    @Test
    fun phone_folded_userLayout_oneLine() {
        val b = build(360, userLayout(statusDocked = true), expanded = false)
        scenario.onActivity {
            assertEquals("折叠后不是一行高", oneLineHeight(), b.bar.height())
            val vis = shown(b).keys.filter { it in dockedKeys(b) }
            assertFullSize(b, vis)
            // 中间那段可以横向滚动，只查固定组（不滚动的那部分）不伸出顶栏
            val pinnedVis = b.layout.groups.filter { it.docked && it.pinned }.flatMap { it.keys }.filter { it in vis }
            assertInside(b, pinnedVis, b.bar.view, what = "顶栏")
            assertFalse("折叠后浮层还在", b.bar.extraPanel.isShown)
            assertTrue("一行排不下却没露折叠键（折叠后就展不开了）", b.bar.foldShown())
        }
    }

    /** 展开 → 折叠 → 展开来回切，回到的样子与直接摆出来的一样 */
    @Test
    fun phone_toggleFold_roundTrip() {
        val b = build(360, userLayout(statusDocked = true), expanded = true)
        val h0 = IntArray(1)
        scenario.onActivity { h0[0] = b.bar.height(); b.bar.setExpanded(false) }
        settle()
        scenario.onActivity {
            assertEquals("折叠后不是一行高", oneLineHeight(), b.bar.height())
            b.bar.setExpanded(true)
        }
        settle()
        scenario.onActivity {
            assertEquals("再展开高度变了", h0[0], b.bar.height())
            val docked = dockedKeys(b)
            assertTrue("再展开有键没回来", docked.all { it in shown(b) })
            assertFullSize(b, docked)
            assertBarOneLineOverlayBelow(b, expectOverlay = true)
        }
    }

    /** 浮着的组贴近屏幕右边：仍是一行，整组在屏幕里 */
    @Test
    fun floatingGroup_nearRightEdge_staysOneLine() {
        val b = build(360, userLayout(statusDocked = false, statusX = dp(330)), expanded = true)
        scenario.onActivity {
            val ks = listOf("fingerState", "sync", "latency", "pageLabel")
            val tops = ks.map { k -> box(b.keys.getValue(k), b.root).let { (it[1] + it[3]) / 2 } }.toSet()
            assertEquals("浮着的组被折成了几行：$tops", 1, tops.size)
            assertFullSize(b, ks)
            assertInside(b, ks, b.root, what = "屏幕")
        }
    }

    /** 平板宽（1280dp）默认布局：一行放得下，不折行、不露折叠键 */
    @Test
    fun tablet_defaultLayout_oneLineNoFoldButton() {
        val b = build(1280, ToolLayout.defaults(), expanded = true)
        scenario.onActivity {
            assertBarOneLineOverlayBelow(b, expectOverlay = false)
            assertFalse("放得下却露了折叠键", b.bar.foldShown())
            val docked = dockedKeys(b)
            assertTrue("有键没显示", docked.all { it in shown(b) })
            assertFullSize(b, docked)
            assertInside(b, docked, b.bar.view, what = "顶栏")
        }
    }

    /** 手机上默认布局（固定在右的「状态」）展开：全部在、原尺寸、不伸出 */
    @Test
    fun phone_expanded_defaultLayout() {
        val b = build(360, ToolLayout.defaults(), expanded = true)
        scenario.onActivity {
            val docked = dockedKeys(b)
            assertTrue("展开时有键没显示", docked.all { it in shown(b) })
            assertFullSize(b, docked)
            assertInside(b, docked, b.bar.view, b.bar.extraPanel, what = "顶栏 / 浮层")
            assertGroupsNotSplit(b)
            assertBarOneLineOverlayBelow(b, expectOverlay = true)
        }
    }

    /** 用户手机上的布局（2026-12-11 读自平板的本机记录）：导航 / 笔 / 页面三组固定在左，「状态」浮着或拖进了中间 */
    private fun userLayout(statusDocked: Boolean, statusX: Int = -1): ToolLayout {
        val l = ToolLayout.defaults()
        for (g in l.groups) {
            when (g.id) {
                ToolLayout.G_NAV, ToolLayout.G_PEN, ToolLayout.G_PAGE -> g.pin = ToolLayout.PIN_LEFT
                ToolLayout.G_STATUS -> {
                    g.pin = ToolLayout.PIN_NONE
                    g.docked = statusDocked
                    if (!statusDocked) { g.x = statusX; g.y = dp(200) }
                }
            }
        }
        return l
    }

    private companion object {
        const val PREFS = "toolbars_test"
    }
}
