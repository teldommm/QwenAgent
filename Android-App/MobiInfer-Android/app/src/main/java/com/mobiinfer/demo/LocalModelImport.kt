package com.mobiinfer.demo

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID

internal data class ModelInfo(
    val root: File, val path: String, val experts: String?, val name: String,
    val arch: String, val quant: String, val bytes: Long, val contextLimit: Int,
    val thinking: Boolean, val draft: String?, val layers: Int,
    val preserve: Boolean, val effort: List<String>, val budgetTags: Boolean
) {
    val id get() = root.name
    val apiName get() = name.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.')
        .take(100).ifBlank { arch }
    val main get() = File(root, path)
    // An empty string explicitly selects MobiInfer's dense server-first loader.
    val expertPath get() = experts?.let { File(root, it).path }.orEmpty()
}

/** One main model per transaction. Only data files are accepted, never runtime overrides. */
internal object LocalModelImport {
    private val architectures = setOf("qwen", "qwen2", "qwen2moe", "qwen2vl", "qwen3",
        "qwen3moe", "qwen3next", "qwen3vl", "qwen3vlmoe", "qwen35", "qwen35moe",
        "qwen4exp", "qwen4")
    private val drafts = setOf("dspark", "dspine", "dflash", "dflash2", "dflashspine")
    private val layer = Regex("layer_([0-9]+)[.]bin")
    private val quant = Regex("(?i)(IQ[0-9]+_[A-Z0-9_]+|Q[0-9]+_(K(_[A-Z0-9]+)?|[0-9]+)|BF16|F16|F32)")
    private val types = mapOf(0 to "F32", 1 to "F16", 2 to "Q4_0", 3 to "Q4_1", 7 to "Q8_0",
        8 to "Q5_0", 9 to "Q5_1", 10 to "Q2_K", 11 to "Q3_K_S", 12 to "Q3_K_M",
        13 to "Q3_K_L", 14 to "Q4_K_S", 15 to "Q4_K_M", 16 to "Q5_K_S",
        17 to "Q5_K_M", 18 to "Q6_K", 32 to "BF16", 38 to "MXFP4")

    data class Entry(val path: String, val bytes: Long, val open: () -> InputStream)
    data class Plan(val entries: List<Entry>) {
        init {
            require(entries.size in 1..4096 && entries.any { it.path.endsWith(".gguf",true) }) {
                "Выберите файл GGUF или папку с моделью"
            }
            require(entries.all { it.bytes > 0 && isSupportedPath(it.path) } &&
                entries.distinctBy { it.path.lowercase() }.size == entries.size) {
                "В комплекте есть пустые файлы, повторяющиеся или недопустимые пути"
            }
        }
        val bytes = entries.fold(0L) { total, f -> Math.addExact(total, f.bytes) }
        fun checkSpace(free: Long) {
            require(free - (128L shl 20) >= bytes) {
                "Недостаточно места. Нужно ${mib(bytes)} + 128 МиБ, доступно ${mib(free)}"
            }
        }
    }

    fun mib(size: Long) = "${size / 1048576} МиБ"
    fun safeName(name: String) = name.isNotBlank() && !name.startsWith('.') &&
        name.none { it.isISOControl() || it in "/\\:" }

    fun isSupportedPath(path: String): Boolean {
        val parts = path.split('/')
        if (parts.size > 6 || !parts.all(::safeName)) return false
        if (path.endsWith(".gguf", true)) return true
        val folder = parts.dropLast(1).lastOrNull() ?: return false
        return (folder == "experts" || folder.startsWith("experts-")) &&
            (parts.last() == "manifest.json" || layer.matches(parts.last()))
    }

    fun inspect(plan: Plan, root: File, cancel: () -> Unit = {}): ModelInfo {
        val ggufs = plan.entries.filter { it.path.endsWith(".gguf", true) }
        val metadata = ggufs.associate { f ->
            cancel()
            val meta = f.open().buffered(65536).use { GgufMetadataReader.read(it, cancel) }
            File(root, f.path) to requireNotNull(meta) { "Некорректный GGUF: ${f.path}" }
        }
        val first = metadata.filterValues { (it.splitIndex ?: 0) == 0 }
        val mains = first.filterValues { it.architecture !in drafts && it.architecture != "clip" }
        require(mains.size == 1) { "Выберите одну основную модель и все её части" }
        val (main, meta) = mains.entries.single()
        val arch = meta.architecture.orEmpty().lowercase()
        require(arch in architectures && (meta.type == null || meta.type == "model")) {
            "Ожидается модель Qwen. Архитектура: ${arch.ifEmpty { "не указана" }}"
        }
        val parts = requireNotNull(LocalGgufParts.files(main, meta, metadata::get)) {
            "Неполный набор GGUF. Выберите папку со всеми частями"
        }
        val extras = metadata.filterKeys { it !in parts }
        require(extras.size <= 2 && extras.values.distinctBy { it.architecture == "clip" }.size == extras.size &&
            extras.all { (file, m) -> file.parentFile == main.parentFile && (m.splitCount ?: 1) == 1 &&
                (m.splitIndex ?: 0) == 0 && (m.architecture in drafts || m.architecture == "clip") }) {
            "Лишние или несовместимые вспомогательные файлы GGUF"
        }
        val draft = extras.entries.firstOrNull { it.value.architecture in drafts }?.key
        if (draft != null) {
            // Check explicit target labels offline. The native loader still probes
            // the actual draft tensors and selects the supported implementation.
            val target = draft.name.lowercase().filter { it.isLetterOrDigit() }
            require(("qwen435ba3b" !in target || arch in setOf("qwen4","qwen4exp")) &&
                ("qwen3535ba3b" !in target || arch == "qwen35moe")) {
                "Семейство Draft не соответствует основной модели"
            }
        }
        val manifests = plan.entries.filter { it.path.endsWith("/manifest.json") }
        val shards = plan.entries.filter { it.path.endsWith(".bin") }
        val manifest = manifests.singleOrNull()
        require(manifests.size <= 1 && (manifest != null ||
            (shards.isEmpty() && !main.name.endsWith("-les-hexagon.gguf", true) && draft == null))) {
            "Выберите одну папку с основными весами, манифестом и экспертами"
        }
        val folder = manifest?.path?.substringBeforeLast('/')
        var label = quant.findAll(main.nameWithoutExtension).lastOrNull()?.value?.uppercase()
            ?: types[meta.fileType].orEmpty()
        if (manifest != null && folder != null) {
            require(arch in setOf("qwen2moe","qwen3moe","qwen3vlmoe","qwen3next","qwen35moe","qwen4exp","qwen4")) {
                "Архитектура ${arch} несовместима с внешними экспертами"
            }
            require(main.parentFile == File(root, folder).parentFile ||
                (main.parentFile?.name in setOf("models","dense") && main.parentFile?.parentFile == File(root, folder).parentFile)) {
                "Папка экспертов не соответствует расположению основной модели"
            }
            require(manifest.bytes <= 8L * 1024 * 1024) { "Слишком большой манифест" }
            val raw = ByteArray(manifest.bytes.toInt())
            manifest.open().use { java.io.DataInputStream(it).readFully(raw) }
            val json = JSONObject(String(raw, Charsets.UTF_8))
            val model = json.optJSONObject("model")
            val family = model?.optString("arch").orEmpty().lowercase()
            require(family.isEmpty() || family == arch || setOf(family,arch) == setOf("qwen4","qwen4exp")) {
                "Архитектуры GGUF и экспертов различаются"
            }
            if (model != null && model.has("expert_count") && meta.experts != null)
                require(model.getInt("expert_count") == meta.experts) { "Разное число экспертов" }
            val entries = json.getJSONArray("entries")
            val formats = sortedSetOf<String>()
            val names = MoePackageVerify.extractExpertShardPaths(folder, List(entries.length()) { i ->
                cancel()
                val item = entries.getJSONObject(i)
                val format = item.optString("quant_type")
                if (format.matches(Regex("[A-Za-z0-9_]{1,24}"))) formats += format
                item.getString("tensor_family") to item.optString("repacked_file")
            })
            require(names != null && names.drop(1).toSet() == shards.map { it.path }.toSet()) {
                "Набор файлов экспертов не совпадает с манифестом"
            }
            val indices = shards.map { layer.matchEntire(it.path.substringAfterLast('/'))!!.groupValues[1].toInt() }
            require(indices.sorted() == indices.indices.toList()) { "Пропущен слой экспертов" }
            meta.blocks?.let { count ->
                require(shards.size == count || (meta.nextN in 1 until count && shards.size == count - meta.nextN)) {
                    "GGUF и манифест содержат разное число слоёв"
                }
            }
            if (formats.isNotEmpty()) label = formats.take(4).joinToString(" + ")
        }
        val name = (meta.name ?: meta.basename ?: main.nameWithoutExtension)
            .filterNot { it.isISOControl() }.take(100).ifBlank { arch }
        return ModelInfo(root, main.relativeTo(root).invariantSeparatorsPath, folder, name,
            arch, label, plan.bytes, meta.contextLength ?: 16384, meta.supportsThinking,
            draft?.name, shards.size, meta.preserveThinking, meta.effort, meta.budgetTags)
    }

    fun read(root: File, verify: Boolean = false, cancel: () -> Unit = {}): ModelInfo {
        require(!Files.isSymbolicLink(root.toPath()))
        val split = hashSetOf<String>()
        val entries = root.walkTopDown().maxDepth(6).onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { !Files.isSymbolicLink(it.toPath()) && it.isFile }.map { file ->
                cancel()
                if (verify && file.name.endsWith(".gguf", true))
                    require(GgufMetadataReader.hasTensorData(file, cancel, split)) {
                        "Повреждённая или неподдерживаемая таблица тензоров: ${file.name}"
                    }
                Entry(file.relativeTo(root).invariantSeparatorsPath, file.length(), file::inputStream)
            }.toList()
        return inspect(Plan(entries), root, cancel)
    }

    fun copy(parent: File, plan: Plan, preview: ModelInfo, cancel: () -> Unit, progress: (Long) -> Unit): ModelInfo {
        plan.checkSpace(parent.usableSpace)
        val token = UUID.randomUUID().toString()
        val staging = File(parent, ".incoming-$token")
        val target = File(parent, token)
        check(staging.mkdir())
        try {
            val buffer = ByteArray(1024 * 1024)
            var copied = 0L
            for (file in plan.entries) {
                cancel()
                val dest = requireNotNull(MoePackageVerify.resolveContainedChild(staging, file.path))
                dest.parentFile!!.mkdirs()
                check(dest.createNewFile())
                file.open().use { input ->
                    dest.outputStream().use { out ->
                        var remaining = file.bytes
                        while (remaining > 0) {
                            cancel()
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            check(n > 0) { "Файл обрывается: ${file.path}" }
                            out.write(buffer,0,n)
                            copied += n
                            remaining -= n
                            progress(copied)
                        }
                        check(input.read() == -1) { "Размер файла изменился" }
                        out.fd.sync()
                    }
                }
            }
            val loaded = read(staging, true, cancel)
            require(loaded == preview.copy(root = staging)) { "Модель изменилась во время импорта" }
            cancel()
            check(!target.exists() && staging.renameTo(target)) { "Не удалось завершить импорт" }
            return loaded.copy(root = target)
        } finally {
            if (staging.exists()) remove(staging)
        }
    }

    fun remove(file: File) {
        if (!Files.isSymbolicLink(file.toPath())) file.listFiles()?.forEach(::remove)
        Files.deleteIfExists(file.toPath())
    }
}
