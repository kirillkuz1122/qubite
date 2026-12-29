package online.qubiteapp.app.shell

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.DotIcons
import online.qubiteapp.app.ui.DotTitle
import online.qubiteapp.app.ui.IconButton
import online.qubiteapp.app.ui.Loader
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.NarrowPitch
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QField
import online.qubiteapp.app.ui.QSwitch
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.SystemBars

/**
 * Чьи уведомления становятся мыслями во «Входящих». По умолчанию — ничьи: каждое приложение человек выбирает сам. Служба есть только
 * в полной сборке (`src/notices`): APK, который просит читать уведомления, Play Защита не даёт поставить из браузера (D-1223).
 */
object PhoneInbox {
    /** Эта сборка — полная. */
    fun able(context: Context) = try { context.packageManager.getServiceInfo(ComponentName(context, PhoneInboxService::class.java), 0); true } catch (_: PackageManager.NameNotFoundException) { false }
    private fun prefs(context: Context) = context.getSharedPreferences("phone-inbox", Context.MODE_PRIVATE)
    fun chosen(context: Context): Set<String> = prefs(context).getStringSet("apps", emptySet()).orEmpty().toSet()
    fun choose(context: Context, app: String, on: Boolean) = prefs(context).edit { putStringSet("apps", chosen(context).let { if (on) it + app else it - app }) }
    /** Android дал доступ к уведомлениям. */
    fun allowed(context: Context) = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

    /**
     * Мысль из уведомления: «Приложение: заголовок», ниже текст. null — нести нечего: музыка и загрузки ([ongoing]), сводка группы,
     * пустое. Повторы того же текста отсеивает [Repeats].
     */
    fun thought(app: String, title: String, text: String, ongoing: Boolean, summary: Boolean): String? {
        val head = title.trim(); val body = text.trim()
        if (ongoing || summary || head.isEmpty() && body.isEmpty()) return null
        return listOf(if (head.isEmpty() || head == app) app else "$app: $head", body).filter { it.isNotEmpty() }.joinToString("\n").take(4_000)
    }

    /** Приложения часто обновляют одно и то же уведомление: второй раз тот же текст не нужен. */
    class Repeats(private val most: Int = 200) {
        private val last = object : LinkedHashMap<String, Unit>() { override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > most }
        @Synchronized fun fresh(app: String, thought: String): Boolean = last.put("$app\n$thought", Unit) == null
    }
}

/** Слушает уведомления планшета. Android включает её, только когда человек сам дал доступ. */
class PhoneInboxService : NotificationListenerService() {
    private val repeats = PhoneInbox.Repeats()

    override fun onNotificationPosted(posted: StatusBarNotification) {
        val app = posted.packageName; val note = posted.notification
        if (app == packageName || app !in PhoneInbox.chosen(this)) return
        val extras = note.extras
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT) ?: ""
        val name = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(app, 0)).toString() } catch (_: PackageManager.NameNotFoundException) { app }
        val thought = PhoneInbox.thought(name, extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(), text.toString(), posted.isOngoing, note.flags and Notification.FLAG_GROUP_SUMMARY != 0) ?: return
        if (repeats.fresh(app, thought)) Outbox.add(this, thought)
    }
}

/** Выбор приложений для «Входящих». */
class PhoneInboxActivity : ComponentActivity() {
    private class App(val id: String, val name: String, val icon: Bitmap)
    private var allowed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { QubiteTheme { Screen() } }
    }
    override fun onResume() { super.onResume(); allowed = PhoneInbox.allowed(this) }

    private fun openAccess() {
        val one = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(this, PhoneInboxService::class.java).flattenToString())
        try { startActivity(one) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    }

    private fun apps(): List<App> {
        val open = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(open, 0).map { it.activityInfo.packageName }.distinct().filter { it != packageName }.mapNotNull { id ->
            try { packageManager.getApplicationInfo(id, 0).let { App(id, packageManager.getApplicationLabel(it).toString(), packageManager.getApplicationIcon(it).toBitmap(96, 96)) } } catch (_: PackageManager.NameNotFoundException) { null }
        }.sortedBy { it.name.lowercase() }
    }

    /** Обычная сборка уведомления не читает: предложить полную. */
    @Composable
    private fun Complete() {
        val c = LocalColors.current; val now by Updates.state.collectAsState(); val scope = rememberCoroutineScope()
        QText("Читать уведомления умеет полная сборка Qubite. Обычная их не просит: из-за этого Google не даёт ставить APK из браузера. Полная встанет поверх, рисунки и вход останутся.", QText.body, c.ink)
        QText(
            now.problem ?: when (now.step) { Updates.Step.Asking -> "Ищу полную сборку…"; Updates.Step.Loading -> "Скачиваю: ${(now.part * 100).toInt()}%"; Updates.Step.Installing -> "Ставлю: Qubite закроется на несколько секунд"; else -> "Потом вернитесь сюда и выберите приложения." },
            QText.small, if (now.problem != null) c.redInk else c.mute,
        )
        QButton("Поставить полную", { scope.launch { Updates.complete(application as QubiteApp) } }, kind = ButtonKind.Fill, enabled = !now.busy)
    }

    @Composable
    private fun Screen() {
        val c = LocalColors.current
        var chosen by remember { mutableStateOf(PhoneInbox.chosen(this)) }; var query by remember { mutableStateOf("") }
        val all by produceState<List<App>?>(null) { value = withContext(Dispatchers.IO) { apps() } }
        SystemBars(c.dark)
        Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { DotTitle("ВО ВХОДЯЩИЕ", c.ink, NarrowPitch) }
                    IconButton(DotIcons.Close, "Закрыть", { finish() })
                }
                if (!remember { PhoneInbox.able(this@PhoneInboxActivity) }) { Complete(); return@Column }
                QText("Уведомления выбранных приложений становятся мыслями во «Входящих». Остальные Qubite не читает и никуда не отправляет.", QText.body, c.mute)
                if (!allowed && chosen.isNotEmpty()) Column(Modifier.clip(RoundedCornerShape(10.dp)).background(c.panel).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    QText("Android ещё не дал Qubite доступ к уведомлениям.", QText.ui, c.ink)
                    QText("Пишет «Доступ запрещён»? Так Android встречает любые приложения не из магазина. Нажмите «О приложении», там ⋮ справа сверху → «Разрешить ограниченные настройки» (нет ⋮ — пролистайте вниз), потом снова «Дать доступ».", QText.small, c.mute)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QButton("Дать доступ", ::openAccess, kind = ButtonKind.Fill)
                        QButton("О приложении", { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) })
                    }
                }
                QField(query, { query = it }, "Найти приложение", Modifier.fillMaxWidth())
                val shown = all?.filter { query.isBlank() || query.trim().lowercase() in it.name.lowercase() }
                if (shown == null) Loader() else LazyColumn(Modifier.weight(1f)) {
                    // Выбранные — сверху: видно, что уже включено.
                    items(shown.sortedByDescending { it.id in chosen }, key = { it.id }) { app ->
                        val on = app.id in chosen
                        fun turn() { PhoneInbox.choose(this@PhoneInboxActivity, app.id, !on); chosen = PhoneInbox.chosen(this@PhoneInboxActivity) }
                        Row(Modifier.animateItem().fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(8.dp)).clickable { turn() }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Image(app.icon.asImageBitmap(), null, Modifier.size(32.dp))
                            Box(Modifier.weight(1f)) { QSwitch(app.name, null, on) { turn() } }
                        }
                    }
                }
            }
        }
    }
}
