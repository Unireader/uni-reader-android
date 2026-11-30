package com.xvan.unireader.shared.anim

import kotlin.math.abs

/*
 * 套件第六批（会旋转的查找树）：bst、avl、rbt。
 * 逐行照抄 Mac `Sources/Anim/AnimKits6.swift`——生成的每一行文字、说明的中英两份都要逐字相同（`AnimVectorsTest`）。
 * 套件里自带一份二叉树模型，按算法推演，同时写出对应的 anim 动作，模型与画面一一对应。
 */
internal object AnimKits6 {
    val NAMES = listOf("bst", "avl", "rbt")

    fun generate(name: String, a: AnimKits.Args, L: AnimKits.Words): AnimKits.Kit? = when (name) {
        "bst", "avl", "rbt" -> searchTreeKit(name, a, L)
        else -> null
    }

    private fun q(s: String) = AnimKits.q(s)

    private fun choice(a: AnimKits.Args, k: String, options: List<String>, d: String): String {
        val v = a.string(k)?.lowercase() ?: return d
        if (v !in options) throw AnimParseError("$k= takes ${options.joinToString(" / ")}")
        return v
    }

    // —— 模型 ——

    class BNode(var key: Int) {
        var left: BNode? = null
        var right: BNode? = null
        var red = false
    }

    class BTree {
        var root: BNode? = null

        fun find(k: Int): BNode? {
            var n = root
            while (n != null) { if (k == n.key) return n; n = if (k < n.key) n.left else n.right }
            return null
        }

        fun parent(x: BNode): BNode? {
            var n = root
            var p: BNode? = null
            while (n != null && n !== x) { p = n; n = if (x.key < n.key) n.left else n.right }
            return if (n == null) null else p
        }

        fun height(n: BNode?): Int = if (n == null) 0 else 1 + maxOf(height(n.left), height(n.right))
        fun bf(n: BNode): Int = height(n.left) - height(n.right)

        fun inorder(): List<BNode> {
            val out = ArrayList<BNode>()
            fun walk(n: BNode?) { if (n == null) return; walk(n.left); out.add(n); walk(n.right) }
            walk(root)
            return out
        }

        /** 把 [old] 在父结点（或根）上的位置换成 [new]。 */
        fun replace(old: BNode, new: BNode?) {
            val p = parent(old)
            if (p != null) {
                if (p.left === old) p.left = new else p.right = new
            } else {
                root = new
            }
        }

        /** 左旋：右孩子 y 上来，y 的左子树挂到 x 的右边。返回 y。 */
        fun rotateLeft(x: BNode): BNode {
            val y = x.right!!
            replace(x, y)
            x.right = y.left
            y.left = x
            return y
        }

        fun rotateRight(x: BNode): BNode {
            val y = x.left!!
            replace(x, y)
            x.left = y.right
            y.right = x
            return y
        }

        /** 二叉排序树插入：返回比较路径（不含新结点）与新结点。 */
        fun insert(k: Int): Pair<List<BNode>, BNode> {
            val node = BNode(k)
            val path = ArrayList<BNode>()
            var n = root
            while (n != null) { path.add(n); n = if (k < n.key) n.left else n.right }
            val p = path.lastOrNull()
            if (p != null) { if (k < p.key) p.left = node else p.right = node } else root = node
            return path to node
        }

        fun decl(): String? {
            fun d(n: BNode): String {
                if (n.left == null && n.right == null) return "${n.key}"
                return "(${n.key} " + (n.left?.let { d(it) } ?: "_") + (n.right?.let { " " + d(it) } ?: "") + ")"
            }
            return root?.let { d(it) }
        }
    }

    // —— 套件 ——

    private fun searchTreeKit(kind: String, a: AnimKits.Args, L: AnimKits.Words): AnimKits.Kit {
        val usage = when (kind) {
            "avl" -> "usage: kit avl insert=[50, 30, 40] [delete=[…]] [init=[…]] [replace=succ|pred]"
            "rbt" -> "usage: kit rbt insert=[10, 20, 30] [init=[…]]"
            else -> "usage: kit bst insert=[50, 30, 70] [delete=[…]] [init=[…]] [replace=succ|pred]"
        }
        fun ints(k: String): List<Int> {
            val s = a.string(k) ?: return emptyList()
            val out = ArrayList<Int>()
            for (part in s.trim('[', ']').split(",")) {
                val t = part.trimWs()
                if (t.isEmpty()) continue
                val v = t.toIntOrNull()
                if (v == null || v !in -999..999) throw AnimParseError("$k= takes whole numbers in -999…999, like 50,30,40")
                out.add(v)
            }
            return out
        }
        val initial = ints("init")
        val inserts = ints("insert")
        val deletes = if (kind == "rbt") emptyList() else ints("delete")
        val usePred = if (kind == "rbt") false else choice(a, "replace", listOf("succ", "pred"), "succ") == "pred"
        a.checkUnused(if (kind == "rbt") listOf("insert", "init", "lang") else listOf("insert", "delete", "init", "replace", "lang"))
        if (inserts.isEmpty() && deletes.isEmpty()) throw AnimParseError(usage)
        val present = HashSet<Int>()
        for (k in initial + inserts) {
            if (!present.add(k)) throw AnimParseError("$k appears twice: keys must be different")
        }
        if (present.size > 15) throw AnimParseError("$kind: at most 15 keys in the tree")
        for (k in deletes) {
            if (!present.remove(k)) throw AnimParseError("delete $k: $k is not in the tree")
        }

        val g = TreeKitGen(kind, L, usePred)
        for (k in initial) g.silentInsert(k)
        g.declare()
        for (k in inserts) g.insert(k)
        for (k in deletes) g.delete(k)
        g.finish()

        val ops = (if (inserts.isEmpty()) emptyList() else listOf(L.t("插入 ", "insert ") + inserts.joinToString(L.listSep))) +
            (if (deletes.isEmpty()) emptyList() else listOf(L.t("删除 ", "delete ") + deletes.joinToString(L.listSep)))
        val title = when (kind) {
            "avl" -> L.t("平衡二叉树（AVL）：", "AVL tree: ") + ops.joinToString(L.sep)
            "rbt" -> L.t("红黑树：", "Red-black tree: ") + ops.joinToString(L.sep)
            else -> L.t("二叉排序树：", "Binary search tree: ") + ops.joinToString(L.sep)
        }
        return AnimKits.Kit(title, g.lines)
    }

    /** 推演 + 写 anim 文字。每一步开头取消上一步的标色；结点小字（平衡因子）只写变了的。 */
    private class TreeKitGen(val kind: String, val L: AnimKits.Words, val usePred: Boolean) {
        val t = BTree()
        val lines = ArrayList<String>()
        private val acts = ArrayList<String>()
        private var marked = HashSet<Int>()
        private val shownLabel = HashMap<Int, String>()
        private val shownRed = HashMap<Int, Boolean>()
        private val pointers = HashMap<String, Int>()
        private val pointerNames = if (kind == "avl") listOf("A", "B", "C") else if (kind == "rbt") listOf("z", "p", "u", "g") else emptyList()
        val avl get() = kind == "avl"
        val rbt get() = kind == "rbt"

        // —— 输出 ——

        fun declare() {
            lines.add("tree T" + (t.decl()?.let { " = $it" } ?: ""))
            for (p in pointerNames) lines.add("pointer $p")
            for (n in t.inorder()) {
                if (avl) { lines.add("label T[${n.key}] ${q(t.bf(n).toString())}"); shownLabel[n.key] = t.bf(n).toString() }
                if (rbt) { lines.add("color T[${n.key}] ${if (n.red) "red" else "black"}"); shownRed[n.key] = n.red }
            }
        }

        /** 新的一步开始：取消上一步的标色（结点还在的）。在改模型之前调。 */
        private fun begin() {
            for (k in marked.sorted()) if (t.find(k) != null) acts.add("unmark T[$k]")
            marked = HashSet()
        }

        private fun mark(n: BNode, tone: String) { acts.add("mark T[${n.key}] $tone"); marked.add(n.key) }

        private fun point(p: String, n: BNode?) {
            if (n != null) {
                if (pointers[p] == n.key) return
                acts.add("move $p -> T[${n.key}]"); pointers[p] = n.key
            } else if (pointers[p] != null) {
                acts.add("move $p -> null"); pointers.remove(p)
            }
        }

        private fun clearPointers() { for (p in pointerNames) point(p, null) }

        private fun emit(caption: String) {
            lines.add("step " + caption.replace("#", "＃"))
            for (x in acts) lines.add("  $x")
            acts.clear()
        }

        /** 平衡因子标签：只写变了的；返回变了的「结点: 旧→新」（不含新结点）。 */
        private fun syncLabels(): List<String> {
            if (!avl) return emptyList()
            val depth = HashMap<Int, Int>()
            fun walk(n: BNode?, d: Int) { if (n == null) return; depth[n.key] = d; walk(n.left, d + 1); walk(n.right, d + 1) }
            walk(t.root, 0)
            val changed = ArrayList<Pair<Int, String>>()
            for (n in t.inorder()) {
                val v = t.bf(n).toString()
                if (shownLabel[n.key] != v) {
                    val old = shownLabel[n.key]
                    if (old != null) changed.add(depth[n.key]!! to "${n.key}: $old→$v")
                    acts.add("label T[${n.key}] ${q(v)}")
                    shownLabel[n.key] = v
                }
            }
            // 自下而上：深的在前（同深度按中序）
            return changed.withIndex().sortedWith(compareByDescending<IndexedValue<Pair<Int, String>>> { it.value.first }.thenBy { it.index }).map { it.value.second }
        }

        private fun color(n: BNode, red: Boolean) {
            n.red = red
            if (shownRed[n.key] != red) { acts.add("color T[${n.key}] ${if (red) "red" else "black"}"); shownRed[n.key] = red }
        }

        private fun side(left: Boolean) = if (left) L.t("左", "left") else L.t("右", "right")

        /** 比较路径的说明：`50 < 60，往左；…`。 */
        private fun pathText(k: Int, path: List<BNode>): String = path.joinToString(L.sep) { c ->
            if (k < c.key) L.t("$k < ${c.key}，往左", "$k < ${c.key}: go left") else L.t("$k > ${c.key}，往右", "$k > ${c.key}: go right")
        }

        // —— 初始树（不出步骤） ——

        fun silentInsert(k: Int) {
            val node = t.insert(k).second
            if (avl) {
                var cur = t.parent(node)
                while (cur != null) {
                    cur = if (abs(t.bf(cur)) > 1) t.parent(silentRotate(cur)) else t.parent(cur)
                }
            }
            if (rbt) {
                node.red = true
                var z = node
                while (true) {
                    val p = t.parent(z) ?: break
                    if (!p.red) break
                    val g = t.parent(p) ?: break
                    val pLeft = g.left === p
                    val u = if (pLeft) g.right else g.left
                    if (u != null && u.red) { p.red = false; u.red = false; g.red = true; z = g; continue }
                    var pp = p
                    if (pLeft && p.right === z) { t.rotateLeft(p); pp = z } else if (!pLeft && p.left === z) { t.rotateRight(p); pp = z }
                    if (pLeft) t.rotateRight(g) else t.rotateLeft(g)
                    pp.red = false; g.red = true
                    break
                }
                t.root?.red = false
            }
        }

        private fun silentRotate(a: BNode): BNode {
            val bLeft = t.bf(a) > 0
            val b = if (bLeft) a.left!! else a.right!!
            if (bLeft && t.bf(b) < 0) t.rotateLeft(b)
            if (!bLeft && t.bf(b) > 0) t.rotateRight(b)
            return if (bLeft) t.rotateRight(a) else t.rotateLeft(a)
        }

        // —— 插入 ——

        fun insert(k: Int) {
            begin()
            clearPointers()
            val (path, node) = t.insert(k)
            for (c in path) mark(c, "active")
            val p = path.lastOrNull()
            if (p != null) acts.add("insert T $k under ${p.key} ${if (k < p.key) "left" else "right"}") else acts.add("insert T $k")
            var cap = if (p != null) {
                L.t("插入 $k：", "Insert $k: ") + pathText(k, path) + L.sep +
                    L.t("${p.key} 的${side(k < p.key)}子树为空 → 插为 ${p.key} 的${side(k < p.key)}孩子", "${p.key} has no ${side(k < p.key)} child → insert as its ${side(k < p.key)} child")
            } else {
                L.t("插入 $k：树为空，$k 作根", "Insert $k: the tree is empty, $k becomes the root")
            }
            if (avl) {
                acts.add("label T[$k] \"0\""); shownLabel[k] = "0"
                cap += L.sep + L.t("新结点的平衡因子为 0", "a new node has balance factor 0")
            }
            if (rbt) {
                node.red = true
                acts.add("color T[$k] red"); shownRed[k] = true
                cap += L.sep + L.t("新结点染红（不改变任何路径上的黑结点数）", "color it red (black-heights stay the same)")
                point("z", node)
            }
            emit(cap)
            if (avl) avlFix(t.parent(node), true)
            if (rbt) rbFix(node)
        }

        // —— 删除（bst / avl） ——

        fun delete(k: Int) {
            begin()
            clearPointers()
            val path = ArrayList<BNode>()
            var n = t.root
            while (n != null && n.key != k) { path.add(n); n = if (k < n.key) n.left else n.right }
            val z = n!!
            for (c in path) mark(c, "active")
            mark(z, "wrong")
            val found = if (path.isEmpty()) L.t("$k 就是根", "$k is the root") else pathText(k, path) + L.sep + L.t("找到 $k", "found $k")
            emit(L.t("删除 $k：", "Delete $k: ") + found)

            val removedParent: BNode?
            begin()
            if (z.left != null && z.right != null) {
                // 两棵子树：直接后继（右子树一路向左）或直接前驱（左子树一路向右）替代
                var s = if (usePred) z.left!! else z.right!!
                val walk = arrayListOf(s)
                while (true) { val next = (if (usePred) s.right else s.left) ?: break; s = next; walk.add(next) }
                mark(z, "wrong")
                for (w in walk) mark(w, "active")
                mark(s, "done")
                val how = if (usePred)
                    L.t("直接前驱 ${s.key}（左子树里最大的：先往左一步，再一路向右）", "its in-order predecessor ${s.key} (largest in the left subtree: one step left, then right all the way)")
                else
                    L.t("直接后继 ${s.key}（右子树里最小的：先往右一步，再一路向左）", "its in-order successor ${s.key} (smallest in the right subtree: one step right, then left all the way)")
                emit(L.t("$k 左右子树都有：用", "$k has two children: replace it with ") + how + L.t("替代它", ""))
                begin()
                mark(z, "wrong"); mark(s, "done")
                acts.add("swap T[$k] T[${s.key}]")
                emit(L.t("${s.key} 换到 $k 的位置（中序序列不变）；$k 换到 ${s.key} 原来的位置，那里最多只有一棵子树",
                    "${s.key} takes $k's place (in-order sequence unchanged); $k moves to ${s.key}'s old spot, which has at most one child"))
                // 模型里同样交换两个值，再把 s 那个结点（现在装着 k）摘掉、它的孩子顶上
                begin()
                val sParent = t.parent(s)!!
                val sChild = if (usePred) s.left else s.right
                val sKey = s.key
                s.key = k; z.key = sKey
                if (sParent.left === s) sParent.left = sChild else sParent.right = sChild
                swapEntry(shownLabel, k, sKey)
                swapEntry(shownRed, k, sKey)
                acts.add("splice T $k")
                shownLabel.remove(k); shownRed.remove(k)
                removedParent = sParent
                val rest = sChild?.let { L.t("它的孩子 ${it.key} 顶上来", "its child ${it.key} moves up") } ?: L.t("它是叶结点，直接删去", "it is a leaf, just drop it")
                emit(L.t("删去 $k 现在所在的结点：", "Remove the node now holding $k: ") + rest)
            } else {
                val child = z.left ?: z.right
                removedParent = t.parent(z)
                t.replace(z, child)
                acts.add("splice T $k")
                shownLabel.remove(k)
                if (child != null) {
                    emit(L.t("$k 只有${side(z.left != null)}子树：让孩子 ${child.key} 顶替它的位置", "$k has only a ${side(z.left != null)} child: ${child.key} takes its place"))
                } else {
                    emit(L.t("$k 是叶结点：直接删去", "$k is a leaf: just remove it"))
                }
            }
            if (avl) avlFix(removedParent, false)
        }

        private fun <V> swapEntry(m: HashMap<Int, V>, a: Int, b: Int) {
            val va = m[a]
            val vb = m[b]
            if (vb != null) m[a] = vb else m.remove(a)
            if (va != null) m[b] = va else m.remove(b)
        }

        // —— AVL 调整 ——

        /** 从 [start] 往上：先更新平衡因子，遇到失衡的结点就旋转；插入调整一次就结束，删除可能一路向上。 */
        private fun avlFix(start: BNode?, inserting: Boolean) {
            if (start == null) {
                if (t.root != null || !inserting) {
                    begin()
                    val changed = syncLabels()
                    if (changed.isNotEmpty()) emit(L.t("更新平衡因子：", "Update balance factors: ") + changed.joinToString(L.listSep))
                }
                return
            }
            begin()
            val changed = syncLabels()
            var unbalanced: BNode? = null
            var c: BNode? = start
            while (c != null) { if (abs(t.bf(c)) > 1) { unbalanced = c; break }; c = t.parent(c) }
            val rule = L.t("（平衡因子 = 左子树高 − 右子树高）", " (balance factor = left height − right height)")
            var cap = (if (inserting) L.t("沿插入路径自下而上更新平衡因子", "Update balance factors bottom-up along the path")
                       else L.t("从删除位置往上更新平衡因子", "Update balance factors upward from where the node was removed")) + rule
            cap += (if (L.zh) "：" else ": ") + (if (changed.isEmpty()) L.t("都没变", "none changed") else changed.joinToString(L.listSep))
            if (unbalanced != null) {
                val a = unbalanced
                mark(a, "wrong")
                cap += L.sep + L.t("${a.key} 的平衡因子是 ${t.bf(a)}，失衡：以 ${a.key} 为根的是最小不平衡子树", "${a.key} has balance factor ${t.bf(a)}: unbalanced, the subtree rooted at ${a.key} is the minimal unbalanced subtree")
            } else {
                cap += L.sep + L.t("每个结点都在 −1～1 之间，仍然平衡", "every node is within −1…1: still balanced")
            }
            emit(cap)
            var a = unbalanced ?: return
            while (true) {
                val top = rebalance(a, inserting)
                if (inserting) return
                // 删除：子树变矮了，祖先可能接着失衡
                var x = t.parent(top)
                var next: BNode? = null
                while (x != null) { if (abs(t.bf(x)) > 1) { next = x; break }; x = t.parent(x) }
                val n = next ?: return
                begin()
                mark(n, "wrong")
                emit(L.t("继续往上检查：${n.key} 的平衡因子是 ${t.bf(n)}，又失衡了，接着调整", "Keep checking upward: ${n.key} has balance factor ${t.bf(n)}, unbalanced again"))
                a = n
            }
        }

        /** 以 a 为根的最小不平衡子树：判类型、逐次旋转、更新平衡因子。返回调整后子树的根。 */
        private fun rebalance(a: BNode, inserting: Boolean): BNode {
            val before = t.height(a)
            val bLeft = t.bf(a) > 0
            val b = if (bLeft) a.left!! else a.right!!
            val bfB = t.bf(b)
            val double = if (bLeft) bfB < 0 else bfB > 0
            val cLeft = if (double) !bLeft else bLeft
            val c = if (cLeft) b.left else b.right
            val type = (if (bLeft) "L" else "R") + (if (cLeft) "L" else "R")
            val name = when (type) {
                "LL" -> L.t("LL 型：右单旋转", "LL case: single right rotation")
                "RR" -> L.t("RR 型：左单旋转", "RR case: single left rotation")
                "LR" -> L.t("LR 型：先左旋后右旋", "LR case: left rotation, then right rotation")
                else -> L.t("RL 型：先右旋后左旋", "RL case: right rotation, then left rotation")
            }

            // 1. 判类型
            begin()
            point("A", a); point("B", b); point("C", c)
            mark(a, "wrong"); mark(b, "active"); if (c != null) mark(c, "active")
            var why: String
            if (inserting) {
                why = L.t("新结点插在 A(${a.key}) 的${side(bLeft)}孩子 B(${b.key}) 的${side(cLeft)}子树里", "The new node went into the ${side(cLeft)} subtree of B(${b.key}), the ${side(bLeft)} child of A(${a.key})")
            } else {
                why = L.t("A(${a.key}) 的${side(bLeft)}子树比${side(!bLeft)}子树高 2 → B = ${side(bLeft)}孩子 ${b.key}", "A(${a.key})'s ${side(bLeft)} subtree is 2 taller → B = its ${side(bLeft)} child ${b.key}")
                why += L.sep + (if (bfB == 0)
                    L.t("B 的两棵子树一样高，按单旋转处理", "B's subtrees are equally tall: use a single rotation")
                else
                    L.t("B 的${side(cLeft)}子树更高", "B's ${side(cLeft)} subtree is taller"))
            }
            emit("$why → $name")

            // 2. 旋转
            if (double) {
                val cc = c!!
                begin()
                mark(a, "wrong"); mark(b, "active"); mark(cc, "active")
                val inner = if (cLeft) cc.right else cc.left   // C 靠 B 那一侧的子树：旋转后挂到 B 上
                if (inner != null) acts.add("mark T[${inner.key}] new")
                if (cLeft) t.rotateRight(b) else t.rotateLeft(b)
                acts.add("rotate T ${b.key} ${if (cLeft) "right" else "left"}")
                val hang = inner?.let { L.t("C 原来的${side(!cLeft)}子树（${it.key}）改挂为 B 的${side(cLeft)}子树", "C's old ${side(!cLeft)} subtree (${it.key}) becomes B's ${side(cLeft)} subtree") }
                    ?: L.t("C 没有${side(!cLeft)}子树，B 的${side(cLeft)}子树变空", "C has no ${side(!cLeft)} subtree, so B's ${side(cLeft)} becomes empty")
                emit(L.t("第一次：以 B(${b.key}) 为轴${if (cLeft) "右" else "左"}旋，C(${cc.key}) 上升为 A 的${side(bLeft)}孩子，B 降为 C 的${side(bLeft)}孩子", "First: rotate ${if (cLeft) "right" else "left"} at B(${b.key}); C(${cc.key}) moves up as A's ${side(bLeft)} child, B becomes C's ${side(bLeft)} child")
                    + L.sep + hang + L.sep + L.t("现在变成了 ${if (bLeft) "LL" else "RR"} 型", "now it is the ${if (bLeft) "LL" else "RR"} case"))
            }
            val mid = if (double) c!! else b      // 第二次（或唯一一次）旋转后上来的结点
            begin()
            mark(a, "wrong"); mark(b, "active"); if (c != null) mark(c, "active")
            val inner2 = if (bLeft) mid.right else mid.left
            if (inner2 != null) acts.add("mark T[${inner2.key}] new")
            val top = if (bLeft) t.rotateRight(a) else t.rotateLeft(a)
            acts.add("rotate T ${a.key} ${if (bLeft) "right" else "left"}")
            val label = if (double) "C" else "B"
            val hang2 = inner2?.let { L.t("$label 原来的${side(!bLeft)}子树（${it.key}）改挂为 A 的${side(bLeft)}子树（比 ${mid.key} ${if (bLeft) "大" else "小"}、比 ${a.key} ${if (bLeft) "小" else "大"}，位置正好）",
                "$label's old ${side(!bLeft)} subtree (${it.key}) becomes A's ${side(bLeft)} subtree (it lies between ${mid.key} and ${a.key})") }
                ?: L.t("$label 没有${side(!bLeft)}子树，A 的${side(bLeft)}子树变空", "$label has no ${side(!bLeft)} subtree, so A's ${side(bLeft)} becomes empty")
            emit((if (double) L.t("第二次：", "Second: r") else L.t("", "R"))
                + L.t("以 A(${a.key}) 为轴${if (bLeft) "右" else "左"}旋，$label(${mid.key}) 上升为这棵子树的根，A 降为 $label 的${side(!bLeft)}孩子", "otate ${if (bLeft) "right" else "left"} at A(${a.key}); $label(${mid.key}) becomes the subtree's root, A becomes its ${side(!bLeft)} child")
                + L.sep + hang2)

            // 3. 完成
            begin()
            clearPointers()
            val changed = syncLabels()
            mark(top, "done")
            val after = t.height(top)
            var cap = L.t("旋转完成，更新平衡因子：", "Rotation done, balance factors: ") + changed.joinToString(L.listSep)
            if (inserting) {
                cap += L.sep + L.t("子树高度恢复为插入前的 $after，上面的祖先不受影响，调整结束", "the subtree is back to its height before the insert ($after), ancestors are unaffected, done")
            } else if (after < before) {
                var x = t.parent(top)
                var more = false
                while (x != null) { if (abs(t.bf(x)) > 1) { more = true; break }; x = t.parent(x) }
                cap += L.sep + L.t("子树高度从 $before 降到 $after，祖先的平衡因子跟着变", "the subtree's height dropped from $before to $after, so ancestors change too") +
                    L.sep + (if (more) L.t("继续往上检查", "keep checking upward") else L.t("往上检查，祖先都仍平衡，调整结束", "checking upward, all ancestors are still balanced; done"))
            } else {
                cap += L.sep + L.t("子树高度仍是 $after，祖先不受影响", "the subtree's height is still $after, ancestors are unaffected")
            }
            emit(cap)
            return top
        }

        // —— 红黑树插入调整 ——

        private fun rbFix(node: BNode) {
            var z = node
            while (true) {
                val p = t.parent(z)
                if (p == null) {
                    begin()
                    point("z", z)
                    if (z.red) {
                        color(z, false)
                        emit(L.t("z(${z.key}) 是根：根必须是黑色，染黑；插入结束", "z(${z.key}) is the root: the root must be black, color it black; done"))
                    } else {
                        emit(L.t("根是黑色，插入结束", "the root is black; done"))
                    }
                    break
                }
                if (!p.red) {
                    begin()
                    point("p", p)
                    emit(L.t("父结点 p(${p.key}) 是黑色：没有出现「红红相连」，插入结束", "parent p(${p.key}) is black: no red-red conflict; done"))
                    break
                }
                val g = t.parent(p)!!   // p 是红色，所以不是根
                val pLeft = g.left === p
                val u = if (pLeft) g.right else g.left
                val uText = u?.let { "u(${it.key})" } ?: "u"
                val uBlack = if (u == null) L.t("叔结点 u 是空结点（空结点算黑色）", "uncle u is empty (empty counts as black)") else L.t("叔结点 $uText 是黑色", "uncle $uText is black")
                begin()
                point("z", z); point("p", p); point("g", g); point("u", u)
                if (u != null && u.red) {
                    color(p, false); color(u, false); color(g, true)
                    emit(L.t("p(${p.key}) 与 z 都是红色，违反「红结点的孩子必须是黑色」；叔结点 $uText 是红色 → 变色：p、u 染黑，祖父 g(${g.key}) 染红（黑高不变），把 g 当作新的 z 继续向上检查",
                        "p(${p.key}) and z are both red; uncle $uText is red → recolor: p and u black, grandparent g(${g.key}) red (black-height unchanged); continue with g as the new z"))
                    z = g
                    continue
                }
                val zLeft = p.left === z
                val type = (if (pLeft) "L" else "R") + (if (zLeft) "L" else "R")
                var pp = p
                if (type == "LR" || type == "RL") {
                    emit(L.t("p(${p.key}) 与 z 都是红色；$uBlack → 要旋转：z 是 p 的${side(zLeft)}孩子、p 是 g 的${side(pLeft)}孩子，$type 型",
                        "p(${p.key}) and z are both red; $uBlack → rotate: z is p's ${side(zLeft)} child and p is g's ${side(pLeft)} child, $type case"))
                    begin()
                    if (pLeft) t.rotateLeft(p) else t.rotateRight(p)
                    acts.add("rotate T ${p.key} ${if (pLeft) "left" else "right"}")
                    point("z", p); point("p", z)
                    emit(L.t("先以 p(${p.key}) 为轴${if (pLeft) "左" else "右"}旋：z(${z.key}) 上升到 p 的位置，原来的 p 降为它的孩子；两者对调角色，变成 ${if (pLeft) "LL" else "RR"} 型",
                        "First rotate ${if (pLeft) "left" else "right"} at p(${p.key}): z(${z.key}) moves up into p's place; swap their roles → ${if (pLeft) "LL" else "RR"} case"))
                    pp = z
                    z = p
                } else {
                    emit(L.t("p(${p.key}) 与 z 都是红色；$uBlack → 要旋转：z 是 p 的${side(zLeft)}孩子、p 是 g 的${side(pLeft)}孩子，$type 型",
                        "p(${p.key}) and z are both red; $uBlack → rotate: z is p's ${side(zLeft)} child and p is g's ${side(pLeft)} child, $type case"))
                }
                begin()
                if (pLeft) t.rotateRight(g) else t.rotateLeft(g)
                acts.add("rotate T ${g.key} ${if (pLeft) "right" else "left"}")
                emit(L.t("以祖父 g(${g.key}) 为轴${if (pLeft) "右" else "左"}旋：p(${pp.key}) 上升为这棵子树的根，g 降为 p 的${side(!pLeft)}孩子", "Rotate ${if (pLeft) "right" else "left"} at grandparent g(${g.key}): p(${pp.key}) becomes the subtree's root, g becomes its ${side(!pLeft)} child"))
                begin()
                color(pp, false); color(g, true)
                emit(L.t("交换 p 与 g 的颜色：p(${pp.key}) 染黑、g(${g.key}) 染红；子树根是黑色，不再有红红相连，插入结束",
                    "Swap the colors of p and g: p(${pp.key}) black, g(${g.key}) red; the subtree root is black, no red-red conflict; done"))
                break
            }
        }

        fun finish() {
            begin()
            clearPointers()
            if (acts.isNotEmpty()) {
                val keys = t.inorder().map { it.key.toString() }
                emit(L.t("完成：中序序列 ", "Done: in-order ") + (if (keys.isEmpty()) L.t("（空树）", "(empty)") else keys.joinToString(" ")))
            }
        }
    }
}
