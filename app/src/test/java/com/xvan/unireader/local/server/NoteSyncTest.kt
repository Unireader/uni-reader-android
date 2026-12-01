package com.xvan.unireader.local.server

import com.xvan.unireader.local.server.NoteSync.Action
import com.xvan.unireader.local.server.NoteSync.Base
import com.xvan.unireader.local.server.NoteSync.Entry
import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 笔记文件同步的纯逻辑：判定表逐行对 Mac `ServerNoteSync.syncOne` 的注释表，路径规则对 `SyncNotes`。 */
class NoteSyncTest {
    private fun srv(rev: Long, sha: String, deleted: Boolean = false) = Entry("Notes/a.md", rev, if (deleted) "" else sha, 1, deleted)
    private fun base(rev: Long, sha: String) = Base(rev, sha, 1, 1.0)

    @Test
    fun decideFull() {
        fun d(l: String?, b: Base?, s: Entry?) = NoteSync.decide(l, b, s, full = true)
        assertEquals("两边一样：记基线", Action.Record, d("x", null, srv(3, "x")))
        assertEquals("各自新建了同名文件", Action.Conflict, d("mine", null, srv(3, "theirs")))
        assertEquals("本机没动：下载", Action.Pull, d("old", base(2, "old"), srv(3, "new")))
        assertEquals("只有本机改了：上传", Action.Push(2), d("mine", base(2, "old"), srv(2, "old")))
        assertEquals("两边都改了", Action.Conflict, d("mine", base(2, "old"), srv(3, "theirs")))
        assertEquals("本机删了：删服务器的", Action.DeleteRemote(2), d(null, base(2, "old"), srv(2, "old")))
        assertEquals("本机删了但别处又改过：下载", Action.Pull, d(null, base(2, "old"), srv(3, "new")))
        assertEquals("新文件：下载", Action.Pull, d(null, null, srv(3, "new")))
        assertEquals("别的设备删了、本机没动：挪进 .trash", Action.TrashLocal, d("old", base(2, "old"), srv(3, "", deleted = true)))
        assertEquals("别的设备删了、本机改过：上传", Action.Push(0), d("mine", base(2, "old"), srv(3, "", deleted = true)))
        assertEquals("本机新建：上传", Action.Push(0), d("mine", null, null))
        // 🔴 服务器上压根没记录（不是墓碑）绝不当成被删
        assertEquals("服务器没记录、本机没动：上传而不是删", Action.Push(0), d("old", base(2, "old"), null))
        assertEquals("两边都没有：清基线", Action.Forget, d(null, base(2, "old"), srv(3, "", deleted = true)))
        assertEquals(Action.Forget, d(null, base(2, "old"), null))
    }

    @Test
    fun decidePushOnly() {
        fun d(l: String?, b: Base?) = NoteSync.decide(l, b, null, full = false)
        assertEquals("没变：不动", Action.None, d("x", base(2, "x")))
        assertEquals("改过：上传带基线", Action.Push(2), d("y", base(2, "x")))
        assertEquals("新建：base 0", Action.Push(0), d("y", null))
        assertEquals("本机删了：删服务器的", Action.DeleteRemote(2), d(null, base(2, "x")))
        assertEquals(Action.None, d(null, null))
    }

    @Test
    fun paths() {
        assertTrue(NoteSync.isSyncablePath("Notes/a.md"))
        assertTrue(NoteSync.isSyncablePath("Notes/数学/极限 (1)+x&y.md"))
        assertFalse("不在 Notes/ 下", NoteSync.isSyncablePath("PDFs/a.pdf"))
        assertFalse(NoteSync.isSyncablePath("Notes/.obsidian/app.json"))
        assertFalse(NoteSync.isSyncablePath("Notes/.trash/a.md"))
        assertFalse(NoteSync.isSyncablePath("Notes/Trash/a.md"))
        assertFalse(NoteSync.isSyncablePath("Notes/a.md.part"))
        assertFalse(NoteSync.isSyncablePath("Notes/"))
        assertTrue("引用目录镜像", NoteSync.isSyncablePath("NotesMirror/S1/a.md"))
        assertTrue(NoteSync.isSyncablePath("NotesMirror/S1/sub/图.png"))
        assertFalse("镜像至少要有源 id 一级", NoteSync.isSyncablePath("NotesMirror/a.md"))
        assertFalse(NoteSync.isSyncablePath("NotesMirror/S1/.obsidian/x.json"))
        assertFalse(NoteSync.isSyncablePath("NotesMirror/S1/../../x.md"))
        assertTrue(NoteSync.isSafeSourceId("6F1A-B2"))
        assertFalse(NoteSync.isSafeSourceId(".x"))
        assertFalse(NoteSync.isSafeSourceId("a/b"))
        assertFalse(NoteSync.isSafeSourceId(""))
        assertEquals("NFC", "Notes/é.md", NoteSync.normalize("Notes/é.md"))
    }

    @Test
    fun conflictName() {
        val at = Date(1762145400000L)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.US).format(at)
        assertEquals("Notes/数学/极限 (冲突 平板 $stamp).md", NoteSync.conflictPath("Notes/数学/极限.md", "平板", at) { false })
        val taken = setOf("Notes/a (冲突 Pad-6- $stamp).md")
        assertEquals("重名往后加 2；设备名里的括号换掉", "Notes/a (冲突 Pad-6- $stamp 2).md",
            NoteSync.conflictPath("Notes/a.md", "Pad(6)", at) { it in taken })
        assertEquals("没有扩展名", "Notes/README (冲突 设备 $stamp)", NoteSync.conflictPath("Notes/README", "  ", at) { false })
    }

    @Test
    fun scanAndHash() {
        val ws = File(System.getProperty("java.io.tmpdir"), "notesync-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(ws, "Notes/数学").mkdirs()
            File(ws, "Notes/.trash").mkdirs()
            File(ws, "Notes/a.md").writeText("A")
            File(ws, "Notes/数学/b.md").writeText("BB")
            File(ws, "Notes/.trash/gone.md").writeText("x")
            File(ws, "Notes/.hidden.md").writeText("x")
            val items = NoteSync.scan(ws)
            assertEquals(listOf("Notes/a.md", "Notes/数学/b.md"), items.map { it.rel })
            assertEquals(2L, items[1].size)
            assertEquals("559aead08264d5795d3909718cdd05abd49572e84fe55590eef31a88a08fdffd", NoteSync.sha256Hex(items[0].file))
            // 基线文件的读写用到 org.json（JVM 单测里是空壳），在真机端到端里验（`ServerSyncE2ETest`）
        } finally {
            ws.deleteRecursively()
        }
    }

    // ---------- 引用目录镜像（Mac `spike/server-client-test.sh` ⑩b 的同款情形，对内存里的假服务器） ----------

    /** 内存里的假服务器：路径 → (修订号, 内容)；删除留墓碑。修订号全局递增，同服务器。 */
    private class FakeRemote : NoteSync.Remote {
        class F(val rev: Long, val data: ByteArray?)
        val files = HashMap<String, F>()
        var head = 0L
        var puts = 0
        fun put(path: String, text: String) { head++; files[path] = F(head, text.toByteArray()) }
        fun text(path: String) = files[path]?.data?.decodeToString()
        override fun listNotes(ws: String) = files.map { (p, f) ->
            NoteSync.Entry(p, f.rev, f.data?.let { sha(it) } ?: "", f.data?.size?.toLong() ?: 0, f.data == null)
        }
        override fun downloadNote(ws: String, path: String, dst: File): Long {
            val f = files[path] ?: throw ServerClient.Failure(404, "no such note")
            dst.parentFile?.mkdirs()
            dst.writeBytes(f.data ?: throw ServerClient.Failure(404, "deleted"))
            return f.rev
        }
        override fun putNote(ws: String, path: String, base: Long, file: File): ServerClient.NoteWrite {
            val cur = files[path]
            if ((cur?.takeIf { it.data != null }?.rev ?: 0L) != base) return ServerClient.NoteWrite.Stale(cur?.rev ?: 0)
            head++; puts++
            files[path] = F(head, file.readBytes())
            return ServerClient.NoteWrite.Ok(head)
        }
        override fun deleteNote(ws: String, path: String, base: Long): ServerClient.NoteWrite {
            val cur = files[path] ?: return ServerClient.NoteWrite.Stale(0)
            if (cur.rev != base) return ServerClient.NoteWrite.Stale(cur.rev)
            head++
            files[path] = F(head, null)
            return ServerClient.NoteWrite.Ok(head)
        }
        override fun checkCancelled() = Unit
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }

    private fun tmp(name: String) = File(System.getProperty("java.io.tmpdir"), "$name-${System.nanoTime()}").apply { mkdirs() }

    private fun round(ws: File, srv: FakeRemote, src: NoteSync.RefSource, base: MutableMap<String, Base>): NoteSync.Report {
        val rep = NoteSync.Report()
        NoteSync.syncMirror(ws, srv, "W", src, base, srv.listNotes("W").associateBy { it.path }, rep)
        return rep
    }

    @Test
    fun mirrorPublishAndSubscribe() {
        val ext = tmp("ref-ext")      // 「本机有这个目录」的那台设备上的外部目录
        val pub = tmp("ws-pub")
        val sub = tmp("ws-sub")
        try {
            File(ext, "数学").mkdirs()
            File(ext, ".obsidian").mkdirs()
            File(ext, "数学/极限.md").writeText("lim")
            File(ext, "图.png").writeText("png")
            File(ext, ".obsidian/app.json").writeText("{}")
            val srv = FakeRemote()
            val have = NoteSync.RefSource("SRC1", "外部", listOf("/no/such/dir", ext.path))
            val none = NoteSync.RefSource("SRC1", "外部", listOf("/Users/mac/only/on/mac"))
            val basePub = HashMap<String, Base>()
            val baseSub = HashMap<String, Base>()

            // 本机有：传上去，隐藏目录不传；有目录的设备不在工作区里另拉一份
            var r = round(pub, srv, have, basePub)
            assertEquals(2, r.mirrorPushed)
            assertEquals("镜像不计进内建的上传数", 0, r.pushed)
            assertEquals(setOf("NotesMirror/SRC1/数学/极限.md", "NotesMirror/SRC1/图.png"), srv.files.keys)
            assertFalse(File(pub, "NotesMirror").exists())
            assertEquals("再一轮不重传", 0, round(pub, srv, have, basePub).mirrorPushed)

            // 本机没有：拉到 NotesMirror/SRC1/，逐字一致，不往服务器推
            r = round(sub, srv, none, baseSub)
            assertEquals(2, r.mirrorPulled)
            assertTrue(r.localChanged)
            assertEquals("lim", File(sub, "NotesMirror/SRC1/数学/极限.md").readText())
            assertEquals(0, round(sub, srv, none, baseSub).mirrorPulled)
            // 订阅方本机改了镜像文件：不推，下一轮被服务器版本盖回去
            val puts = srv.puts
            File(sub, "NotesMirror/SRC1/数学/极限.md").writeText("本机乱改")
            round(sub, srv, none, baseSub)
            assertEquals(puts, srv.puts)
            assertEquals("lim", File(sub, "NotesMirror/SRC1/数学/极限.md").readText())

            // 发布方改 / 删 → 服务器跟着变 → 订阅方更新 / 清掉
            File(ext, "数学/极限.md").writeText("lim2")
            File(ext, "图.png").delete()
            r = round(pub, srv, have, basePub)
            assertEquals(1, r.mirrorPushed)
            assertEquals(1, r.mirrorRemoved)
            r = round(sub, srv, none, baseSub)
            assertEquals(1, r.mirrorPulled)
            assertEquals(1, r.mirrorRemoved)
            assertEquals("lim2", File(sub, "NotesMirror/SRC1/数学/极限.md").readText())
            assertFalse(File(sub, "NotesMirror/SRC1/图.png").exists())

            // 🔴 发布方目录被清空（外置盘没挂上）：什么都不动，不把服务器上的镜像删光
            File(ext, "数学/极限.md").delete()
            r = round(pub, srv, have, basePub)
            assertEquals(0, r.mirrorRemoved)
            assertEquals("lim2", srv.text("NotesMirror/SRC1/数学/极限.md"))

            // 服务器上的记录没了（数据被还原之类）：订阅方以前拉过的清掉
            srv.files.clear()
            r = round(sub, srv, none, baseSub)
            assertEquals(1, r.mirrorRemoved)
            assertFalse(File(sub, "NotesMirror/SRC1/数学/极限.md").exists())
            assertTrue(baseSub.isEmpty())
        } finally {
            ext.deleteRecursively(); pub.deleteRecursively(); sub.deleteRecursively()
        }
    }

    @Test
    fun mirrorLeavesBuiltInAlone() {
        val ws = tmp("ws-iso")
        try {
            File(ws, "Notes").mkdirs()
            File(ws, "Notes/a.md").writeText("A")
            val srv = FakeRemote()
            srv.put("Notes/a.md", "服务器的")
            srv.put("NotesMirror/OTHER/x.md", "别的源")
            srv.put("NotesMirror/SRC1/y.md", "Y")
            val base = HashMap<String, Base>()
            val r = round(ws, srv, NoteSync.RefSource("SRC1", "", emptyList()), base)
            assertEquals(1, r.mirrorPulled)
            assertEquals("内建笔记不碰", "A", File(ws, "Notes/a.md").readText())
            assertFalse("别的源不拉", File(ws, "NotesMirror/OTHER").exists())
            assertEquals(setOf("NotesMirror/SRC1/y.md"), base.keys)
        } finally {
            ws.deleteRecursively()
        }
    }
}
