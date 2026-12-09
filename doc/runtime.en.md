[中文](runtime.md)

# Runtime core

This document holds the current rules and reasons for the runtime engines, backup and export formats, the download catalog, and plugins. How they appear in the interface is in [design.en.md](design.en.md); where the code lives is in [ARCHITECTURE.en.md](ARCHITECTURE.en.md). To change a rule, open an issue to discuss it first; once it is accepted, change this document in the same PR.

## Runtime engine

- The runtime engine is [termux/proot](https://github.com/termux/proot), shared by Termux environments and distributions. The engine sits behind the backend interface, so the interface and environment management do not depend on PRoot's arguments and engines can be replaced or added later.
- PRoot, its loader, and its dependency libraries are packed into the APK as native libraries (`lib*.so`) and executed from the native library directory; programs inside an environment are loaded by the loader, never executed directly. Since Android 10, apps with targetSdk 29 or higher cannot execute programs in their data directory, and this project targets 35. Dependency library names are rewritten at packaging time rather than symlinked to the native library directory at run time, because that directory's path changes when the app is updated.
- Native libraries use `useLegacyPackaging`: they are extracted to the native library directory at install time, because the PRoot loader is a static program executed by path and must be a real file on disk. The 16 KB page requirement is not relaxed by this: every `.so` in the package must align its LOAD segments to 16 KB, which `checkNativeAlignment` verifies at build time.
- Termux environments use the official bootstrap and official package repository unchanged and keep the `/data/data/com.termux/files/usr` prefix: PRoot binds the app directories to `.../files/usr`, `.../files/home`, and `/data/data/com.termux/cache`, clears the host environment variables before entering, and runs the bootstrap's own second-stage script after installation. No rewriting process has to be maintained, and original ZeroTermux backups run directly.
- Distributions start with the rootfs as root, with arguments following proot-distro (fake root, `--link2symlink`, `--sysvipc`, `--kill-on-exit`, binding `/dev`, `/proc`, `/sys`, `/dev/shm`, and so on); `/proc` files Android does not let apps read are replaced with fake files.
- Measured on an Android 15 emulator (arm64): in a Termux environment, 33 common packages with their dependencies, 126 packages in total, all run after installation; C, Go, Rust, and Java compile, and npm and pip install over the network. In Debian 13, apt, gcc, HTTPS, and switching users all work. The cost is slower process start: starting 1000 processes in Debian takes 5.7 seconds, configure scripts and large builds slow down noticeably, and pure computation is barely affected.

Not adopted:

- Relaying the upstream repository with the prefix rewritten to a generic path and re-signed: under targetSdk 35 programs in the data directory still cannot be executed, and the rewriting process would need maintenance forever.
- Lowering targetSdk to 28: the app could not be listed in mainstream app stores and would miss new system behavior.
- Shipping a prebuilt PRoot in assets and executing it from the data directory: depends on targetSdk 28.

## Runtime for distributions

- Distribution environments can use PRoot or [chroot-ng](https://github.com/sylirre/fake-chroot-ng), with PRoot by default. Both use the same rootfs and handle hard links compatibly, so switching only needs a restart. Termux environments have no such choice: under chroot-ng clang crashed and git and dpkg failed in tests.
- chroot-ng handles system calls in-process with seccomp instead of ptrace. On the same Debian 13 rootfs, starting 1000 processes took 0.86 seconds (PRoot 5.7) and walking /usr took 0.33 seconds (PRoot 3.8); compiling, apt, and scripts run 7 to 11 times faster. It is still in early development, so PRoot is the default and only people willing to try choose it.
- chroot-ng needs arm64, must work in an on-device probe (seccomp available, execmem allowed), and the selected rootfs must run under it. Like PRoot it is packed into the APK as a native library, compiled from source at a pinned commit. At launch the app runs `libchrootng.so --probe` (`environment/data/RuntimeProbe`); when seccomp, execmem, or the architecture fails, the runtime check reports unsupported rather than guessing.
- No automatic fallback: when chroot-ng fails, the error is reported as it is and the user decides whether to switch back to PRoot.
- Rooted devices get a third runtime, "Needs root · chroot", with [ruri](https://github.com/RuriOSS/ruri) as the engine: it runs as root through `su -c`, so the rootfs is a real root directory without PRoot's syscall interception. Like the other engines it is cross-compiled with the Android NDK from a pinned commit into a static executable packed into the APK.
- chroot's su resolves through the app's PATH (`runtimePaths`' `suPath`, which `RuntimeProbe` shares), so Magisk's su does not have to sit at a default PATH entry. `RuntimeProbe.requestRoot` owns when root is asked for and how the answer flows: opening the app never executes su — `su -c id` runs only when the chroot runtime is picked (create or edit) or a chroot environment starts; allowed, refused and timed out are in-process states re-verified on every start, and the wording rules live in design.md.
- The chroot tunables (extra binds, shared storage, unshare, cgroup memory and CPU limits, DNS servers, hostname, read-only rootfs) are provided by the environment's runtime configuration scheme and stored per environment; this build has no libcap or libseccomp, so capability changes and seccomp filters are unavailable.
- Before a chroot environment is stopped or deleted, ruri must umount it cleanly (`ruri -U`) and /proc/mounts must show no leftover mounts under the rootfs; another project once lost its whole internal storage when an unclean umount let a recursive delete follow a live bind mount, so deletion is refused while any mount remains. Mount points are compared as canonical paths: /proc/mounts lists resolved paths while the stored rootfs path may reach the same directory through an alias like `/data/user/0`.
- Unpacking a rootfs cannot keep owners or special mode bits (the app may not set them), but non-default owners and setuid/setgid/sticky bits from the tar are recorded in the environment directory's `rootfs.owners.json`; before a chroot environment's first start — including the first start after switching to chroot — su runs `.restore-owners.sh` to restore them: `chown -R -h 0:0` over the whole tree, then the recorded owners, then the special bits (chown clears setuid, so every chmod comes after every chown); the unpacker creates the rootfs directory itself with app-private permissions, so after the bulk chown the script also runs `chmod 755` on it — a root-owned mode-700 top would lock the app out of its own environment and keep every guest user out of "/". The script runs as root on the host and an absolute symlink inside the rootfs points at the phone's own files, so every chown carries `-h` (toybox's `-R` never enters symlinked directories, verified on device) and chmod — which has no no-dereference form — only ever names a real file or directory; before a line is written each entry is checked on disk: no parent may be a symlink, the resolved path must stay inside the resolved rootfs, and the file must still exist — failing entries are dropped and logged, and a link entry gets its owner restored but never its mode bits. The `.owners-restored` marker makes it run once; a failure leaves no marker and the next start retries. Until the marker lands the environment always reads Stopped and refuses new session records: opening a terminal while "Ready" spawns ruri through SessionHost without passing start(), so the restore would be skipped and owners and mode bits would stay wrong.
- Deleting an environment ends its terminal sessions and waits for the processes to exit before touching files; the file delete is the one shared implementation that never follows symlinks. A chroot environment — or one that already ran the ownership restore — can hold root-owned files the app cannot remove, so those directories go through `su -c 'rm -rf'`, which first proves /proc/mounts has nothing under the whole environment directory — not only under rootfs/, since rm -rf reaches everything inside it; when the delete does not finish, the environment record stays so it can be retried instead of becoming an orphaned directory.

Not adopted:

- burrow: also avoids ptrace and measured slightly faster, but the project is too new and has a single maintainer.
- Automatically picking the faster engine and falling back on failure: users would not know which engine an environment really uses, and errors would be hard to diagnose.
- Droidspaces: requires a custom kernel.
- chroot-distro: depends on Python, adding a runtime dependency.
- Linux Deploy: no longer maintained.
- LXC: requires a custom kernel.

## Backup import and export

An original ZeroTermux backup package is a tar of `/data/data/com.termux/files` (`.tar.gz`, `.tar.bz2`, `.tar.xz`, and `.tar.Z` in older versions), usually named by time (`2024_05_01_12_30_00.tar.gz`) and stored in `xinhao/data/` on shared storage. It contains `data/data/com.termux/files/usr` and `home`, and its root may hold `xinhao_system.infoJson` recording the system name; a distribution is often embedded in `home` and run by a PRoot launch script inside the package.

- Import recognizes four formats:
  - Termux packages exported by this app: the same layout as the original, plus a `zerotermux-next.json` at the root (`format` set to `zerotermux-backup`); imported as a Termux environment from the recorded values, with the name prefilled.
  - Original backup packages (`.tar.gz`, `.tar.bz2`, `.tar.xz`; the older `.tar.Z` is not supported): `usr` and `home` are taken out. When an embedded distribution is recognized (from a launch script's `-r` argument, or a directory under `home` containing os-release), by default only the distribution is imported as its own distribution environment, with the Termux environment as an option; without an embedded distribution the package is imported as a Termux environment, with the name prefilled from `systemName`.
  - Distribution packages exported by this app: imported from the manifest in the package, with name, distribution, and runtime prefilled from the recorded values.
  - Plain rootfs archives (with `etc` and `usr` directly at the root, or the whole tree under `rootfs/`): imported as a distribution environment, with the distribution read from `etc/os-release`.
- A package whose programs are built for another architecture is not imported, and both architectures are stated.
- Exporting a Termux environment writes the original layout, so the original ZeroTermux can restore it and users can move between the old and new apps; the information this app needs goes into `zerotermux-next.json` at the root, which the original ignores when restoring.
- Exporting a distribution environment contains only the rootfs: `.tar.xz` (import also accepts `.tar.gz`, `.tar.bz2`, and uncompressed tar) whose root holds only `zerotermux-next.json` (`format` set to `zerotermux-rootfs`, plus `schema`, name, distribution, release, architecture, runtime, creation time, app version) and `rootfs/`. The package is smaller and does not depend on any version of Termux or PRoot.
- Packing happens inside the environment: the environment's own `tar` runs through the runtime engine as fake root, so owners, permissions, and hard links are as the distribution sees them, and PRoot's helper files on the device are left out; `/proc`, `/sys`, `/dev`, `/tmp`, and `/run` are not packed. On import the unpacker recreates whichever is missing as an empty directory at the rootfs top, leaving existing entries alone; `/tmp` is recorded as 1777 in the ownership manifest so the chroot first-start restore adds the sticky bit, while under PRoot it stays 0777. Importing with another engine or on another device gives the same result.

Not adopted:

- Keeping the original layout with the distribution inside Termux's home: PRoot would run inside PRoot, which is slow and fragile.
- Packing the rootfs directory on the device directly: it would carry PRoot's hard-link substitutes and replacement files.
- Putting the manifest inside the rootfs: it would add a file to the user's system.

To be verified: whether distributions installed with proot-distro by original users import correctly; whether the first `apt upgrade` succeeds after importing a very old backup; interface changes for several Termux environments.

## App sync

App configuration and SSH private keys can sync to the user's own storage. Syncing is triggered manually from the interface; configuration can also be uploaded automatically under the "Automatic sync" rules below when the app returns to the foreground. What syncs:

- App configuration: SSH hosts, runtime profiles, the manifest of installed plugins (plugin id, version and enabled flag, not the plugin files), and settings such as appearance and language.
- SSH private keys: stored separately, and only when the user sets a sync passphrase and turns key sync on; each record carries the key type name (ECDSA P-384, Ed25519, RSA 4096, etc.), so new types round-trip with the file.

Not synced: environments themselves (rootfs and backups have their own flows), AI keys, and sync's own credentials (the WebDAV password and the Workers token).

The sync payload is two objects; the three transports are only different places to keep them:

- `config.json`: plain JSON. The top level carries `format` (`zerotermux-sync`), `schema` (format version) and `modifiedAt` (the writer's local time, Unix milliseconds); the `config` section is organized by category (`sshHosts`, `runtimeProfiles`, `plugins`, `appearance`, `navigation`, `language`), and an absent section means that category is not synced. An unrecognized `format` or `schema` is refused outright; unrecognized sections are ignored, so later versions can add content without breaking older ones.
- `keys.ztenc`: the JSON list of private keys, encrypted with AES-GCM under a key derived from the sync passphrase, wrapped in a JSON envelope that likewise carries `format`, `schema`, `kdf`, `iterations`, `salt`, `iv`, `modifiedAt` and `data`. The KDF is PBKDF2-HMAC-SHA256 (currently 210,000 iterations, 16-byte salt), the same JDK built-ins the SSH key passphrase protection uses, so no new dependency; the parameters live in the envelope header so iterations can rise later without stranding written files. GCM also provides integrity: a wrong passphrase and a tampered file fail the same way. The sync passphrase itself is never stored or uploaded; it exists in memory only for one sync run. The WebDAV password and the Workers token are sealed with Android Keystore (the same mechanism as private-key material, under different aliases) and the interface only shows "set".

Transports:

- **WebDAV**: standard MKCOL/PROPFIND/GET/PUT with HTTP basic authentication, https only; http is allowed solely for the local test server through an internal switch — user configurations reject it.
- **SFTP**: reuses the SSH connection's authentication flow (the `ssh/` package), including host-key confirmation, trying the person's other keys in turn after the host's key is rejected and recording the accepted one as the host's key; files live in the user-chosen directory, created level by level when missing.
- **Workers**: the minimal Cloudflare Worker in `tools/sync-worker/`, authenticated by a bearer token, offering GET/HEAD/PUT on the two objects with version and modification time in response headers. A missing KV binding, a missing token and a wrong token answer `missing_kv_binding`, `missing_token` and 401 `unauthorized` respectively (every error also carries an `X-Sync-Error` header so HEAD replies, which have no body, report the same kind); the app maps each to its own failure message. The app depends only on this interface contract, not on Cloudflare — any service speaking the same protocol works. Three ways to deploy it:
  - **Deploy to Cloudflare button**: choosing Workers in the app's sync settings shows a "Deploy to Cloudflare" row that opens Cloudflare's deploy page; the same link can be opened directly at `https://deploy.workers.cloudflare.com/?url=https://github.com/hanxinhao000/ZeroTermux-Next/tree/main/tools/sync-worker`. The deploy page treats the `tools/sync-worker/` subdirectory as the repository root, provisions the KV namespace from its `wrangler.toml` and binds it as `SYNC_KV`, then asks for the `SYNC_TOKEN` secret during deployment: enter a long random string (e.g. from `openssl rand -hex 32`) and the same value in the app. The repository must be public.
  - **Dashboard paste**: no wrangler, npm or build step needed:
    1. In the Cloudflare dashboard open Workers & Pages, press Create, pick the Hello World template and deploy it;
    2. Open the new Worker, open its code editor, delete the default code, paste the whole `worker.js` and press Deploy;
    3. Under Storage & Databases → KV, create a namespace (any name, e.g. SYNC_KV);
    4. Back on the Worker, open Settings → Bindings and add a KV namespace binding: the variable name must be exactly `SYNC_KV`, bound to the namespace just created;
    5. In the Worker's Settings → Variables and Secrets, add a Secret named `SYNC_TOKEN` whose value is a long random string — keep it for the app;
    6. Copy the Worker's address (`https://<name>.<subdomain>.workers.dev`), choose Workers in the app's sync settings and fill in the address and the same token.
  - **wrangler**: run `wrangler deploy` in `tools/sync-worker/` (resource auto-provisioning needs Wrangler 4.45.0 or later); the first deploy creates the KV namespace and writes its id back into `wrangler.toml`. Set `SYNC_TOKEN` with `wrangler secret put SYNC_TOKEN`, the same value as above.

Conflict rule: syncing is a three-way merge; modification times no longer decide anything. The app stores the content both sides held after the last completed exchange as the baseline (`files/sync-baseline.json`; for keys it keeps only each key's id and content fingerprint, never key material). Every run compares local, remote and baseline item by item: when only one side changed relative to the baseline that side wins; an item both sides changed differently becomes a conflict the sync dialog resolves per item, and nothing is written until every conflict has an answer. A delete against an edit is a conflict; a delete against an unchanged side applies silently. A missing remote file claims the baseline's content, never "the remote deleted everything". The action on the page picks the shape: "sync now" exchanges both ways per the merge, "restore from remote" lets the remote overwrite this device wholesale; before either side is overwritten the confirmation lists separately what this device receives and what the remote receives. Before any overwrite the outgoing content is first kept as a snapshot (`files/sync-snapshots/`, at most 5 per side), which the settings page can restore to this device without uploading. Every write is conditional: the version token from the earlier read (the Workers version number, the WebDAV ETag, the SFTP content hash) goes back with the write; a remote that moved between read and write rejects it, the run re-reads and re-merges once, and a second rejection fails the run. A store that cannot offer a version token (a WebDAV server that sends no ETag) reports unsupported. SFTP has no native conditional write, so it approximates one — write a temp file, re-check the target's hash, then rename — leaving the narrowest possible window between check and rename. `modifiedAt` is display-only now. Interface rules are in design.en.md.

Automatic sync is controlled by the "Automatic configuration sync" switch on the settings page and is off by default; while off, behavior is exactly as with manual sync only. The rules:

- Only `config.json` syncs; private keys (`keys.ztenc`) always stay manual.
- It runs when the app returns to the foreground, the last successful sync is over 24 hours old and the local configuration changed since it — all three at once, never on a background timer. Failed and canceled runs do not count as successful.
- A run only uploads while the remote still matches the baseline, without an overwrite confirmation; when the remote changed relative to the baseline nothing is downloaded or overwritten: a clean merge is recorded as "remote has updates", conflicts as "conflicts need a choice", and the person decides the next step.
- When the run would need interaction (an SFTP first fingerprint, a password, a key passphrase or security key, an unreadable Workers token, and the like) no dialog opens; the run is abandoned and its failure kind recorded as the result.

Not adopted:

- One file for keys and configuration: the configuration is plaintext while keys must be encrypted; separate files let the passphrase protect only what needs it and let configuration sync without a passphrase.
- Encrypting the sync file directly with Android Keystore: Keystore keys cannot be exported, so files written on one device could not be opened after a reinstall; the sync passphrase is a secret the user remembers, which is what makes it the cross-device key.
- Fully automatic background sync: no timed wakeups and no automatic download of newer remote content; automatic sync covers only the "upload when local is newer" case, see above.

## Download site and catalog

- The app gets downloadable content only from the download site. Plugins and rootfs are listed in one catalog, `catalog.json`, with its signature `catalog.json.sig`: one catalog, one signature, and one set of download and verification code keep both the app and the site simpler.
- The download site has two addresses with the same content. The addresses are not kept in the repository; maintainers supply them at build time through a Gradle property or an environment variable. A build without them cannot download and does not show download entries. A path returns the file itself, and range requests (HTTP 206) are supported; the file name `README.md` is not used on the site (it is rendered as a page). Refreshing the catalog requests both sites and takes the first result with a valid signature; segments of a large file can come from both sites, and a failed segment is retried on the other.
- Signature: ECDSA P-384 / SHA-384 over the raw bytes of `catalog.json`, DER encoded and then Base64. The verification key must be on the secp384r1 curve, checked by its parameters rather than the algorithm name; P-256 is not accepted. The verification key stays out of the repository like the site addresses: it is injected at build time through the Gradle property `catalogPublicKey` or the environment variable `ZT_CATALOG_PUBLIC_KEY`, and a build that configures a site without it fails. The app verifies first and parses afterwards.
- Catalog format: top-level `schema`, `generatedAt` (Unix seconds, required), `items`. Each item has `kind` (`plugin` or `rootfs`), `id`, `origin` (`official` or `community`), `version`, `url` (a site-relative path without a leading slash, or a full https address), `sha256`, and `size`; files over 16 MiB also have `chunks` (`chunkSize` is the block size in bytes and `sha256` lists each block's SHA256 in order). Plugin items carry the full `manifest`, `developerVerified`, and `installs`; rootfs items carry `name`, `summary`, `distribution`, `release`, `arch`, `format` (`zerotermux-backup`, `zerotermux-rootfs`, `rootfs-tar`), `compression` (`xz`, `gz`, `none`), and `installedSize`, plus an optional `recommended` (boolean, at most one item true): the first-run card recommends that entry, taking its name and download size from the catalog; without the field there is no recommendation block. Community items also have the sharer `sharedBy` and the publication time `publishedAt` (Unix seconds). Any item may declare the runtime backends it supports in `runtimes` (`proot`, `chroot-ng`, and so on); without a declaration it supports all of them. For a rootfs item, only declared backends can be chosen when creating the environment or changing its runtime; a plugin item can only be installed into environments on declared backends. The sharer knows best which backends a package was tested on, and leaving it out adds no restriction. A rootfs item's `name` and `summary` are objects with both `en` and `zh`; a plugin's `manifest` follows the plugin.json rules, where `en` is required and `zh` optional.
- Rollback protection: only a catalog whose `generatedAt` is not earlier than the newest value this device has accepted is adopted; the baseline is stored on the device together with the cache record, so losing the cache itself does not lose it. A catalog without `generatedAt`, or with a non-integer or negative one, is rejected whole, and an older catalog counts as a failed site in the race.
- Community sharing continues an original ZeroTermux tradition: users upload packages to the site and maintainers review them before listing. Official rootfs images are fetched and verified by the site's generator through the upstream sync process and written into the catalog; the app does not read images.linuxcontainers.org at run time, so the list cannot break when a third-party page changes.
- The catalog is cached on the device; when the network fails the user is told plainly that the connection failed, and a cached list shows when it was cached.
- The maintainers generate and sign the catalog, and only they hold the signing key; the generation and signing tools are not in this repository.
- The downloader is shared by plugin packages, rootfs, and later features that download: files under 4 MB use one connection; larger files are split into ranges, starting with 8 connections and adding more while the total speed still rises by over 10%, up to 24.
- For weak signal, frequent drops, network switches, and public networks with sign-in pages:
  - resume is exact to the byte, and segment progress is saved every 256 KB or 2 seconds;
  - a segment is dropped and reconnected when connecting takes over 10 seconds or no data arrives for 20 seconds;
  - temporary errors are retried with growing delays (from 1 second up to 30, with random jitter), alternating between the two sites, and the download stops only after 5 minutes without progress, stating why; the user can continue it;
  - downloads pause without a network, continue automatically when it returns, and reconnect at once when the network type changes;
  - near the end, the segment with the most bytes left is cut in half and its back half goes to an idle connection;
  - every response's status code and `Content-Range` must match the request and the content must not be a web page; otherwise it counts as a failure and is never written to the file;
  - with `chunks`, each block is verified as soon as it completes and only bad blocks are downloaded again; the whole file and `size` are still verified at the end;
  - large downloads run in a foreground service with a notification, so moving to the background does not interrupt them.
- Environment installs (the rootfs and the initial Termux file pack) can be cancelled at any time: downloaded segments are kept and a later run resumes where it stopped, and an install parked offline for more than 30 minutes stops on its own so the foreground service is not held forever. A rootfs directory counts as installed only after first-time setup writes the `.rootfs-ready` marker, and Termux's home and tcache are created before the prefix lands, so a session never attaches to a half-configured system.
- A rootfs package unpacks into a staging directory and is renamed into the environment's rootfs only when complete: entry paths must stay inside the package root (including through symlinked parents), absolute paths and backslashes are refused; device nodes and FIFOs are skipped; symbolic links resolve by guest semantics — absolute targets map to the matching path inside the package, relative targets resolve from the link's directory with ".." never climbing above the root — and are stored as relative links; total unpacked file bytes are capped; a corrupt package (including a bad header) fails deterministically with a failure marker and is not retried automatically.

Not adopted: one catalog each for plugins and rootfs (two nearly identical formats and code paths); reading images.linuxcontainers.org directly in the app (depends on a third-party page structure and cannot list the original rootfs packages).

## Plugins

- A plugin is a `.ztplugin` file (zip) with the manifest `plugin.json` at its root; the rest is scripts, data files, and translations. The manifest states the id, name, version, developer, license, source URL, feedback URL, minimum app version, applicable environments, extension points used, execution capabilities needed (network, changing files in the environment, running in the background), and Chinese and English text.
- Plugins contain no Android code and the app loads no plugin code. Everything a plugin does is done by scripts running in the environment as the user, started through the runtime engine with the same permissions as commands the user runs in the terminal. This avoids the security problems and store policies around dynamic code loading, plugin authors only need shell or Python, and plugins can use the packages in the environment directly.
- Plugins can only fill fixed extension points, which the app displays with its own components, so plugin content matches the native interface and the terminal does not get crowded:

| Extension point | Plugin provides | How the app shows it |
| --- | --- | --- |
| Terminal colors | Color data | A color option in Settings; the user picks one |
| Extra keys | Key layout data | An extra keys layout option; the user picks one |
| Terminal action | Name and script, optionally a panel | An item in the "More" menu |
| Panel | Form or list structure (JSON), data from a script | A bottom panel or page |
| Environment info row | A script returning one line of text | A row on the environment details page |
| Runtime | Create, start, stop, and status scripts | A new environment type |
| Background task | Script and schedule | Status on the plugin page, can be stopped |

- The terminal top bar is not open to plugins.
- Script protocol: the app writes the request (kind, environment, entered values) as one JSON object to standard input; the script writes JSON with a boolean `ok` to standard output, and standard error goes to the log only. Every call has a timeout (info row 10 seconds, panel 30 seconds, terminal action 10 minutes, runtime and background task set by the caller) and a 256 KB output limit; past either, the script is stopped and the failure reported as it is. A failure shows the error text the script declared; otherwise the interface shows its own text for the failure kind.
- Package checks: entry paths must stay inside the package root, symbolic links are refused, entry count and unpacked size have limits, and every file the manifest references must exist. A version is installed at `<plugin>/<version>`, unpacked into a staging directory first and renamed into place; the text files `current` and `previous` name the current and previous versions, and the old version stays until the new one is confirmed, so it can be rolled back.
- A plugin package has two sources: a catalog entry or a `.ztplugin` file the user picks, both going through the same checks and confirm page, and neither counts as installed before confirmation. A catalog install first fetches the file through the shared downloader — a site-relative path is downloaded in segments from every site, a full https address only from its own host — and the confirm page opens only after `sha256` and `chunks` verify; progress is shown, the download can be cancelled, and failures state their reason (unreachable, verification, space, stalled, other).
- An update takes the same download and confirm flow: when the installed version is older than the catalog's, the details page offers the update and the confirm page lists the extension points and execution capabilities the new version adds; declining keeps the old version. An entry's `runtimes` limit which backends the plugin can be installed on; a plugin that only contributes data files (color schemes, key layouts) needs no script host and works on every backend.
- After installing, the app removes every write permission bit inside the version directory and records a content hash; every later start checks it again, and a plugin whose files no longer match is turned off, with the reason shown on its details page, until it is installed again. chroot-ng mounts the plugin directory read-only; under PRoot there is no read-only bind and the environment's default fake root passes permission checks as root, so the removed write bits do not stop writes — changes are caught by the integrity check at the next start and disable the plugin; a manifest corrupted past parsing disables the plugin the same way instead of dropping it from the list. A Termux environment changes no root directory, so plugin scripts can read and change all of the app's data — the integrity records included — and the details page says so for plugins that can run in Termux environments.
- "What it changes" on the plugin page is generated from the manifest and notes that it is declared by the developer and that the plugin runs in the environment as the user: on the interface side a plugin can only act through extension points, so the declaration matches reality; the execution side is not sandboxed, and the page says so.
- Repair mode does not load plugins or resume unfinished installs; plugins come back as they were on exit. Disabling every plugin for good is a separate, explicit action on the repair page.

Not adopted:

- Plugins carrying Android code: they could do anything, but the security and policy risks are large and the declaration could not match reality.
- WebView pages: style, accessibility, dark mode, and Chinese line breaking would be left to each plugin author.
- Scripts only, without panels: plugins that need settings would make users edit configuration files.

## Problem reports

When something goes wrong the app offers "Send report"; the upload happens only after the person confirms on the preview page. A crash report is likewise saved on the device first and the next launch asks whether to send it. Nothing is ever sent automatically, and there is no analytics or telemetry.

- The upload is `POST {base}/v1/reports` with `Content-Type: application/json; charset=utf-8` and one JSON report as the body. A 2xx answer counts as delivered; any other status or a network error shows as a failed send that stays on the page for the person to retry.
- The address is not in the repository: it is injected as the Gradle property `problemReportUrl` or the environment variable `ZT_PROBLEM_REPORT_URL`, the same way as the download site addresses. A build without it shows no entry points and installs no crash handler. Only https is accepted, in debug builds too; testing against a local http server takes a temporary code change that is not committed.
- Report format: `format` is `zerotermux-problem-report` and `schema` is the format version (currently 1). A receiver rejects an unknown `format` or a higher `schema`.
  - `kind`: `crash` (the app crashed), `start` (an environment could not start), `install` (an environment could not be installed), `ssh` (an SSH connection failed).
  - `code`: the app's own stable error code (such as `install.download`, `ssh.auth_failed`, or the exception class name for a crash); never the raw error message.
  - `occurredAt`: Unix milliseconds.
  - `app`: `versionName`, `versionCode`, `buildType`.
  - `device`: `manufacturer`, `model`, `android` (the system version name), `sdk`.
  - `environment` (optional): `runtime` (`proot`, `chroot-ng`, `chroot`, `termux`, `avf`, `plugin`), `distribution`, `system` (the remote system id for SSH).
  - `phase` (optional): the failed install step, `download`, `unpack` or `setup`.
  - `stack` (optional): the crash call stack, sanitized during assembly and limited to 120 lines and 48 KB.
- Never collected: terminal content, commands, file names, host addresses, user names, keys, tokens, or anything the person typed. Before assembly the call stack is sanitized by rule: configured sensitive values (host addresses, user names, environment names, key names) are replaced first, then URLs, `Bearer` and `key=value` credentials, absolute paths, IP addresses and long opaque tokens; code locations and exception class names survive. The rules live in `report/ProblemReport.kt` and have tests.
- The crash report is one JSON file in the app's private directory, deleted once the report is sent or the person declines; a corrupt file reads as absent.

Not adopted:

- Automatic upload, analytics, telemetry: when a report is sent must stay in the person's hands.

## Upstream sync

Every upstream the project depends on is registered with one file in `upstream/` (source, pinned version and checksums, license, purpose, sync and verification methods, special cases), and syncing goes through the single entry point `tools/upstream.py`, with the process in [upstreams.en.md](upstreams.en.md). Syncing is repetitive, verifiable work; written down as a process, anyone or any AI tool can complete it without relying on one person's memory.

- A sync must pass the build, the architecture check, the unit tests, and the upstream's registered verification; upstreams of the runtime core also go through the on-device test list.
- Upstreams delete old versions (the Termux repository usually keeps only the latest), so the sync process archives the pinned artifacts on this project's release page and the build prefers the archive; this also gives the corresponding source required by the GPL a fixed place.
- A new upstream is added together with its registry file in the same commit.
- Not adopted: separate scripts per upstream (scattered entry points); Renovate or Dependabot alone (they cannot cover Termux packages, the bootstrap, or rootfs images; they may later run alongside this process for standard dependencies).
