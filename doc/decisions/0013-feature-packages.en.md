[中文](0013-feature-packages.md)

# 0013 Split by feature package; split into modules when the runtime core is integrated

Status: Accepted

## Background

All Kotlin files originally lived in a single package; some files wrote storage and interface together, some file names did not match their contents, and `ZeroTermuxApp.kt` approached a thousand lines. Constraints like "pages do not touch backends" existed only in documents, with nothing enforcing them. The repository is about to go public and needs contributors to find code by name and to know immediately when a change crosses a boundary.

## Decision

Split by feature package (`app`, `common`, `environment`, `terminal`, `ssh`, `plugins`, `sync`, `settings`, `repair`), with three layers inside each feature package: pure data types at the package root, `data/` for storage and backends, `ui/` for pages. A Gradle task `checkArchitecture` checks the boundaries between packages: `app` is the top layer, `common` is the bottom layer, and only `app` and the data layer may reference `data/`. CI runs it every time.

Modules are not split for now. When the runtime core is integrated and the real backend interfaces need to be defined, the backend interfaces will be split into separate modules, and module dependencies will replace the `ui/` versus `data/` rules in `checkArchitecture`.

## Rationale

- The benefits of splitting modules cannot be used yet: the source is under ten thousand lines, compile time makes no difference, and there are no external contributors yet, so module-based division boundaries could only be guessed.
- All backends are mock implementations and the interfaces between modules are not defined yet. Splitting now would mean splitting again when the runtime core is integrated.
- Kotlin's `internal` only works between modules; after splitting into packages everything is still visible across packages, so boundaries must be guarded by checks. The checks are only a few text rules and need no new dependencies.
- Feature packages reference each other (`environment` with `plugins`, `settings`, `ssh`), which is fine when split by package. When splitting into modules, tidy them up along the dependency direction; this is a known situation.
- The plugin catalog's data stores resource IDs (`R.string`, `R.drawable`). Splitting modules requires splitting resources or changing the model first, which can only be decided when the real plugin marketplace is integrated. This is a known issue to be handled then.

## Alternatives considered

- Only rename files and split files, still in one package: the constraints remain unguarded.
- Split into multiple modules now (`:core`, `:feature:*`, `:app`): see the reasons above.
- Write architecture rules with detekt or Konsist: requires new dependencies and a test source set, while the rules are only a few.
