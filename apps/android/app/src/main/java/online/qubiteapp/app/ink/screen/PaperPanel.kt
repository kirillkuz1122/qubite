package online.qubiteapp.app.ink.screen

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.RuleOnScreen.Companion.MM
import online.qubiteapp.app.ink.hand.Copybook
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.PageStyle
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.view.DocPage
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcon
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSlider
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Segmented
import online.qubiteapp.app.ui.Sheet
import online.qubiteapp.app.ui.sideways

/** Размеры листов, мм: стоя. */
private val SIZES = listOf("A4" to (210 to 297), "A5" to (148 to 210), "B5" to (176 to 250), "Квадрат" to (210 to 210), "Экран" to (180 to 288))
/** Цвета бумаги: светлые и тёмные для ночного письма. */
private val TINTS = listOf(0, 0xFFFFFF, 0xF7EFD9, 0xEAF3E4, 0xE4EFF7, 0x1A1816, 0x101824, 0x1B241E, 0x241B24)
/** Встроенные процедурные шаблоны (без лишних файлов). */
private val PRESETS = listOf("" to "Нет", "preset:cornell" to "Корнелл", "preset:planner" to "Планер", "preset:meeting" to "Встреча", "preset:staff" to "Ноты")

/** Бумага листа: размер, разлиновка, шаг, поле, цвет и своя основа из файла. */
@Composable
fun PaperPanel(activity: EditorActivity, doc: InkDocument, page: DocPage, settings: InkSettings, wide: Boolean, onDarkPaper: (() -> Unit)? = null, close: () -> Unit) = Sheet("Бумага", close, wide) {
    val c = LocalColors.current
    doc.version; doc.pagesVersion // перечитать после правки
    val content = page.content ?: return@Sheet
    val style = content.style; val info = page.info
    fun restyle(next: PageStyle, key: String? = null) = doc.edit(page, content.with(style = next), key)
    val pdf = info.pdfPage != null

    if (!pdf) {
        Segmented(Paper.entries.map { it to it.title }, info.paper, { paper -> settings.paper = paper; doc.reshape(page) { it.copy(paper = paper) } }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        if (info.paper != Paper.Blank) {
            val usual = if (info.paper == Paper.Lines) 8f else 5f; val mm = if (style.step > 0) style.step / MM else usual
            QSlider(if (info.paper == Paper.Lines) "Между строк" else "Шаг", (mm - 3f) / 12f, { v ->
                val next = ((3f + v * 12f) * 2).roundToInt() / 2f
                restyle(style.copy(step = if (next == usual) 0f else next * MM), "step")
            }, "${"%.1f".format(mm).replace('.', ',').removeSuffix(",0")} мм")
        }
        if (!doc.canvas) QSlider("Поле слева", style.margin / (45 * MM), { v -> val next = (v * 45).roundToInt(); restyle(style.copy(margin = if (next < 5) 0f else next * MM), "margin") }, if (style.margin > 0) "${(style.margin / MM).roundToInt()} мм" else "нет")
        if (onDarkPaper != null) QSwitch("Тёмная бумага", "На этом устройстве, чернила посветлеют", settings.darkPaper) { settings.darkPaper = it; onDarkPaper() }
        QText("Цвет бумаги", QText.small, c.ink)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (tint in TINTS) {
                val shape = RoundedCornerShape(8.dp)
                Box(
                    Modifier.weight(1f).height(40.dp).clip(shape).background(if (tint == 0) Color(0xFFFFFCF6) else Color(tint or (0xFF shl 24))).border(if (style.tint == tint) 2.dp else 1.dp, if (style.tint == tint) c.orange else c.line2, shape)
                        .clickable { restyle(style.copy(tint = tint)) }.semantics { contentDescription = if (tint == 0) "Обычная бумага" else "Цвет бумаги" },
                )
            }
        }
    }

    if (!doc.canvas && !pdf) {
        val w = (info.width / MM).roundToInt(); val h = (info.height / MM).roundToInt(); val lying = w > h
        fun size(width: Int, height: Int) = doc.reshape(page) { it.copy(width = width * MM, height = height * MM) }
        fun fits(one: Pair<Int, Int>) = abs(minOf(w, h) - minOf(one.first, one.second)) < 2 && abs(maxOf(w, h) - maxOf(one.first, one.second)) < 2
        QText("Размер", QText.small, c.ink, Modifier.padding(top = 4.dp, bottom = 8.dp))
        Segmented(SIZES.map { it.first to it.first }, SIZES.firstOrNull { fits(it.second) }?.first ?: "", { name -> SIZES.first { it.first == name }.second.let { (a, b) -> if (lying) size(b, a) else size(a, b) } }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Segmented(listOf(false to "Стоя", true to "Лёжа"), lying, { if (it != lying) size(h, w) }, Modifier.fillMaxWidth())
        var own by remember(w, h) { mutableStateOf("$w × $h") }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun save() { Regex("(\\d+)\\D+(\\d+)").find(own)?.destructured?.let { (a, b) -> size(a.toInt().coerceIn(40, 1000), b.toInt().coerceIn(40, 1500)) } }
            QField(own, { own = it }, "Ширина × высота, мм", Modifier.weight(1f), onAction = ::save)
            QButton("Свой, мм", ::save)
        }
    }

    if (!pdf && Copybook.sheet(style.template) < 0) {
        QText("Шаблоны", QText.small, c.ink, Modifier.padding(top = 12.dp, bottom = 8.dp))
        Row(Modifier.sideways(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((key, title) in PRESETS) {
                val on = style.template == key
                val shape = RoundedCornerShape(8.dp)
                Box(
                    Modifier.height(40.dp).clip(shape)
                        .background(if (on) c.panel2 else Color.Transparent)
                        .border(if (on) 2.dp else 1.dp, if (on) c.orange else c.line2, shape)
                        .clickable { restyle(style.copy(template = key)) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) { QText(title, QText.small, if (on) c.ink else c.mute, maxLines = 1) }
            }
        }
        QText("Своя основа", QText.small, c.ink, Modifier.padding(top = 12.dp, bottom = 8.dp))
        Row(Modifier.sideways(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Base("Нет", style.template.isEmpty(), { restyle(style.copy(template = "")) }) {}
            for (file in activity.templates) Base("Основа из файла", style.template == file.name, { activity.useTemplate(page, file) }) { Thumb(file) }
            Base("Добавить из файла", false, { activity.pickTemplate(page) }) { DotIcon(DotIcons.Plus, Color(0xFF5D5650)) }
        }
        QText("Картинка или PDF: ноты, миллиметровка, бланк. Лягут под рисунок.", QText.small, c.mute, Modifier.padding(top = 8.dp))
        val isPhoto = style.template.startsWith(PagePainter.PHOTO)
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QButton(if (isPhoto) "Заменить фото фона" else "Фото вместо страницы", { activity.pickPhotoPage(page) }, kind = if (isPhoto) ButtonKind.Fill else ButtonKind.Plain)
            if (!doc.canvas) QButton("Как шаблон", { activity.saveAsTemplate(page) }, kind = ButtonKind.Quiet)
        }
    }

    if (doc.pages.size > 1 && !pdf) QButton("Так же на всех листах", {
        for (one in doc.pages) if (one !== page && one.info.pdfPage == null && Copybook.sheet(one.content?.style?.template.orEmpty()) < 0) {
            doc.reshape(one) { it.copy(paper = info.paper, width = info.width, height = info.height) }
            one.content?.let { doc.edit(one, it.with(style = style)) }
        }
    }, Modifier.fillMaxWidth().padding(top = 12.dp), ButtonKind.Quiet)
    if (pdf) QText("Это страница PDF: её размер и вид менять нельзя. Новые листы между страницами — обычные.", QText.small, c.mute)
}

@Composable
private fun Base(title: String, on: Boolean, pick: () -> Unit, inside: @Composable () -> Unit) {
    val c = LocalColors.current; val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.size(72.dp, 96.dp).clip(shape).background(Color(0xFFFFFCF6)).border(if (on) 2.dp else 1.dp, if (on) c.orange else c.line2, shape).clickable(onClick = pick).semantics { contentDescription = title },
        contentAlignment = Alignment.Center,
    ) { if (title == "Нет") QText(title, QText.small, Color(0xFF5D5650)) else inside() }
}

@Composable
private fun Thumb(file: File) {
    val picture by produceState<ImageBitmap?>(null, file.name) { value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })?.asImageBitmap() } }
    picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
}
