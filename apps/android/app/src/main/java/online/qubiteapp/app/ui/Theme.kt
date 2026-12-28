package online.qubiteapp.app.ui

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import online.qubiteapp.app.R

/** Цвета Qubite: те же токены `--q-*`, что в `packages/ui/src/tokens.css` (DESIGN_SYSTEM §1.1). */
class QColors(
    val dark: Boolean,
    val bg: Color, val bg2: Color, val panel: Color, val panel2: Color,
    val ink: Color, val mute: Color, val dim: Color,
    val line: Color, val line2: Color, val faint: Color,
    val orange: Color, val orangeInk: Color, val sky: Color, val green: Color, val yellow: Color, val red: Color, val redInk: Color,
    val onAccent: Color, val veil: Color, val orangeHover: Color,
)

val DarkColors = QColors(
    dark = true,
    bg = Color(0xFF100F0D), bg2 = Color(0xFF0A0908), panel = Color(0xFF1B1916), panel2 = Color(0xFF24211D),
    ink = Color(0xFFF3EDE3), mute = Color(0xFFA59C90), dim = Color(0xFF968D82),
    line = Color(0x1FF3EDE3), line2 = Color(0x42F3EDE3), faint = Color(0x29F3EDE3),
    orange = Color(0xFFFF9852), orangeInk = Color(0xFFFF9852), sky = Color(0xFF71CFFF), green = Color(0xFF90DEA5), yellow = Color(0xFFFFE163),
    red = Color(0xFFF08B85), redInk = Color(0xFFF08B85), onAccent = Color(0xFF100F0D), veil = Color(0x80000000), orangeHover = Color(0xFFFFAD74),
)

val LightColors = QColors(
    dark = false,
    bg = Color(0xFFF3EEE5), bg2 = Color(0xFFE9E2D6), panel = Color(0xFFFFFCF6), panel2 = Color(0xFFEBE4D8),
    ink = Color(0xFF1F1A17), mute = Color(0xFF5D5650), dim = Color(0xFF665E56),
    line = Color(0x1F1F1A17), line2 = Color(0x421F1A17), faint = Color(0x291F1A17),
    orange = Color(0xFFF7883E), orangeInk = Color(0xFF9C4A12), sky = Color(0xFF3EA9E8), green = Color(0xFF3FAE69), yellow = Color(0xFFEDB500),
    red = Color(0xFFC33F38), redInk = Color(0xFFB0352F), onAccent = Color(0xFF1F1A17), veil = Color(0x99F3EEE5), orangeHover = Color(0xFFE9772B),
)

val LocalColors = staticCompositionLocalOf { DarkColors }

@OptIn(ExperimentalTextApi::class)
private fun fira(weight: Int) = Font(
    R.font.fira_code, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

val FiraCode = FontFamily(fira(400), fira(500), fira(600))
/** Крупные надписи точками. */
val Tiny5 = FontFamily(Font(R.font.tiny5))

/** Шкала текста (DESIGN_SYSTEM §1.2). */
object QText {
    val window = TextStyle(fontFamily = FiraCode, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val body = TextStyle(fontFamily = FiraCode, fontSize = 15.sp, lineHeight = 23.sp)
    val ui = TextStyle(fontFamily = FiraCode, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val small = TextStyle(fontFamily = FiraCode, fontSize = 13.sp, lineHeight = 19.sp)
    val micro = TextStyle(fontFamily = FiraCode, fontSize = 12.sp, lineHeight = 17.sp)
    val dots = TextStyle(fontFamily = Tiny5, fontSize = 40.sp, lineHeight = 44.sp)
}

/** Тема сайта: её выбирают в Настройках Qubite, приложение повторяет (мост `setTheme`). */
object ThemeChoice {
    private const val KEY = "dark"
    private fun prefs(context: Context) = context.getSharedPreferences("look", Context.MODE_PRIVATE)
    /** Тему сменили, пока приложение открыто: панели поверх сайта перекрашиваются сразу. */
    private var fresh by mutableStateOf<Boolean?>(null)
    /** null — сайт ещё не открывали: как в системе. */
    fun dark(context: Context): Boolean? = fresh ?: prefs(context).run { if (contains(KEY)) getBoolean(KEY, true) else null }
    fun save(context: Context, dark: Boolean) { fresh = dark; prefs(context).edit().putBoolean(KEY, dark).apply() }
}

/** Значки системных полос: светлые на тёмном и наоборот. Тему выбирает сайт, система о ней не знает. */
@Composable
fun SystemBars(dark: Boolean) {
    val view = LocalView.current
    val window = LocalActivity.current?.window ?: return
    SideEffect { WindowCompat.getInsetsController(window, view).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark } }
}

@Composable
fun QubiteTheme(content: @Composable () -> Unit) {
    val dark = ThemeChoice.dark(LocalContext.current) ?: isSystemInDarkTheme()
    val colors = if (dark) DarkColors else LightColors
    CompositionLocalProvider(LocalColors provides colors, LocalIndication provides Touched(colors), content = content)
}
