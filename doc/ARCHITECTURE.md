[English](ARCHITECTURE.en.md)

# 架构

本文是 ZeroTermux‑Next 的仓库地图：先说明每个目录和每个包放什么，再说明代码各部分如何配合，最后列出改动时不能破坏的约束。具体实现看各文件本身的注释。

## 目录

```
README.md            项目首页
AGENTS.md            给 AI 工具和贡献者的工作规则
CONTRIBUTING.md      贡献流程
LICENSE              GPL-3.0
.github/             CI 工作流、issue 与 PR 模板
doc/
  ARCHITECTURE.md    本文
  design.md          界面规则与各页面设计
  development.md     构建、验证方法
  runtime.md         运行核心、备份格式、下载清单、插件
  plugins.md         插件开发：包结构、plugin.json、脚本协议、发布
  upstreams.md       上游的登记与同步流程
  icon/              应用图标源文件
upstream/            每个上游一个登记文件（来源、锁定版本、校验值、许可证）
tools/upstream.py    上游的检查、更新、验证与构建产物生成
tools/i18n.py        界面译文表与生成资源的导入导出
translations/        界面文案的译表（法语、印尼语、日语、韩语，以英文为源）
app/                 Android 应用（目前唯一的模块）
  build.gradle.kts   构建类型（debug、release）与 checkArchitecture 任务
  src/main/
    AndroidManifest.xml
    java/dev/zerotermux/   Kotlin 源码，按功能分包，见下一节
    cpp/                       原生代码：libztpty.so 本地伪终端（terminal/data/PtyProcess 经 JNI 调用）；ztroot/ 是 root 小程序 libztroot.so 的源码（`prepare` 静态编译，runtime/data/ZtRoot 经 su 调用）
    jniLibs/                   运行核心原生库（prepare 生成，不入库）
    res/                       文案（values、values-zh 及按译表生成的 values-fr/-in/-ja/-ko）、深色资源（values-night）、图标、快捷方式、语言配置
    assets/                    开源许可清单 licenses.json 与各许可证文本（licenses/）
gradle/, gradlew     Gradle Wrapper
```

## 包

源码根包是 `dev.zerotermux`，其中只有 `MainActivity`。其余代码按功能分包，每个功能包内分三层：

- **包根目录**：纯数据类型，例如 `LinuxEnvironment`、`SshKey`。界面和数据层都可以用。
- **`data/`**：存储、后端和读写文件的代码，例如 `SshKeyStore`、`RealEnvironmentBackend`。
- **`ui/`**：Composable 页面和组件。只接收数据和回调，不引用 `data/`。

`app` 是组合根，不套用这三层。`terminal` 与 `repair` 是例外：它们的页面（终端页、修复页）在包根，没有 `ui/` 子包。

| 包 | 内容 |
| --- | --- |
| `app` | 组合根（最上层）：`ZeroTermuxApplication`（进程启动时判定上一个进程是否异常退出）、`ZeroTermuxApp`（页面切换和各页的连接）、`Navigation`（页面枚举、`AppNavigation` 导航状态与返回规则、页面过渡）、`PrototypeViewModel`（界面状态与各后端、存储的装配）、`SettingsRoute`（设置及其子页）、`SessionsTab`、`BottomNavigation`、`LanguageTransition`、`AppShortcuts`、`ShortcutActivity` 与 `PluginEntryActivity`（快捷方式入口，后者接固定在桌面的插件入口）、清单与插件的界面接线（`CatalogPackages`、`PluginFiles`、`PluginInfoRows`）、本地服务的接线（`AccessServers` 组合根、`AccessServerService` 前台服务、`AppRemoteBackend` 与 `AppMcpEndpointHandler` 两个应用侧接口实现） |
| `common` | 最下层的公共部分：公共界面组件（`CommonUi`）、按压反馈（`PressFeedback`）、中文断行与取词（`TextWrapping`）、配色与主题（`Theme`）、时间常量、文件树工具（`FileTree`）、修复模式与异常退出判定（`RepairMode`、`CrashGuard`）、装饰规则的线性时间匹配器（`DecorationPattern`，插件清单检查与终端绘制共用） |
| `environment` | 环境与会话的模型、备份检查结果与导出任务类型；`data/` 后端接口与真实实现（`RealEnvironmentBackend`）、运行方式探测、环境记录、Termux 与 rootfs 安装器、备份探测/导入/导出、会话启动描述、系统文件提供器（DocumentsProvider）；`ui/` 环境的名称与标志、首页、详情、创建、安装进度、多选栏、确认框 |
| `terminal` | 终端页与 termlib 终端界面、终端页的布局树（`TerminalLayoutNode` 的节点与 `TerminalLayout` 渲染器；节点的 `visible` 为假时折叠而不销毁，双击收起顶栏与标签条也是这样做）、按会话持有传输与 AI 的 `TerminalWorkspace`、让 AI 操作会话的 `TerminalAgent`、输入区上方的 AI 栏、会话的绘制参数 `TerminalRendering` ；`data/` 是本地伪终端 `PtyProcess`（JNI `libztpty.so`）、进程级会话宿主 `SessionHost`/`RealSessions` 与前台服务 `TerminalSessionService`、调试版的绘制测试入口 `TerminalRenderingFile` |
| `ai` | AI 设置、确认方式、AI 的步骤与回答等模型；`data/` 设置存储、API 密钥封存、真实后端（`RealAi`/`AiApi`/`AiHttp`）、连接测试；`ui/` 设置页、终端里布置任务的面板 |
| `access` | 外部访问（MCP 服务与远程访问）的权限模型：功能区与档位、作用范围、权限模板（内置三个与用户模板）、服务权限（引用模板或修改副本）；`data/` 模板、MCP 服务与令牌、远程访问配置与已配对浏览器的存储，密钥材料经 Android Keystore 封存；`ui/` 是 MCP、远程访问与权限模板的设置页和命令确认对话框。全部配置只存本机、不参与同步 |
| `remote` | 远程网页访问的传输无关核心：浏览器配对（六位配对码与一次性凭据）、证书（设备上生成自签名证书、私钥封存，PEM/PKCS#12 导入与校验）、TLS 材料与配对/工具入口/WebSocket 附加的请求处理器；`data/` 存配对管理、证书编解码与导入、自签名证书构建、TLS 密钥材料与请求处理。HTTP/HTTPS 服务与 WebSocket 收发在 `server` 包，接口规格见 [remote-access.md](remote-access.md) |
| `mcp` | MCP 服务的协议层与工具目录：JSON-RPC 2.0 与 Streamable HTTP 的请求/应答模型（2026-07-28 版：无会话、`server/discover`、`Mcp-Method`/`Mcp-Name` 头校验、进度走 SSE）、39 个内置工具的定义、按权限过滤与 `tools/call` 的目标解析、命令确认门；`data/` 是各功能区的操作接口（环境、会话、文件、SSH、插件、同步、配置方案、设置）与请求处理器，供 `app` 层接真实后端。HTTP 监听在 `server` 包 |
| `server` | 本地网络服务：MCP 端点与远程网页访问共用的 HTTP/1.1 与 WebSocket（RFC 6455）收发（不引第三方网络库）、按地址逐个绑定、重绑只换变化地址的监听器（MCP 另绑回环）、LAN 地址发现、`/mcp/{段}` 与 `/api/*` 两条路由、终端 WebSocket 泵与状态 StateFlow；`data/` 存协议编解码、监听与路由、编排 `AccessServer`，包根是状态类型与 MCP 协议处理器的接缝 |
| `ssh` | 主机、认证方式、密钥、连接回调与连接的模型；`data/` 真实主机的后端与会话托管（cbssh 连接、事件驱动的认证流、断线重连）、密钥存储；`ui/` 主机行与编辑框、认证、密钥页 |
| `plugins` | 插件模型、清单与脚本协议的类型；`entry/` 插件入口点的目标类型、解析与判定（固定快捷方式、首页条目、开机目标共用）；`region/` 区域（插件可参与的流程点与界面）的标识、契约与各区域的契约常量、链条顺序与替换者的裁决、按契约检查插件输出、调用来源与预算，以及 schema 2 贡献到区域与宿主设施的翻译表；`layout/` 插件提供的终端布局树（`terminal-layout@1`）：节点、能否绘制的检查与回到默认布局的判定；`data/` 插件目录与安装状态、区域注册表、替换者选择的保存与拦截链执行器（schema 3 的程序与一次性脚本在外层包装，按契约校验每环输出；由翻译而来的生命周期钩子固定在最内层）、终端布局文档的读取、`plugin.json` 解析、`.ztplugin` 安装包的校验与安装、清单插件包下载、脚本调用、入口点存储与固定快捷方式的失效处理、开机目标的调度与运行记录；`ui/` 市场与详情。市场列表由清单条目（`catalog` 的 `PluginItem`）与已安装插件（`InstalledPlugin`）在 `app` 层合并为 `PluginEntry` 展示 |
| `catalog` | 下载清单 `catalog.json` 的条目类型（插件、rootfs 与 Termux 初始包共用）；`data/` 验签、解析、跳过原因、本机缓存读写 |
| `download` | 分段下载：断点续传、分段池、块校验、站点选择与网络监测；被环境安装、Termux 初始包与清单条目下载共用 |
| `sync` | 同步方式与配置；`data/` 本地保存、配置与私钥加密、同步引擎与 WebDAV、Workers、SFTP 三种传输；`ui/` 设置页 |
| `report` | 问题报告的模型、组装与脱敏、各失败面的草稿类型；`data/` 崩溃报告的本机保存、上传与崩溃处理；`ui/` 报告预览与发送页 |
| `settings` | 外观、导航（含底栏页签 `Destination`）、权限、语言的设置模型；`data/` 权限提醒、语言存储、开源许可清单与文本读取；`ui/` 设置首页、权限、关于与开源许可、调试工具 |
| `files` | 文件管理：位置、条目、失败种类与传输进度的模型；`data/` 统一的文件树接口与三种实现（本机文件、经 su 的文件、SFTP）、跨树的复制与移动、系统分享收到的文件、`termux-open` 的接收器与内容提供者；`ui/` 双栏文件页与“发送到”页 |
| `repair` | 修复模式页 |
| `runtime` | 运行引擎的启动描述（`RootfsEngine`、`LaunchSpec`、`RuntimePaths`、`ChrootOptions`）；`data/` PRoot、chroot-ng 与 ruri 的启动参数（ruri 经 su 调用，另有停止命令与 /proc/mounts 卸载检查）、/proc 替代文件的内容与绑定；原版 ZeroTermux 备份包的识别与 ELF 架构判断、Termux 初始文件包的校验与解包 |
| `update` | 应用内更新状态模型 `AppUpdate`；`data/` 比较清单中的版本、经下载器下载到缓存目录并核对大小与 SHA-256、通过 `FileProvider` 拉起系统安装或打开未知来源应用授权页 |
| `fullbackup` | 完整数据包：包格式（`FullBackupFormat`、头部、清单 `FullBackupManifest`、尾部校验）、页面状态与动作（`FullBackupState`、`FullBackupActions`）；`data/` 是分块 AES-GCM 加密、ustar 的读写、目录遍历（`DataTreeWalker`，经 `StatSource` 取元数据）、导出（`FullBackupExporter`）、导入与按清单分流（`FullBackupImporter`）、经 su 的 tar 转换（`SuTar`）、数据切换日志（`DataSwap`）、密钥库密文的导出与重封存，以及用 `android.system.Os` 与 `SharedPreferences` 的适配；`ui/` 是“数据与同步”页下面那一组与对话框。格式、加密、tar 与切换不依赖 Android，可在 JVM 上测试；它不引用其他功能包，需要环境、su、密钥库封存器的部分（`FullBackupController`、`FullBackupSu`、`FullBackupStartup`、`FullBackupSecrets`、`FullBackupService`）放在 `app` |

## 代码如何配合

```mermaid
flowchart TD
    Activity["MainActivity<br/>唯一的 Activity，接收快捷方式"]
    App["app 包<br/>ZeroTermuxApp、AppNavigation、SettingsRoute"]
    VM["PrototypeViewModel<br/>界面状态与各后端、存储的装配"]
    UI["各功能的 ui 包<br/>页面与组件"]
    Model["各功能包根目录<br/>纯数据类型"]
    Data["各功能的 data 包<br/>后端、存储、文件读写"]
    Common["common 包<br/>公共组件、主题、断行"]
    Prefs[("SharedPreferences 与文件")]

    Activity --> VM
    Activity --> App
    App --> VM
    App --> UI
    App --> Data
    UI --> Model
    UI --> Common
    VM --> Data
    Data --> Model
    Data --> Prefs
```

**入口**：每次进程启动先经过 `ZeroTermuxApplication`：`CrashGuard` 读出上一个进程留下的“进行中”标记，连续两次异常退出时让本进程进入修复模式。`MainActivity` 创建 ViewModel，应用主题和语言过渡，把状态交给 `ZeroTermuxApp`。长按图标的快捷方式也从这里进入，转成 ViewModel 里的一次性请求。

**导航**：`AppNavigation` 保存当前的底栏页签、打开的页面和页面所显示的对象，随 Activity 保存与恢复。每个页面有固定的上一页（例如密钥详情的上一页是密钥列表），返回时回到上一页，页面切换的方向也由这条链的深度决定。没有使用导航库。

**连接**：`ZeroTermuxApp` 和 `SettingsRoute` 从 ViewModel 取状态，交给页面；页面的操作通过回调回到这里，再调用后端或存储。需要读写文件的操作（备份导入导出、读取密钥文件名）也在这一层接到 `data/` 的函数上。

**后端**：`EnvironmentBackend` 只有真实实现 `RealEnvironmentBackend`（进程级单例 `EnvironmentListing`），SSH 主机经 cbssh 真实连接（`ssh/data/RealSshBackend` 与 `SshSessionHost`），AI 助手由 `ai/data/RealAi` 发送真实请求，同步由 `sync/data/SyncService` 提供真实实现（WebDAV、Workers、SFTP 三种传输）。

与进程同寿命、生命周期长于 ViewModel 的宿主是进程级单例：环境后端 `EnvironmentListing`、Termux 与 rootfs 安装器 `TermuxInstalls`/`RootfsInstalls`、运行方式探测 `RuntimeProbes`、本机会话 `RealSessions`、SSH 会话 `SshSessions`、插件宿主 `PluginHosts` 与任务调度 `PluginTasks`、插件入口点的存储与快捷方式对账 `PluginEntryStore`/`PluginEntryShortcuts`/`PluginEntryHome`、开机目标 `PluginBoot`、同步服务 `SyncServices` 与外观行为设置 `AppSettings` 等；SSH 主机、密钥、同步配置与同步密钥的存储也各有一个进程级共享实例（`SshHostStore.shared`、`SshKeyStore.shared`、`LocalSyncSettings.shared`、`AndroidSyncSecrets.shared`）。`PrototypeViewModel` 按 `Context` 各取一次并持有引用；`ZeroTermuxApp` 与页面只从 ViewModel 读状态、调函数，不直接访问这些单例。

## 约束

`./gradlew :app:checkArchitecture` 检查前八条，CI 每次都运行，失败时会写出违反的位置和改法。

1. 只有 `app` 包、`MainActivity` 和各 `data/` 包可以引用 `data/` 包。页面、模型和公共代码需要的数据作为参数传入，操作改为回调，由 `app` 层连接到数据层。
2. `app` 在最上层：除 `MainActivity` 外，`app` 以外的代码不引用 `app` 包。
3. `common` 在最下层：不引用任何功能包，只引用自身和资源。
4. 功能包之间的依赖方向如下表：每行是引用方，列出它允许依赖的其他功能包。`app`（含 `MainActivity`）在最上层可依赖一切，`common` 在最下层不依赖功能包；表外的依赖一律报错，报错会指出是哪条边、要改哪里。† 标记的边处于依赖环上：被引用方能沿依赖关系回到引用方（两端在同一个强连通分量里），是现状中已有的循环依赖，拆模块前要按方向整理；`download` 与 `runtime` 当前没有指向其他功能包的依赖。

   | 引用方 | 允许依赖的功能包 |
   | --- | --- |
   | `access` | `ai`、`ssh` |
   | `ai` | `environment`†、`ssh`† |
   | `catalog` | `download`、`environment`†、`plugins`† |
   | `download` | 无 |
   | `environment` | `catalog`†、`download`、`plugins`†、`report`†、`runtime`、`settings`†、`ssh`†、`terminal`† |
   | `files` | `environment`、`runtime`、`ssh` |
   | `fullbackup` | 无 |
   | `mcp` | `access` |
   | `plugins` | `download`、`environment`†、`runtime`、`sync`† |
   | `remote` | `access` |
   | `repair` | `environment` |
   | `report` | `environment`†、`ssh`† |
   | `runtime` | 无 |
   | `server` | `access`、`remote` |
   | `settings` | `ai`†、`plugins`†、`sync`†、`terminal`† |
   | `ssh` | `environment`†、`terminal`† |
   | `sync` | `settings`†、`ssh`† |
   | `terminal` | `ai`†、`environment`†、`plugins`†、`runtime`、`ssh`† |
   | `update` | `catalog`、`download` |

5. 界面文字只通过 `common/TextWrapping.kt` 的 `stringResource` 和 `pluralStringResource` 取得，Compose 自带的同名函数只在该文件中出现。
6. `SharedPreferences` 只出现在各 `data/` 包和 `PrototypeViewModel.kt`。
7. 不用 JDK 的进程查询 API（`ProcessHandle`、`Process.toHandle()`）：这些类不在 Android SDK 中，Kotlin 能编译只是因为本机 JDK 提供了它们，低版本设备上第一次调用就会 `NoClassDefFoundError`；进程树清理走进程表加 kill 命令（参考 `plugins/data/PluginScriptRunner.kt`）。
8. 主程序不用 `runCatching`：它会连 `CancellationException` 与编程错误一起吞掉，常把失败变成默认值，损坏的数据随后被保存覆盖；只捕获具体异常类型，没有数据与数据损坏要分开。
9. 应用只有一个 Activity（`singleTask`）。Android 13 起切换语言不重建 Activity。
10. 终端配色在深浅两种主题下都保持深色。
11. 终端会话按“环境的文件是否真的在设备上”分界：文件在的环境（装完 Termux 基础包的 Termux 环境、已安装的 rootfs 环境）接真实 pty 进程，由前台服务 `terminal/data/TerminalSessionService` 托管；没有文件的环境没有可启动的进程，后端保持它停止并在启动时报环境不支持。
12. SSH 会话由 `ssh/data/SshSessionHost` 托管：每个会话一个 `SshClientSession` 和一个 `SshSessionTransport`，后者在重连时换入新通道、对界面保持同一个 `TerminalTransport`，屏幕内容不丢；前台服务的存活计数把本地 pty 与 SSH 会话相加。

## 跨功能的部分

- **本地化**：文案在 `res/values` 与 `res/values-zh`，法、印尼、日、韩由 `translations/` 译表经 `tools/i18n.py` 生成到 `res/values-*`；语言设置见 `settings` 与 `app/LanguageTransition`。中文断行依赖 `common/TextWrapping` 的分词和词表。
- **主题与动效**：配色由所选色相生成（`common/Theme`），所有颜色角色带过渡；页面过渡在 `app/Navigation`。
- **快捷方式**：动态快捷方式随状态发布（`app/AppShortcuts`），修复模式是静态快捷方式（`res/xml/shortcuts.xml`）。

## 将要变化的部分

目前只有一个 Gradle 模块，按包划分，界限由 `checkArchitecture` 保障。是否拆成多个模块待讨论，结论开 issue 定；在那之前 `ui/` 与 `data/` 的分层规则不变。

- 现状：主源码约 3.7 万行（`git ls-files` 统计 `app/src/main`），测试另有约 1.7 万行。运行核心各部分（PRoot、chroot-ng、ruri chroot、Termux 兼容环境、SSH、下载站与签名清单、插件、同步、AI、问题报告）都只有真实实现。
- Kotlin 的 `internal` 只在模块之间起作用，分包后跨包仍可见，所以界限靠检查保障。检查是测试源码集里的 `dev.zerotermux.verify.ArchitectureCheck`（`checkArchitecture` 任务在单元测试的类路径上运行它，自身也有单元测试），仍是文本规则，不需要新增依赖。
- 已知要在拆模块时处理的：约束 4 表中带 † 的边是现状的循环依赖，要按依赖方向整理；插件目录的数据里存的是资源 ID，要先拆资源或改模型。
- 不采用：只拆文件仍然一个包（约束没有东西保障）；用 detekt 或 Konsist 写架构规则（要新增依赖和测试源集，而规则只有几条）。
