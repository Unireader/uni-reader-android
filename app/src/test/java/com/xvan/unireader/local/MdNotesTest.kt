package com.xvan.unireader.local

import com.xvan.unireader.shared.MdDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown 笔记的纯逻辑（`MdNotes`）。名字解析的次序与收拾规则逐条对应 Mac `NoteIndex` / `MarkdownLink.linkTarget`
 * （`../spike/markdown-link-test.swift` 的同名几段）。
 */
class MdNotesTest {

    private fun scanOf(notes: List<String>, files: List<String> = emptyList()) =
        MdNotes.Scan(notes.map { MdNotes.Item(it) }, files, emptyList(), MdNotes.Folder("", ""))

    // ---------- linkTarget ----------

    @Test
    fun 收拾别名锚点与转义() {
        assertEquals("极限", MdNotes.linkTarget("极限|别名"))
        assertEquals("极限", MdNotes.linkTarget("极限#小节"))
        assertEquals("极限", MdNotes.linkTarget("极限#小节|别名"))
        assertEquals("极限", MdNotes.linkTarget("极限\\|别名"))      // 表格里转义的竖线
        assertEquals("a[b]", MdNotes.linkTarget("a\\[b\\]"))
        assertEquals("C\\x", MdNotes.linkTarget("C\\x"))          // 不是 Markdown 转义的反斜杠原样留
    }

    // ---------- 名字解析 ----------

    @Test
    fun 按标题与路径解析() {
        val idx = MdNotes.Index(scanOf(listOf("数学/极限.md", "物理/力学.md")))
        assertEquals("数学/极限.md", idx.note("极限"))
        assertEquals("数学/极限.md", idx.note("数学/极限"))
        assertEquals("数学/极限.md", idx.note("极限.md"))
        assertEquals("数学/极限.md", idx.note("别的目录/极限"))   // 路径对不上退回末段
        assertEquals("物理/力学.md", idx.note("力学#牛顿|别名"))
        assertNull(idx.note("不存在"))
    }

    @Test
    fun 忽略大小写与先按原样查() {
        val idx = MdNotes.Index(scanOf(listOf("Linear Algebra.md", "C#入门.md")))
        assertEquals("Linear Algebra.md", idx.note("linear algebra"))
        assertEquals("C#入门.md", idx.note("C#入门"))   // 名字里本来带 # 的不被收拾掉
    }

    @Test
    fun 重名取路径字典序最小的() {
        val idx = MdNotes.Index(scanOf(listOf("b/笔记.md", "a/笔记.md")))
        assertEquals("a/笔记.md", idx.note("笔记"))
    }

    @Test
    fun 附件先按路径再按文件名() {
        val idx = MdNotes.Index(scanOf(emptyList(), listOf("attachments/图.png", "x/y.png")))
        assertEquals("attachments/图.png", idx.file("attachments/图.png"))
        assertEquals("attachments/图.png", idx.file("图.png"))
        assertNull(idx.file("没有.png"))
    }

    // ---------- 显示用的 Markdown ----------

    @Test
    fun 维基链接换成标准链接且显示别名() {
        val segs = MdDisplay.segments("看 [[极限|定义]] 与 [[力学]]")
        val md = (segs.single() as MdDisplay.Segment.Text).md
        assertTrue(md, md.contains("[定义](${MdDisplay.WIKI_SCHEME}${MdDisplay.encode("极限")})"))
        assertTrue(md, md.contains("[力学](${MdDisplay.WIKI_SCHEME}${MdDisplay.encode("力学")})"))
    }

    @Test
    fun 单独一行的图成为图片段() {
        val segs = MdDisplay.segments("前\n![[attachments/图.png]]\n后")
        assertEquals(3, segs.size)
        assertEquals("attachments/图.png", (segs[1] as MdDisplay.Segment.Image).target)
    }

    @Test
    fun 代码里的维基链接不动() {
        val md = (MdDisplay.segments("`[[不是链接]]` 与\n```\n[[也不是]]\n```\n").first() as MdDisplay.Segment.Text).md
        assertTrue(md, md.contains("`[[不是链接]]`"))
        assertTrue(md, md.contains("[[也不是]]"))
    }

    @Test
    fun anim块单独成段() {
        val segs = MdDisplay.segments("前\n```anim\narray A = [1]\nstep x\n  mark A[0] done\n```\n后\n```anim\n没关上")
        assertEquals(3, segs.size)
        assertEquals("array A = [1]\nstep x\n  mark A[0] done", (segs[1] as MdDisplay.Segment.Anim).source)
        val tail = (segs[2] as MdDisplay.Segment.Text).md
        assertTrue(tail, tail.contains("```anim") && tail.contains("没关上"))
        // 别的语言的代码块照旧是文字
        assertTrue(MdDisplay.segments("```kotlin\nval x = 1\n```").single() is MdDisplay.Segment.Text)
    }

    // ---------- 文件名 ----------

    @Test
    fun 撞名加序号() {
        assertEquals("a.md", MdNotes.availablePath("a.md", setOf("b.md")))
        assertEquals("a-2.md", MdNotes.availablePath("a.md", setOf("A.md")))
        assertEquals("d/a-3.md", MdNotes.availablePath("d/a.md", setOf("d/a.md", "d/a-2.md")))
        assertEquals("a-b-c", MdNotes.safeFileName("a/b:c"))
    }

    // ---------- 引用目录的服务器镜像（`../docs/MARKDOWN-NOTES-PLAN.md §26`） ----------

    @Test
    fun 镜像笔记的身份与文件() {
        val ws = java.io.File("/tmp/ws")
        val rel = MdNotes.mirrorRel("SRC1") + "/数学/极限.md"
        assertEquals("../NotesMirror/SRC1/数学/极限.md", rel)
        assertTrue(MdNotes.isMirror(rel))
        assertTrue(!MdNotes.isMirror("数学/极限.md"))
        assertEquals("不经 Notes/..", java.io.File(ws, "NotesMirror/SRC1/数学/极限.md"), MdNotes.file(ws, rel))
        assertEquals(java.io.File(ws, "Notes/a.md"), MdNotes.file(ws, "a.md"))
        assertEquals("极限", MdNotes.Item(rel).title)
    }

    @Test
    fun 镜像里的链接解析_重名内建优先() {
        val m = MdNotes.Mirror("SRC1", "外部", scanOf(listOf("数学/极限.md", "独有.md"), listOf("attachments/图.png")))
        val idx = MdNotes.Index(scanOf(listOf("极限.md")), listOf(m))
        assertEquals("重名内建优先", "极限.md", idx.note("极限"))
        assertEquals("镜像里的源内路径", "../NotesMirror/SRC1/数学/极限.md", idx.note("数学/极限"))
        assertEquals("../NotesMirror/SRC1/独有.md", idx.note("独有"))
        assertEquals("../NotesMirror/SRC1/attachments/图.png", idx.file("图.png"))
        assertEquals("../NotesMirror/SRC1/attachments/图.png", idx.file("attachments/图.png"))
    }

    @Test
    fun 扫镜像目录() {
        val ws = java.io.File(System.getProperty("java.io.tmpdir"), "mdmirror-${System.nanoTime()}").apply { mkdirs() }
        try {
            java.io.File(ws, "NotesMirror/SRC1/sub").mkdirs()
            java.io.File(ws, "NotesMirror/SRC1/sub/a.md").writeText("A")
            java.io.File(ws, "NotesMirror/EMPTY").mkdirs()
            val src = com.xvan.unireader.local.server.NoteSync.RefSource("SRC1", "", listOf("/Users/x/Vault/"))
            val empty = com.xvan.unireader.local.server.NoteSync.RefSource("EMPTY", "空", emptyList())
            val bad = com.xvan.unireader.local.server.NoteSync.RefSource("../x", "坏", emptyList())
            val ms = MdNotes.scanMirrors(ws, listOf(src, empty, bad))
            assertEquals("没有笔记的、id 不安全的都不算", listOf("SRC1"), ms.map { it.id })
            assertEquals("没名字用路径末段", "Vault", ms[0].name)
            assertEquals(listOf("sub/a.md"), ms[0].scan.notes.map { it.relPath })
        } finally {
            ws.deleteRecursively()
        }
    }
}
