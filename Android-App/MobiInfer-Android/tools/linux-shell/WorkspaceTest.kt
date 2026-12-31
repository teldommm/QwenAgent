package com.mobiinfer.demo

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

fun main() {
    val base = Files.createTempDirectory("workspace-test")
    fun id() = UUID.randomUUID().toString()
    fun fails(action: () -> Unit) = check(runCatching { action() }.isFailure)
    fun zip(vararg keys: String) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z ->
            for (key in keys) {
                z.putNextEntry(ZipEntry(key))
                z.write("data".toByteArray())
                z.closeEntry()
            }
        }
    }.toByteArray().inputStream()
    try {
        val w = Workspace(base)
        w.initialize()
        w.release()
        w.save("projects/file",null,"uncommitted")
        val version = w.read("projects/file").version
        fails { w.save("projects/file",null,"wrong") }
        fails { w.read("../outside") }
        val link = Files.createSymbolicLink(w.root.resolve("alias"),base)
        fails { w.save("alias/test",null,"escape") }
        w.draft("x",true)
        fails { w.acquire() }
        w.draft("x",false)
        w.acquire()
        fails { w.acquire() }
        fails { w.save("projects/file",version,"blocked") }
        val git = Files.createDirectories(w.root.resolve("projects/.git")).resolve("index")
        Files.write(git,byteArrayOf(1))
        val first = id()
        w.snapshot(first)
        fun request(path: String) = JSONObject().put("path",path)
        fun write(path: String,text: String) = w.writeAcp(first,request(path).put("content",text))
        for (bad in listOf("/workspace/alias/escape","/workspace/../escape","/workspace/.git/config","/tmp/out"))
            fails { write(bad,"x") }
        val file = "/workspace/projects/file"
        fails { write(file,"blind write") }
        check(w.readAcp(request(file)).getString("content") == "uncommitted")
        Files.write(w.root.resolve("projects/file"),"shell".toByteArray())
        fails { write(file,"stale write") }
        w.readAcp(request(file))
        write(file,"first")
        write(file,"second")
        write("/workspace/new","content")
        Files.write(w.root.resolve("conflict"),"agent".toByteArray())
        Files.write(git,byteArrayOf(2))
        Files.createDirectory(w.root.resolve("empty"))
        Files.delete(w.root.resolve("shared"))
        val reopened = Workspace(base)
        reopened.initialize()
        val names = listOf("conflict","empty","new","projects/file","shared")
        check(reopened.seal(first)==names)
        check(reopened.originalText(first,"projects/file")=="uncommitted")
        check(reopened.originalText(first,"new").isEmpty())
        Files.write(w.root.resolve("conflict"),"manual".toByteArray())
        check(reopened.seal(first)==names)
        val second = id()
        reopened.snapshot(second)
        check(reopened.rollback(first)==listOf("conflict"))
        check(w.read("projects/file").text=="uncommitted")
        check(!Files.exists(w.root.resolve("new")) && !Files.exists(w.root.resolve("empty")))
        check(Files.isDirectory(w.root.resolve("shared")))
        check(w.read("conflict").text=="manual")
        check(Files.readAllBytes(git).single()==2.toByte() && Files.isSymbolicLink(link))
        reopened.seal(second)
        check(reopened.rollback(second).isEmpty())
        check(w.read("projects/file").text=="second")
        w.prune(setOf(first,second))
        check(w.paths(first)==names && w.paths(second).isNotEmpty())
        val bad = id()
        fails { w.snapshot(bad) { error("cancel") } }
        check(Files.notExists(w.folder(bad)))
        val huge = w.root.resolve("large.bin")
        java.io.RandomAccessFile(huge.toFile(),"rw").use { it.setLength(Workspace.MAX_BYTES+1) }
        fails { w.snapshot(bad) }
        check(Files.notExists(w.folder(bad)))
        Files.delete(huge)

        for (key in listOf("../escape","a/../../escape","/absolute","a\\evil",".git/config","p/.git/index","a//b")) {
            fails { w.importProject("bad",{}) { it.unzip(zip("ok",key)) } }
            check(!Files.exists(w.root.resolve("bad")))
        }
        check(Files.notExists(base.resolve("escape")))
        w.importProject("safe",{}) { it.unzip(zip("nested/file","zero")) }
        fails { w.importProject("safe",{}) { it.unzip(zip("other")) } }
        val archive = ByteArrayOutputStream()
        w.exportProject("safe",archive,{})
        w.importProject("copy",{}) { it.unzip(archive.toByteArray().inputStream()) }
        check(w.read("copy/nested/file").text=="data")
        fails { w.relocate("projects",null) }
        fails { w.relocate("alias",null) }
        fails { w.relocate("safe","copy") }
        w.relocate("copy","projects/moved")
        check(w.read("projects/moved/zero").text=="data")
        w.relocate("projects/moved",null)
        check(!Files.exists(w.root.resolve("projects/moved")))

        // A read-only turn never scans or copies the tree. A text-only
        // change snapshots just that path, even if a large cache is present.
        val separate = Files.createDirectory(base.resolve("test-lazy"))
        var stamps = 0
        val lazy = Workspace(separate) { file ->
            stamps++
            Files.getAttribute(file,"unix:ctime").toString() + ":" + Files.size(file)
        }
        lazy.initialize()
        val src = lazy.root.resolve("source")
        val unrelated = lazy.root.resolve("other")
        val cache = Files.createDirectory(lazy.root.resolve("node_modules")).resolve("big")
        java.io.RandomAccessFile(cache.toFile(),"rw").use { it.setLength(Workspace.MAX_BYTES+1) }
        Files.write(src,"start".toByteArray())
        Files.write(unrelated,"untouched".toByteArray())
        fun objects() = Files.newDirectoryStream(separate.resolve("originals")).use { it.toList() }
        val readOnly = id()
        lazy.readAcp(request("/workspace/source"))
        check(lazy.seal(readOnly).isEmpty() && objects().isEmpty() && stamps == 0)
        val edit = id()
        lazy.writeAgent(edit,"source","next")
        lazy.writeAgent(edit,"source","then")
        check(objects().size == 1 && stamps == 0)
        check(lazy.seal(edit) == listOf("source"))
        check(lazy.originalText(edit,"source") == "start")
        check(lazy.rollback(edit).isEmpty() && lazy.read("source").text == "start")
        val mixed = id()
        lazy.readAcp(request("/workspace/source"))
        lazy.writeAgent(mixed,"source","edit")
        lazy.snapshot(mixed)
        val count = stamps
        lazy.snapshot(mixed)
        check(stamps == count)
        Files.write(src,"shell".toByteArray())
        Files.write(unrelated,"updated".toByteArray())
        check(lazy.seal(mixed) == listOf("other","source"))
        check(lazy.rollback(mixed).isEmpty())
        check(lazy.read("source").text == "start" && lazy.read("other").text == "untouched")
        val warm = id()
        lazy.snapshot(warm)
        check(lazy.seal(warm).isEmpty())
        lazy.prune(setOf(mixed))
        val prior = objects().associateWith { Files.getLastModifiedTime(it) }
        val next = id()
        lazy.snapshot(next)
        check(lazy.seal(next).isEmpty())
        check(prior == objects().associateWith { Files.getLastModifiedTime(it) })
        check(prior.size == 2 && Files.size(cache) > Workspace.MAX_BYTES)
        // Restoring the mtime cannot hide a same-length content change.
        val oldTime = Files.getLastModifiedTime(src)
        Thread.sleep(10)
        Files.write(src,"other".toByteArray())
        Files.setLastModifiedTime(src,oldTime)
        val later = id()
        lazy.snapshot(later)
        Files.write(src,"again".toByteArray())
        check(lazy.seal(later) == listOf("source"))
        check(lazy.originalText(later,"source") == "other")
        check(lazy.rollback(later).isEmpty() && lazy.read("source").text == "other")
        println("Lazy ACP, mixed Shell, exclusions, reuse and same-size replacement passed")
        w.prune(emptySet())
        check(!Files.exists(w.folder(first)))
        println("Workspace, ACP version checks, recovery, conflicts, projects, and archive tests passed")
    } finally { LinuxRootfs.deleteRecursivelyNoFollow(base) }
}
