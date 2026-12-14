package com.xvan.unireader.local.exercise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 数据升级：习题长链接改短。🔴 与 Mac `ExerciseLinkUpgradeTests` 同一组例子，改一边要同步另一边。 */
class ExLinkUpgradeTest {
    private val ws = "FADCCB32-8652-4668-9471-6A6EB96EB8A7"
    private val a = "09C0A673-958B-498B-B063-F4E53FC10EA1"
    private val b = "ABCDEF12-0000-4000-8000-000000000001"
    private val c = "ABCDEF12-1111-4000-8000-000000000002"
    private val ids = ExLinkUpgrade.shortIds(listOf(a, b, c.lowercase()))

    @Test
    fun shortIds() {
        assertEquals("不撞：8 位", "09C0A673", ids[a])
        assertEquals("前 8 位撞了：12 位", "ABCDEF12-000", ids[b])
        assertEquals("ABCDEF12-111", ids[c])
        val same12 = listOf("ABCDEF12-0000-4000-8000-000000000001", "ABCDEF12-0000-4000-8000-000000000009")
        assertEquals("12 位也撞：写全长", same12.toSet(), ExLinkUpgrade.shortIds(same12).values.toSet())
    }

    @Test
    fun rewrite() {
        val long = "unireader://open?ws=%2FUsers%2Fxvan%2FLibrary%2FApplication%20Support%2FUniReader%2FServers%2Fu%2F408%E5%AD%A6%E4%B9%A0%E5%8C%BA.unrd&wsid=$ws&ex=$a"
        val text = """
            | 年份 | 题 |
            |---|---|
            | 2024 | [2024 #21]($long) |
            | 2023 | [2023 #1](unireader://open?ws=%2Fa.unrd&ex=$b&redo=1) |
            尖括号 <unireader://open?ex=${c.lowercase()}> 光秃 unireader://open?wsid=$ws&ex=$a
            `[代码]($long)`
            ```
            $long
            ```
            别的工作区 [x](unireader://open?wsid=00000000-0000-0000-0000-000000000000&ex=$a)
            带页码 [p](unireader://open?ws=%2Fa.unrd&doc=D1&page=3&ex=$a)
            没有的题 [n](unireader://open?ws=%2Fa.unrd&ex=99999999-0000-0000-0000-000000000000)
            已是短的 [s](unireader://open?wsid=$ws&ex=09C0A673)
        """.trimIndent()
        val r = ExLinkUpgrade.rewrite(text, ws, ids)
        assertEquals("表格里的、带 redo 的、尖括号、光秃的", 4, r?.second)
        val out = r!!.first
        assertTrue("表格那一行只换地址", out.contains("| 2024 | [2024 #21](unireader://open?wsid=$ws&ex=09C0A673) |"))
        assertTrue("撞了用 12 位；redo 照留", out.contains("[2023 #1](unireader://open?wsid=$ws&ex=ABCDEF12-000&redo=1)"))
        assertTrue("尖括号的、小写 id", out.contains("<unireader://open?wsid=$ws&ex=ABCDEF12-111>"))
        assertTrue("代码里的不动", out.contains("`[代码]($long)`") && out.contains("```\n$long\n```"))
        assertTrue("别的工作区的不动", out.contains("wsid=00000000-0000-0000-0000-000000000000&ex=$a"))
        assertTrue("带别的定位参数的不动", out.contains("doc=D1&page=3&ex=$a"))
        assertTrue("认不出的题不动", out.contains("ex=99999999-0000-0000-0000-000000000000"))
        assertNull("再跑一遍：没有要改的（幂等）", ExLinkUpgrade.rewrite(out, ws, ids))
        assertNull(ExLinkUpgrade.rewrite("没有链接", ws, ids))
        assertNull("没有工作区 UUID：不改", ExLinkUpgrade.rewrite(text, "", ids))
        assertNull("frontmatter 里的不动", ExLinkUpgrade.rewrite("---\nsrc: $long\n---\n正文\n", ws, ids))
        assertEquals("工作区 UUID 大小写不同也算同一个（安卓建的是小写）", 1,
            ExLinkUpgrade.rewrite("[x](unireader://open?wsid=${ws.lowercase()}&ex=$a)", ws, ids)?.second)
    }
}
