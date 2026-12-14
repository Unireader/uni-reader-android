package com.xvan.unireader.local.store

import android.util.Log
import com.xvan.unireader.local.Workspace
import com.xvan.unireader.shared.HL_FILL
import com.xvan.unireader.shared.InkEdit
import com.xvan.unireader.shared.Layer
import com.xvan.unireader.shared.NOTE_TAP
import com.xvan.unireader.shared.PadConst
import com.xvan.unireader.shared.Pen
import com.xvan.unireader.shared.Pt3
import com.xvan.unireader.shared.Stroke
import com.xvan.unireader.shared.TextFill
import com.xvan.unireader.shared.TextNote
import com.xvan.unireader.shared.TextRun
import java.io.Closeable
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一个工作区的持久层，对应 Mac 端 `Sources/Store/LibraryStore.swift`（schema v17）。
 *
 * 可写打开时与 Mac 一样迁移老库（[Schema.migrate]，2026-09-26 起；只读打开不迁移）。
 * SQL 语句逐条照抄 Mac，
 * 包括 `ORDER BY`——列表顺序不一致会让「Mac 上第 3 个文档」和平板上的第 3 个不是同一本。
 *
 * **非线程安全，同一时刻只能有一个线程用它**。所有权的交接是：在后台线程 [open]（开库 +
 * `wal_checkpoint` 在慢卷上是秒级，不能放主线程——§9.5），交给 [StoreQueue] 的独占线程读写，
 * 界面销毁时由同一条队列 [close]（同样含 checkpoint）。每次交接都经过 `Handler`/`Executor`，
 * 有 happens-before，不需要额外加锁；但**主线程一次都不该直接碰它**——读也一样，读同样走磁盘。
 * 后台渲染线程只碰 [com.xvan.unireader.local.PdfSource]，不碰这里。
 *
 * 例外只有一处：[com.xvan.unireader.local.LibraryActivity] 列书单时自己开一个**只读**连接，
 * 在后台线程上用完即关，不外泄——那是另一个连接，不是这一个。
 */
class LibraryStore(private val db: Db) : Closeable {

    companion object {
        /**
         * 题目草稿纸（`../docs/EXERCISE-PLAN.md §29`）：一道题一张，存成画板（`board_note.id` = 题目 id），
         * `group_name` 记这个值——不是画板笔记，画板列表里不算（同 Mac `LibraryStore.exerciseScratchGroup`）。
         */
        const val EXERCISE_SCRATCH_GROUP = "exercise"
        const val TAG = "UniReader/Store"

        /** 网页存的数据一行的 id（同 Mac `LibraryStore.webKVId`）：web_id + 0x1F + key */
        fun webKVId(webId: String, key: String) = webId + "\u001F" + key

        /**
         * 本端认得的 schema 版本 = 本端**建库**时写的那个版本（[Schema.VERSION]，对齐 Mac）。
         * 从前这里写死 7，而 Mac 早已是 12，于是每开一个正常的库都要 warn 一次——噪音盖住了
         * 真正对不上的情况。现在只有版本**真的不一样**才警告。
         */
        const val SCHEMA_VERSION = Schema.VERSION

        /** 笔迹解析并行：少于这么多条就不拆（拆的开销比省下的多） */
        private const val PARSE_PARALLEL_MIN = 200
        /** 另开几条解析线程（加上调用线程自己，共 +1 段） */
        private val PARSE_THREADS = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 3)
        private val parsePool = java.util.concurrent.Executors.newFixedThreadPool(PARSE_THREADS) { r ->
            Thread(r, "unireader-inkparse").apply { isDaemon = true }
        }

        /** 打开工作区里的库。`readOnly` 用于「库文件不可写」的场景（U 盘只读挂载等）。 */
        fun open(workspaceDir: File, readOnly: Boolean = false): LibraryStore {
            val store = LibraryStore(Db.open(File(workspaceDir, Workspace.DB_REL), readOnly))
            store.checkpoint()   // 打开即把 Mac 留下的 -wal 合并进主库（§9.2；只读连接自动跳过）
            // 可写打开 = 与 Mac 一样迁移到本端版本（补表 / 补列 / 写 schema_version，见 Schema.migrate）。
            // 迁移不上（卷只读之类）不拦开库——读路径对缺表缺列都有兜底，只是新功能（画板等）用不了。
            if (!readOnly) {
                runCatching { Schema.migrate(store.db) }
                    .onFailure { Log.w(TAG, "迁移库结构失败，按原结构继续（部分新功能用不了）", it) }
            }
            val v = store.meta("schema_version")
            if (v != SCHEMA_VERSION.toString()) {
                // 不拦：读得动就先读（Mac 升版后平板可能还没更新）。但必须留痕，
                // 否则「某些笔记不显示」会被当成渲染 bug 查很久。
                Log.w(TAG, "schema_version=$v，本端按 v$SCHEMA_VERSION 解析——字段可能对不上")
            }
            return store
        }
    }

    /** 打开/关闭各做一次；搬运工作区时只拷 .sqlite 也不会丢最近的写入 */
    fun checkpoint() = db.walCheckpointTruncate()

    /** 库文件路径（建镜像时要按它做兜底的整文件拷贝，见 `MirrorBuilder`） */
    val dbPath: String get() = db.path

    /**
     * 把整库一致地拷到 [path]（`VACUUM INTO`）。**成功返回 true，本机 SQLite 太老返回 false**。
     *
     * 为什么不是拷那三个文件：`.sqlite`/`-wal`/`-shm` 分三次拷不是原子的，中间还有写入就拿到一份
     * 撕裂的库；`VACUUM INTO` 在一个读事务里生成，天生一致，还顺带压缩。
     *
     * **`VACUUM INTO` 要 SQLite 3.27（Android 11 / API 30）**，而本模块 minSdk 26 —— 老机器上
     * 只能退回「checkpoint + 整文件拷」。那条路在本模块里同样安全：模式1 的写全部经 [StoreQueue]
     * 的独占线程，建镜像也排在同一条队列上，拷的时候不会有人在写。返回 false 让调用方走那条。
     */
    fun vacuumInto(path: String): Boolean = try {
        db.exec("VACUUM INTO ?", arrayOf<Any?>(path))
        true
    } catch (e: Exception) {
        Log.w(TAG, "VACUUM INTO 不可用（SQLite < 3.27？），退回整文件拷贝", e)
        false
    }

    /**
     * 本库里**参与同步的全部行**（离线镜像三方合并的一个输入，见 `MirrorStore.snapshot`）。
     * 走这里而不是把 [db] 开放出去：这个类的约定是「所有读写走 DAO」，
     * 为一个功能破例交出连接，下一个功能就会照着做。
     */
    fun mirrorSnapshot(): com.xvan.unireader.local.mirror.MirrorSnapshot =
        com.xvan.unireader.local.mirror.MirrorStore.snapshot(db)

    // ---------- 回收站的窄口子（`../docs/BACKUP-PLAN.md §2`，搬运全在 [TrashStore]） ----------

    fun trashArchiveDocument(documentId: String, path: File) = TrashStore.archiveDocument(db, documentId, path)
    fun trashArchiveBoard(boardId: String, path: File) = TrashStore.archiveBoard(db, boardId, path)
    fun trashArchiveWebDoc(webId: String, path: File) = TrashStore.archiveWebDoc(db, webId, path)
    fun trashArchiveExercises(ids: List<String>, path: File) = TrashStore.archiveExercises(db, ids, path)
    fun trashArchiveExerciseAttempts(ids: List<String>, path: File) = TrashStore.archiveExerciseAttempts(db, ids, path)
    fun trashArchiveNotes(documentId: String, ids: List<String>, path: File) = TrashStore.archiveNotes(db, documentId, ids, path)
    fun trashArchiveAgentMemories(ids: List<String>, path: File) = TrashStore.archiveAgentMemories(db, ids, path)
    fun trashArchiveSchedule(planIds: List<String>, itemIds: List<String>, path: File) = TrashStore.archiveSchedule(db, planIds, itemIds, path)
    fun trashMergeTarget(path: File): String? = TrashStore.mergeTarget(db, path)
    fun trashRestore(path: File, remapDocumentId: String?): Int = TrashStore.restore(db, path, remapDocumentId)

    /** 删一篇文档（库行；`note` / `ink_layer` / `scratch_pad` / 习题随外键级联删）。**调用方必须先归档**（红线 11） */
    fun deleteDocument(id: String) = db.exec("DELETE FROM document WHERE id=?", arrayOf(id))

    /** 本库 `ocr_page` 的全部键（纯 additive 表，不进基线，见 `MirrorStore.ocrKeys`） */
    fun mirrorOcrKeys(): Set<com.xvan.unireader.local.mirror.MirrorDiff.OcrKey> =
        com.xvan.unireader.local.mirror.MirrorStore.ocrKeys(db)

    /** 本库 `page_align` 的「内容 hash → updated_at」（扫描页对齐那条通道，见 `MirrorStore.alignStamps`） */
    fun mirrorAlignStamps(): Map<String, String> =
        com.xvan.unireader.local.mirror.MirrorStore.alignStamps(db)

    /** 镜像基线（`sync_base`）。不是镜像时返回空 —— 那张表只在镜像库里存在 */
    fun syncBase(): Map<String, Map<String, String>> =
        com.xvan.unireader.local.mirror.MirrorStore.syncBase(db)

    /** 重算基线（合并完成后要重置成「此刻两端一致」的样子） */
    fun rebuildSyncBase(): Int = com.xvan.unireader.local.mirror.MirrorStore.rebuildSyncBase(db)

    /**
     * 整个工作区的笔记条数（笔迹一笔也算一条）。借出记录里存一份纯展示用，
     * 让用户在源盘那端一眼看出「借走时是 3800 条」。
     */
    fun noteCount(): Int =
        db.query("SELECT COUNT(*) AS n FROM note") { it.int("n") }.firstOrNull() ?: 0

    /** 这个卷上 WAL 是否真的启用（false = FAT32/exFAT 之类，界面要提示，见 [Db.walEnabled]） */
    val walEnabled: Boolean get() = db.walEnabled

    override fun close() = db.close()

    // ---------- meta ----------

    fun meta(key: String): String? =
        db.query("SELECT value FROM meta WHERE key=?", arrayOf(key)) { it.strOrNull("value") }
            .firstOrNull()

    fun workspaceName(): String = meta("workspace_name") ?: ""

    fun setMeta(key: String, value: String) {
        db.exec(
            "INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            arrayOf<Any?>(key, value),
        )
    }

    /**
     * 工作区的**稳定身份**（离线镜像用，见 `../docs/OFFLINE-MIRROR-PLAN.md` §5.1）。没有返回 null。
     *
     * 为什么不能拿 `workspace_name` 或路径当身份：名字会被改、路径换台设备/换挂载点必变，
     * 而镜像要靠它认出「我的源盘是哪一个」——插上任意一块盘都能自动匹配，靠路径就得让用户手指。
     */
    fun workspaceId(): String? = meta("workspace_id")?.takeIf { it.isNotEmpty() }

    /**
     * 取工作区 id，没有就地补一个。**只在真的要用到时调**（建镜像/同步），
     * 不塞进开库流程：那样每个老库一打开就被写一次，而绝大多数工作区永远不会做镜像。
     * 库只读（U 盘只读挂载等）时写入会抛 → 调用方据此提示，不静默当成功。
     */
    fun ensureWorkspaceId(): String =
        workspaceId() ?: java.util.UUID.randomUUID().toString().also { setMeta("workspace_id", it) }

    /**
     * 一张表的列名集合。给「本机建出来的库结构对不对」那类自检用
     * （`androidTest/.../WorkspaceCreateTest`）——安卓建的库要能被 Mac 直接打开，
     * 少一列在 Mac 那边就是一句 SQL 报错，而不是"少显示一个字段"。
     */
    fun tableColumns(table: String): Set<String> =
        db.query("PRAGMA table_info($table)") { it.str("name") }.toSet()

    // ---------- document ----------

    fun allDocuments(): List<LibDocument> =
        db.query("SELECT * FROM document ORDER BY sort_order ASC, last_opened_at DESC") { doc(it) }

    fun document(id: String): LibDocument? =
        db.query("SELECT * FROM document WHERE id=?", arrayOf(id)) { doc(it) }.firstOrNull()

    fun updateLastOpened(documentId: String, at: String = nowIso()) {
        db.exec("UPDATE document SET last_opened_at=? WHERE id=?", arrayOf(at, documentId))
    }

    /** 把一本书移到分组（↔ Mac `setGroup`；空串 = 未分组）。调用方负责去掉首尾空白。 */
    fun setDocumentGroup(documentId: String, group: String) {
        db.exec("UPDATE document SET group_name=? WHERE id=?", arrayOf(group, documentId))
    }

    /** 整组改名（↔ Mac `renameGroup`；`to` 为空串 = 解散该组，书回未分组）。 */
    fun renameDocumentGroup(from: String, to: String) {
        db.exec("UPDATE document SET group_name=? WHERE group_name=?", arrayOf(to, from))
    }

    /** 改书名（↔ Mac `LibraryStore.rename(documentId:title:)`）：只改库里的名字，磁盘上的文件名不动。 */
    fun renameDocument(documentId: String, title: String) {
        db.exec("UPDATE document SET title=? WHERE id=?", arrayOf(title, documentId))
    }

    /**
     * 记录阅读进度（顶部所在页 + 页内比例 + 缩放倍率 + 横向滚动比例）。
     * frac 夹到 0~1，与 Mac 端 `updateProgress` 一致——越界值会让另一端复原时跳到页外。
     * hfrac = offsetX ÷ 页宽：**画板模式下页两侧还有页边，它可以大于 1**，故上限同 Mac 放到 20
     *（硬夹到 1 会把横向位置截断，重开就跳回页面上）。
     */
    fun updateProgress(documentId: String, page: Int, frac: Double, zoom: Double, hfrac: Double) {
        db.exec(
            "UPDATE document SET read_page=?, read_frac=?, read_zoom=?, read_hfrac=? WHERE id=?",
            arrayOf(page, frac.coerceIn(0.0, 1.0), zoom, hfrac.coerceIn(0.0, 20.0), documentId),
        )
    }

    /** 画板模式开关（Mac schema v12，逐文档）。老库没这列时 SQLite 会报错 → 吞掉，不拦阅读。 */
    fun setCanvasMode(documentId: String, on: Boolean) {
        try {
            db.exec("UPDATE document SET canvas_mode=? WHERE id=?", arrayOf(if (on) 1 else 0, documentId))
        } catch (e: Exception) {
            Log.w(TAG, "canvas_mode 列不存在（库是 Mac v11 及更早建的）：$e")
        }
    }

    // ---------- variant / location ----------

    fun variants(documentId: String): List<LibVariant> =
        db.query(
            "SELECT * FROM variant WHERE document_id=? ORDER BY added_at ASC",
            arrayOf(documentId),
        ) { variant(it) }

    /** 逻辑文档的全部路径（跨版本），有效优先——同 Mac 的 `locations(documentId:)` */
    fun locations(documentId: String): List<LibLocation> = db.query(
        """
        SELECT location.* FROM location
        JOIN variant ON location.variant_id = variant.id
        WHERE variant.document_id=? ORDER BY location.is_valid DESC
        """.trimIndent(),
        arrayOf(documentId),
    ) { location(it) }

    /** 某个内容版本的全部路径（离线镜像补齐文件用；Mac 对应 `locations(variantId:)`） */
    fun locationsOfVariant(variantId: String): List<LibLocation> = db.query(
        "SELECT * FROM location WHERE variant_id=? ORDER BY is_valid DESC",
        arrayOf(variantId),
    ) { location(it) }

    /** 给某个版本补一条路径（离线镜像把镜像里新加的书拷回源盘之后登记用） */
    fun addLocation(variantId: String, path: String, inWorkspace: Boolean) {
        db.exec(
            "INSERT INTO location(id,variant_id,path,is_valid,last_validated_at,in_workspace,is_relative) " +
                "VALUES(?,?,?,1,?,?,0)",
            arrayOf(UUID.randomUUID().toString().uppercase(), variantId, path, nowIso(), if (inWorkspace) 1 else 0),
        )
    }

    /**
     * 把底层连接**限时**交给离线镜像的合并逻辑（`MirrorApply`）。
     *
     * 这是本类「所有读写走 DAO」这条约定的**唯一例外**，理由在于合并要对**任意表**做通用的
     * upsert/delete（列由 `PRAGMA table_info` 现取），给它写一套 DAO 等于把 `MirrorApply`
     * 抄进这个文件。作用域式交出、只此一处、名字里带 `mirror` 便于 grep ——
     * **别拿它当"拿连接的口子"用**，下一个功能照着做，这个类就名存实亡了。
     */
    fun <T> withMirrorDb(body: (Db) -> T): T = body(db)

    fun variantByHash(hash: String): LibVariant? =
        db.query("SELECT * FROM variant WHERE content_hash=?", arrayOf(hash)) { variant(it) }.firstOrNull()

    /**
     * 导入一个 PDF：按 content hash「找到或新建」逻辑文档。SQL 逐条对齐 Mac 的
     * `findOrCreate(hash:title:pageCount:path:)`（`Sources/Store/LibraryStore.swift`）。
     *
     * 与 Mac 的**唯一差别**是这里默认 `inWorkspace=true`：Mac 上先把外部路径入库、再由
     * 「拷进工作区」补一条工作区内 location；安卓端没有"稳定的绝对路径"可言（换设备、
     * 换挂载点、拿去 Mac 上开，绝对路径一律作废），所以入库这一步就是拷进 `PDFs/`，
     * 存的直接是工作区相对路径。
     *
     * @param path 工作区相对路径（`PDFs/<uuid>.pdf`），[inWorkspace] 为假时才是别的含义。
     * @return 该 PDF 对应的逻辑文档；hash 已存在则是**原有的那一篇**（不重复建）。
     */
    fun findOrCreate(
        hash: String,
        title: String,
        pageCount: Int,
        path: String,
        inWorkspace: Boolean = true,
    ): LibDocument {
        require(hash.isNotEmpty()) { "content hash 为空" }
        val now = nowIso()
        val existing = variantByHash(hash)
        if (existing != null) {
            // 同一份内容再导一次：补一条路径（已有同路径就不动），不新建文档
            val already = db.query(
                "SELECT * FROM location WHERE variant_id=? AND path=?",
                arrayOf(existing.id, path),
            ) { location(it) }.firstOrNull()
            if (already == null) {
                db.exec(
                    "INSERT INTO location(id,variant_id,path,is_valid,last_validated_at,in_workspace,is_relative) " +
                        "VALUES(?,?,?,1,?,?,0)",
                    arrayOf(UUID.randomUUID().toString().uppercase(), existing.id, path, now, if (inWorkspace) 1 else 0),
                )
            }
            return document(existing.documentId)
                ?: throw IllegalStateException("variant 指向的 document 缺失：${existing.documentId}")
        }
        val docId = UUID.randomUUID().toString().uppercase()
        val varId = UUID.randomUUID().toString().uppercase()
        db.transaction {
            db.exec(
                "INSERT INTO document(id,title,page_count,added_at,last_opened_at,sort_order) VALUES(?,?,?,?,?,0)",
                arrayOf(docId, title, pageCount, now, now),
            )
            db.exec(
                "INSERT INTO variant(id,document_id,content_hash,page_count,added_at) VALUES(?,?,?,?,?)",
                arrayOf(varId, docId, hash, pageCount, now),
            )
            db.exec(
                "INSERT INTO location(id,variant_id,path,is_valid,last_validated_at,in_workspace,is_relative) " +
                    "VALUES(?,?,?,1,?,?,0)",
                arrayOf(UUID.randomUUID().toString().uppercase(), varId, path, now, if (inWorkspace) 1 else 0),
            )
        }
        Log.i(TAG, "入库《$title》$pageCount 页 → $path")
        return document(docId) ?: throw IllegalStateException("刚建的 document 读不回来：$docId")
    }

    // ---------- note ----------

    fun notes(documentId: String): List<LibNote> = db.query(
        "SELECT * FROM note WHERE document_id=? ORDER BY page ASC, created_at ASC",
        arrayOf(documentId),
    ) { note(it) }

    fun noteCount(documentId: String, kind: Int): Int = db.query(
        "SELECT COUNT(*) AS n FROM note WHERE document_id=? AND kind=?",
        arrayOf(documentId, kind),
    ) { it.int("n") }.firstOrNull() ?: 0

    /**
     * 插入或更新一条笔记。SQL 与 Mac 的 `upsertNote` 逐字一致：`ON CONFLICT(id)` 不改
     * `created_at`（只更新 `updated_at`），否则每次局部擦除都会把原笔迹的创建时间刷成现在，
     * 按 `created_at` 排序的绘制顺序（谁盖谁）就乱了。
     */
    fun upsertNote(n: LibNote) {
        db.exec(
            """
            INSERT INTO note(id,document_id,kind,page,anchor_x,anchor_y,anchor_w,anchor_h,payload,created_at,updated_at,points,points_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET kind=excluded.kind, page=excluded.page,
              anchor_x=excluded.anchor_x, anchor_y=excluded.anchor_y, anchor_w=excluded.anchor_w, anchor_h=excluded.anchor_h,
              payload=excluded.payload, updated_at=excluded.updated_at, points=excluded.points, points_at=excluded.points_at
            """.trimIndent(),
            arrayOf(
                n.id, n.documentId, n.kind, n.page,
                n.anchorX, n.anchorY, n.anchorW, n.anchorH,
                inkPayloadForWrite(n.payload, n.points), n.createdAt, n.updatedAt,
                n.points, if (n.points == null) null else n.updatedAt,
            ),
        )
    }

    // ---------- 笔迹点集二进制（v18，`../docs/BINARY-INK-PLAN.md`；Mac `LibraryStore` 同名一节） ----------

    /** 写库前的笔迹 payload：这一行带二进制 → JSON 点摘成 `[]`（点只存二进制）。所有写口都经这里 */
    private fun inkPayloadForWrite(payload: ByteArray, points: ByteArray?): ByteArray {
        if (points == null) return payload
        return InkPayload.stripPoints(payload)?.first ?: payload
    }

    /** 装笔迹的两张表与各自的笔迹 kind（同 Mac `inkTables`） */
    private val inkTables = listOf("note" to "2,4", "board_item" to "1")

    /** 整理游标：第几张表（[inkTables] 的下标）+ 这张表里处理到的最后一个 id */
    data class InkCompactCursor(val table: Int, val after: String)

    /**
     * 打开工作区时的整理（§5，用户 2026-09-26 定：默认就清掉 JSON 点，不留兼容副本、不备份；Mac `compactInkPoints` 同一份）
     * 的一步（一批，一个事务）：找出「二进制缺失 / 过期，或 payload 里还带 JSON 点」的笔迹行，一行一次写好——
     * 二进制有效 → 以它为准，只摘 JSON 点；否则以 JSON 点为准（旧版写的 / 改过的 / v17 老行）→ 编成二进制并摘掉。
     * `updated_at` 不动（`points_at` 仍等于它）。按 id 翻页；写时再核一次 `updated_at`。
     * 返回（整理了几行，下一步的游标；null = 全部走完）。分步是为了让宿主一批一个 [StoreQueue] 任务地排，
     * 用户这期间落的笔不用排在整个工作区后面干等。
     */
    fun compactInkPointsStep(cur: InkCompactCursor, batch: Int = 400): Pair<Int, InkCompactCursor?> {
        if (cur.table >= inkTables.size || !hasColumn("note", "points")) return 0 to null   // 只读打开的老库：没列，不整理
        val (table, kinds) = inkTables[cur.table]
        // LIKE 在 BLOB 上按文本比，`[` 不是通配符；两端写的 JSON 都是紧凑形态。不用 json_* 函数：API 26 不保证有 JSON1
        val rows = db.query(
            "SELECT id, payload, updated_at, points, points_at IS updated_at AS v FROM $table " +
                "WHERE kind IN ($kinds) AND id > ? " +
                "AND (points IS NULL OR points_at IS NOT updated_at OR payload LIKE '%\"points\":[[%') " +
                "ORDER BY id LIMIT ?",
            arrayOf(cur.after, batch),
        ) { c ->
            arrayOf<Any?>(c.str("id"), c.blob("payload"), c.str("updated_at"), c.blobOrNull("points"), c.int("v") != 0)
        }
        if (rows.isEmpty()) {
            return 0 to (if (cur.table + 1 < inkTables.size) InkCompactCursor(cur.table + 1, "") else null)
        }
        val fills = rows.mapNotNull { r ->
            val id = r[0] as String
            val payload = r[1] as ByteArray
            val up = r[2] as String
            val blob = r[3] as ByteArray?
            if (r[4] as Boolean && InkPointsBlob.decode(blob) != null) {
                val (rest, had) = InkPayload.stripPoints(payload) ?: return@mapNotNull null
                if (!had) return@mapNotNull null
                return@mapNotNull arrayOf<Any?>(blob, rest, id, up)
            }
            val pts = InkPayload.jsonPoints(payload)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            arrayOf<Any?>(InkPointsBlob.encode(pts), InkPayload.stripPoints(payload)?.first ?: payload, id, up)
        }
        if (fills.isNotEmpty()) {
            db.transaction {
                for (f in fills) {
                    db.exec("UPDATE $table SET points=?, points_at=updated_at, payload=? WHERE id=? AND updated_at=?", f)
                }
            }
        }
        return fills.size to InkCompactCursor(cur.table, rows.last()[0] as String)
    }

    private fun hasColumn(table: String, col: String): Boolean =
        db.query("PRAGMA table_info($table)") { it.str("name") }.contains(col)

    fun deleteNote(id: String) = db.exec("DELETE FROM note WHERE id=?", arrayOf(id))

    /** 删一篇文档里的几条 note（先归档的那几条，见 `Trash.deleteAnnotations`）。 */
    fun deleteNotes(documentId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        db.exec("DELETE FROM note WHERE document_id=? AND id IN (${ids.joinToString(",") { "?" }})", (listOf(documentId) + ids).toTypedArray())
    }

    /** 擦除是「删若干 + 插若干」，必须一个事务——半途崩掉会留下切了一半的笔迹（§9.3） */
    fun <T> transaction(body: () -> T): T = db.transaction(body)

    // ---------- 文字注解（note kind=0）与高亮（kind=3） ----------

    /**
     * 读出一篇文档的全部文字注解。
     *
     * `nx`/`ny` 取 `anchor_x`/`anchor_y`——**与 Mac `broadcastNotes` 发给平板的两列完全相同**，
     * 所以同一条注解的标记在模式1 与模式2 落在同一处；Mac 自己阅读区把选区注解的图钉挪到行末
     * 那是它的显示偏好，不是数据。坏 payload 单条跳过（同 [strokes] 的口径）。
     */
    fun textNotes(documentId: String): List<TextNote> {
        val out = ArrayList<TextNote>()
        var bad = 0
        for (n in notes(documentId)) {
            if (n.kind != NoteKind.TEXT) continue
            val p = TextNotePayload.parse(n.payload)
            if (p == null) { bad++; continue }
            out.add(
                TextNote(
                    n.id, n.page.toLong(), n.anchorX.toFloat(), n.anchorY.toFloat(), p.text, p.display,
                    // anchor 宽 > 0 = 选区注解：图钉要挪到行末右侧（同 Mac `markerPos`）
                    aw = n.anchorW.toFloat(), typeId = p.typeId,
                    color = p.color()?.let { c -> intArrayOf(c[0].toInt(), c[1].toInt(), c[2].toInt()) },
                    style = p.style, quote = p.quote, card = p.card, pin = p.pin,
                ),
            )
        }
        if (bad > 0) Log.w(TAG, "$documentId：$bad 条文字注解 payload 坏掉已跳过")
        return out
    }

    /**
     * 新建或改写一条文字注解，语义逐条对齐 Mac `AppModel.applyTextNote`：
     * - 已存在（含 Mac 建的**选区注解**）：**只改正文与展开方式**，anchor/quote/rects/color/type_id 一律不动。
     *   ——平板上编辑一条选区注解不该把它退化成点注解，那是不可逆的丢数据。
     * - 不存在：建一条零尺寸 anchor 的点注解（anchor=落点，quote/rects 空）。
     * - 空文本等价删除（同 Mac 丢弃空点注解的语义），调用方也可直接调 [deleteNote]。
     *
     * [marks] 非 null（模式1 的完整编辑器）时连类型 / 显式颜色 / 画法一起改（同 Mac `updateNote`）；
     * null = 老行为，这三样原样留着。
     */
    fun upsertTextNote(
        documentId: String,
        id: String,
        page: Int,
        nx: Float,
        ny: Float,
        text: String,
        display: Int = NOTE_TAP,
        marks: NoteMarks? = null,
    ) {
        val old = db.query("SELECT * FROM note WHERE id=?", arrayOf(id)) { note(it) }.firstOrNull()
        // 空正文：点注解 = 删除；选区注解（有行框）只在完整编辑器里允许留着当纯标记（同 Mac `updateNote`）
        if (text.isBlank() && (marks == null || old == null || old.anchorW <= 0.0)) { deleteNote(id); return }
        val now = nowIso()
        if (old != null && old.kind == NoteKind.TEXT) {
            val p = TextNotePayload.parse(old.payload)
                ?: TextNotePayload.ofPointNote(text, display = display)
            p.withText(text).withDisplay(display)
            if (marks != null) p.withTypeId(marks.typeId).withColor(marks.color).withStyle(marks.style)
            upsertNote(old.copy(payload = p.bytes(), updatedAt = now))
            return
        }
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.TEXT, page = page,
                anchorX = nx.toDouble(), anchorY = ny.toDouble(), anchorW = 0.0, anchorH = 0.0,
                payload = TextNotePayload.ofPointNote(text, marks?.typeId, display).bytes(),
                createdAt = now, updatedAt = now,
            ),
        )
    }

    // ---------- 撤销栈要的注解快照（模式1，`LocalCanvasView` 的撤销 / 重做） ----------

    /** 撤销栈管的注解种类：文字笔记、高亮、图片笔记（笔迹另有一条按可见笔迹对齐的路，见 [reconcileStrokes]） */
    private val undoKinds = arrayOf(NoteKind.TEXT, NoteKind.HIGHLIGHT, NoteKind.IMAGE)

    /** 这篇文档此刻的注解行（整行，含 payload），动手之前拍一份 */
    fun undoNoteRows(documentId: String): List<LibNote> = db.query(
        "SELECT * FROM note WHERE document_id=? AND kind IN (?,?,?)",
        arrayOf(documentId, *undoKinds),
    ) { note(it) }

    /**
     * 把注解行恢复成 [rows] 那一份：多出来的删、少了的补、变了的整行写回（原样，含原来的时间戳）。**一个事务**。
     * 涉及的图片顺手对账（撤销删除 = 引用回来，待删除清零；撤销新建 = 没人引用了，进待删除）。返回改了几行。
     */
    fun restoreUndoNoteRows(documentId: String, rows: List<LibNote>): Int {
        val cur = undoNoteRows(documentId).associateBy { it.id }
        val want = rows.associateBy { it.id }
        val shas = HashSet<String>()
        fun sha(n: LibNote) { if (n.kind == NoteKind.IMAGE) ImageNotePayload.parse(n.payload)?.image?.let { shas.add(it) } }
        var n = 0
        transaction {
            for ((id, old) in cur) if (id !in want) { deleteNote(id); sha(old); n++ }
            for ((id, w) in want) {
                val c = cur[id]
                if (c != null && c.page == w.page && c.payload.contentEquals(w.payload) && c.anchorX == w.anchorX &&
                    c.anchorY == w.anchorY && c.anchorW == w.anchorW && c.anchorH == w.anchorH
                ) continue
                upsertNote(w)
                sha(w)
                c?.let { sha(it) }
                n++
            }
            if (shas.isNotEmpty()) reconcileImageOrphans(shas)
        }
        return n
    }

    /** 一行 note（任何 kind）；没有返回 null */
    /**
     * 存笔记卡片手动摆的位置 / 大小（payload 键 `card: {dx, dy, w?, h?}`，Mac `NoteCard`；文字笔记 kind=0 与图片笔记 kind=6 同一个键）。
     * 就地改 JSON：别的键一个不动。同时改 `updated_at`（离线镜像 / 服务器按它取新）。
     */
    fun setNoteCard(id: String, card: com.xvan.unireader.shared.NoteCard, at: String = nowIso()) {
        val old = noteById(id) ?: return
        if (old.kind != NoteKind.TEXT && old.kind != NoteKind.IMAGE) return
        val o = JSONObject(String(old.payload, StandardCharsets.UTF_8))
        o.put("card", JSONObject().apply {
            put("dx", card.dx.toDouble())
            put("dy", card.dy.toDouble())
            card.w?.let { put("w", it.toDouble()) }
            card.h?.let { put("h", it.toDouble()) }
        })
        upsertNote(old.copy(payload = o.toString().toByteArray(StandardCharsets.UTF_8), updatedAt = at))
    }

    fun noteById(id: String): LibNote? =
        db.query("SELECT * FROM note WHERE id=?", arrayOf(id)) { note(it) }.firstOrNull()

    /**
     * 高亮换色 / 换画法（Mac `recolorHighlight` / `restyleHighlight`）：只动 payload 的 `color` / `style`，
     * 其余键原样留着。传 null 的那一样不动。不是高亮（或已被删）时什么都不做。
     */
    fun updateHighlight(id: String, rgb: IntArray?, style: Int?) {
        val old = noteById(id)?.takeIf { it.kind == NoteKind.HIGHLIGHT } ?: return
        val p = TextNotePayload.parse(old.payload) ?: return
        if (rgb != null) p.withColor(rgb)
        if (style != null) p.withStyle(style)
        upsertNote(old.copy(payload = p.bytes(), updatedAt = nowIso()))
    }

    /**
     * 高亮转文字笔记（Mac `beginNoteFromHighlight` → `commitNote(replacesHighlight:)`）：用高亮的页 / 锚点 / 原文 /
     * 行框落一条选区注解，再删掉原高亮。**一个事务**——转一半（笔记建了、高亮还在）会在页面上叠两层色。
     */
    fun highlightToNote(
        highlightId: String, noteId: String, text: String, display: Int, marks: NoteMarks,
    ): Boolean {
        val h = noteById(highlightId)?.takeIf { it.kind == NoteKind.HIGHLIGHT } ?: return false
        val hp = TextNotePayload.parse(h.payload) ?: return false
        transaction {
            insertSelectionNote(
                h.documentId, noteId, h.page,
                floatArrayOf(h.anchorX.toFloat(), h.anchorY.toFloat(), h.anchorW.toFloat(), h.anchorH.toFloat()),
                hp.quote,
                hp.rects().map { floatArrayOf(it[0].toFloat(), it[1].toFloat(), it[2].toFloat(), it[3].toFloat()) },
                text, marks.typeId, display, marks.color, marks.style,
            )
            deleteNote(highlightId)
        }
        return true
    }

    // ---------- 书签（note kind=5，`../docs/REQUIREMENTS.md §1.9`） ----------

    /**
     * 读出一篇文档的全部书签，**按「页 → 页内位置 → 建立时刻」排好**——与 Mac 的
     * `Bookmark.before` 同一口径。合并算法（[com.xvan.unireader.shared.TocMerge]）与三端显示
     * 都指望这个有序不变量；排序口径不一致，「第 2 个书签」在两端就不是同一个。
     * 坏 payload 单条跳过（同 [strokes]/[textNotes] 的口径）。
     */
    fun bookmarks(documentId: String): List<LibBookmark> {
        val out = ArrayList<LibBookmark>()
        var bad = 0
        for (n in notes(documentId)) {
            if (n.kind != NoteKind.BOOKMARK) continue
            val title = BookmarkPayload.parse(n.payload)?.title
            if (title == null) { bad++; continue }
            out.add(LibBookmark(n.id, n.page, n.anchorY.toFloat(), title, n.createdAt))
        }
        if (bad > 0) Log.w(TAG, "$documentId：$bad 枚书签 payload 坏掉已跳过")
        return out.sortedWith(
            compareBy({ it.page }, { it.frac }, { it.createdAt }),
        )
    }

    /** 加一枚书签。名字空白不落库（「名字必填」是产品规格，两模式都在落库这一层守一遍）。 */
    fun insertBookmark(documentId: String, page: Int, frac: Float, title: String): String? {
        val t = title.trim()
        if (t.isEmpty()) return null
        val id = java.util.UUID.randomUUID().toString().uppercase()
        val now = nowIso()
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.BOOKMARK, page = page,
                anchorX = 0.0, anchorY = frac.toDouble(), anchorW = 0.0, anchorH = 0.0,
                payload = BookmarkPayload.of(t).bytes(), createdAt = now, updatedAt = now,
            ),
        )
        return id
    }

    /** 改名。找不到那一条 / 不是书签 / 名字空白 → 什么都不做。 */
    fun renameBookmark(id: String, title: String) {
        val t = title.trim()
        if (t.isEmpty()) return
        val old = db.query("SELECT * FROM note WHERE id=?", arrayOf(id)) { note(it) }.firstOrNull() ?: return
        if (old.kind != NoteKind.BOOKMARK) return
        upsertNote(old.copy(payload = BookmarkPayload.of(t).bytes(), updatedAt = nowIso()))
    }

    // ---------- 自建目录（note kind=7）与回顾点（kind=8），`../docs/TOC-REVIEW-PLAN.md` ----------

    private fun tocEntryOf(n: LibNote): LibTocEntry? {
        val o = TocEntryPayload.parse(n.payload) ?: return null
        return LibTocEntry(
            n.id, n.page, n.anchorY.toFloat().coerceIn(0f, 1f),
            o.optInt("level").coerceIn(0, LibTocEntry.MAX_LEVEL), o.optString("title"), o.optInt("seq"), n.createdAt,
        )
    }

    private fun reviewOf(n: LibNote): LibReview? {
        val o = ReviewPayload.parse(n.payload) ?: return null
        return LibReview(
            n.id, n.documentId, n.page, n.anchorY.toFloat().coerceIn(0f, 1f),
            o.optString("tag"), o.optString("remark"), o.optInt("period", 1).coerceAtLeast(1),
            o.optInt("reviews").coerceAtLeast(0), o.optString("last"), n.createdAt,
        )
    }

    private fun notesOfKind(documentId: String, kind: Int): List<LibNote> = db.query(
        "SELECT * FROM note WHERE document_id=? AND kind=? ORDER BY page ASC, created_at ASC", arrayOf(documentId, kind),
    ) { note(it) }

    /** 一篇文档的自建目录，按 [LibTocEntry.ORDER] 排好 */
    fun customToc(documentId: String): List<LibTocEntry> =
        notesOfKind(documentId, NoteKind.TOC_ENTRY).mapNotNull(::tocEntryOf).sortedWith(LibTocEntry.ORDER)

    private fun tocNote(documentId: String, e: LibTocEntry, created: String, now: String) = LibNote(
        id = e.id, documentId = documentId, kind = NoteKind.TOC_ENTRY, page = e.page,
        anchorX = 0.0, anchorY = e.frac.toDouble(), anchorW = 0.0, anchorH = 0.0,
        payload = TocEntryPayload.of(e.title, e.level, e.seq), createdAt = created, updatedAt = now,
    )

    /** 新建或修改一项（id 已存在就改：名字 / 层级 / 位置） */
    fun upsertTocEntry(documentId: String, e: LibTocEntry) {
        val now = nowIso()
        upsertNote(tocNote(documentId, e, e.createdAt.ifEmpty { now }, now))
    }

    /** 整份替换：删 [oldIds]、写 [items]，一个事务（旧的由调用方先归档进回收站） */
    fun replaceCustomToc(documentId: String, oldIds: List<String>, items: List<LibTocEntry>) = db.transaction {
        deleteNotes(documentId, oldIds)
        val now = nowIso()
        for (e in items) upsertNote(tocNote(documentId, e, now, now))
    }

    /** 一篇文档的回顾点 */
    fun reviews(documentId: String): List<LibReview> =
        notesOfKind(documentId, NoteKind.REVIEW).mapNotNull(::reviewOf).sortedWith(LibReview.ORDER)

    /** 整个工作区的回顾点（文档已不在的行不要） */
    fun allReviews(): List<LibReview> = db.query(
        "SELECT n.* FROM note n JOIN document d ON d.id = n.document_id WHERE n.kind=?", arrayOf(NoteKind.REVIEW),
    ) { note(it) }.mapNotNull(::reviewOf)

    /** 新建或修改几条回顾点（一个事务） */
    fun upsertReviews(list: List<LibReview>) = db.transaction {
        val now = nowIso()
        for (r in list) upsertNote(
            LibNote(
                id = r.id, documentId = r.documentId, kind = NoteKind.REVIEW, page = r.page,
                anchorX = 0.0, anchorY = r.frac.toDouble(), anchorW = 0.0, anchorH = 0.0,
                payload = ReviewPayload.of(r.tag, r.remark, r.period.coerceAtLeast(1), r.reviews, r.last),
                createdAt = r.createdAt.ifEmpty { now }, updatedAt = now,
            ),
        )
    }

    /** 全部文字注解的锚定框（框选移动的命中判定用，见 [NoteAnchor]） */
    fun noteAnchors(documentId: String): List<NoteAnchor> = db.query(
        "SELECT id,page,anchor_x,anchor_y,anchor_w,anchor_h FROM note WHERE document_id=? AND kind=?",
        arrayOf(documentId, NoteKind.TEXT),
    ) {
        NoteAnchor(
            it.str("id"), it.int("page"),
            it.dbl("anchor_x").toFloat(), it.dbl("anchor_y").toFloat(),
            it.dbl("anchor_w").toFloat(), it.dbl("anchor_h").toFloat(),
        )
    }

    /**
     * 平移一条文字注解（框选移动）：anchor 与 payload 里的每个 rect 一起 +(dx, dy)，
     * 各角 clamp 到 0~1——与 Mac `InkEdit.translated(TextNote)` 同一实现（[InkEdit.translatedRect]）。
     * 点注解的零尺寸 anchor 照样平移，rects 为空则只动 anchor。
     */
    fun translateTextNote(noteId: String, dx: Float, dy: Float) {
        val n = db.query("SELECT * FROM note WHERE id=?", arrayOf(noteId)) { note(it) }.firstOrNull()
            ?: return
        val p = TextNotePayload.parse(n.payload) ?: return
        val a = InkEdit.translatedRect(
            doubleArrayOf(n.anchorX, n.anchorY, n.anchorW, n.anchorH), dx.toDouble(), dy.toDouble(),
        )
        val rs = p.rects().map { InkEdit.translatedRect(it, dx.toDouble(), dy.toDouble()) }
        p.mapPin { x, y -> (x + dx) to (y + dy) }   // 手动摆过的图钉跟着走（同 Mac `InkEdit.translated`）
        upsertNote(
            n.copy(
                anchorX = a[0], anchorY = a[1], anchorW = a[2], anchorH = a[3],
                payload = if (rs.isEmpty()) p.bytes() else p.withRects(rs).bytes(),
                updatedAt = nowIso(),
            ),
        )
    }

    /**
     * 缩放一条文字注解（框选缩放）：anchor 与 payload 里的每个 rect 绕锚点 `(ax, ay)` 按轴缩放，
     * 各角 clamp 到 0~1——与 Mac `InkEdit.scaled(TextNote)` 同一实现（[InkEdit.scaledRect]）。
     * **字号不缩**（注解是文字不是图形），点注解的零尺寸 anchor 照样缩放，rects 为空则只动 anchor。
     */
    fun scaleTextNote(noteId: String, ax: Float, ay: Float, sx: Float, sy: Float) {
        val n = db.query("SELECT * FROM note WHERE id=?", arrayOf(noteId)) { note(it) }.firstOrNull()
            ?: return
        val p = TextNotePayload.parse(n.payload) ?: return
        val a = InkEdit.scaledRect(
            doubleArrayOf(n.anchorX, n.anchorY, n.anchorW, n.anchorH),
            ax.toDouble(), ay.toDouble(), sx.toDouble(), sy.toDouble(),
        )
        val rs = p.rects().map {
            InkEdit.scaledRect(it, ax.toDouble(), ay.toDouble(), sx.toDouble(), sy.toDouble())
        }
        p.mapPin { x, y -> (ax + (x - ax) * sx) to (ay + (y - ay) * sy) }
        upsertNote(
            n.copy(
                anchorX = a[0], anchorY = a[1], anchorW = a[2], anchorH = a[3],
                payload = if (rs.isEmpty()) p.bytes() else p.withRects(rs).bytes(),
                updatedAt = nowIso(),
            ),
        )
    }

    /**
     * 页面上要铺的所有色块：高亮（kind=3）按自身颜色 0.38，选区注解（kind=0 且有 rects）按
     * 类型色/通用暖黄 0.32——透明度口径见 [PadConst.FILL]，与 Mac `PageCellView` 一致。
     *
     * 返回顺序 = 绘制顺序：高亮在下、注解底色在上（同 Mac 的层序）。
     * 首版**只渲染不新建**（新建高亮要先有文字选择，属下一版），所以这里没有写入口。
     */
    fun textFills(documentId: String): List<TextFill> {
        val types = noteTypeColors()
        val hi = ArrayList<TextFill>()
        val nt = ArrayList<TextFill>()
        for (n in notes(documentId)) {
            when (n.kind) {
                NoteKind.HIGHLIGHT -> {
                    val p = TextNotePayload.parse(n.payload) ?: continue
                    val rs = p.rects()
                    if (rs.isEmpty()) continue
                    val c = p.color() ?: doubleArrayOf(255.0, 214.0, 40.0, 1.0)   // 同 Mac 默认荧光黄
                    val st = p.style
                    val a = if (st == HL_FILL) PadConst.FILL.HIGHLIGHT_A else PadConst.FILL.STROKE_A
                    hi.add(
                        fillOf(n.page, rs, c[0].toInt(), c[1].toInt(), c[2].toInt(), a, style = st, highlightId = n.id),
                    )
                }
                NoteKind.TEXT -> {
                    val p = TextNotePayload.parse(n.payload) ?: continue
                    val rs = p.rects()
                    if (rs.isEmpty()) continue   // 点注解只有图钉，没有底色
                    // 显式颜色优先，其次类型色，再次通用暖黄（同 Mac `ReaderView+Marks`；图钉仍按类型色）
                    val rgb = p.color()?.let { intArrayOf(it[0].toInt(), it[1].toInt(), it[2].toInt()) }
                        ?: types[p.typeId?.uppercase()] ?: PadConst.FILL.NOTE_RGB
                    val st = p.style
                    val a = if (st == HL_FILL) PadConst.FILL.NOTE_A else PadConst.FILL.STROKE_A
                    // 带上 note.id：框选拖动时底色要跟着图钉走（高亮不参与移动，故不填）
                    nt.add(fillOf(n.page, rs, rgb[0], rgb[1], rgb[2], a, n.id, style = st))
                }
            }
        }
        return hi + nt
    }

    private fun fillOf(
        page: Int,
        rs: List<DoubleArray>,
        r: Int,
        g: Int,
        b: Int,
        a: Float,
        noteId: String = "",
        style: Int = HL_FILL,
        highlightId: String = "",
    ) = TextFill(
        page = page.toLong(),
        rects = rs.map { floatArrayOf(it[0].toFloat(), it[1].toFloat(), it[2].toFloat(), it[3].toFloat()) },
        r = r.coerceIn(0, 255), g = g.coerceIn(0, 255), b = b.coerceIn(0, 255), a = a,
        noteId = noteId, style = style, highlightId = highlightId,
    )

    /**
     * 工作区自定义笔记类型的色板（Mac `NoteType`：落 `meta(key='note_types')` 的 JSON 数组，
     * 键 `id`/`color_key`）。**没有这张表**——它就是一条 meta，坏掉/缺失按空处理，
     * 那样所有注解按通用暖黄铺色，而不是整篇不画。
     * 键统一大写：Swift 的 `UUID.uuidString` 是大写，手写进库的可能不是。
     */
    // ---------- OCR 文本层（ocr_page，只读） ----------

    /**
     * 这份内容有 OCR 缓存的话，用哪个 `provider`（行数最多的那个）。没有返回 null。
     *
     * **刻意不硬编码 provider 常量**：Mac 那边换算法就会 bump 它（2026-09-03
     * `paddle-ppocrv6` → `paddle-ppocrv6-w`，老行原地作废留在表里），安卓抄一份常量的话，
     * 每次 Mac 一 bump 平板就静默"没有文本层"了，还查不出为什么。按行数挑是自愈的。
     */
    fun ocrProvider(contentHash: String): String? =
        db.query(
            "SELECT provider, COUNT(*) AS n FROM ocr_page WHERE content_hash=? " +
                "GROUP BY provider ORDER BY n DESC LIMIT 1",
            arrayOf(contentHash),
        ) { it.getString(0) }.firstOrNull()

    /** 一份 OCR 的「版本戳」：行数 + 最新一行的时间（全工作区搜索的缓存据此判断要不要重读，`WorkspaceSearch.pdfPart`）。 */
    fun ocrStamp(contentHash: String, provider: String): String =
        db.query(
            "SELECT COUNT(*), MAX(created_at) FROM ocr_page WHERE content_hash=? AND provider=?",
            arrayOf(contentHash, provider),
        ) { "${it.getInt(0)}|${it.getString(1).orEmpty()}" }.firstOrNull().orEmpty()

    /**
     * 一份内容**全部**已缓存页的 OCR 行：页 → 原始行（未滤水印）。
     *
     * 一次全读而不是逐页懒读：水印判定要的是**跨页**统计（`OcrWatermark.buildProfile`），
     * 逐页读攒不出样本；而一本书的 OCR JSON 是几 MB 级、解析一次就够，之后划字零 I/O
     * （同 Mac `allOCRPayloads` 的理由）。**在 StoreQueue 线程上调用。**
     */
    /** 同 [ocrRuns] 但只取原始 payload 字节（解析留给调用方在别的线程做，别占库队列）。**在 StoreQueue 线程上调用。** */
    fun ocrPayloads(contentHash: String, provider: String): List<Pair<Int, ByteArray>> =
        db.query(
            "SELECT page,payload FROM ocr_page WHERE content_hash=? AND provider=?",
            arrayOf(contentHash, provider),
        ) { it.getInt(0) to it.getBlob(1) }

    fun ocrRuns(contentHash: String, provider: String): Map<Int, List<TextRun>> {
        val out = HashMap<Int, List<TextRun>>()
        db.query(
            "SELECT page,payload FROM ocr_page WHERE content_hash=? AND provider=?",
            arrayOf(contentHash, provider),
        ) { it.getInt(0) to it.getBlob(1) }.forEach { (page, payload) ->
            val runs = OcrPagePayload.parse(payload)
            if (runs.isNotEmpty()) out[page] = runs
        }
        return out
    }

    // ---------- 扫描页对齐（page_align，v14，只读，`../docs/SCAN-ALIGN-PLAN.md §3`） ----------

    /**
     * 某份内容**正在生效**的对齐参数表：有行、`enabled=1`、payload 解得开且页数与 `page_count` 列对得上，
     * 否则 null（一律按没开处理）。同 Mac `WorkspaceManager.activeTable`。
     *
     * 「与这份 PDF 的页数对得上」那道闸**在 [com.xvan.unireader.local.PdfSource] 里**：读这张表时（开文档的
     * 第一跳，库队列上）Pdfium 还没开，不知道真实页数。
     *
     * **表不存在不抛**：本端早于 v14 建的库、没被新版 Mac 打开过的老库都没有这张表，
     * 为一个显示增强把整篇文档打不开是本末倒置。**在 StoreQueue 线程上调用。**
     */
    fun activePageAlign(contentHash: String): com.xvan.unireader.shared.ScanAlignTable? {
        if (contentHash.isEmpty() || !hasTable("page_align")) return null
        return db.query(
            "SELECT enabled,page_count,payload FROM page_align WHERE content_hash=?",
            arrayOf(contentHash),
        ) { c -> Triple(c.getLong(0) != 0L, c.getInt(1), c.getBlob(2)) }
            .firstOrNull()
            ?.takeIf { it.first }
            ?.let { (_, n, payload) ->
                com.xvan.unireader.shared.ScanAlignTable.decode(payload, n).also {
                    if (it == null) Log.w(TAG, "page_align ${contentHash.take(8)} 开着但解不开（格式版本/页数/数值），按没开处理")
                }
            }
    }

    /**
     * 离线镜像合并：把这一行**原样**（时间戳字符串逐字，不经解析往返）
     * 写到 [other]，覆盖对面同键那一行。同 Mac `copyPageAlign(contentHash:to:)`。
     *
     * 逐字搬是为了下一轮干跑两侧 `updated_at` 相等、不再判出差异。
     * 对面**可能没有这张表**（本端早于 v14 建的库）→ 先按 [Schema.PAGE_ALIGN_DDL] 补建。
     * 没有这一行（或本库根本没有这张表）→ false。
     */
    fun copyPageAlign(contentHash: String, other: LibraryStore): Boolean {
        if (!hasTable("page_align")) return false
        val r = db.query("SELECT * FROM page_align WHERE content_hash=?", arrayOf(contentHash)) {
            com.xvan.unireader.local.mirror.MirrorStore.readRow(it)
        }.firstOrNull() ?: return false
        other.db.exec(Schema.PAGE_ALIGN_DDL.trimIndent())
        other.db.exec(
            "INSERT INTO page_align(content_hash,enabled,page_count,payload,created_at,updated_at) " +
                "VALUES(?,?,?,?,?,?) ON CONFLICT(content_hash) DO UPDATE SET enabled=excluded.enabled, " +
                "page_count=excluded.page_count, payload=excluded.payload, " +
                "created_at=excluded.created_at, updated_at=excluded.updated_at",
            // 取值兜底逐条照 Mac（`as? Int64 ?? 0` / `as? Data ?? Data()` / `as? String ?? ""`）
            arrayOf<Any?>(
                contentHash, r["enabled"] as? Long ?: 0L, r["page_count"] as? Long ?: 0L,
                r["payload"] as? ByteArray ?: ByteArray(0),
                r["created_at"] as? String ?: "", r["updated_at"] as? String ?: "",
            ),
        )
        return true
    }

    private fun hasTable(name: String): Boolean =
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)) { it.getString(0) }
            .isNotEmpty()

    // ---------- Agent 记忆（agent_memory，v25；`../docs/ACP-AGENT-PLAN.md §21`、`../docs/ANDROID-AGENT-PLAN.md §5`）----------
    //
    // SQL 逐条照抄 Mac `LibraryStore.swift` 的同名一节。删除只经 `Trash.deleteAgentMemories`（先归档，红线 11）。

    /** 全部记忆，最近改过的在前。老库没这张表 → 空。 */
    fun agentMemories(): List<LibAgentMemory> {
        if (!hasTable("agent_memory")) return emptyList()
        return db.query("SELECT * FROM agent_memory ORDER BY updated_at DESC, created_at DESC") {
            LibAgentMemory(it.str("id"), it.str("content"), it.str("agent"), it.str("created_at"), it.str("updated_at"))
        }
    }

    /** 删几条（同 Mac `deleteAgentMemories`）。只许在归档之后调。 */
    fun deleteAgentMemories(ids: List<String>) {
        if (ids.isEmpty() || !hasTable("agent_memory")) return
        db.exec("DELETE FROM agent_memory WHERE id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
    }

    /** 新建或整行覆盖（同 id）。`updated_at` 由调用方给（离线镜像 / 服务器同步按它取新）。 */
    fun upsertAgentMemory(m: LibAgentMemory) {
        db.exec(
            """
            INSERT INTO agent_memory(id, content, agent, created_at, updated_at) VALUES(?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET content=excluded.content, agent=excluded.agent, updated_at=excluded.updated_at
            """.trimIndent(),
            arrayOf(m.id, m.content, m.agent, m.createdAt, m.updatedAt),
        )
    }

    // ---------- 日程（schedule_plan / schedule_item，v26；`../docs/SCHEDULE-PLAN.md`、`../docs/ANDROID-AGENT-PLAN.md §5.9`）----------
    //
    // SQL 逐条照抄 Mac `LibraryStore.swift` 的日程一节（含 ORDER BY）。本端没有日程界面，只给 Agent 工具用。

    private fun schedulePlan(c: android.database.Cursor) = LibSchedulePlan(
        c.str("id"), c.str("title"), c.str("goal"), c.str("agent"), c.str("created_at"), c.str("updated_at"),
    )

    private fun scheduleItem(c: android.database.Cursor) = LibScheduleItem(
        c.str("id"), c.str("plan_id"), c.str("title"), c.str("detail"), c.str("day"), c.int("start_min", -1),
        c.int("duration_min"), c.str("done_at"), c.str("result"), c.int("seq"), c.str("agent"), c.str("created_at"), c.str("updated_at"),
    )

    private val scheduleOrder = "ORDER BY day, start_min, seq, created_at, id"

    fun hasScheduleTables(): Boolean = hasTable("schedule_plan") && hasTable("schedule_item")

    /** 全部计划，最近建的在前。 */
    fun schedulePlans(): List<LibSchedulePlan> =
        if (!hasScheduleTables()) emptyList() else db.query("SELECT * FROM schedule_plan ORDER BY created_at DESC, id") { schedulePlan(it) }

    fun upsertSchedulePlan(p: LibSchedulePlan) {
        db.exec(
            """
            INSERT INTO schedule_plan(id, title, goal, agent, created_at, updated_at) VALUES(?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET title=excluded.title, goal=excluded.goal, agent=excluded.agent,
              updated_at=excluded.updated_at
            """.trimIndent(),
            arrayOf(p.id, p.title, p.goal, p.agent, p.createdAt, p.updatedAt),
        )
    }

    /** 每份计划的事项数与做完的数（计划 id → (共, 做完)；不属于哪份计划的记在空串下）。 */
    fun schedulePlanCounts(): Map<String, Pair<Int, Int>> {
        if (!hasScheduleTables()) return emptyMap()
        return db.query(
            "SELECT plan_id, COUNT(*) AS n, SUM(CASE WHEN done_at <> '' THEN 1 ELSE 0 END) AS d FROM schedule_item GROUP BY plan_id",
        ) { it.str("plan_id") to (it.int("n") to it.int("d")) }.toMap()
    }

    fun scheduleItem(id: String): LibScheduleItem? =
        if (!hasScheduleTables()) null else db.query("SELECT * FROM schedule_item WHERE id=?", arrayOf(id)) { scheduleItem(it) }.firstOrNull()

    /** 排在 [from]…[to]（含两头）之间的事项；[planId] 非 null = 只要这份计划的。 */
    fun scheduleItems(from: String, to: String, planId: String? = null): List<LibScheduleItem> {
        if (!hasScheduleTables()) return emptyList()
        var sql = "SELECT * FROM schedule_item WHERE day <> '' AND day >= ? AND day <= ?"
        val args = arrayListOf<Any?>(from, to)
        if (planId != null) { sql += " AND plan_id=?"; args.add(planId) }
        return db.query("$sql $scheduleOrder", args.toTypedArray()) { scheduleItem(it) }
    }

    /** 一份计划的全部事项（没排日期的排最后）。 */
    fun scheduleItems(planId: String): List<LibScheduleItem> =
        if (!hasScheduleTables()) emptyList()
        else db.query("SELECT * FROM schedule_item WHERE plan_id=? ORDER BY day = '', day, start_min, seq, created_at, id", arrayOf(planId)) { scheduleItem(it) }

    /** id 以 [prefix] 开头的事项（认 8 位前缀用；不分大小写；同 Mac `scheduleItems(idPrefix:)`）。 */
    fun scheduleItemsByPrefix(prefix: String): List<LibScheduleItem> =
        if (!hasScheduleTables()) emptyList()
        else db.query(
            "SELECT * FROM schedule_item WHERE upper(id) LIKE upper(?) || '%' ESCAPE '\\' LIMIT 5",
            arrayOf(prefix.replace("%", "\\%").replace("_", "\\_")),
        ) { scheduleItem(it) }

    /** 还没排日期的事项。 */
    fun undatedScheduleItems(): List<LibScheduleItem> =
        if (!hasScheduleTables()) emptyList() else db.query("SELECT * FROM schedule_item WHERE day = '' ORDER BY seq, created_at, id") { scheduleItem(it) }

    /** 过期没做完的：排在 [day] 之前（不含）、还没打勾的。 */
    fun overdueScheduleItems(day: String): List<LibScheduleItem> =
        if (!hasScheduleTables()) emptyList()
        else db.query("SELECT * FROM schedule_item WHERE day <> '' AND day < ? AND done_at = '' $scheduleOrder", arrayOf(day)) { scheduleItem(it) }

    /** 某一天里下一件不定时事项的 `seq`（排在最后）。 */
    fun nextScheduleSeq(day: String): Int =
        (db.query("SELECT MAX(seq) FROM schedule_item WHERE day=?", arrayOf(day)) { if (it.isNull(0)) 0 else it.getInt(0) }.firstOrNull() ?: 0) + 1

    /** 新建或整行覆盖（同 id，不动 created_at），一批一个事务。 */
    fun upsertScheduleItems(items: List<LibScheduleItem>) {
        if (items.isEmpty()) return
        db.transaction {
            for (m in items) db.exec(
                """
                INSERT INTO schedule_item(id, plan_id, title, detail, day, start_min, duration_min, done_at, result, seq,
                  agent, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET plan_id=excluded.plan_id, title=excluded.title, detail=excluded.detail,
                  day=excluded.day, start_min=excluded.start_min, duration_min=excluded.duration_min,
                  done_at=excluded.done_at, result=excluded.result, seq=excluded.seq, agent=excluded.agent,
                  updated_at=excluded.updated_at
                """.trimIndent(),
                arrayOf<Any?>(m.id, m.planId, m.title, m.detail, m.day, m.startMin.toLong(), m.durationMin.toLong(), m.doneAt,
                    m.result, m.seq.toLong(), m.agent, m.createdAt, m.updatedAt),
            )
        }
    }

    /** 删几份计划（连同名下的事项）和几件事项。只许在归档之后调（`Trash.deleteSchedule`）。 */
    fun deleteSchedule(planIds: List<String>, itemIds: List<String>) {
        db.transaction {
            if (planIds.isNotEmpty()) {
                val marks = planIds.joinToString(",") { "?" }
                db.exec("DELETE FROM schedule_item WHERE plan_id IN ($marks)", planIds.toTypedArray())
                db.exec("DELETE FROM schedule_plan WHERE id IN ($marks)", planIds.toTypedArray())
            }
            if (itemIds.isNotEmpty()) db.exec("DELETE FROM schedule_item WHERE id IN (${itemIds.joinToString(",") { "?" }})", itemIds.toTypedArray())
        }
    }

    // ---------- Agent 上下文（agent_context，v23；`../docs/ACP-AGENT-PLAN.md §12`、`../docs/ANDROID-AGENT-PLAN.md §5.5`）----------
    //
    // SQL 逐条照抄 Mac `LibraryStore.swift` 的同名一节。删除本端没做（Mac 能删，回收站本端认得）。

    /** 全部上下文，最近改过的在前。老库没这张表 → 空。 */
    fun agentContexts(): List<LibAgentContext> {
        if (!hasTable("agent_context")) return emptyList()
        return db.query("SELECT * FROM agent_context ORDER BY updated_at DESC, created_at DESC") {
            LibAgentContext(
                it.str("id"), it.str("title"), it.str("summary"), it.str("agent"), it.str("session_id"),
                it.str("created_at"), it.str("updated_at"),
            )
        }
    }

    /** 新建或整行覆盖（同 id，不动 created_at）。`updated_at` 由调用方给（改标题 / 摘要都要换，同步按它取新）。 */
    fun upsertAgentContext(c: LibAgentContext) {
        db.exec(
            """
            INSERT INTO agent_context(id, title, summary, agent, session_id, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET title=excluded.title, summary=excluded.summary, agent=excluded.agent,
              session_id=excluded.session_id, updated_at=excluded.updated_at
            """.trimIndent(),
            arrayOf(c.id, c.title, c.summary, c.agent, c.sessionId, c.createdAt, c.updatedAt),
        )
    }

    // ---------- Agent 对话记录（agent_turn，v25；`../docs/ACP-AGENT-PLAN.md §22`、`../docs/ANDROID-AGENT-PLAN.md §5.4`）----------
    //
    // SQL 逐条照抄 Mac `LibraryStore.swift` 的同名一节。只追加；没有删除入口（要删得先归档，红线 11）。

    /** 记一轮（只追加，同 id 不覆盖）。 */
    fun insertAgentTurn(t: LibAgentTurn) {
        db.exec(
            """
            INSERT OR IGNORE INTO agent_turn(id, conversation_id, agent, session_id, user_text, reply_text, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?,?)
            """.trimIndent(),
            arrayOf(t.id, t.conversationId, t.agent, t.sessionId, t.userText, t.replyText, t.createdAt, t.updatedAt),
        )
    }

    /** 一段对话的各轮，按时间先后。 */
    fun agentTurns(conversationId: String): List<LibAgentTurn> {
        if (!hasTable("agent_turn")) return emptyList()
        return db.query("SELECT * FROM agent_turn WHERE conversation_id=? ORDER BY created_at, id", arrayOf(conversationId)) {
            LibAgentTurn(
                it.str("id"), it.str("conversation_id"), it.str("agent"), it.str("session_id"),
                it.str("user_text"), it.str("reply_text"), it.str("created_at"), it.str("updated_at"),
            )
        }
    }

    /** 最近的几段对话：每段的 id、第一句话、轮数、最后一轮的时间，最近的在前。 */
    fun recentAgentConversations(limit: Int): List<LibAgentConversation> {
        if (!hasTable("agent_turn")) return emptyList()
        return db.query(
            """
            SELECT conversation_id, MIN(created_at) AS started, MAX(created_at) AS last, COUNT(*) AS turns,
                   (SELECT user_text FROM agent_turn t2 WHERE t2.conversation_id = t1.conversation_id
                    ORDER BY created_at, id LIMIT 1) AS first_text,
                   (SELECT agent FROM agent_turn t3 WHERE t3.conversation_id = t1.conversation_id
                    ORDER BY created_at DESC, id DESC LIMIT 1) AS agent
            FROM agent_turn t1 GROUP BY conversation_id ORDER BY last DESC LIMIT ${limit.coerceAtLeast(1)}
            """.trimIndent(),
        ) {
            LibAgentConversation(it.str("conversation_id"), it.str("first_text"), it.str("agent"), it.int("turns"), it.str("started"), it.str("last"))
        }
    }

    // ---------- 习题（exercise / exercise_attempt，v20；`../docs/EXERCISE-PLAN.md §10.2`）----------
    //
    // SQL 逐条照抄 Mac `LibraryStore.swift` 的习题一节（含 ORDER BY）。本端只读题目、记作答、改收藏 / 错题本 / 章节；
    // 导入只在 Mac 做（Agent 经 MCP）。只读连接上老库可能没这两张表 → 当没有题。

    fun hasExerciseTables(): Boolean = hasTable("exercise") && hasTable("exercise_attempt")

    /** 习题，按「文档 → 页 → 页内先后」排。`documentId` null = 整个工作区。payload 坏了 / 题型不认识的行跳过。 */
    fun exercises(documentId: String? = null): List<com.xvan.unireader.local.exercise.Exercise> {
        if (!hasExerciseTables()) return emptyList()
        val rows = if (documentId != null) {
            db.query("SELECT * FROM exercise WHERE document_id=? ORDER BY page, seq, created_at", arrayOf(documentId)) { exercise(it) }
        } else {
            db.query("SELECT * FROM exercise ORDER BY document_id, page, seq, created_at") { exercise(it) }
        }
        return rows.filterNotNull()
    }

    /** 不关联 PDF 的题（`document_id` 为空，`../docs/EXERCISE-PLAN.md §33`，同 Mac `looseExercises`），按先后排。 */
    fun looseExercises(): List<com.xvan.unireader.local.exercise.Exercise> {
        if (!hasExerciseTables()) return emptyList()
        return db.query("SELECT * FROM exercise WHERE document_id IS NULL ORDER BY seq, created_at") { exercise(it) }.filterNotNull()
    }

    /**
     * 一本书的题全部解除关联（删这本书之前调：删 PDF 不删题，§33，同 Mac `detachExercises`）：`document_id` / `page` 置空，
     * 章节路径前面接上分组名 [group]（一般是书名），改 `updated_at`（同步按它取新）。payload 里的原题框留着不动——
     * 没有文档时各处都不用它（Mac 那边解除关联时会顺手去掉，这里不重写 payload，免得两端 JSON 写法不一样）。返回动了几道。
     */
    fun detachExercises(documentId: String, group: String): Int {
        if (!hasExerciseTables()) return 0
        val rows = db.query("SELECT id, chapter FROM exercise WHERE document_id=?", arrayOf(documentId)) {
            it.getString(0) to (it.getString(1) ?: "")
        }
        if (rows.isEmpty()) return 0
        val now = nowIso()
        db.transaction {
            for ((id, chapter) in rows) {
                val path = listOf(group) + com.xvan.unireader.local.exercise.ExChapter.parse(chapter)
                db.exec(
                    "UPDATE exercise SET document_id=NULL, page=NULL, chapter=?, updated_at=? WHERE id=?",
                    arrayOf(com.xvan.unireader.local.exercise.ExChapter.text(path), now, id),
                )
            }
        }
        return rows.size
    }

    /** 按 id 认题。也认前缀（≥ 8 位、不分大小写：Mac 2026-12-12 起生成的短链接 `&ex=<前 8 位>`）——只在恰好一道对得上时算数。 */
    fun exercise(id: String): com.xvan.unireader.local.exercise.Exercise? {
        if (!hasExerciseTables()) return null
        db.query("SELECT * FROM exercise WHERE id=?", arrayOf(id)) { exercise(it) }.firstOrNull()?.let { return it }
        val key = id.trim()
        if (key.length < 8 || key.length > 36) return null
        val hits = db.query("SELECT * FROM exercise WHERE UPPER(id) LIKE ? LIMIT 2", arrayOf(key.uppercase() + "%")) { exercise(it) }
        return hits.singleOrNull()
    }

    /** 侧栏 / 抽屉要的数：总数 / 错题本 / 收藏 / 每篇几道 + 每篇每个章节几道（两条 GROUP BY，同 Mac）。 */
    fun exerciseSummary(): com.xvan.unireader.local.exercise.ExSummary {
        if (!hasExerciseTables()) return com.xvan.unireader.local.exercise.ExSummary()
        var total = 0
        var wrong = 0
        var starred = 0
        val byDoc = HashMap<String, Int>()
        db.query(
            // 不关联 PDF 的题记在 `ExScope.LOOSE_ID` 底下（§33，同 Mac `looseExerciseOwner`）
            "SELECT COALESCE(document_id, '-'), COUNT(*), SUM(wrong), SUM(starred) FROM exercise GROUP BY document_id",
        ) { Triple(it.getString(0) ?: "-", it.getInt(1), it.getInt(2) to it.getInt(3)) }.forEach { (doc, n, ws) ->
            total += n
            wrong += ws.first
            starred += ws.second
            byDoc[doc] = n
        }
        val chapters = HashMap<String, MutableMap<List<String>, com.xvan.unireader.local.exercise.ExChapterStat>>()
        db.query(
            """
            SELECT COALESCE(document_id, '-'), chapter, COUNT(*), MIN(page), SUM(wrong), SUM(starred)
            FROM exercise GROUP BY document_id, chapter
            """.trimIndent(),
        ) {
            val first = if (it.isNull(3)) Int.MAX_VALUE else it.getInt(3)
            Triple(it.getString(0), com.xvan.unireader.local.exercise.ExChapter.parse(it.getString(1) ?: ""),
                com.xvan.unireader.local.exercise.ExChapterStat(it.getInt(2), first, it.getInt(4), it.getInt(5)))
        }.forEach { (doc, path, stat) -> chapters.getOrPut(doc) { HashMap() }[path] = stat }
        return com.xvan.unireader.local.exercise.ExSummary(total, wrong, starred, byDoc, chapters)
    }

    /**
     * 每篇文档每个章节做过几道 + 其中收藏了的几道（侧栏 / 抽屉行尾「已做 / 共」，同 Mac `exerciseDoneCounts`，
     * `../docs/EXERCISE-PLAN.md §16`）。「做过」= 至少一次作答（含书上的作答）；`EXISTS` 走作答表的索引，不读 payload。
     */
    fun exerciseDoneCounts(): List<com.xvan.unireader.local.exercise.ExDoneRow> {
        if (!hasExerciseTables()) return emptyList()
        return db.query(
            """
            SELECT COALESCE(document_id, '-'), chapter, COUNT(*), SUM(starred) FROM exercise e
            WHERE EXISTS (SELECT 1 FROM exercise_attempt a WHERE a.exercise_id = e.id)
            GROUP BY document_id, chapter
            """.trimIndent(),
        ) {
            com.xvan.unireader.local.exercise.ExDoneRow(
                it.getString(0), com.xvan.unireader.local.exercise.ExChapter.parse(it.getString(1) ?: ""),
                it.getInt(2), it.getInt(3),
            )
        }
    }

    /**
     * 每道做过的题的作答统计（同 Mac `exerciseAttemptStats`：一条 GROUP BY + 书上的作答 + 最近一次 + App 里练的最近一次）。
     * 没做过的题不在结果里。时间是 ISO 毫秒串，字典序 = 时间序。
     */
    /** 每道题还没判的作答数（同 Mac `ExerciseAttemptStats.ungraded`：`SUM(correct IS NULL)`）。网页查询用。 */
    fun exerciseUngradedCounts(): Map<String, Int> {
        if (!hasExerciseTables()) return emptyMap()
        return db.query("SELECT exercise_id, SUM(correct IS NULL) FROM exercise_attempt GROUP BY exercise_id") {
            it.getString(0) to it.getInt(1)
        }.toMap()
    }

    fun exerciseAttemptStats(): Map<String, com.xvan.unireader.local.exercise.ExAttemptStats> {
        if (!hasExerciseTables()) return emptyMap()
        val out = HashMap<String, com.xvan.unireader.local.exercise.ExAttemptStats>()
        db.query(
            "SELECT exercise_id, COUNT(*), SUM(correct=1), SUM(correct=0) FROM exercise_attempt GROUP BY exercise_id",
        ) { it.getString(0) to com.xvan.unireader.local.exercise.ExAttemptStats(it.getInt(1), it.getInt(2), it.getInt(3)) }
            .forEach { (id, s) -> out[id] = s }
        val mark = com.xvan.unireader.local.exercise.Exercise.MARK_SOURCE
        db.query("SELECT exercise_id, id, answer, correct FROM exercise_attempt WHERE source=?", arrayOf(mark)) {
            MarkRow(it.getString(0), it.getString(1), it.getString(2) ?: "", if (it.isNull(3)) null else it.getInt(3) != 0)
        }.forEach { r ->
            out[r.exerciseId]?.let {
                out[r.exerciseId] = it.copy(markedAnswer = r.answer, markedCorrect = r.correct, markedAttemptId = r.attemptId)
            }
        }
        db.query(
            """
            SELECT a.exercise_id, a.correct FROM exercise_attempt a
            JOIN (SELECT exercise_id, MAX(created_at) AS t FROM exercise_attempt GROUP BY exercise_id) m
              ON a.exercise_id = m.exercise_id AND a.created_at = m.t
            """.trimIndent(),
        ) { it.getString(0) to (if (it.isNull(1)) null else it.getInt(1) != 0) }
            .forEach { (id, c) -> out[id]?.let { out[id] = it.copy(lastCorrect = c) } }
        db.query(
            """
            SELECT a.exercise_id, a.id, a.answer, a.correct, a.created_at FROM exercise_attempt a
            JOIN (SELECT exercise_id, MAX(created_at) AS t FROM exercise_attempt WHERE source<>? GROUP BY exercise_id) m
              ON a.exercise_id = m.exercise_id AND a.created_at = m.t AND a.source<>?
            """.trimIndent(),
            arrayOf(mark, mark),
        ) { q ->
            Quad(q.getString(0), q.getString(1), q.getString(2) ?: "", if (q.isNull(3)) null else q.getInt(3) != 0, q.getString(4) ?: "")
        }.forEach { q ->
            out[q.id]?.let {
                out[q.id] = it.copy(
                    lastAttemptId = q.attemptId, lastAnswer = q.answer,
                    lastPracticedCorrect = q.correct, lastAt = q.at,
                )
            }
        }
        // v21 的评语 / 手写（只读打开的老库没有这两列 → 查不动就当没有）
        runCatching {
            db.query("SELECT id, feedback, ink IS NOT NULL FROM exercise_attempt WHERE feedback<>'' OR ink IS NOT NULL") {
                Triple(it.getString(0), it.getString(1) ?: "", it.getInt(2) != 0)
            }.associateBy { it.first }
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { extra ->
            for ((id, st) in out.entries.toList()) {
                val l = st.lastAttemptId?.let { extra[it] }
                val m = st.markedAttemptId?.let { extra[it] }
                if (l == null && m == null) continue
                out[id] = st.copy(
                    lastFeedback = l?.second ?: "", lastHasInk = l?.third ?: false,
                    markedFeedback = m?.second ?: "", markedHasInk = m?.third ?: false,
                )
            }
        }
        return out
    }

    private class Quad(val id: String, val attemptId: String, val answer: String, val correct: Boolean?, val at: String)

    private class MarkRow(val exerciseId: String, val attemptId: String, val answer: String, val correct: Boolean?)

    /**
     * 判一次作答（自己判，`../docs/EXERCISE-PLAN.md §11.3`）：同一次作答只留一个结论，改 `correct` + `judged_by='self'`；
     * 判错的同一个事务把题放进错题本（判对不移出）。只用于填空 / 主观题——选择题程序自己判。
     * `by` 预留给 Agent 批改（本端没有 Agent，现在只有 'self'）。
     */
    fun judgeExerciseAttempt(id: String, correct: Boolean, by: String = "self", at: String = nowIso(), feedback: String? = null): String? {
        var exerciseId: String? = null
        db.transaction {
            val row = db.query("SELECT exercise_id FROM exercise_attempt WHERE id=?", arrayOf(id)) { it.getString(0) }
            val eid = row.firstOrNull() ?: return@transaction
            exerciseId = eid
            // 同 Mac：给了评语（含空串 = 清掉旧评语）就一起写
            if (feedback != null) {
                db.exec("UPDATE exercise_attempt SET correct=?, judged_by=?, feedback=? WHERE id=?", arrayOf<Any?>(if (correct) 1L else 0L, by, feedback, id))
            } else {
                db.exec("UPDATE exercise_attempt SET correct=?, judged_by=? WHERE id=?", arrayOf<Any?>(if (correct) 1L else 0L, by, id))
            }
            if (!correct) db.exec("UPDATE exercise SET wrong=1, updated_at=? WHERE id=? AND wrong=0", arrayOf(at, eid))
        }
        return exerciseId
    }

    /**
     * 作答一页（同 Mac `exerciseAttemptPage`，SQL 照抄）：[exerciseIds] 给了只看这几道，否则 [documentId] 一篇，都不给 = 整个工作区；
     * [ungradedOnly] = 只要还没判的填空 / 主观题；[prefix] = 按 id 前缀找。最新的在前。返回（这一页, 总数）。
     */
    fun exerciseAttemptPage(
        exerciseIds: List<String>? = null, documentId: String? = null, ungradedOnly: Boolean = false,
        prefix: String? = null, offset: Int = 0, limit: Int = 50,
    ): Pair<List<LibExerciseAttempt>, Int> {
        if (!hasExerciseTables()) return emptyList<LibExerciseAttempt>() to 0
        val conds = ArrayList<String>()
        val args = ArrayList<Any?>()
        if (exerciseIds != null) {
            if (exerciseIds.isEmpty()) return emptyList<LibExerciseAttempt>() to 0
            conds += "a.exercise_id IN (${exerciseIds.joinToString(",") { "?" }})"
            args.addAll(exerciseIds)
        } else if (documentId != null) {
            conds += "e.document_id=?"
            args += documentId
        }
        if (ungradedOnly) conds += "a.correct IS NULL AND e.kind IN (3,4)"
        if (!prefix.isNullOrEmpty()) { conds += "UPPER(a.id) LIKE ?"; args += prefix.uppercase() + "%" }
        val from = " FROM exercise_attempt a JOIN exercise e ON e.id = a.exercise_id" + if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        val total = db.query("SELECT COUNT(*)$from", args.toTypedArray()) { it.getInt(0) }.firstOrNull() ?: 0
        val rows = db.query("SELECT a.*$from ORDER BY a.created_at DESC LIMIT ${limit.coerceAtLeast(1)} OFFSET ${offset.coerceAtLeast(0)}", args.toTypedArray()) {
            val ci = it.getColumnIndex("correct")
            val ii = it.getColumnIndex("ink")
            LibExerciseAttempt(
                it.str("id"), it.str("exercise_id"), it.str("answer"),
                if (ci < 0 || it.isNull(ci)) null else it.getInt(ci) != 0,
                it.long("elapsed_ms"), it.str("created_at"), it.str("source"),
                ii >= 0 && !it.isNull(ii) && it.getBlob(ii).isNotEmpty(),
                it.str("judged_by"), it.str("feedback"),
            )
        }
        return rows to total
    }

    /**
     * 记一次作答；答错（`correct == false`）时同一个事务里把题放进错题本（拍板 ③：答错进、只能手动出，答对**不**动 `wrong`）。
     * id 用大写 UUID（同 Mac `UUID().uuidString`）。返回这条作答的 id（填空自己判定写回用）。
     */
    fun recordExerciseAttempt(exerciseId: String, answer: String, correct: Boolean?, elapsedMs: Long, at: String = nowIso()): String {
        val id = UUID.randomUUID().toString().uppercase()
        db.transaction {
            db.exec(
                "INSERT INTO exercise_attempt(id,exercise_id,answer,correct,elapsed_ms,created_at,source) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any?>(
                    id, exerciseId, answer,
                    correct?.let { if (it) 1L else 0L }, maxOf(0L, elapsedMs), at, "",
                ),
            )
            if (correct == false) {
                db.exec("UPDATE exercise SET wrong=1, updated_at=? WHERE id=? AND wrong=0", arrayOf(at, exerciseId))
            }
        }
        return id
    }

    fun setExerciseStarred(id: String, on: Boolean, at: String = nowIso()) {
        db.exec("UPDATE exercise SET starred=?, updated_at=? WHERE id=?", arrayOf<Any?>(if (on) 1L else 0L, at, id))
    }

    /** 移出 / 放回错题本（只有用户手动才会移出）。 */
    fun setExerciseWrong(id: String, on: Boolean, at: String = nowIso()) {
        db.exec("UPDATE exercise SET wrong=?, updated_at=? WHERE id=?", arrayOf<Any?>(if (on) 1L else 0L, at, id))
    }

    /** 题目笔记（同 Mac `setExerciseNote`）：空串 = 删掉。同时改 `updated_at`（离线镜像 / 服务器按它取新）。 */
    /** 题目上的高亮（v27，`../docs/EXERCISE-PLAN.md §32`）：整组替换，空串 = 没有；同时改 `updated_at`（同步按它取新）。 */
    fun setExerciseMarks(id: String, marks: String, at: String = nowIso()) {
        db.exec("UPDATE exercise SET marks=?, updated_at=? WHERE id=?", arrayOf(marks, at, id))
    }

    fun setExerciseNote(id: String, note: String, at: String = nowIso()) {
        db.exec("UPDATE exercise SET note=?, updated_at=? WHERE id=?", arrayOf(note, at, id))
    }

    /** 这几道题里在 App 里做过的那几道（有 `source <> mark` 的作答）——清除做题记录只管这些（同 Mac）。 */
    fun exercisesWithAttempts(ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val mark = com.xvan.unireader.local.exercise.Exercise.MARK_SOURCE
        return db.query(
            "SELECT DISTINCT exercise_id FROM exercise_attempt WHERE exercise_id IN (${ids.joinToString(",") { "?" }}) AND source <> ?",
            (ids + mark).toTypedArray(),
        ) { it.getString(0) }
    }

    /**
     * 清除做题记录（同 Mac `clearExerciseAttempts`，`../docs/EXERCISE-PLAN.md §31`）：删掉这几道题在 App 里做的全部作答，
     * **书上的作答留着**；错题本按剩下的记录重算（书上答错的仍在错题本，否则移出）。一个事务。
     * 🔴 归档进回收站由上层先做（[com.xvan.unireader.local.Trash.clearExerciseAttempts]）。
     */
    fun clearExerciseAttempts(ids: List<String>, at: String = nowIso()) {
        if (ids.isEmpty()) return
        val marks = ids.joinToString(",") { "?" }
        val mark = com.xvan.unireader.local.exercise.Exercise.MARK_SOURCE
        val stillWrong = "EXISTS (SELECT 1 FROM exercise_attempt a WHERE a.exercise_id = exercise.id AND a.correct = 0)"
        db.transaction {
            db.exec("DELETE FROM exercise_attempt WHERE exercise_id IN ($marks) AND source <> ?", (ids + mark).toTypedArray())
            db.exec(
                "UPDATE exercise SET wrong = $stillWrong, updated_at = ? WHERE id IN ($marks) AND wrong <> $stillWrong",
                (listOf(at) + ids).toTypedArray(),
            )
        }
    }

    /** 删几道题（作答记录随外键级联删掉）。🔴 归档进回收站由上层先做（[com.xvan.unireader.local.Trash.deleteExercises]）。 */
    fun deleteExercises(ids: List<String>) {
        if (ids.isEmpty()) return
        db.exec("DELETE FROM exercise WHERE id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
    }

    /** 改几道题的章节（列表「设置章节…」）。 */
    fun setExerciseChapter(ids: List<String>, path: List<String>, at: String = nowIso()) {
        val text = com.xvan.unireader.local.exercise.ExChapter.text(com.xvan.unireader.local.exercise.ExChapter.clean(path))
        db.transaction {
            for (id in ids) db.exec("UPDATE exercise SET chapter=?, updated_at=? WHERE id=?", arrayOf(text, at, id))
        }
    }

    private fun exercise(c: android.database.Cursor): com.xvan.unireader.local.exercise.Exercise? {
        val kind = c.int("kind")
        if (kind !in setOf(com.xvan.unireader.local.exercise.Exercise.KIND_SINGLE,
                           com.xvan.unireader.local.exercise.Exercise.KIND_MULTIPLE,
                           com.xvan.unireader.local.exercise.Exercise.KIND_FILL,
                           com.xvan.unireader.local.exercise.Exercise.KIND_SUBJECTIVE)) return null   // 以后的新题型
        val p = com.xvan.unireader.local.exercise.ExPayload.parse(c.blob("payload")) ?: return null
        val pageIdx = c.getColumnIndex("page")
        return com.xvan.unireader.local.exercise.Exercise(
            id = c.str("id"), documentId = c.strOrNull("document_id"),
            page = if (pageIdx < 0 || c.isNull(pageIdx)) null else c.getInt(pageIdx),
            seq = c.int("seq"), kind = kind, number = c.str("number"), section = c.str("section"), payload = p,
            starred = c.bool("starred"), wrong = c.bool("wrong"), source = c.str("source"),
            createdAt = c.str("created_at"), updatedAt = c.str("updated_at"),
            chapter = com.xvan.unireader.local.exercise.ExChapter.parse(c.str("chapter")),
            note = c.getColumnIndex("note").let { i -> if (i < 0 || c.isNull(i)) "" else c.getString(i) },   // 只读打开的老库没有这一列
            marks = com.xvan.unireader.local.exercise.ExMark.decode(
                c.getColumnIndex("marks").let { i -> if (i < 0 || c.isNull(i)) "" else c.getString(i) }),
            tags = com.xvan.unireader.local.exercise.ExChapter.parse(
                c.getColumnIndex("tags").let { i -> if (i < 0 || c.isNull(i)) "" else c.getString(i) }),
        )
    }

    // ---------- 划字产物（选区注解 kind=0 / 高亮 kind=3） ----------

    /**
     * 落一条**选区注解**（kind=0，带 quote/rects）。语义对齐 Mac `commitNote(draft:)`：
     * anchor = 该页选区包围盒，payload 带上原文与逐行框（铺色 + Inspector 列表都要）。
     *
     * 与 [upsertTextNote] 分开：那条是「点注解」的读改写门面，**刻意不碰 anchor/quote/rects**
     * （见它的注释）——用它建选区注解会退化成点注解。
     */
    fun insertSelectionNote(
        documentId: String,
        id: String,
        page: Int,
        anchor: FloatArray,
        quote: String,
        rects: List<FloatArray>,
        text: String,
        typeId: String? = null,
        display: Int = NOTE_TAP,
        color: IntArray? = null,
        style: Int = HL_FILL,
        /** payload 的 `source`（同 Mac `TextNotePayload.Src`：kind / provider / url / at）；null = 用户自己写的 */
        source: JSONObject? = null,
    ) {
        val now = nowIso()
        val p = TextNotePayload.ofPointNote(text, typeId, display)
        p.withColor(color).withStyle(style)
        p.raw.put("quote", quote)
        if (source != null) p.raw.put("source", source)
        p.withRects(rects.map { doubleArrayOf(it[0].toDouble(), it[1].toDouble(), it[2].toDouble(), it[3].toDouble()) })
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.TEXT, page = page,
                anchorX = anchor[0].toDouble(), anchorY = anchor[1].toDouble(),
                anchorW = anchor[2].toDouble(), anchorH = anchor[3].toDouble(),
                payload = p.bytes(), createdAt = now, updatedAt = now,
            ),
        )
    }

    /**
     * 落一条**高亮**（kind=3）。无正文、无图钉，只给选中文字铺一层荧光色。
     * 字段口径逐条对齐 Mac `Highlight.toNote`（payload = `{quote, rects, color}`）。
     */
    fun insertHighlight(
        documentId: String,
        id: String,
        page: Int,
        anchor: FloatArray,
        quote: String,
        rects: List<FloatArray>,
        rgb: IntArray,
        style: Int = HL_FILL,
    ) {
        val now = nowIso()
        val o = JSONObject()
        o.put("quote", quote)
        val arr = JSONArray()
        for (r in rects) {
            arr.put(
                JSONArray().put(r[0].toDouble()).put(r[1].toDouble())
                    .put(r[2].toDouble()).put(r[3].toDouble()),
            )
        }
        o.put("rects", arr)
        // 存**基色**（a=1），渲染时统一降透明——与 Mac `Highlight.fillOpacity` 同一口径
        o.put("color", JSONObject().put("r", rgb[0]).put("g", rgb[1]).put("b", rgb[2]).put("a", 1.0))
        o.put("style", TextNotePayload.styleKey(style))   // Mac 的 payload 每条都写 style（含 fill）
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.HIGHLIGHT, page = page,
                anchorX = anchor[0].toDouble(), anchorY = anchor[1].toDouble(),
                anchorW = anchor[2].toDouble(), anchorH = anchor[3].toDouble(),
                payload = o.toString().toByteArray(StandardCharsets.UTF_8),
                createdAt = now, updatedAt = now,
            ),
        )
    }

    /** 工作区自定义笔记类型的完整列表（坏掉 / 缺失 = 空；通用 id 剔掉，同 Mac `WorkspaceManager.noteTypes`） */
    fun noteTypes(): List<NoteTypeDef> {
        val raw = meta("note_types") ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").ifEmpty { return@mapNotNull null }
                if (id == NoteTypeDef.GENERAL_ID) return@mapNotNull null
                NoteTypeDef(id, o.optString("name"), o.optString("color_key"), o.optString("icon_name"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "meta.note_types 解析失败，当作没有自定义类型", e)
            emptyList()
        }
    }

    /**
     * 整体重写工作区笔记类型（Mac `saveNoteTypes`：管理面板增删改后整表写回）。删掉的类型**不去改**笔记的
     * `type_id`——读的时候找不到就按通用（`NoteTypeDef.resolve`），同 Mac「N 条笔记会恢复为通用」。
     */
    fun saveNoteTypes(types: List<NoteTypeDef>) {
        val arr = JSONArray()
        for (t in types) {
            if (t.id == NoteTypeDef.GENERAL_ID) continue
            arr.put(
                JSONObject().put("id", t.id).put("name", t.name)
                    .put("color_key", t.colorKey).put("icon_name", t.iconName),
            )
        }
        setMeta("note_types", arr.toString())
    }

    /** 用着某个类型的文字笔记有几条（全工作区；删类型前的提示用，同 Mac `usageCount`） */
    fun noteTypeUsage(typeId: String): Int {
        var n = 0
        db.query("SELECT payload FROM note WHERE kind=?", arrayOf(NoteKind.TEXT)) { it.blob("payload") }
            .forEach { b -> if (TextNotePayload.parse(b)?.typeId?.equals(typeId, ignoreCase = true) == true) n++ }
        return n
    }

    fun noteTypeColors(): Map<String, IntArray> {
        val raw = meta("note_types") ?: return emptyMap()
        return try {
            val arr = JSONArray(raw)
            val out = HashMap<String, IntArray>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifEmpty { continue }
                out[id.uppercase()] = Palette.rgb(o.optString("color_key"))
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "meta.note_types 解析失败，注解一律按通用色渲染", e)
            emptyMap()
        }
    }

    /**
     * 笔记类型 → 图标名（Mac 的 SF Symbol 名，见 `NoteType.iconCandidates`）。
     * 图钉画哪个图标要用它；本端把这些名字映射成自己的 `ic_*`（见 `NoteTypeIcons`）。
     */
    fun noteTypeIcons(): Map<String, String> {
        val raw = meta("note_types") ?: return emptyMap()
        return try {
            val arr = JSONArray(raw)
            val out = HashMap<String, String>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifEmpty { continue }
                val icon = o.optString("icon_name").ifEmpty { continue }
                out[id.uppercase()] = icon
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "meta.note_types 解析失败，图钉一律用通用图标", e)
            emptyMap()
        }
    }

    // ---------- 笔迹（note kind=2 的读写门面） ----------

    /**
     * 读出一篇文档的全部笔迹。payload 坏掉的单条**跳过并记日志**，不让一条坏数据把整篇
     * 笔迹拖没（这类问题不打点就只能看到「笔迹少了几笔」）。
     */
    fun strokes(documentId: String): List<Stroke> {
        // 2026-11-24 提速（打开一篇时这一步是大头，1416 条约 0.5 秒）：
        // ① 只取笔迹行、只取要用的列（原先经 notes() 把整篇所有批注连 payload / 点集整行读出来再筛）；
        // ② 解析（字符串 → 摘点 → JSON → 二进制点）是纯 CPU 活、每条互不相干 → 分几段并行，结果按原顺序放回。
        val t0 = android.os.SystemClock.uptimeMillis()
        val raws = db.query(
            "SELECT id,page,payload,points,points_at,updated_at FROM note WHERE document_id=? AND kind=? " +
                "ORDER BY page ASC, created_at ASC",
            arrayOf(documentId, NoteKind.INK),
        ) { c -> RawInk(c.str("id"), c.int("page"), c.blob("payload"), c.blobOrNull("points"), pointsValid(c)) }
        val t1 = android.os.SystemClock.uptimeMillis()
        val parsed = arrayOfNulls<Stroke>(raws.size)
        fun parseRange(from: Int, to: Int) {
            for (i in from until to) {
                val r = raws[i]
                parsed[i] = InkPayload.readStroke(r.payload, r.id, r.page, r.points, r.pointsValid)?.first
            }
        }
        val parts = if (raws.size < PARSE_PARALLEL_MIN) 1 else PARSE_THREADS + 1
        if (parts == 1) {
            parseRange(0, raws.size)
        } else {
            val step = (raws.size + parts - 1) / parts
            // 前几段交给解析线程，最后一段本线程自己做
            val futures = (0 until parts - 1).map { k ->
                parsePool.submit { parseRange(k * step, minOf(raws.size, (k + 1) * step)) }
            }
            parseRange((parts - 1) * step, raws.size)
            futures.forEach { it.get() }
        }
        val out = ArrayList<Stroke>(raws.size)
        var bad = 0
        for (st in parsed) if (st == null) bad++ else out.add(st)
        if (bad > 0) Log.w(TAG, "$documentId：$bad 条笔迹 payload 坏掉已跳过")
        Log.i(TAG, "读笔迹 ${documentId.take(8)} ${raws.size} 条：查询 ${t1 - t0}ms · 解析 ${android.os.SystemClock.uptimeMillis() - t1}ms（$parts 段）")
        return out
    }

    private class RawInk(val id: String, val page: Int, val payload: ByteArray, val points: ByteArray?, val pointsValid: Boolean)

    /** 落一笔新笔迹（一笔一次 INSERT，别每帧写——同 Mac 的增量落库） */
    fun insertStroke(
        documentId: String,
        page: Int,
        pen: Pen,
        pts: List<Pt3>,
        layerId: String = LibInkLayer.DEFAULT_ID,
        id: String = UUID.randomUUID().toString().uppercase(),
    ): String? {
        if (pts.isEmpty()) return null   // 空笔画不落库（同 Mac `toNote` 的 guard）
        val b = boundsOf(pts)
        val now = nowIso()
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.INK, page = page,
                anchorX = b[0], anchorY = b[1], anchorW = b[2], anchorH = b[3],
                payload = InkPayload.of(pen, pts, layerId).bytes(),
                createdAt = now, updatedAt = now, points = InkPointsBlob.encode(pts),
            ),
        )
        return id
    }

    /**
     * 把库里的笔迹对齐到 [local]——擦除后**期望**的状态，按 `note.id` 分组（一条原笔迹被切成
     * 几段就有几个元素，段的先后即点集顺序）。差异按 id 比对：
     * - 库里有、[local] 里没有 → 整条被擦掉了，删。
     * - 只剩一段且点数没变 → 没被擦到，不动（擦除只会减少点，不会持平）。
     * - 其余 → **头一段改写原来那条**（[updateStrokePoints]，走 upsert 所以 `created_at` 不动、
     *   绘制顺序不变），多出来的段各插一条新的。
     *
     * **头一段必须沿用原 id，不能「删原条 + 全部新插」**：写库改到后台队列之后（§9.5），
     * 「擦一笔 → 落库 → 重读回推」这条链变长了，用户完全可能在回推到达之前又擦一笔——那一次的
     * 期望状态是照着**旧 id** 算出来的。只要原 id 还在库里，第二次比对就仍然对得上（多余的新段
     * 会被删掉重插，内容照样收敛）；要是原 id 已经被删掉换成了随机新 id，第二次比对会发现
     * 「库里这些 id 期望状态里一个都没有」，于是把整页笔迹删光——静默丢数据，最难查的那一类。
     *
     * **隐藏图层上的笔迹一条都不碰**：[local] 是画布上看得见的那些（`applyStrokes` 按可见性滤过），
     * 隐藏层的笔迹根本不在里面，照上面的规则会被当成「被擦光了」全删掉——藏一个图层再随便擦一下，
     * 那一层就没了，而界面上什么都看不出来。同 Mac `eraseNear` 的 `vis.contains(layerId)` 口径。
     *
     * 调用方在队列线程上跑（见 [StoreQueue]），整批一个事务：半途崩掉会留下切了一半的笔迹（§9.3）。
     */
    fun reconcileStrokes(documentId: String, local: Map<String, List<Stroke>>): InkDiff {
        var deleted = 0
        var updated = 0
        var inserted = 0
        // id 比较不分大小写：Mac 写的 layerId 是大写，安卓老版本建的图层行是小写
        val hidden = inkLayers(documentId).filter { !it.visible }.map { it.id.uppercase() }.toSet()
        transaction {
            for (old in strokes(documentId)) {
                if (old.layerId.uppercase() in hidden) continue
                val segs = local[old.id]
                if (segs == null) {
                    deleteNote(old.id)
                    deleted++
                    continue
                }
                if (segs.size == 1 && segs[0].pts.size == old.pts.size) continue
                updateStrokePoints(old.id, segs[0].pts)
                updated++
                for (i in 1 until segs.size) {
                    val seg = segs[i]
                    insertStroke(documentId, seg.page.toInt(), seg.pen, seg.pts, seg.layerId)
                    inserted++
                }
            }
        }
        return InkDiff(deleted, updated, inserted)
    }

    /**
     * **撤销 / 重做**用的对齐：把库里（可见图层上）的笔迹整份恢复成 [want]。与 [reconcileStrokes] 不同——
     * 那条是给擦除用的，只会删 / 切短（「点数没变 = 没擦到」），撤销一次整条擦除（要把那条**原样插回来**）、
     * 一次框选移动（点数没变但位置变了）它都做不到。这里：
     * - 库里有、[want] 里没有 → 删；
     * - [want] 里有、库里没有 → **按原 id 插回**（原笔、原图层、原页）；
     * - 两边都有但点集或笔宽不一样 → 改写点集与笔宽（id 不变）。
     * 隐藏图层上的一条不碰（同 [reconcileStrokes]）。整批一个事务。
     */
    fun restoreStrokes(documentId: String, want: List<Stroke>): InkDiff {
        var deleted = 0
        var updated = 0
        var inserted = 0
        // id 比较不分大小写：Mac 写的 layerId 是大写，安卓老版本建的图层行是小写
        val hidden = inkLayers(documentId).filter { !it.visible }.map { it.id.uppercase() }.toSet()
        val byId = want.filter { it.id.isNotEmpty() }.associateBy { it.id }
        transaction {
            val have = HashSet<String>()
            for (old in strokes(documentId)) {
                if (old.layerId.uppercase() in hidden) continue
                have.add(old.id)
                val w = byId[old.id]
                if (w == null) { deleteNote(old.id); deleted++; continue }
                if (w.pts == old.pts && w.pen.w == old.pen.w) continue
                updateStrokePoints(old.id, w.pts, w.pen.w)
                updated++
            }
            for ((id, w) in byId) {
                if (id in have || w.layerId.uppercase() in hidden) continue
                insertStroke(documentId, w.page.toInt(), w.pen, w.pts, w.layerId.ifEmpty { LibInkLayer.DEFAULT_ID }, id)
                inserted++
            }
        }
        return InkDiff(deleted, updated, inserted)
    }

    /**
     * 改一条已有笔迹的点集（局部擦除切段后的存活段 / 框选平移 / 框选缩放）。
     * 原 payload 的其余键（含本端还不认识的）原样保留，anchor 随新点集重算；
     * [width] 非空时同步改线宽（框选缩放：笔宽 ×√(sx·sy)，调用方已按 Mac 口径 clamp）。
     */
    fun updateStrokePoints(noteId: String, pts: List<Pt3>, width: Float? = null) {
        val n = db.query("SELECT * FROM note WHERE id=?", arrayOf(noteId)) { note(it) }.firstOrNull()
            ?: return
        val p = InkPayload.parse(n.payload) ?: return
        val b = boundsOf(pts)
        upsertNote(
            n.copy(
                anchorX = b[0], anchorY = b[1], anchorW = b[2], anchorH = b[3],
                payload = (if (width != null) p.withWidth(width.toDouble()) else p).withPoints(pts).bytes(),
                updatedAt = nowIso(), points = InkPointsBlob.encode(pts),
            ),
        )
    }

    // ---------- 草稿纸（scratch_pad 表：v8 建表 / v9 加 pattern 列 / v10 加 show_page 列；笔迹在 note kind=4） ----------

    /**
     * `scratch_pad` 的列名集；**表不存在**（v7 老库，还没被 v8+ 的 Mac 打开过）→ null。
     * 安卓不建表不迁移，于是每个入口都先探一次再决定怎么办（结果缓存：schema 不会在本端手里变）。
     * `PRAGMA table_info` 对不存在的表返回零行而不是抛错，正好拿来做这件事。
     */
    private val scratchPadCols: Set<String>? by lazy {
        db.query("PRAGMA table_info(scratch_pad)") { it.str("name") }
            .toSet().ifEmpty { null }
    }

    /**
     * 一篇文档的全部草稿纸，**`ORDER BY created_at ASC` 照抄 Mac**——顺序不一致会让
     * 「第 2 张纸」在两端不是同一张。v7 老库没有这张表 → 当「没有草稿纸」返回空，
     * 绝不能让它把开文档流程炸掉（handoff §2.3①）。
     */
    fun scratchPads(documentId: String): List<ScratchPad> {
        if (scratchPadCols == null) return emptyList()
        return db.query(
            "SELECT * FROM scratch_pad WHERE document_id=? ORDER BY created_at ASC",
            arrayOf(documentId),
        ) { scratchPad(it) }
    }

    /**
     * 新建/改名/改纸样都走这一个 upsert（SQL 照抄 Mac）。两个老库边界：
     * - 表不存在（v7）：写不进去，记日志后**跳过**——不建表是红线，调用方按「建不了纸」处理；
     * - `pattern` 列不存在（v8）：底纹写不进去，其余字段照写，读回来兜底 dots（§2.3②）。
     */
    fun upsertScratchPad(p: ScratchPad) {
        val cols = scratchPadCols
        if (cols == null) {
            Log.w(TAG, "scratch_pad 表不存在（v7 老库），草稿纸 id=${p.id.take(8)} 未落库——用 v8+ 的 Mac 打开一次此工作区即可补上")
            return
        }
        if ("show_page" in cols) {
            // v10+：整套列都在
            db.exec(
                """
                INSERT INTO scratch_pad(id,document_id,title,anchor_page,anchor_x,anchor_y,bg,pattern,show_page,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET title=excluded.title, anchor_page=excluded.anchor_page,
                  anchor_x=excluded.anchor_x, anchor_y=excluded.anchor_y, bg=excluded.bg,
                  pattern=excluded.pattern, show_page=excluded.show_page, updated_at=excluded.updated_at
                """.trimIndent(),
                arrayOf(
                    p.id, p.documentId, p.title, p.anchorPage, p.anchorX, p.anchorY,
                    p.bg, p.pattern, if (p.showPage) 1 else 0, p.createdAt, p.updatedAt,
                ),
            )
        } else if ("pattern" in cols) {
            // v9 老库：没有 show_page 列，页面底图开关写不进去（读回来兜底 false，界面跟着退回去）
            db.exec(
                """
                INSERT INTO scratch_pad(id,document_id,title,anchor_page,anchor_x,anchor_y,bg,pattern,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET title=excluded.title, anchor_page=excluded.anchor_page,
                  anchor_x=excluded.anchor_x, anchor_y=excluded.anchor_y, bg=excluded.bg,
                  pattern=excluded.pattern, updated_at=excluded.updated_at
                """.trimIndent(),
                arrayOf(
                    p.id, p.documentId, p.title, p.anchorPage, p.anchorX, p.anchorY,
                    p.bg, p.pattern, p.createdAt, p.updatedAt,
                ),
            )
        } else {
            db.exec(
                """
                INSERT INTO scratch_pad(id,document_id,title,anchor_page,anchor_x,anchor_y,bg,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET title=excluded.title, anchor_page=excluded.anchor_page,
                  anchor_x=excluded.anchor_x, anchor_y=excluded.anchor_y, bg=excluded.bg,
                  updated_at=excluded.updated_at
                """.trimIndent(),
                arrayOf(
                    p.id, p.documentId, p.title, p.anchorPage, p.anchorX, p.anchorY,
                    p.bg, p.createdAt, p.updatedAt,
                ),
            )
        }
    }

    /**
     * 删除一张草稿纸，**连带删掉纸上全部笔迹**（`note` 里 kind=4 且 payload.padId 指向它的行）。
     * Mac 端靠内存对账删笔迹，安卓这边得显式删（handoff §2.4）——漏了第二步就是一堆无处可归的
     * 孤儿笔迹留在库里。两步一个事务（同擦除的理由，§9.3）。表不存在时纸行没得删，
     * 孤儿笔迹照清（防的就是「纸没了、笔迹还在」这一种状态）。
     */
    fun deleteScratchPad(id: String) {
        transaction {
            if (scratchPadCols != null) {
                db.exec("DELETE FROM scratch_pad WHERE id=?", arrayOf(id))
            }
            val orphans = db.query(
                "SELECT id,payload FROM note WHERE kind=?",
                arrayOf(NoteKind.SCRATCH_INK),
            ) { c -> c.str("id") to c.blob("payload") }
                .filter { (_, payload) -> InkPayload.parse(payload)?.padId == id }
            for ((noteId, _) in orphans) deleteNote(noteId)
        }
    }

    /**
     * 读出一篇文档的全部草稿纸笔迹（note kind=4），**按 payload.padId 分到各张纸**。
     * 与 [strokes]（kind=2 页内）互不串台——两条读取路径各按 kind 一刀切干净。
     * kind=4 但 payload 缺 padId 的是坏数据（无处可归的孤儿），跳过并记日志
     * （同 Mac `InkStroke(note:)` 的丢弃口径），绝不混进页内笔迹。
     */
    fun scratchStrokes(documentId: String): Map<String, List<Stroke>> {
        val out = LinkedHashMap<String, MutableList<Stroke>>()
        var bad = 0
        for (n in notes(documentId)) {
            if (n.kind != NoteKind.SCRATCH_INK) continue
            val s = InkPayload.readStroke(n.payload, n.id, 0, n.points, n.pointsValid)?.first
            val padId = s?.padId?.ifEmpty { null }
            if (s == null || padId == null) { bad++; continue }
            out.getOrPut(padId) { ArrayList() }.add(s)
        }
        if (bad > 0) Log.w(TAG, "$documentId：$bad 条草稿纸笔迹坏掉/缺 padId 已跳过")
        return out
    }

    /**
     * 落一笔草稿纸笔迹（kind=4，page 固定 0——画布不属于任何一页，payload 带 padId）。
     * anchor 是**画布坐标**包围盒（可负，只作检索/调试用，没有页内语义），同 Mac `InkStroke.toNote`。
     * 草稿纸不分图层，`layerId` 照 Mac 落库时仍写默认层。
     */
    fun insertScratchStroke(
        documentId: String,
        padId: String,
        pen: Pen,
        pts: List<Pt3>,
        id: String = UUID.randomUUID().toString().uppercase(),
    ): String? {
        if (pts.isEmpty()) return null   // 空笔画不落库（同 insertStroke 的 guard）
        val b = boundsOf(pts)
        val now = nowIso()
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.SCRATCH_INK, page = 0,
                anchorX = b[0], anchorY = b[1], anchorW = b[2], anchorH = b[3],
                payload = InkPayload.of(pen, pts, LibInkLayer.DEFAULT_ID, padId).bytes(),
                createdAt = now, updatedAt = now, points = InkPointsBlob.encode(pts),
            ),
        )
        return id
    }

    /** 框选移动 / 缩放后的草稿纸笔迹写回（点 + 线宽，id 不变；理由同 [updateBoardStrokes]）。整批一个事务 */
    fun updateScratchStrokes(list: List<Stroke>) {
        transaction {
            for (s in list) if (s.id.isNotEmpty()) updateStrokePoints(s.id, s.pts, s.pen.w)
        }
    }

    /**
     * 草稿纸擦除的对账落库：[reconcileStrokes] 的 kind=4 变体，只比对 [padId] 这张纸上的笔迹。
     * 两处有意的不同：
     * - **没有隐藏图层过滤**——草稿纸不分图层（handoff §2.3 顺带提醒），那套过滤在这里无对象；
     * - 多出来的段走 [insertScratchStroke]（kind=4 + 带 padId），不是页内的 insertStroke。
     * 「头一段沿用原 id」的理由与 [reconcileStrokes] 完全相同（回推在途时的二次擦除要对得上），
     * 整批一个事务（§9.3）。调用方在队列线程上跑。
     */
    fun reconcileScratchStrokes(documentId: String, padId: String, local: Map<String, List<Stroke>>): InkDiff {
        var deleted = 0
        var updated = 0
        var inserted = 0
        transaction {
            for (old in scratchStrokes(documentId)[padId].orEmpty()) {
                val segs = local[old.id]
                if (segs == null) {
                    deleteNote(old.id)
                    deleted++
                    continue
                }
                if (segs.size == 1 && segs[0].pts.size == old.pts.size) continue
                updateStrokePoints(old.id, segs[0].pts)
                updated++
                for (i in 1 until segs.size) {
                    insertScratchStroke(documentId, padId, segs[i].pen, segs[i].pts)
                    inserted++
                }
            }
        }
        return InkDiff(deleted, updated, inserted)
    }

    // ---------- 画板笔记（board_note / board_item，v16；`../docs/BOARD-NOTE-PLAN.md §2`） ----------
    //
    // SQL 照抄 Mac `LibraryStore.swift` 的「画板笔记」一节（含 ORDER BY）。表不存在（没被新版 Mac
    // 打开过、且是只读连接没补建上的库）一律当「没有画板」处理，绝不让它把书库/开档流程炸掉。

    /** 两张表都在不在（只读连接上可能不在：补建只在可写打开时做，见 [open]） */
    fun hasBoardTables(): Boolean = hasTable("board_note") && hasTable("board_item")

    /**
     * 画板笔记列表（不含题目草稿纸：`group_name` = [EXERCISE_SCRATCH_GROUP]，同 Mac `LibraryStore.boards()`）。
     * 按新建时间排、新的在前：打开 / 编辑都不挪位置（用户 2026-11-20 定，所有端一致）。
     */
    fun boards(): List<BoardNote> {
        if (!hasTable("board_note")) return emptyList()
        return db.query(
            "SELECT * FROM board_note WHERE group_name <> ? ORDER BY created_at DESC, id",
            arrayOf(EXERCISE_SCRATCH_GROUP),
        ) { board(it) }
    }

    fun board(id: String): BoardNote? {
        if (!hasTable("board_note")) return null
        return db.query("SELECT * FROM board_note WHERE id=?", arrayOf(id)) { board(it) }.firstOrNull()
    }

    // ---------- 网页（web_doc / web_kv，`../docs/WEB-DOC-PLAN.md §2`，SQL 照抄 Mac） ----------

    fun webDocs(): List<LibWebDoc> {
        if (!hasTable("web_doc")) return emptyList()
        return db.query("SELECT * FROM web_doc ORDER BY COALESCE(last_opened_at, created_at) DESC") { webDoc(it) }
    }

    fun webDoc(id: String): LibWebDoc? {
        if (!hasTable("web_doc")) return null
        return db.query("SELECT * FROM web_doc WHERE id=?", arrayOf(id)) { webDoc(it) }.firstOrNull()
    }

    fun upsertWebDoc(w: LibWebDoc) {
        db.exec(
            """
            INSERT INTO web_doc(id,title,entry,manifest,bytes,group_name,created_at,updated_at,last_opened_at)
            VALUES(?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET title=excluded.title, entry=excluded.entry, manifest=excluded.manifest,
              bytes=excluded.bytes, group_name=excluded.group_name, updated_at=excluded.updated_at,
              last_opened_at=excluded.last_opened_at
            """.trimIndent(),
            arrayOf(w.id, w.title, w.entry, w.manifest, w.bytes, w.groupName, w.createdAt, w.updatedAt, w.lastOpenedAt),
        )
    }

    /** 只记「最近打开」（不动 updated_at，同画板）。 */
    fun touchWebDocOpened(id: String, at: String = nowIso()) {
        if (!hasTable("web_doc")) return
        db.exec("UPDATE web_doc SET last_opened_at=? WHERE id=?", arrayOf(at, id))
    }

    /** 删一份网页连同它存的数据（一个事务）。归档进回收站由上层先做。 */
    fun deleteWebDoc(id: String) {
        if (!hasTable("web_doc")) return
        db.transaction {
            db.exec("DELETE FROM web_kv WHERE web_id=?", arrayOf(id))
            db.exec("DELETE FROM web_doc WHERE id=?", arrayOf(id))
        }
    }

    /** 全部网页清单里用到的文件哈希（清理 `Web/`、同步补文件用）。 */
    fun webFileHashes(): Set<String> {
        if (!hasTable("web_doc")) return emptySet()
        val out = HashSet<String>()
        db.query("SELECT manifest FROM web_doc") { it.str("manifest") }.forEach { out += com.xvan.unireader.local.web.WebAssets.hashes(it) }
        return out
    }

    fun webKV(webId: String): List<Pair<String, String>> {
        if (!hasTable("web_kv")) return emptyList()
        return db.query("SELECT key, value FROM web_kv WHERE web_id=? ORDER BY key", arrayOf(webId)) { it.str("key") to it.str("value") }
    }

    fun webKVValue(webId: String, key: String): String? {
        if (!hasTable("web_kv")) return null
        return db.query("SELECT value FROM web_kv WHERE id=?", arrayOf(webKVId(webId, key))) { it.str("value") }.firstOrNull()
    }

    /** 写一个键（值是 JSON 文本）。值没变就不写（不改 updated_at，免得同步当成改动）。 */
    fun setWebKV(webId: String, key: String, value: String, at: String = nowIso()) {
        db.exec(
            """
            INSERT INTO web_kv(id,web_id,key,value,updated_at) VALUES(?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at
            WHERE web_kv.value <> excluded.value
            """.trimIndent(),
            arrayOf(webKVId(webId, key), webId, key, value, at),
        )
    }

    fun removeWebKV(webId: String, key: String) {
        if (!hasTable("web_kv")) return
        db.exec("DELETE FROM web_kv WHERE id=?", arrayOf(webKVId(webId, key)))
    }

    fun clearWebKV(webId: String) {
        if (!hasTable("web_kv")) return
        db.exec("DELETE FROM web_kv WHERE web_id=?", arrayOf(webId))
    }

    /** 一份网页存了几个键、共多少字节（键 + 值的 UTF-8 字节，上限检查用）。 */
    fun webKVUsage(webId: String): Pair<Int, Int> {
        if (!hasTable("web_kv")) return 0 to 0
        return db.query(
            "SELECT COUNT(*) AS n, COALESCE(SUM(LENGTH(CAST(value AS BLOB)) + LENGTH(CAST(key AS BLOB))),0) AS b FROM web_kv WHERE web_id=?",
            arrayOf(webId),
        ) { it.int("n") to it.int("b") }.firstOrNull() ?: (0 to 0)
    }

    private fun webDoc(c: android.database.Cursor) = LibWebDoc(
        id = c.str("id"), title = c.str("title"), entry = c.str("entry").ifEmpty { "index.html" },
        manifest = c.str("manifest").ifEmpty { "[]" }, bytes = c.long("bytes"), groupName = c.str("group_name"),
        createdAt = c.str("created_at"), updatedAt = c.str("updated_at"), lastOpenedAt = c.strOrNull("last_opened_at"),
    )

    /** 新建 / 改名 / 改纸样都走这一个 upsert（SQL 照抄 Mac `upsertBoard`） */
    fun upsertBoard(b: BoardNote) {
        db.exec(
            """
            INSERT INTO board_note(id,title,bg,pattern,group_name,created_at,updated_at,viewport_x,viewport_y,viewport_zoom,last_opened_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET title=excluded.title, bg=excluded.bg, pattern=excluded.pattern,
              group_name=excluded.group_name, updated_at=excluded.updated_at, last_opened_at=excluded.last_opened_at
            """.trimIndent(),
            arrayOf(
                b.id, b.title, b.bg, b.pattern, b.groupName, b.createdAt, b.updatedAt,
                b.viewportX, b.viewportY, b.viewportZoom, b.lastOpenedAt,
            ),
        )
    }

    /** 只记「最近打开」（**不动 updated_at**——打开不算改动，否则离线镜像会把没改过的画板当成改过） */
    fun touchBoardOpened(id: String, at: String = nowIso()) {
        if (!hasTable("board_note")) return
        db.exec("UPDATE board_note SET last_opened_at=? WHERE id=?", arrayOf(at, id))
    }

    /** 只记视口（离开时的原点+缩放；同 [touchBoardOpened] 不动 updated_at，见 `BoardNote.viewportZoom` 注释） */
    fun saveBoardViewport(id: String, x: Double, y: Double, zoom: Double) {
        if (!hasTable("board_note")) return
        db.exec(
            "UPDATE board_note SET viewport_x=?, viewport_y=?, viewport_zoom=? WHERE id=?",
            arrayOf(x, y, zoom, id),
        )
    }

    /** 删一篇画板笔记，上面的全部条目随外键 CASCADE 一起走（`foreign_keys=ON` 在 [Db.open] 里开着） */
    fun deleteBoard(id: String) {
        if (!hasTable("board_note")) return
        db.exec("DELETE FROM board_note WHERE id=?", arrayOf(id))
    }

    /** 一篇画板的全部条目，`ORDER BY created_at ASC`（= 叠放序，照抄 Mac `boardItems`） */
    fun boardItems(boardId: String): List<BoardItem> {
        if (!hasTable("board_item")) return emptyList()
        return db.query(
            "SELECT * FROM board_item WHERE board_id=? ORDER BY created_at ASC",
            arrayOf(boardId),
        ) { boardItem(it) }
    }

    /** 每篇画板有几条东西（书库列表的副标题用） */
    fun boardItemCounts(): Map<String, Int> {
        if (!hasTable("board_item")) return emptyMap()
        return db.query("SELECT board_id, COUNT(*) AS n FROM board_item GROUP BY board_id") {
            it.getString(0) to it.int("n")
        }.toMap()
    }

    /**
     * 一篇画板上的笔迹（kind=1），转成画布用的 [Stroke]（page 恒 0、点是**画布坐标**）。
     * 分页画板（[ps] 有页）：payload 带 `page` 的点是页内坐标，加上那页的画布左上角；那页已不在（镜像合并里
     * 一边删了页）→ 这条不显示（同 Mac `InkStroke(boardItem:origin:)` 返回 nil）。
     */
    fun boardStrokes(boardId: String, ps: BoardPageSet = BoardPageSet.NONE): List<Stroke> =
        boardStrokesOf(boardId, boardItems(boardId), ps)

    /** 同 [boardStrokes]，但用已经读好的 `board_item` 行（开画板时图片与笔迹共用一次读库） */
    fun boardStrokesOf(boardId: String, items: List<BoardItem>, ps: BoardPageSet = BoardPageSet.NONE): List<Stroke> {
        val out = ArrayList<Stroke>()
        var bad = 0
        var orphan = 0
        for (it in items) {
            if (it.kind != BoardItem.KIND_INK) continue
            val r = InkPayload.readStrokeAt(it.payload, it.id, it.points, it.pointsValid) { pg ->
                ps.originOf(pg)?.let { o -> floatArrayOf(o.ox, o.oy) }
            }
            if (r == null) { bad++; continue }
            val (s, pg, shifted) = r
            if (pg == null || shifted) { out.add(s); continue }
            val o = ps.originOf(pg)
            if (o == null) { orphan++; continue }
            out.add(s.copy(pts = s.pts.map { q -> Pt3(q.x + o.ox, q.y + o.oy, q.p) }))
        }
        if (bad > 0) Log.w(TAG, "画板 ${boardId.take(8)}：$bad 条笔迹 payload 坏掉已跳过")
        if (orphan > 0) Log.w(TAG, "画板 ${boardId.take(8)}：$orphan 条笔迹所在的页已不在，不显示")
        return out
    }

    // ---- 分页画板的页（board_page，v17；SQL 照抄 Mac `boardPages` / `upsertBoardPage` / `deleteBoardPage`） ----

    fun boardPages(boardId: String): List<BoardPage> {
        if (!hasTable("board_page")) return emptyList()
        return db.query(
            "SELECT * FROM board_page WHERE board_id=? ORDER BY sort_key ASC, created_at ASC",
            arrayOf(boardId),
        ) { boardPage(it) }
    }

    fun upsertBoardPage(p: BoardPage) {
        db.exec(
            """
            INSERT INTO board_page(id,board_id,sort_key,width,height,template,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET sort_key=excluded.sort_key, width=excluded.width, height=excluded.height,
              template=excluded.template, updated_at=excluded.updated_at
            """.trimIndent(),
            arrayOf(p.id, p.boardId, p.sortKey, p.width, p.height, p.template, p.createdAt, p.updatedAt),
        )
    }

    fun deleteBoardPage(id: String) = db.exec("DELETE FROM board_page WHERE id=?", arrayOf(id))

    /**
     * 删页时连同页上的条目一起删：payload `page` 指向 [pageIds] 里任一页的笔迹 / 图片。返回删了几条。
     * 归属看 payload 的 `page` 键——那就是落库时「第一个点 / 矩形上沿落在哪页」定下来的归属。
     */
    fun deleteBoardItemsOnPages(boardId: String, pageIds: Set<String>): Int {
        val ids = pageIds.map { it.uppercase() }.toSet()
        var n = 0
        for (it in boardItems(boardId)) {
            val pg = try {
                JSONObject(String(it.payload, StandardCharsets.UTF_8)).optString("page")
            } catch (e: Exception) {
                ""
            }
            if (pg.isNotEmpty() && pg.uppercase() in ids) {
                deleteBoardItem(it.id)
                n++
            }
        }
        return n
    }

    fun upsertBoardItem(i: BoardItem) {
        db.exec(
            """
            INSERT INTO board_item(id,board_id,kind,x,y,w,h,payload,created_at,updated_at,points,points_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET kind=excluded.kind, x=excluded.x, y=excluded.y, w=excluded.w, h=excluded.h,
              payload=excluded.payload, updated_at=excluded.updated_at, points=excluded.points, points_at=excluded.points_at
            """.trimIndent(),
            arrayOf(
                i.id, i.boardId, i.kind, i.x, i.y, i.w, i.h, inkPayloadForWrite(i.payload, i.points),
                i.createdAt, i.updatedAt, i.points, if (i.points == null) null else i.updatedAt,
            ),
        )
    }

    fun deleteBoardItem(id: String) = db.exec("DELETE FROM board_item WHERE id=?", arrayOf(id))

    /**
     * 落一笔画板笔迹（kind=1）。payload 与草稿纸 kind=4 **同一份 JSON 但不写 padId**
     * （归属在 board_id 列上，同 Mac `InkStroke.toBoardItem`）；x/y/w/h = 画布坐标包围盒；
     * 画板不分图层，`layerId` 照 Mac 写默认层。id 由调用方给（Mac 那边按 UUID 解析，要大写串）。
     */
    fun insertBoardStroke(
        boardId: String,
        pen: Pen,
        pts: List<Pt3>,
        id: String,
        ps: BoardPageSet = BoardPageSet.NONE,
    ): String? {
        if (pts.isEmpty()) return null   // 空笔画不落库（同 Mac 的 guard）
        // 分页画板：按第一个点归页、存页内坐标 + payload `page`（同 Mac `toBoardItem(page:)`）
        val ref = ps.refForY(pts[0].y)
        val local = toPageLocal(pts, ref)
        val b = boundsOf(local)
        val now = nowIso()
        upsertBoardItem(
            BoardItem(
                id = id, boardId = boardId, kind = BoardItem.KIND_INK,
                x = b[0], y = b[1], w = b[2], h = b[3],
                payload = InkPayload.of(pen, local, LibInkLayer.DEFAULT_ID).withPage(ref?.id).bytes(),
                createdAt = now, updatedAt = now, points = InkPointsBlob.encode(local),   // 同 JSON：页内坐标
            ),
        )
        return id
    }

    /** 画布坐标 → 页内坐标（[ref] = null 即无限画布：原样） */
    private fun toPageLocal(pts: List<Pt3>, ref: BoardPageSet.Ref?): List<Pt3> =
        if (ref == null) pts else pts.map { Pt3(it.x - ref.ox, it.y - ref.oy, it.p) }

    /**
     * 改一条画板笔迹的点集（局部擦除切段后的存活段，[pts] 是画布坐标）；其余键原样保留，包围盒随新点集重算。
     * 分页画板按新的第一个点重新归页（同 Mac：改过的条目落库时 `boardPageRef(index: boardPageIndex(of:))`）。
     */
    private fun updateBoardStrokePoints(itemId: String, pts: List<Pt3>, ps: BoardPageSet, width: Float? = null) {
        val it = db.query("SELECT * FROM board_item WHERE id=?", arrayOf(itemId)) { boardItem(it) }.firstOrNull()
            ?: return
        val p = InkPayload.parse(it.payload) ?: return
        val ref = if (pts.isEmpty()) null else ps.refForY(pts[0].y)
        val local = toPageLocal(pts, ref)
        val b = boundsOf(local)
        val pw = if (width != null) p.withWidth(width.toDouble()) else p
        upsertBoardItem(
            it.copy(
                x = b[0], y = b[1], w = b[2], h = b[3],
                payload = pw.withPoints(local).withPage(ref?.id).bytes(), updatedAt = nowIso(),
                points = InkPointsBlob.encode(local),
            ),
        )
    }

    /**
     * 框选移动 / 缩放后的画板笔迹写回（点 + 线宽，id 不变；分页画板按新位置的第一个点重新归页）。
     * 不走 [reconcileBoardStrokes]：那条按「点数没变 = 没改」跳过，平移过的笔迹点数恰好不变。整批一个事务。
     */
    fun updateBoardStrokes(list: List<Stroke>, ps: BoardPageSet = BoardPageSet.NONE) {
        transaction {
            for (s in list) if (s.id.isNotEmpty()) updateBoardStrokePoints(s.id, s.pts, ps, s.pen.w)
        }
    }

    /**
     * 画板擦除的对账落库：[reconcileScratchStrokes] 的 board_item 变体（没有图层过滤——画板不分图层）。
     * 「头一段沿用原 id」的理由相同（回推在途时的二次擦除要对得上），整批一个事务。
     * 新切出来的段用大写 UUID（Mac 按 UUID 解析 board_item.id，见 [newBoardId]）。
     * [ps] = 擦除时界面上的那份页（分页画板）：库里的页内坐标按它换成画布坐标再比，写回时再换回去；
     * 所在页已不在的孤儿行不显示，也就不在比对之列（一行都不碰）。
     */
    fun reconcileBoardStrokes(
        boardId: String,
        local: Map<String, List<Stroke>>,
        ps: BoardPageSet = BoardPageSet.NONE,
    ): InkDiff {
        var deleted = 0
        var updated = 0
        var inserted = 0
        transaction {
            for (old in boardStrokes(boardId, ps)) {
                val segs = local[old.id]
                if (segs == null) {
                    deleteBoardItem(old.id)
                    deleted++
                    continue
                }
                if (segs.size == 1 && segs[0].pts.size == old.pts.size) continue
                updateBoardStrokePoints(old.id, segs[0].pts, ps)
                updated++
                for (i in 1 until segs.size) {
                    insertBoardStroke(boardId, segs[i].pen, segs[i].pts, newBoardId(), ps)
                    inserted++
                }
            }
        }
        return InkDiff(deleted, updated, inserted)
    }

    /**
     * 画板笔迹的增量落库（画布在内存里已经算好改了哪几条：擦除 `BoardController.commitErase`、撤销 / 重做 `BoardController.undo`）：
     * [deletes] 整条删；[updates] 按 id 换点集与线宽；[inserts] 按给定 id 插（画布上已经是这个 id）。
     * 不再像 [reconcileBoardStrokes] / [restoreBoardStrokes] 那样把整篇读出来对账——9400 条时一读 ~400ms，
     * 原先擦一下 / 撤销一步都要读两遍（2026-11-28）。
     */
    fun applyBoardStrokeDiff(
        boardId: String,
        deletes: List<String>,
        updates: List<Stroke>,
        inserts: List<Stroke>,
        ps: BoardPageSet = BoardPageSet.NONE,
    ): InkDiff {
        transaction {
            for (id in deletes) deleteBoardItem(id)
            for (st in updates) updateBoardStrokePoints(st.id, st.pts, ps, st.pen.w)
            for (st in inserts) insertBoardStroke(boardId, st.pen, st.pts, st.id, ps)
        }
        return InkDiff(deletes.size, updates.size, inserts.size)
    }

    // ---------- 画板上的图片（board_item kind=2，Mac `BoardImage`；模式1 2026-10-29 起能加 / 挪 / 缩放 / 删） ----------

    /**
     * 新加一张图。payload `{image, caption, source:{kind:"file", name}, page?}`（同 Mac `BoardImage.toItem`）；
     * [x]/[y]/[w]/[h] 是画布坐标。分页画板按图的**上沿**所在页归页、存页内坐标（同笔迹的「第一个点」规则）。
     * id 由调用方给（大写 UUID）。顺带对这张图对账（再引用 = 待删除清零）。
     */
    fun insertBoardImage(
        boardId: String, id: String, sha: String, x: Float, y: Float, w: Float, h: Float, name: String,
        ps: BoardPageSet = BoardPageSet.NONE,
    ) {
        val ref = ps.refForY(y)
        val o = JSONObject().put("image", sha).put("caption", "")
            .put("source", JSONObject().put("kind", "file").put("name", name))
        if (ref != null) o.put("page", ref.id)
        val now = nowIso()
        upsertBoardItem(
            BoardItem(
                id = id, boardId = boardId, kind = BoardItem.KIND_IMAGE,
                x = (x - (ref?.ox ?: 0f)).toDouble(), y = (y - (ref?.oy ?: 0f)).toDouble(), w = w.toDouble(), h = h.toDouble(),
                payload = o.toString().toByteArray(StandardCharsets.UTF_8), createdAt = now, updatedAt = now,
            ),
        )
        reconcileImageOrphans(setOf(sha))
    }

    /** 挪 / 缩放一张图（画布坐标；分页画板按新的上沿重新归页，payload 其余键原样留着） */
    fun updateBoardImageRect(id: String, x: Float, y: Float, w: Float, h: Float, ps: BoardPageSet = BoardPageSet.NONE) {
        val it = db.query("SELECT * FROM board_item WHERE id=?", arrayOf(id)) { boardItem(it) }.firstOrNull() ?: return
        if (it.kind != BoardItem.KIND_IMAGE) return
        val o = runCatching { JSONObject(String(it.payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val ref = ps.refForY(y)
        if (ref != null) o.put("page", ref.id) else o.remove("page")
        upsertBoardItem(
            it.copy(
                x = (x - (ref?.ox ?: 0f)).toDouble(), y = (y - (ref?.oy ?: 0f)).toDouble(), w = w.toDouble(), h = h.toDouble(),
                payload = o.toString().toByteArray(StandardCharsets.UTF_8), updatedAt = nowIso(),
            ),
        )
    }

    /** 删一张图，再对它指向的那张图对账（画板上的图也算引用，没人用了才进待删除） */
    fun deleteBoardImage(id: String) {
        val it = db.query("SELECT * FROM board_item WHERE id=?", arrayOf(id)) { boardItem(it) }.firstOrNull() ?: return
        val sha = runCatching { JSONObject(String(it.payload, StandardCharsets.UTF_8)).optString("image") }.getOrNull()
        deleteBoardItem(id)
        if (!sha.isNullOrEmpty()) reconcileImageOrphans(setOf(sha))
    }

    /** 画板撤销栈要的：这篇画板此刻的图片行（整行） */
    /** 只查 kind=2 的行：笔迹动辄上万行，每次落笔前拍撤销快照时整篇读出来再过滤要 370ms（慢卷） */
    fun boardImageRows(boardId: String): List<BoardItem> {
        if (!hasTable("board_item")) return emptyList()
        return db.query(
            "SELECT * FROM board_item WHERE board_id=? AND kind=? ORDER BY created_at ASC",
            arrayOf(boardId, BoardItem.KIND_IMAGE.toString()),
        ) { boardItem(it) }
    }

    /** 把画板的图片行恢复成 [rows] 那一份（同 [restoreUndoNoteRows]：删多的、补少的、变了的整行写回，再对账图片） */
    fun restoreBoardImageRows(boardId: String, rows: List<BoardItem>): Int {
        val cur = boardImageRows(boardId).associateBy { it.id }
        val want = rows.associateBy { it.id }
        val shas = HashSet<String>()
        fun sha(i: BoardItem) {
            runCatching { JSONObject(String(i.payload, StandardCharsets.UTF_8)).optString("image") }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { shas.add(it) }
        }
        var n = 0
        transaction {
            for ((id, old) in cur) if (id !in want) { deleteBoardItem(id); sha(old); n++ }
            for ((id, w) in want) {
                val c = cur[id]
                if (c != null && c.x == w.x && c.y == w.y && c.w == w.w && c.h == w.h && c.payload.contentEquals(w.payload)) continue
                upsertBoardItem(w)
                sha(w)
                n++
            }
            if (shas.isNotEmpty()) reconcileImageOrphans(shas)
        }
        return n
    }

    /** 画板撤销 / 重做的对齐：同 [restoreStrokes]（删多的、按原 id 插回少的、改写变了的），没有图层过滤 */
    fun restoreBoardStrokes(boardId: String, want: List<Stroke>, ps: BoardPageSet = BoardPageSet.NONE): InkDiff {
        var deleted = 0
        var updated = 0
        var inserted = 0
        val byId = want.filter { it.id.isNotEmpty() }.associateBy { it.id }
        transaction {
            val have = HashSet<String>()
            for (old in boardStrokes(boardId, ps)) {
                have.add(old.id)
                val w = byId[old.id]
                if (w == null) { deleteBoardItem(old.id); deleted++; continue }
                if (w.pts == old.pts && w.pen.w == old.pen.w) continue
                updateBoardStrokePoints(old.id, w.pts, ps, w.pen.w)
                updated++
            }
            for ((id, w) in byId) {
                if (id in have) continue
                insertBoardStroke(boardId, w.pen, w.pts, id, ps)
                inserted++
            }
        }
        return InkDiff(deleted, updated, inserted)
    }

    // ---------- Markdown 笔记的扫描缓存（md_doc，v15），`../docs/MARKDOWN-NOTES-PLAN.md §2` ----------

    fun allMdDocs(): List<LibMdDoc> {
        if (!hasTable("md_doc")) return emptyList()
        return db.query("SELECT * FROM md_doc ORDER BY rel_path ASC") { c ->
            LibMdDoc(
                c.str("id"), c.str("title"), c.str("rel_path"),
                c.str("created_at"), c.str("updated_at"), c.str("last_opened_at"),
            )
        }
    }

    /** 补一行（id 大写 UUID，同 Mac `UUID().uuidString`）；同路径已有就不动（`rel_path` 有唯一索引） */
    fun addMdDoc(title: String, relPath: String) {
        val now = nowIso()
        db.exec(
            """
            INSERT OR IGNORE INTO md_doc(id,title,rel_path,group_name,sort_order,created_at,updated_at,last_opened_at)
            VALUES(?,?,?,'',0,?,?,?)
            """.trimIndent(),
            arrayOf<Any?>(UUID.randomUUID().toString().uppercase(), title, relPath, now, now, now),
        )
    }

    fun deleteMdDoc(id: String) = db.exec("DELETE FROM md_doc WHERE id=?", arrayOf(id))

    /** 正文存盘后打时间戳（离线镜像按它取新，同 Mac `touchMarkdownDoc`） */
    fun touchMdDoc(relPath: String) =
        db.exec("UPDATE md_doc SET updated_at=? WHERE rel_path=?", arrayOf(nowIso(), relPath))

    fun mdDocOpened(relPath: String) =
        db.exec("UPDATE md_doc SET last_opened_at=? WHERE rel_path=?", arrayOf(nowIso(), relPath))

    /**
     * 与目录对账（Mac `refreshNotes` 里那段）：文件多了补行、没了删行；`last_opened_at` 保留。
     * [live] = 扫出来的全部 (源内相对路径 → 标题)。
     */
    fun reconcileMdDocs(live: Map<String, String>) {
        if (!hasTable("md_doc")) return
        val rows = allMdDocs()
        val have = rows.map { it.relPath }.toSet()
        transaction {
            for ((rel, title) in live) if (rel !in have) addMdDoc(title, rel)
            for (r in rows) if (r.relPath !in live) deleteMdDoc(r.id)
        }
    }

    // ---------- 图片本体（image，v13）与图片笔记（note kind=6），`../docs/IMAGE-NOTE-PLAN.md` ----------

    fun images(): List<LibImage> {
        if (!hasTable("image")) return emptyList()
        return db.query("SELECT * FROM image ORDER BY created_at ASC") { libImage(it) }
    }

    fun image(sha256: String): LibImage? {
        if (!hasTable("image")) return null
        return db.query("SELECT * FROM image WHERE sha256=?", arrayOf(sha256)) { libImage(it) }.firstOrNull()
    }

    /** 登记一张图（已在就不动——同图只有一行，`orphaned_at` 由对账管；同 Mac `insertImageIfAbsent`） */
    fun insertImageIfAbsent(im: LibImage) {
        db.exec(
            "INSERT OR IGNORE INTO image(sha256,ext,width,height,bytes,created_at,orphaned_at) VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any?>(im.sha256, im.ext, im.width, im.height, im.bytes, im.createdAt, im.orphanedAt),
        )
    }

    /** 只删行，**文件由调用方删**（`ImageAssets.remove`）——同 Mac：DAO 不碰文件系统 */
    fun deleteImage(sha256: String) = db.exec("DELETE FROM image WHERE sha256=?", arrayOf(sha256))

    /**
     * 每张图当前被引用几次（**数出来的**：note kind=6 + board_item kind=2 的 payload `image` 键，同 Mac `imageRefCounts`）。
     * 🔴 画板上的图必须一起数，否则会被当成没人用、30 天后删掉。本端不用 SQL 的 `json_extract`
     * （API 26 不保证有 JSON1），在这里逐行解 payload——图片条目几十条顶天。
     */
    fun imageRefCounts(): Map<String, Int> {
        val out = HashMap<String, Int>()
        fun count(b: ByteArray) {
            val sha = runCatching { JSONObject(String(b, StandardCharsets.UTF_8)).optString("image") }.getOrNull()
            if (!sha.isNullOrEmpty()) out[sha] = (out[sha] ?: 0) + 1
        }
        db.query("SELECT payload FROM note WHERE kind=?", arrayOf(NoteKind.IMAGE)) { it.blob("payload") }.forEach(::count)
        if (hasTable("board_item")) {
            db.query("SELECT payload FROM board_item WHERE kind=?", arrayOf(BoardItem.KIND_IMAGE)) { it.blob("payload") }
                .forEach(::count)
        }
        return out
    }

    /**
     * 对账 `orphaned_at`（方案 §3 规则 1，同 Mac `reconcileImageOrphans`）：有引用 → 清空；无引用且此前为空 → 记下现在。
     * **已经非空的不重置**——否则「删了又恢复又删」把 30 天越拖越长。[only] 非 null 时只看那几张。返回状态变了的 sha。
     */
    fun reconcileImageOrphans(only: Set<String>? = null): List<String> {
        if (!hasTable("image")) return emptyList()
        val refs = imageRefCounts()
        val now = nowIso()
        val changed = ArrayList<String>()
        for (im in images()) {
            if (only != null && im.sha256 !in only) continue
            val referenced = (refs[im.sha256] ?: 0) > 0
            if (referenced && im.orphanedAt != null) {
                db.exec("UPDATE image SET orphaned_at=NULL WHERE sha256=?", arrayOf(im.sha256))
                changed.add(im.sha256)
            } else if (!referenced && im.orphanedAt == null) {
                db.exec("UPDATE image SET orphaned_at=? WHERE sha256=?", arrayOf(now, im.sha256))
                changed.add(im.sha256)
            }
        }
        return changed
    }

    /** 待删除且已到期的图（`orphaned_at < before`，ISO 串按字典序比，三位毫秒定长所以成立）。调用方删文件 + [deleteImage] */
    fun purgeableImages(before: String): List<LibImage> {
        if (!hasTable("image")) return emptyList()
        return db.query("SELECT * FROM image WHERE orphaned_at IS NOT NULL AND orphaned_at < ?", arrayOf(before)) { libImage(it) }
    }

    private fun libImage(c: android.database.Cursor) = LibImage(
        sha256 = c.str("sha256"), ext = c.str("ext"), width = c.int("width"), height = c.int("height"),
        bytes = c.long("bytes"), createdAt = c.str("created_at"), orphanedAt = c.strOrNull("orphaned_at"),
    )

    /** 一篇文档的全部图片笔记（坏 payload 单条跳过，同 [textNotes]） */
    fun imageNotes(documentId: String): List<LibImageNote> {
        val out = ArrayList<LibImageNote>()
        for (n in notes(documentId)) {
            if (n.kind != NoteKind.IMAGE) continue
            ImageNotePayload.parse(n.payload)?.let { p ->
                val sp = p.source
                out.add(
                    LibImageNote(
                        id = n.id, page = n.page,
                        anchor = floatArrayOf(n.anchorX.toFloat(), n.anchorY.toFloat(), n.anchorW.toFloat(), n.anchorH.toFloat()),
                        image = p.image, caption = p.caption, display = p.display,
                        sourceKind = sp?.optString("kind").orEmpty(), sourcePage = sp?.optInt("page", n.page) ?: n.page,
                        sourceRect = sp?.optJSONArray("rect")?.let { a ->
                            if (a.length() < 4) null else FloatArray(4) { a.optDouble(it, 0.0).toFloat() }
                        },
                        sourcePages = sp?.optInt("pages", 1) ?: 1, sourceName = sp?.optString("name").orEmpty(),
                        card = p.card,
                    ),
                )
            }
        }
        return out
    }

    /** 新建一条图片笔记（id 由调用方给，**大写 UUID**：Mac 按 UUID 解析后以 `uuidString` 写回） */
    fun insertImageNote(
        documentId: String, id: String, page: Int, anchor: FloatArray, image: String, caption: String,
        display: Int, source: JSONObject,
    ) {
        val now = nowIso()
        val o = JSONObject().put("image", image).put("caption", caption)
            .put("display", TextNotePayload.displayKey(display)).put("source", source)
        upsertNote(
            LibNote(
                id = id, documentId = documentId, kind = NoteKind.IMAGE, page = page,
                anchorX = anchor[0].toDouble(), anchorY = anchor[1].toDouble(),
                anchorW = anchor[2].toDouble(), anchorH = anchor[3].toDouble(),
                payload = o.toString().toByteArray(StandardCharsets.UTF_8), createdAt = now, updatedAt = now,
            ),
        )
        reconcileImageOrphans(setOf(image))   // 撤销删除 / 再引用同一张图时把「待删除」清掉
    }

    /** 改说明 / 展开方式（其余键原样留着） */
    fun updateImageNote(id: String, caption: String, display: Int) {
        val old = noteById(id)?.takeIf { it.kind == NoteKind.IMAGE } ?: return
        val o = runCatching { JSONObject(String(old.payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        o.put("caption", caption).put("display", TextNotePayload.displayKey(display))
        upsertNote(old.copy(payload = o.toString().toByteArray(StandardCharsets.UTF_8), updatedAt = nowIso()))
    }

    /** 删一条图片笔记，并对它指向的那张图单独对账（没人引用了就进待删除，同 Mac `deleteImageNote`） */
    fun deleteImageNote(id: String) {
        val old = noteById(id) ?: return
        val sha = ImageNotePayload.parse(old.payload)?.image
        deleteNote(id)
        if (!sha.isNullOrEmpty()) reconcileImageOrphans(setOf(sha))
    }

    /** `image` 表里这张图的扩展名（表不存在 / 没登记 → null，调用方按常见扩展名去试） */
    fun imageExt(sha256: String): String? {
        if (!hasTable("image")) return null
        return db.query("SELECT ext FROM image WHERE sha256=?", arrayOf(sha256)) { it.str("ext") }
            .firstOrNull()?.takeIf { it.isNotEmpty() }
    }

    // ---------- ink_layer ----------

    /**
     * 🔴 **默认图层在库里的行 id = 所属文档 id**（v29，2026-11-24，同 Mac `LibraryStore.inkLayerRowID`）。
     * `ink_layer.id` 是全库主键，而默认图层在每篇里都叫 [LibInkLayer.DEFAULT_ID]：老规则下只有一篇占着那一行，
     * 别篇「补建默认层」其实是改掉那篇的名字 / 颜色 / 可见性，自己仍然没有图层行，每次打开都再补一次（还每次多推一处）。
     * 模型与笔迹照旧用 `00…01`，换算只在这一层：读 = 行 id 等于文档 id → `00…01`，写反过来。
     */
    fun inkLayerRowId(layerId: String, documentId: String): String =
        if (layerId.equals(LibInkLayer.DEFAULT_ID, ignoreCase = true)) documentId else layerId

    fun inkLayers(documentId: String): List<LibInkLayer> = db.query(
        "SELECT * FROM ink_layer WHERE document_id=? ORDER BY sort_order ASC",
        arrayOf(documentId),
    ) { inkLayer(it) }

    /**
     * 把 v29 之前的老默认图层行（id 是固定的 `00…01`）改成所属文档的 id（同 Mac `normalizeDefaultInkLayers`）。
     * 打开工作区时在库队列上调；改动照常同步出去。主键所限这样的行至多一条。返回改了几行。
     */
    fun normalizeDefaultInkLayers(): Int {
        val doc = db.query(
            "SELECT document_id FROM ink_layer WHERE id=? COLLATE NOCASE",
            arrayOf(LibInkLayer.DEFAULT_ID),
        ) { it.str("document_id") }.firstOrNull() ?: return 0
        transaction {
            val taken = db.query("SELECT 1 FROM ink_layer WHERE id=? COLLATE NOCASE", arrayOf(doc)) { 1 }.isNotEmpty()
            if (taken) db.exec("DELETE FROM ink_layer WHERE id=? COLLATE NOCASE", arrayOf(LibInkLayer.DEFAULT_ID))
            else db.exec("UPDATE ink_layer SET id=? WHERE id=? COLLATE NOCASE", arrayOf(doc, LibInkLayer.DEFAULT_ID))
        }
        Log.i(TAG, "老的默认图层行改成按文档区分（$doc）")
        return 1
    }

    /** 图层表 → 中立模型（供面板与线格式共用同一形状）。转换本身见 [toUiLayers] */
    fun layersForUi(documentId: String): List<Layer> = inkLayers(documentId).toUiLayers()

    fun upsertInkLayer(l: LibInkLayer) {
        db.exec(
            """
            INSERT INTO ink_layer(id,document_id,name,color_key,sort_order,visible,created_at)
            VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET name=excluded.name, color_key=excluded.color_key,
              sort_order=excluded.sort_order, visible=excluded.visible
            """.trimIndent(),
            arrayOf(
                inkLayerRowId(l.id, l.documentId), l.documentId, l.name, l.colorKey, l.sortOrder,
                if (l.visible) 1 else 0, l.createdAt,
            ),
        )
    }

    /**
     * 新建图层（同 Mac `InkLayer.next`）：序号紧接现有最大 sortOrder，颜色轮换取色板。
     * 名字用 `Layer N` 的英文形态——Mac 那边走 `L("Layer %d")` 本地化，两端文案不必一致，
     * 但**不能各自改名字规则**，否则同一个图层在两端显示成两个名字。
     */
    fun addInkLayer(documentId: String): LibInkLayer {
        val existing = inkLayers(documentId)
        val l = LibInkLayer(
            id = UUID.randomUUID().toString().uppercase(),
            documentId = documentId,
            name = "Layer ${existing.size + 1}",
            colorKey = Palette.rotatingKey(existing.size),
            sortOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1,
            visible = true,
            createdAt = nowIso(),
        )
        upsertInkLayer(l)
        return l
    }

    /**
     * 确保默认图层存在：Mac 那边「文档首次在新版本打开时会自动补建一条同 id 的图层 1」
     * （`InkLayer.defaultID` 的注释）。平板先打开一个 v6 时代的老文档时同样要补，
     * 否则笔迹的 layerId 指向一个不存在的图层，图层面板里它就消失了。
     */
    fun ensureDefaultLayer(documentId: String) {
        val has = db.query(
            "SELECT id FROM ink_layer WHERE id=? COLLATE NOCASE AND document_id=?",
            arrayOf(inkLayerRowId(LibInkLayer.DEFAULT_ID, documentId), documentId),
        ) { it.str("id") }.isNotEmpty()
        if (has) return
        if (inkLayers(documentId).isNotEmpty()) return   // 已有别的图层：不插队占位
        Log.i(TAG, "$documentId 缺默认图层，补建一条")
        upsertInkLayer(
            LibInkLayer(
                id = LibInkLayer.DEFAULT_ID, documentId = documentId, name = "Layer 1",
                colorKey = Palette.rotatingKey(0), sortOrder = 0, visible = true, createdAt = nowIso(),
            ),
        )
    }

    // ---------- 行 → 模型 ----------

    private fun doc(c: android.database.Cursor) = LibDocument(
        id = c.str("id"), title = c.str("title"), pageCount = c.int("page_count"),
        addedAt = c.str("added_at"), lastOpenedAt = c.str("last_opened_at"),
        sortOrder = c.int("sort_order"), readPage = c.int("read_page"),
        readFrac = c.dbl("read_frac"), readZoom = c.dbl("read_zoom", 1.0),
        readHFrac = c.dbl("read_hfrac"), canvasMode = c.bool("canvas_mode"),
        group = c.getColumnIndex("group_name").let { i -> if (i < 0 || c.isNull(i)) "" else c.getString(i) },
    )

    private fun variant(c: android.database.Cursor) = LibVariant(
        id = c.str("id"), documentId = c.str("document_id"), contentHash = c.str("content_hash"),
        pageCount = c.int("page_count"), addedAt = c.str("added_at"),
    )

    private fun location(c: android.database.Cursor) = LibLocation(
        id = c.str("id"), variantId = c.str("variant_id"), path = c.str("path"),
        isValid = c.bool("is_valid", true), lastValidatedAt = c.strOrNull("last_validated_at"),
        inWorkspace = c.bool("in_workspace"), isRelative = c.bool("is_relative"),
    )

    private fun note(c: android.database.Cursor) = LibNote(
        id = c.str("id"), documentId = c.str("document_id"), kind = c.int("kind"), page = c.int("page"),
        anchorX = c.dbl("anchor_x"), anchorY = c.dbl("anchor_y"),
        anchorW = c.dbl("anchor_w"), anchorH = c.dbl("anchor_h"),
        payload = c.blob("payload"), createdAt = c.str("created_at"), updatedAt = c.str("updated_at"),
        points = c.blobOrNull("points"), pointsValid = pointsValid(c),
    )

    /** 二进制是否最新：`points_at` 与 `updated_at` 的**原始字符串**相等（两端时间戳写法不必一致，同 Mac） */
    private fun pointsValid(c: android.database.Cursor): Boolean {
        val at = c.strOrNull("points_at") ?: return false
        return at == c.strOrNull("updated_at")
    }

    private fun inkLayer(c: android.database.Cursor) = LibInkLayer(
        // 默认图层的行 id = 文档 id（v29，见 [inkLayerRowId]）→ 模型里还原成 00…01
        id = c.str("id").let { if (it.equals(c.str("document_id"), ignoreCase = true)) LibInkLayer.DEFAULT_ID else it },
        documentId = c.str("document_id"), name = c.str("name"),
        colorKey = c.str("color_key"), sortOrder = c.int("sort_order"),
        visible = c.bool("visible", true), createdAt = c.str("created_at"),
    )

    private fun board(c: android.database.Cursor) = BoardNote(
        id = c.str("id"),
        title = c.str("title"),
        bg = c.str("bg").ifEmpty { ScratchPad.DEFAULT_BG },
        pattern = ScratchPad.patternOrDefault(c.str("pattern")),
        groupName = c.str("group_name"),
        createdAt = c.str("created_at"),
        updatedAt = c.str("updated_at"),
        viewportX = c.dbl("viewport_x"),
        viewportY = c.dbl("viewport_y"),
        viewportZoom = c.dbl("viewport_zoom"),
        lastOpenedAt = c.strOrNull("last_opened_at"),
    )

    private fun boardPage(c: android.database.Cursor) = BoardPage(
        id = c.str("id"),
        boardId = c.str("board_id"),
        sortKey = c.dbl("sort_key"),
        width = c.dbl("width", 595.0),
        height = c.dbl("height", 842.0),
        template = c.str("template").ifEmpty { "blank" },
        createdAt = c.str("created_at"),
        updatedAt = c.str("updated_at"),
    )

    private fun boardItem(c: android.database.Cursor) = BoardItem(
        id = c.str("id"),
        boardId = c.str("board_id"),
        kind = c.int("kind"),
        x = c.dbl("x"),
        y = c.dbl("y"),
        w = c.dbl("w"),
        h = c.dbl("h"),
        payload = c.blob("payload"),
        createdAt = c.str("created_at"),
        updatedAt = c.str("updated_at"),
        points = c.blobOrNull("points"),
        pointsValid = pointsValid(c),
    )

    private fun scratchPad(c: android.database.Cursor) = ScratchPad(
        id = c.str("id"), documentId = c.str("document_id"), title = c.str("title"),
        anchorPage = c.int("anchor_page"), anchorX = c.dbl("anchor_x"), anchorY = c.dbl("anchor_y"),
        bg = c.str("bg").ifEmpty { ScratchPad.DEFAULT_BG },
        // v8 的库没有 pattern 列：cursor 按名取列取不到 → 空串 → 兜底 dots（同 Mac `?? "dots"`）；
        // 未知取值（未来的 Mac 加了新底纹）同样回落 dots，同 Mac `?? .dots`。
        pattern = ScratchPad.patternOrDefault(c.str("pattern")),
        // v9 的库没有 show_page 列：取不到 → false（与 Mac 的迁移口径一致：老纸一律不垫页）
        showPage = c.bool("show_page", false),
        createdAt = c.str("created_at"), updatedAt = c.str("updated_at"),
    )
}
