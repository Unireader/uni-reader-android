package com.xvan.unireader.local

import android.app.Activity
import android.util.Log
import android.widget.Toast
import com.xvan.unireader.R
import com.xvan.unireader.local.exercise.ExLinkUpgrade
import com.xvan.unireader.local.store.StoreQueue
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui
import java.io.File

/**
 * 「数据升级」（同 Mac 工作区菜单「数据升级…」，`../docs/URL-SCHEME-PLAN.md §7`，2026-12-12 用户定）：把这个工作区里的旧数据改成新写法，
 * **用户点了、看过数目、确认了才改**（红线 ⑨ 的例外，主仓库 AGENTS.md 已登记）。第一项是笔记里的习题长链接改短（[ExLinkUpgrade]）；
 * 以后别的升级也加在这里。
 *
 * 先看一遍有多少要改（不写）→ 列出来让用户确认 → 改：开着的那篇经编辑器改（[MdNoteController.applyExternalText]，没存的输入不丢），
 * 别的直接写文件。服务器镜像（只读）跳过。
 */
object DataUpgradeUi {
    private const val TAG = "UniReader/DataUpgrade"

    fun run(a: Activity, ws: File, queue: StoreQueue, md: MdNoteController) {
        // 开着的那篇此刻的正文（编辑器里的，含没存的输入）：在主线程取
        val openRel = md.current
        val openText = openRel?.let { md.liveText(it) }
        queue.submit("数据升级：读题", { s ->
            Pair(runCatching { s.ensureWorkspaceId() }.getOrNull(), s.exercises().map { it.id })
        }) { (wsid, ids) ->
            if (wsid == null || ids.isEmpty()) { upToDate(a); return@submit }
            val shortIds = ExLinkUpgrade.shortIds(ids)
            Bg.submit("数据升级：看一遍笔记") {
                val changes = MdNotes.scan(ws).notes.map { it.relPath }.filterNot(MdNotes::isMirror).mapNotNull { rel ->
                    val text = if (rel == openRel && openText != null) openText else runCatching { MdNotes.file(ws, rel).readText() }.getOrNull()
                    text?.let { ExLinkUpgrade.rewrite(it, wsid, shortIds) }?.let { rel to it.second }
                }
                a.runOnUiThread { confirm(a, ws, md, wsid, shortIds, changes) }
            }
        }
    }

    private fun upToDate(a: Activity) {
        Sheet(a).title(a.getString(R.string.upgrade_title)).content(Ui.body(a, a.getString(R.string.upgrade_none)))
            .action(a.getString(R.string.act_done), primary = true).show()
    }

    private fun confirm(a: Activity, ws: File, md: MdNoteController, wsid: String, shortIds: Map<String, String>, changes: List<Pair<String, Int>>) {
        if (changes.isEmpty()) { upToDate(a); return }
        val line = a.getString(R.string.upgrade_exercise_links, changes.size, changes.sumOf { it.second })
        Sheet(a).title(a.getString(R.string.upgrade_title))
            .content(Ui.body(a, line + "\n\n" + a.getString(R.string.upgrade_only_these)))
            .action(a.getString(R.string.act_cancel))
            .action(a.getString(R.string.upgrade_go), primary = true) { apply(a, ws, md, wsid, shortIds, changes.map { it.first }) }
            .show()
    }

    /** 按此刻的正文再算一遍再写（看过之后用户可能又改了）。 */
    private fun apply(a: Activity, ws: File, md: MdNoteController, wsid: String, shortIds: Map<String, String>, rels: List<String>) {
        var links = 0
        var notes = 0
        // 开着的那篇：经编辑器（主线程）
        val openRel = md.current
        if (openRel != null && openRel in rels) {
            md.liveText(openRel)?.let { ExLinkUpgrade.rewrite(it, wsid, shortIds) }?.let { (text, n) ->
                if (md.applyExternalText(openRel, text)) { links += n; notes++ }
            }
        }
        val rest = rels.filter { it != openRel }
        Bg.submit("数据升级：改笔记") {
            var failed = 0
            for (rel in rest) {
                val f = MdNotes.file(ws, rel)
                val r = runCatching { f.readText() }.getOrNull()?.let { ExLinkUpgrade.rewrite(it, wsid, shortIds) } ?: continue
                runCatching { MdNotes.write(f, r.first) }
                    .onSuccess { links += r.second; notes++ }
                    .onFailure { failed++; Log.e(TAG, "改笔记失败 $rel", it) }
            }
            if (notes > 0) com.xvan.unireader.local.server.ServerSync.noteSaved(ws)   // 服务器工作区：把改了的推上去
            Log.i(TAG, "数据升级：$notes 篇里改了 $links 处，失败 $failed 篇")
            a.runOnUiThread {
                md.refresh()
                val msg = a.getString(R.string.upgrade_done, notes, links) +
                    if (failed > 0) "\n" + a.getString(R.string.upgrade_failed, failed) else ""
                Toast.makeText(a, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
