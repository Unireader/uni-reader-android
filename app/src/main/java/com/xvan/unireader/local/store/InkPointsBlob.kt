package com.xvan.unireader.local.store

import com.xvan.unireader.shared.PackedPts
import com.xvan.unireader.shared.Pt3
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 笔迹点集的二进制形态（schema v18，`../docs/BINARY-INK-PLAN.md §2`）：`note.points` / `board_item.points` 列。
 *
 * 格式：`u8 版本 = 1` + n ×（`f32 x` `f32 y` `f32 z`），**小端**；n = (长度 − 1) / 12。
 * 坐标系与 payload 里的 JSON `points` 完全相同，只换编码。
 * **两端契约**：Mac `Sources/Store/InkPointsBlob.swift` 同一份，跨端向量 `../spike/ink-blob-vectors.txt`
 * （本端 `InkPointsBlobTest` 与 Mac `spike/ink-blob-test.swift` 各读一遍，逐字节比）。
 */
object InkPointsBlob {
    const val VERSION: Byte = 1

    fun encode(pts: List<Pt3>): ByteArray {
        val b = ByteBuffer.allocate(1 + pts.size * 12).order(ByteOrder.LITTLE_ENDIAN)
        b.put(VERSION)
        if (pts is PackedPts) {
            for (f in pts.raw()) b.putFloat(f)
        } else {
            for (p in pts) { b.putFloat(p.x); b.putFloat(p.y); b.putFloat(p.p) }
        }
        return b.array()
    }

    /** 版本不认识 / 长度对不上 / 空 → null（调用方按「没有二进制」处理，退回 JSON） */
    fun decode(d: ByteArray?): List<Pt3>? {
        if (d == null || d.isEmpty() || (d.size - 1) % 12 != 0 || d[0] != VERSION) return null
        val n = (d.size - 1) / 12
        val b = ByteBuffer.wrap(d, 1, d.size - 1).order(ByteOrder.LITTLE_ENDIAN)
        // 整块解成一串 float（不再逐点建 Pt3 对象，`../docs/PACKED-POINTS-PLAN.md`）
        val f = FloatArray(n * 3)
        b.asFloatBuffer().get(f)
        return PackedPts(f)
    }

    /** 同 [decode]，解的时候顺手加上偏移（分页画板：页内坐标 → 画布坐标，省掉再 map 一遍的 57 万个对象） */
    fun decode(d: ByteArray?, dx: Float, dy: Float): List<Pt3>? {
        if (d == null || d.isEmpty() || (d.size - 1) % 12 != 0 || d[0] != VERSION) return null
        val n = (d.size - 1) / 12
        val b = ByteBuffer.wrap(d, 1, d.size - 1).order(ByteOrder.LITTLE_ENDIAN)
        val f = FloatArray(n * 3)
        b.asFloatBuffer().get(f)
        var k = 0
        while (k < f.size) { f[k] += dx; f[k + 1] += dy; k += 3 }
        return PackedPts(f)
    }
}
