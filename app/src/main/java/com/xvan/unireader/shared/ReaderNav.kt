package com.xvan.unireader.shared

/**
 * 阅读导航的**中立模型**：目录一项 / 书库一项。两模式共用（同 `Ink.kt` 之于笔迹）。
 *
 * 这两样东西两种模式都有，只是来源不同——模式2 从 Mac 的 `toc`/`library` 广播解出来，
 * 模式1 从本机 Pdfium 书签与工作区 SQLite 读出来。把形状定在 `shared/`，
 * [ReaderDrawer] 才能一份实现两模式共用（`pad`/`local` → `shared` 单向依赖，
 * `shared` 不许反过来认识 `WireCodec`）。
 */

/**
 * 目录一项，**先序拍平 + depth**（树结构在 [ReaderDrawer] 里按 depth 就地重建：
 * 前一项 depth 更小者即父）。线格式本来就是这么发的（`../docs/PROTOCOL.md §4.2` 的 `toc`），
 * 模式1 从 Pdfium 的嵌套书签递归拍平成同一形状。
 *
 * @param page 0-based 目标页；**-1 = 坏书签**（destination 解不出目标页，真实 PDF 里很常见），
 *   两模式一律渲染成不可点的灰行、不显示页码、不参与当前章节追踪。
 * @param frac 页内纵向归一化位置（0 = 页顶）。**模式1 恒 0**：Pdfium 的高层书签 API
 *   只给页号不给页内位置，跳过去只能落在页顶（章节从页中部起时会落在上一节末尾附近）。
 */
data class TocItem(val depth: Int, val page: Int, val frac: Float, val label: String)

/**
 * 一枚**书签**（`../docs/REQUIREMENTS.md §1.9`）：用户自己加的、带名字的定位记录。
 * 与 PDF 自带目录是两回事，但显示时与目录**合并成同一棵树**（规则见 [TocMerge]）。
 *
 * 来源同样按模式分：模式2 从 Mac 的 `bookmarks` 广播解出来，模式1 从工作区 SQLite 的
 * `note` 表（kind=5）读。列表恒按「页 → 页内位置 → 建立时刻」有序，**两端都别再自己排**。
 */
data class BookmarkItem(val id: String, val page: Int, val frac: Float, val title: String)

/**
 * 书库一项。[id] 的含义**由各模式自定**，[ReaderDrawer] 只负责原样回传给 `onOpenDoc`：
 * 模式2 是**库文档 id**（`library`/`openDoc` 那个 id 空间，见 `../docs/PROTOCOL.md §4.1` 的警告块），
 * 模式1 是本机 `library.sqlite` 的 `document.id`。[open] = 已经开着（模式2 = Mac 某个窗口里开着，
 * 模式1 = 已在某个标签页里）。
 */
data class LibItem(
    val id: String,
    val title: String,
    val open: Boolean,
    /** 一级分组（空串 = 未分组）。模式2 的 `library` 广播不带它 = 恒空，抽屉照旧不分段。 */
    val group: String = "",
    /** 行尾一句灰色小字（模式1：本机没有 PDF 的书写「未下载」）；空 = 不显示 */
    val note: String = "",
)

/**
 * 书库按分组分段（同 Mac 侧栏 `SidebarViewController`）：一个分组都没有 → 一段、没有小标题（标题 null）；
 * 否则「未分组」（标题空串，没有未分组的书就没有这一段）在前，其余分组按名字排。段内保持传进来的顺序。
 */
object DocGroups {
    /**
     * 一个分组「收起了」记成的键（书库页与抽屉共用一份收起状态，模式1 存在 `LibFoldState`）。
     * 未分组那一段、以及一个分组都没有时的整个文档列表都是 `doc:`。
     */
    fun foldKey(group: String) = "doc:$group"

    fun <T> sections(docs: List<T>, groupOf: (T) -> String): List<Pair<String?, List<T>>> {
        val names = docs.map(groupOf).filter { it.isNotEmpty() }.distinct().sorted()
        if (names.isEmpty()) return listOf(null to docs)
        val out = ArrayList<Pair<String?, List<T>>>()
        docs.filter { groupOf(it).isEmpty() }.takeIf { it.isNotEmpty() }?.let { out += "" to it }
        for (g in names) out += g to docs.filter { groupOf(it) == g }
        return out
    }
}

/**
 * 抽屉「笔记」一组的一行（工作区 Markdown 笔记，`../docs/MARKDOWN-NOTES-PLAN.md`；模式1 专属，模式2 不设 = 不显示）。
 * 整棵目录树**先序摊平**传过来（目录在前、笔记在后），[depth] 是缩进层级；目录的展开 / 收起由抽屉自己记。
 * [path] = 源内相对路径（目录 `数学` / 笔记 `数学/极限.md`），原样回传给宿主。
 */
/** [readOnly] = 服务器镜像里的（引用目录的只读副本）：不给「更多」（改名 / 删除）。 */
data class NoteNode(val path: String, val title: String, val depth: Int, val isFolder: Boolean, val open: Boolean, val readOnly: Boolean = false)

