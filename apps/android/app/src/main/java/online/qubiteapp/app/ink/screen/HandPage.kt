package online.qubiteapp.app.ink.screen

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext
import online.qubiteapp.app.ink.engine.Brushes
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.view.PagePainter
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.Sheet

/** «Мой почерк»: какие буквы программа уже знает, откуда и учиться ли дальше. */
@Composable
fun HandPage(activity: EditorActivity, settings: InkSettings, wide: Boolean, close: () -> Unit) = Sheet("Мой почерк", close, wide) {
    val c = LocalColors.current; var turn by remember { mutableIntStateOf(0) }; var sure by remember { mutableStateOf(false) }
    val known by produceState<Pair<Hand, MyHand.Knows>?>(null, turn) { value = withContext(MyHand.shade) { MyHand.hand(activity) to MyHand.knows(activity) } }
    val (hand, knows) = known ?: run { Thinking(); return@Sheet }
    QText(
        when {
            knows.letters == 0 -> "Пока не знаю ни одной буквы. Пишите конспекты как обычно: прочитанные строки сами станут образцами. Быстрее — вписать буквы в прописи, минут пять."
            knows.letters < MyHand.ALPHABET.length -> "Знаю букв: ${knows.letters} из ${MyHand.ALPHABET.length}. Остальные узнаю, как только вы их напишете."
            else -> "Знаю весь алфавит, всего знаков: ${knows.signs}."
        } + if (knows.learned > 0) " Из конспектов взято проб: ${knows.learned}." else "",
        QText.small, c.mute, Modifier.padding(bottom = 12.dp),
    )
    Alphabet(hand, settings.darkPaper)
    Spacer(Modifier.height(8.dp))
    QSwitch("Учиться, пока я пишу", "Выученное хранится только на этом устройстве", settings.learns) { settings.learns = it }
    QButton("Открыть прописи", { close(); EditorActivity.open(activity, MyHand.openBook(activity)) }, Modifier.fillMaxWidth().padding(top = 8.dp), if (knows.letters < 20) ButtonKind.Fill else ButtonKind.Plain)
    if (knows.learned > 0) QButton(if (sure) "Точно забыть?" else "Забыть выученное на конспектах", { if (!sure) sure = true else { MyHand.forget(activity); sure = false; turn++ } }, Modifier.fillMaxWidth().padding(top = 8.dp), ButtonKind.Quiet)
}

/** Алфавит его рукой; чего программа ещё не видела — бледно и печатно. */
@Composable
private fun Alphabet(hand: Hand, dark: Boolean) {
    val c = LocalColors.current; val dp = LocalDensity.current.density; val shape = RoundedCornerShape(10.dp); val pale = c.dim.toArgb()
    var room by remember { mutableStateOf(IntSize.Zero) }
    val picture by produceState<ImageBitmap?>(null, hand, dark, room) { if (room != IntSize.Zero) value = withContext(MyHand.shade) { alphabet(hand, dark, room, dp, pale) } }
    Canvas(
        Modifier.fillMaxWidth().height(132.dp).clip(shape).background(Color(if (dark) Brushes.DARK_PAPER else Brushes.LIGHT_PAPER)).border(1.dp, c.line, shape)
            .onSizeChanged { room = it }.semantics { contentDescription = "Алфавит вашим почерком" },
    ) { picture?.let { drawImage(it) } }
}

private fun alphabet(hand: Hand, dark: Boolean, room: IntSize, dp: Float, pale: Int): ImageBitmap {
    val bitmap = Bitmap.createBitmap(room.width, room.height, Bitmap.Config.ARGB_8888); val canvas = android.graphics.Canvas(bitmap)
    val wide = room.width / 11f; val high = room.height / 3f; val k = 1.15f * dp
    val print = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pale; textSize = 17 * dp; textAlign = Paint.Align.CENTER }
    val scribe = Scribe(hand, Scribe.Look(13f, Manner.Fine, size = 2.4f), seed = 3); val painter = PagePainter()
    MyHand.ALPHABET.forEachIndexed { n, sign ->
        val x = (n % 11 + .5f) * wide; val y = (n / 11 + .64f) * high
        if (hand[sign].isEmpty()) { canvas.drawText(sign.toString(), x, y, print); return@forEachIndexed }
        val row = scribe.write(sign.toString())
        canvas.save(); canvas.translate(x - row.width * k / 2, y); canvas.scale(k, k)
        for (stroke in row.strokes) painter.draw(canvas, stroke, k, dark)
        canvas.restore()
    }
    return bitmap.asImageBitmap()
}
