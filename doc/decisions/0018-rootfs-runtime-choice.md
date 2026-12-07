[English](0018-rootfs-runtime-choice.en.md)

# 0018 发行版环境可在 PRoot 与 chroot-ng 之间切换

状态：已采纳

## 背景

[0016](0016-termux-proot-runtime.md) 定下用 termux/proot 作为运行引擎。PRoot 用 ptrace 拦截系统调用，每启动一个程序、每次读写文件都要多花时间。[chroot-ng](https://github.com/sylirre/fake-chroot-ng)（仓库名 fake-chroot-ng）在进程内用 seccomp 处理这些调用，不用 ptrace。

在 Android 15 模拟器（arm64）上用同一份 Debian 13 rootfs 实测，chroot-ng 启动 1000 个进程 0.86 秒（PRoot 5.7 秒），遍历 /usr 0.33 秒（PRoot 3.8 秒），apt 安装、gcc 编译、git 克隆都正常。但 Termux 环境下 clang 崩溃、git 和 dpkg 出错。

## 决定

- 发行版环境（以 rootfs 为根的环境）的运行方式可以是 PRoot 或 chroot-ng，默认 PRoot。Termux 环境和虚拟机不提供这个选择。
- 创建发行版环境时在确认页选择；之后在环境的“编辑”中切换，编辑对话框包含名称和运行方式。两个引擎使用同一份 rootfs，切换不移动文件。环境正在运行时改了运行方式，保存按钮变为“停止并保存”，先停止环境再切换。
- 每个选项第一行单独写“无需 root”：PRoot 和 chroot-ng 的名字都容易被当成需要 root 的工具。第二行说明区别：PRoot 兼容性最好但较慢，chroot-ng 快得多但部分程序可能无法运行。chroot-ng 带“实验性”标签。
- chroot-ng 需要 arm64，并且在设备上实际探测通过（seccomp 可用、系统允许 execmem），还要所选环境的 rootfs 能用它运行。不满足时 chroot-ng 仍然列出，但不能选，第一行写明原因：“无需 root，但你的 Android 不受支持”或“无需 root，但你选择的环境不受支持”。这是对“不能执行的操作不出现”的有意例外：让人知道有更快的选项，以及为什么现在用不了。
- 不做自动回退：chroot-ng 运行出错时如实报告，由用户决定是否改回 PRoot，不悄悄换成 PRoot。
- chroot-ng 与 PRoot 一样作为原生库打进 APK，固定版本、从源码编译。

## 理由

- 对文件读写和启动程序多的工作（编译、apt、脚本），chroot-ng 快 7 到 11 倍，差别用户能直接感受到。
- 同一份 rootfs 两个引擎都能用，硬链接的处理方式兼容，切换的代价只是重启环境，用户可以随时改回来。
- chroot-ng 还在早期开发，默认用 PRoot，只让愿意尝试的人选择，出了问题也能马上回到 PRoot。
- 放在编辑里而不是创建流程中：创建时用户还不了解两者的差别，用过一段时间后再换更合适。

## 考虑过的其他方案

- **burrow**：同样不用 ptrace，实测比 chroot-ng 还快一些，但项目更新（建立一个多月、单人维护），先不加入。
- **自动选择更快的引擎，失败时回退到 PRoot**：用户不知道环境实际用的是哪个，出错时难以判断原因。
- **Termux 环境也允许切换**：实测 chroot-ng 运行 Termux 程序不完整，等它补齐对 Android 程序的支持后再考虑。
