package org.jetbrains.skiko

import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.windows.ERROR_SUCCESS
import platform.windows.HKEY_CURRENT_USER
import platform.windows.RRF_RT_REG_DWORD
import platform.windows.RegGetValueW

actual val currentSystemTheme: SystemTheme
    get() = memScoped {
        val value = alloc<UIntVar>()
        val valueSize = alloc<UIntVar>()
        valueSize.value = sizeOf<UIntVar>().toUInt()
        val status = RegGetValueW(
            HKEY_CURRENT_USER,
            "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
            "AppsUseLightTheme",
            RRF_RT_REG_DWORD.toUInt(),
            null,
            value.ptr,
            valueSize.ptr,
        )
        if (status == ERROR_SUCCESS) {
            if (value.value == 0u) SystemTheme.DARK else SystemTheme.LIGHT
        } else {
            SystemTheme.UNKNOWN
        }
    }
