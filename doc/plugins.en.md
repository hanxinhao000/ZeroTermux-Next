[中文](plugins.md)

# Plugin development

For people writing their first ZeroTermux‑Next plugin. What plugins can do and why they are designed this way are in "Plugins" and "Download site and catalog" in [runtime.en.md](runtime.en.md); this document follows the order of work: what you can build, what goes in the package, how to write `plugin.json`, how scripts answer, how to try it locally, and how to publish. The parsing code in `app/src/main/java/dev/zerotermux/plugins/` is the final authority on every field.

## What you can build

A plugin is a `.ztplugin` file (a zip) with no Android code, and the app loads no plugin code. Everything a plugin does is a script running inside an environment as your user, started through the runtime engine: it has the same permissions as commands you run in the terminal. It can use packages installed in the environment, reach the network, and change files in the environment; in return it gets no extra permissions and no sandbox.

On screen a plugin can only fill eight fixed extension points, drawn with the app's own components so they look native:

| Extension point | `contributes` key | Plugin provides | How the app shows it |
| --- | --- | --- | --- |
| Terminal colors | `colorSchemes` | Color scheme data file | A color option in Settings; the user picks one |
| Extra keys | `extraKeys` | Key layout data file | An extra keys layout option on the terminal page; the user picks one |
| Terminal action | `terminalActions` | A name and a script, or a panel | An item in the terminal's "More" menu |
| Environment action | `environmentActions` | A name and a script, or a panel | A row in the environment details page's plugin group |
| Panel | `panels` | Form or list structure (JSON) and a data script | A bottom panel or page |
| Environment info row | `infoRows` | A script returning one line of text | A row on the environment details page |
| Runtime | `runtimes` | Create, start, stop, and status scripts | A new runtime on the creation page, driven by plugin scripts |
| Background task | `backgroundTasks` | A script and an interval | Status on the plugin page, stoppable one by one |
| Service | `services` | A script that stays resident while the environment runs | Status on the environment page, stoppable and restartable per service |

Each is described below; every `contributes` entry uses this plugin as the example: `dev.example.mirror`, a mirror switcher.

### Terminal colors `colorSchemes`

One entry per color scheme. `file` points to a data file inside the package: a JSON object with the scheme's colors.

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

One entry per key layout. `file` is a data file inside the package: a JSON object `{"rows": [[key, …], …]}` or a bare array of rows `[[key, …], …]`. Each key is the text shown and sent:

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

### Terminal actions `terminalActions`

An item in the terminal's "More" menu. `script` runs inside the environment of the current session (call kind `action`); `panel` opens a panel declared in the same plugin's `panels`. Give exactly one of the two; `panel` must name a panel id the same plugin declares. `run` chooses how the script runs (see "Script protocol"): `"background"` (the default) runs it in the app's background registry, cancellable and unaffected by leaving the page; `"session"` opens a new terminal session in that environment running the script, titled with `title`.

```json
"terminalActions": [
  {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
  {"id": "flashed", "title": {"en": "Flash firmware", "zh": "刷写固件"},
   "script": "scripts/flash.sh", "run": "session"},
  {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
]
```

### Environment actions `environmentActions`

A row in the environment details page's plugin group, shown only where the plugin applies and the environment can run scripts. The fields are the same as `terminalActions`: `script` runs inside that environment (call kind `action`), `panel` opens a panel declared in the same plugin's `panels`; give exactly one of the two. `run` is optional — `"background"` (the default) or `"session"` — and decides how the script delivers its result: a background run streams progress and the outcome into the app's operation registry and survives the panel closing, while a session run opens a terminal session in that environment to execute the script.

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
- Fields the user never touched still submit their defaults: a text field submits an empty string, a toggle `false`, a choice the first option's value.
- List entries are objects in `items`: the title is the first non-empty string among `title`, `name`, `label`, `id` (an entry with none is skipped); the subtitle comes from `subtitle`, `summary`, or `description`; the id is the entry's `id` field, defaulting to its index in the array. An entry may carry `"selected": true` to mark the current value; at most one counts. Tapping a list entry submits `values.item` set to that entry's id; submitting a form sends `values` keyed by each field's `key`.

```json
"panels": [
  {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
   "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
]
```

### Environment info rows `infoRows`

One line of text on the environment details page. `script` answers `info`, and `text` in the response is the line's content.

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

A process that stays resident while its environment runs, such as a web server or a file sync. Once the environment reaches Running, the app calls `service.start` for every applicable service; after the script answers it keeps running as the service's supervisor until the environment stops, the plugin is disabled or removed, or the script and runtime profile change. Before the environment stops the app calls `service.stop` to give the script a chance to shut down, then kills the process tree; the script exiting on its own also ends the service, with a non-zero exit counting as a failure. Each service can be stopped and restarted on its own; a failed start or a self-exit is not retried automatically — it waits for a manual restart or the next environment start. Repair mode neither starts nor runs services.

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

### What you cannot do

- No Android code, no changes to the app's interface itself; the terminal top bar is not open to plugins.
- Scripts only run inside an environment as your user: no permissions independent of the app; plugins are not loaded in repair mode.
- Nothing beyond the extension points: when a feature you want cannot be built, propose adding or extending an extension point in an issue first (see [CONTRIBUTING.en.md](../CONTRIBUTING.en.md)) rather than asking for it in the main app.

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
├── rt/                   the four runtime scripts (if any)
└── colors/, keys/        color scheme and key layout data files (if any)
```

The app checks the whole package at install time; any violation rejects it:

- `plugin.json` must sit at the package root; a same-named file in a subdirectory does not count.
- Entry paths are relative to the package root: no absolute paths, `..`, `.` or empty segments, no backslashes; directory entries end with `/`.
- Symbolic link entries are not allowed.
- At most 2000 entries; each file at most 20 MiB unpacked, 50 MiB for all files together (measured in bytes actually unpacked).
- Every file the manifest references (color schemes, key layouts, scripts, panel structures) must be in the package.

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
| `license` | string | License, non-empty; an SPDX identifier such as `Apache-2.0`, `MIT`, `GPL-3.0-only` |
| `source` | string | Source code or homepage URL, must be a full https link |
| `feedback` | string | Optional. Issue tracker or feedback page URL, must be a full https link; the details page shows a feedback row only when present |
| `settings` | string | Optional. Id of a panel declared in the plugin's `panels`; the plugin page shows a settings entry that opens this panel in the environment the plugin applies to and was used most recently in — the entry stays hidden when no environment qualifies |
| `environments` | string array | Optional. Systems the plugin applies to: each word is matched against the environment's `/etc/os-release` `ID` and `ID_LIKE` words (e.g. `debian`, `ubuntu`, `fedora`, `arch`, `alpine`, `kali`, `rocky`, `opensuse`, `void`, `openeuler`); the literal `termux` matches the native Termux environment. Words are not limited to the list and matching ignores case; omitted means all environments |
| `capabilities` | string array | Optional. Execution capabilities the scripts need: `network` (reach the network), `modify-files` (change files in the environment), `background` (keep running after the app closes); omitted means none declared |
| `requires` | object | Optional. Prerequisites for running scripts: `root` (boolean; the scripts need root — PRoot's fake root, chroot and plugin runtimes count, chroot-ng and Termux do not) and `commands` (array of entries with a `name` command and a `packages` object keyed by package manager `apt`, `apk`, `pkg`, `pacman`, `dnf`, `zypper`, `xbps`, each value the package providing the command). An environment that fails these shows none of the plugin's script contributions |
| `contributes` | object | Optional. Extension point contributions, keyed by the eight names above, each an array of entries |

A text object maps BCP 47 language tags (such as `en`, `zh`, `zh-Hant`, `fr-CA`) to strings: `en` is required and non-empty, other tags optional; the app picks by the user's language — full tag first, then the language part, then English. `name`, `summary`, `description` and every contribution's `name`, `title`, or `label` are text objects.

`capabilities` are shown to users before install and on updates. Plugin scripts are not sandboxed, so the declaration is an honest statement of what they will do; behavior outside the manifest cannot be constrained by it. Declare only what you really need. Also, every contribution except color schemes and key layouts (pure data files) adds "runs scripts" to the plugin page's "What it changes".

Common rules for contribution entries: `id` is 1 to 100 characters of lowercase letters, digits, `-`, `_`, unique within its own list; path fields such as `file`, `script`, `schema`, `create` are relative to the package root under the same rules as zip entries. `terminalActions` and `environmentActions` entries use `title`, `panels` use `title`, `infoRows` use `label`, and `colorSchemes`, `extraKeys`, `runtimes`, `services` use `name`.

`backgroundTasks`' `everyMinutes` is an integer, minimum 15. All four scripts of a `runtimes` entry are required.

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

Unused `contributes` keys may be omitted; unrecognized fields are ignored, but a wrong required field rejects the whole manifest. The app checks every problem: the interface shows the rejection reason, and the full list (each item's location and kind) goes to the app log (logcat, tag `PluginStore`).

`environments` and `requires` are judged at runtime: environment details, terminal actions, panels, info rows, runtime contributions and background tasks appear only in environments they apply to; missing `requires.commands` are checked and their packages installed by the run flow first. Schema 1 plugins installed by an older app no longer parse: they stay listed, disabled, with the details page asking for an update — uninstall and install the new version.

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
  "values": {"mirror": "tuna"}
}
```

- `protocol`: protocol version, currently `2`.
- `kind`: the call kind: `action`, `panel.load`, `panel.submit`, `info`, `runtime.create`, `runtime.start`, `runtime.stop`, `runtime.status`, `task.run`, `service.start`, or `service.stop`.
- `locale`: the app's current UI language as a BCP 47 tag (e.g. `zh-CN`, `en`, `fr`). Text the script produces itself (`error`, `message`, `text`, an event's `status`, a dynamic option's `label`) is a plain string; the script picks the language by `locale`.
- `environment`: where the script runs. `id` is the app's record number for the environment; `os` is the environment's `/etc/os-release` identity — `id` is `ID` (lowercase, empty when unreadable), `idLike` the `ID_LIKE` words, `versionId` the `VERSION_ID` (null when absent); a Termux environment reports `os.id` as `termux`. `runtime` is the runtime the script was launched through: `proot`, `chroot`, `chroot-ng`, `termux` or `plugin`; `root` tells whether the script runs as root (true for PRoot's fake root, chroot and plugin runtimes; false for chroot-ng and Termux).
- `values`: the call's argument object: the form values on panel submit, parameters for terminal actions, input for background tasks; an empty object when unused. Values may be strings, numbers, booleans, null, objects, and arrays.

Branch on `kind`; the same script may receive several kinds (a panel's `script` answers both `panel.load` and `panel.submit`).

So POSIX sh scripts do not have to parse JSON, the app also sets environment variables: `ZT_PROTOCOL=2`, `ZT_KIND`, `ZT_LOCALE`, `ZT_ENV_ID`, `ZT_OS_ID`, `ZT_OS_ID_LIKE` (space-separated), `ZT_OS_VERSION_ID`, `ZT_RUNTIME`, `ZT_ROOT` (`1`/`0`); each top-level string, number or boolean in `values` also sets `ZT_VALUE_<key>` (keys allow letters, digits and `_` only; keys containing `-` get no variable).

### Responses and events

Standard output is JSON Lines: one JSON object per line. The line carrying `ok` is the final response and must be the last line; every other line is an event:

```json
{"progress": 0.4}
{"progress": null}
{"status": "Refreshing package lists"}
{"open": "https://example.com/report"}
```

- `{"progress": 0.4}`: progress from 0 to 1; `{"progress": null}` means indeterminate.
- `{"status": "…"}`: one line of status, replacing the previous one.
- `{"open": "…"}`: an openable address; the latest one wins, as does `open` on the final response (below).

Event lines may appear in calls of any `kind`; any output after the response line invalidates the output. One exception is `runtime.start`: its answer is the first line carrying `ok`, after which the script keeps running as the supervisor and later lines are read as events only.

The final response is one JSON object:

```json
{"ok": true, "text": "current mirror: mirrors.tuna.tsinghua.edu.cn"}
```

- `ok`: boolean, required. `false` means the script itself judged the call a failure.
- `error`: string; when `ok` is `false`, a sentence for people that the interface shows as is.
- `text`: string; the content of an `info` call.
- `message`: string; an extra note; terminal actions may use it to report completion.
- `values`: object; the form's current values returned by `panel.load`.
- `items`: array; entries of a list panel; an entry may carry `"selected": true` to mark the current value.
- `options`: object; choice-field options returned by `panel.load`, keyed by field `key` with values of `[{"value", "label"}]` (`label` a plain string), replacing the schema's `options` for that field.
- `command`: string; a `runtime.start` or `runtime.status` response may carry it — sessions opened in that environment afterwards run this command.
- `state`: string; the runtime's state word in a `runtime.status` response; the app recognises `running`, `stopped` and `failed`.
- `open`: string; the final response may carry it — the interface asks the user to confirm, then opens it with the system handler (any scheme such as `https` or `vnc`; `intent:`, `file:` and `content:` are refused).

Use the fields the call needs; a `null` value counts as absent, and a wrongly typed field invalidates the whole response. Print nothing but JSON Lines to standard output: logs and debug output go to standard error, or the output fails to parse. `service.start` is a resident call like `runtime.start`: its answer is the first line carrying `ok`, after which the script keeps running and later lines are read as events only (`status`, `open`, `progress`); see "Services".

### Timeouts and output limits per call

| `kind` | Timeout |
| --- | --- |
| `info` | 10 seconds |
| `panel.load` | 30 seconds |
| `action`, `panel.submit` and other user-triggered contributions | none: background runs end by cancellation, session runs by the user |
| `runtime.*`, `task.run` | set by the caller, no default |
| `service.start` | 2-minute response deadline, then the process stays resident |
| `service.stop` | 30 seconds |

Standard output is capped at 256 KB and the process is killed past it; event lines during `service.start`'s residency do not count toward this cap (a single line still does). Standard error keeps only the last 64 KB. Timeout or overflow terminates the process and counts as a failure.

### What the interface shows on failure

- A non-blank `error` in the response is shown.
- Otherwise the interface shows its own text for the failure kind, in the user's language; the script's standard error never reaches the interface. Failure kinds: timeout, output too large, non-zero exit code, standard output not valid JSON, or a response without `ok`; in a persistent call (`runtime.start`, `service.start`) a process that exits after answering counts as an early exit, not invalid JSON. A background run also has two non-failure terminal states — "cancelled" (the user cancelled) and "interrupted" (the app process was killed) — kept apart from failures.
- Standard error keeps only the last 64 KB and goes to the app log (logcat, tag `PluginRuntime`) together with the failure kind and exit code, for troubleshooting.
- A non-zero exit code always fails the call even when the script printed valid JSON: the response is still read and `error` is preferred for display. End normally with exit code 0 and a `{"ok": ...}` object.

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
| `ZT_VALUE_<key>` | A copy of each scalar `values` entry (string, number, boolean) whose key matches `[A-Za-z0-9_]+`; objects and arrays are not exported |
| `ZT_REQUEST` | `run: "session"` only: path of the temporary file holding the request JSON, deleted when the session ends |

`ZT_PLUGIN_DIR` is `/opt/zerotermux/plugins/<plugin id>` in rootfs environments (Debian, Ubuntu and others) and `$PREFIX/opt/zerotermux/plugins/<plugin id>` in Termux environments; `ZT_PLUGIN_DATA` is `/var/lib/zerotermux/plugins/<plugin id>` and `$PREFIX/var/lib/zerotermux/plugins/<plugin id>` respectively. `$PREFIX` in a Termux environment is `/data/data/com.termux/files/usr`.

`ZT_PLUGIN_DIR` is the mount point of the package files and is treated as read-only: under chroot-ng and chroot it is a real read-only mount; under PRoot there is no read-only bind, and the environment's default fake root passes permission checks as root, so the removed write bits do not stop writes — a script's changes are caught by the integrity check at the next start and the plugin is turned off. Put anything that must persist in `ZT_PLUGIN_DATA`, which is writable by the plugin and deleted together with it on uninstall. After a plugin update `ZT_PLUGIN_DIR` holds the new version while the data directory is unchanged.

`ZT_PLUGIN_LIB` points at the app's bundled script helper library `zt.sh`: `/opt/zerotermux/lib/zt.sh` in rootfs environments (Debian, Ubuntu and others), `$PREFIX/opt/zerotermux/lib/zt.sh` in Termux environments. It is bound into every environment together with its sessions and plugin scripts; a script sources it once at the top with `. "$ZT_PLUGIN_LIB"` and can then use the helper functions below.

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
| `zt_open <uri>` | Prints an `{"open":"<uri>"}` open event line, asking the app to open the address |
| `zt_pick <locale=text>…` | Prints the text of the first matching locale argument following `ZT_LOCALE`: the full tag, then its language part, then `en`; returns 1 when none matches |

Progress, status and open lines are events and may appear anywhere before the final response; `zt_ok`, `zt_fail` and `zt_text` each print one complete response line. Each `zt_pick` argument looks like `zh-CN=简体中文`: the part before `=` is a BCP 47 language tag and the part after is the text, which may itself contain `=` and spaces.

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

The top row of the plugin marketplace, "Install from file", opens the system file picker for a `.ztplugin` file. A package that passes every check is unpacked under the app's data directory as `<plugin id>/<version>/` and its detail page opens right away; a bad manifest or package shows the reason it was rejected.

The marketplace also lists the plugins the download site's catalog carries: official and community entries carry a tag, and community entries name the sharer and install count. Installing or updating first fetches and verifies the `.ztplugin` through the shared downloader (progress is shown, the download can be cancelled, failures say why), and the verified file goes through the same confirm page as "Install from file"; the environments it applies to are picked there before anything installs. An entry's `runtimes` limit which backends it can be installed on; an installed older version shows as updatable, and an update takes the same flow with the confirm page listing the extension points and execution capabilities the new version adds.

Once installed:

- The detail page enables or disables the plugin, picks the environments it applies to, uninstalls it, and rolls back to the previous version when one is kept.
- `colorSchemes` and `extraKeys` contributions appear under Settings → Terminal as color scheme and extra-keys choices, taking effect in every terminal at once.
- `terminalActions` appear in the terminal's More menu; entries with a panel open it as a bottom sheet, and script results show in a dialog.
- `environmentActions` appear in the environment details page's plugin group; the panel named by `settings` appears as a settings entry on the plugin page, opened in the environment the plugin applies to and was used most recently in.
- `infoRows` appear on the environment details page and run when the page loads.
- Runtimes contributed through `runtimes` appear on the environment creation page; once the plugin is disabled or uninstalled their environments show the runtime as unavailable.
- `backgroundTasks` appear on the plugin page: each task's schedule, last run time and result, with a switch to stop them one by one.
- Panels open from `terminalActions`, `environmentActions`, or `settings`, and are drawn with the app's own form and list components.

Scripts only run in environments whose files are really on the device and whose runtime can host them (Termux, PRoot, chroot-ng, chroot, and plugin-provided runtimes — their sessions and scripts launch through the same PRoot); example environments and SSH sessions never run plugin scripts. To debug a script, run the protocol by hand as above first, then read the failure reason shown in the interface (timeout, too much output, exit code, and unreadable response each have their own message).

## Publishing

Plugin source goes to the plugin repository [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin): official and community plugins are submitted and reviewed there, following its `CONTRIBUTING.en.md` and `AGENTS.md` (AI coding tools that make plugins read the latter first). Do not submit plugins to this repository. Once reviewed, the maintainers package the plugin and list it in the download site's `catalog.json` catalog with `origin: "community"`, the sharer `sharedBy`, and the publication time `publishedAt` (Unix seconds). Review looks at whether the manifest is complete, whether the capability declarations are honest, and whether the scripts have obvious security or privacy problems.

A catalog entry may declare `runtimes`, a list of `avf`, `proot`, `chroot-ng`, `chroot`, `termux`, naming the runtime backends the package was tested on; once declared, the plugin can only be installed into environments on those backends. Leaving it out means all are supported; the sharer knows best which backends the package was tested on.

When a package is accepted, the maintainers generate its catalog entry: `sha256`, `size`, and over 16 MiB the `chunks`, are computed from the file, and the maintainers fill in the rest, including `manifest` (the full `plugin.json`, whose `id` and `version` must match the entry), `developerVerified` (whether the maintainers checked the developer's identity; it says nothing about safety) and `installs` (install count, for reference only).
