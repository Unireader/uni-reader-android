package com.xvan.unireader.local.exercise

import java.net.URI
import java.net.URLDecoder

/**
 * 「数据升级」的一项：笔记里的习题长链接改成短写法（逐条照抄 Mac `UniCore/Markdown/ExerciseLinkUpgrade.swift`，2026-12-12 用户定；
 * 单测 `ExLinkUpgradeTest` 与 Mac `ExerciseLinkUpgradeTests` 用同一组例子，改一边要同步另一边）。
 *
 * `unireader://open?ws=<长路径>&wsid=…&ex=<36 位 id>` → `unireader://open?wsid=<本工作区 UUID>&ex=<前 8 位>`（`redo` 照留）。
 * 🔴 只换这一条地址，正文别的字一个不动（红线 ⑨ 的例外，只在用户从菜单点了才做）。不改的：
 * frontmatter / 代码块 / 行内代码里的；带别的定位参数的（doc / md / note / page / frac / hash）；指明了别的工作区的；
 * 本工作区里认不出这道题的；已经是短写法的。
 */
object ExLinkUpgrade {
    private val URL = Regex("""unireader://[^\s<>()\[\]"'`]+""")   // 同 Mac `KnowledgeLinks.urlRegex`

    /** 每道题在链接里写几位：前 8 位；撞了加长到 12 位，再撞写全长。键是大写的完整 id。 */
    fun shortIds(ids: List<String>): Map<String, String> {
        val all = ids.map { it.uppercase() }
        val out = HashMap<String, String>()
        for (len in listOf(8, 12, 36)) {
            val count = all.groupingBy { it.take(len) }.eachCount()
            for (id in all) if (id !in out && (count[id.take(len)] == 1 || len == 36)) out[id] = id.take(len)
        }
        return out
    }

    /** 改写一段正文；没有要改的 → null。返回（新正文, 改了几处）。 */
    fun rewrite(text: String, workspaceId: String, shortIds: Map<String, String>): Pair<String, Int>? {
        if (!text.contains("unireader://") || workspaceId.isEmpty()) return null
        val guarded = protectedRanges(text)
        val sb = StringBuilder(text)
        var count = 0
        for (m in URL.findAll(text).toList().asReversed()) {
            if (guarded.any { it.first < m.range.last + 1 && m.range.first < it.last + 1 }) continue
            val new = upgraded(m.value, workspaceId, shortIds) ?: continue
            sb.replace(m.range.first, m.range.last + 1, new)
            count++
        }
        return if (count > 0) sb.toString() to count else null
    }

    internal fun upgraded(raw: String, workspaceId: String, shortIds: Map<String, String>): String? {
        val q = runCatching { query(raw) }.getOrNull() ?: return null
        if (listOf("md", "doc", "note", "page", "frac", "hash").any { !q[it].isNullOrEmpty() }) return null
        val ex = q["ex"]?.takeIf { it.isNotEmpty() } ?: return null
        q["wsid"]?.takeIf { it.isNotEmpty() }?.let { if (!it.equals(workspaceId, ignoreCase = true)) return null }
        val full = fullId(ex, shortIds) ?: return null
        val short = shortIds[full] ?: return null
        val redo = when (q["redo"]?.lowercase()) { "1", "true", "yes" -> "&redo=1"; "0", "false", "no" -> "&redo=0"; else -> "" }
        val new = "unireader://open?wsid=${encode(workspaceId)}&ex=${encode(short)}$redo"
        return if (new == raw) null else new
    }

    internal fun fullId(written: String, shortIds: Map<String, String>): String? {
        val key = written.uppercase()
        if (key in shortIds) return key
        if (key.length < 8) return null
        return shortIds.keys.filter { it.startsWith(key) }.singleOrNull()
    }

    /** `unireader://open?…` 的参数（名字小写，值已解码、去首尾空白）；不是这种地址 → 抛错 / null。 */
    private fun query(raw: String): Map<String, String>? {
        val u = URI(raw)
        if (!u.scheme.equals("unireader", ignoreCase = true) || !u.host.equals("open", ignoreCase = true)) return null
        return (u.rawQuery ?: return emptyMap()).split('&').mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else kv.substring(0, i).lowercase() to URLDecoder.decode(kv.substring(i + 1), "UTF-8").trim()
        }.toMap()
    }

    /** 同 Mac `DeepLink.encode`：只留 RFC 3986 的 unreserved 字符，其余百分号编码（大写十六进制）。 */
    private fun encode(s: String): String = buildString {
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code) append(c.toChar())
            else append('%').append("%02X".format(c))
        }
    }

    // ---------- 保护区（同 Mac `MarkdownLink.protectedRanges`：frontmatter + 围栏代码块 + 行内代码）----------

    internal fun protectedRanges(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        val lines = lines(text)
        var start = 0
        frontmatterEnd(lines)?.let { end -> out += 0 until lines[end].end; start = end + 1 }
        var open: Triple<Int, Char, Int>? = null   // 开栏那一行、栏字符、长度
        for (i in start until lines.size) {
            val f = fenceInfo(lines[i].text)
            val o = open
            if (o != null) {
                if (f != null && f.first == o.second && f.second >= o.third && f.third.isEmpty()) {
                    out += lines[o.first].start until lines[i].end
                    open = null
                }
            } else if (f != null) {
                open = Triple(i, f.first, f.second)
            }
        }
        open?.let { out += lines[it.first].start until text.length }
        for (r in inlineCode(text)) if (out.none { it.first <= r.last && r.first <= it.last }) out += r
        return out.sortedBy { it.first }
    }

    private class Line(val text: String, val start: Int, val end: Int)   // end = 含换行的末尾（开区间）

    private fun lines(text: String): List<Line> {
        val out = ArrayList<Line>()
        var s = 0
        for (i in text.indices) if (text[i] == '\n') { out += Line(text.substring(s, i).removeSuffix("\r"), s, i + 1); s = i + 1 }
        out += Line(text.substring(s).removeSuffix("\r"), s, text.length)
        return out
    }

    private fun frontmatterEnd(ls: List<Line>): Int? {
        if (ls.size < 2 || ls[0].text != "---") return null
        for (i in 1 until ls.size) { val t = ls[i].text.trim(); if (t == "---" || t == "...") return i }
        return null
    }

    /** 这一行是不是围栏：（栏字符, 长度, 信息串）。 */
    private fun fenceInfo(line: String): Triple<Char, Int, String>? {
        var s = line
        var indent = 0
        while (s.startsWith(" ") && indent < 3) { s = s.substring(1); indent++ }
        val c = s.firstOrNull() ?: return null
        if (c != '`' && c != '~') return null
        val len = s.takeWhile { it == c }.length
        if (len < 3) return null
        val info = s.substring(len).trim()
        if (c == '`' && info.contains('`')) return null
        return Triple(c, len, info)
    }

    private fun inlineCode(t: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        val n = t.length
        while (i < n) {
            if (t[i] != '`') { i++; continue }
            var j = i
            while (j < n && t[j] == '`') j++
            val openLen = j - i
            var k = j
            var closed = false
            while (k < n) {
                if (t[k] == '\n' && k + 1 < n && t[k + 1] == '\n') break
                if (t[k] == '`') {
                    var m = k
                    while (m < n && t[m] == '`') m++
                    if (m - k == openLen) { out += i until m; i = m; closed = true; break }
                    k = m
                    continue
                }
                k++
            }
            if (!closed) i = j
        }
        return out
    }
}
