package com.mobiinfer.demo

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

private fun entry(name: String, data: ByteArray) =
    LocalModelImport.Entry(name, data.size.toLong()) { data.inputStream() }
private fun weights(arch: String) = GgufBuilder().addString("general.architecture",arch)
    .addString("general.name","Qwen Test").addUint32("$arch.context_length",8192u)
    .addString("tokenizer.chat_template","{% if enable_thinking %}").addUint32("general.file_type",15u)
private fun bundle(architecture: String, layers: Int, manifestArch: String = architecture): List<LocalModelImport.Entry> {
    val shards = (0 until layers).map { "layer_${it.toString().padStart(3,'0')}.bin" }
    val manifest = """{"model":{"arch":"$manifestArch"},"entries":[""" +
        shards.joinToString(",") { """{"tensor_family":"ffn_gate_exps","repacked_file":"$it","quant_type":"IQ4_NL"}""" } + "]}"
    return listOf(
        entry("models/model.gguf",weights(architecture).addUint32("$architecture.block_count",layers.toUInt()).build("tensor")),
        entry("experts-htp-tiled/manifest.json",manifest.toByteArray())
    ) + shards.map { entry("experts-htp-tiled/$it",byteArrayOf(42)) }
}
fun main() {
    val root = Files.createTempDirectory("import-tests").toFile()
    var checks = 0
    fun run(name: String, body: () -> Unit) { body(); checks++; println("OK $name") }
    fun install(entries: List<LocalModelImport.Entry>, cancel: () -> Unit = {}): ModelInfo {
        val plan = LocalModelImport.Plan(entries)
        val info = LocalModelImport.inspect(plan,root)
        return LocalModelImport.copy(root,plan,info,cancel,{})
    }
    fun reject(name: String, body: () -> Unit) = run(name) {
        val before = root.list()!!.toSet()
        check(runCatching(body).isFailure)
        check(root.list()!!.toSet() == before)
    }
    try {
        val base = entry("weights.gguf", weights("qwen3").build("tensor"))
        val first = install(listOf(base))
        run("dense server-first, metadata, restart") {
            check(first.expertPath == "" && first.apiName == "Qwen-Test" && first.contextLimit == 8192 &&
                first.quant == "Q4_K_M" && first.thinking && first == LocalModelImport.read(first.root))
        }
        run("standalone Qwen families and VL text model") {
            for (arch in listOf("qwen","qwen2","qwen2moe","qwen2vl","qwen3","qwen3next","qwen3vl",
                "qwen3vlmoe","qwen35","qwen35moe","qwen3moe","qwen4exp","qwen4"))
                check(install(listOf(entry("arbitrary.gguf",weights(arch).build("tensor")))).arch == arch)
        }
        for ((arch,count) in listOf("qwen4exp" to 40,"qwen35moe" to 41,"qwen3moe" to 48)) {
            run("$arch / $count") {
                val model = install(bundle(arch,count))
                check(model.layers == count && model.quant == "IQ4_NL" && File(model.expertPath).isDirectory)
            }
        }
        run("0.4.0 qwen4 directory is discovered in place") {
            val legacy = File(root,"qwen4")
            bundle("qwen4exp",40).forEach { f ->
                val out = File(legacy,f.path.replace("model.gguf","qwen4-les-hexagon.gguf"))
                checkNotNull(out.parentFile).mkdirs()
                out.writeBytes(f.open().use { it.readBytes() })
            }
            val model = LocalModelImport.read(legacy)
            check(model.id == "qwen4" && model.main.name == "qwen4-les-hexagon.gguf" && model.layers == 40)
        }
        run("companion draft and projector") {
            val model = install(bundle("qwen4exp",40) + listOf(
                entry("models/DFlashSpine.gguf",weights("dflash").build("draft")),
                entry("models/mmproj.gguf",weights("clip").build("vision"))))
            check(model.draft == "DFlashSpine.gguf")
        }
        run("Qwen3 Coder metadata") {
            val coder = GgufBuilder().addString("general.architecture","qwen3moe")
                .addString("general.name","Qwen3-Coder-30B-A3B").build("tensor")
            val info = install(listOf(entry("coder.gguf",coder)))
            check(info.apiName == "Qwen3-Coder-30B-A3B" && !info.thinking && info.effort.isEmpty())
        }
        run("template-gated thinking controls") {
            val data = GgufBuilder().addString("general.architecture","qwen4exp")
                .addString("tokenizer.chat_template","enable_thinking preserve_thinking <think></think> " +
                    "reasoning_effort in ('low', 'high', 'xhigh', 'off')").build("tensor")
            val info = install(listOf(entry("qwen4.gguf",data)))
            check(info.budgetTags && info.preserve && info.effort == listOf("low","high","xhigh"))
            check(!first.budgetTags && !first.preserve && first.effort.isEmpty())
        }
        run("named tool-use template takes priority") {
            val data = GgufBuilder().addString("general.architecture","qwen3moe")
                .addString("tokenizer.chat_template.tool_use","tools only")
                .addString("tokenizer.chat_template","enable_thinking").build("tensor")
            check(!install(listOf(entry("coder.gguf",data))).thinking)
        }
        reject("wrong draft family") {
            install(bundle("qwen4exp",40) + entry("models/dspark-Qwen3.5-35B-A3B.gguf",
                weights("dspark").build("draft")))
        }
        run("DSpine for Qwen4") {
            val model = install(bundle("qwen4exp",40) + entry("models/Qwen4-35B-A3B-DSpine.gguf",
                weights("dspine").build("draft")))
            check(model.draft == "Qwen4-35B-A3B-DSpine.gguf")
        }
        run("DSpark for Qwen3.5") {
            check(install(bundle("qwen35moe",41) + entry("models/dspark-Qwen3.5-35B-A3B.gguf",
                weights("dspark").build("draft"))).draft != null)
        }
        val split = (1..2).map { entry("part-0000$it-of-00002.gguf",
            weights("qwen3").addSplit(it-1,2).build("tensor$it")) }
        run("complete split GGUF") { check(install(split).path == split.first().path) }
        reject("missing split") { install(split.take(1)) }
        reject("missing expert") { install(bundle("qwen35moe",41).dropLast(1)) }
        reject("wrong architecture in manifest") { install(bundle("qwen35moe",41,"qwen4exp")) }
        reject("ambiguous primary model") { install(listOf(base,base.copy(path="second.gguf"))) }
        reject("unsafe path") { install(listOf(base.copy(path="../test.gguf"))) }
        reject("GGUF signature alone") { install(listOf(entry("f.gguf","GGUF".toByteArray()))) }
        reject("invalid tensor size") { install(listOf(entry("short.gguf",weights("qwen3").build("x",bytes=1)))) }
        reject("incomplete LES") { install(listOf(base.copy(path="qwen4-les-hexagon.gguf"))) }
        reject("draft alone") { install(listOf(entry("draft.gguf",weights("dflash").build("x")))) }
        reject("unsupported architecture") { install(listOf(entry("wrong.gguf",weights("llama").build("x")))) }
        reject("space preflight") { LocalModelImport.Plan(listOf(base)).checkSpace(128L shl 20) }
        reject("cancel removes staging") { install(listOf(base)) { throw CancellationException() } }
        run("other installations preserved") { check(first.main.exists() && first == LocalModelImport.read(first.root)) }
        println("$checks import checks passed")
    } finally { LocalModelImport.remove(root) }
}
