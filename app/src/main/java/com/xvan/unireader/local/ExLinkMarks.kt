package com.xvan.unireader.local

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import com.xvan.unireader.R
import com.xvan.unireader.local.exercise.ExLink
import com.xvan.unireader.local.exercise.ExProgress
import com.xvan.unireader.local.store.StoreQueue
import com.xvan.unireader.shared.Ui
import tech.xvanturing.markdownengine.MarkdownView
import tech.xvanturing.markdownengine.MdLinkInfo

/**
 * 笔记里习题链接（`unireader://open?…&ex=`）前面的做题状态图标（同 Mac `ExerciseLinkMarks`，`../docs/MARKDOWN-NOTES-PLAN.md §29`）：
 * ✓ 做对（绿）/ ✗ 做错（红）/ 问号 待判 / 空心圈 没做过；题不在了整条画灰。口径 [com.xvan.unireader.local.exercise.Exercise.progress]。
 *
 * 引擎同步地问 [resolve]：答过的当场给；没答过的先当普通链接，攒成一批在库队列上查（一次读全部作答统计），回来后 `reloadLinks()`。
 * [reset] 清掉记下的答案（每次打开 / 切回这篇笔记都重查：可能刚在习题页做了题）。
 */
class ExLinkMarks(private val c: Context, private val view: MarkdownView) {
    var queue: StoreQueue? = null
    private val answers = HashMap<String, MdLinkInfo>()
    private val asked = HashSet<String>()
    private val pending = LinkedHashSet<String>()

    fun reset() {
        answers.clear()
        asked.clear()
        pending.clear()
        view.reloadLinks()
    }

    fun resolve(address: String): MdLinkInfo? {
        val id = ExLink.parse(address)?.exerciseId ?: return null
        answers[id]?.let { return it }
        if (asked.add(id)) {
            if (pending.isEmpty()) view.post { fetch() }
            pending += id
        }
        return null
    }

    private fun fetch() {
        val ids = pending.toList()
        pending.clear()
        val q = queue ?: return
        if (ids.isEmpty()) return
        q.submit("笔记里 ${ids.size} 条习题链接的做题状态", { st ->
            val stats = st.exerciseAttemptStats()
            ids.associateWith { id -> st.exercise(id)?.let { e -> e.progress(stats[e.id]) to "${e.number} ${e.plainStem.take(24)}".trim() } }
        }, { found ->
            for ((id, r) in found) answers[id] = info(r)
            view.reloadLinks()
        })
    }

    private fun info(r: Pair<ExProgress, String>?): MdLinkInfo {
        if (r == null) return MdLinkInfo(exists = false, tooltip = c.getString(R.string.ex_link_missing))
        val (p, label) = r
        val (icon, tint, word) = when (p) {
            ExProgress.RIGHT -> Triple(c.getDrawable(R.drawable.ic_check), Ui.col(c, R.color.success), R.string.ex_progress_right)
            ExProgress.WRONG -> Triple(c.getDrawable(R.drawable.ic_close), Ui.col(c, R.color.danger), R.string.ex_progress_wrong)
            ExProgress.UNGRADED -> Triple(c.getDrawable(R.drawable.ic_question), Ui.onSurface(c), R.string.ex_progress_ungraded)
            ExProgress.NOT_DONE -> Triple(ring(), null, R.string.ex_progress_not_done)
        }
        return MdLinkInfo(tooltip = c.getString(word) + " · " + label, icon = icon, iconTint = tint)
    }

    /** 没做过：一个空心圈（图标库里没有，现画） */
    private fun ring(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0)
        setStroke(Ui.dp(c, 2), Ui.onSurface(c))
        val s = Ui.dp(c, 16)
        setSize(s, s)
    }
}
