package com.example.screentranslator

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DetectedRegion(
    val english: String,
    val screenRect: RectF,
    val lineCount: Int
)

data class TranslatedOverlayItem(
    val japanese: String,
    val screenRect: RectF,
    val lineCount: Int
)

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("screen_translator_v2_prefs", Context.MODE_PRIVATE)

    var hideBarOnStart: Boolean
        get() = sp.getBoolean("hide_bar_on_start", false)
        set(v) = sp.edit().putBoolean("hide_bar_on_start", v).apply()
}

object EnglishFilter {
    private val COMMON_TWO_LETTER = setOf(
        "go", "no", "ok", "on", "up", "to", "in", "of", "at", "by",
        "my", "we", "he", "it", "is", "be", "do", "or", "if", "so",
        "hp", "mp", "ap", "xp", "lv"
    )

    private val CONNECTORS = setOf(
        "of", "to", "the", "a", "an", "and", "or", "in", "on",
        "for", "with", "that", "which", "by", "from", "at", "as", "is", "are"
    )

    private fun isAsciiLetter(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z')

    private fun isVowel(c: Char): Boolean {
        return when (c.lowercaseChar()) {
            'a', 'e', 'i', 'o', 'u', 'y' -> true
            else -> false
        }
    }

    fun isGenuineEnglish(raw: String): Boolean {
        val text = raw.trim()
        if (text.length < 2) return false

        val lower = text.lowercase(Locale.ROOT)
        if (!lower.contains(' ')) {
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.") ||
                lower.endsWith(".com") || lower.endsWith(".info") || lower.endsWith(".net") ||
                lower.endsWith(".org") || lower.endsWith(".jp")
            ) {
                return false
            }
        }

        var nonSpace = 0
        var letters = 0
        var validWordCount = 0
        val currentWord = StringBuilder()

        fun flushWord() {
            if (currentWord.isEmpty()) return
            val w = currentWord.toString()
            currentWord.setLength(0)
            val wl = w.lowercase(Locale.ROOT)
            if (w.length == 2 && COMMON_TWO_LETTER.contains(wl)) {
                validWordCount++
                return
            }
            if (w.length >= 3) {
                var hasV = false
                var hasC = false
                var allNoise = true
                for (ch in wl) {
                    if (isVowel(ch)) hasV = true else hasC = true
                    if (ch != 'i' && ch != 'l') allNoise = false
                }
                if (hasV && hasC && !allNoise) {
                    validWordCount++
                }
            }
        }

        for (ch in text) {
            if (ch != ' ') nonSpace++
            if (isAsciiLetter(ch)) {
                letters++
                currentWord.append(ch)
            } else {
                flushWord()
            }
        }
        flushWord()

        if (validWordCount == 0 || nonSpace == 0) return false
        val ratio = letters.toFloat() / nonSpace.toFloat()
        return if (nonSpace <= 8) ratio >= 0.35f else ratio >= 0.48f
    }

    fun extractRegions(visionText: Text, scaleBack: Float, minTopPx: Float, excludeRect: RectF?): List<DetectedRegion> {
        val results = ArrayList<DetectedRegion>()

        for (block in visionText.textBlocks) {
            val lines = block.lines
            if (lines.isEmpty()) continue

            var accText = ""
            var accBox: Rect? = null
            var accLines = 0

            fun flushAcc() {
                val cleaned = accText.trim()
                val box = accBox
                if (box != null && cleaned.isNotEmpty() && isGenuineEnglish(cleaned)) {
                    val sr = RectF(
                        box.left * scaleBack,
                        box.top * scaleBack,
                        box.right * scaleBack,
                        box.bottom * scaleBack
                    )
                    if (sr.top >= minTopPx && sr.width() >= 18f && sr.height() >= 10f) {
                        val overlapsPanel = excludeRect != null && RectF.intersects(sr, excludeRect)
                        if (!overlapsPanel) {
                            results.add(DetectedRegion(cleaned, sr, max(1, accLines)))
                        }
                    }
                }
                accText = ""
                accBox = null
                accLines = 0
            }

            for (line in lines) {
                val lt = line.text.trim()
                val lb = line.boundingBox ?: continue
                if (lt.isEmpty()) continue

                if (accText.isEmpty()) {
                    accText = lt
                    accBox = Rect(lb)
                    accLines = 1
                } else {
                    val lastWord = accText.substringAfterLast(' ').lowercase(Locale.ROOT).trimEnd(',', ';')
                    val endsOpen = accText.endsWith(",") || accText.endsWith("-") || CONNECTORS.contains(lastWord)
                    val nextLower = lt.firstOrNull()?.isLowerCase() == true
                    val longContinuation = accText.length >= 32 &&
                        !accText.endsWith(".") && !accText.endsWith("!") && !accText.endsWith("?")

                    if (endsOpen || nextLower || longContinuation) {
                        accText = accText + " " + lt
                        accBox?.union(lb)
                        accLines++
                    } else {
                        flushAcc()
                        accText = lt
                        accBox = Rect(lb)
                        accLines = 1
                    }
                }
            }
            flushAcc()
        }

        // 近接する細切れのボックスを1つの段落・行として結合（マージ処理）
        return mergeNearbyRegions(results)
    }

    private fun mergeNearbyRegions(raw: List<DetectedRegion>): List<DetectedRegion> {
        if (raw.size <= 1) return raw

        val items = raw.sortedWith(compareBy<DetectedRegion>({ it.screenRect.top }, { it.screenRect.left })).toMutableList()
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            var i = 0
            while (i < items.size) {
                var j = i + 1
                while (j < items.size) {
                    val a = items[i]
                    val b = items[j]
                    val ra = a.screenRect
                    val rb = b.screenRect

                    val avgLineH = max(
                        12f,
                        min(ra.height() / max(1, a.lineCount), rb.height() / max(1, b.lineCount))
                    )

                    // 同じ行で横方向に近接しているか
                    val overlapY = min(ra.bottom, rb.bottom) - max(ra.top, rb.top)
                    val sameRow = overlapY > avgLineH * 0.35f
                    val gapX = max(0f, max(ra.left - rb.right, rb.left - ra.right))
                    val closeHorizontal = sameRow && gapX <= avgLineH * 2.2f

                    // 上下方向に近接し、横位置が重なっている（または左揃えに近い）か
                    val overlapX = min(ra.right, rb.right) - max(ra.left, rb.left)
                    val gapY = max(0f, max(ra.top - rb.bottom, rb.top - ra.bottom))
                    val alignedX = overlapX > min(ra.width(), rb.width()) * 0.2f || abs(ra.left - rb.left) <= avgLineH * 2.5f
                    val closeVertical = !sameRow && gapY <= avgLineH * 0.9f && alignedX

                    if (closeHorizontal || closeVertical) {
                        val unionRect = RectF(
                            min(ra.left, rb.left),
                            min(ra.top, rb.top),
                            max(ra.right, rb.right),
                            max(ra.bottom, rb.bottom)
                        )
                        val combinedText = if (closeHorizontal) {
                            if (ra.left <= rb.left) a.english + " " + b.english else b.english + " " + a.english
                        } else {
                            if (ra.top <= rb.top) a.english + " " + b.english else b.english + " " + a.english
                        }
                        val newLines = if (closeHorizontal) {
                            max(a.lineCount, b.lineCount)
                        } else {
                            a.lineCount + b.lineCount
                        }
                        items[i] = DetectedRegion(combinedText.trim(), unionRect, newLines)
                        items.removeAt(j)
                        mergedAny = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }
        return items
    }
}

object AutoTranslationEngine {
    private val cache = LruCache<String, String>(600)

    @Synchronized
    private fun getCached(key: String): String? = cache.get(key)

    @Synchronized
    private fun putCached(key: String, value: String) {
        cache.put(key, value)
    }

    fun translateAll(
        inputs: List<String>,
        mlTranslator: Translator?,
        mlReady: Boolean
    ): Map<String, String> {
        val out = HashMap<String, String>()
        val uncached = ArrayList<String>()

        for (raw in inputs) {
            val k = raw.trim()
            if (k.isEmpty()) continue
            val hit = getCached(k)
            if (hit != null) {
                out[k] = hit
            } else if (!uncached.contains(k)) {
                uncached.add(k)
            }
        }

        if (uncached.isEmpty()) return out

        for (chunk in uncached.chunked(8)) {
            if (chunk.size == 1) {
                val single = chunk[0]
                val gtx = fetchGoogleGtx(single)
                if (!gtx.isNullOrBlank()) {
                    putCached(single, gtx)
                    out[single] = gtx
                }
            } else {
                val joined = chunk.joinToString("\n")
                val batchRes = fetchGoogleGtx(joined)
                val split = batchRes?.split("\n")?.map { it.trim() }
                if (split != null && split.size == chunk.size) {
                    for (i in chunk.indices) {
                        if (split[i].isNotEmpty()) {
                            putCached(chunk[i], split[i])
                            out[chunk[i]] = split[i]
                        }
                    }
                } else {
                    for (item in chunk) {
                        val gtx = fetchGoogleGtx(item)
                        if (!gtx.isNullOrBlank()) {
                            putCached(item, gtx)
                            out[item] = gtx
                        }
                    }
                }
            }
        }

        if (mlReady && mlTranslator != null) {
            for (item in uncached) {
                if (!out.containsKey(item)) {
                    val localJa = translateWithMlKit(mlTranslator, item)
                    if (!localJa.isNullOrBlank()) {
                        putCached(item, localJa)
                        out[item] = localJa
                    }
                }
            }
        }

        return out
    }

    private fun fetchGoogleGtx(query: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=ja&dt=t&q=" + encoded
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4500
                readTimeout = 6500
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val root = JSONArray(body)
            val segs = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONArray(i) ?: continue
                sb.append(seg.optString(0, ""))
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun translateWithMlKit(translator: Translator, text: String): String? {
        val latch = CountDownLatch(1)
        var translated: String? = null
        translator.translate(text)
            .addOnSuccessListener { res ->
                translated = res
                latch.countDown()
            }
            .addOnFailureListener {
                latch.countDown()
            }
        try {
            latch.await(4, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        return translated?.trim()
    }
}

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var permBadge: TextView
    private lateinit var runningBadge: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
            }
        }
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        updateBadges()
    }

    private fun updateBadges() {
        if (!::permBadge.isInitialized) return
        val ok = Settings.canDrawOverlays(this)
        permBadge.text = if (ok) "● 重ねて表示の権限: 許可済み" else "▲ 重ねて表示の権限: 未許可（ステップ1を押してください）"
        permBadge.setTextColor(Color.parseColor(if (ok) "#34D399" else "#38BDF8"))

        val active = OverlayService.isRunning
        runningBadge.text = if (active) "● 現在：画面全体の自動翻訳が稼働中" else "○ 現在：停止中"
        runningBadge.setTextColor(Color.parseColor(if (active) "#34D399" else "#94A3B8"))
    }

    private fun startScreenCaptureFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "先にステップ1で「他のアプリの上に重ねて表示」をONにしてください", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), 101)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 101 && resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START
                putExtra(OverlayService.EXTRA_CODE, resultCode)
                putExtra(OverlayService.EXTRA_DATA, data)
            }
            startForegroundService(intent)
            val msg = if (prefs.hideBarOnStart) {
                "バー非表示で自動翻訳を開始しました（通知欄からいつでも操作・終了できます）"
            } else {
                "画面全体の自動翻訳を開始しました！"
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        }
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090D16"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(32))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "画面翻訳 v2.1"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "APIキー不要・画面全体の英語を自動で日本語に重ねて表示"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, dp(10))
        })

        runningBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(14))
        }
        root.addView(runningBadge)

        val startCard = card()
        startCard.addView(labelTitle("画面全体の自動翻訳"))

        permBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(2), 0, dp(10))
        }
        startCard.addView(permBadge)

        val hideCheck = CheckBox(this).apply {
            text = "起動時から上部の操作バーを非表示にする"
            isChecked = prefs.hideBarOnStart
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnCheckedChangeListener { _, checked ->
                prefs.hideBarOnStart = checked
            }
        }
        startCard.addView(hideCheck, mb(dp(12)))

        startCard.addView(btn("ステップ1: 「他のアプリの上に重ねて表示」を許可", "#1E293B", "#E2E8F0", false) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        }, mb(dp(10)))

        startCard.addView(btn("ステップ2: 画面全体の自動翻訳をスタート", "#38BDF8", "#090D16", true) {
            startScreenCaptureFlow()
        }, mb(dp(10)))

        startCard.addView(btn("上部バーの表示 / 非表示を切り替え", "#1E293B", "#7DD3FC", false) {
            if (OverlayService.isRunning) {
                startService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_TOGGLE_BAR
                })
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "先に自動翻訳をスタートしてください", Toast.LENGTH_SHORT).show()
            }
        }, mb(dp(10)))

        startCard.addView(btn("自動翻訳を終了する", "#3F1D28", "#FDA4AF", false) {
            stopService(Intent(this, OverlayService::class.java))
            updateBadges()
            Toast.makeText(this, "終了しました", Toast.LENGTH_SHORT).show()
        })

        startCard.addView(TextView(this).apply {
            text = "※上部バーの「隠す」を押すと画面からバーが完全に消え、邪魔になりません。バーを戻したい時や終了したい時は、スマホ画面を上から下にスワイプして通知欄の「バー表示」「終了」を押してください。"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(12), 0, 0)
        })

        root.addView(startCard)

        updateBadges()
        return scroll
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = box("#111827", "#1E293B", dp(16))
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun labelTitle(t: String) = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#38BDF8"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(6))
    }

    private fun btn(t: String, bg: String, fg: String, bold: Boolean, click: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setTextColor(Color.parseColor(fg))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        background = box(bg, bg, dp(12))
        setPadding(dp(14), dp(11), dp(14), dp(11))
        setOnClickListener { click() }
    }

    private fun box(fill: String, stroke: String, rad: Int) = GradientDrawable().apply {
        cornerRadius = rad.toFloat()
        setColor(Color.parseColor(fill))
        setStroke(dp(1), Color.parseColor(stroke))
    }

    private fun mb(px: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = px }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
}

class OverlayService : Service() {
    companion object {
        const val ACTION_START = "START_OVERLAY"
        const val ACTION_STOP = "STOP_OVERLAY"
        const val ACTION_TOGGLE_BAR = "TOGGLE_BAR"
        const val ACTION_TOGGLE_AUTO = "TOGGLE_AUTO"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH_ID = "screen_trans_v2_ch"
        private const val NOTIF_ID = 9002

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private lateinit var prefs: Prefs
    private lateinit var uiCtx: Context
    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var recognizer: TextRecognizer
    private var mlTranslator: Translator? = null
    @Volatile private var mlModelReady = false

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0
    private var capH = 0

    private var lensView: LensOverlayView? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private lateinit var autoBtn: TextView

    private var autoMode = true
    private var barHidden = false
    @Volatile private var busy = false
    @Volatile private var lastCleanSig: FloatArray? = null
    @Volatile private var lastCompositedSig: FloatArray? = null
    @Volatile private var hasVisibleLabels = false

    private val autoLoop = object : Runnable {
        override fun run() {
            if (!autoMode) return
            scanAndTranslateTick()
            handler.postDelayed(this, 1400L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = Prefs(this)

        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.JAPANESE)
            .build()
        val client = Translation.getClient(options)
        mlTranslator = client
        client.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { mlModelReady = true }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_ID, "画面翻訳オーバーレイ", NotificationManager.IMPORTANCE_LOW)
        )
        uiCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = getSystemService(DisplayManager::class.java)
            createDisplayContext(dm.getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            this
        }
        wm = uiCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_BAR -> {
                if (projection != null) {
                    setBarHiddenState(!barHidden)
                } else {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_AUTO -> {
                if (projection != null) {
                    setAutoModeState(!autoMode)
                } else {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }

        barHidden = prefs.hideBarOnStart
        val notif = buildNotif()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (intent?.action == ACTION_START) {
            val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_DATA)
            }
            if (code == Activity.RESULT_OK && data != null) {
                initProjection(code, data)
                initOverlayViews()
                setBarHiddenState(prefs.hideBarOnStart, showToastMsg = false)
                setAutoModeState(true)
            } else {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clearDisplayedLabels()
        handler.postDelayed({
            resizeProjection()
        }, 250L)
    }

    private fun initProjection(code: Int, data: Intent) {
        releaseProjection()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data) ?: run {
            stopSelf()
            return
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)

        val (sw, sh, dpi) = metrics()
        capW = max(2, sw and 1.inv())
        capH = max(2, sh and 1.inv())
        val ir = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = ir
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenTransV2Cap", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, handler
        )
    }

    private fun resizeProjection() {
        val vd = virtualDisplay ?: return
        val (sw, sh, dpi) = metrics()
        val nw = max(2, sw and 1.inv())
        val nh = max(2, sh and 1.inv())
        if (nw == capW && nh == capH) return
        capW = nw
        capH = nh
        lastCleanSig = null
        lastCompositedSig = null
        val old = reader
        val ir = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = ir
        vd.resize(capW, capH, dpi)
        vd.surface = ir.surface
        old?.close()
    }

    private fun acquireCleanBitmap(): Bitmap? {
        val ir = reader ?: return null
        val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        return try {
            val iw = img.width
            val ih = img.height
            val plane = img.planes[0]
            val buf = plane.buffer
            val ps = plane.pixelStride
            val padPixels = max(0, (plane.rowStride - ps * iw) / ps)

            val padded = Bitmap.createBitmap(iw + padPixels, ih, Bitmap.Config.ARGB_8888)
            buf.rewind()
            padded.copyPixelsFromBuffer(buf)
            img.close()

            if (padPixels > 0) {
                val exact = Bitmap.createBitmap(padded, 0, 0, iw, ih)
                padded.recycle()
                exact
            } else {
                padded
            }
        } catch (_: Exception) {
            try { img.close() } catch (_: Exception) {}
            null
        }
    }

    private fun getPanelScreenRect(): RectF? {
        val pv = panelView ?: return null
        if (barHidden || pv.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        pv.getLocationOnScreen(loc)
        return RectF(
            loc[0].toFloat(),
            loc[1].toFloat(),
            (loc[0] + pv.width).toFloat(),
            (loc[1] + pv.height).toFloat()
        )
    }

    private fun scanAndTranslateTick() {
        if (busy || !autoMode) return
        val peekBmp = acquireCleanBitmap() ?: return

        busy = true
        val panelRect = getPanelScreenRect()
        val isPortrait = capH > capW
        val statusBarCutoff = if (isPortrait) dp(28).toFloat() else dp(6).toFloat()

        executor.execute {
            var targetBmp: Bitmap? = peekBmp
            var ocrBmp: Bitmap? = null
            try {
                val nowSig = signature32(peekBmp)

                if (hasVisibleLabels) {
                    val compSig = lastCompositedSig
                    if (compSig == null) {
                        lastCompositedSig = nowSig
                        return@execute
                    }
                    if (sigDiff(nowSig, compSig) < 4.2f) {
                        return@execute
                    }

                    // 画面が切り替わったため古い訳ラベルを一旦クリアしてクリーンなフレームを取得
                    val clearLatch = CountDownLatch(1)
                    handler.post {
                        lensView?.setItems(emptyList())
                        hasVisibleLabels = false
                        lastCompositedSig = null
                        clearLatch.countDown()
                    }
                    clearLatch.await(1, TimeUnit.SECONDS)
                    Thread.sleep(110)

                    var freshBmp = acquireCleanBitmap()
                    if (freshBmp == null) {
                        Thread.sleep(65)
                        freshBmp = acquireCleanBitmap()
                    }
                    if (freshBmp != null) {
                        peekBmp.recycle()
                        targetBmp = freshBmp
                    }
                } else {
                    val prevClean = lastCleanSig
                    if (prevClean != null && sigDiff(nowSig, prevClean) < 3.5f) {
                        return@execute
                    }
                }

                val src = targetBmp ?: return@execute
                lastCleanSig = signature32(src)

                val longest = max(src.width, src.height)
                val maxOcrSide = 1360
                val scale = if (longest > maxOcrSide) maxOcrSide.toFloat() / longest.toFloat() else 1f
                val bitmapForOcr: Bitmap = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        src,
                        max(32, (src.width * scale).roundToInt()),
                        max(32, (src.height * scale).roundToInt()),
                        true
                    )
                } else {
                    src
                }
                ocrBmp = bitmapForOcr
                val scaleBack = 1f / scale

                val ocrLatch = CountDownLatch(1)
                var visionResult: Text? = null
                recognizer.process(InputImage.fromBitmap(bitmapForOcr, 0))
                    .addOnSuccessListener { res ->
                        visionResult = res
                        ocrLatch.countDown()
                    }
                    .addOnFailureListener {
                        ocrLatch.countDown()
                    }
                ocrLatch.await(6, TimeUnit.SECONDS)

                val vt = visionResult ?: return@execute
                val regions = EnglishFilter.extractRegions(vt, scaleBack, statusBarCutoff, panelRect)

                if (regions.isEmpty()) {
                    handler.post { clearDisplayedLabels() }
                    return@execute
                }

                val translations = AutoTranslationEngine.translateAll(
                    regions.map { it.english },
                    mlTranslator,
                    mlModelReady
                )

                val overlayItems = ArrayList<TranslatedOverlayItem>()
                for (r in regions) {
                    val ja = translations[r.english]?.trim() ?: continue
                    if (ja.isNotEmpty() && ja.lowercase(Locale.ROOT) != r.english.lowercase(Locale.ROOT)) {
                        overlayItems.add(TranslatedOverlayItem(ja, r.screenRect, r.lineCount))
                    }
                }

                if (!autoMode) return@execute

                handler.post {
                    if (overlayItems.isEmpty()) {
                        clearDisplayedLabels()
                    } else {
                        lastCompositedSig = null
                        hasVisibleLabels = true
                        lensView?.setItems(overlayItems)
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (ocrBmp != null && ocrBmp !== targetBmp) {
                    ocrBmp.recycle()
                }
                targetBmp?.recycle()
                busy = false
            }
        }
    }

    private fun clearDisplayedLabels() {
        hasVisibleLabels = false
        lastCompositedSig = null
        lensView?.setItems(emptyList())
    }

    private fun signature32(bmp: Bitmap): FloatArray {
        val t = Bitmap.createScaledBitmap(bmp, 32, 32, true)
        val px = IntArray(1024)
        t.getPixels(px, 0, 32, 0, 0, 32, 32)
        if (t !== bmp) t.recycle()
        return FloatArray(1024) { i ->
            val c = px[i]
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
    }

    private fun sigDiff(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }

    private fun initOverlayViews() {
        if (lensView != null) return

        // Android 12+ (Pixel 9a) のタッチ貫通セキュリティ仕様を満たす安全なウィンドウ不透明度 (< 0.8f)
        val touchPassAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val im = getSystemService(Context.INPUT_SERVICE) as InputManager
            (im.maximumObscuringOpacityForTouch - 0.03f).coerceIn(0.55f, 0.78f)
        } else {
            0.85f
        }

        val lv = LensOverlayView(uiCtx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = touchPassAlpha
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        wm.addView(lv, lp)
        lensView = lv

        val pv = buildCompactTopBar()
        val pp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(38)
        }
        wm.addView(pv, pp)
        panelView = pv
        panelParams = pp
    }

    private fun buildCompactTopBar(): View {
        val bar = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.argb(225, 15, 23, 42))
                setStroke(dp(1), Color.parseColor("#38BDF8"))
            }
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }

        val drag = TextView(uiCtx).apply {
            text = "≡"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(2), dp(8), dp(2))
        }
        attachDrag(drag)
        bar.addView(drag)

        autoBtn = chip("● 自動訳中", "#065F46", "#ECFDF5", true) {
            setAutoModeState(!autoMode)
        }
        bar.addView(autoBtn, gap())

        bar.addView(chip("バーを隠す", "#1E293B", "#E2E8F0", false) {
            setBarHiddenState(true, showToastMsg = true)
        }, gap())

        bar.addView(chip("×", "#3F1D28", "#FDA4AF", false) {
            stopSelf()
        })

        return bar
    }

    private fun setBarHiddenState(hide: Boolean, showToastMsg: Boolean = false) {
        barHidden = hide
        panelView?.visibility = if (hide) View.GONE else View.VISIBLE
        lastCompositedSig = null
        refreshNotification()
        if (hide && showToastMsg) {
            Toast.makeText(
                this,
                "バーを非表示にしました（通知欄の「バー表示」から戻せます）",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setAutoModeState(enable: Boolean) {
        autoMode = enable
        handler.removeCallbacks(autoLoop)
        if (::autoBtn.isInitialized) {
            if (enable) {
                autoBtn.text = "● 自動訳中"
                autoBtn.background = pill("#065F46", "#10B981")
            } else {
                autoBtn.text = "一時停止中"
                autoBtn.background = pill("#1E293B", "#475569")
            }
        }
        if (enable) {
            lastCleanSig = null
            lastCompositedSig = null
            handler.post(autoLoop)
        } else {
            clearDisplayedLabels()
        }
        refreshNotification()
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotif())
    }

    private fun attachDrag(handle: View) {
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        handle.setOnTouchListener { _, ev ->
            val p = panelParams ?: return@setOnTouchListener false
            val v = panelView ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = p.x; sy = p.y; tx = ev.rawX; ty = ev.rawY; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (sw, sh, _) = metrics()
                    p.x = (sx + (ev.rawX - tx).roundToInt()).coerceIn(0, max(0, sw - dp(80)))
                    p.y = (sy + (ev.rawY - ty).roundToInt()).coerceIn(0, max(0, sh - dp(40)))
                    wm.updateViewLayout(v, p)
                    true
                }
                else -> false
            }
        }
    }

    private fun chip(t: String, bg: String, fg: String, bold: Boolean, click: () -> Unit) = TextView(uiCtx).apply {
        text = t
        setTextColor(Color.parseColor(fg))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        background = pill(bg, bg)
        setPadding(dp(9), dp(4), dp(9), dp(4))
        setOnClickListener { click() }
    }

    private fun pill(fill: String, stroke: String) = GradientDrawable().apply {
        cornerRadius = dp(99).toFloat()
        setColor(Color.parseColor(fill))
        setStroke(dp(1), Color.parseColor(stroke))
    }

    private fun gap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { rightMargin = dp(5) }

    private fun metrics(): Triple<Int, Int, Int> {
        val dpi = uiCtx.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            val dm = uiCtx.resources.displayMetrics
            Triple(dm.widthPixels, dm.heightPixels, dpi)
        }
    }

    private fun dp(v: Int) = (v * uiCtx.resources.displayMetrics.density).roundToInt()

    private fun buildNotif(): Notification {
        val pFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val toggleBarPending = PendingIntent.getService(
            this, 1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_TOGGLE_BAR },
            pFlags
        )
        val toggleAutoPending = PendingIntent.getService(
            this, 2,
            Intent(this, OverlayService::class.java).apply { action = ACTION_TOGGLE_AUTO },
            pFlags
        )
        val stopPending = PendingIntent.getService(
            this, 3,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            pFlags
        )
        val openAppPending = PendingIntent.getActivity(
            this, 4,
            Intent(this, MainActivity::class.java),
            pFlags
        )

        val barActionLabel = if (barHidden) "バー表示" else "バーを隠す"
        val autoActionLabel = if (autoMode) "一時停止" else "自動再開"
        val stateDesc = if (autoMode) "画面全体の英語→日本語を自動翻訳中" else "一時停止中"

        return Notification.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("画面翻訳 (" + (if (barHidden) "バー非表示" else "バー表示中") + ")")
            .setContentText(stateDesc)
            .setContentIntent(openAppPending)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_view, barActionLabel, toggleBarPending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, autoActionLabel, toggleAutoPending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "終了", stopPending).build())
            .setOngoing(true)
            .build()
    }

    private fun releaseProjection() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
    }

    override fun onDestroy() {
        isRunning = false
        autoMode = false
        handler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        try { recognizer.close() } catch (_: Exception) {}
        try { mlTranslator?.close() } catch (_: Exception) {}
        lensView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        releaseProjection()
        super.onDestroy()
    }
}

class LensOverlayView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    private var items: List<TranslatedOverlayItem> = emptyList()
    private val loc = IntArray(2)
    private val boxRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        // 不透明度を95% (alpha 242) まで上げて背後の英文が透けにくくする
        color = Color.argb(242, 8, 12, 22)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * d
        color = Color.argb(185, 56, 189, 248)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun setItems(newItems: List<TranslatedOverlayItem>) {
        items = newItems
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return
        getLocationOnScreen(loc)
        val ox = loc[0].toFloat()
        val oy = loc[1].toFloat()

        for (item in items) {
            val vx = item.screenRect.left - ox
            val vy = item.screenRect.top - oy
            val vw = item.screenRect.width()
            val vh = item.screenRect.height()

            if (vy + vh < 0f || vy > height || vx + vw < 0f || vx > width) continue

            val singleLineH = vh / max(1, item.lineCount).toFloat()
            val baseTextSize = (singleLineH * 0.68f).coerceIn(11f * d, 19f * d)
            val maxRightSpan = max(48f * d, width - vx - 6f * d)
            val availWidth = min(maxRightSpan, max(vw, 130f * d))
                .roundToInt()
                .coerceAtLeast((48f * d).roundToInt())

            textPaint.textSize = baseTextSize
            var layout = StaticLayout.Builder
                .obtain(item.japanese, 0, item.japanese.length, textPaint, availWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.08f)
                .setIncludePad(false)
                .build()

            if (layout.height > vh * 1.45f && baseTextSize > 11.5f * d) {
                textPaint.textSize = max(10.5f * d, baseTextSize * 0.82f)
                layout = StaticLayout.Builder
                    .obtain(item.japanese, 0, item.japanese.length, textPaint, availWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.06f)
                    .setIncludePad(false)
                    .build()
            }

            var maxLineW = 0f
            for (i in 0 until layout.lineCount) {
                maxLineW = max(maxLineW, layout.getLineWidth(i))
            }

            // 元の英文の1行目からしっかり覆うように余白を広めに確保し、左上に合わせる
            val padH = 8f * d
            val padTop = 6f * d
            val padBottom = 6f * d
            val coverTopOffset = 4f * d
            val left = max(2f * d, vx - padH * 0.6f)
            val top = max(2f * d, vy - padTop - coverTopOffset)
            val right = min(width - 2f * d, left + max(vw + padH * 1.2f, maxLineW + padH * 2f))
            val bottom = min(height - 2f * d, top + max(vh + padTop + padBottom + coverTopOffset, layout.height + padTop + padBottom))

            boxRect.set(left, top, right, bottom)
            canvas.drawRoundRect(boxRect, 8f * d, 8f * d, bgPaint)
            canvas.drawRoundRect(boxRect, 8f * d, 8f * d, borderPaint)

            canvas.save()
            canvas.translate(left + padH, top + padTop)
            layout.draw(canvas)
            canvas.restore()
        }
    }
}
