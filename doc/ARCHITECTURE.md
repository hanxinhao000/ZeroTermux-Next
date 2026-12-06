# 架构

本文是 ZeroTermux‑Next 的仓库地图：先说明每个目录放什么，再说明代码各部分如何配合，最后列出改动时不能破坏的约束。细节看各文件本身的注释，文件职责的完整列表在[开发文档](development.md#当前结构)。

## 目录

```
README.md            项目介绍
AGENTS.md            给 AI 工具和贡献者的工作规则
CONTRIBUTING.md      贡献流程
LICENSE              GPL-3.0
.github/             issue 与 PR 模板
doc/
  ARCHITECTURE.md    本文
  design.md          界面规则与各页面设计
  development.md     构建、示例数据、验证方法
  decisions/         决策记录
  icon/              应用图标源文件
app/                 Android 应用（唯一的模块）
  build.gradle.kts   构建类型：debug、demo、release
  src/main/
    AndroidManifest.xml
    java/io/zerotermux/next/   全部 Kotlin 源码，同一个包
    res/                       文案（values、values-zh）、图标、快捷方式、语言配置
gradle/, gradlew     Gradle Wrapper
```

## 代码地图

```mermaid
flowchart TD
    Activity["MainActivity<br/>唯一的 Activity，接收快捷方式"]
    App["ZeroTermuxApp<br/>导航、页面切换、对话框"]
    VM["PrototypeViewModel（Appearance.kt）<br/>持有全部状态与模拟后端"]
    Screens["各页面<br/>EnvironmentHome、EnvironmentDetailsScreen、CreateEnvironmentScreen、<br/>TerminalScreen、Plugins、SettingsScreen、SshKeys、Permissions、Repair、About……"]
    Common["公共界面<br/>CommonUi、PressFeedback、TextWrapping"]
    Backends["模拟后端与存储<br/>EnvironmentBackend、MockSshBackend、SshKeyStore、<br/>PluginStore、LocalSyncSettings"]
    Prefs[("SharedPreferences")]

    Activity --> VM
    Activity --> App
    App --> VM
    App --> Screens
    Screens --> Common
    VM --> Backends
    Backends --> Prefs
```

**入口。** `MainActivity` 创建 ViewModel，套上主题（`Appearance.kt`）和语言过渡（`AppLanguage.kt`），把状态交给 `ZeroTermuxApp`。长按图标的快捷方式也从这里进入，转成 ViewModel 里的一次性请求。

**导航。** `ZeroTermuxApp.kt` 用一个 `Page` 枚举和若干 `rememberSaveable` 状态决定当前页面，页面之间用 `AnimatedContent` 过渡，前进与后退方向由页面深度决定。没有使用导航库。底栏的三个页签是 `Destination`。

**页面。** 每个页面是一个接收数据和回调的 Composable，自己不持有业务状态，也不直接访问 ViewModel。页面内部的临时状态（输入框内容、展开的菜单）留在页面里。

**状态与后端。** `PrototypeViewModel` 持有全部后端，各后端用 `StateFlow` 暴露状态。`EnvironmentBackend` 是接口，目前只有 `MockEnvironmentBackend` 一个实现；正式的运行核心将实现同一接口。SSH、密钥、插件、同步目前是具体类，接入真实实现时再抽出接口。

**公共界面。** `CommonUi.kt` 放应用栏、操作行、三段式选择、信息行、发行版标志等；`PressFeedback.kt` 放按压反馈；`TextWrapping.kt` 提供项目内的 `stringResource`，负责中文按词断行。

## 约束

- 页面不直接访问 ViewModel 和后端，只通过 `ZeroTermuxApp` 传入的数据和回调工作。
- 只有后端、存储类和少数设置（语言、权限提醒）读写 `SharedPreferences`，页面不碰持久化。
- 界面文字只通过 `TextWrapping.kt` 的 `stringResource` 取得；`androidx.compose.ui.res.stringResource` 只在该文件中出现。
- 示例数据以 `example-` 前缀或固定 ID 区分，永远不写入保存的数据，关掉示例后不留痕迹。
- 应用只有一个 Activity（`singleTask`）。Android 13 起切换语言不重建 Activity。
- 终端配色在深浅两种主题下都保持深色。

## 跨模块问题

- **本地化。** 文案在 `res/values` 与 `res/values-zh`，语言设置见 `AppLanguage.kt`。中文断行依赖 `TextWrapping.kt` 的分词和词表。
- **主题与动效。** 配色由所选色相生成（`Appearance.kt`），所有颜色角色带过渡；页面与局部动效的时长常量也在这里。
- **示例数据。** 由调试工具中的开关统一控制，`PrototypeViewModel.setExamples` 同时作用于全部后端。
- **快捷方式。** 动态快捷方式随状态发布（`AppShortcuts.kt`），修复模式是静态快捷方式（`res/xml/shortcuts.xml`）。

## 将要变化的部分

运行核心（PRoot、Termux 原生环境、AVF）、真实终端、SSH 与同步接入后，会拆出独立模块，模拟后端退为测试与演示用途。届时更新本文的目录和代码地图，并为新模块补充各自的说明。
