package com.xvan.unireader.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import com.xvan.unireader.R
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui
import com.xvan.unireader.shared.runInBackground
import com.xvan.unireader.shared.showAlert
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 检查更新：问 GitHub 最新正式版，比本机新就弹窗，「去下载」用系统浏览器打开那个 release 页，
 * **App 里不下载、不装包、不申请安装权限**（用户 2026-12-01 定）。纯函数在 [UpdateCheck]。
 *
 * - 自动：启动页打开时后台查，每 24 小时最多一次（时间记在本机偏好，**发出请求就记**——失败也算一次，
 *   GitHub 匿名每小时只给 60 次），失败一律静默；用户点过「跳过这个版本」的不再自动提示。
 * - 手动：启动页版本号旁「检查更新」，不受 24 小时限制、跳过的版本照样提示，结果都给一句反馈。
 *
 * 请求匿名、不带任何用户信息：`User-Agent: UniReader-Android`（GitHub API 要求必须有 UA）。
 */
object UpdateChecker {

    private const val TAG = "UniReader/Update"
    private const val API = "https://api.github.com/repos/Unireader/uni-reader-android/releases/latest"
    private const val FALLBACK_PAGE = "https://github.com/Unireader/uni-reader-android/releases/latest"

    private const val PREFS = "update_check"
    private const val K_LAST = "last_check_ms"
    private const val K_SKIP = "skip_version"

    /** 最新正式版的必要信息 */
    data class Release(val version: String, val notes: String, val pageUrl: String)

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun currentVersion(c: Context): String = try {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    /** 启动页调：到点了才查，查到比本机新、且没被跳过才弹窗；其余一律不出声 */
    fun autoCheck(a: Activity) {
        val p = prefs(a)
        val now = System.currentTimeMillis()
        if (!UpdateCheck.autoCheckDue(p.getLong(K_LAST, 0L), now)) return
        p.edit().putLong(K_LAST, now).apply()
        val cur = currentVersion(a)
        if (cur.isEmpty()) return
        a.runInBackground(
            "检查更新（自动）",
            work = { fetchLatest() },
            ok = { r ->
                if (r == null) return@runInBackground
                if (!UpdateCheck.isNewer(r.version, cur)) return@runInBackground
                if (p.getString(K_SKIP, null) == r.version) {
                    Log.i(TAG, "最新 ${r.version} 已被跳过，不提示")
                    return@runInBackground
                }
                showUpdate(a, r)
            },
            fail = { Log.i(TAG, "自动检查更新失败（静默）：${it.message}") },
        )
    }

    /** 手动「检查更新」：不看 24 小时、不看跳过，结果都给反馈 */
    fun manualCheck(a: Activity) {
        prefs(a).edit().putLong(K_LAST, System.currentTimeMillis()).apply()
        val cur = currentVersion(a)
        val busy = Sheet(a).busy(a.getString(R.string.update_checking))
        a.runInBackground(
            "检查更新（手动）",
            work = { fetchLatest() },
            ok = { r ->
                busy.dismiss()
                when {
                    r == null -> a.showAlert(a.getString(R.string.update_failed), a.getString(R.string.update_failed_msg))
                    cur.isNotEmpty() && !UpdateCheck.isNewer(r.version, cur) ->
                        a.showAlert(a.getString(R.string.update_latest), a.getString(R.string.update_latest_msg, cur))
                    else -> showUpdate(a, r)
                }
            },
            fail = {
                busy.dismiss()
                Log.w(TAG, "手动检查更新失败", it)
                a.showAlert(a.getString(R.string.update_failed), a.getString(R.string.update_failed_msg))
            },
            discard = { runCatching { busy.dismiss() } },
        )
    }

    /**
     * 后台线程：取 `/releases/latest`（本来就不含草稿和预发布）。
     * 非 200（含匿名限流的 403）抛异常；附件里没有 `UniReader-android-<版本>.apk` 返回 null（当作这次没查到）。
     */
    private fun fetchLatest(): Release? {
        val req = Request.Builder().url(API)
            .header("User-Agent", "UniReader-Android")
            .header("Accept", "application/vnd.github+json")
            .build()
        val body = http.newCall(req).execute().use { r ->
            if (r.code != 200) throw IllegalStateException("HTTP ${r.code}")
            r.body.string()
        }
        val o = JSONObject(body)
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val assets = o.optJSONArray("assets")
        val names = (0 until (assets?.length() ?: 0)).mapNotNull { assets?.optJSONObject(it)?.optString("name") }
        val ver = UpdateCheck.versionFromAssets(names) ?: run {
            Log.i(TAG, "最新 release 的附件里没有 UniReader-android-<版本>.apk：$names")
            return null
        }
        // 只认 GitHub 自己的页面：说明来自网络，跳转地址不能信任意值
        val page = o.optString("html_url").takeIf { it.startsWith("https://github.com/") } ?: FALLBACK_PAGE
        Log.i(TAG, "最新正式版 $ver（tag ${o.optString("tag_name")}）")
        return Release(ver, o.optString("body"), page)
    }

    private fun isChinese(c: Context): Boolean {
        val loc = c.resources.configuration.locales.get(0)
        return loc?.language == "zh"
    }

    private fun showUpdate(a: Activity, r: Release) {
        val notes = UpdateCheck.pickNotes(r.notes, isChinese(a))
        val sheet = Sheet(a).title(a.getString(R.string.update_found, r.version))
        if (notes.isNotEmpty()) {
            // 主体在 Sheet 里限高、超了自己滚
            sheet.content(Ui.body(a, notes).apply { setTextIsSelectable(true) })
        }
        sheet.action(a.getString(R.string.update_skip)) {
            prefs(a).edit().putString(K_SKIP, r.version).apply()
        }
            .action(a.getString(R.string.update_later))
            .action(a.getString(R.string.update_download), primary = true) { openPage(a, r.pageUrl) }
            .show()
    }

    private fun openPage(a: Activity, url: String) {
        try {
            a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            a.showAlert(a.getString(R.string.update_no_browser), url)
        }
    }
}
