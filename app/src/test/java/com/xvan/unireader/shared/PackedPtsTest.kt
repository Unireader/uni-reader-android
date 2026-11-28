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
}
