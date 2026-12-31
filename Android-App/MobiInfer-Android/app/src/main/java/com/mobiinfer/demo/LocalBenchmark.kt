package com.mobiinfer.demo

import android.os.CancellationSignal
import org.json.JSONObject

// Adapted from MobiInfer BenchmarkRunner. All calls except cancellation are
// serialized with model transitions. The test never opens an ACP session.
internal enum class BenchMode(val label: String) {
    CURRENT("Текущая конфигурация"),
    BASELINE("Без Draft"),
    DMA("DMA pacing · Off и Hybrid")
}

internal object LocalBenchmark {
    const val TARGET_DECODE_TOKENS = 64

    // Fixed ~220-token deterministic prompt asking for concise numbered technical
    // points so models consistently decode through TARGET_DECODE_TOKENS without
    // early EOS, exercising both cold prefill and steady-state decode.
    val BENCHMARK_PROMPT: String = """
        You are running an on-device mobile inference benchmark. Read the following technical overview and then follow the output instruction exactly.

        Modern mobile neural processors (NPUs) accelerate large language model inference by offloading matrix multiplications, quantized linear projections, attention kernels, and mixture-of-experts routing from general-purpose CPU cores to dedicated vector and tensor execution units. During the prefill stage, the runtime processes all input prompt tokens in parallel batches to populate the key-value cache across transformer layers. Throughput during prefill is primarily compute-bound and benefits from high vector utilization, fast on-chip scratchpad memory, and fused dequantization kernels. During the autoregressive decode stage, the model generates one token at a time while reading active weights and key-value cache entries from unified LPDDR memory. Decode latency is primarily memory-bandwidth-bound, making low-bit weight quantization, sparse expert activation, paged KV memory management, and asynchronous DMA prefetching essential for sustaining smooth interactive speeds on smartphones.

        Output instruction: Write a numbered list from 1 to 12 summarizing key factors that improve on-device LLM prefill and decode speed, keeping each item to one concise sentence.
    """.trimIndent()


    private val labels = BenchmarkReport.DisplayLabels("Модель","Движок","Устройство",
        "Параметры","Ввод","Первый токен","Генерация","Токены","Время",NA,
        "Пик RSS процесса","Нагрев","Бюджет памяти","Бюджет при старте")

    fun run(engine: LlamaEngine, active: LlamaEngine.Session, model: ModelInfo, device: String,
            budget: Int?, settings: Tuning, mode: BenchMode, token: CancellationSignal,
            thermal: () -> Int, progress: (String) -> Unit): String {
        val originalDma = engine.getDmaPaceModeNative()
        val modes = if (mode == BenchMode.DMA) listOf(0,3) else listOf(originalDma)
        val results = mutableListOf<String>()
        try {
            for ((index,dma) in modes.withIndex()) {
                token.throwIfCanceled()
                val before = thermal()
                check(before < 3) { "Дайте устройству остыть перед тестом" }
                val pass = "Benchmark ${index+1}/${modes.size} · DMA ${dmaLabel(dma)}"
                progress("$pass · подготовка")
                engine.fullReset()
                engine.setDmaPaceModeNative(dma)
                check(engine.getDmaPaceModeNative() == dma) { "DMA закреплён системной настройкой" }
                engine.setEnableThinkingNative(false)
                engine.setSamplingTemperatureNative(0f)
                engine.resetPerformanceStatsNative()
                val startup = JSONObject(engine.nativeMoeStats()).optInt("startup_budget_mb")
                var chunks = 0
                var first = 0L
                progress("$pass · обработка запроса")
                val start = System.nanoTime()
                fun elapsed() = ((System.nanoTime()-start)/1_000_000L).coerceAtLeast(1L)
                token.setOnCancelListener { engine.nativeCancelGeneration() }
                try {
                    token.throwIfCanceled()
                    val code = engine.processUserPrompt(BENCHMARK_PROMPT,TARGET_DECODE_TOKENS)
                    token.throwIfCanceled()
                    check(code == 0) { "Ошибка запуска теста" }
                    while (true) {
                        token.throwIfCanceled()
                        val part = engine.generateNextToken() ?: break
                        if (part.isEmpty()) continue
                        if (chunks++ == 0) first = elapsed()
                        progress("$pass · первый токен $first мс · фрагменты $chunks")
                    }
                } finally {
                    token.setOnCancelListener(null)
                }
                token.throwIfCanceled()
                val total = elapsed()
                val stats = engine.readPerformanceStatsNative()
                check(stats.size >= 4 && first > 0 && stats[3] > 0) { "Нет подтверждённых данных генерации" }
                val report = BenchmarkReport.fromStats(
                    model.id.take(8)+" · "+model.arch+" · "+model.quant,model.id.take(8),active.backend,device,active.context,budget,
                    stats[0],stats[1].toInt(),stats[2],stats[3].toInt(),chunks,first,total,
                    BenchmarkReport.readPeakRamMb(),thermalLabel(before),thermalLabel(thermal()),
                    active.draftFamily.ifBlank { "Off" },startup)
                check(engine.getDmaPaceModeNative() == dma) { "Режим DMA изменился во время замера" }
                results += pass+"\n"+report.toDisplayText(labels)
                RuntimeLogBuffer.log("benchmark",report.toLogLine())
            }
            return results.joinToString("\n\n")
        } finally {
            engine.setDmaPaceModeNative(originalDma)
            engine.setEnableThinkingNative(settings.thinking)
            engine.setSamplingTemperatureNative(settings.temperature)
            engine.fullReset()
        }
    }
}
