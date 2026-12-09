[English](development.en.md)

# ZeroTermux‑Next 开发文档

## 本地构建

- JDK 17，Android SDK Platform 37.1 和 Build Tools 36.0.0。
- Android 应用的最低版本是 API 26。UI 使用 Kotlin、Jetpack Compose 和 Material 3。
- Android Studio 可以直接打开项目根目录。命令行可设定 `JAVA_HOME` 与 `ANDROID_HOME`，或通过本机 `local.properties` 指定 SDK 路径。
- 运行核心用的原生库由 `tools/upstream.py prepare` 按 `upstream/` 里的登记文件生成：Termux 官方软件源的固定版本软件包下载校验后解包、改写依赖名，chroot-ng（只 arm64）与 ruri 两个 git-source 运行引擎从登记的固定提交源码交叉编译，产物写入 `app/src/main/jniLibs/`（生成物不入库）。需要 Python 3、网络和 Android NDK；NDK 版本由 `app/build.gradle.kts` 的 `ndkVersion` 统一固定，`prepare` 仅识别 `$ANDROID_HOME/ndk/` 下的该版本，缺了会报错写明安装方法；chroot-ng 走上游 Makefile，还需要本机有 make，ruri 用 NDK clang 直接编译。没有 NDK 时 prepare 生成其余产物后单独报错缺 NDK 的上游。下载的包缓存在 `build/upstream-cache/`，重复运行不再联网。上游的来源、版本、许可证和同步方法见 [doc/upstreams.md](upstreams.md)。
- 下载站地址与清单验签公钥不在仓库里。需要真实下载时，用 Gradle 属性 `downloadSitePrimary`、`downloadSiteMirror`、`catalogPublicKey`（例如写在用户目录的 `~/.gradle/gradle.properties`）或环境变量 `ZT_DOWNLOAD_SITE_PRIMARY`、`ZT_DOWNLOAD_SITE_MIRROR`、`ZT_CATALOG_PUBLIC_KEY` 提供；不提供地址时构建照常完成，只是没有下载站，配了地址没配公钥时构建失败并报出缺的属性。
- 应用自带的原生代码在 `app/src/main/cpp`（本地伪终端 `libztpty.so`），由 `externalNativeBuild` 用 CMake 编译，只生成 arm64-v8a 与 x86_64 两个 ABI；需要在 SDK 里安装 CMake 组件（`sdkmanager "cmake;3.22.1"`）。这里的 NDK 与 `prepare` 用同一个版本，都由 `app/build.gradle.kts` 的 `ndkVersion` 固定。

```bash
python3 tools/upstream.py prepare
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.zerotermux/.MainActivity
```

| 构建类型 | 用途 |
| --- | --- |
| `debug` | 日常开发，设置中有「调试工具」 |
| `demo` | 演示与性能测量：与 release 相同的 R8 优化、不可调试，保留调试工具，用调试密钥签名 |
| `release` | 正式发布：R8 压缩混淆并裁剪资源，不含调试工具；没有签名配置，`assembleRelease` 产出未签名包 |

`demo` 通过 `initWith(release)` 继承 R8 配置（`isMinifyEnabled`、`isShrinkResources` 与 `proguard-rules.pro`），与 release 的差别只有调试密钥签名和 `SAMPLE_TOOLS`。`demo` 和 `debug` 使用同一个应用 ID 与签名，可以互相覆盖安装。Compose 的基线配置由 `profileinstaller` 安装，测量滑动性能时使用 `demo`。

`checkMinifiedMapping` 在 release 与 demo 的 R8 mapping 上核对不能改名的条目：JNI 入口（`PtyProcess` 的 native 方法、termlib 的 `TerminalNative`）和 JCA 按名字实例化的 Ed25519 类，混淆后应用无法启动或验签失败，它随 `check` 一并运行，CI 也单独执行。CI（`.github/workflows/android.yml`）在上面的检查之外构建 `assembleRelease`（未签名）与 `assembleDemo` 做冒烟，产物不上传。

## 代码结构

源码按功能分包，每个包放什么、各部分如何配合、不能破坏的约束，见[架构文档](ARCHITECTURE.md)。

## 模拟数据与验证

- 首次打开显示首次使用卡片。环境、终端、SSH、插件、运行配置和 AI 助手默认全部使用真实数据：环境列表来自本机记录，「启动」驱动真实的会话进程，运行中状态、内存与 CPU 从 /proc 采样，存储空间是环境目录的实际大小，删除会移除其文件：chroot 环境先经 `ruri -U` 卸载，/proc/mounts 里还有挂载点就拒绝删除。
- 设置 →「调试工具」里的「模拟数据」是唯一的示例数据开关，默认关闭并跨启动记住；打开后才出现下面这些示例，覆盖各种状态：
  - 环境：Debian 13（运行中，2 个会话，其中一个在运行 htop）、Ubuntu 26.04（已停止，使用示例运行配置“dev”）、alpine-ci（启动失败、改过名、运行方式为 chroot-ng）、Termux 原生环境。
  - SSH 主机：NAS（SSH 密钥）、pi.local、build.example.com（安全密钥，需要 PIN）、从未连接过的 router。
  - SSH 密钥：普通密钥、有口令的 RSA 密钥、需要 PIN 的安全密钥。
  - 插件：已安装、可更新、已停用等状态。
  - 运行配置：PRoot 的“dev”与 chroot 的“server”两个示例方案。
  - 示例数据都以 `example-` 或固定 ID 区分，不写入保存的数据；用户自己创建的环境记录在两种模式间共用，不受开关影响。
- 「打开终端」建立新会话，「继续」回到最近的会话。终端可以输入，回车后命令留在屏幕上但不执行；`clear`、Ctrl+L 和「重置终端」清屏。关闭仍在运行程序的会话前会确认。
- 添加的 SSH 主机是真实连接：经 cbssh 完成握手与登录，先由人确认主机指纹（与已保存的比对，不一致要明示），再按所选方式登录：密码直接输入，密钥经 `SshKeyStore` 解锁后签名，连接成功后读一次 `/etc/os-release` 供主机图标识别发行版。认证对话框由 `ssh/data/SshConnectFlow` 的事件驱动：每一步（主机指纹、密码、口令、键盘交互问答、失败原因）由后端上报，界面只负责回答。会话由 `ssh/data/SshSessionHost` 托管，断线后按递增间隔自动重连（用上次登录的凭据静默完成），重连时 `SshSessionTransport` 换入新通道、屏幕保留；重试用完或手动停止后停在“已断开”，由人决定重连或关闭。示例主机（`example-` 前缀）仍走 `MockSshBackend` 与 `MockSshAuthenticator`：按地址给出系统信息（含 `pi` 识别为 Raspberry Pi OS，含 `nas` 识别为 Debian，其余在 Ubuntu、Alpine、Fedora 中固定选一个），模拟会话没有网络连接；口令和 PIN（至少 4 位）校验 0.6 秒后通过，等待插入和触碰安全密钥的步骤在 1.5 秒和 2 秒后自动通过，等待超过 30 秒判定超时，主机指纹按地址固定生成。
- 模拟的故障都由「调试工具」里「模拟数据」之下的开关触发，不硬编码在某个示例上；开关放在对应的模拟对象里，只在进程内有效，且只在模拟数据打开时显示：
  - SSH（`ssh/data/MockSshAuthenticator`、`MockSshBackend`）：安全密钥无响应、口令和 PIN 校验失败、主机指纹改变、主机要求验证码、网络断开。
  - 运行方式（`environment/data/MockRuntimeProbe`）：设备或环境不支持 chroot-ng、设备已 root（默认关闭，chroot 需要它）、设备或环境不支持 chroot、启动时运行核心无响应、下载中断。运行方式在创建、编辑和启动时都会检查，不通过时选项变灰或启动失败，原因的说法相同。
- 真实模式下运行方式的检查在 `environment/data/RuntimeProbe`：chroot 先执行 `su -c id` 确认获取 root 权限，chroot-ng 运行打包的 `libchrootng.so --probe`（要求内核、seccomp 过滤器可用且允许 execmem），结果在进程内缓存；rootfs 环境还会核对目标环境架构：chroot-ng 仅支持 AArch64，chroot 运行本机架构，不符时报“环境不支持”。
- 环境的后端由 `environment/data/SwitchingEnvironmentBackend` 统一转发：模拟数据开关决定调用 `MockEnvironmentBackend` 还是 `RealEnvironmentBackend`；两者共用同一份环境记录（`environment/data/EnvironmentRecords.kt`）和 Termux 开关，所以创建的环境跨模式保留。
- SSH 密钥的公钥来自真实的 ECDSA P-384、Ed25519 与 RSA-4096 密钥对，私钥经 Android Keystore 加密存储；生成默认 ECDSA P-384（secp384r1，SHA384withECDSA，签名转 SSH 的 mpint 格式），与 OpenSSH 新版 ssh-keygen 的默认一致，P-256、P-521 等其他曲线的 ECDSA 密钥导入时按不支持的曲线单独拒绝。「生成」与「导入」都产出真实密钥，导入解码 OpenSSH 或 PEM 私钥（PKCS#1、SEC1、PKCS#8，含加密文件，加密文件会重问口令），不支持的类型与无法读取的文件会说明原因。示例密钥的公钥仍是占位随机字节。指纹按公钥计算。「注册安全密钥」与安全密钥认证方式没有真实实现：注册入口只在「模拟数据」打开时出现，产出 `example-` 密钥；真实主机会话与 SFTP 同步的认证方式里不提供安全密钥。
- 同步已接入真实实现：`sync/data/SyncService` 驱动同步引擎，应用配置写 `config.json`，SSH 私钥加密写 `keys.ztenc`，WebDAV、Workers、SFTP 三种传输与冲突规则见 runtime.md「应用同步」。Workers 的 API 令牌与 WebDAV 密码经 Android Keystore 封存，界面只显示是否已设置。
- 环境的导入导出是真实实现，没有模拟版本：导出由 `environment/data/EnvironmentExporter` 在运行引擎里执行环境自带的 `tar` 完成，本地导入由 `environment/data/BackupProbe` 一遍扫描识别来源、`BackupImports` 与 `RootfsInstaller` 分别完成 Termux 备份与发行版包的导入；格式与取舍见 runtime.md「备份的导入与导出」。早期的 `.ztpreview` 模拟清单已随真实导入接入移除。
- 环境记录用本地稳定 ID 区分；运行状态和终端会话在进程重开后重置。
- AI 助手现在发出真实请求。`ai/data/RealAi` 是正式后端：`ai/data/AiHttp` 只负责 HTTP 传输（JDK HttpURLConnection，无第三方网络库），`ai/data/AiApi` 组装 OpenAI Chat Completions 与 Anthropic Messages 两种格式的请求并解析应答、把 HTTP 状态和服务商错误体映射为 `AiFailure` 种类，`RealAi` 组装系统提示词和用户消息（任务、可选的环境信息、每步命令与输出，含截断规则，见 design.md）。API 密钥由 `ai/data/AiKeyStore` 用 Android Keystore 封存。连接测试和模型列表走同一套请求。`ai/data/MockAiAgent` 与 `MockAiAssistant` 保留为模拟后端；`ai/data/AiBackends` 按「模拟数据」开关在两者间选择：关着走真实请求，打开时由模拟应答，接入点在 `ZeroTermuxApp` 的 `aiNext` 与 `SettingsRoute` 的 check/loadModels。单元测试在 `app/src/test/.../ai/data/`：`AiApiTest` 测请求组装与应答解析，`RealAiTest` 用本机 HttpServer 假服务端走 check/models/next 全流程，`AiKeyStoreTest` 用内存存储与伪封装器测密钥读写。
- 长按图标的入口可以用 adb 直接触发，例如 `adb shell am start -a dev.zerotermux.action.REPAIR -n dev.zerotermux/.MainActivity`，其余动作是 `CONTINUE`、`NEW_SESSION`、`SSH`、`PLUGINS`。

## 本地化

可翻译文案的英文源在 `res/values/strings.xml`，简体中文在 `res/values-zh/strings.xml`；法语、印尼语、日语、韩语由 `translations/<语言>.csv` 译表经 `python3 tools/i18n.py import` 生成到 `res/values-*`，生成文件不手改，`python3 tools/i18n.py check` 校验一致。应用内语言设置（`settings` 的 `AppLanguage`）可覆盖系统语言：跟随系统 / 简体中文 / English / Français / Bahasa Indonesia / 日本語 / 한국어；系统语言不在其中时回退到英语。品牌与发行版名称、通用元数据格式只在默认资源声明一次。新增英文文案要同时更新中文并保持格式参数一致，译表里对应行由 `export` 标为待复核。中文的复数资源只写 `other`。

## 素材来源

Debian Open Use Logo © 1999 Software in the Public Interest, Inc.。项目使用 CC BY‑SA 3.0 授权，将 SVG 转成 Android VectorDrawable。Ubuntu Circle of Friends 来自 Canonical，用于辨认对应发行版。资源文件注明了官方素材地址。[Debian 素材与许可证](https://www.debian.org/logos/) · [CC BY‑SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) · [Canonical 的 Ubuntu 标志说明](https://canonical.com/blog/a-new-look-for-the-circle-of-friends)

界面图标中的扳手、钥匙、USB 与外部链接图标取自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。应用图标是本项目原创，源文件在 `doc/icon/zerotermux-next-icon.svg`。
