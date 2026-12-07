[中文](AGENTS.md)

# AGENTS.md

This file is for AI coding tools working on ZeroTermux‑Next; it also applies to human contributors. Read this file and the documents listed below before starting any work.

## The project

ZeroTermux‑Next is a Linux environment manager for Android, redesigned from ZeroTermux. It is currently in the UI prototype stage: the full interface is built with Kotlin, Jetpack Compose, and Material 3, while the runtime core (environments, terminal, SSH, sync) is replaced by a mock backend.

## Required reading

| Document | Contents |
| --- | --- |
| [doc/ARCHITECTURE.en.md](doc/ARCHITECTURE.en.md) | Repository map: directories, module relationships, constraints that must not be broken |
| [doc/design.en.md](doc/design.en.md) | Interface rules: alignment, states, motion, and the design of each page |
| [doc/development.en.md](doc/development.en.md) | Build, sample data, and verification |
| [doc/runtime.en.md](doc/runtime.en.md) | Runtime core: engines, backup formats, the download catalog, plugins, upstream sync |
| [doc/plugins.en.md](doc/plugins.en.md) | Plugin development: package structure, plugin.json, script protocol, publishing |
| [CONTRIBUTING.en.md](CONTRIBUTING.en.md) | Contribution process and PR requirements |

The documents above hold the current rules and their reasons. To change a rule in them, open an issue to discuss it first; once it is accepted, change the document in the same PR.

## Build and verification

```bash
python3 tools/upstream.py prepare
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
```

- `checkArchitecture` checks the constraints listed in `doc/ARCHITECTURE.en.md`; failure messages explain how to fix them.
- `checkNativeAlignment` checks that every packaged `.so` aligns its LOAD segments to 16 KB (required by Android 15 16 KB-page devices); failures list the file, segment, and fix.
- `prepare` generates the runtime core's native libraries (not committed): it unpacks Termux packages and cross-compiles chroot-ng from source. chroot-ng supports arm64 only and needs the Android NDK on the machine; without an NDK, prepare generates everything else and then reports the error separately.
- When syncing upstreams (runtime core dependencies, Termux packages, rootfs images and so on), follow the procedure in [doc/upstreams.en.md](doc/upstreams.en.md).
- Every change must compile, and lint must not add new errors.
- After changing the interface, operate it yourself on an emulator or a real device: go through every option, save, error, and cancel. Check Simplified Chinese and English, light and dark; when the layout changes, also check 150% font size and landscape. Reading the code does not count as verification.
- When adding pages or states, also extend the sample data in the debug tools so every state can be seen.

## Code conventions

- When asked for a new feature, first decide whether the plugin extension points can provide it; if so, suggest a plugin instead of changing the main app. If an extension point is missing, add the extension point rather than building the feature into the main app. See [CONTRIBUTING.en.md](CONTRIBUTING.en.md).
- Reuse existing implementations first. Shared titles, icons, info rows, and action rows are in `common/CommonUi.kt`; press feedback is in `common/PressFeedback.kt`. Elements with the same purpose and interaction call the same implementation; when there is a gap, extend the shared component and migrate the affected call sites.
- Put new code in the matching feature package, in three layers: pure data types at the package root, storage and backends in `data/`, pages in `ui/`. Only the `app` package and the data layer may reference `data/`; pages receive the data they need as parameters and expose operations as callbacks; `app` is the top layer and `common` is the bottom layer. See [doc/ARCHITECTURE.en.md](doc/ARCHITECTURE.en.md).
- All text goes through the project's `stringResource` and `pluralStringResource` (`common/TextWrapping.kt`) so Chinese can break lines by word. Join multiple pieces of information with `facts()`; wrap names embedded in sentences with `keepTogether()`.
- Write new copy into both `res/values/strings.xml` and `res/values-zh/strings.xml`, keeping format arguments identical.
- Every state change needs a transition: page enter and exit, list insertions and removals, button and state replacement, theme switching. Use existing constants such as `SHORT_UI_TRANSITION_MS` for durations.
- Add complexity only for needs that actually exist. Do not write fallback chains or keep superseded old paths; fix the root cause, and search for similar problems and fix them together.
- Comments explain "why", not what the code does.

## Interface and copy

- A first-time user must be able to complete the main tasks without reading instructions. Operations that cannot be performed must not appear; do not patch design gaps with hint sentences.
- Copy uses formal, plain written language: labels are nouns, buttons are verb phrases, one term per meaning, and error codes and internal identifiers are never exposed. No exclamation marks, em dashes, emoji, or empty words such as "easy", "smart", "seamless", or "all-in-one".
- When text does not fit, move the whole item to the next line; never split a word across two lines.

## Commits

- When changing a document, update the other language's version in the same commit; see "Text and languages" in [design.en.md](doc/design.en.md).
- One commit does one thing; check the staged files before committing and include only the changes that thing needs.
- Do not commit build artifacts, `local.properties`, keys, or personal temporary files.
- Do not change the application ID, signing configuration, or license; explain the reason in an issue before adding dependencies.
- AI may do the work, but the person submitting the PR must have verified it personally and is responsible for the changes.
