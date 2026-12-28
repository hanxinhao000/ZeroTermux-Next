English · [简体中文](doc/readme/README.zh.md) · [Français](doc/readme/README.fr.md) · [Bahasa Indonesia](doc/readme/README.id.md) · [日本語](doc/readme/README.ja.md) · [한국어](doc/readme/README.ko.md)

> [!IMPORTANT]
> **ZeroTermux-Next has moved.** Development continues at [ZeroTermuxDev/ZeroTermux-Next](https://github.com/ZeroTermuxDev/ZeroTermux-Next). Download releases from the [new Releases page](https://github.com/ZeroTermuxDev/ZeroTermux-Next/releases) and report issues in the [new issue tracker](https://github.com/ZeroTermuxDev/ZeroTermux-Next/issues).
>
> If you already cloned this repository, run `git remote set-url origin https://github.com/ZeroTermuxDev/ZeroTermux-Next.git` from your local checkout.

<p align="center">
  <img src="doc/icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>A new terminal experience, built from zero.</strong><br>
  从零开始的新终端体验
</p>

<p align="center">
  A Linux environment manager for Android, redesigned from ZeroTermux.<br>
  Android 上的 Linux 环境管理工具，由 ZeroTermux 重新设计而来。
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## Features

- **Distributions and Termux-compatible**: Download Linux distributions or enable Termux-compatible using the official repositories.
- **Multiple runtime engines**: Switch a distribution rootfs between PRoot, chroot-ng, and ruri chroot, with reusable configurations.
- **Local and SSH in one place**: Manage local environments and SSH hosts together, with multi-session switching, IME composition, hardware keyboard support, and automatic reconnection.
- **Backup and encrypted sync**: Export and import environments independently, browse home directories via the system file picker, and sync settings with AES-GCM encrypted SSH keys over WebDAV, Cloudflare Workers, or SFTP.
- **Plugins and AI assistant**: Extend color schemes, extra keys, panels, terminal actions, home and launcher entries, and background tasks via plugins, with dependencies installed automatically and plugin credentials sealed on the device. The terminal AI assistant holds multi-turn conversations over OpenAI- or Anthropic-compatible APIs.
- **Remote access and MCP**: Manage environments, sessions, and settings from a paired browser on the same local network, and let other AI clients connect over MCP. Permission templates limit what each one may do, and commands wait for confirmation on the phone.
- **Multilingual UI**: Simplified Chinese, English, French, Indonesian, Japanese, and Korean.

## Installation and requirements

Currently under development. No official release yet. 正在开发，尚未发布正式版。

- **Android**: 8.0 (API 26) or higher
- **Architectures**: `arm64-v8a`
- **PRoot (default)**: No root required, widest compatibility
- **chroot-ng (experimental)**: No root required, `arm64-v8a` only, requires system support; file operations run 2 to 5 times faster than PRoot ([measurements](doc/runtime.en.md#performance-of-chroot-ng-and-proot))
- **chroot (ruri)**: Requires root, requested only when selected or started

## Migrating from ZeroTermux

- Import original `.tar.gz`, `.tar.bz2`, and `.tar.xz` backups as well as standard rootfs archives.
- Embedded distributions inside original backups are separated into standalone environments by default, with the Termux environment optional.
- Exported Termux environments keep the original layout and can still be restored in original ZeroTermux.

## Building from source

Requires JDK 17, Python 3, make, and the Android SDK (including CMake and the pinned NDK). See the [development guide](doc/development.en.md).

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## Documentation

- [Design](doc/design.en.md): Product positioning, UI rules, and wording
- [Architecture](doc/ARCHITECTURE.en.md): Directory layout, layers, and constraints
- [Runtime](doc/runtime.en.md): Engines, backup formats, sync, and catalogs
- [Plugins](doc/plugins.en.md): Package layout, extension points, and script protocol
- [Development](doc/development.en.md): Local builds, debug tools, and verification
- [Upstreams](doc/upstreams.en.md): Upstream sources, versions, and licenses

## Contributing

- **Issues and code**: See [CONTRIBUTING.en.md](CONTRIBUTING.en.md) ([中文](CONTRIBUTING.md)). Features that fit extension points should be written as plugins.
- **Translations**: No coding required. Edit the CSV table under `translations/`; see [Translations](CONTRIBUTING.en.md#translations).
- **AI tools**: Have the AI tool read [AGENTS.md](AGENTS.md) first (AI 工具请先阅读 [AGENTS.md](AGENTS.md)).

## License and acknowledgments

Licensed under [GPL-3.0](LICENSE).

Built on Termux, ZeroTermux, PRoot, chroot-ng, ruri, and other open-source projects. See [Upstreams](doc/upstreams.en.md) and [Material sources](doc/development.en.md#material-sources).
