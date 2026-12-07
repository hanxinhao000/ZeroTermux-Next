# 运行时原生库

`app/src/main/jniLibs/` 下的四个库由 `tools/prepare-runtime.py` 生成，不入库。脚本按 `runtime-lock.json` 固定的版本从 Termux 官方软件源（<https://packages.termux.dev/apt/termux-main>）下载 `.deb` 包，校验 SHA256 后解包，并把库内的依赖名改写成应用内可用的形式（去掉指向 Termux 前缀的 RUNPATH，`libtalloc.so.2` 改为 `libtalloc.so`）。

## 来源、版本与许可证

| 生成文件 | 来自软件包 | 版本 | 许可证 | 对应源码 |
| --- | --- | --- | --- | --- |
| `libproot.so` | `proot` | 5.1.107.104 | GPL-2.0-only | <https://github.com/termux/proot> |
| `libproot_loader.so` | `proot` | 5.1.107.104 | GPL-2.0-only | <https://github.com/termux/proot> |
| `libtalloc.so` | `libtalloc` | 2.5.0 | LGPL-3.0 | <https://github.com/samba-team/samba/tree/master/lib/talloc> |
| `libandroid-shmem.so` | `libandroid-shmem` | 0.7 | BSD-3-Clause | <https://github.com/termux/libandroid-shmem> |

许可证以各包内 `usr/share/doc/<包名>/copyright` 为准：proot 的 copyright 链接到 GPL-2.0 文本，libtalloc 上游声明为 LGPL-3.0（包内 copyright 链接到 GPL-3.0 文本，LGPL-3.0 是在 GPL-3.0 上附加条款），libandroid-shmem 的 copyright 为 BSD 三条款。

GPL-2.0-only 与 LGPL-3.0 对随二进制分发有对应义务：发布 APK 时需随包提供上述源码的获取方式或对应源码本身。
