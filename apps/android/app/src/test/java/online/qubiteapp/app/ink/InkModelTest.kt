package online.qubiteapp.app.ink

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import online.qubiteapp.app.ink.engine.LeanLog
import online.qubiteapp.app.ink.engine.leanAt
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.Box
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Card
import online.qubiteapp.app.ink.model.Content
import online.qubiteapp.app.ink.model.Foreign
import online.qubiteapp.app.ink.model.Frame
import online.qubiteapp.app.ink.model.Gone
import online.qubiteapp.app.ink.model.InkCodec
import online.qubiteapp.app.ink.model.InkGeometry
import online.qubiteapp.app.ink.model.InkMerge
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.Layer
import online.qubiteapp.app.ink.model.Mate
import online.qubiteapp.app.ink.model.Notebook
import online.qubiteapp.app.ink.model.PageInfo
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Picture
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Table
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.screen.talks
import online.qubiteapp.app.ink.screen.whenWas
import online.qubiteapp.app.ink.sync.Comment
import online.qubiteapp.app.ink.sync.LiveNote
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InkModelTest {
    private fun line(vararg xy: Float, size: Float = 2f, place: Place = Place()) = InkStroke(PenKind.Pen, 0, size, FloatArray(xy.size / 2 * 4) {
        val i = it / 4
        when (it % 4) { 0 -> xy[i * 2]; 1 -> xy[i * 2 + 1]; 2 -> .5f; else -> i * 4f }
    }, place = place)
    private val square = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)

    @Test fun pageSurvivesSaving() {
        val top = Layer(7, "Пометки", visible = false, opacity = .5f, locked = true)
        val group = UUID.randomUUID()
        val written = line(-12.5f, 3.03f, 900.1f, 1400f, 12f, -7f, place = Place(7, group, true, 1_798_300_000_123, By.Machine))
        val items = listOf(
            InkStroke(PenKind.Fountain, 0x66FFE163, 24f, written.points, place = written.place, opacity = .4f, raw = floatArrayOf(-12f, 3f, 901f, 1399f, 13f, -8f), zoom = 1.7f),
            InkStroke(PenKind.Highlighter, 0x66FFE163, 24f, floatArrayOf(1f, 2f, 1f, 0f), shape = true),
            Area(0xFF2E93D1.toInt(), .6f, listOf(square, floatArrayOf(20f, 20f, 40f, 20f, 40f, 40f))),
        )
        val back = InkCodec.decode(InkCodec.encode(Content(items, Layer.START + top)))
        assertEquals(items.map { it.id }, back.items.map { it.id })
        assertEquals(Layer.START + top, back.layers)
        val first = back.items[0] as InkStroke
        assertEquals(written.place, first.place)
        assertEquals(PenKind.Fountain, first.pen)
        assertTrue(abs(first.opacity - .4f) < .01f && first.zoom == 1.7f && !first.shape)
        assertArrayEquals(written.points, first.points, .02f)
        assertArrayEquals((items[0] as InkStroke).raw, first.raw, .02f)
        assertTrue((back.items[1] as InkStroke).shape)
        assertArrayEquals(square, (back.items[2] as Area).rings[0], .02f)
        assertTrue(InkCodec.decode(InkCodec.encode(Content())).items.isEmpty())
    }

    /** Лист, сохранённый приложением 0.1: версия 1 без слоёв и вида предметов. */
    @Test fun oldPagesOpen() {
        val id = UUID.randomUUID(); val bytes = ByteArrayOutputStream()
        bytes.write("QINK".toByteArray()); bytes.write(1)
        DataOutputStream(GZIPOutputStream(bytes)).use { out ->
            out.writeByte(1)
            out.writeLong(id.mostSignificantBits); out.writeLong(id.leastSignificantBits)
            out.writeByte(PenKind.Pencil.code); out.writeByte(0); out.writeInt(0); out.writeFloat(4f)
            out.writeByte(2)
            // Две точки: (1, 2) и (3, 2) — разницами в 1/32, зигзагом.
            for ((dx, dy) in listOf(32 to 64, 64 to 0)) { for (v in listOf(dx, dy)) { val z = v * 2; if (z >= 128) { out.writeByte(z and 127 or 128); out.writeByte(z shr 7) } else out.writeByte(z) }; out.writeByte(128); out.writeByte(5) }
        }
        val page = InkCodec.decode(bytes.toByteArray())
        val stroke = page.items.single() as InkStroke
        assertEquals(id, stroke.id); assertEquals(Layer.START, page.layers); assertNull(stroke.raw)
        assertEquals(listOf(1f, 2f, 3f, 2f), listOf(stroke.x(0), stroke.y(0), stroke.x(1), stroke.y(1)))
    }

    /** Предмет из будущей версии не показываем, но и не теряем. */
    @Test fun unknownItemsAreKept() {
        val real = InkCodec.encode(Content(listOf(Area(1, 1f, listOf(square)))))
        val area = InkCodec.decode(real).items.single()
        val body = ByteArrayOutputStream().also { out -> DataOutputStream(out).run { writeLong(area.id.mostSignificantBits); writeLong(area.id.leastSignificantBits); writeByte(0); writeInt(0); writeLong(5); writeByte(77) } }.toByteArray()
        val page = InkCodec.decode(InkCodec.encode(Content(listOf(Foreign(200, body, area.id, Place(born = 5)), line(0f, 0f, 1f, 1f)))))
        val kept = page.items[0] as Foreign
        assertEquals(200, kept.type); assertArrayEquals(body, kept.bytes); assertEquals(area.id, kept.id)
        assertTrue(page.items[1] is InkStroke)
    }

    @Test fun framedThingsAndPaperSurviveSaving() {
        val style = PageStyle(step = 47.6f, margin = 120f, tint = 0xF7EFD9, template = "hand:2")
        val items = listOf(TextBox("# Тема\n**важно** «кавычки»", 18f, 0, Frame(100f, 50f, 300f, 40f, .5f), center = true, place = Place(born = 7)),
            Picture("0190a000-0000-7000-8000-000000000001.jpg", Frame(10f, 20f, 200f, 100f), Box(.1f, 0f, .9f, 1f)))
        val back = InkCodec.decode(InkCodec.encode(Content(items, style = style)))
        assertEquals(style, back.style)
        val text = back.items[0] as TextBox; val picture = back.items[1] as Picture
        assertEquals(listOf(items[0].id, items[1].id), back.items.map { it.id })
        assertEquals("# Тема\n**важно** «кавычки»", text.text); assertTrue(text.center); assertEquals(7L, text.place.born)
        assertEquals(.5f, text.frame.angle, .0001f); assertEquals(.9f, picture.crop.right, .0001f)
        // Картинка — под чернилами, даже если вставлена позже.
        assertEquals(listOf(picture, text), Content(listOf(text, picture)).order.single().second)
    }

    @Test fun tablesCardsAndTapesSurviveSaving() {
        val table = Table(listOf(listOf("Сила", "Н"), listOf("", "a|b\n\"c\"")), listOf(.7f, .3f), listOf(.4f, .6f), 18f, 0xFF112233.toInt(), true, Frame(1f, 2f, 300f, 90f, .1f))
        val card = Card("https://example.org/?q=1", "Название", "example.org", "0190a000-0000-7000-8000-000000000002.jpg", true, Frame(0f, 0f, 520f, 130f))
        val tape = Tape(0xFFE7B96A.toInt(), true, Frame(5f, 6f, 200f, 40f))
        val back = InkCodec.decode(InkCodec.encode(Content(listOf(table, card, tape)))).items
        (back[0] as Table).let { assertEquals(table.cells, it.cells); assertEquals(table.widths, it.widths); assertEquals(table.heights, it.heights); assertTrue(it.head); assertEquals(.1f, it.frame.angle, .0001f) }
        (back[1] as Card).let { assertEquals(card.url, it.url); assertTrue(it.film); assertEquals(listOf(card.picture), it.files) }
        (back[2] as Tape).let { assertTrue(it.open); assertEquals(tape.color, it.color) }
        // Лента — поверх чернил, даже если наклеена раньше; таблица — под ними.
        val ink = line(0f, 0f, 10f, 0f)
        assertEquals(listOf(card, table, ink, tape), Content(listOf(tape, ink, table, card)).order.single().second)
        assertEquals("кегль растёт вместе с таблицей", 36f, table.turned(Turn.around(0f, 0f, 2f)).size, .01f)
    }

    @Test fun notebookRemembersFolderAndTrash() {
        val page = PageInfo.blank(1.0, Paper.Lines, 705f, 1000f)
        val book = Notebook("0190a000-0000-7000-8000-000000000001", "Физика", false, 5, listOf(page), created = true, placeWaiting = true, folder = "9 класс", trashed = 77, trash = listOf(Gone(page.copy(id = "x", pdfPage = 3), 42)), access = Access.Comment, seen = 9)
        assertEquals(book, Notebook.fromJson(org.json.JSONObject(book.toJson().toString())))
        assertTrue(!book.shown && book.waiting)
        // Файл прошлой версии: папок и корзины ещё не было.
        val old = org.json.JSONObject(Notebook("a", "Б", true, 1, listOf(page), created = true).toJson().toString()).apply { for (key in listOf("placeWaiting", "folder", "trashed", "trash")) remove(key); put("titleWaiting", true) }
        Notebook.fromJson(old).let { assertTrue(it.placeWaiting && it.shown); assertEquals("", it.folder) }
    }

    @Test fun framesTurnAroundTheirCenter() {
        val frame = Frame(50f, 50f, 100f, 20f)
        val up = frame.turned(Turn.around(50f, 50f, 1f, PI.toFloat() / 2))
        assertEquals(listOf(40f, 0f, 60f, 100f), up.box.let { listOf(it.left, it.top, it.right, it.bottom) }.map { Math.round(it).toFloat() })
        assertTrue(up.contains(50f, 5f) && !up.contains(5f, 50f))
        val (u, v) = up.inside(50f, 0f)
        assertEquals(0f, u, .001f); assertEquals(.5f, v, .001f)
        // Текст стал выше — левый верхний угол на месте и в повёрнутой рамке.
        val taller = up.resized(100f, 60f)
        val corner = taller.inside(60f, 0f)
        assertEquals(0f, corner.first, .001f); assertEquals(0f, corner.second, .001f)
    }

    @Test fun copybookKnowsWhatIsWhere() {
        for (sheet in 0 until Copybook.count) {
            val cells = Copybook.cells(sheet)
            assertTrue(cells.all { it.box.right <= 1000f && it.box.bottom <= 1414f })
            for (i in cells.indices) for (j in 0 until i) assertFalse("клетки не пересекаются", cells[i].box.grown(-1f).touches(cells[j].box))
        }
        assertTrue("ёЁдД".all { letter -> (0 until Copybook.count).any { sheet -> Copybook.cells(sheet).any { it.text == letter.toString() } } })
        val d = Copybook.cells(0).first { it.text == "д" }
        val written = Copybook.written(0, listOf(line(d.box.cx - 10, d.box.cy, d.box.cx + 10, d.box.cy + 5), line(-50f, -50f, -40f, -40f)))
        assertEquals(listOf("д"), written.keys.map { it.text })
        assertEquals(2, Copybook.sheet("hand:2")); assertEquals(-1, Copybook.sheet("0190.png"))
    }

    @Test fun damagedPageIsRefused() {
        assertThrows(IOException::class.java) { InkCodec.decode("не страница".toByteArray()) }
        val good = InkCodec.encode(Content(listOf(line(0f, 0f, 10f, 10f))))
        assertThrows(IOException::class.java) { InkCodec.decode(good.copyOf(good.size / 2)) }
        assertThrows(IOException::class.java) { InkCodec.decode(good.also { it[4] = 9 }) }
    }

    @Test fun editsFromTwoTabletsMeet() {
        val common = line(0f, 0f, 1f, 1f); val erasedHere = line(1f, 0f, 1f, 1f); val erasedThere = line(2f, 0f, 1f, 1f)
        val theirs = Layer(9, "Чужой слой"); val empty = Layer(10, "Пустой")
        val mine = line(3f, 0f, 1f, 1f); val other = line(4f, 0f, 1f, 1f, place = Place(9))
        val base = setOf(common.id, erasedHere.id, erasedThere.id)
        val merged = InkMerge.merge(base, Content(listOf(common, erasedThere, mine)), Content(listOf(common, erasedHere, other), Layer.START + theirs + empty))
        assertEquals(listOf(common, mine, other), merged.items)
        assertEquals(Layer.START + theirs, merged.layers)
        // Слои и бумагу здесь не трогали — берём те, что на сервере: сосед мог их поменять.
        val renamed = listOf(Layer(Layer.FIRST, "Чертёж"), theirs); val lined = PageStyle(step = 30f)
        val same = InkMerge.merge(base, Content(listOf(common, mine)), Content(listOf(common), renamed, lined), ours = false)
        assertEquals(renamed, same.layers); assertEquals(lined, same.style); assertEquals(listOf(common, mine), same.items)
    }

    @Test fun undoKeepsWhatTheOtherPersonDrew() {
        val a = line(0f, 0f, 10f, 0f); val b = line(0f, 9f, 10f, 9f); val c = line(0f, 20f, 10f, 20f)
        val mine = line(5f, 5f, 6f, 6f); val theirs = line(50f, 50f, 60f, 60f)
        val was = Content(listOf(a, b, c)); val now = Content(listOf(a, c, mine))
        // Пока я стирал одно и рисовал другое, рядом нарисовали своё и стёрли «a».
        val together = Content(listOf(c, mine, theirs))
        val undone = InkMerge.replay(together, now, was)
        assertEquals("стёртое мной вернулось на своё место, стёртое другим — нет", listOf(b, c, theirs).map { it.id }, undone.items.map { it.id })
        assertEquals(listOf(c, theirs, mine).map { it.id }.toSet(), InkMerge.replay(undone, was, now).items.map { it.id }.toSet())
        // Рядом ничего не меняли — возвращается ровно то, что было.
        assertTrue(InkMerge.replay(now, now, was) === was)
    }

    @Test fun liveNoteCrossesTheWire() {
        val drawn = line(1f, 2f, 30f, 40f, place = Place(born = 1_798_300_000_123)); val gone = UUID.randomUUID()
        val back = checkNotNull(LiveNote.decode(JSONObject(checkNotNull(LiveNote("p1", listOf(drawn), setOf(gone), "Аня").encode()))))
        assertEquals("p1", back.page); assertEquals("Аня", back.who); assertEquals(setOf(gone), back.gone)
        assertEquals(drawn.id, back.added.single().id); assertEquals(drawn.place, back.added.single().place)
        assertNull("мусор — не повод падать", LiveNote.decode(JSONObject("""{"type":"ink","page":"p","add":"!!!"}""")))
        assertNull(LiveNote.decode(JSONObject("""{"type":"ink"}""")))
        // Огромная правка сразу не пересылается: придёт обычным обменом.
        val random = kotlin.random.Random(1)
        assertNull(LiveNote("p1", List(60) { line(*FloatArray(4_000) { random.nextFloat() * 1000 }) }, emptySet(), "").encode())
    }

    @Test fun commentsAreGroupedAndDated() {
        fun one(id: String, parent: String?) = Comment(id, "p", parent, 0f, 0f, "Аня", false, "текст", 0, false)
        val talks = talks(listOf(one("1", null), one("2", null), one("3", "1"), one("4", "1")))
        assertEquals(listOf("1" to listOf("3", "4"), "2" to emptyList()), talks.map { it.head.id to it.replies.map { r -> r.id } })
        val zone = ZoneId.of("Asia/Yekaterinburg"); val today = LocalDate.of(2026, 12, 27)
        fun at(text: String) = whenWas(OffsetDateTime.parse(text).toInstant().toEpochMilli(), today, zone)
        assertEquals("сегодня в 1:05", at("2026-12-26T20:05:00Z"))
        assertEquals("вчера в 23:59", at("2026-12-26T18:59:00Z"))
        assertEquals("1 декабря, 15:00", at("2026-12-01T10:00:00Z"))
    }

    @Test fun qubiteCardsStayThemselves() {
        val mate = Mate(Mate.Kind.Task, "01900000-0000-7000-8000-0000000000a3", "me", date = "2027-01-15", time = "16:00")
        val card = Card("https://q.test/planner?task=1", "Решить № 5", "Сила", "", false, Frame(200f, 50f, 400f, 80f), Place(1), mate = mate)
        val link = Card("https://ya.ru", "Яндекс", "ya.ru", "", false, Frame(200f, 250f, 400f, 80f), Place(1))
        val back = InkCodec.decode(InkCodec.encode(Content(listOf(card, link)))).items.map { it as Card }
        assertEquals(listOf(mate, null), back.map { it.mate }); assertEquals(card.id, back[0].id)
        assertEquals("копия — про то же дело", mate, (card.moved(10f, 0f) as Card).mate)
        // Узнала новое — но для отмены и слияния это прежний предмет.
        val news = back[0].known("Решить № 5 и № 7", "", mate.copy(done = true), back[0].frame)
        assertEquals(card.id, news.id); assertEquals(card.place, news.place); assertTrue(news.mate!!.done)
        assertEquals(1, InkMerge.merge(setOf(card.id), Content(listOf(news)), Content(listOf(card))).items.size)
        assertNull("вид из новой версии — просто ссылка", Mate.of(mate.toJson().put("kind", "music.album")))
    }

    @Test fun qubiteCardsSayTheMainThing() {
        val today = LocalDate.of(2026, 12, 27)
        fun line(mate: Mate, note: String = "") = mate.line(note, today)
        val task = Mate(Mate.Kind.Task, "1", "me"); val project = Mate(Mate.Kind.Project, "1", "me")
        assertEquals("Без срока", line(task)); assertEquals("Пн, 28 дек", line(task.copy(date = "2026-12-28")))
        assertEquals("Пт, 15 янв 2027, 16:00 · Сила", line(task.copy(date = "2027-01-15", time = "16:00"), "Сила"))
        assertEquals("Сделано", line(task.copy(date = "2026-12-28", done = true)))
        assertEquals("Дел пока нет", line(project)); assertEquals("3 из 21 дела", line(project.copy(count = 21, ready = 3))); assertEquals("3 из 11 дел", line(project.copy(count = 11, ready = 3)))
        assertEquals("Листов: 5", line(Mate(Mate.Kind.Ink, "1", "me", count = 5))); assertEquals("Удалено в Qubite", line(task.copy(gone = true)))
        assertTrue(task.copy(date = "2026-12-26").late(today)); assertFalse(task.copy(date = "2026-12-27").late(today)); assertFalse(task.copy(date = "2026-12-26", done = true).late(today))
        assertEquals("/planner?task=1", task.path); assertEquals("/docs/1", Mate(Mate.Kind.Doc, "1", "me").path)
    }

    @Test fun layersDecideWhatIsSeenAndFree() {
        val low = Layer.FIRST; val hidden = Layer(1, "Скрытый", visible = false); val stuck = Layer(2, "Закреплён", locked = true)
        val ink = line(0f, 0f, 1f, 1f); val fill = Area(1, 1f, listOf(square)); val marker = InkStroke(PenKind.Highlighter, 1, 20f, ink.points)
        val unseen = line(0f, 0f, 1f, 1f, place = Place(1)); val above = line(0f, 0f, 1f, 1f, place = Place(2)); val lost = line(0f, 0f, 1f, 1f, place = Place(99))
        val page = Content(listOf(ink, marker, fill, unseen, above, lost), Layer.START + hidden + stuck)
        // Заливка под маркером, маркер под чернилами; рисунок с пропавшего слоя — на первом.
        assertEquals(listOf(low to listOf(fill, marker, ink, lost), 2 to listOf(above)), page.order.map { (layer, items) -> layer.id to items })
        assertTrue(page.free(ink) && page.free(lost))
        assertFalse(page.free(unseen) || page.free(above) || page.free(ink.at(Place(locked = true))))
    }

    @Test fun eraserCutsTheMiddle() {
        val pieces = InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 5f)!!
        assertEquals(2, pieces.size)
        assertTrue(pieces[0].bounds.right < 50f && pieces[1].bounds.left > 50f)
        assertNull(InkGeometry.cut(line(0f, 0f, 100f, 0f), 50f, 30f, 60f, 30f, 5f))
        assertTrue(InkGeometry.hit(line(0f, 0f, 100f, 0f), 50f, -20f, 50f, 20f, 1f))
        val ring = Area(1, 1f, listOf(square, floatArrayOf(40f, 40f, 60f, 40f, 60f, 60f, 40f, 60f)))
        assertTrue(InkGeometry.hit(ring, 10f, 10f, 10f, 10f, 1f)); assertFalse(InkGeometry.hit(ring, 50f, 50f, 50f, 50f, 1f))
    }

    @Test fun lassoTakesWhatIsMostlyInside() {
        val inside = line(10f, 10f, 40f, 40f); val outside = line(90f, 90f, 200f, 200f); val across = line(30f, 30f, 300f, 30f)
        val loop = floatArrayOf(0f, 0f, 60f, 0f, 60f, 60f, 0f, 60f)
        assertEquals(listOf(inside), InkGeometry.inside(listOf(inside, outside, across), loop))
        assertEquals(1, InkGeometry.inside(listOf(Area(1, 1f, listOf(floatArrayOf(5f, 5f, 50f, 5f, 50f, 50f)))), loop).size)
    }

    @Test fun turningKeepsShapeAndSmoothing() {
        val turned = InkStroke(PenKind.Pen, 0, 2f, line(10f, 0f, 20f, 0f).points, raw = floatArrayOf(10f, 1f, 20f, 1f), zoom = 1.5f).turned(Turn.around(10f, 0f, 2f, PI.toFloat() / 2))
        assertArrayEquals(floatArrayOf(10f, 0f, 10f, 20f), turned.outline(), .001f)
        assertArrayEquals(floatArrayOf(8f, 0f, 8f, 20f), turned.raw, .001f)
        assertEquals(4f, turned.size, .001f)
        // Рука двигалась на столько же dp, поэтому сглаживание после увеличения не меняется.
        assertEquals(.75f, turned.zoom, .001f)
        val both = Turn.move(5f, 5f) * Turn.around(0f, 0f, 2f)
        assertEquals(25f, both.x(10f, 10f), .001f)
    }

    /** Наклон карандаша привязан ко времени: хранится, переживает перенос и ластик и ни к чему не обязывает остальные кисти. */
    @Test fun leanTravelsWithThePencil() {
        val log = LeanLog(); for (i in 0..100) log.add(i * 8f, if (i < 50) .3f else .3f + (i - 50) * .01f)
        val all = log.samples(); assertTrue("ровный наклон не копится: ${all.size / 2}", all.size / 2 < 60)
        assertEquals(.3f, log.at(-5f), .001f); assertEquals(.3f, log.at(200f), .03f); assertEquals(.6f, log.at(640f), .04f); assertEquals(.8f, log.at(5_000f), .03f)
        val pencil = InkStroke(PenKind.Pencil, 0, 4f, FloatArray(160) { val i = it / 4; when (it % 4) { 0 -> i * 6f; 1 -> 0f; 2 -> .5f; else -> i * 20f } }, lean = all); val pen = InkStroke(PenKind.Pen, 0, 4f, pencil.points)
        val (a, b) = InkCodec.decode(InkCodec.encode(Content(listOf(pencil, pen)))).items.map { it as InkStroke }
        for (ms in listOf(0f, 330f, 500f, 790f)) assertEquals(leanAt(all, ms), leanAt(checkNotNull(a.lean), ms), .01f)
        assertNull(b.lean); assertEquals("точки соседа не сбились", pen.x(39), b.x(39), .1f)
        val pieces = checkNotNull(InkGeometry.cut(a.turned(Turn.move(10f, 0f)), 130f, -20f, 130f, 20f, 8f)); assertEquals(2, pieces.size)
        val end = pieces.last(); assertEquals("у куска наклон своего времени", leanAt(all, end.time(end.count - 1)), leanAt(checkNotNull(end.lean), end.time(end.count - 1)), .01f)
    }
}
