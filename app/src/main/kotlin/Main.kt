package org.scobca.app

import core.MemoryModel
import core.entities.DirectoryNode
import core.entities.FileNode
import mountFileSystem
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) {
    require(args.size <= 1) { "Usage: ./gradlew :app:run [--args='<mount-directory>']" }

    val mountPoint = Path.of(args.firstOrNull() ?: "mnt").toAbsolutePath().normalize()
    Files.createDirectories(mountPoint)

    val memoryModel = MemoryModel
    memoryModel.addNode("/src", DirectoryNode(name = "src"))
    memoryModel.addNode("/src/public", DirectoryNode(name = "public"))
    memoryModel.addNode(
        "/src/public/Hello.txt",
        FileNode(name = "Hello.txt", content = "Hello! This is file example!".toByteArray())
    )

    mountFileSystem(mountPoint, memoryModel)
}
