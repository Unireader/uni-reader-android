package com.xvan.unireader.local

import android.graphics.RectF
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.shared.ViewTestActivity
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import tech.xvanturing.markdownengine.MdMathClick

/**
 * 笔记页换成引擎的编辑区（2026-12-14 用户定，`../docs/ANDROID-MDCORE-PLAN.md` S5；同 Mac `MathPopoverTests` / `HiddenContentTests`）：
 * 打开就是可编辑的、几个开关默认开；遮住的内容「全部显示 / 遮住全部」真的展开 / 收起；
 * 长公式按引擎认出的范围写回、正文改了、停手存盘写进文件。只在 iQOO 上跑（别在用户的平板上跑）。
 */
class MdNoteEditorTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var scenario: ActivityScenario<ViewTestActivity>
    private val inst = InstrumentationRegistry.getInstrumentation()
    private lateinit var ws: File

    @Before
    fun setUp() {
        ws = File(inst.targetContext.cacheDir, "mdnote-${UUID.randomUUID()}").apply { mkdirs() }
        scenario = ActivityScenario.launch(ViewTestActivity::class.java)
    }

    @After
    fun tearDown() {
        scenario.close()
        ws.deleteRecursively()
    }

    private fun settle(ms: Long = 500) {
        inst.waitForIdleSync()
        Thread.sleep(ms)
        inst.waitForIdleSync()
    }

    @Test
    fun editorOpensEditableAndWritesBack() {
        val tex = """1+x+\dfrac{x^2}{2!}+\cdots=\sum\limits_{n=0}^{\infty}\dfrac{x^n}{n!}"""
        val formula = "$" + tex + "$"
        val body = (1..12).joinToString("\n") { "> 第 $it 行答案" }
        val text = "# 题\n\n| 函数 | 展开式 |\n|---|---|\n| e^x | $formula |\n\n> [!hide] 答案\n$body\n\n后面\n"
        val file = File(ws, "Notes/背题.md").apply { parentFile!!.mkdirs(); writeText(text) }
        lateinit var c: MdNoteController
        scenario.onActivity { act ->
            c = MdNoteController(act)
            act.host.removeAllViews()
            act.host.addView(c.view, FrameLayout.LayoutParams(-1, -1))
            c.bind(null, ws)
            c.open("背题.md")
        }
        settle(1000)

        scenario.onActivity {
            val e = c.editor
            assertEquals("打开就是文件里的正文", text, e.text)
            assertTrue("能直接改", e.editable)
            assertTrue("遮住的内容打开了", e.hideContent)
            assertTrue("链接地址收成图标默认开", e.collapseLinkUrls)
            assertTrue("长公式弹框默认开", e.collapseLongMath)

            val w = e.width.coerceAtLeast(600)
            val hidden = e.heightForWidth(w)
            e.showAllHidden(true)
            val shown = e.heightForWidth(w)
            assertTrue("全部显示：12 行答案展开（$hidden → $shown）", shown > hidden + 100)
            e.showAllHidden(false)
            assertEquals("遮住全部：收回去", hidden, e.heightForWidth(w))
            assertEquals("只改显示、不改正文", text, e.text)
            assertTrue("只改显示方式不算没存的改动（不白存一次）", c.unsavedSyncPaths().isEmpty())

            // 选中整段公式 → 引擎认出这个收起的长公式 → 照弹框「确定」那条路写回
            val start = text.indexOf(formula)
            e.engine.select(start, formula.length)
            val m = e.engine.selectedMath()
            assertNotNull("选中后引擎认出它是收起的长公式", m)
            m!!
            val click = MdMathClick(m.tex, m.start, m.length, m.texStart, m.texLength, m.block, RectF())
            val original = e.text.substring(click.start, click.start + click.length)
            assertTrue(MdNoteEdits.stillThere(e.text, click.start, click.length, original))
            assertTrue("写回", e.replaceMath(click, MdNoteEdits.tex(new, click.tex)!!))
            assertEquals("只换了公式那一段", text.replace(formula, "$$new$"), e.text)
            assertEquals("没存之前编辑区里的字就是这篇的正文（Agent 改它）", e.text, c.liveText("背题.md"))
            c.flush()
        }
        assertEquals("存盘写进文件", text.replace(formula, "$$new$"), file.readText())
    }

    private val new = """e^x=\sum_{n=0}^{\infty}\frac{x^n}{n!}"""
}
