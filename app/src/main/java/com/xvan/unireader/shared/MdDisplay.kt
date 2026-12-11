package com.xvan.unireader.shared

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Markdown 笔记**显示用**的链接小工具（两模式共用）：链接目标收拾、显示用链接的前缀。正文怎么排由自家引擎做
 * （`shared/MdRender`，`../docs/ANDROID-MDCORE-PLAN.md`）；原来切显示段、把 `[[…]]` 改写成标准链接的那些 2026-12-11 随 Markwon 删掉。
 *
 * 🔴 只产生显示 / 跳转用的串，不写回正文（红线 9）。规则照 Mac `MarkdownLink`。
 */
object MdDisplay {

    /** 链接目标收拾：去别名段（第一个竖线之后）、去尾部反斜杠、去锚点、去 Markdown 转义（Mac `MarkdownLink.linkTarget`） */
    fun linkTarget(raw: String): String {
        var s = raw
        s.indexOf('|').let { if (it >= 0) s = s.substring(0, it) }
        while (s.endsWith("\\")) s = s.dropLast(1)
        s.indexOf('#').let { if (it >= 0) s = s.substring(0, it) }
        val esc = setOf('|', '#', '[', ']', '(', ')', '*', '_', '`', '~', '\\')
        val out = StringBuilder()
        var pending = false
        for (c in s) {
            if (pending) {
                if (c !in esc) out.append('\\')
                out.append(c)
                pending = false
            } else if (c == '\\') {
                pending = true
            } else {
                out.append(c)
            }
        }
        if (pending) out.append('\\')
        return out.toString().trim()
    }

    const val WIKI_SCHEME = "uniwiki:"
    const val IMG_SCHEME = "uniimg:"

    fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
