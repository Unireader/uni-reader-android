package com.xvan.unireader.local.server

import android.content.Context
import com.xvan.unireader.R
import com.xvan.unireader.local.mirror.MirrorDiff
import com.xvan.unireader.local.store.Db
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 同步冲突报告（`../docs/SERVER-MODE-PLAN.md §4.6`「冲突不阻塞：同步状态行显示 N 处冲突，点开看报告」；Mac 是工作区菜单
 * 「同步冲突（N）…」，`ServerSyncCoordinator.conflicts`）。冲突照旧按规则自动处理、不阻塞，这里只是让用户看得到。
 *
 * 来源同 Mac：① 推送回应里服务器报回的冲突（[fromPush]）；② 拉取时三方判定出的冲突（[fromPull]，`SyncClient.PullReport.conflictList`）；
 * 另加 ③ 笔记正文冲突另存的副本（[fromNoteCopy]，`NoteSync.Report.conflictPairs`）——Mac 那边只写日志，这里一起列出来。
 *
 * 与 Mac 的不同：Mac 只在 App 开着期间攒在内存里；平板上进程随时会被系统收掉、关闭后那一轮也在阅读界面关掉之后才跑，
 * 所以**存在工作区的 `UniReader/sync-conflicts.json`**（本机私有，不进库、不同步），最多留 [MAX] 条。
 * 每条记下时就把「哪本书 / 哪篇笔记」查好存进去（那一行之后可能被删，到看报告时就查不到了）。线程安全，任何线程都能调。
 */
object SyncConflicts {

    const val MAX = 200

    enum class Kind(val raw: String) {
        BOTH_MODIFIED("both_modified"), DELETE_VS_EDIT("delete_vs_edit"), BOTH_ADDED("both_added"),
        /** 笔记正文两边都改过：服务器那份留原路径，本机那份另存成冲突副本。 */
        NOTE_COPY("note_copy"),
        ;
        companion object { fun of(raw: String): Kind = entries.firstOrNull { it.raw == raw } ?: BOTH_MODIFIED }
    }

    /**
     * 一处冲突。[label] = 记下时查好的「哪一个」（书名 / 笔记路径 / 画板名，可能为空）；
     * [file] 只有 [Kind.NOTE_COPY] 有：冲突副本的相对路径（[label] 是原笔记的路径）；[seen] = 用户在报告里看过。
     */
    data class Entry(
        val id: String,
        val at: Long,
        val table: String,
        val kind: Kind,
        val keptServer: Boolean,
        val label: String,
        val file: String = "",
        val seen: Boolean = false,
    )

    private val cache = HashMap<String, MutableList<Entry>>()

    fun file(folder: File) = File(folder, "UniReader/sync-conflicts.json")

    private fun key(folder: File) = folder.absoluteFile.normalize().path

    /** 已读进内存的那份（没读过就读文件）。调用方持锁。 */
    private fun listOf(folder: File): MutableList<Entry> = cache.getOrPut(key(folder)) { decode(runCatching { file(folder).readText() }.getOrNull()) }

    fun entries(folder: File): List<Entry> = synchronized(this) { listOf(folder).toList() }

    /** 还没看过的条数（同步状态那一行显示「N 处冲突」用）。 */
    fun unseen(folder: File): Int = synchronized(this) { listOf(folder).count { !it.seen } }

    /** 追加几条（超过 [MAX] 丢最早的），写回文件，通知同步状态的监听者（抽屉那一行跟上）。 */
    fun record(folder: File, add: List<Entry>) {
        if (add.isEmpty()) return
        synchronized(this) {
            val l = listOf(folder)
            l.addAll(add)
            while (l.size > MAX) l.removeAt(0)
            save(folder, l)
        }
        android.util.Log.i(ServerSync.TAG, "${folder.name}：同步冲突 ${add.size} 处（${add.take(5).joinToString("；") { "${it.table} ${it.kind.raw} ${it.label}" }}）")
        ServerSync.notifyListeners()
    }

    /** 报告里显示过的这几条记成已读。 */
    fun markSeen(folder: File, ids: Set<String>) {
        synchronized(this) {
            val l = listOf(folder)
            var changed = false
            for (i in l.indices) if (!l[i].seen && l[i].id in ids) { l[i] = l[i].copy(seen = true); changed = true }
            if (changed) save(folder, l)
        }
        ServerSync.notifyListeners()
    }

    /** 清掉已读的（看报告时新来的、还没显示过的留着）。 */
    fun clearSeen(folder: File) {
        synchronized(this) {
            val l = listOf(folder)
            if (l.removeAll { it.seen }) save(folder, l)
        }
        ServerSync.notifyListeners()
    }

    private fun save(folder: File, l: List<Entry>) {
        val f = file(folder)
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.part")
            tmp.writeText(encode(l))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    fun encode(l: List<Entry>): String {
        val a = JSONArray()
        for (e in l) {
            a.put(
                JSONObject().put("id", e.id).put("at", e.at).put("table", e.table).put("kind", e.kind.raw)
                    .put("keptServer", e.keptServer).put("label", e.label).put("file", e.file).put("seen", e.seen),
            )
        }
        return a.toString()
    }

    fun decode(text: String?): MutableList<Entry> {
        val out = ArrayList<Entry>()
        runCatching {
            val a = JSONArray(text ?: return out)
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                out += Entry(
                    o.optString("id").ifEmpty { UUID.randomUUID().toString().uppercase() },
                    o.optLong("at"), o.optString("table"), Kind.of(o.optString("kind")),
                    o.optBoolean("keptServer"), o.optString("label"), o.optString("file"), o.optBoolean("seen"),
                )
            }
        }
        return out
    }

    // ---------- 从同步结果造条目（[db] 用来查「哪一个」，查不到就空着） ----------

    private fun newId() = UUID.randomUUID().toString().uppercase()

    fun fromPush(db: Db?, c: SyncWire.Conflict, at: Long = System.currentTimeMillis()): Entry = Entry(
        newId(), at, c.table,
        when (c.kind) {
            SyncWire.ConflictKind.BOTH_MODIFIED -> Kind.BOTH_MODIFIED
            SyncWire.ConflictKind.DELETE_VS_EDIT -> Kind.DELETE_VS_EDIT
            SyncWire.ConflictKind.BOTH_ADDED -> Kind.BOTH_ADDED
        },
        c.keptServer, db?.let { label(it, c.table, c.rowId) }.orEmpty(),
    )

    /** 拉取时的三方判定：`Side.SOURCE` = 服务器那边（`SyncClient.applyPulled` 里 theirs = 服务器）。 */
    fun fromPull(db: Db?, c: MirrorDiff.Conflict, at: Long = System.currentTimeMillis()): Entry = Entry(
        newId(), at, c.table,
        when (c.kind) {
            MirrorDiff.ConflictKind.BOTH_MODIFIED -> Kind.BOTH_MODIFIED
            MirrorDiff.ConflictKind.DELETE_VS_EDIT -> Kind.DELETE_VS_EDIT
            MirrorDiff.ConflictKind.BOTH_ADDED -> Kind.BOTH_ADDED
        },
        c.kept == MirrorDiff.Side.SOURCE, db?.let { label(it, c.table, c.rowId) }.orEmpty(),
    )

    /** [original] / [copy] 都是 `Notes/…` 相对路径（显示时去掉 `Notes/`）。 */
    fun fromNoteCopy(original: String, copy: String, at: Long = System.currentTimeMillis()): Entry =
        Entry(newId(), at, "md_doc", Kind.NOTE_COPY, keptServer = true, label = original, file = copy)

    /** 一行冲突属于哪本书 / 哪篇笔记 / 哪个画板（人话；查不到 = 空串）。 */
    fun label(db: Db, table: String, id: String): String = runCatching {
        fun one(sql: String): String? = db.query(sql, arrayOf(id)) { it.getString(0) }.firstOrNull()?.takeIf { it.isNotEmpty() }
        fun book(t: String?) = t?.let { "《$it》" }
        when (table) {
            "document" -> book(one("SELECT title FROM document WHERE id=?"))
            "variant" -> book(one("SELECT d.title FROM variant v JOIN document d ON d.id=v.document_id WHERE v.id=?"))
            "location" -> book(
                one("SELECT d.title FROM location l JOIN variant v ON v.id=l.variant_id JOIN document d ON d.id=v.document_id WHERE l.id=?"),
            )
            "note" -> db.query("SELECT d.title, n.page FROM note n JOIN document d ON d.id=n.document_id WHERE n.id=?", arrayOf(id)) {
                "《${it.getString(0)}》第 ${it.getInt(1) + 1} 页"
            }.firstOrNull()
            "ink_layer", "scratch_pad", "exercise" ->
                book(one("SELECT d.title FROM $table x JOIN document d ON d.id=x.document_id WHERE x.id=?"))
            "md_doc" -> one("SELECT rel_path FROM md_doc WHERE id=?")
            "board_note" -> one("SELECT title FROM board_note WHERE id=?")
            "board_item", "board_page" -> one("SELECT b.title FROM $table x JOIN board_note b ON b.id=x.board_id WHERE x.id=?")
            "agent_context", "schedule_plan", "schedule_item", "web_doc" -> one("SELECT title FROM $table WHERE id=?")
            "meta" -> null
            else -> null
        }
    }.getOrNull().orEmpty()

    // ---------- 显示 ----------

    /** 表名的日常说法（同 Mac `ServerSyncCoordinator.tableName`）。 */
    fun tableName(ctx: Context, table: String): String = ctx.getString(
        when (table) {
            "document", "variant", "location" -> R.string.srv_cf_t_book
            "note" -> R.string.srv_cf_t_note
            "ink_layer" -> R.string.srv_cf_t_layer
            "scratch_pad" -> R.string.srv_cf_t_scratch
            "board_note", "board_page" -> R.string.srv_cf_t_board
            "board_item" -> R.string.srv_cf_t_board_item
            "exercise" -> R.string.srv_cf_t_exercise
            "exercise_attempt" -> R.string.srv_cf_t_attempt
            "md_doc" -> R.string.srv_cf_t_md
            "agent_context", "agent_memory", "agent_turn" -> R.string.srv_cf_t_agent
            "schedule_plan", "schedule_item" -> R.string.srv_cf_t_schedule
            "web_doc", "web_kv" -> R.string.srv_cf_t_web
            "meta" -> R.string.srv_cf_t_meta
            else -> R.string.srv_cf_t_other
        },
    )

    /** 报告里的一句话：哪种东西（哪一个）· 怎么回事 · 留了哪一份；笔记正文冲突说清副本叫什么。 */
    fun describe(ctx: Context, e: Entry): String {
        if (e.kind == Kind.NOTE_COPY) {
            return ctx.getString(
                R.string.srv_cf_note_copy, e.label.removePrefix(NoteSync.PREFIX), e.file.substringAfterLast('/'),
            )
        }
        val what = tableName(ctx, e.table) + if (e.label.isEmpty()) "" else " ${e.label}"
        val how = ctx.getString(
            when (e.kind) {
                Kind.BOTH_MODIFIED -> R.string.srv_cf_both_modified
                Kind.DELETE_VS_EDIT -> R.string.srv_cf_delete_vs_edit
                else -> R.string.srv_cf_both_added
            },
        )
        val kept = ctx.getString(if (e.keptServer) R.string.srv_cf_kept_server else R.string.srv_cf_kept_local)
        return "$what · $how · $kept"
    }
}
