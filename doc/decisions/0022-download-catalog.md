# 0022 插件与 rootfs 共用下载站上的一个清单

状态：已采纳，取代 [0020](0020-plugin-architecture.md) 中“市场”一节

## 背景

插件市场需要一个目录，创建环境时的“下载发行版”也需要一个列表，原版 ZeroTermux 的 rootfs 包同样放在下载站上。如果插件和 rootfs 各用一套目录、一套签名、一套缓存，应用里要维护两份几乎相同的下载与校验代码，下载站的维护者也要更新两处。

原版的 rootfs 包与原版备份包是同一种格式：外层是 `data/data/com.termux/files` 下的 Termux 文件，发行版的 rootfs 嵌在 `home` 里（见 [0017](0017-legacy-backup-import.md)）。

## 决定

- 应用只从下载站获取可下载的内容。下载站根地址下有一个清单 `catalog.json` 和它的签名 `catalog.json.sig`，插件和 rootfs 都列在这一个清单里。
- 下载站是 OpenList：浏览地址 `https://download.example.org/ZeroTermux-Next`，应用使用的文件根地址是直链 `https://download.example.org/d/ZeroTermux-Next/`（浏览地址返回网页，不能用来下载）。直链不需要签名参数，支持断点续传，大文件下载中断后从断点继续。根地址作为一个常量放在应用里，只有这一个下载站。
- 签名：对 `catalog.json` 原始字节做 ECDSA P-256 / SHA-256 签名，DER 编码后 Base64。应用内置下载站公钥，先验签，再解析。
- 清单格式：

```json
{
  "schema": 1,
  "generatedAt": 1765000000,
  "items": [
    {
      "kind": "plugin",
      "id": "dev.example.mirror",
      "version": "1.2.0",
      "url": "plugins/dev.example.mirror-1.2.0.ztplugin",
      "sha256": "…",
      "size": 12345,
      "manifest": { "完整的 plugin.json": "…" },
      "developerVerified": true,
      "installs": 25000
    },
    {
      "kind": "rootfs",
      "id": "debian-12-cli",
      "version": "2024.05.01",
      "name": { "en": "Debian 12", "zh": "Debian 12" },
      "summary": { "en": "Command line only", "zh": "仅命令行" },
      "distribution": "debian",
      "release": "12",
      "arch": "arm64",
      "format": "zerotermux-backup",
      "compression": "gz",
      "url": "rootfs/Debian12_cli.tar.gz",
      "sha256": "…",
      "size": 346352489,
      "installedSize": 830413861
    }
  ]
}
```

- `url` 是相对下载站根地址的路径，也可以是完整的 https 地址。下载后都校验 `sha256` 与 `size`。
- rootfs 的 `format`：`zerotermux-backup`（原版格式）、`zerotermux-rootfs`（新版发行版导出包）或 `rootfs-tar`（普通 rootfs 压缩包），各自的导入方式见 [0023](0023-rootfs-export-format.md)。`installedSize` 用于安装前检查剩余空间。
- 文字字段一律是同时含 `en` 与 `zh` 的对象（[0021](0021-bilingual-text.md)）；插件的文字取自它的清单。
- 应用不再在运行时解析 images.linuxcontainers.org 的目录页。需要提供的官方 rootfs，由下载站的生成工具按 [0019](0019-upstream-sync.md) 的上游流程取得、校验后写进清单。
- 清单缓存在本机；联网失败时如实告诉用户“无法连接下载站”，是否显示上次缓存的内容由界面决定，并标明缓存时间。

## 理由

- 一个清单、一个签名、一套下载与校验代码，应用和下载站都更简单。
- 原版的 rootfs 包就是备份包格式，放在同一个清单里，下载后直接复用导入流程，不必另做一套。
- 应用只信任下载站的签名，rootfs 来自哪里由下载站维护者把关，用户看到的列表不会因为第三方目录页改版而出错。

## 考虑过的其他方案

- **插件和 rootfs 各一个清单**：两份几乎相同的格式与代码，维护成本翻倍。
- **应用直接读取 images.linuxcontainers.org**：能拿到最新的官方镜像，但列表和校验依赖第三方页面结构，也无法列出原版的 rootfs 包。
