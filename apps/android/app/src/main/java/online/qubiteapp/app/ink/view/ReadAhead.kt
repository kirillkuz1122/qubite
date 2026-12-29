package online.qubiteapp.app.ink.view

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.sync.Handwriting
import online.qubiteapp.app.ink.sync.Reading

/**
 * Читает рукопись наперёд: строку дописали — её уже читает модель. К «печатным текстом», к поиску и к вопросу Нейту ответ готов
 * заранее: [Reading] помнит прочитанное по самим штрихам.
 */
class ReadAhead(private val context: Context, private val scope: CoroutineScope) {
    private val opened = System.currentTimeMillis()
    private var job: Job? = null
    private var page: DocPage? = null

    fun wrote(at: DocPage) {
        page = at
        if (job?.isActive != true) job = scope.launch { while (page != null) step() }
    }

    private suspend fun step() {
        delay(PAUSE_MS)
        val at = page ?: return; val ink = at.items.filterIsInstance<InkStroke>().filter(Handwriting::reads)
        val (done, going) = withContext(Dispatchers.Default) {
            val now = System.currentTimeMillis()
            // Старые листы дочитает обмен с сервером: здесь — только то, что пишут сейчас.
            Handwriting.lines(ink).map { row -> row to row.maxOf { it.place.born } }.filter { (_, last) -> last > opened }.partition { (_, last) -> now - last > PAUSE_MS }
        }
        // Строку ещё пишут — зайти снова.
        if (going.isEmpty() && page === at) page = null
        val rows = done.flatMap { it.first }
        val whole = withContext(Dispatchers.IO) { Reading.known(context, listOf(rows)).first().all { it.second != null } || Handwriting.open().use { Reading.lines(context, it, rows) }.whole }
        // Связи нет или модель занята: не частить.
        if (!whole) delay(AGAIN_MS)
    }

    private companion object { const val PAUSE_MS = 1_400L; const val AGAIN_MS = 30_000L }
}
