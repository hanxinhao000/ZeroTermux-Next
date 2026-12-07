[中文](CONTRIBUTING.md)

# Contributing

Issues, suggestions, and code contributions are welcome. Before you start, read [AGENTS.en.md](AGENTS.en.md): its rules apply to people and AI tools alike. When using an AI tool, have it read that file first.

## If it can be a plugin, make it a plugin

If the feature you want can be built on the plugin extension points (terminal color schemes, extra keys, terminal actions, panels, environment info rows, runtimes, background tasks; see "Plugins" in the [runtime core](doc/runtime.en.md) document), please write it as a plugin instead of changing the main app. A plugin is maintained and released by its author without waiting for app releases; people install it when they need it and everyone else is unaffected; the main app stays small and stable, and review stays focused on the core. How to write a plugin is in [Plugin development](doc/plugins.en.md).

The main app accepts changes to the runtime core, the interface framework and shared components, the extension points themselves, security and data handling, and features a plugin genuinely cannot provide. When a plugin cannot do something because an extension point is missing, propose adding or extending the extension point rather than building the feature into the main app. The feature request template asks about this first.

## Process

1. **Open an issue first.** Bug reports, feature suggestions, and design proposals each have a template; for a feature suggestion, first say whether it could be a plugin. Small typos and obvious defects can go straight to a PR; for new features, interface changes, and architecture-related changes, discuss them in an issue first and start work after the direction is confirmed.
2. **Read the current rules.** The [design document](doc/design.en.md), [architecture](doc/ARCHITECTURE.en.md), and [runtime core](doc/runtime.en.md) hold the rules already set and their reasons. To change one of these rules, explain your reasoning in an issue first; once the discussion is accepted, change the document in the same PR.
3. **Work on your own branch.** One PR solves one thing; one commit does one thing.
4. **Verify it yourself.** Build as described in the [development document](doc/development.en.md) and operate it on an emulator or a real device. For interface changes, check Simplified Chinese and English, light and dark, and when the layout changes also check 150% font size and landscape, and attach screenshots to the PR.
5. **Submit the PR.** Fill in the template: what changed, why, and how it was verified. The PR automatically runs the architecture check, unit tests, build, and lint; failures must be fixed first. Fixes may go in the same commit as the original change or in a separate commit.

When changing a document, update the other language's version in the same commit; the rules are in "Text and languages" in the design document.

## About AI tools

You may use AI tools to write code, documents, and designs; you do not need to say which tool you used. But the person submitting the PR must:

- have run and verified the changes personally, not just read the code the AI produced;
- be able to explain the reason for every change and respond to review comments;
- be responsible for the changes, including the problems they cause.

Changes that were not verified will be closed.

## License

Contributions are submitted under [GPL-3.0](LICENSE), the same license as Termux and ZeroTermux, so their code can be reused directly. Only submit content you have the right to publish under that license; when introducing third-party material or code, state its source and license in the PR.
