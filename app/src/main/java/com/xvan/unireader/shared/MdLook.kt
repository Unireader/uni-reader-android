package com.xvan.unireader.shared

import android.content.Context
import tech.xvanturing.markdownengine.MdEngine
import tech.xvanturing.markdownengine.MdThemeColor
import tech.xvanturing.markdownengine.MdThemeValue

/**
 * 引擎外观的共同配置（同 Mac `MarkdownLook`，`../docs/ANDROID-MDCORE-PLAN.md`）。改完外观由调用方让视图 / 块重排
 * （视图 `relayout(force = true)`、块 `relayout()`）；新建出来还没排过版的不用。
 */
object MdLook {
    /** 批注气泡、Agent 回复、习题用的小尺度：引擎默认是给整页文档定的（一级标题 2 倍字号），放进几行字里太夸张。数同 Mac。 */
    private val COMPACT_HEADING_SCALES = floatArrayOf(1.4f, 1.25f, 1.12f, 1.05f, 1.0f, 1.0f)
    private val COMPACT_HEADING_GAPS = floatArrayOf(0.3f, 0.25f, 0.2f, 0.15f, 0.1f, 0.1f)
    private const val COMPACT_LIST_INDENT = 16f

    fun compact(e: MdEngine) {
        e.setHeadingScales(COMPACT_HEADING_SCALES)
        e.setHeadingGaps(COMPACT_HEADING_GAPS)
        e.setThemeValue(MdThemeValue.LIST_INDENT, COMPACT_LIST_INDENT)
    }

    /** 正文与强调色跟 App 的语义色走（同 Mac 正文用 labelColor；深浅色由资源自动切） */
    fun system(e: MdEngine, c: Context) {
        e.setThemeColor(MdThemeColor.TEXT, Ui.onSurface(c))
        e.setThemeColor(MdThemeColor.ACCENT, Ui.accent(c))
    }
}
