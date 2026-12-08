[中文](design.md)

# ZeroTermux‑Next Design Document

## Product positioning

ZeroTermux‑Next is a Linux environment manager for Android. The home page lists local environments and SSH hosts; the terminal and other tools are entered from the corresponding environment or session. The long-term direction is to let users resume the same development environment on a mobile device, editing code, using the terminal, and using AI development tools in it. The first-run and creation flows are designed for people encountering Linux for the first time.

This document holds the current interface rules with short reasons. The technical structure is in [ARCHITECTURE.en.md](ARCHITECTURE.en.md); the runtime core, downloads, plugins, and backup formats are in [runtime.en.md](runtime.en.md). To change a rule, open an issue to discuss it first; once it is accepted, change this document in the same PR.

For now every page and interaction is completed against mock backends, and the runtime core is connected later through the same interfaces. The interface can be reviewed and revised on its own without waiting for the runtime core; building the runtime core first and the interface afterwards would repeat the original app's problem of an interface piled up feature by feature.

## General rules

- **Alignment**: icons, body text, and group titles inside lists and cards are uniformly 16 dp from the card edge, and the whole page is arranged along the same vertical line.
- **States**: only states that need attention show a dot and a state word: running (green), starting (yellow, spinner), could not start (red). Idle environments do not say "stopped" or "available"; the button at the end of the row explains the state. Most environments are idle most of the time, and a screen full of state words hides the real problems.
- **Info rows and line breaking**: multiple pieces of information are joined with " · "; each item never breaks internally, and when space runs out the whole item moves to the next line. Android breaks Chinese between any two characters and splits words such as 发行版, so all interface text goes through `common/TextWrapping.kt`: ICU word segmentation, non-breaking joiners inside words, and a word list for product terms; multiple items use `facts()`, and names embedded in sentences use `keepTogether()`. Segmentation results are cached, so scrolling costs nothing extra.
- **Primary actions**: page-level primary actions sit at the right of the title row; in-row primary actions sit at the end of the row with a text label; primary buttons of forms and flows align right.
- **No hint sentences to patch design gaps**: operations that cannot be performed must not appear, for example Native Termux does not enter multi-select; of the two switches under "environment page display", at least one stays on, and turning off the last one turns the other on automatically. A hint such as "You can only delete environments you created" shows that the design allowed something it should not have. The one deliberate exception is the unsupported chroot-ng option; see "Create environment".
- **Color**: the theme color determines the tone of the whole interface; the base color and every surface layer are generated from the selected color. Each environment uses its distribution's own color as its badge border to tell environments apart.
- **Motion**: every state change has a transition. Entering the next level of page pushes in from the left, going back reverses; bottom bar switches cross-fade; list insertions and removals move smoothly; buttons, states, switches, and titles fade in and out in place; the theme and light/dark colors all transition together. Pages take about 300 ms, local changes about 150 ms, following the system "remove animations" setting. When only some places animate, the rest feel abrupt; consistent transitions let people see what changed.

## Text and languages

- Wording is formal and plain: labels are nouns, buttons are verb phrases, one word has one meaning, and no error codes or internal identifiers are shown. No exclamation marks, dashes, emoji, or empty phrases.
- Text for people comes in at least Chinese and English: interface text (`values-zh` and `values`), documents, descriptions in upstream registry files and plugin manifests, and PR and issue templates. Code comments and commit titles are English only. Chinese is the main language of discussion and English lets more people and tools take part; with both written, nobody relies on ad hoc translation.
- The English version of a document sits in the same directory with the same name plus `.en.md`, and the first lines of the two link to each other. Documents that do not split well (very short ones, mostly tables, or clearer side by side) are written as one bilingual file, such as the README and the GitHub templates. Text fields in JSON are objects with both `en` and `zh`.
- `AGENTS.md`, the working rules for AI tools, exists in Chinese only: two copies would have to be kept in step, and AI tools read Chinese without trouble.
- When one language changes, the other changes in the same commit. `checkDocs` checks that every document has its other-language version or carries both languages itself (outside code blocks, Chinese lines and English lines each make up at least 30% of the prose lines); whether the contents match is up to review.
- Interface text in other languages comes from translation tables: `translations/<lang>.csv` takes English as the source and lists each string's English, a Chinese reference, and the translation. Contributors fill it in with a spreadsheet program and submit it; `tools/i18n.py import` generates the app's resources. Untranslated strings show in English, and rows whose English changed are marked for review at the next export. French, Indonesian, Japanese, and Korean exist so far. Tables let people who do not write code contribute translations and make AI review easy; the resource files are only generated by the tool, never edited by hand.
- Not adopted: alternating Chinese and English in one file (long documents become hard to read and easy to half-update); English in a separate directory (two sets of links and directories to maintain); translating only at release (English lags in between).

## Launch and back

- Returning from the background keeps the page left open (`singleTask` and saved state).
- After a normal exit, reopening enters the default start page. A single "Continue <environment> · <time>" row at the top of the home page returns to the most recent session when tapped; it is not shown when there is no session. One row is enough to get back to work without crowding the environment list.
- Not adopted: opening straight into the terminal (managing or switching environments would require leaving the terminal first); a large "Continue where you left off" card (it takes most of the home page).

## Bottom bar

Three tabs: Environments, Sessions, and Plugin marketplace, arranged with equal width; the selected tab fades in and out. Which page opens by default is chosen in Settings.

## Home

| Section | Design |
| --- | --- |
| App bar | Wordmark and prompt marker; "＋ Add" on the right (when there is content) and Settings |
| Permission reminder | Shown above "Continue" when basic permissions are missing, listing the missing permissions; buttons "Don't remind me" and "Open settings" |
| Continue | One row: environment badge, name, relative time, arrow |
| First run | Recommends "Install Ubuntu" (with download size); other options: download another distribution, enable Native Termux, add an SSH host |
| Environments | Each row: distribution badge, name, runtime and size ("AVF (VM) · 12.4 GB"), status line; at the end of the row, by state: Start / Open terminal / Continue / Retry; tapping the body opens details, long-press enters multi-select |
| SSH hosts | Same style as environment rows. The icon picks a distribution badge from the peer's `/etc/os-release` after the first connection, and a generic server icon when unrecognized; the subtitle shows the system name and last connection time; "Connect" at the end of the row, tapping the body edits |
| Multi-select | The top bar shows the selected count and select-all; the bottom bar has export and delete; when only one item is selected the delete confirmation names it |

## Sessions

Sorted by most recent use, in two groups: "Local sessions" and "Remote SSH sessions". Each local session row: environment badge, "<environment name> · Session N", directory, last command, relative time; each remote session row: host icon, "<host name> · Session N", address. Tapping returns to that session. When there are no sessions, an empty state and "Back to environments" are shown.

## Environment details

In order: identity area (56 dp badge, name with edit, runtime, status) and primary actions (continue or open terminal, new session, stop); when running, runtime information is shown (uptime, memory, CPU, and trend line); this environment's sessions (directory and last command); plugins installed to this environment; manage (export, delete). Each environment's home directory also appears in the system file picker, so its files can be viewed and edited outside the app.

## Create environment

- Three sources each with one line of explanation: download a distribution, import from a file, Native Termux. The distribution list uses each distribution's own badge.
- Download a distribution: the list comes from the download site's catalog and mixes official and community packages; each item carries a tag saying official or community, and community items name who shared them. It can be searched and filtered like the plugin marketplace. The interface never mentions a "download site". Packages the device's architecture cannot run are not listed. When a package declares the runtime backends it supports, the other backends stay listed but dimmed on the confirmation page and when changing the runtime, with "the selected environment is not supported" in the first line, and the first available backend is selected by default.
- "Import from a file" accepts original ZeroTermux backup packages, distribution packages exported by this app, and plain rootfs archives (formats in [runtime.en.md](runtime.en.md)). When an original package embeds a distribution, by default only the distribution is imported as its own environment, with the package's Termux environment as an option; an original package without an embedded distribution is imported as a Termux environment, with the name prefilled from the package. A package whose programs are built for another architecture is not imported, and both architectures are stated.
- Free space is checked before installing or importing; when it is not enough, the amount needed is stated and installation does not start.
- The confirmation page pre-fills the name; when it matches an existing environment it is numbered automatically, for example "Debian 13 (2)", and can be edited. For distribution environments the confirmation page offers a runtime choice (PRoot, chroot-ng, or chroot, which needs root; PRoot by default): each option's first line states "No root needed" on its own (both names are easily mistaken for tools that need root), and the second line explains the difference (PRoot is the most compatible but slower; chroot-ng is much faster but some programs may not run); chroot-ng carries an "Experimental" tag. When the device or the selected environment does not support chroot-ng, it is still listed but cannot be selected, and the first line states the reason ("No root needed, but your Android is not supported" or "... the environment you chose is not supported"). This is a deliberate exception to "operations that cannot be performed do not appear": people learn that a faster option exists and why it is unavailable now. Termux environments and virtual machines have no such choice.
- Edit (the pencil next to the name) can change the name; distribution environments can also switch runtime; both runtimes use the same files and switching moves nothing. If the runtime is changed while running, the save button becomes "Stop and save". Switching after some use suits people better than choosing at creation, so it lives in Edit. When chroot-ng fails, the error is reported as it is and the environment is not switched back to PRoot automatically: an automatic fallback would leave people unsure which engine the environment really uses.
- Installation has three phases: download (showing downloaded / total size), extract files, first-time setup. Each phase has four states: pending, in progress, done, failed. When the network drops, the reason is stated and the downloaded part is kept; "Resume download" continues from where it stopped. When finished, "Start" appears on the same screen.

## Runtime configuration

- A runtime's settings live in runtime configurations, grouped by runtime (PRoot, chroot-ng, chroot). Each group has a "Default" configuration that can be edited but not deleted, and more can be created. "Runtime configurations" in Settings lists them all with how many environments use each.
- Environments refer to a configuration rather than copying it: editing one changes every environment that uses it, and the editor says how many do. To change a single environment, "Copy as new configuration" in the editor and edit the copy. Deleting a configuration moves its environments to their runtime's default.
- The confirmation page of a new environment has a "Configuration" row under the runtime, and the details page has one in "Manage". It lists the runtime's configurations to pick, edit, or create on the spot without going to Settings; one created there is selected. Changing the runtime moves the environment to the new runtime's default, since a configuration belongs to one runtime.
- The editor shows only what the runtime uses: all have phone storage, extra folders (path on the phone and in the environment, optionally read-only), and DNS; PRoot adds "Act as root"; chroot adds separate namespaces, memory and CPU limits, and a read-only system, plus a host name once namespaces are separate. Only what the engine can do is listed: the bundled ruri has no capability dropping or seccomp, so neither is offered.
- Runtimes are named as engine plus privilege in parentheses: PRoot (User), chroot-ng (User), chroot (SU), AVF (VM); the Chinese names add the kind ("环境", "虚拟化"). Native Termux is not one of them. The parentheses show at a glance whether root is needed; where a runtime is chosen, each option still has a "No root needed / Root required" line for people who do not know SU or User. Where several runtimes share one line, such as a plugin's scope, only the engine names are used.
- Like chroot-ng, chroot is checked when creating, editing, and starting: without root, on an unsupported device, or for an unsupported environment, the option is dimmed with the reason in its first line ("Root required, but this device is not rooted", "Root required, but your Android device is not supported", "Root required, but the selected environment is not supported"); a start that fails a check shows the start failure with the same reason. Root can be revoked and the system updated, so every start checks again.

## Terminal

- The top bar is always present: back, environment badge and name, "Session N · directory", switch session (the count is shown inside the icon), paste, more (reset terminal, keep screen on, IME composition, close session). With IME composition on, candidate text floats at the cursor and only reaches the terminal on Enter; plain typing is unaffected, and a held Ctrl or Alt still acts as a shortcut.
- The terminal area keeps native text selection and does not take over gestures; tapping the terminal area brings up the keyboard. Terminal colors stay dark under both light and dark themes.
- Switch session: in phone portrait, switch, create, and close from a bottom list; at widths of 600 dp and above, a session tab strip is shown below the top bar. Closing a session that still runs programs asks for confirmation first.
- Extra keys follow the Termux default two rows, merged into one row in landscape; the soft keyboard toggle is fixed at the far right. When a physical keyboard is connected, the extra keys are hidden and the soft keyboard toggle moves to the top bar.

## Plugins

- Marketplace: search, filters (All / Installed / Updates, plus a separate "Available in my environments" checkbox). Each row: plugin icon, install state, name, summary, developer and install count, applicable environments.
- Details: install or update button and enable switch, which environments it is installed to (changeable), applicable environments, "What it changes" (two groups, Interface and Runs, noting they are declared by the developer and that plugins run with the user's permissions), about, what's new, source (source code, report an issue, license), uninstall (with confirmation explaining that data is deleted).
- When installing, choose which environments use the plugin. What a plugin can change and how it runs is in "Plugins" in [runtime.en.md](runtime.en.md).
- When an update uses more extension points or execution capabilities, the additions are listed first; if the user declines, the old version stays in use.
- "Verified" only means the developer's identity was checked, not that the plugin is safe, and the wording says so. Like "Download a distribution", each marketplace item carries an official or community tag.

## Settings

Permissions (Background: notifications, unrestricted battery use, display over other apps, phone maker background rules; Files and installs: all files access, install unknown apps; when the first three basic permissions are missing, the home page reminds above "Continue", with "Don't remind me" and "Open settings"), appearance mode three-segment button (System default / Light / Dark), theme color (System colors, Mist blue, Pine green, Terracotta), language (System default / 简体中文 / English / Français / Bahasa Indonesia / 日本語 / 한국어; synced with the system's "App languages" since Android 13, saved by the app itself on earlier versions. Switching does not rebuild the page: a snapshot of the current screen covers it and fades out once the new language is drawn, keeping page state and scroll position), default start page, environment page display, sync, SSH keys, AI assistant, debug tools (debug and demo builds), about. SSH authentication methods also use a three-segment button: Password, SSH key, Security key (shows FIDO2 when it does not fit).

Permission groups follow the original ZeroTermux. The home page only reminds about the three that affect basic use; other permissions are requested when they are needed, and feature permissions such as camera, contacts, and SMS are left to the plugins that need them. Asking for every permission in turn at first launch would scare first-time users.

## SSH connection

Connecting takes three steps in one dialog: reach the host and check its host key, sign in with the chosen method, and answer the host's sign-in questions.

- On the first connection, the key the host presents is shown (algorithm and SHA256 fingerprint); after checking it the person chooses "Trust and connect", and the key is saved with the host. Later connections with the same key sign in without asking.
- When the key differs from the saved one, the title says "Host key changed" in the error color and lists the key from the last connection and this one. The default button is "Don't connect"; "Trust new key" sits on the left in the error color, and closing the dialog also means not connecting. A changed key may mean someone is posing as the host, so it must not be easy to click through.
- When the host asks keyboard-interactive questions (such as a two-factor code), each prompt gets its own field; the host's instruction and prompts are shown as sent, without translation. Rejected answers are explained under the fields and cleared.
- A dropped session reconnects on its own, waiting longer between attempts; under the terminal it shows "Connection lost. Reconnecting." and the attempt number, with "Stop". After repeated failures or a stop it shows "Disconnected" with "Reconnect" and "Close session". The screen keeps its contents while disconnected but takes no input.

"Host key changed", "Host asks for a verification code" and "Network down" in the debug tools reproduce these three cases.

## SSH keys

"SSH keys" in Settings lists two groups, keys and security keys; each row shows the type, passphrase or PIN, and how many hosts use it. "Add" can generate a new key (Ed25519 / RSA 4096, passphrase optional), import from a file, or register a security key (a PIN can be required; touch it when registering). When connecting, a key with a passphrase asks for it first; a security key first waits for insertion, asks for a PIN when needed, then waits for a touch. The waiting steps proceed automatically once the key responds, and timeouts can be retried or the authentication method changed. When a passphrase or PIN is wrong, the input explains and clears so it can be re-entered; waiting for a touch during registration has the same timeout. The details page shows the public key (copy, share, with instructions to add it to authorized_keys), the fingerprint, and the hosts using it; the key can be renamed and deleted. After deletion, the hosts and SFTP sync that used it must choose an authentication method again. SSH hosts and SFTP sync pick their authentication method directly from these keys, and the selection menu can also generate or import one on the spot. The same key is often used for several hosts and sync; managing keys in one place keeps a single copy and shows what is affected when a key changes or is deleted. Keeping a separate copy per host is not adopted.

## Sync

"Sync" in Settings has three parts: connection (one of WebDAV, Workers or SFTP, with its address and credentials), actions (sync now, restore from remote), and private-key sync (setting, changing and removing the sync passphrase); the bottom line shows when the last sync ran and how it ended. Connection changes take effect only after saving; once saved, the Workers token and WebDAV password fields show only dot placeholders — the interface never reads the plaintext back. When a saved value can no longer be opened (for example the Keystore key was lost) the field drops the dots and explains it must be entered again; clearing it stays available.

Conflict rule: the side with the newer modification time wins. "Sync now" lets the newer of this device and the remote overwrite the other (upload when local is newer, download when remote is); "restore from remote" always lets the remote overwrite this device. Before anything is overwritten a confirmation lists the categories that would be overwritten (SSH hosts, runtime profiles, plugins, appearance and language, SSH private keys) and the key count; when this device holds unsynced changes and a restore is requested, the dialog additionally warns that they will be discarded. Restoring with no sync data on the remote fails with an explanation instead of clearing the device. The sync passphrase is asked only when keys must be encrypted or decrypted, and nothing is written before it is entered; a wrong passphrase and a tampered keys file report the same "wrong passphrase or changed data" message without distinguishing them.

Failures show one sentence per kind: unreachable, authentication refused, wrong passphrase, unrecognized remote format, remote error, no remote data, local failure, unreadable saved password or token; raw exception text never reaches the user. SFTP sign-in reuses the SSH connection dialog, and the trusted host key is kept in the sync configuration, invalidated when the address changes.

## AI assistant

- "AI assistant" in Settings has four groups of cards:
  - the "Use AI assistant" switch, off by default;
  - connection: after saving it shows a summary (format, address, model, whether the key is saved), can test the connection, edit, and delete; when filling in, the API format offers "OpenAI" or "Anthropic", a line below explains which services each suits, the address is prefilled by format, the model can be picked from the provider's list, the key can be toggled visible, the address accepts only https — http only for localhost and for IP addresses on the device or a local network (127.0.0.1, 10.x, 172.16–31.x, 192.168.x and the matching IPv6 ranges), so a self-hosted model server at home works; that traffic is cleartext and relies on the user's own network — and anything else is explained under the input;
  - confirmation before running: run read-only commands and confirm the rest (default), confirm every command, run everything; commands that read keys, environment variables, or other sensitive content always ask for confirmation first;
  - in the terminal: include environment details (distribution and current directory, on by default).
- Terminal: when enabled and a connection is set, an AI button appears in the top bar. Tapping it opens a bottom panel to write a task, or tap one of the three common tasks, then press "Start". The AI keeps operating in the current session: each step asks the AI what to do next, types and runs the command, reads the output, and asks again, until the AI reports completion or the person presses Stop.
  - a step only counts as done once the command really finishes: the agent appends an end marker after the command and only reads the output and asks the AI for the next step after the marker echoes back, so it never sends the next command while one is still running; a command that never ends (waiting for input, entering another program) is interrupted after a timeout and the interruption is handed to the AI; when the session exits or its connection drops mid-task, the task stops at once and says so, never reporting a finish it did not reach;
  - the bar above the input area shows "AI is operating the terminal", the current step, and "Stop"; the AI marker breathes and blinks while working;
  - when confirmation is needed, the bar shows the command and its purpose, with buttons Stop, Skip, and Run; control characters in the command are drawn as visible marks (␍ and so on), so nothing invisible hides in the confirmation bar;
  - when finished it shows a result sentence and "Done"; when stopped it shows "Stopped. The terminal is yours again."; when the session ended early it shows "The session ended or the connection dropped before the task finished."; when a required step was skipped, the result truthfully says it was not completed;
  - commands run by the AI are marked with ✦ in the terminal; during AI operation, keyboard input and extra keys all pause;
  - the task and each session's state are held by the view model and continue after leaving the terminal page or rotating the screen;
  - when the AI waits for confirmation in another session, that session's tab, session list row, and switch button carry a marker;
  - while the AI is operating, closing the session asks for confirmation first, and "Reset terminal" does not appear in the menu.
- After turning off the AI assistant, no AI marks appear in the terminal and ongoing tasks stop immediately; the settings home keeps this row for turning it back on.
- The top of the bottom panel states the model and what is attached to each request. The output of commands the AI runs is always sent to the AI, because the loop needs it to decide the next step.
- Connections support only two formats, OpenAI (Chat Completions) and Anthropic (Messages API), which cover most providers and local model servers; there are no per-provider presets. The assistant is off by default, so people who do not want it never see it and terminal content is never sent to a third party.
- The API key is sealed with the Android Keystore (the same mechanism as SSH private keys), never stored in plaintext, and cleared when the connection is removed; the UI only shows "saved" or "not set", never the key itself.
- Each request carries only: the system prompt, the task, the distribution and current directory when "include environment details" is on, and each executed step's command text plus the output read back from the terminal screen — never the screen image itself. Output truncation rules: at most 500 characters per line, the last 60 lines or about 4000 characters per step, about 48000 characters across all steps, overflow replaced by a marker, and at most 25 steps per task. The tail is kept because results and errors are at the end.
- Each reply from the model must be one JSON object: the next command (with a one-line purpose) or a report that the task is done; a reply that is not this shape, or a command containing a newline or other untypeable content, is treated as "the answer could not be read", never guessed.
- A failed request shows wording for its reason: no connection set, unreachable, timeout, key rejected, too many requests, refused by the service, service error, unreadable answer, or other error; raw error codes and exception text never reach the person.
- Read-only is decided on the device from the command text, not from a flag given by the AI (a wrong flag from the model would bypass confirmation), and symbolic links are not resolved:
  - control characters (CR submits the line early, LF chains a second command), pipes, redirections, command substitution, `;`, `&`, `!`, backslashes, a `VAR=` prefix, or a command name containing `/` always count as changes;
  - only the listed read-only tools count as read-only, plus `command -v`, `ps` whose arguments all sit in its safe list, `find` without writing or executing, `tail` without following, `file` without compiling magic files, `date`/`hostname` without arguments, and known tools with `--version`/`--help` alone; `git` is never read-only: a repository's config can make even `status`/`diff` run hooks, filters or a pager, and the on-device check cannot see that config;
  - `ps` safe arguments are only `aux`, `ax`, `-A`, `-a`, `-ef`, `-f`, `-l`, `-u`, `-w`, `-ww`, `--no-headers`, `--version`, `--help`; forms like `ps e` print every process's environment variables;
  - file-reading tools (cat, head, tail, grep, wc, file, stat, find, ls, du) must also not recurse, have no `*`, `?`, or `[` in arguments, and use no absolute path, no path starting with `~`, and no `..` segment;
  - when an argument contains `.ssh`, `.gnupg`, `.env`, `.netrc`, `.npmrc`, `.pypirc`, `.git-credentials`, `.aws`, `.kube`, `.docker`, `shadow`, `id_rsa`, `id_ed25519`, `id_ecdsa`, or ends in `.pem`, `.key`, `.p12`, `.pfx`, the command asks first even if read-only; `printenv` and other commands that read environment variables are not read-only. The output always goes to the model provider, so reading a key means handing it over.
- By default only read-only commands run unasked, which limits mistakes to what a person approves; people who want to can switch to running everything, but commands that read keys, environment variables, or other sensitive content and commands with invisible characters still ask first in every mode.
- Not adopted: only filling commands into the command line (multi-step tasks would need copying each command); always running everything automatically (not a suitable default risk); a new session for the AI (tasks usually continue in the current directory and environment).

## Long-press icon and repair mode

Long-pressing the app icon: continue using an environment, new session in that environment, connect to the most recent SSH host ("Add SSH host" when there are no hosts), plugin marketplace. These four entries are generated dynamically with state; repair mode is a fixed entry that stays reachable even when the app cannot start normally. Repair mode is a static shortcut because it must not depend on the app having run once. Launcher3 shows at most 4 items, with static entries first, so the plugin marketplace does not appear on Pixel; this trade-off is accepted. Repair mode does not load plugins or run startup scripts; it can reset environments that failed to start and disable all plugins.

## About and icon

The About page shows the icon, version and build type, a summary, a link to this project's source code, and open source licenses (which open the licenses page). The licenses page lists every component shipped in the APK (runtime libraries and UI libraries); each entry opens a detail page with the name, version, license and purpose, a link to the upstream source; components that were modified get a section describing the changes and linking to the corresponding source packages on the release page, and the page ends with the full license text, selectable for copying. Both the licenses page and its detail pages use an arrow to go deeper. Links that leave the app use an external-link icon.

The app icon is three stacked session cards plus a prompt; the source file is `doc/icon/zerotermux-next-icon.svg`. The background is currently the light background #F9FBFD of the default theme and is planned to change together with the app background. There is also a monochrome layer (`ic_launcher_monochrome`) for the themed icons introduced in Android 13: the back two cards keep only their edges, and the prompt is cut out of the front card.

## Prototype acceptance

On an Android emulator, check light, dark, Chinese, English, 150% font size, and landscape; confirm every tappable element has an accessibility name.
