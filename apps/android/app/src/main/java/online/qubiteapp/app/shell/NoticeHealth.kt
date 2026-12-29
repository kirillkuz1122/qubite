package online.qubiteapp.app.shell

import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import org.json.JSONObject

/**
 * Диагностика уведомлений на телефоне (`FRONT.md` §E): разрешение Android, батарея без ограничений,
 * автозапуск Xiaomi/Redmi/POCO, состояние живой связи, последнее сообщение и замер пробного.
 */
object NoticeHealth {
    /** Телефоны Xiaomi/Redmi/POCO с оболочкой MIUI/HyperOS, где фон душат без автозапуска. */
    fun isXiaomi(): Boolean = Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")

    /** Приложение исключено из оптимизации батареи (работает в фоне без сна). */
    fun batteryUnrestricted(context: Context): Boolean = try {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (_: RuntimeException) {
        false
    }

    /**
     * Состояние автозапуска Xiaomi (`"on"` / `"off"` / `"unknown"`). На других телефонах ограничение
     * автозапуска не требуется — возвращаем `"on"`, чтобы не пугать лишним предупреждением.
     */
    fun autostart(context: Context): String {
        if (!isXiaomi()) return "on"
        return try {
            val ops = context.getSystemService(AppOpsManager::class.java) ?: return "unknown"
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            // Внутренний код OP_AUTO_START в MIUI/HyperOS.
            when (method.invoke(ops, 10008, Process.myUid(), context.packageName) as? Int) {
                AppOpsManager.MODE_ALLOWED -> "on"
                AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> "off"
                else -> "unknown"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    /** Открыть системный экран починки: `"allow"`, `"autostart"` или `"battery"`. */
    fun openFix(context: Context, what: String) {
        val candidates: List<Intent> = when (what) {
            "allow" -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
            "autostart" -> listOf(
                Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")),
            )
            "battery" -> listOf(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
            else -> emptyList()
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        for (intent in candidates + fallback) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
    }

    /** `DeviceState['notice']` для `apps/web/src/app/android.ts` (FRONT.md §E). */
    fun toJson(context: Context): JSONObject = JSONObject()
        .put("allowed", Notices.allowed(context))
        .put("battery", batteryUnrestricted(context))
        .put("autostart", autostart(context))
        .put("live", LiveService.state.value)
        .put("last", Notices.lastIso(context) ?: JSONObject.NULL)
        .put("test", Notices.testMs(context) ?: JSONObject.NULL)
}
