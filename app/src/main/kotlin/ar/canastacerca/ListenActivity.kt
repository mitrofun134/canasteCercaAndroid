package ar.canastacerca

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * Голос для ассистента (T19, `docs/specs/asistente.md` «Правка 12.12»): CanastaApp.listen({lang}) → панель снизу
 * «Te escucho…» → распознавание телефона (SpeechRecognizer — сервис распознавания на телефоне, бесплатно, без нашего
 * сервера) → текст сайту; дальше сайт кладёт его в поле, человек видит и правит. Микрофон спрашиваем только сейчас — по
 * нажатию 🎤. Аудио к нам не приходит и нигде не сохраняется.
 *
 * Вход — Request(lang: тег языка распознавания, по умолчанию «es-AR»); выход — Result(text — что сказал, или null;
 * error: denied — микрофон запрещён, unavailable — распознавания нет, network — нет сети для него, nomatch — ничего не
 * разобрали; null без текста — закрыли).
 */
class ListenActivity : ComponentActivity() {

    data class Request(val lang: String)
    data class Result(val text: String?, val error: String?)

    class Listen : ActivityResultContract<Request, Result>() {
        override fun createIntent(context: Context, input: Request): Intent =
            Intent(context, ListenActivity::class.java).putExtra(EXTRA_LANG, input.lang)

        override fun parseResult(resultCode: Int, intent: Intent?): Result =
            Result(intent?.getStringExtra(EXTRA_TEXT), intent?.getStringExtra(EXTRA_ERROR))
    }

    private lateinit var title: TextView
    private lateinit var hint: TextView
    private lateinit var heard: TextView
    private lateinit var level: View
    private lateinit var left: Button
    private lateinit var right: Button
    private lateinit var t: Map<String, String>

    private var lang = DEFAULT_LANG
    private var recognizer: SpeechRecognizer? = null
    private var partial = ""
    private var stopping = false
    private var finished = false
    private var retriedBase = false
    private val main = Handler(Looper.getMainLooper())
    private val giveUp = Runnable { finishWith(partial.ifBlank { null }, if (partial.isBlank()) "nomatch" else null) }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) start() else showDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        lang = intent.getStringExtra(EXTRA_LANG).orEmpty().ifBlank { DEFAULT_LANG }
        t = texts(lang)
        setContentView(layout())
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return finishWith(null, "unavailable")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        super.onStop()
        // Ушли из приложения (звонок, другое окно) — слушать дальше нельзя: что успели услышать — сайту
        if (!isChangingConfigurations && !finished) finishWith(partial.ifBlank { null }, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
    }

    /* ---------- Распознавание ---------- */

    private fun start() {
        if (finished) return
        partial = ""
        stopping = false
        heard.text = ""
        heard.visibility = View.GONE
        showState(t.getValue("listening"), t.getValue("hint"))
        left.text = t.getValue("cancel")
        left.setOnClickListener { finishWith(null, null) }
        right.text = t.getValue("done")
        right.setOnClickListener { stop() }
        right.visibility = View.VISIBLE
        recognizer?.destroy()
        val rec = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
            ?: return finishWith(null, "unavailable")
        recognizer = rec
        rec.setRecognitionListener(listener)
        val ask = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Список диктуют с паузами («leche… yerba…»): не обрывать на первой короткой (сервис может и не послушать)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
        runCatching { rec.startListening(ask) }.onFailure {
            Log.w(TAG, "не начали слушать", it)
            finishWith(null, "unavailable")
        }
    }

    /** «Listo»: дослушать и отдать; сервис молчит дольше 2,5 с — отдаём то, что уже услышали. */
    private fun stop() {
        if (stopping || finished) return
        stopping = true
        right.isEnabled = false
        runCatching { recognizer?.stopListening() }
        main.postDelayed(giveUp, 2_500L)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            level.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            val s = 1f + (rmsdB.coerceIn(0f, 10f) / 10f) * 0.6f
            level.animate().scaleX(s).scaleY(s).setDuration(90).start()
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            level.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
        }

        override fun onPartialResults(results: Bundle?) {
            val s = first(results) ?: return
            partial = s
            heard.text = s
            heard.visibility = View.VISIBLE
        }

        override fun onResults(results: Bundle?) {
            main.removeCallbacks(giveUp)
            val s = first(results) ?: partial.ifBlank { null }
            if (s != null) finishWith(s, null) else showNoMatch()
        }

        override fun onError(error: Int) {
            main.removeCallbacks(giveUp)
            if (finished) return
            // Что-то уже услышали — это и отдаём (ошибка часто приходит после «Listo»)
            if (partial.isNotBlank()) return finishWith(partial, null)
            val code = errorFor(error)
            // «es-AR» сервис не знает — пробуем «es» (один раз)
            if (code == "unavailable" && isLanguageError(error) && !retriedBase && lang.contains('-')) {
                retriedBase = true
                lang = lang.substringBefore('-')
                return start()
            }
            when (code) {
                "nomatch" -> showNoMatch()
                "denied" -> showDenied()
                else -> finishWith(null, code)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun first(results: Bundle?): String? =
        results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /* ---------- Состояния панели ---------- */

    private fun showState(head: String, sub: String) {
        title.text = head
        hint.text = sub
    }

    private fun showNoMatch() {
        recognizer?.destroy()
        recognizer = null
        stopping = false
        right.isEnabled = true
        showState(t.getValue("nomatch"), t.getValue("nomatchHint"))
        left.text = t.getValue("cancel")
        left.setOnClickListener { finishWith(null, "nomatch") }
        right.text = t.getValue("again")
        right.setOnClickListener { start() }
    }

    /** Микрофон запрещён: объяснить и дать «Ajustes» (система второй раз не спросит). */
    private fun showDenied() {
        recognizer?.destroy()
        recognizer = null
        right.isEnabled = true
        heard.visibility = View.GONE
        showState(t.getValue("deniedTitle"), t.getValue("denied"))
        left.text = t.getValue("close")
        left.setOnClickListener { finishWith(null, "denied") }
        right.text = t.getValue("settings")
        right.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            finishWith(null, "denied")
        }
    }

    private fun finishWith(text: String?, error: String?) {
        if (finished) return
        finished = true
        main.removeCallbacksAndMessages(null)
        runCatching { recognizer?.cancel() }
        val data = Intent()
        text?.let { data.putExtra(EXTRA_TEXT, it) }
        error?.let { data.putExtra(EXTRA_ERROR, it) }
        setResult(RESULT_OK, data)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, android.R.anim.fade_out)
    }

    /* ---------- Экран: затемнение и карточка снизу ---------- */

    private fun layout(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { finishWith(partial.ifBlank { null }, null) } // мимо панели — закрыть
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadii = floatArrayOf(dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(22), dp(22), dp(22), dp(16))
            isClickable = true // касания по панели не закрывают её
        }
        level = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(CELESTE)
            }
            contentDescription = "🎤"
        }
        card.addView(level, LinearLayout.LayoutParams(dp(56), dp(56)).apply { bottomMargin = dp(14) })
        title = text(20f, INK, bold = true)
        card.addView(title, LinearLayout.LayoutParams(MATCH, WRAP))
        hint = text(15f, MUTED, bold = false)
        card.addView(hint, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        heard = text(18f, INK, bold = false).apply {
            visibility = View.GONE
            maxLines = 6
        }
        card.addView(heard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        left = button(filled = false)
        right = button(filled = true)
        row.addView(left, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(View(this), LinearLayout.LayoutParams(dp(12), 1))
        row.addView(right, LinearLayout.LayoutParams(0, dp(48), 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(18) })
        root.addView(card, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            card.updatePadding(bottom = dp(16) + bars.bottom)
            insets
        }
        return root
    }

    private fun text(sp: Float, color: Int, bold: Boolean) = TextView(this).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        paint.isFakeBoldText = bold
        gravity = Gravity.CENTER
    }

    private fun button(filled: Boolean) = Button(this).apply {
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        paint.isFakeBoldText = true
        stateListAnimator = null
        setTextColor(if (filled) Color.WHITE else CELESTE)
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(if (filled) CELESTE else 0xFFEAF1FA.toInt())
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "CanastaListen"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_ERROR = "error"
        const val DEFAULT_LANG = "es-AR"
        private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        private const val CELESTE = 0xFF0B5CAD.toInt()
        private const val INK = 0xFF142235.toInt()
        private const val MUTED = 0xFF5B6B80.toInt()

        /** Ошибка SpeechRecognizer → что отвечаем сайту. */
        internal fun errorFor(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "nomatch"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "denied"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> "network"
            else -> "unavailable"
        }

        /** «Язык не поддерживается» / «языка нет на телефоне» (Android 12+). */
        internal fun isLanguageError(code: Int): Boolean = code == 12 || code == 13

        /** Язык надписей — по языку распознавания: «ru-RU» → русский, «en-…» → английский, иначе испанский. */
        internal fun texts(lang: String): Map<String, String> = when (lang.lowercase().substringBefore('-')) {
            "ru" -> mapOf(
                "listening" to "Слушаю…",
                "hint" to "Скажите список: молоко, мате, 2 кг картошки",
                "done" to "Готово", "cancel" to "Отмена", "again" to "Ещё раз", "close" to "Закрыть", "settings" to "Настройки",
                "nomatch" to "Не расслышал", "nomatchHint" to "Говорите ближе к телефону и попробуйте ещё раз",
                "deniedTitle" to "Нужен микрофон",
                "denied" to "Чтобы надиктовать список, разрешите Canasta Cerca микрофон в настройках телефона.",
            )
            "en" -> mapOf(
                "listening" to "Listening…",
                "hint" to "Say your list: milk, yerba, 2 kilos of potatoes",
                "done" to "Done", "cancel" to "Cancel", "again" to "Try again", "close" to "Close", "settings" to "Settings",
                "nomatch" to "I didn’t catch that", "nomatchHint" to "Speak close to the phone and try again",
                "deniedTitle" to "Microphone needed",
                "denied" to "To dictate your list, allow Canasta Cerca to use the microphone in the phone settings.",
            )
            else -> mapOf(
                "listening" to "Te escucho…",
                "hint" to "Decí tu lista: leche, yerba, 2 kilos de papa",
                "done" to "Listo", "cancel" to "Cancelar", "again" to "Otra vez", "close" to "Cerrar", "settings" to "Ajustes",
                "nomatch" to "No te escuché", "nomatchHint" to "Hablá cerca del teléfono y probá otra vez",
                "deniedTitle" to "Hace falta el micrófono",
                "denied" to "Para dictar tu lista, permití el micrófono para Canasta Cerca en los ajustes del teléfono.",
            )
        }
    }
}
