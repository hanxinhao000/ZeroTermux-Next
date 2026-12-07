[English](README.en.md)

# 决策记录

这里记录 ZeroTermux‑Next 已定的设计和技术决定，以及背后的理由。改设计或架构前先查这里；要改变某项决定，先开 issue 讨论，通过后写一条新的记录，并把旧记录的状态改为“已被 NNNN 取代”。

每条记录包括：背景、决定、理由、考虑过的其他方案。文件名为 `NNNN-简短英文名.md`，编号递增。

| 编号 | 决定 | 状态 |
| --- | --- | --- |
| [0001](0001-prototype-first.md) | 先完成界面，运行核心之后接入 | 已采纳 |
| [0002](0002-license-gpl3.md) | 以 GPL-3.0 发布 | 已采纳 |
| [0003](0003-home-continue-row.md) | 首页用一行“继续使用”，启动不直接进终端 | 已采纳 |
| [0004](0004-attention-states-only.md) | 只显示需要注意的状态 | 已采纳 |
| [0005](0005-no-hint-patches.md) | 不用提示句弥补设计缺口 | 已采纳 |
| [0006](0006-chinese-line-breaking.md) | 中文按词换行，信息项整项换行 | 已采纳 |
| [0007](0007-motion-everywhere.md) | 所有状态变化都有过渡 | 已采纳 |
| [0008](0008-permissions.md) | 权限按原版 ZeroTermux 分组，首页只提醒基础权限 | 已采纳 |
| [0009](0009-launcher-shortcuts.md) | 长按图标：四个动态入口加固定的修复模式 | 已采纳 |
| [0010](0010-ssh-key-store.md) | SSH 认证从统一管理的密钥中选择 | 已采纳 |
| [0011](0011-termux-prefix.md) | Termux 软件包前缀：改写为通用前缀 | 已被 0016 取代 |
| [0012](0012-language-switch.md) | 应用内切换语言，不重建页面 | 已采纳 |
| [0013](0013-feature-packages.md) | 按功能分包，运行核心接入时再拆模块 | 已采纳 |
| [0014](0014-ai-commands-not-run.md) | AI 助手的命令只填入命令行，不自动执行 | 已被 0015 取代 |
| [0015](0015-ai-operates-terminal.md) | AI 持续操作终端，按设置决定哪些命令先确认 | 已采纳 |
| [0016](0016-termux-proot-runtime.md) | 运行引擎用 termux/proot，Termux 环境保留官方前缀 | 已采纳 |
| [0017](0017-legacy-backup-import.md) | 导入导出兼容原版 ZeroTermux 的备份包 | 已采纳 |
| [0018](0018-rootfs-runtime-choice.md) | 发行版环境可在 PRoot 与 chroot-ng 之间切换 | 已采纳 |
| [0019](0019-upstream-sync.md) | 所有上游统一登记，同步更新按固定流程完成 | 已采纳 |
| [0020](0020-plugin-architecture.md) | 插件只通过固定的扩展点改变界面和行为 | 已采纳 |
| [0021](0021-bilingual-text.md) | 文档与其他文字至少提供中文和英文 | 已采纳 |
| [0022](0022-download-catalog.md) | 插件与 rootfs 共用下载站上的一个清单 | 已采纳 |
| [0023](0023-rootfs-export-format.md) | 发行版环境的导出包只含 rootfs | 已采纳 |
