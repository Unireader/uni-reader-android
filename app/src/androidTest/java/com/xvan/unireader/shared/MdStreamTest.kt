package com.xvan.unireader.shared

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.markdownengine.MarkdownStaticView

/**
 * Agent 回复的流式显示（[MdStream]，`../docs/ANDROID-MDCORE-PLAN.md` S1）：碎片并流，不每个碎片都重排；说完当场补全；
 * 显示的永远是收到的全文、不丢字。
 */
class MdStreamTest {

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

    private fun make(): MdStream {
        lateinit var st: MdStream
        scenario.onActivity { act ->
            val v = MarkdownStaticView(act)
            act.host.removeAllViews()
            act.host.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            st = MdStream(v)
        }
        inst.waitForIdleSync()
        return st
    }

    private fun shown(st: MdStream): String {
        var t = ""
        scenario.onActivity { t = st.view.markdown }
        return t
    }

    @Test
    fun fragmentsAreCoalescedThenShown() {
        val st = make()
        val parts = listOf("先算 ", "$\\int_0^1 x\\,dx$", "，", "结果是 **1/2**。\n\n", "| a | b |\n|---|---|\n| 1 | < |\n")
        scenario.onActivity { for (p in parts) st.append(p) }
        assertEquals("同一拍里的碎片还没换进视图", "", shown(st))
        Thread.sleep(MdStream.INTERVAL_MS * 3)
        inst.waitForIdleSync()
        assertEquals("间隔过后显示全文", parts.joinToString(""), shown(st))
        var h = 0
        scenario.onActivity { h = st.view.height }
        assertTrue("视图排出了高度：$h", h > 0)
    }

    @Test
    fun finishShowsEverythingAtOnce() {
        val st = make()
        scenario.onActivity {
            st.append("第一段")
            st.append("，接着")
            st.finish()
        }
        assertEquals("说完当场补全，不等间隔", "第一段，接着", shown(st))
        Thread.sleep(MdStream.INTERVAL_MS * 3)
        inst.waitForIdleSync()
        assertEquals("取消了等着的那次，之后也不变", "第一段，接着", shown(st))
    }

    @Test
    fun longStreamNeverDropsText() {
        val st = make()
        val sb = StringBuilder()
        repeat(60) { i ->
            val p = "第 $i 句。"
            sb.append(p)
            scenario.onActivity { st.append(p) }
            Thread.sleep(7)
        }
        Thread.sleep(MdStream.INTERVAL_MS * 3)
        inst.waitForIdleSync()
        assertEquals(sb.toString(), shown(st))
        assertEquals(sb.toString(), st.text)
    }
}
