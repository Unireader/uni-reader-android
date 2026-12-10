package com.xvan.unireader.shared

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import android.util.Log
import android.view.MotionEvent
import com.xvan.unireader.R
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

/**
 * 双指一帧拆成「平移」和「缩放」两份（2026-09-27 用户：双指滚动不要跟着缩放，但**不要先等一段再判意图**）。
 *
 * 前两版都撤了（`../docs/TODO.md`）：±5% 死区挡不住（向上划两指间距天然变十几个百分点）；`PinchIntent`
 * 先挪够 12dp 再定「滚动 / 缩放」——起手那一段不跟手。这一版**每帧**都算、没有起手判定、不锁定：
 *
 * - `ed` = 这一帧两指间距变了多少，`em` = 两指中点挪了多少（各做一次两帧平滑，去单帧抖动）。
 * - `r = ed / (ed + em)`：纯捏合中点几乎不动 → r≈1；一指按住一指外拉 → r≈0.67；
 *   双指往上滚时手指自然并拢，间距变化只有中点位移的一两成 → r≈0.1~0.2。
 * - 缩放只取 `(d / dPrev)^w`，`w` 由 r 在 [R0, R1] 之间平滑过渡到 0~1。平移照旧 100% 跟中点。
 *
 * 于是「滚的时候缩放被压住、捏的时候照常缩放」是逐帧连续的，同一次手势里先滚再捏也不用抬手。
 * 每次手势结束打一行 `UniReader/Pinch`（手指间距实际变了多少 / 真正缩放了多少 / 中点走了多远），
 * 门槛要调先看这行数据。
 */
class PinchSplit(private val density: Float) {
    private var ed = 0f
    private var em = 0f
    private var w = 0f
    private var frames = 0
    private var rawRatio = 1f
    private var appliedRatio = 1f
    private var midPath = 0f

    fun reset() {
        ed = 0f; em = 0f; w = 0f
        frames = 0; rawRatio = 1f; appliedRatio = 1f; midPath = 0f
    }

    /**
     * 这一帧该乘到 zoom 上的系数。[dPrev]/[d] 是两指间距（px），[dmx]/[dmy] 是中点这一帧的位移（px）。
     * 间距有下限（同原先 d0 的 40dp 下限），两指贴得很近时不至于一点抖动就大幅缩放。
     */
    fun factor(dPrev: Float, d: Float, dmx: Float, dmy: Float): Float {
        val floor = MIN_SPAN * density
        val a = max(floor, dPrev)
        val b = max(floor, d)
        val dm = hypot(dmx, dmy)
        ed = 0.5f * ed + 0.5f * abs(b - a)
        em = 0.5f * em + 0.5f * dm
        // 两样都几乎没动（手指停着的抖动）：沿用上一帧的权重，不让噪声来回拨
        if (ed + em > NOISE * density) w = smooth((ed / (ed + em) - R0) / (R1 - R0))
        val f = (b / a).pow(w)
        frames++
        rawRatio *= b / a
        appliedRatio *= f
        midPath += dm
        return f
    }

    /** 手势结束时调：有过双指帧才记一行 */
    fun logEnd(where: String) {
        if (frames == 0) return
        Log.i(
            TAG,
            "$where 双指 ${frames}帧 指距×${"%.3f".format(rawRatio)} 实际缩放×${"%.3f".format(appliedRatio)} " +
                "中点走了${"%.0f".format(midPath / density)}dp",
        )
        frames = 0
    }

    private fun smooth(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    companion object {
        const val TAG = "UniReader/Pinch"
        const val R0 = 0.25f       // r 低于它：这一帧不缩放
        const val R1 = 0.55f       // r 高于它：这一帧完全按指距缩放
        const val NOISE = 0.5f     // dp：间距变化 + 中点位移合计不到这么多，算手指停着
        const val MIN_SPAN = 40f   // dp：两指间距下限
    }
}

/**
 * 笔靠近屏幕时屏蔽手指（2026-09-27 用户：开着双指滚动，笔还没落下时手侧面仍会误触）。
 *
 * 已有的防线只管**笔落下之后**（`activePen`）和大面积接触（`PadConst.PALM`）。手侧面接触面不大、
 * 常常是两处同时着屏，在双指滚动模式下正好被当成双指滚动/捏合。这里补三道：
 *
 * 1. **笔在悬停范围内**（收到 HOVER_ENTER/MOVE，还没 HOVER_EXIT）或刚离开 [GRACE_MS] 以内：新落下的手指一律不认。
 *    悬停中笔停着不动时不一定还有 HOVER_MOVE，所以悬停状态最长认 [HOVER_STALE_MS]，防止某台设备漏发 EXIT
 *    导致手指永久失灵。
 * 2. **手指手势进行中笔靠近或落下**：这次手指手势当误触处理——立即结束、不甩惯性；如果手势开始不到
 *    [REVERT_MS]，把画面还原到手指落下之前（`onRevert`）。
 * 3. **系统判成手掌**（ACTION_CANCEL，或 API 33 起 POINTER_UP 带 FLAG_CANCELED）：同第 2 条。
 *
 * 手指落下时的接触尺寸一并打点（`UniReader/Palm`），手侧面到底多大、要不要调 `PALM`，看这行数据。
 */
class PenProximity {
    private var hovering = false
    private var lastPenT = 0L
    private var penX = 0f          // 最近一次笔的位置（视图坐标 px，落笔 / 移动 / 悬停都算）
    private var penY = 0f
    private var hasPenPos = false

    /** 收到笔的悬停事件（onGenericMotionEvent 里调） */
    fun onHover(e: MotionEvent) {
        if (e.pointerCount == 0 || e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) return
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (!hovering) Log.i(TAG, "笔进入悬停范围")
                hovering = true
                PalmSettings.markPenSeen()
                penX = e.getX(0); penY = e.getY(0); hasPenPos = true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                if (hovering) Log.i(TAG, "笔离开悬停范围")
                hovering = false
            }
        }
        lastPenT = SystemClock.uptimeMillis()
    }

    /** 笔落下 / 移动时调：刷新「刚刚还在」的时间与笔的位置 */
    fun onPen(x: Float, y: Float) {
        penX = x; penY = y; hasPenPos = true
        PalmSettings.markPenSeen()
        lastPenT = SystemClock.uptimeMillis()
    }

    /** 笔抬起时调（抬起那一刻的位置已经由最后一次 move 记下） */
    fun onPen() {
        lastPenT = SystemClock.uptimeMillis()
    }

    fun near(): Boolean {
        val dt = SystemClock.uptimeMillis() - lastPenT
        return if (hovering) dt < HOVER_STALE_MS else dt < GRACE_MS
    }

    private fun penAge(): Long = SystemClock.uptimeMillis() - lastPenT

    /**
     * ② 写字时暂停单指滚动：笔最近 [WRITE_PAUSE_MS] 内还在（落笔 / 悬停），这次单指手势不滚动（双指照常）。
     * 写字时笔常常抬出悬停范围，字与字之间的空档比 [GRACE_MS] 长，手背一蹭就被当成单指滚动。
     */
    fun writePaused(): Boolean = PalmSettings.writePause && lastPenT > 0 && penAge() < WRITE_PAUSE_MS

    /**
     * ③ 按手的位置屏蔽：笔最近 [ZONE_MS] 内用过，落在笔尖「书写手那一侧的下方」的手指不认。
     * 右手：笔尖右下方（往左留 [ZONE_BACK] dp、往上留 [ZONE_UP] dp 的余量）；左手镜像。
     * 只挡**单根**手指：两根手指落下间隔不到 [PAIR_MS] 当成主动双指操作放行（由画布判，见各自的 fingerAllowed）——
     * 第一版两根都挡，用户写完字马上双指滚动滚不动。
     */
    fun inPalmZone(x: Float, y: Float, density: Float): Boolean {
        // 2026-11-28 起笔悬停中也算（原先悬停中靠「笔在附近 → 所有手指都不认」一刀切，见 [fingerVerdict]）
        if (!PalmSettings.palmZone || !hasPenPos || (!hoveringNow() && penAge() >= ZONE_MS)) return false
        if (y < penY - ZONE_UP * density || y > penY + ZONE_FAR_Y * density) return false
        // 2026-11-28 加边界：原先笔尖书写手一侧下方整个半边屏都算，离笔尖 248dp 的手指也挡（用户报写完字拖不动）
        return if (PalmSettings.isLeftHanded()) x <= penX + ZONE_BACK * density && x >= penX - ZONE_FAR_X * density
               else x >= penX - ZONE_BACK * density && x <= penX + ZONE_FAR_X * density
    }

    private fun hoveringNow(): Boolean = hovering && penAge() < HOVER_STALE_MS

    // ---------- 2026-11-28 重做（`../docs/PALM-REJECTION-PLAN.md` §4）：不再按时间一刀切，只挡书写手一侧 + 先跟手、判错再退回 ----------

    /** 一根手指落下时认不认：返回挡下的原因，null = 认。每次都打一行（这个阶段一直记录，用户报问题时对日志） */
    /**
     * @param accepted 这次手势里已经认下的手指数（不含这一根）。「多处同时着屏」只数认下的 + 这一根：
     *   被挡下、还搭在屏上的手掌不算，否则另一只手正常双指操作会被它凑成三根。
     */
    fun fingerVerdict(where: String, e: MotionEvent, idx: Int, pair: Boolean, accepted: Int, density: Float): Guard? {
        val size = e.getSize(idx)
        val fingers = accepted + 1
        val x = e.getX(idx); val y = e.getY(idx)
        val zone = inPalmZone(x, y, density)
        // 接触面 / 多处着屏只在本机用过笔之后判（[PalmSettings.penSeen]）：getSize 的刻度各设备不同，
        // SIZE_PALM 是 Pad 6 实测值；iQOO 15 上原始范围只有 0~31，正常手指就是 0.26，没笔的手机上全被挡（2026-12-10）
        val pen = PalmSettings.penSeen
        val why = when {
            pen && size >= SIZE_PALM -> Guard.BIG_CONTACT
            pen && fingers >= CLUSTER_N -> Guard.CLUSTER
            !pair && zone -> Guard.PALM_ZONE
            else -> null
        }
        Log.i(
            TAG,
            "$where 落指 #${e.getPointerId(idx)} size=${"%.3f".format(size)} 认下的手指=$fingers（屏上 ${fingerCount(e)}）双指放行=$pair " +
                "笔：${penState(density, x, y)} 在书写手区=$zone → " + (why?.log ?: "认"),
        )
        if (why == Guard.BIG_CONTACT || why == Guard.CLUSTER) vote(x, "落指 ${why.log}")
        return why
    }

    /**
     * 手指手势进行中（每个 MOVE 调）：认下的任一手指 size 涨过 [SIZE_PALM] → 判为误触（宿主结束手势、画面退回）。
     * 「多处同时着屏」在落指时就判了（[fingerVerdict]），第三根认不下来，这里不用再数。
     * 实测手掌侧面 65ms 内 size 就从 0.031 涨到 0.078，比系统的手掌取消（约 335ms）早得多。
     */
    fun gestureVerdict(where: String, e: MotionEvent, accepted: Set<Int>): Guard? {
        if (!PalmSettings.penSeen) return null   // 同 [fingerVerdict]：没用过笔的设备不按接触面判
        // 只看这次手势认下的手指：被挡下、还搭在屏上的手掌面积本来就大，算进来会把另一只手的正常操作作废
        var maxSize = 0f
        var at = -1
        for (i in 0 until e.pointerCount) {
            if (e.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER || e.getPointerId(i) !in accepted) continue
            val sz = e.getSize(i)
            if (sz > maxSize) { maxSize = sz; at = i }
        }
        val why = when {
            maxSize >= SIZE_PALM -> Guard.BIG_CONTACT
            else -> return null
        }
        Log.i(TAG, "$where 手势中判为误触：${why.log} 最大 size=${"%.3f".format(maxSize)}（认下的手指 ${accepted.size} 根）")
        if (at >= 0) vote(e.getX(at), "手势中 ${why.log}")
        return why
    }

    /**
     * 手指手势进行中笔进了悬停范围：只有手指在书写手那一侧（[inPalmZone]）才当手掌作废。
     * 原先只要笔一靠近就作废——另一只手正拖着页面、右手拿笔一靠近，页面就被拽回去。
     */
    fun hoverRejects(where: String, points: List<FloatArray>, density: Float): Boolean {
        val hit = points.any { inPalmZone(it[0], it[1], density) }
        if (hit) Log.i(TAG, "$where 手指手势中笔悬停靠近、手指在书写手区 → 判为误触")
        return hit
    }

    /** 系统判为手掌（FLAG_CANCELED）时宿主调：记一票左右手 */
    fun systemPalm(x: Float) = vote(x, "系统判为手掌")

    private fun fingerCount(e: MotionEvent): Int {
        var n = 0
        for (i in 0 until e.pointerCount) if (e.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER) n++
        return n
    }

    private fun penState(density: Float, x: Float, y: Float): String {
        if (!hasPenPos) return "没用过"
        val dx = (x - penX) / density
        val dy = (y - penY) / density
        return (if (hoveringNow()) "悬停中" else "${penAge()}ms 前") +
            " 相对笔尖(${"%.0f".format(dx)},${"%.0f".format(dy)})dp 书写手=${if (PalmSettings.isLeftHanded()) "左" else "右"}"
    }

    /**
     * 自动判断左右手（§4.3）：被判成手掌的触点在笔尖哪一侧就投那一侧一票（笔 [VOTE_PEN_MS] 内用过才投）。
     * 用户手动切过「左手书写」就按手动的，不再自动（[PalmSettings.handManual]）。
     */
    private fun vote(x: Float, why: String) {
        if (!hasPenPos || (!hoveringNow() && penAge() > VOTE_PEN_MS)) return
        PalmSettings.voteHand(left = x < penX, why = why)
    }

    /**
     * ① 误触不甩惯性：很短促（不到 [SUSPECT_MS]）又划不到 [SUSPECT_TRAVEL] 的单指划动，松手不甩惯性——
     * 手背擦过去那一下速度很高，甩出去就「跑好远」。
     * 🔴 **不看笔最近用没用过**：第一版加了「笔 5s 内用过也算」，写完字正常快速一划被挡住，用户报「不能拖动但图标是亮的」，
     * 09-27 用户定去掉；刚写完字的防护交给 ②③（它们挡的时候小手会变灰）。
     */
    fun flingSuspect(durationMs: Long, travelPx: Float, density: Float): Boolean =
        PalmSettings.flingGuard && durationMs < SUSPECT_MS && travelPx < SUSPECT_TRAVEL * density

    companion object {
        const val TAG = "UniReader/Palm"
        const val GRACE_MS = 300L          // 笔离开悬停范围 / 抬起后，手指还要再等这么久才认
        const val HOVER_STALE_MS = 5000L   // 悬停中这么久没收到笔的事件，就当笔已经走了
        const val REVERT_MS = 1000L        // 手指手势开始不到这么久就被判成误触：画面还原
        // ②③ 与小手恢复的时长 09-27 用户嫌「拿开笔到手指能用有点久」，从 1.5s / 3s / 1.5s 收到下面三个数
        const val WRITE_PAUSE_MS = 600L    // ②：笔最近这么久内用过，单指不滚动
        // ③：笔悬停中、或离开 / 抬起这么久内，书写手那一侧的单根手指不认。2026-11-28 由 1200 收到 300：
        // 笔一拿开书写手就空出来了，用那只手的手指拖页面再正常不过（日志：474~1182ms 前用过笔的正常手指全被挡）
        const val ZONE_MS = 300L
        const val ZONE_FAR_X = 220f        // ③：dp，区域往书写手那一侧最远到这里
        const val ZONE_FAR_Y = 320f        // ③：dp，区域往下最远到这里
        const val PAIR_MS = 150L           // ③：两根手指落下间隔不到这么久 = 主动双指操作，屏蔽区放行
        const val ZONE_BACK = 24f          // ③：dp，区域往笔尖另一侧多让出的余量
        const val ZONE_UP = 48f            // ③：dp，区域往笔尖上方多让出的余量
        const val SUSPECT_MS = 200L        // ①：短于这么久的单指划动算「短促」
        const val SUSPECT_TRAVEL = 24f     // ①：dp，短促又划不到这么远 → 不甩惯性
        // 2026-11-28 实测（Pad 6，`getSize` = 芯片原始面积 / 255）：手指 0.024~0.043，手掌侧面 0.055~0.078，芯片判成手掌 1.004
        const val SIZE_PALM = 0.05f
        const val CLUSTER_N = 3            // 同时着屏的手指到这么多根 = 手掌（App 没有三指手势；手掌平按会被芯片拆成好几个小触点）
        const val VOTE_PEN_MS = 3000L      // 左右手投票：笔这么久内用过才投

        /**
         * 这个指针是不是被系统判成手掌取消的：只认 `FLAG_CANCELED`（API 33 起，ACTION_CANCEL / POINTER_UP 都可能带）。
         * 🔴 **光是 ACTION_CANCEL 不算**——上层视图抢走手势、系统手势也发 ACTION_CANCEL；第一版把它也当手掌，
         * 画板上双指刚按下 60~100ms 就被取消 + 还原，用户报「不能拖动」（2026-09-27 日志）。
         * 每次取消都打一行动作与 flags，来源不明时看它。
         */
        fun canceled(e: MotionEvent): Boolean {
            val palm = android.os.Build.VERSION.SDK_INT >= 33 && e.flags and MotionEvent.FLAG_CANCELED != 0
            if (palm || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                Log.i(
                    TAG,
                    "收到取消 action=${e.actionMasked}(3=CANCEL 6=POINTER_UP) flags=0x${Integer.toHexString(e.flags)} " +
                        "触点${e.pointerCount} → " + if (palm) "系统判为手掌" else "不是手掌（上层抢走 / 系统手势）",
                )
            }
            return palm
        }

        fun logFinger(where: String, e: MotionEvent, idx: Int, density: Float, rejected: String?) {
            Log.i(
                TAG,
                "$where 手指落下 触点${e.pointerCount} 接触长${"%.0f".format(e.getTouchMajor(idx) / density)}dp " +
                    "短${"%.0f".format(e.getTouchMinor(idx) / density)}dp" + (rejected?.let { " → 忽略（$it）" } ?: ""),
            )
        }
    }
}

/** 手指被挡下的原因：日志用中文短语，界面提示用字符串资源（见 [GuardBadge]） */
enum class Guard(val log: String, val msg: Int) {
    PEN_WRITING("笔在写", R.string.guard_pen_writing),
    PEN_NEAR("笔在附近", R.string.guard_pen_near),
    PALM_ZONE("在书写手的位置", R.string.guard_palm_zone),
    BIG_CONTACT("接触面过大", R.string.guard_big_contact),
    CLUSTER("多处同时着屏", R.string.guard_big_contact),
    WRITE_PAUSE("刚写过字，单指不滚动", R.string.guard_write_pause),
    TWO_FINGER("双指滚动模式，单指不滚动", R.string.guard_two_finger),
    REJECTED("判为误触", R.string.guard_rejected),
}

/**
 * 一块画布上「此刻手指能不能用」（2026-09-27 用户：手指划了页面不动，要让人知道为什么；
 * 第一版在画布左下角画一行字，被笔编辑器挡住，改成顶栏一只小手，能用正常、不能用变灰，见 [FingerState]）。
 *
 * 不能用 = 刚有手指被挡下 / 判为误触（手指按着时一直算，全部抬起后再算 [LINGER_MS]）、笔在附近、刚写过字。
 * 后两样是随时间自己结束的，所以不能用期间每 [TICK_MS] 自查一次，变回能用就停。
 * 宿主在触摸 / 悬停事件处理完后调 [update]，挡下手指时调 [show]，手全部离屏时调 [release]。
 */
class FingerGate(private val v: View, private val near: PenProximity) {
    private var blocked: Guard? = null
    private var held = false
    private var until = 0L
    private var reported: Guard? = null
    private val tick = Runnable { update() }

    fun show(g: Guard) {
        blocked = g; held = true
        update()
    }

    /** 先前挡下的手指又被放行了（③ 的双指放行）：立即撤掉「不能用」 */
    fun clear() {
        blocked = null; held = false; until = 0L
        update()
    }

    /** 手指全部抬起（或手势作废）时调：再算一会儿不能用就恢复 */
    fun release() {
        if (!held) return
        held = false
        until = SystemClock.uptimeMillis() + LINGER_MS
        update()
    }

    fun update() {
        val b = blocked
        val cur = when {
            b != null && (held || SystemClock.uptimeMillis() < until) -> b
            // 「笔在附近」不再让小手变灰：2026-11-28 起笔靠近不再挡所有手指（只挡书写手那一侧，挡下时才灰）
            near.writePaused() -> Guard.WRITE_PAUSE
            else -> null
        }
        if (b != null && cur != b) blocked = null
        if (cur != reported) {
            reported = cur
            FingerState.report(this, cur)
        }
        v.removeCallbacks(tick)
        if (cur != null) v.postDelayed(tick, TICK_MS)
    }

    /** 画布离开窗口：别再占着「不能用」 */
    fun detach() {
        v.removeCallbacks(tick)
        reported = null
        FingerState.report(this, null)
    }

    companion object {
        const val LINGER_MS = 500L
        const val TICK_MS = 100L
    }
}

/**
 * 顶栏「小手」键的数据源：各块画布（页内 / 草稿纸 / 画板，模式1 还有多个标签页）各报各的，
 * 任何一块说不能用就算不能用。宿主（当前那个 Activity）设 [listener] 去改键的颜色。
 */
object FingerState {
    private val src = LinkedHashMap<Any, Guard>()
    var listener: ((Guard?) -> Unit)? = null
    var current: Guard? = null
        private set

    fun report(who: Any, g: Guard?) {
        if (g == null) src.remove(who) else src[who] = g
        val c = src.values.lastOrNull()
        if (c == current) return
        current = c
        Log.i(PenProximity.TAG, "手指状态：" + (c?.log ?: "可用"))
        listener?.invoke(c)
    }
}

/**
 * 防误触的几个开关（2026-09-27 用户要求每条都能单独关）：本机偏好，**两模式共用一份**，存 SharedPreferences `palm`。
 * 页内与草稿纸 / 画板的 [PenProximity] 都直接读这里，宿主不用逐个画布抄一遍。
 */
object PalmSettings {
    private const val PREFS = "palm"

    var flingGuard = true    // ① 误触不甩惯性
    /**
     * ② 写字时暂停单指滚动。2026-11-28 起**默认关**（一刀切：刚写完字另一只手也拖不动，用户嫌死板；
     * 写字时的手掌芯片 + 系统已经拦得住，`../docs/PALM-REJECTION-PLAN.md` §2）。存新键 `writePause2`，老的开着的值不再沿用。
     */
    var writePause = false
    var palmZone = true      // ③ 按手的位置屏蔽
    var leftHanded = false   // ③ 用：左手书写（区域镜像到笔尖左下方）；[handManual] 为假时由投票自动定
    /** 用户手动切过「左手书写」：之后按手动的，不再自动 */
    var handManual = false
    private var leftVotes = 0
    private var rightVotes = 0
    private var appCtx: Context? = null
    /**
     * 本机用过笔（收到过笔的悬停 / 落笔）。没用过的设备（手机）不按接触面、手指根数挡手指：
     * getSize 的刻度各设备不同，[PenProximity.SIZE_PALM] 只对 Pad 6 成立。记下后一直有效（存 `penSeen`）。
     */
    var penSeen = false
        private set

    fun markPenSeen() {
        if (penSeen) return
        penSeen = true
        Log.i(PenProximity.TAG, "本机第一次用笔：开始按接触面 / 手指根数防误触")
        appCtx?.let { save(it) }
    }

    /** 书写手是不是左手：手动切过就按手动；否则看投票（左手票比右手多 [VOTE_MARGIN] 张才算左手） */
    fun isLeftHanded(): Boolean = if (handManual) leftHanded else leftVotes >= rightVotes + VOTE_MARGIN

    fun voteHand(left: Boolean, why: String) {
        if (handManual) return
        val before = isLeftHanded()
        if (left) leftVotes++ else rightVotes++
        // 只留最近的趋势：票多了整体减半，换手写也跟得上
        if (leftVotes + rightVotes > 60) { leftVotes /= 2; rightVotes /= 2 }
        val after = isLeftHanded()
        Log.i(PenProximity.TAG, "左右手投票（$why）：投${if (left) "左" else "右"} → 左 $leftVotes / 右 $rightVotes，书写手=${if (after) "左" else "右"}" +
            if (after != before) "（变了）" else "")
        appCtx?.let { save(it) }
    }

    fun load(ctx: Context) {
        appCtx = ctx.applicationContext
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        flingGuard = p.getBoolean("flingGuard", true)
        writePause = p.getBoolean("writePause2", false)
        palmZone = p.getBoolean("palmZone", true)
        leftHanded = p.getBoolean("leftHanded", false)
        handManual = p.getBoolean("handManual", false)
        leftVotes = p.getInt("leftVotes", 0)
        rightVotes = p.getInt("rightVotes", 0)
        penSeen = p.getBoolean("penSeen", false)
        Log.i(
            PenProximity.TAG,
            "防误触设置：用过笔=$penSeen 不甩惯性=$flingGuard 写字暂停单指=$writePause 手的位置屏蔽=$palmZone " +
                "书写手=${if (isLeftHanded()) "左" else "右"}（${if (handManual) "手动" else "自动：左 $leftVotes / 右 $rightVotes"}）",
        )
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("flingGuard", flingGuard)
            .putBoolean("writePause2", writePause)
            .putBoolean("palmZone", palmZone)
            .putBoolean("leftHanded", leftHanded)
            .putBoolean("handManual", handManual)
            .putInt("leftVotes", leftVotes)
            .putInt("rightVotes", rightVotes)
            .putBoolean("penSeen", penSeen)
            .apply()
    }

    private const val VOTE_MARGIN = 3

    /** 顶栏登记四颗开关键（两模式同一份；默认收在 ⋯ 里，见 ToolLayout.MENU_KEYS）。改完即存，[onChange] 让宿主刷 HUD */
    fun icons(bar: TopBar, ctx: Context, onChange: () -> Unit) {
        fun flip(set: () -> Unit) { set(); save(ctx); onChange() }
        bar.icon("flingGuard", R.drawable.ic_fling_guard, ctx.getString(R.string.tools_fling_guard), toggle = true) {
            flip { flingGuard = !flingGuard }
        }
        bar.icon("writePause", R.drawable.ic_write_pause, ctx.getString(R.string.tools_write_pause), toggle = true) {
            flip { writePause = !writePause }
        }
        bar.icon("palmZone", R.drawable.ic_palm_zone, ctx.getString(R.string.tools_palm_zone), toggle = true) {
            flip { palmZone = !palmZone }
        }
        // 左手只对「按手的位置屏蔽」有意义：那条关着时拿走（或按「显示暂时不能用的按钮」灰着）
        bar.icon(
            "leftHand", R.drawable.ic_left_hand, ctx.getString(R.string.tools_left_hand),
            toggle = true, available = { palmZone },
        ) {
            // 手动切过就不再自动判断（从当前生效的那只手切到另一只）
            flip { leftHanded = !isLeftHanded(); handManual = true }
        }
    }

    /**
     * 顶栏「小手」键（默认在右侧固定的「状态」组）：手指能用时正常，不能用时变灰（[FingerState]）。
     * 点一下说一句当前是什么状态、为什么。宿主在 buildUi 里调一次，同时把 [FingerState.listener] 接到这块顶栏上。
     */
    fun fingerIcon(bar: TopBar, ctx: Context) {
        bar.icon("fingerState", R.drawable.ic_hand, ctx.getString(R.string.tools_finger_state)) {
            val g = FingerState.current
            Toast.makeText(ctx, ctx.getString(g?.msg ?: R.string.guard_ok), Toast.LENGTH_SHORT).show()
        }
        val tint = { g: Guard? ->
            // 变灰 = 顶栏前景色压到 35% 透明（同 TopBar.setEnabled 的淡法），但键照样能点（点了说原因）
            bar.setTint("fingerState", g?.let { ColorUtils.setAlphaComponent(Ui.barOn(ctx), 90) })
        }
        FingerState.listener = tint
        tint(FingerState.current)
    }

    /** 刷 HUD 时调：四颗键的开关底色 */
    fun setActive(bar: TopBar) {
        bar.setActive("flingGuard", flingGuard)
        bar.setActive("writePause", writePause)
        bar.setActive("palmZone", palmZone)
        bar.setActive("leftHand", isLeftHanded())
    }
}
