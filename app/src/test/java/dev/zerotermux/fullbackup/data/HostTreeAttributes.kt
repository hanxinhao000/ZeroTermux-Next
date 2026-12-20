package dev.zerotermux.fullbackup.data

import dev.zerotermux.runtime.ZtRootHost
import java.nio.file.Files
import java.nio.file.Path

/**
 * [TreeAttributes] for tests on a Linux or macOS host: the mode through NIO's `unix:` view
 * (Android's NIO has none, the app uses `Os.chmod`) and the link times through the real
 * `ztroot utimes`, which skips the test where no C compiler is available.
 */
internal object HostTreeAttributes : TreeAttributes {
    override fun setMode(path: Path, mode: Int) {
        Files.setAttribute(path, "unix:mode", mode and 0xFFF)
    }

    override fun set(root: Path, links: List<LinkTime>) {
        if (links.isEmpty()) return
        ZtRootLinkTimes(ZtRootHost.program().path).set(root, links)
    }
}
