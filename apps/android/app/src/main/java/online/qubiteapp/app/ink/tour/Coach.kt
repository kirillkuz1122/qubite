package online.qubiteapp.app.ink.tour

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.screen.Pop
import online.qubiteapp.app.ink.screen.SideMenus
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Companion
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Mood
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText

/**
 * Ведёт по пробам на отдельном листе: раскладывает задание, показывает на нужную кнопку и сам замечает, когда получилось.
 * [own] — настоящие настройки человека: в них остаётся только то, что он уже пробовал.
 */
@Stable
class Coach(start: Topic, private val view: InkView, private val doc: InkDocument, private val settings: InkSettings, private val own: InkSettings, private val side: SideMenus) {
    var topic by mutableStateOf(start); private set
    var step by mutableIntStateOf(0); private set
    private val steps get() = topic.task?.steps.orEmpty()
    val now get() = steps.getOrNull(step)
    /** Получилось всё. */
    val done get() = step >= steps.size
    /** Подпись кнопки, на которую показать. */
    var point by mutableStateOf<String?>(null); private set
    val place get() = TRIED.indexOf(topic) + 1
    val next get() = TRIED.getOrNull(place)
    fun go(to: Topic) { topic = to }

    /** Одна проба от начала до конца; зовётся заново на каждую. */
    suspend fun run(hand: Hand, pop: () -> Pop?, loupe: () -> Boolean, menu: () -> Boolean) {
        point = null; step = 0
        while (doc.pages.first().content == null) delay(LOOK_MS)
        view.finish(); view.select(null); view.lay(null); side.close()
        // Каждая проба начинается с обычной ручки и обычных цветов, что бы ни взяли в прошлой: на картинке рядом — они же.
        settings.symmetry = Symmetry.None; settings.tool = Tool.Write; settings.pen = PenKind.Pen; settings.palette = settings.palettes.first(); settings.paint(InkStroke.INK_COLOR)
        val given = topic.task?.let { it.sheet(Desk(hand)) }.orEmpty()
        doc.lay(given); view.fitWidth()
        // Лист встаёт на место на следующем кадре: от него и считаем, сдвинули ли его.
        delay(SETTLE_MS)
        val mine = Trial(view, doc, settings, given, side, pop, loupe, menu)
        for (i in steps.indices) {
            step = i
            while (!steps[i].done(mine)) { point = steps[i].point(mine); delay(LOOK_MS) }
            point = null
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (i < steps.lastIndex) delay(READ_MS)
        }
        step = steps.size; own.learnt = own.learnt - topic.key + topic.key
    }

    companion object {
        /** Всё, что можно попробовать руками. */
        val TRIED = Topics.all.filter { it.task != null }
        private const val LOOK_MS = 150L
        private const val SETTLE_MS = 400L
        private const val READ_MS = 350L
    }
}

/** Карточка пробы: слева то же самое в движении, справа — что сделать сейчас. */
@Composable
fun CoachCard(coach: Coach, hand: Hand?, wide: Boolean, busy: () -> Boolean, leave: () -> Unit) = FloatingPanel {
    val c = LocalColors.current; val done = coach.done; val next = coach.next
    Row(Modifier.widthIn(max = 720.dp).padding(12.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        if (wide) Show(coach.topic, hand, Modifier.width(272.dp), busy)
        Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                QText(coach.topic.title, QText.window, c.ink, Modifier.weight(1f), maxLines = 1)
                QText("${coach.place} из ${Coach.TRIED.size}", QText.small, c.mute); IconButton(DotIcons.Close, "Закончить", leave, tint = c.dim)
            }
            Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                if (done) Companion(Atom.Neit, Mood.Happy, 2.dp) else Box(Modifier.padding(4.dp).size(8.dp).clip(RoundedCornerShape(2.dp)).background(c.orange))
                QText(if (done) "Получилось!" else coach.now?.text.orEmpty(), QText.body, c.ink, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                val steps = coach.topic.task?.steps?.size ?: 0
                if (steps > 1) for (i in 0 until steps) if (i < coach.step) DotIcon(DotIcons.Check, c.green, 14.dp) else Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (i == coach.step) c.orange else c.line2))
                Box(Modifier.weight(1f))
                if (next != null) QButton(if (done) "Дальше" else "Пропустить", { coach.go(next) }, kind = if (done) ButtonKind.Fill else ButtonKind.Quiet)
                else QButton("Готово", leave, kind = if (done) ButtonKind.Fill else ButtonKind.Quiet)
            }
        }
    }
}
