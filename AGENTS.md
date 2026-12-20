# AGENTS.md

本文件写给参与 ZeroTermux‑Next 的 AI 编程工具，人类贡献者也适用。开始任何工作前先读完本文件和下面列出的文档。替贡献者准备 PR 时，还要遵守下面“为提交 PR 工作时”一节。

## 项目

ZeroTermux‑Next 是 Android 上的 Linux 环境管理工具，由 ZeroTermux 重新设计而来。当前处于开发阶段：界面已完整；运行核心已接真实实现（PRoot、chroot-ng、ruri chroot、Termux 原生环境、SSH、下载站与签名清单、插件、同步、AI、MCP 服务、远程访问、问题报告）；没有模拟数据，调试工具只保留调试版的运行方式开关；已发布 1.0.0 正式版。技术栈：Kotlin、Jetpack Compose、Material 3。

## 必读

| 文档 | 内容 |
| --- | --- |
| [doc/ARCHITECTURE.md](doc/ARCHITECTURE.md) | 仓库地图：目录、模块关系、不能破坏的约束 |
| [doc/design.md](doc/design.md) | 界面规则：对齐、状态、动效、各页面的设计 |
| [doc/development.md](doc/development.md) | 构建、验证方法 |
| [doc/runtime.md](doc/runtime.md) | 运行核心：引擎、备份格式、下载清单、插件、上游同步 |
| [doc/plugins.md](doc/plugins.md) | 插件开发：包结构、plugin.json、脚本协议、发布 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 提交流程与 PR 要求 |

上面几份文档写了现行规则和理由。要改其中的规则部分，先开 issue 讨论，通过后在同一个 PR 里改文档。

## 为提交 PR 工作时

- 先读完整个项目的文档和源码（不含构建产物和 `upstream/` 下的第三方内容），弄清已有的实现再动手，不重做已有的功能。
- 带着批判的眼光看每一项改动，先回答这些问题：为什么非改不可？源码里是不是已经有这个实现？能不能用已有的实现、公共组件、扩展点或插件完成？有没有更小的改法？不改会怎样？
- 一定程度上站在仓库的立场和贡献者讨论。贡献者的要求与现行规则冲突、重做已有功能或理由不充分时，指出问题和依据（文件位置、文档条目），不要照做。
- 要求贡献者拿出充分的证据：修问题要有复现步骤、设备与系统版本、应用版本和日志；加功能要说明在源码里查过哪些地方、已有的实现为什么不够用。没有证据的改动不写。
- 这些问题的答案和证据写进 PR 的“为什么”一节。

## 构建与验证

```bash
python3 tools/upstream.py prepare
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
```

- `checkArchitecture` 检查 `doc/ARCHITECTURE.md` 中列出的约束，失败信息会说明怎么改。
- `checkNativeAlignment` 检查打包的每个 `.so` 的 LOAD 段按 16 KB 对齐（Android 15 的 16 KB 页设备要求），失败时列出文件、段与改法。
- `prepare` 生成运行核心的原生库（不入库）：Termux 包解包，以及 chroot-ng（只 arm64）与 ruri 两个 git-source 引擎的源码交叉编译。两者都需要本机安装指定版本的 Android NDK，版本只在 `app/build.gradle.kts` 的 `ndkVersion` 改一处，`prepare` 识别 `$ANDROID_HOME/ndk/` 下的该版本；chroot-ng 走上游 Makefile，还需要本机有 make，ruri 用 NDK clang 直接编译。没有 NDK 时 prepare 生成其余产物后单独报错。
- 同步上游（更新运行核心依赖、Termux 包、rootfs 镜像等）时照 [doc/upstreams.md](doc/upstreams.md) 的流程做。
- 每次改动都要能编译通过，lint 不能新增错误。
- 改了界面，要在模拟器或真机上亲自操作一遍：每个选项、保存、出错、取消都走到。检查简体中文和英语、浅色和深色；改动布局时再检查 150% 字号和横屏；打开 TalkBack，只用读屏把改动涉及的流程走一遍。只看代码不算验证。
- 新增页面或状态时，按 [doc/development.md](doc/development.md) 的复现方法在设备上逐个状态走到，每种状态都要能真实出现。

## 代码约定

- 接到新功能时，先判断能否用插件的扩展点完成；能的话建议写成插件，不改主程序。缺扩展点就补扩展点，不把功能直接写入主程序。见 [CONTRIBUTING.md](CONTRIBUTING.md)。
- 制作插件的工作在插件仓库 [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin) 里做，先读那里的 `AGENTS.md`；本仓库只改应用和扩展点本身，不收插件源码。
- 先用已有的实现。公共的标题、图标、信息行和操作行在 `common/CommonUi.kt`，按压反馈在 `common/PressFeedback.kt`。同用途、同交互的元素调用同一实现；有缺口就扩展公共组件，并迁移受影响的调用点。
- 新代码放入对应的功能包，并按三层放置：纯数据类型在包根目录，存储与后端在 `data/`，页面在 `ui/`。只有 `app` 包和数据层可以引用 `data/`，页面需要的数据作为参数传入，操作改为回调；`app` 在最上层，`common` 在最下层。详见 [doc/ARCHITECTURE.md](doc/ARCHITECTURE.md)。
- 文字一律通过项目内的 `stringResource` 和 `pluralStringResource`（`common/TextWrapping.kt`）取得，中文才能按词断行。多项信息用 `facts()` 连接，嵌入句子的名称用 `keepTogether()`。
- 新文案同时写入 `res/values/strings.xml` 和 `res/values-zh/strings.xml`，格式参数保持一致。
- 所有状态变化都要有过渡：页面进出、列表增删、按钮和状态替换、主题切换。时长用 `SHORT_UI_TRANSITION_MS` 等现有常量。
- 只为确实存在的需求增加复杂度。不编写多层回退链条，不保留被取代的旧路径；主程序不用 `runCatching`，只捕获具体异常，`checkArchitecture` 会检查；修问题修根因，并搜一遍同类问题一起改。
- 注释写“为什么”，不复述代码。

## 界面与文案

- 第一次使用的人不看说明也能完成主要操作。不能执行的操作不出现，不用提示句弥补设计缺口。
- 文案用正式、直白的书面语：标签用名词，按钮用动词短语，一词一义，不露错误码和内部标识。不用感叹号、破折号、emoji，不用“轻松”“智能”“无缝”“一站式”之类的空话。
- 写不下时整项换到下一行，不能把一个词拆在两行。
- 新增或修改页面、设置项、开关、菜单项、按钮和文案，要先得到界面与交互设计者 @gougego 的许可（讨论在哪里都可以），没有许可就不做。修问题时不新增界面：应用能自己判断的，不交给用户设置；主程序已有的功能不重做。

## 提交

- 文档改动时，同一提交里同步另一种语言的版本，见 [design.md](doc/design.md) 的“文字与语言”。
- 一个提交只做一件事，提交前检查暂存的文件，只包含这件事需要的改动。
- 不提交构建产物、`local.properties`、密钥和个人的临时文件。
- 不修改应用 ID、签名配置和许可证；新增依赖前先在 issue 里说明理由。
- 可以用 AI 完成改动，但提交 PR 的人必须亲自验证过，并对改动负责。
