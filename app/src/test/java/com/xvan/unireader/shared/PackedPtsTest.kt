package com.xvan.unireader.shared

import com.xvan.unireader.local.store.InkPointsBlob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PackedPts 与同样内容的 ArrayList<Pt3> 必须比较相等、哈希相同（`../docs/PACKED-POINTS-PLAN.md`） */
class PackedPtsTest {
    private val sample = listOf(Pt3(1f, 2f, 0.5f), Pt3(-3.25f, 4f, 1f), Pt3(0f, -0f, Float.NaN))

    @Test fun 与普通列表互相相等且哈希一致() {
        val packed = PackedPts.of(sample)
        val list = ArrayList(sample)
        assertEquals(list, packed)
        assertEquals(packed, list)
        assertEquals(list.hashCode(), packed.hashCode())
        assertEquals(packed, PackedPts.of(ArrayList(sample)))
        // Stroke（data class）整体也一样
        val pen = Pen(1, 2, 3, 1f, 2f, 0)
        assertEquals(Stroke(0, pen, list, "A"), Stroke(0, pen, packed, "A"))
        assertEquals(Stroke(0, pen, list, "A").hashCode(), Stroke(0, pen, packed, "A").hashCode())
    }

    @Test fun 内容不同就不相等() {
        val a = PackedPts.of(sample)
        val b = PackedPts.of(sample.dropLast(1) + Pt3(0f, 0f, Float.NaN))   // -0 换成 0：data class 里也不相等
        assertNotEquals(a, b)
        assertNotEquals(ArrayList(sample), b)
        assertNotEquals(a, PackedPts.of(sample.dropLast(1)))
    }

    @Test fun 取点与迭代() {
        val p = PackedPts.of(sample)
        assertEquals(3, p.size)
        assertEquals(Pt3(-3.25f, 4f, 1f), p[1])
        assertEquals(-3.25f, p.x(1)); assertEquals(4f, p.y(1)); assertEquals(1f, p.p(1))
        assertEquals(sample, p.toList())
        assertTrue(p.map { it.x }.first() == 1f)
    }

    @Test fun 二进制解码出PackedPts内容不变() {
        val blob = InkPointsBlob.encode(sample)
        val d = InkPointsBlob.decode(blob)!!
        assertTrue(d is PackedPts)
        assertEquals(sample, d)
        // 编码 PackedPts 与编码普通列表逐字节相同
        assertTrue(blob.contentEquals(InkPointsBlob.encode(d)))
        val shifted = InkPointsBlob.decode(blob, 10f, -5f)!!
        assertEquals(sample.map { Pt3(it.x + 10f, it.y - 5f, it.p) }, shifted)
    }

    private fun randomPts(n: Int, seed: Long): List<Pt3> {
        val r = java.util.Random(seed)
        return List(n) { Pt3(r.nextFloat() * 200f - 100f, r.nextFloat() * 200f - 100f, r.nextFloat()) }
    }

    @Test fun 平移缩放与原算法逐点相同() {
        val pts = randomPts(500, 7)
        assertEquals(pts.map { Pt3(it.x + 3.5f, it.y - 2f, it.p) }, PackedPts.translated(PackedPts.of(pts), 3.5f, -2f))
        assertEquals(pts.map { Pt3(it.x + 3.5f, it.y - 2f, it.p) }, PackedPts.translated(pts, 3.5f, -2f))
        val (ax, ay, sx, sy) = listOf(10f, -4f, 1.7f, 0.6f)
        assertEquals(
            pts.map { Pt3(ax + (it.x - ax) * sx, ay + (it.y - ay) * sy, it.p) },
            PackedPts.scaled(PackedPts.of(pts), ax, ay, sx, sy),
        )
    }

    @Test fun 局部擦除切段与普通列表结果相同() {
        val pen = Pen(0, 0, 0, 1f, 2f, 0)
        for (seed in 1L..30L) {
            val pts = randomPts(80, seed)
            val r = java.util.Random(seed * 31)
            val cx = r.nextFloat() * 200f - 100f
            val cy = r.nextFloat() * 200f - 100f
            val r2 = 900f
            val plain = InkEdit.splitStroke(Stroke(0, pen, ArrayList(pts), "ID"), cx, cy, 0, r2)
            val src = Stroke(0, pen, PackedPts.of(pts), "ID")
            val packed = InkEdit.splitStroke(src, cx, cy, 0, r2)
            assertEquals("seed=$seed", plain, packed)
            if (packed.size == 1 && packed[0].pts.size == pts.size) assertTrue(packed[0] === src)   // 没擦到原样返回
            for (st in packed) assertTrue(st.pts is PackedPts)
        }
    }
}
