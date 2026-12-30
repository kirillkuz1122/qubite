package online.qubiteapp.app.dev

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.sync.InkSync
import org.json.JSONArray
import org.json.JSONObject

/** Что показывают программе. [ask] — просьба, [goal] — сколько раз. */
enum class Trial(val key: String, val title: String, val ask: String, val goal: Int) {
    Copy("copy", "Щипок — скопировать", "Сведите пальцы так, как забираете написанное с листа", 20),
    Paste("paste", "Обратный щипок — вставить", "Разведите пальцы так, как кладёте скопированное", 20),
    Four("four", "Четыре пальца — спрятать панели", "Коснитесь экрана четырьмя пальцами разом и отпустите", 15),
    Zoom("zoom", "Приблизить и отдалить", "Двумя пальцами, как на карте: то ближе, то дальше", 10),
    Other("other", "Листать, касаться, класть руку", "Листайте, касайтесь, кладите ладонь, как когда пишете", 15),
}

/** Записанный жест: [kind] — что хотел человек, [hint] — о чём просили, [said] — что понял лист. */
class Shot(val kind: String, val hint: String, val said: String, val gesture: Gesture) {
    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("hint", hint).put("said", said).put("pull", gesture.judge().toDouble()).put("frames", gesture.toJson())
}

/**
 * Записи жестов для разработки. Лежат файлами служебной тетради, поэтому сами уходят на сервер, когда есть сеть, и видны
 * только хозяину. Рисунков в них нет: одни касания.
 */
object GestureLog {
    const val TITLE = "Жесты для разработки"
    /** Растёт, когда записи легли на диск. */
    val saved = MutableStateFlow(0)
    private fun prefs(context: Context) = context.getSharedPreferences("gestures", Context.MODE_PRIVATE)
    fun id(context: Context) = UUID.nameUUIDFromBytes("qubite-gestures:${InkStore.account(context) ?: "local"}".toByteArray()).toString()
    /** Сколько таких уже записано на этом устройстве. */
    fun count(context: Context, kind: String) = prefs(context).getInt(kind, 0)

    fun save(app: QubiteApp, shots: List<Shot>) {
        if (shots.isEmpty()) return
        write(app, "gestures", { put("shots", JSONArray(shots.map { it.toJson() })) }) {
            val was = prefs(app); was.edit().apply { for ((kind, some) in shots.groupBy { it.kind }) putInt(kind, was.getInt(kind, 0) + some.size) }.apply()
        }
    }
    /** Журнал живого экрана касаний. Пара событий — просто заглянули. */
    fun keep(app: QubiteApp, log: TouchLog) {
        if (log.lines.size < 4) return
        write(app, "touches", { put("lines", JSONArray(log.lines.map { "${log.clock(it)} ${it.text}" })).put("most", log.most).put("together", log.together).put("took", log.taken ?: JSONObject.NULL).put("stolen", log.stolen) }) {}
    }

    private fun write(app: QubiteApp, kind: String, fill: JSONObject.() -> Unit, done: () -> Unit) {
        app.scope.launch(Dispatchers.IO) {
            val store = InkStore.of(app); val id = id(app); val screen = app.resources.displayMetrics
            val body = JSONObject().put("kind", kind).put("v", 1).put("app", BuildConfig.VERSION_NAME).put("device", Build.MODEL).put("android", Build.VERSION.SDK_INT).put("taken", System.currentTimeMillis())
                .put("density", screen.density.toDouble()).put("size", JSONArray(listOf(screen.widthPixels, screen.heightPixels))).apply(fill)
            try {
                store.create(TITLE, false, Paper.Blank, id)
                val name = "${UUID.randomUUID()}.json"; val folder = store.files(id).apply { mkdirs() }; val temp = File(folder, "$name.tmp")
                temp.writeText(body.toString())
                if (!temp.renameTo(File(folder, name))) throw IOException("файл не записан")
                store.update(id) { it.copy(newFiles = it.newFiles + name) }
                done(); saved.value++
                InkSync.poke(app, app.scope, wait = 0)
            } catch (error: IOException) { Log.w("QubiteLab", "жесты не записаны", error) }
        }
    }
}

/**
 * Пока человек рисует, запоминает касания тремя пальцами и больше — и то, что лист из них понял. Включается в меню для разработки:
 * где щипок не сработал, видно, почему.
 */
class GestureTape(private val app: QubiteApp, density: Float) {
    private val recorder = Recorder(density)
    private val shots = ArrayList<Shot>()
    private var said = ""

    fun hover(e: MotionEvent) = recorder.hover(e)
    /** Зовётся после того, как лист разобрал касание. */
    fun touch(e: MotionEvent) {
        val whole = recorder.touch(e) ?: return
        if (whole.most >= 3 || whole.stolen != null) shots += Shot("live", "", said.ifEmpty { "none" }, whole)
        said = ""
        if (shots.size >= BATCH) flush()
    }
    /** Лист понял жест: [what] — `copy`, `paste` или `four`. */
    fun said(what: String) { said = what }
    fun flush() { GestureLog.save(app, shots.toList()); shots.clear() }

    private companion object { const val BATCH = 25 }
}
