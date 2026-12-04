package ru.santex.journal

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.Toast
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore
import java.util.UUID
import java.net.URLEncoder

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var importFileCallback: ValueCallback<Array<Uri>>? = null
    private var voskModel: Model? = null
    private var voskRecognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private var modelLoading = false
    private val voiceFinished = AtomicBoolean(true)
    private val voiceLock = Any()
    private var voiceSegments = ""
    private val modelExecutor = Executors.newSingleThreadExecutor()
    private val gigaExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var gigaAccessToken: String? = null
    @Volatile private var gigaTokenExpiresAt: Long = 0L
    private val voskModelName = "vosk-model-small-ru-0.22"
    private val voskModelUrl = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
    private val requestAudio = 4102
    private val requestNotifications = 4103
    private val requestVoice = 4104
    private val requestImport = 4105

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
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                importFileCallback?.onReceiveValue(null)
                importFileCallback = callback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                }
                return try {
                    startActivityForResult(intent, requestImport)
                    true
                } catch (_: Exception) {
                    importFileCallback = null
                    false
                }
            }
        }
        webView.addJavascriptInterface(AppBridge(), "AndroidBridge")
        setContentView(webView)
        if (savedInstanceState == null) webView.loadUrl("file:///android_asset/index.html")
        else webView.restoreState(savedInstanceState)
    }

    inner class AppBridge {
        @JavascriptInterface fun isGroqConfigured(): Boolean {
            return getSharedPreferences("santex_groq", MODE_PRIVATE).contains("api_key")
        }

        @JavascriptInterface fun saveGroq(apiKey: String, model: String): Boolean {
            return try {
                val cleanKey = apiKey.trim()
                val prefs = getSharedPreferences("santex_groq", MODE_PRIVATE)
                if (cleanKey.isNotBlank()) prefs.edit().putString("api_key", encryptGroqSecret(cleanKey)).apply()
                else if (!prefs.contains("api_key")) return false
                val safeModel = model.takeIf { it in setOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b") } ?: "openai/gpt-oss-120b"
                prefs.edit().putString("model", safeModel).apply()
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface fun clearGroq() {
            getSharedPreferences("santex_groq", MODE_PRIVATE).edit().clear().apply()
            try { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("santex_groq_api_v1") } } catch (_: Exception) {}
        }

        @JavascriptInterface fun testGroq() {
            gigaExecutor.execute {
                try {
                    val model = getSharedPreferences("santex_groq", MODE_PRIVATE).getString("model", "openai/gpt-oss-120b") ?: "openai/gpt-oss-120b"
                    sendGroqResult("test", requestGroq("Ответь одним словом: подключение работает.", model), "")
                } catch (e: Exception) { sendGroqResult("test", "", groqFriendlyError(e)) }
            }
        }

        @JavascriptInterface fun askGroq(requestId: String, prompt: String) {
            val id = requestId.take(100)
            val text = prompt.take(18000)
            gigaExecutor.execute {
                try {
                    val model = getSharedPreferences("santex_groq", MODE_PRIVATE).getString("model", "openai/gpt-oss-120b") ?: "openai/gpt-oss-120b"
                    sendGroqResult(id, requestGroq(text, model), "")
                } catch (e: Exception) { sendGroqResult(id, "", groqFriendlyError(e)) }
            }
        }

        @JavascriptInterface fun isGigaChatConfigured(): Boolean {
            return getSharedPreferences("santex_gigachat", MODE_PRIVATE).contains("auth_key")
        }

        @JavascriptInterface fun saveGigaChat(authKey: String, scope: String, model: String): Boolean {
            return try {
                val cleanKey = authKey.trim().removePrefix("Basic ").trim()
                val prefs = getSharedPreferences("santex_gigachat", MODE_PRIVATE)
                if (cleanKey.isNotBlank()) {
                    val encrypted = encryptGigaSecret(cleanKey)
                    prefs.edit().putString("auth_key", encrypted).apply()
                } else if (!prefs.contains("auth_key")) {
                    return false
                }
                val safeScope = scope.takeIf { it in setOf("GIGACHAT_API_PERS", "GIGACHAT_API_B2B", "GIGACHAT_API_CORP") } ?: "GIGACHAT_API_PERS"
                val safeModel = model.take(80).ifBlank { "GigaChat-2-Max" }
                prefs.edit().putString("scope", safeScope).putString("model", safeModel).apply()
                gigaAccessToken = null
                gigaTokenExpiresAt = 0L
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface fun clearGigaChat() {
            getSharedPreferences("santex_gigachat", MODE_PRIVATE).edit().clear().apply()
            try { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("santex_gigachat_auth_v1") } } catch (_: Exception) {}
            gigaAccessToken = null
            gigaTokenExpiresAt = 0L
        }

        @JavascriptInterface fun testGigaChat() {
            gigaExecutor.execute {
                try {
                    val model = gigaPrefs().getString("model", "GigaChat-2-Max") ?: "GigaChat-2-Max"
                    val answer = requestGigaChat("Ответь одним словом: подключение работает.", model)
                    sendGigaResult("test", answer, "")
                } catch (e: Exception) {
                    sendGigaResult("test", "", gigaFriendlyError(e))
                }
            }
        }

        @JavascriptInterface fun askGigaChat(requestId: String, prompt: String) {
            val id = requestId.take(100)
            val text = prompt.take(18000)
            gigaExecutor.execute {
                try {
                    val model = getSharedPreferences("santex_gigachat", MODE_PRIVATE).getString("model", "GigaChat-2-Max") ?: "GigaChat-2-Max"
                    val answer = requestGigaChat(text, model)
                    sendGigaResult(id, answer, "")
                } catch (e: Exception) {
                    sendGigaResult(id, "", gigaFriendlyError(e))
                }
            }
        }

        @JavascriptInterface fun saveBackup(json: String) {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val name = "santex-backup-$stamp.json"
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw java.io.IOException("Не удалось создать файл в загрузках")
                    contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                        ?: throw java.io.IOException("Не удалось записать резервную копию")
                } else {
                    val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "")
                    if (!dir.exists()) dir.mkdirs()
                    File(dir, name).writeText(json, Charsets.UTF_8)
                }
                runOnUiThread { Toast.makeText(this@MainActivity, "Резервная копия сохранена: Загрузки/$name", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Не удалось сохранить копию: \${e.message.orEmpty().take(100)}", Toast.LENGTH_LONG).show() }
            }
        }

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

        @JavascriptInterface fun stopVoice() {
            runOnUiThread {
                val service = speechService
                if (service != null) {
                    sendVoiceState("Завершаю распознавание…")
                    try { service.stop() } catch (_: Exception) { finishVoskListening("") }
                } else if (modelLoading) {
                    sendVoiceState("Подготовка модели продолжается. Дождись завершения загрузки.")
                } else {
                    finishVoskListening("")
                }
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

    private fun groqSecretKey(): SecretKey {
        val alias = "santex_groq_api_v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun encryptGroqSecret(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, groqSecretKey())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decryptGroqSecret(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        if (bytes.size <= 12) throw java.io.IOException("Повреждён сохранённый ключ Groq")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, groqSecretKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    private fun requestGroq(prompt: String, requestedModel: String): String {
        val prefs = getSharedPreferences("santex_groq", MODE_PRIVATE)
        val encrypted = prefs.getString("api_key", null) ?: throw java.io.IOException("Сначала укажи API-ключ Groq")
        val apiKey = decryptGroqSecret(encrypted)
        val model = requestedModel.takeIf { it in setOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b") } ?: "openai/gpt-oss-120b"
        val body = JSONObject().apply {
            put("model", model)
            put("messages", org.json.JSONArray()
                .put(JSONObject().put("role", "system").put("content", "You must return one valid JSON object only. The response must be JSON and contain no markdown fences or text outside the JSON object."))
                .put(JSONObject().put("role", "user").put("content", prompt)))
            put("temperature", 0.2)
            put("max_completion_tokens", 1200)
            put("response_format", JSONObject().put("type", "json_object"))
        }.toString()
        val connection = (URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 25000
            readTimeout = 45000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try { JSONObject(responseText).optJSONObject("error")?.optString("message").orEmpty() } catch (_: Exception) { "" }
                val message = when (code) {
                    401, 403 -> "Groq отклонил API-ключ (HTTP $code). Проверь ключ в GroqCloud."
                    429 -> "Бесплатный лимит Groq исчерпан или слишком много запросов. Попробуй позже."
                    400 -> "Groq не принял запрос (HTTP 400)." + if (detail.isNotBlank()) " " + detail.take(180) else ""
                    else -> "Ошибка Groq HTTP $code" + if (detail.isNotBlank()) ": " + detail.take(180) else ""
                }
                throw java.io.IOException(message)
            }
            val json = JSONObject(responseText)
            val content = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
            if (content.isBlank()) throw java.io.IOException("Groq вернул пустой ответ")
            return content
        } finally { connection.disconnect() }
    }

    private fun groqFriendlyError(error: Exception): String {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is javax.net.ssl.SSLHandshakeException || cause is java.security.cert.CertificateException)
                return "Не удалось установить обычное защищённое HTTPS-соединение с Groq. Проверь дату и время телефона и интернет."
            cause = cause.cause
        }
        return error.message?.take(300) ?: "Не удалось подключиться к Groq"
    }

    private fun sendGroqResult(id: String, answer: String, error: String) {
        val safeId = JSONObject.quote(id)
        val safeAnswer = JSONObject.quote(answer)
        val safeError = JSONObject.quote(error)
        runOnUiThread {
            if (::webView.isInitialized) webView.evaluateJavascript(
                "window.onGroqResponse && window.onGroqResponse($safeId,$safeAnswer,$safeError)", null
            )
        }
    }

    private fun gigaPrefs() = getSharedPreferences("santex_gigachat", MODE_PRIVATE)

    private fun gigaSecretKey(): SecretKey {
        val alias = "santex_gigachat_auth_v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptGigaSecret(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, gigaSecretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptGigaSecret(value: String): String {
        val combined = Base64.decode(value, Base64.NO_WRAP)
        if (combined.size <= 12) throw java.io.IOException("Повреждены сохранённые настройки GigaChat")
        val iv = combined.copyOfRange(0, 12)
        val encrypted = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, gigaSecretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun requestGigaChat(prompt: String, requestedModel: String): String {
        val prefs = gigaPrefs()
        val encryptedKey = prefs.getString("auth_key", null) ?: throw java.io.IOException("Сначала укажи ключ GigaChat в настройках")
        val authKey = decryptGigaSecret(encryptedKey)
        val scope = prefs.getString("scope", "GIGACHAT_API_PERS") ?: "GIGACHAT_API_PERS"
        val token = getGigaAccessToken(authKey, scope)
        val model = requestedModel.takeIf { it.isNotBlank() } ?: prefs.getString("model", "GigaChat-2-Max") ?: "GigaChat-2-Max"
        val body = JSONObject().apply {
            put("model", model)
            put("messages", org.json.JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            put("stream", false)
            put("temperature", 0.2)
        }.toString()
        val connection = (URL("https://api.giga.chat/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 25000
            readTimeout = 45000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw java.io.IOException(gigaHttpError(code, responseText))
            val json = JSONObject(responseText)
            val content = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
            if (content.isBlank()) throw java.io.IOException("GigaChat вернул пустой ответ")
            return content
        } finally { connection.disconnect() }
    }

    private fun getGigaAccessToken(authKey: String, scope: String): String {
        val cached = gigaAccessToken
        if (!cached.isNullOrBlank() && System.currentTimeMillis() < gigaTokenExpiresAt) return cached
        val connection = (URL("https://ngw.devices.sberbank.ru:9443/api/v2/oauth").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 25000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Authorization", "Basic $authKey")
            setRequestProperty("RqUID", UUID.randomUUID().toString())
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val form = "scope=" + URLEncoder.encode(scope, "UTF-8")
            connection.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val responseText = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw java.io.IOException(gigaHttpError(code, responseText))
            val json = JSONObject(responseText)
            val token = json.optString("access_token")
            if (token.isBlank()) throw java.io.IOException("GigaChat не выдал токен доступа")
            gigaAccessToken = token
            gigaTokenExpiresAt = System.currentTimeMillis() + 25 * 60 * 1000L
            return token
        } finally { connection.disconnect() }
    }

    private fun gigaFriendlyError(error: Exception): String {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is javax.net.ssl.SSLHandshakeException || cause is java.security.cert.CertificateException) {
                return "Android не доверяет сертификату GigaChat. Установи корневой сертификат НУЦ Минцифры с gosuslugi.ru/crt и повтори проверку."
            }
            cause = cause.cause
        }
        return error.message?.take(300) ?: "Не удалось подключиться к GigaChat"
    }

    private fun gigaHttpError(code: Int, body: String): String {
        val detail = try {
            val json = JSONObject(body)
            json.optString("message").ifBlank { json.optString("error_description").ifBlank { json.optString("error") } }
        } catch (_: Exception) { "" }
        return when (code) {
            401, 403 -> "GigaChat отклонил ключ авторизации (HTTP $code). Проверь Authorization Key и тип доступа."
            429 -> "GigaChat временно ограничил частоту запросов. Попробуй позже."
            400 -> "GigaChat не принял запрос (HTTP 400). Проверь выбранную модель и настройки."
            else -> "Ошибка GigaChat HTTP $code" + if (detail.isNotBlank()) ": " + detail.take(240) else ""
        }
    }

    private fun sendGigaResult(id: String, answer: String, error: String) {
        val safeId = JSONObject.quote(id)
        val safeAnswer = JSONObject.quote(answer)
        val safeError = JSONObject.quote(error)
        runOnUiThread {
            if (::webView.isInitialized) webView.evaluateJavascript(
                "window.onGigaChatResponse && window.onGigaChatResponse($safeId,$safeAnswer,$safeError)", null
            )
        }
    }

    private fun startRecognition() {
        if (voskModel != null) {
            startVoskListening()
            return
        }
        if (modelLoading) {
            sendVoiceState("Подготавливаю русскую модель распознавания…")
            return
        }
        modelLoading = true
        sendVoiceState("Первый запуск: загружаю русскую модель Vosk (около 45 МБ). После загрузки интернет не нужен.")
        modelExecutor.execute {
            try {
                val modelDir = File(filesDir, voskModelName)
                val modelConfig = File(modelDir, "conf/model.conf")
                if (!modelConfig.exists()) {
                    modelDir.deleteRecursively()
                    val archive = File(filesDir, "$voskModelName.zip")
                    downloadVoskModel(archive)
                    unpackVoskModel(archive, modelDir)
                    archive.delete()
                }
                val loaded = Model(modelDir.absolutePath)
                runOnUiThread {
                    voskModel = loaded
                    modelLoading = false
                    sendVoiceState("Русская офлайн-модель готова. Слушаю…")
                    startVoskListening()
                }
            } catch (e: Exception) {
                modelLoading = false
                runOnUiThread {
                    sendVoiceState("Не удалось подготовить офлайн-распознавание")
                    sendVoiceResult("")
                    Toast.makeText(this, "Не удалось загрузить модель Vosk. Проверь интернет и свободное место (нужно около 150 МБ). \${e.message.orEmpty().take(100)}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun downloadVoskModel(target: File) {
        val connection = (URL(voskModelUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 60000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) throw java.io.IOException("HTTP \${connection.responseCode}")
            val total = connection.contentLengthLong
            var received = 0L
            var lastPercent = -1
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(FileOutputStream(target)).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        received += count
                        if (total > 0) {
                            val percent = (received * 100 / total).toInt()
                            if (percent >= lastPercent + 5) {
                                lastPercent = percent
                                runOnUiThread { sendVoiceState("Загружаю офлайн-модель Vosk: $percent%") }
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (target.length() < 5_000_000L) throw java.io.IOException("Загруженный файл слишком маленький")
        } finally {
            connection.disconnect()
        }
    }

    private fun unpackVoskModel(archive: File, targetDir: File) {
        targetDir.mkdirs()
        val root = targetDir.canonicalFile
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val normalized = entry.name.replace('\\', '/')
                val relative = if (normalized.startsWith("$voskModelName/")) normalized.removePrefix("$voskModelName/") else normalized
                if (relative.isNotBlank()) {
                    val output = File(targetDir, relative).canonicalFile
                    if (!output.path.startsWith(root.path + File.separator) && output != root) {
                        throw java.io.IOException("Недопустимый путь внутри архива")
                    }
                    if (entry.isDirectory) output.mkdirs()
                    else {
                        output.parentFile?.mkdirs()
                        FileOutputStream(output).use { stream ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                stream.write(buffer, 0, count)
                            }
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        if (!File(targetDir, "conf/model.conf").isFile) throw java.io.IOException("В архиве не найдена модель Vosk")
    }

    private fun startVoskListening() {
        val model = voskModel ?: run {
            sendVoiceResult("")
            return
        }
        try {
            stopVoskService()
            voiceFinished.set(false)
            synchronized(voiceLock) { voiceSegments = "" }
            val recognizer = Recognizer(model, 16000.0f)
            voskRecognizer = recognizer
            val service = SpeechService(recognizer, 16000.0f)
            speechService = service
            sendVoiceState("Слушаю вас офлайн…")
            service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    val phrase = extractVoskText(hypothesis.orEmpty(), "partial")
                    if (phrase.isNotBlank()) {
                        val safe = JSONObject.quote(phrase)
                        runOnUiThread { webView.evaluateJavascript("window.onNativeVoicePartial && window.onNativeVoicePartial($safe)", null) }
                    }
                }

                override fun onResult(hypothesis: String?) {
                    val phrase = extractVoskText(hypothesis.orEmpty(), "text")
                    if (phrase.isNotBlank()) {
                        val combined = synchronized(voiceLock) {
                            if (!voiceSegments.endsWith(phrase)) voiceSegments = (voiceSegments + " " + phrase).trim()
                            voiceSegments
                        }
                        val safe = JSONObject.quote(combined)
                        runOnUiThread { webView.evaluateJavascript("window.onNativeVoicePartial && window.onNativeVoicePartial($safe)", null) }
                    }
                }

                override fun onFinalResult(hypothesis: String?) {
                    val phrase = extractVoskText(hypothesis.orEmpty(), "text")
                    finishVoskListening(phrase)
                }

                override fun onError(e: Exception?) {
                    finishVoskListening("")
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Ошибка микрофона: \${e?.message.orEmpty().take(100)}", Toast.LENGTH_LONG).show()
                    }
                }

                override fun onTimeout() {
                    finishVoskListening("")
                }
            })
        } catch (e: Exception) {
            stopVoskService()
            voiceFinished.set(true)
            sendVoiceResult("")
            Toast.makeText(this, "Не удалось запустить микрофон: \${e.message.orEmpty().take(100)}", Toast.LENGTH_LONG).show()
        }
    }

    private fun extractVoskText(json: String, key: String): String {
        return try { JSONObject(json).optString(key, "").trim() } catch (_: Exception) { "" }
    }

    private fun finishVoskListening(phrase: String) {
        if (!voiceFinished.compareAndSet(false, true)) return
        val complete = synchronized(voiceLock) {
            val existing = voiceSegments.trim()
            when {
                phrase.isBlank() -> existing
                existing.isBlank() -> phrase
                existing.endsWith(phrase) || existing.contains(phrase) -> existing
                else -> (existing + " " + phrase).trim()
            }
        }
        stopVoskService()
        sendVoiceResult(complete)
    }

    private fun stopVoskService() {
        val service = speechService
        speechService = null
        try { service?.stop() } catch (_: Exception) {}
        try { service?.shutdown() } catch (_: Exception) {}
        val recognizer = voskRecognizer
        voskRecognizer = null
        try { recognizer?.close() } catch (_: Exception) {}
    }

    private fun sendVoiceState(state: String) {
        val safe = org.json.JSONObject.quote(state)
        runOnUiThread { webView.evaluateJavascript("window.onNativeVoiceState && window.onNativeVoiceState($safe)", null) }
    }

    private fun sendVoiceResult(text: String) {
        val safe = org.json.JSONObject.quote(text)
        runOnUiThread { webView.evaluateJavascript("window.onNativeVoiceResult && window.onNativeVoiceResult($safe)", null) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestImport) {
            val callback = importFileCallback
            importFileCallback = null
            val selected = if (resultCode == RESULT_OK && data?.data != null) arrayOf(data.data!!) else null
            callback?.onReceiveValue(selected)
        }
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
        stopVoskService()
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
        modelExecutor.shutdownNow()
        gigaExecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}