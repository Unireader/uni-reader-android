package com.xvan.unireader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.integration.android.IntentIntegrator
import com.xvan.unireader.local.FileBrowser
import com.xvan.unireader.local.ReaderActivity
import com.xvan.unireader.local.StorageScan
import com.xvan.unireader.local.Workspace
import com.xvan.unireader.local.server.ServerAccount
import com.xvan.unireader.local.server.ServerAccounts
import com.xvan.unireader.local.server.ServerClient
import com.xvan.unireader.local.server.ServerSyncIO
import com.xvan.unireader.local.server.ServerUi
import com.xvan.unireader.pad.KnownMacs
import com.xvan.unireader.pad.MacDiscovery
import com.xvan.unireader.pad.PadActivity
import com.xvan.unireader.shared.Bg
import com.xvan.unireader.shared.PadPanels
import com.xvan.unireader.shared.Sheet
import com.xvan.unireader.shared.Ui
import com.xvan.unireader.shared.onSystemBarInsets
import com.xvan.unireader.shared.showAlert
import com.xvan.unireader.shared.runInBackground
import com.xvan.unireader.update.UpdateChecker
import java.io.File

/**
 * 启动页：同一个 App 的两种模式二选一（ANDROID-STANDALONE-PLAN §3）。
 * - **打开工作区**（模式1 独立版）：本机直接读 `.unrd/UniReader/library.sqlite` + 本地渲染 PDF。
 *   需要「所有文件访问权限」，这里负责引导；文档列表/阅读/手写是 M1 起的事。
 * - **连 Mac 当输入板**（模式2）：进 [PadActivity]，即已验收的 WS+UDP 链路。
 *
 * 找工作区有三条路（2026-08-03 用户定的口径，见 §9.8），逐级浏览与选文件都走 [FileBrowser]：
 * 1. **最近打开**——开过一次就在这儿；
 * 2. **逐级浏览**——**先列存储卷**（内部存储 / SD 卡 / U 盘），再点进去，
 *    **只有 `.unrd` 结尾的文件夹能选中**，普通文件夹只能点进去继续找；
 * 3. **扫描**——拿到权限后自动扫一遍全部存储卷，之后可手动重扫；也可以在浏览到的某个目录下只扫那一支。
 *
 * 找不到就**新建**一个（[onCreateWorkspace]）：选存放位置 → 起名 → 建出 `<名字>.unrd`
 * 的骨架与空库（`local/store/Schema.kt`），PDF 之后在书库界面里加。
 *
 * 授权状态、选中路径、校验结果**一律打日志**（tag `UniReader/Launcher`、`UniReader/WS`、
 * `UniReader/Scan`）：「授权了但还是打不开」「插了 U 盘却看不见」这类问题不打点就只能靠猜。
 */
class Launcher : Activity() {

    companion object {
        const val TAG = "UniReader/Launcher"
        const val REQ_STORAGE = 71
        const val REQ_CAMERA = 72

        /** 启动页两个标签页（记在本机 prefs，下次打开还是那一页） */
        const val TAB_LOCAL = 0
        const val TAB_MAC = 1
        const val PREF_TAB = "tab"

        /** 扫描进度回主线程的最小间隔：一秒几百个目录，每个都 post 会把 looper 塞满 */
        const val TICK_MS = 120L
    }

    private lateinit var permText: TextView
    private lateinit var permBtn: TextView
    private lateinit var permCard: LinearLayout
    private lateinit var recentBox: LinearLayout
    /** 每台连上的服务器一段（`../docs/SERVER-MODE-PLAN.md §2`，2026-10-29 用户定放在本页、最近打开下面） */
    private lateinit var serverBox: LinearLayout
    private lateinit var scanBox: LinearLayout
    private lateinit var scanBtn: TextView
    private lateinit var newBtn: TextView
    private lateinit var permTip: LinearLayout

    /** 「正在打开…」。持有它是为了在 [onDestroy] 里收掉，否则校验没回来就退出会 leak window */
    private var busyDlg: AlertDialog? = null

    /** 扫描是全 App 唯一一份（同时开两个只会互相抢慢卷的 I/O） */
    private var scanning = false
    private var scanCancel: StorageScan.Cancel? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 上次阅读界面开着时进程被杀、gb_boosting 没改回：补改（不改回的话系统的笔键快捷方式和写字防误触一直关着）
        com.xvan.unireader.shared.StylusGameMode.recover(this)
        buildUi()
        // 后台问 GitHub 有没有新正式版：每 24 小时最多一次，失败不出声（`update/UpdateChecker`）
        if (savedInstanceState == null) UpdateChecker.autoCheck(this)
    }

    /** 从系统设置授权页返回时不会有回调，只能在 onResume 重新查一遍 */
    override fun onResume() {
        super.onResume()
        resumed = true
        refresh()
        syncDiscovery()
    }

    override fun onPause() {
        resumed = false
        syncDiscovery()
        super.onPause()
    }

    // ---------- UI ----------

    /**
     * 启动页 = 顶部标题 + **两个标签页**（2026-09-26 用户定）：
     *  · 「本机工作区」= 模式1：权限（没授权时才占一块）→ 打开 / 新建 / 扫描 → 最近打开 → 扫描到的；
     *  · 「连接 Mac」= 模式2：连过的 Mac 一行一台、点一下直接连 → 扫码连接 / 手动输入地址。
     * 从前两种模式是上下两张卡：模式2 那张只有一颗「进入输入板」，连哪台 Mac 要进去以后再在弹窗里选；
     * 现在选 Mac 这一步挪到了启动页上，进输入板时已经在连了。
     * 停在哪个标签页记在本机（[PREF_TAB]），下次打开还是那一页——平时只用一种模式的人不用每次切。
     */
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.surface(this@Launcher))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(12))
            addView(Ui.title(this@Launcher, "UniReader", 28f))
            // 版本号 + 「检查更新」（`update/UpdateChecker`，手动查不受 24 小时限制）
            addView(LinearLayout(this@Launcher).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(6))
                addView(Ui.body(this@Launcher, getString(R.string.launcher_version, versionName())))
                addView(Ui.textButton(this@Launcher, getString(R.string.update_check), primary = true) {
                    UpdateChecker.manualCheck(this@Launcher)
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
            })
            addView(buildTabs(), LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(header)

        localPage = ScrollView(this).apply { addView(buildLocalPage()) }
        macPage = ScrollView(this).apply { addView(buildMacPage()) }
        val pages = FrameLayout(this).apply {
            addView(localPage, FrameLayout.LayoutParams(-1, -1))
            addView(macPage, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(pages, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
        root.onSystemBarInsets { top, bottom -> root.setPadding(0, top, 0, bottom) }
        selectTab(getPreferences(MODE_PRIVATE).getInt(PREF_TAB, TAB_LOCAL))
        refresh()
    }

    // ---------- 标签页 ----------

    private lateinit var localPage: ScrollView
    private lateinit var macPage: ScrollView
    private lateinit var tabLocal: TextView
    private lateinit var tabMac: TextView
    private var tab = TAB_LOCAL

    /**
     * 两段等宽的分段切换：外面一圈描边、选中那段铺 `accent_container`。扁平，没有投影和渐变。
     * 图标 + 文字，两段一眼能分出是两种用法。
     */
    private fun buildTabs(): LinearLayout {
        fun seg(icon: Int, label: String, which: Int) = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            minHeight = dp(Ui.TOUCH)
            compoundDrawablePadding = dp(8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                getDrawable(icon)?.mutate()?.apply { setBounds(0, 0, dp(20), dp(20)) }, null, null, null,
            )
            setOnClickListener { selectTab(which) }
        }
        tabLocal = seg(R.drawable.ic_folder, getString(R.string.launcher_tab_local), TAB_LOCAL)
        tabMac = seg(R.drawable.ic_tablet, getString(R.string.launcher_tab_mac), TAB_MAC)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val p = dp(4)
            setPadding(p, p, p, p)
            background = Ui.round(Ui.surface(this@Launcher), 14, this@Launcher, Ui.outline(this@Launcher))
            addView(tabLocal, LinearLayout.LayoutParams(0, -2, 1f))
            addView(tabMac, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        }
    }

    private fun selectTab(which: Int) {
        tab = if (which == TAB_MAC) TAB_MAC else TAB_LOCAL
        getPreferences(MODE_PRIVATE).edit().putInt(PREF_TAB, tab).apply()
        localPage.visibility = if (tab == TAB_LOCAL) View.VISIBLE else View.GONE
        macPage.visibility = if (tab == TAB_MAC) View.VISIBLE else View.GONE
        for ((v, on) in listOf(tabLocal to (tab == TAB_LOCAL), tabMac to (tab == TAB_MAC))) {
            val fg = if (on) Ui.accent(this) else Ui.onSurface(this)
            v.setTextColor(fg)
            v.compoundDrawablesRelative[0]?.setTint(if (on) fg else Ui.onVariant(this))
            val face = if (on) Ui.round(Ui.col(this, R.color.accent_container), 10, this) else null
            // 换背景一律保住 padding（`Ui.setBackgroundKeepPadding` 那条坑）
            with(Ui) { v.setBackgroundKeepPadding(rippleOver(this@Launcher, face, 10, onSurface(this@Launcher))) }
        }
        if (tab == TAB_MAC) refreshMacs()
        syncDiscovery()
    }

    // ---------- 标签页 1：本机工作区（模式1） ----------

    private fun buildLocalPage(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(28))
        }
        col.addView(Ui.body(this, getString(R.string.launcher_local_desc)).apply { setPadding(0, 0, 0, dp(14)) })

        // —— 权限：没授权时才是一张显眼的卡，授权了就缩成一行小字 ——
        permText = Ui.body(this, "")
        permBtn = Ui.button(this, "去授权", filled = true) { requestAllFiles() }
        permTip = Ui.tip(this, "小米 / HyperOS 等国产 ROM 要在系统设置里单独允许")
        permCard = Ui.card(this).apply {
            addView(permText)
            addView(permTip)
            addView(Ui.spacer(this@Launcher, 8))
            addView(permBtn)
        }
        col.addView(permCard)
        col.addView(Ui.spacer(this, 12))

        // 按钮一律走 [Ui.button]：Material 主题默认 `textAllCaps=true`，会把 `.unrd` 显示成 `.UNRD`
        // ——而 `.unrd` 是要用户在文件夹名里认的后缀（自绘的 TextView 按钮不受影响，别改回 `Button`）。
        col.addView(Ui.button(this, getString(R.string.launcher_local_open), filled = true) { onPickWorkspace() })
        scanBtn = Ui.button(this, getString(R.string.launcher_local_scan)) { startScan(auto = false) }
        newBtn = Ui.button(this, getString(R.string.launcher_local_new)) { onCreateWorkspace() }
        col.addView(Ui.spacer(this, 8))
        col.addView(sideBySide(newBtn, scanBtn))
        col.addView(Ui.spacer(this, 8))
        col.addView(Ui.button(this, getString(R.string.srv_connect)) { ServerUi.connect(this) { refreshServers() } })

        recentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        serverBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scanBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(recentBox)
        col.addView(serverBox)
        col.addView(scanBox)

        // —— 单写者提醒（§9.2：工作区没有任何加锁/同步机制）——一行说完，细节点开才看 ——
        col.addView(Ui.spacer(this, 16))
        col.addView(
            Ui.tip(this, "同一个工作区，同一时间只能一端打开　·　详情") {
                alert(
                    "关于工作区",
                    "平板在用时别在 Mac 上开同一个工作区，两边的写入会互相覆盖；" +
                        "放在云盘同步目录上尤其危险。\n\n" +
                        "搬运时把整个 .unrd 文件夹一起拷（含 -wal/-shm 两个小文件）。",
                )
            },
        )
        return col
    }

    // ---------- 标签页 2：连接 Mac（模式2） ----------

    private lateinit var macBox: LinearLayout

    private fun buildMacPage(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(28))
        }
        col.addView(Ui.body(this, getString(R.string.launcher_mac_desc)).apply { setPadding(0, 0, 0, dp(14)) })
        // 主操作 = 扫码（Mac 上的配对二维码带着 IP 和 token，扫一下就齐了）；手动输入是次要路径
        col.addView(Ui.button(this, getString(R.string.launcher_mac_scan), filled = true) { startQrScan() })
        col.addView(Ui.spacer(this, 8))
        col.addView(Ui.button(this, getString(R.string.launcher_mac_manual)) {
            Log.i(TAG, "进入模式2 输入板（手动输入地址）")
            PadActivity.start(this)
        })
        macBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(macBox)
        col.addView(Ui.spacer(this, 16))
        col.addView(Ui.tip(this, getString(R.string.launcher_mac_tip)))
        return col
    }

    // ---------- 局域网发现（MacDiscovery，../docs/PROTOCOL.md §8） ----------

    private var resumed = false
    private var discovery: MacDiscovery? = null

    /** 只在「连接 Mac」页显示着、启动页在前台时查找；切走 / 进输入板就停，回来重新查一轮 */
    private fun syncDiscovery() {
        val want = resumed && tab == TAB_MAC
        val d = discovery ?: if (want) MacDiscovery(this) { refreshMacs() }.also { discovery = it } else return
        if (want) d.start() else d.stop()
    }

    /**
     * 两组：
     *  · **局域网里的 Mac**（此刻开着平板服务的）：按配对码指纹和连过的对号（[MacDiscovery.match]）——
     *    对得上点一下直接连（IP 换过也照样用新地址连）；码对不上或没配过，点一下就去扫码。
     *  · **连过的 Mac**：一行一台（名字 + IP），点一下直接进输入板开连；右侧垃圾桶移除。
     *    已经在上一组里认出来的那几条不重复列，Mac 一下线就回到这组。
     */
    private fun refreshMacs() {
        if (!::macBox.isInitialized) return
        macBox.removeAllViews()
        val known = KnownMacs.list(this)
        val online = discovery?.found.orEmpty()

        macBox.addView(Ui.sectionTitle(this, getString(R.string.launcher_mac_lan)))
        if (online.isEmpty()) {
            val failed = discovery?.failed == true
            macBox.addView(Ui.body(this, getString(
                if (failed) R.string.launcher_mac_lan_failed else R.string.launcher_mac_lan_searching,
            )))
        }
        val shownTokens = HashSet<String>()   // 同一个配对码 = 同一台 Mac（含它换 IP 前留下的旧条目）
        for (f in online) {
            val m = MacDiscovery.match(f, known)
            val sub = when (m.state) {
                MacDiscovery.State.READY -> R.string.launcher_mac_lan_ready
                MacDiscovery.State.STALE -> R.string.launcher_mac_lan_stale
                MacDiscovery.State.NEW -> R.string.launcher_mac_lan_new
            }
            if (m.state == MacDiscovery.State.READY) m.entry?.let { shownTokens += it.token }
            macBox.addView(
                twoLineRow(
                    R.drawable.ic_monitor,
                    if (m.state == MacDiscovery.State.READY) Ui.accent(this) else Ui.onVariant(this),
                    f.name,
                    getString(sub, f.host),
                ) {
                    val e = m.entry
                    if (m.state == MacDiscovery.State.READY && e != null) {
                        Log.i(TAG, "进入模式2 输入板：局域网发现直连 ${f.host}（${f.name}，记录里是 ${e.host}）")
                        PadActivity.start(this, f.host, e.token)
                    } else {
                        Log.i(TAG, "局域网发现的 ${f.host}（${f.name}）${m.state} → 扫码配对")
                        startQrScan()
                    }
                },
            )
        }

        val rest = known.filter { it.token !in shownTokens }
        if (known.isNotEmpty() && rest.isEmpty()) return   // 连过的全在上一组里了
        macBox.addView(Ui.sectionTitle(this, getString(R.string.launcher_mac_known)))
        if (known.isEmpty()) {
            macBox.addView(Ui.body(this, getString(R.string.launcher_mac_none)))
            return
        }
        for (e in rest) {
            macBox.addView(
                twoLineRow(
                    R.drawable.ic_monitor,
                    Ui.accent(this),
                    e.label,
                    e.host,
                    trailing = Ui.iconButton(
                        this,
                        R.drawable.ic_delete,
                        getString(R.string.launcher_mac_remove),
                        Ui.onVariant(this),
                    ) {
                        KnownMacs.forget(this, e.host)
                        refreshMacs()
                    },
                ) {
                    Log.i(TAG, "进入模式2 输入板：直连 ${e.host}")
                    PadActivity.start(this, e.host, e.token)
                },
            )
        }
    }

    private fun startQrScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        IntentIntegrator(this).apply {
            setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            setPrompt(getString(R.string.launcher_mac_scan_prompt))
            setBeepEnabled(false)
            setOrientationLocked(false)
        }.initiateScan()
    }

    @Deprecated("zxing IntentIntegrator 走传统 onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result == null) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val raw = result.contents ?: return   // 用户退出了扫码
        // 二维码内容：http://<ip>:8770/?token=XXXX（同 PadActivity 里那条扫码路径）
        val uri = Uri.parse(raw)
        val host = uri.host
        val token = uri.getQueryParameter("token")
        if (host.isNullOrEmpty() || token.isNullOrEmpty()) {
            alert(getString(R.string.launcher_mac_scan), getString(R.string.launcher_mac_scan_bad))
            return
        }
        Log.i(TAG, "进入模式2 输入板：扫码直连 $host")
        PadActivity.start(this, host, token)
    }

    /** 并排两个等宽的次要按钮（「新建」「扫描」）：竖着堆三颗按钮那张卡就成了按钮清单 */
    private fun sideBySide(left: View, right: View): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            addView(
                right,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) },
            )
        }

    private fun hint(s: String) = Ui.body(this, s).apply { setPadding(0, 0, 0, dp(8)) }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }

    private fun refresh() {
        val ok = hasAllFiles()
        Log.i(TAG, "刷新：全盘文件权限=$ok sdk=${Build.VERSION.SDK_INT}")
        permText.text =
            if (ok) "已获得所有文件访问权限"
            else "打开工作区需要「所有文件访问权限」（输入板模式不需要）"
        // 授权后这张卡就不该再占一整块：缩成一行小字，别一直提醒一件已经办完的事
        permBtn.visibility = if (ok) View.GONE else View.VISIBLE
        permTip.visibility = if (ok) View.GONE else View.VISIBLE
        permCard.background = if (ok) null else Ui.round(Ui.container(this), 16, this)
        val p = if (ok) 0 else dp(16)
        permCard.setPadding(p, p, p, p)
        permText.setTextColor(if (ok) Ui.onVariant(this) else Ui.onSurface(this))
        scanBtn.visibility = if (ok) View.VISIBLE else View.GONE
        newBtn.visibility = if (ok) View.VISIBLE else View.GONE
        scanBtn.text = getString(if (Workspace.scanDone(this)) R.string.launcher_local_rescan else R.string.launcher_local_scan)
        refreshMacs()   // 从输入板回来：刚连上的那台要出现在「连过的 Mac」里
        refreshRecents()
        refreshServers()
        refreshScan()
        maybeAutoScan(ok)
    }

    /** 最近打开：整行可点进书库，右侧一个删除图标（原先是个跟主操作一样重的「移除」按钮） */
    private fun refreshRecents() {
        recentBox.removeAllViews()
        val list = Workspace.recents(this)
        if (list.isEmpty()) return
        recentBox.addView(Ui.sectionTitle(this, "最近打开"))
        for (path in list) {
            val dir = File(path)
            recentBox.addView(
                twoLineRow(
                    R.drawable.ic_doc,
                    Ui.accent(this),
                    dir.name.ifEmpty { path },
                    dir.parent ?: path,
                    trailing = Ui.iconButton(
                        this,
                        R.drawable.ic_delete,
                        "从最近打开中移除",
                        Ui.onVariant(this),
                    ) {
                        Workspace.forget(this, path)
                        refreshRecents()
                        refreshScan()   // 从最近里移掉之后，扫描结果那栏该把它显示回来
                    },
                ) { openWorkspace(dir) },
            )
        }
    }

    // ---------- 服务器（../docs/SERVER-MODE-PLAN.md §2「安卓模式1」） ----------

    /** 只认最后一次 [refreshServers] 发出去的那批查询（onResume 连着触发时别让旧结果盖掉新的） */
    private var serverToken: Any? = null

    /** 一台服务器这一段要显示的：服务器上的工作区（连不上 = null + [error]）、本机已有的缓存 */
    private class ServerState(
        val workspaces: List<ServerClient.WorkspaceInfo>?,
        val error: Throwable?,
        val caches: List<ServerSyncIO.Cache>,
    )

    /**
     * 每台连上的服务器一段：先只画标题（「正在列出工作区…」），后台问服务器要列表、扫本机缓存目录，回来再画行。
     * 每行 = 一个服务器工作区：本机已有 → 点了直接开（打开前会同步）；没有 → 先下载资料库建一份本机缓存再开。
     * 连不上时照样列出本机已有的那几份（离线也能开）。
     */
    private fun refreshServers() {
        serverBox.removeAllViews()
        val accounts = ServerAccounts.all(this)
        if (accounts.isEmpty()) return
        val token = Any()
        serverToken = token
        val holders = accounts.associateWith { acc ->
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(serverHeader(acc))
                addView(hint(getString(R.string.srv_loading)))
                serverBox.addView(this)
            }
        }
        for (acc in accounts) {
            runInBackground(
                what = "列服务器工作区 ${acc.url}",
                work = {
                    val caches = if (hasAllFiles()) {
                        ServerSyncIO.caches().filter { c ->
                            if (!acc.serverId.isNullOrEmpty() && !c.serverId.isNullOrEmpty()) c.serverId == acc.serverId
                            else c.serverUrl == acc.url
                        }
                    } else {
                        emptyList()
                    }
                    val r = runCatching { acc.client().workspaces() }
                    ServerState(r.getOrNull(), r.exceptionOrNull(), caches)
                },
                ok = { st -> if (serverToken === token) holders[acc]?.let { renderServer(it, acc, st) } },
            )
        }
    }

    private fun serverHeader(acc: ServerAccount): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(Ui.sectionTitle(this@Launcher, getString(R.string.srv_section, acc.label)), LinearLayout.LayoutParams(0, -2, 1f))
        addView(
            Ui.iconButton(this@Launcher, R.drawable.ic_more, getString(R.string.srv_disconnect), Ui.onVariant(this@Launcher)) {
                ServerUi.accountMenu(this@Launcher, acc) { refreshServers() }
            },
        )
    }

    private fun renderServer(box: LinearLayout, acc: ServerAccount, st: ServerState) {
        box.removeAllViews()
        box.addView(serverHeader(acc))
        val cacheOf = st.caches.associateBy { it.workspaceId.uppercase() }
        if (st.workspaces == null) {
            val why = st.error?.let { ServerUi.describe(this, it) }.orEmpty()
            box.addView(hint(getString(R.string.srv_unreachable_list, why)))
            for (c in st.caches) {
                box.addView(twoLineRow(R.drawable.ic_doc, Ui.accent(this), c.folder.name.removeSuffix(".unrd"), getString(R.string.srv_local_copy)) {
                    openWorkspace(c.folder)
                })
            }
            return
        }
        if (st.workspaces.isEmpty() && st.caches.isEmpty()) {
            box.addView(hint(getString(R.string.srv_no_workspaces)))
            return
        }
        val listed = HashSet<String>()
        for (ws in st.workspaces) {
            val cache = cacheOf[ws.id.uppercase()]
            listed.add(ws.id.uppercase())
            box.addView(
                twoLineRow(
                    R.drawable.ic_doc,
                    Ui.accent(this),
                    ws.name.ifEmpty { ws.id.take(8) },
                    if (cache != null) getString(R.string.srv_local_copy) else getString(R.string.srv_not_downloaded),
                ) { openServerWorkspace(acc, ws, cache?.folder) }.apply {
                    // 长按：下载到本机 / 重命名 / 从服务器删除
                    setOnLongClickListener {
                        if (!hasAllFiles()) alert(getString(R.string.srv_open_failed), getString(R.string.srv_need_files))
                        else ServerUi.workspaceMenu(this@Launcher, acc, ws, cache != null) { refreshServers() }
                        true
                    }
                },
            )
        }
        // 本机有、服务器列表里没有的（服务器上删了）：照样列出来，能打开本机这份
        for (c in st.caches) {
            if (c.workspaceId.uppercase() in listed) continue
            box.addView(twoLineRow(R.drawable.ic_doc, Ui.onVariant(this), c.folder.name.removeSuffix(".unrd"), getString(R.string.srv_local_copy)) {
                openWorkspace(c.folder)
            })
        }
    }

    private fun openServerWorkspace(acc: ServerAccount, ws: ServerClient.WorkspaceInfo, cache: File?) {
        if (!hasAllFiles()) {
            alert(getString(R.string.srv_open_failed), getString(R.string.srv_need_files))
            return
        }
        if (cache != null) {
            openWorkspace(cache)
            return
        }
        ServerUi.openFromServer(this, acc, ws) { dir ->
            refreshServers()
            openWorkspace(dir)
        }
    }

    /**
     * 扫描到的工作区。已经在「最近打开」里的不重复列一行——同一个库出现两遍只会让人以为有两个库。
     * 「没找到」也要说出来：静默空白会被当成"扫描坏了"。
     */
    private fun refreshScan() {
        scanBox.removeAllViews()
        if (!hasAllFiles()) return
        if (scanning) {
            scanBox.addView(Ui.sectionTitle(this, "正在扫描存储，查找 .unrd 工作区…"))
            return
        }
        val all = Workspace.scanned(this)
        val recents = Workspace.recents(this).toSet()
        val hits = all.filter { it !in recents }
        if (hits.isEmpty()) {
            if (Workspace.scanDone(this) && all.isEmpty()) {
                scanBox.addView(Ui.sectionTitle(this, "上次扫描没有找到 .unrd 工作区"))
            }
            return
        }
        scanBox.addView(Ui.sectionTitle(this, "扫描到的工作区"))
        for (path in hits) {
            val dir = File(path)
            scanBox.addView(
                twoLineRow(R.drawable.ic_doc, Ui.accent(this), dir.name.ifEmpty { path }, dir.parent ?: path) {
                    openWorkspace(dir)
                },
            )
        }
    }

    /**
     * 图标 + 主行 + 灰色次行的一行（最近打开 / 扫描结果 / 存储卷）。
     * 实现在 [PadPanels.twoLineRow]——模式2 的「历史设备」列表用的是同一份。
     */
    private fun twoLineRow(
        icon: Int,
        tint: Int,
        line1: String,
        line2: String,
        trailing: View? = null,
        onClick: () -> Unit,
    ): LinearLayout = PadPanels.twoLineRow(this, icon, tint, line1, line2, trailing, onClick)

    // ---------- 权限 ----------

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                REQ_STORAGE,
            )
            return
        }
        // 先跳本 App 的授权开关；部分 ROM 没有这个 action，回落到全局列表页
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "本 App 授权页缺失，回落到全局列表", e)
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (e2: ActivityNotFoundException) {
                Log.e(TAG, "系统没有全盘文件权限页", e2)
                alert("无法打开授权页", "请手动到 系统设置 → 应用 → UniReader → 权限 里允许「所有文件访问」。")
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) {
            Log.i(TAG, "存储权限结果：${grantResults.joinToString()}")
            refresh()
        } else if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startQrScan()
            else alert(getString(R.string.launcher_mac_scan), getString(R.string.launcher_mac_camera_denied))
        }
    }

    private fun needPermission(): Boolean {
        if (hasAllFiles()) return false
        alert(
            "需要所有文件访问权限",
            "工作区要直接读写文件夹里的库文件，系统文件选择器给不到真实路径。",
        )
        return true
    }

    // ---------- 选 / 建工作区 ----------

    private fun onPickWorkspace() {
        if (needPermission()) return
        FileBrowser(
            this,
            FileBrowser.Mode.WORKSPACE,
            title = "选择工作区",
            tipText = "只有 .unrd 结尾的文件夹是工作区，点它就是打开",
            // 在当前位置直接开扫，省得一级级翻。停在卷列表时＝扫全部卷
            primary = "在这里扫描" to { dir: File?, d: AlertDialog ->
                d.dismiss()
                val roots = dir?.let { listOf(it) } ?: emptyList()
                startScan(auto = false, roots = roots.ifEmpty { null })
            },
        ) { openWorkspace(it) }.show()
    }

    /**
     * 新建工作区 = 选存放位置 → 起名字 → 建出 `<名字>.unrd`（骨架 + 空库）→ 直接进书库。
     *
     * 分两步而不是一个弹层里塞"位置 + 名字"：位置是要一级级点进去的，跟一个输入框挤在同一屏
     * 只会把输入框顶到看不见的地方。
     */
    private fun onCreateWorkspace() {
        if (needPermission()) return
        FileBrowser(
            this,
            FileBrowser.Mode.FOLDER,
            title = "新建工作区：选存放位置",
            tipText = "放在容量大、不会被清理的位置；U 盘/SD 卡也可以",
            primary = "在这里新建" to { dir: File?, d: AlertDialog ->
                if (dir == null) {
                    alert("先选一块存储", "点进要存放的文件夹再新建。")
                } else {
                    d.dismiss()
                    askName(dir)
                }
            },
        ) { }.show()
    }

    /** 起名字。默认「我的书库」，重名由 [Workspace.create] 挡下并原样把话说给用户 */
    private fun askName(parent: File) {
        val edit = PadPanels.inputBox(this, "工作区名").apply { setText("我的书库") }
        Sheet(this).title("新建工作区")
            .subtitle(parent.absolutePath)
            .content(edit)
            .content(
                Ui.tip(this, "会建出一个「名字.unrd」文件夹，PDF 加进来时会拷进它里面")
                    .apply { setPadding(0, dp(10), 0, 0) },
            )
            .action("取消")
            .action("创建", primary = true) { createWorkspace(parent, edit.text.toString()) }
            .show()
    }

    private fun createWorkspace(parent: File, rawName: String) {
        if (busyDlg != null) return
        busyDlg = busy("正在创建…")
        runInBackground(
            what = "新建工作区",
            work = { Workspace.create(parent, rawName) },
            ok = { dir ->
                dismissBusy()
                Workspace.remember(this, dir.absolutePath)
                refreshRecents()
                refreshScan()
                // 打开就是工作区（2026-11-20 起没有书库页）：空工作区在阅读界面里直接摆出抽屉的书库
                ReaderActivity.start(this, dir, "")
            },
            fail = {
                dismissBusy()
                alert("建不了工作区", it.message ?: "未知错误")
            },
        )
    }

    // ---------- 扫描 ----------

    /**
     * 刚拿到权限、且从没扫过 → 自动扫一遍（用户 2026-08-03：「获取权限后自动扫描」）。
     *
     * 自动那次**不弹窗**：用户没点任何东西，凭空盖一个模态上来是打扰；结果直接落到卡片里的
     * 「扫描到的工作区」。之后不再自动重扫（慢卷上一次几十秒），要刷新按「重新扫描存储」。
     */
    private fun maybeAutoScan(permOk: Boolean) {
        if (!permOk || scanning || Workspace.scanDone(this)) return
        Log.i(TAG, "已授权且从未扫描过 → 自动扫一遍全部存储卷")
        startScan(auto = true)
    }

    /**
     * @param auto true = 后台静默扫（结果进卡片）；false = 用户点的，开一个实时弹层边扫边列结果。
     * @param roots null = 全部存储卷；非 null = 只扫这几支（浏览器里「在这里扫描」）。
     */
    private fun startScan(auto: Boolean, roots: List<File>? = null) {
        if (scanning) {
            Log.i(TAG, "已有扫描在跑，忽略这次")
            return
        }
        if (!auto && needPermission()) return
        val cancel = StorageScan.Cancel()
        scanCancel = cancel
        scanning = true
        val ui = if (auto) null else ScanSheet(cancel)
        val hits = ArrayList<String>()          // 只在主线程上动
        val full = roots == null
        refreshScan()
        var tick = 0L
        runInBackground(
            what = "扫描 .unrd",
            work = {
                val rs = roots ?: StorageScan.volumes(this).map { it.dir }
                StorageScan.scan(
                    rs,
                    cancel,
                    onFound = { f ->
                        Bg.main.post {
                            hits.add(f.absolutePath)
                            if (!isFinishing) ui?.onFound(f)
                        }
                    },
                    onDir = { d ->
                        // 节流：一秒几百个目录，每个都 post 会把主线程 looper 塞满
                        val now = SystemClock.uptimeMillis()
                        if (ui != null && now - tick > TICK_MS) {
                            tick = now
                            Bg.main.post { if (!isFinishing) ui.onDir(d) }
                        }
                    },
                )
            },
            ok = { r ->
                scanning = false
                scanCancel = null
                // 全盘扫＝这就是全部结果；只扫一支＝并进已有的（别把别处扫到的抹掉）
                val saved = if (full) hits else (Workspace.scanned(this) + hits).distinct()
                Workspace.saveScanned(this, saved, markDone = full)
                ui?.onDone(r)
                refreshScan()
                scanBtn.text = getString(R.string.launcher_local_rescan)
            },
            fail = { e ->
                scanning = false
                scanCancel = null
                refreshScan()
                ui?.onFailed(e)
                if (auto) Log.w(TAG, "自动扫描失败（不打扰用户，卡片保持原样）", e)
            },
        )
    }

    /**
     * 手动扫描时的实时弹层：一行状态 + 边扫边冒出来的结果，找到就能点开，不必等扫完。
     * **关掉窗口＝停止扫描**（已找到的照样留着）——扫描在慢卷上要几十秒，不给停就只能干等。
     */
    private inner class ScanSheet(cancel: StorageScan.Cancel) {

        private val status = Ui.body(this@Launcher, "正在查找存储卷…").apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        private val results = LinearLayout(this@Launcher).apply {
            orientation = LinearLayout.VERTICAL
        }
        private var count = 0
        private val dialog: AlertDialog

        init {
            val sheet = Sheet(this@Launcher).title("扫描 .unrd 工作区")
            sheet.content(status)
            sheet.content(results)
            sheet.action("关闭", primary = true)
            dialog = sheet.show()
            dialog.setOnDismissListener {
                if (scanning) Log.i(TAG, "用户关掉扫描窗 → 停止扫描")
                cancel.stop()
            }
        }

        fun onDir(dir: File) {
            status.text = (if (count > 0) "已找到 $count 个 · " else "") + "正在看：${dir.absolutePath}"
        }

        fun onFound(dir: File) {
            count++
            results.addView(
                twoLineRow(R.drawable.ic_doc, Ui.accent(this@Launcher), dir.name, dir.parent ?: "") {
                    dialog.dismiss()
                    openWorkspace(dir)
                },
            )
        }

        fun onDone(r: StorageScan.Result) {
            // 没走完就一定要说出来：「找到 2 个」和「扫到 2 个就没时间了」是两回事
            val tail = r.truncated?.let { "（$it，没扫完；可以进到具体文件夹里再扫）" } ?: ""
            status.text = "扫描完成：找到 ${r.found.size} 个，走过 ${r.dirs} 个文件夹，用时 ${r.ms / 1000}s$tail"
            if (r.found.isEmpty()) {
                results.addView(hint("没有找到 .unrd 文件夹。工作区可能在没扫到的更深处，或者不在这块存储上。"))
            }
        }

        fun onFailed(e: Throwable) {
            status.text = "扫描出错：${e.message}"
        }
    }

    // ---------- 打开 ----------

    /**
     * 校验走后台（§9.5）：`Workspace.check` 那几个 `exists/isFile/canRead/length` 在 `/sdcard`
     * （FUSE）冷缓存下实测 2.1 秒，U 盘上更久。期间压一个不可取消的「正在打开…」——
     * 不压的话界面看着没反应，用户会连点，连点就会开出两个阅读界面（[ReaderActivity]）。
     */
    private fun openWorkspace(dir: File) {
        if (busyDlg != null) return
        Log.i(TAG, "尝试打开工作区：${dir.absolutePath}")
        busyDlg = busy("正在打开 ${dir.name}…")
        runInBackground(
            what = "校验工作区 ${dir.name}",
            work = {
                // 服务器工作区打开前不再同步（2026-11-24 用户定：打开不等服务器，同步状态显示在顶栏）
                Workspace.check(dir)
            },
            ok = { c ->
                dismissBusy()
                when (c) {
                    is Workspace.Check.Bad -> {
                        Workspace.forget(this, dir.absolutePath)   // 失效的最近项别再留着
                        refreshRecents()
                        alert("打不开这个工作区", c.reason)
                    }
                    is Workspace.Check.OK -> {
                        // 路径被换成了 ext4 映射时，旧路径从最近列表里拿掉，只留能用的那条
                        if (c.dir.absolutePath != dir.absolutePath) Workspace.forget(this, dir.absolutePath)
                        Workspace.remember(this, c.dir.absolutePath)
                        refreshRecents()
                        refreshScan()
                        if (c.readOnly) {
                            Log.w(TAG, "库文件只读：${c.db.absolutePath}")
                        }
                        // 打开就是工作区（2026-11-20 用户：书库页去掉），恢复上次的标签页
                        ReaderActivity.start(this, c.dir, "")
                    }
                }
            },
            fail = {
                dismissBusy()
                alert("打不开这个工作区", "校验时出错：${it.message}")
            },
        )
    }

    private fun busy(msg: String): AlertDialog = Sheet(this).busy(msg)

    private fun dismissBusy() {
        busyDlg?.dismiss()
        busyDlg = null
    }

    override fun onDestroy() {
        // 校验还没回来就退出：窗口先收掉，否则 WindowLeaked
        busyDlg?.dismiss()
        busyDlg = null
        // 界面都没了还在遍历 U 盘毫无意义，且会一直占着 I/O 线程
        scanCancel?.stop()
        discovery?.stop()
        super.onDestroy()
    }

    private fun alert(title: String, msg: String) = showAlert(title, msg)
}
