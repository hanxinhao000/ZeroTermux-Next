[English](runtime.en.md)

# 运行核心

本文写运行引擎、备份与导出格式、下载清单和插件的现行规则与理由。界面上怎样呈现见 [design.md](design.md)，代码放在哪里见 [ARCHITECTURE.md](ARCHITECTURE.md)。要改变规则，先开 issue 讨论，通过后在同一个 PR 里改本文。

## 运行引擎

- 停止 Termux 或由内置引擎运行的发行版环境时，shell 进程结束，终端标签保留。再次启动会在最近使用的标签中启动新的 shell。进程结束时，正在运行的 AI 任务会中止，终端会说明任务未完成。
- 运行引擎用 [termux/proot](https://github.com/termux/proot)，Termux 环境和发行版共用。引擎放在后端接口之后，界面和环境管理不依赖 PRoot 的参数，以后可以替换或增加引擎。
- PRoot、它的加载器和依赖库作为原生库打包进 APK（`lib*.so`），在原生库目录执行；环境里的程序由加载器载入，不直接执行。从 Android 10 起，targetSdk 29 及以上的应用不能执行数据目录里的程序，本项目是 35。依赖库的名称在打包时改写，不在运行时用符号链接指向原生库目录，因为应用更新后这个目录的路径会变。PRoot 本体按 `upstream/proot.json` 登记的固定提交从源码用 Android NDK 编译，本项目的补丁在 `upstream/patches/proot/`、由 `prepare` 在构建前打上，不再分发 Termux 的预编译 deb；libtalloc 与 libandroid-shmem 仍取自锁定的 Termux 包，只提供头文件和链接用的库。
- 原生库用 `useLegacyPackaging` 打包：安装时解压到原生库目录，PRoot 的加载器是按路径执行的静态程序，必须是磁盘上的真实文件。16 KB 页设备和应用商店的要求不因此放宽：包里每个 `.so` 的 LOAD 段都要按 16 KB 对齐，由 `checkNativeAlignment` 在构建时检查。
- Termux 环境原样使用官方初始文件包和官方软件源，保留 `/data/data/com.termux/files/usr` 前缀：PRoot 把环境目录下的 `files` 与 `tcache`（`environments/<id>/`）绑到 com.termux 的 files 与 cache，进入前清空宿主的环境变量，安装后运行初始文件包自带的第二阶段脚本。不必维护改写流程，原版 ZeroTermux 的备份也能直接运行。
- Termux 环境的 PRoot 启动始终把 Android su 路径通过 `PROOT_PASSTHROUGH_EXEC` 交给内核执行，不是可选项：PRoot 在 execve 时会以只读方式打开可执行文件读取 shebang 和 ELF 头，而 KernelSU 的 `/system/bin/su` 只对已授权 UID 的 execve 钩子可见，读取得到 ENOENT；匹配列表的路径跳过 shebang/ELF 读取与 PRoot loader，直接进入内核 execve。列表是内置位置加上应用自己解析到的 su：内置位置是 termux-tools 的 su 包装脚本会转到的位置与 Magisk、APatch 系常用的 su 路径，见 `runtime/data/SuPassthrough.kt`；应用的 su 检测（`findSuPath()`）找到的路径若不在内置位置里则追加，这样不用逐个环境配置，也能覆盖其他管理器的路径。每次启动都重新解析，因为 su 是否可见会在应用运行期间变化；不合法的路径（不是绝对路径，或含空白、冒号、控制字符）丢弃，不影响启动。改动只作用之后新开的会话，发行版环境的 PRoot 不设置该变量。
- 在 Termux 环境里输入 `su`，结果与 Termux 一样：`$PREFIX/bin/su` 是 termux-tools 的原文件（termux-tools 1.48.0 的 `scripts/su.in`），会话 PATH 与 Termux 的一样只有 `$PREFIX/bin`，`command -v su` 得到 `$PREFIX/bin/su`。它清掉 `LD_LIBRARY_PATH` 与 `LD_PRELOAD`，依次取 `/debug_ramdisk/su /sbin/su /system/sbin/su /system/bin/su /system/xbin/su /su/bin/su /magisk/.core/bin/su` 中第一个可执行的，用 `PATH=/debug_ramdisk:/sbin:/sbin/su:/su/bin:/su/xbin:/system/bin:/system/xbin` 原样转发全部参数执行；一个都没有时打印 termux-tools 自己的提示。得到的是 Android 的 root shell，PATH、HOME、SHELL、选项与退出码都由 Android su 决定。只保留一处差异：Termux 里 `/data/data/com.termux/files` 是真实目录，root 也能用；这里它只在 PRoot 里存在，root shell 却不经 PRoot。所以 PRoot（补丁 `0008-su-launcher-script.patch`）在 termux-tools 的 su 脚本执行上述 su 时，把这次 execve 换成 `/system/bin/sh termux-su.sh`，参数依次是被执行的 su 路径、环境目录、`PROOT_SU_PTY`、原生程序 `libztroot.so` 的路径与调用者的全部参数（即原 argv 去掉 argv[0]）；脚本留在应用的 `files/zerotermux/bin`（由 `runtime/data/TermuxSu.kt` 写入），由主机的 shell 读取，不绑进 guest，内核也不直接执行它（应用数据目录里的文件不能被执行）。变量 `PROOT_SU_LAUNCHER_SHELL`、`PROOT_SU_LAUNCHER`、`PROOT_SU_ENV_DIR`、`PROOT_SU_PTY`、`PROOT_SU_ROOT_PROGRAM` 只设在 PRoot 自己的环境里，会话的环境里没有任何 `ZT_*`。启动脚本以 `-p -c` 执行传来的 su，命令是 `libztroot.so nsexec` 加调用者的参数（环境目录、调用者当前目录、termux-tools 留给 su 的 PATH、su 路径、调用者的参数）、拼成一个已转义的字符串，因为这是 KernelSU 与 MagiskSU 都支持的唯一写法；`libztroot.so` 再用这些参数和调用者的环境执行同一个 su（`-p` 保留环境，PATH 恢复成传来的值，因为 su 会为它的 shell 改掉 PATH），用户看到的一切都来自第二次 su。启动脚本自己再执行 su 时不会再被换一次：PRoot 记住这个进程正在跑启动脚本，直到它的下一次 execve 或这次 execve 失败。`libztroot.so`（源码在 `app/src/main/cpp/ztroot/`，`prepare` 用 NDK 静态编译，打包进 `nativeLibraryDir`，16 KB 对齐）是按子命令分发的 root 辅助程序：`main.c` 只有分发表，这件事是子命令 `nsexec`（`cmd_nsexec.c`），命令行为 `libztroot.so nsexec 环境目录 当前目录 PATH su路径 参数…`。它在此之前直接用系统调用：`unshare(CLONE_NEWNS)` 建私有挂载命名空间，`mount(NULL, "/", NULL, MS_REC|MS_SLAVE)` 把传播改成 slave，用新的 tmpfs 盖住 `/data/data` 并把原有条目逐个 `MS_BIND|MS_REC` 绑回去，把环境的 `files` 与 `tcache` 绑定到 com.termux 路径，再进入调用者当前目录在这些路径下的位置（su 在这里启动 shell；只在 PRoot 里存在的目录对 root 不存在，此时留在原来的宿主目录），最后 `execv` 同一个 su。不用 toybox 的 `mount` 与 `unshare`：各 ROM、各 Android 版本的选项不一致（如 `-o rslave`、`rbind`）。每一步失败都向标准错误打印一行固定格式 `ztroot-error cmd=<子命令> step=<步骤> errno=<errno 名> subject=<对象> message=<系统说明>` 并以退出码 1 结束，不带着缺少的目录继续；未知子命令与参数不够时退出码 2、打印用法。于是 `$PREFIX/bin/bash`、`ls $PREFIX/bin`、`su -c '$PREFIX/bin/…'` 与 Termux 里一样能用。不在真实的 `/data/data` 或应用的视图里创建 `com.termux`，命名空间随最后一个进程结束，挂载由内核撤销，没有清理步骤。KernelSU 原地提权，两次 su 都在会话的进程和终端上运行。MagiskSU 的第二次 su 是调用者终端会话之外的客户端，而窗口尺寸变化内核只通知终端的前台作业，也就是第一次 su；所以应用检测到 Magisk、stdin 是终端、且这次调用 MagiskSU 会分配伪终端（没有 `-c`，或有 `-i`）时，第一次 su 加 `-i`，经一个由第二次 su 作首进程的伪终端转发终端；不带 `-i` 的 `-c` 调用保留调用者的终端，与 Termux 一样。凡是执行列表里的 Android su 路径（包括直接输入路径）都经过这个脚本，所以 root shell 里一律有 com.termux 路径；把 root shell 移到全局命名空间的 `su --mount-master` 例外，得到的 root shell 没有 com.termux 路径。root 建的文件属主为 root，与 Termux 一样，应用删不掉，所以 `libztroot.so` 在环境目录留下 `.root-used` 标记，删除环境时和 chroot 环境一样经 su 的 `rm -rf` 删除。应用的任何挂载点都不在 `$PREFIX` 里（插件目录见 [plugins.md](plugins.md) 的“环境变量与目录”），所以官方的 `termux-restore` 能清空 `usr`。早期布局把这些目录挂在 `usr/opt/zerotermux` 与 `usr/var/lib/zerotermux` 里，PRoot 留下的占位目录可能没有任何权限而挡住 `termux-restore`，所以每次启动 Termux 环境时删掉这两处。
- Termux 会话的环境变量（TP-ENV）：由 `runtime/data/TermuxShellEnvironment.kt` 的纯函数生成，对齐官方 termux-app master@e61a5be 的四层（Android 基础、应用、API 插件、Termux 层，Termux 层覆盖 HOME、PREFIX、TMPDIR、PATH 并去掉 LD_LIBRARY_PATH）；`TERMUX_VERSION` 为该提交的 versionName `0.118.0`，`TERMUX_APP__*` 用本应用的包名、进程与 APK 路径。每次启动把同一组变量写入 `$PREFIX/etc/termux/termux.env`（`export` 行、按名排序，值转义后可直接 source），前缀未安装时不写。交互会话不再带 `ZT_PLUGIN_LIB`；会话环境里没有任何 `ZT_*`：su 需要的信息在 PRoot 自己的环境里。
- Termux 会话的启动（TP-LOGIN）：会话运行 `$PREFIX/bin/login`；前缀里没有 login 时依次取 bash、zsh、fish、sh，与 termux-app 的 TermuxSession 同序，bash 等以 `-l` 作为登录 shell 启动。login 自己读取 `~/.termux/shell`、设置 SHELL 与 termux-exec 的 `LD_PRELOAD`、输出 motd（`~/.hushlogin` 或 `TERMUX_HUSHLOGIN` 可关闭），再以登录 shell 运行。应用不再解析 `~/.termux/shell` 来决定启动什么，只在界面报告当前 shell 时读取它。
- Termux 环境的文件布局（TP-LAYOUT）：环境目录 `environments/<id>/files/` 整体绑到 `/data/data/com.termux/files`，里面是 `usr`、`home`、`apps` 三个普通目录，`tcache` 单独绑到 `/data/data/com.termux/cache`；环境目录的其余内部文件（安装状态、导入暂存、`.root-used` 等）留在 `files/` 之外，不进入会话。`usr` 不能自己做绑定点：官方 `termux-restore` 用 `tar --recursive-unlink ./usr` 删掉并重建 `usr` 本身，绑定点会让宿主上的 `usr` 被删掉而 guest 里的路径仍在，建不回来，环境就毁了。早期布局把三者放在环境目录顶层、分别绑定，应用启动时（读环境记录之前）把每个有 `usr` 而没有 `files/usr` 的环境目录里的 `usr`、`home`、`apps` 逐个 rename 进 `files/`：同一文件系统内每棵树一次 rename，里面的属主（含 su 留下的 root 属主文件）不影响迁移；中途被杀时已移的留在 `files/`，下次启动接着移剩下的；目标已存在的不覆盖，旧目录留着。每次启动建 `files/apps/com.termux/termux-am/`。应用自己的 files 目录下的 `usr`、`home`、`apps` 是指向默认 Termux 环境的链接，默认环境是最近一次打开过会话的 Termux 环境（D5）；没有记录或记录的环境已不存在时，取 id 最小的已安装环境；每次 Termux 启动重新指向，供按官方 TermuxConstants 找文件的插件用。不支持 failsafe 会话与界面上改默认环境：两者需要新的界面，本次不做。
- Termux 环境里官方包把要联系的应用写成 `com.termux`、`com.termux.api` 等，本机装的配套应用是 `dev.zerotermux` 与 `dev.zerotermux.*`。官方的命令都经同一处到达应用：termux-api 的 `termux-api-broadcast`（以绝对路径调用 `$PREFIX/bin/am`）、termux-tools 的 `termux-open`、`termux-open-url`、`termux-reload-settings` 与 termux-api 的 `termux-api-start` 都交给 `am`，而 termux-am 包的 `am` 最终执行 `/system/bin/app_process ... com.termux.termuxam.Am 参数`。目标写死在包的脚本与二进制里，不能在 PATH 层统一替换，所以应用把包装脚本（`app/src/main/assets/termux-am/app_process`，由 `runtime/data/TermuxAm.kt` 写到 `files/zerotermux/bin/zt-app-process`）绑到 guest 的 `/system/bin/app_process`：参数里出现 `com.termux.termuxam.Am` 时改写目标后交给真正的 `app_process64`（没有时 32 位），否则参数原样交给它。不改用户装的任何包，`pkg upgrade` 覆盖 `am` 也不会使它失效；绑定在每个 Termux 会话启动时建立。规则是 `termux/TermuxPackageMapping.kt` 里的纯函数（包名、动作、extra 键、权限名按前缀把 `com.termux` 换成 `dev.zerotermux`；文件路径见下），包装脚本是同一套规则的 shell 实现，测试让两者对同一组命令给出相同结果，改一处必须改另一处；其他需要映射的地方（am socket 服务等）调用这个函数，不自己写规则。改写只作用于 `start`、`start-activity`、`startservice`、`start-service`、`start-foreground-service`、`stopservice`、`stop-service`、`broadcast`：`-n`/`--component` 的值（包/类）、`-p`/`--package`、`-a`、`--receiver-permission` 的值、每个 extra 的键，以及没有选项的那个末位参数（含 `/` 的是组件，含 `:` 的是数据 URI 不动，其余是包）；包名 `com.termux` 与 `com.termux.*` 换成 `dev.zerotermux` 与 `dev.zerotermux.*`，主程序（包 `com.termux`）的类在换过名的 Java 包里，写全的 `com.termux.*` 类名随包换，`.类名` 随包；配套插件的应用 ID 换了但 Java 包仍是官方的 `com.termux.*`，所以插件的类名照官方写法不动，`.类名` 相对官方 Java 包展开（`com.termux.api/.TermuxApiReceiver` 成为 `dev.zerotermux.api/com.termux.api.TermuxApiReceiver`，按应用 ID 展开会指向不存在的类，广播因此没人收）。文件路径：环境里看到的 `/data/data/com.termux/files/…` 在环境外没有进程能打开，所以 `--es`、`--esa` 与 `-d` 的值以该前缀开头时换成环境的真实目录（`ZT_TERMUX_ENV_DIR`，即 `files/environments/<id>`；`files/home`、`files/usr` 正好对应其中的 `home`、`usr`，`/data/data/com.termux/cache` 对应 `tcache`），其余路径不动。类别、类型、data 的 URI、extra 的值（如 `com.termux.api://listen…` 套接字名）、`com.termuxfoo` 这样的别的名称、其他 `am` 子命令都不动；不认识的选项之后的末位参数也不动，因为它可能是那个选项的值。脚本不生成任何错误：没有装对应插件时，输出与官方在没有装 Termux:API 时一样，是 `am` 对不存在的组件的输出。官方的 `termux-am` 经套接字连接 Termux 应用的 am 服务器，本应用不运行该服务器，所以会话 PATH 最前（与 `su` 同一目录）的 `termux-am` 脚本直接按 `am` 执行同样的参数；无参数、`-h`、`--help`、`--version` 仍交给官方脚本，`--am-help` 即 `am --help`。termux-api 客户端在 Android 14 以下先连的抽象套接字 `com.termux.api://listen` 写在二进制里，不会换名，连不上后照官方的次序回到 `am broadcast`。以 `su` 进入的 root Termux 会话不在 PRoot 里，不经这个绑定，`am` 的目标不改写。
- 初始文件包不再打进安装包：`upstream/termux-bootstrap.json` 继续登记锁定的 release 与 sha256，是应用认可引导包的唯一依据。新建 Termux 环境时经下载站清单的引导包条目用共享下载器取回（与 rootfs 同一套分段、续传与校验），也可以在导入入口直接选初始文件包文件；两条路径得到的文件都按登记的 sha256 核对，通过才解包。
- Termux 环境与发行版一样是普通环境记录：可以有多个，各自有独立的环境记录与 `environments/<id>/` 目录（files 里的前缀、home 与 apps，tcache、安装状态分开）；每次“添加 Termux 环境”新建一个，名称按现有重名规则编号；可以重命名、删除，删除清掉该环境的全部目录后可重新创建。备份导入恒建为新环境。旧版的单例布局（`files/` 根下的 `usr`、`home`、`tcache`、`termux`）在首次启动时迁入第一个 Termux 环境的目录。
- 与官方 Termux 对齐的“打开、分享与接收”（对照 termux-app master@`e61a5be`，0.119 系）：环境里的 `termux-open`、`xdg-open` 广播到 `files/data/TermuxOpenReceiver`（VIEW、SEND，`chooser`、`content-type` 额外参数照官方，链接交给系统，文件经内容提供者给出 URI 并授予读权限）；内容提供者 `files/data/TermuxFilesProvider`，authority 为 `<应用包名>.files`、权限为 `<应用包名>.permission.RUN_COMMAND`（由 RUN_COMMAND 一单声明），路径是环境里的 `/data/data/com.termux/files/...` 或手机存储，只有跟随链接后仍落在环境的 home、usr、apps 与手机存储内才打开，`allow-external-apps` 不为 true 时拒绝，`termux.properties` 与 `termux.float.properties` 只能只读打开。外部调用没有环境信息，进入“默认 Termux 环境”：最近使用过的已安装 Termux 环境，用时相同取最早创建的。
- 发行版以 rootfs 为根启动，参数参照 proot-distro（模拟 root、`--link2symlink`、`--sysvipc`、`--kill-on-exit`，绑定 `/dev`、`/proc`、`/sys`、`/dev/shm` 等）；Android 不让应用读取的 `/proc` 文件用假文件代替。
- 实测（Android 15 模拟器，arm64）：Termux 环境 33 个常用包连同依赖共 126 个包安装后都能运行，C、Go、Rust、Java 能编译，npm、pip 能联网安装；Debian 13 中 apt、gcc、HTTPS、切换用户都正常。代价是启动进程慢：Debian 中启动 1000 个进程 5.7 秒，configure 脚本和大型构建明显变慢，纯计算基本不受影响。

不采用：

- 中继上游软件源、把前缀改写成通用路径后重新签名发布：targetSdk 35 下同样不能执行数据目录里的程序，还要长期维护改写流程。
- 把 targetSdk 降到 28：无法上架主流应用商店，也无法获得新系统的行为。
- 预编译 PRoot 放入 assets、从数据目录执行：依赖 targetSdk 28。

### 终端服务的意图

- `TerminalSessionService` 应答与官方 Termux 服务同名的意图，包名换成 `dev.zerotermux`：`service_execute`（程序放在 data URI `dev.zerotermux.file:<路径>`，参数在 `dev.zerotermux.execute.arguments`，`cwd`、`background`、`runner`、`stdin`、`session_action`、`shell_name`、`shell_create_mode`、`command_label`、`command_description`、`command_help`、`plugin_api_help`、`background_custom_log_level`、`pending_intent` 与 `result_*` 同官方，缺少程序的终端会话打开登录 shell）、`service_stop`、`service_wake_lock`、`service_wake_unlock`。服务对外可见但受签名级权限 `dev.zerotermux.permission.TERMINAL_SERVICE` 保护：只有与应用同一签名的进程（应用自己与配套插件）能发起，其他应用由系统拒绝。
- `runner` 为 `terminal-session` 时在程序所在的环境里新开一个终端会话运行它；为 `app-shell` 时在后台运行，标准输出与标准错误分开，经 `pending_intent` 按官方的 `result` 结构回送（`stdout`、`stdout_original_length`、`stderr`、`stderr_original_length`、`exitCode`、`err`、`errmsg`）。缺省时 `background` 为真即为 `app-shell`，否则为 `terminal-session`。环境没有运行时（应用进程被杀或设备重启后所有环境都是停止的）请求先启动它再开会话，启动不了就按官方的会话失败文字回送。等待结果的请求在结果送出前使服务保持运行：服务在最后一个会话结束时自行停止，不这样做命令一结束结果就丢了。
- 程序的宿主路径先解析符号链接，必须位于 `environments/<id>/` 之内，映射为环境里的 `/data/data/com.termux/files/` 路径；不在环境里的、路径不是绝对路径的、`cwd` 不是绝对路径的、`runner` 不认识的请求都被拒绝，不启动任何进程。
- 唤醒锁是 CPU 的 partial wake lock 加 Wi-Fi 高性能锁，标签为 `termux:service-wakelock` 与 `termux:service-wifilock`。持有期间服务不会因为没有会话而停止；后台命令运行中服务同样不停止。`service_stop` 结束全部本地终端会话并释放唤醒锁，SSH 会话不受影响。

### termux-am 套接字

- 每个运行过命令的 Termux 环境有一个 am 套接字，位于 `environments/<id>/apps/com.termux/termux-am/am.sock`。应用在该环境的第一个会话或后台命令启动之前保证监听（会话宿主的 `onEnvironmentActive`，由 `AppTermuxAm` 经 `TermuxAmSockets` 接上，应用进程一启动就接上，不等界面），监听随进程存在：RUN_COMMAND、开机脚本与小组件任务由服务启动进程，没有界面，命令里的 `termux-api`、`termux-open` 照样要用这个套接字。协议照官方 termux-am-socket 与 AmSocketServer：客户端发送一整行 am 命令（不含 `am`，按 shell 规则分词），半关闭写端后读取回包，格式为 `退出码\0标准输出\0标准错误\0`。
- 只接受与应用同一 uid 的进程和 root，其余连接收到退出码 1 的回包。
- 命令先经 `TermuxPackageMapping.amArguments` 把 `com.termux` 名字换成本应用的包名，再执行。认识 `start`、`start-activity`、`startservice`、`start-service`、`start-foreground-service`、`broadcast`，以及 `-a -d -t -c -n -p -f`、`--es --ez --ei --el --ef --eu --ecn`、`--user` 选项；其余命令与选项直接以退出码 1 拒绝，不做部分执行。
- 成功时输出 `Starting: Intent { … }`，广播为 `Broadcasting: …`，服务为 `Starting service: …`。
- 命令的文件参数先经文件转交（`TermuxFileBrokers`）换成授权的 content URI，再执行；转交拒绝时不执行 `am`，原因写到标准输出、退出码为 1。

### RUN_COMMAND

- `RunCommandService` 应答官方的 RUN_COMMAND，逐项对照 termux-app master `e61a5be` 的 `RunCommandService`：意图 `dev.zerotermux.RUN_COMMAND`，权限 `dev.zerotermux.permission.RUN_COMMAND`（危险级，由用户授予其他应用）。调用方按官方说明用 `startForegroundService` 启动它，服务先进入前台再处理请求，处理完立即退出前台。检查顺序同官方：动作与 `dev.zerotermux.RUN_COMMAND_RUNNER`（只认 `terminal-session` 与 `app-shell`，缺省时 `BACKGROUND` 为真即 `app-shell`）错误只记日志，官方在读取 `PENDING_INTENT` 之前就返回，所以不回送；之后读取程序所在 Termux 环境 home 下的 `.termux/termux.properties`（或 `.config/termux/termux.properties`，不跟随链接），`allow-external-apps` 不为 `true` 时按官方的文字经 PendingIntent 回送，不写任何结果文件（结果目录由调用方指定，不能在用户允许前写入环境）；再检查必填的 `RUN_COMMAND_PATH`（缺失）、程序是环境内可读可执行的普通文件（缺执行位时补上）、`WORKDIR` 是可读写的目录（不存在且在环境内时创建），错误文字与代码（`FileUtils Error` 150、152、154、401、403、405）同官方。通过后转交终端服务的 execute。
- 路径可以是环境目录内的宿主路径（配套插件使用的路径），也可以是 guest 路径 `/data/data/com.termux/files/...`（第三方应用与官方包使用的写法）：guest 路径指向默认 Termux 环境，即最近一次打开会话的环境，没有时被拒绝；`~/`、`$PREFIX/` 开头按官方展开，`.`、`..` 与重复斜线折叠。支持官方的全部 extra：`PATH`、`ARGUMENTS`、`REPLACE_COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS` 与 `COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS`（`am` 调用方用 U+201A 代替参数里的逗号）、`STDIN`、`WORKDIR`、`BACKGROUND`、`RUNNER`、`BACKGROUND_CUSTOM_LOG_LEVEL`、`SESSION_ACTION`、`SHELL_NAME`、`SHELL_CREATE_MODE`、`COMMAND_LABEL`（缺省 `RUN_COMMAND Execution Intent Command`）、`COMMAND_DESCRIPTION`、`COMMAND_HELP`、`PENDING_INTENT`，以及 `RESULT_DIRECTORY`、`RESULT_SINGLE_FILE`、`RESULT_FILE_BASENAME`、`RESULT_FILE_OUTPUT_FORMAT`、`RESULT_FILE_ERROR_FORMAT`、`RESULT_FILES_SUFFIX`。空字符串与未设置等价（官方 `getStringExtraIfSet`）。`SESSION_ACTION` 取 0 到 3，其他值按 0：0 与 1 打开应用（从服务启动需要“显示在其他应用上层”权限，同官方），2 与 3 不打开；应用打开后显示哪个会话由应用自己的状态决定，没有按官方“切换到新会话”的界面选择。`SHELL_NAME` 是新会话的标题与 `SHELL_CREATE_MODE=no-shell-with-name` 查找的名字，缺省取程序文件名；该模式下已有同名运行中的会话或后台任务时不再启动，也没有结果。后台日志级别大于 0 时，后台命令的每一行输出以 `ZeroTermuxCommand` 为标签写入 logcat。
- 结果与官方 `ResultSender` 一致：经 PendingIntent 以 `Activity.RESULT_OK` 发送 `result` Bundle，键按官方顺序为 `stdout`、`stdout_original_length`（字符串）、`stderr`、`stderr_original_length`（字符串）、`exitCode`（整数，没运行过时没有这个键）、`err`（整数，无错误为 -1，失败为 2，文件错误为各自的码）、`errmsg`（字符串，无错误时为 null，以 `Error Code:` 与代码、`Error Message:` 与代码块里的信息组成，多个错误以空行连接，超过 25 KB 保留开头）。输出超过 100 KB 时保留结尾，两路都有输出时各 50 KB。后台命令按行读取输出，每行以 `\n` 结尾（回车被去掉），标准输入文本末尾补一个 `\n`。终端会话运行的命令在会话结束时回送：`stdout` 是会话屏幕与回滚的文字（`TerminalScreenText`，不合并折行），`exitCode` 是退出状态；`service_stop` 结束的会话与任务回送退出码 137 与官方的 SIGKILL 说明。`RESULT_DIRECTORY` 把结果写进文件：单文件或 `stdout`、`stderr`、`exit_code`、`errmsg` 加最后经临时文件写入的 `err`，格式、默认文件名与错误（`ResultSender Error` 100 到 103）同官方。
- 官方在 `allow-external-apps` 被违反时强制显示的通知不做（通知文案属于官方界面），出错只记日志。

## 发行版的运行方式

- 发行版环境可用 PRoot 或 [chroot-ng](https://github.com/sylirre/fake-chroot-ng)，默认 PRoot。两者使用同一份 rootfs，硬链接的处理方式兼容，切换只需重启环境。Termux 环境不提供这个选择：实测 chroot-ng 下 clang 崩溃、git 和 dpkg 出错。
- chroot-ng 在进程内用 seccomp 处理系统调用，不用 ptrace，碰文件路径的操作比 PRoot 快 2 到 5 倍，实测见下文 [chroot-ng 与 PRoot 的性能对比](#chroot-ng-与-proot-的性能对比)。它还在早期开发，所以默认 PRoot，只让愿意尝试的人选择。
- chroot-ng 需要 arm64，且设备上实测可用（seccomp 可用、系统允许 execmem），所选 rootfs 也能用它运行。和 PRoot 一样作为原生库打包进 APK，按固定提交从源码编译，编译前打上 `upstream/patches/chroot-ng/` 的补丁序列；其中路径换算的补丁让宿主路径在字符串前缀落空时按挂载点的设备号与 inode 认回同一棵树的其他拼写——Android 上 `/data/user/0/<包名>` 与 `/data/data/<包名>` 是同一 inode 的两处挂载，PRoot 落盘的 `.l2s` 链接文本可能用与 rootfs 不同的拼写，不认回就会把宿主路径漏给访客、也打进导出的备份包。应用启动时运行 `libchrootng.so --probe` 实测（`environment/data/RuntimeProbe`），seccomp、execmem 或架构不满足时运行方式的检查直接判为不支持，不依赖推测。
- 不做自动回退：chroot-ng 出错时如实报告，由用户决定是否改回 PRoot。
- PRoot 与插件运行时（底层同为 PRoot）的启动把 `PROOT_L2S_DIR` 固定到 `<rootfs>/.l2s` 并放进 proot 进程的环境：不固定时 proot 把每个硬链接的间接文件放在原文件旁边，原文件被改名或删除后链就断，libzypp 的 link()+rename 会因此丢 solv 缓存（termux/proot#111，openSUSE 的 `zypper refresh` 退出码 4）；固定后间接文件集中一处，重命名不再误伤。`.l2s` 必须是真实目录——guest 里放的符号链接会把 proot 的落盘写到任意位置——不是目录就不设置变量，proot 退回原文件旁的老位置；值取 rootfs 的规范路径，与 proot 对 `-r` 参数的 realpath 一致，guest 侧链接目标才能解析回来。变量只在 proot 进程环境里，`env -i` 不会带进 guest；chroot-ng 与 ruri 不读它——chroot-ng 用 `-l` 直接读盘上 `.l2s.` 格式，ruri 靠首启还原成真硬链接——都不受影响。
- 已 root 的设备还有第三种运行方式“需要 root · chroot”，引擎是 [ruri](https://github.com/RuriOSS/ruri)：经 su 以 root 身份运行，rootfs 是真正的根目录，不靠 PRoot 的系统调用拦截。和其他引擎一样按固定提交从源码用 Android NDK 交叉编译成静态可执行文件，编译前打上 `upstream/patches/ruri/` 的补丁序列，打包进 APK。解包出的 `.l2s.` 链接文本是宿主绝对路径，真实 chroot 内不解析；chroot 首次启动的属主还原步骤（下述）会把这些组还原成真硬链接，还原后 PRoot 与 chroot-ng 照常使用。
- chroot 的 su 按应用进程 PATH 解析（`runtimePaths` 的 `suPath`，`RuntimeProbe` 用同一个结果），Magisk 把 su 放在 PATH 里的位置不必是默认值；KernelSU 的 su 只对已授权 uid“存在”，授权变化会让同一进程内的答案翻转，所以探测、会话启动与各一次性 su 调用每次都重新解析，不缓存启动时的结果；判定是“PATH 上是普通文件”（stat），不是可执行位（access）：KernelSU 的 sucompat 内核钩子改写 stat 与 execve 却不改写新内核上的 faccessat2，access 会在它放行的设备上把 su 报成不存在。授权检查和一次性操作经 stdin 将命令交给 su。交互会话用 `--shell` 执行宿主脚本，避免 su 初始化伪终端时丢掉已排队的命令。建立与拆除 chroot 挂载的调用（ruri 会话启动与 `ruri -U`）额外带 `--mount-master`，让挂载落在全局命名空间、重启应用后仍看得见也拆得掉（Magisk、KernelSU 与 APatch 的 apd 都支持该选项）；su 的环境是应用进程的完整环境，KernelSU 的 su 会按继承的 PATH 重建自己的 PATH，清空环境会让 `sh`、`chown`、`tar` 这类裸命令全部找不到。root 的申请时机与状态流转由 `RuntimeProbe.requestRoot` 负责：打开应用不执行 su，只在选择 chroot 运行方式（创建、编辑）或启动 chroot 环境时按 libsu 的方式探测——继承应用环境、无参数启动 su、向 stdin 写 `id` 与 `exit`、看输出是否出现 `uid=0`（不看退出码，su 实现对退出码约定不一）。允许、拒绝、超时都是进程内状态，每次启动重新验证，界面文案规则见 design.md。PATH 上找不到 su 时，通过 Android 11 起要求的清单 `<queries>` 声明（只列 KernelSU 及其常见分支、APatch、Magisk 的包名，不申请 `QUERY_ALL_PACKAGES`，不猜路径试 su 也不读无权目录）检查是否安装了常见 root 管理器；检测到时仍保留 chroot 入口并转为“需要去管理器授权”状态（携带管理器显示名称，不含包名；旧版 Magisk 隐藏改名为随机包名或已卸载管理器时无法通过包名识别），用户点选 chroot 时不发起 su。
- chroot 的可调项（额外绑定、共享存储、unshare、cgroup 内存与 CPU 限制、DNS 服务器、主机名、只读 rootfs）由环境的配置方案提供、随环境保存；本构建没有 libcap 和 libseccomp，能力增删与 seccomp 过滤不可用。
- rootfs 里可能还留有 ruri 状态时，停止或删除前必须先让 ruri 卸载干净（`ruri -U`），再确认没有残留挂载点。ruri 状态的判据是它自己留下的文件、不看环境当前记录的运行方式：容器跟踪文件 `.rurienv`——首次启动后被 ruri 置为不可变，连 root 的 rm 也删不掉——或 chroot 启动完成后写下的 `.owners-restored` 标记（挂载可以比跟踪文件活得久）；从 chroot 切到别的运行时后跟踪文件仍可能在，删除同样要先卸载。两个文件都不在或 rootfs 不存在时不问 su（`ruri -U` 对不存在的目录返回非零）。挂载残留只能由 su 判定——ruri 的挂载在 mount-master 命名空间里，应用自己的 /proc/mounts 看不到（KernelSU），应用侧不预判：跟踪文件在时先跑 `ruri -U` 再探，只有标记时探针直接定论。`ruri -U` 跑完不等于卸干净：`.rurienv` 内容损坏时它在 k2v 解析阶段就非零退出、挂载一概不碰，它自己的挂载清扫也只按规范拼写前缀匹配、看不到别名拼写。所以 `ruri -U` 之后在 mount-master 命名空间里再探一次——挂载为空且 `.rurienv` 已删才算净（ruri 成功时自己删掉该文件，留下即未跑完）；有残留就运行 `libztroot.so recover <目录>`：按 `/proc/<pid>/root` 解析到容器目录的进程逐个 SIGKILL（与 ruri 自带兜底同一判据，cgroup 路径需要跟踪文件里记的容器号、损坏文件给不出），再按与挂载守卫相同的拼写无关匹配，把 rootfs 下的挂载按挂载表倒序用 `umount2` 卸载（fuse 只做 `MNT_DETACH`，其余 `MNT_DETACH|MNT_FORCE`，与 ruri 一致）、重扫至清空（最多 8 遍），最后去掉 `.rurienv` 的不可变位并删除它与 `.ruri_umounted`，然后再探一次定论。`ruri -U` 在 rootfs 顶层还会留下 `.ruri_umounted` 标记记录卸载已跑过；卸载脚本在 `ruri -U` 成功返回后由 root 顺手删除它（应用用户删不掉 root 所有的顶层文件），环境导出包也不打包它。别的项目出现过卸载不干净时递归删除连带删光内部存储的事故，所以有挂载点就拒绝删除。挂载点按解析符号链接后的真实路径比对：/proc/mounts 记的是解析后的路径，而应用保存的 rootfs 路径可能经过 `/data/user/0` 这类别名；同一挂载还会以 `/data/data`、`/data/user/0`、`/data_mirror` 等拼写各传播出一份，所以除规范前缀外还按各拼写共有的路径尾部（`files/environments/<id>/…` 一类）匹配。
- rootfs 解包不能保留属主和特殊权限位（应用没有权限设置），但 tar 里非默认的属主与 setuid/setgid/sticky 位会记进环境目录的 `rootfs.owners.json`；chroot 环境首次启动（含切换运行方式后的第一次启动）时经 su 运行 `libztroot.so` 还原，`chown-tree`、`apply-manifest`、`relink` 三条命令在同一次 su 里依次执行：`chown-tree` 带 `--guard <rootfs>`，进程先在 mount-master 命名空间读自己的挂载表（规范路径加共有路径尾部匹配；应用自己的 /proc/mounts 看不到 su 命名空间的挂载，这道守卫是唯一判据），rootfs 下仍有挂载就拒绝执行——chown 会顺着挂载点写进被挂载的文件系统，死掉的 fuse 绑定会让整遍 chown 失败，同盘绑定还会把宿主自己的目录改成 root 属主；守卫通过后一遍走完全树：先 `chmod 755` 顶层目录（rootfs 顶层由解包器以应用私有权限创建，先改权限再动属主，中途失败也不会把应用挡在自己的环境之外、也让容器内用户可访问 "/"），逐项清掉不可变位与只追加位（`ioctl(FS_IOC_SETFLAGS)`，不用设备的 `chattr`：Android 10 的 toybox 没有它，访客 root 设了不可变位的文件会让 chown 以 EPERM 失败），再 `lchown` 成 0:0，跳过 `.rurienv`，不越过文件系统边界（`--xdev`）。接着 `apply-manifest` 读应用按 `rootfs.owners.json` 写出的 `.restore-owners.list`（NUL 分隔的 uid、gid、模式、相对路径），按清单补属主，最后补特殊权限位（chown 会清掉 setuid 位，所以每条 chmod 都在所有 chown 之后）。进程以 root 在宿主上运行，rootfs 里的绝对符号链接会指向手机本身的文件，所以一切改动都经 `O_NOFOLLOW` 打开的描述符或 `lchown`，链接只还原属主、不补权限位；清单条目逐段 `openat(O_NOFOLLOW)` 走到——路径的每级父目录不能是符号链接、路径不能为空或含 `.`、`..`、文件必须还在，不满足的在标准输出报 `SKIP <原因> <路径>`，应用记日志后继续；检查与改动在同一个进程里，没有预检与执行之间的间隙。最后 `relink` 读应用写出的 `.restore-relink.list`，把 rootfs 里所有 link2symlink 组还原成真硬链接：扫到的每个成员名 `link(2)` 成 `.l2s.` 数据文件 inode 的硬链接（先建临时名再 rename 覆盖，成员不会消失；计数后缀只是 PRoot 的记账，还原不看它），再先删数据文件名、后删间接链接，已不存在不算错；中断后重扫最多只剩一种遗留——指向已删数据文件且无成员引用的悬空间接链接，清理只针对它，没有间接链接的数据文件形态这套清单产生不了、也不动。重试时按当前磁盘状态重新生成清单。`.owners-restored` 标记保证只运行一次，失败不留标记、下次启动重试。标记写入前环境一律显示为已停止且不接受新会话记录：在“就绪”状态直接打开终端会绕过 start() 由 SessionHost 启动 ruri，不经过还原，属主和权限位会是错的。清单对每个发行版环境的解包都会写（Termux 包不写——Termux 环境没有 chroot 运行方式），但只有 chroot 运行方式执行还原：PRoot 与 chroot-ng 的假 root 下属主与特殊位本就不起作用，这两个运行方式导入的文件只有 rwx 权限位生效，清单保留记录值，供环境日后切到 chroot 时首次启动还原。
- rootfs 三种运行方式之间的切换规则：PRoot 与 chroot-ng 随时互换；PRoot / chroot-ng → chroot 随时允许（界面先确认，属主在首次 chroot 启动时按上条还原，没有记录的文件归 root）；chroot → PRoot / chroot-ng 默认不允许，只有调试工具里的开关打开时才行——开关默认关、只在调试版出现，正式版恒为关，后端在开关关闭时直接拒绝、记录不变、环境不动。开关打开后的切换不走普通换记录的路径：先停环境、结束它的会话并等进程退出，再用与删除相同的 ruri 卸载和挂载表核对确认没有残留挂载，然后经 su 把整棵 rootfs 交还应用：`libztroot.so chown-tree <rootfs> --to <应用 uid:gid> --xdev --add-dir-mode 700 --add-file-mode 600`，带 `--guard <rootfs>`。一遍完成：逐项先清不可变位（`.rurienv` 与访客 root 可能标记的其他文件，否则 chown 会以 EPERM 失败）、`lchown` 成应用的 uid/gid（chown 会清掉普通文件的 setuid/setgid 位，root 执行也一样；目录的这些位保留。这些位在 PRoot/chroot-ng 下本就不起作用，切回 chroot 时由 `rootfs.owners.json` 按清单写回记录的位，访客后来自己加的位不会恢复），目录补 `u+rwx`、文件补 `u+rw`——只加属主位，组与其他位、sticky 位都保留。约束与属主还原相同：不跟随链接（经 `O_NOFOLLOW` 描述符与 `lchown`）、不越出 rootfs（`--xdev` 加同一进程内的挂载核对），且不点名任何访客路径。成功后删除 `.owners-restored`，下次切回 chroot 会重新做属主还原；任一步失败都不改运行方式、按启动失败的同一方式如实报告，环境保持可用的 chroot 状态——标记在脚本运行前就已删除，所以下次 chroot 启动会把属主再还原成记录值，不会留下应用和 chroot 都进不去的半成品。
- 删除环境先结束它的终端会话并等进程退出，再删文件；文件删除用全仓唯一不跟随符号链接的实现。chroot 环境（或运行过属主还原的环境）里可能有 root 建的文件应用无法删除，这类目录经 su 以 root 身份运行 `libztroot.so rm-tree --guard <目录> <目录>` 删除：同一进程里的挂载守卫先在 mount-master 命名空间核对挂载表里整个环境目录下没有挂载（不只 rootfs/，删除会到目录里的一切；应用自己的 /proc/mounts 看不到这个命名空间的挂载），守卫不过什么都不删、按有挂载报告；`rm-tree` 逐项清不可变位、不跟随符号链接，遇到另一个文件系统的目录（守卫没发现的挂载）就以 EXDEV 停下而不去清空它，路径已不存在算成功——删除前另跑一次 `guard`，只为把失败分成有挂载与文件删不掉两类；未能完全删除时环境记录保留、可重试，不会留下查不到的孤儿目录。
- root 小程序 `libztroot.so`（源码在 `app/src/main/cpp/ztroot/`，`prepare` 用 NDK 静态编译，16 KB 对齐，打包进 `nativeLibraryDir`）：凡是应用要以 root 做、结果又不能依赖设备 toybox 版本的事，都由它的子命令用系统调用完成，Kotlin 不再拼 shell 脚本交给 su（Android 10 的 toybox 0.8.0 没有 `chattr` 与 `readlink -z`、`rm -f` 缺项返回 1，各版本行为不一，曾导致链接目标静默变空、不可变位清不掉）。入口统一为 su 的 stdin 里一行 `exec libztroot.so <子命令> <参数>`（`runtime/data/ZtRoot.kt`），参数经 argv 传递，路径不经 shell 转义；`main.c` 只有分发表，每个子命令一个 `cmd_<名>.c`，文件头写明参数与输出。约定：失败一律非零退出并在标准错误打印一行固定格式 `ztroot-error cmd=<子命令> step=<步骤> errno=<errno 名> subject=<对象> message=<系统说明>`（`runtime/ZtRootProtocol.kt` 解析），应用只读 `step` 与 `errno`，不匹配英文文本；用法错误退出码 2 且没有这一行；第一个错误就结束，不静默继续。长任务在标准错误打印 `PROGRESS <已完成> <总数>`（总数 0 表示未知，最多每 200 毫秒一行）：`runLaunchSpec` 看到已完成数变化就把超时顺延一个周期、并从保留的输出里去掉这些行，取代了原来每个 su 脚本前置的 `/proc` 轮询看门狗。`--guard <目录>`（可重复）由 `main.c` 在子命令运行前处理：进程在自己的挂载表里证明目录及各拼写别名下没有挂载，否则以 `step=mounts errno=EBUSY` 失败（`ZtRootError.mountsRemain`），判定与危险操作因此在同一进程、同一挂载命名空间里。子命令：`guard`（只给判定；`--absent <路径>` 同时要求路径不存在）、`rm-tree`、`recover`、`chown-tree`、`apply-manifest`、`relink`；文件管理器用的 `ls`、`stat`、`resolve`、`read`、`write`（临时文件加 `fsync` 加 `rename` 原子替换；`--like` 复制参照文件的属主与权限，登录 shell 改 `etc/passwd` 用它）、`mkdir`、`rename`、`symlink`——都带 `--root <rootfs>`，把访客路径在 rootfs 内逐段 `openat(O_NOFOLLOW)` 解析（绝对链接回到 rootfs 根，`..` 不越过根，链接最多跟 40 层），一个进程完成整个列表，链接目标逐字节准确；`kill-session` 与 `exec-record`：插件引擎经 su 启动时，最后一行 `exec` 改走 `exec-record`，它把“pid 与 `/proc` 启动时间”写进应用给的文件、创建就绪标记后原地换成引擎，杀进程时 `kill-session --pid --start-time [--verify]` 按启动时间确认 pid 没被复用，引擎领头一个进程组时整组一起杀，`--verify` 在 root 视角核对 2 秒内无残留（只有它看得到 root 域进程）。应用内能做的用 API：杀进程用 `Os.kill`，进程表只读 `/proc`，PTY 的 su 启动脚本由应用在会话结束时删除、应用启动后第一次启动会话时清理上次遗留的。导出与全量备份的 `tar` 暂仍用设备的 toybox tar，固定在已实测的最小选项集（`-cf - -X -T --exclude`、`-xpf -`，Android 10 与 16 都接受）；`pack`、`unpack` 另做。全量备份与环境导出用的子命令：`list-sockets OUTPUT BASE [ROOT...]`（把根下的套接字写成排除模式，标准输出逐个 `SOCKET <路径>`）、`size BASE ROOT...`（输出 `SIZE <字节>`）、`utimes BASE LIST`（LIST 是 `秒 NUL 相对路径 NUL` 的记录，`/dev/stdin` 读标准输入）；`chown-tree` 另有 `--like <参照>`（属主与 SELinux 标签取自参照）与 `--context-like <参照>`（只取标签，含链接与特殊文件，直接读写 `security.selinux`，不用设备的 `chcon`；参照没有标签就不改）。`nsexec` 创建 `.root-used` 后立即把它交给环境目录的属主与标签，应用不必等会话结束。
- 会话的登录 shell 由环境自己记录的选择决定，不写死 bash：rootfs 环境（PRoot、chroot-ng、chroot）读会话用户在 `etc/passwd` 的第七字段——PRoot 关闭模拟 root 时会话以应用进程的 uid 运行、查的就是这个 uid 的行，其余运行方式一律是 root；字段指向的路径按 guest 语义逐层解析符号链接后是可执行文件才用（绝对目标留在 rootfs 内，不会落到手机本身的文件上），没有该行、字段为空、不是绝对路径或文件不可执行时按 bash 再 sh 的顺序探测并把原因记进日志，这是明确规则不是兜底。会话的 `SHELL` 环境变量与实际启动的 shell 一致；`-l` 只传给认这个参数的 shell（busybox、es、xonsh 这类不传，清单按各 shell 的手册核对过）。Termux 环境照 termux-tools 的 `login.in`/`chsh.in` 约定：`~/.termux/shell` 是指向可执行文件的链接、或本身是可执行文件时用它，目标按解析后的文件判定不能是 `$PREFIX/bin/login`（任何名字的链接解析到它都拒绝，会递归），目标是 busybox 时按 `$PREFIX/bin/ash` 启动；没有可用选择时 bash 再 sh。可选 shell 由后端接口给出：rootfs 取 `etc/shells` 中实际可执行的条目，解析到同一文件的不同写法去重并保留 passwd 在用的写法；Termux 取 `$PREFIX/bin` 下存在的常见 shell。设置默认 shell 即改写 passwd 第七字段或 `~/.termux/shell` 链接，只接受列表内的值，写临时文件再原子改名并保留属主与权限位；chroot 环境属主还原后 rootfs 归 root，应用经 su 落同样的内容（`.owners-restored` 标记区分还原前后），运行中的环境也可设置、只影响之后新开的会话。AVF 与插件运行时没有可选的会话 shell，接口以空结果表达“不支持”。

不采用：

- burrow：同样不用 ptrace，实测更快一些，但项目太新、单人维护。
- 自动选更快的引擎、失败时回退：用户不知道环境实际用的是哪个，出错时难以判断原因。
- Droidspaces：需要定制内核。
- chroot-distro：依赖 Python，增加运行时依赖。
- Linux Deploy：已停止维护。
- LXC：需要定制内核。

### chroot-ng 与 PRoot 的性能对比

测试条件：小米 15（骁龙 8 Elite），提交 3014a1eb（含两者的提速补丁），同一份 Debian 13 rootfs 先后用 chroot-ng 和 PRoot 运行，两者都开模拟 root（程序问身份时答 root、文件属主显示为 root，apt、dpkg 因此能照常工作，实际仍是应用的普通用户，拿不到任何真正的 root 权限）；每项跑 3 次取中位数，chroot-ng 在 PRoot 前后各测一轮、取较慢的一轮。“快多少”按 PRoot 耗时 ÷ chroot-ng 耗时 − 1 计算，★ 标出较快的一方。

| 测试项（骁龙 8 Elite） | chroot-ng | PRoot | chroot-ng 比 PRoot 快 |
| --- | --- | --- | --- |
| getpid 20 万次（不拦截的调用） | ★ 56 ms | 62 ms | 11% |
| getuid 20 万次（身份查询） | ★ 58 ms | 10468 ms | 约 180 倍 |
| stat 2 万次（查看文件属性） | ★ 320 ms | 1615 ms | 405%（5.0 倍） |
| stat 2 万次 × 4 个进程并行 | ★ 430 ms | 1733 ms | 303%（4.0 倍） |
| `find /usr`（遍历文件） | ★ 119 ms | 392 ms | 229%（3.3 倍） |
| 200 次 `sh -c true`（启动进程） | ★ 664 ms | 688 ms | 4% |
| tar 打包解包再删除 | ★ 208 ms | 651 ms | 213%（3.1 倍） |
| `dpkg -L` 列 6 个包的文件 | ★ 66 ms | 148 ms | 124%（2.2 倍） |

getpid 与启动进程两项的差距在测量误差范围内。PRoot 每个需要改写路径或伪装身份的系统调用都要停下来，交给另一个进程处理再放行；chroot-ng 在程序自己的进程里处理。文件打开后的读写两者都不拦截，速度与原生相同；差距出在打开、查看属性、创建、改名、删除、改权限这类碰路径的操作上，文件越多越明显，解包、编译、git、遍历目录这类工作快 2 到 5 倍，读写少量大文件则差别不大。getuid 一项测的是单次被拦截调用的开销，差距来自两者机制的不同，换设备也在同一量级；真实程序很少大量查询身份，日常感受到的是文件操作上的差距。

## 备份的导入与导出

原版 ZeroTermux 的备份包，就是原版应用在 Termux 里执行的这条命令的产物：`tar -zcvf <xinhao/data>/<yyyy_MM_dd_HH_mm_ss>.tar.gz /data/data/com.termux/files`（`.tar.bz2` 用 `-jcvf`，`.tar.xz` 用 `-Jcvf`；`.tar.Z` 在当前源码里已被注释掉）。它是对整个 files 目录打的一份普通 GNU tar，没有任何排除项；去掉了开头的斜杠，也没有 `./`，成员名是 `data/data/com.termux/files/…`（`usr`、`home`，以及应用自己放在里面的 `apps/`、`Aria/`、`menu/` 等；打开过容器页面之后还有 `xinhao_system.infoJson`，它是 Gson 写的 `{"systemName","dir","time"}`，现行版本的 `time` 是 `yyyy-MM-dd HH:mm:ss`，2026-05 之前没有这个字段）。没打开过容器页面的设备上做的包没有这个信息文件。文件放在共享存储的 `xinhao/data/`。恢复时只列出以 `tar.gz`、`tar.bz2`、`tar.xz` 结尾的文件，按对应的 `tar -xzvf`、`-xjf`、`-xvJf` 解到新建的容器目录，只留下 `home` 和 `usr`，其余的 `data/` 删掉；发行版常常嵌在 `home` 里，由包里的 PRoot 启动脚本运行。依据的源码：github.com/hanxinhao000/ZeroTermux，提交 85d84648（发布 ZeroTermux-0.118.3.64），文件 `BackViewModel.kt`、`XinhaoStoragePath.kt`（`getShellBackup`、`getShellRestore`）、`RestoreViewModel.kt`、`FileIOUtils.kt`（`isPacketFormat`）、`CreateSystemUtils.java`。

- 导入识别五种格式：
  - Termux 包：上面的原版布局，不论是原版应用写的、本应用写的（现在写的就是它），还是本应用旧版本写的（同样的布局，根目录多一个 `zerotermux-next.json`，`format` 为 `zerotermux-backup`，压缩为 `.tar.zst`；仍然能导入，名称与时间取记录值）。同一种环境也接受官方 Termux 的产物：`termux-backup` 的 tar（`tar -C <files> ./usr`，只有 `usr`，成员以 `./usr` 开头，压缩由后缀经 `--auto-compress` 决定），以及整个 `files` 目录的 tar（常见的几种写法：`data/data/com.termux/files/…`、`files/…`，或直接 `./usr`、`./home`）。只有 `usr` 没有 `home` 的包，导入后 `home` 为空目录。格式按内容识别，不看文件名；根目录直接是 `usr` 时，只有其中有 `bin/` 且根目录没有 `etc/`、`bin/`、`rootfs/`（有就是发行版）才算 Termux 前缀。导入为 Termux 环境，有 `xinhao_system.infoJson`（或旧的说明文件）时名称预填为其中的名称。原版应用与本应用互相接受对方的包。
  - 嵌有发行版的原版备份包（启动脚本的 `-r` 参数，或 `home` 下含 os-release 的目录）：默认只把发行版导入为独立的发行版环境，Termux 环境作为可选项；不支持更早的 `.tar.Z`。
  - 新版的发行版导出包：按包里的说明文件导入，名称、发行版、运行方式预填为记录的值。
  - 普通 rootfs 压缩包（根目录直接是 `etc`、`usr`，或整体放在 `rootfs/` 下）：作为发行版环境导入，发行版从 `etc/os-release` 读取。
  - Termux 初始文件包（zip，含 `SYMLINKS.txt` 与第二阶段脚本）：先按 `upstream/termux-bootstrap.json` 登记的 sha256 核对，匹配才按新建原生 Termux 环境处理，不匹配按不被本应用认可的引导包拒绝。
- 包里程序的架构与本机不同时不导入，写明两者的架构。
- 导出 Termux 环境时写出原版应用的包：gzip 的 tar，文件名 `yyyy_MM_dd_HH_mm_ss.tar.gz`（原版恢复只列出 `tar.gz`、`tar.bz2`、`tar.xz`，所以这里不用 zstd），成员是 `data/data/com.termux/files/usr/…` 与 `…/home/…`，没有开头的斜杠和 `./`，与原版 `tar` 写出的一样。不再加别的东西：没有 `zerotermux-next.json`，也不记录环境名称，导入时按通常的规则命名（包里带 `xinhao_system.infoJson` 时用其中的名称）。原版能恢复它（用原版自己的恢复命令验证过），官方 Termux 用 `tar -xf` 能解开，本应用也能导回。与原版自己跑命令相比去不掉的差别：tar 在 PRoot 里运行，成员的属主是 PRoot 报的值；`usr/opt/zerotermux` 下应用的辅助挂载点不打包，所以包里多一个空的 `usr/opt` 目录；原版包里写成前缀内绝对路径的符号链接，这里存的是导入时改写成的相对链接（指向相同）；`apps/`、`Aria/`、`menu/` 属于原版应用而不是 Termux 环境，不写。
- 克隆 Termux 环境沿用同一条 tar 流，但用 zstd 压缩，因为克隆的解包端读的是它。
- 导出发行版环境时只含 rootfs：`.tar.zst`（导入还接受 `.tar.xz`、`.tar.gz`、`.tar.bz2` 与未压缩的 tar），根目录只有 `zerotermux-next.json`（`format` 为 `zerotermux-rootfs`，`schema`、名称、发行版、版本、架构、`runtime`、创建时间、应用版本）和 `rootfs/`。`runtime` 记导出时环境的运行方式，取值 `proot`、`chroot-ng`、`chroot`（`termux` 只出现在旧版本导出的包里）；没有该字段的旧包导入时按设备默认运行方式处理。体积更小，也不依赖某个版本的 Termux 或 PRoot。
- 打包在环境内部完成：通过运行引擎以假 root 运行环境里的 `tar`，属主、权限和硬链接都是发行版内部看到的样子，不含 PRoot 留在本机的辅助文件；`/proc`、`/sys`、`/dev`、`/tmp`、`/run` 不打包。PRoot 环境在设备支持 chroot-ng 时改经 chroot-ng 打包：两者读同一种 `.l2s` 磁盘格式，产出的归档一致，而 chroot-ng 的 seccomp 比 PRoot 的 ptrace 循环快数倍；不支持的设备仍走 PRoot。导入解包时缺哪个就在 rootfs 顶层建哪个空目录，已有的不动；`/tmp` 在属主清单里记为 1777，粘滞位由 chroot 首启的属主还原补上，PRoot 下为 0777。换引擎或换设备导入，解包出的内容与 rwx 权限位都一样；属主与特殊位是否生效取决于运行方式，见上文属主清单一段。导出从计划到写完 tar 的整个过程里，该环境的会话与插件脚本一律拒绝发起——它们的写入会落进 tar 正在遍历的目录树；chroot 下 ruri 的挂载还会被直接打进包。
- chroot 环境的备份由宿主机的 tar 经 su 打包：rootfs 下的挂载检查在计划时做一次、在 tar 前的同一个 su 脚本里再做一次（与 tar 同一挂载命名空间、同一拼写规则），计划与打包之间落进来的挂载让导出如实失败而不是混进包里——tar 自身没有能挡住同设备绑定的选项，ruri 的挂载一旦落在遍历里就会被打进包。
- 导出的 `.tar.zst` 是标准 zstd 帧（zstd-jni，级别 9，帧带校验和）：libzstd 把输入切成作业分给空闲核并行压缩，仍是单个标准帧，任何 zstd 解码器都能打开；帧校验和承担原来 xz CRC64 的完整性作用。单线程 xz 编码约 16 MB 内存且只能用一个核，约 1 GB 的 rootfs 要压几分钟；zstd 多 worker 在同等设备上是秒级，内存每 worker 数 MB。级别取 9：设备实测它是总耗时仍比级别 3 多不超过约 5% 的最高档，文件再小约一成；级别 12 只多省约 2 MB 却明显更慢。导入端对 `.tar.xz`、`.tar.gz`、`.tar.bz2` 与未压缩 tar 的兼容不变。
- 进程在导出中途被杀会留下半截包：应用为每个导出目标文档记下一条记录并持久化访问授权，导出结束即销记；下次启动时删除仍记录在案的文档，文档已不在的条目直接销掉，删除失败的留下次再试。
- 克隆环境不落任何中间文件：导出管线的打包输出经管道直接接进导入管线的解包输入，同一份 tar 流、同一个 zstd 帧、同一个解包器，先解到 `filesDir/clone/<id>/` 下的暂存目录，再整体移入新环境的 `environments/<id>/`。属主、权限、扩展属性、硬链接、符号链接与特殊文件的处理与导出导入完全一致：chroot 系环境的属主清单照旧写出，PRoot 的 link2symlink 与模拟属主照旧，Termux 前缀照旧补第二阶段标记让安装状态直接读作已安装。新记录复制原环境的发行版、运行方式、声明运行时、配置方案引用、rootfs 来源、插件运行时引用与 os-release；会话、运行状态与 lastUsedAt 重新开始，名称按现有重名规则生成。插件清单里限定了环境范围的条目会把新环境加进范围。
- 克隆的前提、空间与进度都与导出同一套判定：环境必须已安装且完全停止，运行中或仍有活动会话的先确认停止（与导出同一窗口，克隆期间源环境的会话与插件脚本发起被同一闸门拒绝）；打包不了的运行方式同样拒绝。开始前按源环境占用估算（发行版为整个 rootfs，Termux 为 `usr/` 与 `home/`）检查可用空间，不够直接失败并给出原因。进度是已解包的未压缩字节数对估算总量，可取消；多选里多个环境依次克隆，一个失败不影响其余，结果逐个给出。中途失败或取消会删掉新环境的全部文件与记录；进程被杀留下的 `filesDir/clone` 暂存目录在下次启动清扫，半成品环境没有就绪标记，按未安装处理，正常安装可以收敛它。

不采用：

- 发行版沿用原版结构放入 Termux 的 home：要在 PRoot 里再运行 PRoot，又慢又容易出错。
- 直接打包本机上的 rootfs 目录：会带上 PRoot 的硬链接替身和替代文件。
- 说明文件放入 rootfs：会在用户的系统里多出一个文件。

待验证：原版用户用 proot-distro 装的发行版在新版中能否正常导入；很旧的备份导入后第一次 `apt upgrade` 能否完成。

## 完整数据包

完整数据包是应用自己的整机数据备份，与上面的环境备份分开：只有本应用导出、导入时只接受本应用的完整数据包；原版 ZeroTermux 与 Termux 的备份走环境导入，选错时提示“这不是完整数据包”。

- 文件结构：8 字节魔数 `ZTFULL01`，4 字节大端长度与一段 UTF-8 JSON 头部，随后是若干加密块，最后一块带结束标记。
- 头部 JSON 写 `format`（`zerotermux-full-backup`）、`schema`（当前为 1）、写出时的应用版本 `appVersion`、读取所需的最低版本 `requiredAppVersion`、创建时间、KDF（PBKDF2-HMAC-SHA256）及迭代次数、16 字节盐、8 字节随机前缀、块大小。头部原始字节作为每一块的附加认证数据，改动头部会使加密块校验失败。
- 密码由用户设定，包内不保存；每个包用新的盐派生密钥。迭代次数与同步密钥文件一致（210000 次）。
- 明文是一个 ustar 归档（含 PAX 扩展记录，用于超过 100 字节的路径与超过 8 GiB 的文件），后接一个尾部：`format`（`zerotermux-full-backup-trailer`）、归档的 SHA-256、条目数与字节数。恢复时三者都要与读出的内容一致，否则报校验和不符。
- 每块 1 MiB 明文，AES-GCM 加密，随机数由前缀与块序号组成，块的附加认证数据包括头部与“是否最后一块”的标记。截断在最后一块之前、块中间或多出的字节都会被识别；第一块认证失败报“密码错误或包已损坏”，之后的块认证失败报“包已损坏”。
- 拒绝：不是完整数据包；结构 schema 高于本应用；`requiredAppVersion` 高于本应用版本（写明需要的版本）；条目路径为绝对路径或含 `..`；条目经过符号链接写入。恢复先写入暂存目录，全部校验通过后才切换，失败时原数据不动。
- 归档只含普通文件、目录、符号链接、硬链接、字符设备、块设备与命名管道；套接字不写入（它是运行时对象，由程序重建，与 tar 一致）。后三类与硬链接只会出现在经 su 读取的子树里。设备记主、次设备号；硬链接记指向的第一个名称，恢复时重新做成硬链接。应用自己的权限下，权限照包里的 mode 原样还原，含 setuid、setgid 与粘滞位（`Os.chmod`；应用对自己拥有的文件可以设这些位，所以 PRoot 环境里 1777 的 `/tmp` 与 setgid 的目录都原样回来），恢复出的文件归当前应用所有；属组应用改不了：应用只能把文件交给自己所在的组，所以还原后的 `cache` 属于应用的主组而不是系统的缓存组，setgid 位照设，但新建文件继承的组随之不同。经 su 读取的子树保留属主、属组与全部权限位。
- 归档的第一个条目是 `.zt/manifest.json`（`format` 为 `zerotermux-full-backup-manifest`）：包名、写出时应用的 uid、应用版本、创建时间、环境、插件、SSH 主机与密钥的数量、数据与外部存储的字节数、需要 su 读写的子树列表 `suRoots`、是否带密钥库明文。确认框的数字与空间检查都来自它，所以空间不足在写第一个字节前就报告。随后若有 `.zt/secrets.json`，它是用 Keystore 封存的数据（SSH 私钥、MCP 令牌、远程访问证书私钥、AI 密钥、同步凭据、插件密钥）的明文，只存在于被口令加密的包里；然后是 `data/`（应用数据目录）、`external/`（`Android/data/<包名>`），最后是 `suRoots` 的内容。
- 收集范围：数据目录的全部，除 `lib`（平台在安装时重建的符号链接）与 `code_cache`（系统与 ART 按需重建的编译缓存，应用不在其中放自己的数据），以及本功能自己的暂存目录 `full-backup`。`cache` 与 `Android/data/<包名>` 都收。运行时对象（套接字、应用自己目录里的命名管道）不收。应用 uid 之外拥有的条目（root 在应用数据里建的文件，chroot 环境里属主已还原的 rootfs）整棵记入 `suRoots`，用宿主的 tar 经 su 读：`--numeric-owner` 的属主、硬链接、设备、命名管道都原样带走；套接字由 `libztroot.so list-sockets` 列出并写成 `tar -X` 的排除模式（`* ? [ ] \` 转义，名字像通配符的套接字不会误排除别的文件），同一次调用带 `--guard`：与环境导出相同的挂载检查在这个进程里先于扫描与 tar，有挂载就以 `step=mounts errno=EBUSY` 失败而不是把挂载的内容打进包。估大小用 `size`（每个条目 512 字节头加按 512 取整的文件内容，不用 `du` 的块数），链接的修改时间用 `utimes`（`utimensat` 加 `AT_SYMLINK_NOFOLLOW`），都不依赖设备的 toybox；tar 本身仍用设备的，只用 `-X`、`-T`、`-cf -`、`-xpf -`。
- 密钥库：Keystore 的密钥不可导出，换设备后封存的数据打不开。导出前把这些位置的密文用旧密钥解开，写进 `.zt/secrets.json`；导入后用当前设备的新密钥重新封存。哪些位置由 `app/FullBackupSecrets.kt` 的目录列出，新增一处 `AndroidKeyStoreSealer` 的用法必须列入，否则单元测试失败。打不开的旧密文（旧密钥已丢失）保持原样，应用本来就把它们当作“需要重新输入”。
- 导入分两步，原数据在第二步之前一直完好。第一步在运行中的进程里：检查环境与会话都已停止、检查空间（数据目录与外部存储共用一个分区时合计）、把包写入各存储根下的 `full-backup/staging/`，`suRoots` 的内容经 su 的 `tar -x` 写入，写完在同一个 su 里用 `chown-tree --like <暂存目录>`（rootfs 用 `--context-like`：只补标签，属主保持包里记的）把属主与 SELinux 标签交还应用，任何一步失败都使导入失败，全部校验通过后把密钥库明文用另一个 Keystore 密钥封存放在 `full-backup/secrets.sealed`，最后写 `full-backup/journal.json`，这是提交点；此前取消、失败或进程被杀，下次启动删除暂存，原数据没有被动过。第二步在下一个进程的最开头（`Application.attachBaseContext`，早于任何存储、偏好文件与数据库的打开）：按日志把每个顶层子项依次“旧的移到 `old/`、暂存的移入”，每一步都可在被杀后重做；然后重新封存密钥库、删除日志，旧数据与暂存在后台删除，root 拥有而普通删除不掉的部分经 su 删除。外部存储暂时不可用时，那一部分留在日志里等下次启动。
- 执行期间应用其余部分不可操作：页面整体禁用并拦截返回，所有环境登记进导出闸门，会话与插件脚本一律拒绝发起；仍在运行的环境或会话使导出与导入直接失败并写出数量。长任务由前台服务保活。

## 应用同步

应用配置与 SSH 私钥可以同步到用户自己的存储。同步由界面上的操作手动触发；配置还可以按下文“自动同步”的规则在应用回到前台时自动上传。同步的内容：

- 应用配置：SSH 主机、配置方案、已安装插件的清单（插件标识、版本与启用状态，不含插件文件；启用状态只应用到本机已安装的插件，修复模式下不同步）、外观、语言等设置。
- SSH 私钥：单独存放，只在用户设置“同步口令”并打开私钥同步后才参与；每条记录密钥类型名（ECDSA P-384、Ed25519、RSA 4096 等），新类型随文件往返。

不同步环境本身（rootfs 与备份另有流程）、AI 密钥，以及同步自己的凭据（WebDAV 密码、Workers 令牌）。主机条目里本机产生的记录——连接后探测到的系统与上次连接时间——也不进同步文件；恢复时按主机 id 保留本机已有的这两项，条目的地址或端口变了则随旧值作废。主机条目引用的密钥 id 按本机密钥库核对，不存在的置空——私钥同步关闭或密钥未交换时引用会悬空。

同步文件由两个对象组成，三种传输方式只是存放它们的不同位置；读回的对象超过 8 MiB 按格式错误处理，不会整块读进内存：

- `config.json`：明文 JSON。顶层有 `format`（`zerotermux-sync`）与 `schema`（格式版本号）；`config` 段按小节组织（`sshHosts`、`runtimeProfiles`、`plugins`、`appearance`、`navigation`、`language`），小节缺省即不同步该项。读到无法识别的 `format` 或 `schema` 直接拒绝，无法识别的小节忽略，以后加内容不破坏旧版本。
- `keys.ztenc`：私钥列表的 JSON 明文，用同步口令派生的密钥做 AES-GCM 加密后装入一个同样带 `format`、`schema`、`kdf`、`iterations`、`salt`、`iv`、`data` 的 JSON 封套。KDF 用 PBKDF2-HMAC-SHA256（当前 210000 次迭代、16 字节盐），与 SSH 私钥口令保护同一套 JDK 自带算法，不引入新依赖；参数写在封套头部，以后可以调高迭代次数而不影响已写出的文件。GCM 同时负责完整性，口令错误与文件被改动报同一种失败。同步口令本身不保存、不上传，验证通过后才在本次应用进程内记住；WebDAV 密码与 Workers 令牌用 Android Keystore 封存（与私钥材料同一机制、不同别名），界面上只显示“已设置”。

同一个同步目标的所有设备共用一个同步口令。修改口令时，先用旧口令打开远端私钥文件，再用新口令立即重新加密并上传。其他设备随后也要改用新口令。从远端恢复时，口令不一致只会跳过私钥，主机、配置方案、插件、外观和语言仍会恢复。私钥恢复完成前，手动同步会先尝试取回远端私钥，避免把本机旧私钥上传。应用顺序上私钥先于主机配置落地，主机条目引用的同步密钥 id 此时已经可解析。

传输方式：

- **WebDAV**：标准的 MKCOL/GET/PUT 与 HTTP 基本认证，只走 https；http 只在本地测试服务器上由应用内部的开关放开，用户配置拒绝它。
- **SFTP**：复用 SSH 连接的认证流程（`ssh/` 包），含主机密钥确认、主密钥被拒后依次尝试用户其他密钥并把被接受者记为主机认证密钥的规则；文件放在用户指定的目录下，目录不存在时逐级创建。
- **Workers**：`tools/sync-worker/` 里的最小 Cloudflare Worker，以 Bearer 令牌认证，对两个对象提供 GET/HEAD/PUT，版本与修改时间放在响应头。缺 KV 绑定、缺令牌、令牌不对分别返回 `missing_kv_binding`、`missing_token` 与 401 `unauthorized`（错误同时带 `X-Sync-Error` 头，HEAD 响应不含正文时也能读取），应用映射成各自的失败文案。应用端只依赖这组接口契约，不绑定 Cloudflare，任何实现同样协议的服务都能用。部署有三种方式：
  - **Deploy to Cloudflare 按钮**：应用同步设置里选 Workers 时出现“部署到 Cloudflare”一行，点开即 Cloudflare 的部署页；同一链接也可以直接打开 `https://deploy.workers.cloudflare.com/?url=https://github.com/hanxinhao000/ZeroTermux-Next/tree/main/tools/sync-worker`。部署页把 `tools/sync-worker/` 子目录当作仓库根目录，按其中的 `wrangler.toml` 自动创建 KV 命名空间并绑定 `SYNC_KV`，并在部署时询问 Secret `SYNC_TOKEN` 的值：填一段长随机字符串（例如 `openssl rand -hex 32` 生成的），同一个值填入应用。仓库必须公开。
  - **控制台粘贴**：不需要 wrangler、npm 或构建：
    1. Cloudflare 控制台进入 Workers & Pages，点 Create，选 Hello World 模板并部署；
    2. 打开新建的 Worker，进入代码编辑器，删掉默认代码，粘贴 `worker.js` 全文，点 Deploy；
    3. 在 Storage & Databases 的 KV 里新建一个命名空间（名字随意，例如 SYNC_KV）；
    4. 回到 Worker 的 Settings → Bindings，添加 KV namespace 绑定：变量名必须是 `SYNC_KV`，命名空间选刚建的那个；
    5. 在 Worker 的 Settings → Variables and Secrets 里添加 Secret：名称 `SYNC_TOKEN`，值是一段长随机字符串，同时记下并填入应用；
    6. 复制 Worker 的地址（`https://<名字>.<子域>.workers.dev`），在应用同步设置里选 Workers，填地址与同一个令牌。
  - **wrangler**：在 `tools/sync-worker/` 目录执行 `wrangler deploy`（自动创建资源需要 Wrangler 4.45.0 以上），首次部署创建 KV 命名空间并把 ID 写回 `wrangler.toml`；`SYNC_TOKEN` 用 `wrangler secret put SYNC_TOKEN` 设置，值与上面相同。

冲突规则：同步是三方合并，不再比较修改时间。应用把上次完成交换时两边一致的内容按同步目标存为基准（`files/sync-baselines/` 下每个目标一个文件，文件名是目标标识的 SHA-256 摘要；目标标识由同步方式与定位信息组成：WebDAV 与 Workers 是地址，SFTP 是主机、端口、用户与目录，不含密码、令牌等凭据，地址与目录先规范化，大小写、默认端口与末尾斜杠不影响同一性；私钥只存每把的 id 与内容指纹，不存密钥本体）。只保留当前目标的基准：写入新目标的基准时删除其余目标的文件，没有基准文件的目标按首次同步处理（远端为空则上传，远端有内容按基准为空合并）；基准文件存在但读不出或内容损坏时，本次同步按本机步骤失败处理，不当作没有基准，损坏的文件也不会被后续写入覆盖。每次同步把本机、远端与该目标的基准逐项比较：只有一方相对基准有改动时该方生效；两边都改了且结果不同的条目成为冲突，由同步对话框逐项选择保留哪一边，全部选完才写入。删除对编辑按冲突处理，删除对未改动则静默生效。远端缺失的文件视为仍是基准的内容，不会被当成“远端删掉了一切”。同步方向由界面上的操作决定：“立即同步”按合并结果双向交换，“从远端恢复”总是让远端整体覆盖本机；任何一方要覆盖对方之前，确认框分别列出本机将接收与远端将接收的小节。每次要覆盖一方内容前，当前内容先存为同步前的版本（`files/sync-snapshots/`，每侧最多保留 5 份），设置页可把这些版本恢复到本机（不上传；版本内容损坏时恢复按本机失败处理，不会静默只恢复一部分）。写入一律是条件写入：应用把先前读到的版本标记（Workers 的版本号、WebDAV 的 ETag、SFTP 的内容哈希）随写入回传，远端在读与写之间被改动时写入被拒绝，本轮重读合并一次，再被拒绝则本次同步失败；无法提供版本标记的存储（如不返回 ETag 的 WebDAV）报不支持。SFTP 没有原生条件写入，用“写临时文件、复核目标哈希、再改名”近似，复核与改名之间仍有无法消除的极窄窗口。界面规则见 design.md。

自动同步由设置页的“自动上传配置”开关控制，默认关；关着时行为与只有手动同步时完全一样。规则：

- 只同步 `config.json`，私钥（`keys.ztenc`）始终手动。
- 触发条件是应用回到前台、距上次成功同步超过 24 小时、本机配置自上次同步后有改动，三条同时满足才运行一次；不在后台定时唤醒。失败与取消不算成功同步。
- 运行只在远端仍等于基准时上传本机改动，不弹确认框；远端相对基准有改动时不下载也不覆盖：合并无冲突记“远端有更新”，有冲突记“有冲突待处理”，都由用户决定下一步。
- 需要交互时（SFTP 首次指纹、密码、密钥口令、Workers 令牌无法读取等）不弹任何对话框，本次放弃，失败种类记为结果。

不采用：

- 私钥与配置放入同一个文件：配置是明文，私钥必须加密，分开后口令只保护需要保护的部分，配置也能在不设口令时照常同步。
- 用 Android Keystore 直接加密同步文件：Keystore 的密钥不可导出，换机或重装后旧文件无法解密；同步口令是用户自己记住的秘密，才是跨设备的钥匙。
- 全自动的后台同步：不定时唤醒，也不自动下载远端较新的内容；自动同步只覆盖“本机较新则上传”这一种情况，见上文。

## 外部访问（MCP 与远程访问）

`access/` 包保存外部访问的配置：权限模板（内置三个加用户模板）、MCP 服务（名称、路径段、权限、停用标记）与各自的访问令牌、远程访问的开关、端口、权限、证书来源与元数据、已配对浏览器。全部是本机数据，三个存储各用一个 SharedPreferences 文件：`access_templates`、`access_mcp`、`access_remote`。

密钥材料一律经 Android Keystore 封存（AES-GCM，机制与 SSH 私钥相同、别名不同）：MCP 访问令牌生成后只存封存副本，界面经 `tokenStatus` 只知道“已设置 / 未设置 / 打不开需重新生成”；远程证书私钥——上传的与自动生成的——同样封存。生成的证书用的是普通软件密钥对而非 Keystore 密钥：平台 TLS 握手无法用不可导出的 Keystore 密钥签名。已配对浏览器只存凭据的 SHA-256 摘要，配对凭据本身不落盘。

三个存储的读取区分“没有数据”和“数据损坏”：键不存在读作空配置；键存在但 JSON 解析失败、某个条目无法解码、令牌或私钥的 base64 解码失败，都经 `AccessStorageState.Damaged` 报告。损坏期间该文档的写入一律抛 `AccessStorageDamagedException` 拒绝，原始字节留在原地不被覆盖；界面据此显示“配置已损坏”，由 `clearDamagedTemplates` / `clearDamagedServices` / `clearDamagedSettings` / `clearDamagedConfig` 显式清除后重新设置。

这些配置一律不同步，理由：

- 访问令牌与配对凭据是这台设备对外服务的钥匙；同步到别的设备等于把钥匙复制出去，另一台设备上同样的令牌会被当成合法客户端。
- 已配对浏览器的凭据摘要与上次访问记录只对本机有意义，换机后浏览器本来就要重新配对。
- 上传证书的私钥封存在本机 Keystore 下，换机或重装后无法解密，随同步走只会带过去打不开的密文。
- 权限模板目前先不同步：模板引用按 id 解析，同步模板而服务仍引用本机 id 会让引用悬空；等模板与服务引用一起设计同步格式后再纳入。

## 本地网络服务

`server/` 包是外部访问的传输层：MCP 端点与远程网页访问共用同一套 HTTP/1.1 与 WebSocket（RFC 6455）收发，不引第三方网络库。`data/` 存协议编解码（`Http`、`WebSocket`）、监听与路由（`SocketListener`、`McpHttpRoute`、`RemoteHttpRoute`、终端 WebSocket 泵）与 `AccessServer` 编排；包根是状态类型（`AccessServerStatus`）与 MCP 协议处理器的接缝（`McpEndpointHandler`）。

两个监听按开关各自启停。MCP 走 HTTP：`/mcp/{段}` 对应一个服务，`Authorization: Bearer` 令牌认证，请求体与 `MCP-Protocol-Version`、`Mcp-Method`、`Mcp-Name` 头交给 `mcp/data` 的请求处理器，进度通知走 SSE。远程访问走 HTTPS：证书来自 `remote/data/RemoteTls`——自动生成与上传的私钥都是 `access` 存储里封存的 PKCS#8；请求先经 `server` 的 `RemoteHttpRoute` 分流——`/api/tools/{list,call}` 以远程访问条目的权限交给 MCP 处理器、`/api/events` 向已配对浏览器推 SSE 失效通知，其余交给 `remote/data/RemoteRequestHandler`（配对、静态资源与已删除路由的 404/405）；`/api/terminal/{会话}` 的 WebSocket 升级经 `RemoteBackend.attachTerminal` 接到 `terminal/` 的会话观察者扇出，非 `/api/` 请求由 `remote/data/RemoteAssets` 出 `assets/remote/` 的网页产物。

备份经同一传输层流式进出：MCP 的 `environments/export` 打包到独立暂存目录 `mcp-exports/` 后返回一次性下载凭据（在 `fileName` 字段给出），客户端以 `GET /mcp/backups/download`（远程访问已配对浏览器走 `GET /api/backups/download`）凭 `Authorization: Bearer <凭据>` 分块流式下载，连接层在完整 HTTP 响应的终止块写完并刷新后才删除文件，传输中断时有效期内可重试，未取走的文件 30 分钟后过期并在下次启动时清理残留。导入侧的 `POST /mcp/{段}/backups/upload`（远程访问走 `POST /api/backups/upload`）校验认证与 `Environments: Manage` 权限后，以 `application/octet-stream` 和固定长度流式写入 `mcp-uploads/`（上限 8 GiB 并先检查剩余空间，传输期间按空闲期限续期；大请求被拒绝时直接回复并关闭连接，不被匿名排空覆盖状态码），返回 `201` 与不透明的 `mcp-upload:<凭据>` 交给 `environments/import`；转交进 `picked-backups/` 时在 `PickedBackups` 的同一互斥锁下保护至环境记录或安装认领建立，部分上传立即删除，未认领的上传 30 分钟后过期并随重启清理。

MCP 绑定局域网地址加上回环地址 `127.0.0.1` 与 `::1`（设备支持 IPv6 回环时）。回环始终绑定，没有网络时 MCP 也照常运行，不报 `NoNetwork`：本机客户端（终端里的 AI 客户端、手机上的其他应用）不经过网络就能连接，局域网地址只是额外的入口。远程访问只绑定局域网地址，它的 HTTPS 网页面向其他设备，没有局域网时保持关闭并以 `NoNetwork` 报告。`LanAddresses` 合并两个来源：ConnectivityManager 里 Wi-Fi 与以太网网络的链路地址（含没有互联网的 Wi-Fi），以及接口名属于 LAN 前缀（wlan、ap、p2p、rndis、usb、bt-pan、eth、enx 等）的站点本地 IPv4——后者覆盖设备自己开热点、ConnectivityManager 不列为网络的情形；蜂窝、VPN、隧道、虚拟与回环接口一律不取。回环地址是 `AccessServer` 的常量，不经过 `LanAddresses`。ConnectivityManager 的网络回调触发 `AccessServer.reconcile` 重读地址集重绑。重绑只换掉地址变化的套接字：仍在集合里的地址保留监听与它上面的连接，离开集合的地址关闭套接字与其上的连接，端口或 TLS 变化才整体重建。所以局域网切换不会断开 MCP 的回环连接，远程访问的地址未变时也不断开。每个监听在每个地址上各开一个 `ServerSocket`，每连接一个协程、keep-alive 复用；并发连接上限 64，HTTP 读超时 120 秒，请求行、头与体分别有上限，超限回 414/431/413。

只要任一监听启用，`app/AccessServerService`（`specialUse` 前台服务）就常驻，通知列出启用中的服务与“停止”动作；停止把两个开关都关掉，监听随即关闭全部连接。`app/AccessServers` 是组合根：`MainActivity` 启动时调用 `ensureStarted`，让服务在进程被杀后随下次启动恢复。`AccessServer.status` 是给设置页的状态流，每个监听一条 `AccessListenerStatus`：`enabled` 是开关状态，`running` 表示正在接受连接，`port` 与 `addresses` 是配置端口和当前绑定的地址（远程访问为局域网地址，MCP 另含回环地址），`connectedClients` 是存活连接数（按连接计，MCP 调用方与网页浏览器都不带可报告的身份），`lastConnectedAt` 是最近一次接受连接的 epoch 毫秒，`error` 只在启用中却无法运行时非空，取值 `NoNetwork`（远程访问没有可用的局域网）、`BindFailed`（所有候选地址拒绝绑定）、`NoCertificate`（远程访问缺证书或私钥）、`AcceptFailed`（绑定后接受循环死亡）。

应用侧接口在 `app/` 包实现：`AppRemoteBackend` 把 `RemoteBackend` 接到环境后端快照与 `SessionHost` 的观察者扇出（`RemoteSessionObserver` 只做 remote 类型与终端类型的映射）；`AppMcpEndpointHandler` 把 `McpEndpointCall`/`McpEndpointReply` 对接 `mcp/data/McpRequestHandler`。接口规格见 [remote-access.md](remote-access.md)。

## 下载站与清单

- 应用只从下载站获取可下载的内容。插件和 rootfs 列在同一个清单 `catalog.json` 里，附签名 `catalog.json.sig`：一个清单、一个签名、一套下载与校验代码，应用和下载站都更简单。
- 下载站有两个内容一致的地址。地址不写入仓库，构建时由维护者通过 Gradle 属性或环境变量提供；没有配置的构建不能下载，也不显示下载入口。路径即文件，支持按范围请求（HTTP 206）；下载站上不使用 `README.md` 这个文件名（站点会把它当作页面）。刷新清单时同时请求两个站，采用先得到且签名有效的结果；大文件的分段可同时从两个站取，失败的段换站重试。
- 签名：对 `catalog.json` 原始字节做 ECDSA P-384 / SHA-384 签名，DER 编码后 Base64。验签公钥必须位于 secp384r1 曲线，按曲线参数核对而不只看算法名；不再兼容 P-256。验签公钥与下载站地址一样不写入仓库，构建时经 Gradle 属性 `catalogPublicKey` 或环境变量 `ZT_CATALOG_PUBLIC_KEY` 注入；配了下载站而没配公钥的构建直接失败。应用先验签再解析。
- 清单格式：顶层 `schema`、`generatedAt`（Unix 秒，必填）、`items`。每项有 `kind`（`plugin`、`rootfs` 或 `bootstrap`）、`id`、`origin`（`official` 或 `community`）、`version`、`url`（站内相对路径，不以 `/` 开头；或完整的 https 地址）、`sha256`、`size`，大于 16 MiB 的文件另有 `chunks`（`chunkSize` 为块字节数，`sha256` 按顺序列出每块的 SHA256）。插件项带完整的 `manifest`、`developerVerified`、`installs`；rootfs 项带 `name`、`summary`、`distribution`、`release`、`arch`、`format`（`zerotermux-backup`、`zerotermux-rootfs`、`rootfs-tar`）、`compression`（`zst`、`xz`、`gz`、`bz2`、`none`）、`installedSize`，可选 `recommended`（布尔，至多一项为真）：首次使用卡片推荐它，名称与下载量取自清单；没有该字段就没有推荐块。社区项另有分享者 `sharedBy` 和发布时间 `publishedAt`（Unix 秒）。任一项可用 `runtimes` 声明支持的运行后端（`proot`、`chroot-ng` 等），没有声明就是都支持：rootfs 项创建和更改运行方式时只能选声明过的后端，插件项只能安装到声明过的后端上的环境。分享者最清楚自己的包在哪些后端上测过，不写则不加限制。rootfs 项的 `name`、`summary` 是同时含 `en` 与 `zh` 的对象；插件的 `manifest` 按 plugin.json 的规则，`en` 必填、其余语言标签不限。bootstrap 项只带公共下载字段，不进任何列表页；它是 Termux 初始文件包的下载坐标，`url`、`sha256`、`size`、`chunks` 与 `upstream/termux-bootstrap.json` 的锁定值一致——下载按清单条目校验，解压前仍以登记文件的 sha256 为验收依据。
- 回滚保护：只采用 `generatedAt` 不早于本机已接受过的最新值的清单；这个基准随缓存记录保存在本机，缓存本身丢失也不丢。缺 `generatedAt`、它不是非负整数、或超前本机时钟一天以上的清单整体拒绝，较旧的清单在竞速中按失败处理。
- 社区分享沿用原版 ZeroTermux 的传统：用户把包上传到下载站，维护者审核后收录。官方 rootfs 由下载站的生成工具按上游同步流程取得、校验后写入清单；应用不在运行时读取 images.linuxcontainers.org，列表不会因为第三方页面改版而出错。
- 清单缓存在本机；联网失败时如实告诉用户无法连接，显示缓存时标明缓存时间。
- 清单由维护者生成并签名，签名私钥只在维护者手里；生成与签名的工具不在本仓库。
- 下载器由插件包、rootfs、Termux 初始文件包与以后需要下载的功能共用：小于 4 MB 单个连接；更大的按范围分段，从 8 个连接起步，总速度仍上升超过 10% 就增加，最多 24 个。
- 针对信号弱、频繁断开、网络切换和需要网页登录的公共网络：
  - 断点精确到字节，分段进度每 256 KB 或 2 秒写入本机；
  - 10 秒内无法建立连接或 20 秒没有数据，就断开重连这一段；
  - 临时错误按递增间隔重试（1 秒起，最多 30 秒，带随机抖动），在两个站之间轮换，持续 5 分钟没有进展才停止并说明原因，用户可以继续；
  - 没有网络时暂停，恢复后自动继续，网络类型切换时立即重连；
  - 收尾阶段把剩余字节最多的一段对半切开，后半段交给空闲连接；
  - 每个响应都核对状态码、`Content-Range` 与请求一致且内容不是网页，不一致就当作失败，绝不写入文件；
  - 有 `chunks` 时每完成一块就校验，仅重新下载校验不通过的块，最后仍校验整个文件和 `size`；
  - 大文件在带通知的前台服务里下载，切到后台不中断。
- 环境安装（rootfs 与 Termux 初始文件包的获取、解包）可随时取消：已下载的分段保留，重新开始时续传，离线暂停超过 30 分钟自动停止，避免前台服务一直占用；从导入文件安装的初始文件包没有下载阶段，拷贝进环境目录完成前被打断的安装续跑时改从下载站取回，解包中断后重新开始。rootfs 目录要等首次配置写完 `.rootfs-ready` 标记才算安装完成，Termux 的 home 与 tcache 在前缀写入磁盘前创建，会话不会连上配置了一半的系统。
- 两种安装的进度与结果都记在文件里：失败写 `.install-failed`（原因与所处步骤），进行中写 `.installing`（当前步骤）。进程重启后，写了 `.install-failed` 的安装读作失败，等用户重试，不会自动续跑；只剩 `.installing` 的是被打断的安装，正常启动时自动续跑并显示为安装中；修复模式启动不续跑，读作被打断，等退出修复模式后的正常启动再续；rootfs 环境在文件装完前不能启动，启动也不顺带安装。
- rootfs 包解包到暂存目录、全部写完才改名为环境的 rootfs：条目路径不得越出包根（含符号链接父目录），绝对路径拒绝，反斜杠按普通文件名字符处理（systemd 单元名里的 `\x2d` 转义即此类）；设备节点与 FIFO 直接跳过；符号链接按容器内路径语义解析：绝对目标映射到包内对应路径，相对目标从链接所在目录解析且 ".." 不越过包根，存储为相对链接；硬链接成员在 /data 上无法创建（SELinux 拒绝 link），解包按 PRoot `--link2symlink` 的落盘格式写：组内每个名字是指向同目录 `.l2s.<名字><四位序号>` 间接链接的符号链接，间接链接指向带链接数后缀的数据文件 `.l2s.<名字><序号>.<计数>`（计数为组内名字数），链接文本是最终 rootfs 规范路径下的绝对宿主路径——暂存目录改名后依然有效，PRoot 运行时原生识别，chroot-ng 的 `-l` 也读取这套格式；属主与权限记入清单时以 `.l2s.` 数据文件的路径为准；解压文件总量有上限；包损坏（含头部损坏）按不可恢复失败处理并写入失败标记，不自动重试。
- rootfs 首次配置（解包收尾、写 `.rootfs-ready` 之前，与 resolv.conf、hosts 同一处）还按发行版身份补几样 guest 侧文件。`/etc/group` 末尾追加应用进程在 Android 侧实际所属各 gid 的 `aid_<组名>:x:<gid>:root,aid_<用户名>` 行——gid 与组名安装时经 JNI 从应用进程读出（getgid 加 getgroups），不写死，与 proot-distro 的 register_android_ids 同一做法；guest 里 `id`、`groups` 与登录脚本能把 3003、9997 这类 Android gid 解析出名字，不再报 cannot find name for group ID。已存在的行跳过，重试幂等；`/etc/group` 缺失就不动，是符号链接则按 resolv.conf 的方式换成实体文件。Arch 系发行版（os-release 的 `arch`、`archarm` 都归入 Arch）的 pacman.conf 把 `DisableSandboxFilesystem`、`DisableSandboxSyscalls` 解开注释，没有这两行就补进 `[options]` 下：PRoot 下 setuid 到 alpm 用户做不了，Landlock 沙箱不可用，不关掉 pacman 直接拒绝工作。keyring 为空装不了包，但 pacman-key 只能在 guest 里跑，所以 Arch 环境首次会话把登录 shell 包装成一次性初始化：`pacman-key --init && pacman-key --populate` 成功后落 `var/lib/pacman/keyring-init` 标记再 exec 真正的登录 shell；标记不在就每次启动先初始化（失败不留标记、下次重试），不每次都跑。三种 rootfs 运行方式共用同一段包装，chroot 下同样需要初始化 keyring。

不采用：插件和 rootfs 各用一个清单（两份几乎相同的格式和代码）；应用直接读取 images.linuxcontainers.org（依赖第三方页面结构，也列不出原版的 rootfs 包）。

## 插件

- 一个插件是一个 `.ztplugin` 文件（zip），根目录有清单 `plugin.json`，其余是脚本、数据文件和翻译。清单写明标识、名称、版本、开发者、许可证、源码地址、反馈地址、最低应用版本、适用的系统（os-release 的 ID/ID_LIKE 词）、运行前提（root 身份、所需命令）、用到的扩展点、需要的执行能力（联网、修改环境中的文件、后台运行）和多语言文案（英文必填，语言标签不限）。
- 插件不含 Android 代码，应用不加载插件代码。插件的行为全部由在环境里以用户身份运行的脚本完成，经运行引擎启动，权限与用户在终端里运行命令相同。这样避开动态加载代码的安全问题和应用商店政策，插件作者只需会写 shell 或 Python，也能直接用环境里的软件包。唯一的例外是终端输入输出的 JS 拦截（见下一条）：脚本在应用自带的解释器里运行，不是 Android 代码，也碰不到 Android 接口，属于应用商店政策对解释器代码的例外。
- JS 拦截：`session.input@1` 与 `session.output@1` 每个按键、每块输出都要经过拦截，环境内程序往返一次的 95 分位实测为按键 30–48 毫秒、输出 51–73 毫秒，超过顺手打字的 16 毫秒，所以这两个区域另由应用内的 JavaScript 引擎处理（清单写法见 [plugins.md](plugins.md) 的“JS 拦截”）。引擎是 QuickJS-ng，由 `tools/upstream.py` 从固定提交用 NDK 编译成 `libztjs.so`（只 arm64-v8a，不编译 quickjs-libc），在 `android:isolatedProcess` 的服务 `JsEngineService`（进程 `:js`）里运行：进程没有任何权限，读不到应用文件，只经 Messenger 与应用交换调用（`plugins/data/js/`）。应用读出脚本文件交给引擎，每个脚本有自己的运行时与线程，一个脚本跑满期限只拖慢它自己；运行时限内存 16 MiB、栈 256 KiB，每次调用由中断处理器按期限结束；超时、异常、引擎崩溃都按该环放行原样处理并计入熔断。有启用的插件用到 JS 拦截时应用才绑定这个服务，没有时解除绑定；引擎进程崩溃后系统重启服务，应用重新加载脚本，其间的数据原样通过。用到引擎的插件限定与 GPL-3.0 兼容的许可证，安装时校验：脚本经应用内的绑定调用宿主，与应用构成同一个程序。
- 插件只能往固定的扩展点填内容，由应用用自己的组件显示，所以插件内容与原生界面一致，终端不会因为装了插件变挤：

| 扩展点 | 插件提供 | 应用如何显示 |
| --- | --- | --- |
| 终端配色 | 配色数据 | 设置里的配色选项，用户选一套 |
| 扩展按键 | 按键布局数据 | 扩展按键的布局选项，用户选一套 |
| 终端操作 | 名称和脚本，可带一个面板 | “更多”菜单里的一项 |
| 环境操作 | 名称和脚本，可带一个面板 | 环境详情“插件”分组里的一行 |
| 面板 | 表单或列表的结构（JSON），数据由脚本提供 | 底部面板或页面 |
| 环境信息行 | 返回一行文字的脚本 | 环境详情里的一行 |
| 运行方式 | 创建、启动、停止、查状态四个脚本 | 新的环境类型 |
| 后台任务 | 脚本和计划 | 插件详情里的状态，可停止 |

- 终端顶栏不开放给插件。
- 脚本协议第 2 版：应用把请求（协议版本、界面语言、种类、环境的 os-release 与运行方式、填写的值）作为一个 JSON 对象写入标准输入，同时以 `ZT_*` 环境变量给出同样的信息；`run: "session"` 的贡献改为把请求写进 `ZT_REQUEST` 指向的临时文件，在环境里新开一个终端会话运行脚本（会话标题取贡献标题，会话结束标明退出码，请求文件随后删除）。标准输出是 JSON Lines：每行一个 JSON 对象，含 `ok` 的那行是最终回应、必须是最后一行，其余是 `progress`/`status`/`open` 事件；应答与事件可出现在任何 `kind` 的调用里，`runtime.start` 与 `service.start` 的应答之后脚本继续运行、后续行只按事件处理。用户触发的贡献声明 `run`：`background`（缺省）由应用级操作登记持有，关页面不中断、可取消（SIGTERM 后 10 秒 SIGKILL，记“已取消”；应用被杀下次启动记“已中断”），没有时间上限；`session` 在终端会话里跑。其余调用的超时不变（信息行 10 秒、`panel.load` 30 秒，运行方式与后台任务由调用方定），输出上限 256 KB、标准错误留末尾 64 KB，超过就终止并如实报告。失败时显示脚本自己声明的错误文字，否则由界面按失败种类显示自己的文案。
- 脚本会话能否在某环境发起由运行时决定，统一在 `PluginRuntime.scriptSpec` 一处把关：备份导出进行期间任何运行时的脚本调用一律拒绝——写入会落进 tar 正在遍历的目录树；chroot（ruri）环境只在运行中接受插件脚本会话——它的挂载落在全局 mount-master 命名空间，由环境自身的生命周期统一卸载，未运行或属主还原未完成时发起的会话没有卸载方，一律拒绝（会话型 `run: "session"` 贡献除外：它先登记终端会话、环境随即进入运行，与终端同规则，Ready 环境可用）；其余运行时的脚本会话不受环境状态限制。
- 安装包检查：条目路径不得越出包根目录，不得含符号链接，条目数与解压后大小有上限，清单引用的文件必须存在。清单引用的配色、按键布局与面板结构文件还按各自格式逐项校验，任何一个不合格整包拒装，拒绝原因带文件路径与问题种类。版本装在 `<插件>/<版本>`，先解到暂存目录再整体改名；`current` 与 `previous` 两个文本文件记录当前与上一个版本，新版确认可用前保留旧版，便于回退。
- 每个环境（rootfs 与 Termux）都绑定脚本助手库 `zt.sh`，`ZT_PLUGIN_LIB` 指向它；插件脚本 `. "$ZT_PLUGIN_LIB"` 后可用 JSON 转义与进度、状态、回应输出助手，函数表见 doc/plugins.md。数据层另给出“插件是否含脚本类贡献”，界面据此决定是否显示脚本相关的说明。
- 插件包有两个来源：清单条目与用户手选的 `.ztplugin` 文件，进入同一个检查与确认页，确认前不算已安装。清单安装先经共享下载器取回文件（站内相对路径从全部站点分段下载，完整 https 地址只取其主机），按 `sha256` 与 `chunks` 校验后才打开确认页；进度可见、可取消，失败按原因分别说明（无法连接、校验不符、空间不足、停滞、其他）。
- 更新走同一下载与确认流程：已装版本旧于清单版本时详情页显示可更新，确认页先列出新版本新增的扩展点与执行能力，用户不同意就留在旧版本。清单条目的 `runtimes` 限定插件能安装到哪些运行后端；只含数据文件（配色、按键布局）的插件不需要脚本宿主，在任何后端上都可用。
- 安装完成后，应用去掉版本目录里所有文件的写权限，并按内容记录校验值；之后每次启动核对，与记录不一致的插件停用，详情页说明原因，重新安装后恢复。chroot-ng 把插件目录只读挂载；PRoot 没有只读绑定，环境默认的假根会让权限检查按 root 通过，去掉的写权限位无法阻止写入，改动由启动时的完整性核对发现并停用；清单损坏到无法解析时插件同样停用并说明，不会滞留在列表之外；旧版应用安装的 schema 1 插件不再解析，保留在列表中、停用并提示需要更新。Termux 环境不更换根目录，插件脚本能读写应用的全部数据（校验记录也在其中），详情页对能在 Termux 环境运行的插件如实写明。
- 详情页的“影响范围”由清单生成，并注明由开发者声明、插件以用户身份在环境中运行：界面一侧只能通过扩展点起作用，所以声明与实际一致；执行一侧不做沙箱，如实写明。
- 修复模式不加载插件、不恢复未完成的安装，也不自动启动环境、插件运行方式、MCP 与远程访问服务，不同步，不检查应用更新；退出后插件按原状恢复，未完成的安装在下一次正常启动时续跑。要长期停用全部插件是修复页上单独的明确操作。
- 自动进入修复模式的判定：进入插件相关操作（拦截链、布局、界面渲染、读取插件、程序消息）与启动阶段之前，写入一个带插件标识的“进行中”标记，正常结束时清除。标记存放在应用文件目录的 `crash-guard/` 下，是一个内存映射的小文件，写入落在内核页缓存里，进程以任何方式死亡（未捕获异常、无响应被系统结束、原生崩溃、系统强制结束）都保留。下次启动时读取残留标记，记为一次异常退出；连续两次即进入修复模式，并把两次的标记与涉及的插件记入修复页。正常退出打断连续计数；离开修复模式时清除这份记录。

不采用：

- 插件携带 Android 代码：能做任何事，但安全和政策风险大，声明也无法与实际对应。
- WebView 页面：样式、无障碍、深色模式、中文断行都要插件作者自己处理。
- 用系统 WebView 的 JavaScriptSandbox 代替自带的 JS 引擎：不占体积，但能否使用取决于设备上 WebView 的版本与实现，调用只能异步，终端热路径要的是同步改写。
- 只有脚本、没有面板：需要设置项的插件只能让用户改配置文件。

## Termux 文件转交

官方 Termux 插件（termux-api、Boot、Widget、Tasker、Styling）是独立 APK，用我们的签名，但与主程序不共用 uid（不加 `sharedUserId`），运行在环境之外，看不到环境里的文件。所有文件访问经主程序转交，代码在 `environment/data/TermuxFileBroker.kt`、`GuestPathLookup.kt`，插件一侧的契约见 `upstream/patches/termux-shared/ZeroTermuxFiles.java`。

- 环境里 `termux-api` 的请求经 am socket（`TermuxAmSocketServer`）进入主程序，主程序按调用者所在环境（不是默认环境）解析请求中的路径参数：`/data/data/com.termux/files` 指向该环境目录，`/data/data/com.termux/cache` 指向它的 `tcache`；相对路径按工作目录（默认 `home`）；符号链接逐段解析，绝对目标须是上述伪根，否则按链接指向环境外拒绝；`..` 越过环境根拒绝。解析失败时按官方对应的 FileUtils 报错拒绝（`ERROR: ...`）：读取不到是“not found”，越界与不可读是“not readable”，写入的上级目录不存在是“file parent directory not found”。
- 通过后，该 extra 换成 `FileProvider` 的 content URI，只授权给目标插件包（须与主程序签名一致，否则拒绝），读或写按表（`TermuxFileTable`）决定，并附一个租约令牌（`dev.zerotermux.FILE_LEASE`）。同时附上命令里原样写的路径，键为 `dev.zerotermux.FILE_PATH.<extra>`（如 `dev.zerotermux.FILE_PATH.file`，`ZeroTermuxFiles.originalPath` 读取）：插件的输出只回显这个路径，与官方打印用户给的路径一致，不显示 content URI。插件用 `ZeroTermuxFiles.openForRead/openForWrite` 打开文件后发送 `dev.zerotermux.action.FILE_RELEASE`，主程序收回授权；插件一直不报告时 60 秒后到期收回。
- 转交的方法与 extra：写入 `CameraPhoto`、`StorageGet`、`MicRecorder` 的 `file`，`Download` 的 `path`；读取 `Share`、`Wallpaper`、`MediaPlayer` 的 `file`。`MediaScanner` 的 `paths` 不在表中：扫描器只接受路径，无法换成 content URI。`Download` 的系统下载管理器只写 file URI，插件要先下载到缓存再复制进授权的 URI。
- 命令的套接字：环境里的 `termux-api` 客户端建两个套接字（`socket_input`、`socket_output`，抽象名或环境内的套接字文件）并监听，经 `am broadcast` 把地址交给 Termux:API。客户端运行在主程序的 uid 下，插件不共用 uid，系统拒绝插件连接（`avc: denied { connectto }`），所以由主程序转交（`TermuxApiSocketBroker`）：am socket 收到发往自家插件的、带 `socket_output` 的命令时登记一份租约，给广播补一个 `dev.zerotermux.API_SOCKET_LEASE`；插件绑定 `PluginApiSocketService`（签名权限 `dev.zerotermux.permission.PLUGIN_FILES`），凭租约请求，主程序此时才连上客户端的套接字，把已连接的描述符经 Binder 交给插件，插件直接读写。输入套接字也在插件要用时才连（过早连上会让客户端开始转发终端输入）。租约只给被寻址的包用，每个套接字只交一次，插件用完发 RELEASE 结束；没人结束的租约在一小时后、下一次登记时清掉。主程序一侧交出描述符后立即关掉自己那一份，客户端才能在插件关闭后读到输出结束；只有要发送描述符（`termux-usb`）时才保留输出连接，由主程序代发。比较过另一种做法（主程序在两端之间转发字节）：描述符传递没有被 SELinux 拒绝，不需要转发，所以只实现描述符传递。
- 需要前台的请求：插件与主程序不共用 uid，命令到达时插件是后台应用，系统因此拒绝它用相机、麦克风、定位、读剪贴板和启动 Activity（对话框、选择器、分享面板、指纹提示、NFC、权限请求）。主程序此时在前台，对表 `TermuxApiForeground` 里的方法（照官方 Termux:API 接收器逐个列出：打开相机、录音、定位、剪贴板、启动 Activity 或申请运行时权限的那些）不发广播，改为启动插件里透明、无界面、不进最近任务的 `ForegroundRelayActivity`（签名权限保护）；它获得焦点后把同一个请求发给插件自己的接收器，请求结束（`ResultReturner` 收尾）时 `finish()`，五分钟仍未结束也会关掉，不会把透明窗口留在屏幕上。其余方法照旧走广播。没有套接字租约的命令不转。
- 目录提供者 `content://dev.zerotermux.pluginfiles/<key>` 只读地列出与读取默认环境的脚本目录：`shortcuts`（`~/.shortcuts`）、`shortcut-tasks`（`~/.shortcuts/tasks`）、`tasker`（`~/.termux/tasker`）、`boot`（`~/.termux/boot`）、`dynamic-shortcuts`（`~/.termux/widget/dynamic_shortcuts`），以及设置文件 `config`（`~/.termux`）与 `config-xdg`（`~/.config/termux`）；后两者只提供 `termux.properties`、`termux.float.properties`、`colors.properties`、`font.ttf` 四个名字（Float 读窗口设置、颜色与字体，Tasker 读 `allow-external-apps`），其余文件不列出、不打开。只列普通文件，名字不得含路径分隔符，符号链接指向环境外的不列出、不打开。权限为签名级 `dev.zerotermux.permission.PLUGIN_FILES`，未签名的调用者拿不到。
- 默认 Termux 环境是最近一次打开过会话的 Termux 环境，没有设置项。没有这样的环境时，插件的目录请求得到空列表，开机脚本不运行。
- 开机：由 Boot 插件做，主程序没有开机入口。插件在系统开机完成后（此时允许它启动前台服务）经上面的提供者列出 `~/.termux/boot/`，按文件名排序，对每个脚本向终端服务发后台 `service_execute`（数据为 `dev.zerotermux.file:<伪路径>`），与官方 Termux:Boot 的做法一致；官方 Boot 会补上读与执行权限，这里插件读不到环境里的文件，脚本需自己有执行权限。
- 授权只在一次调用内有效，不写入任何持久设置。租约计时器在内存中：主程序进程若在租约到期前死亡，本代码不会收回这段授权，需要在真机上核实系统是否收回。

## 终端配置

Termux 环境的终端配置以文件为准，没有导入动作：`~/.termux/termux.properties` 与 `colors.properties` 在会话启动与 `termux-reload-settings` 时读取，读取规则见下一节“Termux 属性文件”。只有文件里明确写了的键才生效，其余保持应用自身的设计：没有文件，或文件没写某个键，界面与行为和没有这个文件时完全一样，官方的默认值不会自动套用。本节是按键与输入项的行为。

- `termux.properties` 写了 `extra-keys` 时，按 termux-app e61a5be 的 `ExtraKeysInfo` 解析：JSON 数组的数组，元素是按键名字符串或 `{key|macro, display, popup}` 对象；按键名先过别名表（ESCAPE、PAGEUP 等），宏按空格切分，显示文字按 `extra-keys-style` 取、`display` 可覆盖。弹出键在按键上向上滑动时发送，宏按顺序发送，CTRL/ALT/SHIFT/FN 在宏里作用于其后的键，单独点按修饰键武装下一个键、长按锁定。KEYBOARD、DRAWER（打开会话列表）、PASTE 执行应用里对应的动作；SCROLL 暂不执行。`extra-keys-text-all-caps` 与 `terminal-toolbar-height` 写了才生效。没写 `extra-keys`，或写的值 Termux 也读不了时，用应用自己的按键行。插件的按键行叠在文件之上（见下）。
- 输入项同样只在写了时生效：`back-key=escape` 时返回键发送 Escape 而不离开页面；`volume-keys=virtual` 时按住音量下键相当于 Ctrl（外接全键盘的音量键不拦截），没写 `volume-keys` 时音量键保持系统行为。`shortcut.create-session`、`shortcut.next-session`、`shortcut.previous-session` 只在文件写了对应键时生效（按住 Ctrl 加该字符），`disable-hardware-keyboard-shortcuts=true` 时关闭；官方 App 的 Ctrl+Alt 内置快捷键属于 Termux 应用界面，不做。不做：音量上键的 Fn 组合、`enforce-char-based-input`、`ctrl-space-workaround`、`soft-keyboard-toggle-behaviour`、`hide-soft-keyboard-on-startup`、SCROLL、`shortcut.rename-session` 与 Ctrl+Alt+r、Ctrl+Alt+u，它们属于 Termux 应用界面，不在对齐范围内。
- `colors.properties` 读 `foreground`、`background`、`cursor`、`color0`–`color15`，颜色写法同 Termux（`#rgb` 到 `#rrrrggggbbbb`、`rgb:r/g/b`）。文件没写的颜色项用当前生效配色补齐。`cursor`（termlib 用文字颜色画光标）与 `color16`–`color255` 列为不支持；`color256` 起、未知属性与坏颜色值按格式错误处理。
- 插件应用的按键行（协议的 `apply.extraKeys`，脚本里的 `zt_apply extraKeys=`，schema 2 的冻结字段，语义不变）在用户于确认框同意后成为按键行的覆盖层，叠在文件的 `extra-keys` 之上，与插件选中的按键布局同一层：后一次应用或选择替换前一次，选回默认布局结束它。它不再是一个可选择的内置布局；旧版“加载终端配置文件”存下的数据（`builtin/termux-config` 及其按键行）在升级后第一次启动时删除，之后没有读取它的代码。

## Termux 属性文件

Termux 环境的 `~/.termux/termux.properties` 与官方 Termux 一致：文件为准，会话启动与 `termux-reload-settings` 时实时读取，不缓存。对齐的官方版本是 termux-app 固定提交 `e61a5be`（0.119 系）的 `TermuxPropertyConstants` 与 `TermuxSharedProperties`。

- 结果类型 `TermuxProperties` 在 `runtime/TermuxProperties.kt`（纯数据，页面可直接用），含 32 个键的有效值；读文件是 `runtime/data/TermuxPropertiesFile.kt` 的 `readTermuxProperties(homeDir, prefixDir)`，按环境 id 读用 `environment/data/TermuxEnvironmentProperties.kt`（放在 `runtime` 是因为 `terminal`、`files`、`environment` 都要用它），按顺序找 `~/.termux/termux.properties`、`~/.config/termux/termux.properties`，只认不跟随链接的普通文件，第一个可读的生效；两个都没有或无法解析时全部取默认值。
- 取值规则照官方：布尔与枚举不分大小写，非 `true`/`false` 或不在枚举内取默认值；整数与小数不去空白（`Properties` 保留行尾空白，`5 ` 因此是非法值），无法解析或越界取默认值，不夹取边界：`terminal-cursor-blink-rate` 为 0 或 100 到 2000，`terminal-margin-horizontal`、`terminal-margin-vertical` 为 0 到 100，`terminal-transcript-rows` 为 100 到 50000，`terminal-toolbar-height` 为 0.4 到 3，`delete-tmpdir-files-older-than-x-days-on-exit` 为 -1 到 100000；`extra-keys`、`extra-keys-style` 为空取默认值，原文交给按键组件解析；`shortcut.*` 须为 `Ctrl+<一个字符>`，否则为未设；`default-working-directory` 须是存在且可读的目录（路径是环境内的路径，按绑定映射到宿主目录检查），否则取 Termux 的 home；已弃用的 `use-black-ui` 只在没有 `night-mode` 时转为它。
- `explicitKeys` 记录文件里真正写了的键：应用设置里同名的项只在这些键上让位于文件，没写的键仍用应用设置。解析器本身只给出文件的有效值，不读写应用设置。
- 示例文件由初始文件包的 profile.d 脚本在首次登录时复制到 `~/.termux/termux.properties`，应用不复制。

## Termux 存储链接

`termux-setup-storage` 在 Termux 环境里重建 `~/storage`，行为照官方 `TermuxInstaller.setupStorageSymlinks`（termux-app 固定提交 `e61a5be`）：先清空 `~/storage`，再建 `shared`（共享存储根）、`documents`、`downloads`、`dcim`、`pictures`、`music`、`movies`、`podcasts`、`audiobooks`（Android 10 起）以及每个应用专属目录的 `external-N`（`Android/data/<包名>/files`）与 `media-N`（`Android/media/<包名>`）；没有挂载的卷不建链接但保留编号。链接目标是手机上的真实路径，Termux 环境不换根，在会话里直接可读写。

- 清空时不跟随符号链接：旧的 `shared` 指向手机的真实存储，递归删除顺着它走会清掉用户的文件；`~/storage` 本身是文件或链接时先替换成目录。逻辑在 `environment/data/TermuxStorage.kt`，纯函数 `termuxStorageLinks` 给出链接表，`setupTermuxStorage` 执行并返回成败，失败只写日志，不弹文字，脚本自己打印结果。
- 权限与文件管理、权限页共用同一个入口：没有“所有文件访问权限”（Android 11 起）时，前台应用把用户带到同一个系统授权页（`requestPermission(AppPermission.Storage)`），回到应用后已授权就建链接，没授权就放弃本次请求，与官方一致。请求经 `TermuxStorageRequests.request(环境 id)` 提交，由 `app/TermuxStorageHost.kt` 处理；`reload_style` 接收器（`storage` extra）只需调用它。已授权时不打开系统页，直接建链接。
- 已存在 `~/storage` 时的 y/n 提问由 termux-tools 的脚本自己处理，应用不重复提问。

## Termux 样式文件与重新加载

`termux-reload-settings`、Termux:Styling 与 `termux-setup-storage` 都发 `dev.zerotermux.app.reload_style`（官方 `com.termux.app.reload_style` 把包名前缀换成我们的；extra 同名），`terminal/data/TermuxReloadReceiver.kt` 接收，对齐官方 `TermuxActivity` 的接收器（termux-app 固定提交 `e61a5be`）。

- extra 为 `storage`（或动作 `dev.zerotermux.app.request_storage_permissions`）时请求建 `~/storage`，见“Termux 存储链接”；其他任何 extra（含 `colors`、`font`）与没有 extra 一样，都是重新读取样式文件。接收器不导出：发送方是环境里的进程（应用自己的 uid 或 root）和共用 uid 的配套插件，别的应用没有理由让本应用弹出授权页。
- 外部广播没有环境信息，作用于“最近一次有终端活动的 Termux 环境”，都没有活动记录时取最早创建的 Termux 环境；没有 Termux 环境时不处理。
- 样式文件以环境里的文件为准：`~/.termux/colors.properties`（只读这一处）、`~/.termux/font.ttf`（存在且不为空才用）和 `termux.properties`，由 `readTermuxStyle(filesDir, 环境 id)` 一次读出 `TermuxStyle`；每次重新加载递增 `TermuxStyleReloads.revision`，界面用 `rememberTermuxStyle`（`app/TermuxStyleState.kt`）重读并更新。
- `colors.properties` 的键与取值照官方 `TerminalColorScheme.updateWith` 与 `TerminalColors.parse`：`foreground`、`background`、`cursor`、`color0` 至 `color255`，颜色写法 `#rgb`、`#rrggbb`、`#rrrgggbbb`、`#rrrrggggbbbb`、`rgb:r/g/b`（每段一到四位十六进制）；官方的数组下标也带出 `color256` 为前景、`color257` 为背景，`color258` 接受但无效果。任何未知键、越界下标或坏颜色值都使整个文件被拒绝（官方是按哈希顺序应用到出错处为止，结果不确定，这里取确定的行为），界面保持应用设置的配色。文件没有设置 `cursor` 却设置了 `background` 时，光标按官方规则取黑或白（感知亮度小于 130 取白）。
- 文件写了的颜色覆盖应用设置的配色：前景、背景、光标与 `color0`–`color15`；没写的沿用应用设置，所以只改一行也行。`color16`–`color255` 在 `TermuxColors.palette` 里供终端视图绘制。`font.ttf` 的路径在 `TermuxStyle.fontPath`，没有时保持应用自带字体。

## Termux 工作目录与退出清理

Termux 环境的工作目录与退出清理照官方 termux-app 固定提交 `e61a5be` 的 `TerminalSession`、`TermuxTerminalSessionActivityClient` 与 `TermuxService`；发行版环境不变。

- 默认工作目录：新会话从 `termux.properties` 的 `default-working-directory` 启动，每次启动重新读取；路径必须是环境内存在且可读的目录，否则取 Termux 的 home。链接（`session.open@1`）指定了工作目录时以链接为准。在终端页上从一个正在运行的会话新建时，新会话沿用该会话前台进程的工作目录：官方读取壳进程的 `/proc/<pid>/cwd`，这里壳在 PRoot 下，改读 pty 前台进程组的 `/proc/<pid>/cwd`，宿主路径再按 PRoot 的绑定表反推为环境内路径。PRoot 原本只在自己的虚拟工作目录里记录 `cd`，进程的真实工作目录一直停在启动目录；补丁 0008 让内核同步执行 `chdir`（`fchdir` 换成对宿主路径的 `chdir`），内核同意后才更新虚拟工作目录，所以 `/proc/<pid>/cwd` 反映环境内当前目录对应的宿主路径，相对路径仍由 PRoot 按虚拟工作目录解析。绑定之外的目录，guest 根就是宿主根，路径原样沿用（`cd /` 之后新会话在 `/`）。反推不了、该会话已没有运行中的进程，或没有当前会话（AI、MCP、插件与环境页的新建）时，用默认工作目录。发行版环境不变。
- 退出清理：一个 Termux 环境的最后一个会话记录消失后，按 `delete-tmpdir-files-older-than-x-days-on-exit` 清理它的 `$PREFIX/tmp`：小于 0 不清理；0 清空；大于 0 的值官方“暂时禁用按天数过滤”，同样清空。目录必须已经是真实目录，不存在不创建，是符号链接则不动（官方把它当作用户关闭清理的方法）；清空时不跟随符号链接。官方是服务销毁时清理，这里按环境的最后一个会话判断，一个环境的清理不碰别的环境。

## 终端字符宽度

termlib 的字符宽度与官方 Termux 的 `WcWidth.width` 逐码位一致：两者用同一张表（`upstream/patches/termlib/13-termux-wcwidth.patch` 把它复制进 libvterm），零宽字符并入前一格，控制字符不占格。`TermlibWidthParityTest` 对全部可打印码位逐一核对，对照基准是 `upstream/termux-app.json` 锁定的官方提交。JVM 把哪些码位判为未分配取决于 JDK 的 Unicode 数据，那部分码位在官方一侧会被换成 U+FFFD，测试只比较其余码位。

## 终端应答与 Termux 会话开关

Termux 环境的会话与官方 Termux 一致，发行版环境的会话保持 libvterm 自己的行为（决定 D6）。区别由 termlib 终端上的一个选项决定：`TerminalEmulatorFactory.create(termux = true)`，在 JNI 层是 `TerminalNative.setTermux`，在 libvterm 里是 `vterm_state_set_termux`，由 `upstream/patches/termlib/12-termux-responses.patch` 提供。应用在创建会话的终端时按会话所属环境的运行方式传入（`SessionHost.isTermux`，经 `TerminalWorkspace` 到 `TerminalRuntime`），创建后不再改变。

开启后，下列行为与官方 `TerminalEmulator` 逐字节一致：

- DA1、DA2、DECXCPR；DSR 的 `CSI ? n` 只回答 6；`CSI > q`（XTVERSION）不回答。
- DECRQM：模式 12 不是已知模式，47、1047、1049 报告备用屏幕，66（DECNKM）与 `ESC =`、`ESC >` 是同一个标志，1003、1005、1015 不是模式（回答 0，DECSET 为空操作），1000 与 1002 是两个独立标志（设置一个会清除另一个，各自复位），1004 只记住不发事件。
- DECRQSS：只回答 DECSCL（`64;1"p`），其余请求不回答。
- CSI t：11、13、14、16、18、19、20、21 的报告，22 与 23 的标题栈（最深 20 层），其余忽略。像素尺寸来自 `TerminalNative.setPixelMetrics`：单元格尺寸，加上界面测得的文本区（有则用，没有则按行列数乘单元格）。
- 窗口标题：OSC 0、1、2 都设置标题；整串超过 16384 个 UTF-16 单元时整串丢弃。
- OSC 10、11、12 的设置与 `?` 查询（应答用与查询相同的结束符，BEL 或 ST），OSC 104、110、111、112 的复位，119 空操作，OSC 4 设置调色板（0 至 255，不应答 `?`）；复位回到宿主设置的颜色，RIS 同样。颜色写法照 `TerminalColors.parse`。
- OSC 52：整串（含 `52;`）超过 100 KiB 加 10 个单元时整串丢弃；最后一组没有填充符时按官方解码器取出剩余的字节。
- Kitty 图形的 APC 解析后忽略，不回答查询；OSC 1337 内联图片不受影响。
- DCS `+q`（XTGETTCAP）：按官方的 `KeyHandler` 表回答终端名、颜色数与各功能键，随光标键与小键盘的应用模式变化；每个名字一条应答，未知名字回答 `0+r`，奇数长度的名字不回答，十六进制不合法的字符对被略去。
- 控制串超过官方上限（OSC 与 DCS 为 16384 个 UTF-16 单元，OSC 52 为 100 KiB 加 10，计入 `类型;`）时，让它溢出的那个字符被丢弃，串到此结束，后面的字符当文本打印（文本里的换行、颜色序列照常生效，结束用的 BEL 照常响铃）。
- Emoji 序列不合并（ZWJ、VS16、肤色、国旗、keycap 都一样）：每个字符按官方宽度表占自己的格子，只有宽度为零的字符并入前一格，VS16 不改变宽度。发行版环境仍合并成一个字形。

`TermlibResponseParityTest` 把这些查询同时发给官方模拟器与 termlib（Termux 会话变体）并逐字节比较应答、窗口标题与剪贴板，同一组中与开关无关的查询也对发行版变体比较；另有测试核对发行版变体仍保持原来的应答，以及 Kitty 图形只在发行版变体中到达宿主。官方一侧的 OSC 52 解码用到 `android.util.Base64`，单元测试的 android.jar 里它不能运行，测试类路径上有一份只供测试的同名实现（`app/src/test/java/android/util/Base64.java`）。不能逐字节比较、因而不在测试里的：OSC 4 改变的调色板（官方从不应答，只在屏幕上看得到），

## Sixel 图片

termlib 在所有环境的会话里显示 Sixel 图片（`DCS P1;P2;P3 q 数据 ST`，`upstream/patches/termlib/14-sixel.patch`）。解码照官方 `TerminalSixel` 与 `TerminalEmulator.processSixelDcs`（固定提交见 `upstream/termux-app.json`）：只取 RGB 颜色定义，HLS 丢弃整张图；寄存器 0 起始为黑色，16 至 255 起始为透明；重复数超过 8192 丢弃；出现不是 Sixel 命令的字符时整串无效（空格、制表、回车、换行与换页算空白；Sixel 串里除 ESC 外的字符都是数据，不会移动光标）；图片大小是写入的数据范围向上取整到整格，在屏幕右边缘截断；数据恰好占满整格时，图片是已长大的整块后备缓冲，与官方相同。图片占格后光标回到起始列、在图片之下。串无效时官方整串作废，并把出错那一段之后的字符当文本打印（官方按 8192 个字符分段读取：第一段在第一条命令写完后、下一条命令开头出现时读，之后每段在满 8192 个字符后的下一条命令开头读，出错时开头那个字符被丢弃；没有命令开头的 16384 个字符同样溢出；错误在最后一段则不打印），termlib 照此复现。解码由纯 Kotlin 的 `SixelDecoder` 完成，经现有的内联图片路径（`InlineImageProtocol.acceptSixel`）存入内联图片库，所以大小限制与同意流程与 Kitty、iTerm2 图片相同。`TermlibSixelParityTest` 把同一批 Sixel 串发给官方模拟器与 termlib，逐像素比较图片的大小与像素，并比较光标位置；官方一侧用测试类路径上只供测试的 `android.graphics.Bitmap`。

## 终端会话观察者

会话输出不只给应用界面一个消费者：实现 `ObservableTransport` 的传输（本地 `PtyProcess`、SSH 会话）把每个输出块交给 `SessionFanout`，由它同时分发给各路观察者，代码在 `terminal/SessionFanout.kt`。这是以后网页与 MCP 远程访问的底层能力，本单不含任何服务端。

- `attachObserver()` 返回一个 `SessionObserver`：`snapshot` 是截至接入时的保留输出（有界期刊，默认 1 MiB，遇到 RIS/DECSTR 清屏重置后丢弃更早历史），新观察者把它喂给自己的终端模拟器，再从 `output` 流收此后每个字节；快照与实时流首尾相接、不重不漏，`snapshotComplete` 表示期刊回放不需要更早状态。选原始字节重放而不是从 termlib 屏幕状态重绘：`TerminalSnapshot` 不暴露滚动区域、原点模式、字符集与当前 SGR 等模式状态，字节级重放天然携带全部状态。
- 每个观察者有独立的有界缓冲（默认 256 KiB），跟不上就只断开它自己并在 `endReason` 记 `Overflowed`，不阻塞会话与界面；会话结束时全部观察者收到 `SessionEnded`，主动 `close()` 或停止收集记 `Detached`。
- `write()` 与界面、AI 的输入走同一条 `OrderedTransport` 写队列，不交错半条；`resize()` 只记录该观察者报告的尺寸（`reportedSize`），会话尺寸仍以应用界面为准，`sessionSize` 是当前实际尺寸。尺寸协商策略留给后面的服务端单。
- `SessionHost.transport(sessionId)` 按会话 id 取 `ObservableTransport`，已结束的会话仍可取，晚到的观察者能读到最后一屏。

## Termux 终端视图

Termux 环境的会话按 `~/.termux/` 下的文件调整终端视图，对齐 termux-app 固定提交 `e61a5be`（0.119 系）。只对齐行为，界面保持本应用的设计。规则的纯函数在 `terminal/TermuxViewRules.kt`，配色辅助文件的读取类型在 `terminal/TermuxViewStyle.kt`，两者都有单元测试。

- 取值原则：应用里已有同名设置或固定样式的项，只在文件真正写了该键时让位于文件（`explicitKeys`），没写的键保持原有表现；其他环境的会话不受影响。
- 边距：`terminal-margin-horizontal`、`terminal-margin-vertical` 分别替换左右和上下的留白，各轴独立。
- 光标：`terminal-cursor-style` 以 DECSCUSR 写入模拟器，作为会话与重置后的默认样式，程序之后仍可改；`terminal-cursor-blink-rate` 为 0 时关闭闪烁，否则开启并按该毫秒数闪烁（termlib 补丁 15 提供间隔参数）；`colors.properties` 的 `cursor` 为光标填充色，块状光标下的字符改用终端背景色。
- 配色：`color16` 到 `color255` 替换 256 色表的对应项，未写的项保持 xterm 默认值；颜色写法与官方相同（`#rgb` 到 `#rrrrggggbbbb`、`rgb:r/g/b`），写错的值跳过。`color0` 到 `color15`、`foreground`、`background` 仍走配色方案。
- 回看行数：`terminal-transcript-rows` 在会话开始时生效，之后的重载不改变已有会话，与官方一致。
- `night-mode`：写了 `true` 或 `false` 时终端页强制深色或浅色（含系统栏图标），`system` 与没写都跟随应用。
- `terminal-onclick-url-open`：写了 `false` 时点击链接不再打开；没写时保持本应用点击打开 http 与 https 链接的行为。
- `fullscreen`：终端页显示期间隐藏系统栏，从屏幕边缘滑动临时唤出，离开终端页恢复。`use-fullscreen-workaround` 照收不报错：本应用用窗口边衬处理输入法，没有官方那种需要绕开的布局问题。
- `bell-character`：`vibrate` 振动 50 毫秒，`beep` 用系统提示音响 50 毫秒（官方用自带音频，本应用不带该音频），`ignore` 不响；与上一次响铃间隔不足 150 毫秒的响铃丢弃。没写该键时仍按应用的“响铃振动”设置。
- `font.ttf`：`~/.termux/font.ttf` 存在且非空时替换终端字体，无法读取时仍用应用字体。
- `disable-terminal-session-change-toast`：照收不报错。本应用切换会话没有官方那种提示，不加。
- 读取时机：会话开始与重载（`TerminalWorkspace.reloadTermuxViews`，`termux-reload-settings` 的接收器调用它）时从磁盘读取。重载后配色、光标、边距、响铃、字体、night-mode、fullscreen 立即生效。
## 插件的会话接入

Termux:Float 的悬浮窗和终端视图在插件里，会话（pty 与 shell）在主程序里运行。主程序的 `TerminalSessionAccessService`（`terminal/data/`）是绑定服务（Messenger），受签名级权限 `dev.zerotermux.permission.PLUGIN_SESSIONS` 保护，只有同一把密钥签名的插件能绑定，清单里 `exported="true"` 但没有这把权限的应用绑不上。它只做 Binder 包装，会话本身与应用里其他会话一样是 `SessionHost` 的会话，输出与输入走上一节的会话观察者（`SessionAccessBridge` 接 `attachObserver()`）。

- 消息（`SessionAccessProtocol`，数字只增不改）：插件发 `MSG_OPEN`（1，`arg1` 列数、`arg2` 行数，`replyTo` 为插件自己的 Messenger）、`MSG_RESIZE`（2）、`MSG_CLOSE`（3）；服务回 `MSG_OPENED`（101，数据里的 `stream` 是一对套接字的远端）、`MSG_FAILED`（102，`arg1` 为 1 没有默认的 Termux 环境、2 环境不能启动会话）、`MSG_EXITED`（103，`arg1` 为退出状态，最后一个输出字节写完之后才发）。尺寸夹在 4×2 到 1000×1000 之间。
- 字节流：服务端先写保留的屏幕（观察者的快照），再写此后每个输出字节；插件写进去的字节经观察者的有序写入进到会话，与应用界面、AI 的输入同一条队列。流是阻塞的套接字，插件读得慢就推回到观察者的有界缓冲，缓冲溢出只切断这一个插件（服务发 `MSG_EXITED`，状态 1，并关闭这个会话），不阻塞会话。
- 会话建在默认 Termux 环境（最近有会话的 Termux 环境，`defaultTermuxEnvironment`）里，登录 shell 与应用里新开的会话一致；它不出现在应用的会话列表里，id 取 2 的 52 次方以上的区间，不与应用的会话相撞。每个插件同时一个会话，再发 `MSG_OPEN` 会换掉前一个；插件关闭（`MSG_CLOSE`）、进程消失、流关闭或会话退出时，主程序关闭会话并收回观察者。
- 插件侧：`MainAppSession`（Float 的补丁 0004）绑定服务、收发字节流；termux-shared 的 `TerminalSession` 在远程模式下（补丁 0005）不创建子进程，输入与尺寸交给 `RemoteLink`，输出经 `appendRemoteOutput` 喂进模拟器，屏幕尺寸出来之前收到的输出先缓存。悬浮窗的字体、颜色与 `termux.properties` 读不到环境里的文件，用插件自己的默认值。

## 问题报告

不是用户造成的错误旁边提供“发送问题报告”，用户在预览页确认后才上传；网络不通、密码或密钥错误、地址或配置写错、存储空间不足这类用户能自己处理的错误不提供，提示本身写明怎么做。崩溃报告同样先存本机、下次打开询问，绝不自动发送，也没有统计和遥测。

- 上传是 `POST {地址}/v1/reports`，`Content-Type: application/json; charset=utf-8`，body 是一份 JSON 报告。接收端回 2xx 即视为送达；其他状态码与网络错误都显示为发送失败，停在原页由用户重试。
- 地址不写入仓库：Gradle 属性 `problemReportUrl` 或环境变量 `ZT_PROBLEM_REPORT_URL` 注入，规则同下载站地址；没配置的构建不出现入口、不安装崩溃处理。只接受 https，调试构建也一样；本地测试用 http 服务时临时改代码，不提交。
- 报告格式：`format` 为 `zerotermux-problem-report`，`schema` 为格式版本号（当前 1）。接收端拒绝未知的 `format` 或更高的 `schema`。
  - `kind`：`crash`（应用崩溃）、`start`（环境启动失败）、`install`（环境安装失败）、`ssh`（SSH 连接失败）、`delete`（环境删除失败）、`export`（环境导出时打包失败）、`sync`（同步因远端格式、服务出错或本机步骤失败，`code` 形如 `sync.remote.webdav`，末段是同步方式）、`plugin`（插件脚本超时、崩溃、答复无法读取，或面板定义不可用；插件自己回答失败的不算）、`data`（应用保存的环境记录读不出来）、`shell`（默认 shell 保存失败）、`ai`（AI 服务的答复无法读取或出现意外错误）。
  - `code`：应用自己的稳定错误码（如 `install.download`、`ssh.auth_failed`，崩溃时为异常类名），不含错误消息原文。
  - `occurredAt`：Unix 毫秒。
  - `app`：`versionName`、`versionCode`、`buildType`。
  - `device`：`manufacturer`、`model`、`android`（系统版本名）、`sdk`。
  - `environment`（可选）：`runtime`（`proot`、`chroot-ng`、`chroot`、`termux`、`avf`、`plugin`）、`distribution`、`system`（SSH 远端系统 id）。
  - `phase`（可选）：安装失败的步骤，`download`、`unpack` 或 `setup`。
  - `stack`（可选）：崩溃调用栈，只含异常类名与栈帧（含 `Caused by` 链），不含异常消息；组装时逐行核对栈帧形状并限制在 120 行、48 KB 内。
  - `plugin`（可选，仅 `plugin` 报告）：`id`、`version`（插件目录公开的标识与版本）、`action`（失败的操作 id）；不含脚本输出。
  - `detail`（可选）：chroot 启动失败的 su 诊断。`step` 是失败步骤：`check`（root 探测）、`ownership`（属主还原）、`launch`（会话启动）；`kind` 是失败种类：`spawn_failed`（su 进程没能启动，未授权或未开传统 SU）、`timed_out`（到点仍在运行被杀）、`exit_nonzero`（su 非零退出，`output` 带它自己的报错）、`exit_zero`（su 退出 0 但没有得到预期结果——check 步即输出里没有 `uid=0`，KernelSU 放行 exec 却没给 root 的情形）、`no_exit`（su 没有产生退出状态）；`su` 是按 PATH 解析到的 su 路径，`exit` 是 su 的退出码（进程被杀或未退出时缺省），`output` 是 su 输出的前五行。未找到 su 时省略路径，无法启动时用 output 记录启动错误。`output` 是自由文本，组装前按下文的脱敏规则处理；调用栈不走这套规则，只含异常类名与栈帧。检测到需要授权的 root 管理器时，`code` 为 `start.check.root_manager_grant_required`，`detail` 额外带 `manager`（管理器显示名，不含包名）。
- 不收集：终端内容、命令、文件名、主机地址、用户名、密钥、令牌与任何用户输入。预览页逐项列出将要发送的全部字段，包括 `detail` 里程序的输出。崩溃调用栈不含异常消息——解析失败的消息会带出被解析的内容——只保留异常类名与栈帧（含 `Caused by` 链的类名与栈帧），组装时逐行核对形状，不合形状的行丢弃。`detail` 里的程序输出是自由文本，组装前按规则脱敏：配置的敏感值（主机地址、用户名、环境名、密钥名）先替换，再去网址、`Bearer` 与 `键=值` 形式的凭据、绝对路径、IP 地址与长令牌。规则在 `report/ProblemReport.kt`，有测试。
- 崩溃报告存在应用私有目录的一个 JSON 文件里，发送成功或用户拒绝后删除；文件损坏按没有处理。

不采用：

- 自动上传、统计、遥测：发送时机必须由用户掌握。

## 上游同步

项目依赖的每个上游在 `upstream/` 里登记一个文件（来源、锁定版本与校验值、许可证、用途、同步与验证方法、特殊情况），同步只走 `tools/upstream.py` 一个入口，流程写在 [upstreams.md](upstreams.md)。同步是重复的、可验证的工作，写成流程后任何人或 AI 照着做都能完成，不依赖某个人的记忆。

- 同步完成必须通过构建、架构检查、单元测试和该上游登记的验证；涉及运行核心的上游还要在设备上执行实测清单。
- 上游会删除旧版本（Termux 源通常只保留最新版），同步流程把锁定版本的产物存到本项目的发布页，构建优先使用存档；GPL 要求的对应源码也因此有固定位置。
- Termux 官方插件（API、Boot、Widget、Float、Tasker）不并入应用，保持独立 APK：`prepare` 取固定提交的源码、打 `upstream/patches/termux-<名称>/` 的补丁（应用 ID 改为 `dev.zerotermux.*`、名称换成我们的，图标沿用上游）、用各自的 Gradle 构建未签名 APK，与官方 `com.termux.*` 共存；签名在发布流程里做。插件在环境外运行，不能直接读写终端环境的文件：文件经主程序转交，termux-api 的文件命令用 `ZeroTermuxFiles` 打开主程序授予的 content URI，Widget 与 Tasker 的脚本目录经 `listDirectory` 列出，Widget 的图标经 `shortcut-icons` 取，Tasker 不检查工作目录（由主程序在任务运行时解析），Boot 开机后经主程序的提供者列出 `~/.termux/boot/`，对每个脚本向终端服务发后台 `service_execute`，Float 的悬浮窗与终端视图留在插件里，会话在主程序里运行，插件经会话接入服务收发（见“插件的会话接入”）；错误通知的 PendingIntent 用插件自己的包名创建。细节见 [upstreams.md](upstreams.md)。
- 新增上游时，同一个提交里加上登记文件。
- 不采用：每个上游各写各的脚本（入口分散）；只用 Renovate、Dependabot（覆盖不了 Termux 包、初始文件包和 rootfs，可以以后与本流程并存，用于标准依赖）。
