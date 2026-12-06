# ZeroTermux‑Next 开发文档

## 本地构建

- JDK 17，Android SDK Platform 35 和 Build Tools 35.0.0。
- Android 应用的最低版本是 API 26。UI 使用 Kotlin、Jetpack Compose 和 Material 3。
- Android Studio 可以直接打开项目根目录。命令行可设定 `JAVA_HOME` 与 `ANDROID_HOME`，或通过本机 `local.properties` 指定 SDK 路径。

```bash
./gradlew :app:checkArchitecture :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.zerotermux.next/.MainActivity
```

| 构建类型 | 用途 |
| --- | --- |
| `debug` | 日常开发，设置中有「调试工具」 |
| `demo` | 演示与性能测量：R8 优化、不可调试、保留调试工具，用调试密钥签名 |
| `release` | 正式发布，不含调试工具 |

`demo` 和 `debug` 使用同一个应用 ID 与签名，可以互相覆盖安装。Compose 的基线配置由 `profileinstaller` 安装，量滑动性能时用 `demo`。

## 当前结构

源码都在 `app/src/main/java/io/zerotermux/next/`。

| 文件 | 职责 |
| --- | --- |
| `MainActivity.kt` | 启动应用、主题与系统栏，收集 ViewModel 的界面状态；接收长按图标的快捷方式；`singleTask`，从后台回来保持原页面 |
| `ZeroTermuxApp.kt` | 顶层导航、页面切换动画、会话页、多选、各类确认框、快捷方式的处理与发布 |
| `Appearance.kt` | 外观偏好、按主题色相生成整套配色、全部颜色角色的过渡 |
| `PrototypeViewModel.kt` | 持有全部模拟后端与存储；外观与导航设置的读写；示例数据开关、删除密钥、启动环境、快捷方式请求 |
| `AppLanguage.kt` | 应用内语言设置与切换时的淡入淡出（不重建页面） |
| `TextWrapping.kt` | 中文按词断行：ICU 分词加词表，项目内的 `stringResource` 都经过它 |
| `CommonUi.kt` | 应用栏、分组标题、发行版标志与强调色、操作行、三段式选择、`facts()` 信息行、相对时间 |
| `PressFeedback.kt` | 圆形、胶囊与整行的按压状态层 |
| `EnvironmentHome.kt` | 首页：权限提醒、继续使用、首次使用、环境与 SSH 主机行、添加对话框 |
| `EnvironmentBatchBar.kt` | 多选时的底部导出与删除 |
| `EnvironmentDetailsScreen.kt` | 环境详情：身份与主操作、运行情况、会话、插件、管理 |
| `EnvironmentNavigation.kt` | 等宽底部页签、选中页签淡入淡出 |
| `CreateEnvironmentScreen.kt` | 创建来源、发行版选择、确认与重名编号、步骤切换动画 |
| `InstallProgress.kt` | 下载、解压、首次配置三阶段进度，失败原因与继续下载 |
| `TerminalScreen.kt` | 终端页：顶栏、会话切换、宽屏标签条、扩展按键、横屏与实体键盘 |
| `TerminalInput.kt` | 原型命令行：输入、粘贴、Ctrl 与 Alt、历史、补全、清屏 |
| `Plugins.kt` | 插件目录、已安装状态、市场列表、插件详情与安装目标 |
| `EnvironmentPreviewFiles.kt` | 原型清单读取、单独导出与按目录批量导出 |
| `SettingsScreen.kt` | 设置首页、语言、默认打开页、环境页显示 |
| `Permissions.kt` | 权限列表、授权状态、系统设置入口、首页提醒的“不再提醒” |
| `SyncSettings.kt` | 三种同步方式的配置表单与本地保存 |
| `SshPreview.kt` | SSH 主机、识别出的系统、上次连接时间与模拟会话 |
| `SshPreviewScreen.kt` | SSH 主机行、系统图标、主机编辑对话框 |
| `SshAuthentication.kt` | 密码、SSH 密钥和安全密钥（FIDO2）认证的选择与模拟流程 |
| `SshKeys.kt` | SSH 密钥的存储、生成、导入、注册安全密钥，列表与详情页 |
| `AppShortcuts.kt` | 长按图标的动态快捷方式；修复模式是 `res/xml/shortcuts.xml` 中的静态快捷方式 |
| `Repair.kt` | 修复模式页 |
| `About.kt` | 关于页与开源许可 |
| `EnvironmentBackend.kt` | 环境、运行状态、终端会话与模拟操作。正式运行核心的 API 另行讨论 |

## 模拟数据与验证

- 首次打开显示首次使用卡片。设置 →「调试工具」可打开示例数据，覆盖各种状态：
  - 环境：Debian 13（运行中，2 个会话，其中一个在运行 htop）、Ubuntu 26.04（已停止，第一次启动会模拟失败，重试成功）、alpine-ci（启动失败、改过名）、Termux 原生环境。
  - SSH 主机：NAS（SSH 密钥）、pi.local、build.example.com（安全密钥，需要 PIN）、从未连接过的 router。
  - SSH 密钥：普通密钥、有口令的 RSA 密钥、需要 PIN 的安全密钥。
  - 插件：已安装、可更新、已停用等状态。
  - 示例数据都以 `example-` 或固定 ID 区分，不写入保存的数据。
- 下载 Ubuntu 时第一次会在下载到 40% 时模拟网络中断，“继续下载”从中断处完成。
- 「打开终端」建立新会话，「继续」回到最近的会话。终端可以输入，回车后命令留在屏幕上但不执行；`clear`、Ctrl+L 和「重置终端」清屏。关闭仍在运行程序的会话前会确认。
- 连接 SSH 主机时，模拟按地址给出系统信息：含 `pi` 识别为 Raspberry Pi OS，含 `nas` 识别为 Debian，其余在 Ubuntu、Alpine、Fedora 中固定选一个。模拟会话没有网络连接；安全密钥的 PIN 测试值是 0000。
- SSH 密钥的公钥由随机字节按 OpenSSH 格式生成，指纹按公钥计算；导入只读取文件名。
- 同步设置只保存所选方式的连接参数，Workers 的 API 令牌只记录是否已填写。
- 导入导出使用 `.ztpreview` 清单，只包含名称和发行版类型，以 `application/octet-stream` 写出以保留扩展名。
- 环境记录用本地稳定 ID 区分；运行状态和终端会话在进程重开后重置。
- 长按图标的入口可以用 adb 直接触发，例如 `adb shell am start -a io.zerotermux.next.action.REPAIR -n io.zerotermux.next/.MainActivity`，其余动作是 `CONTINUE`、`NEW_SESSION`、`SSH`、`PLUGINS`。

## 本地化

可翻译文案位于 `res/values/strings.xml` 和 `res/values-zh/strings.xml`。应用按 Android 系统语言解析简体中文和 English，其他语言回退到英语。品牌与发行版名称、通用元数据格式只在默认资源声明一次。新增文案需要更新两个语言版本并保持格式参数一致。中文的复数资源只写 `other`。

## 素材来源

Debian Open Use Logo © 1999 Software in the Public Interest, Inc.。项目使用 CC BY‑SA 3.0 授权，将 SVG 转成 Android VectorDrawable。Ubuntu Circle of Friends 来自 Canonical，用于辨认对应发行版。资源文件注明了官方素材地址。[Debian 素材与许可证](https://www.debian.org/logos/) · [CC BY‑SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) · [Canonical 的 Ubuntu 标志说明](https://canonical.com/blog/a-new-look-for-the-circle-of-friends)

界面图标中的扳手、钥匙、USB 与外部链接图标取自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。应用图标是本项目原创，源文件在 `doc/icon/zerotermux-next-icon.svg`。
