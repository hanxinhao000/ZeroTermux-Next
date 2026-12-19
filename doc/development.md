[English](development.en.md)

# ZeroTermux‑Next 开发文档

## 本地构建

- JDK 17，Android SDK Platform 37.1 和 Build Tools 36.0.0。
- Android 应用的最低版本是 API 26。UI 使用 Kotlin、Jetpack Compose 和 Material 3。
- Android Studio 可以直接打开项目根目录。命令行可设定 `JAVA_HOME` 与 `ANDROID_HOME`，或通过本机 `local.properties` 指定 SDK 路径。
- 运行核心用的原生库由 `tools/upstream.py prepare` 按 `upstream/` 里的登记文件生成：Termux 官方软件源的固定版本软件包下载校验后解包、改写依赖名，chroot-ng（只 arm64）与 ruri 两个 git-source 运行引擎从登记的固定提交源码交叉编译，产物写入 `app/src/main/jniLibs/`（生成物不入库）。需要 Python 3、网络和 Android NDK；NDK 版本由 `app/build.gradle.kts` 的 `ndkVersion` 统一固定，`prepare` 仅识别 `$ANDROID_HOME/ndk/` 下的该版本，缺了会报错写明安装方法；chroot-ng 走上游 Makefile，还需要本机有 make，ruri 用 NDK clang 直接编译。没有 NDK 时 prepare 生成其余产物后单独报错缺 NDK 的上游。下载的包缓存在 `build/upstream-cache/`，重复运行不再联网。上游的来源、版本、许可证和同步方法见 [doc/upstreams.md](upstreams.md)。
- 下载站地址与清单验签公钥不在仓库里。需要真实下载时，用 Gradle 属性 `downloadSitePrimary`、`downloadSiteMirror`、`catalogPublicKey`（例如写在用户目录的 `~/.gradle/gradle.properties`）或环境变量 `ZT_DOWNLOAD_SITE_PRIMARY`、`ZT_DOWNLOAD_SITE_MIRROR`、`ZT_CATALOG_PUBLIC_KEY` 提供；不提供地址时构建照常完成，只是没有下载站，配了地址没配公钥时构建失败并报出缺的属性。
- 应用自带的原生代码在 `app/src/main/cpp`（本地伪终端 `libztpty.so`），由 `externalNativeBuild` 用 CMake 编译，只生成 arm64-v8a 一个 ABI；需要在 SDK 里安装 CMake 组件（`sdkmanager "cmake;3.22.1"`）。这里的 NDK 与 `prepare` 用同一个版本，都由 `app/build.gradle.kts` 的 `ndkVersion` 固定。
- 远程访问网页的源码在 `tools/remote-web/`，打包后的静态产物已提交在 `app/src/main/assets/remote/`，Gradle 构建不调用 Node。修改网页源码后，在 `tools/remote-web/` 目录运行 `npm install && npm run build`（esbuild）重新生成产物；本地无手机服务端时用 `npm run dev` 生成带模拟数据的预览版并在本机打开。

```bash
python3 tools/upstream.py prepare
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.zerotermux/.MainActivity
```

| 构建类型 | 用途 |
| --- | --- |
| `debug` | 日常开发与界面验证，设置中有「调试工具」 |
| `release` | 正式发布：R8 压缩混淆并裁剪资源，不含调试工具；没有签名配置，`assembleRelease` 产出未签名包 |

`checkMinifiedMapping` 在 release 的 R8 mapping 上核对不能改名的条目：JNI 入口（`PtyProcess` 的 native 方法、termlib 的 `TerminalNative`）和 JCA 按名字实例化的 Ed25519 类，混淆后应用无法启动或验签失败，它随 `check` 一并运行，CI 也单独执行。CI（`.github/workflows/android.yml`）在上面的检查之外构建 `assembleRelease`（未签名）做冒烟，产物不上传。

## 代码结构

源码按功能分包，每个包放什么、各部分如何配合、不能破坏的约束，见[架构文档](ARCHITECTURE.md)。

## 验证方法

- 首次打开显示首次使用卡片。环境、终端、SSH、插件、配置方案和 AI 助手全部使用真实数据：环境列表来自本机记录，「启动」驱动真实的会话进程，运行中状态、内存与 CPU 从 /proc 采样，存储空间是环境目录的实际大小，删除会移除其文件：chroot 环境先经 `ruri -U` 卸载，/proc/mounts 里还有挂载点就拒绝删除。
- 「打开终端」建立新会话，「继续」回到最近的会话。终端是真实的 pty：命令真实执行，`clear`、Ctrl+L 和「重置终端」清屏。关闭仍在运行程序的会话前会确认。
- 添加的 SSH 主机是真实连接：经 cbssh 完成握手与登录，先由人核对主机密钥的指纹（与已保存的指纹不一致时会明确提示），再按所选方式登录：密码直接输入，密钥经 `SshKeyStore` 解锁后签名，连接成功后读一次 `/etc/os-release` 供主机图标识别发行版。认证对话框由 `ssh/data/SshConnectFlow` 的事件驱动：每一步（主机密钥确认、密码、口令、键盘交互问答、失败原因）由后端上报，界面只负责回答。会话由 `ssh/data/SshSessionHost` 托管，断线后按递增间隔自动重连（用上次登录的凭据静默完成），重连时 `SshSessionTransport` 换入新通道、屏幕保留；重试用完或手动停止后停在“已断开”，由人决定重连或关闭。
- 运行方式的检查在 `environment/data/RuntimeProbe`：chroot 先执行 `su -c id` 确认获取 root 权限，chroot-ng 运行打包的 `libchrootng.so --probe`（要求内核、seccomp 过滤器可用且允许 execmem），结果在进程内缓存；rootfs 环境还会核对目标环境架构：chroot-ng 仅支持 AArch64，chroot 运行本机架构，不符时报“环境不支持”。
- 环境的后端只有真实实现 `environment/data/RealEnvironmentBackend`（进程级单例 `EnvironmentListing`）。
- SSH 密钥的公钥来自真实的 ECDSA P-384、Ed25519 与 RSA-4096 密钥对，私钥经 Android Keystore 加密存储；生成默认 ECDSA P-384（secp384r1，SHA384withECDSA，签名转 SSH 的 mpint 格式），与 OpenSSH 新版 ssh-keygen 的默认一致，P-256、P-521 等其他曲线的 ECDSA 密钥导入时按不支持的曲线单独拒绝。「生成」与「导入」都产出真实密钥，导入解码 OpenSSH 或 PEM 私钥（PKCS#1、SEC1、PKCS#8，含加密文件，加密文件会重问口令），不支持的类型与无法读取的文件会说明原因。指纹按公钥计算。
- 同步已接入真实实现：`sync/data/SyncService` 驱动同步引擎，应用配置写 `config.json`，SSH 私钥加密写 `keys.ztenc`，WebDAV、Workers、SFTP 三种传输与冲突规则见 runtime.md「应用同步」。Workers 的 API 令牌与 WebDAV 密码经 Android Keystore 封存，界面只显示是否已设置。
- 环境的导入导出是真实实现：导出由 `environment/data/EnvironmentExporter` 在运行引擎里执行环境自带的 `tar` 完成，本地导入由 `environment/data/BackupProbe` 一遍扫描识别来源、`BackupImports` 与 `RootfsInstaller` 分别完成 Termux 备份与发行版包的导入；格式与取舍见 runtime.md「备份的导入与导出」。
- 环境记录用本地稳定 ID 区分；运行状态和终端会话在进程重开后重置。
- AI 助手发出真实请求。`ai/data/RealAi` 是正式后端：`ai/data/AiHttp` 只负责 HTTP 传输（JDK HttpURLConnection，无第三方网络库），`ai/data/AiApi` 组装 OpenAI Chat Completions 与 Anthropic Messages 两种格式的请求并解析应答、把 HTTP 状态和服务商错误体映射为 `AiFailure` 种类，`RealAi` 组装系统提示词和用户消息（任务、可选的环境信息、每步命令与输出，含截断规则，见 design.md）。API 密钥由 `ai/data/AiKeyStore` 用 Android Keystore 封存。连接测试和模型列表走同一套请求。单元测试在 `app/src/test/.../ai/data/`：`AiApiTest` 测请求组装与应答解析，`RealAiTest` 用本机 HttpServer 假服务端走 check/models/next 全流程，`AiKeyStoreTest` 用内存存储与伪封装器测密钥读写。
- 长按图标的入口指向未导出的 `.app.ShortcutActivity`，需要 root 后用 adb 触发（先 `adb root`，或通过 `su 0`），例如 `adb shell su 0 am start -a dev.zerotermux.action.REPAIR -n dev.zerotermux/.app.ShortcutActivity`，其余动作是 `CONTINUE`、`NEW_SESSION`、`SSH`、`PLUGINS`。
- 测试与 CI 都有超时兜底：`Test` 任务设整体超时，测试里启动子进程的辅助函数统一带超时（等待有上限，超时销毁进程并让测试失败），CI job 也设 `timeout-minutes`。挂住的检查按超时失败，不会无限等待：2026-12-14 一个单元测试等子进程结束等了 3 个多小时，期间所有排队的 CI 都被堵住。

界面上每种状态都能在模拟器或真机上真实复现，不依赖任何模拟数据。下表按状态列出复现方法；标“需要特定设备”的状态在不满足条件的机器上天然出现，无法在一台满足全部条件的设备上人为触发。

| 状态 | 复现方法 |
| --- | --- |
| 创建/编辑环境时 chroot-ng 置灰“设备不支持”，启动时报同一原因 | 需要不满足条件的设备：应用只给 arm64 打包 `libchrootng.so`，32 位设备没有它；arm64 设备上 `libchrootng.so --probe` 因内核、seccomp 或 execmem 不满足而失败时同样出现。在满足条件的设备上无法人为触发。 |
| chroot-ng 置灰“环境不支持” | 让环境 rootfs 的架构读不出或不是 AArch64：装好 PRoot/chroot-ng 环境后删掉 `environments/<id>/rootfs` 下全部候选二进制（`bin/sh`、`usr/bin/env` 等），或换入一个 32 位发行版的文件。 |
| chroot 各 root 状态（需要 root、在管理器中授权、被拒绝、请求失败） | 由设备真实状态决定：无 root 设备显示需要 root；装了 Magisk/KernelSU 但没授权显示“在 XX 中授权”；授权后在弹窗里拒绝显示被拒绝。在有 Magisk 的模拟器上撤销或授予本应用授权即可逐个看到。 |
| chroot 置灰“设备不支持” | 需要不满足条件的设备：应用只给 arm64 打包 `libruri.so`。 |
| chroot 置灰“环境不支持” | 同 chroot-ng 的环境不支持：rootfs 架构不是 AArch64 或读不出。 |
| 环境启动失败（含“运行核心未响应”） | 破坏环境文件后启动：删掉 rootfs 的 `bin/sh`，或 Termux 环境在基础包装完前启动。失败原因按实际失败分类显示；没有分类信息时显示“运行核心未响应”。 |
| 下载中断 | 下载进行中断网：`adb shell svc wifi disable` 加 `svc data disable`（或开飞行模式），下载失败并可重试；恢复网络后重新下载。 |
| 同步页显示上次运行失败并给出报告入口 | 把同步目标指向不可达地址或错误凭据（如 SFTP 指向 `10.255.255.1` 或故意写错口令）跑一次同步。 |
| 环境列表显示“记录无法读取” | debug 包可用 `run-as dev.zerotermux` 把 `shared_prefs/environments.xml` 写坏（截断或非法 XML）后重启应用。 |
| 保存默认 shell 失败 | chroot 环境属主还原后 rootfs 归 root：在访客里经 `su` 给 `etc/passwd` 加不可变位（`chattr +i`）或改只读，再在设置里保存默认 shell。 |
| AI 回答无法读取、AI 不报告上下文上限 | 用本地假服务端（参考 `tools/` 下 AI 联调用的假 OpenAI 服务端写法）返回畸形应答或缺少 usage/context 字段的应答，把 AI 连接地址指向它。 |
| SSH 主机密钥改变警告 | 连过一次后让 sshd 换主机密钥：删掉 sshd 的 `ssh_host_*` 密钥并重启 sshd，再连接同一主机。 |
| SSH 键盘交互问答 | sshd 配置开 `KbdInteractiveAuthentication yes` 后连接，认证走问答步骤。 |
| SSH 连接断开与自动重连 | 建立连接后 `svc wifi disable` 断网：终端显示断开并按递增间隔重连；恢复网络后自动回来，也可手动重连或关闭。 |
| 密码或密钥口令错误 | 连接时故意输错密码，或用带口令密钥时输错口令：输入框下说明原因并清空，可重输；不给出口令则跳过这把密钥试下一把。 |
| 插件已安装、已停用 | 从市场安装插件或导入 `.ztplugin`；在插件详情里停用。 |
| 插件“有更新” | 需要清单里某插件的版本高于本机已装版本：装旧版 `.ztplugin` 后等市场上架新版，或手里有旧版安装包先装。单机无法稳定复现。 |
| 环境运行中、多个会话、已停止、改过名 | 创建环境并启动，开多个终端会话；停止环境、重命名都是普通操作。 |
| SSH 主机从未连接、已断开 | 新建主机不连接即是“从未连接”；连接后停掉 sshd 或断网即是“已断开”。 |
| SSH 密钥带口令 | 生成或导入密钥时设置口令。 |
| 配置方案 | 创建环境页真实创建并在编辑里保存。 |
| MCP 或远程访问“没有可用的网络” | 打开开关后关掉 Wi-Fi 与热点（`adb shell svc wifi disable`）；连回 Wi-Fi 后自动启动、地址出现。 |
| MCP 或远程访问“端口被占用” | 先让别的进程占住端口再打开开关，例如在 Termux 环境里运行 `nc -l -p 8443`（远程访问）或 `nc -l -p 8080`（MCP）。 |
| 远程访问“证书无法使用” | 删掉 Keystore 里的证书密钥后重开：debug 包里清除应用数据中的 `remote_access` 偏好的证书项，或换一台没有该密钥的设备恢复同一份配置。 |
| 配对码过期、重新生成 | 打开“配对新设备”后等 5 分钟；或点“重新生成”，旧码在浏览器里会显示不可用。 |
| 在线客户端数 | 用 `curl -H "Authorization: Bearer <令牌>" http://<地址>:8080/mcp/<服务>` 发一个 keep-alive 请求，设置首页 MCP 行显示“1 个客户端在线”。 |
| 终端装饰（链接、高亮、提示符标记）、固定光标形状、内边距、滚动位置条 | 区域开放前只有调试版的内部测试入口：把 JSON 写到应用私有目录的 `files/terminal-rendering.json`（`adb shell run-as dev.zerotermux sh -c 'cat > files/terminal-rendering.json' < 文件`），停止并重开应用后对全部会话生效，格式见 `terminal/data/TerminalRenderingFile.kt`；文件不合格时不生效，原因写在 logcat 的 `AppAiHost`。提示符标记需要 shell 发出 OSC 133，例如 bash 里 `PS1='\[\e]133;A\a\]\u@\h:\w\$ \[\e]133;B\a\]'`。删掉文件再重开即恢复默认。 |
| 空状态（无环境、无主机、无插件、无密钥） | 全新安装或清空数据后各列表天然为空。 |

以下状态随模拟数据整体删除，不再有对应界面：示例环境与会话、示例 SSH 主机与示例密钥、示例插件安装状态、示例配置方案、示例权限模板与 MCP 服务、示例 AI 应答，以及安全密钥的全部界面（注册、PIN、触碰等待）。

## 插件兼容回归

本节是设备上的回归清单，覆盖兼容语料中的每个插件。改动插件运行核心、插件扩展点或插件相关界面，以及每个开发阶段结束后，都要按这里逐项执行。解析结果、金标准与校验结论的一致性由 CI 中的单元测试负责，这里只记录在设备上才能看到的结果。

语料位于 `app/src/test/resources/plugin-compat/`：`official/` 是四个官方插件已发布版本的原包，`regression/` 是两个只用于测试的回归插件，说明见该目录的 README.md。

### 适用范围

| 插件 | 版本 | 适用的环境（清单的 `environments`） | 运行方式 |
| --- | --- | --- | --- |
| `dev.zerotermux.locale` | 1.0.3 | debian、alpine、arch、fedora、rocky、openeuler、opensuse、void；ubuntu 与 kali 经 `ID_LIKE` 匹配 debian | PRoot、ruri chroot；清单说明它不在 Termux 与 chroot-ng 中显示 |
| `dev.zerotermux.mirrors` | 1.2.1 | termux、debian、ubuntu、kali、alpine、arch、fedora、rocky、openeuler、opensuse、void | 四种 |
| `dev.zerotermux.shell` | 1.0.1 | 清单省略 `environments`，即全部环境 | 四种 |
| `dev.zerotermux.termux-config` | 1.0.1 | 清单省略 `environments`，即全部环境 | 四种 |
| `dev.zerotermux.test.everything` 与 `dev.zerotermux.test.dependency` | 1.0.0 | 清单省略 `environments`，即全部环境；两者成对安装 | 四种 |

运行方式的列按下列规则确定：PRoot、chroot-ng、ruri chroot 的环境按其 `/etc/os-release` 的 `ID` 与 `ID_LIKE` 匹配清单；Termux 环境只对应 `termux` 一行。chroot-ng 只支持 AArch64，所以它那一列需要 arm64 设备。表中的“不适用”由清单决定，不算跳过；做不出的格子（例如某发行版在该运行方式下无法创建环境）要在记录中写明原因。

### 组合

每个格子打勾，表示该插件在该环境与运行方式下，通用步骤与专项步骤都已走完并符合通过标准。

#### dev.zerotermux.locale

| 环境 | PRoot | chroot-ng | ruri chroot | Termux |
| --- | --- | --- | --- | --- |
| debian | ☐ | 不适用 | ☐ | 不适用 |
| alpine | ☐ | 不适用 | ☐ | 不适用 |
| arch | ☐ | 不适用 | ☐ | 不适用 |
| fedora | ☐ | 不适用 | ☐ | 不适用 |
| rocky | ☐ | 不适用 | ☐ | 不适用 |
| openeuler | ☐ | 不适用 | ☐ | 不适用 |
| opensuse | ☐ | 不适用 | ☐ | 不适用 |
| void | ☐ | 不适用 | ☐ | 不适用 |

#### dev.zerotermux.mirrors

| 环境 | PRoot | chroot-ng | ruri chroot | Termux |
| --- | --- | --- | --- | --- |
| termux | 不适用 | 不适用 | 不适用 | ☐ |
| debian | ☐ | ☐ | ☐ | 不适用 |
| ubuntu | ☐ | ☐ | ☐ | 不适用 |
| kali | ☐ | ☐ | ☐ | 不适用 |
| alpine | ☐ | ☐ | ☐ | 不适用 |
| arch | ☐ | ☐ | ☐ | 不适用 |
| fedora | ☐ | ☐ | ☐ | 不适用 |
| rocky | ☐ | ☐ | ☐ | 不适用 |
| openeuler | ☐ | ☐ | ☐ | 不适用 |
| opensuse | ☐ | ☐ | ☐ | 不适用 |
| void | ☐ | ☐ | ☐ | 不适用 |

#### dev.zerotermux.shell

| 环境 | PRoot | chroot-ng | ruri chroot | Termux |
| --- | --- | --- | --- | --- |
| termux | 不适用 | 不适用 | 不适用 | ☐ |
| debian | ☐ | ☐ | ☐ | 不适用 |
| ubuntu | ☐ | ☐ | ☐ | 不适用 |
| kali | ☐ | ☐ | ☐ | 不适用 |
| alpine | ☐ | ☐ | ☐ | 不适用 |
| arch | ☐ | ☐ | ☐ | 不适用 |
| fedora | ☐ | ☐ | ☐ | 不适用 |
| rocky | ☐ | ☐ | ☐ | 不适用 |
| openeuler | ☐ | ☐ | ☐ | 不适用 |
| opensuse | ☐ | ☐ | ☐ | 不适用 |
| void | ☐ | ☐ | ☐ | 不适用 |

#### dev.zerotermux.termux-config

| 环境 | PRoot | chroot-ng | ruri chroot | Termux |
| --- | --- | --- | --- | --- |
| termux | 不适用 | 不适用 | 不适用 | ☐ |
| debian | ☐ | ☐ | ☐ | 不适用 |
| ubuntu | ☐ | ☐ | ☐ | 不适用 |
| kali | ☐ | ☐ | ☐ | 不适用 |
| alpine | ☐ | ☐ | ☐ | 不适用 |
| arch | ☐ | ☐ | ☐ | 不适用 |
| fedora | ☐ | ☐ | ☐ | 不适用 |
| rocky | ☐ | ☐ | ☐ | 不适用 |
| openeuler | ☐ | ☐ | ☐ | 不适用 |
| opensuse | ☐ | ☐ | ☐ | 不适用 |
| void | ☐ | ☐ | ☐ | 不适用 |

#### dev.zerotermux.test.everything 与 dev.zerotermux.test.dependency

两个回归插件的组合与 `dev.zerotermux.termux-config` 相同，共用同一张表：先装 dependency，再装 everything，并在插件详情里把密钥 `test-token` 设为任意值。专项步骤见下表。

| 环境 | PRoot | chroot-ng | ruri chroot | Termux |
| --- | --- | --- | --- | --- |
| termux | 不适用 | 不适用 | 不适用 | ☐ |
| debian | ☐ | ☐ | ☐ | 不适用 |
| ubuntu | ☐ | ☐ | ☐ | 不适用 |
| kali | ☐ | ☐ | ☐ | 不适用 |
| alpine | ☐ | ☐ | ☐ | 不适用 |
| arch | ☐ | ☐ | ☐ | 不适用 |
| fedora | ☐ | ☐ | ☐ | 不适用 |
| rocky | ☐ | ☐ | ☐ | 不适用 |
| openeuler | ☐ | ☐ | ☐ | 不适用 |
| opensuse | ☐ | ☐ | ☐ | 不适用 |
| void | ☐ | ☐ | ☐ | 不适用 |

### 通用步骤

每个打勾的格子都要走完下面十项。

| 编号 | 步骤 | 做法 | 通过标准 |
| --- | --- | --- | --- |
| G1 | 安装 | 在插件页用“从文件安装”选择对应版本的 `.ztplugin`，再从市场安装同一版本。 | 列表中的名称与版本和清单一致。影响范围（能力、适用环境、依赖）与清单字段逐项一致。有旧版本可以对照时，与旧版应用显示的影响范围相同。 |
| G2 | 选择作用环境 | 在打勾的环境中打开插件入口，在不适用的环境中查看列表。 | 适用的环境出现入口，不适用的环境不出现。清单声明的 `requires.commands` 缺失时，运行前先安装对应的包，安装失败时显示原因。`requires.root` 为真时，没有 root 的环境显示需要 root 且不运行。 |
| G3 | 主要操作的三种结果 | 按专项步骤表分别走成功、出错、取消。 | 成功后环境内的结果与界面一致。出错时显示原因，环境内的文件不被写入一半。取消后不产生任何改动。 |
| G4 | 停用与启用 | 停用插件，等待后再启用。 | 停用后入口、信息行、钩子与后台任务都不再出现或运行。启用后恢复，数据目录内容不变。 |
| G5 | 更新 | 从上一版本更新到本版本。 | 数据目录、密钥、首页入口、桌面快捷方式和开机开关保持不变，插件按新版本运行。 |
| G6 | 回退 | 从本版本装回上一版本。 | 上一版本能按原样运行，已有的数据可读，回退不删除数据目录。 |
| G7 | 卸载 | 卸载插件，先在确认框中选择取消，再选择确认。 | 取消时插件与数据保留。确认后插件、数据目录、密钥、快捷方式和开机项全部删除，环境内没有残留入口。 |
| G8 | 修复模式 | 进入修复模式，检查插件的各个入口，再退出。 | 修复模式下插件的入口、钩子与后台任务都不运行。退出后，启用的仍启用，停用的仍停用。 |
| G9 | 应用升级 | 在升级前的应用中装好并各运行一次语料插件，再覆盖安装本版应用。 | 插件仍为启用，影响范围不变，运行记录保留，快捷方式可用。 |
| G10 | 新旧同装 | 装一个 schema 3 测试包，与同一区域上的 schema 2 插件同装，在该区域注册拦截。 | schema 2 插件的钩子次数与时机和单独安装时相同。语料中还没有 schema 3 测试包时，本项不适用。 |

### 专项步骤

每个插件在通用步骤之外，还要走下面的操作。

| 插件 | 操作 | 成功 | 出错 | 取消 |
| --- | --- | --- | --- | --- |
| `dev.zerotermux.locale` | 在“系统语言”面板选择语言并保存 | 新打开的终端输出所选语言，已打开的终端不变，信息行显示新语言。 | 语言数据安装失败（例如断网）时显示原因，系统语言保持原值。 | 面板关闭，语言不变。 |
| `dev.zerotermux.mirrors` | 在“换源助手”页面列出镜像、测速并切换 | 包管理器的源配置指向所选镜像，索引更新成功。 | 切换失败（例如所选镜像不可达）时显示原因，源配置与切换前逐字节相同。 | 不写入源配置。 |
| `dev.zerotermux.mirrors` | 撤销上一次切换 | 源配置回到切换前的内容。 | 撤销失败时显示原因，源配置保持当前值。 | 不写入源配置。 |
| `dev.zerotermux.shell` | 在“默认 shell”面板选择 shell 并保存 | 新打开的会话使用所选 shell。rootfs 环境写入会话用户在 `/etc/passwd` 中的登录 shell，Termux 环境写入 `~/.termux/shell`。已打开的会话不变。 | 写入失败（例如 `/etc/passwd` 不可写）时显示原因，原值不变。 | 不写入。 |
| `dev.zerotermux.termux-config` | 从终端菜单选择“加载终端配置文件” | 读取 `~/.termux` 后，确认框列出将应用的按键与配色项，确认后终端按键行与配色更新。显示的来源文件与跳过项正确。 | 格式错误时显示文件名与起始行号，只拒绝出错的文件，另一个文件中的有效项仍可应用。 | 确认框取消后终端设置不变。 |
| `dev.zerotermux.test.everything` | 依次运行终端操作“Host tour”、环境操作“Host file tour”，打开 dashboard 页面、form 与 list 面板 | 各项返回 `regression/README.md` 中列出的结果，依赖的 `echo` 调用结果正确。 | 未授予通知权限时，Host tour 在 `notify` 处停止并显示权限提示。 | 面板与文件选择器取消后没有任何改动。 |

### 记录

每个打勾的格子记录应用版本、设备、环境、运行方式、通过或失败的步骤编号。失败的格子不打勾，修复后重测该格子的全部步骤。改动语料包或插件兼容相关规则时，在同一提交中更新本节。

## 本地化

可翻译文案的英文源在 `res/values/strings.xml`，简体中文在 `res/values-zh/strings.xml`；法语、印尼语、日语、韩语由 `translations/<语言>.csv` 译表经 `python3 tools/i18n.py import` 生成到 `res/values-*`，生成文件不手改，`python3 tools/i18n.py check` 校验一致。应用内语言设置（`settings` 的 `AppLanguage`）可覆盖系统语言：跟随系统 / 简体中文 / English / Français / Bahasa Indonesia / 日本語 / 한국어；系统语言不在其中时回退到英语。品牌与发行版名称、通用元数据格式只在默认资源声明一次。新增英文文案要同时更新中文并保持格式参数一致，译表里对应行由 `export` 标为待复核。中文的复数资源只写 `other`。

## 素材来源

Debian Open Use Logo © 1999 Software in the Public Interest, Inc.。项目使用 CC BY‑SA 3.0 授权，将 SVG 转成 Android VectorDrawable。Ubuntu Circle of Friends 来自 Canonical，用于辨认对应发行版。资源文件注明了官方素材地址。[Debian 素材与许可证](https://www.debian.org/logos/) · [CC BY‑SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) · [Canonical 的 Ubuntu 标志说明](https://canonical.com/blog/a-new-look-for-the-circle-of-friends)

界面图标中的扳手、钥匙、USB 与外部链接图标取自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。应用图标是本项目原创，源文件在 `doc/icon/zerotermux-next-icon.svg`。
