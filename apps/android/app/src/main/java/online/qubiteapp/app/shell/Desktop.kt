package online.qubiteapp.app.shell

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.widget.RemoteViews
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import online.qubiteapp.app.R
import online.qubiteapp.app.copy.Copier
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.screen.LibraryActivity
import online.qubiteapp.app.ui.DotIcons
import org.json.JSONObject

/** Раздел Qubite, который можно вынести отдельным значком на рабочий стол: те же имена, что в `DeviceGroup.tsx`. */
enum class Section(val path: String, val title: String, val dots: FloatArray) {
    Today("/today", "Сегодня", DotIcons.Today), Planner("/planner", "Planner", DotIcons.Planner), Calendar("/calendar", "Календарь", DotIcons.Calendar), Inbox("/inbox", "Входящие", DotIcons.Inbox),
    Docs("/docs", "Docs", DotIcons.Docs), Ink("/ink", "Рисование", DotIcons.Ink), Agent("/agent", "Агент", DotIcons.Agent), English("/english", "Английский", DotIcons.Learn);

    /** Android сам спросит, куда поставить. */
    fun pin(context: Context): Boolean = ShortcutManagerCompat.requestPinShortcut(context, ShortcutInfoCompat.Builder(context, "section$path").setShortLabel(title)
        .setIcon(IconCompat.createWithAdaptiveBitmap(icon(context))).setIntent(MainActivity.intent(context, path).setAction(Intent.ACTION_VIEW)).build(), null)

    /** Значок раздела теми же точками на тёмном, как значок самого приложения. */
    private fun icon(context: Context): Bitmap {
        val side = (108 * context.resources.displayMetrics.density).toInt(); val picture = createBitmap(side, side); val canvas = Canvas(picture)
        canvas.drawColor(context.getColor(R.color.launcher_bg))
        // Видимая часть — середина: 72 из 108; рисунку оставляем воздух.
        val k = side * 48f / 108 / 20; val edge = (side - 20 * k) / 2; val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF9852.toInt() }
        for (i in dots.indices step 3) canvas.drawCircle(edge + dots[i] * k, edge + dots[i + 1] * k, dots[i + 2] * k, paint)
        return picture
    }

    companion object { fun of(path: String) = entries.firstOrNull { it.path == path } }
}

/** Виджет быстрой записи: новый черновик, мысль во «Входящие», последняя тетрадь. */
class NoteWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) { for (id in ids) manager.updateAppWidget(id, view(context)) }

    companion object {
        private fun name(context: Context) = ComponentName(context, NoteWidget::class.java)
        /** Последняя тетрадь сменилась или её переименовали. */
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            if (manager.getAppWidgetIds(name(context)).isNotEmpty()) manager.updateAppWidget(name(context), view(context))
        }
        fun pin(context: Context) { AppWidgetManager.getInstance(context)?.takeIf { it.isRequestPinAppWidgetSupported }?.requestPinAppWidget(name(context), null, null) }

        private fun view(context: Context) = RemoteViews(context.packageName, R.layout.widget_note).apply {
            fun open(intent: Intent, code: Int) = PendingIntent.getActivity(context, code, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            setOnClickPendingIntent(R.id.widget_draft, open(Intent(context, LibraryActivity::class.java).setAction(LibraryActivity.NEW_CANVAS), 1))
            setOnClickPendingIntent(R.id.widget_thought, open(Intent(context, QuickNoteActivity::class.java), 2))
            val last = InkStore.of(context).notebooks.value.values.filter { it.shown && !it.service }.maxByOrNull { it.updated }
            setTextViewText(R.id.widget_book_text, last?.title ?: context.getString(R.string.widget_book))
            setOnClickPendingIntent(R.id.widget_book, open(last?.let { EditorActivity.intent(context, it.id) } ?: Intent(context, LibraryActivity::class.java), 3))
        }
    }
}

/** Что включено на этом планшете: `DeviceState` из apps/web/src/app/android.ts. */
fun deviceState(context: Context): String = JSONObject()
    .put("notices", if (!Notices.wanted(context)) "off" else if (Notices.allowed(context)) "on" else "denied")
    .put("notice", NoticeHealth.toJson(context))
    .put("phone", JSONObject().put("apps", PhoneInbox.chosen(context).size).put("allowed", PhoneInbox.allowed(context)))
    .put("pins", ShortcutManagerCompat.isRequestPinShortcutSupported(context)).put("app", Updates.state.value.toJson())
    .put("copy", Copier.brief(context)).toString()
