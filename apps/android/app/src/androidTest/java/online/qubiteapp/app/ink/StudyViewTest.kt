package online.qubiteapp.app.ink

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Note
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.lesson.Lessons
import online.qubiteapp.app.ink.lesson.Sound
import online.qubiteapp.app.ink.lesson.Timeline
import online.qubiteapp.app.ink.lesson.TinyAsrNative
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Scheme
import online.qubiteapp.app.ink.screen.Graphs
import online.qubiteapp.app.ink.view.Crib
import online.qubiteapp.app.ink.view.PdfPages
import online.qubiteapp.app.ink.view.Schemes
import online.qubiteapp.app.ink.view.insertGraph
import online.qubiteapp.app.ink.view.insertScheme
import online.qubiteapp.app.ink.view.regraph
import online.qubiteapp.app.ink.view.writeByHand
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Учёба на листе: графики, схемы, шпаргалка, письмо почерком, урок и повтор. */
@RunWith(AndroidJUnit4::class)
class StudyViewTest : TabletTest() {
    private fun save(name: String, picture: Bitmap) = File(app.getExternalFilesDir("shots"), "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }

    /** Двигают число — это один шаг отмены, а график каждый раз новый. */
    @Test fun graphFollowsItsNumbers() = open(emptyList(), canvas = false) {
        val draft = Graphs.make(listOf(Graph.Curve("y = a*x^2 - 2", InkSettings.PALETTE[2]), Graph.Curve("y = 3*sin(x)", InkSettings.PALETTE[1])), from = -5.0, to = 5.0)
        assertEquals(listOf("a"), draft.params.map { it.name })
        on { it.view.insertGraph(draft.curves, draft.params, draft.span) }
        shot("s1-grafik")
        for (value in listOf(.5, .3, .2)) on { a -> val now = items.single() as Graph; a.view.regraph(now, now.with(params = now.params.map { it.copy(value = value) })) }
        assertEquals(.2, (items.single() as Graph).params[0].value, 0.0)
        shot("s2-grafik-chislo")
        on { it.doc.undo() }
        assertEquals("ползунок — один шаг", 1.0, (items.single() as Graph).params[0].value, 0.0)
        on { it.doc.undo() }
        assertTrue(items.isEmpty())
    }

    /** Ответ модели про схему становится ровными блоками вместо рукописи. */
    @Test fun diagramBecomesNeat() = open(listOf(stroke(circle(400f, 300f, 60f)), stroke(circle(400f, 600f, 60f))), canvas = false) {
        val data = JSONObject("""{"nodes":[{"id":"1","text":"Начало","shape":"round","box":[0.4,0.05,0.2,0.1]},{"id":"2","text":"Дано: m, v","shape":"rect","box":[0.38,0.3,0.22,0.1]},{"id":"3","text":"v > 0?","shape":"diamond","box":[0.41,0.55,0.2,0.14]},
            {"id":"4","text":"E = mv²/2","shape":"rect","box":[0.1,0.8,0.25,0.1]},{"id":"5","text":"E = 0","shape":"rect","box":[0.66,0.81,0.22,0.1]}],
            "edges":[{"from":"1","to":"2"},{"from":"2","to":"3"},{"from":"3","to":"4","text":"да"},{"from":"3","to":"5","text":"нет"}]}""")
        val scheme = checkNotNull(Schemes.read(data, Box(100f, 100f, 900f, 900f), 18f, 0))
        val blocks = Schemes.blocks(scheme)
        assertEquals("три блока — на одной оси", 1, blocks.take(3).map { Math.round(it.x) }.toSet().size)
        assertEquals("нижние — в ряд", 1, blocks.drop(3).map { Math.round(it.y) }.toSet().size)
        val ids = items.mapTo(HashSet()) { it.id }
        on { it.view.insertScheme(scheme, it.doc.pages[0], ids) }
        assertEquals(4, (items.single() as Scheme).links.size)
        shot("s3-shema")
        on { it.doc.undo() }
        assertEquals("рукопись вернулась", ids, items.mapTo(HashSet()) { it.id })
    }

    @Test fun cribFitsTheSheetAndTheTape() {
        val crib = Crib.read(JSONObject("""{"title":"Динамика","blocks":[{"head":"Законы Ньютона","lines":["1: нет сил — v постоянна","2: F = m·a — сила, Н","3: F₁ = −F₂"]},{"head":"Силы","lines":["Тяжесть: F = m·g","Упругость: F = k·Δx","Трение: F = μ·N","Архимеда: F = ρ·g·V"]},
            {"head":"Импульс","lines":["p = m·v, кг·м/с","Закон сохранения: сумма импульсов замкнутой системы не меняется со временем"]}]}"""))
        val again = Crib.parse(crib.text); assertEquals(crib.blocks.map { it.head to it.lines }, again.blocks.map { it.head to it.lines })
        for (form in Crib.Form.entries) { val picture = crib.picture(form); assertTrue("$form ${picture.width}×${picture.height}", picture.height > 200); save("s4-shpargalka-${form.name.lowercase()}", picture) }
        assertEquals("чековому принтеру — ровно 384 точки", 384, crib.picture(Crib.Form.Narrow).width)
        val pdf = crib.pdf(Crib.Form.Sheet, File(app.cacheDir, "crib.pdf")); assertTrue(pdf.length() > 1_000); pdf.delete()
        // Раздел длиннее колонки идёт дальше в следующую и на следующий лист, а не обрывается у края.
        val long = Crib("Все формулы", listOf(Crib.Block("Формулы", List(420) { "формула номер ${it + 1}" }), Crib.Block("Одной строкой", listOf(List(2_600) { "слово" }.joinToString(" ")))))
        val many = long.pdf(Crib.Form.Sheet, File(app.cacheDir, "crib-long.pdf")); PdfPages(many).use { assertTrue("листов ${it.count}", it.count >= 3); save("s4-shpargalka-dlinnaya", it.picture(1, 1_000)!!) }; many.delete()
        assertEquals("одинаковые разделы сливаются", 4, (crib + Crib("", listOf(Crib.Block("Силы", listOf("Трение: F = μ·N", "Лоренца: F = q·v·B")), Crib.Block("Работа", listOf("A = F·s"))))).blocks.size)
    }

    /** Почерк для проверки — контуры обычного шрифта: важно, как буквы встают на строки. */
    private fun letters(): Hand {
        val paint = Paint().apply { textSize = 56f }
        return Hand("абвгдеёжзийклмнопрстуфхцчшщъыьэюяАБВГДЕЖЗИКЛМНОПРСТУФХЦЧШЭЮЯ0123456789FUIRmavg".map { c ->
            val path = Path().also { paint.getTextPath(c.toString(), 0, 1, 0f, 0f, it) }; val strokes = ArrayList<InkStroke>(); val measure = PathMeasure(path, false)
            do {
                val n = (measure.length / 4).toInt().coerceAtLeast(2); val at = FloatArray(2)
                if (measure.length > 1) strokes += InkStroke(PenKind.Pen, 0, 3f, FloatArray(n * 4) { val i = it / 4; when (it % 4) { 0 -> { measure.getPosTan(measure.length * i / (n - 1), at, null); at[0] }; 1 -> at[1]; 2 -> .5f; else -> i * 6f } })
            } while (measure.nextContour())
            c to strokes
        }, emptyList())
    }

    /** Конспект почерком: строки по клеткам, следующий лист — сам, отмена — одним шагом. */
    @Test fun tabletWritesWithMyHand() = open(listOf(stroke(List(20) { (100f + it * 5) to 200f })), canvas = false) {
        val text = "# Закон Ома\nСила тока на участке цепи прямо пропорциональна напряжению и обратно пропорциональна сопротивлению.\nI = U/R\n- U — напряжение, В\n- R — сопротивление, Ом\n" + "Чем больше сопротивление, тем меньше ток при том же напряжении. ".repeat(24)
        on { it.view.writeByHand(Note.parse(text), letters(), Scribe.Look(15f, Manner.Even, size = 2f), 7) }
        until("планшет не дописал", 60_000) { on { !it.view.stage.busy && it.view.drawn && it.doc.pages.size > 1 } }
        assertTrue("написанное раньше на месте", items.first().bounds.cy in 195f..205f); assertTrue("под ним", items.drop(1).minOf { it.bounds.top } > 200f)
        shot("s5-pocherk")
        on { it.view.showPage(1) }; shot("s6-pocherk-list-2")
        val sheets = on { a -> a.doc.pages.map { it.items.size } }
        assertTrue("$sheets", sheets.all { it > 5 })
        on { it.doc.undo() }
        assertEquals("один шаг отмены", 1, on { a -> a.doc.pages.sumOf { it.items.size } })
    }

    /** Повтор: в середине видно только написанное к этому времени, после — всё. */
    @Test fun replayShowsHowItWasWritten() = open(List(6) { i -> stroke(List(40) { (100f + it * 6) to (150f + i * 60 + 12 * kotlin.math.sin(it / 3f)) }).at(Place(born = 1_000_000L + i * 60_000)) }) {
        val line = on { Timeline(it.doc.pages[0].items) }
        assertTrue("паузы сжаты: ${line.length}", line.length < 10_000)
        on { it.view.rewind(line, line.entries[3].from + 100) }
        shot("s7-povtor")
        on { it.view.rewind(line, 1_000_000L + 2 * 60_000, byClock = true) }
        on { it.view.rewind(null) }; val now = on { Timeline(it.doc.pages[0].items) }
        on { it.view.rewind(now, 1_000_000L + 2 * 60_000 + 5, byClock = true) }
        shot("s8-povtor-so-zvukom")
        on { it.view.rewind(null) }
        shot("s9-posle-povtora")
        assertEquals(6, items.size)
    }

    /** Запись урока: служба пишет звук, закладка на месте, файл читается, режется на куски и декодируется под TinyASR. */
    @Test fun lessonIsRecorded() = open(emptyList(), canvas = false) {
        assertTrue("нативная библиотека TinyASR не загрузилась", TinyAsrNative.available)
        assertTrue("версия TinyASR ${TinyAsrNative.nativeVersion()}", TinyAsrNative.nativeVersion() >= 10)
        for (one in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)) try { tools.uiAutomation.grantRuntimePermission(app.packageName, one) } catch (_: SecurityException) {}
        val id = on { it.doc.id }; val store = InkStore.of(app)
        LessonService.start(app, id)
        until("запись не началась: ${LessonService.problem.value}") { LessonService.recording.value?.notebook == id }
        pause(2_000); LessonService.mark(app); shot("s10-zapis"); pause(2_000)
        LessonService.stop(app)
        until("урок не сохранился: ${LessonService.problem.value}") { Lessons.all(store, id).isNotEmpty() }
        val lesson = Lessons.all(store, id).single()
        assertTrue("длина ${lesson.length}", lesson.length > 3_000); assertEquals(1, lesson.marks.size); assertTrue(lesson.marks[0].at in 1_500..lesson.length)
        val sound = checkNotNull(Lessons.sound(store, id, lesson)); assertTrue(sound.name in store[id]!!.newFiles || store[id]!!.created)
        val piece = File(app.cacheDir, "piece.m4a"); val length = Sound.copy(sound, piece, 1_000_000, 2_000_000)
        assertTrue("кусок $length мс", length in 800..1_100); piece.delete()
        var decoded = 0
        Sound.decodeTo16kFloat(sound) { pcm, _ -> decoded += pcm.size }
        assertTrue("декодировано мало отсчётов: $decoded", decoded > 32_000)
    }
}
