package com.xvan.unireader.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 快速打开匹配的跨端向量：主仓库 `spike/quick-open-vectors.txt`（Mac 模块测试 `QuickOpenVectorsTests` 生成，格式写在它的文件头）。
 * 规整 / 拆块 / 数字边界 / 序号别名 / 输入解析 / 范围 / 分组结果都要与 Mac 逐字相同。拼音那两列这里直接用 Mac 算的
 * （JVM 上没有 ICU 的汉字转写），安卓自己算得对不对由插桩测试 `QuickOpenPinyinTest` 管。
 */
class QuickOpenMatchTest {

    private fun vectors(): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null) {
            val f = File(d, "spike/quick-open-vectors.txt")
            if (f.exists()) return f
            d = d.parentFile
        }
        error("找不到 spike/quick-open-vectors.txt（从 ${System.getProperty("user.dir")} 往上）")
    }

    private fun unesc(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                out.append(
                    when (s[i + 1]) {
                        'n' -> '\n'
                        't' -> '\t'
                        else -> s[i + 1]
                    },
                )
                i += 2
            } else {
                out.append(c); i += 1
            }
        }
        return out.toString()
    }

    private fun list(s: String) = if (s.isEmpty()) emptyList() else s.split('|')
    private fun kindSet(s: Set<QuickOpenMatch.Kind>?) = s?.map { it.id }?.sorted()?.joinToString("|") ?: "nil"
    private fun b(v: Boolean) = if (v) "1" else "0"

    @Test
    fun vectors_matchMac() {
        val rows = vectors().readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { l -> l.split('\t').map(::unesc) }
        val ids = ArrayList<String>()
        val fields = ArrayList<QuickOpenMatch.Fields>()
        val modes = QuickOpenMatch.Mode.entries.associateBy { it.id }
        var checked = 0
        for (r in rows) {
            val where = r.joinToString(" ⇥ ")
            when (r[0]) {
                "item" -> {
                    ids += r[1]
                    val kind = QuickOpenMatch.Kind.entries.first { it.id == r[2] }
                    val py = if (r[7] == "1" && r[10].isNotEmpty()) r[10] to r[11] else null
                    fields += QuickOpenMatch.Fields(
                        kind, r[3], r[4], list(r[5]), list(r[6]), py, fuzzy = r[8] == "1", needsOwnHit = r[9] == "1",
                    )
                }
                "norm" -> assertEquals(where, r[2], QuickOpenMatch.normalize(r[1]))
                "split" -> assertEquals(where, r[2], QuickOpenMatch.split(QuickOpenMatch.normalize(r[1])).joinToString("|"))
                "find" -> assertEquals(where, r[3], QuickOpenMatch.find(r[1], r[2])?.toString() ?: "-")
                "ordinal" -> assertEquals(where, r[2], QuickOpenMatch.ordinal(r[1]) ?: "-")
                "alias" -> assertEquals(where, r[3], QuickOpenMatch.exerciseAliases(r[1], list(r[2])).joinToString("|"))
                "parse" -> {
                    val q = QuickOpenMatch.parse(r[1])
                    val pieces = q.pieces.joinToString("|") { it.whole + "/" + it.parts.joinToString(",") }
                    assertEquals(where, listOf(r[2], r[3], r[4], r[5]), listOf(kindSet(q.kinds), b(q.nameOnly), q.text, pieces))
                }
                "kinds" -> {
                    val q = QuickOpenMatch.parse(r[1])
                    val mode = modes[r[2]]
                    val content = QuickOpenMatch.contentKinds(q, mode)?.sorted()?.joinToString("|") ?: "nil"
                    assertEquals(where, listOf(r[3], r[4]), listOf(kindSet(QuickOpenMatch.itemKinds(q, mode)), content))
                }
                "q" -> {
                    val q = QuickOpenMatch.parse(r[1])
                    val limit = r[4].toInt()
                    val out = QuickOpenMatch.groups(fields, q, modes[r[2]], r[3] == "1") { limit }
                        .flatMap { g -> listOf("#${g.section.id}/${g.total}") + g.items.map { ids[it] } }
                    assertEquals(where, r[5], out.joinToString("|"))
                }
                else -> error("认不得的行：$where")
            }
            checked++
        }
        assertTrue("向量太少（$checked 行），文件读错了？", checked > 500)
    }

    @Test
    fun pinyinJoinsSyllablesAndKeepsLettersAndDigits() {
        val fake = mapOf('高'.code to "gao", '数'.code to "shu", '一'.code to "yi")
        val py = QuickOpenMatch.pinyin("27《高数》一 Ab") { fake[it] ?: "" }
        assertEquals("27gaoshuyiab" to "27gsyab", py)
        assertEquals(null, QuickOpenMatch.pinyin("Linear Algebra 2") { "x" })
    }
}
