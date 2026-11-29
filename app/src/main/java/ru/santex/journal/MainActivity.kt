package ru.santex.journal

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var recognizer: SpeechRecognizer? = null
    private val requestAudio = 4102
    private val requestNotifications = 4103
    private val requestVoice = 4104

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NotificationReceiver.ensureChannel(this)
        val prefs = getSharedPreferences("santex_notifications", MODE_PRIVATE)
        if (prefs.getBoolean("enabled", true)) {
            NotificationReceiver.schedule(this, prefs.getInt("hour", 9), prefs.getInt("minute", 0))
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), requestNotifications)
        }

        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = true
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url?.startsWith("tel:") == true) {
                    try { startActivity(Intent(Intent.ACTION_DIAL, android.net.Uri.parse(url))) } catch (_: Exception) {}
                    return true
                }
                return false
            }
        }
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(AppBridge(), "AndroidBridge")
        setContentView(webView)
        if (savedInstanceState == null) webView.loadUrl("file:///android_asset/index.html")
        else webView.restoreState(savedInstanceState)
    }

    inner class AppBridge {
        @JavascriptInterface fun dial(number: String) {
            runOnUiThread {
                val clean = number.filter { it.isDigit() || it == '+' }
                if (clean.isNotBlank()) {
                    try { startActivity(Intent(Intent.ACTION_DIAL).setData(android.net.Uri.parse("tel:$clean"))) }
                    catch (_: Exception) { Toast.makeText(this@MainActivity, "Не удалось открыть звонилку", Toast.LENGTH_SHORT).show() }
                }
            }
        }

        @JavascriptInterface fun startVoice() {
            runOnUiThread {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), requestAudio)
                } else startRecognition()
            }
        }

        @JavascriptInterface fun generateQr(payload: String): String {
            return try {
                val matrix = QRCodeWriter().encode(payload.take(1800), BarcodeFormat.QR_CODE, 480, 480)
                val bitmap = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
                for (y in 0 until 480) for (x in 0 until 480) bitmap.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface fun openMap(query: String) {
            runOnUiThread {
                try {
                    val uri = android.net.Uri.parse("geo:0,0?q=" + android.net.Uri.encode(query))
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Не найдено приложение карт", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface fun setOpenJobsCount(count: Int) {
            getSharedPreferences("santex_notifications", MODE_PRIVATE).edit().putInt("open_count", count.coerceAtLeast(0)).apply()
        }

        @JavascriptInterface fun notifyEvent(title: String, message: String) {
            runOnUiThread {
                if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    NotificationReceiver.show(this@MainActivity, title.take(80), message.take(240))
                }
            }
        }

        @JavascriptInterface fun setDailyReminder(enabled: Boolean, hour: Int, minute: Int) {
            val prefs = getSharedPreferences("santex_notifications", MODE_PRIVATE)
            prefs.edit().putBoolean("enabled", enabled).putInt("hour", hour.coerceIn(0, 23)).putInt("minute", minute.coerceIn(0, 59)).apply()
            if (enabled) NotificationReceiver.schedule(this@MainActivity, hour, minute)
            else NotificationReceiver.cancel(this@MainActivity)
        }

        @JavascriptInterface fun scheduleReminder(id: String, title: String, message: String, atMillis: Long) {
            if (id.isBlank() || atMillis <= System.currentTimeMillis()) return
            NotificationReceiver.scheduleOneTime(this@MainActivity, id.take(80), title.take(80), message.take(240), atMillis)
        }

        @JavascriptInterface fun cancelReminder(id: String) {
            if (id.isNotBlank()) NotificationReceiver.cancelOneTime(this@MainActivity, id.take(80))
        }
    }

    private fun startRecognition() {
        try {
            recognizer?.destroy()
            val onDevice = Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            recognizer = if (onDevice) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
            recognizer?.setRecognitionListener(object : android.speech.RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = sendVoiceState("Слушаю…")
                override fun onBeginningOfSpeech() = sendVoiceState("Говорите…")
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() = sendVoiceState("Обрабатываю речь…")
                override fun onError(error: Int) {
                    sendVoiceState("Не удалось распознать речь")
                    sendVoiceResult("")
                    recognizer?.destroy()
                    recognizer = null
                }
                override fun onResults(results: Bundle?) {
                    val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    sendVoiceResult(phrase)
                    recognizer?.destroy()
                    recognizer = null
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val phrase = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (phrase.isNotBlank()) {
                        val safe = org.json.JSONObject.quote(phrase)
                        runOnUiThread { webView.evaluateJavascript("window.onNativeVoicePartial && window.onNativeVoicePartial($safe)", null) }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (onDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            sendVoiceState(if (onDevice) "Запуск офлайн-распознавания…" else "Запуск распознавания…")
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            recognizer?.destroy()
            recognizer = null
            sendVoiceResult("")
            Toast.makeText(this, "Распознавание речи недоступно на этом устройстве.", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendVoiceState(state: String) {
        val safe = org.json.JSONObject.quote(state)
        runOnUiThread { webView.evaluateJavascript("window.onNativeVoiceState && window.onNativeVoiceState($safe)", null) }
    }

    private fun sendVoiceResult(text: String) {
        val safe = org.json.JSONObject.quote(text)
        runOnUiThread { webView.evaluateJavascript("window.onNativeVoiceResult && window.onNativeVoiceResult($safe)", null) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestAudio) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startRecognition()
            else sendVoiceResult("")
        } else if (requestCode == requestNotifications && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            val prefs = getSharedPreferences("santex_notifications", MODE_PRIVATE)
            NotificationReceiver.schedule(this, prefs.getInt("hour", 9), prefs.getInt("minute", 0))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        recognizer?.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}