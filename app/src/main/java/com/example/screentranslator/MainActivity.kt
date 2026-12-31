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
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RoiRatio(val x: Float, val y: Float, val w: Float, val h: Float)

data class LensResult(
    val hasText: Boolean,
    val japanese: String,
    val wordsSummary: String
)

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("screen_translator_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    var roi: RoiRatio
        get() = RoiRatio(
            sp.getFloat("rx", 0.10f),
            sp.getFloat("ry", 0.58f),
            sp.getFloat("rw", 0.80f),
            sp.getFloat("rh", 0.32f)
        )
        set(r) {
            sp.edit()
                .putFloat("rx", r.x.coerceIn(0f, 0.9f))
                .putFloat("ry", r.y.coerceIn(0f, 0.9f))
                .putFloat("rw", r.w.coerceIn(0.1f, 1f))
                .putFloat("rh", r.h.coerceIn(0.08f, 1f))
                .apply()
        }
}

object GeminiLensClient {
    private val MODELS = arrayOf("gemini-2.5-flash", "gemini-2.0-flash")

    fun translate(bitmap: Bitmap, apiKey: String): Result<LensResult> {
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("APIキーが未設定です"))
        }

        val scaled = scaleDown(bitmap, 1200)
        val b64 = ByteArrayOutputStream().use { bos ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        if (scaled !== bitmap) scaled.recycle()

        val sysPrompt = """
            画像内の英語テキストを読み取り、Googleレンズのようにシンプルで自然な日本語に翻訳してください。
            あわせて画面内の主な英単語・熟語の意味も抽出してください。英語が無い場合は hasText を false にしてください。
            必ず以下のJSON形式のみで返答してください:
            {
              "hasText": true,
              "japanese": "全体の自然な日本語訳",
              "words": [
                {"word": "英単語", "meaning": "意味"}
              ]
            }
        """.trimIndent()

        val reqJson = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", "画像内の英語を翻訳し、主な英単語の意味を出力してください。"))
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    }))
                })
            }))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.1)
            })
        }

        var lastErr: Exception? = null
        for (model in MODELS) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 16000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(reqJson.toString())
                }
                val code = conn.responseCode
                if (code == 404) continue
                val body = if (code in 200..299) {
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                } else {
                    val err = conn.errorStream?.let {
                        BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                    } ?: ""
                    throw RuntimeException("HTTP " + code + ": " + err.take(90))
                }

                val text = JSONObject(body)
                    .optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                    ?.optJSONObject(0)?.optString("text", "") ?: ""

                val clean = text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val parsed = JSONObject(clean)
                val wordsArr = parsed.optJSONArray("words") ?: JSONArray()
                val wordsBuilder = StringBuilder()
                for (i in 0 until min(wordsArr.length(), 8)) {
                    val obj = wordsArr.optJSONObject(i) ?: continue
                    val w = obj.optString("word", "").trim()
                    val m = obj.optString("meaning", "").trim()
                    if (w.isNotEmpty() && m.isNotEmpty()) {
                        if (wordsBuilder.isNotEmpty()) wordsBuilder.append("  /  ")
                        wordsBuilder.append(w).append(": ").append(m)
                    }
                }

                return Result.success(
                    LensResult(
                        hasText = parsed.optBoolean("hasText", false),
                        japanese = parsed.optString("japanese", "").trim(),
                        wordsSummary = wordsBuilder.toString()
                    )
                )
            } catch (e: Exception) {
                lastErr = e
            } finally {
                conn?.disconnect()
            }
        }
        return Result.failure(lastErr ?: RuntimeException("通信エラー"))
    }

    private fun scaleDown(src: Bitmap, maxSide: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxSide) return src
        val r = maxSide.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            max(24, (src.width * r).roundToInt()),
            max(24, (src.height * r).roundToInt()),
            true
        )
    }
}

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var permBadge: TextView
    private lateinit var apiInput: EditText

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
        updateBadge()
    }

    private fun updateBadge() {
        if (!::permBadge.isInitialized) return
        val ok = Settings.canDrawOverlays(this)
        permBadge.text = if (ok) "● 重ねて表示の権限: 許可済み" else "▲ 重ねて表示の権限: 未許可（ステップ1を押してください）"
        permBadge.setTextColor(Color.parseColor(if (ok) "#34D399" else "#38BDF8"))
    }

    private fun startScreenCaptureFlow() {
        prefs.apiKey = apiInput.text.toString()
        if (prefs.apiKey.isBlank()) {
            Toast.makeText(this, "先にGemini APIキーを入力してください", Toast.LENGTH_LONG).show()
            return
        }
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
            Toast.makeText(this, "起動しました！XStreamingを開いてください", Toast.LENGTH_SHORT).show()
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
            text = "画面翻訳"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "XStreaming プレイ中の英語・英単語をその場でシンプル翻訳"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, dp(18))
        })

        // APIキーカード
        val apiCard = card()
        apiCard.addView(labelTitle("Gemini APIキー"))
        apiInput = EditText(this).apply {
            hint = "AIzaSy..."
            setHintTextColor(Color.parseColor("#475569"))
            setText(prefs.apiKey)
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = box("#090D16", "#334155", dp(10))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        apiCard.addView(apiInput, mb(dp(8)))
        apiCard.addView(btn("APIキーを保存", "#1E293B", "#38BDF8", false) {
            prefs.apiKey = apiInput.text.toString()
            Toast.makeText(this, "保存しました", Toast.LENGTH_SHORT).show()
        })
        root.addView(apiCard, mb(dp(16)))

        // 起動カード
        val startCard = card()
        startCard.addView(labelTitle("オーバーレイ起動"))
        permBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(2), 0, dp(10))
        }
        startCard.addView(permBadge)

        startCard.addView(btn("ステップ1: 「他のアプリの上に重ねて表示」を許可", "#1E293B", "#E2E8F0", false) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        }, mb(dp(10)))

        startCard.addView(btn("ステップ2: 画面共有翻訳をスタート", "#38BDF8", "#090D16", true) {
            startScreenCaptureFlow()
        }, mb(dp(10)))

        startCard.addView(btn("オーバーレイを終了する", "#3F1D28", "#FDA4AF", false) {
            stopService(Intent(this, OverlayService::class.java))
            Toast.makeText(this, "終了しました", Toast.LENGTH_SHORT).show()
        })
        root.addView(startCard)

        updateBadge()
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(8))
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
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH_ID = "screen_trans_ch"
    }

    private lateinit var prefs: Prefs
    private lateinit var uiCtx: Context
    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0
    private var capH = 0

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var roiView: SimpleRoiView? = null
    private var roiParams: WindowManager.LayoutParams? = null

    private lateinit var jpText: TextView
    private lateinit var wordsText: TextView
    private lateinit var statusText: TextView
    private lateinit var autoBtn: TextView
    private lateinit var frameBtn: TextView
    private lateinit var bodyBox: LinearLayout

    private var autoMode = false
    private var editFrameMode = false
    private var collapsed = false
    @Volatile private var busy = false
    private var lastSig: FloatArray? = null

    private val autoLoop = object : Runnable {
        override fun run() {
            if (!autoMode) return
            captureAndTranslate(true)
            handler.postDelayed(this, 2600L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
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
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotif()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(9001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(9001, notif)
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
            } else {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({
            resizeProjection()
            syncRoiBounds()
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
            "ScreenTransCap", capW, capH, dpi,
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
        lastSig = null
        val old = reader
        val ir = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = ir
        vd.resize(capW, capH, dpi)
        vd.surface = ir.surface
        old?.close()
    }

    private fun captureAndTranslate(isAuto: Boolean) {
        if (busy) return
        val ir = reader ?: return
        val img = try { ir.acquireLatestImage() } catch (_: Exception) { null }
        if (img == null) {
            if (!isAuto) setStatus("画面フレーム準備中...もう一度押してください")
            return
        }

        busy = true
        if (!isAuto) setStatus("読み取り・翻訳中...")
        val roi = prefs.roi
        val key = prefs.apiKey

        executor.execute {
            var full: Bitmap? = null
            var crop: Bitmap? = null
            try {
                val iw = img.width
                val ih = img.height
                val plane = img.planes[0]
                val buf = plane.buffer
                val ps = plane.pixelStride
                val pad = plane.rowStride - ps * iw

                full = Bitmap.createBitmap(iw + pad / ps, ih, Bitmap.Config.ARGB_8888)
                buf.rewind()
                full.copyPixelsFromBuffer(buf)
                img.close()

                val cx = ((roi.x * iw).roundToInt() + 4).coerceIn(0, max(0, iw - 32))
                val cy = ((roi.y * ih).roundToInt() + 4).coerceIn(0, max(0, ih - 32))
                val cw = ((roi.w * iw).roundToInt() - 8).coerceIn(24, iw - cx)
                val ch = ((roi.h * ih).roundToInt() - 8).coerceIn(24, ih - cy)

                crop = Bitmap.createBitmap(full, cx, cy, cw, ch)
                full.recycle()
                full = null

                val sig = signature(crop)
                if (isAuto && lastSig != null && sigDiff(sig, lastSig!!) < 6f) {
                    busy = false
                    return@execute
                }

                val res = GeminiLensClient.translate(crop, key)
                handler.post {
                    res.onSuccess { item ->
                        lastSig = sig
                        if (!item.hasText || item.japanese.isBlank()) {
                            if (!isAuto) setStatus("枠内に英語が見つかりませんでした")
                            return@onSuccess
                        }
                        if (collapsed) {
                            collapsed = false
                            bodyBox.visibility = View.VISIBLE
                        }
                        jpText.text = item.japanese
                        if (item.wordsSummary.isNotBlank()) {
                            wordsText.text = item.wordsSummary
                            wordsText.visibility = View.VISIBLE
                        } else {
                            wordsText.visibility = View.GONE
                        }
                        setStatus(if (autoMode) "● 自動翻訳中" else "翻訳完了")
                    }.onFailure { e ->
                        setStatus("エラー: " + (e.message ?: "").take(45))
                    }
                }
            } catch (e: Exception) {
                try { img.close() } catch (_: Exception) {}
                handler.post { setStatus("解析エラー") }
            } finally {
                full?.recycle()
                crop?.recycle()
                busy = false
            }
        }
    }

    private fun signature(bmp: Bitmap): FloatArray {
        val t = Bitmap.createScaledBitmap(bmp, 20, 20, true)
        val px = IntArray(400)
        t.getPixels(px, 0, 20, 0, 0, 20, 20)
        if (t !== bmp) t.recycle()
        return FloatArray(400) { i ->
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
        if (panelView != null) return
        val (sw, sh, _) = metrics()
        val r = prefs.roi

        val rv = SimpleRoiView(uiCtx)
        val rp = WindowManager.LayoutParams(
            (r.w * sw).roundToInt().coerceAtLeast(dp(80)),
            (r.h * sh).roundToInt().coerceAtLeast(dp(48)),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (r.x * sw).roundToInt()
            y = (r.y * sh).roundToInt()
        }

        rv.onChange = { dx, dy, dw, dh ->
            val (cw, ch, _) = metrics()
            rp.width = (rp.width + dw).coerceIn(dp(80), cw)
            rp.height = (rp.height + dh).coerceIn(dp(46), ch)
            rp.x = (rp.x + dx).coerceIn(0, max(0, cw - rp.width))
            rp.y = (rp.y + dy).coerceIn(0, max(0, ch - rp.height))
            wm.updateViewLayout(rv, rp)
            prefs.roi = RoiRatio(
                rp.x.toFloat() / cw, rp.y.toFloat() / ch,
                rp.width.toFloat() / cw, rp.height.toFloat() / ch
            )
            lastSig = null
        }

        wm.addView(rv, rp)
        roiView = rv
        roiParams = rp

        val pv = buildFloatingPanel()
        val pp = WindowManager.LayoutParams(
            min(dp(390), (sw * 0.86f).roundToInt()),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(16)
        }
        wm.addView(pv, pp)
        panelView = pv
        panelParams = pp
    }

    private fun buildFloatingPanel(): View {
        val root = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(230, 15, 23, 42))
                setStroke(dp(1), Color.parseColor("#38BDF8"))
            }
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }

        val bar = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val drag = TextView(uiCtx).apply {
            text = "≡ 訳"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(4), dp(8), dp(4))
        }
        attachDrag(drag)
        bar.addView(drag)

        bar.addView(chip("翻訳", "#38BDF8", "#090D16", true) {
            captureAndTranslate(false)
        }, gap())

        autoBtn = chip("自動:OFF", "#1E293B", "#E2E8F0", false) {
            toggleAuto()
        }
        bar.addView(autoBtn, gap())

        frameBtn = chip("枠調整", "#1E293B", "#E2E8F0", false) {
            toggleFrameEdit()
        }
        bar.addView(frameBtn, gap())

        bar.addView(View(uiCtx), LinearLayout.LayoutParams(0, dp(1), 1f))

        val minBtn = chip("－", "#1E293B", "#CBD5E1", false) {}
        minBtn.setOnClickListener {
            collapsed = !collapsed
            bodyBox.visibility = if (collapsed) View.GONE else View.VISIBLE
            minBtn.text = if (collapsed) "＋" else "－"
        }
        bar.addView(minBtn, gap())

        bar.addView(chip("×", "#3F1D28", "#FDA4AF", false) { stopSelf() })
        root.addView(bar)

        bodyBox = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(7), dp(2), 0)
        }

        jpText = TextView(uiCtx).apply {
            text = "水色の枠に英語を合わせて「翻訳」をタップ"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            maxLines = 7
            ellipsize = TextUtils.TruncateAt.END
        }
        bodyBox.addView(jpText)

        wordsText = TextView(uiCtx).apply {
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(5), 0, 0)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        bodyBox.addView(wordsText)

        statusText = TextView(uiCtx).apply {
            text = "待機中（枠はタッチ貫通中）"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(4), 0, 0)
        }
        bodyBox.addView(statusText)

        root.addView(bodyBox)
        return root
    }

    private fun toggleAuto() {
        autoMode = !autoMode
        handler.removeCallbacks(autoLoop)
        if (autoMode) {
            if (editFrameMode) toggleFrameEdit()
            autoBtn.text = "自動:ON"
            autoBtn.background = pill("#065F46", "#10B981")
            setStatus("● 自動監視を開始しました")
            handler.post(autoLoop)
        } else {
            autoBtn.text = "自動:OFF"
            autoBtn.background = pill("#1E293B", "#334155")
            setStatus("自動監視を停止しました")
        }
    }

    private fun toggleFrameEdit() {
        val rv = roiView ?: return
        val rp = roiParams ?: return
        editFrameMode = !editFrameMode
        rv.editing = editFrameMode
        rv.invalidate()

        if (editFrameMode) {
            rp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            frameBtn.text = "枠固定"
            frameBtn.background = pill("#0C4A6E", "#38BDF8")
            setStatus("水色の枠をドラッグで移動・右下●でサイズ変更")
        } else {
            rp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            frameBtn.text = "枠調整"
            frameBtn.background = pill("#1E293B", "#334155")
            setStatus("枠を固定しました（ゲーム操作貫通中）")
        }
        wm.updateViewLayout(rv, rp)
    }

    private fun syncRoiBounds() {
        val rv = roiView ?: return
        val rp = roiParams ?: return
        val (sw, sh, _) = metrics()
        val r = prefs.roi
        rp.width = (r.w * sw).roundToInt().coerceIn(dp(80), sw)
        rp.height = (r.h * sh).roundToInt().coerceIn(dp(46), sh)
        rp.x = (r.x * sw).roundToInt().coerceIn(0, max(0, sw - rp.width))
        rp.y = (r.y * sh).roundToInt().coerceIn(0, max(0, sh - rp.height))
        try { wm.updateViewLayout(rv, rp) } catch (_: Exception) {}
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
                    p.x = (sx + (ev.rawX - tx).roundToInt()).coerceIn(0, max(0, sw - dp(100)))
                    p.y = (sy + (ev.rawY - ty).roundToInt()).coerceIn(0, max(0, sh - dp(50)))
                    wm.updateViewLayout(v, p)
                    true
                }
                else -> false
            }
        }
    }

    private fun setStatus(s: String) {
        if (::statusText.isInitialized) statusText.text = s
    }

    private fun chip(t: String, bg: String, fg: String, bold: Boolean, click: () -> Unit) = TextView(uiCtx).apply {
        text = t
        setTextColor(Color.parseColor(fg))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        background = pill(bg, bg)
        setPadding(dp(9), dp(5), dp(9), dp(5))
        setOnClickListener { click() }
    }

    private fun pill(fill: String, stroke: String) = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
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
        val stopPending = PendingIntent.getService(
            this, 1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("画面翻訳 稼働中")
            .setContentText("通知の「終了」からいつでも閉じられます")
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
        autoMode = false
        handler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        roiView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        releaseProjection()
        super.onDestroy()
    }
}

class SimpleRoiView(context: Context) : View(context) {
    var editing = false
    var onChange: ((Int, Int, Int, Int) -> Unit)? = null

    private val d = context.resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(36, 56, 189, 248)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#38BDF8")
    }
    private val rect = RectF()
    private var lx = 0f; var ly = 0f; var corner = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = 1.5f * d
        rect.set(p, p, width - p, height - p)
        if (editing) {
            canvas.drawRoundRect(rect, 8f * d, 8f * d, fill)
            stroke.strokeWidth = 2.5f * d
            stroke.color = Color.parseColor("#38BDF8")
            canvas.drawRoundRect(rect, 8f * d, 8f * d, stroke)
            val r = 11f * d
            canvas.drawCircle(width - r - p, height - r - p, r, dot)
        } else {
            stroke.strokeWidth = 1.5f * d
            stroke.color = Color.argb(145, 56, 189, 248)
            canvas.drawRoundRect(rect, 8f * d, 8f * d, stroke)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editing) return false
        val zone = 44f * d
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = event.rawX; ly = event.rawY
                corner = event.x >= width - zone && event.y >= height - zone
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - lx).roundToInt()
                val dy = (event.rawY - ly).roundToInt()
                if (dx != 0 || dy != 0) {
                    lx = event.rawX; ly = event.rawY
                    if (corner) onChange?.invoke(0, 0, dx, dy) else onChange?.invoke(dx, dy, 0, 0)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                corner = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
