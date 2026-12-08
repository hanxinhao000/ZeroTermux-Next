package dev.zerotermux.settings

/** Bilingual text carried by the bundled license manifest; other locales read English. */
data class LicenseText(val en: String, val zh: String? = null) {
    fun resolve(chinese: Boolean): String = if (chinese) zh ?: en else en
}

/** One distributed component listed on the open-source licenses page. */
data class LicenseComponent(
    val id: String,
    val name: String,
    val purpose: LicenseText?,
    val license: LicenseText,
    val licenseText: String,
    val source: String?,
    val version: String?,
    val upstream: String?,
    val maven: List<String>,
    val modified: Boolean,
    val modifications: LicenseText?,
)

/** The parsed licenses.json manifest bundled as an asset. */
data class LicenseCatalog(
    val releasePage: String,
    val components: List<LicenseComponent>,
) {
    fun component(id: String): LicenseComponent? = components.firstOrNull { it.id == id }
}
