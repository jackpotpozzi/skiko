package org.jetbrains.skiko

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.PixelGeometry
import platform.posix.RTLD_LAZY
import platform.posix.RTLD_LOCAL
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv

actual open class SkiaLayer {
    actual var renderApi: GraphicsApi = GraphicsApi.OPENGL
    actual val contentScale: Float = 1f
    actual val pixelGeometry: PixelGeometry = PixelGeometry.UNKNOWN
    actual var fullscreen: Boolean = false
    actual val component: Any? = null
    actual var renderDelegate: SkikoRenderDelegate? = null

    actual fun attachTo(container: Any) {
    }

    actual fun detach() {
    }

    actual fun needRender(throttledToVsync: Boolean) {
    }

    @Deprecated(
        message = "Use needRender() instead",
        replaceWith = ReplaceWith("needRender()")
    )
    actual fun needRedraw() = needRender()

    internal actual fun draw(canvas: Canvas) {
        renderDelegate?.onRender(canvas, 0, 0, currentNanoTime())
    }
}

private const val DBUS_BUS_SESSION = 0
private const val DBUS_TYPE_STRING = 's'.code
private const val DBUS_TYPE_VARIANT = 'v'.code
private const val DBUS_TYPE_UINT32 = 'u'.code
private const val DBUS_REPLY_TIMEOUT_MS = 500

private val libDbusHandle: COpaquePointer? by lazy {
    val handle = dlopen("libdbus-1.so.3", RTLD_LAZY or RTLD_LOCAL)
        ?: dlopen("libdbus-1.so", RTLD_LAZY or RTLD_LOCAL)
        ?: return@lazy null
    val threadsInit = dlsym(handle, "dbus_threads_init_default")
        ?.reinterpret<CFunction<() -> Int>>()
        ?: return@lazy null
    if (threadsInit() != 0) handle else null
}

private fun queryXdgPortalColorScheme(): SystemTheme {
    if (getenv("DBUS_SESSION_BUS_ADDRESS") == null && getenv("XDG_RUNTIME_DIR") == null) {
        return SystemTheme.UNKNOWN
    }
    val lib = libDbusHandle ?: return SystemTheme.UNKNOWN

    val errorInit = dlsym(lib, "dbus_error_init")
        ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN
    val errorIsSet = dlsym(lib, "dbus_error_is_set")
        ?.reinterpret<CFunction<(COpaquePointer) -> Int>>() ?: return SystemTheme.UNKNOWN
    val errorFree = dlsym(lib, "dbus_error_free")
        ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN
    val busGet = dlsym(lib, "dbus_bus_get")
        ?.reinterpret<CFunction<(Int, COpaquePointer) -> COpaquePointer?>>() ?: return SystemTheme.UNKNOWN
    val msgNewMethodCall = dlsym(lib, "dbus_message_new_method_call")
        ?.reinterpret<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>) -> COpaquePointer?>>()
        ?: return SystemTheme.UNKNOWN
    val iterInitAppend = dlsym(lib, "dbus_message_iter_init_append")
        ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN
    val iterAppendBasic = dlsym(lib, "dbus_message_iter_append_basic")
        ?.reinterpret<CFunction<(COpaquePointer, Int, COpaquePointer) -> Int>>() ?: return SystemTheme.UNKNOWN
    val sendWithReplyAndBlock = dlsym(lib, "dbus_connection_send_with_reply_and_block")
        ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer, Int, COpaquePointer) -> COpaquePointer?>>()
        ?: return SystemTheme.UNKNOWN
    val msgUnref = dlsym(lib, "dbus_message_unref")
        ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN
    val iterInit = dlsym(lib, "dbus_message_iter_init")
        ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Int>>() ?: return SystemTheme.UNKNOWN
    val iterGetArgType = dlsym(lib, "dbus_message_iter_get_arg_type")
        ?.reinterpret<CFunction<(COpaquePointer) -> Int>>() ?: return SystemTheme.UNKNOWN
    val iterRecurse = dlsym(lib, "dbus_message_iter_recurse")
        ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN
    val iterGetBasic = dlsym(lib, "dbus_message_iter_get_basic")
        ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return SystemTheme.UNKNOWN

    return memScoped {
        // Generous 8-byte aligned storage for opaque libdbus structs (DBusError <= 64B, DBusMessageIter <= 128B).
        val error = allocArray<LongVar>(16)
        errorInit(error)
        try {
            val connection = busGet(DBUS_BUS_SESSION, error) ?: return@memScoped SystemTheme.UNKNOWN
            if (errorIsSet(error) != 0) return@memScoped SystemTheme.UNKNOWN

            val message = msgNewMethodCall(
                "org.freedesktop.portal.Desktop".cstr.ptr,
                "/org/freedesktop/portal/desktop".cstr.ptr,
                "org.freedesktop.portal.Settings".cstr.ptr,
                "Read".cstr.ptr,
            ) ?: return@memScoped SystemTheme.UNKNOWN

            val reply = try {
                val appendIter = allocArray<LongVar>(32)
                iterInitAppend(message, appendIter)

                val nsPtr = alloc<CPointerVar<ByteVar>>()
                nsPtr.value = "org.freedesktop.appearance".cstr.ptr
                if (iterAppendBasic(appendIter, DBUS_TYPE_STRING, nsPtr.ptr) == 0) {
                    return@memScoped SystemTheme.UNKNOWN
                }

                val keyPtr = alloc<CPointerVar<ByteVar>>()
                keyPtr.value = "color-scheme".cstr.ptr
                if (iterAppendBasic(appendIter, DBUS_TYPE_STRING, keyPtr.ptr) == 0) {
                    return@memScoped SystemTheme.UNKNOWN
                }

                sendWithReplyAndBlock(connection, message, DBUS_REPLY_TIMEOUT_MS, error)
            } finally {
                msgUnref(message)
            }

            if (reply == null || errorIsSet(error) != 0) {
                if (reply != null) msgUnref(reply)
                return@memScoped SystemTheme.UNKNOWN
            }

            try {
                val iter0 = allocArray<LongVar>(32)
                val iter1 = allocArray<LongVar>(32)
                val iter2 = allocArray<LongVar>(32)

                if (iterInit(reply, iter0) == 0) return@memScoped SystemTheme.UNKNOWN
                if (iterGetArgType(iter0) != DBUS_TYPE_VARIANT) return@memScoped SystemTheme.UNKNOWN

                iterRecurse(iter0, iter1)
                if (iterGetArgType(iter1) != DBUS_TYPE_VARIANT) return@memScoped SystemTheme.UNKNOWN

                iterRecurse(iter1, iter2)
                if (iterGetArgType(iter2) != DBUS_TYPE_UINT32) return@memScoped SystemTheme.UNKNOWN

                val colorScheme = alloc<UIntVar>()
                iterGetBasic(iter2, colorScheme.ptr)
                when (colorScheme.value) {
                    1u -> SystemTheme.DARK
                    2u -> SystemTheme.LIGHT
                    else -> SystemTheme.UNKNOWN
                }
            } finally {
                msgUnref(reply)
            }
        } finally {
            errorFree(error)
        }
    }
}

actual val currentSystemTheme: SystemTheme
    get() {
        val gtkTheme = getenv("GTK_THEME")?.toKString()
        if (!gtkTheme.isNullOrBlank()) {
            val lower = gtkTheme.lowercase()
            if (lower.endsWith(":dark") || lower.endsWith("-dark")) {
                return SystemTheme.DARK
            }
            if (lower.endsWith(":light") || lower.endsWith("-light")) {
                return SystemTheme.LIGHT
            }
        }
        return queryXdgPortalColorScheme()
    }
