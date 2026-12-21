[中文](plugins.md)

# Plugin development

For people writing their first ZeroTermux‑Next plugin. What plugins can do and why they are designed this way are in "Plugins" and "Download site and catalog" in [runtime.en.md](runtime.en.md); this document follows the order of work: what you can build, what goes in the package, how to write `plugin.json`, how scripts answer, how to try it locally, and how to publish. The parsing code in `app/src/main/java/dev/zerotermux/plugins/` is the final authority on every field.

## What you can build

A plugin is a `.ztplugin` file (a zip) with no Android code, and the app loads no plugin code. Everything a plugin does is a script running inside an environment as your user, started through the runtime engine: it has the same permissions as commands you run in the terminal. It can use packages installed in the environment, reach the network, and change files in the environment; in return it gets no extra permissions and no sandbox.

On screen a plugin can only fill twelve fixed extension points, drawn with the app's own components so they look native:

| Extension point | `contributes` key | Plugin provides | How the app shows it |
| --- | --- | --- | --- |
| Terminal colors | `colorSchemes` | Color scheme data file, or a script that generates the data per environment | A color option in Settings; the user picks one |
| Extra keys | `extraKeys` | Key layout data file, or a script that generates the data per environment | An extra keys layout option on the terminal page; the user picks one |
| Key additions | `extraKeyAdditions` | Keys appended to the current layout: text, a script, or opening an interface | At the end of the key row above the terminal input |
| Terminal action | `terminalActions` | A name, an optional icon and a script, or an interface target; can be a toggle | An item in the terminal's "More" menu |
| Environment action | `environmentActions` | A name and a script, or an interface target | A row in the environment details page's plugin group |
| Panel | `panels` | Form or list structure (JSON) and a data script | A bottom panel or page |
| Page | `pages` | A component-tree page (JSON in the package) and a data script | An in-app page, opened from menus, keys or settings |
| Environment info row | `infoRows` | A script returning one line of text | A row on the environment details page |
| Runtime | `runtimes` | Create, start, stop, and status scripts | A new runtime on the creation page, driven by plugin scripts |
| Background task | `backgroundTasks` | A script and an interval | Status on the plugin page, stoppable one by one |
| Service | `services` | A script that stays resident while the environment runs | Status on the environment page, stoppable and restartable per service |
| MCP tool | `mcpTools` | Tool name, description, input schema and a script | A tool MCP clients can call |

Each is described below; every `contributes` entry uses this plugin as the example: `dev.example.mirror`, a mirror switcher.

### Terminal colors `colorSchemes`

One entry per color scheme. `file` and `script` are mutually exclusive: `file` points to a data file inside the package holding a JSON object with the scheme's colors; `script` has the script answer `data.load` to generate the same format per environment (see "Script protocol"), and the app caches the result per environment:

```json
{
  "foreground": "#E4E4EA",
  "background": "#15161B",
  "cursor": "#E4E4EA",
  "ansi": ["#000000", "#E06C75", "…16 colors total…", "#F8F8F2"]
}
```

- `foreground` and `background` are required; `cursor` is optional and follows the foreground when absent.
- `ansi` is required and holds exactly 16 colors in ANSI 0–15 order.
- Every color is written `"#RRGGBB"` or `"#AARRGGBB"` (with alpha); a missing required key, a malformed color, or an `ansi` array that is not 16 long disables that one scheme without affecting the plugin's other contributions.

```json
"colorSchemes": [
  {"id": "slate", "name": {"en": "Slate", "zh": "石板"}, "file": "colors/slate.json"}
]
```

Once the user picks the scheme in Settings, the terminal draws with these colors; the plugin provides no interface.

### Extra keys `extraKeys`

One entry per key layout. `file` and `script` are mutually exclusive, under the same rule as `colorSchemes`: `file` is a data file inside the package — a JSON object `{"rows": [[key, …], …]}` or a bare array of rows `[[key, …], …]`. Each key is the text shown and sent:

```json
{"rows": [["ESC", "TAB", "CTRL"], ["-", "/", "HOME", "↑", "END"]]}
```

- Every key is a non-empty string of at most 64 characters with no control characters; keys are typed as-is, with no escaping.
- At most 5 rows and 14 keys per row; past either, or on any malformed entry, that one layout is disabled.
- Keys must be strings. Termux's `{"key": "…", "popup": […]}` object form is not supported: a non-string entry invalidates the whole file instead of showing raw JSON as the key label.

```json
"extraKeys": [
  {"id": "dev-row", "name": {"en": "Dev row", "zh": "开发行"}, "file": "keys/dev.json"}
]
```

Once the user picks the layout on the terminal page, the row above the input shows these keys.

### Key additions `extraKeyAdditions`

Appends keys after whichever layout the user currently picked, without shipping a layout of its own. `keys` is an array of keys, each one shown at the end of the key row in order. Every key has a required `type`:

- `{"type": "text", "text": "sudo -i"}`: sends a piece of text. `text` follows the same rules as keys in a layout file: non-empty after trimming, at most 64 characters, no control characters.
- `{"type": "script", "script": "scripts/op.sh", "label": {"en": "Run op"}, "icon": "play", "run": "session"}`: runs a script (call kind `action`). At least one of `label` (a text object) and `icon` (an app icon name, the list is in "Terminal actions") is required; `run` is optional and follows the same rules as `terminalActions`' `run`.
- `{"type": "page", "page": "dashboard", "label": {"en": "Dashboard"}}`: opens an interface the same plugin declares in `pages` or `panels`; `page` must be an id the same plugin declares, and `label`/`icon` again require at least one.

```json
"extraKeyAdditions": [
  {"id": "ops", "name": {"en": "Ops keys", "zh": "运维键"},
   "keys": [
     {"type": "text", "text": "sudo -i"},
     {"type": "script", "script": "scripts/op.sh", "label": {"en": "Run op"}, "icon": "play"},
     {"type": "page", "page": "dashboard", "icon": "server"}
   ]}
]
```

An addition containing only `text` keys runs no scripts; entries with `script` or `page` keys count as script contributions (the interface a `page` key opens is fed by scripts itself).

### Terminal actions `terminalActions`

An item in the terminal's "More" menu; several entries from the same plugin sit together in the menu. `script` runs inside the environment of the current session (call kind `action`); `panel` opens an interface the same plugin declares in `pages` or `panels`. Give exactly one of the two; `panel` must name an id the same plugin declares — pages and panels share one id namespace (see "Pages"). `run` chooses how the script runs (see "Script protocol"): `"background"` (the default) runs it in the app's background registry, cancellable and unaffected by leaving the page; `"session"` opens a new terminal session in that environment running the script, titled with `title`.

`icon` is optional: pick one of the app's own icons by name — `add`, `ai`, `back`, `build`, `check`, `chevron`, `close`, `cloud-download`, `cloud-upload`, `copy`, `database`, `delete`, `edit`, `expand-more`, `export`, `file-import`, `forum`, `history`, `info`, `key`, `keyboard`, `keyboard-hide`, `layers`, `monitor`, `more-vert`, `open-in-new`, `palette`, `paste`, `play`, `plugins`, `search`, `security-key`, `server`, `settings`, `shield`, `speed`, `stop`, `tab-outline`, `terminal`, `theme-dark`, `theme-light`, `theme-system`, `verified`, `visibility`, `visibility-off`. Plugins carry no images; the interface draws the app's own icons.

`kind` is optional: `"action"` (the default) is an ordinary action; `"toggle"` is a switch whose current state the script reports through an `info` call (see "Script protocol"), and tapping still switches it with an `action` call. A toggle must have `script` — the interface cannot report state.

```json
"terminalActions": [
  {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
  {"id": "flashed", "title": {"en": "Flash firmware", "zh": "刷写固件"},
   "script": "scripts/flash.sh", "run": "session"},
  {"id": "measure", "title": {"en": "Measure mirrors", "zh": "测量镜像"},
   "script": "scripts/measure.sh", "icon": "speed", "kind": "toggle"},
  {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
]
```

### Environment actions `environmentActions`

A row in the environment details page's plugin group, shown only where the plugin applies and the environment can run scripts. It has fewer fields than `terminalActions` — no `icon` or `kind`: `script` runs inside that environment (call kind `action`), `panel` opens an interface the same plugin declares in `pages` or `panels`; give exactly one of the two. `run` is optional — `"background"` (the default) or `"session"` — and decides how the script delivers its result: a background run streams progress and the outcome into the app's operation registry and survives the panel closing, while a session run opens a terminal session in that environment to execute the script.

```json
"environmentActions": [
  {"id": "repair", "title": {"en": "Repair sources", "zh": "修复软件源"}, "script": "scripts/repair.sh"},
  {"id": "mirror", "title": {"en": "Mirror", "zh": "镜像源"}, "panel": "mirrors", "run": "session"}
]
```

Note that `run` on an entry only affects `script` entries; a `panel` entry opens a panel, and how panel submissions run is defined by the protocol.

### Panels `panels`

A form or list the app draws with its own components. `schema` is a JSON file inside the package describing the panel's structure; `script` answers `panel.load` (returning the form's current `values`, the `items` of a list panel, and `options` for choice fields) and `panel.submit` (receiving the `values` the user submitted). `run` affects only `panel.submit`: `"background"` (the default) runs it in the background, `"session"` runs it in a terminal session (which has no reply channel back to the panel); `panel.load` always runs inside its own timeout.

The schema file's format:

```json
{
  "kind": "form",
  "submit": {"en": "Apply", "zh": "应用"},
  "confirm": {"en": "Apply these settings?", "zh": "应用这些设置？"},
  "fields": [
    {"key": "mirror", "label": {"en": "Mirror", "zh": "镜像源"},
     "type": "choice",
     "options": [
       {"value": "tuna", "label": {"en": "TUNA"}},
       {"value": "aliyun", "label": {"en": "Aliyun"}}
     ]},
    {"key": "note", "label": {"en": "Note", "zh": "备注"}, "type": "text"}
  ]
}
```

- `kind`: `"form"` or `"list"`, required. A `form` needs at least one field; a `list` ignores `fields` and shows the `items` `panel.load` returns.
- `submit`: optional; the submit button's label (a text object). The app's default label is used when absent.
- `confirm`: optional; a sentence asking the user to confirm before submitting (a text object). A form asks before submitting; a list asks after a tapped entry and before submitting it, and the text may contain `{title}`, replaced by the tapped entry's title.
- `fields`: the form's field array. Each entry's `key` is the name under `values` on submit — letters, digits, `-`, `_` only, 1–64 characters; `label` is the field's name (a text object, required); `type` is `"text"` (default), `"toggle"`, or `"choice"`.
- A `choice` field's `options` may be omitted: an array of `{"value", "label"}` objects where `value` is the submitted value (a non-empty string) and `label` is the option's display text (a text object). When omitted, `panel.load`'s response supplies them; a panel fails to load when neither place has options.
- A `panel.load` response may carry `options`: `{"<field key>": [{"value", "label"}]}` where `label` is a plain string (not a text object). A `choice` field with a response entry uses the response's options instead of the schema's; fields without one keep the schema's.
- Fields the user never touched still submit their defaults: a text field submits an empty string, a toggle `false`. A `choice` field `panel.load` gives no value starts with nothing selected and the submit button stays unavailable until one is chosen, so the panel shows that there is no current value instead of choosing the first option for the user.
- List entries are objects in `items`: the title is the first non-empty string among `title`, `name`, `label`, `id` (an entry with none is skipped); the subtitle comes from `subtitle`, `summary`, or `description`; the id is the entry's `id` field, defaulting to its index in the array. An entry may carry `"selected": true` to mark the current value; at most one counts. Tapping a list entry submits `values.item` set to that entry's id; submitting a form sends `values` keyed by each field's `key`.

```json
"panels": [
  {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
   "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
]
```

A panel's schema file keeps the format above; the app maps it onto the subset of the component model in "Plugin interface" — form fields become the matching components plus a submit button row, a list becomes a list component — so panels and pages render with the same interface.

### Pages `pages`

A page drawn by the component model in "Plugin interface". `file` is the JSON file inside the package describing the component tree; `script` answers `ui.load` (the current value, options and list items of every component when the page opens) and `ui.event` (a user action: the component's id, the event kind, and the current values of all components); the protocol details are in "Script protocol". `run` affects only `ui.event` submits: `"background"` (the default) runs in the background, `"session"` runs in a terminal session; `ui.load` always runs inside its own timeout.

The page file's format, every component's fields and the actions are covered in "Plugin interface"; component `id`s are the keys in `ui.load`/`ui.event` values and must be unique within a page.

```json
"pages": [
  {"id": "dashboard", "title": {"en": "Mirror dashboard", "zh": "镜像面板"},
   "file": "pages/dashboard.json", "script": "scripts/dashboard.sh", "run": "session"}
]
```

Pages and panels may also carry an optional `info` (a text object): the app shows an info button beside the title that opens this note. Use it for one sentence about the whole page, such as where its data comes from; leave it out when there is nothing to say.

`pages` and `panels` share one id namespace: `terminalActions`, `environmentActions`, `settings`, page keys in key additions and `page` actions inside pages may all point at either, but within one plugin a page id must not equal a panel id.

### Environment info rows `infoRows`

One line of text on the environment details page. `script` answers `info`, and `text` in the response is the line's content. Write only the value; do not repeat the `label`. When a plugin has exactly one info row and one `environmentActions` entry that opens a page or panel in an environment, the two share one row: the action's `title` as its title, the info row's value below it, and tapping it opens the page or panel.

```json
"infoRows": [
  {"id": "mirror", "label": {"en": "Mirror", "zh": "镜像源"}, "script": "scripts/mirror.sh"}
]
```

### Runtimes `runtimes`

A new runtime a plugin provides. Once the plugin is enabled it appears among the runtime options on the environment creation page, labelled with its provider; an environment created with it downloads and unpacks files like any rootfs package, but starting, stopping and status queries are driven by the plugin's four scripts: `create`, `start`, `stop` and `status` map to `runtime.create`, `runtime.start`, `runtime.stop` and `runtime.status`.

- After the environment's files land the app calls `runtime.create` once (the result is recorded in the environment's directory, so it runs only once per environment); every later start calls `runtime.start`, and the script keeps running after answering as the runtime's supervisor — the environment reads Running while that process lives. A `runtime.start` response may carry `command`: sessions opened in the environment afterwards run that command (through `/bin/sh -c` inside the environment's rootfs) instead of a login shell.
- Stopping an environment first calls `runtime.stop` so the script can clean up, then ends the supervisor's process tree. When the supervisor exits on its own the environment returns to stopped.
- At app start the app calls `runtime.status` once per created plugin environment to adopt a runtime that outlived the app (without restarting it), then polls every minute. The script reports `running`, `stopped` or `failed` in the `state` field and the app follows it; a `running` answer may carry `command` too.
- When the plugin is disabled, uninstalled or updated to no longer declare that runtime, the environment keeps its record and shows the runtime as unavailable instead of disappearing; it can start again once the plugin is re-enabled. A plugin-runtime environment cannot switch runtimes in the editor.
- Repair mode runs no plugin scripts: runtimes do not start and background tasks are not scheduled; plugin environments stay stopped.

```json
"runtimes": [
  {"id": "qemu", "name": {"en": "QEMU VM", "zh": "QEMU 虚拟机"},
   "create": "rt/create.sh", "start": "rt/start.sh", "stop": "rt/stop.sh", "status": "rt/status.sh"}
]
```

### Background tasks `backgroundTasks`

A script run on an interval. The app uses the system job scheduler to run `task.run` once in every environment the plugin applies to that can host scripts; `everyMinutes` is the interval in minutes, minimum 15, matching the scheduler's floor. The plugin page lists each task's schedule, last run time and result, with a switch to stop tasks one by one; disabling the plugin stops all of them. A single environment's script call has a 5-minute timeout, and the first environment to report an error decides the run's result; repair mode neither schedules nor runs tasks.

```json
"backgroundTasks": [
  {"id": "check", "title": {"en": "Check mirrors", "zh": "检查镜像"},
   "script": "scripts/check.sh", "everyMinutes": 1440}
]
```

### Services `services`

A process that stays resident while its environment runs, such as a web server or a file sync. Once the environment reaches Running, the app calls `service.start` for every applicable service; after the script answers it keeps running as the service's supervisor until the environment stops, the plugin is disabled or removed, or the script and configuration change. Before the environment stops the app calls `service.stop` to give the script a chance to shut down, then kills the process tree; the script exiting on its own also ends the service, with a non-zero exit counting as a failure. Each service can be stopped and restarted on its own; a failed start or a self-exit is not retried automatically — it waits for a manual restart or the next environment start. Repair mode neither starts nor runs services.

```json
"services": [
  {"id": "web", "name": {"en": "Web server", "zh": "网站服务"},
   "script": "svc/web.sh"}
]
```

`service.start` differs from a one-shot call: standard output is JSON Lines, one complete JSON object per line. The first line carrying `ok` is the response, under the same rules as other calls' responses; the script then keeps running and every later complete JSON line is an event the app keeps reading until the process exits. Event lines printed before the response count too. There are three events:

- `{"status": "..."}`: a one-line status, a non-empty string that replaces the previous one.
- `{"open": "<address>"}`: an openable address that replaces the previous one; the interface asks the user to confirm before opening it.
- `{"progress": 0.4}`: progress from 0 to 1; an explicit `null` means indeterminate.

`open` (allowed on the response and on event lines alike) is filtered first: it must be an address with a valid URI scheme and must not be `intent:`, `file:` or `content:`; every other scheme (`https:`, `vnc:`, a plugin's own) passes. Rejected values are ignored — they never reach the state or the interface.

`service.stop` is an ordinary one-shot call: the app writes the request, waits for the response (30-second cap), then kills the process tree whatever the answer. `service.start` has a 2-minute response deadline. A service's state is one of four: not running, starting, running (with the latest `status` and `open`), or failed (with an error message or exit code).

### MCP tools `mcpTools`

A tool the plugin exposes to MCP clients. `name` is the tool name clients see (letters, digits, `-`, `_`, 1–64 characters); `description` explains it (a text object); `inputSchema` is the JSON Schema object for the tool's arguments, kept verbatim; `script` answers `mcp.call` (protocol details in "Script protocol"); `permission` is required and declares the tier this tool needs: `read` (read-only, no side effects), `operate` (may change things in the environment but cannot delete or change settings), or `delete` (may delete data or change settings — the highest tier).

```json
"mcpTools": [
  {"id": "check", "name": "check_mirror",
   "description": {"en": "Measures one mirror's latency.", "zh": "测量一个镜像的延迟。"},
   "inputSchema": {"type": "object", "properties": {"host": {"type": "string"}}, "required": ["host"]},
   "script": "scripts/mcp.sh", "permission": "read"}
]
```

### Lifecycle hooks `hooks`

Runs a script at key environment or session lifecycle points. Each hook has a 10-second timeout; failures and timeouts never block the environment or session and are recorded in the plugin's run records. Hooks do not run in repair mode. Supported events: `environment.created`, `environment.beforeStart`, `environment.started`, `environment.beforeStop`, and `session.opened`.

```json
"hooks": {
  "environment.started": "scripts/on_started.sh",
  "session.opened": "scripts/on_session.sh"
}
```

### Desktop shortcuts `shortcuts`

Declares entries that can be pinned to the launcher. `target` names an `id` declared in the same plugin's `terminalActions`, `environmentActions`, `panels`, or `pages`; `icon` is optional.

```json
"shortcuts": [
  {"id": "quick-switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "target": "switch", "icon": "speed"}
]
```

### Boot scripts `onBoot`

Scripts run sequentially in applicable environments after the device boots, when enabled by the user on the plugin page and the plugin declares the `background` capability. Skipped in repair mode; results go to run records.

```json
"onBoot": [
  {"id": "warm-cache", "title": {"en": "Warm cache", "zh": "预热缓存"}, "script": "scripts/boot.sh"}
]
```

### Secrets `secrets`

Declares named secrets (API keys, passwords) the plugin asks the user to enter. Values are sealed in the Android Keystore, isolated per plugin, and deleted on uninstall; scripts read them only via the host channel's `secret.get` (`zt_secret`), never via environment variables or logs. People enter each one in the "Secrets" section of the plugin's detail page, where `description` is the row's label, so say which service the secret belongs to.

```json
"secrets": [
  {"name": "api_key", "description": {"en": "API key for remote mirror", "zh": "远程镜像服务的 API 密钥"}}
]
```

### Terminal status `terminalStatus`

A resident script run while a terminal session is open: it emits `{"status": "<text>", "action": "<optional contribution id>"}` JSON lines to show a live status entry below the terminal top bar, and is stopped when the session closes.

```json
"terminalStatus": {
  "script": "scripts/status.sh"
}
```

### Dependencies and exported operations `dependencies` / `exports`

`dependencies` and `exports` are top-level fields in `plugin.json`. A plugin can declare other plugins it requires with a minimum semantic version (`minVersion`); plugins with unmet dependencies are treated as disabled. A dependency plugin can declare public operations in `exports` (`id` and `script`), which dependents may invoke over the host channel (`call` / `zt_call`).

```json
"dependencies": [
  {"id": "dev.example.base", "minVersion": "1.0.0"}
],
"exports": [
  {"id": "ping", "script": "scripts/ping.sh"}
]
```

When a `.ztplugin` is installed, the app re-resolves `dependencies` against the installed plugins and the download-site catalog: dependencies the catalog can supply are downloaded and installed first in dependency order (a dependency's own dependencies come before it), the confirm page shows the progress, and the picked package installs only after they all land. If any dependency fails to download or install, the whole install stops: the picked package is not installed and dependencies already installed stay, since each is a valid plugin on its own. The install is rejected when a dependency cannot be satisfied: the plugin is neither installed nor in the catalog; the catalog version is below `minVersion`; or the dependency chain loops. A dependency already installed at a satisfying version is not downloaded again.

### What you cannot do

- No Android code, no changes to the app's interface itself; the terminal top bar is not open to plugins.
- Scripts only run inside an environment as your user: no permissions independent of the app; in repair mode no plugin runs, see the next section.
- Nothing beyond the extension points: when a feature you want cannot be built, propose adding or extending an extension point in an issue first (see [CONTRIBUTING.en.md](../CONTRIBUTING.en.md)) rather than asking for it in the main app.

## Repair mode

In repair mode no plugin runs: scripts, programs, hooks, interception, layouts, interfaces, background tasks, services and run-on-boot scripts are not called, and plugin runtimes do not start. Color schemes and key layouts a plugin supplies are not loaded, so the terminal uses its defaults. The app therefore runs no plugin code in repair mode, and plugins do not need a repair-mode branch.

If the app exits abnormally twice in a row during startup or plugin-related work, the next launch enters repair mode by itself, and the repair page lists the plugins that may be involved. For entering, leaving and what the repair page offers, see "Long-press icon and repair mode" in [design.en.md](design.en.md); for how the decision is made, see "Plugins" in [runtime.en.md](runtime.en.md).

## Package structure

A `.ztplugin` is a zip package with `plugin.json` at its root; the rest is scripts, data files, and translations. Any zip tool works; the `.ztplugin` suffix is a convention:

```
mirror.ztplugin
├── plugin.json          the manifest, must be at the root
├── scripts/             scripts called by the extension points
│   ├── switch.sh
│   ├── repair.sh
│   ├── mirrors.sh
│   ├── mirror.sh
│   └── check.sh
├── panels/mirrors.json  panel structure
├── pages/dashboard.json page file (if any)
├── rt/                   the four runtime scripts (if any)
└── colors/, keys/        color scheme and key layout data files (if any)
```

The app checks the whole package at install time; any violation rejects it:

- `plugin.json` must sit at the package root; a same-named file in a subdirectory does not count.
- Entry paths are relative to the package root: no absolute paths, `..`, `.` or empty segments, no backslashes; directory entries end with `/`.
- Symbolic link entries are not allowed.
- At most 2000 entries; each file at most 20 MiB unpacked, 50 MiB for all files together (measured in bytes actually unpacked).
- Every file the manifest references (color schemes, key layouts, scripts, panel and page structures) must be in the package; a page file must also pass the component-model validation in "Plugin interface" — any failure rejects the install and the reason names the file, the location, and the problem.

Once installed, a plugin's files live at `<plugin id>/<version>/` in the app's data directory, next to the text files `current` and `previous` naming the current and previous versions; a new version is unpacked into a `.staging-<version>` directory and renamed only when complete, a same-version reinstall moves the old directory aside before swapping, and Unix permission bits (including the execute bit) from the archive are preserved. The old version stays until the new one is confirmed usable: `current` must keep naming it across one app restart before startup cleanup deletes the old directory; rollback is always available and removes the failed version's directory. Each plugin also has a writable data directory, deleted together with the package on uninstall; at startup the app also removes every directory `current`/`previous` do not reference (staging and replaced leftovers, orphaned versions) plus data directories of uninstalled plugins.

After installing, the app removes every write permission bit inside the version directory and records a content hash; every later start checks it again, and a plugin whose files no longer match is treated as turned off, with the reason shown on its details page, until it is installed again. Entries the hash cannot cover, such as symbolic links, count as a mismatch the same way.

## plugin.json

The manifest is a JSON object holding exactly one value: nothing may follow it, and nesting stays under 100 levels. Required fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `schema` | integer | Manifest format version, must be `2`; schema 1 plugins installed by an older app stay listed but disabled, with the details page asking for an update |
| `id` | string | Plugin id: 3 to 100 characters of lowercase letters, digits, `.`, `-`, `_`, with at least one `.`; conventionally reverse-domain, e.g. `dev.example.mirror` |
| `version` | string | Semantic version `major.minor.patch`, optionally with `-prerelease` and `+build` metadata; the app uses it to detect updates |
| `minAppVersion` | integer | Lowest app versionCode the plugin works with (the current release is 1) |
| `name` | text object | Plugin name |
| `summary` | text object | One-line summary |
| `description` | text object | Full description on the details page |
| `developer` | string | Developer name, non-empty |
| `license` | string | License, non-empty; an SPDX identifier such as `Apache-2.0`, `MIT`, `GPL-3.0-only`; plugins that use the JS engine must be GPL-3.0 compatible (see "JS intercepts") |
| `source` | string | Source code or homepage URL, must be a full https link |
| `feedback` | string | Optional. Issue tracker or feedback page URL, must be a full https link; the details page shows a feedback row only when present |
| `icon` | string | Optional. Package-relative path to a monochrome SVG icon (such as `icon.svg`); must use `viewBox="0 0 24 24"` and contain only `<path d="…">` elements (optionally with `fill-rule="evenodd"`), with no colors, `<style>`, `<script>`, external references, or other elements, tinted by the app with the theme color; invalid files report specific issues during manifest checks while still allowing installation with the fallback initial; older app versions ignore unknown top-level fields, so `minAppVersion` does not need to be raised |
| `settings` | string | Optional. Id of an interface declared in the plugin's `pages` or `panels`; the plugin page shows a settings entry that opens it in the environment the plugin applies to and was used most recently in — the entry stays hidden when no environment qualifies |
| `environments` | string array | Optional. Systems the plugin applies to: each word is matched against the environment's `/etc/os-release` `ID` and `ID_LIKE` words (e.g. `debian`, `ubuntu`, `fedora`, `arch`, `alpine`, `kali`, `rocky`, `opensuse`, `void`, `openeuler`); the literal `termux` matches the Termux-compatible environment. Words are not limited to the list and matching ignores case; omitted means all environments |
| `capabilities` | string array | Optional. Execution capabilities the scripts need: `network`, `modify-files`, `background`, `modify-environment` (ask to modify the environment itself, confirmed by the user), and phone host capabilities `notify`, `clipboard`, `share`, `open`, `pick-file`, `save-file`, `vibrate`; omitted means none declared |
| `dependencies` | object array | Optional. Other plugins this plugin requires, each with `id` and `minVersion`; cannot name itself or repeat an id |
| `exports` | object array | Optional. Public operations other plugins declaring a dependency on this one may invoke via `call`, each with `id` and `script` |
| `requires` | object | Optional. Prerequisites for running scripts: `root` (boolean; the scripts need root inside the environment, not a rooted phone — the fake root of PRoot and chroot-ng, chroot and plugin runtimes count, Termux does not) and `commands` (array of entries with a `name` command and a `packages` object keyed by package manager `apt`, `apk`, `pkg`, `pacman`, `dnf`, `zypper`, `xbps`, each value the package providing the command). An environment that fails these shows none of the plugin's script contributions |
| `contributes` | object | Optional. Extension point contributions, keyed by the names of the sections under "What you can build" |

A text object maps BCP 47 language tags (such as `en`, `zh`, `zh-Hant`, `fr-CA`) to strings: `en` is required and non-empty, other tags optional; the app picks by the user's language — full tag first, then the language part, then English. `name`, `summary`, `description` and every contribution's `name`, `title`, or `label` are text objects.

`capabilities` are shown to users before install and on updates. Plugin scripts are not sandboxed, so the declaration is an honest statement of what they will do; behavior outside the manifest cannot be constrained by it. Declare only what you really need. Also, every script-driven contribution — script-backed color schemes and key layouts, key additions with script or page keys, and `terminalActions`, `environmentActions`, `panels`, `pages`, `infoRows`, `runtimes`, `backgroundTasks`, `services`, `mcpTools` — adds "runs scripts" to the plugin page's "Impact"; data the app only reads (file-backed color schemes and key layouts, text-only key additions) does not count. In "Impact" the Interface group lists key additions apart from key layouts; the Runs group lists each declared phone ability after network access and the other items (show notifications, read and write the clipboard, share text and files, open addresses, choose files with the system picker, save files with the system dialog, vibrate the phone); key additions and phone abilities an update newly declares are listed under "New in this version" as well.

Common rules for contribution entries: `id` is 1 to 100 characters of lowercase letters, digits, `-`, `_`, unique within its own list; path fields such as `file`, `script`, `schema`, `create` are relative to the package root under the same rules as zip entries. `terminalActions`, `environmentActions` and `pages` entries use `title`, `panels` use `title`, `infoRows` use `label`, and `colorSchemes`, `extraKeys`, `extraKeyAdditions`, `runtimes`, `services` use `name`; an `mcpTools` `name` is the tool name (a string, not a text object) while the user-facing description is `description` (a text object).

`backgroundTasks`' `everyMinutes` is an integer, minimum 15. All four scripts of a `runtimes` entry are required. A `pages` entry requires both `file` and `script`, and `run` follows the same rules as `panels`; `mcpTools` requires `permission`.

A complete example:

```json
{
  "schema": 2,
  "id": "dev.example.mirror",
  "version": "1.2.0",
  "minAppVersion": 1,
  "name": {"en": "Mirror switcher", "zh": "换源助手"},
  "summary": {"en": "Switch package mirrors and show the current one.", "zh": "切换软件源并显示当前源。"},
  "description": {
    "en": "Measures the configured mirrors, switches the package source to a faster one, and shows the current mirror on the environment page.",
    "zh": "测量已配置的镜像，把软件源切换到更快的一个，并在环境页显示当前镜像。"
  },
  "developer": "Example",
  "license": "Apache-2.0",
  "source": "https://github.com/example/mirror",
  "environments": ["debian", "ubuntu"],
  "requires": {"root": false, "commands": [{"name": "curl", "packages": {"apt": "curl", "apk": "curl", "xbps": "curl"}}]},
  "capabilities": ["network", "modify-files"],
  "settings": "mirrors",
  "contributes": {
    "colorSchemes": [
      {"id": "slate", "name": {"en": "Slate", "zh": "石板"}, "file": "colors/slate.json"}
    ],
    "extraKeys": [
      {"id": "dev-row", "name": {"en": "Dev row", "zh": "开发行"}, "file": "keys/dev.json"}
    ],
    "terminalActions": [
      {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
      {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
    ],
    "environmentActions": [
      {"id": "repair", "title": {"en": "Repair sources", "zh": "修复软件源"}, "script": "scripts/repair.sh"}
    ],
    "panels": [
      {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
       "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
    ],
    "infoRows": [
      {"id": "mirror", "label": {"en": "Mirror", "zh": "镜像源"}, "script": "scripts/mirror.sh"}
    ],
    "runtimes": [
      {"id": "qemu", "name": {"en": "QEMU VM", "zh": "QEMU 虚拟机"},
       "create": "rt/create.sh", "start": "rt/start.sh", "stop": "rt/stop.sh", "status": "rt/status.sh"}
    ],
    "backgroundTasks": [
      {"id": "check", "title": {"en": "Check mirrors", "zh": "检查镜像"},
       "script": "scripts/check.sh", "everyMinutes": 1440}
    ]
  }
}
```

Unused `contributes` keys may be omitted; unrecognized fields are ignored, but a wrong required field rejects the whole manifest. A complete example covering every extension point (key additions, pages, MCP tools, script-generated data files, icons and toggles) is at [`doc/schema/examples/plugin-manifest.example.json`](schema/examples/plugin-manifest.example.json); the JSON Schemas (draft 2020-12) for `plugin.json` and page files live in [`doc/schema/`](schema/), and how to hook them into an editor is described at the end of "Plugin interface". The app checks every problem: the interface shows the rejection reason, and the full list (each item's location and kind) goes to the app log (logcat, tag `PluginStore`).

`environments` and `requires` are judged at runtime: environment details, terminal actions, panels and pages, info rows, runtime contributions and background tasks appear only in environments they apply to; missing `requires.commands` are checked and their packages installed by the run flow first. Schema 1 plugins installed by an older app no longer parse: they stay listed, disabled, with the details page asking for an update — uninstall and install the new version.

### Schema 2 is frozen

Schema 2 is supported permanently: a published schema 2 plugin keeps parsing and running unchanged on every later version of the app. Manifest keys, capabilities, page components and events, and script call kinds are neither added to, removed from nor redefined. New abilities go only into a later schema 3 and are never added to schema 2. The unit test `PluginSchemaFreezeTest` hard-codes the current full lists, and adding any item to schema 2 makes it fail.

Reason: plugin authors should not have to republish because the app was updated, and installed plugins should not stop working after an update. A fixed format is what keeps old plugins usable and lets one app parse the old and new formats side by side.

## Plugin interface

A page file contributed through `pages` is a JSON object `{"components": [...]}`: `components` is the array of components shown top to bottom. The app draws these components with its own widgets, matching the native look; the file takes no style fields — colors, fonts, spacing, sizes, images are all impossible to express, and writing one rejects the install. Loading, error, empty and submitting states are built into the components; the page file does not describe them.

Common rules:

- Every component is `{"type": "...", "id": "...", ...}`: `type` is one of the component names below, `id` is the component's key on the page — `ui.load`/`ui.event` values are looked up by it — 1–64 characters of letters, digits, `-`, `_`, unique within the page.
- Every user-facing string is a text object (same rules as `plugin.json`: `en` required).
- Writing `null` for an optional field is the same as omitting it.
- The file allows only the keys listed here: one extra key (a style field included) makes the whole file invalid, and the install is rejected naming the location.

There are 13 component types:

**`heading` section title**

```json
{"type": "heading", "id": "net", "text": {"en": "Network", "zh": "网络"}}
```

A title grouping the rows below it; `text` is required.

**`info` info row**

```json
{"type": "info", "id": "mirror", "label": {"en": "Current mirror"}, "value": {"en": "deb.debian.org"}}
```

A label plus value row; `label` is required, `value` is optional (a static value `ui.load` may override by `id`).

**`action` action row**

```json
{"type": "action", "id": "refresh", "title": {"en": "Re-measure"}, "icon": "speed",
 "action": {"type": "submit"}}
```

A tappable row; `title` is required, `icon` is optional (icon names as in "Terminal actions"), `action` is required and takes one of the four actions below. `value` is optional: a trailing value text (a text object, the static value); `values` in `ui.load`/`ui.event` responses and `{"ui": ...}` updates may override it by `id` — a string or number becomes the trailing text, `false` hides the whole row (for conditional entries, such as "Unreachable mirrors (N)" appearing only when there is something to show). When `action` is `page`, or a `confirm` that ends at `page`, a disclosure chevron is drawn at the row's end automatically.

**`text` text field**

```json
{"type": "text", "id": "host", "label": {"en": "Host"}, "multiline": false,
 "password": false, "placeholder": {"en": "mirror.example.com"}, "value": ""}
```

`label` is required; `multiline` allows line breaks, `password` masks the input (the two cannot both be true); `placeholder` and `value` (the initial text) are optional.

**`number` number field**

```json
{"type": "number", "id": "timeout", "label": {"en": "Timeout (s)"}, "min": 1, "max": 60, "step": 1, "value": 10}
```

`label` is required; `min`, `max`, `step` and `value` are all optional numbers.

**`toggle` switch**

```json
{"type": "toggle", "id": "auto", "label": {"en": "Switch automatically"}, "value": true}
```

`label` is required; `value` is the initial state, defaulting to off.

**`radio` single choice**

```json
{"type": "radio", "id": "proto", "label": {"en": "Protocol"},
 "options": [{"value": "https", "label": {"en": "HTTPS"}}, {"value": "http", "label": {"en": "HTTP"}}],
 "value": "https"}
```

`label` is required; `options` is an array of `{"value", "label"}` objects (`value` a non-empty string, `label` a text object), omittable so `ui.load` can supply them; `value` is the currently selected value.

**`multiselect` multiple choice**

```json
{"type": "multiselect", "id": "distros", "label": {"en": "Distros"},
 "options": [{"value": "debian", "label": {"en": "Debian"}}], "value": ["debian"]}
```

Same fields as `radio`; `value` is an array of selected values.

**`slider` slider**

```json
{"type": "slider", "id": "threshold", "label": {"en": "Threshold"}, "min": 0, "max": 100, "step": 5, "value": 50}
```

`label`, `min` and `max` are required, and `max` must be greater than `min`; `step` must be positive, `value` is optional.

**`list` list**

```json
{"type": "list", "id": "results", "title": {"en": "Measurements"},
 "action": {"type": "confirm", "text": {"en": "Use {title}?"}, "action": {"type": "submit"}}}
```

Rows come from `ui.load` items (the item format is the same as a list panel's `items`); `title` and `action` are optional. `action` runs when a row is tapped; its text may contain `{title}`, replaced by the tapped row's title.

**`buttons` button row**

```json
{"type": "buttons", "id": "row",
 "buttons": [
   {"label": {"en": "Apply"}, "icon": "check", "action": {"type": "submit"}},
   {"label": {"en": "Back"}, "action": {"type": "back"}}]}
```

A row of buttons, at least one; each button requires `label` (a text object) and `action`, `icon` is optional. When the `values` of a `ui.load` or `ui.event` reply or a `{"ui": ...}` update give `false` for its `id`, the whole row is hidden; any other value or none shows it, as with `action` rows (an action that cannot be done does not appear, such as "Use the fastest mirror" when no mirror can be reached).

**`progress` progress**

```json
{"type": "progress", "id": "work", "label": {"en": "Measuring"}, "value": 0.4}
```

Both `label` and `value` (a fraction from 0 to 1; omitted means indeterminate progress) are optional.

**`empty` empty state**

```json
{"type": "empty", "id": "none", "text": {"en": "No measurements yet"}}
```

A placeholder text, `text` required; shown when a page or list has no content.

There are four action objects, shared by `action`, `buttons` and `list.action`:

- `{"type": "submit"}`: submits the page's current component values to the page script (`ui.event`).
- `{"type": "page", "page": "other"}`: opens another interface the same plugin declares in `pages` or `panels`; `page` must be an id the same plugin declares.
- `{"type": "back"}`: goes back to the previous page.
- `{"type": "confirm", "text": {"en": "Sure?"}, "action": {...}}`: asks for confirmation first; `text` may contain `{title}` (replaced by the row title for list-row actions), then runs the inner `action`; `action` may nest another `confirm`.

When a page opens the script receives `ui.load` to fill in values: the response's `values` gives each component's current value (text, number, toggle, options) keyed by `id`, `options` gives dynamic options keyed by `id`, and `items` gives list rows (the same format as a panel). On user actions the script receives `ui.event`: the triggering component's `id`, the event kind, and the current values of every component; the response may update component values, jump the whole page to another page of the same plugin, close the page, or carry modification requests. While a page is open its script may stay running and keep pushing `{"ui": ...}` updates as event lines; the process ends when the page closes. The full request and response fields are in "Script protocol".

A panel's schema file does not write components: the app maps it onto a subset of this component model — form fields become the matching components plus a submit button row, a list becomes a list component — so panels and pages render with the same interface.

JSON Schemas: [`doc/schema/plugin-manifest.schema.json`](schema/plugin-manifest.schema.json) and [`doc/schema/plugin-page.schema.json`](schema/plugin-page.schema.json) (draft 2020-12) correspond one-to-one with the parsing rules above, with examples in [`doc/schema/examples/`](schema/examples/). To hook them into an editor for completion and live validation: in VS Code add two `json.schemas` entries in settings (one for `plugin.json`, one for page JSON files — `fileMatch` for the file-name pattern, `url` for the schema file path); in JetBrains IDEs add two mappings under Settings → Languages & Frameworks → Schemas and DTDs → JSON Schema Mappings.

## Script protocol

Every script call is a process: the app starts it inside the environment as `/bin/sh <script>` (Termux environments use `$PREFIX/bin/sh`), with the script path relative to the plugin root as written in the manifest. The protocol version is `2`.

User-triggered script contributions (terminal actions, panel submits) may declare `"run"` to choose how they run:

- `"background"` (the default): the script runs in the app's background registry — closing the panel or leaving the page does not stop it, and the interface can reattach at any time to watch progress and the result, or cancel. The app sends SIGTERM to every process in the script's session first — including orphans that already left the process tree — and SIGKILL after 10 seconds; the result is recorded as "cancelled", distinct from a failure. If the app process is killed by the system the run ends with it and is not resumed; the registry marks it "interrupted" on the next launch.
- `"session"`: the app opens a new terminal session in that environment running the script, titled with the contribution's `title`; standard input and output are the terminal itself, and the request JSON goes to a temporary file whose path is in the `ZT_REQUEST` environment variable, deleted when the session ends. The user can Ctrl-C; when the script exits the session stays open marked with its exit code.

`panel.load`, `info`, `runtime.*` and `task.run` ignore the `run` field and still run under the timeouts below; their standard output is JSON Lines too, and event lines may appear in calls of any `kind` (a `panel.load` `{"status": "…"}` shows an intermediate state like "measuring 12 mirrors").

### Requests

Standard input is one JSON object, which the app closes after writing; a `session` run writes it to the file `ZT_REQUEST` points at instead:

```json
{
  "protocol": 2,
  "kind": "panel.submit",
  "locale": "zh-CN",
  "environment": {"id": 7, "os": {"id": "ubuntu", "idLike": ["debian"], "versionId": "26.04"}, "runtime": "proot", "root": true},
  "values": {"mirror": "tuna"},
  "terminal": {"colorScheme": {"foreground": "#C9D1D9", "background": "#0D1117", "cursor": "#58A6FF", "ansi": ["#484F58", "#FF7B72", "#3FB950", "#D29922", "#58A6FF", "#BC8CFF", "#39C5CF", "#B1BAC4", "#6E7681", "#FFA198", "#56D364", "#E3B341", "#79C0FF", "#D2A8FF", "#56D4DD", "#F0F6FC"]}, "extraKeys": [["ESC", "TAB", "CTRL", "ALT"], ["-", "/", "HOME", "UP"]], "fontSize": 13},
  "session": {"title": "bash", "environmentId": 7}
}
```

- `protocol`: protocol version, currently `2`.
- `kind`: the call kind: `action`, `panel.load`, `panel.submit`, `info`, `runtime.create`, `runtime.start`, `runtime.stop`, `runtime.status`, `task.run`, `service.start`, `service.stop`, `ui.load`, `ui.event`, `data.load`, `mcp.call`, `hook.environment.created`, `hook.environment.beforeStart`, `hook.environment.started`, `hook.environment.beforeStop`, `hook.session.opened`, `terminalStatus`, or `call`.
- `locale`: the app's current UI language as a BCP 47 tag (e.g. `zh-CN`, `en`, `fr`). Text the script produces itself (`error`, `message`, `text`, an event's `status`, a dynamic option's `label`) is a plain string; the script picks the language by `locale`.
- `environment`: where the script runs. `id` is the app's record number for the environment; `os` is the environment's `/etc/os-release` identity — `id` is `ID` (lowercase, empty when unreadable), `idLike` the `ID_LIKE` words, `versionId` the `VERSION_ID` (null when absent); a Termux environment reports `os.id` as `termux`. `runtime` is the runtime the script was launched through: `proot`, `chroot`, `chroot-ng`, `termux` or `plugin`; `root` tells whether the script runs as root (true for the fake root of PRoot and chroot-ng, chroot and plugin runtimes; false for Termux).
- `values`: the call's argument object: the form values on panel submit, parameters for terminal actions, input for background tasks; `ui.*`, `mcp.call` and `call` are described below; an empty object when unused. Values may be strings, numbers, booleans, null, objects, and arrays.
- `terminal`: the terminal settings in effect when the call was triggered; null for calls with no terminal context (environment pages, plugin details, background tasks). `colorScheme` is the full color scheme data in the `colorSchemes` data-file format (colors as `#RRGGBB` or `#AARRGGBB`); `extraKeys` is the extra-keys layout in the `extraKeys` data-file row format; `fontSize` is the font size in sp; `cursorBlink` (boolean), `scrollbackLines` (integer) and `bellVibrate` (boolean) are included when available. Terminal actions use it to export the `~/.termux` configuration or to build on it.
- `session`: the terminal session that triggered the call; null for calls with no session (environment actions, plugin pages). `title` is the session's title (null when it has none) and `environmentId` the record number of the environment it belongs to.

Branch on `kind`; the same script may receive several kinds (a panel's `script` answers both `panel.load` and `panel.submit`).

So POSIX sh scripts do not have to parse JSON, the app also sets environment variables: `ZT_PROTOCOL=2`, `ZT_KIND`, `ZT_LOCALE`, `ZT_ENV_ID`, `ZT_OS_ID`, `ZT_OS_ID_LIKE` (space-separated), `ZT_OS_VERSION_ID`, `ZT_RUNTIME`, `ZT_ROOT` (`1`/`0`), `ZT_TERMINAL_FONT_SIZE` (empty without a terminal context), `ZT_SESSION` (`1`/`0`), `ZT_SESSION_TITLE` (empty without a session or title), `ZT_SESSION_ENV_ID` (empty without a session); each top-level string, number or boolean in `values` also sets `ZT_VALUE_<key>` (keys allow letters, digits and `_` only; keys containing `-` get no variable). The color scheme and key layout are structured data and appear only in the request JSON's `terminal`.

### Responses and events

Standard output is JSON Lines: one JSON object per line. The line carrying `ok` is the final response and must be the last line; every other line is an event:

```json
{"progress": 0.4}
{"progress": null}
{"status": "Refreshing package lists"}
{"open": "https://example.com/report"}
{"ui": {"values": {"title": "New title"}, "message": "updated"}}
```

- `{"progress": 0.4}`: progress from 0 to 1; `{"progress": null}` means indeterminate.
- `{"status": "…"}`: one line of status, replacing the previous one.
- `{"open": "…"}`: an openable address; the latest one wins, as does `open` on the final response (below).
- `{"ui": {…}}`: a plugin-page update; its fields match a `ui.*` response (see "Interface calls" below). A resident script prints it while its page stays open; a malformed line is ignored and does not fail the call.

Event lines may appear in calls of any `kind`; any output after the response line invalidates the output. The exception is a resident call — `runtime.start`, `service.start`, or the resident form of `ui.*`: its answer is the first line carrying `ok`, after which the script keeps running and later lines are read as events only; the app ends the process when the page or service closes.

The final response is one JSON object:

```json
{"ok": true, "text": "current mirror: mirrors.tuna.tsinghua.edu.cn"}
```

- `ok`: boolean, required. `false` means the script itself judged the call a failure.
- `error`: string; when `ok` is `false`, a sentence for people that the interface shows as is.
- `text`: string; the content of an `info` call.
- `message`: string; an extra note; terminal actions may use it to report completion.
- `values`: object; the form or component values returned by `panel.load` and `ui.*`.
- `items`: array; entries of a list panel; an entry may carry `"selected": true` to mark the current value.
- `options`: object; choice-field options returned by `panel.load`, keyed by field `key` with values of `[{"value", "label"}]` (`label` a plain string), replacing the schema's `options` for that field.
- `command`: string; a `runtime.start` or `runtime.status` response may carry it — sessions opened in that environment afterwards run this command.
- `state`: string; the runtime's state word in a `runtime.status` response; the app recognises `running`, `stopped` and `failed`.
- `open`: string; the final response may carry it — the interface asks the user to confirm, then opens it with the system handler (any scheme such as `https` or `vnc`; `intent:`, `file:` and `content:` are refused).
- `checked`: boolean; an `info` response may carry it — a toggle terminal action shows the switch state from it while its `action` call flips it.
- `apply`: object; requests a terminal-settings change, fields below ("Terminal settings changes"). Any response may carry it; the app shows the change to the user first and writes only what is confirmed.
- `environment`: object; requests a change to the environment the script ran in, fields below ("Environment changes"). Any response may carry it; only a plugin that declared `modify-environment` and applies to that environment may use it — otherwise the whole response is invalid and the refusal is logged.
- `page`: string; a `ui.*` response may carry it — the id of another page of the same plugin to show instead.
- `close`: boolean; a `ui.*` response may carry it — the app closes the page after the response when true.
- `content`: the `mcp.call` result — a string for text, an array or object for a structured result.
- `data`: the `data.load` answer — the data file's content, an array or object in that data file's format.

Use the fields the call needs; a `null` value counts as absent, and a wrongly typed field invalidates the whole response. Print nothing but JSON Lines to standard output: logs and debug output go to standard error, or the output fails to parse. `service.start`, `runtime.start` and the resident form of `ui.*` are resident calls: the answer is the first line carrying `ok`, after which the script keeps running and later lines are read as events only — see "Services" and "Interface calls".

### Timeouts and output limits per call

| `kind` | Timeout |
| --- | --- |
| `info` | 10 seconds |
| `panel.load`, `ui.load`, `data.load` | 30 seconds |
| `action`, `panel.submit` and other user-triggered contributions | none: background runs end by cancellation, session runs by the user |
| `ui.event`, `mcp.call`, `runtime.*`, `task.run` | set by the caller, no default |
| `service.start` | 2-minute response deadline, then the process stays resident |
| `service.stop` | 30 seconds |

Standard output is capped at 256 KB and the process is killed past it; event lines during `service.start`'s residency do not count toward this cap (a single line still does). Standard error keeps only the last 64 KB. Timeout or overflow terminates the process and counts as a failure.

### What the interface shows on failure

- A non-blank `error` in the response is shown.
- Otherwise the interface shows its own text for the failure kind, in the user's language; the script's standard error never reaches the interface. Failure kinds: timeout, output too large, non-zero exit code, standard output not valid JSON, or a response without `ok`; in a persistent call (`runtime.start`, `service.start`) a process that exits after answering counts as an early exit, not invalid JSON. A background run also has two non-failure terminal states — "cancelled" (the user cancelled) and "interrupted" (the app process was killed) — kept apart from failures.
- Standard error keeps only the last 64 KB and goes to the app log (logcat, tag `PluginRuntime`) together with the failure kind and exit code, for troubleshooting.
- A non-zero exit code always fails the call even when the script printed valid JSON: the response is still read and `error` is preferred for display. End normally with exit code 0 and a `{"ok": ...}` object.

### Terminal settings changes (`apply`)

Any response may carry an `apply` object requesting terminal-settings changes. Every field is optional and only the ones given change:

- `colorScheme`: object; the full color scheme in the `colorSchemes` data-file format (`foreground`, `background`, optional `cursor`, sixteen `ansi` colors as `#RRGGBB` or `#AARRGGBB`).
- `extraKeys`: object `{"rows": [[…]]}` or an array of rows, in the `extraKeys` data-file format.
- `fontSize`: integer; the font size in sp, only 8 to 28.

The protocol only parses and validates: a wrongly typed field, a scheme or layout that fails the data-file format, or an out-of-range size invalidates the whole response. Once valid, the app shows the person what would change and writes only what they confirm. Read the current settings from the request's `terminal`; the two are the read and write sides of the same settings.

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null   # request JSON; not needed here
zt_ok_ex "\"apply\":$(zt_apply fontSize=16),\"message\":$(zt_json_string 'done')"
```

### Environment changes (`environment`)

Any response may carry an `environment` object requesting a change to the environment the script ran in. The open items:

- `name`: string; a new display name — an empty string clears the custom name.
- `profile`: string; switch to an existing configuration by id.
- `newProfile`: object; create a new configuration and switch to it; fields are the configuration store's JSON shape (`sharedStorage`, `binds`, `dns`, `fakeRoot`, `isolate`, `memoryLimitMb`, `cpuLimitPercent`, `hostname`, `readOnlyRoot`, all optional). Never together with `profile`.
- `loginShell`: string; the login shell new sessions start, an absolute guest path.

The runtime kind, deletion and export are not open. The app accepts the change only when the plugin declared the `modify-environment` capability and applies to that environment (enabled, and `environments`/`requires` allow it); otherwise the whole response is invalid and the reason is logged. As with `apply`, the app shows the change first and writes only what the person confirms: the dialog lists each name, configuration and login shell that would change with its value before and after, and cancelling changes nothing. A configuration must belong to the environment's runtime and a login shell must be one the runtime offers, otherwise the whole response is invalid. Terminal actions, environment actions, panels, pages, key additions and every other place that receives a response share this one confirmation.

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
# needs the modify-environment capability; the app asks the user first
zt_ok_ex "\"environment\":$(zt_environment name='My Debian'),\"message\":$(zt_json_string 'renamed')"
```

### Interface calls (`ui.load` / `ui.event`)

The app draws a plugin page from the manifest's page model; the script supplies values and answers interactions. `ui.load` runs when the page opens, with page context in `values`; `ui.event` runs when the person performs a `submit` action, with `values` of `{"component": "<component id>", "event": "submit", "values": {…current values of the input components…}}`: `component` is the id of the component that triggered it (a button row, an action row or a list); `event` is always `submit` for now; `values` holds the current values of text, number, toggle, radio, multiselect and slider components, with `null` for an empty number field; a list row adds `"item": "<row id>"`. Both share the same response fields:

- `values`: object; new component values keyed by component id.
- `items`: array; new rows for the lists, replacing the current rows (same shape as `ui.load`).
- `options`: object; new radio and multiselect options keyed by component id, replacing that component's options.
- `page`: string; show another page of the same plugin instead.
- `close`: boolean; the app closes the page after the response when true.
- `apply` / `environment`: change requests as in the two sections above.
- `message`: string; an extra note.

While the page stays open the script may keep running (the resident form, like `service.start`): the answer is the first line carrying `ok`, after which the script keeps printing `{"ui": {…}}` update lines with the same fields as the response; malformed lines are ignored. The app ends the process when the page closes. `ui.event` is a one-shot call whose process exits after answering.

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
request=$(cat)
case "$request" in
  *'"kind":"ui.load"'*)
    zt_ok_ex '"values":{"title":"Hello"}'
    ;;
  *'"kind":"ui.event"'*)
    zt_ui_update values='{"title":"Hi"}' message='updated'
    ;;
esac
```

### Dynamic data and MCP (`data.load` / `mcp.call`)

- `data.load`: supplies data for a dynamic `colorSchemes` / `extraKeys` contribution. `values` carries the contribution context; the response's `data` is the data file's content (an array or object in that data file's format). The app caches the answer per environment and calls again when the plugin version or the environment changes.
- `mcp.call`: answers one MCP tool call; `values` is the tool's input object and the response's `content` is the tool result — a string for text, an array or object for a structured result.
- Toggle menu items: an `info` call answers `{"ok":true,"checked":<bool>}` with the current state; the `action` call flips it.

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
request=$(cat)
case "$request" in
  *'"kind":"data.load"'*)
    zt_data '{"foreground":"#C9D1D9","background":"#0D1117","ansi":["#484F58","#FF7B72","#3FB950","#D29922","#58A6FF","#BC8CFF","#39C5CF","#B1BAC4","#6E7681","#FFA198","#56D364","#E3B341","#79C0FF","#D2A8FF","#56D4DD","#F0F6FC"]}'
    ;;
  *'"kind":"mcp.call"'*)
    zt_content "$(zt_json_string 'tool result text')"
    ;;
esac
```

### Environment variables and directories

Inside the environment, the plugin's files and data directory appear as binds at fixed locations:

| Variable | Meaning |
| --- | --- |
| `ZT_PLUGIN_DIR` | Mount point of the package files; rules below |
| `ZT_PLUGIN_DATA` | Writable data directory for the plugin, deleted on uninstall |
| `ZT_PLUGIN_ID` | The plugin id |
| `ZT_PLUGIN_LIB` | Mount point of the `zt.sh` helper library; see "Script helpers" |
| `ZT_PROTOCOL` | Script protocol version, currently `2` |
| `ZT_KIND` | Call kind, same as the request JSON's `kind` |
| `ZT_LOCALE` | App interface language tag (BCP 47) |
| `ZT_ENV_ID` | Environment record number, same as `environment.id` |
| `ZT_OS_ID` | os-release `ID` (lowercase), empty when unreadable; `termux` in Termux environments |
| `ZT_OS_ID_LIKE` | The `ID_LIKE` words separated by spaces, empty when unreadable |
| `ZT_OS_VERSION_ID` | `VERSION_ID`, empty when absent |
| `ZT_RUNTIME` | Runtime name: `proot`, `chroot`, `chroot-ng`, `termux` or `plugin` |
| `ZT_ROOT` | `1` when running as root, `0` otherwise |
| `ZT_TERMINAL_FONT_SIZE` | Terminal font size in sp; empty without a terminal context |
| `ZT_SESSION` | `1` when a terminal session triggered the call, `0` otherwise |
| `ZT_SESSION_TITLE` | The triggering session's title; empty without a session or a title |
| `ZT_SESSION_ENV_ID` | The record number of the environment the triggering session belongs to; empty without a session |
| `ZT_VALUE_<key>` | A copy of each scalar `values` entry (string, number, boolean) whose key matches `[A-Za-z0-9_]+`; objects and arrays are not exported |
| `ZT_REQUEST` | `run: "session"` only: path of the temporary file holding the request JSON, deleted when the session ends |

`ZT_PLUGIN_DIR` is `/opt/zerotermux/plugins/<plugin id>` in rootfs environments (Debian, Ubuntu and others) and `/data/data/com.termux/files/apps/dev.zerotermux/plugins/<plugin id>` in Termux environments; `ZT_PLUGIN_DATA` is `/var/lib/zerotermux/plugins/<plugin id>` and `/data/data/com.termux/files/apps/dev.zerotermux/data/<plugin id>` respectively. In a Termux environment all the app's mountpoints are under `apps/dev.zerotermux/` (the subdirectories `plugins/`, `data/` and `lib/`, in the environment directory's `files/apps/`), none in `$PREFIX`, so the official `termux-restore` can clear `usr`. A script does not hard-code these paths; it uses the `ZT_PLUGIN_*` variables.

`ZT_PLUGIN_DIR` is the mount point of the package files and is treated as read-only: under chroot-ng and chroot it is a real read-only mount; under PRoot there is no read-only bind, and the environment's default fake root passes permission checks as root, so the removed write bits do not stop writes — a script's changes are caught by the integrity check at the next start and the plugin is turned off. Put anything that must persist in `ZT_PLUGIN_DATA`, which is writable by the plugin and deleted together with it on uninstall. After a plugin update `ZT_PLUGIN_DIR` holds the new version while the data directory is unchanged.

`ZT_PLUGIN_LIB` points at the app's bundled script helper library `zt.sh`: `/opt/zerotermux/lib/zt.sh` in rootfs environments (Debian, Ubuntu and others), `/data/data/com.termux/files/apps/dev.zerotermux/lib/zt.sh` in Termux environments (set for plugin scripts only, not in interactive sessions). It is bound into every environment together with its sessions and plugin scripts; a script sources it once at the top with `. "$ZT_PLUGIN_LIB"` and can then use the helper functions below.

A Termux environment changes no root directory, so `ZT_PLUGIN_DIR` is just an ordinary directory: the plugin's scripts share the app's user and can read and change all of the app's data, including other plugins, settings and the integrity records themselves; a file change that does not also rewrite the records is caught at the next start.

### Script helpers

`zt.sh` uses only POSIX sh and commands busybox also has; the app binds it into every environment and `ZT_PLUGIN_LIB` names it. Each script sources it once at the top:

```sh
. "$ZT_PLUGIN_LIB"
```

| Function | What it does |
| --- | --- |
| `zt_json_string <text>` | Prints `<text>` as a JSON string literal (quotes included), correctly escaping quotes, backslashes, control characters and non-ASCII text |
| `zt_progress <number 0 to 1 or null>` | Prints a `{"progress":<value>}` progress event line; returns 1 with no output when the argument is not a number in 0 to 1 or `null` |
| `zt_status <text>` | Prints a `{"status":"<text>"}` status event line, replacing the previous status |
| `zt_ok [message]` | Prints the final `{"ok":true}` response, with `"message"` when given |
| `zt_fail <error>` | Prints the final `{"ok":false,"error":"<error>"}` response |
| `zt_text <text>` | Prints the info response `{"ok":true,"text":"<text>"}` |
| `zt_open <uri>` | Opens `<uri>` via the host channel (requires `open`) when active, or prints an `{"open":"<uri>"}` event line otherwise |
| `zt_notify <title> <body> [id]` | Posts a notification on the "Plugins" channel via the host channel (requires `notify`); same `id` replaces; fails while the app's notifications are turned off; the plugin page always says notifications are off, and a run in which a `zt_notify` failed for this reason also says so in its result dialog, offering to open system settings (the app does not ask for the notification permission at install time) |
| `zt_clipboard_get` / `zt_clipboard_set <text>` | Reads or writes plain-text clipboard via the host channel (requires `clipboard`) |
| `zt_share <text\|path> [title]` | Shares text or a file under `$ZT_PLUGIN_DATA` via the host channel (requires `share`) |
| `zt_pick_file` | Opens the system file picker, copies the file into `$ZT_PLUGIN_DATA`, and prints its guest path (requires `pick-file`) |
| `zt_save_file <path> [name] [mime]` | Opens the system "save as" picker to write a file under `$ZT_PLUGIN_DATA` (requires `save-file`) |
| `zt_vibrate <ms>` | Vibrates the device for 1–60000 ms via the host channel (requires `vibrate`) |
| `zt_secret <name>` | Reads a stored secret for this plugin via the host channel and prints it to stdout |
| `zt_call <plugin> <operation> [args_json]` | Invokes a public operation exported by a declared dependency plugin via the host channel |
| `zt_pick <locale=text>…` | Prints the text of the first matching locale argument following `ZT_LOCALE`: the full tag, then its language part, then `en`; returns 1 when none matches |
| `zt_apply <key=value>…` | Prints an `apply` object: `colorScheme=`/`extraKeys=` take data-file JSON text, `fontSize=` an integer from 8 to 28; only the parts given appear |
| `zt_environment <key=value>…` | Prints an `environment` object: `name=`/`profile=`/`loginShell=` take plain text, `newProfile=` profile JSON; only the parts given appear |
| `zt_ui_update <key=value>…` | Prints a `{"ui":{…}}` page-update event line: `values=`/`apply=`/`environment=` take JSON, `page=`/`message=` take plain text, `close` emits `true` (`close=false` emits `false`) |
| `zt_ok_ex <members>` | Prints a `{"ok":true,<members>}` response; `<members>` is raw JSON object content such as `'"values":{},"apply":{}'`; an empty argument is the same as `zt_ok` |
| `zt_fail_ex <members>` | Prints a `{"ok":false,<members>}` response, same member rule as `zt_ok_ex` |
| `zt_data <json>` | Prints `{"ok":true,"data":<json>}` — the `data.load` response |
| `zt_content <json>` | Prints `{"ok":true,"content":<json>}` — the `mcp.call` response; wrap text results in `zt_json_string` |
| `zt_checked <true\|false>` | Prints `{"ok":true,"checked":<bool>}` — the `info` response for a toggle menu item |

Progress, status, open and `ui` update lines are events and may appear anywhere before the final response (and after it in a resident call); `zt_ok`, `zt_fail`, `zt_text`, the `*_ex` helpers, `zt_data`, `zt_content` and `zt_checked` each print one complete response line. Each `zt_pick` argument looks like `zh-CN=简体中文`: the part before `=` is a BCP 47 language tag and the part after is the text, which may itself contain `=` and spaces. `zt_apply`, `zt_environment` and `zt_ui_update` take the same `key=value` arguments: a member that is always a string takes plain text (escaped internally), one that is always a number takes an integer, and a JSON member takes JSON text the script already produced — the helpers check the member's shape, never the JSON text's validity, so broken JSON invalidates the whole response.

### Shell example

An environment info row, `scripts/mirror.sh`, showing the configured package mirror:

```sh
#!/bin/sh
# Standard input is the request JSON; only kind == "info" is handled here.
# The kind is extracted by string matching for demonstration only; real plugins
# should parse with jq or python3.
request=$(cat)

case "$request" in
  *'"kind":"info"'*|*'"kind": "info"'*) ;;
  *) printf '%s\n' '{"ok":false,"error":"unsupported call"}'; exit 0 ;;
esac

# First mirror address in the Debian-family apt configuration
# (a deb line or a URIs line in deb822 format)
mirror=$(awk '
  /^deb[ \t]/ { for (i = 2; i <= NF; i++) if ($i ~ /^[a-z]+:/) { print $i; exit } }
  /^URIs:/ { gsub(/,$/, "", $2); print $2; exit }
' /etc/apt/sources.list /etc/apt/sources.list.d/* 2>/dev/null)

if [ -n "$mirror" ]; then
  printf '{"ok":true,"text":"%s"}\n' "$mirror"
else
  printf '%s\n' '{"ok":false,"error":"no debian mirror configured"}'
fi
```

The points: read the request with `cat` first; the response is one JSON object from `printf`; when there is nothing to show, answer `ok:false` with a human sentence instead of crashing.

Parsing JSON does not have to be hand-rolled: use `python3`, `jq`, or similar tools in the environment to read requests and write responses. Note that scripts start through `sh`, so Python needs a shell launcher:

`scripts/mirrors.sh`:

```sh
#!/bin/sh
exec python3 "$ZT_PLUGIN_DIR/scripts/mirrors.py"
```

`scripts/mirrors.py` (answers `panel.load` and `panel.submit`):

```python
#!/usr/bin/env python3
import json
import sys

request = json.load(sys.stdin)
kind = request.get("kind")

if kind == "panel.load":
    # values holds the form's current values; items the list panel's entries
    print(json.dumps({
        "ok": True,
        "values": {"mirror": "https://mirrors.tuna.tsinghua.edu.cn"},
        "items": [{"id": "tuna", "name": "TUNA"}, {"id": "aliyun", "name": "Aliyun"}],
    }))
elif kind == "panel.submit":
    chosen = request.get("values", {}).get("mirror")
    # the real switching logic goes here; on failure ok:false with a human sentence
    print(json.dumps({"ok": True, "message": "switched to " + str(chosen)}))
else:
    print(json.dumps({"ok": False, "error": "unsupported call"}))
```

`exec` lets the Python process inherit standard input and output directly, so the protocol is unchanged. Before using Python or another interpreter, make sure the target environment has it installed (apt on Debian and Ubuntu, pkg on Termux).

## Trying it locally

### Packaging

Zip the plugin directory with any zip tool, with `plugin.json` at the archive root. No `./` prefixes on entry names and no symbolic links. Ship only the files the plugin needs.

### Checking the manifest

The `plugin.json` rules are in the section above; locally you can first confirm the syntax with any JSON tool, then check required fields, values, and paths against the field table. The app checks every problem in the manifest: the interface gives the rejection reason, and the full list is in logcat (tag `PluginStore`). Besides the manifest, color scheme, extra-key and panel schema files are checked against their own formats at install (including updates) time: any failure rejects the whole package, the rejection reason names the file and the kind of data, and for an already installed plugin a broken data file only drops its contribution at runtime.

### Trying scripts

The script protocol is just JSON on standard input and output, so it can be tried by hand on any machine with `sh`, no Android needed:

```sh
printf '%s' '{"protocol":2,"kind":"info","locale":"en","environment":{"id":0,"os":{"id":"debian","idLike":[],"versionId":"12"},"runtime":"proot","root":true},"values":{}}' \
  | ZT_PROTOCOL=2 ZT_KIND=info ZT_LOCALE=en ZT_ENV_ID=0 ZT_OS_ID=debian ZT_OS_ID_LIKE= \
    ZT_OS_VERSION_ID=12 ZT_RUNTIME=proot ZT_ROOT=1 \
    ZT_PLUGIN_DIR=$PWD ZT_PLUGIN_DATA=/tmp/zt-plugin-data ZT_PLUGIN_ID=dev.example.mirror \
  /bin/sh scripts/mirror.sh
```

Point `ZT_PLUGIN_DIR` at the plugin directory and `ZT_PLUGIN_DATA` at a writable directory; inside a real environment the app sets both variables as in the table above.

### Installing into a development build

"Add plugin" in the Plugins tab's top bar shows the "Install from file" card, which opens the system file picker for a `.ztplugin` file. A package that passes every check is unpacked under the app's data directory as `<plugin id>/<version>/` and its detail page opens right away; a bad manifest or package shows the reason it was rejected.

The Plugins tab also lists the plugins the download site's catalog carries: official and community entries carry a tag, and community entries name the sharer and install count. Installing or updating first fetches and verifies the `.ztplugin` through the shared downloader (progress is shown, the download can be cancelled, failures say why), and the verified file goes through the same confirm page as "Install from file"; the environments it applies to are picked there before anything installs. An entry's `runtimes` limit which backends it can be installed on; an installed older version shows as updatable, and an update takes the same flow with the confirm page listing the extension points and execution capabilities the new version adds.

Once installed:

- The detail page enables or disables the plugin, picks the environments it applies to, uninstalls it, and rolls back to the previous version when one is kept.
- `colorSchemes` and `extraKeys` contributions appear under Settings → Terminal as color scheme and extra-keys choices, taking effect in every terminal at once.
- `terminalActions` appear in the terminal's More menu; entries with a panel open it as a bottom sheet, and script results show in a dialog.
- `environmentActions` appear in the environment details page's plugin group; the panel named by `settings` appears as a settings entry on the plugin page, opened in the environment the plugin applies to and was used most recently in.
- `infoRows` appear on the environment details page and run when the page loads.
- Runtimes contributed through `runtimes` appear on the environment creation page; once the plugin is disabled or uninstalled their environments show the runtime as unavailable.
- `backgroundTasks` appear on the plugin page: each task's schedule, last run time and result, with a switch to stop them one by one.
- `shortcuts` appear in the "Entry points" section of the plugin page: one item per entry and applicable environment, which can be shown on the home page (the "Plugin entries" group, where a tap runs it) or added to the launcher; when the plugin is turned off or the environment no longer applies, the home row dims and says why. `onBoot` adds a "Run … on boot" switch per script and environment in the same section, only when the plugin declares `background`.
- `secrets` appear in the "Secrets" section of the plugin page: each row says whether a value is saved and opens a dialog to enter or clear it.
- Panels open from `terminalActions`, `environmentActions`, or `settings`, and are drawn with the app's own form and list components.

Scripts only run in environments whose files are really on the device and whose runtime can host them (Termux, PRoot, chroot-ng, chroot, and plugin-provided runtimes — their sessions and scripts launch through the same PRoot); example environments and SSH sessions never run plugin scripts. To debug a script, run the protocol by hand as above first, then read the failure reason shown in the interface (timeout, too much output, exit code, and unreadable response each have their own message).

## Schema 3 and the program runtime

Schema 3 is the new plugin format. It lets a plugin keep one program resident, take part in several app regions (interception points), and talk to the app with protocol 3. Schema 2 plugins need no changes. This section does not alter the rules in the sections above; it adds the new format.

### Schema 3 and schema 2

Schema 2 is frozen and supported permanently (see "Schema 2 is frozen"). Schema 3 inherits every schema 2 field, required-field rule, validation method, and error report. It differs only in these places:

- It adds the top-level key `intercepts`, and `contributes` gains `program` and `settingsEntries`.
- Most script entries may write `"program": true` to be handled by the resident program instead of `script`.
- `hooks` is no longer accepted; use `intercepts`. Schema 2 `hooks` keep running under their existing rules.
- If any level of the manifest contains a key this version does not know, the whole manifest is rejected with a path (`UnknownKey`). Schema 2 ignores unknown keys; schema 3 does not, so that an older app cannot silently lack features.
- There are five more capability words (see the "Capabilities" subsection).
- Page files and panel structure files use the same components, events, and validation rules as schema 2.

The same plugin id may have one version on schema 2 and another on schema 3. When an update goes from schema 2 to schema 3, the install page lists every region and behavior the new version uses as new, because the plugin has a different model and the user should confirm again; if the user declines, the old version stays. When a schema 3 plugin is rolled back to a schema 2 version, its declarations, program, and pushed interface data are removed; the data directory, secrets, home entries, boot settings, and environment selection are kept.

### New manifest keys in schema 3

`minAppVersion` must not be lower than the first app version that supports schema 3; otherwise the manifest is rejected with `MinAppVersionTooLow`. An older app that reads a schema 3 manifest shows "needs an app update" instead of an error.

`intercepts` is an array of objects. Each item declares the most a plugin may do in one region:

| Field | Required | Rule |
| --- | --- | --- |
| `region` | Yes | `name@major`, for example `session.open@1`. The region and major version must be provided by this version of the app. |
| `may` | Yes | Non-empty, no duplicates, values from `observe`, `modify-args`, `modify-result`, `cancel`, `replace`, and the region must offer the behavior. |
| `order` | No | One of `early`, `normal`, `late`; defaults to `normal`. |
| `experimental` | No | Must be `true` for an experimental region or behavior. Writing `true` for a stable region is accepted and changes nothing. |
| `script` | No | A path inside the package. Handled by a one-shot script; only allowed for blocking and notification regions. |
| `phases` | Required with `script` and without `engine` | A non-empty subset of `before`, `after`. If `may` contains `modify-args`, `cancel`, or `replace`, it must contain `before`; if it contains `modify-result`, it must contain `after`; a notification region must be `["after"]`. |
| `engine` | No | Only `js`: the `script` is run by the app's JavaScript engine; only for streaming regions, see "JS intercepts". |

A region may appear only once in `intercepts`. An item without `script` is handled by the program, or is a static key of an interface region; if neither holds, the manifest fails with `NoHandler`. Streaming regions (`session.output@1`, `session.input@1`) are handled by the program or by items that name an `engine`.

`contributes.program` is the plugin's resident program. A plugin has at most one:

```json
"program": {"script": "bin/main.sh", "activation": ["environment.started", "region:session.open@1"]}
```

`activation` has at most 16 items. Each is `environment.started`, or `region:<region>` (the region must be declared in `intercepts`, and that item must not have a `script`). The meanings are in "Program lifecycle".

`contributes.settingsEntries` adds rows to the last group of the settings page. Each item's `kind` is `page` (opens this plugin's page or panel; needs a `page` field), `toggle` (a switch), or `action` (runs an operation). At most 16 items. Using it requires `settings.entries@1` in `intercepts` with `may` containing `modify-result`.

Rules:

- In one item, exactly one of `script` and `program: true` must be given. `program: true` requires `contributes.program` in the manifest and cannot be combined with `run: "session"`.
- `runtimes`, `backgroundTasks`, `services`, `onBoot`, and `terminalStatus` can only be scripts. They describe the process lifetime, which a resident program cannot replace.
- Each `exports` item may write `"program": true`. `inputSchema` and `outputSchema` are JSON Schema kept as written; the app does not validate them. The SDK and the host simulator use them for types and checks.

A minimal schema 3 manifest (taken from the SDK hello example):

```json
{
  "schema": 3,
  "id": "dev.example.hello-python",
  "version": "1.0.0",
  "minAppVersion": 6,
  "name": {"en": "Hello (python SDK)"},
  "summary": {"en": "Smallest protocol 3 example: a counter action and two interceptions."},
  "developer": "Example",
  "license": "Apache-2.0",
  "source": "https://github.com/ixcmstudio/ZeroTermux-Plugin",
  "capabilities": ["storage"],
  "intercepts": [
    {"region": "session.open@1", "may": ["observe", "modify-args"]},
    {"region": "environment.start@1", "may": ["modify-args", "modify-result"], "script": "once.py", "phases": ["before", "after"]}
  ],
  "contributes": {
    "program": {"script": "main.py"},
    "terminalActions": [{"id": "count", "title": {"en": "Count"}, "program": true}]
  }
}
```

### Capabilities

Schema 3 adds five capability words, valid only in schema 3. The install and update pages list them as they do the existing ones:

| Word | Use | Sensitivity |
| --- | --- | --- |
| `read-environments` | Reads the name, system, and run state of the environments this plugin applies to; for `environment/get`, `environment/list`, and the `environment.state` event | Normal |
| `read-sessions` | Reads the terminal session list and titles; for `session/get`, `session/list`, and the `session.list` event | Sensitive: session titles may contain paths and host names |
| `storage` | Keeps a small amount of data inside the app; for `storage/*` | Normal |
| `secrets` | Reads secrets you saved for the plugin; for `secret/get`, only the secrets the plugin declares | Normal |
| `plugin-calls` | Calls operations provided by plugins it depends on; for `plugin/call` | Normal |

The existing execution and host capabilities keep their names and meanings. `background` is also the condition for a program to keep running after the app goes to the background.

### Protocol 3 transport and messages

Every schema 3 process (resident program, one-shot script, session script) speaks protocol 3: JSON-RPC 2.0 over standard input and output, one message per line, ended by a newline, encoded as UTF-8 without a BOM.

- The host tells the process its mode with the environment variable `ZT_MODE`: `program` (resident program), `once` (one-shot script; one process per call), or `session` (session script; standard input and output are the terminal, and host API calls go over a pair of FIFOs, `ZT_RPC_OUT` and `ZT_RPC_IN`). `once` and `session` also get `ZT_METHOD`, the method name of this call, so a shell script can branch on it. `ZT_PROTOCOL` is `3`.
- A line may be at most 1 MiB (excluding the newline). Nesting may not exceed 100 levels. Integers must lie within plus or minus 2^53. Lines that break these limits count as protocol violations.
- Standard output carries protocol messages only. Write logs to standard error, or send them to the host with the `log/write` notification.
- Batch requests are not supported. `params` must be an object. The host numbers its requests with positive integers counting up from 1; the plugin's `id` values are strings or integers, and no two outstanding requests share an `id`.
- Messages in each direction are processed in line order. Each direction has a limit on outstanding requests: the host allows 16 per instance, and the plugin allows 16 outstanding host API requests; extra ones get `-32006`.
- Cancellation uses the notification `$/cancel` with `params` `{"id": <request id>}`, in either direction. A cancel the plugin sends for `hook/next` is ignored: the inner part of the chain cannot be withdrawn from outside.

### Handshake, shutdown, and errors

After a program starts, the host sends the request `initialize`. Its `params` hold the protocol version, process mode, start reason, app and environment information, the plugin's directory and data directory, the declared capabilities, the declarations the app accepts now (`declarations`), and the `limits`. The plugin answers with `protocol: 3`, and may give its `registrations` (region registrations) and `subscriptions` (event subscriptions); both may be omitted. After processing them, the host sends the notification `initialized`, which reports the result of each registration and subscription: `registered`, `subscribed`, `refused` (with a reason), or `suspended`. The handshake deadline is 10 seconds, counted from process start. If `protocol` is not 3, the host sends no further requests and treats the handshake as failed.

A one-shot script does not wait for the result of `initialize`: the host sends `initialize` and the call back to back, and the whole exchange counts against the call's deadline.

Changes the app makes while running (currently only the interface language) are reported with the `host/changed` notification, which carries only the changed fields.

Shutdown has three steps. The host sends the request `shutdown`; the plugin stops taking new work, finishes what is in progress, and answers `null` within 5 seconds. The host then sends the notification `exit`, and the plugin should end with exit code 0. If the process is still running 2 seconds later, the host ends the whole process tree.

An error object is `{code, message, data?}`. `message` is a short English sentence for developers and is not shown to users; `data.reason` is a machine-readable reason.

| Code | Name | Meaning |
| --- | --- | --- |
| -32700 | ParseError | The line is not JSON |
| -32600 | InvalidRequest | Not a valid JSON-RPC message, including a batch |
| -32601 | MethodNotFound | Unknown method. A plugin answers a host request with this code to say it does not support the method |
| -32602 | InvalidParams | Missing or mistyped parameter, unknown member, or contract violation; `data.problems` gives the locations |
| -32603 | InternalError | The receiver failed internally |
| -32800 | RequestCancelled | Ended by `$/cancel` |
| -32001 | CapabilityNotGranted | The method's capability is not in the manifest |
| -32002 | NotDeclared | A region or behavior is outside the manifest's declarations |
| -32003 | NotAvailable | Not available right now; `data.reason` gives the reason, such as `foreground` or `permission` |
| -32004 | NotFound | The object does not exist |
| -32005 | Denied | A rule does not allow it; `data.reason` gives the reason |
| -32006 | Busy | Too many concurrent requests |
| -32007 | TooLarge | Over a size limit |
| -32008 | InvalidState | Wrong sequence, for example `hook/next` called twice |
| -32009 | Timeout | An object the host was waiting for on the plugin's behalf timed out |
| -32010 | Suspended | The plugin is suspended in this region |
| -32011 | ChainCancelled | A ring further inside the chain cancelled the call |
| -32012 | ChainFailed | The host implementation further inside the chain failed |
| -32050 | PluginFailed | The plugin decided this call failed; `message` is one sentence for the user, in the current language, plain text, at most 500 characters |

If a plugin returns any other error code, the host treats the call as failed and shows the failure text the host writes for that kind of failure.

On a protocol violation (not JSON, too long, invalid UTF-8, nested too deeply, or a message that is not valid JSON-RPC), the host drops the line and, where it can tell the `id`, answers with the matching error. If a program commits more than 16 protocol violations within 60 seconds, or three host requests in a row time out, the host treats it as a protocol error or a stall, ends the process, and handles it as a crash. A violation by a one-shot script affects only that call, which fails as invalid output.

### Program lifecycle

- Instance: at most one program process per plugin and environment. An instance exists only while the plugin is enabled, applies to the environment, and the environment can run plugin processes. chroot (ruri) can run them only while the environment is running; during an export, and in the example environment, AVF, and SSH sessions, they cannot run.
- There are two kinds of start. Explicit starts are set by the manifest's `activation`: `environment.started` starts the program when the environment enters the running state, including environments already running when the app starts; `region:<region>` starts it when that region is about to be called and the instance is not running. That call waits for the handshake, but only within the budget of its ring; if the handshake is not done in time, the ring passes and is recorded as not ready. Implicit starts happen when a contribution the program provides is called (pages, menu items, MCP tools, data loads, and so on), when another plugin calls one of its exports, and when the user taps an interface item the program pushed.
- States: `stopped`, `starting` (waiting for the handshake), `running` (handshake complete), `stopping` (`shutdown` sent), `backoff` (waiting to restart after a crash), `paused`, and `unavailable` (a condition is not met; the reason is given).
- Idle stop: when there are no outstanding requests, no page it serves is open, and no `streaming` registration covers an open session, the host sends `shutdown` after 5 minutes. Interface data the program pushed is kept after the stop; tapping it starts the program again. Registrations and event subscriptions end when the instance stops, so a plugin that needs them should re-establish them through a `region:` start or `environment.started`.
- Crashes are: exiting without `exit`, handshake failure or timeout, protocol error, and stall. While the instance is in use it restarts automatically after 1 second, 5 seconds, then 30 seconds (30 seconds for every later crash). It resets the count after running for 5 continuous minutes. Three crashes within 5 minutes put it in `paused`, until the user taps "restart", the plugin is updated, or it is enabled again.
- Background: 60 seconds after the app goes to the background, instances of plugins without `background` stop; they start again on demand when the app returns to the foreground. Instances of plugins with `background` keep running until idle stop or until the app process ends.
- In repair mode no instance starts. When an environment starts exporting, its instances stop and do not start again until the export finishes. When a plugin is disabled, uninstalled, or updated, or the environment is removed from its scope, the related instances stop and their registrations are withdrawn. When an environment stops, its instances end before the environment actually stops.
- Resident forms: `runtime/start`, `service/start`, `status/start`, and `ui/load` while its page is open keep the program running after the answer, until the host stops it. Other one-shot calls close as soon as they answer.

### Host API

Host API methods are those that reach data outside the plugin (environments, sessions, other plugins) or phone features. Each method is under one capability; if the manifest does not declare that capability, the call gets `-32001` and reaches no backend. Host API calls do not go through the interception chain: when a program calls one, no other plugin's region is triggered.

Protocol methods act only on what the plugin itself declares. They have no capability of their own; the manifest is their limit: `ui/update` (its own open pages), `surface/update`, `region/register`, and `region/unregister` (its own declared regions), `event/subscribe` and `event/unsubscribe` (each event needs its own capability), `log/write`, and `hook/next`.

| Capability | Methods |
| --- | --- |
| `read-environments` | `environment/get`, `environment/list`; event `environment.state` |
| `read-sessions` | `session/get`, `session/list`; event `session.list` |
| `notify` | `phone/notify` |
| `clipboard` | `phone/readClipboard`, `phone/writeClipboard` |
| `share` | `phone/share` |
| `open` | `phone/open` |
| `pick-file` | `phone/pickFile` |
| `save-file` | `phone/saveFile` |
| `vibrate` | `phone/vibrate` |
| `secrets` | `secret/get` |
| `storage` | `storage/get`, `storage/set`, `storage/delete`, `storage/list` |
| `plugin-calls` | `plugin/call` |

Some conventions:

- Sessions return only the local sessions in this instance's environment, with metadata only and no content. The only route to terminal content is the `session.output@1` region, which is confirmed separately at install time. SSH sessions are not included.
- Events are notifications. Each instance has an event queue of at most 256 items; when it is full the oldest is dropped, and `event/dropped` reports how many were lost.
- Storage keys are 1 to 128 characters, using only letters, digits, `.`, `_`, `:`, and `-`. Scope is `plugin` (shared across environments, the default) or `environment` (deleted with the environment). A single value may be at most 64 KiB encoded, and a plugin's total may be at most 1 MiB. Writes are atomic.
- `secret/get` reads only names declared in the manifest's `contributes.secrets`. Values are never written to logs or run records.
- `plugin/call` requires a declared dependency, an exported operation on the target, and an enabled target; otherwise it returns `-32005`. If the target does not answer within 60 seconds it returns `-32009`.
- `surface/update` pushes data for interface regions. The encoded value may be at most 64 KiB (terminal layouts at most 256 KiB), and lists at most 32 items. The host caches values that pass validation and draws them without waiting for the plugin. Pushed items may not carry `run`; the program handles taps, and the host notifies it through `surface/activate`.
- A plugin's logs are limited to 50 entries per second. Excess entries are dropped, and the next recorded entry says how many were lost.

The following are not open to plugins: writing to terminal sessions; reading other plugins' data and secrets; the settings and tokens of AI, MCP, and remote access; the install and update confirmation pages; backup contents; and changing repair-mode or circuit-breaker state. Opening any of these later requires a separate justification.

### Interception

Each region class determines who takes part:

| Region class | Program | One-shot script |
| --- | --- | --- |
| Blocking (a flow the user is waiting for, such as starting an environment or opening a session) | `hook/invoke`, may call `hook/next` | `intercept/before` and `intercept/after`, two stages |
| Notification (after something has happened) | `region/notify`, no answer | `intercept/after` |
| Streaming (terminal input and output) | Observation with `stream/chunk`; rewriting with `hook/invoke` | Not supported |
| Interface (settings rows, menus, status lines, and so on) | Pushes data with `surface/update` | Not supported; use static keys |

Within one call, schema 3 rings are on the outside, ordered by `order` (`early`, `normal`, `late`), the user's ordering, install time, and plugin id. Schema 2 legacy hooks are fixed on the innermost layer. Only one replacer takes effect per call. If the user has not chosen one, the competing replacers take no effect.

The program receives `hook/invoke` with `invocation` (the call's identifier, unique across the app), `region`, `args` (the parameters, encoded by the region contract), `context` (who triggered it: `person`, `remote`, `ai`, `mcp`, `plugin`, or `system`), and `deadlineMs` (the time left for this ring). It answers with an `outcome`:

| `result` | Meaning | Behavior |
| --- | --- | --- |
| `{"outcome": "proceed"}` | Passes the call on unchanged; if `hook/next` was called, returns its result unchanged | `observe` |
| `{"outcome": "proceed", "args": {…}}` | Only valid if `hook/next` was not called; changes the arguments and passes the call on | `modify-args` |
| `{"outcome": "return", "value": {…}}` | If `hook/next` was called, changes the result; if not, the rest is not run and this value is the result | `modify-result` or `replace` |
| `{"outcome": "cancel", "reason": "…"}` | Does not run the rest; cancels the call | `cancel` |

`hook/next` makes the host run the rest of the chain and returns its result to the program. It may be called at most once per call. Omitting `args` keeps them unchanged; if given, `args` must be the complete argument object, and the host validates it against the contract. If validation fails, the host answers `-32602`, the ring passes, and the host continues with the original arguments.

A one-shot script is written the same way as a program. The SDK splits it into two stages: the `before` stage ends at `next`; after the host runs the rest, the script starts again for the `after` stage, where `next` returns the real result. The following is an excerpt of `main.py` (the resident program) from the SDK hello example:

```python
from zerotermux import Plugin, PluginFailed, proceed

zt = Plugin()

@zt.intercept("session.open@1")
def tag_session(args, next):
    args["variables"]["HELLO"] = "1"
    return proceed(args)
```

`once.py` in the same example is the one-shot script (excerpt from the original file). It changes arguments in the `before` stage and changes the result in the `after` stage. Because the `after` stage runs the script again from the top, anything before `next` must be safe to repeat:

```python
from zerotermux import Plugin, return_value

zt = Plugin()

@zt.intercept("environment.start@1")
def tag_start(args, next):
    args["variables"]["ONCE"] = "1"      # repeated in the after stage, so keep it idempotent
    result = next(args)
    result["tagged"] = True
    return return_value(result)
```

Notification regions, both `region/notify` and `intercept/after`, cannot change anything; their only valid answer is `proceed`.

The cancel reason (`reason`) is plain text for the user. After trimming surrounding whitespace it is 1 to 200 characters with no control characters. If it does not meet these rules, the host shows only the sentence without a reason. The host shows it inside its own sentence; the reason is shown as text and any markup in it is not interpreted.

Interception provides no security guarantee. On a timeout or a crash the host lets the call pass, and a plugin can see and change the arguments it receives. Plugins run as the user, with the same permissions as the user running commands in the terminal. Do not rely on interception to block an operation, and do not put secrets in arguments.

Each call writes a trace: the result, duration, and skip reason of every ring, and the before and after values of each changed top-level field (truncated above 4 KiB encoded). Traces are kept in the run record, the most recent 100 per region per plugin. Problem reports include only a summary, without the changed values.

### Budgets, timeouts, and the circuit breaker

| Name | Value | Meaning |
| --- | --- | --- |
| Program, per ring | 2 seconds | Upper limit of a ring's own time in a blocking region |
| One-shot script, per ring | 5 seconds | Sum of the time from process start to answer for both stages; cold start included |
| Whole chain | 10 seconds | Upper limit of the sum of own time for all schema 3 rings in one call |
| Legacy hooks | 10 seconds each | Not counted in the budgets above |

Own time excludes the time the host spends running the rest of the chain and the duration of the host's real implementation. The actual figures are given to the plugin in the `limits` of `initialize` at the handshake; those values take precedence.

- Ring timeout: the host sends a cancel, the ring passes with the arguments unchanged, and the timeout is recorded. If `hook/next` has not been called, the host runs the rest with the original arguments; if it has, the result is returned unchanged.
- Whole-chain budget used up: rings not yet called are skipped and recorded as `chain-budget`; a ring already running is treated as timed out.
- Skips do not count toward the circuit breaker. Reasons include `not-ready` (cold start did not finish the handshake within this ring's budget), `unavailable`, `paused`, `background` (the app is in the background and the plugin does not declare `background`), `person-paused` (the user paused the plugin in this session), `suspended`, `chain-budget`, `superseded` (replaced by a replacer), `undecided` (no replacer chosen yet), and `inside-replacer` (inside an active replacer).
- Circuit breaker: if the same plugin fails or times out 3 times in a row in the same region, or 5 times within 10 minutes, the host suspends all of its registrations in that region. Other regions are not affected. The plugin receives `region/suspended`, and the details page can resume it. The details page names the main kind of failure: an error the script or program reported, a timeout, and a process crash are recorded apart. When one suspension mixes kinds, the most frequent is named, and on a tie the latest. All JS scripts share one engine process: if it ends while several calls are in flight, the culprit cannot be told, so those calls pass unchanged as not ready and count toward no plugin's breaker; only a single call in flight is recorded as that plugin's crash.

### JS intercepts

Every keystroke and every chunk of output passes the terminal's input (`session.input@1`) and output (`session.output@1`) intercepts, and a round trip to a program in the environment is slow enough to make typing lag. These two regions can therefore also be handled by the app's own JavaScript engine (QuickJS-ng). The `intercepts` item names `"engine": "js"` and a `script`, and needs no `contributes.program`:

```json
{"region": "session.output@1", "may": ["modify-args"], "experimental": true,
 "engine": "js", "script": "hooks/output.js"}
```

The script's top level runs once when it loads and must define a global function `intercept`. It is then called once per chunk with the same parameters a program gets in `hook/invoke` (`invocation`, `region`, `args`, `context`, `deadlineMs`), except that `args.bytes` is a `Uint8Array` rather than base64. It returns what a program answers to `hook/invoke`; of `args` only `bytes` is read, and it may be a `Uint8Array`, an `ArrayBuffer`, or a string (encoded as UTF-8):

```js
function intercept(call) {
  const text = zt.decode(call.args.bytes);
  if (!text.includes("error")) return { outcome: "proceed" };
  return { outcome: "proceed", args: { bytes: text.replaceAll("error", "ERROR") } };
}
```

The host provides only these:

| Name | Purpose |
| --- | --- |
| `zt.decode(bytes)` | Decodes a `Uint8Array` as UTF-8 into a string |
| `zt.encode(text)` | Encodes a string as UTF-8 into a `Uint8Array` |
| `zt.log(...values)`, `console.log` | Writes a log line under the system log tag `ZtPluginJs`; at most 32 lines per call, 1024 bytes per line |

Limits:

- Only for `session.input@1` and `session.output@1`; `may` must contain `modify-args` or `cancel` (to only watch output, use a program's `stream/chunk`), and `phases` is not written. Otherwise the manifest fails with `EngineNotAllowed` or `InvalidPhases`.
- The engine runs in a separate isolated process without any permission: it cannot read or write files, reach the network, start processes or call other plugins, and it cannot read secrets or storage. There is no `std` or `os` module; the script runs as a plain script and cannot `import`. Plugins that need any of this use a program.
- A chunk gets the same time as with a program's stream rewriting (40 milliseconds per chunk; past it the chunk passes unchanged). Each script may use 16 MiB of memory and 256 KiB of stack, its top level may run for 1 second when it loads, and the script file may be at most 256 KiB. `intercept` must return synchronously; returning a Promise counts as a failure.
- A thrown exception, an invalid return value, or a timeout lets the ring pass unchanged and counts toward the circuit breaker. A crash of the engine process also lets the ring pass, and counts only when the crashing script's call was the only one in flight. A crash ends only the engine process; the app starts it again and reloads the scripts. Chunks that arrive before the engine has started or the script has loaded pass unchanged and are recorded as skipped, which the circuit breaker does not count. Why a script failed to load or a call failed goes to the system log under `ZtPluginJs`.
- One plugin version has one script state: globals persist across chunks and sessions, so use `context.sessionId` to tell sessions apart. Updating, disabling, or uninstalling the plugin clears the state. The plugin only takes part in environments it applies to (`environments` and the environments the user chose for it).
- A plugin that uses the JS engine must name a GPL-3.0 compatible SPDX license in `license`, for example `MIT`, `Apache-2.0`, `BSD-3-Clause`, `MPL-2.0`, or `GPL-3.0-or-later`; `GPL-2.0-only` is not. `A OR B` (one compatible choice is enough) and `A AND B` (every part must be compatible) are accepted, parentheses and `WITH` are not. Otherwise the manifest fails with `LicenseNotGplCompatible`. The reason: the script calls the host through bindings inside the app, so it and the app form one program.
- As with programs: input sent by the AI assistant, MCP clients, and a plugin's `run: "session"` does not pass `session.input@1`; rewritten output only changes the user's screen and the screen reader, while the AI's screen reading, MCP, and the remote web page see the real output. Intercepts give no security guarantee.

### Terminal regions

The terminal layout and decoration interfaces will be opened later; this section does not cover them yet.

### Compatibility and versions

- Schema 2 plugins are unchanged: the manifest, page files, protocol 2, the existing `zt.sh` functions, the host channel, installed state, catalog entries, and the five lifecycle hooks (each 10 seconds, fixed in the innermost layer) all keep working as before.
- The protocol is chosen only from the manifest's `schema`; it is never guessed from output.
- Cross-schema calls: a schema 3 plugin calling a schema 2 export runs the target with protocol 2; a schema 2 plugin calling a schema 3 export runs the target with protocol 3, and the return value goes into the `result` of the channel answer.
- Regions have a major version written in the manifest, such as `session.open@1`. Within one major version, only optional parameter fields and result fields are added, and a plugin must ignore fields it does not know. Removing a field or changing its meaning requires a new major version. A stable region supports the current and the previous major version at once; after a new major version is released, the old one is kept for at least two further app minor versions. A plugin that declares an old major version gets a note on its details page.
- Protocol 3 changes only by addition: new methods, new optional parameters, new result fields, and new notifications. A plugin can find out whether the host has a method by checking `host.versionCode`, or by receiving `-32601`. A plugin should ignore notifications and fields it does not know, and answer unknown requests with `-32601`. Host API parameters and region data are validated strictly, and unknown members get `-32602`; so a misspelled field produces an error instead of being silently ignored. Before using a parameter that only a newer version provides, a plugin should check `host.versionCode`.
- Experimental: to declare an experimental region, or an experimental behavior in a stable region, the manifest must contain `"experimental": true`. Experimental interfaces may change in any version and carry no guarantee for older versions. The install page and details page mark them "uses experimental interfaces". When an interface becomes stable its marker is removed, and existing manifests remain valid.
- After an app update, if a region or major version is no longer provided, or an experimental behavior has changed, that declaration is dropped together with the static keys and `activation` items that depend on it; the rest of the plugin keeps running. The details page states which feature is unavailable because the interface changed. The same problem at install or update time rejects the install directly.

### SDK and host simulator

There are two SDKs. Both are single files that use only the standard library and can be copied into a plugin package or placed on `PYTHONPATH`: `sdk/python/zerotermux.py` and `sdk/node/zerotermux.js`. The SDK writes resident programs and one-shot scripts with the same code. They are in the `sdk/` directory of the plugin repository [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin), and `examples/hello` is the smallest example.

The SDK checks at development time: calling a method whose capability is not declared in the manifest raises an error. The host remains the final judge. The counter operation in the hello example is written as follows (excerpt; the message for a full counter is shortened and drops its language branch):

```python
from zerotermux import Plugin, PluginFailed

zt = Plugin()

@zt.method("action/run")
def count(params, ctx):
    runs = ctx.host.storage_get("runs", 0) + 1
    if runs > 100:
        raise PluginFailed("The counter is full.")
    ctx.host.storage_set("runs", runs)
    ctx.status("Counting")
    return {"message": "Run %d" % runs}
```

The host simulator is `tools/hostsim.py` in the plugin repository, using only the standard library. It runs a schema 3 plugin on a computer the way the app does: it starts the program or one-shot scripts, completes the handshake, replays calls and region invocations, answers host API calls (including capability checks), applies the interception rules (results, budgets, skips, and traces), and can inject the three failures of protocol violation, stall, and crash. It does not need Android:

```sh
python3 tools/hostsim.py plugins/dev.example.hello-python --steps steps.json
```

`steps.json` is an array of steps, each one of three forms:

```json
[
  {"call": "action/run", "params": {}, "mode": "program"},
  {"region": "session.open@1", "args": {"command": ["/bin/bash", "-l"], "variables": {}}, "context": {"origin": "person"}},
  {"event": "session.list", "data": {"change": "opened"}},
  {"sleep": 0.5}
]
```

The simulator approximates region contracts with a small table; the authoritative definitions are in the app, and the JSON files of the regions are in [`doc/schema/regions/`](schema/regions/). It prints the result or error of each step, and the simulated host state (storage, interface data, logs, calls, and traces).

### Debugging

- Run the main paths through the host simulator first, then try the plugin in a development build of the app.
- For logs, use the SDK's `zt.host.log(level, message)`, or write to standard error. `log/write` content goes into the instance's run record and is written to the app log with the tag `PluginProgram`. Standard error keeps only its last 64 KB.
- Each program run writes one run record with the handshake duration, the exit reason, and the end of standard error. After a crash, calls in progress are treated as failed (interception rings pass, other calls fail).
- Try the plugin with "install from file" in a development build. If the manifest has a problem, the interface gives the rejection reason, and the full list of problems is written to the app log with the tag `PluginStore`.
- Each protocol method's parameters and results have JSON Schema definitions in [`doc/schema/protocol3/`](schema/protocol3/); they are the machine-readable definition of the protocol.

## Publishing

Plugin source goes to the plugin repository [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin): official and community plugins are submitted and reviewed there, following its `CONTRIBUTING.en.md` and `AGENTS.md` (AI coding tools that make plugins read the latter first). Do not submit plugins to this repository. Once reviewed, the maintainers package the plugin and list it in the download site's `catalog.json` catalog with `origin: "community"`, the sharer `sharedBy`, and the publication time `publishedAt` (Unix seconds). Review looks at whether the manifest is complete, whether the capability declarations are honest, and whether the scripts have obvious security or privacy problems.

A catalog entry may declare `runtimes`, a list of `avf`, `proot`, `chroot-ng`, `chroot`, `termux`, naming the runtime backends the package was tested on; once declared, the plugin can only be installed into environments on those backends. Leaving it out means all are supported; the sharer knows best which backends the package was tested on.

When a package is accepted, the maintainers generate its catalog entry: `sha256`, `size`, and over 16 MiB the `chunks`, are computed from the file, and the maintainers fill in the rest, including `manifest` (the full `plugin.json`, whose `id` and `version` must match the entry), `developerVerified` (whether the maintainers checked the developer's identity; it says nothing about safety) and `installs` (install count, for reference only).
