package core

import core.configs.FsPath
import core.entities.NodeInfo
import core.entities.NodeTimestamps
import helpers.resolveGithubPath
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.serce.jnrfuse.ErrorCodes
import java.nio.file.FileAlreadyExistsException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import java.time.Instant
import java.io.IOException

class FileMutationService(
    private val nodeProvider: NodeProvider,
    val writable: Boolean = false,
) {
    private class FileState(
        var path: String,
        var content: ByteArray,
        var timestamps: NodeTimestamps?,
        var committed: Boolean,
        val local: Boolean = false,
        var dirty: Boolean = !committed,
        var blobSha: String? = null,
        var linked: Boolean = true,
        var saveFailed: Boolean = false,
    )

    private data class Handle(val file: FileState, val flags: Int, val saveOnClose: Boolean)

    private val mutex = Mutex()
    private val pending = linkedMapOf<String, FileState>()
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
        val remote = try {
            nodeProvider.list(path)
        } catch (cause: NoSuchFileException) {
            if (path !in directories) throw cause
            emptyList()
        }
        val entries = remote.associateByTo(linkedMapOf()) { it.name }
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
        val file = FileState(path, byteArrayOf(), times, committed = false, local = true)
        pending[path] = file
        timestamps[path] = times
        directoryChanged(parent(path))
        addHandle(file, flags, saveOnClose = true)
    }

    suspend fun open(path: String, flags: Int): Long = mutex.withLock {
        val info = lookupLocked(path) ?: throw NoSuchFileException(path)
        if (info.type != NodeInfo.Type.FILE) throw IsDirectoryException(path)
        val writing = flags and OpenFlags.O_ACCMODE.intValue() != OpenFlags.O_RDONLY.intValue()
        val staged = hidden[path] ?: localFile(path)
        if (writing && (!writable || staged?.local != true)) throw ReadOnlyFileSystemException()
        val file = staged ?: FileState(path, nodeProvider.readFile(path), info.timestamps, committed = true)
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
        val file = localFile(path) ?: run {
            if (lookupLocked(path) == null) throw NoSuchFileException(path)
            throw ReadOnlyFileSystemException()
        }
        resize(file, size)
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
        requireDirectory(parent(newpath))
        val destinationInfo = lookupLocked(newpath)
        if (destinationInfo?.type == NodeInfo.Type.DIRECTORY) throw IsDirectoryException(newpath)
        val sourceFile = localFile(oldpath)
        val destinationFile = localFile(newpath)
        val destinationSha = when {
            destinationFile != null && !destinationFile.committed -> null
            destinationInfo == null -> null
            else -> destinationFile?.blobSha ?: nodeProvider.fileEntry(newpath).sha
                ?: throw IOException("GitHub omitted the blob SHA for '$newpath'")
        }
        val sourceStates = (listOfNotNull(sourceFile) + handles.values.map { it.file }
            .filter { it.path == oldpath && it.linked }).distinct()
        val destinationStates = (listOfNotNull(destinationFile) + handles.values.map { it.file }
            .filter { it.path == newpath && it.linked }).distinct()

        if (sourceFile == null || sourceFile.committed) {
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
        if (sourceFile != null && !sourceFile.committed) {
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
        val info = lookupLocked(path) ?: throw NoSuchFileException(path)
        if (info.type == NodeInfo.Type.DIRECTORY) throw IsDirectoryException(path)
        val staged = pending[path]
        if (staged != null) {
            if (staged.committed) nodeProvider.deleteFile(path, staged.blobSha)
            pending.remove(path)
            staged.linked = false
        } else {
            nodeProvider.deleteFile(path)
        }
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
        writable && when (resolveGithubPath(path)) {
            is FsPath.BranchRoot -> type == NodeInfo.Type.DIRECTORY
            is FsPath.Content -> type == NodeInfo.Type.DIRECTORY || localFile(path) != null
            else -> false
        }
    }

    private suspend fun lookupLocked(path: String): NodeInfo? = hidden[path]?.let { info(it).copy(name = path.substringAfterLast('/')) }
        ?: pending[path]?.let(::info)
        ?: if (path in directories) directoryInfo(path) else nodeProvider.lookup(path)?.copy(timestamps = timestamps[path])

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

    private suspend fun save(file: FileState) {
        if (!file.dirty || !file.linked) return
        try {
            val entry = if (file.committed) {
                val sha = file.blobSha ?: throw IOException("GitHub omitted the blob SHA for '${file.path}'")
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
        const val MAX_FILE_SIZE = 100L * 1024 * 1024
        private val HIDDEN_NAME = Regex("\\.fuse_hidden[0-9a-f]{16}")
    }
}
