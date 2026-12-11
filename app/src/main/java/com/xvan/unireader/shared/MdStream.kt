package com.xvan.unireader.shared

import tech.xvanturing.markdownengine.MarkdownStaticView

/**
 * 流式文字显示进一个引擎只读视图（Agent 回复，`../docs/ANDROID-MDCORE-PLAN.md` S1，同 Mac `StaticMarkdownView` 的并流）：
 * 碎片只攒进缓冲，停 [intervalMs] 没有新碎片（或攒满一个间隔）才换一次视图的文字，不每个碎片都重排；[finish] 当场补上最后一截。
 * 只在主线程用。
 */
class MdStream(val view: MarkdownStaticView, private val intervalMs: Long = INTERVAL_MS) {
    private val buf = StringBuilder()
    private var posted = false
    private val flush = Runnable {
        posted = false
        show()
    }

    /** 到目前为止收到的全文 */
    val text: String get() = buf.toString()

    fun append(delta: String) {
        buf.append(delta)
        if (posted) return
        posted = true
        view.postDelayed(flush, intervalMs)
    }

    /** 这一段说完：取消等着的那次，当场显示全文 */
    fun finish() {
        view.removeCallbacks(flush)
        posted = false
        show()
    }

    private fun show() {
        val t = buf.toString()
        if (view.markdown != t) view.markdown = t
    }

    companion object {
        /** 同 Mac `StaticMarkdownView.textInterval`（80ms） */
        const val INTERVAL_MS = 80L
    }
}
