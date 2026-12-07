[English](0023-rootfs-export-format.en.md)

# 0023 发行版环境的导出包只含 rootfs

状态：已采纳，补充 [0017](0017-legacy-backup-import.md) 与 [0022](0022-download-catalog.md)

## 背景

原版 ZeroTermux 的导出包把整个 Termux 环境打包，发行版的 rootfs 嵌在 Termux 的 `home` 里，由包内自带的 PRoot 启动（例如 `Debian12_cli.tar.gz`：两万多个条目里一万九千个是 `home/Debian`）。新版的发行版环境由应用直接用 PRoot 或 chroot-ng 运行（[0016](0016-termux-proot-runtime.md)、[0018](0018-rootfs-runtime-choice.md)），没有那层 Termux，导出包也不应该再带上它。0017 把发行版的导出格式留待另定，这里定下来。

## 决定

- **Termux 环境的导出**：保持 0017 的原版结构，原版 ZeroTermux 仍能恢复。
- **发行版环境的导出**：tar 包（`.tar.xz`，也接受 `.tar.gz` 导入），根目录只有两项：
  - `zerotermux-next.json`：`{"format": "zerotermux-rootfs", "schema": 1, "name": …, "distribution": …, "release": …, "arch": …, "runtime": "proot" 或 "chroot-ng", "createdAt": …, "appVersion": …}`；
  - `rootfs/`：发行版的根目录。
- 打包在环境内部完成：通过运行引擎以假 root 运行环境里的 `tar`，所以包里的属主、权限和硬链接都是发行版内部看到的样子，不含 PRoot 在本机留下的辅助文件（硬链接替身、`/proc` 替代文件等）。`/proc`、`/sys`、`/dev`、`/tmp` 与 `/run` 的内容不打包。用 PRoot 还是 chroot-ng 运行，不影响包的内容；导入时可以重新选择运行方式。
- **导入识别三种格式**：
  - 原版备份包（0017）：默认只把其中识别出的嵌入发行版导入为独立的发行版环境；包里的 Termux 环境作为可选项，用户勾选时另外导入。没有嵌入发行版的原版包，按 Termux 环境导入。
  - 新的发行版包：按说明文件导入，名称、发行版、运行方式预填为包里记录的值，可修改。
  - 普通 rootfs 压缩包（根目录直接是 `etc`、`usr` 等，例如官方镜像）：作为发行版环境导入，发行版从 `etc/os-release` 读取。
- 下载站清单（0022）里 rootfs 条目的 `format` 取值相应为：`zerotermux-backup`、`zerotermux-rootfs`、`rootfs-tar`。

## 理由

- 发行版的导出包只装发行版，体积更小，内容一目了然，也不依赖某个版本的 Termux 或 PRoot。
- 在环境内部打包，包里是发行版自己的文件视图，换一个引擎或换一台设备导入都一样。
- 原版包里的 Termux 多是顺带打包的，默认只导入发行版，符合用户导入它的本意；需要时仍可一起导入。

## 考虑过的其他方案

- **沿用原版结构，把发行版放进 Termux 的 home**：要在 PRoot 里再运行 PRoot，又慢又容易出错，也把用户不需要的 Termux 带进来。
- **直接打包本机上的 rootfs 目录**：会带上 PRoot 的硬链接替身和替代文件，换成 chroot-ng 或别的引擎时文件视图不一致。
- **说明文件放在 rootfs 内部**：解压后会在发行版里多出一个文件，干扰用户的系统。
