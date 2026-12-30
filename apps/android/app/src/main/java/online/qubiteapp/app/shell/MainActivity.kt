package online.qubiteapp.app.shell

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import online.qubiteapp.app.QubiteApp
import online.qubiteapp.app.SITE
import online.qubiteapp.app.copy.Copier
import online.qubiteapp.app.copy.CopyActivity
import online.qubiteapp.app.copy.CopyJobs
import online.qubiteapp.app.dev.LabActivity
import online.qubiteapp.app.ink.hand.HandPanel
import online.qubiteapp.app.ink.hand.HandWriting
import online.qubiteapp.app.ink.hand.MyHand
import online.qubiteapp.app.ink.model.InkStore
import online.qubiteapp.app.ink.model.Paper
import online.qubiteapp.app.ink.screen.EditorActivity
import online.qubiteapp.app.ink.screen.LibraryActivity
import online.qubiteapp.app.ink.sync.InkSync
import online.qubiteapp.app.ink.sync.Shelf
import online.qubiteapp.app.ink.tour.Topics
import online.qubiteapp.app.ui.Bar
import online.qubiteapp.app.ui.ButtonKind
import online.qubiteapp.app.ui.FloatingPanel
import online.qubiteapp.app.ui.Keep
import online.qubiteapp.app.ui.LocalColors
import online.qubiteapp.app.ui.Motion
import online.qubiteapp.app.ui.Notice
import online.qubiteapp.app.ui.QButton
import online.qubiteapp.app.ui.QText
import online.qubiteapp.app.ui.QubiteTheme
import online.qubiteapp.app.ui.ThemeChoice
import org.json.JSONObject

/** Весь Qubite: сайт в окне приложения. «Рисование» сайт открывает нативным экраном через мост [Bridge]. */
class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var frame: FrameLayout
    private var offline by mutableStateOf(false)
    /** Страница ещё ничего не нарисовала: поверх неё — своя заставка, такая же, как у сайта. */
    private var waiting by mutableStateOf(true)
    /** Растёт после отправки: место для письма пора очистить. */
    private var cleared by mutableIntStateOf(0)
    /** «Позже»: до следующего запуска не напоминать. */
    private var later by mutableStateOf(false)
    private var pickFiles: ValueCallback<Array<Uri>>? = null
    private var askedByPage: PermissionRequest? = null
    private var askedPlace: Pair<String, GeolocationPermissions.Callback>? = null

    private val files = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pickFiles?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data) ?: result.data?.clipData?.let { clip -> Array(clip.itemCount) { clip.getItemAt(it).uri } })
        pickFiles = null
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        askedByPage?.let { if (ok) it.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else it.deny() }
        askedByPage = null
    }
    private val place = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { ok ->
        askedPlace?.let { (origin, answer) -> answer.invoke(origin, ok.values.any { it }, false) }
        askedPlace = null
    }

    private val notices = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        Notices.turn(this, true); tellDevice()
        // Android больше не спрашивает — разрешить можно только в его настройках.
        if (!ok) startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }
    /** Предложить уведомления: один раз, когда человек уже вошёл. */
    private var offering by mutableStateOf(false)
    private fun turnNotices(on: Boolean) {
        offering = false
        if (on && Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) { notices.launch(Manifest.permission.POST_NOTIFICATIONS); return }
        Notices.turn(this, on); tellDevice()
    }
    private fun tellDevice() { if (ours(web.url?.toUri())) web.evaluateJavascript("window.dispatchEvent(new Event('qubite:device'))", null) }

    /** PDF из раздела «Рисование»: тетрадь из него делает экран рисования. */
    private val pdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(Intent(this, LibraryActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        frame = FrameLayout(this)
        web = WebView(this)
        setUp(web)
        val full = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        frame.addView(web, full)
        frame.addView(ComposeView(this).apply { setContent { QubiteTheme { Over() } } }, FrameLayout.LayoutParams(full))
        setContentView(frame)
        paint(ThemeChoice.dark(this) ?: (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES))
        ViewCompat.setOnApplyWindowInsetsListener(web) { _, insets ->
            bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            place()
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this) { if (hand != null) closeHand("done") else if (web.canGoBack() && !offline) web.goBack() else moveTaskToBack(true) }
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        val path = path(intent)
        if (path != null && savedInstanceState == null) web.loadUrl(SITE + path) else if (web.url == null) web.loadUrl(SITE + "/home")
        // Настройки показывают ход обновления, живую связь и замер пробного уведомления.
        lifecycleScope.launch { Updates.state.collect { tellDevice() } }
        lifecycleScope.launch { Copier.state.map { Triple(it.step, it.stop, (it.part * 100).toInt()) }.distinctUntilChanged().collect { tellDevice() } }
        lifecycleScope.launch { LiveService.state.collect { tellDevice() } }
        lifecycleScope.launch { Notices.changed.collect { tellDevice() } }
        lifecycleScope.launch { SiteCache.refresh(applicationContext) }
        CopyJobs.resume(applicationContext)
        // Сеть вернулась — страница открывается сама, без кнопки «Повторить».
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(connection)
    }

    /** Раздел сайта, который просят открыть: значок раздела, уведомление, рисунок. */
    private fun path(intent: Intent?) = intent?.getStringExtra(PATH)?.takeIf { it.startsWith("/") && !it.startsWith("//") }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val path = path(intent) ?: return
        val load = { web.loadUrl(SITE + path) }
        // Сайт уже открыт — он перейдёт сам, без загрузки заново.
        if (offline || !ours(web.url?.toUri())) load() else web.evaluateJavascript("window.qubiteGo ? (window.qubiteGo(${JSON(path)}), 1) : 0") { if (it != "1") load() }
    }

    private var bars = Insets.NONE
    /** Высота панели письма: сайт поджимается над ней, как над клавиатурой. */
    private var handHeight = 0
    /** Звать не из раскладки: просьба пересчитать размеры там теряется. */
    private fun place() {
        (web.layoutParams as FrameLayout.LayoutParams).setMargins(bars.left, bars.top, bars.right, maxOf(bars.bottom, handHeight))
        web.requestLayout()
    }

    // ------------------------------------------------------------ письмо от руки

    /** Открыта панель письма: пишем в поле сайта. */
    private var hand by mutableStateOf<HandWriting?>(null)

    private fun openHand() {
        // Перешли в другое поле: прошлое написанное — не для него.
        hand?.let { it.reset(); cleared++; return }
        hand = HandWriting(this, lifecycleScope) { text -> tellHand(JSONObject().put("text", text)) }
    }
    /** [how] — `done` или `keyboard`: сайт вернёт полю обычную клавиатуру. */
    private fun closeHand(how: String, tell: Boolean = true) {
        if (hand == null) return
        hand = null; handHeight = 0; place()
        if (tell) tellHand(JSONObject().put("closed", how))
    }
    private fun tellHand(what: JSONObject) = web.evaluateJavascript("window.dispatchEvent(new CustomEvent('qubite:hand', { detail: $what }))", null)

    private val connection = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, now: NetworkCapabilities) {
            if (now.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) runOnUiThread { if (offline && !isDestroyed) web.reload() }
        }
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        // Вернулись с экрана рисования: документу пора обновить картинку.
        if (ours(web.url?.toUri())) web.evaluateJavascript("window.dispatchEvent(new Event('qubite:drawing'))", null)
        InkSync.poke(this, (application as QubiteApp).scope, wait = 1_500)
        // Могли что-то разрешить в настройках Android; колокольчик на экране — системные уведомления не нужны.
        lifecycleScope.launch { Updates.check(applicationContext) }
        lifecycleScope.launch { SiteCache.refresh(applicationContext) }
        LiveService.sync(this)
        tellDevice(); Notices.watching = true; Notices.soon(this); Outbox.later(this)
    }
    override fun onPause() {
        Notices.watching = false
        // Иначе вход, сделанный минуту назад, пропадёт, если систему закроет приложение.
        CookieManager.getInstance().flush()
        super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); web.saveState(outState) }
    override fun onDestroy() { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(connection); frame.removeView(web); web.destroy(); super.onDestroy() }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUp(web: WebView) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
            // Размер текста — как на сайте: раскладка рассчитана на него.
            textZoom = 100
        }
        web.setBackgroundColor(Color.TRANSPARENT)
        web.isVerticalScrollBarEnabled = false
        CookieManager.getInstance().setAcceptCookie(true)
        web.addJavascriptInterface(Bridge(), "QubiteAndroid")
        web.webViewClient = Client()
        web.webChromeClient = Chrome()
        web.setDownloadListener { url, _, disposition, type, _ -> download(url, disposition, type) }
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                    if (ours(request.url)) SiteCache.serve(applicationContext, request.url) else null
            })
        } catch (_: RuntimeException) {}
    }

    /** Фон и значки системных полос — в тон теме сайта. */
    private fun paint(dark: Boolean) {
        frame.setBackgroundColor(if (dark) 0xFF100F0D.toInt() else 0xFFF3EEE5.toInt())
        WindowCompat.getInsetsController(window, frame).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark }
    }

    private val site = SITE.toUri()
    private fun ours(uri: Uri?) = uri != null && uri.scheme == site.scheme && uri.authority == site.authority

    /** Открыт наш сайт, а не страница входа через другой сервис: мост отвечает только ему. */
    @Volatile private var home = false

    private inner class Client : WebViewClient() {
        private var failed = false
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Вход через другие сервисы — цепочка переходов со своего сайта: она остаётся внутри, чтобы cookie сошлись.
            if (ours(request.url) || request.isRedirect || !ours(view.url?.toUri())) return request.url.scheme !in setOf("http", "https") && outside(request.url)
            return outside(request.url)
        }
        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) { failed = false; home = ours(url?.toUri()) }
        /** Обложки рисунков и скачанные в фоне файлы сборки отдаём с диска, без сети. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (!ours(request.url)) return null
            val path = request.url.path.orEmpty()
            if (path.startsWith(COVERS)) {
                val file = try { InkStore.of(this@MainActivity).cover(path.removePrefix(COVERS)) } catch (_: IllegalArgumentException) { null }
                return if (file?.exists() == true) WebResourceResponse("image/webp", null, 200, "OK", mapOf("Cache-Control" to "private, max-age=86400"), file.inputStream())
                    else WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArray(0).inputStream())
            }
            return SiteCache.serve(this@MainActivity, request.url)
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) { failed = true; offline = true }
        }
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && response.statusCode >= 502) { failed = true; offline = true }
        }
        override fun onPageCommitVisible(view: WebView, url: String?) { waiting = false }
        override fun onPageFinished(view: WebView, url: String?) {
            waiting = false
            if (!failed) offline = false
            // Кто вошёл — нужно рисованию: у каждого аккаунта свои тетради.
            if (ours(url?.toUri())) view.evaluateJavascript(WHO, null)
        }
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { recreate(); return true }
    }

    private fun outside(uri: Uri): Boolean {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) } catch (_: ActivityNotFoundException) { toast("Нет приложения, чтобы открыть ссылку") }
        return true
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, answer: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            pickFiles?.onReceiveValue(null); pickFiles = answer
            val intent = params.createIntent().apply { if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true) }
            return try { files.launch(intent); true } catch (_: ActivityNotFoundException) { pickFiles = null; false }
        }
        override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread {
            if (!ours(request.origin) || PermissionRequest.RESOURCE_AUDIO_CAPTURE !in request.resources) request.deny()
            else if (granted(Manifest.permission.RECORD_AUDIO)) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            else { askedByPage = request; microphone.launch(Manifest.permission.RECORD_AUDIO) }
        }
        override fun onGeolocationPermissionsShowPrompt(origin: String, answer: GeolocationPermissions.Callback) {
            if (!ours(origin.toUri())) answer.invoke(origin, false, false)
            else if (granted(Manifest.permission.ACCESS_COARSE_LOCATION)) answer.invoke(origin, true, false)
            else { askedPlace = origin to answer; place.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) }
        }
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** Собранное на странице (`blob:`) забираем через мост и кладём в «Загрузки», а то, что лежит на сервере, качает сам Android. */
    private fun download(url: String, disposition: String?, type: String?) {
        if (!url.startsWith("blob:")) { if (ours(url.toUri())) toast(Downloads.fetch(this, url, disposition, type)) else outside(url.toUri()); return }
        val name = URLUtil.guessFileName(url, disposition, type)
        web.evaluateJavascript("""(async () => { try {
            const b = await (await fetch(${JSON(url)})).blob();
            const a = [...document.querySelectorAll('a[download]')].find((x) => x.href === ${JSON(url)});
            const r = new FileReader();
            r.onload = () => QubiteAndroid.save((a && a.download) || ${JSON(name)}, b.type, String(r.result).split(',')[1] || '');
            r.readAsDataURL(b);
        } catch (e) { QubiteAndroid.save('', '', ''); } })()""", null)
    }
    private fun JSON(text: String) = org.json.JSONObject.quote(text)

    private fun saveFile(name: String, type: String, data: String) {
        if (name.isEmpty()) { toast("Не удалось скачать файл"); return }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name.replace(Regex("[\\\\/:*?\"<>|]"), " ").take(120))
            if (type.isNotEmpty()) put(MediaStore.Downloads.MIME_TYPE, type.substringBefore(';'))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        val ok = uri != null && try { contentResolver.openOutputStream(uri)!!.use { it.write(Base64.decode(data, Base64.DEFAULT)) }; true } catch (_: Exception) { false }
        toast(if (ok) "Сохранено в «Загрузки»: $name" else "Не удалось скачать файл")
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** Мост для сайта: `window.QubiteAndroid`. Другие сайты в этом окне не открываются, а при входе через сервис — не ждут его. */
    @Suppress("unused")
    private inner class Bridge {
        private fun ui(action: () -> Unit) = runOnUiThread { if (ours(web.url?.toUri())) action() }

        @JavascriptInterface fun version(): String = online.qubiteapp.app.BuildConfig.VERSION_NAME
        @JavascriptInterface fun openDrawing() = ui { startActivity(Intent(this@MainActivity, LibraryActivity::class.java)) }
        @JavascriptInterface fun openInk(id: String) = ui { EditorActivity.open(this@MainActivity, id) }
        /** Открыть найденное: лист и место на нём, в единицах листа. */
        @JavascriptInterface fun openInkAt(id: String, page: String, x: Float, y: Float, w: Float, h: Float) = ui { EditorActivity.open(this@MainActivity, id, page, floatArrayOf(x, y, w, h)) }
        /** Тетради для раздела сайта. Зовут не с главного потока. */
        @JavascriptInterface fun inkList(): String = if (!home) "{}" else Shelf.json(this@MainActivity)
        @JavascriptInterface fun createInk(kind: String, paper: String) = ui { Shelf.create(this@MainActivity, kind == "canvas", Paper.of(paper)) }
        @JavascriptInterface fun importInk() = ui { pdf.launch(arrayOf("application/pdf")) }
        @JavascriptInterface fun renameInk(id: String, title: String) = ui { Shelf.rename(this@MainActivity, id, title) }
        /** В корзину; то, что уже в ней, — насовсем. */
        @JavascriptInterface fun deleteInk(id: String) = ui { Shelf.delete(this@MainActivity, id) }
        @JavascriptInterface fun restoreInk(id: String) = ui { Shelf.restore(this@MainActivity, id) }
        /** Папка; пустая строка — достать из папки. */
        @JavascriptInterface fun moveInk(id: String, folder: String) = ui { Shelf.move(this@MainActivity, id, folder) }
        /** Поля сайта коснулись стилусом: открыть под сайтом место для письма. Написанное уходит событием `qubite:hand`. */
        @JavascriptInterface fun writeByHand() = ui { openHand() }
        @JavascriptInterface fun closeHand() = ui { closeHand("done", tell = false) }
        /** Прописи: по ним программа учится читать почерк. */
        @JavascriptInterface fun openCopybook() = ui { EditorActivity.open(this@MainActivity, MyHand.openBook(this@MainActivity)) }
        /** Открыть живую пробу обучения в Рисовании по ключу темы (иначе — просто Рисование). */
        @JavascriptInterface fun openTour(topic: String) = ui {
            val found = Topics.of(topic)?.takeIf { it.task != null }
            if (found != null) startActivity(EditorActivity.practice(this@MainActivity, found.key))
            else openDrawing()
        }
        /** Новый рисунок для документа: ID даёт сайт, чтобы сразу поставить блок. */
        @JavascriptInterface fun newInk(id: String, title: String, canvas: Boolean) = ui {
            val uuid = try { java.util.UUID.fromString(id).toString() } catch (_: IllegalArgumentException) { return@ui }
            InkStore.of(this@MainActivity).create(title.ifBlank { "Рисунок" }, canvas, online.qubiteapp.app.ink.model.InkSettings.of(this@MainActivity).paper, uuid)
            EditorActivity.open(this@MainActivity, uuid)
        }
        @JavascriptInterface fun setTheme(dark: Boolean) = ui { ThemeChoice.save(this@MainActivity, dark); paint(dark) }
        @JavascriptInterface fun signedIn(account: String) = ui {
            try { if (InkStore.signedIn(this@MainActivity, account)) InkSync.poke(this@MainActivity, (application as QubiteApp).scope, wait = 0) } catch (_: IllegalArgumentException) {}
            if (Notices.ask(this@MainActivity)) offering = true
            LiveService.sync(this@MainActivity)
            lifecycleScope.launch { SiteCache.refresh(applicationContext) }
            Outbox.later(this@MainActivity)
        }
        /** Настройки → Планшет: что включено здесь. Зовут не с главного потока. */
        @JavascriptInterface fun device(): String = if (!home) "" else deviceState(this@MainActivity)
        @JavascriptInterface fun setNotices(on: Boolean) = ui { turnNotices(on) }
        /** Починить уведомления: `"allow"`, `"autostart"` (Xiaomi) или `"battery"`. */
        @JavascriptInterface fun fixNotice(what: String) = ui {
            if (what == "allow" && Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                notices.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                NoticeHealth.openFix(this@MainActivity, what)
            }
        }
        /** Переключатель «Всегда на связи» (служба в фоне с WebSocket). */
        @JavascriptInterface fun setLive(on: Boolean) = ui { Notices.setLive(this@MainActivity, on) }
        /** Отправить пробное уведомление и замерить задержку; итог — событие `qubite:device`. */
        @JavascriptInterface fun testNotice() = ui { lifecycleScope.launch { Notices.sendTest(applicationContext) } }
        /** «Для разработки»: записать свои жесты, посмотреть версию. */
        @JavascriptInterface fun openLab() = ui { LabActivity.open(this@MainActivity) }
        /** Копия телефона на Диске: сколько скопировано, что и когда копировать. */
        @JavascriptInterface fun openCopy() = ui { startActivity(Intent(this@MainActivity, CopyActivity::class.java)) }
        /** Выключить автоматическую копию новых фото и видео из раздела «Фото». */
        @JavascriptInterface fun disableCopyAuto() = ui { CopyJobs.disableAuto(this@MainActivity); tellDevice() }
        @JavascriptInterface fun openPhoneInbox() = ui { startActivity(Intent(this@MainActivity, PhoneInboxActivity::class.java)) }
        @JavascriptInterface fun pinSection(path: String) = ui { Section.of(path)?.pin(this@MainActivity) }
        @JavascriptInterface fun pinWidget() = ui { NoteWidget.pin(this@MainActivity) }
        /** Есть ли новая версия приложения; ответ — событие `qubite:device`. */
        @JavascriptInterface fun checkUpdate() = ui { lifecycleScope.launch { Updates.check(applicationContext, asked = true) } }
        @JavascriptInterface fun installUpdate() = ui { Updates.install(application as QubiteApp) }
        @JavascriptInterface fun save(name: String, type: String, data: String) = ui { saveFile(name, type, data) }
        /** Открыть файл сайта (`/api/…`) в другой программе: PDF окно сайта показать не умеет. */
        @JavascriptInterface fun openFile(path: String, name: String, type: String) = ui {
            if (path.startsWith("/api/")) lifecycleScope.launch { toast("Открываю «$name»"); Downloads.open(this@MainActivity, path, name, type)?.let(::toast) }
        }
    }

    @Composable
    private fun Over() {
        val c = LocalColors.current
        AnimatedVisibility(waiting && !offline, enter = EnterTransition.None, exit = fadeOut(Motion.sheet)) { Waiting({ web.reload() }) { startActivity(Intent(this@MainActivity, LibraryActivity::class.java)) } }
        if (offline) Box(Modifier.fillMaxSize().background(c.bg).padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                QText("НЕТ СЕТИ", QText.dots, c.ink)
                QText("Рисовать можно и так: всё сохранится на устройстве и отправится само.", QText.body.copy(textAlign = TextAlign.Center), c.mute, Modifier.widthIn(max = 420.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    QButton("Рисование", { startActivity(Intent(this@MainActivity, LibraryActivity::class.java)) }, kind = ButtonKind.Fill)
                    QButton("Повторить", { web.reload() })
                }
            }
        }
        val scope = rememberCoroutineScope()
        Box(Modifier.fillMaxSize()) {
            Keep(hand) { writing ->
                Bar(close = { closeHand("done") }) {
                    HandPanel(writing, { closeHand("keyboard") }, {
                        scope.launch { writing.settle(); tellHand(JSONObject().put("text", writing.text).put("send", true)); writing.reset(); cleared++ }
                    }, { closeHand("done") }, Modifier.onSizeChanged { handHeight = it.height; frame.post { place() } }.navigationBarsPadding(), cleared)
                }
            }
            Keep(offering && !offline) {
                Notice({ turnNotices(false) }) {
                    FloatingPanel {
                        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QText("Присылать сюда напоминания о делах?", QText.ui, c.ink, Modifier.weight(1f, fill = false))
                            QButton("Не надо", { turnNotices(false) }, kind = ButtonKind.Quiet)
                            QButton("Присылать", { turnNotices(true) }, kind = ButtonKind.Fill)
                        }
                    }
                }
            }
            val news by Updates.state.collectAsState()
            Keep(!later && !offering && news.update != null) { Notice({ later = true }) { UpdateCard(news, { Updates.install(application as QubiteApp) }) { later = true } } }
        }
    }

    companion object {
        private const val PATH = "path"
        /** Открыть Qubite на странице сайта: `/today`, `/ink/…`. */
        fun intent(context: Context, path: String): Intent = Intent(context, MainActivity::class.java).putExtra(PATH, path).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun open(context: Context, path: String) = context.startActivity(intent(context, path))

        private const val COVERS = "/__ink/cover/"
        /** Сайт старой версии сам аккаунт не назовёт — спросим его же сессией. */
        private const val WHO = "fetch('/api/auth/me', { credentials: 'include' }).then((r) => r.ok ? r.json() : null).then((m) => { const id = m && (m.id || m.account_id || (m.account && m.account.id)); if (id) QubiteAndroid.signedIn(id); }).catch(() => {});" +
            "try { QubiteAndroid.setTheme(document.documentElement.dataset.theme !== 'light'); } catch (e) {}"
    }
}
