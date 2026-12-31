package com.mobiinfer.demo

import org.json.JSONObject
import kotlin.math.roundToInt

internal val ModelInfo.contextCap: Int
    get() = minOf(contextLimit, when {
        arch.startsWith("qwen4") && experts != null -> 1048576
        experts == null -> 32768
        else -> 131072
    })

// MobiInfer RamTier.longContextCapForMb uses decimal device RAM thresholds.
internal fun ModelInfo.deviceContextCap(ramBytes: Long) = minOf(contextCap, when {
    ramBytes >= 14_000_000_000L -> 1048576
    ramBytes >= 11_000_000_000L -> 262144
    ramBytes >= 9_000_000_000L -> 65536
    else -> 32768
})

// Same temperature grid and labels as MobiInfer SamplingTemperature.kt.
internal fun temperatureTier(temp: Float) = when ((temp * 10).roundToInt()) {
    0 -> "Greedy"
    in 1..5 -> "Focused"
    6 -> "Balanced"
    else -> "Creative"
}

internal data class Tuning(
    val context: Int = 4096, val budget: Int = 0, val kv: String = "auto",
    val elastic: Boolean = false, val dma: Boolean = false, val snapshots: Boolean = false,
    val thinking: Boolean = false, val temperature: Float = .6f,
    val compact: Int = 0, val limit: Int = 0, val topK: Int = 0,
    val topP: Float = 0f, val minP: Float = 0f, val penalty: Float = 0f,
    val seed: Long = -1, val thinkingBudget: Int = 0, val effort: String = "",
    val preserve: Boolean = true, val speculative: Boolean = true,
    val uncensored: Boolean = false
) {
    fun problem(cap: Int): String? = when {
        context !in minOf(1024,cap)..cap || (context % 1024 != 0 && context != cap) ->
            "Контекст до $cap с шагом 1024"
        limit !in 0 until context -> "Лимит ответа должен быть меньше контекста"
        thinking && thinkingBudget !in 0 until (if (limit > 0) limit else context) ->
            "Оставьте часть лимита ответа для итогового текста"
        seed !in -1L..4294967294L -> "Seed от 0 до 4294967294"
        temperature !in 0f..1.5f -> "Температура от 0 до 1,5"
        topK !in 0..1000000 -> "Top K от 1 до 1000000"
        topP !in 0f..1f || minP !in 0f..1f -> "Top P и Min P от 0 до 1"
        penalty !in 0f..2f -> "Штраф повторов до 2"
        compact != 0 && compact !in 1..99 -> "Порог сжатия от 1 до 99%"
        kv !in listOf("auto","f16","q8_0","tq4_0") -> "Неизвестный формат KV"
        else -> null
    }

    fun forModel(model: ModelInfo) = copy(
        thinking = thinking && model.thinking,
        effort = effort.takeIf { it in model.effort }.orEmpty(),
        thinkingBudget = if (model.budgetTags) thinkingBudget else 0
    )

    fun sampling(model: ModelInfo): String = JSONObject().apply {
        if (limit > 0) put("max_tokens",limit)
        if (topK > 0) put("top_k",topK)
        if (topP > 0) put("top_p",topP.toDouble())
        if (minP > 0) put("min_p",minP.toDouble())
        if (penalty > 0) put("repeat_penalty",penalty.toDouble())
        if (seed >= 0) put("seed",seed)
        if (model.thinking) {
            put("enable_thinking",thinking)
            if (thinking && effort in model.effort) put("reasoning_effort",effort)
            if (thinking && model.preserve) put("preserve_thinking",preserve)
            if (thinking && model.budgetTags && thinkingBudget > 0) put("thinking_budget_tokens",thinkingBudget)
        }
    }.toString()

    fun needsReload(other: Tuning) = context != other.context || budget != other.budget ||
        kv != other.kv || elastic != other.elastic || dma != other.dma ||
        snapshots != other.snapshots || speculative != other.speculative
}

// Keep partial edits separate. A malformed number must never silently become Auto.
internal data class GenerationFields(
    val context: String, val limit: String, val compact: String, val seed: String,
    val topK: String, val topP: String, val minP: String, val penalty: String, val budget: String
) {
    constructor(t: Tuning) : this(t.context.toString(),display(t.limit),display(t.compact),
        if (t.seed < 0) "" else t.seed.toString(),display(t.topK),display(t.topP),
        display(t.minP),display(t.penalty),display(t.thinkingBudget))

    fun parse(t: Tuning): Tuning? {
        fun int(s: String) = if (s.isBlank()) 0 else s.toIntOrNull()?.takeIf { it > 0 }
        fun decimal(s: String) = if (s.isBlank()) 0f else s.replace(',','.').toFloatOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
        return t.copy(context=context.toIntOrNull() ?: return null,limit=int(limit) ?: return null,
            compact=int(compact) ?: return null,
            seed=if (seed.isBlank()) -1L else seed.toLongOrNull()?.takeIf { it >= 0L } ?: return null,
            topK=int(topK) ?: return null,topP=decimal(topP) ?: return null,
            minP=decimal(minP) ?: return null,penalty=decimal(penalty) ?: return null,
            thinkingBudget=if (t.thinking) int(budget) ?: return null else t.thinkingBudget)
    }

    companion object {
        private fun display(n: Number) = if (n.toFloat() == 0f) "" else n.toString()
    }
}
