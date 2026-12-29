package online.qubiteapp.app.shell

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ui.Bar
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Keep
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.Sheet

/** «Мысль» из виджета: записал пером или с клавиатуры — и она во «Входящих». Без сети подождёт на планшете. */
class QuickNoteActivity : ComponentActivity() {
    private var open by mutableStateOf(true)
    private var text by mutableStateOf("")
    private var hand by mutableStateOf<HandWriting?>(null)
    private var cleared by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        text = savedInstanceState?.getString("text").orEmpty()
        setContent { QubiteTheme { Screen() } }
    }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putString("text", text) }

    private fun write() { if (hand != null) return; val before = text.trim(); hand = HandWriting(this, lifecycleScope) { text = if (before.isEmpty()) it else "$before $it" } }
    private var sending = false
    private fun send() {
        if (sending) return
        sending = true
        lifecycleScope.launch {
            // Последние штрихи могли ещё не прочитаться.
            hand?.settle()
            sending = false
            if (text.isBlank()) return@launch
            Outbox.add(this@QuickNoteActivity, text.trim())
            Toast.makeText(this@QuickNoteActivity, "Записано во «Входящие»", Toast.LENGTH_SHORT).show()
            hand = null; open = false
        }
    }

    @Composable
    private fun Screen() {
        val c = LocalColors.current; val focus = remember { FocusRequester() }; val keys = LocalSoftwareKeyboardController.current
        // Окно ушло — закрывается и экран.
        LaunchedEffect(open) { if (!open) { delay(260); finish() } }
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val wide = maxWidth >= 900.dp
            Box(Modifier.fillMaxSize().padding(bottom = if (hand != null) 264.dp else 0.dp)) {
                Keep(open) { Sheet("Мысль", { open = false }, wide) {
                    QField(text, { text = it.take(20_000) }, "Что записать", Modifier.fillMaxWidth().heightIn(min = 96.dp).focusRequester(focus).pointerInput(Unit) {
                        // Коснулись стилусом — место для письма вместо клавиатуры.
                        awaitPointerEventScope { while (true) { val e = awaitPointerEvent(PointerEventPass.Initial); if (hand == null && e.changes.any { it.pressed && it.type == PointerType.Stylus }) { keys?.hide(); write() } } }
                    }, singleLine = false)
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        QButton("Записать", ::send, kind = ButtonKind.Fill, enabled = text.isNotBlank() || hand != null)
                        IconButton(DotIcons.Ink, "Написать от руки", { keys?.hide(); if (hand == null) write() else hand = null }, chosen = hand != null)
                        QText("Попадёт во «Входящие»", QText.small, c.mute, Modifier.weight(1f))
                    }
                } }
            }
            Box(Modifier.fillMaxSize()) {
                Keep(hand) { writing -> Bar(close = { hand = null }) { HandPanel(writing, { hand = null; focus.requestFocus(); keys?.show() }, ::send, { hand = null }, Modifier.navigationBarsPadding(), cleared) } }
            }
        }
        LaunchedEffect(Unit) { snapshotFlow { open }.collect { if (it) { delay(200); if (hand == null) focus.requestFocus() } } }
    }
}
