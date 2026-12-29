package online.qubiteapp.app

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.UUID
import online.qubiteapp.app.ink.sync.ApiException
import online.qubiteapp.app.shell.Ahead
import online.qubiteapp.app.shell.BellItem
import online.qubiteapp.app.shell.BellPlan
import online.qubiteapp.app.shell.Downloads
import online.qubiteapp.app.shell.LiveBackoff
import online.qubiteapp.app.shell.Outbox
import online.qubiteapp.app.shell.PhoneInbox
import online.qubiteapp.app.shell.SiteCachePlan
import online.qubiteapp.app.shell.Updates
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellTest {
    private val now = Instant.parse("2026-12-27T10:00:00Z").toEpochMilli()
    private fun item(id: String, minutes: Long = 0, task: String? = null, read: Boolean = false, held: Boolean = false) = BellItem.of(JSONObject()
        .put("id", id).put("kind", if (task == null) "agent" else "reminder").put("object_id", task ?: JSONObject.NULL).put("title", "Созвон").put("body", "в 15:00").put("why", "за 15 мин до срока").put("held", held)
        .put("created_at", Instant.ofEpochMilli(now + minutes * 60_000).toString()).put("read_at", if (read) "2026-12-27T10:05:00Z" else JSONObject.NULL).put("options", org.json.JSONArray("""[{"id":"yes","text":"Да"}]""")).put("answer", JSONObject.NULL))

    @Test fun bellShowsOnlyWhatIsNewAndUnread() {
        val plan = BellPlan.of(listOf(item("new"), item("seen"), item("night", held = true), item("old", minutes = -120), item("done", read = true), item("strange", read = true)), setOf("seen", "done"), emptyMap(), since = now - 60 * 60_000)
        assertEquals(listOf("new"), plan.show.map { it.id })
        assertEquals("прочитанное в другом месте гаснет, а чужого не трогаем", listOf("done"), plan.close.map { it.id })
        plan.show.single().let { assertEquals("в 15:00 · за 15 мин до срока", it.text); assertEquals(listOf("yes" to "Да"), it.options) }
    }

    /** Будильник уже показал напоминание — то же самое с сервера второй раз не звенит. */
    @Test fun alarmAndServerAreOneReminder() {
        val plan = BellPlan.of(listOf(item("a", task = "t1"), item("b", minutes = 60, task = "t1"), item("c", task = "t2")), emptySet(), mapOf("t1" to now + 30_000), since = 0)
        assertEquals(listOf("a"), plan.take.map { it.id })
        assertEquals("другое время или другое дело — новое", listOf("b", "c"), plan.show.map { it.id })
    }

    @Test fun reminderSurvivesTheAlarm() {
        val one = BellItem.ahead(JSONObject("""{"object_id":"t1","at":"2026-12-27T14:45:00+05:00","title":"Созвон","body":"в 15:00","why":"за 15 мин до срока"}"""))
        assertEquals(Instant.parse("2026-12-27T09:45:00Z").toEpochMilli(), one.at); assertEquals("в 15:00 · за 15 мин до срока", one.text)
        assertEquals(one, Ahead.of(JSONObject(one.toJson().toString())))
    }

    @Test fun thoughtsFromNotifications() {
        assertEquals("Почта: Аня\nПриду в семь", PhoneInbox.thought("Почта", "Аня", " Приду в семь ", ongoing = false, summary = false))
        assertEquals("без повтора имени", "Банк\nЗачислено 100 ₽", PhoneInbox.thought("Банк", "Банк", "Зачислено 100 ₽", ongoing = false, summary = false))
        assertNull("музыка", PhoneInbox.thought("Плеер", "Песня", "Группа", ongoing = true, summary = false))
        assertNull("сводка группы", PhoneInbox.thought("Почта", "3 письма", "", ongoing = false, summary = true))
        assertNull(PhoneInbox.thought("Пусто", "", " ", ongoing = false, summary = false))
        val repeats = PhoneInbox.Repeats(2)
        assertTrue(repeats.fresh("a", "1")); assertFalse(repeats.fresh("a", "1")); assertTrue("то же от другого", repeats.fresh("b", "1"))
        assertTrue(repeats.fresh("a", "2")); assertTrue("старое забылось", repeats.fresh("a", "1"))
    }

    @Test fun thoughtsKeepTheirOrder() {
        val ids = List(50) { Outbox.id(now + it) }
        assertTrue(ids.all { it.version() == 7 && it.variant() == 2 }); assertEquals(ids.map(UUID::toString), ids.map(UUID::toString).sorted())
        assertEquals(now, ids[0].mostSignificantBits ushr 16)
    }

    /** Среди выпусков репозитория берётся самый новый APK, а черновики и чужие метки — мимо. */
    @Test fun newestReleaseIsFound() {
        fun release(tag: String, draft: Boolean = false, file: String = "qubite.apk") = JSONObject().put("tag_name", tag).put("draft", draft)
            .put("assets", JSONArray().put(JSONObject().put("name", file).put("size", 14_121_797).put("digest", "sha256:" + "ab".repeat(32)).put("browser_download_url", "https://github.com/$tag/$file")))
        val list = JSONArray(listOf(release("android-v0.2.23"), release("qubite-v2.0.99"), release("android-v0.2.40", draft = true), release("android-v0.2.21"), release("android-v0.2.31", file = "notes.txt")))
        val found = Updates.newest(list)!!
        assertEquals("0.2.23" to 23, found.name to found.number); assertEquals("https://github.com/android-v0.2.23/qubite.apk", found.url)
        assertEquals(14_121_797L, found.size); assertEquals("ab".repeat(32), found.sha256)
        assertNull(Updates.newest(JSONArray()))
        // Рядом две сборки: обычная и та, что читает уведомления. Каждая обновляется своей.
        val both = release("android-v0.2.40").apply { getJSONArray("assets").put(JSONObject().put("name", "qubite-full.apk").put("size", 5).put("browser_download_url", "https://github.com/full.apk")) }
        assertFalse(Updates.newest(JSONArray(listOf(both)))!!.full); assertTrue(Updates.newest(JSONArray(listOf(both)), full = true)!!.full)
        assertEquals("полной нет — берём какая есть", 23, Updates.newest(list, full = true)!!.number)
    }

    @Test fun downloadedFileKeepsItsName() {
        assertEquals("Отчёт за декабрь.pdf", Downloads.nameOf("attachment; filename=\"file.pdf\"; filename*=UTF-8''%D0%9E%D1%82%D1%87%D1%91%D1%82%20%D0%B7%D0%B0%20%D0%B4%D0%B5%D0%BA%D0%B0%D0%B1%D1%80%D1%8C.pdf"))
        assertEquals("плюс остаётся плюсом", "a+b.txt", Downloads.nameOf("attachment; filename*=utf-8''a+b.txt"))
        assertNull("кириллицы нет — спросим Android", Downloads.nameOf("attachment; filename=\"file.pdf\"")); assertNull(Downloads.nameOf(null)); assertNull(Downloads.nameOf("filename*=UTF-8''%zz"))
        assertEquals("из папки не выйти", ".. .. x.txt", Downloads.clean("../../x.txt")); assertEquals("Файл", Downloads.clean(" // "))
        Downloads.clean("я".repeat(300) + ".jpeg").let { assertEquals(120, it.length); assertTrue(it.endsWith("я.jpeg")) }
    }

    @Test fun oldShareFoldersAreClearedButFreshAndExportsStay() {
        val root = File.createTempFile("qubite-share", "").apply { delete(); mkdirs() }
        try {
            val old = File(root, UUID.randomUUID().toString()).apply { mkdirs(); File(this, "старый.pdf").writeText("pdf"); setLastModified(1_000) }
            val fresh = File(root, UUID.randomUUID().toString()).apply { mkdirs(); setLastModified(99_000) }
            val photo = File(root, "photo.jpg").apply { writeText("jpg"); setLastModified(1_000) }
            Downloads.clearOld(root, now = 100_000L, stale = 50_000L)
            assertFalse("старая папка открытия удалена", old.exists())
            assertTrue("свежая папка открытия цела", fresh.exists())
            assertTrue("фото камеры цело", photo.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun openErrorSaysWhatWentWrong() {
        assertEquals("Файл не найден", Downloads.openError(ApiException(404, "not_found", "Файл не найден")))
        assertEquals("Не удалось сохранить файл на планшете", Downloads.openError(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals("Не удалось сохранить файл на планшете", Downloads.openError(FileNotFoundException("/cache/share/a.pdf.tmp: open failed: EACCES (Permission denied)")))
        assertEquals("Не удалось сохранить файл на планшете", Downloads.openError(IOException("не удалось сохранить файл")))
        assertEquals("Нет связи с Qubite. Попробуйте ещё раз.", Downloads.openError(SocketTimeoutException("timeout")))
    }

    @Test fun siteCacheRejectsBadPathsAndPlansDiff() {
        assertEquals("/assets/index-abc123.js", SiteCachePlan.safePath("/assets/index-abc123.js"))
        assertEquals("/", SiteCachePlan.safePath("/"))
        assertNull(SiteCachePlan.safePath("/assets/../secret.js"))
        assertNull(SiteCachePlan.safePath("/assets/sub/file.js"))
        assertNull(SiteCachePlan.safePath("/api/v1/notes"))
        assertNull(SiteCachePlan.safePath("/assets/index.js?x=1"))
        assertEquals("application/javascript", SiteCachePlan.mimeOf("/assets/app.js"))
        assertEquals("text/css", SiteCachePlan.mimeOf("/assets/app.css"))
        assertEquals("font/woff2", SiteCachePlan.mimeOf("/assets/fira.woff2"))
        assertEquals("utf-8", SiteCachePlan.encodingOf("application/javascript"))
        assertNull(SiteCachePlan.encodingOf("font/woff2"))

        val (download, prune) = SiteCachePlan.diffAssets(
            wanted = listOf("/assets/a.js", "/assets/b.css", "/assets/../bad.js"),
            have = setOf("/assets/a.js", "/assets/prev.js", "/assets/ancient.js"),
            keep = setOf("/assets/prev.js"),
        )
        assertEquals(listOf("/assets/b.css"), download)
        assertEquals("предыдущую сборку не удаляем раньше времени, а старую чистим", setOf("/assets/ancient.js"), prune)
    }

    @Test fun liveBackoffAndMessages() {
        assertEquals(2_000L, LiveBackoff.delayMs(0))
        assertEquals(4_000L, LiveBackoff.delayMs(1))
        assertEquals(60_000L, LiveBackoff.delayMs(5))
        assertEquals(60_000L, LiveBackoff.delayMs(99))
        assertEquals("ready", LiveBackoff.messageType("""{"type":"ready"}"""))
        assertEquals("changed", LiveBackoff.messageType("""{"type":"changed"}"""))
        assertEquals("", LiveBackoff.messageType("не json"))
    }
}
