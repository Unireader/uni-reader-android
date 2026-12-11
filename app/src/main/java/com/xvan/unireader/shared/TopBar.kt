package com.xvan.unireader.shared

import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import com.xvan.unireader.R
import com.xvan.unireader.shared.Ui.setActive
import kotlin.math.max

/**
 * 阅读顶栏，**模式1 与模式2 共用这一份**（`ANDROID-STANDALONE-PLAN.md §4`）。
 *
 * 从前两边各写一份：同一批按钮、同一套文案、要求"逐字一致"，却靠人肉同步——已经飘了。
 * 现在按钮的形状、开关态的表达、溢出菜单的行为都在这里定义一次，两边只声明"我有哪几个键、按下去干什么"。
 *
 * 形态（用户 2026-07-30 定）：**全图标单行 + 右侧溢出菜单**。
 * - 模式键的图标随当前模式变（铅笔 / 橡皮 / 四向箭头 / 虚线绳圈），点一下轮换。
 * - 开关类按下去是 accent 底色 + accent 图标，不再靠给文案加"✓"。
 * - 「切换笔」只在笔模式下出现（[setVisible]），并染当前笔的颜色（[setTint]）。
 *
 * **2026-09-26 起顶栏上放什么由 [tools]（[Toolbox]）决定**：每颗键都是一颗可自由编组的工具，用户可以把整组拖出去
 * 浮着、拖回来，长按把手打开编辑面板换组 / 收进 ⋯。顶栏自己只剩四段：最左「固定在左」的组（[pinArea]，不滚动）、
 * 中间其余并在顶栏里的组（[dockArea]，排不下横向滚动）、「固定在右」的组（[pinRightArea]，不滚动）、最右的 ⋯。
 * 页码与模式2 的延迟读数也是工具（默认在右侧固定的「状态」组里）。
 * ⋯ 里 = 固定组放不下被收起来的 + 哪组都不在的工具 + [overflowItems] + 「编辑工具栏…」（常驻：固定组没有把手，
 * 编辑面板要从这里进），勾选态**每次弹出现算**，不缓存。
 */
class TopBar(
    private val a: Activity,
    /** 工具栏布局与折叠状态记在哪份本机记录里（测试用另一份，不碰用户的布局） */
    prefsName: String = PREFS,
) {

    companion object {
        const val TAG = "UniReader/TopBar"
        const val PREFS = "toolbars"
        private const val PREF_EXPANDED = "multiRow"

        /**
         * 一条栏的高度。跟着 [Ui.TOUCH] 一起收（2026-09-02 用户要求整体缩 15%：56→48）——
         * 按钮 41dp + 上下各 3.5dp 的气口，比按钮自己高一点点，密排时才不显得挤。
         */
        const val BAR_H = 48

        /**
         * 模式 → 图标（`MODE_NOTE/ERASE/PAGE/LASSO`，顺序与 `PadConst.MODE_LABELS` 一致）。
         * 笔记模式用**铅笔**而不是 `ic_pen` 那支马克笔：笔模式下这颗键与「切换笔」是邻居，
         * 同一支笔出现两次没人分得清谁是谁（`tools/icons/gen.py` 里 `mode_pen` 的注释同此）。
         */
        fun modeIcon(mode: Int): Int = when (mode) {
            MODE_ERASE -> R.drawable.ic_mode_eraser
            MODE_PAGE -> R.drawable.ic_mode_pan
            MODE_LASSO -> R.drawable.ic_mode_lasso
            MODE_TEXT -> R.drawable.ic_mode_text   // 模式1 专属（选字），模式2 循环不到这一档
            else -> R.drawable.ic_mode_pen
        }
    }

    /** 溢出菜单的一项。[checked] 非空即渲染成可勾选项（原生 checkable） */
    class MenuItem(val title: String, val checked: Boolean? = null, val enabled: Boolean = true, val onClick: () -> Unit)

    /** 可自由编组的工具（顶栏上的键、画板 / 草稿纸控制栏、⋯ 里的操作都登记在这里） */
    val tools = Toolbox(a, this, prefsName)

    /** 并在顶栏里的**固定**组：排在最左、不跟着横向滚动（由 [Toolbox] 管） */
    val pinArea = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /**
     * 并在顶栏里的组按先后摆在这里（由 [Toolbox] 管）。折叠时只放不固定的组、排不下单行横向滚动；
     * 展开时固定在左的组也放进来（排在前面），第一行放不下的组挪进盖在内容上的浮层（[moreArea] / [extraPanel]）
     * （2026-12-11 用户定，见 [expanded]）。
     */
    val dockArea = FlowRow(a, Ui.dp(a, BAR_H))

    /** 并在顶栏里的**固定在右**的组：排在 ⋯ 左边、不跟着横向滚动（由 [Toolbox] 管） */
    val pinRightArea = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /** 最右一段：固定在右的组 + ⋯（⋯ 是编辑工具栏的入口，永远在最右、不是可摆放的工具） */
    private val tail = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val keyed = HashMap<String, ImageButton>()

    /** 页码/缩放。点它跳页（两模式同）——文案格式统一走 [setPageLabel] */
    val pageLabel: TextView = TextView(a).apply {
        text = "— / —"
        textSize = 13f
        maxLines = 1
        setTextColor(Ui.col(a, R.color.bar_on_variant))
        val h = Ui.dp(a, 6)
        setPadding(Ui.dp(a, 8), h, Ui.dp(a, 8), h)
        background = Ui.rippleOver(a, null, Ui.RADIUS, Ui.barOn(a))
    }

    /**
     * 页码 + 缩放的**唯一**格式化处（从前模式1 用全角空格、模式2 用两个半角空格，就是这么飘的）。
     * 缩放 100% 时不显示——它只在偏离时才是信息，而顶栏的横向空间比这条信息值钱。
     */
    fun setPageLabel(page: String, zoom: String) {
        val s = if (zoom == "100%") page else "$page · $zoom"
        if (pageLabel.text?.toString() == s) return
        pageLabel.text = s
        // 文字变长时右侧尾段（固定在右的组 + ⋯）要跟着重量。这里常在布局回调里被调（画布 onLayout → 刷 HUD），
        // 那一刻 TextView 的 requestLayout 会被本轮布局吞掉 → 尾段停在旧宽度、⋯ 被挤出去半截（用户 2026-09-27 报，
        // dumpsys 实测尾段 220px = 旧页码 117 + ⋯ 103，而页码已是 163）。post 到下一拍补一次。
        pageLabel.post { pageLabel.requestLayout() }
    }

    /** ⋯ 里除工具以外的固定项（每次弹出时现算）。工具本身不写在这里——它们由 [tools] 决定在不在 ⋯ 里 */
    var overflowItems: (() -> List<MenuItem>)? = null

    private val overflowBtn = Ui.iconButton(a, R.drawable.ic_more, "更多", Ui.barOn(a)) { showOverflow() }.apply {
        setOnLongClickListener { tools.openEditor(); true }
    }

    private val prefs = a.getSharedPreferences(prefsName, Activity.MODE_PRIVATE)

    /**
     * 多行（2026-12-11 用户：「工具栏可以支持多栏吗？多栏也可以折叠为一栏」）：展开时一行排不下的组摆进顶栏下面
     * 盖在内容上的浮层里、自动折行（不往 ⋯ 里收，顶栏与画布高度不变），折叠时回到原来的单行（中间那段横向滚动、
     * 固定组放不下的收进 ⋯）。
     * 记在本机、两模式共用。只在一行确实排不下时才露出 [foldBtn]。
     */
    var expanded: Boolean = prefs.getBoolean(PREF_EXPANDED, true)
        private set

    private val foldBtn: ImageButton = Ui.iconButton(a, R.drawable.ic_chevron_up, a.getString(R.string.tools_fold_bar), Ui.barOn(a)) {
        setExpanded(!expanded)
    }.apply { visibility = View.GONE }

    /** 一整条（含状态栏让位 + 底部 1px 细线）。**永远一行高**（多出来的行在 [extraPanel] 里盖在内容上），画布按 [height] 让开 */
    val view: LinearLayout

    /** 非固定组的那一段（折叠时）：吃掉固定区与 [tail] 之外的全部宽度，排不下就横向滚动（2026-09-26 用户定：滚动，不往 ⋯ 里收） */
    private val iconScroll = HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
    }

    /** 顶栏那一行，排法见 [ContentRow] */
    private val contentRow = ContentRow()

    /**
     * 展开时第一行放不下的组（按先后，从第一颗放不下的组起往后全部）：折成几行，摆在 [extraPanel] 里。
     * 一组比一整行还宽才在组内折。
     */
    val moreArea = FlowRow(a, Ui.dp(a, BAR_H)).apply { wrap = true }

    /**
     * 多出来的行：**盖在内容上的一块**（2026-12-11 用户：「多行工具需要覆盖在主内容上，不能占用垂直空间」），
     * 紧贴顶栏下沿、与顶栏同底色，挂在宿主根布局上（[attachOverlay]）；顶栏与画布的高度都不变。
     * 吃掉落在它上面的触摸（不穿到页面上）。只在展开且确有放不下的组时显示。
     */
    internal val extraPanel = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        visibility = View.GONE
        setBackgroundColor(Ui.col(a, R.color.bar_scrim))
        setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0)
        addView(moreArea, LinearLayout.LayoutParams(-1, -2))
        addView(
            View(a).apply { setBackgroundColor(Ui.col(a, R.color.bar_outline)) },
            LinearLayout.LayoutParams(-1, 1),
        )
    }

    private var overlayRoot: FrameLayout? = null

    /**
     * 顶栏的那一行（永远一行高）：固定在左 | 中间那段 | 尾段（固定在右 + 折叠键 + ⋯）。
     * 中间那段折叠时是 [iconScroll]（排不下横向滚动），展开时是 [dockArea]（只放第一行放得下的组，其余在 [moreArea]）。
     */
    private inner class ContentRow : android.view.ViewGroup(a) {
        private val lineH = Ui.dp(a, BAR_H)
        private val exact = { v: Int -> MeasureSpec.makeMeasureSpec(max(0, v), MeasureSpec.EXACTLY) }
        private val atMost = { v: Int -> MeasureSpec.makeMeasureSpec(max(0, v), MeasureSpec.AT_MOST) }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val w = MeasureSpec.getSize(widthSpec)
            tail.measure(atMost(w), exact(lineH))
            if (expanded) {
                pinArea.measure(exact(0), exact(lineH))
                dockArea.measure(exact(w - tail.measuredWidth), exact(lineH))
            } else {
                pinArea.measure(atMost(w - tail.measuredWidth), exact(lineH))
                iconScroll.measure(exact(w - tail.measuredWidth - pinArea.measuredWidth), exact(lineH))
            }
            setMeasuredDimension(w, lineH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            tail.layout(w - tail.measuredWidth, 0, w, tail.measuredHeight)
            pinArea.layout(0, 0, pinArea.measuredWidth, pinArea.measuredHeight)
            val mid = if (expanded) dockArea else iconScroll
            val x = pinArea.measuredWidth
            mid.layout(x, 0, x + mid.measuredWidth, mid.measuredHeight)
        }
    }

    private fun placeDock() {
        moveAllInto(dockArea)
        (dockArea.parent as? android.view.ViewGroup)?.removeView(dockArea)
        (iconScroll.parent as? android.view.ViewGroup)?.removeView(iconScroll)
        if (expanded) {
            contentRow.addView(dockArea, android.view.ViewGroup.LayoutParams(-1, Ui.dp(a, BAR_H)))
        } else {
            iconScroll.addView(dockArea, FrameLayout.LayoutParams(-2, Ui.dp(a, BAR_H)))
            contentRow.addView(iconScroll, android.view.ViewGroup.LayoutParams(-1, Ui.dp(a, BAR_H)))
        }
        foldBtn.setImageResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down)
        foldBtn.contentDescription = a.getString(if (expanded) R.string.tools_fold_bar else R.string.tools_unfold_bar)
    }

    /** [dockArea] 与 [moreArea] 里的组按先后排成一列 */
    private fun dockedRows(): List<View> =
        List(dockArea.childCount) { dockArea.getChildAt(it) } + List(moreArea.childCount) { moreArea.getChildAt(it) }

    /** 把 [moreArea] 里的组挪回 [dockArea] 末尾（折叠时 / 重新分配前） */
    private fun moveAllInto(target: FlowRow) {
        val rows = dockedRows()
        dockArea.removeAllViews()
        moreArea.removeAllViews()
        for (v in rows) target.addView(v, android.view.ViewGroup.LayoutParams(-2, -2))
    }

    fun setExpanded(on: Boolean) {
        if (expanded == on) return
        expanded = on
        prefs.edit().putBoolean(PREF_EXPANDED, on).apply()
        placeDock()
        tools.rebuild()   // 固定在左的组换地方（展开时并进中间那段），整套重摆
    }

    /**
     * 宿主根布局建好后调一次（[Toolbox.attach] 里）：把 [extraPanel] 挂上去（插在 [below] 之下，抽屉照旧盖在最上面）。
     * 之后根布局每排一次就重新分配一次哪些组放得下第一行、摆正浮层位置（只在真变了时才动视图）。
     */
    internal fun attachOverlay(root: FrameLayout, below: View?) {
        overlayRoot = root
        (extraPanel.parent as? android.view.ViewGroup)?.removeView(extraPanel)
        val lp = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        val idx = below?.let { root.indexOfChild(it) } ?: -1
        if (idx >= 0) root.addView(extraPanel, idx, lp) else root.addView(extraPanel, lp)
        root.viewTreeObserver.addOnGlobalLayoutListener { requestSync() }
    }

    private var syncPosted = false

    /** 布局回调里不能改视图树（会被本轮布局吞掉），合并到下一拍 */
    private fun requestSync() {
        if (syncPosted) return
        syncPosted = true
        view.post {
            syncPosted = false
            distribute()
            syncFoldBtn()
            syncOverlay()
        }
    }

    /**
     * 展开时按先后把组分到第一行（[dockArea]，宽 = 整行减尾段）与浮层（[moreArea]）：从第一个放不下的组起，后面全进浮层，
     * 先后不变。组宽按「排成一行」的自然宽度算（与它眼下在哪无关），所以分配结果只取决于宽度，不会来回跳。
     */
    private fun distribute() {
        if (!expanded) {
            if (moreArea.childCount > 0) moveAllInto(dockArea)
            return
        }
        if (contentRow.width <= 0) return
        val avail = contentRow.width - tail.width
        val rows = dockedRows()
        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        var x = 0
        var k = 0
        for (v in rows) {
            if (v.visibility != View.GONE) {
                v.measure(unspec, unspec)
                val w = (v as? FlowRow)?.naturalWidth ?: v.measuredWidth
                if (x + w > avail) break
                x += w
            }
            k++
        }
        if (k == dockArea.childCount) return
        dockArea.removeAllViews()
        moreArea.removeAllViews()
        rows.forEachIndexed { i, v -> (if (i < k) dockArea else moreArea).addView(v, android.view.ViewGroup.LayoutParams(-2, -2)) }
    }

    private fun moreHasLive(): Boolean = List(moreArea.childCount) { moreArea.getChildAt(it) }.any { it.visibility != View.GONE }

    /** 浮层露不露、贴在哪：展开 + 浮层里有东西 + 顶栏显示着；上沿贴顶栏下沿（含状态栏让位） */
    private fun syncOverlay() {
        val root = overlayRoot ?: return
        val on = expanded && moreHasLive() && view.isShown
        val v = if (on) View.VISIBLE else View.GONE
        if (extraPanel.visibility != v) extraPanel.visibility = v
        if (!on) return
        val rl = IntArray(2).also { root.getLocationInWindow(it) }
        val bl = IntArray(2).also { view.getLocationInWindow(it) }
        val top = bl[1] - rl[1] + view.height
        val lp = extraPanel.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.topMargin != top) {
            lp.topMargin = top
            extraPanel.layoutParams = lp
        }
    }

    /**
     * 折叠键露不露 = 一行排不下：展开时浮层里有组；折叠时中间那段要滚动、或有固定组的键收进了 ⋯。
     * 露出来只会让地方更窄（排不下的仍排不下），藏起来是因为排得下（藏了更排得下），所以不会来回跳。
     */
    private fun syncFoldBtn() {
        val need = if (expanded) moreHasLive()
        else (iconScroll.width > 0 && dockArea.width > iconScroll.width) || tools.anySpilled()
        val v = if (need) View.VISIBLE else View.GONE
        if (foldBtn.visibility != v) foldBtn.visibility = v
    }

    /** 测试用：折叠键此刻露着没有 */
    internal fun foldShown(): Boolean = foldBtn.visibility == View.VISIBLE

    init {
        contentRow.addView(pinArea, android.view.ViewGroup.LayoutParams(-2, Ui.dp(a, BAR_H)))
        contentRow.addView(tail, android.view.ViewGroup.LayoutParams(-2, Ui.dp(a, BAR_H)))
        tail.addView(pinRightArea, LinearLayout.LayoutParams(-2, -1))
        tail.addView(foldBtn)
        tail.addView(overflowBtn)
        placeDock()
        contentRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> requestSync() }
        // 页码也是一颗可摆放的工具（默认在右侧固定的「状态」组里，见 ToolLayout.defaults）
        tools.register("pageLabel", a.getString(R.string.tools_page_label), pageLabel)
        view = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true   // 挡住触摸穿透到画布
            setBackgroundColor(Ui.col(a, R.color.bar_scrim))
            setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0)
            addView(contentRow, LinearLayout.LayoutParams(-1, -2))
            addView(
                View(a).apply { setBackgroundColor(Ui.col(a, R.color.bar_outline)) },
                LinearLayout.LayoutParams(-1, 1),
            )
        }
    }

    /**
     * 固定组最多能占多宽：整行减去右侧固定区，再给滚动段留一颗键的位置（固定组多到连这都放不下，
     * [Toolbox] 才把放不下的收进 ⋯）。还没布局过时 0。
     */
    internal fun pinAvailWidth(): Int {
        if (contentRow.width <= 0) return 0
        val fold = if (foldBtn.visibility == View.VISIBLE) foldBtn.width else 0
        return max(0, contentRow.width - overflowBtn.width - fold - Ui.dp(a, Ui.TOUCH))
    }

    /**
     * 登记一颗按钮工具（放在哪由 [tools] 的布局决定，不一定在顶栏上）。[key] 用于之后改图标/改开关态
     * （见 [setIcon]/[setActive]），也是布局里认它的名字。
     * [desc] 是无障碍文案，同时是 ⋯ 菜单里那一行与编辑面板里的名字，所以要写成「做什么」而不是「叫什么」。
     *
     * [spillFirst]：顶栏排不下先收这个。给「上一页/下一页」这类**有别的办法完成**的操作用。
     * [toggle]：开关类（⋯ 里画成可勾选项，勾没勾按 [setActive] 设的状态）。
     * [available]：此刻能不能用（如「夜间模式」只在开着 PDF 时）；不能用的不显示、也不进 ⋯
     * （编辑面板勾了「显示暂时不能用的按钮」时改成灰着显示，见 [Toolbox.showDisabled]）。
     */
    fun icon(
        key: String,
        iconRes: Int,
        desc: String,
        spillFirst: Boolean = false,
        toggle: Boolean = false,
        available: () -> Boolean = { true },
        onClick: () -> Unit,
    ): ImageButton {
        val b = Ui.iconButton(a, iconRes, desc, Ui.barOn(a), onClick)
        keyed[key] = b
        tools.register(key, desc, b, toggle = toggle, spillFirst = spillFirst, available = available)
        return b
    }

    /**
     * 此刻这个键能不能用（不能用 = 拿走；编辑面板勾了「显示暂时不能用的按钮」时改成灰着显示、点了没反应，
     * 由 [Toolbox] 统一决定，所以这里不直接改按钮的 visibility）。置灰但仍在用的场合用 [setEnabled]。
     */
    fun setVisible(key: String, visible: Boolean) {
        if (key !in keyed) return
        tools.setHostHidden(key, !visible)
    }

    /** 给某个键的图标染色（「切换笔」染当前笔色）；null = 回默认 barOn */
    fun setTint(key: String, color: Int?) {
        keyed[key]?.imageTintList = ColorStateList.valueOf(color ?: Ui.barOn(a))
    }

    fun setIcon(key: String, iconRes: Int) {
        keyed[key]?.setImageResource(iconRes)
    }

    fun setActive(key: String, active: Boolean) {
        keyed[key]?.setActive(active, Ui.barOn(a), Ui.accent(a))
    }

    fun setEnabled(key: String, enabled: Boolean) {
        keyed[key]?.let {
            if (it.isEnabled == enabled) return
            it.isEnabled = enabled; it.alpha = if (enabled) 1f else 0.35f
            tools.requestRefresh()   // 灰着显示的那层淡要跟着换（别叠两层淡）
        }
    }

    /** 拖着一组工具经过顶栏时高亮（松手就并进来） */
    fun setDropHighlight(on: Boolean) {
        if ((view.foreground != null) == on) return
        view.foreground = if (on) android.graphics.drawable.ColorDrawable(
            (Ui.col(a, R.color.accent_container) and 0x00FFFFFF) or (0x80 shl 24),
        ) else null
    }

    private fun showOverflow() {
        // 被挤下去 / 收进来的工具排在最前：用户是在这儿"找"它们，不是在浏览设置
        val list = tools.overflow() + (overflowItems?.invoke() ?: emptyList()) +
            MenuItem(a.getString(R.string.tools_edit_menu)) { tools.openEditor() }
        val menu = PopupMenu(a, overflowBtn, Gravity.END)
        list.forEachIndexed { i, item ->
            // 禁用项文字显式染淡：系统（MIUI）只把禁用项淡一点点，不是开关的那几项几乎看不出来（用户 2026-09-27 报）
            val title: CharSequence = if (item.enabled) item.title else android.text.SpannableString(item.title).apply {
                val c = (Ui.onSurface(a) and 0x00FFFFFF) or (0x61 shl 24)   // 38% 不透明，Material 的禁用文字口径
                setSpan(android.text.style.ForegroundColorSpan(c), 0, length, 0)
            }
            val mi = menu.menu.add(Menu.NONE, i, i, title)
            if (item.checked != null) {
                mi.isCheckable = true
                mi.isChecked = item.checked
            }
            mi.isEnabled = item.enabled
        }
        menu.setOnMenuItemClickListener { mi ->
            list.getOrNull(mi.itemId)?.onClick?.invoke()
            true
        }
        menu.show()
    }

    /**
     * 让开状态栏。返回整条的**总高度**（含让位），画布拿它当上边距。
     * 与从前一样必须在 insets 回调里调——刘海/挖孔机型上状态栏高度不是常数。
     */
    fun applyTopInset(top: Int): Int {
        view.setPadding(Ui.dp(a, 4), top, Ui.dp(a, 4), 0)
        return Ui.dp(a, BAR_H) + 1 + top
    }

    /** 没有 insets 时（模式2 沉浸全屏）的高度。展开成多行也不变（多出来的行盖在内容上，见 [extraPanel]） */
    fun height(): Int = Ui.dp(a, BAR_H) + 1
}

/** 顶栏之外的浮层（状态胶囊等）要贴着它底下时用；两模式共用同一个数值 */
fun barFloatMargin(a: Activity): Int = Ui.dp(a, 10)

/** 让 [FrameLayout] 里的浮层避开顶栏，语义比到处写 `Gravity.TOP or …` 清楚 */
fun FrameLayout.LayoutParams.below(barH: Int) = apply { topMargin = barH }

/**
 * 顶栏上一组工具 / 整个中间那段用的横排：**给了宽度就折行**（[wrap] 开着时），不给（`UNSPECIFIED`，如放在
 * `HorizontalScrollView` 里）就排成一行。每行至少 [minLine] 高，子视图在行里竖直居中、按自己的 LayoutParams 定尺寸。
 * 一个子视图比一整行还宽时单独占一行（它自己是 [FlowRow] 的话会在里面再折）。
 * [naturalWidth] = 全排成一行要多宽（子视图是 [FlowRow] 的取它自己的 [naturalWidth]），顶栏拿它判断要不要露折叠键。
 */
class FlowRow(c: android.content.Context, var minLine: Int = 0) : android.view.ViewGroup(c) {
    var wrap = false
    var naturalWidth = 0
        private set

    private class Line(var h: Int = 0, val views: ArrayList<View> = ArrayList())

    private val lines = ArrayList<Line>()

    private fun childSpec(size: Int, avail: Int): Int = when {
        size >= 0 -> MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        avail in 1 until Int.MAX_VALUE / 2 -> MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST)
        else -> MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val folding = wrap && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
        val avail = if (folding) max(1, MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight) else Int.MAX_VALUE / 2
        lines.clear()
        var line = Line()
        var x = 0
        var maxW = 0
        var natural = 0
        for (i in 0 until childCount) {
            val ch = getChildAt(i)
            if (ch.visibility == View.GONE) continue
            val lp = ch.layoutParams
            // 竖直方向：match_parent 也按一行高给（行高是本类定的），其余按 LayoutParams
            val hs = if (lp.height == LayoutParams.MATCH_PARENT && minLine > 0) {
                MeasureSpec.makeMeasureSpec(minLine, MeasureSpec.EXACTLY)
            } else childSpec(lp.height, 0)
            ch.measure(childSpec(lp.width, if (folding) avail else 0), hs)
            natural += (ch as? FlowRow)?.naturalWidth ?: ch.measuredWidth
            if (x > 0 && x + ch.measuredWidth > avail) {
                lines.add(line); line = Line(); x = 0
            }
            line.views.add(ch)
            line.h = max(line.h, max(minLine, ch.measuredHeight))
            x += ch.measuredWidth
            maxW = max(maxW, x)
        }
        if (line.views.isNotEmpty() || lines.isEmpty()) {
            if (line.h == 0) line.h = minLine
            lines.add(line)
        }
        naturalWidth = natural + paddingLeft + paddingRight
        val w = maxW + paddingLeft + paddingRight
        val h = lines.sumOf { it.h } + paddingTop + paddingBottom
        setMeasuredDimension(
            if (MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthSpec) else resolveSize(w, widthSpec),
            resolveSize(h, heightSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var y = paddingTop
        for (line in lines) {
            var x = paddingLeft
            for (ch in line.views) {
                val top = y + (line.h - ch.measuredHeight) / 2
                ch.layout(x, top, x + ch.measuredWidth, top + ch.measuredHeight)
                x += ch.measuredWidth
            }
            y += line.h
        }
    }
}
