package online.qubiteapp.app

import java.io.IOException

private fun setting(name: String): String? = try {
    ProcessBuilder("getprop", "debug.qubite.$name").start().inputStream.bufferedReader().use { it.readText() }.trim().ifEmpty { null }
} catch (_: IOException) { null }

/**
 * Адрес Qubite. Отладочная сборка может смотреть на сервер рядом с эмулятором (`ci/server.sh`):
 * `adb shell setprop debug.qubite.site http://localhost:4180`. В обычной сборке адрес один и этого кода нет.
 */
val SITE: String = setting("site") ?: "https://app.qubiteapp.online"

/** Где список выпусков приложения. Отладочная сборка о новых версиях не спрашивает, пока не скажут (`debug.qubite.releases`). */
val RELEASES: String = setting("releases").orEmpty()

/** Ставить обновление через окно Android, как на Xiaomi: `adb shell setprop debug.qubite.installer window`. */
val BY_WINDOW: Boolean = setting("installer") == "window"
