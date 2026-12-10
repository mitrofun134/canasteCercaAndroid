package ar.canastacerca

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * «Leer el precio de la góndola» (T15, `docs/specs/opiniones-y-privacidad.md` §1.2b п. 3): камера с рамкой «Apuntá al
 * precio», текст распознаёт ML Kit на телефоне (модель из Google Play services, без нашей сети), цену выбирает
 * PriceParser; «¿$ 6.900?» [Sí] [Corregir]. Сайту уходит только число — кадр нигде не сохраняется.
 *
 * Вход — PriceReaderActivity.Read (lang сайта, gondola — после сканера: «Ahora apuntá al precio de la góndola»);
 * выход — Result: price (null — закрыли или не смогли), edited (нажали «Corregir»), sure, error (unavailable | denied).
 */
class PriceReaderActivity : ComponentActivity() {

    data class Request(val lang: String, val gondola: Boolean)
    data class Result(val price: Long?, val edited: Boolean, val sure: Boolean, val error: String?)

    class Read : ActivityResultContract<Request, Result>() {
        override fun createIntent(context: Context, input: Request): Intent =
            Intent(context, PriceReaderActivity::class.java)
                .putExtra(EXTRA_LANG, input.lang)
                .putExtra(EXTRA_GONDOLA, input.gondola)

        override fun parseResult(resultCode: Int, intent: Intent?): Result {
            if (intent == null) return Result(null, false, false, null)
            val price = intent.getLongExtra(EXTRA_PRICE, -1L).takeIf { it >= 0 }
            return Result(price, intent.getBooleanExtra(EXTRA_EDITED, false), intent.getBooleanExtra(EXTRA_SURE, false),
                intent.getStringExtra(EXTRA_ERROR))
        }
    }

    private lateinit var preview: PreviewView
    private lateinit var frame: FrameOverlay
    private lateinit var hint: TextView
    private lateinit var card: LinearLayout
    private lateinit var asked: TextView
    private lateinit var t: Map<String, String>

    private var recognizer: TextRecognizer? = null
    private var analysis: ExecutorService? = null
    @Volatile private var lastValue = -1L
    @Volatile private var repeats = 0
    @Volatile private var shown: PriceParser.Price? = null
    @Volatile private var finished = false
    private var startedAt = 0L

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else finishWith(null, edited = false, error = "denied")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val lang = intent.getStringExtra(EXTRA_LANG).orEmpty()
        t = texts(lang)
        val gondola = intent.getBooleanExtra(EXTRA_GONDOLA, false)
        setContentView(layout(gondola))
        startedAt = SystemClock.elapsedRealtime()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analysis?.shutdown()
        recognizer?.close()
    }

    /* ---------- Экран ---------- */

    private fun layout(gondola: Boolean): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        root.addView(preview, FrameLayout.LayoutParams(MATCH, MATCH))
        frame = FrameOverlay(this)
        root.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        top.addView(text(t.getValue(if (gondola) "gondola" else "title"), 20f, bold = true))
        hint = text(t.getValue("hint"), 15f, bold = false).apply { alpha = 0.9f }
        top.addView(hint)
        root.addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(16))
        }
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(Color.WHITE, 18f)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            visibility = View.GONE
        }
        asked = TextView(this).apply {
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
        }
        card.addView(asked, LinearLayout.LayoutParams(MATCH, WRAP))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button(t.getValue("fix"), filled = false) { shown?.let { finishWith(it, edited = true) } }, weight())
        row.addView(View(this), LinearLayout.LayoutParams(dp(12), 1))
        row.addView(button(t.getValue("yes"), filled = true) { shown?.let { finishWith(it, edited = false) } }, weight())
        card.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        bottom.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })
        bottom.addView(button(t.getValue("cancel"), filled = false, dark = true) { finishWith(null, edited = false) },
            LinearLayout.LayoutParams(MATCH, dp(48)))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            top.updatePadding(top = dp(16) + bars.top)
            bottom.updatePadding(bottom = dp(16) + bars.bottom)
            insets
        }
        return root
    }

    /* ---------- Камера и распознавание ---------- */

    private fun startCamera() {
        val rec = runCatching { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }.getOrNull()
            ?: return finishWith(null, edited = false, error = "unavailable")
        recognizer = rec
        val exec = Executors.newSingleThreadExecutor().also { analysis = it }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull()
                ?: return@addListener finishWith(null, edited = false, error = "unavailable")
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            // 1280×720: мелкие строки ценника («x kg», «c/u») тоже читаются — по ним отбрасываем «не цену товара»
            val size = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val an = ImageAnalysis.Builder()
                .setResolutionSelector(size)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            an.setAnalyzer(exec) { image -> analyze(rec, image) }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
            }.onFailure {
                Log.w(TAG, "камера не открылась", it)
                finishWith(null, edited = false, error = "unavailable")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Кадр: текст ML Kit → строки, что внутри рамки (середина кадра), → PriceParser. Одна и та же цена в двух кадрах подряд —
     * показываем «¿$ …?». Модель ещё не скачалась (Play services) — подсказка и следующий кадр.
     */
    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(rec: TextRecognizer, proxy: ImageProxy) {
        val media = proxy.image
        if (media == null || finished) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val w = if (rotation % 180 == 0) proxy.width else proxy.height
        val h = if (rotation % 180 == 0) proxy.height else proxy.width
        rec.process(InputImage.fromMediaImage(media, rotation))
            .addOnSuccessListener { text ->
                val box = frame.fraction()
                val pieces = mutableListOf<PriceParser.Piece>()
                for (block in text.textBlocks) for (line in block.lines) {
                    val r = line.boundingBox ?: continue
                    val cx = r.exactCenterX() / w
                    val cy = r.exactCenterY() / h
                    if (cx < box.left || cx > box.right || cy < box.top || cy > box.bottom) continue
                    pieces += PriceParser.Piece(line.text, r.height().toFloat())
                }
                val price = PriceParser.read(pieces)
                runOnUiThread { onPrice(price) }
            }
            .addOnFailureListener { e ->
                val waiting = e is MlKitException && e.errorCode == MlKitException.UNAVAILABLE
                if (waiting) runOnUiThread { hint.text = t.getValue("preparing") }
                Log.w(TAG, "распознавание: ${e.message}")
            }
            .addOnCompleteListener { proxy.close() }
    }

    private fun onPrice(price: PriceParser.Price?) {
        if (finished) return
        if (price == null) {
            repeats = 0
            lastValue = -1L
            if (shown == null && SystemClock.elapsedRealtime() - startedAt > 4_000L) hint.text = t.getValue("closer")
            return
        }
        repeats = if (price.value == lastValue) repeats + 1 else 1
        lastValue = price.value
        if (repeats < 2 || shown?.value == price.value) return
        if (shown == null) {
            frame.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY,
            )
        }
        shown = price
        asked.text = t.getValue("ask").format(money(price.value))
        card.visibility = View.VISIBLE
    }

    private fun finishWith(price: PriceParser.Price?, edited: Boolean, error: String? = null) {
        if (finished) return
        finished = true
        val data = Intent().putExtra(EXTRA_EDITED, edited).putExtra(EXTRA_SURE, price?.sure == true)
        price?.let { data.putExtra(EXTRA_PRICE, it.value) }
        error?.let { data.putExtra(EXTRA_ERROR, it) }
        setResult(RESULT_OK, data)
        finish()
    }

    /* ---------- Мелочи ---------- */

    private fun text(s: String, sp: Float, bold: Boolean) = TextView(this).apply {
        text = s
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        paint.isFakeBoldText = bold
        setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
    }

    private fun button(s: String, filled: Boolean, dark: Boolean = false, onTap: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        paint.isFakeBoldText = true
        stateListAnimator = null
        when {
            filled -> { setTextColor(Color.WHITE); background = round(CELESTE, 24f) }
            dark -> { setTextColor(Color.WHITE); background = round(0x66000000, 24f) }
            else -> { setTextColor(CELESTE); background = round(0xFFEAF1FA.toInt(), 24f) }
        }
        minHeight = dp(48)
        setOnClickListener { onTap() }
    }

    private fun round(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
    }

    private fun weight() = LinearLayout.LayoutParams(0, dp(48), 1f)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Рамка «Apuntá al precio»: затемнение вокруг, скруглённый прямоугольник в середине. */
    private class FrameOverlay(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
        private val dim = Paint().apply { color = 0x88000000.toInt() }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 3f * resources.displayMetrics.density
        }
        private val rect = RectF()
        private val path = Path()

        /** Рамка в долях экрана — те же доли берём из кадра камеры. */
        fun fraction() = RectF(0.08f, 0.30f, 0.92f, 0.62f)

        override fun onDraw(canvas: Canvas) {
            val f = fraction()
            rect.set(f.left * width, f.top * height, f.right * width, f.bottom * height)
            val r = 18f * resources.displayMetrics.density
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            path.addRoundRect(rect, r, r, Path.Direction.CW)
            canvas.drawPath(path, dim)
            canvas.drawRoundRect(rect, r, r, line)
        }
    }

    companion object {
        private const val TAG = "CanastaCerca"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val INK = 0xFF142235.toInt()
        private const val CELESTE = 0xFF0B5CAD.toInt()
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_GONDOLA = "gondola"
        private const val EXTRA_PRICE = "price"
        private const val EXTRA_EDITED = "edited"
        private const val EXTRA_SURE = "sure"
        private const val EXTRA_ERROR = "error"

        /** «$ 6.900» — как на сайте (точка — разделитель тысяч). */
        fun money(v: Long): String = "$ " + String.format(java.util.Locale.ROOT, "%,d", v).replace(',', '.')

        /** Тексты — по языку сайта (es, ru, en), иначе по языку телефона. */
        fun texts(siteLang: String): Map<String, String> {
            val lang = siteLang.ifEmpty { java.util.Locale.getDefault().language }
            return when (lang) {
                "ru" -> mapOf(
                    "title" to "Наведите на цену", "gondola" to "Теперь наведите на цену на полке",
                    "hint" to "Крупная цена на ценнике полки — в рамку", "closer" to "Не получается прочитать — поднесите ближе",
                    "preparing" to "Готовим распознавание… через минуту получится", "ask" to "%s?", "yes" to "Да",
                    "fix" to "Исправить", "cancel" to "Отмена",
                )
                "en" -> mapOf(
                    "title" to "Point at the price", "gondola" to "Now point at the shelf price",
                    "hint" to "The big price on the shelf tag, inside the frame", "closer" to "Can't read it — move closer",
                    "preparing" to "Getting the reader ready… try again in a minute", "ask" to "%s?", "yes" to "Yes",
                    "fix" to "Correct", "cancel" to "Cancel",
                )
                else -> mapOf(
                    "title" to "Apuntá al precio", "gondola" to "Ahora apuntá al precio de la góndola",
                    "hint" to "El precio grande del cartel de la góndola, dentro del marco",
                    "closer" to "No lo leo bien — acercate un poco",
                    "preparing" to "Preparando el lector… probá en un minuto", "ask" to "¿%s?", "yes" to "Sí",
                    "fix" to "Corregir", "cancel" to "Cancelar",
                )
            }
        }
    }
}
