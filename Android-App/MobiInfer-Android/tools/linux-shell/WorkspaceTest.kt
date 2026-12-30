package com.mobiinfer.demo

import java.nio.file.Files
import org.json.JSONObject
import java.util.UUID

fun main() {
    val base = Files.createTempDirectory("workspace-test")
    try {
        val w = Workspace(base)
        w.initialize()
        w.release()
        w.save("projects/file",null,"uncommitted")
        val version = w.read("projects/file").version
        check(runCatching { w.save("projects/file",null,"wrong") }.isFailure)
        check(runCatching { w.read("../outside") }.isFailure)
        val link = Files.createSymbolicLink(w.root.resolve("alias"),base)
        check(runCatching { w.save("alias/test",null,"escape") }.isFailure)
        Files.delete(link)
        w.draft("x",true)
        check(runCatching { w.acquire() }.isFailure)
        w.draft("x",false)
        w.acquire()
        check(runCatching { w.acquire() }.isFailure)
        check(runCatching { w.save("projects/file",version,"blocked") }.isFailure)
        val id = UUID.randomUUID().toString()
        val empty = UUID.randomUUID().toString()
        val outside = Files.createSymbolicLink(w.root.resolve("alias"),base)
        val large = w.root.resolve("large.bin")
        java.io.RandomAccessFile(large.toFile(),"rw").use { it.setLength(80L shl 20) }
        fun write(path: String, text: String) = w.writeAcp(id,JSONObject()
            .put("path",path).put("content",text))
        check(w.paths(empty).isEmpty())
        check(runCatching { write("/workspace/alias/escape","x") }.isFailure)
        check(runCatching { write("/workspace/../escape","x") }.isFailure)
        check(runCatching { write("/workspace/.git/config","x") }.isFailure)
        check(runCatching { write("/tmp/out","x") }.isFailure)
        write("/workspace/projects/file","uncommitted")
        check(!Files.exists(base.resolve("checkpoints").resolve(id)))
        write("/workspace/projects/file","first")
        write("/workspace/projects/file","second")
        write("/workspace/new","content")
        write("/workspace/conflict","original")
        check(w.paths(id)==listOf("conflict","new","projects/file"))
        val dir = base.resolve("checkpoints").resolve(id)
        check(dir.toFile().listFiles()!!.count { !it.name.endsWith(".json") } == 1)
        w.prune(id)
        check(w.paths(empty).isEmpty())
        val changed = w.root.resolve("conflict")
        Files.write(changed,"manual".toByteArray())
        check(runCatching { write("/workspace/conflict","replacement") }.isFailure)
        val reopened = Workspace(base)
        reopened.initialize()
        check(reopened.rollback(id)==listOf("conflict"))
        check(w.read("projects/file").text=="uncommitted")
        check(!Files.exists(w.root.resolve("new")))
        check(w.read("conflict").text=="manual")
        check(Files.size(large)==80L shl 20 && Files.isSymbolicLink(outside))
        w.prune(null)
        check(!Files.exists(dir))
        println("Workspace checks passed")
    } finally { base.toFile().deleteRecursively() }
}
