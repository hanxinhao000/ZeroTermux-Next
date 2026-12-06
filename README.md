# ZeroTermux‑Next

<img src="doc/icon/zerotermux-next-icon.svg" width="96" align="right" alt="">

ZeroTermux‑Next 是 Android 上的 Linux 环境管理工具，由 [ZeroTermux](https://github.com/hanxinhao000/ZeroTermux) 重新设计而来。首页列出本机的 Linux 环境和 SSH 主机，终端、插件和其他工具都从对应的环境进入。目标是让人在手机和平板上续接同一个开发环境，第一次接触 Linux 的人也能顺利用起来。

## 当前状态

项目处在界面原型阶段，先把界面和交互做完整，运行核心之后接入。原型使用模拟后端：

- 环境的下载、安装、启动和运行情况都是模拟的，终端可以输入，但命令不会执行。
- SSH 连接、认证和密钥生成是模拟的，不会访问网络，也不保存真实凭据。
- 插件市场是示例目录，同步只保存连接设置。
- AI 助手不发出请求，按脚本完成几类常见任务。

计划中的运行方式包括 PRoot、Termux 原生环境和 Android 虚拟化框架（AVF）。

## 已有界面

- 首页：继续使用、首次使用引导、环境与 SSH 主机列表、多选导出和删除、缺少权限时的提醒。
- 环境：创建（下载发行版、从本地导入、Termux 原生环境）、三阶段安装进度、详情与运行情况。
- 终端：多会话、宽屏标签条、Termux 默认扩展按键、横屏与实体键盘；AI 助手可以在终端里持续执行任务，随时可以停止。
- 插件市场：搜索与筛选、详情、按环境安装。
- 设置：权限、外观与主题颜色、语言、默认打开页、同步、SSH 密钥、AI 助手、关于。
- 长按应用图标：继续使用、新建会话、远程 SSH、插件市场和修复模式。

界面支持简体中文和英语、浅色和深色。

## 构建

需要 JDK 17 和 Android SDK 35，最低支持 Android 8.0（API 26）。

```bash
./gradlew :app:assembleDebug
```

详细说明见[开发文档](doc/development.md)，代码结构见[架构文档](doc/ARCHITECTURE.md)，界面规则见[设计文档](doc/design.md)。

## 参与贡献

欢迎参与。请先读 [CONTRIBUTING.md](CONTRIBUTING.md) 和 [AGENTS.md](AGENTS.md)；使用 AI 工具时，先让它读 AGENTS.md。已定的设计取舍见[决策记录](doc/decisions/README.md)。

## 许可证

本项目以 [GNU General Public License v3.0](LICENSE) 发布。引用的素材及其许可列在应用的“关于 → 开源许可”和[开发文档](doc/development.md#素材来源)中。
