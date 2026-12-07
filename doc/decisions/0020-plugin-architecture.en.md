[中文](0020-plugin-architecture.md)

# 0020 Plugins change the interface and behavior only through fixed extension points

Status: Accepted

## Background

The plugin marketplace interface is already done (marketplace, details, per-environment install, enable and uninstall), but plugins themselves have no format or runtime yet. The terminal interface is very compact: the top bar has only four places for session switching, AI, paste, and more; if plugins could draw the interface freely, installing a few would fill it up and styles would all differ. On the other hand, "What it changes" on the details page is the developer's declaration, and there must be a way to keep that declaration consistent with what the plugin actually does.

## Decision

### What a plugin is

- A plugin is a `.ztplugin` file (a zip) with a manifest `plugin.json` at its root, plus scripts, data files, and translations.
- A plugin contains no Android code, and the app loads no plugin code. All plugin behavior is done by **scripts running as the user inside an environment**, started through the runtime engine ([0016](0016-termux-proot-runtime.en.md)), with the same permissions as commands a user runs in the terminal.
- The manifest states: identifier, name, version, developer, license, source URL, minimum app version, applicable environments (distributions, Termux environment), extension points used, required execution capabilities (network, modifying files in the environment, background running), and Chinese and English copy.

### Extension points

Plugins can only fill the places the app reserved in advance, and the app displays them with its own components:

| Extension point | Provided by the plugin | How the app displays it | On conflict |
|---|---|---|---|
| Terminal color scheme | Color scheme data | Added to the color scheme options in Settings | User picks one |
| Extra keys | Key layout data | Added to the extra keys layout options | User picks one |
| Terminal action | Name + script, optionally a panel | An item in the "More" menu, run in the current session or open a panel | Listed side by side |
| Panel | Structure description of a form or list (JSON), data provided by a script | Drawn by the app's components as a bottom panel or page | No conflict |
| Environment info row | Script returning one line of text | A row in environment details styled like existing info rows | Listed side by side |
| Runtime | Four scripts: create, start, stop, query status | A new environment type, appearing in create environment and the environment list | No conflict |
| Background task | Script + schedule | Status shown in plugin details, can be stopped | No conflict |

- The terminal top bar is not open to plugins.
- Scripts and the app exchange JSON over standard input and output: the app writes the request (for example, values filled in a panel) to standard input, and the script writes the result to standard output. Each call has a timeout and an output size limit; exceeding them terminates the call and reports truthfully.

### Install, update, and disable

- When installing, choose the environments that use the plugin (the interface already exists). Packages are verified by SHA256, and marketplace entries are signed.
- When updating, if the extension points or execution capabilities used increase, list the additions first; if the user does not agree, keep using the old version.
- "What it changes" on the details page is generated directly from the manifest, with the note "declared by the developer; the plugin runs in the environment as your user". Because plugins can only act through extension points, the interface-side declaration matches reality; the execution side has no sandbox and says so truthfully.
- Repair mode disables all plugins (already implemented).

### Marketplace

- The marketplace catalog is a public git repository: one entry per plugin (manifest, download URL, SHA256, signature). Submitting a plugin means sending a PR to this repository; it goes live once review passes.
- "Verified" only means the developer's identity was checked, not that the plugin is safe; the copy says so.

## Rationale

- With only extension points open, plugin content matches the native interface style, so first-time users cannot tell which parts plugins added; the terminal does not get crowded by installed plugins.
- No plugin code is loaded, avoiding the security problems and store policies of dynamically loading Android code; plugin authors only need to write shell or Python, lowering the barrier.
- Scripts run inside the environment, so plugins can naturally use the environment's packages (for example, the mirror switcher edits apt configuration directly) without the app opening a separate interface for each capability.
- The five existing sample plugins can all be implemented with this set of extension points: extra keys editor (extra keys), terminal color schemes (terminal color schemes), mirror switcher (terminal action + panel), QEMU virtual machines (runtime), scheduled backup (background task + environment info row).

## Alternatives considered

- **Plugins carry Android code (APK or dex)**: can do anything, but security and policy risks are large, plugins can draw the interface freely, and declarations cannot correspond to reality.
- **WebView pages**: more flexible than native components, but style, accessibility, dark mode, and Chinese line breaking would all have to be handled by plugin authors, hard to keep consistent with the native interface.
- **Scripts only, no panels**: simplest to implement, but plugins that need settings (choosing a mirror, backup schedule) would force users to edit config files, violating "first-time users complete tasks without reading instructions".

## Implementation order

1. Manifest format and validation (pure data, with unit tests).
2. Package verification, unpacking, per-environment install and uninstall.
3. Script invocation protocol (based on the runtime engine's launch descriptions, with timeout and output limits).
4. Extension point registration and interface integration: color schemes, extra keys, "More" menu, panels, environment info rows (the interface part is implemented by the interface owner).
5. Marketplace catalog repository format, fetching, and signature verification.
6. Rewrite the five sample plugins as real `.ztplugin` files, as test data and an example for plugin authors.

1, 2, 3, and 5 do not depend on each other and can proceed in parallel; 4 depends on 1 and 3; 6 depends on 1 through 4. The runtime and background-task extension points depend on the runtime core integration being complete and come last.
