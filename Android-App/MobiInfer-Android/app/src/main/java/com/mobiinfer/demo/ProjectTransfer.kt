package com.mobiinfer.demo

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document
import java.io.*
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.*

internal fun projectPart(name: String): String {
    require(name.isNotBlank() && name !in listOf(".","..") && name !in Workspace.EXCLUDED && name.toByteArray().size <= 255 &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }) { "Недопустимое имя · $name" }
    return name
}

// Inputs are written into an empty private staging directory. A ZIP link is
// treated as ordinary data. No archive-supplied mode, owner or target is used.
internal class ProjectTransfer(private val stage: Path, private val stop: () -> Unit) {
    private val seen = hashSetOf<String>()
    private var remaining = Workspace.MAX_BYTES
    private var count = 0

    private fun entry(name: String, input: InputStream?) {
        stop()
        val parts = name.split('/')
        require(parts.size <= 48 && name.length <= 2048 && seen.add(name)) { "Повтор или слишком длинный путь" }
        var p = stage
        for ((i,part) in parts.withIndex()) {
            p = p.resolve(projectPart(part))
            if (i < parts.lastIndex || input == null) {
                if (Files.notExists(p,NOFOLLOW_LINKS)) {
                    require(++count <= Workspace.MAX_ENTRIES)
                    Files.createDirectory(p)
                }
                check(Files.isDirectory(p,NOFOLLOW_LINKS))
            }
        }
        if (input == null) return
        require(++count <= Workspace.MAX_ENTRIES)
        Files.newOutputStream(p,StandardOpenOption.CREATE_NEW).use { out ->
            val buf = ByteArray(65536)
            while (true) {
                stop()
                val n = input.read(buf)
                if (n < 0) break
                remaining -= n
                require(remaining >= 0 && stage.toFile().usableSpace > Workspace.RESERVE) { "Лимит импорта или нехватка места" }
                out.write(buf,0,n)
            }
        }
    }

    fun unzip(stream: InputStream) {
        ZipInputStream(stream.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                entry(e.name.removeSuffix("/"),if (e.isDirectory) null else zip)
                if (e.isDirectory) require(zip.read() == -1)
                zip.closeEntry()
            }
        }
        require(seen.isNotEmpty()) { "Пустой или повреждённый архив" }
    }

    fun tree(resolver: ContentResolver, uri: Uri) {
        val ids = mutableSetOf<String>()
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE)
        fun visit(id: String, prefix: String) {
            stop()
            val children = Docs.buildChildDocumentsUriUsingTree(uri,id)
            checkNotNull(resolver.query(children,cols,null,null,null)).use { cursor ->
                while (cursor.moveToNext()) {
                    stop()
                    val child = requireNotNull(cursor.getString(0))
                    require(ids.add(child))
                    val part = requireNotNull(cursor.getString(1))
                    if (part in Workspace.EXCLUDED) continue
                    val name = prefix + projectPart(part)
                    if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                        entry(name,null)
                        visit(child,"$name/")
                    } else {
                        val doc = Docs.buildDocumentUriUsingTree(uri,child)
                        checkNotNull(resolver.openInputStream(doc)).use { entry(name,it) }
                    }
                }
            }
        }
        visit(Docs.getTreeDocumentId(uri),"")
    }
}

internal fun Workspace.importProject(name: String, stop: () -> Unit, fill: (ProjectTransfer) -> Unit) {
    val dest = path(name)
    name.split('/').forEach(::projectPart)
    require(Files.notExists(dest,NOFOLLOW_LINKS)) { "Такая папка уже существует" }
    val stage = Files.createTempDirectory(root.parent,".project-")
    try {
        fill(ProjectTransfer(stage,stop))
        checkImportFits(stage,name)
        stop()
        check(Files.notExists(path(name),NOFOLLOW_LINKS))
        Files.move(stage,dest,ATOMIC_MOVE)
    } finally { LinuxRootfs.deleteRecursivelyNoFollow(stage) }
}

internal fun Workspace.exportProject(name: String, output: OutputStream, stop: () -> Unit) {
    val dir = path(name)
    check(Files.isDirectory(dir,NOFOLLOW_LINKS))
    if (name.isNotEmpty()) name.split('/').forEach(::projectPart)
    ZipOutputStream(output.buffered()).use { zip ->
        fun visit(folder: Path) {
            Files.newDirectoryStream(folder).use { entries ->
                for (p in entries) {
                    stop()
                    if (p.fileName.toString() in Workspace.EXCLUDED) continue
                    val directory = Files.isDirectory(p,NOFOLLOW_LINKS)
                    if (!directory && !Files.isRegularFile(p,NOFOLLOW_LINKS)) continue
                    val parts = dir.relativize(p)
                    require(parts.nameCount <= 48)
                    val key = parts.joinToString("/") { projectPart(it.toString()) }
                    zip.putNextEntry(ZipEntry(if (directory) "$key/" else key))
                    if (!directory) Files.newInputStream(p,NOFOLLOW_LINKS).use { it.copyTo(zip) }
                    zip.closeEntry()
                    if (directory) visit(p)
                }
            }
        }
        visit(dir)
    }
}

internal fun Workspace.relocate(name: String, destination: String?) {
    name.split('/').forEach(::projectPart)
    val source = path(name)
    Files.walk(source).use { tree ->
        tree.forEach { p ->
            require(p.fileName.toString() !in Workspace.EXCLUDED &&
                (Files.isRegularFile(p,NOFOLLOW_LINKS) || Files.isDirectory(p,NOFOLLOW_LINKS))) {
                "Внутри есть исключённые пути. Перенесите их вручную."
            }
        }
    }
    if (destination == null) {
        LinuxRootfs.deleteRecursivelyNoFollow(source)
    } else {
        destination.split('/').forEach(::projectPart)
        val dest = path(destination)
        require(!dest.startsWith(source) && Files.notExists(dest,NOFOLLOW_LINKS)) { "Выберите свободный путь" }
        Files.move(source,dest,ATOMIC_MOVE)
    }
}

// Export underneath a newly created provider directory. Never replace existing
// children or grant the app permanent access to the chosen tree.
internal fun Workspace.exportTree(name: String, resolver: ContentResolver, tree: Uri, stop: () -> Unit) {
    require(tree.scheme == "content")
    val source = path(name)
    if (name.isNotEmpty()) name.split('/').forEach(::projectPart)
    require(Files.isDirectory(source,NOFOLLOW_LINKS))
    val parent = Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree))
    val out = checkNotNull(Docs.createDocument(resolver,parent,Document.MIME_TYPE_DIR,
        name.substringAfterLast('/').ifEmpty { "workspace" }))
    fun visit(dir: Path, dest: Uri, depth: Int) {
        require(depth <= 48)
        Files.newDirectoryStream(dir).use { entries ->
            for (p in entries) {
                stop()
                if (p.fileName.toString() in Workspace.EXCLUDED) continue
                val directory = Files.isDirectory(p,NOFOLLOW_LINKS)
                if (!directory && !Files.isRegularFile(p,NOFOLLOW_LINKS)) continue
                val mime = if (directory) Document.MIME_TYPE_DIR else "application/octet-stream"
                val next = checkNotNull(Docs.createDocument(resolver,dest,mime,projectPart(p.fileName.toString())))
                if (directory) visit(p,next,depth+1)
                else Files.newInputStream(p,NOFOLLOW_LINKS).use { input ->
                    checkNotNull(resolver.openOutputStream(next,"wt")).use { stream -> input.copyTo(stream) }
                }
            }
        }
    }
    visit(source,out,0)
}
