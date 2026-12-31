package com.mobiinfer.demo

import java.io.File
import java.util.Locale

// Adapted from MobiInfer LocalModelFile.kt. The caller supplies only inventoried files.
internal object LocalGgufParts {
    private val splitName = Regex("(.+)-([0-9]{5})-of-([0-9]{5})[.]gguf")

    fun files(
        first: File,
        metadata: GgufMetadataReader.Metadata,
        read: (File) -> GgufMetadataReader.Metadata?,
    ): List<File>? {
        val name = splitName.matchEntire(first.name)
        val count = metadata.splitCount ?: 1
        if (count !in 1..4096 || (metadata.splitIndex ?: 0) != 0) return null
        if (count == 1) return if (name == null) listOf(first) else null
        if ((metadata.totalTensors ?: 0L) <= 0L || metadata.splitIndex != 0 || name == null || name.groupValues[2] != "00001" ||
            name.groupValues[3].toInt() != count
        ) return null
        val result = mutableListOf(first)
        var tensors = metadata.tensorCount
        for (index in 1 until count) {
            val filename = "%s-%05d-of-%05d.gguf".format(Locale.ROOT, name.groupValues[1], index + 1, count)
            val file = File(first.parentFile ?: return null, filename)
            val part = read(file) ?: return null
            if (part.splitIndex != index || part.splitCount != count ||
                (part.architecture != null && part.architecture != metadata.architecture) ||
                (part.totalTensors != null && part.totalTensors != metadata.totalTensors)
            ) return null
            if (part.tensorCount > Long.MAX_VALUE - tensors) return null
            tensors += part.tensorCount
            result += file
        }
        if (tensors > 0L && metadata.totalTensors != null && tensors != metadata.totalTensors) return null
        return result
    }
}
