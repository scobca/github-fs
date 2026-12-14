package core

import core.configs.FsPath
import core.entities.NodeInfo
import core.entities.NodeTimestamps
import helpers.resolveGithubPath
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.scobca.githubclient.exception.ChangedFilesException
import org.scobca.githubclient.FileChange
import org.scobca.githubclient.blobSha
import ru.serce.jnrfuse.ErrorCodes
import java.nio.file.FileAlreadyExistsException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import java.time.Instant
import java.io.IOException

enum class CommitMode { AUTO, MANUAL, GIT }

class FileMutationService(
    private val nodeProvider: NodeProvider,
    val writable: Boolean = false,
    private val mode: CommitMode = CommitMode.AUTO,
) {
    init {
        require(mode != CommitMode.GIT) { "Git mode requires GitFileSystem" }
    }

    private class FileState(
        var path: String,
        var content: ByteArray,
        var timestamps: NodeTimestamps?,
        var committed: Boolean,
        val local: Boolean = false,
        var dirty: Boolean = !committed,
        var blobSha: String? = null,
        var modeFrom: String? = null,
        var linked: Boolean = true,
        var saveFailed: Boolean = false,
    )

    private data class Handle(val file: FileState, val flags: Int, val saveOnClose: Boolean)

    private val mutex = Mutex()
    private val conflicts = ConflictStore()
    private val pending = linkedMapOf<String, FileState>()
    // Retain the original SHA even if a deleted path is recreated before sync.
    private val deleted = mutableMapOf<String, String>()
    private val hidden = mutableMapOf<String, FileState>()
    private val directories = linkedSetOf<String>()
    private val timestamps = mutableMapOf<String, NodeTimestamps>()
    private val handles = mutableMapOf<Long, Handle>()
    private var nextHandle = 1L

    suspend fun lookup(path: String): NodeInfo? = mutex.withLock { lookupLocked(path) }

    suspend fun lookupHandle(handle: Long): NodeInfo = mutex.withLock { info(handle(handle).file) }

    suspend fun list(path: String): List<NodeInfo> = mutex.withLock { listLocked(path) }

    private suspend fun listLocked(path: String): List<NodeInfo> {
        val directory = lookupLocked(path) ?: throw NoSuchFileException(path)
        if (directory.type != NodeInfo.Type.DIRECTORY) throw NotDirectoryException(path)
        conflicts.list(path)?.let { return it }
        val remote = try {
            nodeProvider.list(path)
        } catch (cause: NoSuchFileException) {
            if (path !in directories) throw cause
            emptyList()
        }
        val entries = remote.associateByTo(linkedMapOf()) { it.name }
        conflicts.directory(path)?.let { entries[it.name] = it }
        deleted.keys.filter { parent(it) == path }.forEach { entries.remove(it.substringAfterLast('/')) }
        directories.filter { parent(it) == path }.forEach { entries[it.substringAfterLast('/')] = directoryInfo(it) }
        pending.values.filter { parent(it.path) == path }.forEach { entries[it.path.substringAfterLast('/')] = info(it) }
        return entries.values.toList()
    }

    suspend fun mkdir(path: String) = mutex.withLock {
        requireWritableContent(path)
        if (isHiddenName(path)) throw UnsupportedOperationException("The .fuse_hidden namespace is reserved")
        requireDirectory(parent(path))
        if (lookupLocked(path) != null) throw FileAlreadyExistsException(path)
        rememberParents(path)
        directories.add(path)
        timestamps[path] = NodeTimestamps(Instant.now())
        directoryChanged(parent(path))
    }

    suspend fun rmdir(path: String) = mutex.withLock {
        requireWritableContent(path)
        requireDirectory(path)
        if (conflicts.unresolved(path)) unresolved()
        if (listLocked(path).isNotEmpty() || hidden.keys.any { parent(it) == path }) {
            throw DirectoryNotEmptyException(path)
        }
        directories.remove(path)
        timestamps.remove(path)
        directoryChanged(parent(path))
    }

    suspend fun create(path: String, flags: Int): Long = mutex.withLock {
        requireWritableContent(path)
        if (isHiddenName(path)) throw UnsupportedOperationException("The .fuse_hidden namespace is reserved")
        requireDirectory(parent(path))
        if (lookupLocked(path) != null) throw FileAlreadyExistsException(path)
        rememberParents(path)
        val times = NodeTimestamps(Instant.now())
        val file = FileState(path, byteArrayOf(), times, committed = path in deleted, local = true, dirty = true, blobSha = deleted[path])
        pending[path] = file
        timestamps[path] = times
        directoryChanged(parent(path))
        addHandle(file, flags, saveOnClose = true)
    }

    suspend fun open(path: String, flags: Int): Long = mutex.withLock {
        val info = lookupLocked(path) ?: throw NoSuchFileException(path)
        if (info.type != NodeInfo.Type.FILE) throw IsDirectoryException(path)
        val writing = flags and OpenFlags.O_ACCMODE.intValue() != OpenFlags.O_RDONLY.intValue()
        if (isSyncFile(path)) {
            if (!writing) throw FsOperationException(ErrorCodes.EACCES(), "Write-only control file")
            return@withLock addHandle(FileState(path, byteArrayOf(), null, committed = true), flags, false)
        }
        conflicts.read(path)?.let { bytes ->
            if (writing) throw ReadOnlyFileSystemException()
            return@withLock addHandle(FileState(path, bytes, null, committed = true), flags, false)
        }
        val staged = hidden[path] ?: localFile(path)
        if (writing) requireWritableContent(path)
        val file = staged ?: if (writable && resolveGithubPath(path) is FsPath.Content) {
            loadFile(path)
        } else {
            FileState(path, nodeProvider.readFile(path), info.timestamps, committed = true)
        }
        if (flags and OpenFlags.O_TRUNC.intValue() != 0) {
            if (!writing) throw FsOperationException(ErrorCodes.EACCES(), "Truncation requires write access")
            resize(file, 0)
        }
        addHandle(file, flags, saveOnClose = writing)
    }

    suspend fun read(handle: Long, size: Long, offset: Long): ByteArray = mutex.withLock {
        require(size >= 0 && offset >= 0) { "Negative read size or offset" }
        val opened = handle(handle)
        if (opened.flags and OpenFlags.O_ACCMODE.intValue() == OpenFlags.O_WRONLY.intValue()) badHandle()
        if (offset >= opened.file.content.size || size == 0L) return@withLock byteArrayOf()
        val length = minOf(size, opened.file.content.size.toLong() - offset).toInt()
        opened.file.content.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    suspend fun write(handle: Long, content: ByteArray, offset: Long): Int = mutex.withLock {
        require(offset >= 0) { "Negative write offset" }
        val path = handle(handle).file.path
        if (isSyncFile(path)) {
            val request = content.decodeToString()
            require(offset == 0L && request.endsWith('\n'))
            val parts = request.dropLast(1).split('\n', limit = 3)
            val root = "${parent(path)}/branches/${parts.first()}"
            require(resolveGithubPath(root) is FsPath.BranchRoot)
            try {
                when (parts.size) {
                    1 -> syncLocked(root)
                    3 -> resolveLocked("$root/${parts[2]}", parts[1])
                    else -> throw IllegalArgumentException("Invalid sync request")
                }
            } catch (cause: Exception) {
                System.err.println("Could not sync '$root': ${cause.message}")
                throw cause
            }
            return@withLock content.size
        }
        val opened = writableHandle(handle)
        val file = opened.file
        val start = if (opened.flags and OpenFlags.O_APPEND.intValue() != 0) file.content.size.toLong() else offset
        if (start > MAX_FILE_SIZE || content.size > MAX_FILE_SIZE - start) tooLarge()
        if (content.isEmpty()) return@withLock 0
        val end = start.toInt() + content.size
        if (end > file.content.size) file.content = file.content.copyOf(end)
        content.copyInto(file.content, start.toInt())
        changed(file)
        if (opened.flags and OpenFlags.O_SYNC.intValue() != 0) save(file)
        content.size
    }

    suspend fun truncate(path: String, size: Long) = mutex.withLock {
        requireWritableContent(path)
        val file = localFile(path) ?: loadFile(path)
        resize(file, size)
        if (handles.values.none { it.file === file && it.saveOnClose }) save(file)
    }

    private suspend fun loadFile(path: String): FileState {
        val sha = nodeProvider.fileEntry(path).sha ?: throw IOException("Missing blob SHA for '$path'")
        val bytes = nodeProvider.readFile(path).copyOf()
        // Directory and byte caches expire independently. Never edit stale bytes against a newer SHA.
        if (blobSha(bytes) != sha) throw IOException("File changed while opening '$path'")
        return FileState(path, bytes, timestamps[path], committed = true, local = true, blobSha = sha)
    }

    suspend fun truncateHandle(handle: Long, size: Long) = mutex.withLock { resize(writableHandle(handle).file, size) }

    suspend fun flush(handle: Long) = mutex.withLock {
        val opened = handle(handle)
        if (opened.saveOnClose) save(opened.file)
    }

    suspend fun release(handle: Long) = mutex.withLock {
        val opened = handle(handle)
        try {
            // Some clients do not issue flush. Do not retry an already failed save implicitly.
            if (opened.saveOnClose && !opened.file.saveFailed) save(opened.file)
        } finally {
            handles.remove(handle)
        }
    }

    suspend fun unlink(path: String) = mutex.withLock {
        requireWritableContent(path)
        if (hidden.remove(path) != null) return@withLock
        unlinkLocked(path)
    }

    /** libFUSE renames an open file before unlinking it. Never publish that temporary name to GitHub. */
    suspend fun hideForUnlink(oldpath: String, newpath: String) = mutex.withLock {
        hideLocked(oldpath, newpath)
    }

    suspend fun rename(oldpath: String, newpath: String) = mutex.withLock {
        if (isHiddenName(newpath)) return@withLock hideLocked(oldpath, newpath)
        requireWritableContent(oldpath)
        requireWritableContent(newpath)
        if (isHiddenName(oldpath)) throw UnsupportedOperationException("The .fuse_hidden namespace is reserved")
        val source = resolveGithubPath(oldpath) as FsPath.Content
        val target = resolveGithubPath(newpath) as FsPath.Content
        if (source.repo != target.repo || source.branch != target.branch) {
            throw FsOperationException(ErrorCodes.EXDEV(), "Cannot rename across repositories or branches")
        }
        requireDirectory(parent(oldpath))
        val sourceInfo = lookupLocked(oldpath) ?: throw NoSuchFileException(oldpath)
        if (sourceInfo.type != NodeInfo.Type.FILE) throw UnsupportedOperationException("Only regular files can be renamed")
        if (oldpath == newpath) return@withLock
        requireResolved(oldpath)
        requireDirectory(parent(newpath))
        val destinationInfo = lookupLocked(newpath)
        if (destinationInfo?.type == NodeInfo.Type.DIRECTORY) throw IsDirectoryException(newpath)
        val sourceFile = localFile(oldpath) ?: if (mode == CommitMode.MANUAL) loadFile(oldpath) else null
        val destinationFile = localFile(newpath)
        val destinationSha = when {
            destinationFile != null && !destinationFile.committed -> null
            destinationInfo == null -> deleted[newpath]
            else -> destinationFile?.blobSha ?: nodeProvider.fileEntry(newpath).sha
                ?: throw IOException("GitHub omitted the blob SHA for '$newpath'")
        }
        val sourceStates = (listOfNotNull(sourceFile) + handles.values.map { it.file }
            .filter { it.path == oldpath && it.linked }).distinct()
        val destinationStates = (listOfNotNull(destinationFile) + handles.values.map { it.file }
            .filter { it.path == newpath && it.linked }).distinct()

        if (mode == CommitMode.MANUAL) {
            requireNotNull(sourceFile)
            if (sourceFile.committed) deleted[oldpath] = requireNotNull(sourceFile.blobSha)
            if (sourceFile.modeFrom == null && sourceFile.committed) sourceFile.modeFrom = source.path
            sourceFile.dirty = true
        } else if (sourceFile == null || sourceFile.committed) {
            if (sourceFile != null) save(sourceFile)
            nodeProvider.renameFile(oldpath, newpath, sourceFile?.blobSha, destinationSha)
        }

        // Change the local namespace only after the remote operation succeeds.
        pending.remove(oldpath)
        pending.remove(newpath)
        destinationStates.forEach { it.linked = false }
        val times = timestamps.remove(oldpath)?.copy(changedAt = Instant.now())
        timestamps.remove(newpath)
        if (times != null) timestamps[newpath] = times
        sourceStates.forEach {
            it.path = newpath
            it.timestamps = times ?: it.timestamps
            it.saveFailed = false
        }
        if (sourceFile != null && sourceFile.dirty) {
            sourceFile.committed = destinationSha != null
            sourceFile.blobSha = destinationSha
            pending[newpath] = sourceFile
        }
        rememberParents(oldpath)
        rememberParents(newpath)
        directoryChanged(parent(oldpath))
        directoryChanged(parent(newpath))
    }

    private suspend fun hideLocked(oldpath: String, newpath: String) {
        requireWritableContent(oldpath)
        requireWritableContent(newpath)
        if (!isHiddenName(newpath) || parent(oldpath) != parent(newpath)) {
            throw UnsupportedOperationException("Renaming files is not supported")
        }
        val file = localFile(oldpath) ?: handles.values.firstOrNull {
            it.file.path == oldpath && it.file.linked
        }?.file ?: throw UnsupportedOperationException("Only open files can be hidden for unlink")
        if (lookupLocked(newpath) != null) throw FileAlreadyExistsException(newpath)
        unlinkLocked(oldpath)
        hidden[newpath] = file
    }

    private suspend fun unlinkLocked(path: String) {
        requireResolved(path)
        val info = lookupLocked(path) ?: throw NoSuchFileException(path)
        if (info.type == NodeInfo.Type.DIRECTORY) throw IsDirectoryException(path)
        val staged = localFile(path)
        if (staged == null || staged.committed) {
            if (mode == CommitMode.MANUAL) {
                deleted[path] = staged?.blobSha ?: nodeProvider.fileEntry(path).sha
                    ?: throw IOException("Missing blob SHA for '$path'")
            } else {
                nodeProvider.deleteFile(path, staged?.blobSha)
            }
        }
        pending.remove(path)
        staged?.linked = false
        handles.values.filter { it.file.path == path && it.file.linked }.forEach { it.file.linked = false }
        rememberParents(path)
        timestamps.remove(path)
        directoryChanged(parent(path))
    }

    suspend fun setTimes(path: String, accessedAt: Instant?, modifiedAt: Instant?) = mutex.withLock {
        requireWritableContent(path)
        if (lookupLocked(path) == null) throw NoSuchFileException(path)
        val previous = timestamps[path] ?: throw ReadOnlyFileSystemException()
        timestamps[path] = previous.copy(
            accessedAt = accessedAt ?: previous.accessedAt,
            modifiedAt = modifiedAt ?: previous.modifiedAt,
            changedAt = Instant.now(),
        )
        localFile(path)?.timestamps = timestamps[path]
    }

    suspend fun canWrite(path: String, type: NodeInfo.Type): Boolean = mutex.withLock {
        writable && (isSyncFile(path) || when (resolveGithubPath(path)) {
            is FsPath.BranchRoot -> type == NodeInfo.Type.DIRECTORY
            is FsPath.Content -> true
            else -> false
        })
    }

    // Outside the branch namespace, so no repository file can shadow the control path.
    private fun isSyncFile(path: String) = writable && mode == CommitMode.MANUAL &&
        path.endsWith("/$SYNC_FILE") && resolveGithubPath(parent(path)) is FsPath.Repository

    private suspend fun lookupLocked(path: String): NodeInfo? = when {
        isSyncFile(path) -> NodeInfo(SYNC_FILE, NodeInfo.Type.FILE)
        path in hidden -> info(hidden.getValue(path)).copy(name = path.substringAfterLast('/'))
        path in pending -> info(pending.getValue(path))
        path in directories -> directoryInfo(path)
        path in deleted -> null
        else -> conflicts.lookup(path) ?: nodeProvider.lookup(path)?.copy(timestamps = timestamps[path])
    }

    private fun directoryInfo(path: String) = NodeInfo(path.substringAfterLast('/'), NodeInfo.Type.DIRECTORY, timestamps = timestamps[path])

    private suspend fun requireDirectory(path: String) {
        val ancestors = mutableListOf<String>()
        var current = path
        while (resolveGithubPath(current) is FsPath.Content) {
            ancestors.add(current)
            current = parent(current)
        }
        ancestors.add(current)
        for (ancestor in ancestors.asReversed()) {
            val info = lookupLocked(ancestor) ?: throw NoSuchFileException(ancestor)
            if (info.type != NodeInfo.Type.DIRECTORY) throw NotDirectoryException(ancestor)
        }
    }

    private fun rememberParents(path: String) {
        var directory = parent(path)
        while (resolveGithubPath(directory) is FsPath.Content) {
            directories.add(directory)
            timestamps.putIfAbsent(directory, NodeTimestamps(Instant.now()))
            directory = parent(directory)
        }
    }

    private fun directoryChanged(path: String) {
        val previous = timestamps[path] ?: return
        val now = Instant.now()
        timestamps[path] = previous.copy(modifiedAt = now, changedAt = now)
    }

    private fun localFile(path: String): FileState? = pending[path] ?: handles.values.firstOrNull {
        it.file.local && it.file.linked && it.file.path == path
    }?.file

    private fun info(file: FileState) = NodeInfo(
        file.path.substringAfterLast('/'), NodeInfo.Type.FILE, file.content.size.toLong(),
        if (file.linked) timestamps[file.path] ?: file.timestamps else file.timestamps,
    )

    private fun addHandle(file: FileState, flags: Int, saveOnClose: Boolean): Long = nextHandle++.also {
        handles[it] = Handle(file, flags, saveOnClose)
    }

    private fun handle(handle: Long): Handle = handles[handle] ?: badHandle()

    private fun writableHandle(handle: Long): Handle {
        val opened = handle(handle)
        if (opened.flags and OpenFlags.O_ACCMODE.intValue() == OpenFlags.O_RDONLY.intValue()) badHandle()
        if (!writable || !opened.file.local) throw ReadOnlyFileSystemException()
        return opened
    }

    private fun requireWritableContent(path: String) {
        if (!writable || resolveGithubPath(path) !is FsPath.Content) throw ReadOnlyFileSystemException()
    }

    private fun resize(file: FileState, size: Long) {
        require(size >= 0) { "Negative file size" }
        if (size > MAX_FILE_SIZE) tooLarge()
        if (size == file.content.size.toLong()) return
        file.content = file.content.copyOf(size.toInt())
        changed(file)
    }

    private fun changed(file: FileState) {
        val now = Instant.now()
        file.timestamps = (file.timestamps ?: NodeTimestamps(now)).copy(modifiedAt = now, changedAt = now)
        if (file.linked) timestamps[file.path] = requireNotNull(file.timestamps)
        if (file.linked) pending[file.path] = file
        file.dirty = true
        file.saveFailed = false
    }

    private suspend fun syncLocked(root: String) {
        if (!writable || mode != CommitMode.MANUAL) throw ReadOnlyFileSystemException()
        val branch = resolveGithubPath(root) as? FsPath.BranchRoot ?: throw IllegalArgumentException("Expected branch root")
        if (conflicts.unresolved(root)) unresolved()
        try {
            commitLocked(branch, root)
        } catch (stale: ChangedFilesException) {
            for ((relative, sha) in stale.revisions) {
                val path = "$root/$relative"
                val file = pending[path]
                val baseSha = file?.blobSha ?: deleted[path]
                val base = baseSha?.let { nodeProvider.blob(branch.repo, it) }
                val remote = sha?.let { nodeProvider.blob(branch.repo, it) }
                val local = file?.content
                val result = ThreeWayMerge.merge(base, local, remote)
                if (result.conflict) conflicts.add(path, base, local, remote, result.markers)
                rebasePath(path, result.content, sha)
            }
            if (conflicts.unresolved(root)) unresolved()
            // Retry once against a fresh head. A second race must not overwrite remote work.
            commitLocked(branch, root)
        }
    }

    private fun unresolved(): Nothing =
        throw FsOperationException(ErrorCodes.EBUSY(), "Unresolved conflicts. Run ghfs conflicts")

    private fun requireResolved(path: String) {
        if (conflicts[path] != null) unresolved()
    }

    private suspend fun resolveLocked(path: String, choice: String) {
        requireWritableContent(path)
        val conflict = conflicts[path] ?: throw NoSuchFileException(path)
        val bytes = when (choice) {
            "ours" -> conflict.local
            "theirs" -> conflict.remote
            "merged" -> {
                val edited = pending[path]?.content ?: throw NoSuchFileException(path)
                require(!conflict.markers || !ThreeWayMerge.hasMarkers(edited)) { "Remove conflict markers first" }
                edited
            }
            else -> throw IllegalArgumentException("Unknown resolution")
        }
        rebasePath(path, bytes, conflict.remote?.let(::blobSha))
        if (choice == "theirs") pending[path]?.modeFrom = null
        conflicts.remove(path)
    }

    private suspend fun rebasePath(path: String, content: ByteArray?, remoteSha: String?) {
        nodeProvider.invalidate(path)
        deleted.remove(path)
        if (content == null) {
            pending.remove(path)?.linked = false
            if (remoteSha != null) deleted[path] = remoteSha
            timestamps.remove(path)
            return
        }
        val file = pending[path] ?: FileState(path, content, null, committed = false, local = true)
        // Writers mutate their buffer in place. Keep conflict snapshots independent.
        file.content = content.copyOf()
        file.blobSha = remoteSha
        file.committed = remoteSha != null
        changed(file)
        rememberParents(path)
    }

    private suspend fun commitLocked(branch: FsPath.BranchRoot, root: String) {
        val prefix = "$root/"
        val files = pending.values.filter { it.path.startsWith(prefix) }
        val changes = mutableMapOf<String, FileChange>()
        deleted.forEach { (path, sha) ->
            if (path.startsWith(prefix)) changes[path.removePrefix(prefix)] = FileChange(sha, null)
        }
        for (file in files) {
            changes[file.path.removePrefix(prefix)] = FileChange(file.blobSha, file.content, file.modeFrom)
        }
        if (changes.isEmpty()) return
        val saved = nodeProvider.commitFiles(branch, changes)
        for (file in files) {
            file.blobSha = saved.getValue(file.path.removePrefix(prefix))
            file.modeFrom = null
            file.committed = true
            file.dirty = false
            pending.remove(file.path)
        }
        deleted.keys.removeAll { it.startsWith(prefix) }
    }

    private suspend fun save(file: FileState) {
        if (mode == CommitMode.MANUAL) return
        if (!file.dirty || !file.linked) return
        try {
            val entry = if (file.committed) {
                val sha = file.blobSha ?: throw IOException("GitHub omitted the blob SHA for '${file.path}'")
                if (blobSha(file.content) == sha) {
                    file.dirty = false
                    file.saveFailed = false
                    pending.remove(file.path)
                    return
                }
                nodeProvider.updateFile(file.path, file.content, sha)
            } else {
                nodeProvider.createFile(file.path, file.content)
            }
            file.blobSha = entry.sha
        } catch (cause: Exception) {
            file.saveFailed = true
            System.err.println("Could not save '${file.path}': ${cause.message}. Pending data remains available until unmounting.")
            throw cause
        }
        file.committed = true
        file.dirty = false
        file.saveFailed = false
        pending.remove(file.path)
    }

    private fun parent(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }
    private fun isHiddenName(path: String) = HIDDEN_NAME.matches(path.substringAfterLast('/'))
    private fun badHandle(): Nothing = throw FsOperationException(ErrorCodes.EBADF(), "Invalid file handle or access mode")
    private fun tooLarge(): Nothing = throw FsOperationException(ErrorCodes.EFBIG(), "File exceeds the 100 MiB staging limit")

    companion object {
        const val CONFLICT_DIR = ConflictStore.NAME
        const val SYNC_FILE = ".ghfs-sync"
        const val MAX_FILE_SIZE = 100L * 1024 * 1024
        private val HIDDEN_NAME = Regex("\\.fuse_hidden[0-9a-f]{16}")
    }
}
