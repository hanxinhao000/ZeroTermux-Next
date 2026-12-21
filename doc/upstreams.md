[English](upstreams.en.md)

# 上游登记与同步

项目依赖的每个上游都在 `upstream/` 里登记一个 JSON 文件，同步只走 `tools/upstream.py` 一个入口。任何人（包括 AI 工具）按本文档的步骤做一次同步，不需要事先了解项目。规则与理由见 [runtime.md](runtime.md) 的“上游同步”。

## 上游一览

下表由 `python3 tools/upstream.py list --markdown --lang zh` 生成；登记文件有改动后重新生成并替换本节。英文版见 [upstreams.en.md](upstreams.en.md)。

| 上游 | 类型 | 版本 | 用途 |
| --- | --- | --- | --- |
| chroot-ng | git-source | 1.6.0 | 发行版环境可选的 chroot-ng 运行引擎，打包为 arm64 原生库 |
| libandroid-shmem | termux-package | 0.7 | PRoot 的依赖库：Android 共享内存 |
| libtalloc | termux-package | 2.5.0 | PRoot 的依赖库：talloc 内存管理 |
| proot | git-source | 5.1.107.104 | PRoot 运行引擎：libproot.so 与加载器 libproot_loader.so |
| quickjs-ng | git-source | v0.18.0 | 插件对终端输入输出做拦截所用的 JavaScript 引擎，在隔离进程中运行，打包为 arm64 原生库 |
| ruri | git-source | v3.9.5 | 已 root 设备上发行版环境可选的 ruri chroot 运行引擎，打包为 arm64 原生库 |
| termlib | git-source | 0.4.0 | 终端模拟库（libvterm 加 Compose 界面），由源码编译进应用 |
| termux-am-library | git-source | v2.0.0 | termux-shared 依赖的 Activity Manager 客户端库；由源码编进 Termux 插件应用，不走 JitPack |
| termux-api | git-source | v0.54.1 | Termux:API 以应用 ID dev.zerotermux.api 另行构建为独立 APK，与官方版共存；让环境里的命令（termux-battery-status、termux-clipboard-get、termux-camera-photo 等）使用手机功能的 Termux 插件 |
| termux-app | git-source | master e61a5bec9c (0.119 line) | 官方 Termux 终端模拟器在固定 master 提交的源码，只作为 JVM 单元测试的对照基准（逐字节比较应答、逐码位比较宽度），不打包进 APK |
| termux-boot | git-source | v0.8.1 | Termux:Boot 以应用 ID dev.zerotermux.boot 另行构建为独立 APK，与官方版共存；在设备启动时运行脚本的 Termux 插件 |
| termux-bootstrap | release-asset | bootstrap-2026.12.06-r1+apt.android-7 | Termux 官方初始文件包：应用经下载站下载或作为文件导入，并在解压前按锁定的校验值核对 |
| termux-float | git-source | v0.17.0 | Termux:Float 以应用 ID dev.zerotermux.window 另行构建为独立 APK，与官方版共存；在悬浮窗里显示终端的 Termux 插件 |
| termux-shared | git-source | v0.118.3+8aca6dbb | Termux 应用与其插件共用的库（termux-shared 以及 terminal-view、terminal-emulator），由源码编进 Termux 插件应用，不走 JitPack |
| termux-tasker | git-source | v0.9.0 | Termux:Tasker 以应用 ID dev.zerotermux.tasker 另行构建为独立 APK，与官方版共存；从 Tasker 及兼容的自动化应用运行脚本的 Termux 插件 |
| termux-widget | git-source | v0.15.0 | Termux:Widget 以应用 ID dev.zerotermux.widget 另行构建为独立 APK，与官方版共存；从桌面小组件与快捷方式启动脚本的 Termux 插件 |

## 登记格式

`upstream/<名称>.json`，一个上游一个文件，文件名与 `name` 字段一致。字段：

- `name`、`purpose`（在本项目中的用途，一句说明）、`license`、`source`（上游源码地址）、`homepage`。`purpose` 与 `notes` 是同时含 `en` 与 `zh` 的对象，`list --lang` 按语言取用。
- `kind`：`termux-package`（Termux 官方源的 .deb）、`release-asset`（GitHub release 附件）、`git-source`（按提交编译）。
- `version`：锁定的版本。
- 锁定信息按 kind：
  - `termux-package`、`release-asset` 用 `files`：每个 abi 一个条目，含 `url` 与 `sha256`。abi 用 termux-packages 的架构名；本项目只登记 `aarch64`。
  - `git-source` 用 `commit`（完整 40 位提交哈希）与 `tarball_sha256`（该提交源码包的 sha256）。
- `archive`（可选）：本项目发布页上的存档地址，每个 abi 一个。填写后生成产物只用存档地址，sha256 校验不变。见「存档到发行页」。
- `source_archive`：对应源码包用的上游源码归档，含 `url` 与 `sha256`；`termux-package` 与 `release-asset` 必填，`source` 子命令据此打包。`git-source` 不需要，直接用 `commit` 对应的 codeload 源码包。
- `shipped_in_app`（可选，默认真）：为假表示该上游不进本应用的安装包（Termux 插件应用与它们的库，以及只作单元测试对照的 termux-app 源码），许可证页与 `licenses.json` 不登记它，许可清单的覆盖检查跳过它；Termux 插件应用另行构建，普通 prepare 不做，要加 `--plugins` 或指定名称，对照用的源码照常准备。
- `outputs`：生成到仓库相对路径的产物路径。产物可以不入库：`app/src/main/assets/upstream/` 在 `.gitignore` 中排除，`prepare` 每次重新生成。当前没有上游把文件打进 APK assets——Termux 初始文件包不再随包分发，`termux-bootstrap` 的登记不声明 `outputs`，`prepare` 只把锁定版本下载到缓存并校验 sha256。
- `verify`：验证条目，写法见下。
- `notes`：特殊情况，同样是 `en`/`zh` 对象。

`git-source` 上游的本地补丁放在 `upstream/patches/<名称>/*.patch`，`prepare` 在解包源码后、编译前按文件名顺序用 `git apply` 打上；补丁打不上时 prepare 直接失败，更新上游提交后要把补丁重新对到新代码。补丁也随 `source` 生成的对应源码包一起分发。改动上游行为的补丁按上游自己的 tests/ 方式补自测（chroot-ng 的里程碑脚本，如 m29 覆盖同一棵树的别名拼写下 `.l2s` 的识别），prepare 不运行它们，更新上游提交时随补丁一起重放并在上游自测环境里验证。

`verify` 条目三种写法：`unittest:<测试类全名>` 在本机运行对应单元测试；`run:<命令>` 在本机执行该命令（按空白分词、不经 shell，所以登记文件里的条目仍是可执行内容，评审时按脚本审查）；其他文字原样打印为待办，设备实测清单的条目编号写在这里。

## 同步步骤

```bash
python3 tools/upstream.py check              # 列出各上游的可更新项；单个上游用 check <名称>
python3 tools/upstream.py update <名称>      # 锁定新版本、校验 sha256、重新生成产物
python3 tools/upstream.py prepare            # 按登记文件生成全部构建产物
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
python3 tools/upstream.py verify <名称>      # 运行登记的验证，设备项打印为待办
```

`prepare` 生成全部产物；`git-source` 类上游（chroot-ng、ruri、proot、termlib、quickjs-ng）从固定提交源码用 Android NDK 交叉编译，需要本机安装指定版本的 NDK（版本见 `app/build.gradle.kts` 的 `ndkVersion`，装在 `$ANDROID_HOME/ndk/` 下，缺了报错写明安装方法）。chroot-ng 与 proot 走上游 Makefile（需要本机有 make），ruri 用 NDK clang 直接编译源码，termlib 用 NDK clang 编译 libvterm 的 C 源码、用 clang++ 编译 JNI 封装 Terminal.cpp，链接成 arm64-v8a 与 x86_64 的共享库 `libjni_cb_term.so`，并把打过补丁的 Kotlin 源码与资源复制到 `app/build/upstream-src/termlib/`（不入库）由应用模块编译（配方里 `sources_out` 声明）；quickjs-ng 用 NDK clang 把引擎的 C 源码与本项目的 JNI 封装 `app/src/main/cpp/js/ztjs.c`（配方里 `project_sources` 声明）编成 arm64-v8a 的共享库 `libztjs.so`，不编译 quickjs-libc；git-source 上游编译前都打上各自 `upstream/patches/<名称>/` 的补丁，proot 的头文件与库取自 `libtalloc`、`libandroid-shmem` 两个 termux-package 锁定的 deb（配方里 `deps` 声明），产物是 PIE 可执行 `libproot.so` 与静态加载器 `libproot_loader.so` 两个文件（配方里 `members` 声明，`libproot.so` 还做与 Termux 包相同的 ELF 改写）。除上游外，`prepare` 还用 NDK clang 静态编译本项目自己的原生程序 `libztroot.so`（`app/src/main/cpp/ztroot/`，Termux 环境里 `su` 的 root 一侧，见 [runtime.md](runtime.md)；配方是 `tools/upstream.py` 的 `PROJECT_PROGRAMS`）。没有 NDK 时其余产物照常生成，git-source 上游各自单独报错、退出码非 0。

1. `check` 的输出里出现「可更新」才继续；全是「已是最新」就不用做。
2. `update` 会改登记文件并重新生成该上游的产物。需要指定版本时用 `--version`：`termux-package` 填版本号，`release-asset` 填 release 标签，`git-source` 填分支、标签或提交。`update` 下载文件并计算 sha256：Termux 包的 `Packages` 索引先验 `dists/stable/InRelease` 的仓库签名（`gpgv` 加 `tools/keys/termux-autobuilds.gpg` 里固定的公钥，出自 termux-packages 仓库的 `packages/termux-keyring/termux-autobuilds.gpg`，签名者 "Termux Releases (Termux automatic builds)"，指纹 CC72CF8BA7DBFA0182877D045A897D96E57CF20C），再按签名覆盖的 SHA256 核对索引本身，然后与 GitHub release 资产一样和官方公布的校验值交叉核对，不一致就中止；没有官方校验值的（git-source）以下载值为准，同一提交重复执行时与登记值核对。
3. 构建与测试全部通过才算同步完成；lint 不能新增错误。
4. `verify` 运行登记文件里能在本机运行的验证；其余条目对照下方实测清单逐条执行。
5. 涉及运行核心的上游（`proot`、`libtalloc`、`libandroid-shmem`、`termux-bootstrap`、`chroot-ng`、`ruri`）必须在设备上执行完实测清单对应条目。
6. 提交：每个上游一个提交，只提交该上游的改动，标题格式 `Sync <名称> to <版本>`（英文），例如 `Sync proot to 5.1.108.1`。

`update` 在写登记文件之前先获取校验值：Termux `Packages` 索引条目缺 SHA256、release 资产缺 sha256 digest、InRelease 验签失败或索引哈希与签名不符时直接报错退出，写明是哪个上游的哪个文件，不写入半成品登记；git-source 的新提交上游不公布校验值，下载所得哈希直接成为新登记值，同一提交重复执行时与登记值核对。

## Termux 配套插件应用

官方 Termux 的插件（Termux:API、Boot、Widget、Float、Tasker）保持独立 APK：`tools/upstream.py prepare` 取固定提交的源码，打上 `upstream/patches/termux-<名称>/` 的补丁，用插件自带的 Gradle wrapper 构建未签名的发布版 APK，产物在 `build/termux-addons/termux-<名称>-unsigned.apk`（不入库）。插件与官方版共存，所以应用 ID 与名称都改了：

| 插件 | 应用 ID | 名称 | 来源提交 | 补丁行数 |
| --- | --- | --- | --- | --- |
| termux-api | `dev.zerotermux.api` | API:Termux | v0.54.1（7d907a4） | 1762 |
| termux-boot | `dev.zerotermux.boot` | Boot:Termux | v0.8.1（613dc98） | 333 |
| termux-widget | `dev.zerotermux.widget` | Widget:Termux | v0.15.0（289c629） | 1087 |
| termux-float | `dev.zerotermux.window` | Float:Termux | v0.17.0（b435f4b） | 655 |
| termux-tasker | `dev.zerotermux.tasker` | Tasker:Termux | v0.9.0（f08f83b） | 632 |
| termux-shared（含 terminal-view、terminal-emulator） | 库，不单独成包 | | 8aca6dbb | 1119 |
| termux-am-library | 库，不单独成包 | | v2.0.0（d979ee3） | 40 |

补丁只改这些：`TermuxConstants` 的包名与应用名（`TERMUX_PACKAGE_NAME` 为 `dev.zerotermux`，各插件的类名常量仍指向它们的 Java 包 `com.termux.*`，因为只有应用 ID 变了）、各插件的 `applicationId`、清单占位符与含包名的字符串、去掉清单里的共享用户 ID、名称，启动图标沿用上游原图，应用内的标题（页面标题、设置与关于页）为 `名称(ZeroTermux)`，桌面上的应用名仍是 `名称`（标题补丁），以及让 termux-shared 从本地模块引用（`settings.gradle` 把 `../termux-shared-src` 等同级源码树加进构建，不走 JitPack，termux-shared 依赖的 termux-am-library 同样从源码编译）。termux-shared 取插件自己经 JitPack 解析的提交 8aca6dbb，而不是更早的 v0.118.3 发布，后者缺少插件已在用的改动。

另有一组补丁让插件不碰终端环境的路径：termux-shared 的 `ZeroTermuxFiles` 经主程序授予的 URI 打开文件、列出目录（0003、0006）；Termux:API 的 Share 与 Download 只用主程序授予的 URI，删掉按路径打开文件的 `ShareAPI.ContentProvider` 及其清单声明，Download 先把下载写到应用自己的外部目录，在发起下载之前就注册完成接收器（用应用上下文），下载在登记之前已完成时也会复制；Widget 的图标经主程序取（`shortcut-icons`），Tasker 不再检查和列出工作目录（目录在环境里，由主程序在任务运行时解析）；Widget 点快捷方式时不再检查脚本的文件类型，动态快捷方式的脚本经主程序列出（0007）；Float 的 `termux.float.properties`、`colors.properties`、`font.ttf` 与 Tasker 的 `allow-external-apps` 经主程序取回，Tasker 不再判断工作目录与可执行文件是否为链接（termux-shared 0009 的 `fetchConfigFile`，Float 与 Tasker 各自的补丁）；Boot 开机时经主程序的提供者列出 `~/.termux/boot/` 并向终端服务逐个发后台执行请求，与官方一致。Termux:Float 的悬浮窗与终端视图保留在插件里，会话在主程序里运行：termux-shared 的 `TerminalSession` 新增远程模式（0005：输出由 `appendRemoteOutput` 喂入、输入与尺寸经 `RemoteLink` 发出），Float 的补丁（0004）新增 `MainAppSession`，绑定主程序的会话接入服务，经一条字节流收发，详见 [runtime.md](runtime.md) 的“插件的会话接入”。另外，termux-shared 的 `isTermuxAppAccessible` 先查主程序是否已安装，只查安装与否，不打开它的代码与前缀目录（插件打不开，主程序自己检查要运行的内容，0007）；再查主程序与插件的签名是否一致（0010）。主程序的服务与提供者受签名权限保护，签名不同时系统会对插件的调用抛出 `SecurityException`，所以签名不一致时同样返回提示，由插件照常显示，文案与官方“需要安装 Termux”一致，中英两份资源都有。`ZeroTermuxFiles` 的每个入口在调用主程序之前都先过这一检查：列目录返回空，打开文件与取配置文件时返回空或抛出带提示的 `FileNotFoundException`（0010）。插件自己直接调用主程序的入口同样先过这一检查：Termux:API 的主界面在页面顶部用红字显示提示（不再失败成白屏），计划任务（`JobSchedulerAPI`）与套接字服务的绑定（`ResultReturner.ApiSockets`）在签名不一致时不发出调用（API 的 0013）；Termux:Float 在绑定会话接入服务之前显示提示（0008）；Termux:Boot 开机时不再列出与运行脚本，只记一行日志（0005）；Widget 与 Tasker 原有的检查已覆盖它们的入口。termux-shared 英文资源里的 `TERMUX_APP_NAME` 改为 ZeroTermux，提示里的名称与应用一致（0010）。termux-shared 的清单声明 `queries`（Boot 在自己的清单里声明） 让插件在 Android 11 以上看得见主程序（0007）。termux-shared 里官方 `TermuxService` 与 `RunCommandService` 的类名常量改指主程序的 `TerminalSessionService` 与 `RunCommandService`（0008），Widget 与 Tasker 声明签名权限 `dev.zerotermux.permission.TERMINAL_SERVICE`（各自的 0006），否则它们发出的执行请求到不了主程序的终端服务。Termux:API 的 `ResultReturner` 是连接命令客户端套接字的唯一收口点：客户端建的两个套接字属于主程序的 uid，插件与主程序不共用 uid，系统拒绝插件直接连接（`avc: denied { connectto }`），所以补丁 0008 让它改为绑定主程序的 `PluginApiSocketService`（签名权限 `dev.zerotermux.permission.PLUGIN_FILES`），凭广播里的 `dev.zerotermux.API_SOCKET_LEASE` 取回主程序已连上的套接字描述符，直接读写；`termux-usb` 要发送的描述符也经该服务由主程序代发。插件的 `TermuxApiReceiver` 原来不导出（靠共享用户 ID 才收得到），所以同一个补丁把它改为导出并要求同一个签名权限，只有持有该权限的主程序发得进来。补丁 0009 让 `termux-dialog` 在交出结果前先复制一份：结果在另一个线程里写出，取回套接字比直接连接慢，对话框关闭时对原对象设的取消码会赶在写出之前改掉结果（点“是”得到 -2 而不是 0）。补丁 0010 加 `ForegroundRelayActivity`：插件不共用主程序的 uid，命令到达时是后台应用，系统拒绝它用相机、麦克风、定位、读剪贴板和启动 Activity，所以对需要的方法，主程序改为启动这个透明、无界面、不进最近任务的 Activity（签名权限保护），它获得焦点后把请求发给插件自己的接收器，`ResultReturner` 收尾时关闭它。其余 API 不动。

构建机需要：JDK 17；`ANDROID_HOME` 指向的 Android SDK 含 `platforms;android-34`、`platforms;android-35`、`build-tools;34.0.0`；使用 termux-shared 的插件还要 `app/build.gradle.kts` 固定的 NDK（terminal-emulator 的原生库）。缺少时 `prepare` 对每个插件单独报错并写明 `sdkmanager` 命令，其余上游照常生成，退出码非 0；没有 SDK 的 Windows 机器上就是这样。构建后 `prepare` 检查 APK 里每个 `.so` 的 LOAD 段按 16 KB 对齐，且未压缩存放的 `.so` 位于 16 KB 偏移。直接运行 `prepare` 只生成应用打包的产物，不构建插件（每个要几分钟，还要更多 SDK 组件）；构建全部插件用 `python3 tools/upstream.py prepare --plugins`，只构建一个用 `python3 tools/upstream.py prepare termux-api`。

发布时的签名：构建产物未签名，签名交给发布流程，用发布密钥（与主程序同一把，调试测试时用主程序的调试密钥）：

```bash
apksigner sign --ks <发布密钥库> --out dev.zerotermux.api.apk build/termux-addons/termux-api-unsigned.apk
apksigner verify --print-certs dev.zerotermux.api.apk
```

AGP 已对齐未签名的 APK，`apksigner` 不改变对齐。这些插件是 GPL-3.0-only，发布 APK 时要同时上传对应源码：对每个插件及 `termux-shared`、`termux-am-library` 运行 `python3 tools/upstream.py source <名称>`。

## Gradle 依赖校验

`gradle/verification-metadata.xml` 固定了 Gradle 解析到的每个依赖产物的 sha256（只做哈希校验，不做 PGP 签名校验）。改动 `app/build.gradle.kts` 的依赖、`build.gradle.kts` 的插件版本或 `settings.gradle.kts` 的插件声明后重新生成：

```bash
./gradlew --write-verification-metadata sha256 :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment :app:assembleRelease :app:checkMinifiedMapping
```

任务列表要与 CI（`.github/workflows/android.yml`）一致，否则 CI 解析到而本地未运行过的产物会缺校验值。aapt2 按宿主系统分发（`-linux.jar`、`-osx.jar`、`-windows.jar`）：在 Linux 与 macOS 上各运行一次上面的命令，两边的条目会合并进同一文件；Windows 那份从 maven.google.com 下载对应版本的 `aapt2-<版本>-windows.jar`，算出 sha256 后按同文件里 `-linux.jar` 条目的格式补进 `aapt2` 组件。Android Studio 打开项目就是 Windows 构建，Windows 的条目不能省。

NDK 版本只在 `app/build.gradle.kts` 的 `ndkVersion` 改一处：Gradle 的 `externalNativeBuild`、CI 里的 sdkmanager 安装步骤与 `tools/upstream.py prepare` 都从这里取。

## 设备实测清单

在真机或模拟器上用调试版逐条执行，记录结果；任一条失败都不能合入。

1. 安装 Termux 环境（引导包经下载站取回，或从文件导入）并完成第二阶段。期望：安装完成，第二阶段脚本正常结束，Termux 前缀可用。
2. 在 Termux 环境里运行 `apt update`。期望：软件包列表更新成功，没有报错。
3. 安装 git 与 python 并运行。期望：`apt install git python` 成功，`git --version` 与 `python --version` 都能输出版本号。
4. 下载 Debian 13 rootfs 并用 PRoot 引擎启动。期望：进入 Debian shell，`cat /etc/os-release` 显示 Debian 13。
5. 在该 rootfs 里运行 `apt-get update`。期望：更新成功，没有报错。
6. 在该 rootfs 里用 gcc 编译并运行一个程序。期望：编译无错误，程序输出预期内容。
7. 把同一份 Debian 13 rootfs 用 chroot-ng 引擎启动（新建环境选 chroot-ng，或在环境编辑里切换运行方式）。期望：进入 shell，`cat /etc/os-release` 显示 Debian 13。
8. 在 chroot-ng 环境里运行 `apt-get update`。期望：更新成功，没有报错。
9. 在 chroot-ng 环境里用 gcc 编译并运行一个程序。期望：编译无错误，程序输出预期内容。
10. 把同一份 Debian 13 rootfs 用 ruri chroot 运行方式启动（需要已 root 的设备，新建环境选“需要 root · chroot”，或在环境编辑里切换运行方式）。期望：进入 shell，`cat /etc/os-release` 显示 Debian 13。
11. 在 ruri chroot 环境里运行 `apt-get update`。期望：更新成功，没有报错。
12. 在 ruri chroot 环境里用 gcc 编译并运行一个程序。期望：编译无错误，程序输出预期内容。
13. 打开一个终端会话（本地 shell 或 SSH 连接），确认终端正常渲染、输入、缩放与回滚。期望：无 JNI 崩溃或 `UnsatisfiedLinkError`；`adb shell am instrument -w dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation` 通过，覆盖 pty 与 libvterm 鼠标上报、终端模式状态的 JNI。
14. 安装一个 schema 3 插件，它对 `session.output@1` 的 `intercepts` 项写 `"engine": "js"`，把 `error` 改写为 `ERROR`；在本机会话里运行 `echo error`。期望：屏幕显示 `ERROR`；logcat 里 `:js` 进程没有 `UnsatisfiedLinkError`，调试版在 `ZtStreamLinks` 下逐块记录。
15. 把某个插件 APK（用主程序的调试密钥签名）与官方 F-Droid 版 Termux 及其插件装在同一台设备上。期望：安装成功，两套应用并存，互不覆盖；官方应用仍能启动。
16. 在 Termux 环境里装好 termux-api 软件包，并让它的客户端指向 `dev.zerotermux.api` 后，运行 `termux-battery-status`、`termux-clipboard-set` 与 `termux-clipboard-get`、`termux-camera-photo ~/a.jpg`。期望：命令返回结果，照片文件落在环境的 home 里。

## 存档到发行页

Termux 官方源只保留每个包的最新版，锁定的 termux-package 版本被移除后，`files` 里的官方地址会失效，历史提交将无法构建。同步流程要求把锁定版本的产物存档到本项目的 GitHub 发布页，登记文件用 `archive` 字段记录。

```bash
# 1. 建一个存档 release（标签自定，建议带日期）
gh release create runtime-2026-12-07 --title "Runtime archives 2026-12-07" --notes "Pinned runtime packages"

# 2. 上传锁定版本的 .deb（在 build/upstream-cache/ 里，文件名与官方地址一致）
gh release upload runtime-2026-12-07 \
  build/upstream-cache/libtalloc_2.5.0_aarch64.deb \
  build/upstream-cache/libandroid-shmem_0.7_aarch64.deb

# 3. 把发布页直链写入登记文件的 archive 字段（与 files 的键一一对应）
```

`archive` 写法（`files` 保持官方地址不变）：

```json
"archive": {
  "aarch64": "https://github.com/<组织>/<仓库>/releases/download/runtime-2026-12-07/libtalloc_2.5.0_aarch64.deb"
}
```

`prepare` 和 `update` 生成产物时优先使用 `archive` 地址，sha256 仍与登记值核对。`update` 锁定新版本且版本号变化时，旧 `archive` 地址随版本作废会被自动清除并提示，需按上面的流程把新版本产物存档后重新登记。

## 新增上游的要求

- 同一个提交里必须新增 `upstream/<名称>.json`，否则不合入。
- `termux-package`：在 `tools/upstream.py` 的 `PACKAGE_LAYOUT` 里补 deb 成员路径到产物名的映射；`files` 的键用 Termux 架构名，`outputs` 列出全部生成路径。
- `release-asset`：`source` 是 GitHub 仓库地址；release 资产名要包含 abi 名（如 `bootstrap-aarch64.zip`），`update` 按此匹配。
- `git-source`：`source` 是 GitHub 仓库地址；`commit` 写完整 40 位哈希，`tarball_sha256` 用 `update` 生成；产物由 `prepare` 用 Android NDK 交叉编译，在 `GIT_SOURCE_BUILD` 里登记构建方式（`make` 走上游 Makefile，`clang` 用 NDK clang 直接编译 `sources` 匹配的源文件，`shared` 用 clang 编 `sources` 的 C 文件、clang++ 编 `cpp_sources` 的 C++ 文件并链接成一个共享库，本仓库自己的 C 文件用 `project_sources` 一并编入（quickjs-ng 的 JNI 封装），可用 `includes`、`defines`、`libs` 补充）、架构列表、产物文件名与 ELF 形态（`elf` 取 `static`、`pie` 或 `shared`），`outputs` 按 `jniLibs/<abi>/` 路径决定每个架构装哪个产物。产物除原生库外还带 Kotlin 源码与资源的上游（termlib）用 `sources_out` 声明把打过补丁的 `java`/`res` 目录复制到不入库的生成目录，由 `app/build.gradle.kts` 接入 `sourceSets.main`。一个上游产出多个文件时用 `members` 按安装文件名声明各自的源码路径与 ELF 形态；编译要用 termux-package 依赖库时用 `deps` 声明，`prepare` 会把对应 deb 解到 `build/<名称>-deps/<abi>/` 供 `-I`/`-L` 使用。本项目对上游源码的改动写成 `upstream/patches/<名称>/*.patch` 补丁，`prepare` 自动打上。
- 涉及运行核心的上游要在上方实测清单里补对应条目，并在 `verify` 里引用条目编号。

## 许可证与对应源码

`app/src/main/jniLibs/` 下的库不入库。来源、版本与许可证：

| 生成文件 | 来自 | 版本 | 许可证 | 对应源码 |
| --- | --- | --- | --- | --- |
| `libproot.so` | `proot` 源码编译 | 见 `upstream/proot.json` | GPL-2.0-only | <https://github.com/termux/proot> |
| `libproot_loader.so` | `proot` 源码编译 | 见 `upstream/proot.json` | GPL-2.0-only | <https://github.com/termux/proot> |
| `libtalloc.so` | `libtalloc` 软件包 | 见 `upstream/libtalloc.json` | LGPL-3.0-or-later | <https://github.com/samba-team/samba/tree/master/lib/talloc> |
| `libandroid-shmem.so` | `libandroid-shmem` 软件包 | 见 `upstream/libandroid-shmem.json` | BSD-3-Clause | <https://github.com/termux/libandroid-shmem> |
| `libchrootng.so` | `chroot-ng` 源码编译 | 见 `upstream/chroot-ng.json` | Apache-2.0 | <https://github.com/sylirre/fake-chroot-ng> |
| `libruri.so` | `ruri` 源码编译 | 见 `upstream/ruri.json` | MIT | <https://github.com/RuriOSS/ruri> |
| `libjni_cb_term.so` | `termlib` 源码编译 | 见 `upstream/termlib.json` | Apache-2.0（内含 libvterm，MIT） | <https://github.com/connectbot/termlib> |
| `libztjs.so` | `quickjs-ng` 源码加本项目 JNI 封装编译 | 见 `upstream/quickjs-ng.json` | MIT（封装属于本应用，GPL-3.0-only） | <https://github.com/quickjs-ng/quickjs> |

`libproot.so`、`libproot_loader.so`、`libchrootng.so`、`libruri.so`、`libjni_cb_term.so`、`libztjs.so` 由源码用 Android NDK 交叉编译（proot、chroot-ng、ruri 与 termlib 的补丁分别在 `upstream/patches/proot/`、`upstream/patches/chroot-ng/`、`upstream/patches/ruri/`、`upstream/patches/termlib/`）；`libtalloc.so` 与 `libandroid-shmem.so` 由 Termux 官方软件包生成。`prepare` 时 `tools/upstream.py` 改写产物的 ELF 条目（依赖名与库搜索路径），具体改动在应用「开源许可」页逐项说明。

许可证以各包内 `usr/share/doc/<包名>/copyright` 为准：proot 的 copyright 链接到 GPL-2.0 文本，libtalloc 上游声明为 LGPL-3.0-or-later（包内 copyright 链接到 GPL-3.0 文本，LGPL-3.0 是在 GPL-3.0 上附加条款），libandroid-shmem 的 copyright 为 BSD 三条款。

`app/src/main/assets/licenses.json` 登记随包分发的全部组件（运行库与各构建类型运行时类路径解析出的依赖，含传递依赖），「开源许可」页列出它们并内置各许可证全文；`LicenseManifestTest` 保证清单与 `upstream/*.json`、该解析结果保持一致，缺项即测试失败。

GPL-2.0-only 与 LGPL-3.0-or-later 对随二进制分发有对应义务：发布 APK 前运行 `python3 tools/upstream.py source`，为每个上游生成对应源码包（上游源码 + `tools/upstream.py`、说明 README 与 `upstream/patches/<名称>/` 补丁，输出到 `build/source-packages/<名称>-<版本>-src.tar.gz`），与 .deb 存档一起上传到发布页；许可证页的「对应源码」链接指向该发布页。
