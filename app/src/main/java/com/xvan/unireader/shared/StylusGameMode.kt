package com.xvan.unireader.shared

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log

/**
 * 阅读界面在前台时把小米系统的「游戏模式」标志（`Settings.Secure gb_boosting`）设成 1，离开时改回 0。
 * 为的是让笔身侧键的**长按**能到 App（`ANDROID-STANDALONE-PLAN.md §9.12`）：
 *
 * - 小米系统的笔键快捷方式（`MiuiStylusShortcutManager`）按住 380ms 就截走 PageUp / PageDown
 *   （上键截图、下键全屏手写），按下和松开都不给 App；唯一不截的条件是 `gb_boosting = 1`。
 * - 🔴 **只改这一个设置，别让用户把 App 加进「游戏加速」**：游戏加速还会把触摸屏切到只认手指的模式，
 *   笔在硬件那一层就没信号了（2026-11-29 `getevent` 实测：`NVTCapacitivePen` 一条事件都没有）。
 *   只改 `gb_boosting` 实测笔照常写、长按不再被截。
 * - 代价：系统写字时的防误触（`MiuiEventBlockerManager`，笔连着时手指先扣 40ms / 8px）在游戏模式下关闭，
 *   只剩触摸屏芯片自己的手掌识别 + App 的那套（`TouchGuard`）。
 *
 * 要 `WRITE_SECURE_SETTINGS`（普通 App 拿不到，用户用 adb 授予一次：
 * `adb shell pm grant com.xvan.unireader android.permission.WRITE_SECURE_SETTINGS`）。没授予 = 什么都不做，长按照旧到不了。
 *
 * 只还原**自己改过的**：进来时已经是 1（用户真在别处开着游戏模式）就不碰、走的时候也不改。
 * 改过的事记在 prefs 里：进程在前台被杀、没来得及改回，下次启动 [recover] 补改回 0。
 */
object StylusGameMode {

    private const val TAG = "UniReader/GameMode"
    private const val KEY = "gb_boosting"
    private const val PREFS = "stylusGameMode"
    private const val P_SET_BY_US = "setByUs"

    fun granted(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** 游戏模式此刻开着（系统不截侧键长按）：侧键长按可以用更长的倒计时 */
    fun isOn(c: Context): Boolean = try { read(c) == 1 } catch (_: Exception) { false }

    /** 阅读界面回到前台 */
    fun enter(c: Context) {
        if (!granted(c)) return
        val cur = read(c)
        if (cur == 1) {
            // 已经是 1：要么上次是我们设的（还没改回），要么是别人设的——后者不认领
            if (!setByUs(c)) Log.i(TAG, "游戏模式已经开着（不是本 App 设的），不接管")
            return
        }
        if (write(c, 1)) {
            mark(c, true)
            Log.i(TAG, "进入阅读界面：gb_boosting 0 → 1（笔侧键长按不再被系统截走）")
        }
    }

    /** 阅读界面离开前台 */
    fun leave(c: Context) {
        if (!setByUs(c)) return
        if (!granted(c)) { mark(c, false); return }
        if (write(c, 0)) Log.i(TAG, "离开阅读界面：gb_boosting 1 → 0")
        mark(c, false)
    }

    /** App 启动时调：上次设了 1 没来得及改回（进程被杀），补改回去 */
    fun recover(c: Context) {
        if (!setByUs(c)) return
        if (granted(c) && read(c) == 1) {
            write(c, 0)
            Log.i(TAG, "上次退出时没改回，补改 gb_boosting → 0")
        }
        mark(c, false)
    }

    private fun read(c: Context): Int = Settings.Secure.getInt(c.contentResolver, KEY, 0)

    private fun write(c: Context, v: Int): Boolean = try {
        Settings.Secure.putInt(c.contentResolver, KEY, v)
    } catch (e: SecurityException) {
        Log.w(TAG, "改 gb_boosting 失败：${e.message}")
        false
    }

    private fun setByUs(c: Context) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(P_SET_BY_US, false)

    private fun mark(c: Context, v: Boolean) {
        // commit 而不是 apply：紧接着进程可能就被杀了，记录要先落盘
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(P_SET_BY_US, v).commit()
    }
}
