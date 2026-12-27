package online.qubiteapp.app

import java.io.IOException

/**
 * Адрес Qubite. Отладочная сборка может смотреть на сервер рядом с эмулятором (`ci/server.sh`):
 * `adb shell setprop debug.qubite.site http://localhost:4180`. В обычной сборке адрес один и этого кода нет.
 */
val SITE: String = try {
    ProcessBuilder("getprop", "debug.qubite.site").start().inputStream.bufferedReader().use { it.readText() }.trim().ifEmpty { null }
} catch (_: IOException) { null } ?: "https://app.qubiteapp.online"
