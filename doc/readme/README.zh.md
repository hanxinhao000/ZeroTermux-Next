[English](../../README.md) · 简体中文 · [Français](README.fr.md) · [Bahasa Indonesia](README.id.md) · [日本語](README.ja.md) · [한국어](README.ko.md)

> [!IMPORTANT]
> **ZeroTermux-Next 已迁移。** 后续开发请访问 [ZeroTermuxDev/ZeroTermux-Next](https://github.com/ZeroTermuxDev/ZeroTermux-Next)，在[新发布页](https://github.com/ZeroTermuxDev/ZeroTermux-Next/releases)下载版本，在[新问题跟踪页](https://github.com/ZeroTermuxDev/ZeroTermux-Next/issues)反馈问题。
>
> 如果之前已克隆本仓库，请在本地仓库目录运行 `git remote set-url origin https://github.com/ZeroTermuxDev/ZeroTermux-Next.git`。

<p align="center">
  <img src="../icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>从零开始的新终端体验</strong><br>
  Android 上的 Linux 环境管理工具，由 ZeroTermux 重新设计而来。
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## 功能特性

- **发行版与 Termux 兼容环境**：内置发行版下载，同时支持官方软件源的 Termux 兼容环境。
- **多运行引擎**：同一份发行版 rootfs 可在 PRoot、chroot-ng 与 ruri chroot 之间切换，支持复用配置方案。
- **本机与 SSH 统一管理**：首页集中管理本机环境与 SSH 主机，支持多会话、中文输入法组字、实体键盘与断线自动重连。
- **备份与加密同步**：支持环境独立导入导出，环境主目录可在系统文件选择器中访问；配置与 AES-GCM 加密私钥支持 WebDAV、Cloudflare Workers 或 SFTP 同步。
- **插件与 AI 助手**：通过插件扩展配色、扩展按键、面板、终端操作、首页与桌面入口及后台任务，依赖自动安装，插件凭据在本机加密保存；终端 AI 助手支持多轮对话，兼容 OpenAI 与 Anthropic 接口。
- **远程访问与 MCP**：在同一局域网内用配对的浏览器管理环境、会话和设置，也可让其他 AI 客户端通过 MCP 连接；权限模板限定各自可做的事，执行命令前在手机上确认。
- **多语言界面**：内置简体中文、English、Français、Bahasa Indonesia、日本語、한국어。

## 安装与要求

正在开发，尚未发布正式版。

- **系统**：Android 8.0（API 26）及以上
- **架构**：`arm64-v8a`
- **PRoot（默认）**：无需 root，兼容性最好
- **chroot-ng（实验性）**：无需 root，仅 `arm64-v8a`，需系统支持；文件操作比 PRoot 快 2 到 5 倍（[实测](../runtime.md#chroot-ng-与-proot-的性能对比)）
- **chroot（ruri）**：需要 root，仅在选用或启动时申请授权

## 从原版 ZeroTermux 迁移

- 支持导入原版 `.tar.gz`、`.tar.bz2`、`.tar.xz` 备份包与普通 rootfs 压缩包。
- 原版备份内嵌发行版时，默认分离为独立环境，Termux 环境可按需一并导入。
- 导出的 Termux 环境保持原版结构，可被原版 ZeroTermux 恢复。

## 从源码构建

需要 JDK 17、Python 3、make 与 Android SDK（含 CMake 及对应版本 NDK），详见 [开发文档](../development.md)。

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## 文档

- [设计文档](../design.md)：产品定位、界面规则与文案规范
- [架构文档](../ARCHITECTURE.md)：目录结构、分层与架构约束
- [运行核心](../runtime.md)：运行引擎、备份格式、同步与下载清单
- [插件开发](../plugins.md)：插件包结构、扩展点与脚本协议
- [开发文档](../development.md)：本地构建、调试工具与验证方法
- [上游同步](../upstreams.md)：上游依赖来源、版本与许可证

## 参与贡献

- **问题、建议与代码**：见 [CONTRIBUTING.md](../../CONTRIBUTING.md)。能通过插件扩展点实现的功能请写成插件。
- **界面翻译**：无需写代码，编辑 `translations/` 下对应语言的 CSV 表格即可，见 [翻译说明](../../CONTRIBUTING.md#翻译)。
- **AI 工具协作**：动手前请先让 AI 工具阅读 [AGENTS.md](../../AGENTS.md)。

## 许可与致谢

本项目以 [GPL-3.0](../../LICENSE) 发布。

运行核心与生态基于 Termux、ZeroTermux、PRoot、chroot-ng 与 ruri 等开源项目，完整来源见 [上游同步](../upstreams.md) 与 [素材来源](../development.md#素材来源)。
