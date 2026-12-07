[English](0017-legacy-backup-import.en.md)

# 0017 导入导出兼容原版 ZeroTermux 的备份包

状态：已采纳

## 背景

原版 ZeroTermux 的用户手里有大量备份包，里面是他们配好的 Termux 环境，常常还装着发行版。新版的导入导出如果读不了这些包，用户只能从头再来。

原版的备份包格式：在 Termux 里对 `/data/data/com.termux/files` 打 tar 包，压缩为 `.tar.gz`、`.tar.bz2` 或 `.tar.xz`（更早的版本还有 `.tar.Z`），文件名是时间，例如 `2024_05_01_12_30_00.tar.gz`，放在共享存储的 `xinhao/data/`（或 `Android/data/com.termux/files/xinhao/data/`）。包内路径是 `data/data/com.termux/files/usr/...` 和 `data/data/com.termux/files/home/...`。原版恢复时把 `usr` 和 `home` 移到新容器目录，其余丢弃。

## 决定

- 从本地导入时接受原版备份包：识别上述几种压缩格式，取出 `usr` 和 `home`，导入后成为一个 Termux 环境，名称预填为包里 `xinhao_system.infoJson` 的 `systemName`。包里嵌有发行版时的处理见 [0023](0023-rootfs-export-format.md)。
- 导出 Termux 环境时写出同样的结构（`data/data/com.termux/files/usr` 和 `home`），原版 ZeroTermux 也能恢复。新版需要的其他信息另放一个说明文件在包的根目录，原版恢复时会忽略它。
- 备份包里程序的架构与本机不同（例如 32 位 arm 的包导入到 arm64 设备）时，不导入，写明包的架构和本机的架构。
- 发行版环境的导出格式与原版包里嵌入发行版的导入方式见 [0023](0023-rootfs-export-format.md)。

## 理由

- [0016](0016-termux-proot-runtime.md) 让 Termux 环境保留官方前缀 `/data/data/com.termux/files/usr`，原版备份里的程序和写死的路径不用改动就能运行，兼容的成本只是解包。
- 导出也用原版的结构，用户在新旧两个应用之间可以来回迁移。

## 待验证

- 原版用户常在 Termux 里用 proot-distro 等工具装发行版，这些发行版在新版里会变成“PRoot 里再运行 PRoot”，需要实测；不行时要在导入后把它们转成独立的发行版环境。
- 很旧的备份里软件包版本太老，导入后第一次 `apt upgrade` 能否顺利完成。
- 一台设备上可以有多个 Termux 环境，界面上“Termux 原生环境”目前只有一个，需要相应调整。
