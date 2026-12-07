package io.zerotermux.next.settings

import io.zerotermux.next.R

/** The app's own language choice. System follows the device language. */
internal enum class AppLanguage(val tag: String?, val label: Int) {
    System(null, R.string.language_system),
    Chinese("zh-CN", R.string.language_chinese),
    English("en", R.string.language_english),
    French("fr", R.string.language_french),
    Indonesian("id", R.string.language_indonesian),
    Japanese("ja", R.string.language_japanese),
    Korean("ko", R.string.language_korean),
}
