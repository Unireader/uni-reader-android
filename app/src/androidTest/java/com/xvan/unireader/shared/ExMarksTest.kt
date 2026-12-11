package com.xvan.unireader.shared

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.shared.exercise.ExMarks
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

/**
 * 习题正文换成引擎视图后的高亮与选中（[ExMarks]，`../docs/ANDROID-MDCORE-PLAN.md` S2）。守住的几条：
 * - 高亮按源码位置找到、画出底色（换掉上一次的）；找不到的不出错；
 * - 作答时不能选中：点正文 = 点这一行（选项靠它点选）；
 * - 判完能选中：菜单项按选中的源码范围现算；
 * - 点按位置换回源码位置（完形填空点空号跳题靠它）。
 */
class ExMarksTest {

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

    private class Row(val row: LinearLayout, val body: MarkdownStaticView, var clicks: Int = 0)

    /** 照选项那一行摆：可点的一行 + 里面的正文视图 */
    private fun row(md: String): Row {
        lateinit var r: Row
        scenario.onActivity { act ->
            val body = MarkdownStaticView(act).apply { markdown = md }
            val row = LinearLayout(act).apply { isClickable = true }
            row.addView(body, LinearLayout.LayoutParams(-1, -2))
            r = Row(row, body)
            row.setOnClickListener { r.clicks++ }
            act.host.removeAllViews()
            act.host.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        inst.waitForIdleSync()
        return r
    }

    private fun snapshot(r: Row): Bitmap {
        lateinit var b: Bitmap
        scenario.onActivity {
            b = Bitmap.createBitmap(r.body.width, r.body.height, Bitmap.Config.ARGB_8888)
            r.body.draw(Canvas(b))
        }
        return b
    }

    private fun differs(a: Bitmap, b: Bitmap): Int {
        var n = 0
        for (y in 0 until a.height) for (x in 0 until a.width) if (a.getPixel(x, y) != b.getPixel(x, y)) n++
        return n
    }

    @Test
    fun highlightsAreFoundInSourceAndDrawn() {
        val r = row("函数 \$f(x)=x^2\$ 在 **区间** 上单调，区间端点另算。")
        val before = snapshot(r)
        scenario.onActivity { ExMarks.apply(r.body, listOf(ExMarks.Hl("区间", 1, ExMarks.MARK_COLOR), ExMarks.Hl("没有的字", 0, ExMarks.MARK_COLOR))) }
        inst.waitForIdleSync()
        val marked = snapshot(r)
        assertTrue("第二处「区间」上了底色", differs(before, marked) > 100)
        scenario.onActivity { ExMarks.apply(r.body, emptyList()) }
        inst.waitForIdleSync()
        assertEquals("清空后和原来一样", 0, differs(before, snapshot(r)))
    }

    @Test
    fun notSelectableTapGoesToTheRow() {
        val r = row("选项 A 的正文，点它就是选这个选项。")
        scenario.onActivity { ExMarks.setSelectable(r.body, null) }
        assertFalse(r.body.selectable)
        scenario.onActivity {
            val t = SystemClock.uptimeMillis()
            val x = r.body.width / 3f
            val y = r.body.height / 2f
            r.row.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            r.row.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0))
        }
        inst.waitForIdleSync()
        assertEquals("点正文 = 点这一行", 1, r.clicks)
    }

    @Test
    fun selectableMenuIsWorkedOutFromSourceRange() {
        val r = row("甲乙丙丁")
        var asked: Pair<Int, Int>? = null
        scenario.onActivity {
            ExMarks.setSelectable(r.body) { s, e -> asked = s to e; listOf(ExMarks.Item("高亮") {}) }
        }
        assertTrue(r.body.selectable)
        val items = r.body.selectionMenuItems!!(1, 3)
        assertEquals(1 to 3, asked)
        assertEquals(listOf("高亮"), items.map { it.first })
    }

    @Test
    fun tapPositionMapsBackToSource() {
        val md = "短文第一句。( 21 ) 处填一个词，接着是 ( 22 )。"
        val r = row(md)
        val at = md.indexOf("22")
        var pos = -1
        scenario.onActivity {
            val d = r.body.resources.displayMetrics.density
            val rect = r.body.engine.firstRect(at, 2)
            assertNotNull("「22」排出来了", rect)
            pos = ExMarks.positionAt(r.body, r.body.paddingLeft + rect!!.centerX() * d, r.body.paddingTop + rect.centerY() * d) ?: -1
        }
        assertTrue("点在「22」上换回它的源码位置：$pos（应在 $at..${at + 2}）", pos in at..at + 2)
    }

    @Test
    fun tapOutsideTextIsNull() {
        val r = row("短")
        var pos: Int? = 0
        scenario.onActivity { pos = ExMarks.positionAt(r.body, r.body.width - 2f, r.body.height / 2f) }
        assertEquals("行尾以外不算点到字", null, pos)
    }
}
