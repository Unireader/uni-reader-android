package com.xvan.unireader.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 笔记编辑区两个弹框写回的判断（同 Mac `NoteLinkDisplayTests` 改地址一段、`MathPopoverTests`）。 */
class MdNoteEditsTest {
    @Test
    fun linkUrl() {
        assertEquals("首尾空白去掉、空格写成 %20", "https://a.com/x%20y", MdNoteEdits.linkUrl("  https://a.com/x y \n", "https://a.com/"))
        assertNull("没变不写", MdNoteEdits.linkUrl("https://a.com/", "https://a.com/"))
        assertNull("空的不写", MdNoteEdits.linkUrl("   ", "https://a.com/"))
    }

    @Test
    fun tex() {
        assertEquals("x^2", MdNoteEdits.tex(" x^2 \n", "x^3"))
        assertNull("没变不写（首尾空白不算变）", MdNoteEdits.tex("x^2", " x^2 "))
        assertNull("空的不写", MdNoteEdits.tex("", "x"))
    }

    @Test
    fun stillThere() {
        val text = "前 [题](unireader://open?ex=E1) 后"
        val start = text.indexOf("unireader")
        val old = "unireader://open?ex=E1"
        assertTrue(MdNoteEdits.stillThere(text, start, old.length, old))
        assertFalse("那一段被改了", MdNoteEdits.stillThere(text.replace("E1", "E2"), start, old.length, old))
        assertFalse("正文变短、范围出界", MdNoteEdits.stillThere("前", start, old.length, old))
        assertFalse("长度对不上", MdNoteEdits.stillThere(text, start, old.length - 1, old))
    }
}
