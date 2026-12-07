[English](0016-termux-proot-runtime.en.md)

# 0016 运行引擎用 termux/proot，Termux 环境保留官方前缀

状态：已采纳，取代 [0011](0011-termux-prefix.md)

## 背景

Termux 的软件包把 `/data/data/com.termux/files/usr` 写死在程序和脚本里，换了应用包名就不能直接使用。0011 打算中继上游软件源、改写前缀后重新签名发布，工作量大，还要长期维护一套改写流程。

另一个限制来自 Android：从 Android 10 起，targetSdk 29 及以上的应用不能执行自己数据目录里的程序。Termux 为此一直停在 targetSdk 28，本项目是 35，所以无论前缀怎么处理，都不能直接执行解压到数据目录里的程序。

## 决定

- 运行引擎使用 [termux/proot](https://github.com/termux/proot)，Termux 环境和发行版（Debian、Ubuntu 等）共用这一个引擎。
- PRoot、它的加载器和依赖库作为原生库打进 APK（`lib*.so`，安装时解压到原生库目录），在那里执行；环境里的程序由 PRoot 的加载器载入，不直接执行。依赖库的名称在打包时改写，不在运行时用符号链接指向原生库目录：应用更新后这个目录的路径会变。
- Termux 环境：官方初始文件包和官方软件源原样使用，不改写。PRoot 把应用目录绑定到 `/data/data/com.termux/files/usr`、`.../files/home` 和 `/data/data/com.termux/cache`，进入前清空宿主的环境变量。安装后运行初始文件包自带的第二阶段脚本。
- 发行版：以 rootfs 为根启动，参数参照 proot-distro（假 root、`--link2symlink`、`--sysvipc`、`--kill-on-exit`，绑定 `/dev`、`/proc`、`/sys`、`/dev/shm` 等），Android 不让应用读取的 `/proc` 文件用假文件代替。
- 运行引擎放在后端接口之后，界面和环境管理不依赖 PRoot 的具体参数，以后可以替换或增加引擎。
- 安装和导入前检查剩余空间，不够时说明需要多少，不开始安装。

## 理由

在 Android 15 模拟器上，用 targetSdk 35 的独立应用实测（arm64）：

- 从数据目录直接执行程序被系统拒绝；从原生库目录执行 PRoot 正常，系统调用加速可用。
- Termux 环境：官方初始文件包初始化正常，`apt update` 通过签名验证。常用的 33 个软件包（git、curl、openssh、vim、tmux、python、nodejs、clang、cmake、golang、rust、openjdk 等）连同依赖共 126 个包安装后都能运行，C、Go、Rust、Java 能编译运行，npm、pip 能联网安装。
- Debian 13 rootfs：`apt-get update`、安装 build-essential、git、python3 等正常，gcc 编译、HTTPS、新建用户并切换都正常。
- 保留官方前缀，就不必维护改写流程，软件源和上游同步；原版 ZeroTermux 的备份也能直接导入（见 [0017](0017-legacy-backup-import.md)）。

代价是速度：PRoot 拦截系统调用，每启动一个进程多出几到几十毫秒。Debian 中启动 1000 个进程 5.7 秒，Termux 环境中更慢。纯计算基本不受影响，编译单个文件、联网安装等日常操作没有明显差别；configure 脚本和大型构建会明显变慢。

## 考虑过的其他方案

- **改写前缀并重新发布（0011）**：能不经过 PRoot 运行 Termux 程序，但 targetSdk 35 下同样不能执行数据目录里的程序，还要长期维护改写和重新签名的流程。
- **把 targetSdk 降到 28**：可以直接执行，但无法上架主流应用商店，也拿不到新系统的行为。
- **burrow、fake-chroot-ng**：用 seccomp 在进程内处理系统调用，不用 ptrace。实测 Debian 下启动进程、遍历文件比 PRoot 快 7 到 23 倍。但两者都只支持 arm64，都是几个月内的新项目；Termux 环境下都不能完整运行（找不到链接器配置、clang 崩溃、dpkg 失败）。等它们成熟后，可作为 arm64 发行版的可选引擎再评估。
- **ZeroRootfs 那样预编译 PRoot 放进 assets、从数据目录执行**：依赖 targetSdk 28，不适用。
