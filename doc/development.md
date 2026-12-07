[English](development.en.md)

# ZeroTermux‑Next 开发文档

## 本地构建

- JDK 17，Android SDK Platform 35 和 Build Tools 35.0.0。
- Android 应用的最低版本是 API 26。UI 使用 Kotlin、Jetpack Compose 和 Material 3。
- Android Studio 可以直接打开项目根目录。命令行可设定 `JAVA_HOME` 与 `ANDROID_HOME`，或通过本机 `local.properties` 指定 SDK 路径。
- 运行核心用的原生库（PRoot、加载器和依赖库）由 `tools/upstream.py prepare` 按 `upstream/` 里的登记文件生成：从 Termux 官方软件源下载固定版本的软件包，校验 SHA256 后解包，改写依赖名并写入 `app/src/main/jniLibs/`（生成物不入库）。需要 Python 3 和网络；下载的包缓存在 `build/upstream-cache/`，重复运行不再联网。上游的来源、版本、许可证和同步方法见 [doc/upstreams.md](upstreams.md)。
- chroot-ng 运行引擎的原生库（只 arm64）由 `tools/build-chroot-ng.py` 按 `upstream/chroot-ng.json` 登记的固定提交从源码编译生成，同样不入库；需要 Android NDK（`ANDROID_NDK_HOME`、`ANDROID_NDK_LATEST_HOME` 或 `$ANDROID_HOME/ndk/` 下的最新版本），没有 NDK 时脚本会提示安装。

```bash
python3 tools/upstream.py prepare
python3 tools/build-chroot-ng.py
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.zerotermux.next/.MainActivity
```

| 构建类型 | 用途 |
| --- | --- |
| `debug` | 日常开发，设置中有「调试工具」 |
| `demo` | 演示与性能测量：R8 优化、不可调试、保留调试工具，用调试密钥签名 |
| `release` | 正式发布，不含调试工具 |

`demo` 和 `debug` 使用同一个应用 ID 与签名，可以互相覆盖安装。Compose 的基线配置由 `profileinstaller` 安装，量滑动性能时用 `demo`。

## 代码结构

源码按功能分包，每个包放什么、各部分如何配合、不能破坏的约束，见[架构文档](ARCHITECTURE.md)。

## 模拟数据与验证

- 首次打开显示首次使用卡片。设置 →「调试工具」可打开示例数据，覆盖各种状态：
  - 环境：Debian 13（运行中，2 个会话，其中一个在运行 htop）、Ubuntu 26.04（已停止，第一次启动会模拟失败，重试成功）、alpine-ci（启动失败、改过名、运行方式为 chroot-ng）、Termux 原生环境。
  - SSH 主机：NAS（SSH 密钥）、pi.local、build.example.com（安全密钥，需要 PIN）、从未连接过的 router。
  - SSH 密钥：普通密钥、有口令的 RSA 密钥、需要 PIN 的安全密钥。
  - 插件：已安装、可更新、已停用等状态。
  - 示例数据都以 `example-` 或固定 ID 区分，不写入保存的数据。
- 下载 Ubuntu 时第一次会在下载到 40% 时模拟网络中断，“继续下载”从中断处完成。
- 「打开终端」建立新会话，「继续」回到最近的会话。终端可以输入，回车后命令留在屏幕上但不执行；`clear`、Ctrl+L 和「重置终端」清屏。关闭仍在运行程序的会话前会确认。
- 连接 SSH 主机时，模拟按地址给出系统信息：含 `pi` 识别为 Raspberry Pi OS，含 `nas` 识别为 Debian，其余在 Ubuntu、Alpine、Fedora 中固定选一个。模拟会话没有网络连接。认证由 `ssh/data/MockSshAuthenticator` 模拟：口令和 PIN（至少 4 位）校验 0.6 秒后通过，等待插入和触碰安全密钥的步骤在 1.5 秒和 2 秒后自动通过，等待超过 30 秒判定超时。调试工具里「安全密钥无响应」让插入和触碰永不返回，「口令和 PIN 校验失败」让校验返回失败；两个开关只在进程内有效。
- chroot-ng 能否使用由 `environment/data/MockRuntimeProbe` 模拟，默认可用，创建与编辑发行版环境时可选运行方式。调试工具里「设备不支持 chroot-ng」「环境不支持 chroot-ng」让这一选项变为不可选并写明原因，同样只在进程内有效。
- SSH 密钥的公钥由随机字节按 OpenSSH 格式生成，指纹按公钥计算；导入只读取文件名。
- 同步设置只保存所选方式的连接参数，Workers 的 API 令牌只记录是否已填写。
- 导入导出使用 `.ztpreview` 清单，只包含名称和发行版类型，以 `application/octet-stream` 写出以保留扩展名。
- 环境记录用本地稳定 ID 区分；运行状态和终端会话在进程重开后重置。
- AI 助手不发出请求。`ai/data/MockAiAgent` 每一步被问一次“下一步做什么”，输入是迄今为止的每一步及其结果，按脚本完成几类任务：安装软件包（检查、刷新列表、安装、确认版本）、更新软件包、查看磁盘空间、查看内存，命令按环境的发行版使用 apt、apk 或 pkg（SSH 主机按 apt），输出是示例文本；必要的步骤被跳过时如实报告没有完成，认不出的任务直接报告无法完成。测试连接和模型列表由 `ai/data/MockAiAssistant` 模拟。
- 长按图标的入口可以用 adb 直接触发，例如 `adb shell am start -a io.zerotermux.next.action.REPAIR -n io.zerotermux.next/.MainActivity`，其余动作是 `CONTINUE`、`NEW_SESSION`、`SSH`、`PLUGINS`。

## 本地化

可翻译文案位于 `res/values/strings.xml` 和 `res/values-zh/strings.xml`。应用按 Android 系统语言解析简体中文和 English，其他语言回退到英语。品牌与发行版名称、通用元数据格式只在默认资源声明一次。新增文案需要更新两个语言版本并保持格式参数一致。中文的复数资源只写 `other`。

## 素材来源

Debian Open Use Logo © 1999 Software in the Public Interest, Inc.。项目使用 CC BY‑SA 3.0 授权，将 SVG 转成 Android VectorDrawable。Ubuntu Circle of Friends 来自 Canonical，用于辨认对应发行版。资源文件注明了官方素材地址。[Debian 素材与许可证](https://www.debian.org/logos/) · [CC BY‑SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) · [Canonical 的 Ubuntu 标志说明](https://canonical.com/blog/a-new-look-for-the-circle-of-friends)

界面图标中的扳手、钥匙、USB 与外部链接图标取自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。应用图标是本项目原创，源文件在 `doc/icon/zerotermux-next-icon.svg`。
