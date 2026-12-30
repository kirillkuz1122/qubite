package online.qubiteapp.app.copy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Файлы телефона: своя память и карта. */
object Phone {
    /** Память: [root] — где лежит, [prefix] — с чего начинаются её пути в копии; у своей — пусто. */
    class Memory(val root: File, val prefix: String)
    private const val CARD = "Карта памяти"

    fun memories(context: Context): List<Memory> {
        val own = Memory(@Suppress("DEPRECATION") Environment.getExternalStorageDirectory(), "")
        if (Build.VERSION.SDK_INT < 30) return listOf(own)
        // Флешку, воткнутую на минуту, копировать не просили.
        val cards = context.getSystemService(StorageManager::class.java).storageVolumes.filter { !it.isPrimary && it.state == Environment.MEDIA_MOUNTED && "USB" !in it.getDescription(context).orEmpty() }.mapNotNull { it.directory }
        // Если во внутренней памяти уже есть своя папка «Карта памяти», подбираем карте свободный префикс, чтобы пути не пересекались.
        val used = HashSet<String>()
        return listOf(own) + cards.mapIndexed { i, root ->
            var n = i + 1
            var label = if (n == 1) CARD else "$CARD $n"
            while (File(own.root, label).exists() || !used.add(label)) { n++; label = "$CARD $n" }
            Memory(root, "$label/")
        }
    }

    /** Где лежит файл копии. Карту вынули — такого файла просто не окажется. */
    fun file(memories: List<Memory>, path: String): File = memories.filter { path.startsWith(it.prefix) }.maxBy { it.prefix.length }.let { File(it.root, path.removePrefix(it.prefix)) }

    /** Каков файл сейчас; [path] — как он зовётся в копии. */
    fun of(file: File, path: String): PhoneFile = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).let { PhoneFile(path, it.size(), it.lastModifiedTime().toMillis()) }
    /** Файл всё тот же, каким его видел обход. */
    fun same(file: File, was: PhoneFile) = try { of(file, was.path) == was } catch (_: IOException) { false }

    /** Обойти всё, что стоит копировать. Папка не открылась — идём дальше: остальное важнее. */
    fun walk(memories: List<Memory>, each: (PhoneFile) -> Unit) {
        for (memory in memories) {
            val root = memory.root.toPath()
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, a: BasicFileAttributes) =
                    if (dir != root && Plan.needless(root.relativize(dir).toString(), true)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                override fun visitFile(file: Path, a: BasicFileAttributes): FileVisitResult {
                    val path = root.relativize(file).toString()
                    if (a.isRegularFile && !Plan.needless(path, false)) each(PhoneFile(memory.prefix + path, a.size(), a.lastModifiedTime().toMillis()))
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, error: IOException) = FileVisitResult.CONTINUE
                override fun postVisitDirectory(dir: Path, error: IOException?) = FileVisitResult.CONTINUE
            })
        }
    }

    /** Android дал доступ к файлам: с Android 11 это отдельный выключатель в настройках. */
    fun allowed(context: Context) = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Есть право писать в общие папки: для возврата файлов на Android 10 нужно WRITE_EXTERNAL_STORAGE. */
    fun canWrite(context: Context) = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Как назвать папку на Диске: имя, которое человек дал телефону, иначе модель. */
    fun name(context: Context): String = (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL)
        .replace(Regex("[/\\p{Cntrl}]"), " ").trim().take(80).ifEmpty { "Телефон" }
}
