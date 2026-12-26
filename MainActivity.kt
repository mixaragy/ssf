package com.mixarage.player

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var serverHost: String = ""
    private val updateExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var updateInProgress = false

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        var uris: Array<Uri>? = null
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            if (data != null) {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    uris = Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                } else if (data.data != null) {
                    uris = arrayOf(data.data!!)
                }
            }
        }
        cb.onReceiveValue(uris)
    }

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingWebPermission
        pendingWebPermission = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    private fun getAppVersionCode(): Int {
        return try {
            val pInfo = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pInfo.versionCode
        } catch (_: Exception) {
            65
        }
    }

    private fun getAppVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "65.0"
        } catch (_: Exception) {
            "65.0"
        }
    }

    private fun getOrCreateDeviceId(): String {
        val f = File(filesDir, "device_id.txt")
        try {
            if (f.isFile) {
                val existing = f.readText(Charsets.UTF_8).trim()
                if (existing.length >= 8) return existing
            }
            val fresh = "and_" + UUID.randomUUID().toString().replace("-", "")
            f.writeText(fresh, Charsets.UTF_8)
            return fresh
        } catch (_: Exception) {
            return "and_" + UUID.randomUUID().toString().replace("-", "")
        }
    }

    private fun loadLibraryText(): String {
        return try {
            val f = File(filesDir, "library.json")
            if (f.isFile && f.length() <= 15L * 1024L * 1024L) f.readText(Charsets.UTF_8) else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun saveLibraryText(rawJson: String): Boolean {
        return try {
            val bytes = rawJson.toByteArray(Charsets.UTF_8)
            if (bytes.size > 15 * 1024 * 1024) return false
            val target = File(filesDir, "library.json")
            val tmp = File(filesDir, "library.json.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                try { fos.fd.sync() } catch (_: Exception) {}
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun enqueueMediaDownload(urlStr: String, fileName: String): Boolean {
        return try {
            val cleanName = fileName.replace(Regex("[\\/:*?"<>|]+"), "_").trim().ifEmpty { "MIXARAGE_audio.mp3" }
            val req = DownloadManager.Request(Uri.parse(urlStr))
                .setTitle(cleanName)
                .setDescription("MIXARAGE — сохранение на устройство")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, cleanName)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun saveBackupToDownloads(fileName: String, content: String): Boolean {
        val cleanName = fileName.replace(Regex("[\\/:*?"<>|]+"), "_").trim().ifEmpty { "MIXARAGE_backup.json" }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) } ?: return false
                true
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, cleanName).writeText(content, Charsets.UTF_8)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun emitUpdateProgress(pct: Int, message: String) {
        runOnUiThread {
            try {
                val safeMsg = JSONObject.quote(message)
                webView.evaluateJavascript(
                    "window.onMixarageUpdateProgress && window.onMixarageUpdateProgress($pct, $safeMsg);",
                    null
                )
            } catch (_: Exception) {}
        }
    }

    private fun downloadAndInstallApk(rawUrl: String) {
        if (updateInProgress) return
        val urlStr = rawUrl.trim()
        if (!urlStr.startsWith("https://") && !urlStr.startsWith("http://")) {
            emitUpdateProgress(-1, "Некорректная ссылка APK")
            return
        }
        updateInProgress = true
        updateExecutor.execute {
            try {
                emitUpdateProgress(2, "Подключаюсь к серверу...")
                val updDir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updDir, "MIXARAGE_update.apk")
                if (apkFile.exists()) apkFile.delete()

                var curUrl = urlStr
                var conn: HttpURLConnection? = null
                for (hop in 0 until 5) {
                    val c = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15000
                        readTimeout = 30000
                        setRequestProperty("User-Agent", "MIXARAGE-Android/${getAppVersionCode()}")
                    }
                    val code = c.responseCode
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc.isNullOrBlank()) throw RuntimeException("Пустой редирект")
                        curUrl = URL(URL(curUrl), loc).toString()
                        continue
                    }
                    conn = c
                    break
                }
                val finalConn = conn ?: throw RuntimeException("Слишком много редиректов")
                if (finalConn.responseCode != 200) {
                    val rc = finalConn.responseCode
                    finalConn.disconnect()
                    throw RuntimeException("Ошибка скачивания (HTTP $rc)")
                }

                val total = finalConn.contentLengthLong
                var downloaded = 0L
                var lastPct = -1
                finalConn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val pct = ((downloaded * 96) / total).toInt().coerceIn(2, 96)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                                    val mbTot = String.format("%.1f", total / (1024.0 * 1024.0))
                                    emitUpdateProgress(pct, "Скачиваю APK: $mbDone / $mbTot МБ")
                                }
                            }
                        }
                    }
                }
                finalConn.disconnect()

                if (apkFile.length() < 100_000L) throw RuntimeException("Файл APK повреждён")
                val magic = apkFile.inputStream().use { ins -> ByteArray(2).also { ins.read(it) } }
                if (magic[0].toInt() != 'P'.code || magic[1].toInt() != 'K'.code) throw RuntimeException("Получен не APK-файл")

                emitUpdateProgress(100, "Открываю установщик Android...")
                runOnUiThread {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                            emitUpdateProgress(-1, "Разреши установку для MIXARAGE и нажми «Установить» ещё раз")
                            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                            return@runOnUiThread
                        }
                        val apkUri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", apkFile)
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(installIntent)
                    } catch (e: Exception) {
                        emitUpdateProgress(-1, "Не удалось запустить установщик: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                emitUpdateProgress(-1, "Ошибка: ${e.message ?: "не удалось скачать"}")
            } finally {
                updateInProgress = false
            }
        }
    }

    inner class MixarageAndroidBridge {
        @JavascriptInterface
        fun getVersionCode(): Int = getAppVersionCode()

        @JavascriptInterface
        fun getVersionName(): String = getAppVersionName()

        @JavascriptInterface
        fun getDeviceId(): String = getOrCreateDeviceId()

        @JavascriptInterface
        fun loadLibrary(): String = loadLibraryText()

        @JavascriptInterface
        fun saveLibrary(rawJson: String): Boolean = saveLibraryText(rawJson)

        @JavascriptInterface
        fun downloadMediaFile(url: String, fileName: String): Boolean = enqueueMediaDownload(url, fileName)

        @JavascriptInterface
        fun saveBackupFile(fileName: String, content: String): Boolean = saveBackupToDownloads(fileName, content)

        @JavascriptInterface
        fun installApkUpdate(downloadUrl: String) {
            downloadAndInstallApk(downloadUrl)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0D0D11")
        window.navigationBarColor = Color.parseColor("#0D0D11")

        val rawServer = getString(R.string.server_url).trim().trimEnd('/')
        val baseUrl = rawServer.removeSuffix("/mobile").removeSuffix("/android").trimEnd('/')
        val mobileUrl = "$baseUrl/mobile"
        serverHost = Uri.parse(baseUrl).host.orEmpty().lowercase()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0D11"))
            overScrollMode = WebView.OVER_SCROLL_NEVER
        }
        setContentView(webView)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.userAgentString = settings.userAgentString + " MIXARAGE-Android/${getAppVersionCode()}"

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(MixarageAndroidBridge(), "MixarageAndroid")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (wantsAudio) {
                    runOnUiThread {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            request.grant(request.resources)
                        } else {
                            pendingWebPermission = request
                            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                } else {
                    request.deny()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                val host = uri.host?.lowercase().orEmpty()
                if ((scheme == "http" || scheme == "https") && host == serverHost && serverHost.isNotEmpty()) {
                    return false
                }
                try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                return true
            }
        }

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl(mobileUrl)
        }

        requestNotificationPermissionIfNeeded()
        startKeepAliveService()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.mixarageHandleBack ? window.mixarageHandleBack() : false") { res ->
                    if (res != "true") {
                        moveTaskToBack(true)
                    }
                }
            }
        })
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    private fun startKeepAliveService() {
        val svcIntent = Intent(this, PlaybackKeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
            else startService(svcIntent)
        } catch (_: Exception) {}
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        if (isFinishing) {
            stopService(Intent(this, PlaybackKeepAliveService::class.java))
        }
        super.onDestroy()
    }
}
