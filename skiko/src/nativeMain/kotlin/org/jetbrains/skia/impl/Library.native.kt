package org.jetbrains.skia.impl

actual class Library {
    actual companion object {
        actual fun staticLoad() {
            // Ensure Native.Companion.init -> skiko_initCallbacks -> SkLoadICU() runs before native calls.
            Native.NullPointer
        }
    }
}
