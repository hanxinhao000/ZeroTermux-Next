package io.zerotermux.next.common

import android.icu.text.BreakIterator
import android.icu.util.ULocale
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable

/**
 * Every visible string in the app is read through these functions instead of Compose's own,
 * so Chinese text wraps between words and never splits one (发行版, 未开放). Android only breaks by
 * phrase for Japanese; for Chinese, ICU's dictionary word segmentation finds the words, and a word
 * joiner between the characters of each word removes the break opportunities inside it.
 */
@Composable
@ReadOnlyComposable
internal fun stringResource(@StringRes id: Int): String =
    keepWordsTogether(androidx.compose.ui.res.stringResource(id))

@Composable
@ReadOnlyComposable
internal fun stringResource(@StringRes id: Int, vararg formatArgs: Any): String =
    keepWordsTogether(androidx.compose.ui.res.stringResource(id, *formatArgs))

@Composable
@ReadOnlyComposable
internal fun pluralStringResource(@PluralsRes id: Int, count: Int): String =
    keepWordsTogether(androidx.compose.ui.res.pluralStringResource(id, count))

@Composable
@ReadOnlyComposable
internal fun pluralStringResource(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String =
    keepWordsTogether(androidx.compose.ui.res.pluralStringResource(id, count, *formatArgs))

internal const val WORD_JOINER_CHAR = '⁠'

/** Removes the joiners again before text is stored, used as a file name or put into an editable field. */
internal fun String.plainText(): String = replace(WORD_JOINER_CHAR.toString(), "")

/** Product words the general dictionary splits; each one is kept whole on top of ICU's segmentation. */
private val Glossary = listOf(
    "发行版", "暂未", "软件源", "运行方式", "下载量", "首次配置", "命令行", "原生环境", "安全密钥",
    "扩展按键", "主题颜色", "外观模式", "默认打开页", "环境页", "已运行", "上次使用", "上次连接",
    "配置文件", "中断处", "备份文件", "安装量", "开发者", "测速", "下载目录", "电池优化", "常驻通知", "自启动", "悬浮窗口", "应用信息页", "安装包", "应用更新", "终端界面", "插件",
)

/**
 * Segmentation runs while lists scroll, so it must cost nothing after the first time: results are
 * cached per string, the dictionary-backed iterator is created once, and the glossary patterns are
 * compiled once. Strings come from resources, so the set of distinct inputs stays small.
 */
private val segmented = object : android.util.LruCache<String, String>(1024) {
    override fun create(key: String): String = keepGlossaryTogether(segmentWords(key))
}

internal fun keepWordsTogether(text: String): String =
    if (text.none(::isHan)) text else segmented.get(text)

private val GlossaryPatterns = Glossary.map { term ->
    Regex(term.toList().joinToString("$WORD_JOINER_CHAR?") { Regex.escape(it.toString()) }) to
        term.toList().joinToString(WORD_JOINER_CHAR.toString())
}

private fun keepGlossaryTogether(text: String): String =
    GlossaryPatterns.fold(text) { result, (pattern, joined) ->
        if (pattern.containsMatchIn(result)) pattern.replace(result, joined) else result
    }

private val wordIterator by lazy { BreakIterator.getWordInstance(ULocale.SIMPLIFIED_CHINESE) }

@Synchronized
private fun segmentWords(text: String): String {
    val words = wordIterator
    words.setText(text)
    return buildString(text.length * 2) {
        var start = words.first()
        var end = words.next()
        while (end != BreakIterator.DONE) {
            val word = text.substring(start, end)
            if (word.length > 1 && word.any(::isHan)) {
                word.forEachIndexed { index, char ->
                    if (index > 0) append(WORD_JOINER_CHAR)
                    append(char)
                }
            } else {
                append(word)
            }
            start = end
            end = words.next()
        }
    }
}

private fun isHan(char: Char): Boolean = Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN
