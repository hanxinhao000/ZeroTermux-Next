package io.zerotermux.next.download.data

import io.zerotermux.next.download.DownloadChunks
import io.zerotermux.next.download.DownloadProgress
import io.zerotermux.next.download.DownloadRequest
import io.zerotermux.next.download.DownloadResult
import io.zerotermux.next.download.DownloadSite
import io.zerotermux.next.download.NetworkState
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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
    private val sites: List<DownloadSite> = DownloadSite.ALL,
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
        val control = Control(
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
            } catch (e: CancellationException) {
                // The scope is only cancelled from outside; report it as a resumable stop.
                completion.complete(
                    DownloadResult.Cancelled(progressState.value.downloadedBytes),
                )
                throw e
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
        control: Control,
        progress: MutableStateFlow<DownloadProgress>,
        scope: CoroutineScope,
    ): DownloadResult {
        val parent = targetFile.absoluteFile.parentFile ?: File(".")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            return DownloadResult.IoError("cannot create directory ${parent.path}")
        }
        val required = saturatingAdd(request.size, spaceMarginBytes)
        val available = availableSpaceBytes(parent)
        if (available < required) {
            return DownloadResult.InsufficientSpace(requiredBytes = required, availableBytes = available)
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
        val holes = if (resumable) {
            remainingHoles(stored!!.segments)
        } else {
            if (request.size > 0) listOf(0L to request.size) else emptyList()
        }
        // Coverage the stored state vouches for; kept in the persisted tiling so a
        // resumed-then-cancelled download does not have to re-fetch it again.
        val resumeCoverage = if (resumable) {
            stored!!.segments.mapNotNull { segment ->
                val coveredEnd = segment.start + segment.done
                if (coveredEnd > segment.start) segment.start to coveredEnd else null
            }
        } else {
            emptyList()
        }

        val ctx = Context(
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
                ctx.chunkTracker.restoreCoverage(
                    stored!!.segments.map { it.start to it.start + it.done },
                )
            }
            // Below the small-file threshold the whole remaining hole is one segment,
            // which keeps small downloads on a single connection as documented.
            val planned = if (request.size < smallFileThresholdBytes) {
                holes.map { (start, end) -> Segment(start, end) }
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
                scope.launch { collectNetwork(control, flow) }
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

    private suspend fun workerLoop(control: Control, ctx: Context) {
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
    private suspend fun downloadSegment(control: Control, ctx: Context, segment: Segment) {
        var delayMs = retryBaseDelayMs
        var lastSite: DownloadSite? = null
        while (true) {
            if (control.rangedStopped() || segment.dead) return
            control.awaitNetwork()
            if (control.rangedStopped() || segment.dead) return
            val epoch = control.epoch.get()
            val site = pickSite(control, lastSite, ranged = true)
            if (site == null) {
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

    /** One HTTP Range request for the segment's remaining bytes; throws on any problem. */
    private suspend fun fetchRange(control: Control, ctx: Context, site: DownloadSite, segment: Segment) {
        val from = segment.start + segment.done.get()
        if (from >= segment.endExclusive) return
        val conn = openConnection(
            control,
            ctx.request.path,
            site,
            "bytes=$from-${segment.endExclusive - 1}",
        ) { segment.activeConn = it }
        try {
            when (conn.responseCode) {
                206 -> {
                    validateRangeResponse(conn, from, segment.endExclusive - 1, ctx.request.size)
                    copyRange(control, ctx, conn, segment, from)
                }
                200 -> throw RangeNotHonored()
                429 -> throw TransientHttp("HTTP 429")
                in 500..599 -> throw TransientHttp("HTTP ${conn.responseCode}")
                else -> throw PermanentFailure(DownloadResult.IoError("HTTP ${conn.responseCode}"))
            }
        } finally {
            segment.activeConn = null
            control.untrack(conn)
            runCatching { conn.disconnect() }
        }
    }

    /** A 206 must carry a Content-Range matching the request and the file size, and never HTML. */
    private fun validateRangeResponse(
        conn: HttpURLConnection,
        from: Long,
        toInclusive: Long,
        size: Long,
    ) {
        val header = conn.getHeaderField("Content-Range")
            ?: throw ValidationFailed("missing Content-Range")
        val match = CONTENT_RANGE.find(header)
            ?: throw ValidationFailed("unparseable Content-Range: $header")
        val start = match.groupValues[1].toLong()
        val end = match.groupValues[2].toLong()
        val total = match.groupValues[3].toLong()
        if (start != from || end != toInclusive || total != size) {
            throw ValidationFailed(
                "Content-Range $header does not match bytes=$from-$toInclusive/$size",
            )
        }
        rejectHtml(conn)
        val length = conn.contentLengthLong
        if (length >= 0 && length != toInclusive - from + 1) {
            throw ValidationFailed("Content-Length $length does not match the range")
        }
    }

    /** A whole-file 200 must declare Content-Length equal to the expected size, and never HTML. */
    private fun validateStreamResponse(conn: HttpURLConnection, size: Long) {
        if (conn.contentLengthLong != size) {
            throw ValidationFailed(
                "Content-Length ${conn.contentLengthLong} does not match size $size",
            )
        }
        rejectHtml(conn)
    }

    /** A text/html body is a sign-in or error page, never the file; fail before writing. */
    private fun rejectHtml(conn: HttpURLConnection) {
        val type = conn.getHeaderField("Content-Type") ?: return
        if (type.startsWith("text/html", ignoreCase = true)) {
            throw ValidationFailed("server returned a web page instead of the file")
        }
    }

    private fun copyRange(
        control: Control,
        ctx: Context,
        conn: HttpURLConnection,
        segment: Segment,
        from: Long,
    ) {
        var received = 0L
        conn.inputStream.use { input ->
            RandomAccessFile(ctx.partFile, "rw").use { raf ->
                raf.seek(from)
                val buffer = ByteArray(IO_BUFFER_BYTES)
                while (true) {
                    if (control.rangedStopped()) throw AbortDownload()
                    if (segment.dead) return
                    // endExclusive may shrink when the tail split fires; never write past it.
                    val limit = segment.endExclusive - (from + received)
                    if (limit <= 0) return
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), limit).toInt())
                    if (read < 0) break
                    try {
                        raf.write(buffer, 0, read)
                    } catch (e: IOException) {
                        throw PermanentFailure(
                            DownloadResult.IoError("cannot write ${ctx.partFile.path}: ${e.message}"),
                        )
                    }
                    received += read
                    segment.done.addAndGet(read.toLong())
                    ctx.totalDownloaded.addAndGet(read.toLong())
                    val tracker = ctx.chunkTracker
                    if (tracker != null) {
                        tracker.addWritten(from + received - read, read).forEach { tracker.verify(it) }
                    }
                    emitProgress(ctx, control)
                    maybePersist(control, ctx)
                }
            }
        }
        if (control.rangedStopped()) throw AbortDownload()
        if (segment.dead) return
        if (from + received < segment.endExclusive) {
            throw IOException("short read: got $received of ${segment.endExclusive - from} bytes")
        }
    }

    // endregion

    // region single stream fallback

    /**
     * One plain GET for the whole file, used when no site can serve ranges. A retry or a
     * later download starts the file over; returns null when the file is complete and
     * ready for the hash check. Shares the unified retry, backoff and stall rules.
     */
    private suspend fun streamPhase(control: Control, ctx: Context): DownloadResult? {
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
            val site = pickSite(control, lastSite, ranged = false)
                ?: return DownloadResult.IoError("no download site available")
            try {
                streamAttempt(control, ctx, site)
                return null
            } catch (e: AbortDownload) {
                return stopResult(ctx, control)
            } catch (e: PermanentFailure) {
                control.fail(e.result)
                return e.result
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

    private suspend fun streamAttempt(control: Control, ctx: Context, site: DownloadSite) {
        ctx.streamDone.set(0)
        val conn = openConnection(control, ctx.request.path, site, range = null)
        try {
            when (conn.responseCode) {
                200 -> {
                    validateStreamResponse(conn, ctx.request.size)
                    copyStream(control, ctx, conn)
                }
                429 -> throw TransientHttp("HTTP 429")
                in 500..599 -> throw TransientHttp("HTTP ${conn.responseCode}")
                else -> throw PermanentFailure(
                    DownloadResult.IoError("HTTP ${conn.responseCode}"),
                )
            }
        } finally {
            control.untrack(conn)
            runCatching { conn.disconnect() }
        }
    }

    private fun copyStream(control: Control, ctx: Context, conn: HttpURLConnection) {
        var received = 0L
        conn.inputStream.use { input ->
            RandomAccessFile(ctx.partFile, "rw").use { raf ->
                raf.seek(0)
                val buffer = ByteArray(IO_BUFFER_BYTES)
                while (true) {
                    if (control.stopped()) throw AbortDownload()
                    val read = input.read(buffer)
                    if (read < 0) break
                    try {
                        raf.write(buffer, 0, read)
                    } catch (e: IOException) {
                        throw PermanentFailure(
                            DownloadResult.IoError("cannot write ${ctx.partFile.path}: ${e.message}"),
                        )
                    }
                    received += read
                    ctx.streamDone.set(received)
                    ctx.totalDownloaded.addAndGet(read.toLong())
                    emitProgress(ctx, control)
                    maybePersist(control, ctx)
                }
            }
        }
        if (control.stopped()) throw AbortDownload()
        if (received != ctx.request.size) {
            throw IOException("short read: got $received of ${ctx.request.size} bytes")
        }
    }

    // endregion

    // region network, coordinator and stall watchdog

    /** Follows the caller-provided network flow: pause offline, rebuild on network change. */
    private suspend fun collectNetwork(control: Control, flow: Flow<NetworkState>) {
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
        control: Control,
        ctx: Context,
        spawn: (Int) -> Unit,
    ) {
        var targetConnections = initialConnections
        var lastBytes = ctx.totalDownloaded.get()
        var lastTickMs = System.currentTimeMillis()
        var previousPeriodSpeed = -1.0
        try {
            while (!control.rangedStopped() && !ctx.pool.allDone()) {
                delay(TICKER_WAKE_SLICE_MS)
                if (control.rangedStopped() || ctx.pool.allDone()) break
                maybeSplitTail(control, ctx)
                val nowMs = System.currentTimeMillis()
                val elapsedMs = nowMs - lastTickMs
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
     * [minSplitPartBytes].
     */
    private fun maybeSplitTail(control: Control, ctx: Context) {
        if (control.stopped()) return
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
     */
    private suspend fun stallWatchdog(control: Control, ctx: Context) {
        var stallMs = 0L
        var lastBytes = ctx.totalDownloaded.get()
        var lastCheckMs = System.currentTimeMillis()
        while (!control.stopped() && !ctx.pool.allDone()) {
            delay(stallCheckIntervalMs)
            val nowMs = System.currentTimeMillis()
            val elapsedMs = nowMs - lastCheckMs
            lastCheckMs = nowMs
            if (control.stopped() || ctx.pool.allDone()) break
            if (!control.networkAvailable.get()) continue
            val bytes = ctx.totalDownloaded.get()
            if (bytes != lastBytes) {
                lastBytes = bytes
                stallMs = 0
            } else {
                stallMs += elapsedMs
                if (stallMs >= noProgressTimeoutMs) {
                    val downloaded = if (control.inStreamPhase.get()) {
                        ctx.streamDone.get()
                    } else {
                        ctx.pool.downloadedBytes()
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

    // endregion

    // region plan, resume state and progress

    /**
     * Turns undownloaded holes into fetch segments. Each hole is split into at most
     * [maxConnections] parts; a hole smaller than [minSegmentBytes] stays one segment.
     */
    private fun planSegments(
        holes: List<Pair<Long, Long>>,
        maxConnections: Int,
        minSegmentBytes: Long,
    ): List<Segment> {
        val segments = mutableListOf<Segment>()
        for ((holeStart, holeEnd) in mergeHoles(holes)) {
            val holeLength = holeEnd - holeStart
            if (holeLength <= 0) continue
            val parts = if (holeLength >= minSegmentBytes * maxConnections) {
                maxConnections
            } else {
                (holeLength / minSegmentBytes).toInt().coerceAtLeast(1)
            }
            val base = holeLength / parts
            var remainder = (holeLength % parts).toInt()
            var position = holeStart
            repeat(parts) {
                val extra = if (remainder > 0) {
                    remainder--
                    1L
                } else {
                    0L
                }
                val length = base + extra
                segments += Segment(position, position + length)
                position += length
            }
        }
        return segments
    }

    /** Adjacent holes become one range so a resumed download keeps as much parallelism as possible. */
    private fun mergeHoles(holes: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        val sorted = holes.filter { it.second > it.first }.sortedBy { it.first }
        val merged = mutableListOf<Pair<Long, Long>>()
        for (hole in sorted) {
            val last = merged.lastOrNull()
            if (last != null && hole.first <= last.second) {
                merged[merged.lastIndex] = last.first to maxOf(last.second, hole.second)
            } else {
                merged += hole
            }
        }
        return merged
    }

    /** The parts of stored segments that still need bytes, as [start, endExclusive) pairs. */
    private fun remainingHoles(stored: List<StoredSegment>): List<Pair<Long, Long>> =
        stored.mapNotNull { segment ->
            val length = segment.endExclusive - segment.start
            val done = segment.done.coerceIn(0, length)
            if (done < length) (segment.start + done) to segment.endExclusive else null
        }

    /**
     * Stored segments must cover the whole file exactly once for resume to be trustworthy;
     * the file is rewritten with completed gaps filled in, so this always holds.
     */
    private fun tilesFile(segments: List<StoredSegment>, size: Long): Boolean {
        if (segments.isEmpty()) return size == 0L
        var expected = 0L
        for (segment in segments) {
            if (segment.start != expected || segment.endExclusive <= segment.start ||
                segment.endExclusive > size ||
                segment.done !in 0..(segment.endExclusive - segment.start)
            ) {
                return false
            }
            expected = segment.endExclusive
        }
        return expected == size
    }

    /**
     * The coverage to persist: the union of every live segment's written prefix, tiled
     * over [0, size). Covered intervals become fully-done segments and the gaps between
     * them become empty ones, so the file always tiles exactly once even when a chunk
     * redo overlaps a segment that already completed. The next run derives its holes
     * from the gaps.
     */
    private fun tilingSegments(ctx: Context): List<Segment> {
        val size = ctx.request.size
        val poolCovered = ctx.pool.snapshot()
            .filter { !it.dead }
            .mapNotNull { segment ->
                val coveredEnd = minOf(segment.start + segment.done.get(), segment.endExclusive, size)
                val coveredStart = segment.start.coerceIn(0, size)
                if (coveredEnd > coveredStart) coveredStart to coveredEnd else null
            }
        val covered = (ctx.resumeCoverage + poolCovered).sortedBy { it.first }
        val merged = mutableListOf<Pair<Long, Long>>()
        for ((start, end) in covered) {
            val lastIndex = merged.lastIndex
            val last = merged.lastOrNull()
            if (last != null && start <= last.second) {
                merged[lastIndex] = last.first to maxOf(last.second, end)
            } else {
                merged += start to end
            }
        }
        val result = mutableListOf<Segment>()
        var position = 0L
        for ((start, end) in merged) {
            if (start > position) result += Segment(position, start)
            result += Segment(start, end).also { it.done.set(end - start) }
            position = end
        }
        if (position < size) result += Segment(position, size)
        return result
    }

    private fun emitProgress(ctx: Context, control: Control) {
        val inStream = control.inStreamPhase.get()
        ctx.progress.value = DownloadProgress(
            downloadedBytes = if (inStream) ctx.streamDone.get() else ctx.pool.downloadedBytes(),
            totalBytes = ctx.request.size,
            connectionCount = if (inStream) 1 else control.activeWorkers.get(),
            speedBytesPerSecond = ctx.lastSpeedBytesPerSecond.get(),
        )
    }

    private fun persistState(ctx: Context, control: Control) {
        synchronized(ctx.stateLock) {
            val segments = if (control.inStreamPhase.get()) {
                listOf(
                    Segment(0, ctx.request.size).also { it.done.set(ctx.streamDone.get()) },
                )
            } else {
                tilingSegments(ctx)
            }
            val json = stateJson(ctx.request, segments)
            val temporary = File(ctx.stateFile.path + ".tmp")
            try {
                temporary.writeText(json)
                Files.move(
                    temporary.toPath(),
                    ctx.stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: IOException) {
                // Progress persistence is best-effort; the download itself continues.
            } finally {
                temporary.delete()
            }
        }
    }

    private fun stateJson(request: DownloadRequest, segments: List<Segment>): String = buildString {
        append("{\"sha256\":\"").append(request.sha256.lowercase())
        append("\",\"size\":").append(request.size)
        append(",\"segments\":[")
        segments.forEachIndexed { index, segment ->
            if (index > 0) append(',')
            append("{\"s\":").append(segment.start)
                .append(",\"e\":").append(segment.endExclusive)
                .append(",\"d\":").append(segment.done.get())
                .append('}')
        }
        append("]}")
    }

    private fun readState(file: File): StoredState? {
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (e: IOException) {
            return null
        }
        val sha = STATE_SHA256.find(text)?.groupValues?.get(1) ?: return null
        val size = STATE_SIZE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val segments = STATE_SEGMENT.findAll(text).map { match ->
            StoredSegment(
                start = match.groupValues[1].toLong(),
                endExclusive = match.groupValues[2].toLong(),
                done = match.groupValues[3].toLong(),
            )
        }.toList()
        return StoredState(sha, size, segments)
    }

    /** Persists at most every [Context.stateSaveBytes] new bytes or [Context.stateSaveIntervalMs]. */
    private fun maybePersist(control: Control, ctx: Context) {
        val now = System.currentTimeMillis()
        val written = if (control.inStreamPhase.get()) {
            ctx.streamDone.get()
        } else {
            ctx.totalDownloaded.get()
        }
        if (now - ctx.lastPersistMs >= ctx.stateSaveIntervalMs ||
            written - ctx.lastPersistBytes >= ctx.stateSaveBytes
        ) {
            ctx.lastPersistMs = now
            ctx.lastPersistBytes = written
            persistState(ctx, control)
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun sha256Range(file: File, start: Long, length: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buffer = ByteArray(minOf(IO_BUFFER_BYTES.toLong(), length).toInt())
            var remaining = length
            while (remaining > 0) {
                val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw IOException("unexpected end of file")
                digest.update(buffer, 0, read)
                remaining -= read
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun verifyAndFinish(ctx: Context, control: Control): DownloadResult {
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

    // endregion

    /**
     * Opens a GET connection and follows redirects itself, checking the scheme of every hop,
     * so a site cannot bounce the download onto a protocol the configuration forbids. The
     * returned connection already has its response; intermediate hops are closed.
     */
    private fun openConnection(
        control: Control,
        path: String,
        site: DownloadSite,
        range: String?,
        onOpen: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var url = try {
            URL(site.rootUrl.removeSuffix("/") + "/" + path.removePrefix("/"))
        } catch (e: MalformedURLException) {
            throw PermanentFailure(DownloadResult.IoError("bad download URL: ${e.message}"))
        }
        var redirects = 0
        while (true) {
            if (!control.allows(url)) {
                throw PermanentFailure(DownloadResult.IoError("disallowed URL $url"))
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = control.connectTimeoutMs
                readTimeout = control.readTimeoutMs
                if (range != null) setRequestProperty("Range", range)
            }
            control.track(conn)
            // Runs before responseCode so a tail split can already drop a connection
            // that is still waiting for its headers.
            onOpen(conn)
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                control.untrack(conn)
                conn.disconnect()
                throw e
            } catch (e: RuntimeException) {
                control.untrack(conn)
                conn.disconnect()
                throw e
            }
            if (code !in REDIRECT_CODES) return conn
            val location = conn.getHeaderField("Location")
            control.untrack(conn)
            conn.disconnect()
            if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                throw IOException("cannot follow redirect to $location")
            }
            redirects++
            url = try {
                URL(url, location)
            } catch (e: MalformedURLException) {
                throw PermanentFailure(DownloadResult.IoError("bad redirect URL: ${e.message}"))
            }
        }
    }

    /** Round-robin site pick; retries pass the failed site as [exclude] to switch sites. */
    private fun pickSite(control: Control, exclude: DownloadSite?, ranged: Boolean): DownloadSite? {
        val candidates = control.sites.filter { site ->
            !(ranged && control.siteNoRange(site))
        }
        if (candidates.isEmpty()) return null
        val start = control.siteCursor.getAndIncrement()
        val ordered = (0 until candidates.size).map { candidates[(start + it) % candidates.size] }
        return ordered.firstOrNull { it != exclude } ?: ordered.first()
    }

    private fun cancelledResult(ctx: Context, control: Control) =
        DownloadResult.Cancelled(
            downloadedBytes = if (control.inStreamPhase.get()) {
                ctx.streamDone.get()
            } else {
                ctx.pool.downloadedBytes()
            },
        )

    private fun stopResult(ctx: Context, control: Control): DownloadResult =
        control.failed.get() ?: cancelledResult(ctx, control)

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    /** Adds up to 25% jitter so workers that failed together do not retry in lockstep. */
    private fun jittered(ms: Long): Long = ms + random.nextLong(maxOf(1L, ms / 4))

    private class Segment(start: Long, endExclusive: Long) {
        val start = start
        /** Shrinks when a tail split hands the back half to another worker. */
        @Volatile
        var endExclusive = endExclusive
        val done = AtomicLong(0)
        /** Set when a tail split replaced this segment; its halves carry the coverage. */
        @Volatile
        var dead = false
        /** The in-flight connection, so a split can drop it immediately. */
        @Volatile
        var activeConn: HttpURLConnection? = null
        val length: Long get() = endExclusive - start
    }

    private class StoredSegment(val start: Long, val endExclusive: Long, val done: Long)

    private class StoredState(val sha256: String, val size: Long, val segments: List<StoredSegment>)

    /** Internal stop signal: cancel or a terminal failure already recorded. */
    private class AbortDownload : Exception()

    /** The server answered a Range request with a plain 200 instead of 206. */
    private class RangeNotHonored : Exception()

    /** A response that must not reach the file: bad range, wrong length or an HTML page. */
    private class ValidationFailed(message: String) : IOException(message)

    /** Retryable HTTP status (429 or 5xx) that is not an IOException by itself. */
    private class TransientHttp(message: String) : IOException(message)

    /** A failure that ends the download; [result] is the terminal outcome. */
    private class PermanentFailure(val result: DownloadResult) : Exception()

    /**
     * The work queue and registry for one download. Pending segments are handed to waiting
     * workers; finished ones stay in [allSegments] so tiling and progress still see them.
     * A worker waiting in [take] suspends on [tickle] until work, a split or the close
     * arrives; [closed] only blocks empty waits, offered work is always takeable.
     */
    private class SegmentPool {
        private val lock = Any()
        private val pending = ArrayDeque<Segment>()
        private val active = HashSet<Segment>()
        private val allSegments = mutableListOf<Segment>()
        private var closed = false
        private val waiting = AtomicInteger(0)
        val tickle = MutableStateFlow(0)

        fun addAll(segments: List<Segment>) {
            synchronized(lock) {
                allSegments += segments
                pending.addAll(segments)
            }
            tickle.update { it + 1 }
        }

        fun offer(segment: Segment) {
            synchronized(lock) {
                allSegments += segment
                pending.addLast(segment)
            }
            tickle.update { it + 1 }
        }

        fun close() {
            synchronized(lock) { closed = true }
            tickle.update { it + 1 }
        }

        /** Next segment to fetch, or null once closed or fully done. Suspends while empty. */
        suspend fun take(): Segment? {
            while (true) {
                var result: Segment? = null
                var exit = false
                var version = 0
                var waited = false
                synchronized(lock) {
                    while (pending.isNotEmpty()) {
                        val candidate = pending.pollFirst() ?: break
                        if (!candidate.dead && candidate.done.get() < candidate.length) {
                            active += candidate
                            result = candidate
                            break
                        }
                    }
                    if (result == null) {
                        if (closed || allDoneLocked()) {
                            exit = true
                        } else {
                            waiting.incrementAndGet()
                            waited = true
                            version = tickle.value
                        }
                    }
                }
                if (result != null) return result
                if (exit) return null
                try {
                    tickle.first { it != version }
                } finally {
                    if (waited) waiting.decrementAndGet()
                }
            }
        }

        /** Marks a segment as no longer in flight; closes the pool when nothing is left. */
        fun finish(segment: Segment) {
            synchronized(lock) {
                active -= segment
                if (allDoneLocked()) closed = true
            }
            tickle.update { it + 1 }
        }

        private fun allDoneLocked(): Boolean =
            allSegments.none { !it.dead && it.done.get() < it.length }

        fun allDone(): Boolean = synchronized(lock) { allDoneLocked() }

        /** Segments still missing bytes, pending or in flight. */
        fun incompleteCount(): Int = synchronized(lock) {
            (pending + active).count { !it.dead && it.done.get() < it.length }
        }

        /** Workers parked in [take]; these are the connections free for tail work. */
        fun idleCount(): Int = waiting.get()

        /** The incomplete segment with the most bytes left, for tail splitting. */
        fun largestRemaining(): Segment? = synchronized(lock) {
            (pending + active)
                .filter { !it.dead && it.done.get() < it.length }
                .maxByOrNull { it.endExclusive - (it.start + it.done.get()) }
        }

        /**
         * Cuts [segment] at [mid]: the front keeps its progress and the back becomes a new
         * queued segment. Safe on in-flight segments because writes are capped at the new
         * endExclusive before the connection is dropped.
         */
        fun split(segment: Segment, mid: Long): Boolean {
            val front: Segment
            val back: Segment
            synchronized(lock) {
                if (segment.dead || segment.done.get() >= mid - segment.start ||
                    mid >= segment.endExclusive
                ) {
                    return false
                }
                val done = segment.done.get()
                front = Segment(segment.start, mid).also { it.done.set(done) }
                back = Segment(mid, segment.endExclusive)
                segment.dead = true
                segment.endExclusive = mid
                allSegments += front
                allSegments += back
                pending.addLast(front)
                pending.addLast(back)
            }
            segment.activeConn?.disconnect()
            tickle.update { it + 1 }
            return true
        }

        /** Bytes confirmed written, for progress; dead segments are excluded. */
        fun downloadedBytes(): Long = synchronized(lock) {
            allSegments
                .filter { !it.dead }
                .sumOf { minOf(it.done.get(), it.length) }
        }

        fun snapshot(): List<Segment> = synchronized(lock) { allSegments.toList() }
    }

    /** Per-download shared state: site rotation, abort flags and the live connection set. */
    private class Control(
        val sites: List<DownloadSite>,
        val allowInsecureHttp: Boolean,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    ) {
        val cancelled = AtomicBoolean(false)
        val streamFallback = AtomicBoolean(false)
        val inStreamPhase = AtomicBoolean(false)
        val failed = AtomicReference<DownloadResult?>(null)
        val activeWorkers = AtomicInteger(0)
        val siteCursor = AtomicInteger(0)
        val lastError = AtomicReference<String?>(null)
        val networkAvailable = AtomicBoolean(true)
        val epoch = AtomicLong(0)
        @Volatile
        var restoreDeferred = CompletableDeferred(Unit)
        /** Live connections tagged with the epoch that opened them. */
        private val connections = ConcurrentHashMap<HttpURLConnection, Long>()
        private val noRangeSites = ConcurrentHashMap.newKeySet<DownloadSite>()

        /** Stop everything, in either phase. */
        fun stopped() = cancelled.get() || failed.get() != null

        /** Ranged workers also stop once the download drops to a single stream. */
        fun rangedStopped() = stopped() || streamFallback.get()

        fun allows(url: URL) = allowInsecureHttp || url.protocol.equals("https", ignoreCase = true)

        fun track(conn: HttpURLConnection) {
            connections[conn] = epoch.get()
        }

        fun untrack(conn: HttpURLConnection) {
            connections.remove(conn)
        }

        /** Terminal events drop every connection, whenever it was opened. */
        fun closeConnections() {
            connections.keys.forEach { runCatching { it.disconnect() } }
        }

        /**
         * A network event drops only connections opened before it. A connection tracked
         * after the epoch bump already belongs to the new network; killing it would send
         * its worker into a full backoff with no epoch change left to wake it.
         */
        fun closeStaleConnections() {
            val current = epoch.get()
            connections.forEach { (conn, openedEpoch) ->
                if (openedEpoch < current) runCatching { conn.disconnect() }
            }
        }

        fun cancel() {
            cancelled.set(true)
            epoch.incrementAndGet()
            closeConnections()
        }

        fun fail(result: DownloadResult) {
            failed.compareAndSet(null, result)
            epoch.incrementAndGet()
            closeConnections()
        }

        fun noteRangeIgnored(site: DownloadSite) {
            noRangeSites.add(site)
        }

        fun siteNoRange(site: DownloadSite) = site in noRangeSites

        fun noteTransientError(site: DownloadSite, error: Exception) {
            lastError.set("$site: ${error.message ?: error.javaClass.simpleName}")
        }

        /** Network went away: pause workers and drop every open connection. */
        fun noteOffline() {
            networkAvailable.set(false)
            restoreDeferred = CompletableDeferred()
            epoch.incrementAndGet()
            closeConnections()
        }

        /** Network is back: wake everyone parked in [awaitNetwork]. */
        fun noteOnline() {
            networkAvailable.set(true)
            epoch.incrementAndGet()
            restoreDeferred.complete(Unit)
            closeStaleConnections()
        }

        /** The network itself changed: rebuild every connection without a backoff wait. */
        fun noteNetworkChanged() {
            epoch.incrementAndGet()
            closeStaleConnections()
        }

        /** Suspends while the network is reported unavailable. */
        suspend fun awaitNetwork() {
            while (!networkAvailable.get()) {
                restoreDeferred.await()
            }
        }

        /**
         * Sleeps out a retry delay in small slices so cancel, a network event, a stall
         * failure or — for ranged workers — the switch to the single stream wakes the
         * worker immediately instead of after the whole backoff.
         */
        suspend fun sleepBackoff(delayMs: Long, epochAtStart: Long, wakeOnFallback: Boolean = false) {
            var remaining = delayMs
            while (remaining > 0) {
                if (stopped() || epoch.get() != epochAtStart || !networkAvailable.get() ||
                    (wakeOnFallback && streamFallback.get())
                ) {
                    return
                }
                val slice = minOf(remaining, BACKOFF_WAKE_MS)
                delay(slice)
                remaining -= slice
            }
        }
    }

    /**
     * Verifies each [DownloadChunks] block as soon as its bytes are all written; a block
     * whose hash differs is queued again as its own segment so only it is re-fetched.
     * Verification is disabled during the single-stream fallback, where blocks cannot be
     * fetched individually anyway; the whole-file hash still guards the result.
     */
    private inner class ChunkTracker(
        private val chunkSize: Long,
        private val expectedSha256: List<String>,
        private val fileSize: Long,
        private val partFile: File,
        private val pool: SegmentPool,
        private val control: Control,
        private val maxAttempts: Int,
    ) {
        private val filled = LongArray(expectedSha256.size)
        private val verified = BooleanArray(expectedSha256.size)
        private val attempts = IntArray(expectedSha256.size)
        private val verifying = BooleanArray(expectedSha256.size)
        private val lock = Any()

        @Volatile
        var enabled = true
            private set

        fun disable() {
            enabled = false
        }

        private fun chunkLength(index: Int): Long =
            minOf(chunkSize, fileSize - index * chunkSize)

        fun blockRange(index: Int): Pair<Long, Long> {
            val start = index * chunkSize
            return start to start + chunkLength(index)
        }

        /**
         * Accounts [count] bytes written at [position] and returns the indexes of blocks
         * that just became complete; the caller verifies them outside the lock.
         */
        fun addWritten(position: Long, count: Int): List<Int> {
            if (!enabled || count <= 0) return emptyList()
            val completed = mutableListOf<Int>()
            synchronized(lock) {
                var pos = position
                var remaining = count.toLong()
                while (remaining > 0) {
                    val index = (pos / chunkSize).toInt()
                    if (index !in filled.indices) break
                    val blockEnd = index * chunkSize + chunkLength(index)
                    val overlap = minOf(remaining, blockEnd - pos)
                    filled[index] += overlap
                    pos += overlap
                    remaining -= overlap
                    if (filled[index] >= chunkLength(index) &&
                        !verified[index] && !verifying[index]
                    ) {
                        verifying[index] = true
                        completed += index
                    }
                }
            }
            return completed
        }

        /** Hashes one completed block; a mismatch re-queues exactly that block's range. */
        fun verify(index: Int) {
            val actual = try {
                sha256Range(partFile, index * chunkSize, chunkLength(index))
            } catch (e: IOException) {
                null
            }
            resolve(index, actual != null && actual == expectedSha256[index].lowercase())
        }

        private fun resolve(index: Int, ok: Boolean) {
            var offer: Pair<Long, Long>? = null
            var failure: DownloadResult? = null
            synchronized(lock) {
                verifying[index] = false
                if (ok) {
                    verified[index] = true
                } else {
                    filled[index] = 0
                    attempts[index]++
                    if (attempts[index] >= maxAttempts) {
                        failure = DownloadResult.IoError(
                            "chunk $index failed SHA-256 verification $maxAttempts times",
                        )
                    } else {
                        offer = blockRange(index)
                    }
                }
            }
            failure?.let { control.fail(it) }
            offer?.let { (start, end) -> pool.offer(Segment(start, end)) }
        }

        /**
         * Rebuilds per-block fill counts from the persisted segments after a resume.
         * Blocks already full are trusted: they were verified or accepted by an earlier
         * run, and the final whole-file hash remains the authority.
         */
        fun restoreCoverage(covered: List<Pair<Long, Long>>) {
            synchronized(lock) {
                for ((rangeStart, rangeEnd) in covered) {
                    var pos = rangeStart
                    while (pos < rangeEnd) {
                        val index = (pos / chunkSize).toInt()
                        if (index !in filled.indices) break
                        val blockEnd = index * chunkSize + chunkLength(index)
                        val overlap = minOf(rangeEnd, blockEnd) - pos
                        if (overlap <= 0) break
                        filled[index] += overlap
                        pos += overlap
                    }
                }
                for (index in filled.indices) {
                    if (filled[index] >= chunkLength(index)) verified[index] = true
                }
            }
        }
    }

    /** Per-download bookkeeping: files, counters and timing state. */
    private class Context(
        val request: DownloadRequest,
        val targetFile: File,
        val partFile: File,
        val stateFile: File,
        val progress: MutableStateFlow<DownloadProgress>,
        val pool: SegmentPool,
        val stateSaveIntervalMs: Long,
        val stateSaveBytes: Long,
        val resumeCoverage: List<Pair<Long, Long>>,
        val chunkTracker: ChunkTracker?,
    ) {
        val totalDownloaded = AtomicLong(0)
        val streamDone = AtomicLong(0)
        val lastSpeedBytesPerSecond = AtomicLong(0)
        val stateLock = Any()

        @Volatile
        var lastPersistMs = 0L

        @Volatile
        var lastPersistBytes = 0L
    }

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
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val MAX_REDIRECTS = 3
        private const val TICKER_WAKE_SLICE_MS = 50L
        private const val BACKOFF_WAKE_MS = 50L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SHA256_HEX = Regex("""[0-9a-fA-F]{64}""")
        private val STATE_SHA256 = Regex(""""sha256":"([0-9a-fA-F]{64})"""")
        private val STATE_SIZE = Regex(""""size":(\d+)""")
        private val STATE_SEGMENT = Regex("""\{"s":(\d+),"e":(\d+),"d":(\d+)\}""")
        private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")

        private fun defaultAvailableSpace(dir: File): Long =
            try {
                Files.getFileStore(dir.toPath()).usableSpace
            } catch (e: IOException) {
                0L
            } catch (e: RuntimeException) {
                // Android's default FileSystemProvider does not implement getFileStore.
                dir.usableSpace.coerceAtLeast(0)
            }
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
