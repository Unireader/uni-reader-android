package com.xvan.unireader.pad

import com.xvan.unireader.shared.Layer
import com.xvan.unireader.shared.MODE_ERASE
import com.xvan.unireader.shared.MODE_LASSO
import com.xvan.unireader.shared.NOTE_ALWAYS
import com.xvan.unireader.shared.NOTE_HOVER
import com.xvan.unireader.shared.Pen
import com.xvan.unireader.shared.Pt2
import com.xvan.unireader.shared.Pt3
import com.xvan.unireader.shared.RK_ERASE
import com.xvan.unireader.shared.RK_PAGE
import com.xvan.unireader.shared.RK_PEN
import com.xvan.unireader.shared.RK_SCRATCH
import com.xvan.unireader.shared.RK_TEXT
import com.xvan.unireader.shared.TextNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字节级一致性测试：对照 spike/wire-vectors-swift.txt 的**全部 127 条** canonical 向量。
 * 每条向量对应的 canonical 消息值见 spike/wire-codec-test.swift 的 canonical 表（行号一一对应）；
 * Swift 那张表只允许在末尾追加新消息，故行号恒定（往中间插会静默错位掉整套跨语言凭据）。
 * 编码类断言 encode 结果逐字节等于 hex；解码类断言 decode(hex) 的字段正确。
 * 只有 S→C 的 page/layout/viewport/... 不做编码比对（平板永远不发它们），反之亦然。
 */
class WireCodecTest {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** canonical 笔：rgba(24,90,210,0.5) w8 ballpoint（Swift 表 #17/#23 同款） */
    private val pen = Pen(24, 90, 210, 0.5f, 8f, 0)

    @Test
    fun encodeVectors() {
        val cases: List<Pair<Int, ByteArray>> = listOf(
            // #1 auth{token:"abc123"}
            1 to WireCodec.encodeAuth("abc123"),
            // #5 ping{t:1700000000000}
            5 to WireCodec.encodePing(1700000000000.0),
            // #9 pageTurn{dir:"next"}
            9 to WireCodec.encodePageTurn(WireCodec.DIR_NEXT),
            // #10 mode{mode:"erase"}
            10 to WireCodec.encodeMode(MODE_ERASE),
            // #11 pen{index:3}
            11 to WireCodec.encodePen(3),
            // #20 scroll{page:2, frac:0.5, t:123456}
            20 to WireCodec.encodeScroll(2, 0.5f, 123456.0),
            // #21 hover move{page:1, nx:0.5, ny:0.25}
            21 to WireCodec.encodeHoverMove(1, 0.5f, 0.25f),
            // #22 hover end
            22 to WireCodec.encodeHoverEnd(),
            // #23 ink begin{page:0, pen, pts:[[0.5,0.5,0.5]]}
            23 to WireCodec.encodeInkBegin(0, pen, listOf(Pt3(0.5f, 0.5f, 0.5f))),
            // #24 ink move{pts:[[0.25,0.75,0.5],[0.5,0.5,1.0]]}
            24 to WireCodec.encodeInkMove(listOf(Pt3(0.25f, 0.75f, 0.5f), Pt3(0.5f, 0.5f, 1.0f))),
            // #25 ink end
            25 to WireCodec.encodeInkEnd(),
            // #26 erase move{page:1, pts:[[0.5,0.5],[0.25,0.25]]}
            26 to WireCodec.encodeEraseMove(1, listOf(Pt2(0.5f, 0.5f), Pt2(0.25f, 0.25f))),
            // #27 erase end
            27 to WireCodec.encodeEraseEnd(),
            // #7 latency{ms:42}
            7 to WireCodec.encodeLatency(42f),
            // #8 selectDoc{id:"1A2B"}
            8 to WireCodec.encodeSelectDoc("1A2B"),
            // #28 probe begin{page:2, pts:[[0.5,0.5]]}
            28 to WireCodec.encodeProbeBegin(2, listOf(Pt2(0.5f, 0.5f))),
            // #29 probe move{pts:[[0.25,0.25]]}
            29 to WireCodec.encodeProbeMove(listOf(Pt2(0.25f, 0.25f))),
            // #30 probe end
            30 to WireCodec.encodeProbeEnd(),
            // #35 padGeom{pageW:1024}
            35 to WireCodec.encodePadGeom(1024f),
            // #38 textNote upsert{id:"n1", page:2, nx:0.5, ny:0.25, text:"批注"}
            38 to WireCodec.encodeTextNote("n1", WireCodec.NOTE_UPSERT, 2, 0.5f, 0.25f, "批注"),
            // #39 textNote delete{id:"n1", page:2, nx:0.5, ny:0.25, text:""}
            39 to WireCodec.encodeTextNote("n1", WireCodec.NOTE_DELETE, 2, 0.5f, 0.25f, ""),
            // #41 penset{active:1, list:[ballpoint w8, marker w22]}（布局同 pens）
            41 to WireCodec.encodePenset(
                1,
                listOf(pen, Pen(255, 214, 40, 0.25f, 22f, 2)),
            ),
            // #42 eraser{size:0.02, mode:1(局部), ring:1}
            42 to WireCodec.encodeEraser(0.02f, 1, true),
            // #43 eraser{size:0.5, mode:0(整笔), ring:0}
            43 to WireCodec.encodeEraser(0.5f, 0, false),
            // #44 ink begin 带 line=true（尺子笔：整笔恒为两点）
            44 to WireCodec.encodeInkBegin(0, pen, listOf(Pt3(0.5f, 0.5f, 0.5f)), line = true),
            // #46 layerSelect{index:1}
            46 to WireCodec.encodeLayerSelect(1),
            // #53 openDoc{id:"D1E2F3"}（库文档 id，不是 docs 的窗口会话 id）
            53 to WireCodec.encodeOpenDoc("D1E2F3"),
            // #56 gotoPage 带尾部可选 frac：{page:7, frac:0.5}
            56 to WireCodec.encodeGotoDest(7, 0.5f),
            // #47 layerVisible{index:0, visible:false}
            47 to WireCodec.encodeLayerVisible(0, false),
            // #48 layerAdd
            48 to WireCodec.encodeLayerAdd(),
            // #49 mode{mode:"lasso"}
            49 to WireCodec.encodeMode(MODE_LASSO),
            // #50 lassoMove{page:2, box(0.2,0.3)-(0.6,0.5), d(0.1,-0.05)}
            50 to WireCodec.encodeLassoMove(2, 0.2f, 0.3f, 0.6f, 0.5f, 0.1f, -0.05f),
            // #51 gotoPage{page:42}
            51 to WireCodec.encodeGotoPage(42),
            // #60 scratchOpen{index:2}
            60 to WireCodec.encodeScratchOpen(2),
            // #61 scratchOpen{index:-1}（关闭 → 线上 0xFFFF）
            61 to WireCodec.encodeScratchOpen(-1),
            // #62 scratchAdd{page:5, nx:0.75, ny:0.25}
            62 to WireCodec.encodeScratchAdd(5, 0.75f, 0.25f),
            // #63 scratchPaper{index:1, bg:rgba(246,236,214,1.0), pattern:grid}
            63 to WireCodec.encodeScratchPaper(1, 246, 236, 214, 1.0f, WireCodec.PATTERN_GRID),
            // #64 scratchPaper{index:0, pattern:plain}——plain=0，专防 `?: 1` 兜底把它吃成 dots
            64 to WireCodec.encodeScratchPaper(0, 255, 255, 255, 1.0f, WireCodec.PATTERN_PLAIN),
            // #66 scratchMove{index:0, nx:0, ny:1.0}
            66 to WireCodec.encodeScratchMove(0, 0f, 1.0f),
            // #67 scratchMove{index:65535, nx:1.0, ny:0}（u16 上界）
            67 to WireCodec.encodeScratchMove(0xFFFF, 1.0f, 0f),
            // #70 scratchPageShow{index:0, show:true}（v10 页面底图开关）
            70 to WireCodec.encodeScratchPageShow(0, true),
            // #71 scratchPageShow{index:65535, show:false}——show=0 专防被 `!= 0` 之外的兜底吃掉
            71 to WireCodec.encodeScratchPageShow(0xFFFF, false),
            // #72 scratchDelete{index:0}
            72 to WireCodec.encodeScratchDelete(0),
            // #73 scratchDelete{index:65535}（u16 上界）
            73 to WireCodec.encodeScratchDelete(0xFFFF),
            // #74 scratchRename{index:3, title:"第三张·推导"}（非 ASCII 走 str 的 UTF-8 长度前缀）
            74 to WireCodec.encodeScratchRename(3, "第三张·推导"),
            // #75 scratchRename{index:0, title:""}（空串 = 回到「草稿纸 N」兜底名）
            75 to WireCodec.encodeScratchRename(0, ""),
            // #76 lassoMove 带尾部多边形：{page:2, box(0.2,0.3)-(0.6,0.5), d(0.1,-0.05), poly 3 点}
            76 to WireCodec.encodeLassoMove(
                2, 0.2f, 0.3f, 0.6f, 0.5f, 0.1f, -0.05f,
                floatArrayOf(0.2f, 0.3f, 0.6f, 0.3f, 0.4f, 0.5f),
            ),
            // #77 lassoScale{page:1, box(0.2,0.3)-(0.6,0.5), a(0.2,0.3), s(1.5,0.75)}
            77 to WireCodec.encodeLassoScale(1, 0.2f, 0.3f, 0.6f, 0.5f, 0.2f, 0.3f, 1.5f, 0.75f),
            // #78 lassoScale 带尾部多边形（poly 4 点）
            78 to WireCodec.encodeLassoScale(
                1, 0.2f, 0.3f, 0.6f, 0.5f, 0.2f, 0.3f, 1.5f, 0.75f,
                floatArrayOf(0.2f, 0.3f, 0.6f, 0.3f, 0.6f, 0.5f, 0.2f, 0.5f),
            ),
            // #79 textNote 带展开方式：{id:"n3", upsert, page:1, (0.25,0.5), "悬浮", display=悬浮}
            // display=点击(0) 的老形态由 #38/#39 覆盖（它们的字节各多了一个 00 尾字节）
            79 to WireCodec.encodeTextNote("n3", WireCodec.NOTE_UPSERT, 1, 0.25f, 0.5f, "悬浮", NOTE_HOVER),
            // #88~#90 bookmarkEdit 三态：add / rename / delete（rename 与 delete 的 page/frac 填 0）
            88 to WireCodec.encodeBookmarkEdit(WireCodec.BM_ADD, "B3", 7, 0.25f, "定理 3.2"),
            89 to WireCodec.encodeBookmarkEdit(WireCodec.BM_RENAME, "B3", title = "改了名"),
            90 to WireCodec.encodeBookmarkEdit(WireCodec.BM_DELETE, "B3"),
            // #91~#92 undo：撤销 / 重做
            91 to WireCodec.encodeUndo(false),
            92 to WireCodec.encodeUndo(true),
            // #93~#95 clip：copy（带选区多边形，nx/ny 编 0）/ cut / paste（带落点，无多边形）
            93 to WireCodec.encodeClip(
                WireCodec.CLIP_COPY, 3, 0f, 0f,
                floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f),
            ),
            94 to WireCodec.encodeClip(WireCodec.CLIP_CUT, 0, 0f, 0f),
            95 to WireCodec.encodeClip(WireCodec.CLIP_PASTE, 41, 0.25f, 0.75f),
            // #99~#100 画板笔记（v16）：boardOpen{id:"B-2"} / boardAdd
            99 to WireCodec.encodeBoardOpen("B-2"),
            100 to WireCodec.encodeBoardAdd(),
            // #105~#107 分页画板（v17）：boardPageAdd{count:1} / boardPageTemplate{index:2, template:1} /
            // boardAdd{mode:1, w:842, h:595, template:4(cornell), count:10}
            105 to WireCodec.encodeBoardPageAdd(1),
            106 to WireCodec.encodeBoardPageTemplate(2, 1),
            107 to WireCodec.encodeBoardAddPaged(842f, 595f, 4, 10),
            // #108~#109 画板视口（v19，双向）：存过的 / 没存过（zoom=0）
            108 to WireCodec.encodeBoardViewport("B-1", -120.5f, 1688.25f, 1.5f),
            109 to WireCodec.encodeBoardViewport("B-2", 0f, 0f, 0f),
            // #110~#111 分页画板同步滚动（双向）：页中 / 顶上留白（frac 为负）
            110 to WireCodec.encodeBoardScroll("B-1", 3, 0.25f, 123456.5),
            111 to WireCodec.encodeBoardScroll("B-1", 0, -0.0625f, 0.0),
            // #114~#115 习题（`../docs/PROTOCOL.md §4.9`）：exOpen 开一章 / 关掉（空串）
            114 to WireCodec.encodeExOpen("chap:D-1:[\"第二章 导数\"]"),
            115 to WireCodec.encodeExOpen(""),
            // #118 exIndex（双向，C→S 形态与 S→C 同字节）
            118 to WireCodec.encodeExIndex("wrong", 7),
            // #119~#120 exAct：交卷（AC，用时 4200ms）/ 重做两道、从第 2 题练起
            119 to WireCodec.encodeExAct("doc:D-1", WireCodec.EX_ACT_SUBMIT, "E-1", "AC", 4200),
            120 to WireCodec.encodeExAct("starred", WireCodec.EX_ACT_REDO, num = 2, ids = listOf("E-1", "E-2")),
        )
        for ((line, bytes) in cases) {
            assertEquals("向量#$line 编码不一致", VECTORS[line - 1], hex(bytes))
        }
    }

    @Test
    fun decodeVectors() {
        // #2 authOK{session:0, udpPort:0}
        val m2 = WireCodec.decode(unhex(VECTORS[1])) as WireCodec.Msg.AuthOK
        assertEquals(0L, m2.session)
        assertEquals(0, m2.udpPort)

        // #3 authOK{session:0x12345678, udpPort:8772}
        val m3 = WireCodec.decode(unhex(VECTORS[2])) as WireCodec.Msg.AuthOK
        assertEquals(0x12345678L, m3.session)
        assertEquals(8772, m3.udpPort)

        // #4 authFail
        assertTrue(WireCodec.decode(unhex(VECTORS[3])) is WireCodec.Msg.AuthFail)

        // #6 pong{t:1700000000000}
        val m6 = WireCodec.decode(unhex(VECTORS[5])) as WireCodec.Msg.Pong
        assertEquals(1700000000000.0, m6.t, 0.0)

        // #10 mode{mode:"erase"}（双向消息，解码回 mode 码）
        val m10 = WireCodec.decode(unhex(VECTORS[9])) as WireCodec.Msg.ModeSel
        assertEquals(MODE_ERASE, m10.mode)

        // #11 pen{index:3}
        val m11 = WireCodec.decode(unhex(VECTORS[10])) as WireCodec.Msg.PenSel
        assertEquals(3, m11.index)

        // #12 page{v:5, index:2, count:100, w:612, h:792}
        val m12 = WireCodec.decode(unhex(VECTORS[11])) as WireCodec.Msg.Page
        assertEquals(5L, m12.v)
        assertEquals(2L, m12.index)
        assertEquals(100L, m12.count)
        assertEquals(612f, m12.w, 0f)
        assertEquals(792f, m12.h, 0f)

        // #13 layout{docId:"H", v:"H", count:2, pages:[[612,792],[595,842]]}
        val m13 = WireCodec.decode(unhex(VECTORS[12])) as WireCodec.Msg.Layout
        assertEquals("H", m13.docId)
        assertEquals("H", m13.v)
        assertEquals(2L, m13.count)
        assertEquals(listOf(612f to 792f, 595f to 842f), m13.pages)

        // #14 viewport{page:3, frac:0.5, seq:7}（无 force → false）
        val m14 = WireCodec.decode(unhex(VECTORS[13])) as WireCodec.Msg.Viewport
        assertEquals(3L, m14.page)
        assertEquals(0.5f, m14.frac, 0f)
        assertEquals(7L, m14.seq)
        assertEquals(false, m14.force)

        // #15 viewport{page:3, frac:0.25, force:true}（seq 字段缺省为 0）
        val m15 = WireCodec.decode(unhex(VECTORS[14])) as WireCodec.Msg.Viewport
        assertEquals(3L, m15.page)
        assertEquals(0.25f, m15.frac, 0f)
        assertEquals(0L, m15.seq)
        assertEquals(true, m15.force)

        // #17 pens{active:1, list:[rgba(24,90,210,0.5) w8 ballpoint, rgba(255,214,40,0.25) w22 marker]}
        val m17 = WireCodec.decode(unhex(VECTORS[16])) as WireCodec.Msg.Pens
        assertEquals(1, m17.active)
        assertEquals(2, m17.list.size)
        assertEquals(Pen(24, 90, 210, 0.5f, 8f, 0), m17.list[0])
        assertEquals(Pen(255, 214, 40, 0.25f, 22f, 2), m17.list[1])

        // #18 inkCancel
        assertTrue(WireCodec.decode(unhex(VECTORS[17])) is WireCodec.Msg.InkCancel)

        // #19 strokes{ackRel 缺省=0；1 条：page 1, rgba(20,20,20,1) w10 pencil, pts [[0.5,0.25,0.5],[0.75,0.125,1.0]]}
        val m19 = WireCodec.decode(unhex(VECTORS[18])) as WireCodec.Msg.Strokes
        assertEquals("没建 UDP 会话时线上就是 0（浏览器恒如此）", 0L, m19.ackRel)
        assertEquals(1, m19.list.size)
        val s19 = m19.list[0]
        assertEquals(1L, s19.page)
        assertEquals(Pen(20, 20, 20, 1.0f, 10f, 3), s19.pen)
        assertEquals(listOf(Pt3(0.5f, 0.25f, 0.5f), Pt3(0.75f, 0.125f, 1.0f)), s19.pts)

        // #52 strokes 带非零 ackRel（0x36 首字段）：擦除中途快照的判据全靠它，见 PROTOCOL.md §4.2
        val m52 = WireCodec.decode(unhex(VECTORS[51])) as WireCodec.Msg.Strokes
        assertEquals(305419896L, m52.ackRel)
        assertEquals(1, m52.list.size)
        assertEquals(listOf(Pt3(0.5f, 0.25f, 0.5f), Pt3(0.75f, 0.125f, 1.0f)), m52.list[0].pts)
        assertFalse("strokes(0x36) 是整表替换", m52.append)

        // #85 strokesAppend（0x4C）：与 #52 除首字节外逐字节相同，解出来只差 append 这一位
        assertEquals(VECTORS[51].substring(2), VECTORS[84].substring(2))
        val m85 = WireCodec.decode(unhex(VECTORS[84])) as WireCodec.Msg.Strokes
        assertTrue("strokesAppend(0x4C) 是追加", m85.append)
        assertEquals(305419896L, m85.ackRel)
        assertEquals(m52.list, m85.list)

        // #86/#87 bookmarks（0x4D）：空表 / 两条。docId 与 toc 同口径，渲染前要核对
        val m86 = WireCodec.decode(unhex(VECTORS[85])) as WireCodec.Msg.Bookmarks
        assertEquals("H1", m86.docId)
        assertTrue("没有书签时是空表，不是 null", m86.list.isEmpty())
        val m87 = WireCodec.decode(unhex(VECTORS[86])) as WireCodec.Msg.Bookmarks
        assertEquals("H1", m87.docId)
        assertEquals(
            listOf(
                WireCodec.BookmarkEntry("B1", 0, 0f, "开头"),
                WireCodec.BookmarkEntry("B2", 41, 0.5f, "证明这一步"),
            ),
            m87.list,
        )

        // #54 library{ws:"阅读", list:[{A1,…,open}, {B2,SICP,未开}]}
        val m54 = WireCodec.decode(unhex(VECTORS[53])) as WireCodec.Msg.Library
        assertEquals("阅读", m54.ws)
        assertEquals(
            listOf(
                WireCodec.LibEntry("A1", "深入理解计算机系统", true),
                WireCodec.LibEntry("B2", "SICP", false),
            ),
            m54.list,
        )

        // #55 toc：先序拍平 + depth；第三条是坏书签（线上 hasPage=0 → 解出来 page = -1）
        val m55 = WireCodec.decode(unhex(VECTORS[54])) as WireCodec.Msg.Toc
        assertEquals("abc123", m55.docId)
        assertEquals(
            listOf(
                WireCodec.TocEntry(0, 0, 0f, "第一章"),
                WireCodec.TocEntry(1, 4, 0.25f, "1.1 引言"),
                WireCodec.TocEntry(0, -1, 0f, "坏书签"),
            ),
            m55.list,
        )

        // #31 nack{seqs:[1, 2, 3000000000]}
        val m31 = WireCodec.decode(unhex(VECTORS[30])) as WireCodec.Msg.Nack
        assertEquals(listOf(1L, 2L, 3000000000L), m31.seqs)

        // #16 docs{list:[{a,T1,W1},{b,标题,内覆盖}], selected:"a", following:false}
        // 两项刻意在不同工作区：`docs` 是跨工作区混排，标签页栏按 ws 分组（PROTOCOL §4.2）
        val m16 = WireCodec.decode(unhex(VECTORS[15])) as WireCodec.Msg.Docs
        assertEquals(false, m16.following)
        assertEquals("a", m16.selected)
        assertEquals(
            listOf(WireCodec.DocEntry("a", "T1", "W1"), WireCodec.DocEntry("b", "标题", "内覆盖")),
            m16.list,
        )

        // #32 radial{open:false}
        val m32 = WireCodec.decode(unhex(VECTORS[31])) as WireCodec.Msg.Radial
        assertEquals(false, m32.open)

        // #33 radial{open, page:4, cx:0.5, cy:0.25, highlight:2, items:[pen, erase, page]}
        val m33 = WireCodec.decode(unhex(VECTORS[32])) as WireCodec.Msg.Radial
        assertTrue(m33.open)
        assertEquals(4L, m33.page)
        assertEquals(0.5f, m33.cx, 0f)
        assertEquals(0.25f, m33.cy, 0f)
        assertEquals(2, m33.highlight)
        assertEquals(3, m33.items.size)
        assertEquals(RK_PEN, m33.items[0].kind)
        assertEquals(pen, m33.items[0].pen)
        assertEquals(RK_ERASE, m33.items[1].kind)
        assertEquals(RK_PAGE, m33.items[2].kind)

        // #34 radial{open, highlight:-1(线上 0xFFFF＝中心取消区), items:[]}
        val m34 = WireCodec.decode(unhex(VECTORS[33])) as WireCodec.Msg.Radial
        assertTrue(m34.open)
        assertEquals(-1, m34.highlight)
        assertEquals(0, m34.items.size)

        // #36 pressRing{on:false}
        val m36 = WireCodec.decode(unhex(VECTORS[35])) as WireCodec.Msg.PressRing
        assertEquals(false, m36.on)

        // #37 pressRing{on:true, page:3, nx:0.5, ny:0.25}
        val m37 = WireCodec.decode(unhex(VECTORS[36])) as WireCodec.Msg.PressRing
        assertTrue(m37.on)
        assertEquals(3L, m37.page)
        assertEquals(0.5f, m37.nx, 0f)
        assertEquals(0.25f, m37.ny, 0f)

        // #40 notes{list:[{n1,0,0.5,0.5,"hello"},{n2,3,0.25,0.75,"笔记"}]}
        val m40 = WireCodec.decode(unhex(VECTORS[39])) as WireCodec.Msg.Notes
        assertEquals(
            listOf(
                TextNote("n1", 0, 0.5f, 0.5f, "hello"),
                TextNote("n2", 3, 0.25f, 0.75f, "笔记"),
            ),
            m40.list,
        )

        // #80 notes 带展开方式：display 逐条不同（0 之外的两个值最容易被兜底吃掉）
        val m80 = WireCodec.decode(unhex(VECTORS[79])) as WireCodec.Msg.Notes
        assertEquals(
            listOf(
                TextNote("n1", 0, 0.5f, 0.5f, "hello", NOTE_ALWAYS),
                TextNote("n2", 3, 0.25f, 0.75f, "笔记", NOTE_HOVER),
            ),
            m80.list,
        )

        // #42/#43 eraser（双向消息，S→C 方向解码）
        val m42 = WireCodec.decode(unhex(VECTORS[41])) as WireCodec.Msg.Eraser
        assertEquals(0.02f, m42.size, 0f)
        assertEquals(1, m42.mode)
        assertTrue(m42.ring)
        val m43 = WireCodec.decode(unhex(VECTORS[42])) as WireCodec.Msg.Eraser
        assertEquals(0.5f, m43.size, 0f)
        assertEquals(0, m43.mode)
        assertEquals(false, m43.ring)

        // #45 layers{active:1, list:[老师批注(可见), My Notes(隐藏)]}
        val m45 = WireCodec.decode(unhex(VECTORS[44])) as WireCodec.Msg.Layers
        assertEquals(1, m45.active)
        assertEquals(
            listOf(
                Layer(255, 149, 0, true, "老师批注"),
                Layer(0, 122, 255, false, "My Notes"),
            ),
            m45.list,
        )

        // #49 mode{mode:"lasso"}（第 4 态）
        val m49 = WireCodec.decode(unhex(VECTORS[48])) as WireCodec.Msg.ModeSel
        assertEquals(MODE_LASSO, m49.mode)

        // #57 scratchpads{open:1, list:[P1(推导,dots,页面底图开), P2(空标题,grid,关)]}；bg 线上拆 r/g/b/a
        val m57 = WireCodec.decode(unhex(VECTORS[56])) as WireCodec.Msg.ScratchPads
        assertEquals(1, m57.open)
        assertEquals(
            listOf(
                WireCodec.ScratchPadEntry(
                    "P1", "推导", 3, 0.25f, 0.5f, 255, 255, 255, 1.0f, WireCodec.PATTERN_DOTS,
                    showPage = true,
                ),
                WireCodec.ScratchPadEntry(
                    "P2", "", 0, 0.5f, 0.125f, 250, 248, 240, 1.0f, WireCodec.PATTERN_GRID,
                    showPage = false,
                ),
            ),
            m57.list,
        )

        // #58 scratchpads{open:-1(线上 0xFFFF), list:[]}
        val m58 = WireCodec.decode(unhex(VECTORS[57])) as WireCodec.Msg.ScratchPads
        assertEquals(-1, m58.open)
        assertEquals(0, m58.list.size)

        // #59 scratchStrokes{ackRel:7, 1 条无 page 的笔迹}；pts 是画布坐标（可负无界）
        val m59 = WireCodec.decode(unhex(VECTORS[58])) as WireCodec.Msg.ScratchStrokes
        assertEquals(7L, m59.ackRel)
        assertEquals(1, m59.list.size)
        val s59 = m59.list[0]
        assertEquals(0L, s59.page)
        assertEquals(Pen(20, 20, 20, 1.0f, 10f, 3), s59.pen)
        assertEquals(listOf(Pt3(-120.5f, 64.25f, 0.5f), Pt3(512.0f, -8.125f, 1.0f)), s59.pts)

        // #65 radial{open, page:2, cx:0.5, cy:0.5, highlight:3, items:[pen, scratchAdd, textNote]}——
        // kind≠0 的项 pen 字段是 10 字节占位 0，照旧读掉
        val m65 = WireCodec.decode(unhex(VECTORS[64])) as WireCodec.Msg.Radial
        assertTrue(m65.open)
        assertEquals(2L, m65.page)
        assertEquals(0.5f, m65.cx, 0f)
        assertEquals(0.5f, m65.cy, 0f)
        assertEquals(3, m65.highlight)
        assertEquals(3, m65.items.size)
        assertEquals(RK_PEN, m65.items[0].kind)
        assertEquals(pen, m65.items[0].pen)
        assertEquals(RK_SCRATCH, m65.items[1].kind)
        assertEquals(RK_TEXT, m65.items[2].kind)
        assertEquals(Pen(0, 0, 0, 1.0f, 0f, 0), m65.items[1].pen)   // 占位 pen 原样读出
        assertEquals(Pen(0, 0, 0, 1.0f, 0f, 0), m65.items[2].pen)

        // #68 noteNew{page:0, nx:0, ny:1.0}
        val m68 = WireCodec.decode(unhex(VECTORS[67])) as WireCodec.Msg.NoteNew
        assertEquals(0L, m68.page)
        assertEquals(0f, m68.nx, 0f)
        assertEquals(1.0f, m68.ny, 0f)

        // #69 noteNew{page:0x12345678, nx:1.0, ny:0}
        val m69 = WireCodec.decode(unhex(VECTORS[68])) as WireCodec.Msg.NoteNew
        assertEquals(0x12345678L, m69.page)
        assertEquals(1.0f, m69.nx, 0f)
        assertEquals(0f, m69.ny, 0f)
    }

    @Test
    fun authOkEmptyPayload() {
        // 兼容旧版空 payload authOK → session/udpPort = 0
        val m = WireCodec.decode(byteArrayOf(WireCodec.OP_AUTH_OK.toByte())) as WireCodec.Msg.AuthOK
        assertEquals(0L, m.session)
        assertEquals(0, m.udpPort)
    }

    @Test
    fun decodeCanvas() {
        // #81~83 canvas（画板模式）：关 / 起步一档 / 跳过几档
        val off = WireCodec.decode(unhex(VECTORS[80])) as WireCodec.Msg.Canvas
        assertEquals(false, off.on)
        assertEquals(0f, off.margin, 0f)

        val one = WireCodec.decode(unhex(VECTORS[81])) as WireCodec.Msg.Canvas
        assertTrue(one.on)
        assertEquals(0.5f, one.margin, 0f)

        val far = WireCodec.decode(unhex(VECTORS[82])) as WireCodec.Msg.Canvas
        assertTrue(far.on)
        assertEquals(2.5f, far.margin, 0f)

        // #84 C→S 形态：本端编出来的请求帧要与向量逐字节相同（margin 恒 0）
        assertEquals(VECTORS[83], hex(WireCodec.encodeCanvas(true)))
    }

    @Test
    fun decodeBoards() {
        // #96 boards{kind:0, current:"", list:[]}
        val b0 = WireCodec.decode(unhex(VECTORS[95])) as WireCodec.Msg.Boards
        assertEquals(WireCodec.BOARD_KIND_PDF, b0.kind)
        assertEquals("", b0.current)
        assertTrue(b0.list.isEmpty())

        // #97 boards{kind:2, current:"B-1", list:[{B-1,极限草稿},{B-2,Untitled}]}
        val b2 = WireCodec.decode(unhex(VECTORS[96])) as WireCodec.Msg.Boards
        assertEquals(WireCodec.BOARD_KIND_BOARD, b2.kind)
        assertEquals("B-1", b2.current)
        assertEquals(
            listOf(WireCodec.BoardEntry("B-1", "极限草稿"), WireCodec.BoardEntry("B-2", "Untitled")),
            b2.list,
        )

        // #98 boards{kind:1, current:"", list:[{B-1,极限草稿}]}
        val b1 = WireCodec.decode(unhex(VECTORS[97])) as WireCodec.Msg.Boards
        assertEquals(WireCodec.BOARD_KIND_MARKDOWN, b1.kind)
        assertEquals("", b1.current)
        assertEquals(listOf(WireCodec.BoardEntry("B-1", "极限草稿")), b1.list)

        // #101 boardImages{list:[]}
        val i0 = WireCodec.decode(unhex(VECTORS[100])) as WireCodec.Msg.BoardImages
        assertTrue(i0.list.isEmpty())

        // #102 boardImages{list:[{I1, abcdef, -120.5, 40.25, 400, 300}]}
        val i1 = WireCodec.decode(unhex(VECTORS[101])) as WireCodec.Msg.BoardImages
        assertEquals(
            listOf(WireCodec.BoardImageEntry("I1", "abcdef", -120.5f, 40.25f, 400f, 300f)),
            i1.list,
        )
    }

    @Test
    fun decodeBoardPages() {
        // #103 boardPages{w:595, h:842, list:[]}（不是分页画板）
        val p0 = WireCodec.decode(unhex(VECTORS[102])) as WireCodec.Msg.BoardPages
        assertEquals(595f, p0.w)
        assertEquals(842f, p0.h)
        assertTrue(p0.list.isEmpty())

        // #104 boardPages{w:595, h:842, list:[{P1,0},{P2,4},{P3,5}]}
        val p3 = WireCodec.decode(unhex(VECTORS[103])) as WireCodec.Msg.BoardPages
        assertEquals(595f, p3.w)
        assertEquals(842f, p3.h)
        assertEquals(
            listOf(
                WireCodec.BoardPageEntry("P1", 0),
                WireCodec.BoardPageEntry("P2", 4),
                WireCodec.BoardPageEntry("P3", 5),
            ),
            p3.list,
        )
    }

    @Test
    fun decodeBoardViewport() {
        // #108 boardViewport{id:"B-1", x:-120.5, y:1688.25, zoom:1.5}
        assertEquals(
            WireCodec.Msg.BoardViewport("B-1", -120.5f, 1688.25f, 1.5f),
            WireCodec.decode(unhex(VECTORS[107])),
        )
        // #109 boardViewport{id:"B-2", x:0, y:0, zoom:0}（没存过）
        assertEquals(
            WireCodec.Msg.BoardViewport("B-2", 0f, 0f, 0f),
            WireCodec.decode(unhex(VECTORS[108])),
        )
    }

    @Test
    fun decodeBoardScroll() {
        // #110 boardScroll{id:"B-1", page:3, frac:0.25, t:123456.5}
        assertEquals(
            WireCodec.Msg.BoardScroll("B-1", 3, 0.25f, 123456.5),
            WireCodec.decode(unhex(VECTORS[109])),
        )
        // #111 boardScroll{id:"B-1", page:0, frac:-0.0625, t:0}（顶上留白）
        assertEquals(
            WireCodec.Msg.BoardScroll("B-1", 0, -0.0625f, 0.0),
            WireCodec.decode(unhex(VECTORS[110])),
        )
    }

    @Test
    fun decodeScratchStrokesAppend() {
        // #112 scratchStrokesAppend：payload 与 #59 scratchStrokes 逐字节相同，只差 opcode 与 append 标记
        val m112 = WireCodec.decode(unhex(VECTORS[111])) as WireCodec.Msg.ScratchStrokes
        val m59 = WireCodec.decode(unhex(VECTORS[58])) as WireCodec.Msg.ScratchStrokes
        assertTrue(m112.append)
        assertTrue(!m59.append)
        assertEquals(m59.copy(append = true), m112)
        assertEquals(VECTORS[58].substring(2), VECTORS[111].substring(2))
    }

    @Test
    fun decodeExercises() {
        // #113 exGroups：四行，含中文名与缩进层级
        val g = WireCodec.decode(unhex(VECTORS[112])) as WireCodec.Msg.ExGroups
        assertEquals(
            listOf(
                com.xvan.unireader.shared.exercise.ExGroup("all", "全部习题", 12, 0),
                com.xvan.unireader.shared.exercise.ExGroup("wrong", "错题本", 3, 0),
                com.xvan.unireader.shared.exercise.ExGroup("wrong:doc:D-1", "高数", 3, 1),
                com.xvan.unireader.shared.exercise.ExGroup("chap:D-1:[\"第二章 导数\"]", "第二章 导数", 5, 1),
            ),
            g.list,
        )
        // #116 exDeck：两道题（上次做错的单选 / 还没答、没答案的多选）
        val d = (WireCodec.decode(unhex(VECTORS[115])) as WireCodec.Msg.ExDeck).view
        assertEquals("doc:D-1", d.scope)
        assertEquals("高数", d.title)
        assertEquals(1, d.filter)
        assertFalse(d.noFilter)
        assertEquals(1, d.index)
        assertEquals(2, d.done)
        assertEquals(1, d.right)
        assertEquals(2, d.cards.size)
        val c0 = d.cards[0]
        assertEquals("E-1", c0.id)
        assertEquals("5", c0.number)
        assertEquals(12, c0.page)
        assertFalse(c0.multiple)
        // flags 11 = 收藏 | 在错题本 | 有出处页
        assertTrue(c0.starred && c0.wrong && c0.hasOriginal && !c0.figure && !c0.agentAnswer)
        assertEquals("第二章 › 2.3", c0.chapter)
        assertEquals("习题 2-3", c0.section)
        assertEquals("设 \$f(x)=x^2\$，则 \$f'(1)=\$", c0.stem)
        assertEquals(listOf("A" to "\$0\$", "B" to "\$1\$", "C" to "\$2\$"), c0.options)
        assertEquals("C", c0.answer)
        assertEquals("求导", c0.explanation)
        assertEquals(com.xvan.unireader.shared.exercise.ExShown.PRACTICED, c0.shown)
        assertEquals("B", c0.chosen)
        assertEquals(com.xvan.unireader.shared.exercise.ExJudge.WRONG, c0.correct)
        assertEquals(1760000000000L, c0.lastAt)
        assertEquals(3, c0.tries)
        assertEquals(1, c0.rights)
        assertEquals("A", c0.marked)
        assertEquals(com.xvan.unireader.shared.exercise.ExJudge.WRONG, c0.markedCorrect)
        val c1 = d.cards[1]
        assertTrue(c1.multiple && c1.agentAnswer && !c1.hasOriginal)   // flags 16 = 答案是 Agent 推算的
        assertEquals(0, c1.page)
        assertEquals(com.xvan.unireader.shared.exercise.ExShown.NONE, c1.shown)
        assertEquals("", c1.answer)
        // #117 exDeck 空（Mac 说这一组开不了了）
        val e = (WireCodec.decode(unhex(VECTORS[116])) as WireCodec.Msg.ExDeck).view
        assertEquals("", e.scope)
        assertTrue(e.cards.isEmpty())
        // #121 exDeck 尾部 noFilter = 1：错题本那一支，顶栏不显示「只看没做过」
        val f = unhex(VECTORS[120])
        val w = (WireCodec.decode(f) as WireCodec.Msg.ExDeck).view
        assertEquals("wrong:doc:D-1", w.scope)
        assertEquals("错题本 · 高数", w.title)
        assertTrue(w.noFilter && w.cards.isEmpty())
        // 老 Mac 发的帧没有这个尾部字节：照样解得出，按「有」处理
        val old = (WireCodec.decode(f.copyOf(f.size - 1)) as WireCodec.Msg.ExDeck).view
        assertEquals("wrong:doc:D-1", old.scope)
        assertFalse(old.noFilter)
        // #118 exIndex
        assertEquals(WireCodec.Msg.ExIndex("wrong", 7), WireCodec.decode(unhex(VECTORS[117])))
        // #113 那四行没有尾部（老 Mac）：done 全是 null（只显示题数）
        assertTrue(g.list.all { it.done == null })
        // #122 exGroups 尾部 done（2026-11-02）：每组做过几道
        val gd = unhex(VECTORS[121])
        val gl = (WireCodec.decode(gd) as WireCodec.Msg.ExGroups).list
        assertEquals(listOf("all", "wrong", "chap:D-1:[\"第二章 导数\"]"), gl.map { it.key })
        assertEquals(listOf(12, 3, 5), gl.map { it.count })
        assertEquals(listOf<Int?>(5, 3, 0), gl.map { it.done })
        // 砍掉尾部（3 × u16）= 老 Mac 的帧：照样解得出，done 全 null
        val gOld = (WireCodec.decode(gd.copyOf(gd.size - 6)) as WireCodec.Msg.ExGroups).list
        assertEquals(3, gOld.size)
        assertTrue(gOld.all { it.done == null })
        // 0xFFFF = 这一行不显示进度（错题本那一支）
        val gNone = gd.copyOf().also { it[it.size - 4] = 0xff.toByte(); it[it.size - 3] = 0xff.toByte() }
        assertEquals(listOf<Int?>(5, null, 0), (WireCodec.decode(gNone) as WireCodec.Msg.ExGroups).list.map { it.done })
    }

    @Test
    fun decodeMdNote() {
        // #123 mdNote：正文一段 + 一张图
        val m = WireCodec.decode(unhex(VECTORS[122])) as WireCodec.Msg.MdNote
        assertEquals("workspace:数学/极限.md", m.key)
        assertEquals("极限", m.title)
        assertEquals("# 极限\n![[图.png]]\n", m.text)
        assertEquals(mapOf("图.png" to "ab12"), m.images)
        // #124 空笔记
        val e = WireCodec.decode(unhex(VECTORS[123])) as WireCodec.Msg.MdNote
        assertEquals("", e.key)
        assertEquals("", e.text)
        assertTrue(e.images.isEmpty())
        // 截断 = 整帧丢弃
        assertNull(WireCodec.decode(unhex(VECTORS[122]).let { it.copyOf(it.size - 3) }))
    }

    @Test
    fun decodeMarks() {
        // #125 一条下划线高亮 + 一条两行的选区批注
        val m = WireCodec.decode(unhex(VECTORS[124])) as WireCodec.Msg.Marks
        assertEquals(2, m.list.size)
        val h = m.list[0]
        assertEquals("H-1", h.id)
        assertEquals(0, h.kind)
        assertEquals(3L, h.page)
        assertEquals(listOf(255, 214, 40), listOf(h.r, h.g, h.b))
        assertEquals(1, h.style)
        assertEquals(1, h.rects.size)
        assertEquals(0.125f, h.rects[0][0])
        assertEquals(0.03125f, h.rects[0][3])
        val n = m.list[1]
        assertEquals("N-1", n.id)
        assertEquals(1, n.kind)
        assertEquals(0L, n.page)
        assertEquals(0, n.style)
        assertEquals(2, n.rects.size)
        assertEquals(0.1f, n.rects[1][0])
        assertEquals(0.15f, n.rects[1][2])
        // #126 空
        assertTrue((WireCodec.decode(unhex(VECTORS[125])) as WireCodec.Msg.Marks).list.isEmpty())
        // 截断 = 整帧丢弃
        assertNull(WireCodec.decode(unhex(VECTORS[124]).let { it.copyOf(it.size - 3) }))
    }

    @Test
    fun decodeNotesTail() {
        // #127 列表之后的尾部：aw / ah / typeId / r,g,b / icon
        val full = unhex(VECTORS[126])
        val m = WireCodec.decode(full) as WireCodec.Msg.Notes
        assertEquals(2, m.list.size)
        val a = m.list[0]
        assertEquals("N-1", a.id)
        assertEquals(2L, a.page)
        assertEquals("批注", a.text)
        assertEquals(0.5f, a.aw, 0f)                                        // 选区注解：图钉挪到行末右侧
        assertEquals("0A1B2C3D-0000-0000-0000-000000000001", a.typeId)
        val b = m.list[1]
        assertEquals(TextNote("n2", 3, 0.125f, 0.75f, "点", NOTE_HOVER), b)  // 点注解：aw 0、没有类型
        assertEquals(
            mapOf("0A1B2C3D-0000-0000-0000-000000000001" to NoteLook(255, 59, 48, "exclamationmark.triangle")),
            m.types,
        )
        // 老 Mac 的帧（没有尾部）：同一份列表、aw 0、没有类型。尾部前面那段 = #80 那种老格式的字节，
        // 旧平板读完 n 条就停 —— 新 Mac 配旧平板不错位
        val tailLen = 2 * (4 + 4 + 2 + 3 + 2) + 36 + 24                     // 两条定长部分 + typeId 36 字节 + icon 24 字节
        val old = WireCodec.decode(full.copyOf(full.size - tailLen)) as WireCodec.Msg.Notes
        assertEquals(listOf("N-1", "n2"), old.list.map { it.id })
        assertTrue(old.list.all { it.aw == 0f && it.typeId == null })
        assertTrue(old.types.isEmpty())
        // 尾部残缺：整段不认，不连累列表
        val cut = WireCodec.decode(full.copyOf(full.size - 1)) as WireCodec.Msg.Notes
        assertEquals(2, cut.list.size)
        assertTrue(cut.list.all { it.aw == 0f && it.typeId == null })
        assertTrue(cut.types.isEmpty())
    }

    /** 行号即凭据：表长变了说明上游 canonical 表动过，先核对再改这里（往中间插会整套错位） */
    @Test
    fun vectorTableSize() {
        assertEquals(127, VECTORS.size)
    }

    @Test
    fun badFramesReturnNull() {
        assertNull(WireCodec.decode(ByteArray(0)))                 // 空
        assertNull(WireCodec.decode(unhex("ff")))                  // 未知 opcode
        assertNull(WireCodec.decode(unhex("42")))                  // ink 截断（缺 phase）
        assertNull(WireCodec.decode(unhex("400100")))              // scroll 截断
        assertNull(WireCodec.decode(unhex("01ffff")))              // auth: str 长度越界
    }

    companion object {
        /** spike/wire-vectors-swift.txt 原样 127 行（只在末尾追加，行号即 canonical 表序号） */
        val VECTORS = listOf(
            "010600616263313233",
            "02000000000000",
            "02785634124422",
            "03",
            "1000008056febc7842",
            "1100008056febc7842",
            "1200002842",
            "20040031413242",
            "2101",
            "2201",
            "230300",
            "300500000002000000640000000000194400004644",
            "3101004801004802000000000019440000464400c0144400805244",
            "32030000000000003f0700000000",
            "32030000000000803e0000000001",
            "3300010061020001006102005431020057310100620600e6a087e9a2980900e58685e8a686e79b96",
            "3401000200185ad20000003f0000004100ffd6280000803e0000b04102",
            "35",
            "360000000001000000010000001414140000803f000020410302000000003f0000803e0000003f0000403f0000003e0000803f",
            "40020000000000003f000000000024fe40",
            "4101010000000000003f0000803e",
            "4102",
            "420000000000185ad20000003f000000410001000000003f0000003f0000003f00",
            "420102000000803e0000403f0000003f0000003f0000003f0000803f",
            "4202",
            "43010100000002000000003f0000003f0000803e0000803e",
            "4302",
            "44000200000001000000003f0000003f",
            "440101000000803e0000803e",
            "4402",
            "5003000100000002000000005ed0b2",
            "3700",
            "3701040000000000003f0000803e0200030000185ad20000003f0000004100010000000000803f0000000000020000000000803f0000000000",
            "3701000000000000803e0000403fffff0000",
            "4500008044",
            "3800",
            "3801030000000000003f0000803e",
            "2402006e3100020000000000003f0000803e0600e689b9e6b3a800",
            "2402006e3101020000000000003f0000803e000000",
            "39020002006e31000000000000003f0000003f050068656c6c6f0002006e32030000000000803e0000403f0600e7ac94e8aeb000",
            "2501000200185ad20000003f0000004100ffd6280000803e0000b04102",
            "460ad7a33c0101",
            "460000003f0000",
            "420000000000185ad20000003f000000410001000000003f0000003f0000003f01",
            "3a01000200ff9500010c00e88081e5b888e689b9e6b3a8007aff0008004d79204e6f746573",
            "260100",
            "27000000",
            "28",
            "2203",
            "4702000000cdcc4c3e9a99993e9a99193f0000003fcdcccc3dcdcc4cbd",
            "292a000000",
            "367856341201000000010000001414140000803f000020410302000000003f0000803e0000003f0000403f0000003e0000803f",
            "2a0600443145324633",
            "3b0600e99885e8afbb0200020041311b00e6b7b1e585a5e79086e8a7a3e8aea1e7ae97e69cbae7b3bbe7bb9f010200423204005349435000",
            "3c06006162633132330300000100000000000000000900e7acace4b880e7aba00101040000000000803e0a00312e3120e5bc95e8a880000000000000000000000900e59d8fe4b9a6e7adbe",
            "29070000000000003f",
            "3d01000200020050310600e68ea8e5afbc030000000000803e0000003fffffff0000803f0101020050320000000000000000003f0000003efaf8f00000803f0200",
            "3dffff0000",
            "3e07000000010000001414140000803f000020410302000000f1c2008080420000003f00000044000002c10000803f",
            "2b0200",
            "2bffff",
            "2c050000000000403f0000803e",
            "2d0100f6ecd60000803f02",
            "2d0000ffffff0000803f00",
            "3701020000000000003f0000003f0300030000185ad20000003f0000004100030000000000803f0000000000040000000000803f0000000000",
            "2e0000000000000000803f",
            "2effff0000803f00000000",
            "3f00000000000000000000803f",
            "3f785634120000803f00000000",
            "2f000001",
            "2fffff00",
            "480000",
            "48ffff",
            "4903001100e7acace4b889e5bca0c2b7e68ea8e5afbc",
            "4900000000",
            "4702000000cdcc4c3e9a99993e9a99193f0000003fcdcccc3dcdcc4cbd0300cdcc4c3e9a99993e9a99193f9a99993ecdcccc3e0000003f",
            "4a01000000cdcc4c3e9a99993e9a99193f0000003fcdcc4c3e9a99993e0000c03f0000403f",
            "4a01000000cdcc4c3e9a99993e9a99193f0000003fcdcc4c3e9a99993e0000c03f0000403f0400cdcc4c3e9a99993e9a99193f9a99993e9a99193f0000003fcdcc4c3e0000003f",
            "2402006e3300010000000000803e0000003f0600e682ace6b5ae01",
            "39020002006e31000000000000003f0000003f050068656c6c6f0202006e32030000000000803e0000403f0600e7ac94e8aeb001",
            // #81~83 canvas（0x4B，S→C）：u8 on · f32 margin
            "4b0000000000",
            "4b010000003f",
            "4b0100002040",
            // #84 canvas 的 C→S 形态（只有 on 有意义，margin 恒 0）
            "4b0100000000",
            // #85 strokesAppend（0x4C）：与 #52 的 strokes 除首字节外**逐字节相同**
            "4c7856341201000000010000001414140000803f000020410302000000003f0000803e" +
                "0000003f0000403f0000003e0000803f",
            // #86~#90 书签（`../docs/REQUIREMENTS.md §1.9`）：bookmarks(0x4D) 空表 / 两条；
            // bookmarkEdit(0x4E) add / rename / delete
            "4d020048310000",
            "4d0200483102000200423100000000000000000600e5bc80e5a4b402004232290000000000003f" +
                "0f00e8af81e6988ee8bf99e4b880e6ada5",
            "4e0002004233070000000000803e0a00e5ae9ae7908620332e32",
            "4e010200423300000000000000000900e694b9e4ba86e5908d",
            "4e020200423300000000000000000000",
            // #91~#92 undo（0x4F）：撤销 / 重做（栈在 Mac，本端只发意图）
            "4f00",
            "4f01",
            // #93~#95 clip（0x51）：copy 带选区多边形 / cut / paste 带落点
            "51000300000000000000000000000300cdcccc3dcdcc4c3e9a99993ecdcccc3e0000003f9a99193f",
            "5101000000000000000000000000",
            "5102290000000000803e0000403f",
            // #96~#102 画板笔记（v16，`../docs/PROTOCOL.md §4.8`）：boards(0x52) 三态 / boardOpen(0x53) /
            // boardAdd(0x54) / boardImages(0x55) 空表 / 一张
            "520000000000",
            "52020300422d3102000300422d310c00e69e81e99990e88d89e7a8bf0300422d320800556e7469746c6564",
            "5201000001000300422d310c00e69e81e99990e88d89e7a8bf",
            "530300422d32",
            "54",
            "550000",
            "5501000200493106006162636465660000f1c2000021420000c84300009643",
            // #103~#107 分页画板（v17，`../docs/BOARD-NOTE-PLAN.md §9.5`）：boardPages(0x56) 空 / 三页；
            // boardPageAdd(0x57)；boardPageTemplate(0x58)；boardAdd(0x54) 带分页尾部
            "5600c01444008052440000",
            "5600c01444008052440300020050310002005032040200503305",
            "570100",
            "58020001",
            "54010080524400c01444040a00",
            // #108~#109 画板视口（v19，`../docs/BOARD-NOTE-PLAN.md §10.1`）：boardViewport(0x5B) 存过的 / 没存过
            "5b0300422d310000f1c20008d3440000c03f",
            "5b0300422d32000000000000000000000000",
            // #110~#111 分页画板同步滚动（`../docs/PROTOCOL.md §4.8`）：boardScroll(0x5C) 页中 / 顶上留白
            "5c0300422d31030000000000803e000000000824fe40",
            "5c0300422d3100000000000080bd0000000000000000",
            // #112 草稿纸 / 画板笔迹追加（`../docs/PROTOCOL.md §4.4`）：scratchStrokesAppend(0x5D)，与 #59 同一份 list
            "5d07000000010000001414140000803f000020410302000000f1c2008080420000003f00000044000002c10000803f",
            // #113~#120 习题（`../docs/PROTOCOL.md §4.9`）：exGroups(0x5E) / exOpen(0x5F) 一章、关掉 /
            // exDeck(0x60) 两道题（只看没做过）、空 / exIndex(0x61) / exAct(0x62) 交卷、重做
            // （2026-10-11 起 exDeck 尾部多一个 noFilter 字节：#116 / #117 末尾的 00）
            "5e04000300616c6c0c00e585a8e983a8e4b9a0e9a2980c0000050077726f6e670900e99499e9a298e69cac0300000d00" +
                "77726f6e673a646f633a442d310600e9ab98e695b00300011d00636861703a442d313a5b22e7acace4ba8ce7aba020" +
                "e5afbce695b0225d1000e7acace4ba8ce7aba020e5afbce695b0050001",
            "5f1d00636861703a442d313a5b22e7acace4ba8ce7aba020e5afbce695b0225d",
            "5f0000",
            "600700646f633a442d310600e9ab98e695b00101000200010002000300452d310100350c000000000b1100e7acace4ba8c" +
                "e7aba020e280ba20322e330a00e4b9a0e9a29820322d331d00e8aebe2024662878293d785e3224efbc8ce5889920246627" +
                "2831293d24030100410300243024010042030024312401004303002432240100430600e6b182e5afbc020100420200000" +
                "0cc829c794203000100010041020300452d320000000000000110000000000600e5a49ae98089020100410300e794b201" +
                "00420300e4b999000000000000000000000000000000000000000000000000",
            "600000000000000000000000000000",
            "61050077726f6e670700",
            "620700646f633a442d31000300452d3102004143681000000000",
            "6207007374617272656403000000000200000002000300452d310300452d32",
            // #121 exDeck 尾部 noFilter = 1（错题本那一支没有「只看没做过」，2026-10-11）
            "600d0077726f6e673a646f633a442d311300e99499e9a298e69cac20c2b720e9ab98e695b000000000000000000001",
            // #122 exGroups 尾部 done（每组做过几道，2026-11-02）
            "5e03000300616c6c0c00e585a8e983a8e4b9a0e9a2980c0000050077726f6e670900e99499e9a298e69cac0300001d00636861703a442d313a5b22e7acace4ba8ce7aba020e5afbce695b0225d1000e7acace4ba8ce7aba020e5afbce695b0050001050003000000",
            // #123~#124 Markdown 笔记阅读（`../docs/PROTOCOL.md §4.10`）：mdNote(0x63) 正文 + 一张图 / 空笔记
            "631a00776f726b73706163653ae695b0e5ada62fe69e81e999902e6d640600e69e81e99990010016002320e69e81e999900a215b5be59bbe2e706e675d5d0a01000700e59bbe2e706e67040061623132",
            "630000000000000000",
            // #125~#126 高亮 / 选区批注标记（`../docs/PROTOCOL.md §4.11`）：marks(0x64) 一条下划线高亮 + 一条两行批注 / 空
            "6402000300482d310003000000ffd6280101000000003e0000803e0000003f0000003d03004e2d310100000000ffd126000200cdcccc3dcdcc4c3e9a99993e0ad7a33ccdcccc3d0000803e9a99193e0ad7a33c",
            "640000",
            // #127 notes 尾部（2026-12-01，`../docs/PROTOCOL.md §4.2`）：有类型的选区批注 + 没类型的点注解
            "39020003004e2d31020000000000803e0000003f0600e689b9e6b3a80002006e32030000000000003e0000403f0300e782b9010000003f0000803d240030413142324333442d303030302d303030302d303030302d303030303030303030303031ff3b3018006578636c616d6174696f6e6d61726b2e747269616e676c65000000000000000000000000000000",
        )
    }
}
