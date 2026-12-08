[中文](ARCHITECTURE.md)

# Architecture

This document is the repository map of ZeroTermux‑Next: it first explains what each directory and package contains, then how the parts of the code fit together, and finally lists the constraints that changes must not break. For the actual implementation, see the comments in each file.

## Directories

```
README.md            Project home page
AGENTS.md            Working rules for AI tools and contributors
CONTRIBUTING.md      Contribution process
LICENSE              GPL-3.0
.github/             CI workflows, issue and PR templates
doc/
  ARCHITECTURE.md    This document
  design.md          Interface rules and per-page design
  development.md     Build, sample data, and verification
  runtime.md         Runtime core, backup formats, download catalog, plugins
  plugins.md         Plugin development: package structure, plugin.json, script protocol, publishing
  upstreams.md       How upstreams are registered and synced
  icon/              App icon source files
upstream/            One registry file per upstream (source, pinned version, checksums, license)
tools/upstream.py    Checks, updates, verifies upstreams and generates build artifacts
app/                 Android app (currently the only module)
  build.gradle.kts   Build types (debug, demo, release) and the checkArchitecture task
  src/main/
    AndroidManifest.xml
    java/dev/zerotermux/   Kotlin sources, split by feature into packages; see next section
    cpp/                       Native code: the libztpty.so local pseudo-terminal, called from terminal/data/PtyProcess via JNI
    res/                       Copy (values, values-zh), icons, shortcuts, locale config
    assets/                    Open-source license manifest licenses.json and the license texts (licenses/)
gradle/, gradlew     Gradle Wrapper
```

## Packages

The source root package is `dev.zerotermux`, which contains only `MainActivity`. The rest of the code is split by feature; inside each feature package there are three layers:

- **Package root**: pure data types, such as `LinuxEnvironment` and `SshKey`. Both the interface and the data layer can use them.
- **`data/`**: storage, backends, and code that reads and writes files, such as `SshKeyStore` and `SwitchingEnvironmentBackend` (the master switch between the real and mock environment backends).
- **`ui/`**: Composable pages and components. They receive data and callbacks only and do not reference `data/`.

| Package | Contents |
| --- | --- |
| `app` | Composition root (top layer): `ZeroTermuxApp` (page switching and the wiring of each page), `Navigation` (page enum, `AppNavigation` navigation state and back rules, page transitions), `PrototypeViewModel` (holds all backends and storage, terminal session state), `SettingsRoute` (settings and its subpages), `SessionsTab`, `BottomNavigation`, `LanguageTransition`, `AppShortcuts` |
| `common` | Bottom-most shared parts: shared UI components (`CommonUi`), press feedback (`PressFeedback`), Chinese line breaking and text lookup (`TextWrapping`), colors and theme (`Theme`), time constants |
| `environment` | Models for environments and sessions, export manifest format; `data/` backend interface, real and mock implementations, runtime probing, manifest read/write; `ui/` environment names and badges, home page, details, creation, install progress, multi-select bar, confirmation dialogs |
| `terminal` | Terminal page and the termlib surface, `TerminalWorkspace` holding each session's transport and AI, `TerminalAgent` that lets AI operate a session, and the AI bar above the input area; `data/` is the mock shell implementing `TerminalTransport` and the local pseudo-terminal `PtyProcess` (JNI `libztpty.so`) |
| `ai` | AI settings, confirmation modes, models of AI steps and replies; `data/` settings storage, API-key sealing, the real backend (`RealAi`/`AiApi`/`AiHttp`) plus mock AI and connection test; `ui/` settings page, panel for composing a task in the terminal |
| `ssh` | Models for hosts, authentication methods, keys, connect callbacks, and connections; `data/` mock backend for example hosts, the real backend with session hosting (cbssh connections, event-driven auth flow, reconnects), and the key store; `ui/` host rows and edit dialog, authentication, key pages |
| `plugins` | Plugin model, manifest and script protocol types; `data/` plugin catalog and install state, `plugin.json` parsing, `.ztplugin` package checks and installation, script calls; `ui/` marketplace and details. Catalog examples (`Plugin`) and real plugins installed from `.ztplugin` files (`InstalledPlugin`) are two data sets, merged for the UI as `PluginEntry` |
| `catalog` | Item types of the `catalog.json` download catalog shared by plugins and rootfs; `data/` signature verification, parsing, skip reasons, and local cache read/write |
| `sync` | Sync methods and configuration; `data/` local persistence; `ui/` settings page |
| `report` | Problem-report model, assembly and sanitizing, draft types for each failure surface; `data/` local crash-report storage, upload and the crash handler; `ui/` report preview and send page |
| `settings` | Models for appearance, navigation (including the bottom bar tab `Destination`), permissions, and language; `data/` permission reminders, language storage, license manifest and text loading; `ui/` settings home, permissions, about and open-source licenses, debug tools |
| `repair` | Repair mode page |
| `runtime` | Runtime engine launch descriptions (`RootfsEngine`, `LaunchSpec`, `RuntimePaths`, `ChrootOptions`); `data/` PRoot, chroot-ng and ruri launch arguments (ruri runs through su, with a stop command and a /proc/mounts umount check), /proc substitute file contents and bindings; recognition of original ZeroTermux backup packages and ELF architecture detection, verifying and unpacking the Termux bootstrap |

## How the code fits together

```mermaid
flowchart TD
    Activity["MainActivity<br/>the only Activity, receives shortcuts"]
    App["app package<br/>ZeroTermuxApp, AppNavigation, SettingsRoute"]
    VM["PrototypeViewModel<br/>holds all backends and storage, terminal session state"]
    UI["ui packages of each feature<br/>pages and components"]
    Model["package roots of each feature<br/>pure data types"]
    Data["data packages of each feature<br/>backends, storage, file I/O"]
    Common["common package<br/>shared components, theme, line breaking"]
    Prefs[("SharedPreferences and files")]

    Activity --> VM
    Activity --> App
    App --> VM
    App --> UI
    App --> Data
    UI --> Model
    UI --> Common
    VM --> Data
    Data --> Model
    Data --> Prefs
```

**Entry.** `MainActivity` creates the ViewModel, applies the theme and language transition, and hands the state to `ZeroTermuxApp`. Shortcuts from long-pressing the icon also enter here and become a one-shot request in the ViewModel.

**Navigation.** `AppNavigation` keeps the current bottom-bar tab, the open page, and the object the page shows, saved and restored with the Activity. Every page has a fixed previous page (for example, the previous page of key details is the key list); going back returns to the previous page, and the direction of page transitions is also decided by the depth of this chain. No navigation library is used.

**Wiring.** `ZeroTermuxApp` and `SettingsRoute` take state from the ViewModel and pass it to pages; page actions return here through callbacks and then call backends or storage. Operations that read or write files (importing and exporting manifests, reading key file names) are also connected to `data/` functions at this layer.

**Backends.** `EnvironmentBackend` has real and mock implementations, forwarded uniformly by `SwitchingEnvironmentBackend` through the debug tools' "Mock data" switch (off by default); both share the same environment records. Real SSH connections are connected for user hosts (example hosts still go through the mock), the AI assistant's `AiBackends` picks between the real and mock backends on the same switch, and sync is still a mock.

## Constraints

`./gradlew :app:checkArchitecture` checks the first five; CI runs it every time, and failures print the violating location and how to fix it.

1. Only the `app` package, `MainActivity`, and the `data/` packages may reference `data/` packages. Pages, models, and shared code receive the data they need as parameters and expose operations as callbacks; the `app` layer connects to the data layer.
2. `app` is the top layer: except for `MainActivity`, code outside `app` does not reference the `app` package.
3. `common` is the bottom layer: it references no feature package, only itself and resources.
4. Interface text is obtained only through `stringResource` and `pluralStringResource` in `common/TextWrapping.kt`; Compose's same-named functions appear only in that file.
5. `SharedPreferences` appears only in the `data/` packages and `PrototypeViewModel.kt`.
6. Sample data is distinguished by the `example-` prefix or fixed IDs, appears only while the debug tools' "Mock data" master switch is on — off by default and impossible to enable in release builds — is never written into saved data, and leaves no trace after it is turned off.
7. The app has a single Activity (`singleTask`). Since Android 13, switching languages does not recreate the Activity.
8. Terminal colors stay dark under both light and dark themes.
9. Terminal sessions split on whether the environment's files really sit on the device: an environment with files (a Termux environment whose bootstrap package finished installing, an installed rootfs environment) gets a real pty process hosted by the `terminal/data/TerminalSessionService` foreground service; an environment without files has no process to start — the real backend keeps it stopped and reports the environment unsupported on start, and only the mock shell behind sample data pretends otherwise.
10. SSH sessions are hosted by `ssh/data/SshSessionHost`: each session owns one `SshClientSession` and one `SshSessionTransport`, the latter swapping in a new channel on reconnect while staying the same `TerminalTransport` to the interface, so the screen survives; the foreground service's keep-alive count adds local ptys and SSH sessions together.

## Cross-cutting parts

- **Localization.** Copy lives in `res/values` and `res/values-zh`; language settings are in `settings` and `app/LanguageTransition`. Chinese line breaking relies on the tokenizer and word list in `common/TextWrapping`.
- **Theme and motion.** Colors are generated from the selected hue (`common/Theme`), and every color role transitions; page transitions are in `app/Navigation`.
- **Sample data.** Controlled uniformly by the debug tools' "Mock data" master switch, off by default; `PrototypeViewModel.setExamples` applies to all backends and storage at once, and the fault switches only show while it is on.
- **Shortcuts.** Dynamic shortcuts are published with state (`app/AppShortcuts`); repair mode is a static shortcut (`res/xml/shortcuts.xml`).

## Parts that will change

There is a single Gradle module for now, split by package, with the boundaries guarded by `checkArchitecture`. The runtime core (see [runtime.en.md](runtime.en.md)) still lacks sync; when formal backend interfaces are needed, the backend interfaces move into separate modules and module dependencies replace the `ui/` and `data/` rules.

- Not split now: the source is under ten thousand lines and build speed would not change; the sync interface is not settled, so splitting now would mean splitting again when it arrives.
- Kotlin's `internal` only works between modules and packages remain visible to each other, so the boundaries are kept by the check. The check is a few text rules and needs no new dependency.
- Known items for the module split: `environment` references `plugins`, `settings`, and `ssh` and back, and must be sorted by dependency direction; the plugin catalog stores resource IDs, so resources must be split or the model changed first.
- Not adopted: only renaming and splitting files in one package (nothing would guard the constraints); splitting into `:core`, `:feature:*`, `:app` now (see above); detekt or Konsist rules (new dependencies and test source sets for a few rules).
