package com.xvan.unireader.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 检查更新的纯函数：附件名取版本 / 版本比较 / 挑中英说明 / 24 小时节流。 */
class UpdateCheckTest {

    @Test
    fun versionFromAssetName() {
        assertEquals("0.3.28", UpdateCheck.versionFromAssets(listOf("UniReader-android-0.3.28.apk")))
        // 别的附件夹在中间也认得出
        assertEquals(
            "1.0.0",
            UpdateCheck.versionFromAssets(listOf("checksums.txt", "UniReader-android-1.0.0.apk", "x.zip")),
        )
        assertEquals("0.4", UpdateCheck.versionFromAssets(listOf("UniReader-android-0.4.apk")))
        // 对不上格式的一律不认
        assertNull(UpdateCheck.versionFromAssets(emptyList()))
        assertNull(UpdateCheck.versionFromAssets(listOf("UniReader-android.apk")))
        assertNull(UpdateCheck.versionFromAssets(listOf("UniReader-android-0.3.28-debug.apk")))
        assertNull(UpdateCheck.versionFromAssets(listOf("UniReader-0.3.41.dmg", "app-release.apk")))
        assertNull(UpdateCheck.versionFromAssets(listOf("UniReader-android-0.3.28.apk.sha256")))
    }

    @Test
    fun compareVersions() {
        assertTrue(UpdateCheck.isNewer("0.3.28", "0.3.27"))
        assertTrue(UpdateCheck.isNewer("0.3.10", "0.3.9")) // 逐段数字比较，不是字符串比较
        assertTrue(UpdateCheck.isNewer("0.4.0", "0.3.99"))
        assertTrue(UpdateCheck.isNewer("1.0", "0.9.9"))
        assertTrue(UpdateCheck.isNewer("0.3.27.1", "0.3.27"))
        assertFalse(UpdateCheck.isNewer("0.3.27", "0.3.27"))
        assertFalse(UpdateCheck.isNewer("0.3.26", "0.3.27"))
        assertFalse(UpdateCheck.isNewer("0.3", "0.3.0")) // 缺的段当 0
        assertEquals(0, UpdateCheck.compareVersions("0.3", "0.3.0"))
        assertEquals(0, UpdateCheck.compareVersions("v0.3.27", "0.3.27"))
        assertTrue(UpdateCheck.compareVersions("0.3.27", "0.3.28") < 0)
        // 非数字段不崩
        assertTrue(UpdateCheck.isNewer("0.3.28-beta", "0.3.27"))
        assertFalse(UpdateCheck.isNewer("abc", "0.0.1"))
    }

    @Test
    fun pickNotesByMarkers() {
        val body = """
            > 公共头
            > common header

            <!-- lang:zh -->
            ## 中文

            - 新功能一

            <!-- lang:en -->
            ## English

            - Feature one
        """.trimIndent()
        assertEquals("- 新功能一", UpdateCheck.pickNotes(body, chinese = true))
        assertEquals("- Feature one", UpdateCheck.pickNotes(body, chinese = false))
    }

    @Test
    fun pickNotesByHeadings() {
        val body = "## 中文\r\n修复了翻页卡顿。\r\n\r\n## English\r\nFixed page turning lag.\r\n"
        assertEquals("修复了翻页卡顿。", UpdateCheck.pickNotes(body, chinese = true))
        assertEquals("Fixed page turning lag.", UpdateCheck.pickNotes(body, chinese = false))
        // 英文在前、标题不带 #
        val b2 = "English\n- A\n- B\n\n中文\n- 甲\n- 乙"
        assertEquals("- 甲\n- 乙", UpdateCheck.pickNotes(b2, chinese = true))
        assertEquals("- A\n- B", UpdateCheck.pickNotes(b2, chinese = false))
    }

    @Test
    fun pickNotesByParagraphs() {
        val body = "平板上可以检查更新了。\n点版本号旁边的按钮。\n\nThe tablet can now check for updates.\nTap the button next to the version."
        assertEquals("平板上可以检查更新了。\n点版本号旁边的按钮。", UpdateCheck.pickNotes(body, chinese = true))
        assertEquals(
            "The tablet can now check for updates.\nTap the button next to the version.",
            UpdateCheck.pickNotes(body, chinese = false),
        )
    }

    @Test
    fun pickNotesFallsBackToWhole() {
        assertEquals("Only English here.", UpdateCheck.pickNotes("  Only English here.\n", chinese = true))
        assertEquals("只有中文。\n\n第二段。", UpdateCheck.pickNotes("只有中文。\n\n第二段。", chinese = false))
        assertEquals("", UpdateCheck.pickNotes("   ", chinese = true))
        // 只有一种语言的标题行：不按标题分
        assertEquals("## 中文\n内容", UpdateCheck.pickNotes("## 中文\n内容", chinese = false))
    }

    @Test
    fun autoCheckThrottle() {
        val day = UpdateCheck.AUTO_INTERVAL_MS
        assertTrue(UpdateCheck.autoCheckDue(0L, 1_000L)) // 从没查过
        assertFalse(UpdateCheck.autoCheckDue(10_000L, 10_000L + day - 1))
        assertTrue(UpdateCheck.autoCheckDue(10_000L, 10_000L + day))
        assertTrue(UpdateCheck.autoCheckDue(10_000L + day, 10_000L)) // 时钟往回调过
    }
}
