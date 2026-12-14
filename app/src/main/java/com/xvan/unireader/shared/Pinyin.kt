package com.xvan.unireader.shared

import android.icu.text.Transliterator
import java.text.Normalizer

/**
 * 汉字 → 拼音（快速打开认拼音用，[QuickOpenMatch.pinyin]）。同 Mac `applyingTransform(.mandarinToLatin)` + 去声调：
 * 一个字一个字转（多音字取最常见的读音），系统 ICU 的「Han-Latin」，结果只留小写字母。转过的字记在进程里。
 */
object Pinyin {
    private val han: Transliterator by lazy { Transliterator.getInstance("Han-Latin") }
    private val cache = HashMap<Int, String>()

    @Synchronized
    fun syllable(cp: Int): String = cache.getOrPut(cp) {
        val latin = han.transliterate(String(Character.toChars(cp)))
        Normalizer.normalize(latin, Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
            .lowercase()
            .filter { it in 'a'..'z' }
    }

    /** 名字的（全拼, 首字母）；没有汉字 = null。 */
    fun of(name: String): Pair<String, String>? = QuickOpenMatch.pinyin(name, ::syllable)
}
