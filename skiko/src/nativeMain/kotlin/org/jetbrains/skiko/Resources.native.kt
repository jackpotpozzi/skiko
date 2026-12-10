package org.jetbrains.skiko

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.*

actual suspend fun loadBytesFromPath(path: String): ByteArray {
    val file = fopen(path, "rb") ?: run {
        val error = strerror(errno)?.toKString() ?: "Unknown error"
        throw Error("Can not open file '$path': $error")
    }

    try {
        val chunks = mutableListOf<ByteArray>()
        var totalSize = 0L
        val chunkSize = 8192
        while (true) {
            val buffer = ByteArray(chunkSize)
            val read = buffer.usePinned {
                fread(it.addressOf(0), 1u.convert(), chunkSize.convert(), file).toLong()
            }
            if (read > 0L) {
                totalSize += read
                if (totalSize > Int.MAX_VALUE.toLong()) {
                    throw Error("File '$path' is too long")
                }
                chunks.add(if (read == chunkSize.toLong()) buffer else buffer.copyOf(read.toInt()))
            }
            if (read < chunkSize.toLong()) {
                if (ferror(file) != 0) {
                    throw Error("Can not read file '$path'")
                }
                break
            }
        }

        if (totalSize == 0L) return byteArrayOf()
        if (chunks.size == 1) return chunks[0]
        val result = ByteArray(totalSize.toInt())
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    } finally {
        fclose(file)
    }
}
