// Local Agent fork. Extract a larger APK-bundled image with the upstream safe installer.
package com.mobiinfer.demo
import kotlinx.coroutines.currentCoroutineContext
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.ensureActive
internal object LinuxRootfs {
    fun complete(root: Path): Boolean = Files.isDirectory(root, NOFOLLOW_LINKS) &&
        Files.isDirectory(root.resolve("bin"), NOFOLLOW_LINKS) &&
        Files.isRegularFile(root.resolve("bin/busybox"), NOFOLLOW_LINKS) &&
        Files.isRegularFile(root.resolve("bin/sh"))

    /**
     * Atomically renames a corrupted or incomplete [destination] to a sibling
     * `.corrupt-<uuid>` path and removes it recursively without following symlinks.
     */
    fun quarantineAndRemoveCorrupt(destination: Path) {
        if (!Files.exists(destination, NOFOLLOW_LINKS)) return
        val parent = destination.parent ?: return
        val trash = parent.resolve(".corrupt-${UUID.randomUUID()}")
        val target = try {
            Files.move(destination, trash, ATOMIC_MOVE)
            trash
        } catch (_: IOException) {
            destination
        }
        deleteRecursivelyNoFollow(target)
    }

    /**
     * Safely removes obsolete older `alpine-*` rootfs directories and leftover
     * `.corrupt-*`/`.install-*` staging directories under [baseDir] without
     * following symlinks, preserving [keepVersion], `work`, and `tmp`.
     */
    fun cleanupObsoleteRoots(baseDir: Path, keepVersion: String) {
        if (!Files.isDirectory(baseDir, NOFOLLOW_LINKS)) return
        val entries = try {
            Files.newDirectoryStream(baseDir).use { it.toList() }
        } catch (_: IOException) {
            return
        }
        for (entry in entries) {
            val name = entry.fileName?.toString() ?: continue
            if (name == keepVersion || name == "work" || name == "tmp") continue
            if (name.startsWith("alpine-") || name.startsWith(".corrupt-") || name.startsWith(".install-")) {
                runCatching { deleteRecursivelyNoFollow(entry) }
            }
        }
    }

    internal fun deleteRecursivelyNoFollow(root: Path) {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root)
            return
        }
        // walkFileTree never follows symlinks unless FOLLOW_LINKS is explicitly requested.
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                    dir.toFile().apply {
                        setReadable(true, true)
                        setWritable(true, true)
                        setExecutable(true, true)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    suspend fun install(index: InputStream, archive: InputStream, destination: Path) {
        val stage = Files.createTempDirectory(destination.parent, ".install-")
        try {
            GZIPInputStream(archive.buffered()).use { data ->
                index.bufferedReader().use { rows -> extract(rows.lineSequence(), data, stage) }
            }
            check(Files.isDirectory(stage.resolve("bin"), NOFOLLOW_LINKS))
            check(Files.isRegularFile(stage.resolve("bin/busybox"), NOFOLLOW_LINKS))
            check(Files.readSymbolicLink(stage.resolve("bin/sh")).toString() == "busybox")
            currentCoroutineContext().ensureActive()
            if (Files.exists(destination, NOFOLLOW_LINKS) && !complete(destination)) {
                quarantineAndRemoveCorrupt(destination)
            }
            Files.move(stage, destination, ATOMIC_MOVE)
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) {
                deleteRecursivelyNoFollow(stage)
            }
        }
    }

    private suspend fun extract(rows: Sequence<String>, data: InputStream, stage: Path) {
        val links = mutableListOf<Pair<Path, Path>>()
        var position = 0
        val buffer = ByteArray(32 * 1024)
        for (line in rows) {
            currentCoroutineContext().ensureActive()
            val entry = line.split('\t')
            val name = entry[1]
            require(name.split('/').none { it.isBlank() || it == "." || it == ".." })
            val file = stage.resolve(name)
            when (entry[0]) {
                "dir" -> Files.createDirectory(file)
                "bin", "file" -> {
                    val offset = entry[2].toInt()
                    val length = entry[3].toInt()
                    require(offset >= position && length >= 0 && offset.toLong() + length <= 1800L * 1024 * 1024)
                    while (position < offset) {
                        val skipped = data.skip((offset - position).toLong()).toInt()
                        if (skipped <= 0) throw EOFException()
                        position += skipped
                    }
                    Files.newOutputStream(file, java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                        while (position < offset + length) {
                            val count = data.read(buffer, 0, minOf(buffer.size, offset + length - position))
                            if (count <= 0) throw EOFException()
                            out.write(buffer, 0, count)
                            position += count
                        }
                    }
                    if (entry[0] == "bin") check(file.toFile().setExecutable(true, true))
                }
                "link" -> {
                    val target = file.fileSystem.getPath(entry[2])
                    require(!target.isAbsolute && file.parent.resolve(target).normalize().startsWith(stage))
                    links.add(file to target)
                }
                else -> error("Invalid Linux image entry")
            }
        }
        // No archive entry can redirect later file writes through a symlink.
        for ((file, target) in links) {
            check(Files.isDirectory(file.parent, NOFOLLOW_LINKS))
            Files.createSymbolicLink(file, target)
        }
    }
}
