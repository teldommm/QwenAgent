package com.mobiinfer.demo

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal const val NA = "н/д"
internal fun mibOrUnknown(bytes: Long?) = bytes?.takeIf { it >= 0 }?.let { LocalModelImport.mib(it) } ?: NA
internal fun dmaLabel(mode: Int) = listOf("Off","Host","DSP Auto","Hybrid").getOrNull(mode) ?: NA
internal fun dmaMode(enabled: Boolean, coResident: Boolean) = if (enabled || coResident) 3 else 0
internal fun thermalLabel(level: Int) = BenchmarkReport.formatThermalStatusCode(level) ?: NA

internal data class LinuxLoad(val count: Int, val rss: Long?)
internal data class ProcRow(val pid: Int, val parent: Int, val rss: Long?, val launcher: Boolean)
internal fun linuxTree(rows: List<ProcRow>, app: Int): LinuxLoad? {
    val tree = rows.filter { it.parent == app && it.launcher }.mapTo(mutableSetOf()) { it.pid }
    if (tree.isEmpty()) return null
    while (tree.addAll(rows.filter { it.parent in tree }.map { it.pid })) Unit
    val amounts = rows.filter { it.pid in tree }.map { it.rss }
    return LinuxLoad(tree.size,if (null in amounts) null else amounts.filterNotNull().sum())
}

private fun rss(text: String) = text.lineSequence().firstOrNull { it.startsWith("VmRSS:") }
    ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()?.times(1024)
private fun linuxLoad(): LinuxLoad? {
    // Limit inspection to this UID and the subreaper tree. Android may hide /proc.
    val self = Process.myPid()
    val rows = File("/proc").listFiles()?.mapNotNull { dir ->
        val id = dir.name.toIntOrNull() ?: return@mapNotNull null
        runCatching {
            if (Os.stat(dir.path).st_uid != Process.myUid()) return@runCatching null
            val status = File(dir,"status").readText()
            val parent = status.substringAfter("PPid:").substringBefore('\n').trim().toInt()
            val launcher = parent == self && File(dir,"cmdline").inputStream().use {
                val buf = ByteArray(512)
                val n = it.read(buf)
                n > 0 && String(buf,0,n).substringBefore('\u0000').endsWith("/libmobilinux-start.so")
            }
            ProcRow(id,parent,rss(status),launcher)
        }.getOrNull()
    } ?: return null
    return linuxTree(rows,self)
}

internal data class ResourceSample(
    val available: Long, val low: Boolean, val disk: Long, val appRss: Long?,
    val linux: LinuxLoad?, val cpu: Int?, val thermal: Int, val battery: Int?, val temp: Int?
) {
    val critical get() = thermal >= 4
    fun summary() = listOf(
        "RAM свободно · "+mibOrUnknown(available)+" · RSS приложения · "+mibOrUnknown(appRss),
        "Linux RSS · "+mibOrUnknown(linux?.rss)+" · процессы · "+(linux?.count ?: NA),
        "CPU приложения · "+(cpu?.let { "$it% одного ядра" } ?: NA)+" · NPU % · $NA",
        "Нагрев · "+thermalLabel(thermal)+" · батарея · "+(battery?.let { "$it%" } ?: NA)+
            " · "+(temp?.let { "%.1f °C".format(it/10f) } ?: NA),
        "Свободно на диске · "+mibOrUnknown(disk)
    ).joinToString("\n")
}

// Only timestamps and numeric measurements survive a task. Never persist commands or tool payloads.
internal class TaskMetrics(private val start: Long, private val initial: ResourceSample?) {
    private val tests = mutableSetOf<String>()
    private var edit: Long? = null
    private var passed: Long? = null
    private var peak: Long? = null
    private var linuxPeak: Long? = null
    private var testPeak: Long? = null
    private var hottest = initial?.thermal ?: -1
    private var last = initial
    private var testRunning = false

    @Synchronized fun sample(s: ResourceSample) {
        last = s
        hottest = maxOf(hottest,s.thermal)
        s.linux?.rss?.let { linuxPeak = maxOf(linuxPeak ?: 0,it) }
        if (s.appRss != null && s.linux?.rss != null) {
            val total = s.appRss + s.linux.rss
            peak = maxOf(peak ?: 0,total)
            if (testRunning) testPeak = maxOf(testPeak ?: 0,total)
        }
    }
    @Synchronized fun edited(now: Long) { if (edit == null) edit = now-start }
    @Synchronized fun tool(u: JSONObject, now: Long) {
        val id = u.optString("toolCallId")
        if (id.isBlank()) return
        val cmd = u.optJSONObject("rawInput")?.optString("command")?.trim().orEmpty()
        if (testCommand.matches(cmd)) tests.add(id)
        val state = u.optString("status")
        if (state in listOf("completed","failed","cancelled") && tests.remove(id)) {
            val output = u.optJSONObject("rawOutput")
            if (passed == null && state == "completed" && output?.opt("exitCode") == 0 &&
                output.isNull("signal") && output.isNull("error")) passed = now-start
        }
        testRunning = tests.isNotEmpty()
    }
    @Synchronized fun report(now: Long) = listOf(
        "Задача · "+(now-start)+" мс · первая правка ACP · "+(edit?.let { "$it мс" } ?: NA),
        "Первый успешный тест · "+(passed?.let { "$it мс" } ?: NA),
        "Пик суммы RSS · "+mibOrUnknown(peak)+" · Linux · "+mibOrUnknown(linuxPeak),
        "Пик суммы RSS при тестах · "+mibOrUnknown(testPeak),
        "Нагрев до / пик / после · "+thermalLabel(initial?.thermal ?: -1)+" / "+
            thermalLabel(hottest)+" / "+thermalLabel(last?.thermal ?: -1)
    ).joinToString("\n")

    companion object {
        // Count only a direct test command with an explicit zero exit status.
        private val testCommand = Regex("""(?:qdev test (?:python|node|npm|pytest)|npm (?:run )?test|node --test|pytest|python3? -m (?:pytest|unittest)|\./gradlew test|cargo test|go test)(?: [\w./:=@,+-]+)*""")
    }
}

internal class ResourceMonitor(private val app: Application) {
    private val prefs = app.getSharedPreferences("runtime-metrics",0)
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val current = MutableStateFlow<ResourceSample?>(null)
    val updates = current.asStateFlow()
    @Volatile var task: TaskMetrics? = null
        private set
    @Volatile var shell = false
    @Volatile var visible = true
    @Volatile var benchmarking = false
    private var previousCpu = Process.getElapsedCpuTime()
    private var previousTime = SystemClock.elapsedRealtime()
    private val am = app.getSystemService(ActivityManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private var tick = 0

    val header: String by lazy {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
        val image = runCatching { app.assets.open("linux-shell/image.properties").use { stream ->
            java.util.Properties().apply { load(stream) }.getProperty("version")
        } }.getOrNull()
        "SoC · $soc · targetSdk "+app.applicationInfo.targetSdkVersion+
            "\nQwenAgent 0.6.0 · MobiInfer 0.5.16.1 · Qwen Code 0.35.0\nLinux · "+(image ?: NA)
    }

    fun start(onSample: (ResourceSample) -> Unit) {
        executor.scheduleWithFixedDelay({
            runCatching {
                if (visible || shell || task != null || benchmarking || ++tick % 10 == 0) {
                    val snapshot = read()
                    current.value = snapshot
                    task?.sample(snapshot)
                    onSample(snapshot)
                }
            }.onFailure { RuntimeLogBuffer.log("monitor",it.javaClass.simpleName) }
        },0,2,TimeUnit.SECONDS)
    }

    fun thermal() = if (Build.VERSION.SDK_INT >= 29) runCatching { power.currentThermalStatus }.getOrDefault(-1) else -1
    private fun read(): ResourceSample {
        val memory = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val intent = runCatching { app.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE,-1) ?: -1
        val cpu = Process.getElapsedCpuTime()
        val now = SystemClock.elapsedRealtime()
        val percent = if (now > previousTime) ((cpu-previousCpu)*100/(now-previousTime)).toInt() else null
        previousTime = now
        previousCpu = cpu
        val linux = if (shell || task != null) runCatching { linuxLoad() }.getOrNull() else LinuxLoad(0,0L)
        val own = runCatching { rss(File("/proc/self/status").readText()) }.getOrNull()
        return ResourceSample(memory.availMem,memory.lowMemory,app.filesDir.usableSpace,own,linux,percent,
            thermal(),if (scale > 0 && level in 0..scale) level*100/scale else null,
            intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE })
    }

    fun begin() { task = TaskMetrics(SystemClock.elapsedRealtime(),current.value) }
    fun finish() {
        val report = task?.report(SystemClock.elapsedRealtime()) ?: return
        task = null
        save("task",report)
    }
    fun save(key: String, text: String) {
        prefs.edit().putString(key,java.util.Date().toString()+"\n"+text).apply()
        RuntimeLogBuffer.log(key,text)
    }
    fun last(key: String) = prefs.getString(key,null)
}
