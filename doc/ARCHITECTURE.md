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
  development.md     构建、示例数据、验证方法
  runtime.md         运行核心、备份格式、下载清单、插件
  plugins.md         插件开发：包结构、plugin.json、脚本协议、发布
  upstreams.md       上游的登记与同步流程
  icon/              应用图标源文件
upstream/            每个上游一个登记文件（来源、锁定版本、校验值、许可证）
tools/upstream.py    上游的检查、更新、验证与构建产物生成
app/                 Android 应用（目前唯一的模块）
  build.gradle.kts   构建类型（debug、demo、release）与 checkArchitecture 任务
  src/main/
    AndroidManifest.xml
    java/dev/zerotermux/   Kotlin 源码，按功能分包，见下一节
    cpp/                       原生代码：libztpty.so 本地伪终端，terminal/data/PtyProcess 经 JNI 调用
    res/                       文案（values、values-zh）、图标、快捷方式、语言配置
    assets/                    开源许可清单 licenses.json 与各许可证文本（licenses/）
gradle/, gradlew     Gradle Wrapper
```

## 包

源码根包是 `dev.zerotermux`，其中只有 `MainActivity`。其余代码按功能分包，每个功能包内分三层：

- **包根目录**：纯数据类型，例如 `LinuxEnvironment`、`SshKey`。界面和数据层都可以用。
- **`data/`**：存储、后端和读写文件的代码，例如 `SshKeyStore`、`SwitchingEnvironmentBackend`（真实与模拟环境后端的总开关）。
- **`ui/`**：Composable 页面和组件。只接收数据和回调，不引用 `data/`。

| 包 | 内容 |
| --- | --- |
| `app` | 组合根（最上层）：`ZeroTermuxApp`（页面切换和各页的连接）、`Navigation`（页面枚举、`AppNavigation` 导航状态与返回规则、页面过渡）、`PrototypeViewModel`（持有全部后端与存储、终端会话状态）、`SettingsRoute`（设置及其子页）、`SessionsTab`、`BottomNavigation`、`LanguageTransition`、`AppShortcuts` |
| `common` | 最下层的公共部分：公共界面组件（`CommonUi`）、按压反馈（`PressFeedback`）、中文断行与取词（`TextWrapping`）、配色与主题（`Theme`）、时间常量 |
| `environment` | 环境与会话的模型、导出清单格式；`data/` 后端接口、真实与模拟实现、运行方式探测、清单读写；`ui/` 环境的名称与标志、首页、详情、创建、安装进度、多选栏、确认框 |
| `terminal` | 终端页与 termlib 终端界面、按会话持有传输与 AI 的 `TerminalWorkspace`、让 AI 操作会话的 `TerminalAgent`、输入区上方的 AI 栏；`data/` 是实现 `TerminalTransport` 的模拟 shell 与本地伪终端 `PtyProcess`（JNI `libztpty.so`） |
| `ai` | AI 设置、确认方式、AI 的步骤与回答等模型；`data/` 设置存储、API 密钥封存、真实后端（`RealAi`/`AiApi`/`AiHttp`）与模拟的 AI、连接测试；`ui/` 设置页、终端里布置任务的面板 |
| `ssh` | 主机、认证方式、密钥、连接回调与连接的模型；`data/` 示例主机的模拟后端、真实主机的后端与会话托管（cbssh 连接、事件驱动的认证流、断线重连）、密钥存储；`ui/` 主机行与编辑框、认证、密钥页 |
| `plugins` | 插件模型、清单与脚本协议的类型；`data/` 插件目录与安装状态、`plugin.json` 解析、`.ztplugin` 安装包的校验与安装、脚本调用；`ui/` 市场与详情。目录里的示例插件（`Plugin`）与 `.ztplugin` 装出的真实插件（`InstalledPlugin`）是两条数据，由 `PluginEntry` 在界面层合并展示 |
| `catalog` | 下载清单 `catalog.json` 的条目类型（插件与 rootfs 共用）；`data/` 验签、解析、跳过原因、本机缓存读写 |
| `sync` | 同步方式与配置；`data/` 本地保存；`ui/` 设置页 |
| `report` | 问题报告的模型、组装与脱敏、各失败面的草稿类型；`data/` 崩溃报告的本机保存、上传与崩溃处理；`ui/` 报告预览与发送页 |
| `settings` | 外观、导航（含底栏页签 `Destination`）、权限、语言的设置模型；`data/` 权限提醒、语言存储、开源许可清单与文本读取；`ui/` 设置首页、权限、关于与开源许可、调试工具 |
| `repair` | 修复模式页 |
| `runtime` | 运行引擎的启动描述（`RootfsEngine`、`LaunchSpec`、`RuntimePaths`、`ChrootOptions`）；`data/` PRoot、chroot-ng 与 ruri 的启动参数（ruri 经 su 调用，另有停止命令与 /proc/mounts 卸载检查）、/proc 替代文件的内容与绑定；原版 ZeroTermux 备份包的识别与 ELF 架构判断、Termux 初始文件包的校验与解包 |

## 代码如何配合

```mermaid
flowchart TD
    Activity["MainActivity<br/>唯一的 Activity，接收快捷方式"]
    App["app 包<br/>ZeroTermuxApp、AppNavigation、SettingsRoute"]
    VM["PrototypeViewModel<br/>持有全部后端与存储、终端会话状态"]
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

**入口。** `MainActivity` 创建 ViewModel，套上主题和语言过渡，把状态交给 `ZeroTermuxApp`。长按图标的快捷方式也从这里进入，转成 ViewModel 里的一次性请求。

**导航。** `AppNavigation` 保存当前的底栏页签、打开的页面和页面所显示的对象，随 Activity 保存与恢复。每个页面有固定的上一页（例如密钥详情的上一页是密钥列表），返回时回到上一页，页面切换的方向也由这条链的深度决定。没有使用导航库。

**连接。** `ZeroTermuxApp` 和 `SettingsRoute` 从 ViewModel 取状态，交给页面；页面的操作通过回调回到这里，再调用后端或存储。需要读写文件的操作（导入导出清单、读取密钥文件名）也在这一层接到 `data/` 的函数上。

**后端。** `EnvironmentBackend` 有真实与模拟两个实现，由 `SwitchingEnvironmentBackend` 按调试工具的「模拟数据」开关（默认关）统一转发；两者共用同一份环境记录。SSH 主机的真实连接已接入（示例主机仍走模拟），AI 助手由 `AiBackends` 按同一开关在真实与模拟后端间选择，同步仍是模拟实现。

## 约束

`./gradlew :app:checkArchitecture` 检查前五条，CI 每次都运行，失败时会写出违反的位置和改法。

1. 只有 `app` 包、`MainActivity` 和各 `data/` 包可以引用 `data/` 包。页面、模型和公共代码需要的数据作为参数传入，操作改为回调，由 `app` 层连接到数据层。
2. `app` 在最上层：除 `MainActivity` 外，`app` 以外的代码不引用 `app` 包。
3. `common` 在最下层：不引用任何功能包，只引用自身和资源。
4. 界面文字只通过 `common/TextWrapping.kt` 的 `stringResource` 和 `pluralStringResource` 取得，Compose 自带的同名函数只在该文件中出现。
5. `SharedPreferences` 只出现在各 `data/` 包和 `PrototypeViewModel.kt`。
6. 示例数据以 `example-` 前缀或固定 ID 区分，只在调试工具的「模拟数据」总开关打开时出现，永远不写入保存的数据，关掉后不留痕迹；该开关默认关闭，发布版无法打开。
7. 应用只有一个 Activity（`singleTask`）。Android 13 起切换语言不重建 Activity。
8. 终端配色在深浅两种主题下都保持深色。
9. 终端会话按“环境的文件是否真的在设备上”分界：文件在的环境（装完 Termux 基础包的 Termux 环境、已安装的 rootfs 环境）接真实 pty 进程，由前台服务 `terminal/data/TerminalSessionService` 托管；没有文件的环境没有可启动的进程——真实后端里它们保持停止并在启动时报环境不支持，示例数据打开时才接模拟 shell。
10. SSH 会话由 `ssh/data/SshSessionHost` 托管：每个会话一个 `SshClientSession` 和一个 `SshSessionTransport`，后者在重连时换入新通道、对界面保持同一个 `TerminalTransport`，屏幕内容不丢；前台服务的存活计数把本地 pty 与 SSH 会话相加。

## 跨功能的部分

- **本地化。** 文案在 `res/values` 与 `res/values-zh`，语言设置见 `settings` 与 `app/LanguageTransition`。中文断行依赖 `common/TextWrapping` 的分词和词表。
- **主题与动效。** 配色由所选色相生成（`common/Theme`），所有颜色角色带过渡；页面过渡在 `app/Navigation`。
- **示例数据。** 由调试工具中的「模拟数据」总开关统一控制，默认关闭；`PrototypeViewModel.setExamples` 同时作用于全部后端与存储，故障开关只在它打开时显示。
- **快捷方式。** 动态快捷方式随状态发布（`app/AppShortcuts`），修复模式是静态快捷方式（`res/xml/shortcuts.xml`）。

## 将要变化的部分

目前只有一个 Gradle 模块，按包划分，界限由 `checkArchitecture` 守住。运行核心（见 [runtime.md](runtime.md)）还剩同步接入；需要定义正式的后端接口时，把后端接口拆成独立模块，由模块依赖取代 `ui/` 与 `data/` 的规则。

- 现在不拆：源码不到一万行，编译速度没有差别；同步的接口还没定，现在拆，接入时还要再拆一次。
- Kotlin 的 `internal` 只在模块之间起作用，分包后跨包仍可见，所以界限靠检查守住。检查只有几条文本规则，不需要新增依赖。
- 已知要在拆模块时处理的：`environment` 与 `plugins`、`settings`、`ssh` 之间有互相引用，要按依赖方向整理；插件目录的数据里存的是资源 ID，要先拆资源或改模型。
- 不采用：只拆文件仍然一个包（约束没有东西守住）；现在就拆成 `:core`、`:feature:*`、`:app`（见上）；用 detekt 或 Konsist 写架构规则（要新增依赖和测试源集，而规则只有几条）。
