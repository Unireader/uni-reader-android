package com.xvan.unireader.update

/**
 * 检查更新的纯函数部分（JVM 单测 `UpdateCheckTest`；联网 / 偏好 / 弹窗在 [UpdateChecker]）。
 *
 * 正式包发在 GitHub `Unireader/uni-reader-android` 的 Release（`android/AGENTS.md`「正式包传 GitHub」）：
 * tag 是发包日期 `YYYY-MM-DD-N`、**不是版本号**，所以版本号只能从附件名 `UniReader-android-<versionName>.apk` 里取。
 * 🔴 这个附件名格式就是检查更新的契约：改了它，已装的旧版本就再也认不出新版本。
 */
object UpdateCheck {

    private val ASSET = Regex("""^UniReader-android-(\d+(?:\.\d+)*)\.apk$""")

    /** 附件名里取版本号；一个对得上的都没有 → null（这次就当没查到，不打扰用户） */
    fun versionFromAssets(names: List<String>): String? =
        names.firstNotNullOfOrNull { ASSET.matchEntire(it.trim())?.groupValues?.get(1) }

    /**
     * 按「点分数字」逐段比较，缺的段当 0（`0.3` = `0.3.0`）。
     * 段里出现非数字（如 `1.0-beta`）就只取开头的数字部分，取不到当 0——本工程的 versionName 只有纯数字段。
     */
    fun compareVersions(a: String, b: String): Int {
        val x = segments(a)
        val y = segments(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = x.getOrElse(i) { 0L }.compareTo(y.getOrElse(i) { 0L })
            if (c != 0) return c
        }
        return 0
    }

    /** [latest] 比 [current] 高才算有新版本 */
    fun isNewer(latest: String, current: String): Boolean = compareVersions(latest, current) > 0

    private fun segments(v: String): List<Long> =
        v.trim().removePrefix("v").split('.').map { s ->
            s.takeWhile { it.isDigit() }.take(18).toLongOrNull() ?: 0L
        }

    /**
     * 从 release 说明里挑出中文或英文那一段（说明中英各一段，同 Mac 的 `release-notes/`）。依次试三种写法：
     *  1. `<!-- lang:zh -->` / `<!-- lang:en -->` 标记（Mac 的 release-notes 就是这样写的），标记前的公共部分不要；
     *  2. 「中文」/「English」这样的标题行（`#` 开头或单独一行），标题行本身不要；
     *  3. 按空行分段，含汉字的段算中文、其余算英文，两种都有才分。
     * 都分不出来就原样（去掉首尾空白）整段返回。
     */
    fun pickNotes(body: String, chinese: Boolean): String {
        val text = body.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return ""
        byMarkers(text, chinese)?.let { return it }
        byHeadings(text, chinese)?.let { return it }
        byParagraphs(text, chinese)?.let { return it }
        return text
    }

    private val MARKER = Regex("""<!--\s*lang:\s*(zh|en)\s*-->""", RegexOption.IGNORE_CASE)

    private fun byMarkers(text: String, chinese: Boolean): String? {
        val ms = MARKER.findAll(text).toList()
        if (ms.isEmpty()) return null
        val want = if (chinese) "zh" else "en"
        val parts = ms.mapIndexedNotNull { i, m ->
            if (!m.groupValues[1].equals(want, ignoreCase = true)) return@mapIndexedNotNull null
            val end = if (i + 1 < ms.size) ms[i + 1].range.first else text.length
            text.substring(m.range.last + 1, end)
        }
        val s = parts.joinToString("\n\n") { dropHeading(it.trim()) }.trim()
        return s.ifEmpty { null }
    }

    private val ZH_HEAD = Regex("""^#{0,6}\s*(中文|简体中文|中文说明)\s*[:：]?\s*$""")
    private val EN_HEAD = Regex("""^#{0,6}\s*(English|英文)\s*:?\s*$""", RegexOption.IGNORE_CASE)

    /** 段首若是语言标题行（「## 中文」之类）就去掉它 */
    private fun dropHeading(s: String): String {
        val first = s.lineSequence().firstOrNull()?.trim() ?: return s
        return if (ZH_HEAD.matches(first) || EN_HEAD.matches(first)) s.substringAfter('\n', "").trim() else s
    }

    private fun byHeadings(text: String, chinese: Boolean): String? {
        val lines = text.lines()
        // 每个标题行的位置与语言（true = 中文）
        val heads = lines.mapIndexedNotNull { i, l ->
            val t = l.trim()
            when {
                ZH_HEAD.matches(t) -> i to true
                EN_HEAD.matches(t) -> i to false
                else -> null
            }
        }
        if (heads.none { it.second } || heads.none { !it.second }) return null
        val s = heads.mapIndexedNotNull { k, (i, zh) ->
            if (zh != chinese) return@mapIndexedNotNull null
            val end = if (k + 1 < heads.size) heads[k + 1].first else lines.size
            lines.subList(i + 1, end).joinToString("\n").trim()
        }.filter { it.isNotEmpty() }.joinToString("\n\n")
        return s.ifEmpty { null }
    }

    private fun byParagraphs(text: String, chinese: Boolean): String? {
        val paras = text.split(Regex("""\n\s*\n""")).map { it.trim() }.filter { it.isNotEmpty() }
        val (zh, en) = paras.partition { p -> p.any { isHan(it) } }
        if (zh.isEmpty() || en.isEmpty()) return null
        return (if (chinese) zh else en).joinToString("\n\n")
    }

    private fun isHan(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** 每 24 小时最多自动查一次。本机时钟被往回调过（now < last）也算该查了 */
    const val AUTO_INTERVAL_MS = 24L * 60 * 60 * 1000

    fun autoCheckDue(lastCheckMs: Long, nowMs: Long): Boolean =
        lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= AUTO_INTERVAL_MS
}
