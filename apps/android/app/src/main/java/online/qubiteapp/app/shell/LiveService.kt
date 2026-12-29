package online.qubiteapp.app.shell

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import online.qubiteapp.app.R
import online.qubiteapp.app.ink.sync.Api
import org.json.JSONObject

/** Чистая логика задержки переподключения и разбора сообщений WebSocket (проверяется в ShellTest). */
object LiveBackoff {
    private val STEPS = longArrayOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 60_000L)

    fun delayMs(attempt: Int): Long = STEPS[attempt.coerceIn(0, STEPS.lastIndex)]

    fun messageType(text: String): String = try {
        JSONObject(text).optString("type")
    } catch (_: Exception) {
        ""
    }
}

/**
 * Живая связь с сервером Qubite: держит WebSocket `/api/v1/sync/ws` в фоне, чтобы уведомления и
 * напоминания приходили на телефон сразу, не дожидаясь 15-минутного опроса (который Xiaomi часто
 * усыпляет). Тихое постоянное уведомление «На связи» без звука и вибрации.
 */
class LiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: WebSocket? = null
    private var retryJob: Job? = null
    private var attempts = 0
    private var stopped = false
    private var registered = false

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, now: NetworkCapabilities) {
            if (now.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && state.value != "on") {
                attempts = 0
                schedule(0)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
            registered = true
        } catch (error: RuntimeException) {
            Log.w(TAG, "не удалось подписаться на сеть", error)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || !Notices.liveWanted(this) || !Notices.wanted(this) || !Api(this).signedIn) {
            halt()
            return START_NOT_STICKY
        }
        stopped = false
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        try {
            ServiceCompat.startForeground(this, NOTE_ID, notification(), type)
        } catch (error: Exception) {
            Log.w(TAG, "не удалось запустить службу в фоне", error)
            halt()
            return START_NOT_STICKY
        }
        if (socket == null) {
            setState("waiting")
            connect()
        }
        return START_STICKY
    }

    private fun connect() {
        if (stopped) return
        val api = Api(this)
        if (!Notices.liveWanted(this) || !Notices.wanted(this) || !api.signedIn) {
            halt()
            return
        }
        socket?.cancel()
        setState("waiting")
        val ws = api.socket("/api/v1/sync/ws", object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket || stopped) return
                when (LiveBackoff.messageType(text)) {
                    "ready" -> {
                        attempts = 0
                        setState("on")
                        scope.launch { Notices.refresh(applicationContext) }
                    }
                    "changed" -> {
                        scope.launch { Notices.refresh(applicationContext) }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket) return
                socket = null
                if (code == CLOSE_FORBIDDEN || stopped) halt() else reconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket) return
                socket = null
                val status = response?.code
                if (status == 401 || status == 403 || stopped) {
                    Log.i(TAG, "живая связь закрыта сервером: $status")
                    halt()
                } else {
                    Log.d(TAG, "разрыв связи, переподключаюсь: ${t.message}")
                    reconnect()
                }
            }
        })
        socket = ws
    }

    private fun reconnect() {
        if (stopped) return
        setState("waiting")
        val wait = LiveBackoff.delayMs(attempts)
        attempts++
        schedule(wait)
    }

    private fun schedule(delayMs: Long) {
        retryJob?.cancel()
        retryJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            connect()
        }
    }

    private fun halt() {
        stopped = true
        retryJob?.cancel()
        socket?.close(1000, "off")
        socket = null
        setState("off")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopped = true
        retryJob?.cancel()
        socket?.cancel()
        socket = null
        if (registered) {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
            } catch (_: RuntimeException) {}
            registered = false
        }
        scope.cancel()
        setState("off")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Живая связь", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Держит связь с сервером, чтобы уведомления приходили сразу"
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            this,
            NOTE_ID,
            MainActivity.intent(this, "/settings").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bell)
            .setColor(0xFFF7883E.toInt())
            .setContentTitle("На связи")
            .setContentText("Уведомления Qubite приходят сразу")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "QubiteLive"
        private const val START = "start"
        private const val STOP = "stop"
        private const val CHANNEL = "live"
        private const val NOTE_ID = 8
        private const val CLOSE_FORBIDDEN = 4403

        private val now = MutableStateFlow("off")
        /** `"on"` — WebSocket готов, `"waiting"` — подключается, `"off"` — выключено. */
        val state: StateFlow<String> = now
        private fun setState(value: String) {
            if (now.value != value) now.value = value
        }

        /** Запустить или остановить службу в соответствии с настройками и входом. */
        fun sync(context: Context) {
            val app = context.applicationContext
            val want = Notices.wanted(app) && Notices.liveWanted(app) && Api(app).signedIn
            if (!want) {
                if (now.value != "off") {
                    try {
                        app.stopService(Intent(app, LiveService::class.java))
                    } catch (_: RuntimeException) {}
                    setState("off")
                }
                return
            }
            val intent = Intent(app, LiveService::class.java).setAction(START)
            try {
                ContextCompat.startForegroundService(app, intent)
            } catch (error: Exception) {
                if (Build.VERSION.SDK_INT >= 31 && error is ForegroundServiceStartNotAllowedException) {
                    Log.i(TAG, "Android запретил запуск службы из фона: подключусь при открытии")
                } else {
                    Log.w(TAG, "не удалось запустить живую связь", error)
                }
            }
        }
    }
}
