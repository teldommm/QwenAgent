package com.mobiinfer.demo

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import org.json.JSONObject
import java.security.MessageDigest

/** Owned by the application, never by an Activity. No shell runs during restore or save. */
internal class Workspace(private val base: Path, private val stamp: (Path) -> String? = ::fileStamp) {
    val root = base.resolve("work")
    private val copies = base.resolve("checkpoints")
    @Volatile private var locked = true
    private val drafts = mutableSetOf<String>()

    fun initialize() {
        Files.createDirectories(base)
        val presets = if (Files.exists(root, NOFOLLOW_LINKS)) emptyList()
            else listOf("projects","shared","downloads","artifacts").map(root::resolve)
        for (dir in listOf(root, copies, objects) + presets) {
            if (!Files.exists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir)
            require(Files.isDirectory(dir, NOFOLLOW_LINKS))
        }
    }

    internal fun path(name: String): Path {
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
    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = buildString {
        for (byte in bytes) {
            val b = byte.toInt() and 255
            append("0123456789abcdef"[b shr 4])
            append("0123456789abcdef"[b and 15])
        }
    }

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
        observed.clear()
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
        require(".git" !in name.split('/'))
        Files.createDirectory(path(name))
    }

    @Synchronized fun save(name: String, expected: String?, text: String) {
        check(!locked)
        require(".git" !in name.split('/'))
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


    internal fun folder(id: String): Path {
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
        return hex(hash.digest()) + ":" + Files.isExecutable(p)
    }

    private fun record(p: Path) = JSONObject(String(Files.readAllBytes(p), Charsets.UTF_8))
    private fun store(p: Path, data: JSONObject) = replace(p) { Files.write(it,data.toString().toByteArray()) }

    private var snapshotUsage = Triple(0L,0,0)

    fun checkImportFits(stage: Path, destination: String) {
        check(locked)
        val (used,count,paths) = snapshotUsage
        var bytes = used
        var entries = count
        var names = paths
        Files.walk(stage).use { tree ->
            tree.forEach { p ->
                names += (destination + "/" + stage.relativize(p)).toByteArray().size
                if (Files.isRegularFile(p,NOFOLLOW_LINKS)) bytes += Files.size(p)
                require(++entries <= MAX_ENTRIES && bytes <= MAX_BYTES && names <= 1048576) {
                    "После импорта рабочая папка превысит лимит отката"
                }
            }
        }
    }

    private val observed = mutableMapOf<String,String>()
    // A private object is immutable. Never hard-link an editable file.
    private val objects = base.resolve("originals")
    private val index = base.resolve("shell-index")
    private fun blob(v: String): Path {
        require(v.matches(Regex("[a-f0-9]{64}:(true|false)")))
        return objects.resolve(v)
    }

    private fun capture(file: Path, expected: String? = null): String {
        if (expected != null && Files.isRegularFile(blob(expected),NOFOLLOW_LINKS)) return expected
        check(objects.toFile().usableSpace > Files.size(file) + RESERVE) { "Не хватает места для отката" }
        val tmp = Files.createTempFile(objects,".copy-",".tmp")
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            java.security.DigestInputStream(Files.newInputStream(file,NOFOLLOW_LINKS),hash).use { input ->
                Files.newOutputStream(tmp).use { input.copyTo(it,65536) }
            }
            val exec = Files.isExecutable(file)
            if (exec) check(tmp.toFile().setExecutable(true,true))
            val v = hex(hash.digest()) + ":" + exec
            check(expected == null || v == expected) { "Файл изменился при копировании" }
            val dest = blob(v)
            if (Files.notExists(dest,NOFOLLOW_LINKS)) Files.move(tmp,dest,ATOMIC_MOVE)
            check(Files.isRegularFile(dest,NOFOLLOW_LINKS) && Files.size(dest) == Files.size(file))
            return v
        } finally { Files.deleteIfExists(tmp) }
    }

    private fun scan(copying: Boolean, stop: () -> Unit = {}): JSONObject {
        val old = if (Files.exists(index)) record(index) else JSONObject()
        val next = JSONObject()
        var dirty = false
        val result = JSONObject()
        var left = MAX_BYTES
        var entries = 0
        var pathBytes = 0
        require(Files.isDirectory(root,NOFOLLOW_LINKS))
        Files.walkFileTree(root,object : SimpleFileVisitor<Path>() {
            fun add(p: Path, dir: Boolean) {
                stop()
                val name = root.relativize(p).joinToString("/")
                require(path(name) == p)
                pathBytes += name.toByteArray().size
                require(++entries <= (if (copying) MAX_ENTRIES else 100000) &&
                    pathBytes <= (if (copying) 1048576 else 8388608)) {
                    "Превышен лимит снимка. Уменьшите размер проекта."
                }
                if (dir) { result.put(name,"D"); return }
                if (copying) {
                    left -= Files.size(p)
                    require(left >= 0) { "Более 128 МиБ исходных файлов. Команда не запущена." }
                }
                val key = stamp(p)
                val previous = old.optJSONObject(name)
                val cached = previous?.takeIf { key != null && it.optString("stamp") == key }?.getString("v")
                // Even with no reliable stat key, hash before deciding to copy.
                val known = if (key == null) checkNotNull(version(p)) else cached
                val state = if (copying) capture(p,known) else known ?: checkNotNull(version(p))
                if (key != null) check(stamp(p) == key) { "Файл изменился во время проверки" }
                if (previous?.optString("v") != state || previous.optString("stamp") != key.orEmpty())
                    dirty = true
                next.put(name,JSONObject().put("stamp",key.orEmpty()).put("v",state))
                result.put(name,state)
            }
            override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes): FileVisitResult {
                if (dir != root) {
                    if (dir.fileName.toString() in EXCLUDED) return FileVisitResult.SKIP_SUBTREE
                    add(dir,true)
                }
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && file.fileName.toString() != ".git") add(file,false)
                return FileVisitResult.CONTINUE
            }
        })
        if (dirty || old.length() != next.length()) store(index,next)
        if (copying) snapshotUsage = Triple(MAX_BYTES-left,entries,pathBytes)
        return result
    }

    private fun changes(before: JSONObject, after: JSONObject): List<JSONObject> =
        (before.keys().asSequence().toSet() + after.keys().asSequence().toSet()).sorted().mapNotNull { name ->
            val old = before.optString(name,"")
            val now = after.optString(name,"")
            if (old == now) null else JSONObject().put("path",name).put("before",old).put("after",now)
        }

    // First Shell invocation upgrades the lazy ACP journal without losing
    // earlier file versions. An incomplete scan never authorizes a command.
    fun snapshot(id: String, stop: () -> Unit = {}) {
        check(locked)
        val dir = folder(id)
        val full = dir.resolve("full")
        if (Files.isRegularFile(full,NOFOLLOW_LINKS)) return
        val before = scan(true,stop)
        val touched = dir.resolve("touched")
        if (Files.exists(touched)) {
            val prior = record(touched)
            prior.keys().forEach { before.put(it,prior.getString(it)) }
        }
        stop()
        Files.createDirectories(dir)
        store(full,before)
    }

    // Idempotent after a crash between writing the result and committing Room.
    fun seal(id: String): List<String> {
        check(locked)
        val dir = folder(id)
        val full = dir.resolve("full")
        val touched = dir.resolve("touched")
        val delta = dir.resolve("delta")
        if (Files.exists(delta) || (Files.notExists(full) && Files.notExists(touched))) return paths(id)
        val all = Files.exists(full)
        val before = record(if (all) full else touched)
        val after = if (all) scan(false) else JSONObject().also { out ->
            before.keys().forEach { name -> out.put(name,version(path(name)).orEmpty()) }
        }
        val diff = JSONObject()
        for (entry in changes(before,after)) diff.put(entry.getString("path"),entry)
        store(delta,diff)
        Files.deleteIfExists(full)
        Files.deleteIfExists(touched)
        return diff.keys().asSequence().sorted().toList()
    }

    private fun acpPath(request: JSONObject): String {
        val path = request.getString("path")
        require(path.startsWith("/workspace/"))
        return path.removePrefix("/workspace/").also { require(it.isNotBlank()) }
    }

    fun readAcp(request: JSONObject): JSONObject {
        check(locked)
        val name = acpPath(request)
        val p = path(name)
        if (Files.notExists(p,NOFOLLOW_LINKS)) {
            observed.remove(name)
            throw NoSuchFileException(name)
        }
        require(Files.isRegularFile(p,NOFOLLOW_LINKS) && Files.size(p) <= 4194304) { "Text file exceeds 4 MiB" }
        val bytes = Files.newInputStream(p,NOFOLLOW_LINKS).use { it.readBytes() }
        val v = digest(bytes) + ":" + Files.isExecutable(p)
        val text = bytes.decodeToString(throwOnInvalidSequence=true)
        val start = request.optInt("line",1).coerceAtLeast(1)-1
        val limit = request.optInt("limit",Int.MAX_VALUE).coerceAtLeast(0)
        val content = if (start == 0 && limit == Int.MAX_VALUE) text else
            text.splitToSequence('\n').drop(start).take(limit).joinToString("\n")
        observed[name] = v
        return JSONObject().put("content",content)
    }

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

    fun writeAgent(id: String, name: String, text: String) {
        check(locked)
        require(name.isNotEmpty() && name.split('/').none { it in EXCLUDED })
        val dir = folder(id)
        val target = path(name)
        val current = version(target)
        check(current == observed[name]) { "Read the current version before editing" }
        val bytes = text.toByteArray()
        require(bytes.size <= 4194304)
        val next = digest(bytes) + ":" + Files.isExecutable(target)
        if (next == current) return
        if (Files.notExists(dir.resolve("full"))) {
            val touched = dir.resolve("touched")
            val prior = if (Files.exists(touched)) record(touched) else JSONObject()
            if (!prior.has(name)) {
                if (current != null) capture(target,current)
                Files.createDirectories(dir)
                store(touched,prior.put(name,current.orEmpty()))
            }
        }
        replace(target) { tmp ->
            Files.write(tmp,bytes)
            if (current != null && Files.isExecutable(target)) check(tmp.toFile().setExecutable(true,true))
            check(version(path(name)) == current) { "File changed during save" }
        }
        observed[name] = next
    }

    private fun edits(id: String): List<JSONObject> {
        val dir = folder(id)
        if (Files.notExists(dir)) return emptyList()
        if (Files.isRegularFile(dir.resolve("delta"),NOFOLLOW_LINKS)) {
            val diff = record(dir.resolve("delta"))
            return diff.keys().asSequence().map { diff.getJSONObject(it) }.toList()
        }
        // Older app versions stored one record per ACP edit.
        return Files.newDirectoryStream(dir,"*.json").use { entries ->
            entries.map(::record).filter { it.getString("before") != it.getString("after") }
        }
    }

    fun paths(id: String) = edits(id).map { it.getString("path") }.sorted()


    fun originalText(id: String, name: String): String {
        val key = digest(name.toByteArray())
        val dir = folder(id)
        val meta = edits(id).first { it.getString("path") == name }
        require(meta.getString("path") == name)
        val before = meta.getString("before")
        if (before.isEmpty()) return ""
        val source = if (Files.exists(dir.resolve("delta"))) blob(before) else dir.resolve(key)
        require(Files.isRegularFile(source, NOFOLLOW_LINKS) && Files.size(source) <= 262144 &&
            version(source) == before) { "Original unavailable or too large" }
        return Files.newInputStream(source, NOFOLLOW_LINKS).use { it.readBytes() }
            .decodeToString(throwOnInvalidSequence=true)
    }

    fun rollback(id: String): List<String> {
        check(locked)
        val skipped = mutableSetOf<String>()
        val changes = edits(id)
        // Remove created leaves first, then recreate deleted parents. Never
        // recurse on delete: later files in a directory must survive undo.
        val ordered = changes.sortedBy {
            val depth = it.getString("path").count { c -> c == '/' }
            when (it.getString("before")) { "" -> -depth-1; "D" -> depth; else -> Int.MAX_VALUE }
        }
        for (entry in ordered) {
            val name = entry.getString("path")
            try {
                require(name.isNotEmpty() && ".git" !in name.split('/'))
                val target = path(name)
                val before = entry.getString("before")
                val expected = entry.getString("after")
                fun current() = if (Files.isDirectory(target,NOFOLLOW_LINKS)) "D" else version(target).orEmpty()
                if (current() == before) continue
                check(current() == expected)
                when {
                    before.isEmpty() -> Files.delete(target)
                    before == "D" -> { check(expected.isEmpty()); Files.createDirectory(target) }
                    else -> {
                        check(expected != "D")
                        val backup = if (Files.exists(folder(id).resolve("delta"))) blob(before)
                            else folder(id).resolve(digest(name.toByteArray()))
                        replace(target) { tmp ->
                            Files.copy(backup,tmp,REPLACE_EXISTING,COPY_ATTRIBUTES,NOFOLLOW_LINKS)
                            check(version(tmp) == before && current() == expected)
                        }
                    }
                }
            } catch (_: Exception) { skipped.add(name) }
        }
        return skipped.sorted()
    }

    fun prune(keep: Set<String>) {
        val live = mutableSetOf<String>()
        if (Files.isRegularFile(index,NOFOLLOW_LINKS)) {
            val cache = record(index)
            cache.keys().forEach { live.add(cache.getJSONObject(it).getString("v")) }
        }
        for (id in keep) for (change in edits(id)) live.add(change.getString("before"))
        Files.newDirectoryStream(objects).use { entries ->
            for (p in entries) if (p.fileName.toString() !in live) Files.deleteIfExists(p)
        }
        Files.newDirectoryStream(base,".project-*").use { entries ->
            for (p in entries) LinuxRootfs.deleteRecursivelyNoFollow(p)
        }
        Files.newDirectoryStream(copies).use { entries ->
            for (p in entries) {
                val name = p.fileName.toString()
                if (name !in keep && (name.matches(Regex("[a-f0-9-]{36}")) || name.startsWith(".stage-")))
                    LinuxRootfs.deleteRecursivelyNoFollow(p)
            }
        }
    }

    companion object {
        const val MAX_BYTES = 128L * 1024 * 1024
        const val MAX_ENTRIES = 10000
        const val RESERVE = 32L * 1024 * 1024
        val EXCLUDED = setOf(".git","node_modules",".venv","__pycache__",".pytest_cache",".gradle")
        const val SCOPE = "Редактор агента сохраняет только изменяемые файлы. Перед первой командой Shell " +
            "проверяется /workspace до 128 МиБ и 10 000 записей. Откат не включает .git, node_modules, .venv, " +
            "__pycache__, .pytest_cache, .gradle, ссылки, специальные файлы и внешние действия."
    }
}

// Size and mtime alone can miss replacements. Fall back to reading the file
// on older Android or where reliable change timestamps are unavailable.
private fun fileStamp(path: Path): String? {
    if (android.os.Build.VERSION.SDK_INT < 27) return null
    val s = android.system.Os.lstat(path.toString())
    val change = s.st_ctim
    if (change.tv_nsec == 0L) return null
    return "${s.st_dev}:${s.st_ino}:${s.st_size}:${s.st_mode}:${change.tv_sec}:${change.tv_nsec}"
}
