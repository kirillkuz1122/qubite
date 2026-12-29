package online.qubiteapp.app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.Loader
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.SheetRow

/** Какая версия стоит и вышла ли новее; нажать — проверить, а если вышла — поставить. */
@Composable
fun VersionRow(app: QubiteApp) {
    val now by Updates.state.collectAsState(); val scope = rememberCoroutineScope(); val name = now.update?.name
    SheetRow(DotIcons.Download, "Qubite ${BuildConfig.VERSION_NAME}", now.problem ?: when (now.step) {
        Updates.Step.Quiet -> "Проверить, не вышла ли новая версия"
        Updates.Step.Asking -> "Ищу новую версию…"
        Updates.Step.Fresh -> "Это последняя версия"
        Updates.Step.Found -> if (now.ready) "Скачана $name: нажмите, чтобы поставить" else "Вышла $name: нажмите, чтобы обновить"
        Updates.Step.Loading -> "Скачиваю $name: ${(now.part * 100).toInt()}%"
        Updates.Step.Installing -> "Ставлю $name: Qubite закроется на несколько секунд"
    }, { if (now.update != null) Updates.install(app) else scope.launch { Updates.check(app, asked = true) } })
}

/** «Вышла новая версия»: обновить отсюда же, с ходом скачивания. */
@Composable
fun UpdateCard(now: Updates.State, install: () -> Unit, close: () -> Unit) {
    val c = LocalColors.current; val name = now.update?.name.orEmpty()
    FloatingPanel {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QText(
                    now.problem ?: when (now.step) { Updates.Step.Loading -> "Скачиваю Qubite $name"; Updates.Step.Installing -> "Ставлю Qubite $name: он закроется на несколько секунд"; else -> if (now.ready) "Qubite $name скачан, осталось поставить" else "Вышел Qubite $name" },
                    QText.ui, if (now.problem != null) c.redInk else c.ink, Modifier.weight(1f, fill = false),
                )
                if (!now.busy) { QButton("Позже", close, kind = ButtonKind.Quiet); QButton(if (now.problem != null) "Ещё раз" else if (now.ready) "Поставить" else "Обновить", install, kind = ButtonKind.Fill) }
                else Box(Modifier.heightIn(min = 44.dp).padding(end = 8.dp), contentAlignment = Alignment.Center) { if (now.step == Updates.Step.Loading) QText("${(now.part * 100).toInt()}%", QText.small, c.mute) else Loader() }
            }
            if (now.step == Updates.Step.Loading) Box(Modifier.padding(end = 8.dp, bottom = 8.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.panel2)) {
                Box(Modifier.fillMaxWidth(now.part.coerceIn(0f, 1f)).height(4.dp).background(c.orange))
            }
        }
    }
}
