# Third-party components and license notices / 第三方组件及许可证声明

This application ships the third-party components listed below. Each entry gives the license the component is distributed under, its source, and, where the component was changed, what was changed. The license texts are bundled with the app in `app/src/main/assets/licenses/`, and the same data is available in the app on the Open source licenses page. The machine-readable manifest is `app/src/main/assets/licenses.json`.

本应用分发下列第三方组件。每项给出该组件的许可证、源码来源，以及被修改时的修改说明。许可证全文随应用放在 `app/src/main/assets/licenses/`，同样的内容也在应用内的「开源许可」页面中。机器可读的清单是 `app/src/main/assets/licenses.json`。

## Application and runtime engines / 本应用与运行引擎

- **ZeroTermux-Next** — GPL-3.0-only. This app. Source: <https://github.com/hanxinhao000/ZeroTermux-Next>.
- **ZeroTermux** — GPL-3.0-only. The app this one grew from. Source: <https://github.com/hanxinhao000/ZeroTermux>.
- **Termux** — GPL-3.0-only. Terminal and package base. Source: <https://github.com/termux/termux-app>.
- **PRoot 5.1.107.104** — GPL-2.0-only. Linux user-space emulator. License text: `licenses/GPL-2.0-only.txt`. Source: <https://github.com/termux/proot>. Modified: Built from the pinned upstream source with the project patches in upstream/patches/proot/ (shipped in the corresponding-source package). While packaging, the shared library's dependency names are rewritten (tools/upstream.py): the talloc dependency is renamed to the bundled library and the library search path is removed. Source and build scripts are on the project release page.
- **talloc 2.5.0** — LGPL-3.0-or-later. Hierarchical memory allocator used by PRoot. License text: `licenses/LGPL-3.0-or-later.txt`. Source: <https://git.samba.org/?p=talloc.git>. Modified: The SONAME and library search path inside the shared library are rewritten while packaging (tools/upstream.py). Source and build scripts are on the project release page.
- **libandroid-shmem 0.7** — BSD-3-Clause. Android shared-memory helper used by PRoot. License text: `licenses/BSD-3-Clause.txt`. Source: <https://github.com/termux/libandroid-shmem>. Modified: The library search path inside the shared library is removed while packaging (tools/upstream.py). Source and build scripts are on the project release page.
- **chroot-ng 1.6.0** — Apache-2.0. Mount-namespace chroot helper. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/sylirre/fake-chroot-ng>.
- **ruri v3.9.5** — MIT. Pivot-root helper for root environments. License text: `licenses/MIT.txt`. Source: <https://github.com/RuriOSS/ruri>.
- **QuickJS-ng v0.18.0** — MIT. JavaScript engine for plugin intercepts on the terminal, run in an isolated process. License text: `licenses/MIT.txt`. Source: <https://github.com/quickjs-ng/quickjs>.
- **Termux bootstrap bootstrap-2026.12.06-r1+apt.android-7** — Varies by component. Base filesystems and package archives bundled inside the app. License text: `licenses/termux-bootstrap.txt`. Source: <https://github.com/termux/termux-packages>.

- **ZeroTermux-Next** — GPL-3.0-only。本应用。 源码：<https://github.com/hanxinhao000/ZeroTermux-Next>。
- **ZeroTermux** — GPL-3.0-only。本应用的前身。 源码：<https://github.com/hanxinhao000/ZeroTermux>。
- **Termux** — GPL-3.0-only。终端与软件包基础。 源码：<https://github.com/termux/termux-app>。
- **PRoot 5.1.107.104** — GPL-2.0-only。Linux 用户态模拟器。 许可证全文：`licenses/GPL-2.0-only.txt`。 源码：<https://github.com/termux/proot>。 修改说明：按固定的上游源码加 upstream/patches/proot/ 中的项目补丁编译（补丁随对应源码包分发）。打包时改写了共享库的依赖名（tools/upstream.py）：talloc 依赖改名为随包库名，并去掉库搜索路径。对应源码与构建脚本在项目发布页。
- **talloc 2.5.0** — LGPL-3.0-or-later。PRoot 使用的层级内存分配器。 许可证全文：`licenses/LGPL-3.0-or-later.txt`。 源码：<https://git.samba.org/?p=talloc.git>。 修改说明：打包时改写了共享库内的 SONAME 和库搜索路径（tools/upstream.py）。对应源码与构建脚本见本项目发布页。
- **libandroid-shmem 0.7** — BSD-3-Clause。PRoot 使用的 Android 共享内存辅助库。 许可证全文：`licenses/BSD-3-Clause.txt`。 源码：<https://github.com/termux/libandroid-shmem>。 修改说明：打包时去掉了共享库内的库搜索路径（tools/upstream.py）。对应源码与构建脚本见本项目发布页。
- **chroot-ng 1.6.0** — Apache-2.0。基于挂载命名空间的 chroot 助手。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/sylirre/fake-chroot-ng>。
- **ruri v3.9.5** — MIT。root 环境的 pivot_root 助手。 许可证全文：`licenses/MIT.txt`。 源码：<https://github.com/RuriOSS/ruri>。
- **QuickJS-ng v0.18.0** — MIT。插件终端拦截所用的 JavaScript 引擎，在隔离进程中运行。 许可证全文：`licenses/MIT.txt`。 源码：<https://github.com/quickjs-ng/quickjs>。
- **Termux bootstrap bootstrap-2026.12.06-r1+apt.android-7** — 各组件不同。随应用分发的基础文件系统与软件包归档。 许可证全文：`licenses/termux-bootstrap.txt`。 源码：<https://github.com/termux/termux-packages>。

## Libraries / 依赖库

- **AndroidX and Jetpack Compose** — Apache-2.0. UI framework. License text: `licenses/Apache-2.0.txt`. Source: <https://developer.android.com/jetpack/androidx>.
- **Kotlin** — Apache-2.0. App programming language. License text: `licenses/Apache-2.0.txt`. Source: <https://kotlinlang.org>.
- **sshlib 0.6.11** — Apache-2.0. SSH connection library. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/connectbot/cbssh>.
- **termlib 0.4.0** — Apache-2.0. Terminal emulation library. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/connectbot/termlib>. Modified: Built from the pinned upstream source with the project patches in upstream/patches/termlib/ (shipped in the corresponding-source package): the sources compile inside the app module against its merged resources, and libvterm's mouse reporting and terminal mode state are exposed through JNI. Source and build scripts are on the project release page.
- **libvterm** — MIT. Terminal emulation core inside termlib. License text: `licenses/MIT.txt`. Source: <https://github.com/neovim/libvterm>.
- **Google Tink 1.24.0** — Apache-2.0. Cryptography library. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/tink-crypto/tink>.
- **Apache Commons Compress 1.27.1** — Apache-2.0. Archive format library. License text: `licenses/Apache-2.0.txt`. Source: <https://commons.apache.org/proper/commons-compress/>.
- **XZ for Java 1.10** — 0BSD. XZ/LZMA compression library. License text: `licenses/0BSD.txt`. Source: <https://github.com/tukaani-project/xz-java>.
- **zstd-jni 1.5.7-28** — BSD-2-Clause. Zstandard compression for backup export and import. License text: `licenses/BSD-2-Clause.txt`. Source: <https://github.com/luben/zstd-jni>.
- **OkHttp 4.12.0** — Apache-2.0. HTTP client for the sync transports. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/square/okhttp>.
- **Okio 3.6.0** — Apache-2.0. Byte I/O primitives used by OkHttp. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/square/okio>.
- **Ktor 3.6.2** — Apache-2.0. Networking framework used by sshlib. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/ktorio/ktor>.
- **Kotlinx Coroutines 1.11.0** — Apache-2.0. Coroutines shared by the UI and libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/Kotlin/kotlinx.coroutines>.
- **Kotlinx IO 0.9.3** — Apache-2.0. Byte stream primitives used by Ktor. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/Kotlin/kotlinx-io>.
- **Kotlinx Serialization 1.11.0** — Apache-2.0. Serialization used by Ktor and lifecycle. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/Kotlin/kotlinx.serialization>.
- **KotlinCrypto Random 0.6.0** — Apache-2.0. Secure random numbers used by sshlib. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/KotlinCrypto/random>.
- **KotlinCrypto Error 0.4.0** — Apache-2.0. Error types shared by KotlinCrypto libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/KotlinCrypto/error>.
- **Kyber Kotlin 2.1.0** — Apache-2.0. ML-KEM key exchange used by sshlib. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/ronhombre/KyberKotlin>.
- **Keccak Kotlin** — Apache-2.0. SHA-3 hashing used by sshlib. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/ronhombre/KeccakKotlin>.
- **Kaitai Struct runtime 0.11** — MIT. Kaitai Struct runtime used by sshlib. License text: `licenses/MIT.txt`. Source: <https://github.com/kaitai-io/kaitai_struct_java_runtime>.
- **KStateMachine 0.39.1** — BSL-1.0. State machine library used by sshlib. License text: `licenses/BSL-1.0.txt`. Source: <https://github.com/KStateMachine/kstatemachine>.
- **jBCrypt 1.0.2** — ISC. bcrypt password hashing used by sshlib. License text: `licenses/ISC.txt`. Source: <https://github.com/kruton/jbcrypt>.
- **SLF4J API 2.0.20** — MIT. Logging API used by sshlib and termlib. License text: `licenses/MIT.txt`. Source: <https://github.com/qos-ch/slf4j>.
- **Protocol Buffers 4.33.6** — BSD-3-Clause. Data serialization used by Tink and sshlib. License text: `licenses/BSD-3-Clause.txt`. Source: <https://github.com/protocolbuffers/protobuf>.
- **Gson 2.13.2** — Apache-2.0. JSON handling used by Tink. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/google/gson>.
- **JSR 305 annotations 3.0.2** — Apache-2.0. Annotations used by Tink and other libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/findbugsproject/findbugs>.
- **Error Prone annotations 2.41.0** — Apache-2.0. Compile-time annotations used by several libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/google/error-prone>.
- **Guava ListenableFuture 1.0** — Apache-2.0. ListenableFuture type used by androidx.concurrent. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/google/guava>.
- **Material Components for Android 1.14.0** — Apache-2.0. Material design components used by termlib. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/material-components/material-components-android>.
- **Apache Commons Lang 3.16.0** — Apache-2.0. Utility helpers used by Commons Compress. License text: `licenses/Apache-2.0.txt`. Source: <https://commons.apache.org/proper/commons-lang/>.
- **Apache Commons IO 2.16.1** — Apache-2.0. I/O utilities used by Commons Compress. License text: `licenses/Apache-2.0.txt`. Source: <https://commons.apache.org/proper/commons-io/>.
- **Apache Commons Codec 1.17.1** — Apache-2.0. Encoding and decoding used by Commons Compress. License text: `licenses/Apache-2.0.txt`. Source: <https://commons.apache.org/proper/commons-codec/>.
- **JetBrains annotations 23.0.0** — Apache-2.0. Annotations used by Kotlin libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/JetBrains/java-annotations>.
- **JSpecify 1.0.0** — Apache-2.0. Nullness annotations used by several libraries. License text: `licenses/Apache-2.0.txt`. Source: <https://jspecify.dev>.

- **AndroidX and Jetpack Compose** — Apache-2.0。界面框架。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://developer.android.com/jetpack/androidx>。
- **Kotlin** — Apache-2.0。应用开发语言。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://kotlinlang.org>。
- **sshlib 0.6.11** — Apache-2.0。SSH 连接库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/connectbot/cbssh>。
- **termlib 0.4.0** — Apache-2.0。终端模拟库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/connectbot/termlib>。 修改说明：按固定的上游源码加 upstream/patches/termlib/ 中的项目补丁编译（补丁随对应源码包分发）：源码在应用模块内对合并后的资源编译，并经 JNI 暴露 libvterm 的鼠标上报与终端模式状态。对应源码与构建脚本在项目发布页。
- **libvterm** — MIT。termlib 内部的终端模拟核心。 许可证全文：`licenses/MIT.txt`。 源码：<https://github.com/neovim/libvterm>。
- **Google Tink 1.24.0** — Apache-2.0。密码学库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/tink-crypto/tink>。
- **Apache Commons Compress 1.27.1** — Apache-2.0。压缩格式库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://commons.apache.org/proper/commons-compress/>。
- **XZ for Java 1.10** — 0BSD。XZ/LZMA 压缩库。 许可证全文：`licenses/0BSD.txt`。 源码：<https://github.com/tukaani-project/xz-java>。
- **zstd-jni 1.5.7-28** — BSD-2-Clause。备份导出与导入的 Zstandard 压缩。 许可证全文：`licenses/BSD-2-Clause.txt`。 源码：<https://github.com/luben/zstd-jni>。
- **OkHttp 4.12.0** — Apache-2.0。同步传输的 HTTP 客户端。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/square/okhttp>。
- **Okio 3.6.0** — Apache-2.0。OkHttp 使用的字节 I/O 库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/square/okio>。
- **Ktor 3.6.2** — Apache-2.0。sshlib 使用的网络框架。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/ktorio/ktor>。
- **Kotlinx Coroutines 1.11.0** — Apache-2.0。界面与各库共用的协程库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/Kotlin/kotlinx.coroutines>。
- **Kotlinx IO 0.9.3** — Apache-2.0。Ktor 使用的字节流基础库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/Kotlin/kotlinx-io>。
- **Kotlinx Serialization 1.11.0** — Apache-2.0。Ktor 与 lifecycle 使用的序列化库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/Kotlin/kotlinx.serialization>。
- **KotlinCrypto Random 0.6.0** — Apache-2.0。sshlib 使用的安全随机数。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/KotlinCrypto/random>。
- **KotlinCrypto Error 0.4.0** — Apache-2.0。KotlinCrypto 各库共用的错误类型。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/KotlinCrypto/error>。
- **Kyber Kotlin 2.1.0** — Apache-2.0。sshlib 使用的 ML-KEM 密钥交换。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/ronhombre/KyberKotlin>。
- **Keccak Kotlin** — Apache-2.0。sshlib 使用的 SHA-3 哈希。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/ronhombre/KeccakKotlin>。
- **Kaitai Struct runtime 0.11** — MIT。sshlib 使用的 Kaitai Struct 运行时。 许可证全文：`licenses/MIT.txt`。 源码：<https://github.com/kaitai-io/kaitai_struct_java_runtime>。
- **KStateMachine 0.39.1** — BSL-1.0。sshlib 使用的状态机库。 许可证全文：`licenses/BSL-1.0.txt`。 源码：<https://github.com/KStateMachine/kstatemachine>。
- **jBCrypt 1.0.2** — ISC。sshlib 使用的 bcrypt 口令哈希。 许可证全文：`licenses/ISC.txt`。 源码：<https://github.com/kruton/jbcrypt>。
- **SLF4J API 2.0.20** — MIT。sshlib 与 termlib 使用的日志接口。 许可证全文：`licenses/MIT.txt`。 源码：<https://github.com/qos-ch/slf4j>。
- **Protocol Buffers 4.33.6** — BSD-3-Clause。Tink 与 sshlib 使用的数据序列化库。 许可证全文：`licenses/BSD-3-Clause.txt`。 源码：<https://github.com/protocolbuffers/protobuf>。
- **Gson 2.13.2** — Apache-2.0。Tink 使用的 JSON 处理。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/google/gson>。
- **JSR 305 annotations 3.0.2** — Apache-2.0。Tink 等库使用的注解。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/findbugsproject/findbugs>。
- **Error Prone annotations 2.41.0** — Apache-2.0。多个库使用的编译期注解。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/google/error-prone>。
- **Guava ListenableFuture 1.0** — Apache-2.0。androidx.concurrent 使用的 ListenableFuture 类型。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/google/guava>。
- **Material Components for Android 1.14.0** — Apache-2.0。termlib 使用的 Material 设计组件。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/material-components/material-components-android>。
- **Apache Commons Lang 3.16.0** — Apache-2.0。Commons Compress 使用的工具类库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://commons.apache.org/proper/commons-lang/>。
- **Apache Commons IO 2.16.1** — Apache-2.0。Commons Compress 使用的 I/O 工具库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://commons.apache.org/proper/commons-io/>。
- **Apache Commons Codec 1.17.1** — Apache-2.0。Commons Compress 使用的编解码库。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://commons.apache.org/proper/commons-codec/>。
- **JetBrains annotations 23.0.0** — Apache-2.0。Kotlin 各库使用的注解。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/JetBrains/java-annotations>。
- **JSpecify 1.0.0** — Apache-2.0。多个库使用的空值注解。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://jspecify.dev>。

## Fonts, icons and logos / 字体、图标与标志

- **JetBrains Mono Nerd Font 3.5.1 (JetBrains Mono 2.304)** — OFL-1.1. Terminal font; icon glyphs retain their upstream licenses. License text: `licenses/OFL-1.1-jetbrains-mono.txt`. Source: <https://github.com/ryanoasis/nerd-fonts>. Modified: patched from JetBrains Mono 2.304 with Nerd Fonts 3.5.1 (Mono variant).
- **Material Symbols** — Apache-2.0. Interface icons. License text: `licenses/Apache-2.0.txt`. Source: <https://github.com/google/material-design-icons>.
- **Debian logo** — CC-BY-SA-3.0. Debian distribution artwork. License text: `licenses/CC-BY-SA-3.0.txt`. Source: <https://www.debian.org/logos/>.
- **Ubuntu logo** — Ubuntu trademark terms. Ubuntu distribution artwork. License text: `licenses/ubuntu-trademark.txt`. Source: <https://ubuntu.com/legal/trademarks>.

- **JetBrains Mono Nerd Font 3.5.1 (JetBrains Mono 2.304)** — OFL-1.1。终端字体；图标字形沿用各自上游许可证。 许可证全文：`licenses/OFL-1.1-jetbrains-mono.txt`。 源码：<https://github.com/ryanoasis/nerd-fonts>。 修改说明：由 JetBrains Mono 2.304 经 Nerd Fonts 3.5.1 补丁生成（Mono 变体）。
- **Material Symbols** — Apache-2.0。界面图标。 许可证全文：`licenses/Apache-2.0.txt`。 源码：<https://github.com/google/material-design-icons>。
- **Debian logo** — CC-BY-SA-3.0。Debian 发行版标识。 许可证全文：`licenses/CC-BY-SA-3.0.txt`。 源码：<https://www.debian.org/logos/>。
- **Ubuntu logo** — Ubuntu 商标条款。Ubuntu 发行版标识。 许可证全文：`licenses/ubuntu-trademark.txt`。 源码：<https://ubuntu.com/legal/trademarks>。

## Remote web access / 远程访问网页

- **xterm.js (`@xterm/xterm` 5.5.0, `@xterm/addon-fit` 0.10.0)** — MIT License. Terminal emulator bundled into `app/src/main/assets/remote/` (license text in `app/src/main/assets/remote/licenses/xterm-MIT.txt`).

- **xterm.js（`@xterm/xterm` 5.5.0、`@xterm/addon-fit` 0.10.0）** — MIT 许可证。用于远程网页终端，打包至 `app/src/main/assets/remote/`（许可证全文见 `app/src/main/assets/remote/licenses/xterm-MIT.txt`）。
