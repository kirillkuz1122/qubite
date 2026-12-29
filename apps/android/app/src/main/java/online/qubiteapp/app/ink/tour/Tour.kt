package online.qubiteapp.app.ink.tour

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ui.Atom
import online.qubiteapp.app.ui.BigSheet
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.Companion
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.Head
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Mood
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText

/** Страница «Все значки» вместо урока. */
private const val SIGNS = "signs"

/** «Как это работает»: слева — всё, что умеет лист, справа — выбранное в движении. На телефоне — одно за другим. */
@Composable
fun TourSheet(activity: Activity, settings: InkSettings, wide: Boolean, close: () -> Unit) = BigSheet(close, wide) {
    val c = LocalColors.current; val hand by tourHand()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val both = maxWidth >= 640.dp; val shown = open ?: if (both) Topics.all.first().key else null; val scroll = rememberLazyListState()
        Column {
            Head(if (both || shown == null) "Как это работает" else "", if (both || shown == null) close else ({ open = null }), if (both || shown == null) "Закрыть" else "Ко всем урокам")
            Row(Modifier.weight(1f).padding(top = 8.dp), Arrangement.spacedBy(24.dp)) {
                if (both || shown == null) LazyColumn(if (both) Modifier.width(300.dp).fillMaxHeight() else Modifier.fillMaxSize(), scroll) {
                    item { Line(DotIcons.Group, "Все значки", shown == SIGNS, false) { open = SIGNS } }
                    for (chapter in Topics.chapters) {
                        item(chapter.title) { QText(chapter.title, QText.small, c.mute, Modifier.padding(start = 8.dp, top = 16.dp, bottom = 4.dp)) }
                        items(chapter.topics, key = { it.key }) { one -> Line(one.icon, one.title, one.key == shown, one.key in settings.learnt) { open = one.key } }
                    }
                }
                if (shown == SIGNS) Signs { open = it }
                else if (shown != null) Topics.of(shown)?.let { topic -> Lesson(topic, hand, { activity.startActivity(EditorActivity.practice(activity, topic.key)) }) { open = Topics.all[(Topics.all.indexOf(topic) + 1) % Topics.all.size].key } }
            }
        }
    }
}

@Composable
private fun Line(icon: FloatArray, title: String, on: Boolean, learnt: Boolean, open: () -> Unit) {
    val c = LocalColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(8.dp)).background(if (on) c.panel2 else Color.Transparent).clickable(role = Role.Button, onClick = open).semantics { selected = on }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DotIcon(icon, if (on) c.ink else c.mute); QText(title, QText.ui, c.ink, Modifier.weight(1f))
        if (learnt) DotIcon(DotIcons.Check, c.green, 14.dp, Modifier.semantics { contentDescription = "Уже пробовали" })
    }
}

/** Урок: живая картинка, зачем это нужно и «Попробовать». */
@Composable
private fun Lesson(topic: Topic, hand: Hand?, practise: () -> Unit, next: () -> Unit) {
    val c = LocalColors.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.spacedBy(16.dp)) {
        Show(topic, hand, Modifier.widthIn(max = 720.dp).fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { DotIcon(topic.icon, c.orange); QText(topic.title, QText.window, c.ink) }
        QText(topic.text, QText.body, c.mute, Modifier.widthIn(max = 720.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (topic.task != null) QButton("Попробовать", practise, kind = ButtonKind.Fill)
            QButton("Дальше", next, kind = if (topic.task == null) ButtonKind.Plain else ButtonKind.Quiet)
        }
    }
}

/** Все значки с подписями: нажали — урок о нём. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Signs(open: (String) -> Unit) {
    val c = LocalColors.current; val shape = RoundedCornerShape(10.dp)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        QText("Забыли значок прямо на листе — задержите на нём палец или подержите над ним перо: появится подпись.", QText.small, c.mute, Modifier.padding(bottom = 4.dp))
        for ((where, signs) in Topics.signs) {
            QText(where, QText.small, c.mute, Modifier.padding(top = 16.dp, bottom = 8.dp))
            FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp), maxItemsInEachRow = 2) {
                for (one in signs) Row(
                    Modifier.weight(1f).widthIn(min = 260.dp).heightIn(min = 60.dp).clip(shape).border(1.dp, c.line, shape).clickable(role = Role.Button) { open(one.topic) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) { DotIcon(one.icon, c.ink, 24.dp); Column { QText(one.title, QText.ui, c.ink); QText(one.text, QText.small, c.mute) } }
                // Последний в нечётном ряду не растягивается на всю ширину.
                if (signs.size % 2 == 1) Spacer(Modifier.weight(1f).widthIn(min = 260.dp))
            }
        }
    }
}

/** Приглашение: показывается один раз, дальше обучение ждёт в «Ещё». */
@Composable
fun TourOffer(yes: () -> Unit, later: () -> Unit) = FloatingPanel {
    val c = LocalColors.current
    Row(Modifier.widthIn(max = 560.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Companion(Atom.Neit, Mood.Happy, 4.dp)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            QText("Кнопок и жестов тут много. Показать каждый в движении?", QText.ui, c.ink)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { QButton("Показать", yes, kind = ButtonKind.Fill); QButton("Потом", later, kind = ButtonKind.Quiet) }
        }
    }
}
