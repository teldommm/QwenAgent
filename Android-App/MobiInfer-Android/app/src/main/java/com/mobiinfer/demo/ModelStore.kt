package com.mobiinfer.demo

import android.app.ActivityManager
import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

internal enum class Phase { EMPTY, BUSY, READY, ACTIVE }
internal data class ModelState(
    val phase: Phase = Phase.BUSY, val message: String = "",
    val models: List<ModelInfo> = emptyList(), val active: ModelInfo? = null,
    val preview: ModelInfo? = null, val free: Long = 0, val progress: Int? = null,
    val cancellable: Boolean = false, val actualContext: Int = 0, val backend: String = "",
    val draftFamily: String = "", val activeTuning: Tuning? = null
)
internal class LocalAgent : Application() {
    val models by lazy { ModelStore(this) }
    val agent by lazy { AgentSupervisor(AgentRuntime(this), models) }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        models.trim(level)
    }
    override fun onLowMemory() {
        super.onLowMemory()
        models.trim(80)
    }
}

/** All filesystem and native work uses the same serial executor. Only a task can hold a lease. */
internal class ModelStore(private val app: Application) {
    private val worker = Executors.newSingleThreadExecutor()
    private val dispatcher = worker.asCoroutineDispatcher()
    private var lastChat: String? = null
    private val engine = LlamaEngine()
    private val directory = File(app.filesDir, "local-models")
    private val state = MutableStateFlow(ModelState())
    val updates = state.asStateFlow()
    private var installed = listOf<ModelInfo>()
    val resources = ResourceMonitor(app)
    @Volatile private var leased = true // Linux install and pending journal recovery
    @Volatile private var coResident = false
    @Volatile private var releasePending = false
    private var pressureAt = 0L
    private var previousTier = -1
    @Volatile private var session: LlamaEngine.Session? = null
    @Volatile private var signal: CancellationSignal? = null
    private var pending: Pair<LocalModelImport.Plan, ModelInfo>? = null
    private val ramBytes = ActivityManager.MemoryInfo().also {
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    }.totalMem
    private val ram = ramBytes / 1048576
    fun maxContext(model: ModelInfo) = model.deviceContextCap(ramBytes)
    val maxBudget = (((ram - 3072) / 100) * 100).toInt().coerceAtLeast(3800)
    val autoBudget = minOf(10200, maxBudget)
    val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · $ram МиБ RAM"

    private fun prefs(id: String) = app.getSharedPreferences("model-$id", 0)
    fun tuning(id: String): Tuning = with(prefs(id)) {
        val old = if (id == "qwen4") app.getSharedPreferences("generation",0).getFloat("temperature",.6f) else .6f
        Tuning(getInt("context",4096), getInt("budget",0), getString("kv","auto") ?: "auto",
            getBoolean("elastic",false), getBoolean("dma",false), getBoolean("snapshots",false),
            getBoolean("thinking",false), getFloat("temperature",old),
            getInt("compact",0),getInt("limit",0),getInt("topK",0),
            getFloat("topP",0f),getFloat("minP",0f),getFloat("penalty",0f),
            getLong("seed",-1L), getInt("thinkingBudget",0), getString("effort","").orEmpty(),
            getBoolean("preserve",true), getBoolean("speculative",true), getBoolean("uncensored",false))
    }
    private fun effectiveTuning(model: ModelInfo): Tuning {
        val settings = tuning(model.id).forModel(model)
        return settings.copy(context=settings.context.coerceIn(1,maxContext(model)))
    }
    private fun save(id: String, t: Tuning) {
        prefs(id).edit().putInt("context",t.context).putInt("budget",t.budget)
            .putString("kv",t.kv).putBoolean("elastic",t.elastic).putBoolean("dma",t.dma)
            .putBoolean("snapshots",t.snapshots).putBoolean("thinking",t.thinking)
            .putFloat("temperature",t.temperature).putInt("compact",t.compact)
            .putInt("limit",t.limit).putInt("topK",t.topK).putFloat("topP",t.topP)
            .putFloat("minP",t.minP).putFloat("penalty",t.penalty)
            .putLong("seed",t.seed).putInt("thinkingBudget",t.thinkingBudget).putString("effort",t.effort)
            .putBoolean("preserve",t.preserve).putBoolean("speculative",t.speculative)
            .putBoolean("uncensored",t.uncensored).apply()
    }

    private fun publish(message: String = "") {
        val loaded = session
        val active = installed.find { it.id == loaded?.modelId }
        val phase = when {
            loaded != null -> Phase.ACTIVE
            installed.isEmpty() -> Phase.EMPTY
            else -> Phase.READY
        }
        state.value = ModelState(phase, message, installed, active, pending?.second,
            directory.usableSpace, actualContext = loaded?.context ?: 0, backend = loaded?.backend.orEmpty(),
            draftFamily = loaded?.draftFamily.orEmpty(), activeTuning = active?.let { effectiveTuning(it) })
    }

    init {
        resources.start { sample ->
            if (sample.thermal != previousTier) {
                previousTier = sample.thermal
                RuntimeLogBuffer.log("thermal",thermalLabel(previousTier))
            }
            val urgent = sample.low || sample.critical
            if (urgent) requestRelease()
            if (resources.benchmarking && (sample.thermal >= 3 || sample.low)) cancel()
            if (session != null) worker.execute { pressure(urgent) }
        }
        worker.execute {
            resources.save("startup",device+"\n"+resources.header)

            val errors = mutableListOf<String>()
            runCatching {
                check(directory.mkdirs() || directory.isDirectory)
                val old = File(app.filesDir,"qwen4")
                val roots = mutableListOf<File>()
                if (old.isDirectory) roots += old
                directory.listFiles().orEmpty().sortedBy { it.name }.forEach { dir ->
                    if (dir.name.startsWith(".incoming-") || dir.name.startsWith(".trash-"))
                        LocalModelImport.remove(dir)
                    else if (runCatching { UUID.fromString(dir.name).toString() == dir.name }.getOrDefault(false))
                        roots += dir
                }
                installed = roots.mapNotNull { root ->
                    runCatching { LocalModelImport.read(root) }.onFailure {
                        errors += "Не удалось прочитать ${root.name}: ${it.message}"
                    }.getOrNull()
                }
            }.onFailure { errors += it.message ?: "Ошибка хранилища" }
            publish(errors.joinToString("\n"))
        }
    }

    fun visibility(resumed: Boolean, shared: Boolean) {
        resources.visible = resumed
        coResident = !resumed || shared
        if (coResident && resources.benchmarking) cancel()
        worker.execute {
            val active = session ?: return@execute
            applyMode(tuning(active.modelId))
            if (!resumed && !leased) pressure(false,offload=true)
        }
    }

    private fun applyMode(t: Tuning) {
        engine.nativeSetElasticCoResident(coResident)
        engine.setDmaPaceModeNative(dmaMode(t.dma,coResident))
        RuntimeLogBuffer.log("DMA",dmaLabel(engine.getDmaPaceModeNative())+" · shared=$coResident")
    }

    @Synchronized private fun requestRelease() {
        if (session != null) releasePending = true
    }

    fun trim(level: Int) {
        if (session == null) return
        RuntimeLogBuffer.log("memory","Android trim=$level")
        // UI_HIDDEN (20) alone is a lifecycle event, not critical pressure.
        if (level in 15..19 || level >= 80) {
            requestRelease()
            if (resources.benchmarking) cancel()
        }
        worker.execute { pressure(level != 20,offload=level == 20 && coResident) }
    }

    private fun pressure(urgent: Boolean, offload: Boolean = false) {
        if (session == null || state.value.phase != Phase.ACTIVE) return
        val now = System.nanoTime()/1_000_000L
        if (releasePending && !leased && state.value.preview == null) {
            releaseForPressure()
            return
        }
        if (!urgent && !offload && now-pressureAt < 5000) return
        pressureAt = now
        if (leased) {
            if (urgent) engine.nativePressureNotify(now)
            return
        }
        val step = if (offload) engine.nativePressureStep(-1,-1,0,0,now)
            else engine.nativePressureStep(if (coResident) 750 else 1000,
                if (coResident) 1350 else 2200,400,500,now)
        if (step != null && step.size >= 10 && (step[2] != 0L || step[7] != 0L || step[8] != 0L))
            RuntimeLogBuffer.log("memory","delta=${step[2]} KV trim=${step[7]} offload=${step[8]}")
    }

    @Synchronized private fun releaseForPressure() {
        if (!releasePending || leased || session == null) return
        launch("Освобождение памяти…") {
            unload()
            "Модель выгружена из-за дефицита памяти или перегрева. Загрузите её для продолжения чата."
        }
    }

    @Synchronized fun reserve(): Boolean {
        if (leased || state.value.phase == Phase.BUSY || state.value.preview != null ||
            resources.updates.value?.critical == true || releasePending) return false
        leased = true
        return true
    }

    @Synchronized fun acquire(): LlamaEngine.Session? {
        if (state.value.phase != Phase.ACTIVE || session == null || !reserve()) return null
        return session
    }
    @Synchronized fun relinquish() {
        leased = false
        if (releasePending) releaseForPressure()
        else if (coResident) worker.execute { pressure(false,offload=true) }
    }

    @Synchronized private fun launch(title: String, importing: Boolean = false,
                                     confirming: Boolean = false, testing: Boolean = false, action: () -> String) {
        val old = state.value
        if (leased || old.phase == Phase.BUSY || (old.preview != null) != confirming) return
        signal = if (importing || testing) CancellationSignal() else null
        val cancelled = if (testing) "Тест остановлен" else "Импорт отменён"
        RuntimeLogBuffer.log("operation",title)
        state.value = old.copy(phase=Phase.BUSY, message=title, preview=null, cancellable=importing || testing)
        worker.execute {
            val result = try { action() }
            catch (_: OperationCanceledException) { cancelled }
            catch (e: Exception) {
                RuntimeLogBuffer.log("error",e.javaClass.simpleName)
                if (importing && signal?.isCanceled == true) cancelled else e.message ?: "Ошибка операции"
            }
            catch (_: LinkageError) { "Не удалось загрузить библиотеку MobiInfer" }
            signal = null
            RuntimeLogBuffer.log("operation","Завершено · $title")
            publish(result)
            if (releasePending) releaseForPressure()
        }
    }

    fun inspect(uri: Uri, folder: Boolean) = launch("Проверка модели…", importing=true) {
        val token = checkNotNull(signal)
        val plan = ModelImportDocuments(app.contentResolver,token).inspect(uri,folder)
        val preview = LocalModelImport.inspect(plan,directory,token::throwIfCanceled)
        plan.checkSpace(directory.usableSpace)
        token.throwIfCanceled()
        pending = plan to preview
        ""
    }
    fun cancel() { signal?.cancel() }
    fun confirm(accept: Boolean) = launch("Импорт…", importing=accept, confirming=true) {
        val (plan, preview) = checkNotNull(pending)
        pending = null
        if (accept) {
            val token = checkNotNull(signal)
            val freeBefore = directory.usableSpace
            resources.save("import","До импорта · "+mibOrUnknown(freeBefore)+" · файлы · "+mibOrUnknown(plan.bytes))
            val added = LocalModelImport.copy(directory,plan,preview,token::throwIfCanceled) { bytes ->
                val percent = (bytes.toDouble() * 100 / plan.bytes).toInt()
                if (percent != state.value.progress) state.value = state.value.copy(progress=percent,
                    message=if (percent == 100) "Проверка тензоров…" else "Копирование · $percent%")
            }
            installed = installed + added
            resources.save("import","Импорт · "+added.arch+" · до "+mibOrUnknown(freeBefore)+
                " · после "+mibOrUnknown(directory.usableSpace))
            "Добавлено · ${added.name}"
        } else ""
    }

    suspend fun prepareChat(id: String) = withContext(dispatcher) {
        check(session != null)
        if (lastChat != null && (id.isEmpty() || lastChat != id)) {
            engine.fullReset()
            RuntimeLogBuffer.log("KV","Контекст предыдущей сессии сброшен")
        }
        lastChat = id.takeIf { it.isNotBlank() }
    }

    private fun unload() {
        lastChat = null
        if (session != null) {
            engine.stop()
            RuntimeLogBuffer.log("model","Выгружена")
            synchronized(this) {
                session = null
                releasePending = false
            }
        }
    }
    private fun load(model: ModelInfo, tuning: Tuning) {
        check(model in installed)
        check(resources.thermal() < 4) { "Устройство перегрето. Дайте ему остыть." }
        require(LocalModelImport.read(model.root) == model) { "Файлы модели изменились" }
        val t = tuning.forModel(model)
        val adapter = if (t.uncensored) requireNotNull(model.adapter) else null
        val projection = adapter?.resolve(app.filesDir,false)
        require(t.kv in listOf("auto","f16","q8_0","tq4_0"))
        val kv = File(app.cacheDir,"kv_cache_type.pref")
        kv.writeText(t.kv)
        val snapshots = File(app.cacheDir, "snapshots-${model.id}")
        if (t.snapshots) check(snapshots.mkdirs() || snapshots.isDirectory)
        unload()
        session = engine.start(app, model.id, model.apiName, model.main.path, model.expertPath,
            if (t.budget == 0) autoBudget else t.budget.coerceIn(3800,maxBudget),
            t.context, t.elastic && model.experts != null, t.dma, t.thinking,
            snapshots.absolutePath, t.snapshots, t.speculative,
            projection, adapter?.scale ?: 0f)
        applyMode(t)
        resources.save("model","${model.id.take(8)} · ${model.arch} · ${model.quant} · ${session?.backend} · ctx=${session?.context} · Draft="+
            session?.draftFamily.orEmpty().ifBlank { "Off" })
    }
    fun activate(model: ModelInfo) = launch("Загрузка модели…") {
        load(model,effectiveTuning(model))
        ""
    }
    fun configure(model: ModelInfo, t: Tuning) = launch("Применение настроек…") {
        check(model in installed)
        val old = effectiveTuning(model)
        t.problem(maxContext(model))?.let { error(it) }
        val adapter = if (t.uncensored) requireNotNull(model.adapter) else null
        val path = adapter?.resolve(app.filesDir,true)
        val next = t.forModel(model)
        if (model.id == session?.modelId) {
            if (old.needsReload(next)) load(model,next)
            else {
                if (old.uncensored != next.uncensored) {
                    check(engine.setResidualProjectionNative(path,adapter?.scale ?: 0f) == 0) {
                        "Движок отклонил адаптер Uncensored"
                    }
                }
                if (old.dma != next.dma) applyMode(next)
                if (old.thinking != next.thinking) engine.setEnableThinkingNative(next.thinking)
            }
        }
        save(model.id,next)
        "Настройки сохранены"
    }
    fun release() = launch("Выгрузка…") { unload(); "" }
    fun clearCache() = launch("Очистка снимков…") {
        check(session != null && engine.nativeClearKvSnapshots()) { "Не удалось очистить снимки" }
        "Снимки KV удалены"
    }
    fun delete(model: ModelInfo) = launch("Удаление копии…") {
        check(model in installed && model.id != session?.modelId)
        val trash = File(directory,".trash-${UUID.randomUUID()}")
        check(model.root.renameTo(trash)) { "Не удалось удалить копию" }
        installed = installed - model
        prefs(model.id).edit().clear().apply()
        LocalModelImport.remove(trash)
        LocalModelImport.remove(File(app.cacheDir,"snapshots-${model.id}"))
        ""
    }

    // Export is read-only with regard to the model and the workspace. Keep it
    // usable after a failed load or unconfirmed process shutdown.
    @Volatile var pendingReport: String? = null
    fun finishExport(uri: Uri?) {
        val report = pendingReport
        pendingReport = null
        if (uri != null && report != null) export(uri,report)
    }

    private fun export(uri: Uri, report: String) = worker.execute {
        val message = runCatching {
            require(uri.scheme == "content" && report.isNotBlank())
            checkNotNull(app.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(report) }
            "Отчёт сохранён"
        }.getOrElse { "Не удалось записать отчёт" }
        state.update { if (it.phase == Phase.BUSY) it else it.copy(message=message) }
    }
    fun benchmark(mode: BenchMode) = launch("Benchmark · подготовка…",testing=true) {
        val model = checkNotNull(state.value.active)
        val t = effectiveTuning(model)
        val reload = mode == BenchMode.BASELINE && session?.draftFamily?.isNotEmpty() == true
        val token = checkNotNull(signal)
        resources.benchmarking = true
        var restoring = false
        try {
            check(!coResident) { "Откройте приложение на весь экран для замера" }
            check(!releasePending && resources.thermal() < 3 && resources.updates.value?.low != true) {
                "Недостаточно памяти или устройство нагрето"
            }
            token.throwIfCanceled()
            restoring = reload
            if (reload) load(model,t.copy(speculative=false))
            val active = checkNotNull(session)
            check(mode != BenchMode.BASELINE || active.draftFamily.isEmpty()) { "Не удалось отключить Draft" }
            // Retry a failed final reset before the next chat.
            lastChat = "benchmark"
            val budget = if (model.experts == null) null else t.budget.takeIf { it > 0 } ?: autoBudget
            val result = LocalBenchmark.run(engine,active,model,device,budget,t,mode,token,resources::thermal) {
                state.value = state.value.copy(message=it)
            }
            lastChat = null
            resources.save("benchmark",result)
            "Benchmark завершён"
        } finally {
            resources.benchmarking = false
            if (restoring && releasePending) {
                unload()
            } else if (restoring) {
                state.value = state.value.copy(message="Восстановление модели…")
                try { load(model,t) } catch (e: Exception) {
                    unload()
                    throw IllegalStateException("Не удалось восстановить модель. Загрузите её повторно.",e)
                }
            }
        }
    }

    suspend fun telemetry(): InferenceStats? = kotlinx.coroutines.suspendCancellableCoroutine { result ->
        worker.execute {
            if (result.isActive) result.resumeWith(Result.success(
                if (session == null) null else runCatching {
                    val json = JSONObject(engine.getLocalApiTelemetryJsonNative())
                    val kv = engine.nativeGetKvSnapshotStats()
                    val native = JSONObject(engine.nativeMoeStats())
                    val last = JSONObject(engine.nativeReadLastRequestDiagnostics())
                    InferenceStats(json.getInt("total_requests"), json.getInt("last_gen_tokens"),
                        json.getDouble("last_decode_tps"), json.getInt("mem_available_mb"),
                        json.getInt("active_app") + json.getInt("active_external"),
                        json.optDouble("last_prefill_tps",0.0),json.optInt("last_prompt_tokens"),
                        json.optInt("total_errors"),json.optInt("last_duration_ms"),
                        json.optInt("moe_slots_cur"),json.optInt("moe_slots_max"),
                        kv[0],kv[2], json.optJSONArray("recent")?.let { log ->
                            (0 until minOf(5,log.length())).map { index ->
                                val r = log.getJSONObject(index)
                                "HTTP ${r.optInt("status")} · ${r.optInt("duration_ms")} мс · ${r.optInt("gen_tokens")} ток."
                            }
                        }.orEmpty(),engine.getDmaPaceModeNative(),native.optLong("kv_bytes",-1),
                        native.optLong("draft_kv_bytes",-1),native.optLong("draft_tensor_bytes",-1),
                        native.optLong("window_bytes",-1),native.optLong("kv_trimmed_bytes",-1),
                        native.optLong("kv_offloaded_bytes",-1),last.optInt("kv_used_tokens",-1),
                        last.optInt("kv_capacity_tokens",-1),last.optLong("ttft_ms",-1))
                }.getOrNull()
            ))
        }
    }
}
internal data class InferenceStats(val requests: Int, val tokens: Int, val speed: Double,
    val freeMb: Int, val running: Int, val prefill: Double, val prompt: Int, val errors: Int,
    val duration: Int, val slots: Int, val maxSlots: Int, val snapshotBytes: Long,
    val snapshotCount: Long, val recent: List<String>, val dma: Int, val kv: Long,
    val draftKv: Long, val draftTensors: Long, val moe: Long, val trimmed: Long, val offloaded: Long,
    val used: Int, val capacity: Int, val ttft: Long)
