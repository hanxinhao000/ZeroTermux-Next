package dev.zerotermux.download.data

import dev.zerotermux.download.DownloadProgress
import dev.zerotermux.download.DownloadRequest
import dev.zerotermux.download.DownloadResult
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.NetworkState
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Downloads one file from the download sites and verifies it against the request's SHA-256.
 *
 * Files below [smallFileThresholdBytes] go through a single range request. Larger files are
 * split into segments of at least [minSegmentBytes]; workers start at [initialConnections]
 * and a coordinator adds [connectionGrowthStep] connections whenever the per-period
 * throughput grows by more than [speedGrowthRatio], up to [maxConnections]. Segments are
 * dealt to the sites round-robin.
 *
 * Built for weak networks (doc/runtime.md, "Download site and catalog"): progress is saved
 * to `<name>.part.json` every [stateSaveBytes] bytes or [stateSaveIntervalMs], whichever
 * comes first, so a cancelled or crashed download resumes at the exact byte; a connect
 * takes [connectTimeoutMs] and a read gap of [readTimeoutMs] drops the segment's
 * connection; transient failures retry with a delay that doubles from [retryBaseDelayMs]
 * up to [retryMaxDelayMs] plus jitter while alternating sites, and the whole download only
 * stops after [noProgressTimeoutMs] without a single received byte; while [networkState]
 * reports no network the download pauses and resumes by itself, and a change of
 * [NetworkState.networkId] rebuilds every connection at once; near the end the largest
 * remaining segment is split so idle connections share the tail; every response is checked
 * (206 with a matching Content-Range for ranges, 200 with Content-Length equal to the file
 * size for whole-file fetches, never text/html) before a byte is written; and when the
 * request carries [DownloadRequest.chunks] each finished 4 MiB-class block is hashed as it
 * completes and only bad blocks are fetched again.
 *
 * Only https URLs are used unless [allowInsecureHttp] is set for tests against local
 * servers. The caller must run this inside a foreground service for large downloads.
 */
internal class SegmentedDownloader(
    private val sites: List<DownloadSite>,
    private val allowInsecureHttp: Boolean = false,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val speedCheckIntervalMs: Long = DEFAULT_SPEED_CHECK_INTERVAL_MS,
    private val speedGrowthRatio: Double = DEFAULT_SPEED_GROWTH_RATIO,
    private val initialConnections: Int = DEFAULT_INITIAL_CONNECTIONS,
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val connectionGrowthStep: Int = DEFAULT_CONNECTION_GROWTH_STEP,
    private val smallFileThresholdBytes: Long = DEFAULT_SMALL_FILE_THRESHOLD_BYTES,
    private val minSegmentBytes: Long = DEFAULT_MIN_SEGMENT_BYTES,
    private val stateSaveIntervalMs: Long = DEFAULT_STATE_SAVE_INTERVAL_MS,
    private val stateSaveBytes: Long = DEFAULT_STATE_SAVE_BYTES,
    private val spaceMarginBytes: Long = DEFAULT_SPACE_MARGIN_BYTES,
    private val retryBaseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    private val retryMaxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    private val noProgressTimeoutMs: Long = DEFAULT_NO_PROGRESS_TIMEOUT_MS,
    private val stallCheckIntervalMs: Long = DEFAULT_STALL_CHECK_INTERVAL_MS,
    private val minSplitPartBytes: Long = DEFAULT_MIN_SPLIT_PART_BYTES,
    private val chunkMaxAttempts: Int = DEFAULT_CHUNK_MAX_ATTEMPTS,
    private val random: Random = Random.Default,
    private val networkState: Flow<NetworkState>? = null,
    private val availableSpaceBytes: (File) -> Long = Companion::defaultAvailableSpace,
) {
    init {
        require(sites.isNotEmpty()) { "at least one download site is required" }
        require(maxConnections >= 1) { "maxConnections must be positive" }
        require(initialConnections in 1..maxConnections) {
            "initialConnections must be within 1..maxConnections"
        }
        require(connectionGrowthStep >= 1) { "connectionGrowthStep must be positive" }
        require(smallFileThresholdBytes > 0 && minSegmentBytes > 0) { "size thresholds must be positive" }
        require(stateSaveIntervalMs > 0 && stateSaveBytes > 0) { "state save intervals must be positive" }
        require(retryBaseDelayMs > 0 && retryMaxDelayMs >= retryBaseDelayMs) {
            "retry delays must be positive and ordered"
        }
        require(noProgressTimeoutMs > 0 && stallCheckIntervalMs > 0) {
            "stall watchdog intervals must be positive"
        }
        require(minSplitPartBytes > 0) { "minSplitPartBytes must be positive" }
        require(chunkMaxAttempts >= 1) { "chunkMaxAttempts must be positive" }
    }

    /**
     * Starts fetching [request] into [targetFile]. The returned session exposes progress as a
     * flow and completes with the outcome; cancelling keeps the partial file for a later run.
     */
    fun download(request: DownloadRequest, targetFile: File): DownloadSession {
        val progressState = MutableStateFlow(
            DownloadProgress(0, request.size.coerceAtLeast(0), 0, 0),
        )
        val usableSites = sites.filter {
            allowInsecureHttp || it.rootUrl.startsWith("https://", ignoreCase = true)
        }
        val rejection = when {
            usableSites.isEmpty() -> "no download site uses an allowed scheme"
            request.path.isBlank() -> "download path is empty"
            request.size < 0 -> "download size is negative"
            !SHA256_HEX.matches(request.sha256.trim().lowercase()) -> "sha256 is not 64 hex characters"
            request.chunks != null && !validChunks(request) -> "chunks do not match the file size"
            else -> null
        }
        if (rejection != null) {
            return DownloadSession(progressState, completed(DownloadResult.IoError(rejection))) {}
        }
        val control = DownloadControl(
            sites = usableSites,
            allowInsecureHttp = allowInsecureHttp,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val completion = CompletableDeferred<DownloadResult>()
        val session = DownloadSession(progressState, completion) { control.cancel() }
        scope.launch {
            val result = try {
                execute(request, targetFile, control, progressState, this)
            } catch (e: Exception) {
                DownloadResult.IoError(e.message ?: e.javaClass.simpleName)
            }
            completion.complete(result)
        }
        return session
    }

    private fun completed(result: DownloadResult) =
        CompletableDeferred<DownloadResult>().apply { complete(result) }

    private fun validChunks(request: DownloadRequest): Boolean {
        val chunks = request.chunks ?: return true
        if (chunks.chunkSize <= 0) return false
        val expected = if (request.size <= 0) {
            0L
        } else {
            (request.size - 1) / chunks.chunkSize + 1
        }
        if (chunks.sha256.size.toLong() != expected) return false
        return chunks.sha256.all { SHA256_HEX.matches(it.trim().lowercase()) }
    }

    private suspend fun execute(
        request: DownloadRequest,
        targetFile: File,
        control: DownloadControl,
        progress: MutableStateFlow<DownloadProgress>,
        scope: CoroutineScope,
    ): DownloadResult {
        val parent = targetFile.absoluteFile.parentFile ?: File(".")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            return DownloadResult.IoError("cannot create directory ${parent.path}")
        }

        val partFile = File(parent, targetFile.name + ".part")
        val stateFile = File(parent, targetFile.name + ".part.json")
        val pool = SegmentPool()
        val stored = readState(stateFile)
        val resumable = stored != null &&
            stored.sha256.equals(request.sha256, true) &&
            stored.size == request.size &&
            partFile.isFile &&
            tilesFile(stored.segments, request.size)
        val storedCovered = if (resumable) {
            stored!!.segments.mapNotNull { segment ->
                val coveredEnd = segment.start + segment.done
                if (coveredEnd > segment.start) segment.start to coveredEnd else null
            }
        } else {
            emptyList()
        }
        // Chunk blocks the state claims complete still get one hash check: bytes
        // that failed verification may sit in the stored coverage, and trusting
        // them would surface only as a whole-file mismatch that wipes the download.
        val chunks = request.chunks
        val rejectedBlocks = if (resumable && chunks != null) {
            try {
                rejectedBlockRanges(
                    covered = storedCovered,
                    chunkSize = chunks.chunkSize,
                    expectedSha256 = chunks.sha256,
                    fileSize = request.size,
                    partFile = partFile,
                ) {
                    // The hash scan runs before the watchdog exists; a stopped
                    // download must not sit through the rest of it.
                    if (control.stopped()) throw AbortDownload()
                }
            } catch (e: AbortDownload) {
                // The stored coverage is the best byte count available before the
                // scan finishes; the next resume re-verifies whatever it claimed.
                return control.failed.get() ?: DownloadResult.Cancelled(
                    downloadedBytes = mergeHoles(storedCovered)
                        .sumOf { it.second - it.first },
                )
            }
        } else {
            emptyList()
        }
        val holes = mergeHoles(
            if (resumable) {
                remainingHoles(stored!!.segments) + rejectedBlocks
            } else {
                if (request.size > 0) listOf(0L to request.size) else emptyList()
            },
        )
        // Coverage the stored state vouches for, minus the rejected blocks; kept in
        // the persisted tiling so a resumed-then-cancelled download does not have
        // to re-fetch it again.
        val resumeCoverage = if (resumable) {
            subtractRanges(mergeHoles(storedCovered), rejectedBlocks)
        } else {
            emptyList()
        }

        // Only the bytes still missing need room: on resume the covered part is
        // already on disk, so checking the whole file again would reject downloads
        // that would actually fit.
        val missingBytes = holes.sumOf { it.second - it.first }
        val required = saturatingAdd(missingBytes, spaceMarginBytes)
        val available = availableSpaceBytes(parent)
        if (available < required) {
            return DownloadResult.InsufficientSpace(requiredBytes = required, availableBytes = available)
        }

        val ctx = DownloadContext(
            request = request,
            targetFile = targetFile,
            partFile = partFile,
            stateFile = stateFile,
            progress = progress,
            pool = pool,
            stateSaveIntervalMs = stateSaveIntervalMs,
            stateSaveBytes = stateSaveBytes,
            resumeCoverage = resumeCoverage,
            chunkTracker = request.chunks?.let { chunks ->
                ChunkTracker(
                    chunkSize = chunks.chunkSize,
                    expectedSha256 = chunks.sha256,
                    fileSize = request.size,
                    partFile = partFile,
                    pool = pool,
                    control = control,
                    maxAttempts = chunkMaxAttempts,
                )
            },
        )
        var terminal: DownloadResult? = null

        if (holes.isNotEmpty()) {
            // Bytes the stored segments already cover let chunk checks resume mid-file.
            if (resumable && ctx.chunkTracker != null) {
                ctx.chunkTracker.restoreCoverage(resumeCoverage)
            }
            // Below the small-file threshold the whole remaining hole is one segment,
            // which keeps small downloads on a single connection as documented.
            val planned = if (request.size < smallFileThresholdBytes) {
                holes.map { (start, end) -> DownloadSegment(start, end) }
            } else {
                planSegments(holes, maxConnections, minSegmentBytes)
            }
            pool.addAll(planned)
            try {
                RandomAccessFile(partFile, "rw").use { it.setLength(request.size) }
            } catch (e: IOException) {
                return DownloadResult.IoError(e.message ?: "cannot prepare ${partFile.path}")
            }
            ctx.totalDownloaded.set(request.size - holes.sumOf { it.second - it.first })
            persistState(ctx, control)
            emitProgress(ctx, control)
            // The network collector and the stall watchdog must outlive the ranged
            // coroutineScope: the collector never returns on its own and the watchdog
            // also guards the single-stream phase, so both hang off the outer scope.
            val networkJob: Job? = networkState?.let { flow ->
                // Undispatched: the collector reads the network's current state before the
                // workers start. Launched normally, a switch made while it was still waiting
                // for a thread arrived as its first value and was taken for the starting network.
                scope.launch(start = CoroutineStart.UNDISPATCHED) { collectNetwork(control, flow) }
            }
            val watchdogJob = scope.launch { stallWatchdog(control, ctx) }
            try {
                coroutineScope {
                    val spawned = AtomicInteger(0)
                    fun spawnUpTo(want: Int) {
                        while (true) {
                            val current = spawned.get()
                            if (current >= want) break
                            if (spawned.compareAndSet(current, current + 1)) {
                                launch { workerLoop(control, ctx) }
                            }
                        }
                    }
                    launch {
                        coordinator(control, ctx) { want -> spawnUpTo(want) }
                    }
                    spawnUpTo(initialConnections)
                }
                when {
                    control.cancelled.get() -> terminal = cancelledResult(ctx, control)
                    control.failed.get() != null -> terminal = control.failed.get()
                    control.streamFallback.get() -> terminal = streamPhase(control, ctx)
                }
            } finally {
                networkJob?.cancel()
                watchdogJob.cancel()
            }
            if (terminal != null) {
                persistState(ctx, control)
                return terminal
            }
        }
        return verifyAndFinish(ctx, control)
    }

    // region ranged download

    private suspend fun workerLoop(control: DownloadControl, ctx: DownloadContext) {
        while (!control.rangedStopped()) {
            val segment = ctx.pool.take() ?: return
            control.activeWorkers.incrementAndGet()
            emitProgress(ctx, control)
            try {
                downloadSegment(control, ctx, segment)
            } finally {
                control.activeWorkers.decrementAndGet()
                ctx.pool.finish(segment)
                emitProgress(ctx, control)
            }
        }
    }

    /**
     * Fetches one segment to completion, retrying transient failures with capped
     * exponential backoff plus jitter and alternating sites. There is no per-segment
     * retry cap and no site quarantine: the download-wide no-progress watchdog is the
     * only stop, matching doc/runtime.md.
     */
    private suspend fun downloadSegment(control: DownloadControl, ctx: DownloadContext, segment: DownloadSegment) {
        var delayMs = retryBaseDelayMs
        var lastSite: DownloadSite? = null
        while (true) {
            if (control.rangedStopped() || segment.dead) return
            control.awaitNetwork()
            if (control.rangedStopped() || segment.dead) return
            val epoch = control.epoch.get()
            val site = control.pickSite(lastSite, ranged = true)
            if (site == null) {
                if (control.allSitesRefused()) {
                    control.fail(DownloadResult.IoError(control.allRefusedMessage()))
                    return
                }
                // Every site answered a Range request with a plain 200.
                control.streamFallback.set(true)
                return
            }
            try {
                fetchRange(control, ctx, site, segment)
                if (segment.dead) return
                maybePersist(control, ctx)
                return
            } catch (e: AbortDownload) {
                return
            } catch (e: RangeNotHonored) {
                control.noteRangeIgnored(site)
                lastSite = site
            } catch (e: PermanentFailure) {
                control.fail(e.result)
                return
            } catch (e: SiteRefused) {
                control.noteRefused(site, e.code)
                lastSite = site
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // IOException covers transport and validation failures; RuntimeException
                // covers protocol edge cases inside HttpURLConnection. Both retry.
                if (control.rangedStopped() || segment.dead) return
                control.noteTransientError(site, e)
                lastSite = site
                control.sleepBackoff(jittered(delayMs), epoch, wakeOnFallback = true)
                delayMs = min(delayMs * 2, retryMaxDelayMs)
            }
        }
    }

    // endregion

    // region single stream fallback

    /**
     * One plain GET for the whole file, used when no site can serve ranges. A retry or a
     * later download starts the file over; returns null when the file is complete and
     * ready for the hash check. Shares the unified retry, backoff and stall rules.
     */
    private suspend fun streamPhase(control: DownloadControl, ctx: DownloadContext): DownloadResult? =
        coroutineScope {
            // The ranged coordinator has exited with the pool, so without this the
            // reported speed would stay at its last ranged-phase reading for the
            // whole single-stream run.
            val speedJob = launch { streamSpeedSampler(control, ctx) }
            try {
                streamPhaseLoop(control, ctx)
            } finally {
                speedJob.cancel()
            }
        }

    private suspend fun streamPhaseLoop(control: DownloadControl, ctx: DownloadContext): DownloadResult? {
        control.streamFallback.set(true)
        control.inStreamPhase.set(true)
        ctx.chunkTracker?.disable()
        var delayMs = retryBaseDelayMs
        var lastSite: DownloadSite? = null
        while (true) {
            if (control.cancelled.get()) return cancelledResult(ctx, control)
            control.failed.get()?.let { return it }
            control.awaitNetwork()
            if (control.cancelled.get()) return cancelledResult(ctx, control)
            control.failed.get()?.let { return it }
            val epoch = control.epoch.get()
            val site = control.pickSite(lastSite, ranged = false)
                ?: return DownloadResult.IoError(
                    if (control.allSitesRefused()) {
                        control.allRefusedMessage()
                    } else {
                        "no download site available"
                    },
                )
            try {
                streamAttempt(control, ctx, site)
                return null
            } catch (e: AbortDownload) {
                return stopResult(ctx, control)
            } catch (e: PermanentFailure) {
                control.fail(e.result)
                return e.result
            } catch (e: SiteRefused) {
                control.noteRefused(site, e.code)
                lastSite = site
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (control.stopped()) return stopResult(ctx, control)
                control.noteTransientError(site, e)
                lastSite = site
                ctx.streamDone.set(0)
                control.sleepBackoff(jittered(delayMs), epoch)
                delayMs = min(delayMs * 2, retryMaxDelayMs)
            }
        }
    }

    /**
     * Stream-phase throughput on the same [speedCheckIntervalMs] window the ranged
     * coordinator uses, published where [emitProgress] reads it. [DownloadContext.totalDownloaded]
     * counts every fetched byte including retried ones, so backoff periods decay the
     * reading toward zero the way they should.
     */
    private suspend fun streamSpeedSampler(control: DownloadControl, ctx: DownloadContext) {
        var lastBytes = ctx.totalDownloaded.get()
        var lastMs = System.nanoTime()
        while (!control.stopped()) {
            delay(speedCheckIntervalMs)
            if (control.stopped()) break
            val nowMs = System.nanoTime()
            val nowBytes = ctx.totalDownloaded.get()
            val elapsedMs = (nowMs - lastMs) / 1_000_000
            val speed = if (elapsedMs > 0) (nowBytes - lastBytes) * 1_000 / elapsedMs else 0L
            lastMs = nowMs
            lastBytes = nowBytes
            ctx.lastSpeedBytesPerSecond.set(speed)
            emitProgress(ctx, control)
        }
    }

    // endregion

    // region network, coordinator and stall watchdog

    /** Follows the caller-provided network flow: pause offline, rebuild on network change. */
    private suspend fun collectNetwork(control: DownloadControl, flow: Flow<NetworkState>) {
        var lastId: String? = null
        var wasAvailable = true
        flow.collect { state ->
            if (!state.available) {
                if (wasAvailable) control.noteOffline()
                wasAvailable = false
            } else {
                val changed = lastId != null && state.networkId != lastId
                if (!wasAvailable) {
                    control.noteOnline()
                    wasAvailable = true
                }
                if (changed) control.noteNetworkChanged()
            }
            lastId = state.networkId
        }
    }

    /**
     * The only coroutine that grows the worker pool and splits tail segments. It sleeps in
     * short slices so completion, splits and the connection cap all react within
     * [TICKER_WAKE_SLICE_MS]; connection growth is still measured per
     * [speedCheckIntervalMs].
     */
    private suspend fun coordinator(
        control: DownloadControl,
        ctx: DownloadContext,
        spawn: (Int) -> Unit,
    ) {
        var targetConnections = initialConnections
        var lastBytes = ctx.totalDownloaded.get()
        var lastTickMs = System.nanoTime()
        var previousPeriodSpeed = -1.0
        try {
            while (!control.rangedStopped() && !ctx.pool.allDone()) {
                delay(TICKER_WAKE_SLICE_MS)
                if (control.rangedStopped() || ctx.pool.allDone()) break
                maybeSplitTail(control, ctx)
                val nowMs = System.nanoTime()
                val elapsedMs = (nowMs - lastTickMs) / 1_000_000
                if (elapsedMs < speedCheckIntervalMs) continue
                lastTickMs = nowMs
                val nowBytes = ctx.totalDownloaded.get()
                val elapsedSeconds = elapsedMs / 1000.0
                val periodBytes = nowBytes - lastBytes
                lastBytes = nowBytes
                val periodSpeed = if (elapsedSeconds > 0) periodBytes / elapsedSeconds else 0.0
                ctx.lastSpeedBytesPerSecond.set(periodSpeed.toLong())
                if (previousPeriodSpeed >= 0 &&
                    periodSpeed > previousPeriodSpeed * (1.0 + speedGrowthRatio)
                ) {
                    targetConnections = min(targetConnections + connectionGrowthStep, maxConnections)
                }
                previousPeriodSpeed = periodSpeed
                emitProgress(ctx, control)
                spawn(targetConnections)
            }
        } finally {
            // Waiting workers must not hang once no work can still appear.
            ctx.pool.close()
        }
    }

    /**
     * Tail phase: fewer incomplete segments than idle workers means connections would
     * drain early, so the segment with the most bytes left is cut in half and its back
     * half joins the queue for a waiting worker. Each side stays at least
     * [minSplitPartBytes]. Files below [smallFileThresholdBytes] stay on the single
     * connection they were planned with, whatever the machine's speed.
     */
    private fun maybeSplitTail(control: DownloadControl, ctx: DownloadContext) {
        if (control.stopped()) return
        if (ctx.request.size < smallFileThresholdBytes) return
        val incomplete = ctx.pool.incompleteCount()
        val idle = ctx.pool.idleCount()
        if (incomplete >= idle) return
        val segment = ctx.pool.largestRemaining() ?: return
        val done = segment.done.get()
        val remaining = segment.endExclusive - (segment.start + done)
        if (remaining < 2 * minSplitPartBytes) return
        ctx.pool.split(segment, segment.start + done + remaining / 2)
    }

    /**
     * Stops the download when no byte arrives for [noProgressTimeoutMs] while the network
     * is up. Time spent offline does not count: the download is paused, not stalled.
     * The stream fallback is judged by the farthest offset reached, not bytes fetched:
     * a retry restarts at zero, so raw totals would keep growing on doomed attempts.
     */
    private suspend fun stallWatchdog(control: DownloadControl, ctx: DownloadContext) {
        var stallMs = 0L
        var lastBytes = progressBytes(control, ctx)
        var lastCheckMs = System.nanoTime()
        while (!control.stopped()) {
            delay(stallCheckIntervalMs)
            val nowMs = System.nanoTime()
            val elapsedMs = (nowMs - lastCheckMs) / 1_000_000
            lastCheckMs = nowMs
            if (control.stopped()) break
            // allDone cannot see a chunk redo coming: the hash check that re-queues
            // it runs after the last byte lands, and the stream phase has no pool
            // work at all. Only a fully idle, verify-free pool ends the watch;
            // streamFallback stays set through the single-stream phase.
            val verifying = ctx.chunkTracker?.hasInFlightVerifies() == true
            if (!control.streamFallback.get() && ctx.pool.allDone() && !verifying) break
            if (!control.networkAvailable.get()) continue
            val bytes = progressBytes(control, ctx)
            if (bytes != lastBytes || verifying) {
                lastBytes = bytes
                stallMs = 0
            } else {
                stallMs += elapsedMs
                if (stallMs >= noProgressTimeoutMs) {
                    val downloaded = if (control.inStreamPhase.get()) {
                        ctx.streamDone.get()
                    } else {
                        ctx.downloadedBytes()
                    }
                    control.fail(
                        DownloadResult.NoProgress(
                            downloadedBytes = downloaded,
                            message = "no bytes received for ${noProgressTimeoutMs}ms" +
                                (control.lastError.get()?.let { ": $it" } ?: ""),
                        ),
                    )
                    break
                }
            }
        }
    }

    /** The stall signal: real fetch traffic in ranged mode, best offset in stream mode. */
    private fun progressBytes(control: DownloadControl, ctx: DownloadContext): Long =
        if (control.inStreamPhase.get()) {
            ctx.streamBestOffset.get()
        } else {
            ctx.totalDownloaded.get()
        }

    // endregion

    private fun verifyAndFinish(ctx: DownloadContext, control: DownloadControl): DownloadResult {
        emitProgress(ctx, control)
        if (!ctx.partFile.isFile) {
            if (ctx.request.size != 0L) return DownloadResult.IoError("partial file missing")
            try {
                ctx.partFile.createNewFile()
            } catch (e: IOException) {
                return DownloadResult.IoError(e.message ?: "cannot create ${ctx.partFile.path}")
            }
        }
        val actual = try {
            sha256Hex(ctx.partFile)
        } catch (e: IOException) {
            return DownloadResult.IoError(e.message ?: "cannot read ${ctx.partFile.path}")
        }
        if (ctx.partFile.length() != ctx.request.size ||
            !actual.equals(ctx.request.sha256, ignoreCase = true)
        ) {
            ctx.partFile.delete()
            ctx.stateFile.delete()
            return DownloadResult.ChecksumMismatch(
                expectedSha256 = ctx.request.sha256.lowercase(),
                actualSha256 = actual,
            )
        }
        return try {
            Files.move(
                ctx.partFile.toPath(),
                ctx.targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            ctx.stateFile.delete()
            DownloadResult.Success(
                file = ctx.targetFile,
                singleConnectionFallback = control.streamFallback.get(),
            )
        } catch (e: IOException) {
            DownloadResult.IoError(e.message ?: "cannot move ${ctx.partFile.path}")
        }
    }

    private fun cancelledResult(ctx: DownloadContext, control: DownloadControl) =
        DownloadResult.Cancelled(
            downloadedBytes = if (control.inStreamPhase.get()) {
                ctx.streamDone.get()
            } else {
                ctx.downloadedBytes()
            },
        )

    private fun stopResult(ctx: DownloadContext, control: DownloadControl): DownloadResult =
        control.failed.get() ?: cancelledResult(ctx, control)

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    /** Adds up to 25% jitter so workers that failed together do not retry in lockstep. */
    private fun jittered(ms: Long): Long = ms + random.nextLong(maxOf(1L, ms / 4))

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        private const val DEFAULT_READ_TIMEOUT_MS = 20_000
        private const val DEFAULT_SPEED_CHECK_INTERVAL_MS = 3_000L
        private const val DEFAULT_SPEED_GROWTH_RATIO = 0.10
        private const val DEFAULT_INITIAL_CONNECTIONS = 8
        private const val DEFAULT_MAX_CONNECTIONS = 24
        private const val DEFAULT_CONNECTION_GROWTH_STEP = 4
        private const val DEFAULT_SMALL_FILE_THRESHOLD_BYTES = 4L * 1024 * 1024
        private const val DEFAULT_MIN_SEGMENT_BYTES = 1024L * 1024
        private const val DEFAULT_STATE_SAVE_INTERVAL_MS = 2_000L
        private const val DEFAULT_STATE_SAVE_BYTES = 256L * 1024
        private const val DEFAULT_SPACE_MARGIN_BYTES = 16L * 1024 * 1024
        private const val DEFAULT_RETRY_BASE_DELAY_MS = 1_000L
        private const val DEFAULT_RETRY_MAX_DELAY_MS = 30_000L
        private const val DEFAULT_NO_PROGRESS_TIMEOUT_MS = 300_000L
        private const val DEFAULT_STALL_CHECK_INTERVAL_MS = 1_000L
        private const val DEFAULT_MIN_SPLIT_PART_BYTES = 256L * 1024
        private const val DEFAULT_CHUNK_MAX_ATTEMPTS = 3
        private const val TICKER_WAKE_SLICE_MS = 50L
        private val SHA256_HEX = Regex("""[0-9a-fA-F]{64}""")

        private fun defaultAvailableSpace(dir: File): Long = dir.usableSpace
    }
}

/** Handle for one running download: progress as a flow, the outcome, and cancellation. */
internal class DownloadSession(
    val progress: Flow<DownloadProgress>,
    private val completion: CompletableDeferred<DownloadResult>,
    private val onCancel: () -> Unit,
) {
    /** Stops every connection; the partial file and its progress stay for a later run. */
    fun cancel() = onCancel()

    suspend fun await(): DownloadResult = completion.await()
}
