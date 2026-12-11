package com.xvan.unireader.shared

import android.app.Activity
import android.os.Bundle
import android.widget.FrameLayout

/**
 * 界面测试用的空白页面（只在 debug 包里，见 `src/debug/AndroidManifest.xml`）：测试拿它当宿主，往 [host] 里
 * 摆要量的视图（顶栏等），不开工作区、不碰 App 的任何数据。
 */
class ViewTestActivity : Activity() {
    lateinit var host: FrameLayout
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = FrameLayout(this)
        setContentView(host)
    }
}
