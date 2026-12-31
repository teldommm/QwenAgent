package com.mobiinfer.demo

import org.json.JSONObject
import java.io.File
import java.nio.file.Files

fun main(args: Array<String>) {
    val root = Files.createTempDirectory("generation-test").toFile()
    try {
        val qwen = ModelInfo(root,"models/qwen4-les-hexagon.gguf","experts","Qwen4-35B-A3B",
            "qwen4exp","IQ2",1,1048576,true,"DFlashSpine.gguf",40,true,
            listOf("low","high","xhigh"),true)
        val coder = qwen.copy(arch="qwen3moe",experts=null,name="Qwen3-Coder",thinking=false,
            effort=emptyList(),preserve=false,budgetTags=false,draft=null)
        val tiers = (0..15).map { temperatureTier(it/10f) }
        check(tiers == listOf("Greedy")+List(5) { "Focused" }+"Balanced"+List(9) { "Creative" })
        check(qwen.contextCap == 1048576 && coder.contextCap == 32768)
        check(qwen.copy(contextLimit=8192).contextCap == 8192)
        check(qwen.deviceContextCap(8_000_000_000L) == 32768)
        check(qwen.deviceContextCap(9_000_000_000L) == 65536)
        check(qwen.deviceContextCap(11_000_000_000L) == 262144)
        check(qwen.deviceContextCap(14_000_000_000L) == 1048576)
        check(coder.deviceContextCap(16_000_000_000L) == 32768)
        val t = Tuning(context=9216,limit=4123,topP=.95f,minP=.05f,topK=123,penalty=1.1f,
            seed=0,thinking=true,thinkingBudget=1987,effort="xhigh",preserve=false,compact=72)
        val raw = GenerationFields(t)
        check(raw.copy(topP="0,95").parse(t) == t && t.problem(qwen.contextCap) == null)
        check(raw.copy(seed="").parse(t)?.seed == -1L)
        check(raw.copy(seed="4294967294").parse(t)?.problem(qwen.contextCap) == null)
        check(raw.copy(seed="4294967295").parse(t)!!.problem(qwen.contextCap) != null)
        check(raw.copy(limit="-5").parse(t) == null && raw.copy(topP="NaN").parse(t) == null)
        check(raw.copy(topK="1.5").parse(t) == null && raw.copy(minP="0,").parse(t) == null)
        for (invalid in listOf(t.copy(context=4097),t.copy(limit=t.context),t.copy(compact=100),
            t.copy(penalty=2.1f),t.copy(topP=1.2f),t.copy(thinkingBudget=t.limit))) {
            check(invalid.problem(qwen.contextCap) != null)
        }
        check(!t.needsReload(t.copy(thinking=false,uncensored=true,limit=3123)))
        check(t.needsReload(t.copy(speculative=false)))
        val sampled = JSONObject(t.sampling(qwen))
        check(sampled.getBoolean("enable_thinking") && !sampled.getBoolean("preserve_thinking"))
        check(sampled.getString("reasoning_effort") == "xhigh" && sampled.getInt("thinking_budget_tokens") == 1987)
        check(sampled.getLong("seed") == 0L && sampled.getInt("max_tokens") == 4123)
        check(!JSONObject(t.copy(effort="medium").sampling(qwen)).has("reasoning_effort"))
        check(!JSONObject(t.copy(thinking=false).sampling(qwen)).has("thinking_budget_tokens"))
        check(!t.forModel(coder).thinking && JSONObject(Tuning().sampling(coder)).length() == 0)
        check(!JSONObject(t.sampling(coder)).has("enable_thinking"))
        check(coder.adapter == null && qwen.adapter == ResidualAdapter.QWEN4)
        check(qwen.copy(layers=41).adapter == null && qwen.copy(experts=null).adapter == null)
        val older = qwen.copy(arch="qwen35moe",layers=41,path="models/qwen35-les-hexagon.gguf")
        check(older.adapter == ResidualAdapter.QWEN35 && older.copy(layers=40).adapter?.scale == 1.5f)
        for (adapter in ResidualAdapter.entries) {
            val file = File(root,"test")
            file.writeText("previous")
            for (bytes in listOf(1,adapter.size,adapter.size+1)) {
                check(runCatching { adapter.install(file,ByteArray(bytes).inputStream()) }.isFailure)
                check(file.readText() == "previous" && root.list()!!.size == 1)
            }
            check(runCatching { adapter.resolve(root,false) }.isFailure)
        }
        // Optional reference fixtures, supplied locally. Never contact a mirror in tests.
        if (args.isNotEmpty()) {
            require(args.size == 3)
            val template = File(args[0]).readText()
            val gguf = GgufBuilder().addString("general.architecture","qwen4exp")
                .addString("tokenizer.chat_template",template).build("tensor")
            val meta = checkNotNull(GgufMetadataReader.read(gguf.inputStream()))
            check(meta.supportsThinking && meta.budgetTags && meta.preserveThinking)
            check(meta.effort == listOf("low","high","xhigh"))
            for ((adapter,source) in listOf(ResidualAdapter.QWEN4 to args[1],ResidualAdapter.QWEN35 to args[2])) {
                val dest = File(root,"${adapter.family}-${adapter.sha}.safetensors")
                File(source).inputStream().use { adapter.install(dest,it) }
                check(adapter.resolve(root,false) == dest.path)
            }
            println("OK Qwen4 Jinja and both MobiInfer residual adapters")
        }
        println("OK generation, context, template capabilities and adapter validation")
    } finally { root.deleteRecursively() }
}
