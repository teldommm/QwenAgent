package com.mobiinfer.demo

import android.os.CancellationSignal
import java.io.File
import java.util.concurrent.CancellationException

// Compile only with the host checks, in place of the JNI class.
internal class LlamaEngine {
    class Session(val backend: String, val context: Int, val draftFamily: String)
    var dma = 3
    var pinned = false
    var resets = 0
    var thinking = true
    var temperature = .8f
    var cancelled = false
    var fail = false
    private var chunk = 0
    val runs = mutableListOf<Int>()

    fun fullReset() { resets++ }
    fun setDmaPaceModeNative(mode: Int) { if (!pinned) dma = mode }
    fun getDmaPaceModeNative() = dma
    fun setEnableThinkingNative(enable: Boolean) { thinking = enable }
    fun setSamplingTemperatureNative(value: Float) { temperature = value }
    fun resetPerformanceStatsNative() { chunk = 0 }
    fun nativeMoeStats() = """{"startup_budget_mb":6000}"""
    fun nativeCancelGeneration() { cancelled = true }
    fun processUserPrompt(prompt: String, limit: Int): Int {
        check(!thinking && temperature == 0f && prompt.isNotEmpty() && limit == 64)
        runs += dma
        return if (fail) 1 else 0
    }
    fun generateNextToken(): String? = if (chunk++ < 2) "private-output" else null
    fun readPerformanceStatsNative() = doubleArrayOf(125.0,100.0,1000.0,64.0)
}

fun main() {
    val model = ModelInfo(File("abcdefgh-ij"),"main",null,"model","qwen4","Q4",1L,4096,
        true,null,40,false,emptyList(),false)
    val session = LlamaEngine.Session("NPU_HEXAGON",4096,"DSpine")
    fun run(engine: LlamaEngine, cancel: Boolean = false, thermal: Int = 0): Result<String> {
        val token = CancellationSignal()
        val result = runCatching {
            LocalBenchmark.run(engine,session,model,"phone",7200,Tuning(thinking=true,temperature=.8f),
                BenchMode.DMA,token,{ thermal }) {
                if (cancel && "фрагменты" in it) token.cancel()
            }
        }
        token.cancel() // No lingering listener may cancel a future chat.
        check(engine.cancelled == cancel)
        check(engine.thinking && engine.temperature == .8f && engine.dma == 3 && engine.resets > 0)
        return result
    }
    val normal = LlamaEngine()
    val text = run(normal).getOrThrow()
    check(normal.runs == listOf(0,3) && normal.resets == 3)
    check("Off" in text && "Hybrid" in text && "DSpine" in text && "6000" in text)
    check("private-output" !in text && "abcdefgh" in text)
    val interrupted = LlamaEngine()
    check(run(interrupted,cancel=true).exceptionOrNull() is CancellationException)
    check(interrupted.runs == listOf(0))
    val locked = LlamaEngine().apply { pinned = true }
    check(run(locked).isFailure && locked.runs.isEmpty())
    check(run(LlamaEngine().apply { fail = true }).isFailure)
    val hot = LlamaEngine()
    check(run(hot,thermal=3).isFailure && hot.runs.isEmpty())
    println("Benchmark comparison, cancellation, pinned DMA, failure and thermal checks passed")
}
