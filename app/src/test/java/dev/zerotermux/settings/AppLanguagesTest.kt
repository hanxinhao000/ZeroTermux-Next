package dev.zerotermux.settings

import dev.zerotermux.settings.data.AppLanguages
import org.junit.Assert.assertEquals
import org.junit.Test

/** The display-language check behind the language-switch cover: only a real language change
 * may show it, everything else would leave the cover up with nothing to fade it out. */
class AppLanguagesTest {

    @Test
    fun `an explicit pick shows its own language`() {
        assertEquals("zh", AppLanguages.displayLanguage(AppLanguage.Chinese, "en-US"))
        assertEquals("fr", AppLanguages.displayLanguage(AppLanguage.French, "zh-CN"))
    }

    @Test
    fun `system follows the device language`() {
        assertEquals("en", AppLanguages.displayLanguage(AppLanguage.System, "en-US"))
        assertEquals("zh", AppLanguages.displayLanguage(AppLanguage.System, "zh-Hant"))
    }

    @Test
    fun `a tag reduces to its language so variants do not force a transition`() {
        assertEquals("zh", AppLanguages.languageOf("zh-CN"))
        assertEquals("zh", AppLanguages.languageOf("zh-Hant"))
        assertEquals("", AppLanguages.languageOf(null))
    }
}
