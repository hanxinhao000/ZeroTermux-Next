package dev.zerotermux.plugins

/**
 * One problem found while reading plugin.json (doc/runtime.md, Plugins). [path] locates the offending
 * value inside the document, for example `contributes.panels[0].schema`; the empty string is
 * the document itself. The install flow shows these to the developer and logs keep them.
 */
internal data class ManifestProblem(val kind: Kind, val path: String) {

    /** What is wrong at [ManifestProblem.path]; detailed enough to pick a message per case. */
    enum class Kind {
        /** plugin.json is not valid JSON. */
        InvalidJson,

        /** The document is valid JSON but not an object. */
        NotObject,

        /** A required key is absent. */
        MissingField,

        /** A key's value has the wrong JSON type. */
        WrongType,

        /** `schema` is present but not the supported version (2). */
        UnsupportedSchema,

        /** The plugin id or a contribution id fails the id format rules. */
        InvalidId,

        /** `version` is not semantic versioning. */
        InvalidVersion,

        /** A required text has no usable `en`. */
        InvalidText,

        /** A required plain-text field such as `license` is empty. */
        EmptyValue,

        /** `source` is not an https URL. */
        InvalidSource,

        /** `capabilities` or a `requires.commands[].packages` key names a value the app does not know. */
        UnknownValue,

        /** A contribution id repeats within its own list. */
        DuplicateId,

        /** A file reference is absolute, escapes the package or is not a plain path. */
        InvalidPath,

        /** A terminal action declares neither `script` nor `panel`. */
        NoAction,

        /** A terminal action declares both `script` and `panel`; only one may run. */
        ConflictingAction,

        /** A terminal action's `panel` is not declared by the same plugin. */
        UnknownPanel,

        /** `everyMinutes` is below the minimum interval. */
        InvalidInterval,
    }
}
