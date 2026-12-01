package com.xvan.unireader.shared.anim

/*
 * 套件第七批（B 树 / B+ 树，`ANIM-BLOCK-PLAN.md §17`）：btree、bplus。
 * 逐行照抄 Mac `Sources/Anim/AnimKits7.swift`——生成的每一行文字、说明的中英两份都要逐字相同（`AnimVectorsTest`）。
 * 套件里自带一份模型（结点、关键字都是对象，身份与画面上的 id 一致），按算法推演，同时写出 `btree` 元素的动作。
 */
internal object AnimKits7 {
    val NAMES = listOf("btree", "bplus")

    fun generate(name: String, a: AnimKits.Args, L: AnimKits.Words): AnimKits.Kit? = when (name) {
        "btree", "bplus" -> bTreeKit(name, a, L)
        else -> null
    }

    private fun choice(a: AnimKits.Args, k: String, options: List<String>, d: String): String {
        val v = a.string(k)?.lowercase() ?: return d
        if (v !in options) throw AnimParseError("$k= takes ${options.joinToString(" / ")}")
        return v
    }

    // —— 模型 ——

    class MKey(var v: Int)

    class MNode(var keys: MutableList<MKey>, var kids: MutableList<MNode> = ArrayList()) {
        val leaf get() = kids.isEmpty()
        val text get() = "[" + keys.joinToString(", ") { it.v.toString() } + "]"
    }

    // —— 套件 ——

    private fun bTreeKit(kind: String, a: AnimKits.Args, L: AnimKits.Words): AnimKits.Kit {
        val plus = kind == "bplus"
        val usage = if (plus) "usage: kit bplus order=3 insert=[…] [search=[…]] [init=[…]]"
                    else "usage: kit btree order=3 insert=[…] [delete=[…]] [search=[…]] [init=[…]] [replace=pred|succ]"
        fun ints(k: String): List<Int> {
            val s = a.string(k) ?: return emptyList()
            val out = ArrayList<Int>()
            for (part in s.trim('[', ']').split(",")) {
                val t = part.trimWs()
                if (t.isEmpty()) continue
                val v = t.toIntOrNull()
                if (v == null || v !in -999..999) throw AnimParseError("$k= takes whole numbers in -999…999, like 10,20,30")
                out.add(v)
            }
            return out
        }
        val m = a.int("order", 3, 3..7)
        val initial = ints("init")
        val inserts = ints("insert")
        val searches = ints("search")
        val deletes = if (plus) emptyList() else ints("delete")
        val useSucc = if (plus) false else choice(a, "replace", listOf("pred", "succ"), "pred") == "succ"
        a.checkUnused(if (plus) listOf("order", "insert", "search", "init", "lang") else listOf("order", "insert", "delete", "search", "init", "replace", "lang"))
        if (inserts.isEmpty() && deletes.isEmpty() && searches.isEmpty()) throw AnimParseError(usage)
        val present = HashSet<Int>()
        for (k in initial + inserts) {
            if (!present.add(k)) throw AnimParseError("$k appears twice: keys must be different")
        }
        if (present.size > 30) throw AnimParseError("$kind: at most 30 keys in the tree")
        for (k in deletes) {
            if (!present.remove(k)) throw AnimParseError("delete $k: $k is not in the tree")
        }

        val g = BKitGen(plus, m, L, useSucc)
        g.quiet = true
        for (k in initial) g.insert(k)
        g.quiet = false
        g.declare()
        for (k in inserts) g.insert(k)
        for (k in deletes) g.delete(k)
        for (k in searches) g.search(k)
        g.finish()

        val ops = (if (inserts.isEmpty()) emptyList() else listOf(L.t("插入 ", "insert ") + inserts.joinToString(L.listSep))) +
            (if (deletes.isEmpty()) emptyList() else listOf(L.t("删除 ", "delete ") + deletes.joinToString(L.listSep))) +
            (if (searches.isEmpty()) emptyList() else listOf(L.t("查找 ", "search ") + searches.joinToString(L.listSep)))
        val title = (if (plus) L.t("$m 阶 B+ 树：", "B+ tree of order $m: ") else L.t("$m 阶 B 树：", "B-tree of order $m: ")) + ops.joinToString(L.sep)
        return AnimKits.Kit(title, g.lines)
    }

    /** 推演 + 写 anim 文字。每一步开头取消上一步的标色。`quiet` = 只改模型、不写（`init=` 建初始树）。 */
    private class BKitGen(val plus: Boolean, val m: Int, val L: AnimKits.Words, val useSucc: Boolean) {
        var quiet = false
        var root: MNode? = null
        val lines = ArrayList<String>()
        private val acts = ArrayList<String>()
        private var markedNodes = ArrayList<MNode>()
        private var markedKeys = ArrayList<MKey>()

        /** 一个结点最多几个关键字：B 树 m − 1，408 的 B+ 树 m。 */
        val maxKeys get() = if (plus) m else m - 1
        /** 非根结点至少几个关键字：⌈m/2⌉ − 1（只有 B 树的删除用）。 */
        val minKeys get() = (m + 1) / 2 - 1

        // —— 模型上的查询 ——

        fun parent(n: MNode): Pair<MNode, Int>? {
            fun walk(x: MNode): Pair<MNode, Int>? {
                val i = x.kids.indexOfFirst { it === n }
                if (i >= 0) return x to i
                for (c in x.kids) walk(c)?.let { return it }
                return null
            }
            return root?.let { walk(it) }
        }

        fun depth(n: MNode): Int {
            var d = 0
            var x = n
            while (true) {
                val p = parent(x) ?: break
                d += 1
                x = p.first
            }
            return d
        }

        fun nodeOf(k: MKey): MNode? {
            fun walk(x: MNode): MNode? {
                if (x.keys.any { it === k }) return x
                for (c in x.kids) walk(c)?.let { return it }
                return null
            }
            return root?.let { walk(it) }
        }

        fun leaves(): List<MNode> {
            val out = ArrayList<MNode>()
            fun walk(x: MNode) { if (x.leaf) out.add(x) else x.kids.forEach { walk(it) } }
            root?.let { walk(it) }
            return out
        }

        /** 动作里怎么写这个关键字：B 树写值；B+ 树带上层号（`50/2`）。 */
        fun ref(k: MKey): String {
            val n = if (plus) nodeOf(k) else null
            if (n == null) return k.v.toString()
            return "${k.v}/${depth(n)}"
        }

        /** 动作里怎么写这个结点：写它的第一个关键字；空结点借父结点里的关键字（`<30` / `>30`）。 */
        fun nodeRef(n: MNode): String {
            n.keys.firstOrNull()?.let { return ref(it) }
            val (p, i) = parent(n) ?: return "?"
            return if (i < p.keys.size) "<" + ref(p.keys[i]) else ">" + ref(p.keys[i - 1])
        }

        // —— 输出 ——

        fun declare() {
            fun d(n: MNode): String {
                val keys = n.keys.joinToString("|") { it.v.toString() }
                return if (n.leaf) keys else "($keys " + n.kids.joinToString(" ") { d(it) } + ")"
            }
            lines.add("btree T order=$m" + (if (plus) " leaves=linked" else "") + (root?.let { " = " + d(it) } ?: ""))
        }

        private fun act(s: String) { if (!quiet) acts.add(s) }

        private fun inTree(n: MNode) = root != null && (n === root || parent(n) != null)

        /** 新的一步开始：取消上一步的标色（还在树里的）。在改模型之前调。 */
        private fun begin() {
            if (quiet) return
            for (n in markedNodes) if (inTree(n)) acts.add("unmark T[@${nodeRef(n)}]")
            for (k in markedKeys) if (nodeOf(k) != null) acts.add("unmark T[${ref(k)}]")
            markedNodes = ArrayList()
            markedKeys = ArrayList()
        }

        private fun mark(n: MNode, tone: String) {
            if (quiet) return
            acts.add("mark T[@${nodeRef(n)}] $tone")
            if (markedNodes.none { it === n }) markedNodes.add(n)
        }

        private fun mark(k: MKey, tone: String) {
            if (quiet) return
            acts.add("mark T[${ref(k)}] $tone")
            if (markedKeys.none { it === k }) markedKeys.add(k)
        }

        private fun emit(caption: String) {
            if (quiet) return
            lines.add("step " + caption.replace("#", "＃"))
            acts.forEach { lines.add("  $it") }
            acts.clear()
        }

        private fun nth(i: Int) = L.t("第 $i 棵子树", "subtree $i")

        private class BStepResult(val hit: MKey?, val child: Int, val why: String)

        /** B 树在结点 n 里找 k：命中返回关键字；否则返回往哪个孩子走（0 起）与说明。 */
        private fun bStep(n: MNode, k: Int): BStepResult {
            n.keys.firstOrNull { it.v == k }?.let { return BStepResult(it, -1, L.t("${n.text} 里有 $k", "${n.text} contains $k")) }
            val i = n.keys.indexOfFirst { k < it.v }.let { if (it < 0) n.keys.size else it }
            val cmp = when (i) {
                0 -> "$k < ${n.keys[0].v}"
                n.keys.size -> "$k > ${n.keys[i - 1].v}"
                else -> "${n.keys[i - 1].v} < $k < ${n.keys[i].v}"
            }
            if (n.leaf) return BStepResult(null, i, L.t("${n.text}：$cmp", "${n.text}: $cmp"))
            return BStepResult(null, i, L.t("${n.text}：$cmp → ${nth(i + 1)}", "${n.text}: $cmp → ${nth(i + 1)}"))
        }

        /** 408 的 B+ 树在分支结点 n 里找 k：第一个 ≥ k 的索引对应的子树；比最大的还大走最后一棵。 */
        private fun plusStep(n: MNode, k: Int): Pair<Int, String> {
            val i = n.keys.indexOfFirst { k <= it.v }
            if (i >= 0) {
                val cmp = if (i == 0) "$k ≤ ${n.keys[0].v}" else "${n.keys[i - 1].v} < $k ≤ ${n.keys[i].v}"
                return i to L.t("${n.text}：$cmp → ${nth(i + 1)}", "${n.text}: $cmp → ${nth(i + 1)}")
            }
            val j = n.keys.size - 1
            return j to L.t("${n.text}：$k > ${n.keys[j].v}，比最大的还大 → ${nth(j + 1)}", "${n.text}: $k > ${n.keys[j].v}, larger than all → ${nth(j + 1)}")
        }

        // —— 查找 ——

        fun search(k: Int) {
            val r = root
            if (r == null) {
                begin()
                emit(L.t("查找 $k：树为空，查找失败", "Search $k: the tree is empty, not found"))
                return
            }
            var n: MNode = r
            var level = 1
            while (true) {
                begin()
                mark(n, "active")
                if (plus && !n.leaf) {
                    val (i, why) = plusStep(n, k)
                    emit(L.t("查找 $k（从根随机查找）：", "Search $k (from the root): ") + why)
                    n = n.kids[i]
                } else if (plus) {
                    val h = n.keys.firstOrNull { it.v == k }
                    if (h != null) {
                        mark(h, "done")
                        emit(L.t("查找 $k：到达叶结点 ${n.text}，找到 $k（分支结点里的只是索引，B+ 树要一直走到叶结点）",
                                 "Search $k: leaf ${n.text} contains $k, found (keys in branch nodes are only an index; a B+ tree search always ends at a leaf)"))
                    } else {
                        emit(L.t("查找 $k：叶结点 ${n.text} 里没有 $k，查找失败", "Search $k: the leaf ${n.text} has no $k, not found"))
                    }
                    break
                } else {
                    val s = bStep(n, k)
                    if (s.hit != null) {
                        mark(s.hit, "done")
                        emit(L.t("查找 $k：", "Search $k: ") + s.why + L.t("，找到（读了 $level 个结点）", ", found ($level node(s) read)"))
                        break
                    }
                    if (n.leaf) {
                        emit(L.t("查找 $k：", "Search $k: ") + s.why + L.t("，已是叶结点、没有 $k → 查找失败", "; it is a leaf without $k → not found"))
                        break
                    }
                    emit(L.t("查找 $k：", "Search $k: ") + s.why)
                    n = n.kids[s.child]
                }
                level += 1
            }
            if (!plus) return
            // B+ 树还能从叶子链的头顺序查找
            val visited = ArrayList<String>()
            for (leaf in leaves()) {
                begin()
                mark(leaf, "active")
                visited.add(leaf.text)
                val path = visited.joinToString(" → ")
                val h = leaf.keys.firstOrNull { it.v == k }
                if (h != null) {
                    mark(h, "done")
                    emit(L.t("查找 $k（顺序查找，从最左边的叶子沿链往右）：", "Search $k (sequential, along the leaf chain from the left): ") + path + L.t("，找到", ", found"))
                    return
                }
                val big = leaf.keys.firstOrNull { it.v > k }
                if (big != null) {
                    emit(L.t("查找 $k（顺序查找，从最左边的叶子沿链往右）：", "Search $k (sequential, along the leaf chain from the left): ") + path
                         + L.t("，遇到比 $k 大的 ${big.v}，后面不会再有 → 查找失败", ": reached ${big.v}, larger than $k, so it is not further on → not found"))
                    return
                }
                if (leaf === leaves().last()) {
                    emit(L.t("查找 $k（顺序查找，从最左边的叶子沿链往右）：", "Search $k (sequential, along the leaf chain from the left): ") + path
                         + L.t("，到了链尾 → 查找失败", ": end of the chain → not found"))
                    return
                }
                emit(L.t("查找 $k（顺序查找，从最左边的叶子沿链往右）：", "Search $k (sequential, along the leaf chain from the left): ") + path
                     + L.t(" → 下一个叶子", " → next leaf"))
            }
        }

        // —— 插入 ——

        fun insert(k: Int) {
            begin()
            val key = MKey(k)
            val r = root
            if (r == null) {
                root = MNode(arrayListOf(key))
                act("insert T $k")
                mark(key, "new")
                emit(L.t("插入 $k：树为空，$k 作根", "Insert $k: the tree is empty, $k becomes the root"))
                return
            }
            var n: MNode = r
            val why = ArrayList<String>()
            val path = ArrayList<MNode>()
            while (!n.leaf) {
                path.add(n)
                mark(n, "active")
                if (plus) {
                    val (i, w) = plusStep(n, k)
                    why.add(w)
                    n = n.kids[i]
                } else {
                    val s = bStep(n, k)
                    why.add(s.why)
                    n = n.kids[s.child]
                }
            }
            val at = n.keys.indexOfFirst { k < it.v }.let { if (it < 0) n.keys.size else it }
            val oldMax = n.keys.last().v
            act("insert T $k into ${nodeRef(n)}")
            n.keys.add(at, key)
            var cap = L.t("插入 $k：", "Insert $k: ") + (if (why.isEmpty()) "" else why.joinToString(L.sep) + L.sep)
            cap += L.t("插入叶结点 ${n.text}", "into the leaf, now ${n.text}")
            if (plus && at == n.keys.size - 1 && path.isNotEmpty()) {
                // 新的最大值：沿途等于原最大值的索引都改成 k（分支结点里存的是子树的最大关键字）
                var changed = false
                for (p in path) {
                    val idx = p.keys.indexOfFirst { it.v == oldMax }
                    if (idx >= 0) {
                        act("set T[${ref(p.keys[idx])}] = $k")
                        p.keys[idx].v = k
                        mark(p.keys[idx], "new")
                        changed = true
                    }
                }
                if (changed) cap += L.sep + L.t("$k 成了新的最大值，沿途的索引 $oldMax 改成 $k", "$k is the new largest key, so the index $oldMax on the way becomes $k")
            }
            mark(key, "new")
            if (n.keys.size > maxKeys) {
                mark(n, "wrong")
                cap += L.sep + L.t("结点有 ${n.keys.size} 个关键字，超过上限 $maxKeys，要分裂", "the node has ${n.keys.size} keys, more than the limit $maxKeys: split it")
            }
            emit(cap)
            while (n.keys.size > maxKeys) n = split(n)
        }

        /** 分裂 n，返回它的父结点（父结点可能因此也超了）。 */
        private fun split(n: MNode): MNode {
            begin()
            val p = parent(n)
            val right: MNode
            var cap: String
            if (plus) {
                val leftCount = (m + 2) / 2          // ⌈(m+1)/2⌉
                val mid = n.keys[leftCount - 1]
                act("split T ${nodeRef(n)} at ${mid.v} copy")
                right = MNode(ArrayList(n.keys.subList(leftCount, n.keys.size)), if (n.leaf) ArrayList() else ArrayList(n.kids.subList(leftCount, n.kids.size)))
                n.keys = ArrayList(n.keys.subList(0, leftCount))
                if (!n.leaf) n.kids = ArrayList(n.kids.subList(0, leftCount))
                cap = L.t("分裂：前 ⌈(m+1)/2⌉ = $leftCount 个 ${n.text} 留在原结点，其余 ${right.text} 成为新结点",
                          "Split: the first ⌈(m+1)/2⌉ = $leftCount keys ${n.text} stay, the rest ${right.text} form a new node")
                val up = MKey(mid.v)
                if (p != null) {
                    val (pp, i) = p
                    pp.keys.add(i, up)
                    pp.kids.add(i + 1, right)
                    cap += L.sep + L.t("父结点加一条索引 ${mid.v}（左半边的最大值），变成 ${pp.text}", "the parent gets the index ${mid.v} (the left half's largest), now ${pp.text}")
                } else {
                    val top = MKey(right.keys.last().v)
                    val nr = MNode(arrayListOf(up, top), arrayListOf(n, right))
                    root = nr
                    cap += L.sep + L.t("没有父结点：新建根 ${nr.text}（两半各自的最大值），树长高一层", "no parent: a new root ${nr.text} (each half's largest), the tree grows one level")
                }
                if (n.leaf) cap += L.sep + L.t("叶子链接上新结点", "the leaf chain links the new node in")
            } else {
                val idx = (m + 1) / 2 - 1            // 第 ⌈m/2⌉ 个关键字
                val mid = n.keys[idx]
                act("split T ${nodeRef(n)} at ${mid.v}")
                right = MNode(ArrayList(n.keys.subList(idx + 1, n.keys.size)), if (n.leaf) ArrayList() else ArrayList(n.kids.subList(idx + 1, n.kids.size)))
                n.keys = ArrayList(n.keys.subList(0, idx))
                if (!n.leaf) n.kids = ArrayList(n.kids.subList(0, idx + 1))
                cap = L.t("从第 ⌈m/2⌉ = ${idx + 1} 个关键字 ${mid.v} 处分裂：${n.text} 留在原结点，${right.text} 成为新结点",
                          "Split at key ⌈m/2⌉ = ${idx + 1}, ${mid.v}: ${n.text} stays, ${right.text} forms a new node")
                if (p != null) {
                    val (pp, i) = p
                    pp.keys.add(i, mid)
                    pp.kids.add(i + 1, right)
                    cap += L.sep + L.t("${mid.v} 上升到父结点，父结点变成 ${pp.text}", "${mid.v} moves up into the parent, now ${pp.text}")
                } else {
                    root = MNode(arrayListOf(mid), arrayListOf(n, right))
                    cap += L.sep + L.t("没有父结点：${mid.v} 成为新的根，树长高一层", "no parent: ${mid.v} becomes the new root, the tree grows one level")
                }
                mark(mid, "active")
            }
            val up = p?.first ?: root!!
            if (up.keys.size > maxKeys) {
                mark(up, "wrong")
                cap += L.sep + L.t("父结点有 ${up.keys.size} 个关键字，也超过上限 $maxKeys，继续分裂", "the parent has ${up.keys.size} keys, also over $maxKeys: split it too")
            }
            emit(cap)
            return up
        }

        // —— 删除（只有 B 树）——

        fun delete(k: Int) {
            begin()
            var n = root!!
            val why = ArrayList<String>()
            while (true) {
                val s = bStep(n, k)
                if (s.hit != null) break
                why.add(s.why)
                mark(n, "active")
                n = n.kids[s.child]
            }
            val key = n.keys.first { it.v == k }
            mark(key, "wrong")
            emit(L.t("删除 $k：", "Delete $k: ") + (if (why.isEmpty()) "" else why.joinToString(L.sep) + L.sep) + L.t("在 ${n.text} 里找到 $k", "found $k in ${n.text}"))

            if (!n.leaf) {
                // 非叶结点：用直接前驱（左子树里最大的）或直接后继（右子树里最小的）替换，转成删叶结点里的关键字
                begin()
                val i = n.keys.indexOfFirst { it === key }
                var x = n.kids[if (useSucc) i + 1 else i]
                while (!x.leaf) x = if (useSucc) x.kids.first() else x.kids.last()
                val sub = if (useSucc) x.keys.first() else x.keys.last()
                act("swap T[$k] T[${sub.v}]")
                val j = x.keys.indexOfFirst { it === sub }
                n.keys[i] = sub
                x.keys[j] = key
                mark(key, "wrong")
                mark(sub, "active")
                emit(L.t("$k 在非叶结点：用", "$k is in a branch node: swap it with ")
                     + (if (useSucc) L.t("直接后继 ${sub.v}（右子树里最小的：先往右一步，再一路向左）", "its successor ${sub.v} (smallest in the right subtree: one step right, then left all the way)")
                        else L.t("直接前驱 ${sub.v}（左子树里最大的：先往左一步，再一路向右）", "its predecessor ${sub.v} (largest in the left subtree: one step left, then right all the way)"))
                     + L.t("替换，转成删除叶结点里的 $k", ", so we delete $k from a leaf instead"))
                n = x
            }

            begin()
            act("remove T $k")
            n.keys.removeAll { it === key }
            var cap = L.t("从叶结点删去 $k，剩 ${n.text}", "Remove $k from the leaf, leaving ${n.text}")
            if (n === root) {
                if (n.keys.isEmpty()) { root = null; cap += L.sep + L.t("树空了", "the tree is now empty") }
                emit(cap)
                return
            }
            if (n.keys.size >= minKeys) {
                cap += L.sep + L.t("还有 ${n.keys.size} 个 ≥ ⌈m/2⌉−1 = $minKeys，不用调整", "${n.keys.size} key(s) ≥ ⌈m/2⌉−1 = $minKeys, nothing to fix")
                emit(cap)
                return
            }
            mark(n, "wrong")
            cap += L.sep + L.t("只剩 ${n.keys.size} 个，少于 ⌈m/2⌉−1 = $minKeys，要调整", "only ${n.keys.size} key(s), fewer than ⌈m/2⌉−1 = $minKeys: fix it")
            emit(cap)
            fix(n)
        }

        /** 结点 n 关键字不够：兄弟够借就借（先看右兄弟），都不够就与兄弟合并，父结点因此不够时继续往上。 */
        private fun fix(start: MNode) {
            var n = start
            while (n !== root && n.keys.size < minKeys) {
                val (p, i) = parent(n) ?: break
                begin()
                val left = if (i > 0) p.kids[i - 1] else null
                val right = if (i < p.kids.size - 1) p.kids[i + 1] else null
                if (right != null && right.keys.size > minKeys) {
                    val sep = p.keys[i]
                    val up = right.keys[0]
                    act("borrow T ${nodeRef(n)} right")
                    n.keys.add(sep)
                    p.keys[i] = right.keys.removeAt(0)
                    if (!right.leaf) n.kids.add(right.kids.removeAt(0))
                    mark(sep, "active")
                    mark(up, "active")
                    emit(L.t("右兄弟有 ${right.keys.size + 1} 个关键字 > $minKeys，够借：父结点里的 ${sep.v} 下移到本结点，右兄弟最小的 ${up.v} 上移到父结点",
                             "The right sibling has ${right.keys.size + 1} keys > $minKeys, so borrow: ${sep.v} comes down from the parent, the sibling's smallest ${up.v} goes up")
                         + (if (right.leaf) "" else L.t("，右兄弟最左的子树改挂到本结点", ", and the sibling's leftmost subtree moves over")))
                    return
                }
                if (left != null && left.keys.size > minKeys) {
                    val sep = p.keys[i - 1]
                    val up = left.keys.last()
                    act("borrow T ${nodeRef(n)} left")
                    n.keys.add(0, sep)
                    p.keys[i - 1] = left.keys.removeAt(left.keys.size - 1)
                    if (!left.leaf) n.kids.add(0, left.kids.removeAt(left.kids.size - 1))
                    mark(sep, "active")
                    mark(up, "active")
                    emit(L.t("左兄弟有 ${left.keys.size + 1} 个关键字 > $minKeys，够借：父结点里的 ${sep.v} 下移到本结点，左兄弟最大的 ${up.v} 上移到父结点",
                             "The left sibling has ${left.keys.size + 1} keys > $minKeys, so borrow: ${sep.v} comes down from the parent, the sibling's largest ${up.v} goes up")
                         + (if (left.leaf) "" else L.t("，左兄弟最右的子树改挂到本结点", ", and the sibling's rightmost subtree moves over")))
                    return
                }
                // 借不了：与右兄弟（没有就与左兄弟）合并，父结点里夹在中间的关键字下移
                val a = if (right != null) n else left!!
                val b = right ?: n
                val s = if (right != null) i else i - 1
                val sep = p.keys[s]
                act("merge T ${nodeRef(a)} ${nodeRef(b)}")
                a.keys.add(sep)
                a.keys.addAll(b.keys)
                a.kids.addAll(b.kids)
                p.keys.removeAt(s)
                p.kids.removeAt(s + 1)
                mark(sep, "active")
                var cap = L.t("兄弟结点都只有 $minKeys 个关键字，借不了 → 与${if (right != null) "右" else "左"}兄弟合并：父结点里的 ${sep.v} 下移，合成 ${a.text}",
                              "No sibling can lend (each has only $minKeys) → merge with the ${if (right != null) "right" else "left"} sibling: ${sep.v} comes down from the parent, giving ${a.text}")
                if (p === root && p.keys.isEmpty()) {
                    root = a
                    cap += L.sep + L.t("根被拿空，合并后的结点成为新根，树变矮一层", "the root is now empty, the merged node becomes the root and the tree loses a level")
                    emit(cap)
                    return
                }
                if (p !== root && p.keys.size < minKeys) {
                    mark(p, "wrong")
                    cap += L.sep + L.t("父结点只剩 ${p.keys.size} 个，也要调整", "the parent is left with ${p.keys.size}, fix it too")
                }
                emit(cap)
                n = p
            }
        }

        fun finish() {
            begin()
            if (acts.isNotEmpty()) {
                val h = if (root == null) 0 else depth(leaves()[0]) + 1
                emit(L.t("完成：树高 $h", "Done: height $h"))
            }
        }
    }
}
