package com.xvan.unireader.local.exercise

import java.net.URI
import java.net.URLDecoder

/**
 * 笔记 / 网页里点了 `unireader://open?…&ex=<题 id 或前 8 位>[&redo=1|0]`（同 Mac `DeepLink` 的 ex 一支，`../docs/URL-SCHEME-PLAN.md`）：
 * 认出要开的题和要不要重来。2026-12-12 起 Mac 生成短写法 `unireader://open?wsid=<工作区 UUID>&ex=<前 8 位>`；
 * 安卓只开着一个工作区，`ws` / `wsid` 不看，在本工作区里找。纯 Kotlin（JVM 单测直接测）。
 */
data class ExLink(val exerciseId: String, val redo: Boolean?) {
    companion object {
        /** 不是 `unireader://open` 或没有 ex → null。`md` 在 ex 前面（同 Mac 的次序），有 md 的不算习题链接。 */
        fun parse(link: String): ExLink? = runCatching { parseOrThrow(link) }.getOrNull()   // 百分号写坏了（`%ZZ`）也只当认不出

        private fun parseOrThrow(link: String): ExLink? {
            val u = runCatching { URI(link.trim()) }.getOrNull() ?: return null
            if (!u.scheme.equals("unireader", ignoreCase = true) || !u.host.equals("open", ignoreCase = true)) return null
            val q = (u.rawQuery ?: return null).split('&').mapNotNull { kv ->
                val i = kv.indexOf('=')
                if (i <= 0) null else kv.substring(0, i).lowercase() to URLDecoder.decode(kv.substring(i + 1), "UTF-8").trim()
            }.toMap()
            if (!q["md"].isNullOrEmpty()) return null
            val ex = q["ex"]?.takeIf { it.isNotEmpty() } ?: return null
            val redo = when (q["redo"]?.lowercase()) {
                "1", "true", "yes" -> true
                "0", "false", "no" -> false
                else -> null
            }
            return ExLink(ex, redo)
        }
    }
}
