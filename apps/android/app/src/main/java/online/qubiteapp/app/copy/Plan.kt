package online.qubiteapp.app.copy

import kotlin.math.max
import kotlin.math.min

/** Файл телефона: [path] — от корня его памяти, `DCIM/Camera/IMG_1.jpg`; [time] — дата самого файла, мс. */
data class PhoneFile(val path: String, val size: Long, val time: Long) {
    val name get() = path.substringAfterLast('/')
    val folder get() = path.substringBeforeLast('/', "")
    /** Папка верхнего уровня, где он лежит; у файлов прямо в памяти — пусто. */
    val top get() = topOf(path)
}

fun topOf(path: String) = path.substringBefore('/', "")

/** Что копия телефона решает сама, без Android: что брать, какими кусками слать и как об этом сказать. Проверяется обычными тестами. */
object Plan {
    /** Внутренние папки программ Android не показывает никому. */
    private val CLOSED = setOf("Android/data", "Android/obb", "MIUI/debug_log")
    private val JUNK = setOf("cache", "lost.dir")
    private val HALF = setOf("crdownload", "part", "partial", "tmp")
    private val LITTER = setOf("Thumbs.db", "desktop.ini")

    /** Копировать незачем: с точки начинаются корзины и миниатюры, а ещё кэш и недокачанное. [path] — внутри одной памяти. */
    fun needless(path: String, folder: Boolean): Boolean {
        val name = path.substringAfterLast('/')
        if (name.startsWith('.')) return true
        return if (folder) path in CLOSED || name.lowercase() in JUNK else name in LITTER || name.substringAfterLast('.', "").lowercase() in HALF
    }

    /** Как назвать папку верхнего уровня: свои у Android — по-русски, остальные — как есть. */
    fun title(top: String): String = TITLES[top] ?: top.ifEmpty { "Файлы без папки" }
    private val TITLES = linkedMapOf(
        "DCIM" to "Камера", "Pictures" to "Картинки и снимки экрана", "Movies" to "Видео", "Download" to "Загрузки", "Documents" to "Документы",
        "Recordings" to "Записи", "Music" to "Музыка", "Audiobooks" to "Аудиокниги", "Podcasts" to "Подкасты", "Android" to "Медиа из программ",
        "Ringtones" to "Мелодии звонка", "Notifications" to "Звуки уведомлений", "Alarms" to "Звуки будильника",
    )
    /** Привычное — сверху, дальше по величине. */
    fun arrange(tops: List<Top>): List<Top> = tops.sortedWith(compareBy<Top> { TITLES.keys.indexOf(it.name).let { i -> if (i in 0..5) i else 6 } }.thenByDescending { it.size })
}

/** Папка верхнего уровня: сколько в ней файлов и байтов, и сколько уже скопировано. */
data class Top(val name: String, val count: Int, val size: Long, val done: Int, val doneSize: Long)

/** Сколько слать за раз. Кусок ушёл быстро — следующий вдвое больше, долго — вдвое меньше: на слабой сети обрыв теряет мало. */
class Pace {
    @Volatile var size = MB; private set
    fun sent(bytes: Int, ms: Long) { if (ms > SLOW_MS) slower() else if (bytes >= size && ms < QUICK_MS) size = min(size * 2, MOST) }
    fun slower() { size = max(size / 2, LEAST) }
    companion object { private const val MB = 1024 * 1024; private const val MOST = 8 * MB; private const val LEAST = MB / 4; private const val QUICK_MS = 4_000L; private const val SLOW_MS = 12_000L }
}

/** Скорость за последние полминуты: по ней видно, сколько осталось. */
class Meter {
    private val parts = ArrayDeque<Pair<Long, Long>>()
    @Synchronized fun add(bytes: Long, now: Long) { parts += now to bytes; trim(now) }
    /** Байтов в секунду; 0 — ещё рано судить. */
    @Synchronized fun speed(now: Long): Long {
        trim(now)
        val since = now - (parts.firstOrNull()?.first ?: return 0)
        return if (since < 2_000) 0 else parts.sumOf { it.second } * 1_000 / since
    }
    private fun trim(now: Long) { while (parts.isNotEmpty() && now - parts.first().first > WINDOW_MS) parts.removeFirst() }
    private companion object { const val WINDOW_MS = 30_000L }
}

/** Числа и размеры словами, как на сайте. */
object Words {
    private val UNITS = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    /** «512 Б», «1,4 МБ», «12 ГБ»: до десяти — с десятыми, дальше целое (`sizeText` на сайте). */
    fun size(bytes: Long): String {
        var value = bytes.coerceAtLeast(0).toDouble(); var unit = 0
        while (value >= 1024 && unit < UNITS.lastIndex) { value /= 1024; unit++ }
        val tenths = Math.round(value * 10)
        return (if (unit > 0 && value < 9.95 && tenths % 10 != 0L) "${tenths / 10},${tenths % 10}" else "${Math.round(value)}") + " " + UNITS[unit]
    }
    /** «12 480»: пробел между тысячами не переносится. */
    fun number(n: Int): String = n.toString().reversed().chunked(3).joinToString("\u00A0").reversed()
    fun plural(n: Int, one: String, few: String, many: String): String = when { n % 100 in 11..14 -> many; n % 10 == 1 -> one; n % 10 in 2..4 -> few; else -> many }
    fun files(n: Int): String = "${number(n)}\u00A0${plural(n, "файл", "файла", "файлов")}"
    /** Сколько ещё копировать; null — пока не понять. */
    fun left(bytes: Long, speed: Long): String? {
        if (speed <= 0 || bytes <= 0) return null
        val minutes = ((bytes / speed + 59) / 60).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val hours = (minutes + 30) / 60
        return when { minutes <= 1 -> "меньше минуты"; minutes < 60 -> "около $minutes ${plural(minutes, "минуты", "минут", "минут")}"; else -> "около $hours ${plural(hours, "часа", "часов", "часов")}" }
    }
}
