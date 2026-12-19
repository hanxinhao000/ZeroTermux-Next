package dev.zerotermux.plugins.region

import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * One reason a link's output does not keep its region's contract, sent back to the program
 * as `data.problems` (protocol 3, error codes): [path] names the value, such as
 * `args.variables.HOME`, and [problem] is a short word for developers.
 */
internal data class RegionProblem(val path: String, val problem: String) {
    fun toJson(): JSONObject = JSONObject().put("path", path).put("problem", problem)
}

/** One top-level field a link changed, with its value before and after as JSON text. */
internal data class RegionFieldChange(val field: String, val before: String, val after: String)

/**
 * Checks [changed] against [original], the arguments a link received, as the contract lets a
 * modify-args link change them: no unknown or missing fields, every value of its type,
 * read-only fields untouched and append-only fields only added to.
 */
internal fun RegionContract.argsProblems(original: JSONObject, changed: JSONObject): List<RegionProblem> =
    recordProblems("args", args, original, changed)

/**
 * Checks a result a link handed back. With [original] (a changed result) the fields'
 * access applies as for arguments; without one (a replacement, or a result given in place of
 * a failed implementation) the value only has to be a whole, well-typed result.
 */
internal fun RegionContract.resultProblems(original: JSONObject?, changed: JSONObject): List<RegionProblem> =
    recordProblems("result", result, original, changed)

/** The top-level [fields] whose values differ between [before] and [after], in field order. */
internal fun changedFields(fields: List<RegionField>, before: JSONObject, after: JSONObject): List<RegionFieldChange> =
    fields.mapNotNull { field ->
        val old = before.valueOf(field.name)
        val new = after.valueOf(field.name)
        if (sameJson(old, new)) null else RegionFieldChange(field.name, traceText(field.type, old), traceText(field.type, new))
    }

/**
 * The reason a cancelling link gave, as the person may see it: trimmed, 1 to 200 characters
 * and free of control characters (protocol 3, 5.8). Null when it breaks those rules, so the
 * host shows its sentence without a reason.
 */
internal fun cancelReason(raw: String?): String? {
    val text = raw?.trim() ?: return null
    if (text.isEmpty() || text.length > MAX_REASON_CHARS) return null
    return text.takeIf { reason -> reason.none(Char::isISOControl) }
}

private const val MAX_REASON_CHARS = 200

private fun recordProblems(
    path: String,
    fields: List<RegionField>,
    original: JSONObject?,
    changed: JSONObject,
): List<RegionProblem> = buildList {
    val known = fields.mapTo(HashSet()) { it.name }
    changed.keys().forEach { key -> if (key !in known) add(RegionProblem("$path.$key", "unknown-field")) }
    for (field in fields) {
        val fieldPath = "$path.${field.name}"
        val value = changed.valueOf(field.name)
        if (value == null) {
            if (field.required) add(RegionProblem(fieldPath, "missing"))
        } else {
            addAll(valueProblems(fieldPath, field.type, value))
        }
        if (original == null) continue
        val before = original.valueOf(field.name)
        when (field.access) {
            RegionFieldAccess.Modifiable -> Unit
            RegionFieldAccess.ReadOnly ->
                if (!sameJson(before, value)) add(RegionProblem(fieldPath, "read-only"))
            RegionFieldAccess.AppendOnly ->
                if (!appendedTo(before, value)) add(RegionProblem(fieldPath, "append-only"))
        }
    }
}

/** Whether [after] keeps everything [before] held: a list's items in front, a map's entries as they were. */
private fun appendedTo(before: Any?, after: Any?): Boolean = when (before) {
    null -> true
    is JSONArray -> after is JSONArray && after.length() >= before.length() &&
        (0 until before.length()).all { sameJson(before.valueAt(it), after.valueAt(it)) }
    is JSONObject -> after is JSONObject &&
        before.keys().asSequence().all { sameJson(before.valueOf(it), after.valueOf(it)) }
    else -> sameJson(before, after)
}

private val BASE64 = Regex("[A-Za-z0-9+/]*={0,2}")

private fun valueProblems(path: String, type: RegionType, value: Any): List<RegionProblem> {
    fun wrong() = listOf(RegionProblem(path, "wrong-type"))
    return when (type) {
        RegionType.Text -> if (value is String) emptyList() else wrong()
        RegionType.Integer -> if (value.isInteger()) emptyList() else wrong()
        RegionType.Flag -> if (value is Boolean) emptyList() else wrong()
        RegionType.Bytes ->
            if (value is String && value.length % 4 == 0 && BASE64.matches(value)) emptyList() else wrong()
        RegionType.Localized -> when {
            value !is JSONObject -> wrong()
            value.keys().asSequence().any { value.opt(it) !is String } -> wrong()
            !value.has("en") -> listOf(RegionProblem("$path.en", "missing"))
            else -> emptyList()
        }
        RegionType.TextMap -> when {
            value !is JSONObject -> wrong()
            else -> value.keys().asSequence().filter { value.opt(it) !is String }
                .map { RegionProblem("$path.$it", "wrong-type") }.toList()
        }
        is RegionType.Choice -> if (value is String && value in type.values) emptyList() else wrong()
        is RegionType.ListOf -> if (value !is JSONArray) {
            wrong()
        } else {
            (0 until value.length()).flatMap { index ->
                val item = value.valueAt(index)
                if (item == null) listOf(RegionProblem("$path.$index", "missing")) else valueProblems("$path.$index", type.item, item)
            }
        }
        is RegionType.Record -> if (value is JSONObject) recordProblems(path, type.fields, null, value) else wrong()
        // The document's own format is checked by its reader (for example the layout check).
        is RegionType.Document -> if (value is JSONObject) emptyList() else wrong()
    }
}

private fun Any.isInteger(): Boolean = when (this) {
    is Int, is Long -> true
    is Double -> this == Math.floor(this) && !isInfinite()
    else -> false
}

/** The value of [name], with JSON null and absence alike as null: optional fields treat both the same. */
private fun JSONObject.valueOf(name: String): Any? = opt(name).takeUnless { it == null || it == JSONObject.NULL }

private fun JSONArray.valueAt(index: Int): Any? = opt(index).takeUnless { it == null || it == JSONObject.NULL }

/** Structural equality of decoded JSON values; numbers compare by value, objects ignore key order. */
internal fun sameJson(a: Any?, b: Any?): Boolean = when {
    a == null || b == null -> a == null && b == null
    a is JSONObject && b is JSONObject -> {
        val keys = a.keys().asSequence().filter { a.valueOf(it) != null }.toSet()
        keys == b.keys().asSequence().filter { b.valueOf(it) != null }.toSet() &&
            keys.all { sameJson(a.valueOf(it), b.valueOf(it)) }
    }
    a is JSONArray && b is JSONArray ->
        a.length() == b.length() && (0 until a.length()).all { sameJson(a.valueAt(it), b.valueAt(it)) }
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    else -> a == b
}

/**
 * How a changed value is kept in a trace: JSON text, except that bytes keep only their
 * length and digest so a trace never stores terminal content (protocol 3, 5.9).
 */
private fun traceText(type: RegionType, value: Any?): String {
    if (value == null) return "null"
    if (type == RegionType.Bytes && value is String) {
        val bytes = Base64.getDecoder().decode(value)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return JSONObject().put("length", bytes.size).put("sha256", digest).toString()
    }
    return if (value is String) JSONObject.quote(value) else value.toString()
}
