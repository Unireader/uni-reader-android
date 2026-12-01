package com.xvan.unireader.shared.anim

// B 树 / B+ 树元素 `btree`（`ANIM-BLOCK-PLAN.md §17`）：状态与动作。Mac `Sources/Anim/AnimBTree.swift` 的 Kotlin 版，逐条照抄
// （跨端向量 `spike/anim-vectors.txt` 逐行比）。结点、关键字各有稳定 id：分裂 / 合并 / 借关键字时关键字按 id 配对，画面上是滑过去。
// 孩子数 = 关键字数 + 1 是 B 树写法；孩子数 = 关键字数是 408 的 B+ 树写法（分支关键字 = 子树最大值）。
// 本端状态是就地改的：每个动作都先校验完再动手，出错时状态不变（同 Mac 的值类型写法）。

class AnimBKey(val id: Int, var value: String, var tone: AnimTone) {
    fun copy() = AnimBKey(id, value, tone)
}

class AnimBNode(val id: Int, val keys: MutableList<AnimBKey>, val children: MutableList<Int>, var tone: AnimTone,
                /** 结点右上角的小字（`label T[@20] "…"`）；空 = 不画。 */
                var label: String = "") {
    fun copy() = AnimBNode(id, keys.mapTo(ArrayList()) { it.copy() }, ArrayList(children), tone, label)
}

class AnimBTreeState(val nodes: MutableMap<Int, AnimBNode> = HashMap(), var root: Int? = null) {
    fun copy() = AnimBTreeState(nodes.mapValuesTo(HashMap()) { it.value.copy() }, root)

    /** 按层（自根而下、每层从左到右）列出结点和它在第几层。 */
    fun levels(): List<Pair<Int, Int>> {
        val r = root ?: return emptyList()
        val out = ArrayList<Pair<Int, Int>>()
        val queue = ArrayDeque(listOf(r to 0))
        while (queue.isNotEmpty()) {
            val (id, d) = queue.removeFirst()
            val n = nodes[id] ?: continue
            out.add(id to d)
            for (c in n.children) queue.addLast(c to d + 1)
        }
        return out
    }

    /** 关键字的写法：`25` = 离根最近的那个（同层取最左），`25/2` = 第 2 层的那个。返回（结点, 第几个关键字）。 */
    fun locate(ref: String): Pair<Int, Int>? {
        var value = ref
        var depth: Int? = null
        val slash = ref.lastIndexOf('/')
        if (slash >= 0) ref.substring(slash + 1).toIntOrNull()?.let { value = ref.substring(0, slash); depth = it }
        for ((id, d) in levels()) {
            if (depth != null && d != depth) continue
            val i = nodes[id]!!.keys.indexOfFirst { it.value == value }
            if (i >= 0) return id to i
        }
        return null
    }

    /** 结点的写法：`25` / `25/2` = 这个关键字所在的结点；`<30` / `>30` = 关键字 30 左边 / 右边的那个孩子。 */
    fun locateNode(ref: String): Int? {
        val c = ref.firstOrNull()
        if (c == '<' || c == '>') {
            val (n, i) = locate(ref.substring(1)) ?: return null
            val node = nodes[n] ?: return null
            val slot = if (c == '<') i else i + 1
            return node.children.getOrNull(slot)
        }
        return locate(ref)?.first
    }

    fun parent(id: Int): Pair<Int, Int>? {
        for ((pid, n) in nodes) {
            val slot = n.children.indexOf(id)
            if (slot >= 0) return pid to slot
        }
        return null
    }

    val depth: Int get() = (levels().maxOfOrNull { it.second } ?: -1) + 1

    val keyCount: Int get() = nodes.values.sumOf { it.keys.size }

    /** 叶子（没有孩子的结点）从左到右。 */
    fun leaves(): List<Int> {
        val out = ArrayList<Int>()
        fun walk(id: Int) {
            val n = nodes[id] ?: return
            if (n.children.isEmpty()) out.add(id) else n.children.forEach { walk(it) }
        }
        root?.let { walk(it) }
        return out
    }

    /** 整棵树的括号写法（状态摘要用）。 */
    fun serialized(keyText: (AnimBKey) -> String, nodeText: (AnimBNode) -> String): String {
        fun ser(id: Int): String {
            val n = nodes[id] ?: return "?"
            return n.keys.joinToString("|") { keyText(it) } + nodeText(n) + "(" + n.children.joinToString(" ") { ser(it) } + ")"
        }
        return root?.let { ser(it) } ?: "_"
    }
}

object AnimBTree {
    fun initial(decl: AnimTreeDecl?, newID: () -> Int): AnimBTreeState {
        val t = AnimBTreeState()
        fun build(d: AnimTreeDecl?): Int? {
            if (d == null) return null
            val id = newID()
            val keys = d.value.split("|").mapTo(ArrayList()) { AnimBKey(newID(), it, AnimTone.NORMAL) }
            val kids = d.children.mapNotNullTo(ArrayList()) { build(it) }
            t.nodes[id] = AnimBNode(id, keys, kids, AnimTone.NORMAL)
            return id
        }
        t.root = build(decl)
        return t
    }

    /** 两个关键字比大小：都是数就按数比，否则按字符串比。 */
    fun keyLess(a: String, b: String): Boolean {
        val x = a.toDoubleOrNull()
        val y = b.toDoubleOrNull()
        if (x != null && y != null) return x < y
        return a < b
    }

    /** `btree` 上的动作。返回 false = 不是 btree 的（交给别处）。 */
    fun apply(action: AnimAction, state: AnimSceneState, kinds: Map<String, AnimElementKind>, newID: () -> Int): Boolean {
        fun isB(name: String) = kinds[name] is AnimElementKind.BTree
        fun key(t: AnimBTreeState, name: String, ref: String) = t.locate(ref) ?: throw AnimParseError("$name has no key $ref")
        fun nodeRef(t: AnimBTreeState, name: String, ref: String) = t.locateNode(ref) ?: throw AnimParseError("$name has no node $ref")
        /** `@25` / `@25/1` = 25 所在的整个结点；返回（树, 结点, 第几个关键字 / null = 整个结点）。 */
        fun target(t: AnimTarget): Triple<AnimBTreeState, Int, Int?>? {
            val tree = state.btrees[t.name] ?: return null
            val k = t.key ?: return null
            if (k.startsWith("@")) return Triple(tree, nodeRef(tree, t.name, k.substring(1)), null)
            val (n, i) = key(tree, t.name, k)
            return Triple(tree, n, i)
        }
        when {
            (action is AnimAction.Mark && isB(action.target.name) && action.target.key != null)
                || (action is AnimAction.Unmark && isB(action.target.name) && action.target.key != null) -> {
                val t = if (action is AnimAction.Mark) action.target else (action as AnimAction.Unmark).target
                val tone = if (action is AnimAction.Mark) action.tone else AnimTone.NORMAL
                val (tree, node, index) = target(t) ?: return true
                if (index != null) tree.nodes[node]!!.keys[index].tone = tone else tree.nodes[node]!!.tone = tone
            }
            action is AnimAction.Label && isB(action.target.name) -> {
                val t = action.target
                val (tree, node, _) = target(t) ?: throw AnimParseError("label takes a key of ${t.name}, like ${t.name}[20]")
                tree.nodes[node]!!.label = action.text
            }
            action is AnimAction.SetValue && isB(action.target.name) -> {
                val t = action.target
                val hit = target(t)
                val index = hit?.third ?: throw AnimParseError("set takes one key, like ${t.name}[20]")
                hit.first.nodes[hit.second]!!.keys[index].value = action.value
            }
            action is AnimAction.Swap && isB(action.a.name) -> {
                val tree = state.btrees[action.a.name] ?: return true
                val x = key(tree, action.a.name, action.a.key ?: "")
                val y = key(tree, action.a.name, action.b.key ?: "")
                val kx = tree.nodes[x.first]!!.keys[x.second]
                tree.nodes[x.first]!!.keys[x.second] = tree.nodes[y.first]!!.keys[y.second]
                tree.nodes[y.first]!!.keys[y.second] = kx
            }
            action is AnimAction.InsertTree && isB(action.name) -> {
                val name = action.name
                if (action.parent != null || action.side != null) throw AnimParseError("$name is a btree: use insert $name KEY into KEY")
                val tree = state.btrees[name] ?: return true
                val r = tree.root
                if (r != null) {
                    val rn = tree.nodes[r]!!
                    if (rn.keys.isNotEmpty() || rn.children.isNotEmpty()) throw AnimParseError("$name is not empty: use insert $name ${action.value} into KEY")
                    rn.keys.clear()
                    rn.keys.add(AnimBKey(newID(), action.value, AnimTone.NEW))
                } else {
                    val id = newID()
                    tree.nodes[id] = AnimBNode(id, arrayListOf(AnimBKey(newID(), action.value, AnimTone.NEW)), ArrayList(), AnimTone.NORMAL)
                    tree.root = id
                }
            }
            action is AnimAction.InsertKey && isB(action.name) -> {
                val name = action.name
                val tree = state.btrees[name] ?: return true
                if (tree.keyCount >= 60) throw AnimParseError("btree: at most 60 keys")
                val n = tree.nodes[nodeRef(tree, name, action.into)]!!
                val at = n.keys.indexOfFirst { keyLess(action.value, it.value) }.let { if (it < 0) n.keys.size else it }
                n.keys.add(at, AnimBKey(newID(), action.value, AnimTone.NEW))
            }
            action is AnimAction.Remove && isB(action.name) -> {
                val name = action.name
                val tree = state.btrees[name] ?: return true
                val (n, i) = key(tree, name, action.key)
                val node = tree.nodes[n]!!
                node.keys.removeAt(i)
                // 根是叶子、被删空了 = 空树；别的结点删空了留着，等合并 / 借关键字收拾
                if (n == tree.root && node.keys.isEmpty() && node.children.isEmpty()) {
                    tree.nodes.remove(n)
                    tree.root = null
                    dropPointers(listOf(n), name, state)
                }
            }
            action is AnimAction.Split && isB(action.name) -> {
                val name = action.name
                val tree = state.btrees[name] ?: return true
                val ref = action.key
                val n = nodeRef(tree, name, ref)
                val node = tree.nodes[n]!!
                val idx = node.keys.indexOfFirst { it.value == action.at.split("/")[0] }
                if (idx < 0) throw AnimParseError("split: ${action.at} is not in the node of $ref")
                val parent = tree.parent(n)
                if (action.copy) {
                    // 408 的 B+ 树：左半边留到 at（含），右半边是新结点；at 复制一份上去，作为左半边的索引
                    if (idx >= node.keys.size - 1) throw AnimParseError("split $ref at ${action.at} copy: the right half would be empty")
                    val rightID = newID()
                    val byKeys = node.children.size == node.keys.size
                    val rightKeys = ArrayList(node.keys.subList(idx + 1, node.keys.size))
                    val rightKids = if (byKeys) ArrayList(node.children.subList(idx + 1, node.children.size)) else ArrayList()
                    if (byKeys) while (node.children.size > idx + 1) node.children.removeAt(node.children.size - 1)
                    while (node.keys.size > idx + 1) node.keys.removeAt(node.keys.size - 1)
                    tree.nodes[rightID] = AnimBNode(rightID, rightKeys, rightKids, AnimTone.NORMAL)
                    val up = AnimBKey(newID(), node.keys[idx].value, AnimTone.NEW)
                    if (parent != null) {
                        val p = tree.nodes[parent.first]!!
                        p.keys.add(minOf(parent.second, p.keys.size), up)
                        p.children.add(parent.second + 1, rightID)
                    } else {
                        val rootID = newID()
                        val top = AnimBKey(newID(), rightKeys.last().value, AnimTone.NEW)
                        tree.nodes[rootID] = AnimBNode(rootID, arrayListOf(up, top), arrayListOf(n, rightID), AnimTone.NORMAL)
                        tree.root = rootID
                    }
                } else {
                    // B 树：at 左边的留下，右边的成为新的右兄弟，at 本身上升到父结点（没有父结点就长出新根）
                    if (idx <= 0 || idx >= node.keys.size - 1) throw AnimParseError("split $ref at ${action.at}: split at a key in the middle (both halves non-empty)")
                    if (node.children.isNotEmpty() && node.children.size != node.keys.size + 1) throw AnimParseError("split: $ref's node needs one more child than keys")
                    val rightID = newID()
                    val up = node.keys[idx]
                    val rightKeys = ArrayList(node.keys.subList(idx + 1, node.keys.size))
                    var rightKids = ArrayList<Int>()
                    if (node.children.isNotEmpty()) {
                        rightKids = ArrayList(node.children.subList(idx + 1, node.children.size))
                        while (node.children.size > idx + 1) node.children.removeAt(node.children.size - 1)
                    }
                    while (node.keys.size > idx) node.keys.removeAt(node.keys.size - 1)
                    tree.nodes[rightID] = AnimBNode(rightID, rightKeys, rightKids, AnimTone.NORMAL)
                    if (parent != null) {
                        val p = tree.nodes[parent.first]!!
                        p.keys.add(minOf(parent.second, p.keys.size), up)
                        p.children.add(parent.second + 1, rightID)
                    } else {
                        val rootID = newID()
                        tree.nodes[rootID] = AnimBNode(rootID, arrayListOf(up), arrayListOf(n, rightID), AnimTone.NORMAL)
                        tree.root = rootID
                    }
                }
            }
            action is AnimAction.Merge && isB(action.name) -> {
                val name = action.name
                val tree = state.btrees[name] ?: return true
                val a = nodeRef(tree, name, action.key)
                val b = nodeRef(tree, name, action.with)
                val parent = tree.parent(a)
                if (parent == null || tree.nodes[parent.first]!!.children.getOrNull(parent.second + 1) != b) {
                    throw AnimParseError("merge ${action.key} ${action.with}: the node of ${action.with} must be the right sibling of the node of ${action.key}")
                }
                val (p, slot) = parent
                val pn = tree.nodes[p]!!
                val na = tree.nodes[a]!!
                val nb = tree.nodes[b]!!
                if (pn.children.size == pn.keys.size) {
                    // B+ 树：左结点的索引去掉，合并后的最大值仍是右结点原来那条索引
                    pn.keys.removeAt(slot)
                    na.keys.addAll(nb.keys)
                } else {
                    val sep = pn.keys.removeAt(slot)
                    na.keys.add(sep)
                    na.keys.addAll(nb.keys)
                }
                na.children.addAll(nb.children)
                pn.children.removeAt(slot + 1)
                tree.nodes.remove(b)
                dropPointers(listOf(b), name, state)
                if (p == tree.root && pn.children.size == 1) {
                    // 根被拿空：合并出的结点成为新根，树变矮
                    tree.nodes.remove(p)
                    tree.root = a
                    dropPointers(listOf(p), name, state)
                }
            }
            action is AnimAction.Borrow && isB(action.name) -> {
                val name = action.name
                val ref = action.key
                val tree = state.btrees[name] ?: return true
                val n = nodeRef(tree, name, ref)
                val (p, slot) = tree.parent(n) ?: throw AnimParseError("borrow: $ref's node is the root (no siblings)")
                val pn = tree.nodes[p]!!
                if (pn.children.size != pn.keys.size + 1) throw AnimParseError("borrow is for B-trees (the parent needs one more child than keys)")
                val right = action.side == AnimSide.RIGHT
                val s = if (right) slot + 1 else slot - 1
                if (s !in pn.children.indices) throw AnimParseError("borrow: $ref's node has no ${action.side.raw} sibling")
                val sib = tree.nodes[pn.children[s]]!!
                val me = tree.nodes[n]!!
                if (sib.keys.isEmpty()) throw AnimParseError("borrow: the ${action.side.raw} sibling has no key to lend")
                if (right) {
                    me.keys.add(pn.keys[slot])
                    pn.keys[slot] = sib.keys.removeAt(0)
                    if (sib.children.isNotEmpty()) me.children.add(sib.children.removeAt(0))
                } else {
                    me.keys.add(0, pn.keys[slot - 1])
                    pn.keys[slot - 1] = sib.keys.removeAt(sib.keys.size - 1)
                    if (sib.children.isNotEmpty()) me.children.add(0, sib.children.removeAt(sib.children.size - 1))
                }
            }
            action is AnimAction.Split -> throw AnimParseError(miss(action.name, kinds))
            action is AnimAction.Merge -> throw AnimParseError(miss(action.name, kinds))
            action is AnimAction.Borrow -> throw AnimParseError(miss(action.name, kinds))
            action is AnimAction.InsertKey -> throw AnimParseError(miss(action.name, kinds))
            else -> return false
        }
        return true
    }

    private fun miss(name: String, kinds: Map<String, AnimElementKind>) =
        if (kinds[name] == null) "no element “$name”" else "$name is not a btree"

    private fun dropPointers(ids: List<Int>, element: String, state: AnimSceneState) {
        for ((name, target) in state.pointers.entries.toList()) {
            if (target is AnimPointerTarget.Node && target.element == element && target.id in ids) state.pointers[name] = null
        }
    }
}
