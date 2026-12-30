package online.qubiteapp.app.ink

import online.qubiteapp.app.ink.agent.Notes
import online.qubiteapp.app.ink.lesson.AsrTranscriptBuilder
import online.qubiteapp.app.ink.lesson.Lesson
import online.qubiteapp.app.ink.lesson.LessonService
import online.qubiteapp.app.ink.lesson.Sound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверки парсера живых событий Telegram TinyASR, заголовка ADTS, формата урока и живого контекста для Нейта. */
class TinyAsrTest {
    @Test fun parsesLiveCommitsPartialsAndReplaceAcrossLanguageSwitch() {
        val b = AsrTranscriptBuilder()
        b.beginSession(0L)

        // Промежуточный поток (partial).
        val p1 = """[{"type":"partial","open":[{"text":"Сегодня","start":0.2,"end":0.6}],"tail":[{"text":"изучим","start":0.6,"end":1.1}]}]"""
        assertTrue(b.applyEvents(p1))
        assertEquals("Сегодня изучим", b.partial)
        assertTrue(b.segments().isEmpty())

        // Коммит с пунктуацией и переносом абзаца (join=true).
        val c1 = """[{"type":"commit","words":[{"text":"Сегодня","start":0.2,"end":0.6},{"text":"изучим","start":0.6,"end":1.1},{"text":"кинематику.","start":1.1,"end":1.8},{"text":"\n\n","start":1.8,"end":1.8,"join":true},{"text":"Скорость","start":2.0,"end":2.4},{"text":"равна","start":2.4,"end":2.7},{"text":"пути.","start":2.7,"end":3.1}]}]"""
        assertTrue(b.applyEvents(c1))
        assertEquals("", b.partial)
        val segs1 = b.segments()
        assertEquals(2, segs1.size)
        assertEquals(200L, segs1[0].at)
        assertEquals("Сегодня изучим кинематику.", segs1[0].text)
        assertEquals(2_000L, segs1[1].at)
        assertEquals("Скорость равна пути.", segs1[1].text)

        // Переключение языка на английский на 10-й секунде и последующий replace в конце второй сессии:
        // русские реплики первой сессии должны остаться нетронутыми.
        b.beginSession(10_000L)
        assertTrue(b.applyEvents("""[{"type":"commit","words":[{"text":"Velocity","start":0.5,"end":1.0}]}]"""))
        assertTrue(b.applyEvents("""[{"type":"replace","words":[{"text":"Velocity","start":0.5,"end":1.0},{"text":"is","start":1.0,"end":1.2},{"text":"vector.","start":1.2,"end":1.8}]}]"""))
        val all = b.segments()
        assertEquals(3, all.size)
        assertEquals("Сегодня изучим кинематику.", all[0].text)
        assertEquals("Скорость равна пути.", all[1].text)
        assertEquals(10_500L, all[2].at)
        assertEquals("Velocity is vector.", all[2].text)
    }

    @Test fun splitsLongPauseAndHandlesJoinedTokens() {
        val b = AsrTranscriptBuilder()
        val words = """[
            {"text":"Раз","start":0.1,"end":0.4},
            {"text":"-два","start":0.4,"end":0.7,"join":true},
            {"text":"после","start":5.0,"end":5.4},
            {"text":"паузы.","start":5.4,"end":5.9}
        ]"""
        assertTrue(b.applyFileWords(words))
        val segs = b.segments()
        assertEquals(2, segs.size)
        assertEquals("Раз-два", segs[0].text)
        assertEquals(5_000L, segs[1].at)
        assertEquals("после паузы.", segs[1].text)
    }

    @Test fun adtsHeaderEncodes16kMonoAacLc() {
        val payload = 123
        val h = Sound.adtsHeader(payload, Sound.ADTS_16KHZ, 1)
        assertEquals(7, h.size)
        assertEquals(0xFF.toByte(), h[0])
        assertEquals(0xF1.toByte(), h[1])
        // profile=1 (01), sfIdx=8 (1000), private=0, ch_high=0 -> 0110_0000 = 0x60
        assertEquals(0x60.toByte(), h[2])
        val frameLen = ((h[3].toInt() and 0x03) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xE0) ushr 5)
        assertEquals(payload + 7, frameLen)
    }

    @Test fun lessonJsonPreservesDoneFlagAndOldCompatibility() {
        val fresh = Lesson("id1", 1, "a.m4a", 1_000L, 60_000L, "Урок", said = listOf(Lesson.Said(500L, "Привет")), transcribed = true)
        val parsed = Lesson.of(fresh.toJson())!!
        assertTrue(parsed.transcribed)
        assertEquals(0L, parsed.remoteOffsetMs)

        // Неполная живая расшифровка (отметка фразы 5 с, не кратна 40 с): серверный fallback начнёт с 0, не пропустив речь.
        val partialLive = Lesson("id2", 1, "b.m4a", 1_000L, 30_000L, "Урок", said = listOf(Lesson.Said(5_000L, "Начало")), transcribed = false)
        val parsedLive = Lesson.of(partialLive.toJson())!!
        assertFalse(parsedLive.transcribed)
        assertEquals(0L, parsedLive.remoteOffsetMs)

        // Старый JSON с 40-секундными серверными кусками (без done и remote_at): короткий — не готов, но помнит границу 40 с.
        val legacyPartial = Lesson("id3", 1, "c.m4a", 1_000L, 120_000L, "Урок", said = listOf(Lesson.Said(0L, "Кусок 1"))).toJson().apply { remove("done"); remove("remote_at") }
        val p1 = Lesson.of(legacyPartial)!!
        assertFalse(p1.transcribed)
        assertEquals(40_000L, p1.remoteOffsetMs)

        // Старый JSON с 1 куском на 30-секундный урок считается готовым.
        val legacyDone = Lesson("id4", 1, "d.m4a", 1_000L, 30_000L, "Урок", said = listOf(Lesson.Said(0L, "Кусок 1"))).toJson().apply { remove("done"); remove("remote_at") }
        assertTrue(Lesson.of(legacyDone)!!.transcribed)
    }

    @Test fun notesPrioritizeLiveOngoingLessonAndKeepFreshTail() {
        val oldLesson = Lesson("old", 1, "old.m4a", 1_000L, 60_000L, "Прошлый урок", said = listOf(Lesson.Said(0L, "Старый текст")))
        val live = LessonService.Recording(
            notebook = "n1",
            start = 10_000L,
            said = listOf(
                Lesson.Said(1_000L, "Закон Ома для участка цепи."),
                Lesson.Said(65_000L, "I равно U делить на R."),
            ),
            partial = "Запишите домашнее задание номер",
            liveAsr = true,
        )
        val combined = Notes.combineLessons(listOf(oldLesson), live, nowMs = 80_000L)
        assertTrue(combined.startsWith("Идёт урок прямо сейчас (запись 1:10)."))
        assertTrue(combined.contains("[0:01] Закон Ома для участка цепи."))
        assertTrue(combined.contains("[1:05] I равно U делить на R."))
        assertTrue(combined.contains("Сейчас говорят: Запишите домашнее задание номер"))
        assertTrue(combined.contains("Урок «Прошлый урок»"))

        // При очень длинном живом уроке обрезается старое начало, а свежие слова остаются.
        val huge = LessonService.Recording(
            notebook = "n1",
            start = 0L,
            said = listOf(Lesson.Said(0L, "старое ".repeat(5_000)), Lesson.Said(100_000L, "СВЕЖАЯ_ФОРМУЛА")),
            partial = "СЕЙЧАС",
            liveAsr = true,
        )
        val formatted = Notes.formatLive(huge, nowMs = 120_000L)
        assertTrue(formatted.contains("СВЕЖАЯ_ФОРМУЛА"))
        assertTrue(formatted.contains("СЕЙЧАС"))
        assertTrue(formatted.length < 21_000)
    }
}
