package dev.zerotermux.environment.data

import android.content.Context
import android.util.Log
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.TERMUX_FILES
import java.io.File
import java.io.FileInputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The on-device counterpart of [EnvironmentClonerTest]: it clones one real environment of
 * each packing runtime — PRoot, native Termux and chroot — through the production
 * [EnvironmentClones] graph, then proves the clone's tree matches the source's packed tops
 * byte for byte (sampled hashes), that the record copied the right fields and nothing it
 * should not have, that the clone starts and stops, that the source is untouched, that a
 * mid-stream cancel removes everything it wrote, and that the clones delete cleanly.
 *
 * Run it with
 *
 *   adb shell am instrument -w -e check clone dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 *
 * The instrumentation runs inside the app's process, so the cloner sees the same
 * filesDir, records and native libraries the app does. Clones are deleted before the check
 * ends; the source environments are never modified.
 */
internal object CloneCheck {

    private const val HASH_MAX_FILE_BYTES = 64L shl 20
    private const val SAMPLE_MODULUS = 100
    private const val START_TIMEOUT_MS = 240_000L
    private const val STOP_TIMEOUT_MS = 90_000L
    private const val RUNNING_TIMEOUT_MS = 30_000L
    private const val RECORD_FLUSH_MS = 2_000L

    /**
     * One filesystem entry's comparable facts. [hash] is null for directories and oversized
     * files, [UNREADABLE] for content the app may not open (a chroot environment's
     * execute-only suid binaries and root-only files); for a resolved symlink it is the
     * hash of the file the chain lands on. [link] keeps the normalized text only for
     * links that cannot be resolved on the host (guest-absolute targets, dangling chains);
     * [to] records what a resolved link lands on. [locked] marks entries under a directory
     * the app cannot list or a link chain it cannot follow — chroot's ownership restore
     * makes parts of the tree root-only, so their contents are not comparable facts.
     */
    private data class Sig(
        val type: Char,
        val size: Long,
        val perms: String,
        val link: String?,
        val hash: String?,
        val to: Char = ' ',
        val locked: Boolean = false,
    )

    fun run(app: Context): String = runBlocking {
        val filesDir = app.filesDir
        val cloner = EnvironmentClones.cloner(app)
        val backend = EnvironmentListing.backend(app)
        val report = StringBuilder()
        // Whatever the run managed to create is deleted on the way out, pass or fail:
        // a mid-check exception must not leak half-verified clones into the next run's
        // candidate list.
        val created = mutableSetOf<Long>()
        try {
            return@runBlocking runChecks(filesDir, cloner, backend, report, created)
        } finally {
            if (created.isNotEmpty()) {
                try {
                    backend.deleteAll(created)
                    // Record writes go through SharedPreferences.apply(); give the disk
                    // flush a moment before the instrumentation kills the process, or the
                    // deleted clones' records resurrect on the next launch.
                    delay(RECORD_FLUSH_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort cleanup; a leaked clone shows up in the next run's report.
                }
            }
        }
    }

    private suspend fun runChecks(
        filesDir: File,
        cloner: EnvironmentCloner,
        backend: EnvironmentBackend,
        report: StringBuilder,
        created: MutableSet<Long>,
    ): String {

        val candidates = backend.snapshot.value.environments.filter { it.isUserCreated }
        fun pick(
            runtime: RuntimeKind,
            rootfsOnly: Boolean = false,
            distribution: Distribution? = null,
        ) = candidates.firstOrNull {
            it.runtime == runtime && (!rootfsOnly || it.rootfs != null) &&
                (distribution == null || it.distribution == distribution)
        }
        val picks = listOfNotNull(
            // The task names Debian for the PRoot leg; fall back to any rootfs PRoot env.
            pick(RuntimeKind.PRoot, rootfsOnly = true, distribution = Distribution.Debian)
                ?: pick(RuntimeKind.PRoot, rootfsOnly = true),
            pick(RuntimeKind.Termux),
            pick(RuntimeKind.Chroot),
        )
        require(picks.size == 3) {
            "need one installed PRoot, Termux and chroot environment; found " +
                candidates.joinToString { "${it.distribution}/${it.runtime}#${it.id}" }
        }
        picks.forEach { env ->
            check(cloner.canClone(env)) { "canClone refused ${env.distribution}/${env.runtime}#${env.id}" }
        }

        // A chroot environment that never started still holds app-owned files: its
        // owners manifest only carries what the original archive declared, while an
        // export of it would see every file as a non-root owner and record them all.
        // Starting it once runs the ownership restore a real first session performs,
        // so the clone is compared against the state the packer actually reads.
        picks.filter { it.runtime == RuntimeKind.Chroot && it.startedAt == null }.forEach { env ->
            backend.start(env.id)
            awaitStatus(backend, env.id, EnvironmentStatus.Running, START_TIMEOUT_MS)
            backend.stop(env.id)
            awaitStatus(backend, env.id, EnvironmentStatus.Stopped, STOP_TIMEOUT_MS, allowReady = true)
            report.appendLine("warm-started #${env.id} for the ownership restore")
        }

        // Fingerprints of the packed tops before anything runs; the same walk runs again
        // on each clone and once more on the sources after the batch.
        val before = picks.associateWith { fingerprint(filesDir, it) }
        val results = cloner.cloneAll(picks)
        results.forEachIndexed { index, result ->
            val env = picks[index]
            check(result.outcome == EnvironmentClone.Outcome.Cloned) {
                "clone of ${env.distribution}/${env.runtime}#${env.id} ended ${result.outcome}"
            }
            report.appendLine(
                "cloned ${env.distribution}/${env.runtime}#${env.id} -> #${result.environmentId}",
            )
        }
        val clones = results.mapNotNull { it.environmentId }
        check(clones.size == 3 && clones.toSet().size == 3) { "clone ids not distinct: $clones" }
        created += clones

        clones.forEachIndexed { index, newId ->
            val source = picks[index]
            val clone = backend.snapshot.value.environments.single { it.id == newId }
            checkRecord(source, clone)
            check(environmentFilesPresent(filesDir, clone)) {
                "clone #$newId does not read as installed"
            }
            val diff = diffFingerprints(before.getValue(source), fingerprint(filesDir, clone))
            check(diff.isEmpty()) {
                "clone #$newId tree differs from #${source.id}:\n" + diff.take(20).joinToString("\n")
            }
            // A chroot rootfs's recorded owners live beside the tree; the clone's manifest
            // must carry the same entries the source's does.
            val srcManifest = File(filesDir, "environments/${source.id}/${ChrootOwnership.MANIFEST_NAME}")
            val cloneManifest = File(filesDir, "environments/$newId/${ChrootOwnership.MANIFEST_NAME}")
            check(srcManifest.isFile == cloneManifest.isFile) {
                "ownership manifest presence differs for #$newId"
            }
            if (srcManifest.isFile) {
                val srcOwners = ChrootOwnership.manifestEntries(srcManifest.readText())
                    .filterNot { it.path in SETUP_MANAGED_FILES }
                    .associateBy { it.path }
                val cloneOwners = ChrootOwnership.manifestEntries(cloneManifest.readText())
                    .filterNot { it.path in SETUP_MANAGED_FILES }
                    .associateBy { it.path }
                check(srcOwners == cloneOwners) {
                    val missing = srcOwners.keys - cloneOwners.keys
                    val extra = cloneOwners.keys - srcOwners.keys
                    val changed = srcOwners.keys.intersect(cloneOwners.keys)
                        .filter { srcOwners[it] != cloneOwners[it] }
                    "ownership manifest differs for #$newId: missing=${missing.take(5)}, extra=${extra.take(5)}, changed=${changed.take(5)}"
                }
            }
            report.appendLine(
                "verified #$newId (${clone.customName}): record fields, ${before.getValue(source).size} entries",
            )
        }

        // Every clone starts a real session and stops again.
        clones.forEach { newId ->
            backend.start(newId)
            awaitStatus(backend, newId, EnvironmentStatus.Running, START_TIMEOUT_MS)
            backend.stop(newId)
            awaitStatus(backend, newId, EnvironmentStatus.Stopped, STOP_TIMEOUT_MS, allowReady = true)
            report.appendLine("start/stop ok for #$newId")
        }

        // The sources read back identical: export only reads, and the clone never writes
        // into the source tree.
        picks.forEach { env ->
            val after = fingerprint(filesDir, env)
            check(after == before.getValue(env)) {
                "source #${env.id} changed during cloning"
            }
        }
        report.appendLine("sources unchanged")

        // The verified clones are deleted before the cancel leg: the cancel clone is as
        // large as the biggest source, and keeping all four trees on disk at once can
        // exhaust the device's free space.
        check(backend.deleteAll(clones.toSet())) { "clone cleanup delete failed" }
        clones.forEach { newId ->
            check(backend.snapshot.value.environments.none { it.id == newId }) {
                "clone #$newId record survived delete"
            }
        }
        created.removeAll(clones)
        report.appendLine("clones deleted")

        // A cancel mid-stream removes the record and every file the clone wrote. The
        // largest environment gives the cancel the longest stream to land inside.
        val cancelSource = picks.maxBy {
            directorySizeBytes(environmentRootfsDir(filesDir, it))
        }
        val envCount = backend.snapshot.value.environments.size
        val envDirs = File(filesDir, "environments").list()?.toSet().orEmpty()
        val cancelled = coroutineScope {
            val cancelJob = async { cloner.clone(cancelSource) }
            withTimeout(RUNNING_TIMEOUT_MS) {
                while (cloner.states.value[cancelSource.id] !is CloneJob.Running) delay(50)
            }
            cloner.cancel(cancelSource.id)
            cancelJob.await()
        }
        check(cancelled.outcome == EnvironmentClone.Outcome.Cancelled) {
            "cancelled clone ended ${cancelled.outcome}"
        }
        check(cancelled.environmentId == null) { "cancelled clone kept id ${cancelled.environmentId}" }
        check(backend.snapshot.value.environments.size == envCount) {
            "cancelled clone left a record behind"
        }
        val dirsAfter = File(filesDir, "environments").list()?.toSet().orEmpty()
        check(dirsAfter == envDirs) { "cancelled clone left environment dirs: ${dirsAfter - envDirs}" }
        report.appendLine("cancel removed the partial clone of #${cancelSource.id}")
        Log.i(TAG, report.toString())
        return "clone check passed:\n$report"
    }

    /** The record a clone must carry: source identity fields, fresh session/run state, duplicate-style name. */
    private fun checkRecord(source: LinuxEnvironment, clone: LinuxEnvironment) {
        check(clone.id != source.id) { "clone reused the source id" }
        check(clone.distribution == source.distribution) { "distribution differs" }
        check(clone.runtime == source.runtime) { "runtime differs" }
        check(clone.declaredRuntimes == source.declaredRuntimes) { "declaredRuntimes differs" }
        check(clone.profileId == source.profileId) { "profileId differs" }
        check(clone.rootfs == source.rootfs) { "rootfs source differs" }
        check(clone.pluginRuntime == source.pluginRuntime) { "pluginRuntime differs" }
        check(clone.osRelease == source.osRelease) { "osRelease differs" }
        check(clone.customName != null && clone.customName != source.customName) {
            "name ${clone.customName} is not a fresh duplicate-style name"
        }
        check(clone.lastUsedAt == null && clone.startedAt == null) {
            "clone inherited run state: lastUsedAt=${clone.lastUsedAt} startedAt=${clone.startedAt}"
        }
        check(clone.status !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Starting)) {
            "clone starts ${clone.status}"
        }
        check(clone.failure == null) { "clone carries a failure: ${clone.failure}" }
    }

    /** Polls the snapshot until [id] reaches [status] (or leaves Running/Starting when [allowReady]). */
    private suspend fun awaitStatus(
        backend: EnvironmentBackend,
        id: Long,
        status: EnvironmentStatus,
        timeoutMs: Long,
        allowReady: Boolean = false,
    ) {
        withTimeout(timeoutMs) {
            while (true) {
                val env = backend.snapshot.value.environments.firstOrNull { it.id == id }
                val current = env?.status
                if (!allowReady && env != null && current == EnvironmentStatus.Failed) {
                    throw IllegalStateException("environment #$id failed: ${env.failure}")
                }
                val done = if (allowReady) {
                    current != null && current !in setOf(EnvironmentStatus.Running, EnvironmentStatus.Starting)
                } else {
                    current == status
                }
                if (done) return@withTimeout
                delay(500)
            }
        }
    }

    /**
     * The comparable facts of everything the clone pipeline copies: for a distro the whole
     * `rootfs/` tree minus the tops export excludes, for Termux the `usr/` and `home/`
     * trees. Directory entries carry no hash; regular files carry a sampled SHA-256;
     * symlink targets are normalized so the per-environment id inside `.l2s` indirection
     * paths does not read as a difference. Keys are tree-relative with the packed top as
     * prefix ("bin/sh" for a distro rootfs, "usr/bin/sh" for Termux).
     */
    private fun fingerprint(filesDir: File, env: LinuxEnvironment): Map<String, Sig> {
        // (walk root, key prefix, excluded key prefixes) — one for a distro rootfs,
        // two for a Termux prefix. The excluded prefixes mirror what the exporter's tar
        // command leaves out: the mount-point tops plus the app's bound helper library.
        val roots = when (env.runtime) {
            RuntimeKind.Termux -> listOf(
                Triple(
                    termuxPrefixDir(filesDir, env.id).toPath(), "usr/",
                    emptySet<String>(),
                ),
                Triple(termuxHomeDir(filesDir, env.id).toPath(), "home/", emptySet<String>()),
            )
            else -> listOf(
                Triple(
                    environmentRootfsDir(filesDir, env).toPath(), "",
                    setOf("opt/zerotermux/lib") + SETUP_MANAGED_FILES,
                ),
            )
        }
        val excludedTops = if (env.runtime == RuntimeKind.Termux) {
            emptySet()
        } else {
            EnvironmentExporter.EXPORT_EXCLUDED_TOP
        }
        // Guest-absolute link targets resolve the way the unpacker re-anchors them:
        // inside the guest root they name paths in this environment's own tree. For a
        // distro that root is "/" mapped onto rootfs/; for Termux it is the com.termux
        // files dir mapped onto the environment directory (which holds usr/ and home/).
        val guestRoots = if (env.runtime == RuntimeKind.Termux) {
            listOf(TERMUX_FILES to termuxEnvDir(filesDir, env.id).toPath())
        } else {
            listOf("/" to environmentRootfsDir(filesDir, env).toPath())
        }
        val entries = LinkedHashMap<String, Sig>()
        val files = LinkedHashMap<String, File>()
        // Resolved-link target hashes, keyed by canonical path: hard-link groups put
        // dozens of names on one backing file, and each name's chain ends on the same
        // bytes — hashing once per target keeps the walk fast.
        val linkHashes = HashMap<String, String?>()
        roots.forEach { (root, prefix, excludedPrefixes) ->
            if (!Files.isDirectory(root)) return@forEach
            walkTree(
                root, prefix.removeSuffix("/"), excludedTops, excludedPrefixes,
                entries, files, linkHashes, guestRoots,
            )
        }
        hashSample(entries, files)
        return entries.toSortedMap()
    }

    /**
     * Records [dir]'s subtree under key prefix [rel]. A manual walk, not
     * Files.walkFileTree: the walker opens every directory's stream before the
     * visitor can skip it, and the bound helper library under `opt/zerotermux/lib`
     * is a mount the app cannot even list — it must be skipped by path, not by
     * failing the whole walk. Unreadable directories are skipped the same way:
     * neither side of the comparison can read them, so neither records them.
     *
     * ".l2s."/".proot.l2s." names are the link2symlink storage detail: the unpacker
     * re-derives those names from the tar's hard-link groups, so an environment that
     * already carries them comes back with one more generation of prefix. What a
     * guest sees is the resolved content, which the link signatures carry, so the
     * storage names themselves are not comparable facts.
     */
    private fun walkTree(
        dir: Path,
        rel: String,
        excludedTops: Set<String>,
        excludedPrefixes: Set<String>,
        entries: MutableMap<String, Sig>,
        files: MutableMap<String, File>,
        linkHashes: MutableMap<String, String?>,
        guestRoots: List<Pair<String, Path>>,
    ) {
        val stream = try {
            Files.newDirectoryStream(dir)
        } catch (_: Exception) {
            // A root-only directory (chroot's ownership restore makes /root and friends
            // unreadable to the app) still got its own entry from the parent walk; mark
            // it so the diff knows its subtree is unverifiable rather than missing.
            if (rel.isNotEmpty()) {
                entries[rel]?.let { entries[rel] = it.copy(locked = true) }
            }
            return
        }
        stream.use { children ->
            for (child in children) {
                val name = child.fileName.toString()
                if (name.startsWith(L2S_PREFIX) || name.startsWith(PROOT_L2S_PREFIX)) continue
                val childRel = if (rel.isEmpty()) name else "$rel/$name"
                if (childRel.substringBefore('/') in excludedTops ||
                    excludedPrefixes.any { childRel == it || childRel.startsWith("$it/") }
                ) {
                    continue
                }
                val attrs = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    continue
                }
                val sig = sig(child, attrs, linkHashes, guestRoots, excludedTops)
                entries[childRel] = sig
                if (sig.type == 'f') files[childRel] = child.toFile()
                if (attrs.isDirectory) {
                    walkTree(
                        child, childRel, excludedTops, excludedPrefixes,
                        entries, files, linkHashes, guestRoots,
                    )
                }
            }
        }
    }

    /**
     * Files RootfsSetup.configure writes or rewrites on every install — resolv.conf and
     * hosts are regenerated wholesale, /etc/group gets the app's aid_ entries appended,
     * pacman.conf gets its sandbox switches uncommented. The clone's unpack runs the same
     * setup, so these legitimately differ from whatever the source's last setup or runtime
     * left behind; they are setup output, not packed-tree facts.
     */
    private val SETUP_MANAGED_FILES = setOf(
        "etc/hosts", "etc/resolv.conf", "etc/group", "etc/pacman.conf",
    )

    /**
     * Fills [hash] on a deterministic per-path sample of regular files so the comparison
     * stays fast and — unlike an index stride — picks the same paths on both sides even
     * when their file sets differ (a locked directory hides entries on one side only).
     */
    private fun hashSample(entries: MutableMap<String, Sig>, files: Map<String, File>) {
        files.forEach { (rel, file) ->
            val sig = entries[rel] ?: return@forEach
            if (!sampled(rel) || sig.size > HASH_MAX_FILE_BYTES) return@forEach
            entries[rel] = sig.copy(hash = sha256(file) ?: UNREADABLE)
        }
    }

    /** Stable per-path coin flip: ~1 in [SAMPLE_MODULUS] files carry a content hash. */
    private fun sampled(key: String): Boolean =
        (key.hashCode() and Int.MAX_VALUE) % SAMPLE_MODULUS == 0

    private fun sig(
        file: Path,
        attrs: BasicFileAttributes,
        linkHashes: MutableMap<String, String?>,
        guestRoots: List<Pair<String, Path>>,
        excludedTops: Set<String>,
    ): Sig = when {
        attrs.isSymbolicLink -> linkSig(file, linkHashes, guestRoots, excludedTops)
        attrs.isDirectory -> Sig('d', 0, perms(file), null, null)
        attrs.isRegularFile -> Sig('f', attrs.size(), perms(file), null, null)
        else -> Sig('o', attrs.size(), perms(file), null, null)
    }

    /**
     * A symlink's comparable facts are what it resolves to, not the link text: PRoot's
     * link2symlink chains spell absolute host paths carrying the environment's own id,
     * guest-absolute links are re-anchored into relative ones on unpack, and the
     * unpacker may re-derive intermediate names — the text legitimately differs while
     * the bytes a guest reaches do not. The chain is followed on the host filesystem,
     * with absolute targets first tried literally and then inside the environment's
     * guest root (the same mapping [RootfsUnpack.writeLink] applies), and the final
     * target's kind, size and sampled hash are recorded. Links that cannot be resolved
     * (targets outside both the host and the guest root, dangling chains) keep their
     * normalized text instead.
     */
    private fun linkSig(
        link: Path,
        linkHashes: MutableMap<String, String?>,
        guestRoots: List<Pair<String, Path>>,
        excludedTops: Set<String>,
    ): Sig {
        val firstText = try {
            Files.readSymbolicLink(link).toString()
        } catch (e: AccessDeniedException) {
            return lockedLinkSig()
        } catch (_: Exception) {
            return Sig('l', 0, "", null, null, '?')
        }
        var current = link
        var text = firstText
        var hops = 0
        while (hops++ < MAX_LINK_HOPS) {
            val next = resolveLinkTarget(current, text, guestRoots)
                ?: return unresolvedLinkSig(firstText)
            if (isUnderExcludedTop(next, guestRoots, excludedTops)) {
                return unresolvedLinkSig(firstText)
            }
            if (Files.isSymbolicLink(next)) {
                current = next
                text = try {
                    Files.readSymbolicLink(next).toString()
                } catch (e: AccessDeniedException) {
                    return lockedLinkSig()
                } catch (_: Exception) {
                    return unresolvedLinkSig(firstText)
                }
                continue
            }
            val attrs = try {
                Files.readAttributes(next, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: AccessDeniedException) {
                // The chain lands inside a root-only directory: the target exists but its
                // facts are not readable, so the link is unverifiable rather than dangling.
                return lockedLinkSig()
            } catch (_: Exception) {
                return unresolvedLinkSig(firstText)
            }
            return when {
                attrs.isRegularFile -> Sig(
                    'l', attrs.size(), "", null,
                    if (attrs.size() > HASH_MAX_FILE_BYTES) {
                        null
                    } else {
                        linkHashes.getOrPut(next.toAbsolutePath().normalize().toString()) {
                            sha256(next.toFile()) ?: UNREADABLE
                        }
                    },
                    'f',
                )
                attrs.isDirectory -> Sig('l', 0, "", null, null, 'd')
                else -> Sig('l', attrs.size(), "", null, null, 'o')
            }
        }
        return unresolvedLinkSig(firstText)
    }

    /**
     * One link hop's candidate path, or null when [text] is not even a path. Relative
     * targets resolve against the link's own directory. Absolute targets try the literal
     * host path first — PRoot's `.l2s` links and `/system`-style binds are real host
     * paths — then each guest root in order, mirroring how the unpacker maps guest
     * paths into the tree. The returned path may still not exist; the caller's attribute
     * read decides that.
     */
    private fun resolveLinkTarget(current: Path, text: String, guestRoots: List<Pair<String, Path>>): Path? {
        val target = try {
            Paths.get(text)
        } catch (_: Exception) {
            return null
        }
        if (!target.isAbsolute) {
            return current.parent.resolve(target).normalize()
        }
        val literal = target.normalize()
        if (Files.exists(literal, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(literal)) {
            return literal
        }
        for ((prefix, root) in guestRoots) {
            val rel = when {
                prefix == "/" -> text.removePrefix("/")
                text == prefix -> ""
                text.startsWith("$prefix/") -> text.removePrefix("$prefix/")
                else -> continue
            }
            val candidate = root.resolve(rel).normalize()
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(candidate)) {
                return candidate
            }
        }
        return literal
    }

    /**
     * True when [target] lies under an excluded top-level directory (such as `run/` or
     * `tmp/`) inside any guest root: exports leave those directories empty, so a link
     * into them (e.g. `var/lock -> ../run/lock`) can only be compared by its link text.
     */
    private fun isUnderExcludedTop(
        target: Path,
        guestRoots: List<Pair<String, Path>>,
        excludedTops: Set<String>,
    ): Boolean {
        if (excludedTops.isEmpty()) return false
        val normalized = target.toAbsolutePath().normalize()
        return guestRoots.any { (_, root) ->
            val absRoot = root.toAbsolutePath().normalize()
            normalized.startsWith(absRoot) &&
                normalized != absRoot &&
                absRoot.relativize(normalized).getName(0).toString() in excludedTops
        }
    }

    private fun unresolvedLinkSig(text: String): Sig =
        Sig('l', 0, "", normalizeLink(text), null, '?')

    /** A link whose chain enters a directory the app cannot read; compared by type alone. */
    private fun lockedLinkSig(): Sig =
        Sig('l', 0, "", null, null, '?', locked = true)

    /** `.l2s` indirection links spell the environment's own id into their target; both sides
     *  legitimately differ there, so the id is normalized before comparing. */
    private fun normalizeLink(target: String): String =
        ENV_ID_IN_PATH.replace(target, "/environments/<ID>/")

    private val ENV_ID_IN_PATH = Regex("""/environments/\d+/""")

    private const val TAG = "CloneCheck"
    private const val MAX_LINK_HOPS = 32
    private const val L2S_PREFIX = ".l2s."
    private const val PROOT_L2S_PREFIX = ".proot.l2s."
    private const val UNREADABLE = "!"

    private fun perms(path: Path): String = try {
        Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
            .map { it.name }.sorted().joinToString(",")
    } catch (_: Exception) {
        ""
    }

    /** Null when the file cannot be opened — an unreadable entry is a fact, not a crash. */
    private fun sha256(file: File): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null
    }

    /** Human-readable first differences between two fingerprints of the same tree shape. */
    private fun diffFingerprints(
        expected: Map<String, Sig>,
        actual: Map<String, Sig>,
    ): List<String> {
        // Descendants of a directory the source side could not list have no expected
        // entries; the clone legitimately carries them, so they are not "extra".
        val lockedDirs = expected.filterValues { it.locked && it.type == 'd' }.keys
        fun underLockedDir(key: String) = lockedDirs.any { key.startsWith("$it/") }
        val out = mutableListOf<String>()
        (expected.keys - actual.keys).take(10).forEach { out += "missing in clone: $it" }
        (actual.keys - expected.keys).filterNot(::underLockedDir).take(10)
            .forEach { out += "extra in clone: $it" }
        expected.keys.intersect(actual.keys).forEach { key ->
            if (!sameSig(expected.getValue(key), actual.getValue(key)) && out.size < 30) {
                out += "differs: $key expected=${expected[key]} actual=${actual[key]}"
            }
        }
        return out
    }

    /**
     * Field-wise signature equality with one relaxation: an entry whose source carries no
     * permission bits at all (mode 000, like PRoot's locked `sdcard` mount point) cannot
     * round-trip — tar records the mode but the unpacker only applies owner rwx to
     * directories — so its mode is not a comparable fact. Everything else, content
     * included, still is.
     */
    private fun sameSig(expected: Sig, actual: Sig): Boolean {
        if (expected.type != actual.type || expected.size != actual.size) {
            return false
        }
        // An entry the app could not read on the source side keeps only its type and
        // mode as facts; content and link resolution are unverifiable there.
        if (expected.locked) {
            return expected.perms.isEmpty() || expected.perms == actual.perms
        }
        // A directory with no execute bit anywhere (PRoot's mode-000 sdcard mount point,
        // a chroot mount point stripped to 0666 by the runtime) cannot round-trip its
        // mode; files keep strict mode comparison. For normal directories, RootfsUnpack
        // always adds owner rwx (OWNER_RWX_MODE) so read-only dirs like 0555 become 0755.
        val permsWildcard = expected.perms.isEmpty() ||
            (expected.type == 'd' && "EXECUTE" !in expected.perms)
        if (!permsWildcard) {
            val expectedPerms = if (expected.type == 'd') {
                (expected.perms.split(',').filter { it.isNotEmpty() } +
                    listOf("OWNER_READ", "OWNER_WRITE", "OWNER_EXECUTE"))
                    .distinct().sorted().joinToString(",")
            } else {
                expected.perms
            }
            if (expectedPerms != actual.perms) {
                return false
            }
        }
        if (expected.link != actual.link || expected.to != actual.to) {
            return false
        }
        // UNREADABLE marks content that could not be opened on either side; two real
        // hashes must match, anything else paired with UNREADABLE is unverifiable.
        return expected.hash == actual.hash ||
            expected.hash == UNREADABLE || actual.hash == UNREADABLE
    }
}
