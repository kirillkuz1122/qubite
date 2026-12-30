package online.qubiteapp.app.copy

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.objects
import online.qubiteapp.app.ink.sync.Api
import online.qubiteapp.app.ink.sync.ApiException
import org.json.JSONException
import org.json.JSONObject

/** Что человек решил про копию: включена ли, что не брать, когда можно. */
class CopySettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("copy", Context.MODE_PRIVATE)
    /** Копировать само, когда появилось новое. */
    var auto: Boolean get() = prefs.getBoolean("auto", false); set(v) = prefs.edit { putBoolean("auto", v) }
    /** И по мобильной сети. */
    var mobile: Boolean get() = prefs.getBoolean("mobile", false); set(v) = prefs.edit { putBoolean("mobile", v) }
    var contacts: Boolean get() = prefs.getBoolean("contacts", false); set(v) = prefs.edit { putBoolean("contacts", v) }
    var charging: Boolean get() = prefs.getBoolean("charging", false); set(v) = prefs.edit { putBoolean("charging", v) }
    /** Папки верхнего уровня, которые не нужны. Новая папка копируется, пока её не выключили. */
    var skip: Set<String> get() = prefs.getStringSet("skip", emptySet()).orEmpty().toSet(); set(v) = prefs.edit { putStringSet("skip", v) }
    /** Когда всё было скопировано до конца; 0 — ещё ни разу. */
    var last: Long get() = prefs.getLong("last", 0); set(v) = prefs.edit { putLong("last", v) }
    /** Когда напоминали, что копия стоит. */
    var told: Long get() = prefs.getLong("told", 0); set(v) = prefs.edit { putLong("told", v) }
}

/** Копия телефона на Диске: обойти файлы и отнести те, которых там ещё нет. В обратную сторону ничего не удаляет. */
object Copier {
    enum class Step { Idle, Looking, Copying, Returning }
    /** Почему стоит: само не пройдёт, пока человек не вмешается ([wait] = false), или пройдёт, когда вернётся сеть. */
    enum class Stop(val say: String, val wait: Boolean = false) {
        SignedOut("Войдите в Qubite, и копия продолжится"), NoAccess("Android ещё не дал доступ к файлам"), NoDrive("«Диск» этому аккаунту не открыт"),
        Full("На Диске кончилось место"), Deleted("Папку с копией удалили с Диска"), Offline("Нет связи с Диском. Продолжу сам", wait = true),
    }
    /**
     * [kept] — байтов в готовых файлах, [going] — ушло у тех, что идут сейчас, [fresh] — скопировано за этот раз, [speed] — байтов
     * в секунду, [now] — какой файл идёт. [note] — чем кончился путь обратно, в телефон.
     */
    data class State(
        val step: Step = Step.Idle, val stop: Stop? = null, val count: Int = 0, val all: Int = 0, val kept: Long = 0, val going: Long = 0, val allSize: Long = 0,
        val failed: Int = 0, val fresh: Int = 0, val speed: Long = 0, val now: String? = null, val note: String? = null,
    ) {
        val size get() = kept + going
        val part get() = if (allSize > 0) (size.toDouble() / allSize).toFloat().coerceIn(0f, 1f) else if (all > 0) count.toFloat() / all else 0f
        val full get() = all > 0 && failed == 0 && count >= all
    }

    private const val TAG = "QubiteCopy"
    private const val ITEMS = "/api/v1/drive/items"
    private const val HOME = "Телефоны"
    /** Два файла сразу: пока сервер проверяет один, идёт другой. */
    private const val HANDS = 2
    private val REFUSED = setOf(400, 409, 413, 422)
    private const val OFTEN_MS = 400L
    /** В книге: отпечаток отправленных контактов и их файл на Диске. */
    private const val CONTACTS = "contacts"
    private const val CONTACTS_ITEM = "contacts-item"
    /** Каждый такой по счёту раз числа пересчитываются по книге: человек мог включить или выключить папку. */
    private const val RECOUNT = 10

    private val lock = Mutex()
    private val current = MutableStateFlow(State())
    val state: StateFlow<State> = current
    private val folders = MutableStateFlow<List<Top>?>(null)
    /** Папки телефона и сколько в них скопировано; null — ещё не смотрели. */
    val tops: StateFlow<List<Top>?> = folders
    @Volatile private var contactsError: String? = null

    private fun ledger(context: Context): Ledger? = Api(context).account?.let { Ledger.of(context, it) }
    fun failed(context: Context): List<Ledger.Failed> {
        val base = ledger(context)?.failed(CopySettings(context).skip).orEmpty()
        return contactsError?.let { base + Ledger.Failed(Contacts.NAME, it) } ?: base
    }
    /** Папка этого телефона на Диске, если копия уже начиналась. */
    fun folder(context: Context): String? = ledger(context)?.get(Ledger.ROOT)

    /** Коротко для сайта: `DeviceState['copy']` из apps/web/src/app/android.ts и `PhotoCopyState` из apps/web/src/app/photos/backup.ts. */
    fun brief(context: Context): JSONObject = current.value.let { now ->
        val settings = CopySettings(context)
        JSONObject().put("going", now.step == Step.Copying || now.step == Step.Returning).put("part", now.part.toDouble()).put("stop", now.stop?.say ?: JSONObject.NULL)
            .put("last", settings.last).put("auto", settings.auto).put("allowed", Phone.allowed(context)).put("mobile", settings.mobile)
            .put("wait", now.stop?.wait == true).put("failed", now.failed).put("fresh", now.fresh)
    }

    /** Посмотреть, что есть в телефоне, ничего не отправляя. */
    suspend fun look(context: Context) { if (lock.tryLock()) try { withContext(Dispatchers.IO) { ledger(context)?.let { look(context, it) } } } finally { settle(); lock.unlock() } }

    private suspend fun look(context: Context, ledger: Ledger) {
        if (!Phone.allowed(context)) return
        current.update { it.copy(step = Step.Looking) }
        val job = currentCoroutineContext(); val memories = Phone.memories(context)
        ledger.look { put -> Phone.walk(memories) { job.ensureActive(); put(it) } }
        count(context, ledger)
    }
    /** Пересчитать, сколько всего и сколько уже там. */
    private fun count(context: Context, ledger: Ledger) {
        val all = ledger.tops(); val skip = CopySettings(context).skip; val mine = all.filter { it.name !in skip }; val failed = ledger.failed(skip).size + if (contactsError != null) 1 else 0
        folders.value = Plan.arrange(all)
        current.update { it.copy(count = mine.sumOf(Top::done), all = mine.sumOf(Top::count), kept = mine.sumOf(Top::doneSize), allSize = mine.sumOf(Top::size), failed = failed) }
    }
    /** Папку включили или выключили. */
    suspend fun recount(context: Context) = withContext(Dispatchers.IO) { if (current.value.step != Step.Looking) ledger(context)?.let { count(context, it) } }
    private fun settle() = current.update { it.copy(step = Step.Idle, speed = 0, going = 0, now = null) }
    /** Android остановил работу сам: вернётся сеть — продолжит. */
    fun paused() = current.update { it.copy(stop = Stop.Offline) }

    /** Папку на Диске удалили, а человек хочет копировать заново. */
    suspend fun again(context: Context) = withContext(Dispatchers.IO) { ledger(context)?.forget(); current.update { it.copy(stop = null) }; recount(context) }

    /**
     * Скопировать всё новое. true — больше делать нечего (или без человека не обойтись), false — вернуться позже. [asked] — человек
     * нажал сам: дождаться, пока отпустит тот, кто копирует в фоне.
     */
    suspend fun run(context: Context, asked: Boolean): Boolean {
        if (asked) lock.lock() else if (!lock.tryLock()) return true
        val settings = CopySettings(context)
        try {
            val stop = withContext(Dispatchers.IO) { work(context, settings) }
            current.update { it.copy(stop = stop) }
            if (stop == null && current.value.failed == 0 && current.value.count >= current.value.all) settings.last = System.currentTimeMillis()
            return stop?.wait != true
        } finally { settle(); lock.unlock() }
    }

    /** Телефоны, чьи копии лежат на Диске: номер папки и имя. */
    suspend fun phones(context: Context): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        try {
            val api = Api(context); fun folders(parent: String?) = children(api, parent).filter { it.getString("kind") == "folder" }
            fun isHome(name: String) = name == HOME || (name.startsWith("$HOME (") && name.endsWith(")") && name.substring(HOME.length + 2, name.length - 1).toIntOrNull() != null)
            val seen = LinkedHashSet<String>()
            val listed = buildList {
                for (home in folders(null).filter { isHome(it.getString("name")) }) {
                    for (child in folders(home.getString("id"))) {
                        val id = child.getString("id")
                        if (seen.add(id)) add(id to child.getString("name"))
                    }
                }
            }
            // Если папку этого телефона переложили или переименовали «Телефоны», всё равно показываем её в списке возврата.
            val savedId = api.account?.let { Ledger.of(context, it)[Ledger.ROOT] }
            if (savedId == null || savedId in seen) return@withContext listed
            val own = try {
                api.get("$ITEMS/$savedId").getJSONObject("item").takeIf { it.getString("kind") == "folder" && it.isNull("trashed_at") }
                    ?.let { savedId to it.getString("name") }
            } catch (_: IOException) { null }
            if (own != null) listOf(own) + listed else listed
        } catch (_: IOException) { emptyList() }
    }

    /** Вернуть в телефон то, что есть в копии [folder], а в нём нет. Ответ — как у [run]. */
    suspend fun bring(context: Context, folder: String): Boolean {
        lock.lock()
        try {
            val stop = withContext(Dispatchers.IO) { attempt(context) { api, ledger -> back(context, api, ledger, folder) } }
            current.update { it.copy(stop = stop) }
            return stop?.wait != true
        } finally { settle(); lock.unlock() }
    }
    private suspend fun back(context: Context, api: Api, ledger: Ledger, folder: String) = coroutineScope {
        current.update { it.copy(step = Step.Returning, count = 0, all = 0, kept = 0, allSize = 0, failed = 0) }
        val bringer = Bringer(context, api, ledger); val own = folder == ledger[Ledger.ROOT]; val left = ArrayDeque(bringer.missing(folder)); val meter = Meter(); val moving = ConcurrentHashMap<String, Long>()
        current.update { it.copy(all = left.size, allSize = left.sumOf { leaf -> leaf.file.size }) }
        val told = launch { moving.tell(meter) {} }
        coroutineScope { repeat(HANDS) { launch { while (true) {
            val leaf = synchronized(left) { left.removeFirstOrNull() } ?: break; val path = leaf.file.path
            val came = try { bringer.bring(leaf, own) { moving.moved(path, it, meter) } } finally { moving -= path }
            current.update { if (came) it.copy(count = it.count + 1, fresh = it.fresh + 1, kept = it.kept + leaf.file.size) else it.copy(failed = it.failed + 1) }
        } } } }
        told.cancel()
        current.update { it.copy(note = if (it.all == 0) "Возвращать нечего: всё уже в телефоне" else "Вернулось в телефон: ${Words.files(it.fresh)}" + if (it.failed > 0) ", не вышло: ${Words.number(it.failed)}" else "") }
    }

    // Сколько уже ушло у файлов, которые идут прямо сейчас.
    private fun ConcurrentHashMap<String, Long>.moved(path: String, at: Long, meter: Meter) { val before = put(path, at) ?: 0; if (at > before) meter.add(at - before, SystemClock.elapsedRealtime()) }
    private suspend fun ConcurrentHashMap<String, Long>.tell(meter: Meter, each: (Int) -> Unit) {
        var turn = 0
        while (true) { delay(OFTEN_MS); each(++turn); current.update { it.copy(going = values.sum(), speed = meter.speed(SystemClock.elapsedRealtime()), now = keys.firstOrNull()) } }
    }

    private suspend fun work(context: Context, settings: CopySettings): Stop? = attempt(context) { api, ledger ->
        look(context, ledger)
        carry(context, api, ledger, root(context, api, ledger), settings)
    }
    /** Общее для пути туда и обратно: можно ли начать и почему остановились. */
    private suspend fun attempt(context: Context, action: suspend (Api, Ledger) -> Unit): Stop? {
        // Книга — того же человека, от чьего имени идут запросы, даже если посередине вошёл другой.
        val api = Api(context); val ledger = api.account?.let { Ledger.of(context, it) }
        if (!api.signedIn || ledger == null) return Stop.SignedOut
        if (!Phone.allowed(context)) return Stop.NoAccess
        current.update { it.copy(stop = null, note = null, fresh = 0) }
        return try { action(api, ledger); null } catch (error: Halt) { error.stop }
        catch (error: ApiException) { Log.w(TAG, "сервер: ${error.status} ${error.code}"); why(error) }
        catch (error: IOException) { currentCoroutineContext().ensureActive(); Log.i(TAG, "нет связи: ${error.message}"); Stop.Offline }
        catch (error: JSONException) { Log.w(TAG, "ответ не понят", error); Stop.Offline }
        finally { count(context, ledger) }
    }

    private class Halt(val stop: Stop) : Exception()
    private fun why(error: ApiException) = when (error.status) { 401 -> Stop.SignedOut; 403 -> Stop.NoDrive; 507 -> Stop.Full; else -> Stop.Offline }

    /** Папка этого телефона: `Телефоны/имя`. Помним её номер, поэтому на Диске её можно переименовать и переложить. */
    private fun root(context: Context, api: Api, ledger: Ledger): String {
        ledger[Ledger.ROOT]?.let { id ->
            val alive = try { api.get("$ITEMS/$id").getJSONObject("item").isNull("trashed_at") } catch (error: ApiException) { if (error.status == 404) false else throw error }
            if (!alive) throw Halt(Stop.Deleted)
            return id
        }
        fun folder(base: String, parent: String?, reuse: Boolean): String {
            for (attempt in 1..20) {
                val candidate = if (attempt == 1) base else "$base ($attempt)"
                try {
                    return api.send("POST", "/api/v1/drive/folders", JSONObject().put("name", candidate).put("parent_id", parent ?: JSONObject.NULL)).getString("id")
                } catch (error: ApiException) {
                    // Для общей «Телефоны» переиспользуем папку; для конкретного устройства заводим отдельную, чтобы два телефона с одинаковой моделью не затирали друг друга.
                    if (error.status != 409) throw error
                    if (reuse) children(api, parent).firstOrNull { it.getString("kind") == "folder" && it.getString("name") == candidate }?.let { return it.getString("id") }
                }
            }
            throw Halt(Stop.Offline)
        }
        return folder(Phone.name(context), folder(HOME, null, reuse = true), reuse = false).also { ledger[Ledger.ROOT] = it }
    }

    /** Всё, что лежит в папке Диска. */
    fun children(api: Api, parent: String?): Sequence<JSONObject> = sequence {
        var skip = 0L
        while (true) {
            val page = api.get("$ITEMS?skip=$skip" + if (parent != null) "&parent=$parent" else "")
            yieldAll(page.getJSONArray("items").objects())
            if (page.isNull("next")) break
            skip = page.getLong("next")
        }
    }

    private suspend fun carry(context: Context, api: Api, ledger: Ledger, root: String, settings: CopySettings) = coroutineScope {
        val memories = Phone.memories(context); val courier = Courier(api, Pace()); val meter = Meter()
        // Взятые, но не доделанные: каждый файл — один раз за заход, поменявшийся по дороге подождёт следующего.
        val aside = HashSet<String>(); val queue = ArrayDeque<Ledger.Row>()
        val moving = ConcurrentHashMap<String, Long>()
        fun take(): Ledger.Row? = synchronized(queue) {
            while (true) {
                val skip = settings.skip
                if (queue.isEmpty()) ledger.next(skip, aside.size + 200).filterTo(queue) { it.file.path !in aside }
                val row = queue.removeFirstOrNull() ?: break
                if (row.file.top !in skip) { aside += row.file.path; return@synchronized row }
            }
            null
        }
        fun settled(file: PhoneFile, item: String?, why: String?) {
            if (item != null) ledger.done(file, item) else ledger.failed(file, why.orEmpty())
            synchronized(queue) { aside -= file.path }
            moving -= file.path
            current.update { if (item != null) it.copy(count = it.count + 1, fresh = it.fresh + 1, kept = it.kept + file.size, going = moving.values.sum()) else it.copy(failed = it.failed + 1, going = moving.values.sum()) }
        }
        current.update { it.copy(step = Step.Copying) }
        val told = launch { moving.tell(meter) { turn -> if (turn % RECOUNT == 0) count(context, ledger) } }
        coroutineScope { repeat(HANDS) { launch { while (true) {
            val row = take() ?: break; val file = row.file; val path = file.path; val from = Phone.file(memories, path)
            moving[path] = 0
            try {
                val end = courier.carry(from, row, root, { ledger.started(file, it) }) { moving.moved(path, it, meter) }
                when (end) { is Courier.Ending.Done -> settled(file, end.item, null); is Courier.Ending.Failed -> settled(file, null, end.why); Courier.Ending.Later -> {} }
            } catch (error: ApiException) {
                // Не понравился один файл — остальные ни при чём; нет места или входа — останавливаемся все.
                if (error.status == 404) { root(context, api, ledger); ledger.started(file, null) }
                else if (error.status in REFUSED) settled(file, null, error.message) else throw error
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                // Связь ни при чём, если файл пропал или телефон не даёт его прочитать.
                if (Phone.same(from, file)) if (readable(from)) throw error else settled(file, null, "Телефон не даёт прочитать файл")
            } finally { moving -= path }
        } } } }
        contactsError = null
        if (settings.contacts && Contacts.allowed(context)) contacts(context, ledger, courier, root)
        told.cancel()
    }
    /** Контакты — отдельным файлом рядом с папками; не поменялись — не отправляем. */
    private suspend fun contacts(context: Context, ledger: Ledger, courier: Courier, root: String) {
        contactsError = null
        val file = File(context.cacheDir, "copy/${Contacts.NAME}")
        try {
            if (!Contacts.write(context, file)) return
            val print = Courier.hash(file); if (ledger[CONTACTS] == print) return
            val end = courier.carry(file, Ledger.Row(Phone.of(file, Contacts.NAME), ledger[CONTACTS_ITEM], null), root, {}, {})
            when (end) {
                is Courier.Ending.Done -> { ledger[CONTACTS_ITEM] = end.item; ledger[CONTACTS] = print; contactsError = null }
                is Courier.Ending.Failed -> contactsError = end.why
                Courier.Ending.Later -> {}
            }
        } finally { file.delete() }
    }
    private fun readable(file: File) = try { file.inputStream().use { it.read() }; true } catch (_: IOException) { false }
}
