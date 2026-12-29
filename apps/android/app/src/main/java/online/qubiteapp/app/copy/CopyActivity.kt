package online.qubiteapp.app.copy

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.shell.MainActivity
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.DotTitle
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Loader
import online.qubiteapp.app.ui.Motion
import online.qubiteapp.app.ui.NarrowPitch
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.SystemBars
import online.qubiteapp.app.ui.Unfold

/** Копия телефона: сколько уже на Диске, что копировать и когда. */
class CopyActivity : ComponentActivity() {
    private var allowed by mutableStateOf(false)
    private val settings by lazy { CopySettings(this) }
    private var pendingBack: String? = null
    private val files = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = Phone.allowed(this) }
    private val writeBack = registerForActivityResult(ActivityResultContracts.RequestPermission()) { given ->
        val folder = pendingBack; pendingBack = null
        if (given && folder != null) CopyJobs.now(this, folder)
    }
    // Отказ не мешает: без уведомлений копия идёт молча, без места съёмки — теряет только его.
    private val extras = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { CopyJobs.now(this) }

    private var contacts by mutableStateOf(false)
    private var auto by mutableStateOf(false)
    private val people = registerForActivityResult(ActivityResultContracts.RequestPermission()) { given -> contacts = given; settings.contacts = given }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        contacts = settings.contacts && Contacts.allowed(this)
        auto = settings.auto
        setContent { QubiteTheme { Screen() } }
    }
    override fun onResume() {
        super.onResume(); shown = true; allowed = Phone.allowed(this)
        if (allowed) (application as QubiteApp).scope.launch { Copier.look(applicationContext) }
    }
    override fun onPause() { shown = false; super.onPause() }

    private fun allow() {
        if (Build.VERSION.SDK_INT < 30) {
            files.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
            return
        }
        try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri())) }
        catch (_: ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }
    private fun start() {
        // Первый раз копию начал сам — дальше она идёт сама, пока не выключат.
        if (!settings.asked) { settings.auto = true; auto = true }
        // Без последнего разрешения Android вырезает из снимков место съёмки.
        extras.launch(listOfNotNull(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null, Manifest.permission.ACCESS_MEDIA_LOCATION).toTypedArray())
    }

    @Composable
    private fun Screen() {
        val c = LocalColors.current; val now by Copier.state.collectAsState(); val tops by Copier.tops.collectAsState()
        SystemBars(c.dark)
        Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { DotTitle("КОПИЯ ТЕЛЕФОНА", c.ink, NarrowPitch) }
                    IconButton(DotIcons.Close, "Закрыть", { finish() })
                }
                if (!allowed) Access() else {
                    Now(now)
                    tops?.takeIf { it.isNotEmpty() }?.let { What(it) }
                    When()
                    Back(now.step == Copier.Step.Idle)
                }
                QText("Переписку и данные внутри программ Android копировать не даёт. Удалили файл в телефоне — на Диске он останется.", QText.small, c.mute)
            }
        }
    }

    @Composable
    private fun Access() {
        val c = LocalColors.current
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
            DotPhone(0f, false)
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                QText("Снимки, видео и файлы телефона будут лежать и на вашем Диске.", QText.body, c.ink)
                QText("Android покажет выключатель «Доступ ко всем файлам» — включите его и вернитесь.", QText.small, c.mute)
                QButton("Дать доступ", ::allow, kind = ButtonKind.Fill)
            }
        }
    }

    /** Сколько скопировано, что идёт сейчас и главная кнопка. */
    @Composable
    private fun Now(now: Copier.State) {
        val c = LocalColors.current; val back = now.step == Copier.Step.Returning; val copying = now.step == Copier.Step.Copying || back; val looking = now.step == Copier.Step.Looking
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
            DotPhone(now.part, copying)
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    now.all == 0 && (looking || back) -> { QText(if (back) "Смотрю, чего в телефоне нет" else "Смотрю, что есть в телефоне", QText.window, c.ink); Loader() }
                    now.full && !copying -> QText("Всё на Диске", QText.window, c.ink)
                    else -> QText("${(now.part * 100).toInt()}%", QText.dots, c.ink)
                }
                if (now.all > 0) {
                    if (back) QText("Возвращаю в телефон", QText.ui, c.ink)
                    QText(if (now.count == now.all) "${Words.files(now.all)} · ${Words.size(now.allSize)}" else "${Words.number(now.count)} из ${Words.files(now.all)}\n${Words.size(now.size)} из ${Words.size(now.allSize)}", QText.body, c.ink)
                    val say = if (copying) Words.left(now.allSize - now.size, now.speed)?.let { "Осталось $it · ${Words.size(now.speed)}/с" } else if (settings.last > 0) "Последний раз — ${date(settings.last)}" else null
                    if (say != null) QText(say, QText.small, c.mute)
                }
                if (copying && now.now != null) QText(now.now, QText.micro, c.dim, maxLines = 1)
            }
        }
        if (now.note != null && !copying) QText(now.note, QText.ui, c.ink, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (now.stop != null && !copying) QText(now.stop.say, QText.ui, if (now.stop.wait) c.mute else c.redInk, Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        val folder by produceState<String?>(null, now.step) { value = withContext(Dispatchers.IO) { Copier.folder(applicationContext) } }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (copying) QButton("Остановить", { CopyJobs.stop(this@CopyActivity) })
            else if (now.stop == Copier.Stop.Deleted) QButton("Начать заново", { lifecycleScope.launch { Copier.again(applicationContext); start() } }, kind = ButtonKind.Fill)
            else QButton(if (now.count > 0 && !now.full) "Продолжить" else "Скопировать", ::start, kind = ButtonKind.Fill, enabled = now.all > 0)
            folder?.let { QButton("Открыть на Диске", { MainActivity.open(this@CopyActivity, "/drive/$it") }) }
        }
        if (now.failed > 0 && !copying) {
            var open by remember { mutableStateOf(false) }
            val failed by produceState(emptyList<Ledger.Failed>(), now.failed) { value = withContext(Dispatchers.IO) { Copier.failed(applicationContext) } }
            Unfold("Не вышло", Words.files(now.failed), open, { open = it }) {
                for (one in failed) Column(Modifier.padding(vertical = 8.dp)) { QText(one.path, QText.small, c.ink); QText(one.why, QText.micro, c.mute) }
            }
        }
    }

    private fun date(at: Long): String {
        val time = DateFormat.getTimeFormat(this).format(Date(at)); val day = DateFormat.format("yyyyMMdd", at)
        return if (day == DateFormat.format("yyyyMMdd", System.currentTimeMillis())) "сегодня в $time" else "${DateFormat.format("d MMMM", at)} в $time"
    }

    /** Папки телефона: включённые копируются. */
    @Composable
    private fun What(tops: List<Top>) {
        val c = LocalColors.current; var skip by remember { mutableStateOf(settings.skip) }
        Column {
            QText("Что копировать", QText.window, c.ink, Modifier.padding(bottom = 8.dp))
            for (top in tops) QSwitch(Plan.title(top.name), "${Words.files(top.count)} · ${Words.size(top.size)}", top.name !in skip) { on ->
                skip = if (on) skip - top.name else skip + top.name
                settings.skip = skip; lifecycleScope.launch { Copier.recount(applicationContext) }
            }
            QSwitch("Контакты", "Одним файлом, который поймёт любой телефон", contacts) { on -> if (on && !Contacts.allowed(this@CopyActivity)) people.launch(Manifest.permission.READ_CONTACTS) else { contacts = on; settings.contacts = on } }
        }
    }

    @Composable
    private fun When() {
        val c = LocalColors.current
        var mobile by remember { mutableStateOf(settings.mobile) }; var charging by remember { mutableStateOf(settings.charging) }
        fun changed(change: () -> Unit) { change(); CopyJobs.watch(this) }
        Column {
            QText("Когда", QText.window, c.ink, Modifier.padding(bottom = 8.dp))
            QSwitch("Сама", "После новых снимков и раз в несколько часов", auto) { auto = it; changed { settings.auto = it } }
            QSwitch("И по мобильной сети", "Иначе — только по Wi‑Fi", mobile) { mobile = it; changed { settings.mobile = it } }
            QSwitch("Сама — только на зарядке", null, charging) { charging = it; changed { settings.charging = it } }
        }
    }

    /** Обратный путь: новый телефон или случайно удалённое. */
    @Composable
    private fun Back(free: Boolean) {
        val c = LocalColors.current; var open by remember { mutableStateOf(false) }
        val phones by produceState<List<Pair<String, String>>?>(null, open) { if (open) value = Copier.phones(applicationContext) }
        Unfold("Вернуть файлы в телефон", "", open, { open = it }) {
            QText("Скачает из копии то, чего в телефоне нет, и положит на прежние места. Остальное не тронет.", QText.small, c.mute, Modifier.padding(bottom = 12.dp))
            val all = phones
            if (all == null) Loader() else if (all.isEmpty()) QText("Копий на Диске пока нет", QText.small, c.mute)
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((id, name) in all) QButton(name, {
                    if (Phone.canWrite(this@CopyActivity)) CopyJobs.now(this@CopyActivity, id)
                    else { pendingBack = id; writeBack.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
                }, enabled = free)
            }
        }
    }

    companion object {
        /** Экран копии открыт: итог виден здесь, уведомление ни к чему. */
        @Volatile var shown = false; private set
    }
}

/** Телефон точками: наполняется снизу по мере копирования; пока оно идёт, сверху падают новые. */
@Composable
fun DotPhone(part: Float, going: Boolean, pitch: Dp = 8.dp) {
    val c = LocalColors.current; val level by animateFloatAsState(part, Motion.sheet, label = "level")
    val fall = if (going) rememberInfiniteTransition(label = "fall").animateFloat(0f, 1f, infiniteRepeatable(tween(FALL_MS, easing = LinearEasing), RepeatMode.Restart), label = "fall") else null
    Canvas(Modifier.size(pitch * WIDE, pitch * HIGH).semantics { contentDescription = "Скопировано ${(part * 100).toInt()} процентов" }) {
        val step = pitch.toPx(); val side = step * .8f
        fun dot(x: Int, y: Float, color: Color) = drawRoundRect(color, Offset(x * step + (step - side) / 2, y * step + (step - side) / 2), Size(side, side), CornerRadius(side / 4))
        for (y in 0 until HIGH) for (x in 0 until WIDE) {
            val edge = x == 0 || x == WIDE - 1 || y == 0 || y == HIGH - 1; val corner = (x == 0 || x == WIDE - 1) && (y == 0 || y == HIGH - 1)
            if (edge && !corner) dot(x, y.toFloat(), c.mute)
        }
        val rows = HIGH - 4; val cells = rows * (WIDE - 4); val filled = (level * cells).toInt()
        for (i in 0 until cells) dot(2 + i % (WIDE - 4), (HIGH - 3 - i / (WIDE - 4)).toFloat(), if (i < filled) c.orange else c.faint)
        // Падающая точка летит в ту клетку, которая заполнится следующей.
        if (fall != null && filled < cells) { val to = HIGH - 3 - filled / (WIDE - 4); dot(2 + filled % (WIDE - 4), 2 + (to - 2) * fall.value * fall.value, c.orange) }
    }
}
private const val WIDE = 11
private const val HIGH = 19
private const val FALL_MS = 900
