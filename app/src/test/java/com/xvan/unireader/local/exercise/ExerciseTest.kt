package com.xvan.unireader.local.exercise

import com.xvan.unireader.shared.exercise.ExJudge
import com.xvan.unireader.shared.exercise.ExShown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 习题纯逻辑（模式1，`../docs/EXERCISE-PLAN.md §10.2`）：与 Mac `spike/exercise-test.swift` 的同名几段逐条对应——
 * 判题、做过的题显示哪一次、范围键与 includes、侧栏的数、章节树与分组、目录查章节；外加本端的一组题进度
 * （[LocalExerciseDeck]，照 Mac `ExerciseDeck`）。
 */
class ExerciseTest {

    private fun payload(
        answer: List<String> = listOf("B"), src: String? = "book",
        blanks: Int? = null, accept: List<List<String>>? = null,
    ) = ExPayload(
        stem = "题干", options = listOf(ExOption("A", "a"), ExOption("B", "b"), ExOption("C", "c")),
        answer = answer, answerSource = if (answer.isEmpty()) null else src, explanation = null, region = null, figure = false,
        blanks = blanks, accept = accept,
    )

    private fun fillPayload(
        answer: List<String>, blanks: Int? = null, accept: List<List<String>>? = null, src: String? = "book",
    ): ExPayload {
        val base = payload(answer, src, blanks, accept)
        return base.copy(options = emptyList())
    }

    private fun ex(
        id: String, doc: String? = "D1", page: Int? = 0, chapter: List<String> = emptyList(),
        wrong: Boolean = false, starred: Boolean = false, answer: List<String> = listOf("B"), kind: Int = 0,
    ) = Exercise(
        id, doc, page, 0, kind, "", "", payload(answer), starred, wrong, "kimi",
        "2026-10-10T09:00:00.000Z", "2026-10-10T09:00:00.000Z", chapter,
    )

    // ---------- payload / 判题 ----------

    @Test
    fun payloadParse() {
        val p = ExPayload.parse(
            """{"stem":"设 ${'$'}f(x)${'$'}","options":[{"key":"A","text":"x"},{"key":"B","text":""}],"answer":["A"],
              "answer_source":"agent","explanation":"e","region":[0.1,0.2,0.3,0.4],"figure":true}""".toByteArray(),
        )!!
        assertEquals("设 \$f(x)\$", p.stem)
        assertEquals(listOf(ExOption("A", "x"), ExOption("B", "")), p.options)
        assertEquals(listOf("A"), p.answer)
        assertEquals("agent", p.answerSource)
        assertEquals(listOf(0.1, 0.2, 0.3, 0.4), p.region)
        assertTrue(p.figure)
        // 缺的键按默认（同 Mac decodeIfPresent），坏 JSON → null
        val q = ExPayload.parse("""{"stem":"s"}""".toByteArray())!!
        assertTrue(q.options.isEmpty() && q.answer.isEmpty() && !q.figure && q.region == null)
        assertNull(ExPayload.parse("{bad".toByteArray()))
    }

    /** 跨页的题（`next_regions`，`../docs/EXERCISE-PLAN.md §26`）：解析规则与看原题的几段，同 `../spike/exercise-test.swift` 同名一段。 */
    @Test
    fun crossPageRegions() {
        fun parse(json: String) = ExPayload.parse(json.toByteArray())!!
        val p = parse("""{"stem":"s","region":[0.1,0.8,0.8,0.18],"next_regions":[[0.1,0.02,0.8,0.3]]}""")
        assertEquals(listOf(listOf(0.1, 0.02, 0.8, 0.3)), p.nextRegions)
        // 截到第一个不合格的框之前；类型不对 → 不跨页，整道题照样读得出；至多 3 页
        assertEquals(listOf(listOf(0.0, 0.0, 1.0, 1.0)),
            parse("""{"stem":"s","region":[0,0,1,1],"next_regions":[[0,0,1,1],[0,0,2,1],[0,0,1,1]]}""").nextRegions)
        assertNull(parse("""{"stem":"s","region":[0,0,1,1],"next_regions":"x"}""").nextRegions)
        assertNull(parse("""{"stem":"s","region":[0,0,1,1],"next_regions":[]}""").nextRegions)
        assertEquals(ExPayload.MAX_NEXT_PAGES,
            parse("""{"stem":"s","region":[0,0,1,1],"next_regions":[[0,0,1,1],[0,0,1,1],[0,0,1,1],[0,0,1,1]]}""").nextRegions?.size)

        val e = ex("X", page = 4).copy(payload = payload().copy(region = p.region, nextRegions = p.nextRegions))
        val sl = e.originalSlices(20)
        assertEquals(listOf(4 to listOf(0.1, 0.8, 0.8, 0.18), 5 to listOf(0.1, 0.02, 0.8, 0.3)), sl)
        assertEquals(1, e.originalSlices(5).size)              // 下一页越过最后一页 → 只剩起始页那段
        assertEquals(5, e.lastPage)
        val whole = e.copy(payload = e.payload.copy(region = null))
        assertEquals(listOf(4 to null), whole.originalSlices(20))   // 没有起始页框 = 整页一段，后面几页的框不算
        assertEquals(4, whole.lastPage)
        assertTrue(e.copy(page = null).originalSlices().isEmpty())
    }

    /** 跳过的页（`skip_pages`，`../docs/EXERCISE-PLAN.md §30`，同 Mac `exercise-test.swift`「跳过的页」一段）。 */
    @Test
    fun skipPages() {
        fun parse(json: String) = ExPayload.parse(json.toByteArray())!!
        val p = parse("""{"stem":"s","region":[0.1,0.8,0.8,0.18],"next_regions":[[0.1,0.02,0.8,0.3]],"skip_pages":[0]}""")
        assertEquals(listOf(0), p.skipPages)
        val e = ex("X", page = 4).copy(payload = p)
        assertEquals(listOf(5 to listOf(0.1, 0.02, 0.8, 0.3)), e.originalSlices(20))   // 只剩第 N+1 页那块
        assertEquals(5, e.lastPage)
        assertEquals(listOf(4 to listOf(0.1, 0.8, 0.8, 0.18)), e.originalSlices(5))    // 下一页越界 → 退回起始页那块
        // 全跳过 / 越界 / 不是整数 / 没有起始页框 → 不认
        assertNull(parse("""{"stem":"s","region":[0,0,1,1],"next_regions":[[0,0,1,1]],"skip_pages":[0,1]}""").skipPages)
        assertNull(parse("""{"stem":"s","region":[0,0,1,1],"skip_pages":[0]}""").skipPages)
        assertEquals(listOf(1), parse("""{"stem":"s","region":[0,0,1,1],"next_regions":[[0,0,1,1]],"skip_pages":[1,1,5,0.5]}""").skipPages)
        assertNull(parse("""{"stem":"s","next_regions":[[0,0,1,1]],"skip_pages":[0]}""").skipPages)
    }

    /** v21 填空 / 主观题：主观题本端只显示题干；填空模式1 可作答（见 fill* 各条）。选择题的交卷对填空不收。 */
    @Test
    fun freeKindsAreMacOnly() {
        val fill = ex("f", kind = Exercise.KIND_FILL, answer = listOf("2", "4"))
        val sub = ex("s", kind = Exercise.KIND_SUBJECTIVE, answer = listOf("反证法"))
        assertFalse(fill.isChoice || sub.isChoice)
        assertTrue(fill.isFill && !sub.isFill)
        assertTrue(ex("c").isChoice && ex("m", kind = 1).isChoice)
        assertNull(fill.judge(setOf("2")))
        assertNull(sub.earlierAnswer(ExAttemptStats(attempts = 1, lastAnswer = "ABC")))   // 主观题写的「ABC」不是选项
        val deck = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.All)
        deck.applyFresh(LocalExerciseDeck.Fresh(listOf(ex("c"), fill), emptyMap(), emptyMap()))
        assertNull(deck.submit("f", setOf("A")))                       // 选择题的交卷不收填空
        assertEquals(true, deck.submit("c", setOf("B"))?.correct)
        assertEquals(true, deck.submitBlanks("f", listOf("2", "4"))?.correct)   // 填空全对得上 → 直接判对
    }

    // ---------- 填空（v21，逐条照 Mac `Exercise.normalizeBlank` / `autoJudge`，`../docs/EXERCISE-PLAN.md §11.3`）----------

    @Test
    fun payloadV21FillKeys() {
        val p = ExPayload.parse("""{"stem":"s","answer":["2"],"blanks":2,"accept":[["0.5"],[]]}""".toByteArray())!!
        assertEquals(2, p.blanks)
        assertEquals(listOf(listOf("0.5"), emptyList()), p.accept)
        // 老题没这两个键 → null
        assertNull(ExPayload.parse("""{"stem":"s"}""".toByteArray())!!.blanks)
        assertNull(ExPayload.parse("""{"stem":"s"}""".toByteArray())!!.accept)
    }

    @Test
    fun normalizeBlankOnlyPositive() {
        assertEquals("1/2", Exercise.normalizeBlank("１/２"))                  // NFKC 全角转半角
        assertEquals("x^{2}", Exercise.normalizeBlank(" ${'$'}x^{2}${'$'} "))  // 去 $ 与全部空白
        assertEquals("\\frac{1}{2}", Exercise.normalizeBlank("\\dfrac{1}{2}"))
        assertEquals("\\frac12", Exercise.normalizeBlank("\\tfrac12"))
        assertEquals("a(b)", Exercise.normalizeBlank("a\\left(b\\right)"))
        assertEquals("x", Exercise.normalizeBlank("x，。"))                     // 句末标点
        assertFalse(Exercise.normalizeBlank("b") == Exercise.normalizeBlank("B"))   // 不并大小写（b ≠ B）
    }

    @Test
    fun fillBlankCountAndMatches() {
        val e = ex("f", kind = 3, answer = listOf("2", "1/2"))
            .copy(payload = fillPayload(listOf("2", "1/2"), blanks = 2, accept = listOf(emptyList(), listOf("0.5"))))
        assertEquals(2, e.blankCount)
        assertEquals(listOf("2"), e.acceptedForms(0))
        assertEquals(listOf("1/2", "0.5"), e.acceptedForms(1))
        assertEquals(emptyList<String>(), e.acceptedForms(9))
        assertEquals(listOf(true, true), e.blankMatches(listOf("2", "0.5")))    // accept 里的写法也算对
        assertEquals(listOf(true, false), e.blankMatches(listOf("2", "0.6")))
        assertEquals(listOf(false, true), e.blankMatches(listOf("", "0.5")))     // 空着的 = 对不上
        // blanks 键比答案多：按它摆输入框
        val e2 = ex("f2", kind = 3, answer = emptyList()).copy(payload = fillPayload(emptyList(), blanks = 3))
        assertEquals(3, e2.blankCount)
        assertEquals(listOf(false, false, false), e2.blankMatches(listOf("a")))
    }

    @Test
    fun fillJudgeNeverAutoWrong() {
        val e = ex("f", kind = 3, answer = listOf("2")).copy(payload = fillPayload(listOf("2")))
        assertEquals(true, e.judgeFill(listOf("2")))
        assertNull(e.judgeFill(listOf("3")))                 // 对不上 → 交给人判，不直接判错
        assertNull(e.judgeFill(listOf("")))
        assertEquals(true, e.judgeFill(listOf("2", "3")))    // 只按前 blankCount 空判（多的忽略）
        assertNull(ex("n", kind = 3, answer = emptyList()).judgeFill(listOf("2")))   // 没答案
        assertNull(ex("c").judgeFill(listOf("2")))           // 只管填空
    }

    @Test
    fun fillAnswerRoundTrip() {
        assertEquals("[\"2\",\"1/2\"]", Exercise.fillAnswerString(listOf("2", "1/2")))
        assertEquals(listOf("2", "1/2"), Exercise.decodeBlanks("[\"2\",\"1/2\"]"))
        assertEquals(listOf("x"), Exercise.decodeBlanks("x"))               // 认不出的当只填一空
        assertEquals(emptyList<String>(), Exercise.decodeBlanks(""))
    }

    @Test
    fun fillEarlierAndDeck() {
        val f = ex("f", kind = 3, answer = listOf("2", "4")).copy(payload = fillPayload(listOf("2", "4")))
        // App 里练的最近一次优先，对错用库里记的
        val st = ExAttemptStats(
            attempts = 1, lastAnswer = "[\"2\",\"4\"]", lastAt = "2026-10-13T09:00:00.000Z",
            lastAttemptId = "A1", lastPracticedCorrect = true,
        )
        val q = f.earlierFill(st)!!
        assertEquals(listOf("2", "4"), q.blanks)
        assertEquals(true, q.correct)
        assertEquals("A1", q.attemptId)
        assertTrue(q.earlier is ExEarlier.Practiced)
        // 没练过看书上的作答
        val st2 = ExAttemptStats(attempts = 1, markedAnswer = "[\"2\",\"3\"]", markedCorrect = false, markedAttemptId = "M1")
        val q2 = f.earlierFill(st2)!!
        assertEquals(listOf("2", "3"), q2.blanks)
        assertEquals(false, q2.correct)
        assertTrue(q2.earlier is ExEarlier.Book)
        assertNull(f.earlierFill(null))
        // deck：交卷全对 → 判对；有对不上的 → 还没判（correct null）
        val deck = LocalExerciseDeck.shared("/ws-fill-${System.nanoTime()}", ExScope.All)
        deck.applyFresh(LocalExerciseDeck.Fresh(listOf(f), emptyMap(), emptyMap()))
        val a = deck.submitBlanks("f", listOf("2", "4"))!!
        assertEquals(true, a.correct)
        assertEquals(listOf("2", "4"), a.blanks)
        val deck2 = LocalExerciseDeck.shared("/ws-fill2-${System.nanoTime()}", ExScope.All)
        deck2.applyFresh(LocalExerciseDeck.Fresh(listOf(f), emptyMap(), emptyMap()))
        assertNull(deck2.submitBlanks("f", listOf("2", "5"))!!.correct)
    }

    @Test
    fun judgeAndAnswerString() {
        val e = ex("e", answer = listOf("A", "C"), kind = 1)
        assertEquals(true, e.judge(setOf("C", "A")))
        assertEquals(false, e.judge(setOf("A")))             // 少选算错
        assertEquals(false, e.judge(setOf("A", "B", "C")))   // 多选算错
        assertNull(ex("n", answer = emptyList()).judge(setOf("A")))   // 没答案：没法判
        assertEquals("AC", Exercise.answerString(setOf("C", "A")))
        assertTrue(ex("g", answer = listOf("B")).copy(payload = payload(listOf("B"), "agent")).answerFromAgent)
    }

    @Test
    fun parseAnswer() {
        assertEquals(listOf("A", "C"), Exercise.parseAnswer("a, c"))
        assertEquals(listOf("B", "D"), Exercise.parseAnswer("B、D"))
        assertEquals(listOf("A"), Exercise.parseAnswer("AA"))
        assertNull(Exercise.parseAnswer("AZ"))
        assertEquals(emptyList<String>(), Exercise.parseAnswer(""))
    }

    // ---------- 做过的题显示哪一次（同 Mac「做过的题显示以前的作答」） ----------

    @Test
    fun earlierAnswer() {
        val e = ex("e", answer = listOf("B"))
        assertNull(e.earlierAnswer(null))
        // App 里练的最近一次优先
        val s = ExAttemptStats(attempts = 2, lastAnswer = "A", lastAt = "2026-10-11T08:00:00.000Z", markedAnswer = "B")
        val p = e.earlierAnswer(s)!!
        assertEquals(setOf("A"), p.first)
        assertEquals(false, p.second)
        assertEquals(ExEarlier.Practiced("2026-10-11T08:00:00.000Z"), p.third)
        // 没练过才拿书上的作答
        val b = e.earlierAnswer(ExAttemptStats(attempts = 1, markedAnswer = "B"))!!
        assertEquals(setOf("B"), b.first)
        assertEquals(true, b.second)
        assertEquals(ExEarlier.Book, b.third)
        // 对错按现在的答案现判；没答案 → 没法判
        assertNull(ex("n", answer = emptyList()).earlierAnswer(s)!!.second)
        // 认不出的作答串（坏数据）当没做过
        assertNull(e.earlierAnswer(ExAttemptStats(attempts = 1, lastAnswer = "XYZ")))
    }

    // ---------- 范围键（与 Mac `ExerciseScope.key` 逐字相同） ----------

    @Test
    fun scopeKeys() {
        val scopes = listOf(
            ExScope.All, ExScope.Wrong, ExScope.Starred, ExScope.Document("D-1"),
            ExScope.Chapter("D-1", listOf("第二章 导数", "2.3: 冒号")), ExScope.Chapter("D-1", emptyList()),
            ExScope.WrongDocument("D-1"), ExScope.WrongChapter("D-1", listOf("第一章")), ExScope.WrongChapter("D-1", emptyList()),
            ExScope.StarredDocument("D-1"), ExScope.StarredChapter("D-1", listOf("第一章", "1.1: 冒号")),
            ExScope.StarredChapter("D-1", emptyList()),
        )
        for (s in scopes) assertEquals(s.key, s, ExScope.parse(s.key))
        assertEquals("chap:D-1:[\"第二章 导数\",\"2.3 求导法则\"]", ExScope.Chapter("D-1", listOf("第二章 导数", "2.3 求导法则")).key)
        assertEquals("wrong:doc:D-1", ExScope.WrongDocument("D-1").key)
        assertEquals("starred:doc:D-1", ExScope.StarredDocument("D-1").key)
        assertEquals("chap:D-1:", ExScope.Chapter("D-1", emptyList()).key)
        assertNull(ExScope.parse("wrong:all"))
        assertNull(ExScope.parse("wrong:wrong"))
        assertNull(ExScope.parse("starred:all"))
        assertEquals(ExScope.Starred, ExScope.parse("starred"))
        assertFalse(ExScope.StarredChapter("D", emptyList()).isMistakes)
        assertEquals("D", ExScope.StarredChapter("D", listOf("x")).documentId)
        assertNull(ExScope.parse("doc:"))
        assertNull(ExScope.parse("chap:nocolon"))
        assertTrue(ExScope.Wrong.isMistakes && ExScope.WrongChapter("D", emptyList()).isMistakes)
        assertFalse(ExScope.Chapter("D", emptyList()).isMistakes || ExScope.All.isMistakes)
        assertEquals("D", ExScope.WrongChapter("D", listOf("x")).documentId)
        assertNull(ExScope.Starred.documentId)
    }

    @Test
    fun chapterTextRoundTrip() {
        val p = listOf("第二章 \"引号\"", "a\\b", "斜/杠")
        assertEquals("[\"第二章 \\\"引号\\\"\",\"a\\\\b\",\"斜/杠\"]", ExChapter.text(p))
        assertEquals(p, ExChapter.parse(ExChapter.text(p)))
        assertEquals("", ExChapter.text(emptyList()))
        assertEquals(emptyList<String>(), ExChapter.parse(""))
        assertEquals(emptyList<String>(), ExChapter.parse("坏的"))
    }

    @Test
    fun scopeIncludes() {
        val a = ex("a", chapter = listOf("第一章", "1.1"), wrong = true)
        val b = ex("b", chapter = listOf("第一章", "1.2"))
        val c = ex("c", chapter = emptyList(), starred = true)
        val other = ex("o", doc = "D2", wrong = true)
        assertTrue(ExScope.Chapter("D1", listOf("第一章")).includes(a) && ExScope.Chapter("D1", listOf("第一章")).includes(b))
        assertFalse(ExScope.Chapter("D1", listOf("第一章")).includes(c))
        assertTrue(ExScope.Chapter("D1", emptyList()).includes(c))   // 空路径 = 没设章节的
        assertFalse(ExScope.Chapter("D1", emptyList()).includes(a))
        assertTrue(ExScope.WrongChapter("D1", listOf("第一章")).includes(a))
        assertFalse(ExScope.WrongChapter("D1", listOf("第一章")).includes(b))
        assertTrue(ExScope.WrongDocument("D1").includes(a) && !ExScope.WrongDocument("D1").includes(other))
        assertTrue(ExScope.Starred.includes(c) && !ExScope.Starred.includes(a))
        assertTrue(ExScope.StarredChapter("D1", emptyList()).includes(c) && !ExScope.StarredChapter("D1", emptyList()).includes(b))
        assertTrue(ExScope.StarredDocument("D1").includes(c) && !ExScope.StarredDocument("D2").includes(c))
        assertTrue(ExFilter.UNANSWERED.includes(a, null) && !ExFilter.UNANSWERED.includes(a, ExAttemptStats(attempts = 1)))
        // 全部 / 只看没做过 / 重做上次做错的（老 Mac 发来的 2 错题 / 3 收藏不认）
        assertEquals(listOf(ExFilter.ALL, ExFilter.UNANSWERED, ExFilter.LAST_WRONG), ExFilter.entries.toList())
        assertEquals(ExFilter.LAST_WRONG, ExFilter.of(4))
        assertNull(ExFilter.of(2))
        assertNull(ExFilter.of(3))
    }

    // ---------- 侧栏的数 + 章节树 + 分组（同 Mac「错题本按书 / 按章展开」「分组」两段） ----------

    private val stats = mapOf(
        listOf("第一章 函数", "1.1 映射") to ExChapterStat(1, 2, 1),
        listOf("第一章 函数", "1.2 极限") to ExChapterStat(1, 5, 0, starred = 1),
        listOf("第三章") to ExChapterStat(1, 30, 1, starred = 1),
        listOf("第二章") to ExChapterStat(1, 12, 0),
    )
    private val sum = ExSummary(total = 4, wrong = 2, starred = 2, byDocument = mapOf("D3" to 4), chapters = mapOf("D3" to stats))

    @Test
    fun summaryCounts() {
        assertEquals(2, sum.count(ExScope.WrongDocument("D3")))
        assertEquals(1, sum.count(ExScope.WrongChapter("D3", listOf("第一章 函数"))))
        assertEquals(2, sum.count(ExScope.Chapter("D3", listOf("第一章 函数"))))
        assertEquals(4, sum.count(ExScope.Document("D3")))
        val mc = sum.mistakeChapters("D3")
        assertEquals(setOf(listOf("第一章 函数", "1.1 映射"), listOf("第三章")), mc.keys)
        assertTrue(mc.values.all { it.count == 1 })
        // 收藏按书 / 按章（同错题本，数的是收藏）
        assertEquals(2, sum.count(ExScope.StarredDocument("D3")))
        assertEquals(1, sum.count(ExScope.StarredChapter("D3", listOf("第一章 函数"))))
        val sc = sum.starredChapters("D3")
        assertEquals(setOf(listOf("第一章 函数", "1.2 极限"), listOf("第三章")), sc.keys)
        assertTrue(sc.values.all { it.count == 1 })
    }

    @Test
    fun chapterTreeOrder() {
        val t = ExChapterTree.build(stats)
        // 同级按「下面最早那道题的页码」排：第一章(2) → 第二章(12) → 第三章(30)
        assertEquals(listOf("第一章 函数", "第二章", "第三章"), t.map { it.label })
        assertEquals(2, t[0].count)
        assertEquals(listOf("1.1 映射", "1.2 极限"), t[0].children.map { it.label })
        assertEquals(listOf("第一章 函数", "1.2 极限"), t[0].children[1].path)
        // 同页按名字（数字按数值）
        assertTrue(ExChapterTree.naturalCompare("第2节", "第10节") < 0)
        assertTrue(ExChapterTree.naturalCompare("b", "A") > 0)
    }

    @Test
    fun groupsBuildAndFlatten() {
        val docs = listOf("nodoc" to "没题的书", "D3" to "书三")
        val g = ExGroupNode.build(sum, docs, { it.key }, "未分章节", "未分组")
        assertEquals(listOf(ExScope.All, ExScope.Wrong, ExScope.Starred, ExScope.Document("D3")), g.map { it.scope })
        assertEquals(listOf(4, 2, 2, 4), g.map { it.count })
        assertEquals(listOf(ExScope.WrongDocument("D3")), g[1].children.map { it.scope })
        assertEquals(listOf("第一章 函数", "第三章"), g[1].children[0].children.map { it.title })
        assertEquals(
            listOf(ExScope.WrongChapter("D3", listOf("第一章 函数", "1.1 映射"))),
            g[1].children[0].children[0].children.map { it.scope },
        )
        // 收藏底下：有收藏的书 → 收藏章节树，章节是收藏范围
        assertEquals(listOf(ExScope.StarredDocument("D3")), g[2].children.map { it.scope })
        assertEquals(listOf("第一章 函数", "第三章"), g[2].children[0].children.map { it.title })
        assertEquals(
            listOf(ExScope.StarredChapter("D3", listOf("第一章 函数", "1.2 极限"))),
            g[2].children[0].children[0].children.map { it.scope },
        )
        // 没有收藏 → 收藏那一行不展开
        val noStar = sum.copy(starred = 0, chapters = mapOf("D3" to stats.mapValues { it.value.copy(starred = 0) }))
        assertTrue(ExGroupNode.build(noStar, docs, { it.key }, "x", "y")[2].children.isEmpty())
        val flat = ExGroupNode.flatten(g)
        assertEquals(0, flat[0].second)
        assertEquals(ExScope.Wrong, flat[1].first.scope)
        assertEquals(ExScope.WrongDocument("D3") to 1, flat[2].first.scope to flat[2].second)
        assertEquals(2, flat[3].second)
        assertTrue(ExGroupNode.build(ExSummary(), docs, { it.key }, "x", "y").isEmpty())
        // 有设有没设 → 末尾一行「未分章节」
        val withNone = sum.copy(chapters = mapOf("D3" to stats + (emptyList<String>() to ExChapterStat(2, 0, 0))))
        assertEquals("未分章节", ExGroupNode.build(withNone, docs, { it.key }, "未分章节", "未分组")[3].children.last().title)
        // 一道都没设 → 书不展开
        val noneOnly = sum.copy(chapters = mapOf("D3" to mapOf(emptyList<String>() to ExChapterStat(4, 0, 0))))
        assertTrue(ExGroupNode.build(noneOnly, docs, { it.key }, "未分章节", "未分组")[3].children.isEmpty())
    }

    // ---------- 目录查章节（同 Mac `ExerciseChapter.path`） ----------

    @Test
    fun chapterPathFromToc() {
        val toc = listOf(
            ExChapterNode("第一章", 0, listOf(ExChapterNode("1.1", 2), ExChapterNode("1.2", 6))),
            ExChapterNode("第二章", null, listOf(ExChapterNode("2.1", 10))),   // 没落点：按第一个子孙算
        )
        assertEquals(listOf("第一章"), ExChapter.path(1, toc))                   // 章开头、第一节之前
        assertEquals(listOf("第一章", "1.2"), ExChapter.path(8, toc))
        assertEquals(listOf("第二章", "2.1"), ExChapter.path(11, toc))
        assertEquals(emptyList<String>(), ExChapter.path(0, listOf(ExChapterNode("后面", 5))))
        assertEquals(
            listOf(listOf("第一章"), listOf("第一章", "1.1"), listOf("第一章", "1.2"), listOf("第二章"), listOf("第二章", "2.1")),
            ExChapter.flatten(toc),
        )
        assertTrue(ExChapter.contains(listOf("a"), listOf("a", "b")) && !ExChapter.contains(listOf("a", "b"), listOf("a")))
    }

    // ---------- 一组题的进度（同 Mac `ExerciseDeck`） ----------

    /** 打开一组题停在第几道（接着上次做的往下），与 `../spike/exercise-test.swift` 同名一段逐条对应。 */
    @Test
    fun resumeIndex() {
        val q = (1..6).map { ex("q$it") }
        fun done(sec: Int) = ExAttemptStats(attempts = 1, correct = 1, lastAnswer = "B",
            lastAt = "2027-01-15T08:00:%02d.000Z".format(sec))
        val book = ExAttemptStats(attempts = 1, markedAnswer = "A", markedCorrect = false)
        assertEquals("一道题都没有", 0, Exercise.resumeIndex(emptyList(), emptyMap()))
        assertEquals("一道都没做过", 0, Exercise.resumeIndex(q, emptyMap()))
        assertEquals("按顺序做完前 3 道", 3, Exercise.resumeIndex(q, mapOf("q1" to done(1), "q2" to done(2), "q3" to done(3))))
        assertEquals("跳过第 3 题、最近做的是第 4 题", 4,
            Exercise.resumeIndex(q, mapOf("q1" to done(1), "q2" to done(2), "q4" to done(4))))
        assertEquals("最近做的那道后面都做过了", 0,
            Exercise.resumeIndex(q, mapOf("q4" to done(9), "q5" to done(1), "q6" to done(2))))
        assertEquals("最近做的是最后一道", 1,
            Exercise.resumeIndex(q, mapOf("q1" to done(1), "q5" to done(5), "q6" to done(6), "q4" to done(3))))
        assertEquals("书上已有作答的算做过", 3, Exercise.resumeIndex(q, mapOf("q2" to done(5), "q3" to book)))
        assertEquals("只有书上的作答", 2, Exercise.resumeIndex(q, mapOf("q1" to book, "q2" to book)))
        assertEquals("全都做过", 0, Exercise.resumeIndex(q, q.withIndex().associate { (i, e) -> e.id to done(i) }))
        assertEquals("两道时间一样取后面那道", 4, Exercise.resumeIndex(q, mapOf("q2" to done(7), "q4" to done(7))))
        assertEquals("最近做的是第 5 题、第 6 题也做过", 0,
            Exercise.resumeIndex(q, mapOf("q3" to done(2), "q5" to done(8), "q6" to done(1))))
        // 一组题第一次读库：停在接着做的那道；换筛选 / 刷新不再挪
        val d = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Document("D1"))
        val st = mapOf("q1" to done(1), "q2" to done(2))
        d.applyFresh(LocalExerciseDeck.Fresh(q, st, emptyMap()))
        assertEquals(2, d.index)
        d.index = 5
        d.applyReload(LocalExerciseDeck.Fresh(q, st, emptyMap()))
        assertEquals(5, d.index)
        assertTrue(d.setFilter(ExFilter.UNANSWERED))
        d.applyFresh(LocalExerciseDeck.Fresh(q, st, emptyMap()))
        assertEquals("换筛选：停在原来那道", "q6", d.current?.id)
    }

    /** 从链接打开要不要重来（同 Mac `ExerciseTests`「从链接打开要不要重来」一段，2026-12-12）。 */
    @Test
    fun opensForRedo() {
        val lw = ex("lw")   // 答案 B
        val right = ExAttemptStats(attempts = 1, correct = 1, lastAnswer = "B")
        val wrong = ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A")
        assertFalse("做对的", lw.opensForRedo(right, null))
        assertFalse("没做过的", lw.opensForRedo(null, null))
        assertTrue("最近一次错：默认重来", lw.opensForRedo(wrong, null))
        assertTrue("在错题本里（哪怕最近一次对了）", ex("w", wrong = true).opensForRedo(right, null))
        assertTrue("链接写了 redo=1", lw.opensForRedo(right, true))
        assertFalse("链接写了 redo=0", lw.opensForRedo(wrong, false))
    }

    /** 做题状态（笔记里习题链接前的图标），同 Mac `ExerciseTests` 的 progress 一段。 */
    @Test
    fun progress() {
        val c = ex("c")   // 选择题，答案 B
        assertEquals("一次都没做", ExProgress.NOT_DONE, c.progress(null))
        assertEquals("做对", ExProgress.RIGHT, c.progress(ExAttemptStats(attempts = 1, correct = 1, lastAnswer = "B")))
        assertEquals("做错", ExProgress.WRONG, c.progress(ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A")))
        assertEquals("只有书上的作答：按书上的判", ExProgress.RIGHT,
            c.progress(ExAttemptStats(attempts = 1, markedAnswer = "B", markedAttemptId = "M1")))
        val fill = ex("f", kind = Exercise.KIND_FILL)
        assertEquals("填空做过、还没判", ExProgress.UNGRADED,
            fill.progress(ExAttemptStats(attempts = 1, lastAnswer = "x", lastAttemptId = "A1", lastPracticedCorrect = null)))
        assertEquals("填空判了错", ExProgress.WRONG,
            fill.progress(ExAttemptStats(attempts = 1, lastAnswer = "x", lastAttemptId = "A1", lastPracticedCorrect = false)))
        for (s in listOf(null, ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A"), ExAttemptStats(attempts = 1, lastAnswer = "B")))
            assertEquals("WRONG 与 lastResultWrong 是同一件事", c.lastResultWrong(s), c.progress(s) == ExProgress.WRONG)
    }

    /** 习题链接的解析（Mac 生成的短写法 / 老的长写法 / redo），同 Mac `DeepLinkTests` 的 ex 一段。 */
    @Test
    fun exLink() {
        assertEquals(ExLink("09C0A673", true),
            ExLink.parse("unireader://open?wsid=FADCCB32-8652-4668-9471-6A6EB96EB8A7&ex=09C0A673&redo=1"))
        assertEquals("老的长写法（带路径）", ExLink("09C0A673-958B-498B-B063-F4E53FC10EA1", null),
            ExLink.parse("unireader://open?ws=%2FUsers%2Fxvan%2FLibrary%2FApplication%20Support%2F408.unrd&wsid=W&ex=09C0A673-958B-498B-B063-F4E53FC10EA1"))
        assertEquals(false, ExLink.parse("unireader://open?ex=E1&redo=0")?.redo)
        assertEquals("参数名不分大小写", ExLink("E1", true), ExLink.parse("UNIREADER://open?EX=E1&REDO=true"))
        assertNull("写坏的 redo = 没写", ExLink.parse("unireader://open?ex=E1&redo=maybe")?.redo)
        assertNull("没有 ex", ExLink.parse("unireader://open?doc=D1&page=3"))
        assertNull("md 优先（同 Mac）", ExLink.parse("unireader://open?md=n&ex=E1"))
        assertNull("别的地址", ExLink.parse("https://example.com/?ex=1"))
        assertNull("坏地址", ExLink.parse("unireader://open?ex=%ZZ"))
    }

    /** 「上一次的结果是错的」各种情形，与 Mac `spike/exercise-test.swift` 的 `lastResultWrong` 一段逐条对应。 */
    @Test
    fun lastResultWrong() {
        val lw = ex("lw")   // 答案 B
        assertFalse("没做过", lw.lastResultWrong(null))
        assertTrue("最近一次选 A（错）", lw.lastResultWrong(ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A")))
        assertFalse("错后对", lw.lastResultWrong(ExAttemptStats(attempts = 2, correct = 1, wrong = 1, lastAnswer = "B")))
        assertTrue("对后错", lw.lastResultWrong(ExAttemptStats(attempts = 2, correct = 1, wrong = 1, lastAnswer = "C")))
        assertTrue("只有书上的作答、错", lw.lastResultWrong(ExAttemptStats(attempts = 1, markedAnswer = "A", markedCorrect = false)))
        assertFalse("书上错、App 里练对了",
            lw.lastResultWrong(ExAttemptStats(attempts = 2, markedAnswer = "A", markedCorrect = false, lastAnswer = "B")))
        assertFalse("题目没答案（没法判）", ex("no", answer = emptyList()).lastResultWrong(ExAttemptStats(attempts = 1, lastAnswer = "A")))
        assertFalse("答案后来改了：按现在的答案判",
            ex("now", answer = listOf("A")).lastResultWrong(ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A")))
        // 填空 / 主观题：用库里记的对错
        val sub = ex("sub", kind = Exercise.KIND_SUBJECTIVE)
        assertTrue("主观题判错", sub.lastResultWrong(
            ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "x", lastAttemptId = "a1", lastPracticedCorrect = false)))
        assertFalse("主观题没判", sub.lastResultWrong(
            ExAttemptStats(attempts = 1, lastAnswer = "x", lastAttemptId = "a1", lastPracticedCorrect = null)))
        assertFalse("主观题判对", sub.lastResultWrong(
            ExAttemptStats(attempts = 2, lastAnswer = "x", lastAttemptId = "a2", lastPracticedCorrect = true)))
        assertTrue("主观题只有书上的、错", sub.lastResultWrong(
            ExAttemptStats(attempts = 1, markedAnswer = "y", markedCorrect = false, markedAttemptId = "m1")))
        assertTrue(ExFilter.LAST_WRONG.includes(lw, ExAttemptStats(attempts = 1, wrong = 1, lastAnswer = "A")))
        assertFalse(ExFilter.LAST_WRONG.includes(lw, null))
    }

    /** 重做上次做错的：开 = 重挑一轮、都等着作答；答对的这一轮留着、再挑就不在了；错题本那一支也能开。 */
    @Test
    fun deckLastWrongRound() {
        val q = listOf(ex("a"), ex("b"), ex("c"), ex("d"))
        fun st(ans: String) = ExAttemptStats(attempts = 1, lastAnswer = ans, lastAt = "2027-01-15T08:00:00.000Z")
        val stats = mapOf("a" to st("A"), "b" to st("B"), "c" to st("C"))   // a、c 上次错，b 对，d 没做过
        val d = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Wrong)
        d.applyFresh(LocalExerciseDeck.Fresh(q, stats, emptyMap()))
        assertEquals(2, d.lastWrongCount)
        assertEquals(2, d.view("错题本").lastWrong)
        d.index = 2
        assertTrue(d.setFilter(ExFilter.LAST_WRONG))
        d.applyLastWrongRound(LocalExerciseDeck.Fresh(q, stats, emptyMap()))
        assertEquals(listOf("a", "c"), d.items.map { it.id })
        assertEquals(0, d.index)
        var v = d.view("错题本")
        assertEquals(4, v.filter)
        assertTrue("以前的作答不显示，都等着重新作答", v.cards.none { it.judged })
        // 答对 a：这一轮留在眼前，全组的数跟着少一道
        assertEquals(true, d.submit("a", setOf("B"))?.correct)
        v = d.view("错题本")
        assertEquals(listOf("a", "c"), v.cards.map { it.id })
        assertTrue(v.cards[0].judged && !v.cards[1].judged)
        assertEquals(1, v.lastWrong)
        // 再挑一遍（开着时点「全部重做」）：a 不在了，c 还等着作答
        d.applyLastWrongRound(LocalExerciseDeck.Fresh(q, stats + ("a" to st("B").copy(attempts = 2)), emptyMap()))
        assertEquals(listOf("c"), d.items.map { it.id })
        assertFalse(d.view("错题本").cards[0].judged)
        // 关掉 = 回到全部，这一轮答的照旧显示
        assertTrue(d.setFilter(ExFilter.ALL))
        d.applyFresh(LocalExerciseDeck.Fresh(q, stats + ("a" to st("B").copy(attempts = 2)), emptyMap()))
        assertEquals(listOf("a", "b", "c", "d"), d.items.map { it.id })
        assertEquals("c", d.current?.id)
        assertEquals(ExShown.ROUND, d.view("错题本").cards[0].shown)
    }

    /** 主观题（模式1）：打字作答记成「还没判」、`answer` 列存原文、自己判；以前的作答带评语 / 手写标记。 */
    @Test
    fun deckSubjective() {
        val q = ex("s1", kind = Exercise.KIND_SUBJECTIVE, answer = listOf("先求导", "再代入"))
        val d = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Document("D1"))
        d.applyFresh(LocalExerciseDeck.Fresh(listOf(q), emptyMap(), emptyMap()))
        var c = d.view("书").cards[0]
        assertTrue(c.isText && c.isTyped && !c.isFill && !c.macOnly)
        assertEquals(1, c.fillCount)
        assertEquals(listOf("先求导\n\n再代入"), c.fillAnswers)
        assertNull("什么都没写不收", d.submitBlanks("s1", listOf("  ")))
        val a = d.submitBlanks("s1", listOf("我的解答\n第二行"))!!
        assertNull("程序判不了", a.correct)
        assertEquals("原文，不是 JSON", "我的解答\n第二行", d.typedAnswerString(q, a.blanks!!))
        c = d.view("书").cards[0]
        assertEquals(ExShown.ROUND, c.shown)
        assertEquals(ExJudge.NONE, c.correct)
        assertEquals(listOf("我的解答\n第二行"), c.mineBlanks)
        d.judgeAttempt("s1", false)
        assertEquals(ExJudge.WRONG, d.view("书").cards[0].correct)
        // 以前的作答（Mac 上手写 + Agent 批改过）：原文当一格，带评语与手写标记
        val d2 = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Document("D1"))
        val st = ExAttemptStats(attempts = 1, lastAnswer = "", lastAttemptId = "A1", lastPracticedCorrect = true,
            lastAt = "2027-01-15T08:00:00.000Z", lastFeedback = "步骤完整", lastHasInk = true)
        d2.applyFresh(LocalExerciseDeck.Fresh(listOf(q), mapOf("s1" to st), emptyMap()))
        c = d2.view("书").cards[0]
        assertEquals(ExShown.PRACTICED, c.shown)
        assertEquals(ExJudge.RIGHT, c.correct)
        assertEquals("步骤完整", c.feedback)
        assertTrue(c.handwritten)
        assertEquals("A1", c.attemptId)
    }

    @Test
    fun deckSnapshotAndReload() {
        val d = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Wrong)
        val a = ex("a", wrong = true)
        val b = ex("b", wrong = true)
        d.applyFresh(LocalExerciseDeck.Fresh(listOf(a, b), emptyMap(), emptyMap()))
        assertEquals(listOf("a", "b"), d.items.map { it.id })
        d.index = 1
        // a 移出了错题本（还在库里）、c 新进来：a 这一轮留着、b 还是当前题、c 接在末尾
        val c = ex("c", wrong = true)
        d.applyReload(LocalExerciseDeck.Fresh(listOf(b, c), emptyMap(), mapOf("a" to a.copy(wrong = false))))
        assertEquals(listOf("a", "b", "c"), d.items.map { it.id })
        assertEquals(1, d.index)
        assertFalse(d.items[0].wrong)
        // b 真删了：去掉，当前题落到原位置上的那一道
        d.applyReload(LocalExerciseDeck.Fresh(listOf(c), emptyMap(), mapOf("a" to a, "b" to null)))
        assertEquals(listOf("a", "c"), d.items.map { it.id })
        // 错题本那一支没有「只看没做过」：开不了，顶栏也不显示那个开关
        assertFalse(d.setFilter(ExFilter.UNANSWERED))
        assertEquals(ExFilter.ALL, d.filter)
        assertTrue(d.view("错题本").noFilter)
        val book = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.StarredDocument("D1"))
        assertTrue(book.setFilter(ExFilter.UNANSWERED))
        assertFalse(book.view("收藏 · 书").noFilter)
    }

    @Test
    fun deckAnswersAndView() {
        val d = LocalExerciseDeck.shared("/ws-test-${System.nanoTime()}", ExScope.Document("D1"))
        val a = ex("a", answer = listOf("B"))
        val b = ex("b", answer = listOf("B"))
        val st = mapOf(
            "b" to ExAttemptStats(attempts = 2, correct = 1, lastAnswer = "B", lastAt = "2026-10-11T08:00:00.000Z",
                markedAnswer = "C", markedCorrect = false),
        )
        d.applyFresh(LocalExerciseDeck.Fresh(listOf(a, b), st, emptyMap()))
        var v = d.view("书")
        assertEquals(ExShown.NONE, v.cards[0].shown)
        assertEquals(ExShown.PRACTICED, v.cards[1].shown)   // 做过的题直接显示上次结果
        assertEquals("B", v.cards[1].chosen)
        assertEquals(ExJudge.RIGHT, v.cards[1].correct)
        assertEquals(1791705600000L, v.cards[1].lastAt)   // 2026-10-11T08:00:00Z
        assertEquals("C", v.cards[1].marked)
        assertEquals(ExJudge.WRONG, v.cards[1].markedCorrect)
        assertEquals(1, v.cards[0].page)                    // 线上 / 界面一律 1 起
        // 交卷：这一轮的作答、统计立刻跟上
        val ans = d.submit("a", setOf("A"))!!
        assertEquals(false, ans.correct)
        v = d.view("书")
        assertEquals(ExShown.ROUND, v.cards[0].shown)
        assertEquals(ExJudge.WRONG, v.cards[0].correct)
        assertEquals(1, v.done)
        assertEquals(0, v.right)
        assertEquals(1, v.cards[0].tries)
        assertTrue(v.hasShown)
        // 重做：这一轮当没答过，以前的作答也先不显示
        d.redo(listOf("a", "b"))
        v = d.view("书")
        assertTrue(v.cards.all { it.shown == ExShown.NONE })
        assertFalse(v.hasShown)
        assertEquals(0, v.done)
        assertNull(d.submit("zzz", setOf("A")))             // 不在这一组里的题不收
    }

    /**
     * 侧栏 / 抽屉「已做 / 共」（`../docs/EXERCISE-PLAN.md §16`）：与 Mac `spike/exercise-test.swift`「侧栏已做几道」那几项逐条对应。
     * 那边从库里数（同一道做两次只算一道、书上的作答也算做过——这两条是 SQL 的事，本端同一条语句，库层测试在设备上）；
     * 这里拿同样的结果（g1 做两次 → 1 道、g2 书上作答 → 1 道、g3 / g4 没做）验汇总规则。
     */
    @Test
    fun doneSummaryAndGroups() {
        val d = "D-P"
        val done = ExDoneSummary.of(
            listOf(
                ExDoneRow(d, listOf("第一章", "1.1"), done = 1, starred = 0),   // g1（做了两次，库里只数一道）
                ExDoneRow(d, listOf("第一章", "1.2"), done = 1, starred = 1),   // g2（书上的作答，收藏了）
            ),
        )
        assertEquals("整本书做过 2 道（一道做两次只算一次、书上的作答算）", 2, done.done(ExScope.Document(d)))
        assertEquals("章 = 自己 + 各小节", 2, done.done(ExScope.Chapter(d, listOf("第一章"))))
        assertEquals(1, done.done(ExScope.Chapter(d, listOf("第一章", "1.1"))))
        assertEquals("没做的章是 0", 0, done.done(ExScope.Chapter(d, listOf("第二章"))))
        assertEquals("未分章节是 0", 0, done.done(ExScope.Chapter(d, emptyList())))
        assertEquals("收藏那一支数的是收藏里做过的", 1, done.done(ExScope.StarredDocument(d)))
        assertEquals(0, done.done(ExScope.StarredChapter(d, listOf("第二章"))))
        assertNull("错题本那一支不给（全都做过）", done.done(ExScope.Wrong))
        assertNull(done.done(ExScope.WrongDocument(d)))
        assertEquals("全部 = 各书相加", 2, done.done(ExScope.All))

        val sum = ExSummary(
            total = 4, starred = 2, byDocument = mapOf(d to 4),
            chapters = mapOf(
                d to mapOf(
                    listOf("第一章", "1.1") to ExChapterStat(1, 1),
                    listOf("第一章", "1.2") to ExChapterStat(1, 2, starred = 1),
                    listOf("第二章") to ExChapterStat(1, 5, starred = 1),
                    emptyList<String>() to ExChapterStat(1, 9),
                ),
            ),
        )
        val tree = ExGroupNode.build(sum, listOf(d to "进度"), { it.key }, "未分章节", "未分组").map { it.withDone(done) }
        val book = tree.first { it.scope == ExScope.Document(d) }
        assertEquals("书那一行：2/4", 2, book.done)
        assertEquals(4, book.count)
        assertEquals("整棵树都填上了", 2, book.children.first().done)
        assertEquals(1, book.children.first().children.first().done)
        assertNull("错题本那一行不显示", tree[1].done)
        assertEquals("全部", 2, tree[0].done)
        assertEquals("收藏", 1, tree[2].done)
        // 没给做题进度的树（调用方没调 withDone）一行都不显示
        assertTrue(ExGroupNode.build(sum, listOf(d to "进度"), { it.key }, "x", "y").all { it.done == null })
    }

    // ---------- 阅读理解 / 完形填空 + 高亮（`../docs/EXERCISE-PLAN.md §32`，↔ spike/exercise-test.swift 同名两段） ----------

    @Test
    fun passage() {
        val raw = """{"stem":"","options":[{"key":"A","text":"ability"},{"key":"B","text":"capacity"}],"answer":["B"],""" +
            """"passage":{"id":"p1","type":"cloze","title":"Section I","text":"We {{21}} the  {{ 22 }} here.\n\nAnd {{23}}."},"blank":"22"}"""
        val p = ExPayload.parse(raw.toByteArray())!!
        val ps = p.passage!!
        assertTrue(ps.isCloze)
        assertEquals("22", p.blank)
        assertEquals(listOf("21", "22", "23"), ps.blankKeys)
        val shown = ps.displayText(mapOf("22" to "capacity [x]"))
        assertTrue(shown.contains("**(\u202F21\u202F)**"))
        assertTrue(shown.contains("**(\u202F22\u202F) capacity (x)**"))
        assertFalse(shown.contains("{{"))
        // 阅读理解不认 blank、正文原样；文章坏了当没有、题目照样读得出
        val r = ExPayload.parse("""{"stem":"x","passage":{"id":"a","type":"reading","text":"t"},"blank":"3"}""".toByteArray())!!
        assertEquals(null, r.blank)
        assertEquals("t", r.passage!!.displayText(mapOf("1" to "x")))
        val bad = ExPayload.parse("""{"stem":"x","passage":"oops","blank":"3"}""".toByteArray())!!
        assertNull(bad.passage)
        assertNull(bad.blank)
        // 同一篇文章按 文档 + 文章 id 认
        val e = ex("e1", doc = "docP").copy(payload = p)
        assertEquals("docP|p1", e.passageKey)
        assertNull(ex("e2").passageKey)
    }

    // ---------- 不关联 PDF 的题与分组（`../docs/EXERCISE-PLAN.md §33`，对应 Mac `spike/exercise-test.swift` 同名一段）----------

    @Test
    fun loose() {
        val l = ExScope.LOOSE_ID
        assertEquals("-", l)
        val g = ExScope.Chapter(l, listOf("2024 英语一"))
        assertEquals("chap:-:[\"2024 英语一\"]", g.key)
        assertEquals(g, ExScope.parse(g.key))
        assertEquals(ExScope.Document(l), ExScope.parse("doc:-"))
        assertEquals(ExScope.WrongChapter(l, listOf("A", "B")), ExScope.parse("wrong:chap:-:[\"A\",\"B\"]"))
        assertEquals(ExScope.StarredChapter(l, emptyList()), ExScope.parse("starred:chap:-:"))
        // 分组不属于哪本书，但认得出是不关联 PDF 的那一支
        assertNull(g.documentId)
        assertEquals(l, g.ownerId)
        assertTrue(g.isLoose)
        assertEquals(listOf("2024 英语一"), g.loosePath)
        assertFalse(ExScope.Document("D1").isLoose || ExScope.All.isLoose)
        assertNull(ExScope.Chapter("D1", listOf("x")).loosePath)
        assertEquals("D1", ExScope.Chapter("D1", listOf("x")).documentId)

        val e1 = ex("lo-1", doc = null, page = null, chapter = listOf("真题"))
        val e2 = ex("lo-2", doc = null, page = null, chapter = listOf("真题", "阅读"), wrong = true)
        val e3 = ex("lo-3", doc = null, page = null, chapter = listOf("模拟"), starred = true)
        val e4 = ex("lo-4", doc = null, page = null)
        val b1 = ex("bk-1", doc = "D1", chapter = listOf("第一章"))
        assertEquals(l, e1.ownerId)
        assertEquals("真题", e1.group)
        assertNull(e4.group)
        assertNull(b1.group)
        assertEquals("D1", b1.ownerId)
        assertTrue(ExScope.Chapter(l, listOf("真题")).includes(e1) && ExScope.Chapter(l, listOf("真题")).includes(e2))
        assertFalse(ExScope.Chapter(l, listOf("模拟")).includes(e1))
        assertTrue(ExScope.Chapter(l, emptyList()).includes(e4))
        assertFalse(ExScope.Chapter(l, emptyList()).includes(e1))
        assertTrue(ExScope.Document(l).includes(e1) && ExScope.Document(l).includes(e4) && ExScope.All.includes(e1))
        assertFalse(ExScope.Document(l).includes(b1) || ExScope.Document("D1").includes(e1))
        assertTrue(ExScope.WrongChapter(l, listOf("真题")).includes(e2))
        assertFalse(ExScope.WrongChapter(l, listOf("真题")).includes(e1))

        // 侧栏：每个分组一行（排在书后面、按名字），没分组的在最后；错题本 / 收藏底下也有
        val chapters = mapOf(
            l to mapOf(
                listOf("真题") to ExChapterStat(1, Int.MAX_VALUE), listOf("真题", "阅读") to ExChapterStat(1, Int.MAX_VALUE, wrong = 1),
                listOf("模拟") to ExChapterStat(1, Int.MAX_VALUE, starred = 1), emptyList<String>() to ExChapterStat(1, Int.MAX_VALUE),
            ),
            "D1" to mapOf(listOf("第一章") to ExChapterStat(1, 3)),
        )
        val sum = ExSummary(5, 1, 1, mapOf(l to 4, "D1" to 1), chapters)
        assertEquals(2, sum.count(ExScope.Chapter(l, listOf("真题"))))
        assertEquals(1, sum.count(ExScope.Chapter(l, emptyList())))
        assertEquals(4, sum.count(ExScope.Document(l)))
        assertEquals(1, sum.count(ExScope.WrongChapter(l, listOf("真题"))))
        val rows = ExGroupNode.build(sum, listOf("D1" to "书一"), { it.key }, "未分章节", "未分组")
        val mine = rows.filter { it.scope.isLoose }
        assertEquals(listOf("模拟", "真题", "未分组"), mine.map { it.title })
        assertEquals(listOf(1, 2, 1), mine.map { it.count })
        assertEquals(listOf(ExScope.Chapter(l, listOf("真题", "阅读"))), mine[1].children.map { it.scope })
        assertTrue(rows.indexOfFirst { it.scope == ExScope.Document("D1") } < rows.indexOfFirst { it.scope.isLoose })
        assertTrue(rows[1].children.any { it.scope == ExScope.WrongChapter(l, listOf("真题")) && it.count == 1 })
        assertTrue(rows[2].children.any { it.scope == ExScope.StarredChapter(l, listOf("模拟")) && it.count == 1 })
        // 没有分组、只有没分组的题：那一行照样有
        val onlyNone = ExSummary(1, 0, 0, mapOf(l to 1), mapOf(l to mapOf(emptyList<String>() to ExChapterStat(1, Int.MAX_VALUE))))
        assertEquals(listOf("未分组"), ExGroupNode.build(onlyNone, emptyList(), { it.key }, "未分章节", "未分组").filter { it.scope.isLoose }.map { it.title })

        // 练习顺序：按分组名、分组在它的小节前面、没分组的最后
        assertEquals(listOf("lo-3", "lo-1", "lo-2", "lo-4"), ExScope.looseOrdered(listOf(e1, e2, e3, e4)).map { it.id })

        // 文章按「分组 + 文章 id」认
        val ps = ExPassage("p1", "reading", null, "T")
        fun withP(e: Exercise) = e.copy(payload = e.payload.copy(passage = ps))
        assertTrue(withP(e1).passageKey != withP(e3).passageKey)
        assertTrue(withP(e1).passageKey != withP(b1).passageKey)
        assertEquals(withP(e1).passageKey, withP(e2).passageKey)
    }

    @Test
    fun marks() {
        val plain = "the cat and the cat and the dog"
        assertEquals(ExMark("passage", "cat", 1), ExMark.make("passage", 16, 19, plain))
        assertEquals(16 until 19, ExMark.locate("cat", 1, plain))
        assertNull(ExMark.locate("cat", 2, plain))
        assertNull(ExMark.make("stem", 3, 4, plain))
        assertNull(ExMark.make("stem", 30, 35, plain))
        assertEquals(1, ExMark.make("stem", 1, 3, "aaaa")!!.nth)
        assertEquals(1 until 3, ExMark.locate("aa", 1, "aaaa"))
        val list = listOf(ExMark("stem", "x", 0), ExMark("stem", "x", 0), ExMark("", "y", 0), ExMark("option:A", "", 0))
        assertEquals(listOf(ExMark("stem", "x", 0)), ExMark.clean(list))
        assertEquals("", ExMark.encode(emptyList()))
        assertTrue(ExMark.decode("").isEmpty() && ExMark.decode("garbage").isEmpty())
        // 与 Mac 的 JSONEncoder（键排好序、斜杠不转义）逐字相同
        val enc = ExMark.encode(listOf(ExMark("option:B", "容量", 0)))
        assertEquals("[{\"field\":\"option:B\",\"nth\":0,\"text\":\"容量\"}]", enc)
        assertEquals(listOf(ExMark("option:B", "容量", 0)), ExMark.decode(enc))
        val tricky = listOf(ExMark("stem", "a\"b\\c\nd/e", 2))
        assertEquals(tricky, ExMark.decode(ExMark.encode(tricky)))
    }
}
