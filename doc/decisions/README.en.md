[中文](README.md)

# Decision Records

This directory records the design and technical decisions made in ZeroTermux‑Next and the reasons behind them. Check here before changing a design or the architecture; to change a decision, open an issue for discussion first, then write a new record after it is accepted and change the old record's status to "Superseded by NNNN".

Each record contains: background, decision, rationale, and alternatives considered. File names are `NNNN-short-english-name.md`, numbered in increasing order.

| Number | Decision | Status |
| --- | --- | --- |
| [0001](0001-prototype-first.en.md) | Finish the interface first; integrate the runtime core later | Accepted |
| [0002](0002-license-gpl3.en.md) | Release under GPL-3.0 | Accepted |
| [0003](0003-home-continue-row.en.md) | Home uses a single "Continue" row; launch does not go straight to the terminal | Accepted |
| [0004](0004-attention-states-only.en.md) | Show only states that need attention | Accepted |
| [0005](0005-no-hint-patches.en.md) | Do not patch design gaps with hint sentences | Accepted |
| [0006](0006-chinese-line-breaking.en.md) | Chinese breaks lines by word; info items move as a whole | Accepted |
| [0007](0007-motion-everywhere.en.md) | Every state change has a transition | Accepted |
| [0008](0008-permissions.en.md) | Permissions grouped like the original ZeroTermux; home reminds only of basic permissions | Accepted |
| [0009](0009-launcher-shortcuts.en.md) | Long-press icon: four dynamic entries plus a fixed repair mode | Accepted |
| [0010](0010-ssh-key-store.en.md) | SSH authentication picks from centrally managed keys | Accepted |
| [0011](0011-termux-prefix.en.md) | Termux package prefix: rewrite to a generic prefix | Superseded by 0016 |
| [0012](0012-language-switch.en.md) | Switch language in-app without recreating pages | Accepted |
| [0013](0013-feature-packages.en.md) | Split by feature package; split into modules when the runtime core is integrated | Accepted |
| [0014](0014-ai-commands-not-run.en.md) | AI assistant fills commands into the command line without running them | Superseded by 0015 |
| [0015](0015-ai-operates-terminal.en.md) | AI keeps operating the terminal; settings decide which commands need confirmation | Accepted |
| [0016](0016-termux-proot-runtime.en.md) | Runtime engine uses termux/proot; Termux environment keeps the official prefix | Accepted |
| [0017](0017-legacy-backup-import.en.md) | Import and export are compatible with original ZeroTermux backup packages | Accepted |
| [0018](0018-rootfs-runtime-choice.en.md) | Distribution environments can switch between PRoot and chroot-ng | Accepted |
| [0019](0019-upstream-sync.en.md) | All upstreams are registered in one place; sync updates follow a fixed process | Accepted |
| [0020](0020-plugin-architecture.en.md) | Plugins change the interface and behavior only through fixed extension points | Accepted |
| [0021](0021-bilingual-text.en.md) | Documents and other text come in at least Chinese and English | Accepted |
