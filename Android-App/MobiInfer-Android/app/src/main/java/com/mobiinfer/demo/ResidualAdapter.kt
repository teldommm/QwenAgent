package com.mobiinfer.demo

import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

// Qwen entries from MobiInfer's ResidualAdapterManager. Imported copies have
// UUIDs, so match the package layout and GGUF family instead of catalog IDs.
internal enum class ResidualAdapter(val family: String, val size: Int, val sha: String, val scale: Float) {
    QWEN4("Qwen4", 1_297_912, "e21d8173df3f732ae308ce8fbcee6bdf97f51701817b956d5c45ad21a009ce91",1f),
    QWEN35("Qwen3.5", 605_224, "998406535865b98ef6734d498c588886455bf9ac6fd57a2ab50b7f0b4d490409",1.5f);

    fun verified(file: File): Boolean {
        if (!file.isFile || file.length() != size.toLong()) return false
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return digest.joinToString("") { "%02x".format(it) } == sha
    }

    fun install(target: File, input: InputStream) {
        val temp = File.createTempFile("adapter-", ".tmp", target.parentFile)
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= size) { "Размер адаптера превышен" }
                    out.write(buffer,0,n)
                }
            }
            require(verified(temp)) { "Не совпадает размер или SHA-256 адаптера" }
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    fun resolve(dir: File, download: Boolean): String {
        val file = File(dir,"$family-$sha.safetensors")
        if (verified(file)) return file.path
        check(download) { "Отключите Uncensored или повторно сохраните настройки для загрузки адаптера" }
        val mirrors = listOfNotNull(
            if (this == QWEN4) "https://huggingface.co/OpenUncensored/Qwen4-35B-A3B-Uncensored/resolve/main/edit.safetensors" else null,
            "https://modelscope.cn/models/fengerhu1/$family-35B-A3B-residual-adapter/resolve/master/edit.safetensors"
        )
        for (url in mirrors) {
            try {
                val connection = URL(url).openConnection() as HttpsURLConnection
                try {
                    connection.connectTimeout = 10000
                    connection.readTimeout = 20000
                    if (connection.responseCode == 200) {
                        connection.inputStream.use { install(file,it) }
                        return file.path
                    }
                } finally { connection.disconnect() }
            } catch (_: java.io.IOException) { continue }
        }
        error("Не удалось скачать адаптер Uncensored. Проверьте соединение.")
    }
}

internal val ModelInfo.adapter: ResidualAdapter?
    get() {
        if (experts == null) return null
        val normalized = name.lowercase().filter { it.isLetterOrDigit() }
        return when {
            arch in listOf("qwen4","qwen4exp") && layers == 40 &&
                (normalized.startsWith("qwen435ba3b") || main.name == "qwen4-les-hexagon.gguf") ->
                ResidualAdapter.QWEN4
            arch == "qwen35moe" && layers in 40..41 &&
                (normalized.startsWith("qwen3535ba3b") || main.name == "qwen35-les-hexagon.gguf") ->
                ResidualAdapter.QWEN35
            else -> null
        }
    }
