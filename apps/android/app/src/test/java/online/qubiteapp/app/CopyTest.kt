package online.qubiteapp.app

import online.qubiteapp.app.copy.Meter
import online.qubiteapp.app.copy.Pace
import online.qubiteapp.app.copy.PhoneFile
import online.qubiteapp.app.copy.Plan
import online.qubiteapp.app.copy.Top
import online.qubiteapp.app.copy.Words
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Копия телефона: что берётся, какими кусками идёт и как об этом сказано. */
class CopyTest {
    @Test fun takesFilesAndLeavesJunk() {
        for (good in listOf("DCIM/Camera/IMG_1.jpg", "Download/книга.pdf", "Android/media/com.whatsapp/WhatsApp/Media/1.jpg", "заметка.txt", "Documents/part")) assertFalse(good, Plan.needless(good, false))
        for (junk in listOf("DCIM/Camera/.trashed-1-IMG.jpg", "Download/фильм.mp4.crdownload", "Pictures/Thumbs.db")) assertTrue(junk, Plan.needless(junk, false))
        for (junk in listOf("Android/data", "Android/obb", "DCIM/.thumbnails", "Telegram/cache", "LOST.DIR")) assertTrue(junk, Plan.needless(junk, true))
        assertFalse(Plan.needless("Android", true)); assertFalse(Plan.needless("Android/media", true))
    }

    @Test fun knowsWhereTheFileLies() {
        val file = PhoneFile("DCIM/Camera/IMG_1.jpg", 1, 0)
        assertEquals(listOf("IMG_1.jpg", "DCIM/Camera", "DCIM"), listOf(file.name, file.folder, file.top))
        assertEquals(listOf("a.txt", "", ""), PhoneFile("a.txt", 1, 0).let { listOf(it.name, it.folder, it.top) })
    }

    @Test fun usualFoldersComeFirst() {
        val tops = listOf("Telegram" to 9L, "Download" to 1L, "Zoom" to 99L, "DCIM" to 5L, "" to 3L).map { (name, size) -> Top(name, 1, size, 0, 0) }
        assertEquals(listOf("DCIM", "Download", "Zoom", "Telegram", ""), Plan.arrange(tops).map { it.name })
        assertEquals(listOf("Камера", "Файлы без папки", "Telegram"), listOf("DCIM", "", "Telegram").map(Plan::title))
    }

    @Test fun chunkFollowsTheNetwork() {
        val mb = 1024 * 1024; val pace = Pace()
        repeat(6) { pace.sent(pace.size, 500) }
        assertEquals(8 * mb, pace.size)
        pace.sent(8 * mb, 20_000); assertEquals(4 * mb, pace.size)
        // Короткий хвост файла ничего не говорит о сети.
        pace.sent(1_000, 10); assertEquals(4 * mb, pace.size)
        repeat(9) { pace.slower() }; assertEquals(mb / 4, pace.size)
    }

    @Test fun speedForgetsThePast() {
        val meter = Meter()
        meter.add(1_000, 0); assertEquals(0, meter.speed(500))
        meter.add(9_000, 5_000); assertEquals(1_000, meter.speed(10_000))
        assertEquals(0, meter.speed(60_000))
    }

    @Test fun saysItInWords() {
        assertEquals(listOf("0 Б", "512 Б", "1,4 МБ", "2 МБ", "12 ГБ"), listOf(0L, 512L, 1_468_006L, 2_097_152L, 12_884_901_888L).map(Words::size))
        assertEquals(listOf("1\u00A0файл", "3\u00A0файла", "12\u00A0файлов", "12\u00A0481\u00A0файл"), listOf(1, 3, 12, 12_481).map(Words::files))
        assertEquals(listOf("меньше минуты", "около 21 минуты", "около 2 часов"), listOf(50L, 1_250L, 7_300L).map { Words.left(it, 1) })
        assertNull(Words.left(10, 0))
    }
}
