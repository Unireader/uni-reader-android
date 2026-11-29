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
 * - **长按 = 按住 [LONG_MS]**。到时间当场触发（定时器按按下时刻 `downTime` 算），不等松手；
 *   系统按住期间补发的重复 DOWN（约 300ms 起、每 50ms 一个）只当兜底。
 * - **单击在松手时才做**（要等松手才知道不是长按）；松手时按 `eventTime - downTime` 再判一次，
 *   兜住「按下和松开一起送到」的情况（系统先扣住按下、松手才一起放，见下）。
 * - **DOWN 可能整个丢了、只到 UP**（§9.10，写字时按侧键）：UP 自带 `downTime`，照样能判时长。
 *   同一次按键用 `downTime` 去重（DOWN 与配对的 UP 是同一个值）。
 * - 小米系统的笔键快捷方式（`MiuiStylusShortcutManager`）按住 380ms 就截走这次按键（上键截图、下键全屏手写），
 *   按下和松开都不给 App；只有游戏模式（`Settings.Secure gb_boosting = 1`）不截——用户在系统「游戏加速」里
 *   把 UniReader 加进去即可。没加时长按到不了 App，只剩 300～380ms 那一小段能判成长按，单击照旧。
 */
class StylusSideKeys(
    private val onShort: (keyCode: Int) -> Unit,
    private val onLong: (keyCode: Int) -> Unit,
) {
    companion object {
        /** 按住多久算长按。系统 380ms 截走（没开游戏模式时），这里要比它短 */
        const val LONG_MS = 300L

        fun isSideKey(keyCode: Int) =
            keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN
    }

    private val handler = Handler(Looper.getMainLooper())

    /** 正按着的那次（还没收到 UP）的 downTime，0 = 没有 */
    private var curDown = 0L
    private var curKey = 0
    private var longFired = false

    /** 已经处理完的那次按键的 downTime：同一次按键迟到的另一半直接吃掉 */
    private var lastDone = 0L

    private val fireLong = Runnable {
        if (curDown != 0L && !longFired) {
            longFired = true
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

    private fun onDown(e: KeyEvent, down: Long): String {
        if (down == curDown) {
            // 系统补发的重复 DOWN：定时器没赶上（主线程忙）时由它兜底
            if (e.repeatCount > 0 && !longFired) {
                handler.removeCallbacks(fireLong)
                fireLong.run()
                return "重复 DOWN 兜底 → 长按"
            }
            return "重复 DOWN"
        }
        // 新的一次按键。上一次没等到 UP（UP 丢了）就作废，不补做动作——补做的单击时机不对，宁可不做
        handler.removeCallbacks(fireLong)
        curDown = down
        curKey = e.keyCode
        longFired = false
        val at = down + LONG_MS
        if (SystemClock.uptimeMillis() >= at) {
            fireLong.run()   // 按下就晚到了 300ms 以上（系统扣着按下没放）：已经算长按
            return "按下（晚到）→ 长按"
        }
        handler.postAtTime(fireLong, at)
        return "按下，等松手或满 ${LONG_MS}ms"
    }

    private fun onUp(e: KeyEvent, down: Long): String {
        lastDone = down
        val held = e.eventTime - down
        if (down == curDown) {
            handler.removeCallbacks(fireLong)
            curDown = 0L
            if (longFired) return "松开（已按长按处理）按住 ${held}ms"
        }
        // DOWN 没到过（被系统吞了）或没满时长：按按住多久判
        return if (held >= LONG_MS) {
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
        curDown = 0L
        longFired = false
    }
}
