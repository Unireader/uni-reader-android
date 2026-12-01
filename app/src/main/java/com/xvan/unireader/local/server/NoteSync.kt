package com.xvan.unireader.local.server

import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * 笔记文件同步（`Notes/` 下的 Markdown 正文与附件，按文件整份同步；契约 `../docs/PROTOCOL.md §9.5`，
 * 方案 `../docs/SERVER-MODE-PLAN.md §4.4 / §13.11`）。逐条照 Mac `Sources/Sync/SyncNotes.swift` +
 * `Sources/ServerSync/ServerNoteSync.swift` 的**内建 `Notes/` 那一半**（判定表在 [decide]，本端 `NoteSyncTest`）。
 *
 * 🔴 正文一个字不改（红线 9）：冲突时两份都留——服务器那份换到原路径，本机那份另存成
 * `<原名> (冲突 <设备名> <日期>).<扩展名>` 再上传；别的设备删了、本机没动的挪进 `Notes/.trash/<时间>/`，不抹掉。
 * 服务器上压根没记录（不是墓碑）绝不当成被删。
 *
 * **引用目录镜像**（`../docs/MARKDOWN-NOTES-PLAN.md §11 / §26`，Mac `ServerNoteSync.syncMirror`）：完整一轮里，对 `meta.note_sources`
 * 的每个引用目录——本机有这个目录（某条路径在平板上是个目录）→ 发布（[publishMirror]，本机为准整个传上去）；
 * 本机没有（平板上几乎总是这样）→ 订阅（[subscribeMirror]，拉到工作区的 `NotesMirror/<源 id>/`，只读，不往服务器推）。
 * 阻塞 IO，在网络线程调。基线在 `UniReader/note-sync.json`，格式同 Mac；引用源列表开完整一轮时只读短连接读一眼库（[readReferenceSources]）。
 */
object NoteSync {
    const val TAG = "UniReader/NoteSync"
    const val FOLDER = "Notes"
    const val PREFIX = "Notes/"
    const val MAX_FILE_BYTES = 100L * 1024 * 1024
    /** 引用目录的服务器镜像（同 Mac `SyncNotes.mirrorFolderName`）：服务器上与订阅方本机都放 `NotesMirror/<源 id>/…`。 */
    const val MIRROR_FOLDER = "NotesMirror"
    const val MIRROR_PREFIX = "NotesMirror/"

    fun mirrorPrefix(sourceId: String): String = "$MIRROR_PREFIX$sourceId/"

    /**
     * 同步时要碰的网络操作（[ServerClient] 实现；JVM 单测换成内存里的假服务器）。
     * 出错照 [ServerClient] 的规矩抛：[ServerClient.Failure] / [ServerClient.Cancelled] / `IOException`。
     */
    interface Remote {
        fun listNotes(ws: String): List<Entry>
        /** 下载到 [dst]（先写旁边的 `.part` 再改名），返回下载到的修订号。 */
        fun downloadNote(ws: String, path: String, dst: File): Long
        fun putNote(ws: String, path: String, base: Long, file: File): ServerClient.NoteWrite
        fun deleteNote(ws: String, path: String, base: Long): ServerClient.NoteWrite
        fun checkCancelled()
    }

    /** `meta.note_sources` 里的一个引用目录（[paths] 是各台设备上的绝对路径，平板上一般一条都不在）。 */
    data class RefSource(val id: String, val name: String, val paths: List<String>)

    /** 服务器上一个文件的现状（`GET notes` 的一项）；[deleted] = 墓碑。 */
    data class Entry(val path: String, val rev: Long, val sha256: String, val size: Long, val deleted: Boolean)

    /** 基线：上次同步时这个文件的样子。`size` + `mtime` 没变就认为内容没变，不重算哈希。 */
    data class Base(val rev: Long, val sha: String, val size: Long, val mtime: Double)

    class Report {
        var pushed = 0
        var pulled = 0
        var removedLocal = 0
        var removedRemote = 0
        var skipped = 0
        val conflicts = ArrayList<String>()
        /** 冲突的（原笔记路径, 另存的副本路径），给冲突报告用（[SyncConflicts.fromNoteCopy]）。 */
        val conflictPairs = ArrayList<Pair<String, String>>()
        val failed = ArrayList<String>()
        /** 引用目录镜像：上传 / 下载 / 清掉（服务器上的或本机多出来的），不计进上面几项（同 Mac）。 */
        var mirrorPushed = 0
        var mirrorPulled = 0
        var mirrorRemoved = 0
        val touched: Boolean get() = pushed + pulled + removedLocal + removedRemote + mirrorPushed + mirrorPulled + mirrorRemoved > 0 ||
            conflicts.isNotEmpty()
        /** 本机的文件变了（下载 / 冲突副本 / 挪进回收站 / 镜像换了）：界面要重扫笔记。 */
        val localChanged: Boolean get() = pulled + removedLocal + mirrorPulled + mirrorRemoved > 0 || conflicts.isNotEmpty()
        val summary: String get() = "上传 $pushed 下载 $pulled 本机清走 $removedLocal 服务器删 $removedRemote 留待下轮 $skipped " +
            "冲突 ${conflicts.size} 失败 ${failed.size} · 镜像 上传 $mirrorPushed 下载 $mirrorPulled 清理 $mirrorRemoved"
    }

    // ---------- 路径（同 Mac `SyncNotes`） ----------

    /** 线上的路径一律 NFC。 */
    fun normalize(p: String): String = Normalizer.normalize(p, Normalizer.Form.NFC)

    /**
     * 能同步的路径：`Notes/…` 或 `NotesMirror/<源 id>/…` 下的普通文件，任何一级名字都不以 `.` 开头、不叫 `trash`（不分大小写），
     * 不以 `.part` 结尾（同 Mac `SyncNotes.isSyncablePath`）。
     */
    fun isSyncablePath(p: String): Boolean {
        val mirror = p.startsWith(MIRROR_PREFIX)
        if (!(mirror || p.startsWith(PREFIX)) || p.endsWith(".part") || p.contains('\u0000')) return false
        val comps = p.split("/")
        return comps.size >= (if (mirror) 3 else 2) && comps.all { it.isNotEmpty() && !it.startsWith(".") && it.lowercase() != "trash" }
    }

    /** 源 id 会拼进服务器上的路径：只许普通字符（同 Mac `isSafeSourceID`）。 */
    fun isSafeSourceId(id: String): Boolean = id.isNotEmpty() && !id.startsWith(".") && !id.contains('/') && !id.contains('\u0000')

    class Item(val rel: String, val file: File, val size: Long, val mtime: Double)

    /** `<工作区>/Notes` 下全部能同步的文件（不读内容）。隐藏目录与 `trash` 整个不进；符号链接不跟。 */
    fun scan(folder: File): List<Item> = scanDir(File(folder, FOLDER), PREFIX)

    /** [root] 下全部能同步的文件，相对路径前面拼上 [prefix]（`Notes/` 或 `NotesMirror/<id>/`）。 */
    fun scanDir(root: File, prefix: String): List<Item> {
        val out = ArrayList<Item>()
        fun walk(dir: File, rel: String) {
            for (f in dir.listFiles().orEmpty()) {
                val name = f.name
                if (name.startsWith(".") || name.lowercase() == "trash") continue
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) continue
                val r = rel + normalize(name)
                if (f.isDirectory) walk(f, "$r/")
                else if (f.isFile && isSyncablePath(r)) out += Item(r, f, f.length(), f.lastModified() / 1000.0)
            }
        }
        if (root.isDirectory) walk(root, prefix)
        return out.sortedBy { it.rel }
    }

    fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** `Notes/数学/极限.md` → `Notes/数学/极限 (冲突 平板 2026-11-03 12-50).md`（扩展名保留；重名往后加 ` 2`、` 3`）。 */
    fun conflictPath(rel: String, device: String, date: Date, taken: (String) -> Boolean): String {
        val slash = rel.lastIndexOf('/')
        val dir = if (slash >= 0) rel.substring(0, slash) else ""
        val file = rel.substring(slash + 1)
        val dot = file.lastIndexOf('.')
        val stem = if (dot > 0) file.substring(0, dot) else file
        val ext = if (dot > 0) file.substring(dot + 1) else ""
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(date)
        val dev = safeDevice(device)
        var n = 1
        while (true) {
            val tag = "冲突 $dev $stamp" + if (n > 1) " $n" else ""
            val name = "$stem ($tag)" + if (ext.isEmpty()) "" else ".$ext"
            val cand = if (dir.isEmpty()) name else "$dir/$name"
            if (!taken(cand)) return cand
            n++
        }
    }

    fun safeDevice(s: String): String {
        val t = s.map { if (it in "/\\:?*\"<>|()" || it.isISOControl()) '-' else it }.joinToString("").trim()
        return t.ifEmpty { "设备" }
    }

    // ---------- 判定表（同 Mac `ServerNoteSync.syncOne`） ----------

    sealed class Action {
        object None : Action()
        /** 两边已经一致：只记基线。 */
        object Record : Action()
        object Conflict : Action()
        object Pull : Action()
        data class Push(val base: Long) : Action()
        data class DeleteRemote(val base: Long) : Action()
        /** 别的设备删了、本机没动：挪进 `.trash`。 */
        object TrashLocal : Action()
        /** 两边都没有了：清掉基线。 */
        object Forget : Action()
    }

    /**
     * [localSha] = 本机现在的内容哈希（没有这个文件 = null）；[base] = 基线；[server] = 服务器上的记录（没有记录 = null，墓碑也算有记录）；
     * [full] = 完整一轮（问过服务器）。开着工作区时 [full] 为假：只推，不知道别处的改动，对不上的留给下一次完整一轮。
     */
    fun decide(localSha: String?, base: Base?, server: Entry?, full: Boolean): Action {
        if (!full) {
            return when {
                localSha != null -> if (base != null && base.sha == localSha) Action.None else Action.Push(base?.rev ?: 0)
                base != null -> Action.DeleteRemote(base.rev)
                else -> Action.None
            }
        }
        val alive = server?.takeIf { !it.deleted }
        if (alive != null) {
            if (localSha != null) {
                if (localSha == alive.sha256) return Action.Record
                if (base == null) return Action.Conflict            // 两边各自新建了同名文件
                return when {
                    localSha == base.sha -> Action.Pull              // 本机没动
                    alive.rev == base.rev -> Action.Push(base.rev)   // 只有本机改了
                    else -> Action.Conflict                          // 两边都改了
                }
            }
            // 本机删了、别处没再改 → 删服务器的；否则下载（新文件，或别处又改过——改动优先于删除）
            return if (base != null && alive.rev == base.rev) Action.DeleteRemote(base.rev) else Action.Pull
        }
        if (localSha != null) {
            // 墓碑 + 本机没动 → 跟着删；其余一律上传（本机新建，或本机改过而别处删了）
            return if (base != null && base.sha == localSha && server?.deleted == true) Action.TrashLocal else Action.Push(0)
        }
        return Action.Forget
    }

    // ---------- 基线文件 ----------

    fun baseFile(folder: File) = File(folder, "UniReader/note-sync.json")

    fun loadBase(folder: File): MutableMap<String, Base> {
        val out = HashMap<String, Base>()
        val text = runCatching { baseFile(folder).readText() }.getOrNull() ?: return out
        runCatching {
            val o = JSONObject(text)
            for (k in o.keys()) {
                val b = o.getJSONObject(k)
                out[k] = Base(b.getLong("rev"), b.getString("sha"), b.getLong("size"), b.getDouble("mtime"))
            }
        }
        return out
    }

    fun saveBase(base: Map<String, Base>, folder: File) {
        val o = JSONObject()
        for ((k, b) in base) o.put(k, JSONObject().put("rev", b.rev).put("sha", b.sha).put("size", b.size).put("mtime", b.mtime))
        val f = baseFile(folder)
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.part")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.w(TAG, "基线没写成", it) }
    }

    // ---------- 一轮 ----------

    private val gates = HashMap<String, Any>()
    private fun gate(folder: File): Any = synchronized(gates) { gates.getOrPut(folder.absoluteFile.normalize().path) { Any() } }

    /**
     * 同步这个工作区的 `Notes/`。[full] = 完整一轮（先问服务器现状，推 + 拉 + 冲突副本）；否则只推。
     * [skip] = 这一轮完全不碰的文件（编辑器里还有没存的输入的那篇）。同一个工作区同一时刻只跑一个。
     * 网络 / 认证 / 服务器错误往外抛（整轮放弃，已做完的基线照记）；单个文件的问题记进 [Report.failed]。
     * 服务器程序太旧没有这些接口（[ServerClient.Failure.isUnsupportedRoute]）→ 当没有笔记同步，返回空报告。
     */
    fun sync(
        folder: File, client: Remote, wid: String, device: String, full: Boolean, skip: Set<String> = emptySet(),
        /** 引用目录（null = 从库里读 `meta.note_sources`）；只在完整一轮里用。 */
        sources: List<RefSource>? = null,
    ): Report =
        synchronized(gate(folder)) {
            val rep = Report()
            val base = loadBase(folder)
            try {
                val server: Map<String, Entry>? = if (full) {
                    val m = HashMap<String, Entry>()
                    for (e in client.listNotes(wid)) { val old = m[e.path]; if (old == null || e.rev >= old.rev) m[e.path] = e }
                    m
                } else null
                val locals = HashMap<String, Item>()
                val oversize = HashSet<String>()
                for (it in scan(folder)) if (it.size > MAX_FILE_BYTES) oversize += it.rel else locals[it.rel] = it
                val paths = HashSet(locals.keys)
                paths += base.keys.filter { it.startsWith(PREFIX) }
                server?.let { s -> paths += s.keys.filter { it.startsWith(PREFIX) } }
                paths -= oversize      // 太大的不同步，也不能因为「没扫到」当成被删了
                paths -= skip
                for (path in paths.sorted()) {
                    client.checkCancelled()
                    try {
                        one(folder, client, wid, device, path, locals[path], base, server, full, rep)
                    } catch (e: Throwable) {
                        absorb(e, path, rep)
                    }
                }
                if (server != null) {
                    for (src in sources ?: readReferenceSources(folder)) {
                        if (isSafeSourceId(src.id)) syncMirror(folder, client, wid, src, base, server, rep)
                    }
                }
            } catch (e: ServerClient.Failure) {
                if (!e.isUnsupportedRoute) throw e
            } finally {
                saveBase(base, folder)      // 取消 / 出错也把已经做完的记下来
            }
            rep
        }

    private fun fileOf(folder: File, rel: String) = File(folder, rel)

    private fun one(
        folder: File, client: Remote, wid: String, device: String, path: String, item: Item?,
        base: MutableMap<String, Base>, server: Map<String, Entry>?, full: Boolean, rep: Report,
    ) {
        val b = base[path]
        val lsha = item?.let { if (b != null && b.size == it.size && b.mtime == it.mtime) b.sha else sha256Hex(it.file) }
        val s = server?.get(path)
        when (val act = decide(lsha, b, s, full)) {
            Action.None -> Unit
            Action.Record -> base[path] = Base(s!!.rev, lsha!!, item!!.size, item.mtime)
            Action.Forget -> base.remove(path)
            Action.Pull -> pull(folder, client, wid, path, base, rep)
            is Action.Push -> push(client, wid, path, act.base, item!!, lsha!!, base, rep)
            is Action.DeleteRemote -> when (client.deleteNote(wid, path, act.base)) {
                is ServerClient.NoteWrite.Ok -> { base.remove(path); rep.removedRemote++ }
                is ServerClient.NoteWrite.Stale -> rep.skipped++
            }
            Action.TrashLocal -> {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val dst = File(folder, "$FOLDER/.trash/$stamp/${path.removePrefix(PREFIX)}")
                dst.parentFile?.mkdirs()
                dst.delete()
                if (!item!!.file.renameTo(dst)) throw java.io.FileNotFoundException("挪不进 .trash：$path")
                base.remove(path)
                rep.removedLocal++
            }
            Action.Conflict -> conflict(folder, client, wid, device, path, item!!, base, server.orEmpty(), rep)
        }
    }

    /** 从服务器取下来换到本机（先写旁边的 `.part` 再改名）。基线记成下载到的修订号 + 实际内容的哈希。 */
    private fun pull(folder: File, client: Remote, wid: String, path: String, base: MutableMap<String, Base>, rep: Report) {
        val dst = fileOf(folder, path)
        val rev = client.downloadNote(wid, path, dst)
        base[path] = Base(rev, sha256Hex(dst), dst.length(), dst.lastModified() / 1000.0)
        rep.pulled++
    }

    private fun push(
        client: Remote, wid: String, path: String, baseRev: Long, item: Item, sha: String,
        base: MutableMap<String, Base>, rep: Report,
    ) {
        when (val r = client.putNote(wid, path, baseRev, item.file)) {
            is ServerClient.NoteWrite.Ok -> { base[path] = Base(r.rev, sha, item.size, item.mtime); rep.pushed++ }
            is ServerClient.NoteWrite.Stale -> rep.skipped++     // 服务器上又变过：留给下一次完整一轮
        }
    }

    /**
     * 两边都改过：服务器那份换到原路径，本机那份另存成冲突副本并上传。两份字节都在。
     * 顺序：先把本机那份复制成副本（复制不成就什么都没动）→ 下载服务器版本换掉原路径 → 上传副本。
     */
    private fun conflict(
        folder: File, client: Remote, wid: String, device: String, path: String, item: Item,
        base: MutableMap<String, Base>, server: Map<String, Entry>, rep: Report,
    ) {
        val copyPath = conflictPath(path, device, Date()) { cand ->
            server.containsKey(cand) || base.containsKey(cand) || fileOf(folder, cand).exists()
        }
        val copy = fileOf(folder, copyPath)
        copy.parentFile?.mkdirs()
        item.file.copyTo(copy, overwrite = false)
        try {
            pull(folder, client, wid, path, base, rep)
        } catch (e: Throwable) {
            copy.delete()       // 服务器那份没取到：原文件没动，副本也不留
            throw e
        }
        rep.conflicts += copyPath
        rep.conflictPairs += path to copyPath
        val ci = Item(copyPath, copy, copy.length(), copy.lastModified() / 1000.0)
        push(client, wid, copyPath, 0, ci, sha256Hex(copy), base, rep)
    }

    /** 单个文件的错误：网络 / 认证 / 服务器出错与取消往外抛（整轮放弃）；其余记进 [Report.failed]，继续下一个。 */
    private fun absorb(e: Throwable, path: String, rep: Report) {
        if (e is ServerClient.Cancelled) throw e
        if (e is ServerClient.Failure) {
            if (e.isUnsupportedRoute || e.status == 401 || e.status == 403 || e.status >= 500) throw e
        } else if (e is java.io.IOException && e !is java.io.FileNotFoundException) {
            throw e        // 网络断了：整轮放弃
        }
        rep.failed += "$path：${e.message}"
    }

    // ---------- 引用目录镜像（同 Mac `ServerNoteSync.syncMirror`，`../docs/MARKDOWN-NOTES-PLAN.md §11`） ----------

    /** 订阅方本机放镜像的目录：`<工作区>/NotesMirror/<源 id>/`。 */
    fun mirrorDir(folder: File, sourceId: String) = File(folder, "$MIRROR_FOLDER/$sourceId")

    /** 本机有这个引用目录（某条路径在这台设备上是目录）→ 发布；没有 → 订阅。`internal` 给 JVM 单测直接调（不经基线文件）。 */
    internal fun syncMirror(
        folder: File, client: Remote, wid: String, src: RefSource,
        base: MutableMap<String, Base>, server: Map<String, Entry>, rep: Report,
    ) {
        val prefix = mirrorPrefix(src.id)
        val local = src.paths.firstOrNull { it.isNotEmpty() && File(it).isDirectory }
        if (local != null) publishMirror(File(local), prefix, client, wid, base, server, rep)
        else subscribeMirror(mirrorDir(folder, src.id), prefix, client, wid, base, server, rep)
    }

    /**
     * 本机有这个目录：本机文件为准，整个传上去（服务器上多出来的删掉）。base 一律取服务器现在的修订号，不吵冲突。
     * 🔴 本机一个文件都没扫到时什么都不动：外置盘没挂上、目录被清空，都不该把服务器上的镜像删光。
     */
    private fun publishMirror(
        root: File, prefix: String, client: Remote, wid: String,
        base: MutableMap<String, Base>, server: Map<String, Entry>, rep: Report,
    ) {
        val locals = HashMap<String, Item>()
        val oversize = HashSet<String>()
        for (it in scanDir(root, prefix)) if (it.size > MAX_FILE_BYTES) oversize += it.rel else locals[it.rel] = it
        if (locals.isEmpty()) return
        for (path in locals.keys.sorted()) {
            client.checkCancelled()
            val item = locals.getValue(path)
            try {
                val b = base[path]
                val sha = if (b != null && b.size == item.size && b.mtime == item.mtime) b.sha else sha256Hex(item.file)
                val s = server[path]?.takeIf { !it.deleted }
                if (s != null && s.sha256 == sha) {
                    base[path] = Base(s.rev, sha, item.size, item.mtime)
                    continue
                }
                val before = rep.pushed
                push(client, wid, path, s?.rev ?: 0, item, sha, base, rep)
                rep.mirrorPushed += rep.pushed - before
                rep.pushed = before
            } catch (e: Throwable) {
                absorb(e, path, rep)
            }
        }
        for ((path, s) in server.entries.sortedBy { it.key }) {
            if (!path.startsWith(prefix) || s.deleted || path in locals || path in oversize) continue
            client.checkCancelled()
            try {
                val before = rep.removedRemote
                when (client.deleteNote(wid, path, s.rev)) {
                    is ServerClient.NoteWrite.Ok -> { base.remove(path); rep.removedRemote++ }
                    is ServerClient.NoteWrite.Stale -> rep.skipped++
                }
                rep.mirrorRemoved += rep.removedRemote - before
                rep.removedRemote = before
            } catch (e: Throwable) {
                absorb(e, path, rep)
            }
        }
    }

    /**
     * 本机没有这个目录：把服务器上的镜像拉到 [root]（`NotesMirror/<id>/`），只读——本机不往里写，也不往服务器推。
     * 服务器上删掉的、以前拉过而服务器上已经没有记录的，本机直接清掉（镜像文件是可再生的，不进 `.trash`，同 Mac）。
     */
    private fun subscribeMirror(
        root: File, prefix: String, client: Remote, wid: String,
        base: MutableMap<String, Base>, server: Map<String, Entry>, rep: Report,
    ) {
        fun fileOf(path: String) = File(root, path.removePrefix(prefix))
        for ((path, s) in server.entries.sortedBy { it.key }) {
            if (!path.startsWith(prefix)) continue
            if (!isSyncablePath(path)) continue       // 服务器给的路径也要守规矩（`..` 之类拼不出工作区外）
            client.checkCancelled()
            try {
                val f = fileOf(path)
                if (s.deleted) {
                    if (f.isFile && f.delete()) rep.mirrorRemoved++
                    base.remove(path)
                    continue
                }
                if (f.isFile) {
                    val size = f.length()
                    val mtime = f.lastModified() / 1000.0
                    val b = base[path]
                    if (b != null && b.rev == s.rev && b.size == size && b.mtime == mtime) continue
                    if (sha256Hex(f) == s.sha256) {
                        base[path] = Base(s.rev, s.sha256, size, mtime)
                        continue
                    }
                }
                val before = rep.pulled
                pull(root, client, wid, path, prefix, base, rep)
                rep.mirrorPulled += rep.pulled - before
                rep.pulled = before
            } catch (e: Throwable) {
                absorb(e, path, rep)
            }
        }
        for (path in base.keys.filter { it.startsWith(prefix) && it !in server }) {
            fileOf(path).delete()
            base.remove(path)
            rep.mirrorRemoved++
        }
    }

    /** 镜像的下载：同 [pull]，只是本机路径相对镜像目录。 */
    private fun pull(root: File, client: Remote, wid: String, path: String, prefix: String, base: MutableMap<String, Base>, rep: Report) {
        val dst = File(root, path.removePrefix(prefix))
        val rev = client.downloadNote(wid, path, dst)
        base[path] = Base(rev, sha256Hex(dst), dst.length(), dst.lastModified() / 1000.0)
        rep.pulled++
    }

    // ---------- 引用源列表（`meta.note_sources`，`../docs/MARKDOWN-NOTES-PLAN.md §10`） ----------

    /** `meta.note_sources` 的 JSON → 引用目录（`kind == reference`；老数据只有 `path`）。解不开 = 空。 */
    fun parseReferenceSources(json: String?): List<RefSource> = runCatching {
        val a = org.json.JSONArray(json ?: return emptyList())
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            if (o.optString("kind") != "reference") return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val list = o.optJSONArray("paths")
            val paths = if (list != null) (0 until list.length()).map { list.optString(it) }
            else listOf(o.optString("path"))
            RefSource(id, o.optString("name"), paths.filter { it.isNotEmpty() })
        }
    }.getOrDefault(emptyList())

    /** 只读短连接看一眼库里的引用目录（同 [ServerSyncIO.serverLink] 的做法）。读不了 = 空（这一轮不碰镜像）。 */
    fun readReferenceSources(folder: File): List<RefSource> {
        val f = File(folder, com.xvan.unireader.local.Workspace.DB_REL)
        if (!f.isFile) return emptyList()
        val json = runCatching {
            com.xvan.unireader.local.store.Db.open(f, readOnly = true).use { db ->
                db.query("SELECT value FROM meta WHERE key='note_sources'") { it.getString(0) }.firstOrNull()
            }
        }.getOrNull()
        return parseReferenceSources(json)
    }
}
