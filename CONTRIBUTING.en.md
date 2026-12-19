[中文](CONTRIBUTING.md)

# Contributing

Issues, suggestions, and code contributions are welcome. Before you start, read [AGENTS.md](AGENTS.md) (in Chinese): its rules apply to people and AI tools alike. When using an AI tool, have it read that file first.

## If it can be a plugin, make it a plugin

If the feature you want can be built on the plugin extension points (terminal color schemes, extra keys, terminal actions, panels, environment info rows, runtimes, background tasks; see "Plugins" in the [runtime core](doc/runtime.en.md) document), please write it as a plugin instead of changing the main app. A plugin is maintained and released by its author without waiting for app releases; people install it when they need it and everyone else is unaffected; the main app stays small and stable, and review stays focused on the core. How to write a plugin is in [Plugin development](doc/plugins.en.md); submit finished plugins to the plugin repository [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin), not to this one.

The main app accepts changes to the runtime core, the interface framework and shared components, the extension points themselves, security and data handling, and features a plugin genuinely cannot provide. When a plugin cannot do something because an extension point is missing, propose adding or extending the extension point rather than building the feature into the main app. The feature request template asks about this first.

## Process

1. **Open an issue first.** Bug reports, feature suggestions, and design proposals each have a template; for a feature suggestion, first say whether it could be a plugin. Small typos and obvious defects can go straight to a PR; for new features and architecture-related changes, discuss them in an issue first and start work after the direction is confirmed.
2. **Get approval before changing the interface.** Before adding or changing a page, setting, switch, menu item, button, or text, discuss it with the UI and interaction designer [@gougego](https://github.com/gougego) and start only after getting approval. The discussion can happen in an issue or elsewhere; in the PR, say where the approval was given and link to it when there is a link. Interface changes made without approval will be closed. A PR that fixes a problem does not add interface: what the app can decide by itself is not handed to the user as a setting, and features the main app already has are not rebuilt in a plugin or in new code.
3. **Read the current rules.** The [design document](doc/design.en.md), [architecture](doc/ARCHITECTURE.en.md), and [runtime core](doc/runtime.en.md) hold the rules already set and their reasons. To change one of these rules, explain your reasoning in an issue first; once the discussion is accepted, change the document in the same PR.
4. **Work on your own branch.** One PR solves one thing; one commit does one thing.
5. **Verify it yourself.** Build as described in the [development document](doc/development.en.md) and operate it on an emulator or a real device. For interface changes, check Simplified Chinese and English, light and dark, when the layout changes also check 150% font size and landscape, turn on TalkBack and walk through the changed flows using only the screen reader, and attach screenshots to the PR.
6. **Submit the PR.** Fill in the template: what changed, why, and how it was verified. The PR automatically runs the architecture check, unit tests, build, and lint; failures must be fixed first. Fixes may go in the same commit as the original change or in a separate commit.

When changing a document, update the other language's version in the same commit; the rules are in "Text and languages" in the design document.

## Translations

The interface already has Chinese and English. Other languages are translated with tables, without writing code:

1. Open your language's table under `translations/` (for example `ja.csv`) in Excel, LibreOffice, or any spreadsheet program, and save it as UTF-8 CSV. If your language has no table yet, ask in an issue and a maintainer will generate one.
2. Fill in only the `translation` column: `en` is the source, `zh` is a Chinese reference, and `key` and `quantity` must not change. Keep placeholders such as `%1$s` and `%d` as they are, moved to where they fit in the sentence; `\n` is a line break and must appear as many times as in the source. Rows with a `quantity` are the singular and plural forms of one sentence; fill them in as your language needs.
3. A row whose `status` is `check` had its English changed; update the translation against the new source and clear that cell.
4. Before submitting, run `python3 tools/i18n.py check <lang>`, which points out rows whose placeholders or line breaks differ; without Python you can submit anyway and CI checks it.
5. The PR contains only the table. After merging, a maintainer runs `tools/i18n.py import` to generate the app's resources.

AI translation or review is fine, but read it yourself: wording should follow the app's text rules ("Text and languages" in the design document), and one term should be translated the same way throughout the table.

## About AI tools

You may use AI tools to write code, documents, and designs; you do not need to say which tool you used. But the person submitting the PR must:

- have the AI work critically: first ask why the change is necessary, whether the source already has it, and whether an existing implementation or a plugin can do it, instead of writing what was asked straight away;
- give sufficient evidence under "Why" in the PR: for a fix, reproduction steps, device and OS version, app version, and logs; for a feature, which parts of the source were checked and why the existing implementation is not enough;
- have the AI read the whole project before starting: all documents and source code (excluding build output and the third-party content under `upstream/`), so it knows the existing implementation before proposing a change. Changes written after reading only a few related files often rebuild features that already exist;
- have run and verified the changes personally, not just read the code the AI produced;
- be able to explain the reason for every change and respond to review comments;
- be responsible for the changes, including the problems they cause.

Changes made without reading the project, without evidence, or not verified will be closed.

## License

Contributions are submitted under [GPL-3.0](LICENSE), the same license as Termux and ZeroTermux, so their code can be reused directly. Only submit content you have the right to publish under that license; when introducing third-party material or code, state its source and license in the PR.
