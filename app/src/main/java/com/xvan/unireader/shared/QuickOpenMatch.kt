package com.xvan.unireader.shared

import java.text.Normalizer
import java.util.Locale

/**
 * 快速打开的匹配与分组——Mac `Packages/UniReaderKit/Sources/UniCore/Search/QuickOpenMatch.swift` 的 Kotlin 版
 * （`../docs/QUICK-OPEN-PLAN.md §8`、`§10`）。🔴 **同款算法两份实现**：改规则两边一起改，Mac 重写
 * `../spike/quick-open-vectors.txt`（`QuickOpenVectorsTests`），这边 `QuickOpenMatchTest` 逐行比对。
 *
 * 一段输入怎么算中（同 Mac）：
 * - 比较前规整：不分大小写 / 变音符号 / 全半角，去掉标点、符号和空白；数字中间的「.」留着；两个数字之间被去掉的一段留一个空格。
 * - 输入按空白拆段，**每段都要中**；一段先整段找，不中再在「字 ↔ 数字」交界拆块、每块都要中（「基础2.7」→「基础」「2.7」）。
 * - 数字块认数字边界（「2.7」不中「12.7」「2.71」「1.2.7」）；「一」「十」这类汉字数字也算数字（同 Swift 的 `isNumber`，表在 [HAN_NUMERIC]）。
 * - 名字含汉字时认拼音全拼 / 首字母；名字里按顺序出现各字 = 模糊命中（含数字的段不做）。
 * - 分档：名字开头 100 > 含 80~60 > 拼音 70~55 > 别的写法 45 > 长内容 40 > 所在位置 30（只缩小范围）> 模糊 30 起。
 *
 * 只依赖 JDK（JVM 单测直接跑）；拼音的每个字怎么读由调用方给（App 里是 [Pinyin]，走系统 ICU）。
 */
object QuickOpenMatch {

    // —— 类别 / 范围 / 分组（`id` = Mac 枚举的名字，向量里就写它）——

    enum class Kind(val id: String) {
        PDF("pdf"), MARKDOWN("markdown"), BOARD("board"), WEB("web"),
        EXERCISE_GROUP("exerciseGroup"), EXERCISE("exercise"), TOC("toc"), CONTENT("content"),
    }

    /** 搜索范围（Mac 输入框右边四枚按钮）。没选 = 全部。 */
    enum class Mode(val id: String, val kinds: Set<Kind>) {
        FILES("files", setOf(Kind.PDF, Kind.MARKDOWN, Kind.BOARD, Kind.WEB)),
        CONTENT("content", emptySet()),
        TOC("toc", setOf(Kind.TOC)),
        EXERCISES("exercises", setOf(Kind.EXERCISE_GROUP, Kind.EXERCISE)),
    }

    /** 结果分组，按声明的先后显示。 */
    enum class Section(val id: String) {
        TOP("top"), RECENT("recent"), PDF("pdf"), MARKDOWN("markdown"), BOARD("board"), WEB("web"),
        EXERCISES("exercises"), TOC("toc"), CONTENT("content");

        companion object {
            fun of(k: Kind): Section = when (k) {
                Kind.PDF -> PDF
                Kind.MARKDOWN -> MARKDOWN
                Kind.BOARD -> BOARD
                Kind.WEB -> WEB
                Kind.EXERCISE_GROUP, Kind.EXERCISE -> EXERCISES
                Kind.TOC -> TOC
                Kind.CONTENT -> CONTENT
            }
        }
    }

    /** 一组结果：[items] 是条目下标（已截到该组要列的条数），[total] 是这一组一共中了几条。 */
    data class Group(val section: Section, val items: List<Int>, val total: Int)

    /**
     * 一条已经规整好的可搜内容。[name] 分最高（可前缀、可模糊、认拼音）；[context] 所在位置，只用来缩小范围；
     * [keys] 只认「含」的长内容；[aliases] 别的写法；[pinyin] 名字的（全拼, 首字母），没有汉字 = null（[pinyin] 函数算）。
     */
    class Fields(
        val kind: Kind,
        name: String,
        context: String = "",
        keys: List<String> = emptyList(),
        aliases: List<String> = emptyList(),
        val pinyin: Pair<String, String>? = null,
        val fuzzy: Boolean = true,
        val needsOwnHit: Boolean = false,
    ) {
        val name: String = normalize(name)
        val context: String = normalize(context)
        val keys: List<String> = keys.map(::normalize).filter { it.isNotEmpty() }
        val aliases: List<String> = aliases.map(::normalize).filter { it.isNotEmpty() }
    }

    // —— 输入 ——

    data class Piece(val whole: String, val parts: List<String>)

    data class Query(val pieces: List<Piece>, val kinds: Set<Kind>, val nameOnly: Boolean, val text: String) {
        val isEmpty: Boolean get() = pieces.isEmpty()
    }

    /** `kind:` 后面认的写法（规整后比）。 */
    private val kindWords: Map<String, Set<Kind>> = HashMap<String, Set<Kind>>().apply {
        put("pdf", setOf(Kind.PDF))
        for (w in listOf("md", "markdown", "note", "notes", "笔记", "markdown笔记")) put(w, setOf(Kind.MARKDOWN))
        for (w in listOf("board", "boards", "画板", "画板笔记")) put(w, setOf(Kind.BOARD))
        for (w in listOf("web", "webpage", "html", "网页")) put(w, setOf(Kind.WEB))
        for (w in listOf("exercise", "exercises", "题", "习题", "题目")) put(w, setOf(Kind.EXERCISE_GROUP, Kind.EXERCISE))
        for (w in listOf("toc", "contents", "目录")) put(w, setOf(Kind.TOC))
        for (w in listOf("text", "content", "正文", "内容")) put(w, setOf(Kind.CONTENT))
    }
    private val kindKeys = setOf("kind", "type", "种类", "类型", "格式")
    private val nameKeys = setOf("name", "名称", "名字", "文件名")

    fun parse(raw: String): Query {
        val kinds = LinkedHashSet<Kind>()
        var nameOnly = false
        val words = ArrayList<String>()
        for (w in words(raw)) {
            val colon = w.indexOfFirst { it == ':' || it == '：' }
            if (colon >= 0) {
                val key = fold(w.substring(0, colon))
                val value = w.substring(colon + 1)
                if (key in kindKeys) {
                    // 还没打完（「kind:」「kind:p」）就先当没写，不筛
                    kindWords[normalize(value)]?.let { kinds.addAll(it) }
                    continue
                }
                if (key in nameKeys) {
                    nameOnly = true
                    if (value.isNotEmpty()) words.add(value)
                    continue
                }
            }
            words.add(w)
        }
        val text = words.joinToString(" ")
        return Query(pieces(text), kinds, nameOnly, text)
    }

    fun pieces(text: String): List<Piece> = words(text).mapNotNull { s ->
        val w = normalize(s)
        if (w.isEmpty()) null else Piece(w, split(w))
    }

    /** 按空白拆（同 Swift `Character.isWhitespace`：含全角空格、不断行空格）。 */
    private fun words(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        s.codePoints().forEach { cp ->
            if (isSpace(cp)) {
                if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            } else {
                cur.appendCodePoint(cp)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun isSpace(cp: Int) = Character.isWhitespace(cp) || Character.isSpaceChar(cp)

    /** 这次列哪几类条目：null = 不限。 */
    fun itemKinds(q: Query, mode: Mode?): Set<Kind>? {
        if (mode == Mode.CONTENT) return emptySet()
        val filter = q.kinds - Kind.CONTENT
        if (q.kinds.isNotEmpty() && filter.isEmpty()) return emptySet()   // 只写了 kind:正文
        val m = mode?.kinds
        val f = filter.ifEmpty { null }
        return when {
            m != null && f != null -> m intersect f
            m != null -> m
            f != null -> f
            else -> null
        }
    }

    /** 这次要不要搜正文、搜哪几类（`pdf` / `annotation` / `markdown`）；null = 不搜。规则同 Mac。 */
    fun contentKinds(q: Query, mode: Mode?): Set<String>? {
        if (q.nameOnly || q.isEmpty) return null
        fun map(ks: Set<Kind>): Set<String> {
            val out = LinkedHashSet<String>()
            if (Kind.PDF in ks) { out.add("pdf"); out.add("annotation") }
            if (Kind.MARKDOWN in ks) out.add("markdown")
            return out
        }
        val all = setOf("pdf", "annotation", "markdown")
        val formats = q.kinds intersect setOf(Kind.PDF, Kind.MARKDOWN)
        return when (mode) {
            Mode.CONTENT -> if (formats.isEmpty()) all else map(formats)
            null -> when {
                q.kinds.isEmpty() || Kind.CONTENT in q.kinds -> if (formats.isEmpty()) all else map(formats)
                formats.isEmpty() -> null
                else -> map(formats)
            }
            else -> null
        }
    }

    // —— 打分 ——

    private class Hit(val score: Int, val own: Boolean)

    /** 整条的分：每段的分相加；有一段不中 = null；要求自己的字中却只中了 [Fields.context] = null。 */
    fun score(f: Fields, q: Query): Int? {
        var total = 0
        var own = false
        for (p in q.pieces) {
            val h = pieceHit(f, p, q.nameOnly) ?: return null
            total += h.score
            own = own || h.own
        }
        if (f.needsOwnHit && !own) return null
        return total
    }

    private fun pieceHit(f: Fields, p: Piece, nameOnly: Boolean): Hit? {
        tokenHit(f, p.whole, nameOnly, part = false)?.let { return it }
        if (p.parts.size > 1) {
            var sum = 0
            var own = false
            var ok = true
            for (t in p.parts) {
                val h = tokenHit(f, t, nameOnly, part = true)
                if (h == null) { ok = false; break }
                sum += h.score
                own = own || h.own
            }
            if (ok) return Hit(sum / p.parts.size - 5, own)
        }
        // 模糊：名字里按顺序出现各字（含数字的段不做）
        if (!f.fuzzy || cps(p.whole).any(::isNumber)) return null
        return subsequenceGaps(p.whole, f.name)?.let { Hit(maxOf(4, 30 - it), true) }
    }

    private fun tokenHit(f: Fields, t: String, nameOnly: Boolean, part: Boolean): Hit? {
        find(t, f.name)?.let { pos -> return Hit(if (pos == 0) 100 else 80 - minOf(pos, 20), true) }
        val py = f.pinyin
        if (py != null && t.all { it in 'a'..'z' || it in 'A'..'Z' }) {
            val n = t.codePointCount(0, t.length)
            if (py.second.startsWith(t)) return Hit(70, true)
            if (py.first.startsWith(t)) return Hit(65, true)
            if (n >= 2 && py.second.contains(t)) return Hit(60, true)
            if (n >= 2 && py.first.contains(t)) return Hit(55, true)
        }
        if (nameOnly) return null
        for (a in f.aliases) if (find(t, a) != null) return Hit(45, true)
        if (!(part && cps(t).any(::isNumber))) {
            for (k in f.keys) if (find(t, k) != null) return Hit(40, true)
        }
        if (find(t, f.context) != null) return Hit(30, false)
        return null
    }

    // —— 分组 ——

    /**
     * 有输入时的分组结果（正文命中不在这里）。每组按分排、同分保持原顺序；[limit] = 这一组列几条。
     * [topHit]：全部结果里分最高、且是名字级命中（≥ 60）的那一条单独放最前（同分按组序），它那一组里不再重复；一共不到两条时不单列。
     */
    fun groups(fields: List<Fields>, q: Query, mode: Mode?, topHit: Boolean, limit: (Section) -> Int): List<Group> {
        if (q.isEmpty) return emptyList()
        val kinds = itemKinds(q, mode)
        if (kinds != null && kinds.isEmpty()) return emptyList()
        val bySection = HashMap<Section, MutableList<IntArray>>()   // [score, index]
        var count = 0
        for (i in fields.indices) {
            val f = fields[i]
            if (f.kind == Kind.CONTENT || (kinds != null && f.kind !in kinds)) continue
            val s = score(f, q) ?: continue
            bySection.getOrPut(Section.of(f.kind)) { ArrayList() }.add(intArrayOf(s, i))
            count++
        }
        for (list in bySection.values) list.sortWith(compareByDescending<IntArray> { it[0] }.thenBy { it[1] })
        val out = ArrayList<Group>()
        if (topHit && count >= 2) {
            val best = bySection.entries.mapNotNull { (sec, list) -> list.firstOrNull()?.let { sec to it } }
                .sortedWith(compareByDescending<Pair<Section, IntArray>> { it.second[0] }.thenBy { it.first.ordinal })
                .firstOrNull()
            if (best != null && best.second[0] >= 60) {
                out.add(Group(Section.TOP, listOf(best.second[1]), 1))
                bySection.getValue(best.first).removeAt(0)
            }
        }
        for (sec in Section.entries) {
            val list = bySection[sec]
            if (list.isNullOrEmpty()) continue
            out.add(Group(sec, list.take(limit(sec)).map { it[1] }, list.size))
        }
        return out
    }

    // —— 字符串工具（一律按码点算，同 Swift 按字算）——

    private fun cps(s: String): IntArray = s.codePoints().toArray()

    private fun str(cs: IntArray, from: Int, to: Int): String = String(cs, from, to - from)

    /** 同 Swift `Character.isNumber`：Unicode 数字类（Nd / Nl / No），外加 Unihan 里带数值的汉字。 */
    fun isNumber(cp: Int): Boolean {
        val t = Character.getType(cp)
        return t == Character.DECIMAL_DIGIT_NUMBER.toInt() || t == Character.LETTER_NUMBER.toInt() ||
            t == Character.OTHER_NUMBER.toInt() || cp in HAN_NUMERIC
    }

    private fun isLetter(cp: Int): Boolean = Character.isAlphabetic(cp)

    /**
     * Swift 认作数字的 Lo 类字（Unihan 的 kPrimaryNumeric / kAccountingNumeric / kOtherNumeric：一 二 十 百 千 万 亿 两 廿 壹 贰…），
     * 2026-12-14 在 Mac 上逐个码点跑 `Character.isNumber` 列出来的（共 99 个；别的类两边判定完全一致）。
     */
    private val HAN_NUMERIC: Set<Int> = (
        "3405,3483,382a,3b4d,4e00,4e03,4e07,4e09,4e24,4e5d,4e8c,4e94,4e96,4eac,4ebf,4ec0,4edf,4ee8,4f0d,4f70,4fe9,5006,5104,5146," +
            "5169,516b,516d,5341,5343,5344,5345,534c,53c1,53c2,53c3,53c4,56db,58f1,58f9,5e7a,5efe,5eff,5f0c,5f0d,5f0e,5f10,62d0," +
            "62fe,634c,67d2,6d1e,6f06,7396,767e,7695,79ed,8086,842c,8cae,8cb3,8d30,920e,94a9,9621,9646,964c,9678,96f6,f96b,f973," +
            "f978,f9b2,f9d1,f9d3,f9fd,12038,12039,12079,12226,1222b,1230b,1230d,12399,20001,20064,200e2,20121,2092a,20983,2098c," +
            "2099c,20aea,20afd,20b19,22390,22998,23b1b,2626d,2f890"
        ).split(',').map { it.toInt(16) }.toHashSet()

    /** 不分大小写 / 变音符号 / 全半角（同 Swift `folding([.caseInsensitive, .diacriticInsensitive, .widthInsensitive])`）。 */
    fun fold(s: String): String {
        val wide = StringBuilder(s.length)
        s.codePoints().forEach { cp ->
            if (cp in 0xFF00..0xFFEF || cp == 0x3000) wide.append(Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKC))
            else wide.appendCodePoint(cp)
        }
        val bare = StringBuilder(wide.length)
        Normalizer.normalize(wide, Normalizer.Form.NFD).codePoints().forEach { cp ->
            if (Character.getType(cp) != Character.NON_SPACING_MARK.toInt()) bare.appendCodePoint(cp)
        }
        return Normalizer.normalize(bare, Normalizer.Form.NFC).uppercase(Locale.ROOT).lowercase(Locale.ROOT)
    }

    /** 规整：[fold] 后去掉标点、符号和空白；数字中间的「.」留着；被去掉的一段两边都是数字时留一个空格。 */
    fun normalize(s: String): String {
        val cs = cps(fold(s))
        val out = StringBuilder(cs.size)
        var dropped = false
        var last = -1
        for (i in cs.indices) {
            val c = cs[i]
            val keep = isLetter(c) || isNumber(c) ||
                (c == '.'.code && i > 0 && i + 1 < cs.size && isNumber(cs[i - 1]) && isNumber(cs[i + 1]))
            if (keep) {
                if (dropped && isNumber(c) && last >= 0 && isNumber(last)) out.append(' ')
                out.appendCodePoint(c)
                last = c
                dropped = false
            } else {
                dropped = true
            }
        }
        return out.toString()
    }

    /** [t] 在 [s] 里第一次（满足数字边界的）出现的位置（按码点算）；没有 = null。 */
    fun find(t: String, s: String): Int? {
        val tc = cps(t)
        if (tc.isEmpty()) return null
        val sc = cps(s)
        val headDigit = isNumber(tc[0])
        val tailDigit = isNumber(tc[tc.size - 1])
        val dot = '.'.code
        var i = 0
        while (i + tc.size <= sc.size) {
            var match = true
            for (k in tc.indices) if (sc[i + k] != tc[k]) { match = false; break }
            if (match) {
                var ok = true
                if (headDigit && i > 0) {
                    val prev = sc[i - 1]
                    if (isNumber(prev)) ok = false
                    else if (prev == dot && i - 1 > 0 && isNumber(sc[i - 2])) ok = false
                }
                val end = i + tc.size
                if (ok && tailDigit && end < sc.size) {
                    val next = sc[end]
                    if (isNumber(next)) ok = false
                    else if (next == dot && end + 1 < sc.size && isNumber(sc[end + 1])) ok = false
                }
                if (ok) return i
            }
            i++
        }
        return null
    }

    /** 在「数字 ↔ 别的字」交界处拆开（数字里的「.」算数字：「2.7」是一块）。 */
    fun split(s: String): List<String> {
        val cs = cps(s)
        fun isNum(i: Int): Boolean =
            isNumber(cs[i]) || (cs[i] == '.'.code && i > 0 && i + 1 < cs.size && isNumber(cs[i - 1]) && isNumber(cs[i + 1]))
        val out = ArrayList<String>()
        var start = 0
        var cur: Boolean? = null
        for (i in cs.indices) {
            val n = isNum(i)
            if (cur != null && cur != n) { out.add(str(cs, start, i)); start = i }
            cur = n
        }
        if (start < cs.size) out.add(str(cs, start, cs.size))
        return out.filter { it.isNotBlank() }
    }

    /** [q] 的字是不是按顺序都出现在 [s] 里；是就返回中间跳过了几个字（越少越像）。 */
    private fun subsequenceGaps(q: String, s: String): Int? {
        val sc = cps(s)
        var j = 0
        var gaps = 0
        var started = false
        for (ch in cps(q)) {
            var found = false
            while (j < sc.size) {
                val c = sc[j++]
                if (c == ch) { found = true; started = true; break }
                if (started) gaps++
            }
            if (!found) return null
        }
        return gaps
    }

    // —— 拼音 ——

    private fun isHan(cp: Int) = cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2A6DF

    /**
     * 名字的拼音（全拼, 首字母）：汉字换成 [syllable] 给的不带声调的全拼，字母数字照抄（已 [fold]），标点空白去掉。没有汉字 = null。
     * [syllable] 收一个汉字、回它最常见读音的小写字母（App 里是 [Pinyin.syllable]）。
     */
    fun pinyin(name: String, syllable: (Int) -> String): Pair<String, String>? {
        val cs = cps(name)
        if (cs.none(::isHan)) return null
        val full = StringBuilder()
        val initials = StringBuilder()
        for (c in cs) {
            if (isHan(c)) {
                val py = syllable(c)
                full.append(py)
                if (py.isNotEmpty()) initials.append(py[0])
            } else if (isLetter(c) || isNumber(c)) {
                val f = fold(String(Character.toChars(c)))
                full.append(f)
                initials.append(f)
            }
        }
        return full.toString() to initials.toString()
    }

    // —— 习题别名 ——

    private val ordinalCN = Regex("^第\\s*([0-9一二三四五六七八九十百零〇两]+)\\s*[章节篇部讲单元回课]")
    private val ordinalNum = Regex("^(?:chapter|chap\\.?|ch\\.?|§|lesson|unit)?\\s*([0-9]+(?:\\.[0-9]+)*)(?![0-9])")

    /** 章节名开头的序号：「第2章 极限」「第二章」→ "2"，「2.3 导数」→ "2.3"，「Chapter 4」→ "4"；没有 = null。 */
    fun ordinal(chapter: String): String? {
        val s = fold(chapter).trim { it == ' ' || it == '\t' }
        ordinalCN.find(s)?.let { m ->
            val raw = m.groupValues[1]
            raw.toIntOrNull()?.let { return it.toString() }
            return chineseNumber(raw)?.toString()
        }
        return ordinalNum.find(s)?.groupValues?.get(1)
    }

    /** 「十二」→ 12、「二十」→ 20、「一百零五」→ 105。 */
    fun chineseNumber(s: String): Int? {
        val digit = mapOf(
            '零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        var total = 0
        var cur = 0
        for (ch in s) {
            val d = digit[ch]
            when {
                d != null -> cur = d
                ch == '十' -> { total += (if (cur == 0) 1 else cur) * 10; cur = 0 }
                ch == '百' -> { total += (if (cur == 0) 1 else cur) * 100; cur = 0 }
                else -> return null
            }
        }
        total += cur
        return if (total > 0) total else null
    }

    /** 一道题额外能被搜到的写法：题号是纯数字时，接在最深一级带序号的章节后面（第2章的第 7 题 →「2.7」）。 */
    fun exerciseAliases(number: String, chapter: List<String>): List<String> {
        val n = number.trim { it == ' ' || it == '\t' }
        if (n.isEmpty() || !cps(n).all(::isNumber)) return emptyList()
        val ord = chapter.asReversed().firstNotNullOfOrNull(::ordinal) ?: return emptyList()
        return listOf("$ord.$n")
    }
}
