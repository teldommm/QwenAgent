package com.mobiinfer.demo

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import org.json.JSONObject
import java.security.MessageDigest

/** Owned by the application, never by an Activity. No shell runs during restore or save. */
internal class Workspace(private val base: Path) {
    val root = base.resolve("work")
    private val copies = base.resolve("checkpoints")
    private var locked = true
    private val drafts = mutableSetOf<String>()

    fun initialize() {
        Files.createDirectories(base)
        val presets = if (Files.exists(root, NOFOLLOW_LINKS)) emptyList()
            else listOf("projects","shared","downloads","artifacts").map(root::resolve)
        for (dir in listOf(root, copies) + presets) {
            if (!Files.exists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
            require(Files.isDirectory(dir, NOFOLLOW_LINKS))
        }
    }

    private fun path(name: String): Path {
        require(Files.isDirectory(root, NOFOLLOW_LINKS))
        if (name.isEmpty()) return root
        var p = root
        for (part in name.split('/')) {
            require(part !in listOf("",".","..") && part.none { it.isISOControl() })
            p = p.resolve(part)
            require(!Files.isSymbolicLink(p)) { "Symbolic links are unsupported" }
        }
        return p
    }

    fun project(name: String): String {
        require(Files.isDirectory(path(name), NOFOLLOW_LINKS)) { "Choose an existing folder" }
        return if (name.isEmpty()) "/workspace" else "/workspace/$name"
    }

    data class Document(val text: String, val version: String?)
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun read(name: String): Document {
        val p = path(name)
        if (!Files.exists(p, NOFOLLOW_LINKS)) return Document("", null)
        require(Files.isRegularFile(p, NOFOLLOW_LINKS) && Files.size(p) <= 262144) { "Select a text file up to 256 KiB" }
        val bytes = Files.newInputStream(p, NOFOLLOW_LINKS).use { it.readBytes() }
        return Document(bytes.decodeToString(throwOnInvalidSequence=true),digest(bytes))
    }

    fun list(name: String): List<String> {
        val dir = path(name)
        require(Files.isDirectory(dir, NOFOLLOW_LINKS))
        return Files.newDirectoryStream(dir).use { entries ->
            entries.map { it.fileName.toString() + if (Files.isDirectory(it, NOFOLLOW_LINKS)) "/" else "" }.sorted()
        }
    }

    @Synchronized fun draft(name: String, dirty: Boolean) {
        if (dirty) { check(!locked); drafts.add(name) } else drafts.remove(name)
    }

    @Synchronized fun acquire() {
        check(!locked && drafts.isEmpty()) { "Save or discard edits before continuing" }
        locked = true
    }
    @Synchronized fun release() { locked = false }

    private fun replace(p: Path, prepare: (Path) -> Unit) {
        val tmp = Files.createTempFile(p.parent, ".save-", ".tmp")
        try {
            prepare(tmp)
            Files.move(tmp,p,ATOMIC_MOVE,REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    @Synchronized fun mkdir(name: String) {
        check(!locked)
        Files.createDirectory(path(name))
    }

    @Synchronized fun save(name: String, expected: String?, text: String) {
        check(!locked)
        val p = path(name)
        val bytes = text.toByteArray()
        require(bytes.size <= 262144) { "File exceeds 256 KiB" }
        replace(p) { tmp ->
            Files.write(tmp,bytes)
            if (expected != null && Files.isExecutable(p)) check(tmp.toFile().setExecutable(true,true))
            check(read(name).version == expected) { "Conflict. Compare with the disk version." }
        }
        drafts.remove(name)
    }

    // One small record per delegated text edit. Nothing is allocated on disk for chat or reads.
    private fun folder(id: String): Path {
        require(java.util.UUID.fromString(id).toString() == id)
        return copies.resolve(id)
    }

    private fun version(p: Path): String? {
        if (Files.notExists(p, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(p, NOFOLLOW_LINKS)) { "Expected a regular file" }
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(p,NOFOLLOW_LINKS).use { stream ->
            val buf = ByteArray(65536)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                hash.update(buf,0,n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } + ":" + Files.isExecutable(p)
    }

    private fun record(p: Path) = JSONObject(String(Files.readAllBytes(p), Charsets.UTF_8))
    private fun store(p: Path, data: JSONObject) = replace(p) { Files.write(it,data.toString().toByteArray()) }

    fun writeAcp(id: String, request: JSONObject) {
        val absolute = request.getString("path")
        require(absolute.startsWith("/workspace/"))
        val meta = request.optJSONObject("_meta")
        val encoding = meta?.optString("encoding").orEmpty().lowercase().replace("-","")
        require(encoding in listOf("","utf8","utf8bom"))
        var content = request.getString("content")
        if (meta?.optString("lineEnding") == "crlf")
            content = content.replace("\r\n","\n").replace("\n","\r\n")
        writeAgent(id,absolute.removePrefix("/workspace/"),content)
    }

    @Synchronized fun writeAgent(id: String, name: String, text: String) {
        check(locked)
        require(name.isNotEmpty() && ".git" !in name.split('/')) { "Git metadata cannot be edited" }
        val target = path(name)
        val before = version(target)
        val bytes = text.toByteArray()
        val after = digest(bytes) + ":" + Files.isExecutable(target)
        if (before == after) return
        val dir = folder(id)
        Files.createDirectories(dir)
        val key = digest(name.toByteArray())
        val meta = dir.resolve("$key.json")
        val backup = dir.resolve(key)
        val previous = if (Files.exists(meta)) record(meta) else null
        if (previous != null) {
            check(previous.getString("after") == before) { "File changed outside the editor" }
        } else if (before != null) {
            replace(backup) { Files.copy(target,it,REPLACE_EXISTING,COPY_ATTRIBUTES,NOFOLLOW_LINKS) }
            check(version(backup) == before) { "Original could not be verified" }
        }
        val entry = JSONObject().put("path",name).put("before",previous?.getString("before") ?: before.orEmpty())
            .put("after",after)
        // Persist intent before rename. On recovery only the exact written version can be undone.
        val tmp = Files.createTempFile(target.parent,".agent-", ".tmp")
        try {
            Files.write(tmp,bytes)
            if (Files.isExecutable(target)) check(tmp.toFile().setExecutable(true,true))
            store(meta,entry)
            try {
                check(version(path(name)) == before) { "File changed during save" }
                Files.move(tmp,target,ATOMIC_MOVE,REPLACE_EXISTING)
            } catch (e: Exception) {
                if (previous == null) Files.deleteIfExists(meta) else store(meta,previous)
                throw e
            }
        } finally { Files.deleteIfExists(tmp) }
    }

    private fun edits(id: String): List<JSONObject> {
        val dir = folder(id)
        if (Files.notExists(dir)) return emptyList()
        return Files.newDirectoryStream(dir,"*.json").use { entries ->
            entries.map(::record).filter { it.getString("before") != it.getString("after") }
        }
    }

    fun paths(id: String) = edits(id).map { it.getString("path") }.sorted()

    // Checkpoints only survive for the most recent delegated edits.
    @Synchronized fun originalText(id: String, name: String): String {
        val key = digest(name.toByteArray())
        val dir = folder(id)
        val meta = record(dir.resolve("$key.json"))
        require(meta.getString("path") == name)
        val before = meta.getString("before")
        if (before.isEmpty()) return ""
        val source = dir.resolve(key)
        require(Files.isRegularFile(source, NOFOLLOW_LINKS) && Files.size(source) <= 262144 &&
            version(source) == before) { "Original unavailable or too large" }
        return Files.newInputStream(source, NOFOLLOW_LINKS).use { it.readBytes() }
            .decodeToString(throwOnInvalidSequence=true)
    }

    @Synchronized fun rollback(id: String): List<String> {
        check(locked)
        val skipped = mutableListOf<String>()
        for (entry in edits(id)) {
            val name = entry.getString("path")
            try {
                require(".git" !in name.split('/'))
                val target = path(name)
                val before = entry.getString("before")
                val expected = entry.getString("after")
                val current = version(target)
                if (current.orEmpty() == before) continue
                check(current == expected)
                if (before.isEmpty()) {
                    Files.delete(target)
                } else {
                    val backup = folder(id).resolve(digest(name.toByteArray()))
                    replace(target) { tmp ->
                        Files.copy(backup,tmp,REPLACE_EXISTING,COPY_ATTRIBUTES,NOFOLLOW_LINKS)
                        check(version(tmp) == before && version(path(name)) == expected)
                    }
                }
            } catch (_: Exception) {
                skipped.add(name)
            }
        }
        return skipped.sorted()
    }

    fun prune(keep: String?) {
        Files.newDirectoryStream(copies).use { entries ->
            for (p in entries) {
                val name = p.fileName.toString()
                if (name != keep && name.matches(Regex("[a-f0-9-]{36}")))
                    LinuxRootfs.deleteRecursivelyNoFollow(p)
            }
        }
    }
}
