package com.mobiinfer.demo

import org.json.JSONObject

fun main() {
    check(compareLines("same","same").isEmpty())
    check(compareLines("A\nB\nC","A\nD\nC").map { it.prefix } == listOf(' ','-','+',' '))
    check(compareLines("","x") == listOf(DiffLine('+',"x")))
    check(compareLines("x\n","x").last() == DiffLine('-',""))
    val large = compareLines("old\n".repeat(1500),"new\n".repeat(1500))
    check(large.count { it.prefix == '-' } == 1500 && large.count { it.prefix == '+' } == 1500)
    check(readTextFile("текст".byteInputStream()) == "текст")
    check(readTextFile(ByteArray(262144).inputStream()).length == 262144)
    check(runCatching { readTextFile(ByteArray(262145).inputStream()) }.isFailure)
    check(runCatching { readTextFile(byteArrayOf(-1).inputStream()) }.isFailure)
    check(relativeName("","src")=="src" && relativeName("src","a.kt")=="src/a.kt")
    val started = JSONObject().put("toolCallId","1").put("title","Run tests")
    val done = JSONObject().put("toolCallId","1").put("status","completed")
    val events = emptyList<ToolEvent>().mergeTool(started).mergeTool(done)
    check(events.single() == ToolEvent("1","Run tests","completed"))
    val log = (0..100).fold(events) { prior, i ->
        prior.mergeTool(JSONObject().put("toolCallId",i.toString()))
    }
    check(log.size==80 && log.last().id=="100")
    println("Interface checks passed")
}
