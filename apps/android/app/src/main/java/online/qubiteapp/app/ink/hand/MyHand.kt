package online.qubiteapp.app.ink.hand

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Process
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.view.PagePainter

/**
 * Почерк человека: прописи ([Copybook]), буквы, выученные на его конспектах ([Bank]), и исправления, которые он сделал, когда его
 * прочитали неверно. По ним планшет и читает его руку, и пишет ею сам ([Hand]).
 */
object MyHand {
    /** Одна тетрадь прописей на аккаунт: на всех планшетах она одна и та же. */
    private fun id(context: Context) = UUID.nameUUIDFromBytes("qubite-hand:${InkStore.account(context) ?: "local"}".toByteArray()).toString()

    fun book(context: Context): Notebook? = InkStore.of(context)[id(context)]?.takeIf { !it.deleted }

    /** Прописи; если их ещё нет — завести. */
    fun openBook(context: Context): String {
        val store = InkStore.of(context); val id = id(context)
        book(context)?.let { return it.id }
        val pages = List(Copybook.count) { PageInfo.blank(it + 1.0, Paper.Blank) }
        store.adopt(Notebook(id, Copybook.TITLE, false, System.currentTimeMillis(), pages))
        pages.forEachIndexed { i, page -> store.save(id, page.id, Content(style = PageStyle(template = Copybook.PREFIX + i))) }
        return id
    }

    private class Cache(val stamp: String, val hand: Hand) { val reader by lazy { Reader(hand) }; @Volatile var sums: Sums? = null }
    @Volatile private var cache: Cache? = null
    private var bank: Pair<String, Bank>? = null
    /** Буквы, выученные на конспектах этого аккаунта. */
    @Synchronized private fun bank(context: Context): Bank {
        val who = InkStore.account(context) ?: "local"
        bank?.let { (owner, bank) -> if (owner == who) return bank }
        return Bank(File(folder(context), "letters.qhnd")).also { bank = who to it }
    }

    /** Читает примеры — по его цифрам и знакам. */
    fun sums(context: Context): Sums = sums(context, read(context))
    private fun sums(context: Context, from: Cache) = from.sums ?: Sums(from.hand, common(context)).also { from.sums = it }
    /** То же, не дожидаясь только что выученных букв: пример ждать не может. */
    fun sumsNow(context: Context): Sums = cache?.let { sums(context, it) } ?: sums(context)

    /** Прописи режутся на буквы доли секунды, но не на главном потоке. */
    @Synchronized private fun read(context: Context): Cache {
        val book = book(context); val fixes = fixes(context)
        val bank = bank(context)
        val stamp = book?.let { b -> b.id + b.pages.joinToString { "${it.id}:${it.edits}" } }.orEmpty() + fixes.joinToString { it.first.name } + bank.stamp
        cache?.let { if (it.stamp == stamp) return it }
        val cells = ArrayList<Pair<Char, List<InkStroke>>>(); val rows = ArrayList<Pair<String, List<InkStroke>>>()
        val store = InkStore.of(context)
        for (page in book?.pages.orEmpty()) {
            val content = store.content(checkNotNull(book).id, page.id) ?: continue
            val sheet = Copybook.sheet(content.style.template)
            if (sheet < 0) continue
            // Порядок письма важен: по нему буквы и узнаются.
            for ((cell, strokes) in Copybook.written(sheet, content.items.filterIsInstance<InkStroke>().filter { !it.shape }.sortedBy { it.place.born }))
                if (cell.line) rows += cell.text to strokes else cells += cell.text.single() to strokes.map { it.turned(Turn.move(0f, -cell.base)) }
        }
        // Исправленное прочитано верно — это такая же строка его рукой.
        for ((_, fix) in fixes) if (Handwriting.lines(fix.second).size == 1) rows += fix
        return Cache(stamp, Hand(cells, rows, bank.pieces)).also { cache = it }
    }

    fun hand(context: Context): Hand = read(context).hand
    /** Сколько разных знаков уже знает. */
    fun known(context: Context) = hand(context).size

    /** Черновое чтение по его же буквам, строка за строкой; пусто — прописей мало или написанное на них не похоже. */
    fun draft(context: Context, strokes: List<InkStroke>): String {
        val letters = read(context).reader; val sums = sums(context)
        return Handwriting.lines(strokes.filter { !it.shape && it.count > 1 }).mapNotNull { draft(it, letters, sums) }.joinToString("\n")
    }

    // ------------------------------------------------------------ учёба на конспектах

    /** Учёба и сверка букв никуда не торопятся: перу они мешать не должны. */
    val shade: CoroutineDispatcher = Executors.newSingleThreadExecutor { work -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); work.run() }, "qubite-hand") }.asCoroutineDispatcher()
    /** Ответа на «=» ждут, глядя на лист: этому — обычный поток, а не самый медленный, где учатся буквам. */
    val swift: CoroutineDispatcher = Executors.newSingleThreadExecutor { work -> Thread(work, "qubite-sums") }.asCoroutineDispatcher()
    @Volatile private var common: Map<Char, List<Shape>>? = null
    private fun common(context: Context) = common ?: context.assets.open("letters.bin").use { Common.read(it.readBytes()) }.also { common = it }

    /** Строка годится для учёбы: её писал сам человек, пером. */
    fun own(strokes: List<InkStroke>) = strokes.isNotEmpty() && strokes.all { it.place.by == By.Hand && Handwriting.reads(it) }

    /** Прочитанные строки — урок: буквы, в которых нет сомнений ([Study]), становятся его пробами. Сколько узнали нового. */
    suspend fun study(context: Context, rows: List<Pair<String, List<InkStroke>>>): Int = withContext(shade) {
        val fit = rows.filter { (text, strokes) -> text.length in 3..160 && own(strokes) }
        if (fit.isEmpty() || !InkSettings.of(context).learns) return@withContext 0
        val hand = hand(context); val people = common(context)
        bank(context).add(fit.flatMap { (text, strokes) -> Study.learn(text, strokes, hand, people) }).also { if (it > 0) Log.i("QubiteHand", "выучено букв: $it") }
    }

    /** Что уже знает: [letters] — русских строчных из 33, [signs] — разных знаков, [learned] — букв взято из конспектов. */
    class Knows(val letters: Int, val signs: Int, val learned: Int)
    fun knows(context: Context): Knows { val hand = hand(context); return Knows(ALPHABET.count { hand[it].isNotEmpty() }, hand.size, bank(context).pieces.size) }
    /** Забыть выученное на конспектах; прописи остаются. */
    fun forget(context: Context) = bank(context).forget()
    const val ALPHABET = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя"

    @Volatile private var model: Hand? = null
    /** Чьей рукой написаны картинки обучения: его, если букв уже хватает, иначе образцом из того же набора, что и [Common]. */
    fun sample(context: Context): Hand {
        val own = hand(context)
        if ((ALPHABET + "0123456789").all { own.find(it) != null }) return own
        return model ?: Hand(Bank.unpack(context.assets.open("sample.qhnd").use { it.readBytes() })).also { model = it }
    }

    // ------------------------------------------------------------ исправления

    private const val FIXES = 12
    private fun folder(context: Context) = File(File(context.filesDir, "hand"), InkStore.account(context) ?: "local")

    /** Прочитали неверно, человек поправил: запомнить, как он это пишет. */
    fun learn(context: Context, strokes: List<InkStroke>, text: String) {
        if (strokes.isEmpty() || text.isBlank() || text.length > 80) return
        try {
            val dir = folder(context).apply { mkdirs() }
            val name = System.currentTimeMillis().toString()
            File(dir, "$name.qink").writeBytes(InkCodec.encode(Content(strokes)))
            File(dir, "$name.txt").writeText(text.trim())
            dir.listFiles { f -> f.extension == "txt" }.orEmpty().sortedBy { it.name }.dropLast(FIXES).forEach { it.delete(); File(dir, it.nameWithoutExtension + ".qink").delete() }
        } catch (_: IOException) {}
    }

    private fun fixes(context: Context): List<Pair<File, Pair<String, List<InkStroke>>>> = folder(context).listFiles { f -> f.extension == "txt" }.orEmpty().sortedBy { it.name }.mapNotNull { file ->
        try { file to (file.readText() to InkCodec.decode(File(file.parentFile, file.nameWithoutExtension + ".qink").readBytes()).items.filterIsInstance<InkStroke>()) } catch (_: IOException) { null }
    }

    /** Написанное — картинкой для чтения: чёрным по белому, с полями, не мельче разборчивого. */
    fun picture(strokes: List<InkStroke>, height: Int = 420): Bitmap? {
        val area = strokes.box()?.grown(18f) ?: return null
        val k = minOf(3f, height / area.height, 2_000f / area.width)
        val bitmap = Bitmap.createBitmap((area.width * k).toInt().coerceAtLeast(1), (area.height * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE); scale(k, k); translate(-area.left, -area.top) }
        val painter = PagePainter()
        for (s in strokes) painter.draw(canvas, if (s.color == InkStroke.INK_COLOR) s else s.painted(InkStroke.INK_COLOR), k, false)
        return bitmap
    }

    /** Рамка строки с запасом: по ней поиск показывает место. */
    fun around(strokes: List<InkStroke>): Box? = strokes.box()
}
