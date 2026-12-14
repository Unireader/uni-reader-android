package com.xvan.unireader.shared

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 快速打开认拼音：安卓走系统 ICU 的「Han-Latin」，得和 Mac（`applyingTransform(.mandarinToLatin)`）转出同样的字。
 * 期望值抄自 `../spike/quick-open-vectors.txt` 的 item 行（Mac 算的全拼 / 首字母，规则见 JVM 单测 `QuickOpenMatchTest`）。
 */
class QuickOpenPinyinTest {
    private val cases = listOf(
        Triple("1000题", "1000ti", "1000t"),
        Triple("高等数学同济第七版", "gaodengshuxuetongjidiqiban", "gdsxtjdqb"),
        Triple("27徐涛《核心考案》", "27xutaohexinkaoan", "27xthxka"),
        Triple("27张宇《高数18讲》强化", "27zhangyugaoshu18jiangqianghua", "27zygs18jqh"),
        Triple("27张宇基础30讲概率", "27zhangyujichu30jianggailu", "27zyjc30jgl"),
        Triple("第一章 函数与极限（2026版）", "diyizhanghanshuyujixian2026ban", "dyzhsyjx2026b"),
        Triple("识记知识点", "shijizhishidian", "sjzsd"),
        Triple("数列极限的十二种求法", "shuliejixiandeshierzhongqiufa", "sljxdsezqf"),
        Triple("高数错题板", "gaoshucuotiban", "gsctb"),
        Triple("草稿 3", "caogao3", "cg3"),
        Triple("计算机网络 · 实验", "jisuanjiwangluoshiyan", "jsjwlsy"),
        Triple("TCP 三次握手动画", "tcpsanciwoshoudonghua", "tcpscwsdh"),
        Triple("全部习题", "quanbuxiti", "qbxt"),
        Triple("错题本", "cuotiben", "ctb"),
        Triple("1000题 · 基础篇", "1000tijichupian", "1000tjcp"),
        Triple("第1讲 随机事件与概率", "di1jiangsuijishijianyugailu", "d1jsjsjygl"),
    )

    @Test
    fun pinyinMatchesMac() {
        for ((name, full, initials) in cases) assertEquals(name, full to initials, Pinyin.of(name))
        assertEquals(null, Pinyin.of("Linear Algebra"))
        assertEquals(null, Pinyin.of("Straße notes"))
    }
}
