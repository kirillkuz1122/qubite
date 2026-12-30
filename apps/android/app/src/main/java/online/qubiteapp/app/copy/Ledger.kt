package online.qubiteapp.app.copy

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Что уже скопировано: строка на файл телефона, своя база у каждого аккаунта. Не «есть ли он на Диске», а «отнесли ли мы его»:
 * удалённое с Диска назад не возвращается.
 */
class Ledger private constructor(context: Context, account: String) : SQLiteOpenHelper(context, "copy-$account.db", null, 1) {
    /** Файл, который ждёт очереди. [item] — его прошлая копия на Диске, [upload] — начатая загрузка. */
    class Row(val file: PhoneFile, val item: String?, val upload: String?)
    class Failed(val path: String, val why: String)

    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        // state: 0 — ждёт, 1 — скопирован, 2 — не вышло. seen — обход, который видел файл последним.
        db.execSQL("CREATE TABLE file (path TEXT PRIMARY KEY, top TEXT NOT NULL, size INTEGER NOT NULL, time INTEGER NOT NULL, state INTEGER NOT NULL DEFAULT 0, item TEXT, upload TEXT, why TEXT, seen INTEGER NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE INDEX file_next ON file (state, top, time)")
        db.execSQL("CREATE TABLE note (name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID")
    }
    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {}

    /** Мелочи, которые надо помнить: папка на Диске, номер последнего обхода. */
    operator fun get(name: String): String? = readableDatabase.rawQuery("SELECT value FROM note WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }
    operator fun set(name: String, value: String?) {
        if (value == null) writableDatabase.execSQL("DELETE FROM note WHERE name = ?", arrayOf(name))
        else writableDatabase.execSQL("INSERT OR REPLACE INTO note (name, value) VALUES (?, ?)", arrayOf(name, value))
    }
    private val seen get() = this[SEEN] ?: "0"

    /**
     * Записать, что сейчас лежит в телефоне: [walk] отдаёт файлы по одному. Прежний — остаётся как был, изменённый и не
     * вышедший в прошлый раз снова ждут, пропавшие из счёта выпадают. Оборвали — всё осталось, как до обхода.
     */
    fun look(walk: ((PhoneFile) -> Unit) -> Unit) {
        val db = writableDatabase; val now = System.currentTimeMillis()
        db.beginTransactionNonExclusive()
        try {
            val same = "size = ?2 AND time = ?3"
            // Если файл изменился до завершения старой загрузки, помечаем её префиксом `!`, чтобы Courier отменил её на сервере до старта новой.
            val staleUpload = "CASE WHEN $same THEN upload WHEN upload IS NOT NULL AND upload NOT LIKE '!%' THEN '!' || upload ELSE upload END"
            val known = db.compileStatement("UPDATE file SET seen = ?1, state = CASE WHEN $same THEN state % 2 ELSE 0 END, upload = $staleUpload, size = ?2, time = ?3 WHERE path = ?4")
            val fresh = db.compileStatement("INSERT INTO file (seen, size, time, path, top) VALUES (?1, ?2, ?3, ?4, ?5)")
            walk { file ->
                known.bindLong(1, now); known.bindLong(2, file.size); known.bindLong(3, file.time); known.bindString(4, file.path)
                if (known.executeUpdateDelete() == 0) {
                    fresh.bindLong(1, now); fresh.bindLong(2, file.size); fresh.bindLong(3, file.time); fresh.bindString(4, file.path); fresh.bindString(5, file.top)
                    fresh.executeInsert()
                }
            }
            this[SEEN] = now.toString()
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun tops(): List<Top> = readableDatabase.rawQuery("SELECT top, count(*), sum(size), sum(state = 1), sum(CASE state WHEN 1 THEN size ELSE 0 END) FROM file WHERE seen = CAST(? AS INTEGER) GROUP BY top", arrayOf(seen)).use {
        buildList { while (it.moveToNext()) add(Top(it.getString(0), it.getInt(1), it.getLong(2), it.getInt(3), it.getLong(4))) }
    }

    /** Кто следующий: снимки раньше прочего, новое раньше старого. [skip] — папки, которые человек выключил. */
    fun next(skip: Set<String>, most: Int): List<Row> = readableDatabase.rawQuery(
        "SELECT path, size, time, item, upload FROM file WHERE state = 0 AND seen = CAST(? AS INTEGER) AND top NOT IN (${skip.joinToString { "?" }}) ORDER BY top <> 'DCIM', time DESC LIMIT $most", arrayOf(seen, *skip.toTypedArray()),
    ).use { buildList { while (it.moveToNext()) add(Row(PhoneFile(it.getString(0), it.getLong(1), it.getLong(2)), it.getString(3), it.getString(4))) } }

    fun failed(skip: Set<String>): List<Failed> = readableDatabase.rawQuery("SELECT path, why FROM file WHERE state = 2 AND seen = CAST(? AS INTEGER) AND top NOT IN (${skip.joinToString { "?" }}) ORDER BY path LIMIT 200", arrayOf(seen, *skip.toTypedArray()))
        .use { buildList { while (it.moveToNext()) add(Failed(it.getString(0), it.getString(1).orEmpty())) } }

    // Пока файл шёл, он мог измениться: отметка ставится только на то, что несли.
    fun started(file: PhoneFile, upload: String?) = mark("upload = ?1", upload, file)
    fun done(file: PhoneFile, item: String) = mark("state = 1, upload = NULL, why = NULL, item = ?1", item, file)
    fun failed(file: PhoneFile, why: String) = mark("state = 2, upload = NULL, why = ?1", why, file)
    private fun mark(change: String, value: String?, file: PhoneFile) =
        writableDatabase.execSQL("UPDATE file SET $change WHERE path = ?2 AND size = ?3 AND time = ?4", arrayOf<Any?>(value, file.path, file.size, file.time))

    /** Файл вернулся в телефон с Диска: относить его туда снова незачем. */
    fun brought(file: PhoneFile, item: String) = writableDatabase.execSQL("INSERT OR REPLACE INTO file (path, top, size, time, state, item, seen) VALUES (?, ?, ?, ?, 1, ?, CAST(? AS INTEGER))", arrayOf<Any?>(file.path, file.top, file.size, file.time, item, seen))

    /** Папку с копией удалили с Диска, а человек хочет копировать заново. */
    fun forget() { writableDatabase.execSQL("UPDATE file SET state = 0, item = NULL, upload = NULL, why = NULL"); writableDatabase.execSQL("DELETE FROM note WHERE name <> ?", arrayOf(SEEN)) }

    companion object {
        /** Папка этого телефона на Диске. */
        const val ROOT = "root"
        private const val SEEN = "seen"
        private val open = HashMap<String, Ledger>()
        fun of(context: Context, account: String): Ledger = synchronized(open) { open.getOrPut(account) { Ledger(context.applicationContext, account) } }
    }
}
