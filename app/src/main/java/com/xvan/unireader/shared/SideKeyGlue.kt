package com.xvan.unireader.shared

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent

/**
 * 阅读界面（模式1 `ReaderActivity` / 模式2 `PadActivity`）接笔侧键的共用部分（2026-11-30，`ANDROID-STANDALONE-PLAN.md §9.12`）：
 * - 笔此刻压没压在屏幕上（[penOnScreen]，宿主在 `dispatchTouchEvent` 里调 [onTouch]）：压着时侧键一律不认；
 * - 笔最近悬停的位置（宿主在 `dispatchGenericMotionEvent` 里调 [onGeneric]）：长按倒计时环画在那儿；
 * - 倒计时环 [ring]（宿主把它加在根视图最上层）。
 *
 * 单击**按下就切**，按成长按时退回按下前的状态（[snapshot] 在切之前拍一份、返回「退回去」的动作）再弹选择窗。
 */
class SideKeyGlue(
    private val c: Context,
    onShort: (keyCode: Int) -> Unit,
    onLong: (keyCode: Int) -> Unit,
    /** 单击切之前调：拍下当前工具状态，返回把它恢复回去的动作（null = 没有可退的） */
    private val snapshot: () -> (() -> Unit)?,
) {
    companion object {
        /** 长按倒计时（游戏模式开着时；没开系统 380ms 就截走，只能用 [StylusSideKeys.LONG_MS]）。实测短按 1～140ms，误判过的一次按了 411ms */
        const val LONG_MS = 700L
        /** 悬停位置多久之内算「笔还在这儿」 */
        private const val HOVER_FRESH_MS = 400L
    }

    var penOnScreen = false
        private set
    private var hoverX = Float.NaN
    private var hoverY = Float.NaN
    private var hoverAt = 0L
    private var revert: (() -> Unit)? = null

    /** 懒建：本类在 Activity 构造时就建出来，那时 Context 还没接上，当场建 View 会崩（2026-11-30 踩过） */
    val ring by lazy { HoldRingView(c) }

    val keys = StylusSideKeys(
        onShort = { code ->
            revert = snapshot()
            onShort(code)
        },
        onLong = onLong,
        onRevertShort = {
            revert?.invoke()
            revert = null
        },
        longMs = { if (StylusGameMode.isOn(c)) LONG_MS else StylusSideKeys.LONG_MS },
        isWriting = { penOnScreen },
        onHoldStart = { _, down, lm ->
            val fresh = SystemClock.uptimeMillis() - hoverAt < HOVER_FRESH_MS
            ring.start(if (fresh) hoverX else Float.NaN, if (fresh) hoverY else Float.NaN, down, lm / 4, lm)
        },
        onHoldEnd = { ring.stop() },
    )

    /** 宿主 `dispatchTouchEvent` 开头调：任何一块画布、顶栏上笔落下都算 */
    fun onTouch(ev: MotionEvent) {
        val i = ev.actionIndex
        fun stylus() = ev.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                if (stylus()) { penOnScreen = true; keys.penTouched() }
            MotionEvent.ACTION_POINTER_UP -> if (stylus()) penOnScreen = false
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> penOnScreen = false
        }
    }

    /** 宿主 `dispatchGenericMotionEvent` 开头调：记下笔悬停的位置（换成 [ring] 的坐标） */
    fun onGeneric(ev: MotionEvent) {
        val m = ev.actionMasked
        if (m != MotionEvent.ACTION_HOVER_MOVE && m != MotionEvent.ACTION_HOVER_ENTER) return
        val loc = IntArray(2).also { ring.getLocationInWindow(it) }
        hoverX = ev.x - loc[0]
        hoverY = ev.y - loc[1]
        hoverAt = SystemClock.uptimeMillis()
    }
}
