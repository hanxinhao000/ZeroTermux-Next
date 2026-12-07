[中文](design.md)

# ZeroTermux‑Next Design Document

## Product positioning

ZeroTermux‑Next is a Linux environment manager for Android. The home page lists local environments and SSH hosts; the terminal and other tools are entered from the corresponding environment or session. The long-term direction is to let users resume the same development environment on a mobile device, editing code, using the terminal, and using AI development tools in it. The first-run and creation flows are designed for people encountering Linux for the first time.

Important trade-offs and their reasons are recorded in the [decision records](decisions/README.en.md).

## General rules

- **Alignment**: icons, body text, and group titles inside lists and cards are uniformly 16 dp from the card edge, and the whole page is arranged along the same vertical line.
- **States**: only states that need attention show a dot and a state word: running (green), starting (yellow, spinner), could not start (red). Idle environments do not say "stopped" or "available"; the button at the end of the row explains the state.
- **Info rows**: multiple pieces of information are joined with " · "; each item never breaks internally, and when space runs out the whole item moves to the next line.
- **Primary actions**: page-level primary actions sit at the right of the title row; in-row primary actions sit at the end of the row with a text label; primary buttons of forms and flows align right.
- **No hint sentences to patch design gaps**: operations that cannot be performed must not appear, for example Native Termux does not enter multi-select; of the two switches under "environment page display", at least one stays on, and turning off the last one turns the other on automatically.
- **Color**: the theme color determines the tone of the whole interface; the base color and every surface layer are generated from the selected color. Each environment uses its distribution's own color as its badge border to tell environments apart.
- **Motion**: every state change has a transition. Entering the next level of page pushes in from the left, going back reverses; bottom bar switches cross-fade; list insertions and removals move smoothly; buttons, states, switches, and titles fade in and out in place; the theme and light/dark colors all transition together. Pages take about 300 ms, local changes about 150 ms, following the system "remove animations" setting.

## Launch and back

- Returning from the background keeps the page left open (`singleTask` and saved state).
- After a normal exit, reopening enters the default start page. A single "Continue <environment> · <time>" row at the top of the home page returns to the most recent session when tapped; it is not shown when there is no session.

## Bottom bar

Three tabs: Environments, Sessions, and Plugin marketplace, arranged with equal width; the selected tab fades in and out. Which page opens by default is chosen in Settings.

## Home

| Section | Design |
| --- | --- |
| App bar | Wordmark and prompt marker; "＋ Add" on the right (when there is content) and Settings |
| Permission reminder | Shown above "Continue" when basic permissions are missing, listing the missing permissions; buttons "Don't remind me" and "Open settings" |
| Continue | One row: environment badge, name, relative time, arrow |
| First run | Recommends "Install Ubuntu" (with download size); other options: download another distribution, enable Native Termux, add an SSH host |
| Environments | Each row: distribution badge, name, runtime and size ("Virtual machine · AVF · 12.4 GB"), status line; at the end of the row, by state: Start / Open terminal / Continue / Retry; tapping the body opens details, long-press enters multi-select |
| SSH hosts | Same style as environment rows. The icon picks a distribution badge from the peer's `/etc/os-release` after the first connection, and a generic server icon when unrecognized; the subtitle shows the system name and last connection time; "Connect" at the end of the row, tapping the body edits |
| Multi-select | The top bar shows the selected count and select-all; the bottom bar has export and delete; when only one item is selected the delete confirmation names it |

## Sessions

Sorted by most recent use, in two groups: "Local sessions" and "Remote SSH sessions". Each local session row: environment badge, "<environment name> · Session N", directory, last command, relative time; each remote session row: host icon, "<host name> · Session N", address. Tapping returns to that session. When there are no sessions, an empty state and "Back to environments" are shown.

## Environment details

In order: identity area (56 dp badge, name with edit, runtime, status) and primary actions (continue or open terminal, new session, stop); when running, runtime information is shown (uptime, memory, CPU, and trend line); this environment's sessions (directory and last command); plugins installed to this environment; manage (export, delete).

## Create environment

- Three sources each with one line of explanation: download a distribution, import from a file, Native Termux. The distribution list uses each distribution's own badge. "Import from a file" also accepts backup packages from the original ZeroTermux; after import they become a Termux environment (see [decision 0017](decisions/0017-legacy-backup-import.en.md)).
- The confirmation page pre-fills the name; when it matches an existing environment it is numbered automatically, for example "Debian 13 (2)", and can be edited. The confirmation page offers a runtime choice (PRoot or chroot-ng): each option's first line states "No root needed" on its own (both names are easily mistaken for tools that need root), and the second line explains the difference; chroot-ng carries an "Experimental" tag. When the device or the selected environment does not support chroot-ng, it is still listed but cannot be selected, and the first line states the reason.
- Edit (the pencil next to the name) can change the name; distribution environments can also switch runtime, and both use the same files. If the runtime is changed while running, the save button becomes "Stop and save" (see [decision 0018](decisions/0018-rootfs-runtime-choice.en.md)).
- Installation has three phases: download (showing downloaded / total size), extract files, first-time setup. Each phase has four states: pending, in progress, done, failed. When the network drops, the reason is stated and the downloaded part is kept; "Resume download" continues from where it stopped. When finished, "Start" appears on the same screen.

## Terminal

- The top bar is always present: back, environment badge and name, "Session N · directory", switch session (the count is shown inside the icon), paste, more (reset terminal, keep screen on, close session).
- The terminal area keeps native text selection and does not take over gestures; tapping the terminal area brings up the keyboard. Terminal colors stay dark under both light and dark themes.
- Switch session: in phone portrait, switch, create, and close from a bottom list; at widths of 600 dp and above, a session tab strip is shown below the top bar. Closing a session that still runs programs asks for confirmation first.
- Extra keys follow the Termux default two rows, merged into one row in landscape; the soft keyboard toggle is fixed at the far right. When a physical keyboard is connected, the extra keys are hidden and the soft keyboard toggle moves to the top bar.

## Plugins

- Marketplace: search, filters (All / Installed / Updates, plus a separate "Available in my environments" checkbox). Each row: plugin icon, install state, name, summary, developer and install count, applicable environments.
- Details: install or update button and enable switch, which environments it is installed to (changeable), applicable environments, "What it changes" (two groups, Interface and Runs, noting they are declared by the developer and that plugins run with the user's permissions), about, what's new, source (source code, report an issue, license), uninstall (with confirmation explaining that data is deleted).
- When installing, choose which environments use the plugin.

## Settings

Permissions (Background: notifications, unrestricted battery use, display over other apps, phone maker background rules; Files and installs: all files access, install unknown apps; when the first three basic permissions are missing, the home page reminds above "Continue", with "Don't remind me" and "Open settings"), appearance mode three-segment button (System default / Light / Dark), theme color (System colors, Mist blue, Pine green, Terracotta), language (System default / 简体中文 / English; synced with the system's "App languages" since Android 13, saved by the app itself on earlier versions), default start page, environment page display, sync, SSH keys, AI assistant, debug tools (debug and demo builds), about. SSH authentication methods also use a three-segment button: Password, SSH key, Security key (shows FIDO2 when it does not fit).

## SSH keys

"SSH keys" in Settings lists two groups, keys and security keys; each row shows the type, passphrase or PIN, and how many hosts use it. "Add" can generate a new key (Ed25519 / RSA 4096, passphrase optional), import from a file, or register a security key (a PIN can be required; touch it when registering). When connecting, a key with a passphrase asks for it first; a security key first waits for insertion, asks for a PIN when needed, then waits for a touch. The waiting steps proceed automatically once the key responds, and timeouts can be retried or the authentication method changed. When a passphrase or PIN is wrong, the input explains and clears so it can be re-entered; waiting for a touch during registration has the same timeout. The details page shows the public key (copy, share, with instructions to add it to authorized_keys), the fingerprint, and the hosts using it; the key can be renamed and deleted. After deletion, the hosts and SFTP sync that used it must choose an authentication method again. SSH hosts and SFTP sync pick their authentication method directly from these keys, and the selection menu can also generate or import one on the spot.

## AI assistant

- "AI assistant" in Settings has four groups of cards:
  - the "Use AI assistant" switch, off by default;
  - connection: after saving it shows a summary (format, address, model, key saved), can test the connection, edit, and delete; when filling in, the API format offers "OpenAI" or "Anthropic", a line below explains which services each suits, the address is prefilled by format, the model can be picked from the provider's list, the key can be toggled visible, and an invalid address is explained under the input;
  - confirmation before running: run read-only commands and confirm the rest (default), confirm every command, run everything; commands that read keys, environment variables, or other sensitive content always ask for confirmation first;
  - in the terminal: include environment details (distribution and current directory, on by default).
- Terminal: when enabled and a connection is set, an AI button appears in the top bar. Tapping it opens a bottom panel to write a task, or tap one of the three common tasks, then press "Start". The AI keeps operating in the current session; see [decision 0015](decisions/0015-ai-operates-terminal.en.md):
  - the bar above the input area shows "AI is operating the terminal", the current step, and "Stop"; the AI marker breathes and blinks while working;
  - when confirmation is needed, the bar shows the command and its purpose, with buttons Stop, Skip, and Run;
  - when finished it shows a result sentence and "Done"; when stopped it shows "Stopped. The terminal is yours again."; when a required step was skipped, the result truthfully says it was not completed;
  - commands run by the AI are marked with ✦ in the terminal; during AI operation, keyboard input and extra keys pause (page keys excepted);
  - the task and each session's state are held by the view model and continue after leaving the terminal page or rotating the screen;
  - when the AI waits for confirmation in another session, that session's tab, session list row, and switch button carry a marker;
  - while the AI is operating, closing the session asks for confirmation first, and "Reset terminal" does not appear in the menu.
- After turning off the AI assistant, no AI marks appear in the terminal and ongoing tasks stop immediately; the settings home keeps this row for turning it back on.
- The top of the bottom panel states the model and what is attached to each request.

## Long-press icon and repair mode

Long-pressing the app icon: continue using an environment, new session in that environment, connect to the most recent SSH host ("Add SSH host" when there are no hosts), plugin marketplace. These four entries are generated dynamically with state; repair mode is a fixed entry that stays reachable even when the app cannot start normally. Launcher3 shows at most 4 items, with fixed entries first, so the plugin marketplace does not appear on Pixel (see [decision 0009](decisions/0009-launcher-shortcuts.en.md)). Repair mode does not load plugins or run startup scripts; it can reset environments that failed to start and disable all plugins.

## About and icon

The About page shows the icon, version and build type, a summary, a link to this project's source code, and open source licenses (Termux, ZeroTermux, AndroidX, Material Symbols, Debian and Ubuntu logos). Links that leave the app use an external-link icon; links that go to the next page use an arrow.

The app icon is three stacked session cards plus a prompt; the source file is `doc/icon/zerotermux-next-icon.svg`. The background is currently the light background #F9FBFD of the default theme and is planned to change together with the app background. There is also a monochrome layer (`ic_launcher_monochrome`) for the themed icons introduced in Android 13: the back two cards keep only their edges, and the prompt is cut out of the front card.

## Prototype acceptance

On an Android emulator, check light, dark, Chinese, English, 150% font size, and landscape; confirm every tappable element has an accessibility name.
