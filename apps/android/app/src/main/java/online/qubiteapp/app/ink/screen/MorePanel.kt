package online.qubiteapp.app.ink.screen

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.io.File
import online.qubiteapp.app.BuildConfig
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.dev.LabActivity
import online.qubiteapp.app.ink.model.Access
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ink.view.unlockAll
import online.qubiteapp.app.shell.MainActivity
import online.qubiteapp.app.shell.Updates
import online.qubiteapp.app.shell.VersionRow
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Motion
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.SheetRow
import online.qubiteapp.app.ui.pointed

private enum class Leaf(val title: String) { Main("Рисунок"), Share("Поделиться"), Habits("Перо, жесты и кнопки"), About("О приложении") }

/** Крупная кнопка окна «Ещё»: [name] — что это целиком, [title] — одним словом. */
private class Act(val icon: FloatArray, val title: String, val name: String = title, val run: () -> Unit)

/**
 * «Ещё» у рисунка. Всё нужное видно сразу и без прокрутки: сверху — восемь кнопок одним словом, под ними — несколько строк, а что
 * настраивают один раз, лежит на своей странице (D-1240).
 */
@Composable
internal fun More(
    activity: EditorActivity, store: InkStore, doc: InkDocument, view: InkView, settings: InkSettings, page: Int, wide: Boolean, access: Access,
    share: (String, suspend () -> File) -> Unit, open: (Window) -> Unit, hide: () -> Unit, comment: () -> Unit, close: () -> Unit,
) {
    var leaf by remember { mutableStateOf(Leaf.Main) }; val back = { leaf = Leaf.Main }
    val book = store[doc.id]; val online = book?.created == true; val sheet = doc.pages.getOrNull(page)
    val own = access == Access.Owner
    Sheet(leaf.title, close, wide, back = back.takeIf { leaf != Leaf.Main }) {
        BackHandler(leaf != Leaf.Main, back)
        AnimatedContent(leaf, transitionSpec = {
            val way = if (targetState == Leaf.Main) -1 else 1
            (slideInHorizontally(GLIDE) { it * way / 3 } + fadeIn(Motion.sheet)) togetherWith (slideOutHorizontally(GLIDE) { -it * way / 3 } + fadeOut(Motion.sheet))
        }, label = "more") { shown ->
            Column {
                when (shown) {
                    Leaf.Main -> {
                        Acts(buildList {
                            if (!doc.closed) {
                                add(Act(DotIcons.Paper, "Бумага") { open(Window.Paper) })
                                if (!doc.canvas) add(Act(DotIcons.Sheets, "Листы", "Все листы") { open(Window.Pages) })
                            }
                            if (online) add(Act(DotIcons.History, "История", "История листа") { open(Window.History) })
                            add(Act(DotIcons.Share, "Поделиться") { leaf = Leaf.Share })
                            if (online && access >= Access.Comment) add(Act(DotIcons.Talk, "Комментарии", run = comment))
                            if (!doc.closed) {
                                add(Act(DotIcons.Check, "Шпаргалка") { open(Window.Crib) })
                                if (doc.pages.any { it.info.pdfPage != null }) add(Act(DotIcons.Upload, "Задания", "Рабочая тетрадь из учебника") { open(Window.Workbook) })
                                add(Act(DotIcons.Ink, "Почерк", "Мой почерк") { open(Window.MyHand) })
                            }
                            add(Act(DotIcons.EyeOff, "Только лист", "Спрятать панели", hide))
                        })
                        Spacer(Modifier.height(12.dp))
                        // Рисовать вдвоём — не настройка: искать это в глубине меню не должны.
                        if (own && book != null) ShareRow(activity, book)
                        if (online && own) SheetRow(DotIcons.Link, "К чему относится", "Предмет, домашка или проект", { MainActivity.open(activity, "/ink/${doc.id}?pane=place") })
                        if (sheet != null && sheet.items.any { it.place.locked }) SheetRow(DotIcons.Lock, "Открепить всё на листе", null, { close(); view.unlockAll(sheet) })
                        if (!doc.closed) SheetRow(DotIcons.Pen, "Перо, жесты и кнопки", if (settings.fullBar) "Над листом все кнопки" else "Над листом главные кнопки", { leaf = Leaf.Habits })
                        SheetRow(DotIcons.Learn, "Как это работает", "Каждая кнопка и жест в движении", { open(Window.Tour) })
                        val update by Updates.state.collectAsState()
                        SheetRow(DotIcons.Download, "О приложении", update.update?.let { "Вышла версия ${it.name}" } ?: "Версия ${BuildConfig.VERSION_NAME}", { leaf = Leaf.About })
                    }
                    Leaf.Share -> {
                        SheetRow(DotIcons.Share, "Файлом PDF", "Все листы одним файлом", { share("application/pdf") { Export.pdf(activity, store, doc.id) } })
                        if (sheet != null) SheetRow(DotIcons.Photo, "Картинкой", if (doc.canvas) "Всё нарисованное" else "Открытый лист", { share("image/png") { Export.picture(activity, store, doc.id, sheet.info.id) } })
                        if (own && book != null) ShareRow(activity, book)
                    }
                    Leaf.Habits -> Habits(settings, view) { open(Window.Pen) }
                    Leaf.About -> {
                        VersionRow(activity.application as QubiteApp)
                        SheetRow(DotIcons.Loupe, "Для разработки", "Что видит экран: перо, пальцы, жесты. И записать свои", { LabActivity.open(activity) })
                        QText("Перо — из открытого проекта Folio (Allient, Apache 2.0).", QText.small, LocalColors.current.dim, Modifier.padding(top = 12.dp))
                    }
                }
            }
        }
    }
}

/** Кнопки по четыре в ряд; последний ряд не растягивается. */
@Composable
private fun Acts(all: List<Act>) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val c = LocalColors.current; val shape = RoundedCornerShape(12.dp)
    for (row in all.chunked(4)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (one in row) Column(
            Modifier.weight(1f).pointed(one.name).clip(shape).background(c.panel2).clickable(role = Role.Button, onClick = one.run).semantics { contentDescription = one.name }.padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { DotIcon(one.icon, c.ink); QText(one.title, QText.micro, c.mute, maxLines = 1) }
        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
    }
}

/** Привычки: настраивают один раз. */
@Composable
private fun Habits(settings: InkSettings, view: InkView, pen: () -> Unit) {
    val c = LocalColors.current
    QText("Кнопки над листом", QText.small, c.mute, Modifier.padding(bottom = 8.dp))
    Segmented(listOf(false to "Главные", true to "Все сразу"), settings.fullBar, { settings.fullBar = it }, Modifier.fillMaxWidth())
    QText("Главные: кисти за одной кнопкой, остальное — в «Инструментах». Зажмите кнопку, ведите и отпустите на нужном.", QText.small, c.mute, Modifier.padding(vertical = 8.dp))
    SheetRow(DotIcons.Pen, "Кнопка пера и жесты", "И проверка нажима, наклона, задержки", pen)
    QSwitch("Круговое меню под пером", "8 иконок по кругу вместо плоской полосы", settings.radialMenu) { settings.radialMenu = it }
    if (settings.radialMenu) QSwitch("Закрывать колесо при отпускании", "Выбор только ведением пера без нажатий", settings.radialCloseOnLift) { settings.radialCloseOnLift = it }
    QSwitch("Тёмная бумага", "Только на этом устройстве, чернила посветлеют", settings.darkPaper) { settings.darkPaper = it; view.repaper() }
    QSwitch("Рисовать пальцем", if (settings.fingerDraws) "Один палец рисует, двумя двигают лист" else "Сейчас пальцы двигают лист", settings.fingerDraws) { settings.fingerDraws = it; settings.penSeen = true }
    QSwitch("Ровные фигуры", "Замрите в конце линии, и она выровняется", settings.holdShapes) { settings.holdShapes = it }
    QSwitch("Обвёл и задержал — выделилось", "Без лассо: обведите написанное и замрите", settings.loopSelects) { settings.loopSelects = it }
    QSwitch("Зачеркнул — стёрлось", null, settings.scribbleErases) { settings.scribbleErases = it }
    QSwitch("Считать на листе", "Пример и «=» — ответ допишется сам, вашим почерком", settings.counts) { settings.counts = it }
}

private val GLIDE = spring(Motion.sheet.dampingRatio, Motion.sheet.stiffness, IntOffset.VisibilityThreshold)
