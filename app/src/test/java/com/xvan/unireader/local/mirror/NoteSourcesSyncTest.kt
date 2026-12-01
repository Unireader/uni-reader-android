package com.xvan.unireader.local.mirror

import com.xvan.unireader.local.server.SyncClient
import com.xvan.unireader.local.store.MirrorFp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `meta.note_sources`（引用的笔记目录）同步：合并规则逐条对 Mac `MirrorDiff.mergeNoteSources`（`spike/mirror-diff-test.swift` 那 8 项），
 * 再加安卓服务器同步「第一次以服务器为准」（`SyncClient.holdBack` / `noteSourcesAdoption`，`../docs/MARKDOWN-NOTES-PLAN.md §26`）。
 */
class NoteSourcesSyncTest {

    private val metaSpec = MirrorFp.spec("meta")!!
    private val key = MirrorDiff.NOTE_SOURCES_KEY

    private fun row(json: String): Map<String, Any?> = mapOf("key" to key, "value" to json)
    private fun fp(json: String) = MirrorFp.fingerprint(row(json), metaSpec)

    private fun src(id: String, name: String, vararg paths: String) =
        """{"id":"$id","kind":"reference","name":"$name","path":"${paths.first()}","paths":[${paths.joinToString(",") { "\"$it\"" }}]}"""

    @Test
    fun whitelist() {
        assertTrue(key in MirrorFp.syncedMetaKeys)
    }

    @Test
    fun mergePathsAndOrder() {
        val mine = "[${src("A", "本机名", "/pad/a", "/mac/a")},${src("M", "只在本机", "/pad/m")}]"
        val theirs = "[${src("A", "服务器名", "/mac/a", "/mini/a")},${src("T", "只在服务器", "/mac/t")}]"
        val out = MirrorDiff.mergeNoteSources(mine, theirs)
        // 路径并集（服务器的在前）、名字以服务器为准、只在本机的目录追加在后；键排序、`/` 不转义（同 Mac JSONSerialization）
        assertEquals(
            "[" +
                """{"id":"A","kind":"reference","name":"服务器名","path":"/mac/a","paths":["/mac/a","/mini/a","/pad/a"]},""" +
                """{"id":"T","kind":"reference","name":"只在服务器","path":"/mac/t","paths":["/mac/t"]},""" +
                """{"id":"M","kind":"reference","name":"只在本机","path":"/pad/m","paths":["/pad/m"]}""" +
                "]",
            out,
        )
    }

    @Test
    fun mergeOldFormatAndBad() {
        val mine = """[{"id":"A","kind":"reference","name":"x","path":"/pad/a"}]"""
        val theirs = """[{"id":"A","kind":"reference","name":"x","path":"/mac/a"}]"""
        assertEquals(
            """[{"id":"A","kind":"reference","name":"x","path":"/mac/a","paths":["/mac/a","/pad/a"]}]""",
            MirrorDiff.mergeNoteSources(mine, theirs),
        )
        assertNull("解不开走通用规则", MirrorDiff.mergeNoteSources("not json", theirs))
        assertNull(MirrorDiff.mergeNoteSources(mine, """{"a":1}"""))
    }

    @Test
    fun bothChangedMergesWithoutConflict() {
        val base = "[${src("A", "a", "/mac/a")}]"
        val mine = "[${src("A", "a", "/mac/a", "/pad/a")}]"
        val theirs = "[${src("A", "a", "/mac/a", "/mini/a")}]"
        val plan = MirrorDiff.compute(
            mapOf("meta" to mapOf(key to fp(base))),
            mapOf("meta" to mapOf(key to row(mine))),
            mapOf("meta" to mapOf(key to row(theirs))),
        )
        assertTrue("不报冲突", plan.conflicts.isEmpty())
        assertEquals(listOf(MirrorDiff.Side.SOURCE, MirrorDiff.Side.MIRROR), plan.changes.map { it.side })
        assertTrue(plan.changes.all { it.reason == MirrorDiff.Reason.CONFLICT_MERGED })
        val merged = plan.changes[1].row!!["value"] as String
        assertTrue(merged.contains(""""paths":["/mac/a","/mini/a","/pad/a"]"""))
        assertEquals("两边写同一份", plan.changes[0].row, plan.changes[1].row)
    }

    // ---------- 第一次同步：以服务器为准 ----------

    @Test
    fun firstRoundDoesNotPushStaleList() {
        assertTrue("没有基线：不推", SyncClient.holdBack("meta", key, null))
        assertFalse("有了基线：照常推", SyncClient.holdBack("meta", key, fp("[]")))
        assertFalse("别的键不受影响", SyncClient.holdBack("meta", "workspace_name", null))
        assertFalse(SyncClient.holdBack("note", key, null))
    }

    @Test
    fun firstRoundAdoptsServer() {
        val stale = "[${src("OLD", "Mac 已取消的", "/mac/old")},${src("A", "a", "/mac/a")}]"
        val server = "[${src("A", "a", "/mac/a")},${src("NEW", "新引用的", "/mac/new")}]"
        assertEquals(SyncClient.Adoption.PRETEND_UNCHANGED, SyncClient.noteSourcesAdoption(null, fp(stale), serverDeleted = false))
        // applyPulled 照这个把基线补成本机现状 → 三方判定：本机没动、服务器改了 → 只把服务器那份写到本机，不推、不合并、不报冲突
        val plan = MirrorDiff.compute(
            mapOf("meta" to mapOf(key to fp(stale))),
            mapOf("meta" to mapOf(key to row(stale))),
            mapOf("meta" to mapOf(key to row(server))),
        )
        assertTrue(plan.conflicts.isEmpty())
        assertEquals(1, plan.changes.size)
        assertEquals(MirrorDiff.Side.MIRROR, plan.changes[0].side)
        assertEquals(server, plan.changes[0].row!!["value"])
        // 反例：不补基线的话会被当成两边各自新加去合并，Mac 已取消的 OLD 又被并回来
        val wrong = MirrorDiff.compute(emptyMap(), mapOf("meta" to mapOf(key to row(stale))), mapOf("meta" to mapOf(key to row(server))))
        assertTrue((wrong.changes.last().row!!["value"] as String).contains("OLD"))
    }

    @Test
    fun firstRoundServerHasNone() {
        assertEquals("服务器那条是删除：本机留着、基线记本机", SyncClient.Adoption.KEEP_LOCAL,
            SyncClient.noteSourcesAdoption(null, fp("[]"), serverDeleted = true))
        assertEquals("本机没有这一行：照常", SyncClient.Adoption.NONE, SyncClient.noteSourcesAdoption(null, null, serverDeleted = false))
        assertEquals("有了基线：照常三方判定", SyncClient.Adoption.NONE, SyncClient.noteSourcesAdoption(fp("[]"), fp("[]"), serverDeleted = false))
        // 基线记成本机现状之后：本机没动 → 推送那边找不到改动（指纹等于基线）
        val s = "[${src("A", "a", "/mac/a")}]"
        assertEquals(fp(s), MirrorFp.fingerprint(row(s), metaSpec))
    }
}
