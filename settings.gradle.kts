pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "UniReaderPad"
include(":app")
// Markdown 引擎 markdown-engine-native 的安卓库（`../docs/ANDROID-MDCORE-PLAN.md §2.1`）：和 Mac 同一份检出，
// 版本钉在外层 `scripts/build-mdcore.sh` 的 MDCORE_TAG；先在外层跑那个脚本（检出 + 编 libmdcore.so）再编本工程。
// 🔴 别指向 ../../markdown-engine-native 开发目录。
include(":markdown-engine")
project(":markdown-engine").projectDir = file("../build/mdcore/src/android/markdown-engine")
