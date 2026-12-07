[English](0022-download-catalog.en.md)

# 0022 插件与 rootfs 共用下载站上的一个清单

状态：已采纳，取代 [0020](0020-plugin-architecture.md) 中“市场”一节

## 背景

插件市场需要一个目录，创建环境时的“下载发行版”也需要一个列表，原版 ZeroTermux 的 rootfs 包同样放在下载站上。如果插件和 rootfs 各用一套目录、一套签名、一套缓存，应用里要维护两份几乎相同的下载与校验代码，下载站的维护者也要更新两处。

原版的 rootfs 包与原版备份包是同一种格式：外层是 `data/data/com.termux/files` 下的 Termux 文件，发行版的 rootfs 嵌在 `home` 里（见 [0017](0017-legacy-backup-import.md)）。

## 决定

- 应用只从下载站获取可下载的内容。下载站根地址下有一个清单 `catalog.json` 和它的签名 `catalog.json.sig`，插件和 rootfs 都列在这一个清单里。
- 下载站有两个地址，回源相同、内容一致：`https://download.example.org/ZeroTermux-Next/` 与 `https://mirror.example.org/ZeroTermux-Next/`。文件路径与浏览时看到的一致，直接请求即得到文件本身；两个站都支持按范围请求（HTTP 206）。下载站上不使用 `README.md` 这个文件名（站点会把它当作页面）。
- 自动选择：刷新清单时同时向两个站请求，先得到且签名有效的结果被采用。下载大文件时，分段可以同时从两个站取；某一段失败时换另一个站重试这一段。所有下载最后都校验 `sha256`，所以来自哪个站都不影响结果。
- 多线程下载：小于 4 MB 的文件单个连接下载。更大的文件按范围分段，从 8 个连接起步；每隔几秒比较总速度，仍在明显上升（超过 10%）就增加连接，最多 24 个，不再上升就保持。分段进度保存在本机，网络中断或应用重启后从已完成的位置继续。这个下载器由插件、rootfs 与以后其他需要下载的功能共用。
- 针对恶劣网络（信号弱、频繁断开、延迟高、在 Wi-Fi 与移动网络间切换、需要网页登录的公共网络）：
  - 断点精确到字节：分段进度每 256 KB 或 2 秒写入本机，中断后从断开的字节继续，不重下整段。
  - 连接 10 秒建不起来、或 20 秒没有收到数据，就断开并重连这一段，不等待系统的长超时。
  - 临时错误按递增间隔重试（1 秒起，逐步加到 30 秒，带随机抖动），在两个站之间轮换；持续 5 分钟没有任何进展才停止，并告诉用户原因，用户可以继续。
  - 没有网络时暂停，网络恢复后自动继续；网络类型切换时立即重连。
  - 收尾阶段把最慢一段的剩余部分拆给空闲连接，避免一条慢连接拖住整个下载。
  - 每个响应都核对状态码、`Content-Range` 与请求的范围一致，内容类型不是网页；不一致（例如公共网络的登录页、站点的错误页）就当作失败重试，绝不写进文件。
  - 清单里大于 16 MB 的文件附带分块校验：`chunks` 字段给出块大小（4 MB）和每块的 SHA256，由清单生成工具计算。下载时每完成一块就校验，只重下校验不对的块；最后仍校验整个文件。
  - 大文件的下载在带通知的前台服务里进行，切到后台不中断。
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
      "origin": "official",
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
      "origin": "community",
      "sharedBy": "…",
      "publishedAt": 1714537800,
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
      "installedSize": 830413861,
      "chunks": { "size": 4194304, "sha256": ["…", "…"] }
    }
  ]
}
```

- `url` 是相对下载站根地址的路径，也可以是完整的 https 地址。下载后都校验 `sha256` 与 `size`。
- `origin` 区分官方提供（`official`）与社区分享（`community`）。社区分享是原版 ZeroTermux 的传统：用户把包上传到下载站，维护者审核后收录进清单；社区条目带分享者 `sharedBy` 和发布时间 `publishedAt`。界面上不提“下载站”，仍是“下载发行版”和插件市场；每项用标签标明官方或社区，可以像插件市场一样搜索和筛选。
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
