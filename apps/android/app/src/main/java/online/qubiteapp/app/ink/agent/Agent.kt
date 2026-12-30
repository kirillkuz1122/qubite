package online.qubiteapp.app.ink.agent

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.math.Solve
import online.qubiteapp.app.ink.math.readable
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.screen.Graphs
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Think
import online.qubiteapp.app.ink.view.Cut
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.Mark
import online.qubiteapp.app.ink.view.Schemes
import online.qubiteapp.app.ink.view.free
import online.qubiteapp.app.ink.view.insertGraph
import online.qubiteapp.app.ink.view.insertScheme
import online.qubiteapp.app.ink.view.insertText
import online.qubiteapp.app.ink.view.mark
import online.qubiteapp.app.ink.view.number
import online.qubiteapp.app.ink.view.pictured
import online.qubiteapp.app.ink.view.sheetPicture
import online.qubiteapp.app.ink.view.writeByHand
import online.qubiteapp.app.ui.Mood
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Готовая просьба: имя — как `InkWant` на сервере. [whole] — про всю тетрадь, а не про то, что на экране. */
enum class Want(val key: String, val title: String, val whole: Boolean = false) {
    Talk("talk", ""), Solve("solve", "Реши"), Explain("explain", "Объясни"),
    Tell("tell", "О чём тетрадь", true), Quiz("quiz", "Спроси меня", true), Learn("learn", "Что выучить", true), Mistakes("mistakes", "Найди ошибки", true),
}

/** Сколько он думает перед ответом: имя — как `InkPace` на сервере. */
enum class Pace(val key: String, val title: String) { Auto("auto", "авто"), Now("now", "сразу"), Deep("deep", "глубоко") }

/**
 * Нейт — агент в тетради. Разговор один на тетрадь и живёт рядом с ней; пока он думает, можно писать дальше. Говорит он про
 * [cut] — обведённое, а если его нет, про открытый лист, и всегда знает словами всю тетрадь ([Notes]).
 */
@Stable
class Agent(private val context: Context, private val store: InkStore, private val doc: InkDocument, private val view: InkView, val settings: InkSettings, private val scope: CoroutineScope) {
    /** Сообщение в разговоре с главным агентом: ответ на [id] ждём после [seq]. */
    data class Ticket(val id: String, val seq: Long)
    /**
     * [errand] — что он передал главному агенту Qubite, [ticket] — принятое поручение, [done] — что тот ответил; пусто — ещё не ответил.
     * [did] — что сделал на листе.
     */
    data class Turn(val question: String, val answer: String, val errand: String = "", val done: String = "", val want: Want? = null, val ticket: Ticket? = null, val did: List<Done> = emptyList(), val key: UUID = UUID.randomUUID())

    val turns = mutableStateListOf<Turn>()
    /** О чём спросили сейчас; null — он свободен. */
    var asked by mutableStateOf<String?>(null); private set
    /** Что уже сказал: слова появляются по мере ответа. */
    var words by mutableStateOf(""); private set
    /** Чем занят, пока слов нет. */
    var doing by mutableStateOf(""); private set
    /** Что он сейчас делает на листе; null — ничего. Говорить с ним при этом можно. */
    var working by mutableStateOf<String?>(null); private set
    var problem by mutableStateOf<String?>(null); private set
    /** Обведённое, о котором говорят. */
    var cut by mutableStateOf<Cut?>(null)
    /** Человек пишет ему вопрос. */
    var heard by mutableStateOf(false)
    private var felt by mutableStateOf(Mood.Idle)
    /** Ответил, пока панель была закрыта. */
    var fresh by mutableStateOf(false)
    /** Он спрашивает, человек отвечает. */
    val quizzed get() = turns.indexOfLast { it.want == Want.Quiz }.let { it >= 0 && turns.drop(it + 1).all { turn -> turn.want == Want.Talk && turn.question != ENOUGH_ASKING } }
    val mood get() = when { asked != null -> if (words.isEmpty()) Mood.Think else Mood.Talk; heard -> Mood.Listen; working != null -> Mood.Think; else -> felt }
    /** График построен — под ним открывают ползунки. */
    var onGraph: () -> Unit = {}
    /** Взялся за лист: он должен быть виден. */
    var onWork: () -> Unit = {}
    /** Прописи пусты: писать нечем. */
    var onNoHand: (String) -> Unit = {}

    private val api = Api(context)
    private val artist = Artist(context, view, settings)
    private var job: Job? = null
    /** Дела на листе (активное и ждущие в очереди); отмена останавливает всю цепочку. */
    private val workChain = ArrayList<Job>()
    private var feeling: Job? = null
    private val file = File(checkNotNull(store.files(doc.id).parentFile), "talk.json")

    init { scope.launch {
        val old = withContext(Dispatchers.IO) { load() }; if (turns.isEmpty()) turns += old
        // Тетрадь закрыли, пока главный агент делал дело: ответ мог уже прийти.
        for (turn in turns.toList()) if (turn.errand.isNotEmpty() && turn.done.isEmpty()) {
            // Второй раз не посылаем: вдруг дошло, и дело станет двойным.
            if (turn.ticket != null) launch { pass(turn) } else turns[turns.indexOf(turn)] = turn.copy(done = "Не уверен, что поручение дошло: загляни в раздел «Агент».")
        }
    } }

    // ------------------------------------------------------------ разговор

    /** [what] — один ход: он сам решает, что показать. null — показывать нечего. */
    private fun turn(question: String, what: suspend () -> Turn?) {
        // Просят новое — прошлое он бросает на полуслове.
        val before = job
        job = scope.launch {
            before?.cancelAndJoin()
            asked = question; words = ""; doing = "Думаю"; problem = null; felt = Mood.Idle
            try { what()?.let(::add) }
            catch (error: CancellationException) { if (words.isNotBlank()) add(Turn(question, "$words…")); throw error }
            catch (error: ApiException) { problem = if (error.status == 401) "Войди в Qubite, чтобы поговорить со мной." else error.message; feel(Mood.Sad) }
            catch (error: IOException) { Log.i("QubiteAgent", "нет ответа", error); problem = "Нет связи с Qubite. Спроси ещё раз, когда появится сеть."; feel(Mood.Sad) }
            catch (error: JSONException) { Log.w("QubiteAgent", "ответ не понят", error); problem = "Ответ пришёл непонятный. Спроси ещё раз."; feel(Mood.Sad) }
            finally { asked = null; words = ""; doing = "" }
        }
    }
    private fun add(turn: Turn) { turns += turn; fresh = true; save() }
    /** Настроение держится недолго. */
    private fun feel(mood: Mood) { felt = mood; feeling?.cancel(); feeling = scope.launch { delay(FEEL_MS); felt = Mood.Idle } }
    /** Остановить ответ, а если он уже сказан — все активные и запланированные дела на листе. */
    fun stop() { if (asked != null) job?.cancel() else cancelWorks() }
    fun forget() { job?.cancel(); cancelWorks(); turns.clear(); problem = null; save() }
    private fun cancelWorks() { val all = workChain.toList(); workChain.clear(); for (one in all) one.cancel() }

    /** Прошлые реплики; служебные строки он видит, чтобы и дальше передавал поручения сам и помнил, что уже сделал. */
    private fun history() = JSONArray(turns.takeLast(8).map { turn ->
        val did = listOfNotNull(turn.errand.takeIf { it.isNotEmpty() }?.let { "@агент $it" }) + turn.did.filter { it.ok }.map { (it.order.told() + if (it.note.isEmpty()) "" else "\n(${it.note})").take(1_500) }
        JSONObject().put("question", turn.question.take(2_000)).put("answer", (listOf(turn.answer) + did).joinToString("\n").take(8_000))
    })

    /** Спросить словами или кнопкой. [deep] — подумать подольше. */
    fun ask(question: String, want: Want = Want.Talk, deep: Boolean = false) {
        // Вычисление считает сама программа, сразу и без сети. Но «4» в ответ на его вопрос — это ответ, а не пример.
        if (want == Want.Talk && !deep && !quizzed) Solve.line(question)?.let { add(Turn(question, it)); return }
        turn(question) {
            view.finish()
            val cut = cut; val open = view.openSheet
            val notes = Notes.of(context, store, doc.id, doc.pages.map { it.items }, doc.canvas, open, want.whole) { doing = it }
            val pace = if (deep) Pace.Deep else settings.pace
            doing = if (pace == Pace.Deep) "Думаю как следует, до двух минут" else "Думаю"
            // Черновое чтение обведённого: у него «+» и «·» различаются, даже когда на картинке они одинаковы.
            val said = cut?.let { withContext(Dispatchers.IO) { Think.said(context, it.strokes) } }.orEmpty()
            val ask = Ask(question, want, pace, if (said.isEmpty()) notes.text else "${notes.text}\n\n— Обведённое —\n$said", history(), cut)
            // Про всю тетрадь хватает слов; нечего прочитать — пусть посмотрит на лист.
            val talk = Talk(ask, cut?.picture ?: if (want.whole && notes.said > ENOUGH) null else view.sheetPicture()?.picture)
            val reply = muse(cut) { talk.reply() }; words = reply.text
            // Ответ остаётся в разговоре сразу; поручение ждёт своего ответа, а дела идут на листе — и всё это время можно спрашивать дальше.
            val turn = Turn(question, words.ifBlank { if (reply.errand.isEmpty() && reply.orders.isEmpty()) "Не знаю, что сказать. Спроси иначе." else "" }, reply.errand, want = want)
            add(turn)
            if (reply.errand.isNotEmpty()) scope.launch { pass(turn) }
            if (reply.orders.isNotEmpty()) work(turn.key, ask, talk, reply) else talk.close()
            null
        }
    }

    /** Вопрос, каким он остаётся на весь ответ, сколько бы кругов тот ни занял. */
    private class Ask(val question: String, val want: Want, val pace: Pace, val notes: String, val history: JSONArray, val cut: Cut?)
    private class Reply(val text: String, val errand: String, val orders: List<Order>)
    /** Круг ответа: что он сказал со служебными строками и что из этого вышло. */
    private class Step(val said: String, val got: String)

    /** Ответ потоком: сначала слова, а после них — программы рисунков. [steps] — он продолжает: это уже сделано. */
    private inner class Talk(ask: Ask, picture: Bitmap?, steps: List<Step> = emptyList()) {
        private val said = CompletableDeferred<JSONObject>()
        val code = Channel<Artist.Code>(Channel.UNLIMITED)
        // Не часть вопроса: слова сказаны, а рисунок ещё идёт.
        private val stream = scope.launch {
            try {
                val img = withContext(Dispatchers.Default) { picture?.let { InkSync.base64(InkSync.webp(it)) }.orEmpty() }
                fun payload(legacy: Boolean) = JSONObject().put("request_id", UUID.randomUUID().toString()).put("question", ask.question.take(2_000)).put("want", ask.want.key).put("cut", ask.cut != null && steps.isEmpty()).put("pace", ask.pace.key)
                    .put("notes", ask.notes).put("history", ask.history).put("image", img)
                    .apply { if (!legacy) { put("acts", !doc.closed); put("steps", JSONArray(steps.map { JSONObject().put("said", it.said.take(6_000)).put("got", it.got.take(4_000)) })) } }
                suspend fun run(legacy: Boolean) = api.stream("/api/v1/ink/talk", payload(legacy)) { name, data ->
                    if (isActive) when (name) {
                        // Продолжение дописывается к ответу целиком: пока он работает, человек мог спросить о другом.
                        "text" -> if (steps.isEmpty()) words += data.optString("t"); "think" -> if (steps.isEmpty()) doing = "Задача трудная, думаю дольше"; "done" -> said.complete(data)
                        "code" -> code.trySend(Artist.Code(data.optString("t"))); "drawn" -> code.trySend(Artist.Code("", end = true, error = data.text("error")))
                        "error" -> throw ApiException(200, data.optString("error"), data.optString("message"))
                    }
                }
                try {
                    run(legacy = false)
                } catch (error: ApiException) {
                    // Старый сервер с deny_unknown_fields не знает acts/steps — повторяем прежним запросом (10.9).
                    if ((error.status == 400 || error.status == 422) && steps.isEmpty() && words.isEmpty()) run(legacy = true) else throw error
                }
                throw IOException("поток оборвался")
            } catch (error: IOException) { said.completeExceptionally(error) } catch (error: JSONException) { said.completeExceptionally(error) } finally { code.close() }
        }
        suspend fun reply(): Reply {
            val data = try { said.await() } catch (error: CancellationException) { close(); throw error }
            // Сервер постарше отдаёт письмо отдельно.
            val sheet = data.text("to_sheet").takeIf { it.isNotEmpty() }?.let { Order(Order.Kind.Write, "", it) }
            return Reply(data.getString("text"), data.text("errand"), listOfNotNull(sheet) + data.optJSONArray("acts")?.objects().orEmpty().mapNotNull(Order::of))
        }
        fun close() = stream.cancel()
    }

    /**
     * Дела на листе по ответу [key], по очереди. Ему нужно продолжить — посчитал программой, хочет увидеть, что вышло, — спрашиваем ещё
     * раз, но не больше [ROUNDS]. Сколько бы кругов ни было, для человека это один шаг отмены.
     */
    private fun work(key: UUID, ask: Ask, first: Talk, reply: Reply) {
        val before = workChain.lastOrNull()
        lateinit var currentWork: Job
        currentWork = scope.launch(start = CoroutineStart.LAZY) {
            var talk = first; val stage = view.stage; var stopped = true; var started = false
            try {
                before?.join()
                started = true
                working = ""; onWork(); stage.open()
                try {
                    artist.begin(ask.cut); var now = reply; val steps = ArrayList<Step>()
                    while (true) {
                        val got = artist.work(now.orders, talk.code, turns.flatMap { it.did }, { working = listOf(it.kind.doing, if (it.kind.drawn) it.name else "").filter(String::isNotEmpty).joinToString(": ") }, { one -> keep(key) { it.copy(did = it.did + one) } })
                        talk.close()
                        if (!got.again || steps.size == ROUNDS || stage.unwanted) break
                        working = "Думаю дальше"
                        steps += Step((listOf(now.text) + now.orders.map(Order::told)).filter { it.isNotBlank() }.joinToString("\n"), got.told)
                        talk = Talk(ask, artist.home?.let(view::pictured)?.picture, steps); now = talk.reply()
                        if (now.text.isNotBlank()) keep(key) { it.copy(answer = listOf(it.answer, now.text).filter(String::isNotBlank).joinToString("\n\n")) }
                    }
                    stopped = false
                } catch (error: IOException) { stopped = false; broke(key, error) } catch (error: JSONException) { stopped = false; broke(key, error) }
                finally { if (stopped) stage.drop() else stage.end() }
                // Перо ещё доводит последние линии.
                while (stage.busy) delay(120)
                fresh = true; if (turns.firstOrNull { it.key == key }?.did.orEmpty().any { it.ok }) feel(Mood.Happy)
            } finally {
                talk.close()
                workChain.remove(currentWork)
                if (started && workChain.isEmpty()) working = null
            }
        }
        workChain += currentWork
        currentWork.start()
    }
    /** Продолжение оборвалось; начатое остаётся. */
    private fun broke(key: UUID, error: Exception) {
        Log.i("QubiteAgent", "не продолжил", error)
        keep(key) { it.copy(answer = "${it.answer}\n\nДальше не вышло: ${if (error is ApiException) error.message else if (error is IOException) "нет связи с Qubite" else "ответ пришёл непонятный"}.".trim()) }
    }
    private fun keep(key: UUID, change: (Turn) -> Turn) { val at = turns.indexOfFirst { it.key == key }; if (at >= 0) { turns[at] = change(turns[at]); save() } }

    /** Показать сделанное: лист подъезжает, место подсвечено. */
    fun show(one: Done) { one.box?.let { view.reveal(one.page, it) } }
    private fun JSONObject.text(name: String) = if (isNull(name)) "" else optString(name).trim()

    /** Больше не спрашивать: коротко, что он знает, а что повторить. */
    fun enough() = ask(ENOUGH_ASKING)

    /** Тот же вопрос, но с раздумьями. */
    fun deeper() { val last = turns.lastOrNull() ?: return; ask("Подумай глубже: ${last.question}", last.want ?: Want.Talk, deep = true) }

    /**
     * Поручение — главному агенту Qubite: дела, напоминания и память ведёт он, его действия видны в «Ленте» и откатываются. Пропала
     * связь, пока ждали, — спрашиваем дальше: дело он уже делает, второй раз просить не нужно.
     */
    private suspend fun pass(turn: Turn) {
        fun keep(change: (Turn) -> Turn) = keep(turn.key, change)
        val ticket = turn.ticket ?: try {
            withContext(Dispatchers.IO) { api.send("POST", "/api/v1/agent/chat", JSONObject().put("text", turn.errand.take(3_900))) }.let { Ticket(it.getString("id"), it.getLong("seq")) }
        } catch (error: ApiException) { keep { it.copy(done = "Агент Qubite не взял поручение: ${error.message}") }; return }
        catch (error: IOException) { keep { it.copy(done = "Не передал: нет связи с Qubite. Попроси ещё раз, когда появится сеть.") }; return }
        keep { it.copy(ticket = ticket) }
        var after = ticket.seq
        // Главный агент думает основательно и бывает занят: ждём до трёх минут.
        repeat(90) {
            delay(2_000)
            try {
                while (true) {
                    val news = withContext(Dispatchers.IO) { api.get("/api/v1/agent/chat?after=$after&limit=$PORTION") }.getJSONArray("messages").objects()
                    news.firstOrNull { it.optString("reply_to") == ticket.id }?.let { reply -> keep { it.copy(done = reply.getString("text")) }; fresh = true; return }
                    after = news.lastOrNull()?.getLong("seq") ?: break
                    if (news.size < PORTION) break
                }
            } catch (error: ApiException) { if (error.status == 401 || error.status == 403) { keep { it.copy(done = "Поручение принято, ответ будет в разделе «Агент».") }; return } }
            catch (error: IOException) { Log.i("QubiteAgent", "жду агента: ${error.message}") }
        }
        keep { it.copy(done = "Поручение принято, ответ будет в разделе «Агент».") }
    }

    /** Написать на листе его почерком, а пока прописей нет — печатными буквами. */
    fun write(text: String) {
        scope.launch {
            val hand = withContext(Dispatchers.IO) { MyHand.hand(context) }
            if (hand.size >= HAND) view.writeByHand(Note.parse(text), hand, settings.scribe, (System.nanoTime() % 100_000).toInt())
            else onNoHand(text)
        }
    }
    /** Напечатать на листе: под тем, о чём спрашивали. */
    fun print(text: String) {
        // Ограда кода на листе ни к чему: там остаётся только сама схема.
        val clean = readable(text.lines().filterNot { it.trimStart().startsWith("```") }.joinToString("\n"))
        cut?.let { view.insertText(it.page, it.area, clean) } ?: view.free()?.let { (page, under) -> view.insertText(page, under, clean) }
    }

    // ------------------------------------------------------------ задачи с местом на листе

    /** Обведённое, а если не обвели — лист целиком. */
    private fun about(): Cut? { view.finish(); return cut ?: view.sheetPicture() }

    private fun empty(question: String) = Turn(question, "Лист пока пустой. Напиши что-нибудь или открой другой лист.")

    /** Пока модель думает над местом [cut], стилус с мягкими волнами бродит над ним (10.7). */
    private suspend fun <T> muse(cut: Cut?, block: suspend () -> T): T {
        val show = cut != null && !view.stage.busy && !doc.closed
        if (show) { view.stage.open(); view.stage.aim(cut.page, cut.area) }
        return try { block() } finally { if (show) view.stage.drop() }
    }

    /** Одна подсказка: думать остаётся человеку. Прошлые подсказки модель видит и не повторяется. */
    fun hint() = turn(HINT) {
        val cut = about() ?: return@turn empty(HINT)
        val said = turns.takeLastWhile { it.question == HINT }.joinToString("\n") { it.answer }
        Turn(HINT, muse(cut) { Think.ask(context, "hint", listOf(cut.picture), if (said.isEmpty()) "" else "Уже подсказали:\n$said\nПодскажи следующее.", cut.strokes).text })
    }

    /** Модель читает условие и составляет план, считает программа — с единицами. */
    fun calc() = turn("Посчитай") {
        val cut = about() ?: return@turn empty("Посчитай")
        val reply = muse(cut) { Think.ask(context, "calc", listOf(cut.picture), draft = cut.strokes) }
        Turn("Посчитай", reply.data?.let { Solve.plan(it).text } ?: reply.text)
    }

    /** График обведённой формулы — рядом с ней. */
    fun graph() = turn("Построй график") {
        val cut = about() ?: return@turn empty("Построй график")
        doing = "Строю график"
        val draft = muse(cut) { Think.ask(context, "formula", listOf(cut.picture), draft = cut.strokes).data?.let(Graphs::read) }
        if (draft == null) Turn("Построй график", "Не нашёл здесь формулу, которую можно построить. Обведи её отдельно, без лишнего.")
        else { view.insertGraph(draft.curves, draft.params, draft.span, cut.area, cut.page); onGraph(); Turn("Построй график", "График построен рядом. Числа в нём можно двигать.") }
    }

    /** Нарисованная схема — ровными блоками вместо себя; старую вернёт «Отменить». */
    fun scheme() = turn("Схему начисто") {
        val cut = about() ?: return@turn empty("Схему начисто")
        doing = "Собираю схему"
        val scheme = muse(cut) { Think.ask(context, "diagram", listOf(cut.picture), draft = cut.strokes).data?.let { Schemes.read(it, cut.area, settings.textSize, InkStroke.INK_COLOR) } }
        if (scheme == null) Turn("Схему начисто", "Не увидел здесь блоков и стрелок. Обведи схему целиком.")
        else { view.insertScheme(scheme, cut.page, cut.ids); Turn("Схему начисто", "Готово. Блоки можно двигать и править; старую вернёт «Отменить».") }
    }

    /** Проверить по шагам: пометки ложатся на лист, здесь — итог. */
    fun check() = turn("Проверь") {
        val cut = about() ?: return@turn empty("Проверь")
        doing = "Проверяю по шагам"
        val reply = muse(cut) { Think.ask(context, "check", listOf(cut.picture), draft = cut.strokes) }
        val data = reply.data ?: return@turn Turn("Проверь", reply.text)
        val steps = data.optJSONArray("steps")?.objects().orEmpty()
        val marks = steps.mapNotNull { step -> step.optJSONArray("box")?.let { place(it, cut) }?.let { Mark(it, step.optBoolean("ok", true), step.optString("note")) } }
        if (marks.isNotEmpty()) view.mark(cut.page, marks)
        val wrong = steps.filter { !it.optBoolean("ok", true) }
        feel(if (wrong.isEmpty()) Mood.Happy else Mood.Sad)
        // Что именно не так — и здесь: не нужно искать пометку, и дальше можно спросить почему.
        val list = wrong.joinToString("\n") { "- ${it.optString("t")} — ${it.optString("note")}" }
        Turn("Проверь", listOf(data.optString("summary"), list, if (marks.isEmpty()) "" else "Пометки на листе, в слое «Проверка».").filter { it.isNotBlank() }.joinToString("\n\n"))
    }

    /** Чем это решение отличается от [first]: места — номерами на листе, здесь — что и почему. */
    fun compare(first: Cut) = turn("Сравни с первым решением") {
        val cut = about() ?: return@turn empty("Сравни с первым решением")
        val reply = Think.ask(context, "compare", listOf(first.picture, cut.picture))
        val data = reply.data ?: return@turn Turn("Сравни с первым решением", reply.text)
        val changes = data.optJSONArray("changes")?.objects().orEmpty()
        fun spots(key: String, on: Cut) = changes.mapIndexedNotNull { i, one -> one.optJSONArray(key)?.let { place(it, on) }?.let { Triple(it, i + 1, one.optString("kind")) } }
        view.number(first.page, spots("boxA", first), cut.page, spots("boxB", cut))
        val rows = changes.mapIndexed { i, one ->
            val word = when (one.optString("kind")) { "better" -> "лучше"; "worse" -> "хуже"; else -> "иначе" }
            "${i + 1}. ${one.optString("was").ifBlank { "не было" }} → ${one.optString("now").ifBlank { "убрано" }} — **$word**" + one.optString("why").let { if (it.isBlank()) "" else ": $it" }
        }
        Turn("Сравни с первым решением", listOf(rows.joinToString("\n"), data.optString("verdict"), if (rows.isEmpty()) "Различий не нашёл." else "Номера — на листе, в слое «Сравнение».").filter { it.isNotBlank() }.joinToString("\n\n"))
    }

    /** Рамка в долях картинки — место на листе. */
    private fun place(box: JSONArray, on: Cut): Box? {
        if (box.length() != 4) return null
        val x = box.getDouble(0).toFloat(); val y = box.getDouble(1).toFloat(); val a = on.area
        return Box(a.left + x * a.width, a.top + y * a.height, a.left + (x + box.getDouble(2).toFloat()) * a.width, a.top + (y + box.getDouble(3).toFloat()) * a.height)
    }

    // ------------------------------------------------------------ память

    private fun save() {
        val now = JSONArray(turns.takeLast(KEEP).map { JSONObject().put("q", it.question).put("a", it.answer).put("errand", it.errand).put("done", it.done).put("want", it.want?.key.orEmpty()).put("did", JSONArray(it.did.map(Done::toJson))).apply { it.ticket?.let { t -> put("ticket", t.id); put("seq", t.seq) } } }).toString()
        scope.launch(Dispatchers.IO) { synchronized(file) { try { file.parentFile?.mkdirs(); val temp = File(file.path + ".tmp"); temp.writeText(now); temp.renameTo(file) } catch (error: IOException) { Log.w("QubiteAgent", "разговор не сохранён", error) } } }
    }
    private fun load(): List<Turn> = try {
        if (!file.exists()) emptyList() else JSONArray(file.readText()).objects().map { one -> Turn(one.getString("q"), one.getString("a"), one.optString("errand"), one.optString("done"), Want.entries.firstOrNull { it.key == one.optString("want") }, one.optString("ticket").takeIf { it.isNotEmpty() }?.let { Ticket(it, one.optLong("seq")) }, one.optJSONArray("did")?.objects().orEmpty().mapNotNull(Done::of)) }
    } catch (error: IOException) { emptyList() } catch (error: JSONException) { emptyList() }

    private companion object {
        const val HINT = "Подсказка"
        const val ENOUGH_ASKING = "Хватит вопросов. Скажи, что я знаю, а что повторить"
        const val KEEP = 60
        /** Сколько раз он может продолжить один ответ. */
        const val ROUNDS = 4
        /** Столько сообщений главного агента за раз. */
        const val PORTION = 50
        /** Меньше стольких букв — писать его почерком нечем. */
        const val HAND = 15
        /** Меньше стольких знаков — в тетради ещё нечего читать. */
        const val ENOUGH = 40
        const val FEEL_MS = 4_000L
    }
}
