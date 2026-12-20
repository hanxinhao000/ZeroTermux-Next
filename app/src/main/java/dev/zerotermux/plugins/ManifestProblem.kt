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

        /** The plugin id, a contribution id or an MCP tool name fails the id format rules. */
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

        /** A contribution id repeats within its own list, or a page id repeats a panel id. */
        DuplicateId,

        /** A file reference is absolute, escapes the package or is not a plain path. */
        InvalidPath,

        /** A terminal action declares neither `script` nor `panel`. */
        NoAction,

        /** A terminal action declares both `script` and `panel`; only one may run. */
        ConflictingAction,

        /** A `panel`, `page`, `settings` or action-key reference names no contribution of the same plugin. */
        UnknownPanel,

        /** A `colorSchemes`/`extraKeys` entry does not name exactly one of `file` or `script`. */
        ConflictingSource,

        /** A `kind: "toggle"` terminal action has no `script`; toggling needs one to report and flip state. */
        InvalidToggle,

        /** An `extraKeyAdditions` key is malformed: bad text, or an action key with neither `label` nor `icon`. */
        InvalidKey,

        /** `everyMinutes` is below the minimum interval. */
        InvalidInterval,

        // Schema 3 only: reported by the schema 3 front end, never by the schema 2 parser.

        /** A schema 3 manifest has a key this app version does not know. */
        UnknownKey,

        /** A schema 2 key schema 3 replaced, such as `contributes.hooks`. */
        ReplacedInSchema3,

        /** `minAppVersion` is below the first app version that reads schema 3. */
        MinAppVersionTooLow,

        /** `program: true` or an intercept needs the program, but `contributes.program` is absent. */
        ProgramRequired,

        /** An intercept has neither a script, a static key nor a program to handle it. */
        NoHandler,

        /** An entry gives both `script` and `program: true` (or another handler), or no handler where one is required. */
        ConflictingHandler,

        /** `program: true` together with `run: "session"`. */
        ConflictingRun,

        /** A `program.activation` entry is malformed, repeated, too many, or names an unusable region. */
        InvalidActivation,

        /** An intercept names a region the app does not have. */
        UnknownRegion,

        /** An intercept names a region in a major version the app does not support. */
        UnsupportedRegionVersion,

        /** An intercept's `may` is empty. */
        NoBehaviors,

        /** An intercept's `may` names a behavior the region does not offer. */
        BehaviorNotOffered,

        /** The region or a behavior is experimental and the intercept did not accept it. */
        ExperimentalNotAccepted,

        /** The same region is declared twice. */
        DuplicateRegion,

        /** `phases` is missing, present without a script, or inconsistent with the category or `may`. */
        InvalidPhases,

        /** A script is declared on a streaming or surface region. */
        ScriptNotAllowed,

        /**
         * An `engine` is declared on a region other than the terminal's streams, or on an
         * entry whose `may` cannot rewrite or drop a chunk.
         */
        EngineNotAllowed,

        /** A plugin that runs in the app's engine does not name a GPL-compatible license. */
        LicenseNotGplCompatible,

        /** A static key needs a region declaration that is missing or lacks `modify-result`. */
        RegionNotDeclared,

        /** A declared secret without the `secrets` capability. */
        CapabilityRequired,

        /** A terminal layout entry or document is not drawable. */
        InvalidLayout,

        /** Terminal gesture, keyboard, toolbar or decoration data breaks the terminal rules. */
        InvalidTerminalRule,
    }
}
