package online.qubiteapp.app.copy

import android.os.Environment
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking
import online.qubiteapp.app.ink.ServerTest
import online.qubiteapp.app.ink.model.objects
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Копия телефона целиком, с настоящим Диском: туда, изменили, удалили — и обратно. Доступ к файлам даёт `ci/canvas.py`. */
@RunWith(AndroidJUnit4::class)
class PhoneCopyTest : ServerTest() {
    private val memory = Environment.getExternalStorageDirectory()
    private val mine = listOf("DCIM/Camera", "Download/Проверка копии")

    private fun put(path: String, size: Int, seed: Int): String {
        val file = File(memory, path).apply { parentFile?.mkdirs() }
        file.outputStream().use { out -> val random = java.util.Random(seed.toLong()); val part = ByteArray(64 * 1024); var left = size; while (left > 0) { random.nextBytes(part); val n = minOf(left, part.size); out.write(part, 0, n); left -= n } }
        file.setLastModified(1_760_000_000_000L + seed * 1_000L)
        return runBlocking { Courier.hash(file) }
    }
    private fun clean() = mine.forEach { File(memory, it).deleteRecursively() }
    @After fun tidy() = clean()

    private fun Person.tree(): Map<String, JSONObject> = ask("GET", "/api/v1/drive/tree/${Copier.folder(app)}?skip=0").getJSONArray("items").objects().associateBy { it.getString("path") }
    private fun copy() { assertTrue("копия не дошла", runBlocking { Copier.run(app, asked = true) }); assertNull(Copier.state.value.stop) }

    @Test fun phoneGoesToTheDiskAndBack() {
        assumeTrue(server()); assumeTrue("нет доступа к файлам", Phone.allowed(app))
        clean()
        val me = Person("kirill@qubite.test"); enter(me)
        val small = put("DCIM/Camera/IMG_1.jpg", 300_000, 1); val big = put("DCIM/Camera/VID_1.mp4", 20_000_000, 2); put("Download/Проверка копии/заметка.txt", 40, 3)
        put("DCIM/Camera/.trashed-1-IMG.jpg", 500, 4); File(memory, "Download/Проверка копии/пусто.bin").createNewFile()

        copy()
        assertTrue(Copier.state.value.full); assertEquals(0, Copier.state.value.failed)
        val first = me.tree()
        assertEquals(small, first["DCIM/Camera/IMG_1.jpg"]?.getString("sha256")); assertEquals(big, first["DCIM/Camera/VID_1.mp4"]?.getString("sha256"))
        assertTrue("Download/Проверка копии/пусто.bin" in first); assertFalse(first.keys.any { ".trashed" in it })
        assertEquals(1_760_000_001_000L, OffsetDateTime.parse(first["DCIM/Camera/IMG_1.jpg"]!!.getString("modified_at")).toInstant().toEpochMilli())

        // Второй раз отправлять нечего; забыли, что отправляли, — вторых экземпляров не появляется.
        copy(); assertEquals(0, Copier.state.value.fresh)
        Ledger.of(app, me.account).run { val root = this[Ledger.ROOT]; forget(); this[Ledger.ROOT] = root }
        copy(); assertEquals(first.keys, me.tree().keys)

        // Файл изменили: на Диске он тот же, а прежний — в корзине.
        val note = "Download/Проверка копии/заметка.txt"; val again = put(note, 90, 5)
        copy()
        val second = me.tree()
        assertEquals(first[note]?.getString("id"), second[note]?.getString("id")); assertEquals(again, second[note]?.getString("sha256")); assertEquals(first.keys, second.keys)
        assertTrue(me.ask("GET", "/api/v1/drive/items?view=trash").getJSONArray("items").objects().any { it.getString("name") == "заметка.txt" })

        // Удалили в телефоне — на Диске осталось; вернули — тот же файл с той же датой, и снова его не отправляем.
        File(memory, "DCIM/Camera/VID_1.mp4").delete(); copy()
        assertTrue("DCIM/Camera/VID_1.mp4" in me.tree())
        assertTrue(runBlocking { Copier.bring(app, Copier.folder(app)!!) })
        val back = File(memory, "DCIM/Camera/VID_1.mp4")
        assertEquals(big, runBlocking { Courier.hash(back) }); assertEquals(1_760_000_002_000L, back.lastModified())
        assertEquals(1, Copier.state.value.fresh)
        copy(); assertEquals(0, Copier.state.value.fresh)
    }

    @Test fun copyScreenTellsTheTruth() {
        assumeTrue(server()); assumeTrue("нет доступа к файлам", Phone.allowed(app))
        clean()
        enter(Person("kirill@qubite.test")); put("DCIM/Camera/IMG_7.jpg", 9_000_000, 7); put("Download/Проверка копии/книга.pdf", 4_000_000, 8)
        val settings = CopySettings(app); settings.auto = false; CopyJobs.watch(app)
        try {
            ActivityScenario.launch(CopyActivity::class.java).use {
                told(name.methodName) {
                    checkNotNull(see("Что копировать", 30_000)) { "не посмотрел телефон" }
                    shoot("c1-kopiya")
                    press("Скопировать")
                    shoot("c2-idet", 300)
                    checkNotNull(see("Всё на Диске", 90_000)) { "не докопировал" }
                    assertFalse("ручная копия не включает автокопию", settings.auto)
                    shoot("c3-gotovo")
                }
            }
        } finally {
            settings.auto = false; CopyJobs.watch(app)
        }
    }
}
