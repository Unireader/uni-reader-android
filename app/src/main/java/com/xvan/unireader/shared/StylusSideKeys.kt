package com.xvan.unireader.shared

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 笔身两个侧键（小米智能触控笔：上键 = PageUp、下键 = PageDown）的**单击 / 长按**判定，两模式共用。
 * 动作由宿主给：[onShort] 单击、[onLong] 长按（参数是 keyCode）。
 *
 * 真机实测（2026-11-29，`ANDROID-STANDALONE-PLAN.md §9.12`）定下的几条：
 * - **长按 = 按住 [longMs]**。到时间当场触发（定时器按按下时刻 `downTime` 算），不等松手；
 *   系统按住期间补发的重复 DOWN（约 300ms 起、每 50ms 一个）只当兜底。
 * - **单击默认在松手时做**（要等松手才知道不是长按；给了 `onRevertShort` 的改为按下就做，见那个参数）；松手时按 `eventTime - downTime` 再判一次，
 *   兜住「按下和松开一起送到」的情况（系统先扣住按下、松手才一起放，见下）。
 * - **DOWN 可能整个丢了、只到 UP**（§9.10，写字时按侧键）：UP 自带 `downTime`，照样能判时长。
 *   同一次按键用 `downTime` 去重（DOWN 与配对的 UP 是同一个值）。
 * - 小米系统的笔键快捷方式（`MiuiStylusShortcutManager`）按住 380ms 就截走这次按键（上键截图、下键全屏手写），
 *   按下和松开都不给 App；只有游戏模式（`Settings.Secure gb_boosting = 1`，[StylusGameMode]）不截。
 *   没开时长按只剩 300～380ms 那一小段能判，所以 [longMs] 要按游戏模式开没开给。
 * - **笔压在屏幕上时侧键一律不认**（2026-11-30 用户定，[isWriting]）：按下时笔在纸上 → 这次按键整个丢掉；
 *   倒计时中笔落下 → 长按作废（按下时已经做了的单击留着）。
 */
class StylusSideKeys(
    private val onShort: (keyCode: Int) -> Unit,
    private val onLong: (keyCode: Int) -> Unit,
    /**
     * 给了它 = **按下就做单击**（2026-11-30 用户报：松手才切，写字时切笔慢半拍）：
     * 按满 [longMs] 变成长按时先调它撤掉那一下，再 [onLong]。不给 = 老规矩，松手才判单击（模式2 仍是这样）。
     * DOWN 丢了只到 UP 的那种（§9.10）照旧在 UP 上判。
     */
    private val onRevertShort: ((keyCode: Int) -> Unit)? = null,
    /** 按住多久算长按（每次按下时取一次） */
    private val longMs: () -> Long = { LONG_MS },
    /** 笔此刻压在屏幕上：侧键不认 */
    private val isWriting: () -> Boolean = { false },
    /** 倒计时开始（宿主画进度环）：按下时刻（uptime）与长按时长 */
    private val onHoldStart: ((keyCode: Int, downTime: Long, longMs: Long) -> Unit)? = null,
    /** 倒计时结束（满了 / 松手 / 作废）：宿主收掉进度环 */
    private val onHoldEnd: (() -> Unit)? = null,
) {
    companion object {
        /** 默认长按时长。系统 380ms 截走（没开游戏模式时），这里要比它短 */
        const val LONG_MS = 300L

        fun isSideKey(keyCode: Int) =
            keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN
    }

    private val handler = Handler(Looper.getMainLooper())

    /** 正按着的那次（还没收到 UP）的 downTime，0 = 没有 */
    private var curDown = 0L
    private var curKey = 0
    private var curLong = LONG_MS
    private var longFired = false
    /** 这次按键已经在按下时做过单击（[onRevertShort] 模式） */
    private var shortFired = false
    /** 这次按键的长按已作废（倒计时中笔落下）：松手什么都不做 */
    private var longCanceled = false

    /** 已经处理完的那次按键的 downTime：同一次按键迟到的另一半直接吃掉 */
    private var lastDone = 0L

    private val fireLong = Runnable {
        if (curDown != 0L && !longFired && !longCanceled) {
            onHoldEnd?.invoke()
            if (isWriting()) {   // 兜底：宿主没来得及调 penTouched
                longCanceled = true
                return@Runnable
            }
            longFired = true
            if (shortFired) {
                shortFired = false
                onRevertShort?.invoke(curKey)
            }
            onLong(curKey)
        }
    }

    /**
     * 处理一个侧键事件（调用方先用 [isSideKey] 筛过），返回给日志看的一句结论。
     * 事件一律算被消费了（不交给系统默认的翻页处理）。
     */
    fun handle(e: KeyEvent): String {
        val down = e.downTime
        if (down == lastDone) return "同一次按键的另一半，忽略"
        return when (e.action) {
            KeyEvent.ACTION_DOWN -> onDown(e, down)
            KeyEvent.ACTION_UP -> onUp(e, down)
            else -> "忽略"
        }
    }

    /** 宿主：笔落到屏幕上了。正在倒计时的长按作废（单击已做的留着） */
    fun penTouched() {
        if (curDown == 0L || longFired || longCanceled) return
        handler.removeCallbacks(fireLong)
        longCanceled = true
        onHoldEnd?.invoke()
    }

    private fun onDown(e: KeyEvent, down: Long): String {
        if (down == curDown) {
            // 系统补发的重复 DOWN：定时器没赶上（主线程忙）时由它兜底
            if (e.repeatCount > 0 && !longFired && !longCanceled &&
                SystemClock.uptimeMillis() >= down + curLong
            ) {
                handler.removeCallbacks(fireLong)
                fireLong.run()
                return "重复 DOWN 兜底 → 长按"
            }
            return "重复 DOWN"
        }
        // 新的一次按键。上一次没等到 UP（UP 丢了）就作废，不补做动作——补做的单击时机不对，宁可不做
        handler.removeCallbacks(fireLong)
        if (curDown != 0L) onHoldEnd?.invoke()
        if (isWriting()) {
            curDown = 0L
            lastDone = down   // 配对的 UP 也吃掉
            return "笔在纸上，忽略这次按键"
        }
        curDown = down
        curKey = e.keyCode
        curLong = longMs()
        longFired = false
        shortFired = false
        longCanceled = false
        val at = down + curLong
        if (SystemClock.uptimeMillis() >= at) {
            fireLong.run()   // 按下就晚到了一个长按时长以上（系统扣着按下没放）：已经算长按
            return "按下（晚到）→ 长按"
        }
        handler.postAtTime(fireLong, at)
        onHoldStart?.invoke(curKey, down, curLong)
        if (onRevertShort != null) {
            shortFired = true
            onShort(curKey)
            return "按下 → 单击（满 ${curLong}ms 改判长按）"
        }
        return "按下，等松手或满 ${curLong}ms"
    }

    private fun onUp(e: KeyEvent, down: Long): String {
        lastDone = down
        val held = e.eventTime - down
        val matched = down == curDown
        if (matched) {
            handler.removeCallbacks(fireLong)
            if (!longFired && !longCanceled) onHoldEnd?.invoke()
            if (shortFired && !longFired && !longCanceled && held >= curLong && !isWriting()) {
                fireLong.run()   // 定时器没赶上（主线程忙）：按住时长已够长按
                curDown = 0L
                return "松开 → 改判长按（按住 ${held}ms）"
            }
            curDown = 0L
            if (longFired) return "松开（已按长按处理）按住 ${held}ms"
            if (longCanceled) return "松开（倒计时中笔落下，长按作废）按住 ${held}ms"
            if (shortFired) {
                shortFired = false
                return "松开（按下时已做单击）按住 ${held}ms"
            }
        }
        if (isWriting()) return "松开时笔在纸上，忽略（按住 ${held}ms）"
        // DOWN 没到过（被系统吞了）或没满时长：按按住多久判
        val lim = if (matched) curLong else longMs()
        return if (held >= lim) {
            onLong(e.keyCode)
            "松开 → 长按（按住 ${held}ms）"
        } else {
            onShort(e.keyCode)
            "松开 → 单击（按住 ${held}ms）"
        }
    }

    /** 宿主离开前台时调：按到一半切走，别让定时器在后台弹出选择窗 */
    fun reset() {
        handler.removeCallbacks(fireLong)
        if (curDown != 0L) onHoldEnd?.invoke()
        curDown = 0L
        longFired = false
        shortFired = false
        longCanceled = false
    }
}
