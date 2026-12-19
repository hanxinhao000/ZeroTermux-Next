# Regression plugins

Two schema 2 packages used only by tests. They are never published to the download site.

| Package | Purpose |
| --- | --- |
| `dev.zerotermux.test.everything-1.0.0.ztplugin` | Uses every extension point and capability the app supports. |
| `dev.zerotermux.test.dependency-1.0.0.ztplugin` | Provides the exported operation (`echo`) that the everything plugin depends on and calls. |

The source directories (`everything/`, `dependency/`) sit next to the packages. A unit test
(`PluginRegressionFixtureTest`) fails when a package differs from its source directory.

## What the everything plugin covers

- All 17 contribution kinds: `colorSchemes` and `extraKeys` (one `file`, one `script` each),
  `extraKeyAdditions` (`text`, `script` and `page` keys), `terminalActions` (a toggle, `run: background`,
  `run: session`, one that opens a page, one that returns `apply`, one that calls the host),
  `environmentActions` (scripts that return `environment` and use `run: session`, and two that open
  panels), `panels` (one form, one list), `pages` (two), `infoRows`, `runtimes`, `backgroundTasks`,
  `services`, `mcpTools` (`read`, `operate` and `delete` tiers), `hooks` (all five events), `shortcuts`,
  `onBoot`, `secrets` and `terminalStatus`.
- Top level: `settings`, `icon`, `feedback`, `dependencies`, `exports` and `requires.commands`.
- Execution capabilities: `network`, `modify-files`, `background` and `modify-environment`.
- Host capabilities: `notify`, `clipboard`, `share`, `open`, `pick-file`, `save-file` and `vibrate`.
  The terminal action "Host tour" exercises all of them except the two file pickers (it also reads the
  secret and calls the dependency's operation); the environment action "Host file tour" runs the pickers.
- `pages/dashboard.json` uses each of the 13 page components once.
- Every call kind answers: `action`, `panel.load`, `panel.submit`, `info`, `runtime.*`, `task.run`,
  `service.*`, `ui.load`, `ui.event`, `data.load`, `mcp.call`, `hook.*`, `terminalStatus` and `call`.
  `scripts/apply.sh` answers with `apply`, `scripts/rename.sh` with `environment`.

Scripts are POSIX sh on top of `zt.sh`, deterministic and never touch the network. `network` is declared
only so the capability is covered; no script uses it. Scripts that keep state write under
`$ZT_PLUGIN_DATA`. The `https://example.com/...` addresses are only handed to the app to open.

## Install on a device

Install the dependency first, then the everything plugin, both through "Add plugin" and "Install from
file". Grant the notification permission to the app first, or the host tour stops at `notify`. Set the
secret `test-token` on the plugin detail page to see the host tour report it as set.

## Repacking

After changing anything under `everything/` or `dependency/`, rebuild both packages from this directory:

```sh
python3 -I pack.py everything dependency
```

`pack.py` writes `<id>-<version>.ztplugin` next to itself with sorted entries, a fixed timestamp and mode
0644, so the same source always gives the same bytes. Commit the sources and the packages together.
Changing a package changes what the compatibility tests see; update their expected output in the same
change when that is intended.
