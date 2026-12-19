package dev.zerotermux.plugins.region

/**
 * Names one region: a flow point or a surface the host designed for plugins to take part
 * in, written `domain.action@major` or `domain.object.action@major`, for example
 * `environment.start@1` or `terminal.colorScheme@1`.
 *
 * Segments are lower camel case rather than all lowercase because the regions that carry
 * schema 2 contributions over keep the manifest's own spelling (`colorSchemes` becomes
 * `terminal.colorScheme`), the same way schema 2 hook events read `environment.beforeStart`.
 * [major] changes only when a field is removed or its meaning changes; additions stay
 * inside a major version, so plugins ignore fields they do not know.
 */
internal data class RegionId(val name: String, val major: Int) {
    init {
        require(isValidName(name)) { "invalid region name: $name" }
        require(major in 1..MAX_MAJOR) { "invalid region major version: $major" }
    }

    /** The first segment, which also names the functional area install pages group by. */
    val domain: String get() = name.substringBefore('.')

    override fun toString(): String = "$name@$major"

    companion object {
        private const val MAX_NAME_LENGTH = 48
        private const val MAX_MAJOR = 9999
        private val SEGMENT = Regex("[a-z][a-zA-Z0-9]*")
        private val MAJOR = Regex("[1-9][0-9]{0,3}")

        /** The region [text] names, or null when it does not follow the format. */
        fun parse(text: String): RegionId? {
            val at = text.indexOf('@')
            if (at < 0 || at != text.lastIndexOf('@')) return null
            val name = text.substring(0, at)
            val major = text.substring(at + 1)
            if (!isValidName(name) || !MAJOR.matches(major)) return null
            return RegionId(name, major.toInt())
        }

        private fun isValidName(name: String): Boolean {
            if (name.length > MAX_NAME_LENGTH) return false
            val segments = name.split('.')
            return segments.size in 2..3 && segments.all(SEGMENT::matches)
        }
    }
}
