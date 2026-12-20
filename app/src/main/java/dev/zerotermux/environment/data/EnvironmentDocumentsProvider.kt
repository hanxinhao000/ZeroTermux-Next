package dev.zerotermux.environment.data

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import dev.zerotermux.R
import dev.zerotermux.common.copyTree
import dev.zerotermux.common.deleteTree
import dev.zerotermux.common.listDirEntries
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.label
import dev.zerotermux.environment.profileFor
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val ALL_MIME_TYPES = "*/*"

/** Must match the provider's android:authorities in AndroidManifest.xml. */
private const val AUTHORITY_SUFFIX = ".documents"

private const val ENVIRONMENTS_DIRECTORY = "environments"
private const val HOME_DIRECTORY = "home"

private val DEFAULT_ROOT_PROJECTION = arrayOf(
    Root.COLUMN_ROOT_ID,
    Root.COLUMN_DOCUMENT_ID,
    Root.COLUMN_SUMMARY,
    Root.COLUMN_FLAGS,
    Root.COLUMN_TITLE,
    Root.COLUMN_MIME_TYPES,
    Root.COLUMN_AVAILABLE_BYTES,
    Root.COLUMN_ICON,
)

private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
    Document.COLUMN_DOCUMENT_ID,
    Document.COLUMN_DISPLAY_NAME,
    Document.COLUMN_SIZE,
    Document.COLUMN_MIME_TYPE,
    Document.COLUMN_LAST_MODIFIED,
    Document.COLUMN_FLAGS,
)

/**
 * The one environment backend of the process. The app and the file picker's provider both use it,
 * so the provider's roots always match what the app shows, whether or not the app is open.
 */
internal object EnvironmentListing {
    @Volatile
    private var instance: RealEnvironmentBackend? = null

    fun backend(context: Context): RealEnvironmentBackend = instance ?: synchronized(this) {
        instance ?: RealEnvironmentBackend.create(context).also { instance = it }
    }
}

/**
 * Exposes each environment's home directory to the system file picker (the Files app, Material
 * Files, open and save dialogs). Every environment is one root named after it; document IDs are
 * "<environment id>:<path inside the home>", so IDs stay stable when environments are renamed and
 * cannot collide between environments. The home is filesDir/environments/<id>/files/home and is created
 * on demand. Paths resolve lexically and are rejected when their canonical target leaves the home,
 * so a symlink can never point outside it; copy and move stay inside one environment.
 */
internal class EnvironmentDocumentsProvider : DocumentsProvider() {

    // Providers have no lifecycle callbacks after onCreate; the scope lives as long as the process.
    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var announcedRoots: Set<Long>? = null

    /** Whether the snapshot watcher is running; it starts with the first query. */
    @Volatile
    private var watchingRoots = false

    /** ContentProvider.getContext() is nullable in the stubs; queries only run once attached. */
    private val appContext: Context
        get() = checkNotNull(context)

    override fun onCreate(): Boolean {
        // Nothing is built here: providers run before MainActivity can read the launch
        // intent, so constructing the backend now scanned and cleaned plugins even on a
        // repair-mode cold start. The first query — or the app itself — builds it instead.
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        environments().forEach { environment ->
            val home = environmentHome(environment) ?: return@forEach
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, environment.id.toString())
                .add(Root.COLUMN_DOCUMENT_ID, documentIdFor(environment.id, ""))
                .add(
                    Root.COLUMN_FLAGS,
                    Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD,
                )
                .add(Root.COLUMN_TITLE, displayName(environment))
                .add(Root.COLUMN_MIME_TYPES, ALL_MIME_TYPES)
                .add(Root.COLUMN_AVAILABLE_BYTES, home.usableSpace)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val resolved = resolve(documentId)
        return MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply { addRow(this, resolved) }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val parent = resolve(parentDocumentId)
        if (!parent.file.isDirectory) throw FileNotFoundException(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        // nio listing: File.listFiles aborts the provider's process on names that are not
        // valid modified UTF-8. Such a name shows with replacement characters and its
        // document ID cannot resolve back, so operations on it fail as not-found.
        listDirEntries(parent.file.toPath())
            .sortedBy { it.fileName.toString() }
            .forEach { child ->
                val name = child.fileName.toString()
                addRow(cursor, Resolved(parent.environment, childPath(parent.path, name), File(parent.file, name)))
            }
        return cursor
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val resolved = resolve(documentId)
        if (resolved.file.isDirectory) throw FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(resolved.file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun getDocumentType(documentId: String): String {
        val resolved = resolve(documentId)
        return mimeType(resolved.file.name, effectiveDirectory(resolved.environment, resolved.file))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = resolve(parentDocumentId)
        if (!parent.file.isDirectory) throw FileNotFoundException(parentDocumentId)
        val file = uniqueChild(parent.file, validName(displayName))
        val created = if (Document.MIME_TYPE_DIR == mimeType) file.mkdir() else file.createNewFile()
        if (!created) throw FileNotFoundException(displayName)
        return childDocumentId(parent.environment.id, parent.path, file.name)
    }

    override fun deleteDocument(documentId: String) {
        val resolved = resolve(documentId)
        if (resolved.path.isEmpty() || !deleteTree(resolved.file.toPath())) {
            throw FileNotFoundException(documentId)
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String? {
        val resolved = resolve(documentId)
        if (resolved.path.isEmpty()) throw FileNotFoundException(documentId)
        val name = validName(displayName)
        if (name == resolved.file.name) return null
        val target = File(resolved.file.parentFile, name)
        if (target.exists()) throw FileAlreadyExistsException(target.path)
        if (!resolved.file.renameTo(target)) throw FileNotFoundException(documentId)
        return childDocumentId(resolved.environment.id, parentPathOf(resolved.path), name)
    }

    override fun copyDocument(sourceDocumentId: String, targetParentDocumentId: String): String {
        val source = resolve(sourceDocumentId)
        val targetParent = resolve(targetParentDocumentId)
        requireSameEnvironment(source, targetParent)
        if (source.path.isEmpty()) throw FileNotFoundException(sourceDocumentId)
        if (!targetParent.file.isDirectory) throw FileNotFoundException(targetParentDocumentId)
        // Copying a directory into its own subtree would recurse into the copy it just made.
        if (isInsideRoot(source.file, targetParent.file)) throw FileNotFoundException(targetParentDocumentId)
        val target = uniqueChild(targetParent.file, source.file.name)
        try {
            copyTree(source.file.toPath(), target.toPath())
        } catch (e: IOException) {
            throw FileNotFoundException(sourceDocumentId)
        }
        return childDocumentId(targetParent.environment.id, targetParent.path, target.name)
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String,
    ): String {
        val source = resolve(sourceDocumentId)
        val targetParent = resolve(targetParentDocumentId)
        requireSameEnvironment(source, targetParent)
        if (source.path.isEmpty()) throw FileNotFoundException(sourceDocumentId)
        if (!targetParent.file.isDirectory) throw FileNotFoundException(targetParentDocumentId)
        // Same rule as copyDocument: rename would refuse the move anyway, but with a
        // bare not-found naming the source instead of the offending parent.
        if (isInsideRoot(source.file, targetParent.file)) throw FileNotFoundException(targetParentDocumentId)
        val desired = File(targetParent.file, source.file.name)
        val alreadyThere = try {
            desired.canonicalFile == source.file.canonicalFile
        } catch (_: IOException) {
            false
        }
        if (alreadyThere) return sourceDocumentId
        val target = uniqueChild(targetParent.file, source.file.name)
        if (!source.file.renameTo(target)) throw FileNotFoundException(sourceDocumentId)
        return childDocumentId(targetParent.environment.id, targetParent.path, target.name)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        isChildDocumentId(parentDocumentId, documentId)

    private fun environments(): List<LinuxEnvironment> {
        watchRootChanges()
        return EnvironmentListing.backend(appContext).snapshot.value.environments
    }

    /**
     * Starts telling watchers when the root set changes. The first query is early enough:
     * before it no client is browsing these roots, so there is nothing to notify.
     */
    private fun watchRootChanges() {
        if (watchingRoots) return
        synchronized(this) {
            if (watchingRoots) return
            watchingRoots = true
            providerScope.launch {
                EnvironmentListing.backend(appContext).snapshot.collect {
                    notifyIfRootSetChanged(it.environments)
                }
            }
        }
    }

    /**
     * The environment's guest home on this device, or null while it has no files here —
     * nothing is created for environments that cannot host documents anyway.
     */
    private fun environmentHome(environment: LinuxEnvironment): File? {
        val fakeRoot = RuntimeProfiles.store(appContext).profiles.value
            .profileFor(environment)?.fakeRoot != false
        return environmentHomeDir(appContext.filesDir, environment, fakeRoot)
    }

    private fun displayName(environment: LinuxEnvironment): String =
        environment.customName ?: appContext.getString(environment.distribution.label)

    private fun resolve(documentId: String): Resolved {
        val (environmentId, path) = parseDocumentId(documentId) ?: throw FileNotFoundException(documentId)
        val environment = environments().find { it.id == environmentId }
            ?: throw FileNotFoundException(documentId)
        val home = environmentHome(environment) ?: throw FileNotFoundException(documentId)
        val file = resolveDocumentPath(home, path)
            ?: throw FileNotFoundException(documentId)
        if (!file.exists()) throw FileNotFoundException(documentId)
        return Resolved(environment, path, file)
    }

    private fun addRow(cursor: MatrixCursor, resolved: Resolved) {
        val file = resolved.file
        val directory = effectiveDirectory(resolved.environment, file)
        var flags = 0
        if (directory) {
            if (file.canWrite()) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (file.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        // The environment home can be browsed and added to, but not renamed, moved, or deleted here.
        if (resolved.path.isNotEmpty() && file.parentFile?.canWrite() == true) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                Document.FLAG_SUPPORTS_COPY or Document.FLAG_SUPPORTS_MOVE
        }
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, documentIdFor(resolved.environment.id, resolved.path))
            .add(
                Document.COLUMN_DISPLAY_NAME,
                if (resolved.path.isEmpty()) displayName(resolved.environment) else file.name,
            )
            .add(Document.COLUMN_SIZE, if (directory) null else file.length())
            .add(Document.COLUMN_MIME_TYPE, mimeType(file.name, directory))
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, flags)
    }

    /** A symlinked directory counts only while its target stays inside the environment home. */
    private fun effectiveDirectory(environment: LinuxEnvironment, file: File): Boolean {
        if (!file.isDirectory) return false
        if (!Files.isSymbolicLink(file.toPath())) return true
        val home = environmentHome(environment) ?: return false
        return isInsideRoot(home, file)
    }

    /** Names become path segments and document ID parts, so separators and dot segments are refused. */
    private fun validName(displayName: String): String {
        if (displayName.isEmpty() || displayName == "." || displayName == ".." ||
            displayName.contains('/')
        ) {
            throw FileNotFoundException(displayName)
        }
        return displayName
    }

    private fun uniqueChild(directory: File, name: String): File {
        var candidate = File(directory, name)
        var suffix = 2
        while (candidate.exists()) {
            candidate = File(directory, "$name ($suffix)")
            suffix++
        }
        return candidate
    }

    /** Copy and move stay inside one environment; crossing environments goes through the app. */
    private fun requireSameEnvironment(source: Resolved, target: Resolved) {
        if (source.environment.id != target.environment.id) {
            throw FileNotFoundException(source.file.name)
        }
    }

    private fun mimeType(name: String, directory: Boolean): String {
        if (directory) return Document.MIME_TYPE_DIR
        val dot = name.lastIndexOf('.')
        if (dot > 0) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).lowercase())
                ?.let { return it }
        }
        return "application/octet-stream"
    }

    private fun notifyIfRootSetChanged(environments: List<LinuxEnvironment>) {
        val ids = announcedRootIds(environments) { environmentHome(it) }
        val previous = announcedRoots
        announcedRoots = ids
        if (previous != null && previous != ids) {
            appContext.contentResolver.notifyChange(
                DocumentsContract.buildRootsUri(appContext.packageName + AUTHORITY_SUFFIX),
                null,
            )
        }
    }
}

private class Resolved(val environment: LinuxEnvironment, val path: String, val file: File)

/**
 * The root ids [queryRoots] would list for [environments]: an environment is a root only
 * while [homeOf] finds files for it, so a home appearing or vanishing changes the
 * announced set exactly like an environment add or remove.
 */
internal fun announcedRootIds(
    environments: List<LinuxEnvironment>,
    homeOf: (LinuxEnvironment) -> File?,
): Set<Long> = environments.mapNotNullTo(mutableSetOf()) { environment ->
    homeOf(environment)?.let { environment.id }
}

/** Document IDs are "<environment id>:<path inside its home>"; the empty path is the home itself. */
internal fun documentIdFor(environmentId: Long, relativePath: String): String =
    "$environmentId:$relativePath"

/** The inverse of [documentIdFor]; null when the ID is not one this provider issued. */
internal fun parseDocumentId(documentId: String): Pair<Long, String>? {
    val separator = documentId.indexOf(':')
    if (separator <= 0) return null
    val environmentId = documentId.substring(0, separator).toLongOrNull() ?: return null
    if (environmentId < 0) return null
    return environmentId to documentId.substring(separator + 1)
}

/** The ID of [name] inside the directory [parentPath] refers to within [environmentId]. */
internal fun childDocumentId(environmentId: Long, parentPath: String, name: String): String =
    documentIdFor(environmentId, childPath(parentPath, name))

/** Whether [documentId] sits anywhere below [parentDocumentId] inside the same environment. */
internal fun isChildDocumentId(parentDocumentId: String, documentId: String): Boolean {
    val parent = parseDocumentId(parentDocumentId) ?: return false
    val child = parseDocumentId(documentId) ?: return false
    if (parent.first != child.first) return false
    val parentPath = parent.second
    return parentPath.isEmpty() || child.second.startsWith("$parentPath/")
}

/**
 * Whether [uri] resolves inside [environmentId]'s own documents-provider tree. That root
 * maps onto the environment's home inside its rootfs — the only SAF location that lands
 * in the tree tar packs, where an export destination would feed back into the stream it
 * is being written to. [tree] selects how the document id is read: a tree URI names the
 * picked folder, a document URI the picked file. URIs from any other provider cannot
 * reach app-private storage, so they never match.
 */
internal fun safUriInsideEnvironment(
    context: Context,
    uri: Uri,
    environmentId: Long,
    tree: Boolean,
): Boolean {
    if (uri.authority != context.packageName + AUTHORITY_SUFFIX) return false
    val documentId = try {
        if (tree) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }
    } catch (_: IllegalArgumentException) {
        return false
    }
    return parseDocumentId(documentId)?.first == environmentId
}

private fun childPath(parentPath: String, name: String): String =
    if (parentPath.isEmpty()) name else "$parentPath/$name"

private fun parentPathOf(path: String): String = path.substringBeforeLast('/', "")

/**
 * Maps [relativePath] inside [root] to a file, or null when the path is malformed or resolves
 * outside the root. The returned file keeps its lexical path so operations on a symlink in the
 * last segment affect the link itself; the canonical check only decides whether the path is
 * allowed at all.
 */
internal fun resolveDocumentPath(root: File, relativePath: String): File? {
    if (relativePath.isEmpty()) return root
    val segments = relativePath.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
    val file = segments.fold(root) { directory, name -> File(directory, name) }
    return if (isInsideRoot(root, file)) file else null
}

/** Whether [file]'s canonical location stays inside [root]; symlinks that leave are rejected. */
internal fun isInsideRoot(root: File, file: File): Boolean =
    try {
        file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())
    } catch (_: IOException) {
        false
    }

/**
 * The host directory a document root exposes for [environment]: its guest home mapped back
 * onto the device. [fakeRoot] is the environment's effective fake-root setting — false means
 * the guest's "/" is the rootfs itself. Null when the environment has no files on this
 * device, so nothing is created for it.
 */
internal fun environmentHomeDir(filesDir: File, environment: LinuxEnvironment, fakeRoot: Boolean): File? =
    when (environment.runtime) {
        // Termux's home sits next to its unpacked prefix in the environment's own directory.
        RuntimeKind.Termux -> termuxHomeDir(filesDir, environment.id).takeIf { it.isDirectory }
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot, RuntimeKind.Plugin -> {
            val rootfs = environmentRootfsDir(filesDir, environment)
            if (!rootfs.isDirectory) {
                null
            } else if (fakeRoot) {
                // The session's HOME is /root inside the guest; fall back to the rootfs
                // itself for images that ship no /root directory.
                File(rootfs, "root").takeIf { it.isDirectory } ?: rootfs
            } else {
                rootfs
            }
        }
        RuntimeKind.Avf -> null
    }
