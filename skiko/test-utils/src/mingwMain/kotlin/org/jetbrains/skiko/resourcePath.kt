package org.jetbrains.skiko

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.windows.GetFullPathNameA
import platform.windows.MAX_PATH

private const val RESOURCES_PATH = "src/commonTest/resources"

actual fun resourcePath(resourceId: String): String {
    val filePath = "$RESOURCES_PATH/$resourceId"
    val buffer = ByteArray(MAX_PATH * 4)
    val len = buffer.usePinned {
        GetFullPathNameA(filePath, buffer.size.toUInt(), it.addressOf(0), null)
    }
    return if (len > 0u && len.toInt() < buffer.size) {
        buffer.decodeToString(0, len.toInt())
    } else {
        filePath
    }
}
