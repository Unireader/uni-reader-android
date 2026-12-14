# PITFALLS.md — UniReader Android 红线与高频坑

> 本文从 `android/AGENTS.md` 拆出（2026-12-01），是红线与高频坑全文的唯一维护处；`AGENTS.md` 只留速记。
> 路径约定：本文在 `android/docs/agents/`，文中 `../../../` 指向**主仓库根**；
> 不带 `../` 前缀的路径相对 `android/`。改对应模块代码前先读本文相关条目。

## 红线与高频坑

- **页面尺寸口径必须与 Mac 一致**：CropBox 有效则 CropBox、否则 MediaBox。取错了 Mac 上写的笔迹在平板上
  整体漂移/缩放，且是那种「看着差一点点、说不清哪错了」的 bug（`../../../docs/ANDROID-STANDALONE-PLAN.md §9.1`）。
  pdfiumandroid 取页框的接口**只看本页字典、不认继承**（页框写在上级 Pages 节点的 PDF——Mac「打印为 PDF」就是这样——会读成 0、整页空白），
  读不到时退到 `getPageBoundingBox()`（Pdfium 的有效页框，顺着继承找；2026-10-29 修）。
- 🔴 **新建任何行的 id 一律大写 UUID**（`UUID.randomUUID().toString().uppercase()` / `newBoardId()`）：Mac 把 id 解析成 `UUID`、
  按 `uuidString`（大写）写回和删除。2026-10-29 之前本端建的笔迹 / 笔记 / 高亮 / 书签 / 草稿纸 / 图层是小写——库里不改，
  Mac 那边 `LibraryStore.storedID` 记下原样换回去；本端凡是拿 id 去和 Mac 写的值（如笔迹的 `layerId`）比，一律不分大小写。
- **同款算法多份实现，改一边必须同步其余端**：`shared/InkEdit.kt`（局部擦除切段/平移/框选缩放/多边形命中/尺子吸附）↔ Mac
  `Sources/App/InkEdit.swift` ↔ web 版；`pad/WireCodec.kt` ↔ `Sources/Resources/wire.js` ↔ `WireCodec.swift`；
  `shared/NoteBubbleGeom.kt`（文字笔记展开气泡的比例常数与位置规则）↔ Mac `Sources/Views/NoteBubbleView.swift`
  的 `NoteBubble` ↔ web `render.ts` 的 `BUB`（`../../../docs/REQUIREMENTS.md §1.2`）；
  `shared/CanvasMargin.kt`（画板模式的页边软边界档位：STEP/SLACK/LIMIT 三个常数 + `marginFor`）
  ↔ Mac `Sources/App/CanvasMargin.swift` ↔ web `shared.ts` 的 `canvasMarginFor`；
  `shared/TocMerge.kt`（目录 + 书签的合并规则：一级组区间、组内插位、树顶平铺）
  ↔ Mac `Sources/App/TOCMerge.swift`（**参照实现**，`../../../spike/toc-merge-test.swift` 19 项）
  ↔ web `web/src/lib/tocMerge.ts`，本端 `TocMergeTest` 7 项与 Mac 那份逐条对应；
  `local/store/MirrorFp.kt`（离线镜像的行指纹：类型标签 + 分隔符 + 表规格/列顺序）
  ↔ Mac `Sources/Store/MirrorFingerprint.swift`，向量表 `../../../spike/mirror-fp-vectors.txt`
  （由 Mac 的 `spike/mirror-fp-test.swift` 生成，本端 `MirrorFpTest` 逐条比对，**只许在末尾追加**）
  ——两端差一个 bit，同步时整张表会被误判成「全都改过」；
  `shared/OcrText.kt` + `shared/TextSelect.kt`（**划字**：行内字符定位 `OcrTextSelect` ↔ Mac
  `Sources/App/OCRTextSelect.swift`；列块分组 `OcrFlow` ↔ `OCRFlow.swift`；平铺水印剔除
  `OcrWatermark` ↔ `OCRWatermark.swift`；选区装配 `TextSelect` ↔ `ReaderSurface+Selection.swift`
  的 `ocrLineHit`/`ocrGroupSelection`/`ocrLinearSelection`），本端 `TextSelectTest` 14 项
  ↔ Mac `spike/ocr-char-select-test.swift`/`ocr-watermark-test.swift`
  ——判定不一致 = 同一本书两端划出来的字不一样，而那段文字会当 `quote` 落库；
  `shared/ScanAlign.kt`（**扫描页对齐**：每页变换 `PageAlign` + 参数表解码 `ScanAlignTable` + 戳 / `displayKey`）
  ↔ Mac `Sources/App/ScanAlign.swift`（契约 `../../../docs/SCAN-ALIGN-PLAN.md` §2/§3），本端 `ScanAlignTest` ↔ Mac
  `spike/scan-align-test.swift` ①②⑤，**戳的跨端向量**（样例 payload → `7438e8a2`）两端各算一遍抄进测试；
  `local/mirror/MirrorDiff.alignPlan` 与 `Plan.isCleanPushToMirror`/`pendingToSource` ↔ Mac `MirrorDiff.swift`
  （`MirrorDiffTest` 的对齐三条 ↔ `spike/mirror-align-test.swift` ①②）
  ——变换差一个符号，Mac 上写的笔迹在平板上就落在「整页微微转了一点」的位置；
  `local/exercise/Exercise.kt`（**习题**：判题、以前的作答、范围键、筛选、章节树、侧栏分组）↔ Mac `Sources/App/Exercise.swift`
  （+ `Window/Exercise/ExerciseDeck.swift` ↔ `LocalExerciseDeck`），本端 `ExerciseTest` ↔ `../../../spike/exercise-test.swift` 的同名几段
  ——规则差一点，同一组题两端显示的题数、「上次作答」、范围键就对不上（标签页存的、线上发的都是范围键）；
  `local/server/SyncWire.kt`（连接服务器的同步线格式）↔ `../../../Sources/Sync/SyncWire.swift`（App 与服务器共用），向量 `../../../spike/sync-wire-vectors.txt`
  （Mac `spike/sync-wire-test.swift` 生成，本端 `SyncWireTest`），`SyncClient` / `SyncRows` ↔ `../../../Sources/Sync/` 同名两份
  ——差一个字节服务器就解不出推上去的行；判定差一条，同一行两端互相覆盖；
  `pad/MacDiscovery.fingerprint`（配对码指纹，局域网发现 TXT `tk`）↔ Mac `Pairing.fingerprint`，
  本端 `MacDiscoveryTest.fingerprintVectors` ↔ `../../../spike/pairing-fp-test.swift` 同两条向量
  ——差一点，连过的 Mac 在发现列表里就永远显示「配对码已重置」；
  `shared/QuickOpenMatch.kt`（**快速打开的匹配与分组**：规整、拆块、数字边界、拼音、`kind:` / `name:`、分组与最佳匹配）↔ Mac
  `Packages/UniReaderKit/Sources/UniCore/Search/QuickOpenMatch.swift`，向量 `../../../spike/quick-open-vectors.txt`（Mac 模块测试
  `QuickOpenVectorsTests` 生成，本端 `QuickOpenMatchTest` 逐行比；拼音那两列由插桩测试 `QuickOpenPinyinTest` 比）
  ——「一」「十」这类汉字 Swift 算数字（`isNumber`），本端照抄了那 99 个字的表（`HAN_NUMERIC`），别换成 `Character.isDigit`。
  改完三端测试一起跑（安卓 `WireCodecTest` 的向量与 Mac/web 的跨端向量同源）。
- **草稿纸画布坐标系 = 逻辑点（dp），原点＝创建点、可负无界**；橡皮半径按 `eraserRefWidth = 800`
  从页宽归一化折算，**三端必须同一个数**（`../../../docs/archive/SCRATCHPAD-ANDROID-HANDOFF.md §1`）。
  **页面底图**（v10）同理是三端契约：页宽恒 `ScratchGeom.PAGE_REF_W = 800` 画布 dp、高按页纵横比、
  **锚点落在画布原点**（`../../../docs/PROTOCOL.md §4.4`）。改一个数三端一起改，否则同一张纸两端写的位置不一样。
- **画板模式的页边不是新坐标系**：页边笔迹仍是**页内笔迹**（归属那一页），只是归一化 `x`
  越出 `0…1`（单位还是页宽的倍数）。所以擦除/框选/图层/落库一律照旧，只有三处要跟着放宽：
  ① 命中（`locate`/`pageLocClamped` 的 `wide` 参数）；② 渲染 clamp（`InkRenderer` 的 `xMargin`，
  **不能靠 clamp 收边**——那会把页外笔迹压成页边一条竖线，该由 canvas clip 裁）；
  ③ 变换（`InkEdit.translated/scaled` 的 `xMargin`，默认 0 = 不出本页）。
  页边宽度**模式2 由 Mac 下发**（`canvas` 0x4B），**模式1 本机从笔迹算**（`CanvasMargin`）。
- **双指与防误触（2026-09-27，`shared/TouchGuard.kt`，页内与草稿纸/画板两处画布共用）**：
  · 捏合**按帧增量**算缩放，由 `PinchSplit` 按「指距变化 / 中点位移」连续加权（双指滚动时手指并拢不算缩放）。
  用户否决过「先挪一段再判意图」和百分比死区两种做法（起手不跟手），**别再加起手判定或锁定**。
  · `PenProximity`：笔悬停中 / 刚离开 0.3s 内不认新手指；手指手势进行中笔靠近、笔落下、系统判为手掌
  （`ACTION_CANCEL` / `FLAG_CANCELED`）→ 结束该手势、不甩惯性，开始不到 1s 的把画面还原到手指落下之前。
  数据看 logcat `UniReader/Pinch`、`UniReader/Palm`。
  · 手背误触单指滚动「跑好远」三条（09-27 同日，每条一个开关 + 左手书写，`PalmSettings`：本机偏好、两模式共用、
  prefs `palm`，⋯ 里四颗键）：① 误触不甩惯性（<200ms 且划不到 24dp；**不看笔最近用没用过**，那样会挡住写完字的正常快划）；② 写字时暂停单指滚动
  （笔 0.6s 内用过，手指落下那一刻定，双指照常）；③ 按手的位置屏蔽（笔悬停中或离开 0.3s 内（`ZONE_MS`），笔尖书写手一侧下方的**单根**手指不认，区域最远往书写手一侧 220dp、往下 320dp；
  两指落下间隔 <150ms 当主动双指放行，先被挡的那根补回来）。计时起点是笔**离开悬停范围**，不是笔尖离屏；
  09-27 用户嫌久，由 1.5s / 3s（小手恢复 1.5s）收到 0.6s / 1.2s（小手恢复 0.5s）。2026-11-28 ③ 再由 1.2s 收到 0.3s（笔一拿开书写手就空出来了，日志里 474~1182ms 前用过笔的正常手指全被挡；见 `docs/PALM-REJECTION-PLAN.md §7`）。
  · 「系统判为手掌」只认 `FLAG_CANCELED`，光是 ACTION_CANCEL 不算（上层抢手势 / 系统手势也发，当手掌会把正常双指拖动还原掉）。
  · 🔴 **2026-11-28 重做（`../../../docs/PALM-REJECTION-PLAN.md`，用户嫌「死板」）**：Pad 6 的触摸屏芯片 + 小米系统（`MiuiEventBlockerManager`）已经拦住写字时的手掌，
  App 只补漏，判断全在 `PenProximity.fingerVerdict` / `gestureVerdict` / `hoverRejects`：去掉「笔在附近 → 所有手指不认」；② 写字暂停单指改为默认关（新键 `writePause2`）；
  落指时挡 `getSize ≥ 0.05`（`SIZE_PALM`，实测手指 ≤0.043、手掌侧面 ≥0.055；🔴 **只在本机用过笔之后判**（`PalmSettings.penSeen`）——`getSize` 刻度各设备不同，iQOO 15 原始范围 0~31、正常手指 0.26，2026-12-10 0.3.28 在手机上所有手指被挡、滚不动）/ 认下第三根手指（`CLUSTER_N`）/ 书写手那一侧（③，笔悬停中也算）；
  手势中认下的手指 size 涨过阈值 → 作废并退回画面（先跟手、判错再退回，**不加起手判定**）；笔悬停靠近时只作废书写手那一侧的手势。
  `getTouchMajor`、`getPressure` 在这台平板上不能用（换算后 0~1dp / 固定标签值）。书写手自动投票（`PalmSettings.voteHand`），手动切过「左手书写」就按手动。
  每次判定都打 `UniReader/Palm`（落指 / 手势中判为误触 / 左右手投票）。书写手区只在笔悬停中或离开 300ms 内生效，区域 220×320dp 有边界。
  🔴 **笔离开悬停范围后约 460ms 内手指没反应是触摸屏芯片扣的**（`getevent` 实测五次 452~465ms，芯片报出后 App 20ms 就收到），App 改不了；
  驱动节点 `/sys/class/touch/touch_dev/pen_connect_strategy`（=1）可能相关，用户定不去改。
  · 手指此刻能不能用 = 顶栏「小手」键 `fingerState`（默认在右侧「状态」组）：能用正常、不能用变灰，点一下 Toast 说原因。
  每块画布一个 `FingerGate`（被挡下 / 判为误触 / 笔在附近 / 刚写过字），汇总到 `FingerState`（任一块不能用即灰）。
  第一版是画布左下角一行字，被笔编辑器挡住，用户要求改成图标——**别再往画布角上画提示**。
  新加一种挡法要同时给它一个 `Guard` 项（文案 strings `guard_*`），别让手指「没反应又不说为什么」。
  🔴 **凡是把触点挡掉或作废（含笔在写时落下的手指、笔落下 / 靠近时作废手指手势），都要 `fingerGate.show`**，
  一直灰到手全部离屏（UP/CANCEL 里 `release` 放在判误触**之后**）。第一版漏了这几处，用户报「手掌放上去显示能动、实际不能动」。
- **笔侧键长按（2026-11-29，`../../../docs/ANDROID-STANDALONE-PLAN.md §9.12`）**：小米系统（`MiuiStylusShortcutManager`）按住 380ms 截走 PageUp / PageDown，
  只有 `Settings.Secure gb_boosting = 1` 不截 → `shared/StylusGameMode` 在阅读界面前台时置 1、离开改回（要 adb 授 `WRITE_SECURE_SETTINGS`，没授不做事）；
  单击 / 长按判定 `shared/StylusSideKeys`（300ms，两模式共用），长按弹 `PadPanels.showToolPicker` / `showPenPicker`。
  两模式（2026-11-30 用户定，宿主接法共用 `shared/SideKeyGlue`）：单击**按下就切**（`onRevertShort`）；长按 = 倒计时环（`shared/HoldRingView`，画在笔悬停处，游戏模式开着 700ms、没开 300ms），走满先 `restoreTool` 退回再弹选择窗；
  🔴 **笔压在屏幕上时侧键一律不认**（宿主 `dispatchTouchEvent` → `SideKeyGlue.onTouch` 记 `penOnScreen`；倒计时中笔落下 → 长按作废、已做的单击留着）。写字中途切工具接着写那版试过、用户否了。
  🔴 **别让用户把 App 加进「游戏加速」**：它会把触摸屏切成只认手指，笔在硬件层就没信号了；只改 `gb_boosting` 不影响笔。
  代价：`gb_boosting = 1` 时系统写字防误触（`MiuiEventBlockerManager`）关闭。
- **环形选笔盘的长按判据是「位移 + 速度」两道闸**（2026-08-28 用户报「很容易误触」）。
  只看「离落笔点的总位移」挡不住小字：写一个小字全程都在 14dp 半径里打转，停满 1s 盘就凭空弹出来。
  加了滑动窗口内的平均速度（写字必然在动、长按必然不动）。常量在 `PadConst.LP`，
  **与 Mac `AppModel` 的 `holdSpeed*` 是同一套的两份实现**（模式2 的判定跑在 Mac），改一边同步另一边。
  另两条同族的规矩（2026-09-02 修，`../../../docs/TODO.md` 已知 Bug 有完整成因）：
  · **探针坐标锚在落笔那一刻的坐标系里**（`beginProbe` 冻结落点与页宽页高，`probeAt` 把屏幕位移
  折成归一化量，**刻意不 clamp**）。翻页模式下笔拖着页面一起走，按当前页面算的话笔相对页面
  几乎没动 → 判定方把「拖着翻页」当成长按。擦除模式页面不动，两种算法逐值相等。
  · **迟到的 `pressRing on=true` / `radial open=true` 一律丢弃**（`overlayAllowed`，笔不在纸上就不画）。
  这两样只在手势进行中才有意义；它们与 `strokes` 全量镜像共用一条有序 WS 通道，大帧一在飞就会迟到，
  补画出来就是「环凭空冒出来、还不在笔尖」。`false`（撤环/收盘）永远照收——那是清理。
- **笔迹回推有两种，别只处理一种**（2026-08-28，`../../../docs/PROTOCOL.md §4.2`）：`strokes`(0x36) 是**整表替换**，
  `strokesAppend`(0x4C) 是**追加**（payload 逐字节相同，只差 opcode）。Mac 只在收笔那一处发追加帧
  ——全量镜像每收一笔就重发整篇是 O(n²)。对应 `PageCanvasView.setStrokes` / `appendStrokes` 两个入口，
  追加那条**不走**擦除那道整份丢弃闸（追加不会把擦掉的复活），只按 `ackRel` 销账乐观笔。
  草稿纸 / 画板同理（2026-10-07）：`scratchStrokes`(0x3E) 整表替换、`scratchStrokesAppend`(0x5D) 追加，对应
  `PadScratch.applyStrokes` / `appendStrokes`；分页画板的整表**只有平板所在页前后各 3 页**（`../../../docs/PROTOCOL.md §4.8`），不是全篇。
- **`ackRel` 对账：落墨与擦除是两件事，别用同一条判据**（2026-08-28 修，`../../../docs/PROTOCOL.md §4.2`）。
  整份丢弃一份回推快照，只因为它**比本地的擦除旧**（比 `lastEraseRel`）。拿「本端已发出的最后一个
  `seqRel`」去比是错的：ink move 每 8ms 就是一个新序号，连续快写时判据永远为真、快照一份都进不来，
  乐观笔迹只能靠超时撤掉 → 用户看到「上一个字的笔画依次闪烁」。落墨**逐条认领**：每条乐观笔记下自己
  `ink end` 帧的 REL 序号（`UdpSender.sendRel` 同步返回），`ackRel` 追上才销账，没追上的叠在快照之上照画。
  乐观笔迹的兜底撤销判据是「**一份回推都没收到**」而不是「等够久了」——真源哑了才算掉线。
- **页图缓存的额度别拿 `maxMemory()` 算**（2026-08-29 踩过两轮，`../../../docs/HISTORY.md` 同日第一节）。
  **API 26 起 `Bitmap` 像素在 native 堆，不占 Java 堆** → `maxMemory()`（本机 256MB =
  `dalvik.vm.heapgrowthlimit`）跟页图没关系，拿它的 1/3 当预算 = 8GB 的平板上只肯留 85MB
  ＝**一张横屏页图**（2880×4073×4 ≈ 47MB），换篇文档回来必然重下。同理 **`largeHeap` 对页图无用**。
  现在两模式统一走 `PageWidths.cacheBytes(ctx)`＝总内存/20，夹 64…384MB。四条配套规矩：
  ① 换文档**不许清缓存**（键里带 contentHash，两篇文档本就不串；Mac 的 `AppModel.setPadRender`
  也犯过同一个错）；② 低清档/压缩字节这类小格必须是**额外加**的，不能从总额里切
  （第一版从 85MB 里切 32MB 给低清，目标档只剩 53MB 比不改还糟）；③ 额度大了**必须接
  `onTrimMemory`** 主动还——native 内存超支不抛 OOM，是整个进程被 lowmemorykiller 干掉、回来冷启
  （`PadActivity`/`ReaderActivity` 两处已接，注意 `UI_HIDDEN`(20) > `RUNNING_CRITICAL`(15)，
  常量不是单调刻度，判据顺序别写反）；④ 真正兜住「切回刚才那篇」的是**磁盘缓存**
  （`shared/PageDiskCache`，压缩字节一页才 200~600KB，512MB 装上千页）。
  查这类问题先看 `UniReader/PageFetch` 启动那行额度打点，别猜。
- **单写者约束**：工作区没有任何同步/加锁机制，**同一时间只能有一端打开同一个工作区**。
- UI **扁平、原生、不拟物**；颜色只走语义名，别硬编码色值。
- **界面上不许出现大段技术说明**（2026-08-30 用户明确要求）。一件事一句话说完；真要展开的背景
  知识走 `Ui.tip()`（ⓘ + 一行小字，点开才弹细节）。从前那些三四行的灰色长段落（权限说明、
  单写者警告、目录浏览器口径、打不开库的四条成因清单）用户扫一眼就跳过 = 白写；
  要查根因看日志比看弹窗准得多。
- **图标按钮的尺寸只在 `Ui.kt` 改**（`TOUCH`/`ICON`，2026-09-02 用户要求整体收 15% → 41/19，
  条高 `TopBar.BAR_H` 56→48）。这两个数一改**全 App 的图标按钮一起变**（顶栏、草稿纸浮条、
  参考窗、抽屉都走 `Ui.iconButton`）——这正是"整体缩小"的意思，别在某一处单独调。
  40dp 以下就别再往下调了（开始点不准）；`TopBar.reflow` 的排布按 `Ui.TOUCH` 现算，自动跟随。
- **镜像一个带圆弧的图标时，sweep 标志必须跟着翻**（`gen.py` 的 `MIRROR_X`，`undo`/`redo` 那对）：
  镜像把绕行方向也翻了过来，照抄 sweep 会让弧朝反方向鼓出画布（`--check` 会当场报"超出活动区"，
  但报的是结果不是原因，第一次撞上容易去调坐标）。
- **别手写图标 XML**。2026-08 之前 28 个图标是手写的，规格靠人肉复制 → 飘成三种线宽
  （1.6/1.8/2.0）、四种视觉尺寸（`ic_nib` 内容只占 6..18，`ic_lock` 撑到 3..22 差点被裁），
  `ic_ruler` 靠 `<group rotation>` 把矩形甩出画布，`ic_nib`（"切换笔"）画的是水滴、
  `ic_palette`（"纸样"）画的是调色盘。整套已按 `tools/icons/gen.py` 重做，规格只写一次。
  **图标大小以真机/模拟器上的成品为准**：斜置细杆（笔）和只有两笔的角标，按 bbox
  等大时在栏上看着就是小一号——这两个的尺寸是照着截图回调出来的，别按数字"纠正"回去。
- **给已经设过 padding 的 View 换背景，一律走 `Ui.setBackgroundKeepPadding`**，别直接
  `background = …`。`View.setBackground()` 会调 `Drawable.getPadding()`，返回 true 就**拿它
  覆盖 View 自己的 padding**——`InsetDrawable` 就是这种。图标按钮的内容框全靠 13dp padding
  锁在 22dp，框子一变 `FIT_CENTER` 立刻把图标放大；更阴的是取消激活时换上的 `RippleDrawable`
  的 `getPadding()` 返回 false，View **不还原**，胀完就一直胀着。
  2026-08 实测：顶栏尺子点一下 18.5 → 36.0 画布单位（≈1.94 倍），再关掉仍是 34.9，
  于是「点过的键比没点过的大一圈」。查这类问题**别去调图标几何**——先量渲染像素，
  跟 `gen.py --check` 打印的声明值一比，对不上就是别的地方在改缩放。
- **模拟器验证的四个坑**（`../../../docs/ANDROID-STANDALONE-PLAN.md §11.2`，都误判过，别重踩）：
  ① `adb pull` 库要连 `-wal`/`-shm` 一起拉，否则新写入还在 WAL 里、读到的是旧数据；
  ② 按 `uiautomator dump` 出的文本定位点击，别记坐标（最近列表会重排）；
  ③ `input stylus swipe` 的终点只走到全程 ~80%（短行程更夸张），靠日志打实际归一化框来对；
  ④ 长按类手势（环形选笔盘）用分次 `input stylus motionevent`（DOWN → 宿主机 sleep → MOVE → UP），
  swipe 会被判成「在画」而取消长按。手势一律用 `input stylus`（手指在画布里是平移/捏合）。
- **引用目录镜像的笔记路径带 `../` 前缀，文件一律经 `MdNotes.file` 取**（2026-12-01，`../../../docs/MARKDOWN-NOTES-PLAN.md §26`）：
  镜像笔记的身份是 `../NotesMirror/<源 id>/<源内路径>`。拼成 `File(<工作区>/Notes, rel)` 在工作区里**没有 `Notes/` 目录**时打不开
  （内核解析 `Notes/..` 要求 `Notes` 存在），只有服务器镜像、没有内建笔记的工作区就会「点开显示已不在」。另外 Agent 工具按 `Notes/` 的
  canonical 路径做越界检查，镜像路径天然过不去——这正是「Agent 不能改镜像」的保证，别为了让 Agent 读镜像把检查放宽成能写。
- **同步冲突报告的「哪本书 / 哪篇笔记」必须在库还开着时查**（2026-12-01，`local/server/SyncConflicts`）：冲突一记下就把书名 / 路径查好存进
  `sync-conflicts.json`，别存行 id 等看报告时再查——那时这一行可能已被删（「一边删了」那种冲突留下的就是删除），关闭后那一轮也已关库。
  拉取冲突的 `MirrorDiff.Conflict.note` 措辞是离线镜像的（「硬盘上」），服务器同步里别直接显示它，按 `kind` + `kept` 自己说（`SyncConflicts.describe`）。
- **往同步白名单里加新的 `meta` 键，老缓存的基线里没有它**（2026-12-01，`note_sources`）：本机那份会被当成「本机新加」推上去，与服务器现状按「两边都加了」处理
  （`note_sources` 会被合并，把别的设备已取消的目录并回来）；而且旧版拉取跳过白名单外的键、修订号照样往前记，服务器上这一行的改动平板再也拉不到。
  照 `SyncClient` 里 `note_sources` 那组做：没基线不推、拉到就采用、一次都没拉到就从修订号 0 专门拉一遍。合并后写出的 JSON 必须与 Mac `JSONSerialization`
  逐字节一致（键排序、`/` 不转义），别用 `org.json` 写（它转义 `/`、键不排序），否则两端指纹永远对不上、每轮都当成又改了。
- **检查更新的版本号只从附件名来**（2026-12-01，`update/UpdateCheck`）：GitHub release 的 tag 是发包日期 `YYYY-MM-DD-N`，不是版本号；
  附件不叫 `UniReader-android-<versionName>.apk`（比如忘了改名、传成 `app-release.apk`）→ 所有已装的版本都认不出这次更新、也不报错。
  GitHub 匿名接口每个 IP 每小时只给 60 次（超了回 403），所以自动检查「发出请求就记时间」，失败也算查过一次，别改成成功才记。
