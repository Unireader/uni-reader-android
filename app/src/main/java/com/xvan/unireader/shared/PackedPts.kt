package com.xvan.unireader.shared

/**
 * 一条笔迹的点集，连续存在一个 `FloatArray` 里（x, y, p 交错，`data.size == 3 × size`）。
 * 对外仍是 `List<Pt3>`：现有代码一行不改照常能用（取一个点临时建一个 [Pt3]，用完即弃）；
 * 热路径（包围盒、比对、渲染）判 `is PackedPts` 后直接读 [x] / [y] / [p]，不建对象。
 *
 * 为什么：9400 条 / 58 万点的画板，每点一个 [Pt3] 对象 ≈ 28 字节、打开时要逐个新建、每次回收内存都要逐个过一遍；
 * 连续存只要 12 字节 / 点，从库里读时整块拷进来（`../docs/PACKED-POINTS-PLAN.md`）。
 *
 * 🔴 只读：建好后不许改 [data]（[hashCode] 缓存在里面，多处按内容比对）。
 * 🔴 [equals] / [hashCode] 与「同样内容的 `ArrayList<Pt3>`」完全一致（`List` 契约 + [Pt3] data class 的算法），
 * 两种点集混在一起比（模式2 解码出的普通列表 / 本地新写的笔）结果不变。
 */
class PackedPts(private val data: FloatArray) : AbstractList<Pt3>(), RandomAccess {
    init {
        require(data.size % 3 == 0) { "PackedPts: 长度 ${data.size} 不是 3 的倍数" }
    }

    override val size: Int get() = data.size / 3

    override fun get(index: Int): Pt3 {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index=$index size=$size")
        val k = index * 3
        return Pt3(data[k], data[k + 1], data[k + 2])
    }

    /** 底下那串数（只读，别改；编码 / 整块拷贝用） */
    fun raw(): FloatArray = data

    fun x(i: Int): Float = data[i * 3]
    fun y(i: Int): Float = data[i * 3 + 1]
    fun p(i: Int): Float = data[i * 3 + 2]

    private var hash = 0
    private var hashed = false

    override fun hashCode(): Int {
        if (hashed) return hash
        // 照 List.hashCode：h = 31·h + e.hashCode()；e = Pt3(x, y, p) 的 data class 哈希 = (x·31 + y)·31 + p
        var h = 1
        var k = 0
        while (k < data.size) {
            val e = (data[k].hashCode() * 31 + data[k + 1].hashCode()) * 31 + data[k + 2].hashCode()
            h = 31 * h + e
            k += 3
        }
        hash = h
        hashed = true
        return h
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is PackedPts) {
            if (other.data.size != data.size) return false
            if (hashed && other.hashed && hash != other.hash) return false
            // 同 data class 里 Float 的比法（compare == 0：NaN 等于 NaN、0.0 不等于 -0.0）
            for (k in data.indices) if (data[k].compareTo(other.data[k]) != 0) return false
            return true
        }
        return super.equals(other)
    }

    companion object {
        /** 平移（画布坐标不夹取，同 `ScratchCanvas.movedStroke` 原来的算法），结果是新的 [PackedPts] */
        fun translated(pts: List<Pt3>, dx: Float, dy: Float): PackedPts {
            val src = of(pts).data
            val d = FloatArray(src.size)
            var k = 0
            while (k < d.size) { d[k] = src[k] + dx; d[k + 1] = src[k + 1] + dy; d[k + 2] = src[k + 2]; k += 3 }
            return PackedPts(d)
        }

        /** 绕 (ax, ay) 按轴缩放 `(p − a) × s + a`（画布坐标不夹取，同 `ScratchCanvas.scaledStroke` 原来的算法） */
        fun scaled(pts: List<Pt3>, ax: Float, ay: Float, sx: Float, sy: Float): PackedPts {
            val src = of(pts).data
            val d = FloatArray(src.size)
            var k = 0
            while (k < d.size) {
                d[k] = ax + (src[k] - ax) * sx
                d[k + 1] = ay + (src[k + 1] - ay) * sy
                d[k + 2] = src[k + 2]
                k += 3
            }
            return PackedPts(d)
        }

        /** 第 [from] 到 [to]（不含）个点另成一份 */
        fun slice(pts: PackedPts, from: Int, to: Int): PackedPts = PackedPts(pts.data.copyOfRange(from * 3, to * 3))

        /** 普通点列表 → [PackedPts]（已是就原样返回） */
        fun of(pts: List<Pt3>): PackedPts {
            if (pts is PackedPts) return pts
            val d = FloatArray(pts.size * 3)
            var k = 0
            for (q in pts) { d[k] = q.x; d[k + 1] = q.y; d[k + 2] = q.p; k += 3 }
            return PackedPts(d)
        }
    }
}
