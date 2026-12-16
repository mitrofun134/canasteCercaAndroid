package ar.canastacerca

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Приложение — оболочка над сайтом Canasta Cerca: один WebView на весь экран.
 *
 * Корзину, адрес, способы оплаты и покупки сайт хранит сам (localStorage). Здесь только то, чего WebView не умеет
 * без помощи: строка состояния в цвет шапки сайта, Firu вместо белого экрана при запуске, «назад» закрывает панели
 * сайта и листает его историю, «потянуть вниз — обновить», разрешения на камеру (сканер) и геолокацию — только нашему
 * сайту, ссылки наружу (WhatsApp, карты, сайты сетей), наши ссылки canastacerca.com — сразу здесь (App Links),
 * мост window.CanastaApp (docs/specs/mobile.md §3.2 в веб-проекте), флаги и обязательное обновление из /api/config
 * (§3.6), экран «сайт не открылся» (и когда сеть «висит» — первого кадра нет 30 с) и экран «обновите WebView» на WebView
 * ниже BuildConfig.MIN_WEBVIEW. Поле для другой ссылки на сервер на экране ошибки — только в отладочной сборке.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var pull: SitePull
    private lateinit var statusBg: View
    private lateinit var content: View
    private lateinit var loading: FrameLayout
    private lateinit var progress: ProgressBar
    private lateinit var errorPanel: View
    private lateinit var errorDetail: TextView
    private lateinit var serverInput: EditText
    private lateinit var updatePanel: View
    private lateinit var freeze: ImageView

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    /** Адрес страницы, которая не открылась: пока она на экране, панель ошибки не прячем. */
    private var errorShownFor: String? = null
    private var clearHistoryOnLoad = false
    private var bridgeScript: ScriptHandler? = null

    /* Обновление сайта (docs/specs/mobile.md §3.1): каждые CHECK_EVERY_MS, при возврате в приложение и после загрузки
       страницы сверяем версию страницы с сервером; вышла новая — перезагружаем, когда человек ничего не делает. */
    private val main = Handler(Looper.getMainLooper())
    private var lastCheck = 0L
    private var pageReady = false
    private var reloadPending = false
    /** Версия сервера, ради которой уже перезагружали: второй раз ради неё не перезагружаем (защита от круга). */
    private var updatedFor: String? = null
    private val periodicCheck: Runnable = object : Runnable {
        override fun run() {
            checkSiteVersion()
            main.postDelayed(this, CHECK_EVERY_MS)
        }
    }
    private val retryReload = Runnable { reloadWhenSafe() }

    /** Процесс сайта (renderer WebView) умер: этот WebView больше трогать нельзя, экран пересоздаётся. */
    private var webGone = false

    /** Страница перезагружается под снимком (freshReload): ждём, пока сайт дорисуется (SETTLED). */
    private var frozen = false
    private var settleDeadline = 0L
    private val settleCheck = Runnable { checkSettled() }
    private val unfreezeLater = Runnable { unfreeze() }

    /** Приложение на экране (между onStart и onStop). Свёрнутое обновляем сразу: его никто не видит. */
    private var shown = false

    /** Последнее касание экрана: на экране сайт перезагружаем только после IDLE_MS без касаний. */
    private var lastTouch = 0L

    /**
     * Firu при запуске — пока скрипты сайта не выполнились (document.readyState ≠ loading), но не дольше SPLASH_MAX_MS
     * после первого кадра. Раньше Firu уходил на первом кадре, а сайт к этому времени рисует сохранённую главную
     * (cc-home-snap), которая ещё не нажимается: на слабом телефоне — секунды «зависшего» экрана.
     */
    private val readyCheck = Runnable { checkReady() }
    private val splashTimeout = Runnable { leaveSplash(null) }

    /**
     * Заставка с Firu (T13, design/specs/ARRANQUE.md §4): прозрачный WebView с assets/splash/splash.html поверх сайта, в
     * R.id.loading. null — заставки нет: тёплый запуск, уже ушла, экран ошибки или старого WebView.
     */
    private var splashWeb: WebView? = null

    /** Системную заставку держим, пока splash.html не нарисовала первый кадр (их кадр 0 одинаковый — склейки не видно). */
    private var keepSystemSplash = false
    private val releaseSystemSplash = Runnable { keepSystemSplash = false }

    /** Когда splash.html показалась на экране: выход — не раньше SPLASH_MIN_MS от этого, чтобы не оборвать прыжок Firu. */
    private var splashShownAt = 0L

    /** Выход заставки уже назначен: второй ready() и таймаут ничего не делают. */
    private var splashLeaving = false

    /** SPLASH_MAX_MS после первого кадра сайта уже отсчитывается. */
    private var splashTimerOn = false
    private val removeSplashLater = Runnable { removeSplash() }

    /** Сайт не отвечает на касания (onRenderProcessUnresponsive): с какого сигнала; 0 — отвечает. */
    private var unresponsiveSince = 0L
    private var hangReported = false

    /**
     * Первый кадр сайта не пришёл за FIRST_FRAME_MS (W329 п. 5): сеть «висит» — соединение не обрывается, а ждёт, и
     * WebView сам сдаётся через минуту и больше, всё это время на экране Firu. Тогда — экран «No pudimos abrir…».
     */
    private val firstFrameTimeout = Runnable { onStalled() }

    /** Загрузку остановили по FIRST_FRAME_MS: её onPageFinished (ERR_ABORTED) не должен прятать экран ошибки. */
    private var stalled = false

    /**
     * WebView телефона ниже BuildConfig.MIN_WEBVIEW (ГД 25.11, W329 п. 3): сайт на нём пустой или разваливается
     * (`?.`/`??` — Chrome 80, `:has()` и `@container` — 105). Вместо сайта — экран «Actualizá …» с кнопкой в Google Play.
     * null — WebView подходит (или его версию не узнать).
     */
    private var oldWebView: PackageInfo? = null

    /** Раздел app из /api/config (§3.6), последний полученный: флаги и minVersion действуют и без сети. */
    private var appConfig = JSONObject()

    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null
    private var pendingCamera: PermissionRequest? = null

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        pendingGeo?.let { (origin, callback) -> callback.invoke(origin, result.values.any { it }, false) }
        pendingGeo = null
    }

    /**
     * «Leer el precio de la góndola» (T15): CanastaApp.readPrice({lang, gondola}) → экран камеры → ответ сайту событием
     * canastaapp {call: 'readPrice', ok, data: {price, edited, sure} | {error}}. Ждёт ответа один вызов; новый — отменяет
     * прежний (ok: false).
     */
    private var priceReply: JavaScriptReplyProxy? = null
    private val readPrice = registerForActivityResult(PriceReaderActivity.Read()) { r ->
        val reply = priceReply ?: return@registerForActivityResult
        priceReply = null
        val data = JSONObject()
        if (r.price != null) data.put("price", r.price).put("edited", r.edited).put("sure", r.sure)
        r.error?.let { data.put("error", it) }
        reply.postMessage(JSONObject().put("call", "readPrice").put("ok", r.price != null).put("data", data).toString())
    }

    /**
     * Голос для ассистента (T19): CanastaApp.listen({lang}) → панель «Te escucho…» (ListenActivity) → ответ сайту событием
     * canastaapp {call: 'listen', ok, data: {text} | {error}}. Ждёт ответа один вызов; новый — отменяет прежний (ok: false).
     */
    private var listenReply: JavaScriptReplyProxy? = null
    private val listen = registerForActivityResult(ListenActivity.Listen()) { r ->
        val reply = listenReply ?: return@registerForActivityResult
        listenReply = null
        val data = JSONObject()
        r.text?.let { data.put("text", it) }
        r.error?.let { data.put("error", it) }
        reply.postMessage(JSONObject().put("call", "listen").put("ok", r.text != null).put("data", data).toString())
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pendingCamera?.let { request ->
            if (granted) request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else request.deny()
        }
        pendingCamera = null
    }

    /**
     * «Назад», как в Chrome на телефоне: сначала закрывает открытую панель сайта (адрес, оплата, сканер, покупка —
     * всё это <dialog>), потом листает историю сайта, а с первой страницы — выход.
     */
    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (updatePanel.visibility == View.VISIBLE) {
                leave()
                return
            }
            if (errorPanel.visibility == View.VISIBLE || loading.visibility == View.VISIBLE) {
                historyBackOrLeave()
                return
            }
            web.evaluateJavascript(CLOSE_DIALOG) { closed -> if (closed != "true") historyBackOrLeave() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Системная заставка (T13): кадр 0 — синий, жёлтый круг и Firu; держим её, пока splash.html не нарисуется
        val systemSplash = installSplashScreen()
        // Строка состояния — в цвет шапки сайта (светлые значки), панель навигации — белая, как нижнее меню сайта
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        pull = findViewById(R.id.pull)
        statusBg = findViewById(R.id.status_bg)
        content = findViewById(R.id.content)
        loading = findViewById(R.id.loading)
        progress = findViewById(R.id.progress)
        errorPanel = findViewById(R.id.error)
        errorDetail = findViewById(R.id.error_detail)
        serverInput = findViewById(R.id.server_input)
        updatePanel = findViewById(R.id.update)
        freeze = findViewById(R.id.freeze)
        systemSplash.setKeepOnScreenCondition { keepSystemSplash }
        // Под системной заставкой уже тот же кадр splash.html — убираем её сразу, без системного затухания
        systemSplash.setOnExitAnimationListener { it.remove() }

        // Сайт — между строкой состояния и панелью навигации, а с открытой клавиатурой — над ней
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            statusBg.updateLayoutParams { height = bars.top }
            content.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        // В релизе адрес сайта — только из сборки: ссылку, вставленную в отладочной сборке, забываем
        if (!BuildConfig.DEBUG) prefs.edit().remove(KEY_SERVER).remove(KEY_SERVER_BUILD).apply()
        appConfig = runCatching { JSONObject(prefs.getString(KEY_APP_CONFIG, null) ?: "{}") }.getOrDefault(JSONObject())

        setUpWebView()
        setUpPull()
        setUpErrorPanel()
        setUpUpdatePanel()
        installBridge()
        watchRenderer()
        onBackPressedDispatcher.addCallback(this, back)
        oldWebView = webViewTooOld()
        applyAppConfig()
        fetchAppConfig()

        // Старый WebView: сайт не грузим — экран «Actualizá …». После обновления WebView из Play система сама
        // перезапускает приложение (процессы со старым WebView завершаются), и сайт откроется как обычно
        if (oldWebView != null) {
            hideSplash()
            return
        }
        // Холодный запуск — заставка с Firu; тёплый (экран пересоздан: шрифт, процесс сайта) — сразу сайт (ARRANQUE §2)
        if (savedInstanceState == null && updatePanel.visibility != View.VISIBLE) showSplash() else hideSplash()
        val link = linkFrom(intent)
        when {
            // Первый запуск после установки — сначала метки источника из Play (T23), не дольше InstallSource.WAIT_MS
            savedInstanceState == null -> withInstallSource(link ?: startUrl()) { web.loadUrl(it) }
            web.restoreState(savedInstanceState) == null -> web.loadUrl(startUrl())
        }
        watchFirstFrame()
    }

    /** Наша ссылка, пока приложение уже открыто (из WhatsApp, из пуша): открываем её здесь же. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (oldWebView != null) return
        linkFrom(intent)?.let {
            hideError()
            web.loadUrl(it)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWebView() {
        // В отладочной сборке сайт внутри приложения виден в Chrome на компьютере: chrome://inspect
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        // Ключ доступа (?k=…) сервер запоминает в cookie cc_k на 90 дней
        CookieManager.getInstance().setAcceptCookie(true)
        // Цвет фона сайта: без белой вспышки до первого кадра
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.canasta_background))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // корзина, адрес, способы оплаты, покупки — в localStorage
            mediaPlaybackRequiresUserGesture = false // видео с камеры в сканере штрихкода
            setGeolocationEnabled(true)
            // «Размер шрифта» из настроек телефона WebView умножает только на текст, а карточки и кнопки сайта заданы
            // в px: при крупном шрифте текст распирает блоки и на экран влезает мало. Сайт — в своём размере, как в
            // браузере; крупный шрифт для тех, кому он нужен, — со стороны сайта (W138)
            textZoom = 100
            // Масштаб пальцами, как в Chrome (T5, letra-grande.md §3): «рассмотреть мелкое» на товаре или чеке. Без кнопок
            // «+/−» на экране
            builtInZoomControls = true
            displayZoomControls = false
            // Ширина и initial-scale из meta viewport — как в Chrome. «Letra grande» меняет ширину страницы через meta (W239);
            // без этого WebView берёт только device-width, и сайт уходит в запасной CSS zoom. У всех страниц сайта meta
            // viewport есть — без неё страница стала бы шириной 980 px (проверено 22.11, `public/*.html`)
            useWideViewPort = true
            // Чтобы сервер отличал приложение от браузера; сайт узнаёт себя в приложении по CanastaApp.info()
            userAgentString = "$userAgentString CanastaCercaAndroid/${BuildConfig.VERSION_NAME}"
        }
        // Без «растягивания» страницы за край: у верха оно спорит с «потянуть — обновить» и страница дёргается (ГД 23.11)
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.webViewClient = SiteClient()
        web.webChromeClient = SiteChromeClient()
    }

    /**
     * «Потянуть вниз — обновить» (T3): только когда страница в самом верху, нет открытой панели и палец не в карусели,
     * не на карте, не в поле и не в области, которая листается сама. Это решает сайт (PULL_OK) в момент касания.
     */
    private fun setUpPull() {
        pull.setColorSchemeResources(R.color.canasta_celeste)
        pull.setProgressBackgroundColorSchemeResource(R.color.canasta_card)
        pull.scrollTarget = web
        pull.onTouchDown = { x, y, gesture ->
            web.evaluateJavascript("$PULL_OK($x,$y)") { answer -> pull.answer(gesture, answer == "true") }
        }
        pull.setOnRefreshListener {
            when {
                web.url.isNullOrEmpty() -> web.loadUrl(startUrl())
                errorPanel.visibility == View.VISIBLE -> retry()
                else -> freshReload()
            }
        }
    }

    private fun setUpErrorPanel() {
        findViewById<Button>(R.id.retry).setOnClickListener { retry() }
        val open = findViewById<Button>(R.id.open_server)
        val hint = findViewById<TextView>(R.id.error_hint)
        // Поле для другой ссылки на сервер (туннель npm run share) — только в отладочной сборке: в релизе это была бы
        // адресная строка, и чужой адрес получил бы камеру и местоположение (T4). В разметке оно скрыто
        if (!BuildConfig.DEBUG) {
            hint.setText(R.string.error_hint)
            return
        }
        hint.setText(R.string.error_hint_debug)
        for (id in intArrayOf(R.id.server_label, R.id.server_input, R.id.open_server)) {
            findViewById<View>(id).visibility = View.VISIBLE
        }
        open.setOnClickListener { openServer(serverInput.text.toString().trim()) }
        serverInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                open.performClick()
                true
            } else {
                false
            }
        }
    }

    /** Отладочная сборка: новая ссылка на сервер (обычно из `npm run share`, с ?k=…) — запоминаем и открываем. */
    private fun openServer(link: String) {
        if (!BuildConfig.DEBUG) return
        val uri = Uri.parse(link)
        if ((uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrEmpty()) {
            serverInput.error = getString(R.string.server_bad)
            return
        }
        prefs.edit()
            .putString(KEY_SERVER, link)
            .putString(KEY_SERVER_BUILD, buildFingerprint())
            .apply()
        clearHistoryOnLoad = true // «назад» не должен вести на старый сервер
        installBridge() // мост — только для нового адреса
        hideError()
        web.loadUrl(link)
    }

    /**
     * С чего начинать: из сборки — `canasta.baseUrl` и `canasta.accessKey` (ключ уходит как ?k=…). В отладочной сборке —
     * ссылка, вставленная на экране ошибки, если сборка с тех пор не поменяла адрес.
     */
    private fun startUrl(): String {
        if (BuildConfig.DEBUG) {
            val saved = prefs.getString(KEY_SERVER, null)
            if (saved != null && prefs.getString(KEY_SERVER_BUILD, null) == buildFingerprint()) return saved
        }
        val base = Uri.parse(BuildConfig.CANASTA_BASE_URL)
        val key = BuildConfig.CANASTA_ACCESS_KEY
        return if (key.isBlank()) base.toString() else base.buildUpon().appendQueryParameter("k", key).build().toString()
    }

    private fun buildFingerprint(): String = BuildConfig.CANASTA_BASE_URL + "|" + BuildConfig.CANASTA_ACCESS_KEY

    /**
     * T23: один раз — при первом запуске после установки (и после обновления на эту версию) — спросить у Google Play,
     * по какой ссылке поставили, и открыть первую страницу с метками (InstallSource): сайт запомнит первое касание (W539).
     * Ждём не дольше InstallSource.WAIT_MS (под заставкой); Play не ответил, приложение не из Play (adb, эмулятор CI) —
     * страница без меток. Больше не спрашиваем в любом случае: позже метки уже не первое касание.
     */
    private fun withInstallSource(url: String, go: (String) -> Unit) {
        if (prefs.getBoolean(InstallSource.KEY_DONE, false)) return go(url)
        prefs.edit().putBoolean(InstallSource.KEY_DONE, true).apply()
        var sent = false
        val finish = { referrer: String? ->
            if (!sent && !isFinishing && !isDestroyed) {
                sent = true
                go(InstallSource.withParams(url, InstallSource.params(referrer)))
            }
        }
        val client = runCatching { InstallReferrerClient.newBuilder(this).build() }.getOrNull() ?: return finish(null)
        main.postDelayed({
            finish(null)
            runCatching { client.endConnection() }
        }, InstallSource.WAIT_MS)
        runCatching {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(code: Int) {
                    val referrer = if (code == InstallReferrerClient.InstallReferrerResponse.OK) {
                        runCatching { client.installReferrer.installReferrer }.getOrNull()
                    } else {
                        null
                    }
                    runCatching { client.endConnection() }
                    main.post { finish(referrer) }
                }

                override fun onInstallReferrerServiceDisconnected() {
                    main.post { finish(null) }
                }
            })
        }.onFailure { finish(null) }
    }

    /**
     * Наш сайт: в релизе — только адрес из сборки (`BuildConfig.CANASTA_BASE_URL`), ему мост, камера и местоположение.
     * В отладочной — ещё и ссылка, вставленная на экране ошибки.
     */
    private fun siteBase(): Uri = Uri.parse(if (BuildConfig.DEBUG) startUrl() else BuildConfig.CANASTA_BASE_URL)

    private fun siteHost(): String? = siteBase().host

    /** «https://canastacerca.com» — для правил моста: он появляется только на страницах этого адреса. */
    private fun siteOrigin(): String {
        val uri = siteBase()
        val port = if (uri.port != -1) ":${uri.port}" else ""
        return "${uri.scheme}://${uri.host}$port"
    }

    /** Страница или запрос разрешения — от нашего сайта: та же схема, хост и порт. */
    private fun isSite(uri: Uri?): Boolean {
        if (uri == null) return false
        val site = siteBase()
        return uri.scheme == site.scheme && uri.host.equals(site.host, ignoreCase = true) && portOf(uri) == portOf(site)
    }

    private fun portOf(uri: Uri): Int = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80

    /**
     * Ссылка canastacerca.com, которой нас открыли (App Links, §3.5), — на адрес сайта из сборки. Ключ добавляем, если
     * cookie с ним ещё нет: человек мог поставить приложение и впервые открыть его ссылкой из WhatsApp.
     */
    private fun linkFrom(intent: Intent?): String? {
        val view = intent ?: return null
        if (view.action != Intent.ACTION_VIEW) return null
        val uri = view.data ?: return null
        if (uri.scheme != "https" || !uri.host.equals(LINK_HOST, ignoreCase = true)) return null
        val site = siteBase()
        val link = uri.buildUpon().scheme(site.scheme).encodedAuthority(site.encodedAuthority)
        val key = BuildConfig.CANASTA_ACCESS_KEY
        val hasCookie = CookieManager.getInstance().getCookie(siteOrigin())?.contains("cc_k=") == true
        if (key.isNotBlank() && !hasCookie && uri.getQueryParameter("k") == null) link.appendQueryParameter("k", key)
        return link.build().toString()
    }

    private fun historyBackOrLeave() {
        if (web.canGoBack()) {
            hideError()
            web.goBack()
        } else {
            leave()
        }
    }

    private fun leave() {
        back.isEnabled = false
        onBackPressedDispatcher.onBackPressed()
        back.isEnabled = true
    }

    /**
     * «Reintentar» и «потянуть» на экране ошибки: та же страница заново. Если первый кадр так и не пришёл (onStalled) или
     * страницы нет вовсе — заново по адресу, иначе reload(). И снова ждём первый кадр не дольше FIRST_FRAME_MS.
     */
    private fun retry() {
        val failed = errorShownFor
        val wasStalled = stalled
        hideError()
        val current = web.url
        if (wasStalled || current.isNullOrEmpty() || current == "about:blank") web.loadUrl(failed ?: startUrl()) else web.reload()
        watchFirstFrame()
    }

    /** Ждём первый кадр сайта (onPageCommitVisible) не дольше FIRST_FRAME_MS: запуск и «Reintentar». */
    private fun watchFirstFrame() {
        main.removeCallbacks(firstFrameTimeout)
        main.postDelayed(firstFrameTimeout, FIRST_FRAME_MS)
    }

    /** Первого кадра нет FIRST_FRAME_MS: загрузку останавливаем, вместо Firu — экран «No pudimos abrir…» с «Reintentar». */
    private fun onStalled() {
        if (webGone || errorPanel.visibility == View.VISIBLE || updatePanel.visibility == View.VISIBLE) return
        val url = web.url?.takeIf { it.isNotEmpty() && it != "about:blank" } ?: startUrl()
        Log.w(TAG, "нет первого кадра за ${FIRST_FRAME_MS / 1000} с: ${Uri.parse(url).path}")
        stalled = true
        web.stopLoading()
        showError(url, "sin respuesta en ${FIRST_FRAME_MS / 1000} s")
    }

    private fun showError(url: String, detail: String?) {
        main.removeCallbacks(firstFrameTimeout)
        errorShownFor = url
        // Адрес сервера и код ошибки (net::ERR_…, HTTP 401) — только в отладочной сборке; в релизе — ничего технического
        // (QA 22.11). Ключ на экран не выводим никогда
        if (BuildConfig.DEBUG) {
            val server = Uri.parse(startUrl()).buildUpon().clearQuery().build()
            errorDetail.text = getString(R.string.error_detail, server.toString(), detail.orEmpty())
            errorDetail.visibility = View.VISIBLE
        } else {
            errorDetail.visibility = View.GONE
        }
        progress.visibility = View.GONE
        hideSplash()
        unfreeze()
        errorPanel.visibility = View.VISIBLE
    }

    private fun hideError() {
        errorShownFor = null
        stalled = false
        errorPanel.visibility = View.GONE
    }

    /* ---------- Перезагрузка без мелькания ---------- */

    /**
     * «Потянуть — обновить» и обновление по версии: снимок экрана (PixelCopy) поверх WebView, под ним — FRESH_RELOAD.
     * Так не видно промежуточных кадров: заглушек сайта, другой шапки, пустого нижнего меню (ГД 23.11: «всё дёргается,
     * на доли секунды неопределённое состояние»). Снимок уходит, когда сайт дорисовался (checkSettled), но не позже 10 с.
     * auto — обновление по версии: с кругом сверху, чтобы было видно, почему пару секунд экран не нажимается.
     */
    private fun freshReload(auto: Boolean = false) {
        if (webGone) return
        if (auto) pull.isRefreshing = true
        val w = web.width
        val h = web.height
        if (frozen || w == 0 || h == 0) {
            web.evaluateJavascript(FRESH_RELOAD, null)
            return
        }
        val shot = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val at = IntArray(2)
        web.getLocationInWindow(at)
        val reload = { if (!webGone) web.evaluateJavascript(FRESH_RELOAD, null) }
        try {
            PixelCopy.request(window, Rect(at[0], at[1], at[0] + w, at[1] + h), shot, { result ->
                if (result == PixelCopy.SUCCESS && !webGone && !isDestroyed) {
                    freeze.animate().cancel()
                    freeze.setImageBitmap(shot)
                    freeze.alpha = 1f
                    freeze.visibility = View.VISIBLE
                    frozen = true
                    main.removeCallbacks(unfreezeLater)
                    main.postDelayed(unfreezeLater, 10_000L)
                }
                reload()
            }, main)
        } catch (e: IllegalArgumentException) {
            reload()
        }
    }

    /** Дорисовался ли сайт (SETTLED): да — убираем снимок чуть позже (догорят появления), нет — спросим через 100 мс. */
    private fun checkSettled() {
        if (!frozen) return
        if (webGone || SystemClock.elapsedRealtime() > settleDeadline) {
            unfreeze()
            return
        }
        web.evaluateJavascript(SETTLED) { ok ->
            if (ok == "true") main.postDelayed(unfreezeLater, 150L) else main.postDelayed(settleCheck, 100L)
        }
    }

    /** Снимок — плавно прочь (150 мс), круг «потянуть — обновить» — тоже. */
    private fun unfreeze() {
        main.removeCallbacks(settleCheck)
        main.removeCallbacks(unfreezeLater)
        pull.isRefreshing = false
        if (!frozen) return
        frozen = false
        freeze.animate().alpha(0f).setDuration(150L).withEndAction {
            freeze.visibility = View.GONE
            freeze.setImageDrawable(null)
        }.start()
    }

    /* ---------- Заставка с Firu (T13, design/specs/ARRANQUE.md §4; T11, docs/specs/carga.md §5) ---------- */

    /**
     * Холодный запуск: поверх сайта — второй WebView, прозрачный, с assets/splash/splash.html (анимация дизайнера, без
     * сети). Язык — телефона (сайт ещё не открыт); выключены анимации в телефоне — кадр без движения (still=1).
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showSplash() {
        val v = runCatching { WebView(this) }.getOrNull() ?: return hideSplash()
        splashWeb = v
        splashLeaving = false
        splashTimerOn = false
        keepSystemSplash = true
        main.postDelayed(releaseSystemSplash, SYSTEM_SPLASH_MAX_MS)
        splashShownAt = SystemClock.elapsedRealtime()
        v.setBackgroundColor(Color.TRANSPARENT)
        v.isVerticalScrollBarEnabled = false
        v.isHorizontalScrollBarEnabled = false
        v.overScrollMode = View.OVER_SCROLL_NEVER
        // Строку «Buscando…» диктор не читает: сайт сам скажет «Cargando…» (W398)
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        v.settings.javaScriptEnabled = true
        v.settings.textZoom = 100
        v.webViewClient = object : WebViewClient() {
            // Первый кадр splash.html готов: системную заставку можно убирать (под ней тот же кадр). Анимация стоит на
            // кадре 0 (?hold=1), пока заставка не окажется на экране: два кадра спустя — splashGo(). Иначе начало прыжка
            // проигрывалось бы под системной заставкой, а на экране анимация начиналась бы рывком с середины
            override fun onPageCommitVisible(view: WebView, url: String?) {
                if (view !== splashWeb) return
                splashShownAt = SystemClock.elapsedRealtime()
                main.removeCallbacks(releaseSystemSplash)
                keepSystemSplash = false
                view.postOnAnimation {
                    view.postOnAnimation {
                        if (view !== splashWeb) return@postOnAnimation
                        splashShownAt = SystemClock.elapsedRealtime()
                        view.evaluateJavascript("window.splashGo && window.splashGo()", null)
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            // Процесс страниц у обоих WebView общий: его падение разбирает SiteClient; заставку — просто убрать
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === splashWeb) main.post { hideSplash() }
                return true
            }
        }
        loading.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loading.setBackgroundColor(ContextCompat.getColor(this, R.color.canasta_celeste))
        loading.visibility = View.VISIBLE
        splashBars(true)
        val lang = Locale.getDefault().language.take(2).ifEmpty { "es" }
        val still = if (ValueAnimator.areAnimatorsEnabled()) "" else "&still=1"
        v.loadUrl("$SPLASH_URL?lang=$lang$still&hold=1")
    }

    /** Панель навигации на время заставки — синяя со светлыми значками, потом — белая, как нижнее меню сайта. */
    private fun splashBars(on: Boolean) {
        findViewById<View>(R.id.root).setBackgroundColor(
            ContextCompat.getColor(this, if (on) R.color.canasta_celeste else R.color.canasta_card),
        )
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = !on
    }

    /** Первый кадр сайта нарисован: ждём ready() не дольше SPLASH_MAX_MS (как раньше Firu). */
    private fun armSplashTimeout() {
        if (splashTimerOn || splashLeaving || loading.visibility != View.VISIBLE) return
        splashTimerOn = true
        main.postDelayed(splashTimeout, SPLASH_MAX_MS)
    }

    /**
     * Сайт загрузил скрипты (readyState ≠ loading). С каркасом W398 он сам скажет CanastaApp.ready() — ждём его; старая
     * сборка сайта без ready() (или телефон без моста) — заставка уходит сразу, как раньше уходил Firu (T11 п. 3).
     */
    private fun checkReady() {
        if (webGone || loading.visibility != View.VISIBLE || splashLeaving) return
        web.evaluateJavascript(READY_STATE) { state ->
            when (state) {
                "\"loading\"" -> main.postDelayed(readyCheck, 100L)
                "\"waits\"" -> Unit
                else -> leaveSplash(null)
            }
        }
    }

    /**
     * Выход заставки: info — где логотип шапки сайта ({x, y, size, radius, header}, CSS px) — солнце летит в него, синий
     * сворачивается в шапку (~620 мс); null — просто затухание 200 мс. Не раньше SPLASH_MIN_MS от показа заставки.
     */
    private fun leaveSplash(info: JSONObject?) {
        val v = splashWeb
        if (v == null) {
            hideSplash()
            return
        }
        if (splashLeaving) return
        splashLeaving = true
        main.removeCallbacks(readyCheck)
        main.removeCallbacks(splashTimeout)
        val wait = (SPLASH_MIN_MS - (SystemClock.elapsedRealtime() - splashShownAt)).coerceAtLeast(0L)
        main.postDelayed({
            if (splashWeb !== v) return@postDelayed
            // Синий под заставкой — прочь: на выходе синий splash.html сворачивается в шапку, под ним — сайт
            loading.setBackgroundColor(Color.TRANSPARENT)
            splashBars(false)
            val target = info?.let { splashTarget(it, v) }
            if (target != null) {
                // Солнце → логотип — анимация страницы заставки; конец (последние 150 мс) доводим сами
                v.evaluateJavascript("window.splashExit && window.splashExit($target)", null)
                fadeSplash(v, SPLASH_EXIT_MS - SPLASH_TAIL_MS, SPLASH_TAIL_MS)
            } else {
                // Затухание — сами, не страницей: в момент ready() главный поток WebView занят сайтом (он только что
                // нарисовал каркас и грузит данные), и анимация страницы начиналась с задержкой и рывками (ГД 10.12).
                // Альфа View анимируется в RenderThread приложения — от WebView не зависит
                fadeSplash(v, 0L, SPLASH_FADE_MS)
            }
        }, wait)
    }

    /** Заставку — сразу (экран ошибки, старый WebView, тёплый запуск). */
    private fun hideSplash() {
        main.removeCallbacks(readyCheck)
        main.removeCallbacks(splashTimeout)
        main.removeCallbacks(removeSplashLater)
        main.removeCallbacks(releaseSystemSplash)
        keepSystemSplash = false
        removeSplash()
    }

    /** Затухание заставки (alpha WebView в RenderThread), потом — убрать. */
    private fun fadeSplash(v: WebView, delay: Long, duration: Long) {
        v.animate().alpha(0f).setStartDelay(delay).setDuration(duration).withEndAction {
            if (splashWeb === v) removeSplash()
        }.start()
    }

    /**
     * Заставку — с экрана сразу; сам WebView освобождаем через SPLASH_DESTROY_MS: removeView и destroy() — заметная
     * работа в главном потоке, а сразу после заставки сайт ещё дорисовывает главную (ГД 10.12: «под конец просаживается»).
     */
    private fun removeSplash() {
        val v = splashWeb
        splashWeb = null
        loading.visibility = View.GONE
        if (v != null) {
            splashBars(false)
            main.postDelayed({
                v.animate().cancel()
                loading.removeView(v)
                v.destroy()
            }, SPLASH_DESTROY_MS)
        }
    }

    /** {x, y, size, radius, header} от сайта (W419) — только числа; чего-то нет или не число — null (затухание). */
    private fun splashRect(o: JSONObject?): JSONObject? {
        if (o == null) return null
        val out = JSONObject()
        for (k in listOf("x", "y", "size", "header", "radius")) {
            val n = o.optDouble(k, Double.NaN)
            if (n.isNaN() || n.isInfinite() || n < 0 || n > 10_000) {
                if (k == "radius") continue
                return null
            }
            out.put(k, n)
        }
        return out
    }

    /**
     * Логотип шапки — из CSS px сайта в CSS px заставки: заставка на всё окно (как системная), сайт — ниже строки
     * состояния; при «Letra grande» CSS px сайта не равен dp (W239) — множитель из масштаба страницы.
     */
    @Suppress("DEPRECATION")
    private fun splashTarget(r: JSONObject, splash: WebView): String {
        val density = resources.displayMetrics.density
        val k = (web.scale / density).takeIf { it in 0.3f..5f } ?: 1f
        val site = IntArray(2).also { web.getLocationInWindow(it) }
        val own = IntArray(2).also { splash.getLocationInWindow(it) }
        val dx = (site[0] - own[0]) / density
        val dy = (site[1] - own[1]) / density
        val out = JSONObject()
            .put("x", r.getDouble("x") * k + dx)
            .put("y", r.getDouble("y") * k + dy)
            .put("size", r.getDouble("size") * k)
            .put("header", r.getDouble("header") * k + dy)
        if (r.has("radius")) out.put("radius", r.getDouble("radius") * k)
        return out.toString()
    }

    /* ---------- Флаги и обязательное обновление (docs/specs/mobile.md §3.6) ---------- */

    /**
     * GET /api/config при запуске, в фоне. Берём только раздел app и запоминаем: следующий запуск применит его сразу,
     * даже без сети. Нет раздела или сети — всё как раньше.
     */
    private fun fetchAppConfig() {
        val url = siteOrigin() + "/api/config"
        val key = BuildConfig.CANASTA_ACCESS_KEY
        Thread {
            val app = runCatching {
                val http = URL(url).openConnection() as HttpURLConnection
                try {
                    http.connectTimeout = 5000
                    http.readTimeout = 5000
                    http.setRequestProperty("Accept", "application/json")
                    http.setRequestProperty("X-CC-Client", "android/${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}")
                    if (key.isNotBlank()) http.setRequestProperty("Cookie", "cc_k=$key")
                    if (http.responseCode != 200) return@runCatching null
                    JSONObject(http.inputStream.bufferedReader().use { it.readText() }).optJSONObject("app")
                } finally {
                    http.disconnect()
                }
            }.getOrNull() ?: return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val changed = app.toString() != appConfig.toString()
                appConfig = app
                prefs.edit().putString(KEY_APP_CONFIG, app.toString()).apply()
                if (changed) {
                    applyAppConfig()
                    installBridge() // флаги моста — со следующей страницы
                }
            }
        }.start()
    }

    /* ---------- Обновление сайта в приложении ---------- */

    /**
     * Та же страница с сервера (мимо кэша сайта и WebView) против той, что на экране: у сервера есть файл с версией
     * (?v=…), которого на странице нет, — сайт выложен заново, перезагружаем. Ключ — cookie cc_k, как в /api/config.
     */
    private fun checkSiteVersion() {
        if (webGone) return
        val current = web.url?.let { Uri.parse(it) } ?: return
        if (!pageReady || !isSite(current) || errorPanel.visibility == View.VISIBLE) return
        lastCheck = SystemClock.elapsedRealtime()
        val url = siteOrigin() + (current.encodedPath ?: "/")
        val key = BuildConfig.CANASTA_ACCESS_KEY
        Thread {
            val server = runCatching {
                val http = URL(url).openConnection() as HttpURLConnection
                try {
                    http.connectTimeout = 8000
                    http.readTimeout = 8000
                    http.useCaches = false
                    http.setRequestProperty("Accept", "text/html")
                    if (key.isNotBlank()) http.setRequestProperty("Cookie", "cc_k=$key")
                    if (http.responseCode != 200) return@runCatching null
                    val html = http.inputStream.bufferedReader().use { it.readText() }
                    SITE_ASSET.findAll(html).map { it.groupValues[1] }.toSortedSet()
                } finally {
                    http.disconnect()
                }
            }.getOrNull()
            if (server.isNullOrEmpty()) return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed || webGone) return@runOnUiThread
                web.evaluateJavascript(PAGE_ASSETS) { raw ->
                    val list = runCatching { JSONArray(raw) }.getOrNull() ?: return@evaluateJavascript
                    val page = (0 until list.length()).map { list.optString(it) }.toSet()
                    val version = server.joinToString(",")
                    if (page.isEmpty() || page.containsAll(server) || version == updatedFor) return@evaluateJavascript
                    updatedFor = version
                    reloadPending = true
                    reloadWhenSafe()
                }
            }
        }.start()
    }

    /**
     * Новая версия сайта — незаметно. Свёрнутое приложение — сразу, если на странице не открыто окно (CAN_RELOAD):
     * человек свернул на минуту посмотреть карту банка и вернулся — окно способов и отмеченное на месте (16.12; раньше
     * свёрнутое перезагружалось всегда). Окно открыто — ждём возврата. На экране — когда человек IDLE_MS ничего не
     * трогал, нет окна и курсора в поле; иначе — позже (или когда свернёт). Сразу после возврата в приложение не
     * перезагружаем: тестер 24.11 — «свернула, открыла — подвисло, ничего не нажимается».
     */
    private fun reloadWhenSafe() {
        main.removeCallbacks(retryReload)
        if (webGone || !reloadPending) return
        if (!shown) {
            web.evaluateJavascript(CAN_RELOAD) { ok ->
                if (webGone || !reloadPending || shown || ok != "true") return@evaluateJavascript
                reloadPending = false
                web.evaluateJavascript(FRESH_RELOAD, null)
            }
            return
        }
        val idle = SystemClock.elapsedRealtime() - lastTouch
        if (idle < IDLE_MS) {
            main.postDelayed(retryReload, IDLE_MS - idle + 500L)
            return
        }
        web.evaluateJavascript(CAN_RELOAD) { ok ->
            if (webGone || !reloadPending) return@evaluateJavascript
            if (ok == "true" && shown && SystemClock.elapsedRealtime() - lastTouch >= IDLE_MS) {
                reloadPending = false
                freshReload(auto = true)
            } else {
                main.postDelayed(retryReload, if (ok == "true") 5_000L else 60_000L)
            }
        }
    }

    /** Версия ниже minVersion.android — экран «Actualizá la app» поверх всего. Старый WebView — свой экран (важнее). */
    private fun applyAppConfig() {
        if (oldWebView != null) {
            showWebViewUpdate()
            return
        }
        val min = appConfig.optJSONObject("minVersion")?.opt("android")
        updatePanel.visibility = if (belowMin(min)) View.VISIBLE else View.GONE
        if (updatePanel.visibility == View.VISIBLE) hideSplash()
    }

    /**
     * minVersion.android — число `versionCode` (0.3.2 — это 5); строка из цифр — тоже `versionCode`; строка вида
     * «0.4.0» — сравниваем с `versionName` по частям. Непонятное значение — обновление не требуем.
     */
    private fun belowMin(min: Any?): Boolean = when (min) {
        is Number -> BuildConfig.VERSION_CODE < min.toInt()
        is String -> {
            val s = min.trim()
            when {
                s.matches(Regex("\\d+")) -> BuildConfig.VERSION_CODE < s.toInt()
                s.matches(Regex("\\d+(\\.\\d+)*")) -> compareVersions(BuildConfig.VERSION_NAME, s) < 0
                else -> false
            }
        }
        else -> false
    }

    private fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        return 0
    }

    /** Голос (T19): флаг listen не выключен и на телефоне есть сервис распознавания речи. */
    private fun listenAvailable(): Boolean =
        flagOn("listen") && runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false)

    /** Флаг из app.flags: выключен только явным false (нет раздела или флага — включено). */
    private fun flagOn(name: String): Boolean = appConfig.optJSONObject("flags")?.opt(name) != false

    private fun setUpUpdatePanel() {
        findViewById<Button>(R.id.update_button).setOnClickListener {
            // Старый WebView — его страница в Play (Android System WebView или Chrome на Android 8–9), иначе — наша
            val id = oldWebView?.packageName ?: packageName
            val market = Uri.parse("market://details?id=$id")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, market))
            } catch (e: ActivityNotFoundException) {
                openOutside(Uri.parse("https://play.google.com/store/apps/details?id=$id"))
            }
        }
    }

    /* ---------- Старый WebView (ГД 25.11, W329 п. 3) ---------- */

    /** WebView телефона, если он ниже BuildConfig.MIN_WEBVIEW; версию не узнать — считаем, что подходит. */
    private fun webViewTooOld(): PackageInfo? {
        val info = WebViewCompat.getCurrentWebViewPackage(this) ?: return null
        val major = info.versionName?.substringBefore('.')?.toIntOrNull() ?: return null
        return if (major < BuildConfig.MIN_WEBVIEW) info else null
    }

    /**
     * «Actualizá Android System WebView» (на Android 8–9 WebView бывает от Chrome — тогда «Actualizá Chrome»): имя — как
     * у приложения в телефоне. Тот же экран, что «Actualizá la app», со своими текстами; в Crashlytics — раз за запуск.
     */
    private fun showWebViewUpdate() {
        val info = oldWebView ?: return
        val name = info.applicationInfo?.let { packageManager.getApplicationLabel(it).toString() } ?: "Android System WebView"
        findViewById<TextView>(R.id.update_title).text = getString(R.string.webview_title, name)
        findViewById<TextView>(R.id.update_hint).text = getString(R.string.webview_hint, name)
        hideSplash()
        updatePanel.visibility = View.VISIBLE
        if (!webViewReported) {
            webViewReported = true
            reportNonFatal(IllegalStateException("WebView ${info.versionName} ниже ${BuildConfig.MIN_WEBVIEW}: экран обновления"))
        }
    }

    /* ---------- Мост window.CanastaApp (docs/specs/mobile.md §3.2) ---------- */

    /**
     * window.CanastaApp — только на страницах нашего сайта (правило по адресу; на чужих страницах моста нет).
     * Есть info(), share() (если флаг share не выключен) и haptic(). pushAsk, scan и openSettings появятся со своими
     * версиями: без них сайт делает всё как в браузере. Старый WebView без нужных возможностей — тоже как в браузере.
     */
    private fun installBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            return
        }
        val rules = setOf(siteOrigin())
        bridgeScript?.let {
            it.remove()
            WebViewCompat.removeWebMessageListener(web, NATIVE)
        }
        WebViewCompat.addWebMessageListener(web, NATIVE, rules) { _, message, _, isMainFrame, reply ->
            if (isMainFrame) onBridgeMessage(message.data, reply)
        }
        bridgeScript = WebViewCompat.addDocumentStartJavaScript(web, bridgeJs(), rules)
    }

    /** Ответ сайту — событием «canastaapp» на window: {call, ok} (public/app.js → appCall). haptic — без ответа. */
    private fun onBridgeMessage(raw: String?, reply: JavaScriptReplyProxy) {
        val msg = runCatching { JSONObject(raw.orEmpty()) }.getOrNull() ?: return
        val call = msg.optString("call")
        if (call == "haptic") {
            web.post { haptic() }
            return
        }
        // Цена с ценника (T15): камера и распознавание на телефоне; ответ — когда экран камеры закроется
        if (call == "readPrice") {
            val arg = msg.optJSONObject("arg") ?: JSONObject()
            main.post {
                // Выключатель (T17): readPrice: false в /api/config — сразу «нет», не дожидаясь новой страницы без функции
                if (!flagOn("readPrice")) {
                    reply.postMessage(JSONObject().put("call", "readPrice").put("ok", false)
                        .put("data", JSONObject().put("error", "unavailable")).toString())
                    return@post
                }
                priceReply?.postMessage(JSONObject().put("call", "readPrice").put("ok", false).put("data", JSONObject()).toString())
                priceReply = reply
                readPrice.launch(PriceReaderActivity.Request(arg.optString("lang"), arg.optBoolean("gondola")))
            }
            return
        }
        // Голос (T19): распознавание телефона; ответ — когда панель закроется. Выключатель — флаг listen (§3.6)
        if (call == "listen") {
            val arg = msg.optJSONObject("arg") ?: JSONObject()
            main.post {
                if (!listenAvailable()) {
                    reply.postMessage(JSONObject().put("call", "listen").put("ok", false)
                        .put("data", JSONObject().put("error", "unavailable")).toString())
                    return@post
                }
                listenReply?.postMessage(JSONObject().put("call", "listen").put("ok", false).put("data", JSONObject()).toString())
                listenReply = reply
                listen.launch(ListenActivity.Request(arg.optString("lang").ifBlank { ListenActivity.DEFAULT_LANG }))
            }
            return
        }
        // Сайт нарисовал каркас (W398) — заставка уходит; в arg — где логотип шапки (W419), без него — затухание
        if (call == "ready") {
            val info = splashRect(msg.optJSONObject("arg"))
            main.post { if (splashWeb != null) leaveSplash(info) }
            return
        }
        val ok = when (call) {
            "share" -> flagOn("share") && share(msg.optJSONObject("arg") ?: JSONObject())
            else -> false
        }
        reply.postMessage(JSONObject().put("call", call).put("ok", ok).toString())
    }

    /**
     * Лёгкий отклик при «Agregar» (T3): системная вибрация касания, как у клавиатуры. Разрешения не нужно; если в
     * телефоне «Вибрация при касании» выключена — ничего.
     */
    private fun haptic() {
        web.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** Ошибка без падения — в Crashlytics, если он есть в сборке (app/google-services.json); иначе ничего. */
    /**
     * Сайт завис (тестер 24.11: «открыла — подвисло, ничего не нажимается»). WebView сообщает, что процесс сайта не
     * отвечает на касания: первый раз — через ~5 с, дальше — каждые 5 с. Первый раз пишем в Crashlytics, на какой
     * странице. Не отошёл ещё HANG_KILL_MS, а приложение на экране, — завершаем процесс сайта: onRenderProcessGone
     * открывает экран заново. Второй раз за 2 минуты не завершаем — чтобы не крутиться по кругу.
     */
    private fun watchRenderer() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) return
        WebViewCompat.setWebViewRenderProcessClient(web, object : WebViewRenderProcessClient() {
            override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                val now = SystemClock.elapsedRealtime()
                val path = view.url?.let { Uri.parse(it).path }.orEmpty()
                if (unresponsiveSince == 0L) {
                    unresponsiveSince = now
                    if (!hangReported) {
                        hangReported = true
                        reportNonFatal(IllegalStateException("WebView: сайт не отвечает 5 с ($path, на экране: $shown)"))
                    }
                    Log.w(TAG, "сайт не отвечает 5 с: $path")
                    return
                }
                // Отладочная сборка (эмулятор в CI, медленный) — только запись: перезапуск ломал бы автотесты
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "сайт не отвечает ${(now - unresponsiveSince) / 1000 + 5} с: $path")
                    return
                }
                if (webGone || !shown || renderer == null) return
                if (now - unresponsiveSince < HANG_KILL_MS || now - lastHangKill < 120_000L) return
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) return
                lastHangKill = now
                reportNonFatal(IllegalStateException("WebView: сайт завис, процесс сайта завершён ($path)"))
                renderer.terminate()
            }

            override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {
                unresponsiveSince = 0L
            }
        })
    }

    private fun reportNonFatal(e: Throwable) {
        if (!BuildConfig.CRASHLYTICS) return
        runCatching {
            val crashlytics = Class.forName("com.google.firebase.crashlytics.FirebaseCrashlytics")
            val instance = crashlytics.getMethod("getInstance").invoke(null)
            crashlytics.getMethod("recordException", Throwable::class.java).invoke(instance, e)
        }
    }

    /** Системное меню «Поделиться»: CanastaApp.share({text, url, image}), image — data:image/…;base64,… */
    private fun share(arg: JSONObject): Boolean {
        val text = arg.optString("text").trim()
        val url = arg.optString("url").trim()
        val body = when {
            url.isEmpty() || text.contains(url) -> text
            text.isEmpty() -> url
            else -> "$text $url"
        }
        val send = Intent(Intent.ACTION_SEND)
        val image = saveSharedImage(arg.optString("image"))
        if (image != null) {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", image.first)
            send.type = image.second
            send.putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = ClipData.newRawUri(null, uri) // картинка видна в самом меню
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            if (body.isEmpty()) return false
            send.type = "text/plain"
        }
        if (body.isNotEmpty()) send.putExtra(Intent.EXTRA_TEXT, body)
        return try {
            startActivity(Intent.createChooser(send, null))
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }

    /** Картинку из data: URL — в файл в кэше (его и отдаём через FileProvider). Старые файлы чистим. */
    private fun saveSharedImage(dataUrl: String): Pair<File, String>? {
        val match = DATA_URL.matchEntire(dataUrl) ?: return null
        val mime = match.groupValues[1]
        val bytes = runCatching { Base64.decode(match.groupValues[2], Base64.DEFAULT) }.getOrNull() ?: return null
        val dir = File(cacheDir, "share").apply { mkdirs() }
        val old = System.currentTimeMillis() - 10 * 60 * 1000L
        dir.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
        val ext = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')
        val file = File(dir, "canasta-${System.currentTimeMillis()}.$ext")
        return runCatching { file.writeBytes(bytes) }.map { file to mime }.getOrNull()
    }

    /**
     * Масштаб шрифта телефона — для подсказки «Letra grande» на сайте (T5, letra-grande.md §3): 1 — обычный, 1,3 — крупный;
     * два знака. Шрифт поменяли в настройках — экран пересоздаётся (fontScale нет в configChanges), мост — с новым числом.
     */
    private fun fontScale(): Double = Math.round(resources.configuration.fontScale * 100.0) / 100.0

    /** То, что видит сайт: window.CanastaApp с info(), share() и haptic(). Ответы — событием «canastaapp». */
    private fun bridgeJs(): String {
        val info = JSONObject()
            .put("platform", "android")
            .put("version", "${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}")
            .put("push", "off")
            .put("fontScale", fontScale())
            .toString()
        val shareOn = flagOn("share")
        val priceOn = flagOn("readPrice")
        val listenOn = listenAvailable()
        return """
            (function () {
              if (window.CanastaApp) return;
              var INFO = ${JSONObject.quote(info)};
              var SHARE = $shareOn;
              var PRICE = $priceOn;
              var LISTEN = $listenOn;
              var hooked = false;
              function nativeBridge() {
                var n = window.$NATIVE;
                if (n && !hooked) {
                  hooked = true;
                  n.onmessage = function (e) {
                    try { window.dispatchEvent(new CustomEvent('canastaapp', { detail: e.data })); } catch (err) {}
                  };
                }
                return n;
              }
              nativeBridge();
              var app = {
                info: function () { return INFO; },
                haptic: function (kind) {
                  var n = nativeBridge();
                  if (n) n.postMessage(JSON.stringify({ call: 'haptic', arg: { kind: String(kind || 'tap') } }));
                },
                ready: function (info) {
                  var n = nativeBridge();
                  var r = info;
                  if (typeof r === 'string') { try { r = JSON.parse(r); } catch (err) { r = null; } }
                  if (n) n.postMessage(JSON.stringify({ call: 'ready', arg: r && typeof r === 'object' ? r : null }));
                }
              };
              if (SHARE) {
                app.share = function (data) {
                  var n = nativeBridge();
                  if (!n) throw new Error('CanastaApp');
                  n.postMessage(JSON.stringify({ call: 'share', arg: data || {} }));
                };
              }
              if (PRICE) {
                // T15: {lang: 'es' | 'ru' | 'en', gondola: true — после сканера}; ответ — событие canastaapp
                app.readPrice = function (opts) {
                  var n = nativeBridge();
                  if (!n) throw new Error('CanastaApp');
                  n.postMessage(JSON.stringify({ call: 'readPrice', arg: opts || {} }));
                };
              }
              if (LISTEN) {
                // T19: {lang: 'es-AR' | 'ru-RU' | 'en-US'}; ответ — событие canastaapp {text} | {error}
                app.listen = function (opts) {
                  var n = nativeBridge();
                  if (!n) throw new Error('CanastaApp');
                  n.postMessage(JSON.stringify({ call: 'listen', arg: opts || {} }));
                };
              }
              window.CanastaApp = app;
            })();
        """.trimIndent()
    }

    /* ---------- Ссылки наружу и разрешения ---------- */

    /** WhatsApp, «Cómo llegar», сайты сетей и прочее чужое — в своих приложениях, а не внутри нашего. */
    private fun openOutside(uri: Uri) {
        val intent = if (uri.scheme == "intent") {
            runCatching { Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull()?.apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = null
                selector = null
            }
        } else {
            Intent(Intent.ACTION_VIEW, uri)
        }
        try {
            if (intent == null) throw ActivityNotFoundException()
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            val fallback = intent?.getStringExtra("browser_fallback_url")
            if (fallback != null && !fallback.startsWith("intent:")) {
                openOutside(Uri.parse(fallback))
            } else {
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private inner class SiteClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            return when {
                !request.isForMainFrame -> false
                uri.scheme.orEmpty() in INTERNAL_SCHEMES -> false
                (uri.scheme == "http" || uri.scheme == "https") && uri.host.equals(siteHost(), ignoreCase = true) -> false
                else -> {
                    openOutside(uri)
                    true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            pageReady = false
        }

        // Первый кадр сайта нарисован. Заставка уйдёт по ready() сайта или, у старого сайта, когда выполнятся скрипты
        override fun onPageCommitVisible(view: WebView, url: String?) {
            main.removeCallbacks(firstFrameTimeout)
            if (loading.visibility == View.VISIBLE && !splashLeaving) {
                main.removeCallbacks(readyCheck)
                main.post(readyCheck)
                armSplashTimeout()
            }
            if (!frozen) pull.isRefreshing = false
        }

        override fun onPageFinished(view: WebView, url: String?) {
            view.evaluateJavascript(OPEN_IN_PLACE, null)
            // Остановленная по FIRST_FRAME_MS загрузка тоже приходит сюда (ERR_ABORTED) — экран ошибки не прячем
            val ok = url != errorShownFor && !stalled
            if (frozen && ok) {
                // Сайт загрузился — снимок уберём, когда он дорисуется (без заглушек), но не позже чем через 3 с
                settleDeadline = SystemClock.elapsedRealtime() + 3_000L
                main.removeCallbacks(settleCheck)
                main.post(settleCheck)
            } else if (!frozen) {
                pull.isRefreshing = false
            }
            if (ok) {
                hideError()
                if (loading.visibility == View.VISIBLE && !splashLeaving) {
                    main.removeCallbacks(readyCheck)
                    main.post(readyCheck)
                    armSplashTimeout()
                }
            }
            // Страница могла прийти из кэша сайта (service worker) — сверим версию с сервером, но не чаще раза в минуту
            pageReady = ok
            if (ok && SystemClock.elapsedRealtime() - lastCheck > 60_000L) main.postDelayed({ checkSiteVersion() }, 2000L)
            if (ok && clearHistoryOnLoad) {
                view.clearHistory()
                clearHistoryOnLoad = false
            }
            CookieManager.getInstance().flush()
        }

        /**
         * Процесс, который рисует сайт, упал или его выгрузил Android (мало памяти — бывает на старых телефонах). Без этого
         * метода падает всё приложение. Сообщаем в Crashlytics и открываем экран заново: корзина, адрес и оплата — в
         * localStorage сайта. Второй раз подряд за 10 секунд — закрываемся, чтобы не крутиться по кругу.
         */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            webGone = true
            main.removeCallbacksAndMessages(null)
            val why = if (detail.didCrash()) "упал" else "выгружен системой"
            reportNonFatal(IllegalStateException("WebView: процесс сайта $why"))
            val now = SystemClock.elapsedRealtime()
            if (now - lastRendererGone < 10_000L) finish() else recreate()
            lastRendererGone = now
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) showError(request.url.toString(), error.description?.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // 401 — ссылка без ключа или ключ устарел; 5xx — сервер или туннель не отвечает. Свою 404 сайт рисует сам
            val code = response.statusCode
            if (request.isForMainFrame && (code == 401 || code >= 500)) showError(request.url.toString(), "HTTP $code")
        }
    }

    private inner class SiteChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress.progress = newProgress
            // Пока крутится круг «потянуть — обновить», полоска сверху не нужна
            progress.visibility =
                if (newProgress < 100 && errorShownFor == null && !pull.isRefreshing && !frozen) View.VISIBLE else View.GONE
        }

        // «Mi ubicación» — только нашему сайту. Браузерная геолокация работает только по https (и на localhost)
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            if (!isSite(Uri.parse(origin))) {
                callback.invoke(origin, false, false)
                return
            }
            if (LOCATION.any { granted(it) }) {
                callback.invoke(origin, true, false)
            } else {
                pendingGeo = origin to callback
                askLocation.launch(LOCATION)
            }
        }

        // Камера — только сканеру штрихкода нашего сайта (тоже только по https или на localhost)
        override fun onPermissionRequest(request: PermissionRequest) {
            val camera = PermissionRequest.RESOURCE_VIDEO_CAPTURE
            if (!isSite(request.origin) || camera !in request.resources) {
                request.deny()
                return
            }
            if (granted(Manifest.permission.CAMERA)) {
                request.grant(arrayOf(camera))
            } else {
                pendingCamera = request
                askCamera.launch(Manifest.permission.CAMERA)
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if (pendingCamera === request) pendingCamera = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!webGone) web.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        shown = true
    }

    /**
     * Android держит приложение в памяти сутками, и значок возвращает ту же страницу. Поэтому при возврате (если
     * с прошлой сверки прошло больше RESUME_CHECK_MS) и раз в CHECK_EVERY_MS, пока приложение открыто, сверяем версию
     * сайта. Перезагружаем не сразу: человек только что вернулся и сейчас будет нажимать (reloadWhenSafe).
     */
    override fun onResume() {
        super.onResume()
        if (webGone) return
        web.onResume()
        lastTouch = SystemClock.elapsedRealtime()
        if (reloadPending) reloadWhenSafe()
        else if (SystemClock.elapsedRealtime() - lastCheck > RESUME_CHECK_MS) {
            checkSiteVersion()
            fetchAppConfig() // выключатели (§3.6, T17) — и после возврата в приложение, не только при запуске
        }
        main.removeCallbacks(periodicCheck)
        main.postDelayed(periodicCheck, CHECK_EVERY_MS)
    }

    override fun onPause() {
        main.removeCallbacks(periodicCheck)
        main.removeCallbacks(retryReload)
        if (!webGone) web.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    /** Свернули: новую версию сайта загружаем сейчас, пока экран никто не видит; сверяем, если пора. */
    override fun onStop() {
        shown = false
        if (!webGone && !isFinishing) {
            if (reloadPending) reloadWhenSafe()
            else if (SystemClock.elapsedRealtime() - lastCheck > RESUME_CHECK_MS) checkSiteVersion()
        }
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) lastTouch = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Canasta"
        const val PREFS = "canasta"
        const val KEY_SERVER = "server_link"
        const val KEY_SERVER_BUILD = "server_link_build"
        const val KEY_APP_CONFIG = "app_config"

        /** Когда в прошлый раз умер процесс сайта (onRenderProcessGone): второй раз подряд — не пересоздаём экран. */
        var lastRendererGone = 0L

        /** Когда в прошлый раз завершали зависший процесс сайта (watchRenderer): второй раз за 2 минуты — нет. */
        var lastHangKill = 0L

        /** Старый WebView уже записан в Crashlytics в этом процессе: экран пересоздаётся при повороте и шрифте. */
        var webViewReported = false

        /** Первый кадр сайта при запуске и после «Reintentar» — не дольше (W329 п. 5); дальше — экран ошибки. */
        const val FIRST_FRAME_MS = 30_000L

        /** На экране сайт перезагружаем по версии только после стольких мс без касаний (тестер 24.11). */
        const val IDLE_MS = 30_000L

        /** Заставка ждёт ready() сайта не дольше стольких мс после его первого кадра (T11), дальше — затухание. */
        const val SPLASH_MAX_MS = 8_000L

        /** Выход заставки — не раньше стольких мс от её показа: прыжок Firu не обрываем (ARRANQUE §2). */
        const val SPLASH_MIN_MS = 900L

        /** Выход «солнце → логотип» длится ~620 мс; затухание без логотипа — 200 мс. Потом WebView заставки — destroy(). */
        const val SPLASH_EXIT_MS = 650L
        const val SPLASH_FADE_MS = 220L

        /** Конец выхода «солнце → логотип» (страница сама гасит заставку за 140 мс) — затуханием View, на всякий случай. */
        const val SPLASH_TAIL_MS = 150L

        /** WebView заставки освобождаем через столько после того, как она ушла с экрана. */
        const val SPLASH_DESTROY_MS = 2_500L

        /** Системную заставку дольше не держим, даже если splash.html не нарисовалась (тогда под ней — синий фон). */
        const val SYSTEM_SPLASH_MAX_MS = 1_500L

        /** Анимация дизайнера (design/specs/arranque/splash.html) — копия в assets/splash/. */
        const val SPLASH_URL = "file:///android_asset/splash/splash.html"

        /** loading — скрипты сайта ещё грузятся; waits — сайт с каркасом (W398) сам скажет ready(); ready — старый сайт. */
        const val READY_STATE =
            "(function(){if(document.readyState==='loading')return 'loading';" +
                "return (typeof skel==='function'&&window.CanastaApp&&typeof CanastaApp.ready==='function')?'waits':'ready';})()"

        /** Сайт не отвечает ещё столько после первого сигнала (~5 с) — завершаем его процесс. */
        const val HANG_KILL_MS = 10_000L

        /** Как часто, пока приложение открыто, сверяем версию сайта с сервером (ГД 22.11: раз в полчаса). */
        const val CHECK_EVERY_MS = 30 * 60 * 1000L

        /** При возврате в приложение сверяем, если с прошлой сверки прошло больше этого. */
        const val RESUME_CHECK_MS = 5 * 60 * 1000L

        /** Файлы сайта с версией в адресе — по ним видно, что сайт выложен заново (lib/web.js → renderPage). */
        val SITE_ASSET = Regex("(?:src|href)=\"(/[^\"?#]+\\.(?:js|css)\\?v=[^\"&#]+)\"")
        val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

        /** Наши ссылки, которые открываются сразу в приложении (App Links): тот же хост — в AndroidManifest.xml. */
        const val LINK_HOST = "canastacerca.com"

        /** Имя объекта, через который мост говорит с приложением (WebMessageListener). Сайт его не трогает. */
        const val NATIVE = "CanastaNative"

        val DATA_URL = Regex("^data:(image/(?:png|jpeg|webp));base64,(.+)$", RegexOption.DOT_MATCHES_ALL)

        /** Эти адреса WebView открывает сам: служебные страницы и картинки, которые сайт рисует в браузере. */
        val INTERNAL_SCHEMES = setOf("about", "blob", "data", "javascript")

        /**
         * Сайт открывает WhatsApp через window.open(…, '_blank'). В WebView нового окна нет — переходим по ссылке
         * на месте, а shouldOverrideUrlLoading отправляет её в WhatsApp.
         */
        const val OPEN_IN_PLACE =
            "if(!window.__ccOpen){window.__ccOpen=1;window.open=function(u){if(u)location.href=u;return null;};}"

        /** Закрыть верхнюю открытую панель сайта, как Esc: событие cancel (сайт может отказать), потом close(). */
        const val CLOSE_DIALOG =
            "(function(){var d=document.querySelectorAll('dialog[open]');if(!d.length)return false;" +
                "var t=d[d.length-1],e=new Event('cancel',{cancelable:true});if(t.dispatchEvent(e))t.close();return true;})()"

        /** Файлы с версией (?v=…), которые загрузила страница на экране: скрипты и стили, в том числе preload. */
        const val PAGE_ASSETS =
            "[].map.call(document.querySelectorAll('[src*=\"?v=\"],[href*=\"?v=\"]')," +
                "function(e){return e.getAttribute('src')||e.getAttribute('href');})"

        /**
         * Сайт дорисовался после загрузки: документ загружен, и на экране нет заглушек (класс *skel*) и aria-busy="true".
         * Только видимые на экране: скрытые разделы сайта держат свои заглушки в DOM.
         */
        const val SETTLED =
            "(function(){if(document.readyState!=='complete')return false;" +
                "var n=document.querySelectorAll('[class*=\"skel\"],[aria-busy=\"true\"]'),h=innerHeight;" +
                "for(var i=0;i<n.length;i++){var r=n[i].getBoundingClientRect();" +
                "if(r.width>0&&r.height>0&&r.bottom>0&&r.top<h)return false;}return true;})()"

        /**
         * Можно ли перезагрузить сейчас: нет открытой панели (<dialog>), курсора в поле ввода и слоя поверх страницы —
         * у сайта он всегда запирает прокрутку (overflow: hidden у html или body): приветствие на весь экран (onb-lock),
         * «Modo cocina» (ck-on), поиск (srch-on), фильтры (cm-lock), большая карта (map-big-on). Перезагрузка закрыла бы
         * его вместе с тем, что человек там выбрал (разбор записи на iPhone mini 16.12, п. 3; T20).
         */
        const val CAN_RELOAD =
            "(function(){var d=document,a=d.activeElement,t=a&&a.tagName,b=d.body;" +
                "var oh=function(e){if(!e)return false;var s=getComputedStyle(e);return s.overflowY==='hidden'||s.overflow==='hidden';};" +
                "return !d.querySelector('dialog[open]')&&!oh(d.documentElement)&&!oh(b)&&" +
                "!(t==='INPUT'||t==='TEXTAREA'||t==='SELECT'||(a&&a.isContentEditable));})()"

        /**
         * Перезагрузить страницу свежей: сначала убрать из кэша сайта (Cache Storage service worker'а) сохранённые
         * страницы — адреса нашего сайта без ?… и без расширения, кроме /api/ — иначе он может снова показать старую.
         * Файлы с версией, картинки и данные остаются.
         */
        const val FRESH_RELOAD =
            "(function(){var o=location.origin,go=function(){location.reload();};" +
                "if(!window.caches){go();return;}" +
                "caches.keys().then(function(ns){return Promise.all(ns.map(function(n){return caches.open(n).then(function(c){" +
                "return c.keys().then(function(rs){return Promise.all(rs.filter(function(r){var u=new URL(r.url);" +
                "return u.origin===o&&!u.search&&u.pathname.indexOf('/api/')!==0&&!/\\.[A-Za-z0-9]+$/.test(u.pathname);})" +
                ".map(function(r){return c.delete(r);}));});});}));}).then(go,go);})()"

        /**
         * Можно ли «потянуть — обновить» из точки касания (x, y в CSS px): страница в самом верху, нет открытой панели
         * (<dialog>), страница не увеличена пальцами (видимая часть уже страницы, T5) и прокрутка страницы не заперта
         * (лист поверх), а под пальцем нет карусели, карты, поля ввода, своей прокрутки и touch-action без вертикали.
         */
        const val PULL_OK =
            "(function(x,y){try{var d=document,se=d.scrollingElement||d.documentElement,b=d.body,vv=window.visualViewport;" +
                "if(!b||window.scrollY>0||(se&&se.scrollTop>0)||d.querySelector('dialog[open]'))return false;" +
                "if(vv&&vv.width*1.02<d.documentElement.clientWidth)return false;" +
                "var oh=function(e){var s=getComputedStyle(e);return s.overflowY==='hidden'||s.overflow==='hidden';};" +
                "if(oh(b)||oh(d.documentElement))return false;" +
                "for(var el=d.elementFromPoint(x,y);el&&el!==b&&el!==d.documentElement;el=el.parentElement){" +
                "var t=el.tagName;if(t==='CANVAS'||t==='INPUT'||t==='TEXTAREA'||t==='SELECT'||el.isContentEditable)return false;" +
                "var c=el.classList;if(c&&(c.contains('maplibregl-map')||c.contains('leaflet-container')))return false;" +
                "var s=getComputedStyle(el),ta=s.touchAction||'';" +
                "if(ta==='none'||(ta.indexOf('pan-x')>=0&&ta.indexOf('pan-y')<0))return false;" +
                "if((s.overflowX==='auto'||s.overflowX==='scroll')&&el.scrollWidth>el.clientWidth+1)return false;" +
                "if((s.overflowY==='auto'||s.overflowY==='scroll')&&el.scrollHeight>el.clientHeight+1)return false;}" +
                "return true;}catch(e){return false;}})"
    }
}
