package com.xvan.unireader.local

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.xvan.unireader.R
import com.xvan.unireader.shared.QuickOpenMatch.Kind
import com.xvan.unireader.shared.ViewTestActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * 快速打开弹层（`../docs/QUICK-OPEN-PLAN.md §10`）：没输入 = 最近打开 + 整份列表；输入了 = 分组结果（拼音、`kind:`、没有结果）；
 * 组尾「显示全部」展开；点一行 = 关弹层再打开。只在 iQOO 上跑（别在用户的平板上跑）。
 */
class QuickOpenSheetTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var scenario: ActivityScenario<ViewTestActivity>
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val opened = ArrayList<String>()

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ViewTestActivity::class.java)
    }

    @After
    fun tearDown() {
        scenario.close()
    }

    private fun settle() {
        inst.waitForIdleSync()
        Thread.sleep(150)
        inst.waitForIdleSync()
    }

    private fun entry(kind: Kind, title: String, last: String? = null, context: String = "", matchName: String? = null) =
        QuickOpenSheet.Entry(kind, title, "", R.drawable.ic_doc, false, last, context, matchName) { opened += title }

    private val entries = listOf(
        entry(Kind.PDF, "高等数学同济第七版", "2026-12-10T08:00:00.000Z"),
        entry(Kind.PDF, "线性代数", "2026-12-12T08:00:00.000Z"),
        entry(Kind.PDF, "概率论", null),
        entry(Kind.MARKDOWN, "极限笔记", "2026-12-13T08:00:00.000Z", context = "数学"),
        entry(Kind.BOARD, "草稿", "2026-12-01T08:00:00.000Z"),
        entry(Kind.WEB, "计算机网络实验", "2026-12-11T08:00:00.000Z"),
        entry(Kind.EXERCISE_GROUP, "全部习题"),
        entry(Kind.EXERCISE_GROUP, "高等数学同济第七版 · 第二章 导数", context = "高等数学同济第七版", matchName = "第二章 导数"),
    ) + (1..7).map { entry(Kind.PDF, "习题集 第 $it 册") }

    private fun titles(s: QuickOpenSheet) = s.shown.map { it.title }

    private fun type(s: QuickOpenSheet, text: String) {
        scenario.onActivity { s.edit.setText(text) }
        settle()
    }

    /** 拼音在后台算（第一次要加载系统的转写表）：等到「gdsx」出结果 */
    private fun awaitFields(s: QuickOpenSheet) {
        val until = System.currentTimeMillis() + 10_000
        type(s, "gdsx")
        while (s.shown.isEmpty() && System.currentTimeMillis() < until) settle()
    }

    private fun findText(v: View, prefix: String): TextView? {
        if (v is TextView && v.text.toString().startsWith(prefix)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), prefix)?.let { return it }
        return null
    }

    @Test
    fun emptyShowsRecentThenBrowse() {
        lateinit var s: QuickOpenSheet
        var browse: View? = null
        scenario.onActivity { act ->
            s = QuickOpenSheet(act)
            s.show("打开", entries) { box, _ -> browse = TextView(act).apply { text = "整份列表" }.also(box::addView) }
        }
        settle()
        // 最近打开：只列文件、按上次打开新的在前、最多 5 条；习题组和没打开过的不在里面
        assertEquals(listOf("极限笔记", "线性代数", "计算机网络实验", "高等数学同济第七版", "草稿"), titles(s))
        assertTrue("没输入时整份列表显示着", browse!!.isShown)
        awaitFields(s)
        assertFalse("输入了就收起整份列表", browse!!.isShown)
    }

    @Test
    fun typingFiltersByNamePinyinAndKind() {
        lateinit var s: QuickOpenSheet
        scenario.onActivity { act ->
            s = QuickOpenSheet(act)
            s.show("打开", entries) { _, _ -> }
        }
        settle()
        awaitFields(s)
        assertEquals("首字母", "高等数学同济第七版", titles(s).first())
        type(s, "xxds")
        assertEquals(listOf("线性代数"), titles(s))
        type(s, "kind:网页")
        assertEquals("只写 kind: 列那一类", listOf("计算机网络实验"), titles(s))
        type(s, "高等数学")
        assertEquals("章节那一级习题只靠书名不出来", listOf("高等数学同济第七版"), titles(s))
        type(s, "高等数学 导数")
        assertEquals(listOf("高等数学同济第七版 · 第二章 导数"), titles(s))
        type(s, "数学")
        assertTrue("笔记所在文件夹能缩小范围", "极限笔记" in titles(s))
        type(s, "没有这个东西")
        assertTrue(s.shown.isEmpty())
    }

    @Test
    fun showAllExpandsAGroupAndTapOpens() {
        lateinit var s: QuickOpenSheet
        lateinit var dlg: AlertDialog
        scenario.onActivity { act ->
            s = QuickOpenSheet(act)
            dlg = s.show("打开", entries) { _, _ -> }
        }
        settle()
        awaitFields(s)
        type(s, "习题集")
        assertEquals("最佳匹配 1 条 + PDF 一组先列 5 条", 6, s.shown.size)
        val more = inst.targetContext.getString(R.string.qo_more, 6)
        scenario.onActivity { findText(dlg.window!!.decorView, more)!!.performClick() }
        settle()
        assertEquals("展开后 7 本都在", 7, s.shown.size)
        scenario.onActivity { s.edit.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO) }
        settle()
        assertEquals("回车打开第一条", listOf(s.shown.first().title), opened)
        assertFalse("打开后弹层收起", dlg.isShowing)
    }
}
