package core

import java.nio.file.FileSystemException

class IsDirectoryException(path: String) : FileSystemException(path, null, "Is a directory")
