# AGENTS.md — UniReader Android

UniReader 的安卓端：**一个 App 两种模式**（启动页两个标签页，`Launcher.kt`：「本机工作区」= 模式1、
「连接 Mac」= 模式2；2026-09-26 起选哪台 Mac 在启动页上做——连过的 Mac 点一下 / 扫码，经
`PadActivity.start(host, token)` 带参数进去直接开连，不带参数才是旧行为「进去先弹连接设置」；停在哪一页记在本机）。
2026-10-10 起「连接 Mac」页在「连过的 Mac」之上多一组**局域网里的 Mac**（`pad/MacDiscovery`，Bonjour `_unireader._tcp`，契约
`../docs/PROTOCOL.md §8`）：只在这一页显示着、启动页在前台时查找；广播只带配对码指纹，对上了点一下直连，对不上 / 没配过点了去扫码。

- 模式1 独立版（`local/`）：平板本机直接打开工作区 `.unrd`，Pdfium 渲染 + 裸 SQLite 落库，不需要 Mac。
  🔴 **目标是与 macOS 版功能对齐**（用户 2026-09-26 定）：模式1 是独立产品，Mac 上有的功能这里都要有，
  **只有平板上确实做不到的才跳过**（跳过的要在 `../docs/TODO.md` 记一句为什么）。Mac 端每加一个功能，默认模式1 也要跟上

- 模式2 输入板（`pad/`）：连 Mac 当手写输入板/第二屏（二进制线格式 + UDP RT 上行）
- `shared/`：两模式共用的几何 / 输入 / 渲染 / 笔迹算法

## 与主仓库的关系（先读这条）

- 本目录是**独立 git 仓库**，主仓库 `.gitignore` 忽略了 `android` → 安卓改动**在这里单独提交**，
  不会跟 macOS 端的提交混在一起。
- 所以**安卓端自己的规则、结构、坑写在本文件**（`CLAUDE.md` 是它的软链），跟着安卓仓库走；
  主仓库根的 `AGENTS.md` 只留一句引用。**改安卓代码前先读本文件，跨端契约再回上级目录查。**
- 上级目录（主仓库，路径都相对本目录写成 `../`）：
  - `../docs/PROTOCOL.md` — 二进制线格式**唯一契约**，三端字节级一致，改协议先改它
  - `../docs/ANDROID-STANDALONE-PLAN.md` — 模式1 方案（§9 已踩的坑 / §11.1 待真机清单 / §11.2 模拟器能证明什么）
  - `../docs/ANDROID-MODE2-PLAN.md` — 模式2 方案
  - `../docs/OFFLINE-MIRROR-PLAN.md` — 工作区离线镜像（整份复制到本机、离线写笔迹、接回硬盘三方合并）
  - `../docs/SERVER-MODE-PLAN.md` — 连接服务器（独立的 Swift 服务器程序；工作区「从服务器打开 / 上传到服务器」，本机缓存 + 只传改动）
  - `../docs/archive/SCRATCHPAD-ANDROID-HANDOFF.md` — 草稿纸安卓端交接（坐标系 / 存储 / 协议）
  - `../docs/TODO.md`（进行中/待办，第一优先）、`../docs/HISTORY.md`（已完成归档）——安卓条目也在里面
  - `../AGENTS.md` — macOS 端的构建、红线与结构

## 构建与验证

```bash
bash ../scripts/build-mdcore.sh --android   # 先在主仓库检出 Markdown 引擎并编 libmdcore.so（版本钉在 MDCORE_TAG；没改动时几秒）
cd android
./gradlew assembleDebug              # 使用项目 Wrapper（Gradle 9.8.0）
./gradlew test                       # JVM 单测：WireCodecTest / InkEditTest / ScratchGeomTest
./gradlew connectedDebugAndroidTest  # 插桩测试，要设备或模拟器（见下：数据层只能在设备上验）
./pack.sh                            # release 打包；adb 恰好一台设备时顺带安装（--debug / --no-install）
                                     # release 会先自动改 app/build.gradle.kts：versionCode+1、versionName patch+1
                                     # （debug 不动版本号；--no-bump 跳过；升 minor/major 手动改 versionName）

python3 tools/icons/gen.py           # 改图标：改几何 → 重新生成全部 ic_*.xml + 自检
python3 tools/icons/gen.py --check   # 只自检不写盘（bbox / 重心 / 尺寸 / 引用一致性）
python3 tools/icons/gen.py --sheet   # 顺带出 tools/icons/sheet.png 对照大图（要 matplotlib）
```

- **正式包传 GitHub**（2026-10-07 起，用户定）：`./pack.sh` 打出 release 包、提交升版本号、推 `main` 之后，在
  `Unireader/uni-reader-android` 建 release，**tag = `YYYY-MM-DD-N`**（发包当天日期 + 当天第几个包，从 1 数；先
  `git ls-remote --tags origin` 数当天已有几个），附件 apk 改名 `UniReader-android-<versionName>.apk`，
  说明中英各一段、用日常说法（同 Mac 的 `release-notes/`）。Mac 端的 `v<版本>` tag 在另一个仓库，两边互不相干。
  🔴 **附件名格式是 App 内「检查更新」的契约**（`update/UpdateCheck`，2026-12-01）：已装的版本只从附件名里认版本号，不能改；
  说明里中英两段最好用 `<!-- lang:zh -->` / `<!-- lang:en -->` 标记或「中文 / English」标题分开，弹窗按系统语言只显示一段。
- 新克隆先补 `local.properties`（本机文件，不入 git）：`sdk.dir` + `releaseStorePassword` / `releaseKeyPassword`。
- 签名：debug/release **共用同一证书** `~/.keystores/xVanTuring.jks`（alias `key0`），保证两个变体可互相覆盖安装。
- **只打 `arm64-v8a`**（Pdfium 是 native 库，多 ABI 会把 APK 撑几十 MB）→ **x86_64 模拟器装不上**，是刻意取舍。
- `io.legere:pdfiumandroid` 锁在 **2.0.1**，别随手升：AGP 9.2.0 内置的 Kotlin 编译器是 2.2.0、最多读元数据 2.3.0，
  而 2.0.2+ 是 Kotlin 2.4 编的 → 整个 `compileDebugKotlin` 直接失败（连 `kotlin.Unit` 都报 incompatible）。
- **Koog（安卓 Agent，`../docs/ANDROID-AGENT-PLAN.md`）锁在 1.3.0**：同 pdfiumandroid，受 AGP 内置 Kotlin 2.2.0 卡着（1.3.0 是 Kotlin 2.3.10 编的、刚好读得了）；
  它是 JVM 17 字节码，本工程 `jvmTarget` 因此是 17。只取 `prompt-executor-openai-client` / `http-client-okhttp` / `agents-tools` 三个，别换成 `koog-agents` 全家桶。
- **数据层的测试只能跑在设备上**：`android.database.sqlite` 在 JVM 单测里是空壳，故 `local/store/` 的用例都在 `androidTest`。
  跑单个类：`./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=<全限定类名>`
  （**不能带 `--offline`**，UTP 的插件要联网解析）。同一台机器经 mDNS 注册两次时 Gradle 会当成两台设备、
  在"第二台"上跑出 0 个用例并以 `Could not load test results` 收场——**看 `app/build/outputs/androidTest-results/`
  里那份非空的 XML 才是真结果**。
- **`LibraryStoreTest`/`ScratchPadStoreTest`/`StoreQueueTest`/`StrokeEchoTest` 依赖真 fixture**：
  它们开的是 `/sdcard/Download/内覆盖.unrd`（Mac 造的真工作区）并要「所有文件访问权限」，
  **换台干净模拟器就必然全红 30 条**（`SQLITE_CANTOPEN … Permission denied`）。
  别把它当成自己改坏了——先 `git stash -u` 跑一遍基线对数，或只跑自己那个类。
  不依赖 fixture 的（`WorkspaceCreateTest`/`MirrorBuilderTest`）一律在 `cacheDir` 里做，随处能跑。
- 依赖已缓存，日常可 `--offline`；**新增依赖时必须去掉 `--offline`**（要联网解析）。
- **连接服务器的端到端**（`ServerSyncE2ETest`，平板经 USB 接着）：主仓库根目录 `bash spike/android-server-e2e.sh`——Mac 上起临时服务器
  （127.0.0.1:18791）+ `adb reverse`，地址 / 配对码经插桩参数传进去；顺带跑 Mac ↔ 安卓互通（`spike/android-server-interop.swift`）。
  不经这个脚本跑时这个类自己跳过（没参数）。
- 装包可以做，**手感/观感一律由用户在真机上测**，别自己截图自证；结论攒进 `../docs/ANDROID-STANDALONE-PLAN.md §11.1`。
- **Markdown 引擎 markdown-engine-native**（2026-12-11 起替换 Markwon，`../docs/ANDROID-MDCORE-PLAN.md`）：`settings.gradle.kts` 把主仓库
  `build/mdcore/src/android/markdown-engine` 当模块 `:markdown-engine` 引用，它的 `libmdcore.so` 由 `../scripts/build-mdcore.sh --android` 编出（不进本仓库）；
  🔴 别指向 `../../markdown-engine-native` 开发目录；minSdk 因它是 31。缺接口找引擎会话，别在 App 里写绕法。
- **本仓库自己的 native 库只有一个 `app/src/main/jniLibs/arm64-v8a/libunireader_embed.so`（语义搜索算查询向量，llama.cpp，`../docs/SEMANTIC-SYNC-PLAN.md §8.2`）**：
  预编译、**提交进仓库**，Gradle 不编 native（没有 `externalNativeBuild`，别加）。改了 `native/embed_jni.cpp` 或要换 llama.cpp 提交 →
  在 Mac 上跑 `native/build-embed.sh`（钉提交号在脚本头，源码拉到主仓库 `build/llama-embed-src`；要 NDK 30.0.16248370 + Homebrew cmake / ninja），
  再 `native/check/pad-check.sh`（平板经 USB 接着：app_process 调这个 .so，与 `/data/local/tmp/embed/llama-embedding` 比余弦，要 > 0.9999）。
  JNI 符号绑在 `local/search/EmbedNative` 的类名与方法签名上（`exports.map` 只导出 `Java_…EmbedNative_*`），挪包 / 改名要一起重编。

## 结构要点（速览）

> 完整版在 **`docs/agents/STRUCTURE.md`**（模块结构全文，唯一维护处；那里 `../../../` = 主仓库根）。
> 改代码前先读它对应条目 + 该模块方案文档（`../docs/` 下）。这里只留每次会话都要用的骨架：

- **两模式 = 一个注入口 + 一层子类**：`shared/PageCanvasView`（连续页流：几何 + 输入 + 渲染，不含「提交给谁」）
  被 `pad/PadView` / `local/LocalCanvasView` 继承；页图来源走 `shared/PageImageSource`
  （`pad/PageFetcher` = HTTP 从 Mac 取 / `local/PdfSource` = 本机 Pdfium）。🔴 `shared/` 一行都不许认识 `WireCodec`。
- **导航三件套共用**：`shared/TopBar` + `shared/ReaderDrawer` + `shared/DocTabsBar`，数据走中立模型 `shared/ReaderNav.kt`；
  两模式的差异只由开关表达，不分叉代码。
- `local/store/` = Mac 定的**跨平台 schema 契约**的 Kotlin 版：写库一律经 `StoreQueue`（单线程独占 `LibraryStore`）；
  建表 / 迁移语句只有 `local/store/Schema.kt` 一处（逐字对应 Mac `LibraryStore.migrate()`）。🔴 schema 是两端共同契约：
  任何一端改结构，另一端同一次一起改、DDL 逐字相同、版本号同步（当前 `Schema.VERSION = 29`）。
- 🔴 **新建任何行的 id 一律大写 UUID**（Mac 按大写 `uuidString` 认）。
- 🔴 **同款算法多份实现，改一边必须同步其余端**（`InkEdit` / `WireCodec` / `NoteBubbleGeom` / `CanvasMargin` / `TocMerge` /
  `MirrorFp` / 划字三件套 / `ScanAlign` / `Exercise` / `SyncWire` / 配对指纹 / `QuickOpenMatch`…，各有跨端向量测试）——全表在 `docs/agents/PITFALLS.md` 开头。
- **模式1 是独立产品、追平 Mac**（用户定）；模式2 是连 Mac 的输入板 / 第二屏。装包可以，手感 / 观感一律用户在真机测。
- UI 是**经典 View、零 Compose**；`res/drawable/ic_*.xml` 全是 `tools/icons/gen.py` 生成物，**不许手改 XML**。
- 目录地图：`shared/`（两模式共用）· `local/`（模式1：`store` / `mirror` / `server` / `agent` / `search` / `web` / `schedule` …）· `pad/`（模式2）· `tools/icons/`。

## 红线与高频坑（速记）

> 完整版在 **`docs/agents/PITFALLS.md`**（全文，唯一维护处）。这里只留最常撞的；改对应模块前必读完整条目：

- **页面尺寸口径必须与 Mac 一致**：CropBox 有效则 CropBox、否则 MediaBox；pdfiumandroid 页框接口不认继承，读不到退 `getPageBoundingBox()`——取错了 Mac 写的笔迹在平板上整体漂移。
- **草稿纸坐标系 = 逻辑点（dp）、原点＝创建点、可负无界**；橡皮半径 `eraserRefWidth = 800` 三端同一个数；页面底图页宽恒 `PAGE_REF_W = 800`、锚点落在画布原点——改一个数三端一起改。
- **画板页边不是新坐标系**：页边笔迹仍是页内笔迹（归一化 x 越出 0…1），只有命中 / 渲染 clamp / 变换三处放宽。
- **单写者约束**：工作区没有任何同步 / 加锁机制，同一时间只能有一端打开同一个工作区。
- UI 扁平、原生、不拟物，颜色只走语义名；**界面上不许出现大段技术说明**（一件事一句话，展开走 `Ui.tip()`）。
- **图标按钮尺寸只在 `Ui.kt` 改**（`TOUCH`/`ICON`，全 App 一起变）；换背景一律走 `Ui.setBackgroundKeepPadding`（`View.setBackground()` 会拿 Drawable 的 padding 覆盖 View 自己的）。
- **页图缓存额度别拿 `maxMemory()` 算**（API 26 起 Bitmap 像素在 native 堆）：统一走 `PageWidths.cacheBytes`＝总内存/20，配套四条（换文档不清缓存 / 小格额外加 / 接 `onTrimMemory` / 磁盘缓存兜底）。
- **笔迹回推两种都要处理**（整表替换 vs 追加，别只处理一种）；`ackRel` 对账里落墨与擦除是两条判据。
- 🔴 大写 UUID、schema 两端共同契约、同款算法多份实现——见上面「结构要点（速览）」。
- 双指 / 防误触 / 笔侧键 / 环形选笔盘长按的规矩与常数、**模拟器验证四个坑**：全在 `docs/agents/PITFALLS.md`，改 `TouchGuard` / `PenProximity` / `StylusSideKeys` / 长按判定、或用模拟器验证前必读。

