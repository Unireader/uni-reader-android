package com.xvan.unireader.shared

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.View.MeasureSpec
import android.widget.LinearLayout
import com.xvan.unireader.R
import com.xvan.unireader.shared.anim.AnimBlockView
import tech.xvanturing.markdownengine.MarkdownStaticView
import tech.xvanturing.markdownengine.MarkdownView
import tech.xvanturing.markdownengine.MdCustomBlockContext
import tech.xvanturing.markdownengine.MdCustomBlockProvider
import tech.xvanturing.markdownengine.MdCustomBlocks
import tech.xvanturing.markdownengine.MdWikiInfo
import kotlin.math.ceil

/**
 * Markdown 笔记的**阅读态**（两模式共用）：整篇交给自家引擎 markdown-engine-native 的只读视图（`../docs/ANDROID-MDCORE-PLAN.md` S1，
 * 2026-12-11 起；原来是按段切开交给 Markwon）。公式、表格（含合并单元格）、callout、`==高亮==` 都由引擎画，和 Mac 一致；
 * ```anim 块是引擎的自定义块（[AnimBlockView]，跟着文字滚）。
 *
 * 宿主只管三件事：
 * - 图从哪来（[image]：参数是正文里写的地址，`![[图.png]]` 就是 `图.png`；模式1 读本机附件，模式2 按 Mac 给的 sha 走 `/image?h=`）。
 *   一律异步：先空着，拿到后让视图重新要这几张（`reloadImages`，见 [Images]）；
 * - 点了链接 / 图怎么办（[onLink]：参数照旧是显示用链接，`uniwiki:` / `uniimg:` 前缀见 [MdDisplay]，宿主的跳转代码不用改）；
 * - `[[…]]` 在不在（[wiki]，null = 都当在；不在的画成灰色）。
 */
object MdRender {

    fun into(
        a: Activity,
        box: LinearLayout,
        text: String,
        image: (target: String, done: (Bitmap?) -> Unit) -> Unit,
        onLink: (String) -> Unit,
        emptyText: String = a.getString(R.string.md_empty),
        wiki: ((String) -> MdWikiInfo)? = null,
    ) {
        if (text.isBlank()) {
            box.removeAllViews()
            box.addView(Ui.body(a, emptyText), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = Ui.dp(a, 16)
            })
            return
        }
        // 同一个容器里已有引擎视图就复用（同一篇重发时保住引擎与图，只换文字）
        AnimProvider.probeContext = a.applicationContext
        val old = box.getChildAt(0) as? MarkdownStaticView
        val v = old ?: MarkdownStaticView(a)
        if (old == null) {
            box.removeAllViews()
            box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(a, 8) })
            box.addView(View(a), LinearLayout.LayoutParams(-1, Ui.dp(a, 48)))
        }
        wire(a, v, image, onLink, wiki)
        if (v.markdown != text) v.markdown = text
    }

    /**
     * 一个引擎视图（只读视图或笔记编辑区）的共同配置：图（异步，见 [Images]）、点图 / 点链接交给 [onLink]（`uniwiki:` / `uniimg:` 前缀见 [MdDisplay]）、
     * `[[…]]` 在不在、```anim 块、遮住的内容（`||答案||` / `> [!hide]`，所有地方一直打开，2026-12-14 用户定，同 Mac `MarkdownLook.track`）。
     * 重复调用只换回调（同一个视图的图缓存留着）。
     */
    fun wire(
        a: Activity,
        v: MarkdownView,
        image: (target: String, done: (Bitmap?) -> Unit) -> Unit,
        onLink: (String) -> Unit,
        wiki: ((String) -> MdWikiInfo)? = null,
    ) {
        AnimProvider.probeContext = a.applicationContext
        if (v.customBlocks == null) v.customBlocks = MdCustomBlocks().register("anim", AnimProvider)
        v.hideContent = true
        val imgs = (v.tag as? Images) ?: Images(v).also { v.tag = it }
        imgs.load = image
        v.images = { src -> imgs.get(src) }
        v.onImageClick = { click -> onLink(MdDisplay.IMG_SCHEME + MdDisplay.encode(click.source)); true }
        v.onLinkClick = { link ->
            if (link.wiki) onLink(MdDisplay.WIKI_SCHEME + MdDisplay.encode(MdDisplay.linkTarget(link.target)))
            else onLink(link.target)
            true
        }
        if (v.resolveWiki !== wiki) v.resolveWiki = wiki
    }

    /**
     * 一个视图的图：地址 → 解码好的图（null = 拿过、没有）。没拿过的先报「没有」（引擎画一个占位框），后台去拿，
     * 同一拍里到齐的合并成一次 `reloadImages(这几张)`（引擎 v0.38.0），再要时从这里当场给。
     */
    private class Images(private val view: MarkdownView) {
        var load: (String, (Bitmap?) -> Unit) -> Unit = { _, done -> done(null) }
        private val got = HashMap<String, Bitmap?>()
        private val pending = HashSet<String>()
        private val arrived = LinkedHashSet<String>()

        fun get(src: String): Bitmap? {
            if (got.containsKey(src)) return got[src]
            if (pending.add(src)) {
                load(src) { bmp ->
                    view.post {
                        pending.remove(src)
                        got[src] = bmp
                        if (bmp != null) arrive(src)
                    }
                }
            }
            return null
        }

        private fun arrive(src: String) {
            if (arrived.isEmpty()) view.post {
                val list = arrived.toList()
                arrived.clear()
                view.reloadImages(list)
            }
            arrived += src
        }
    }

    /** ```anim：引擎问高度时按这个宽度量一个演示视图（点 = dp）；显示时再建一个真的。 */
    private object AnimProvider : MdCustomBlockProvider {
        override fun height(source: String, width: Float): Float {
            val c = probeContext ?: return 0f
            val d = c.resources.displayMetrics.density
            val probe = AnimBlockView(c).apply { setSource(source) }
            probe.measure(
                MeasureSpec.makeMeasureSpec(ceil(width * d).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            return probe.measuredHeight / d
        }

        override fun createView(context: Context, source: String, width: Float, block: MdCustomBlockContext): View {
            return AnimBlockView(context).apply { setSource(source) }
        }

        /** 量高度用的 Context（只量不显示，用 applicationContext，不持有 Activity；[into] 里设） */
        var probeContext: Context? = null
    }
}
