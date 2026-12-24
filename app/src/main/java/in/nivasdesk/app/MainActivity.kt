package `in`.nivasdesk.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    // এখানে আপনার Render অ্যাপের আসল URL বসান (শেষে / দেবেন না)
    private val appUrl = "https://apartment-management-saas.onrender.com"

    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var lastDownloadId: Long = -1L
    private var lastBackPressTime: Long = 0L

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            fileUploadCallback?.onReceiveValue(uris)
            fileUploadCallback = null
        }

    private val storagePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "Storage permission needed to save files.", Toast.LENGTH_SHORT).show()
            }
        }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id == -1L || id != lastDownloadId) return
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val cursor = dm.query(DownloadManager.Query().setFilterById(id))
            if (cursor != null && cursor.moveToFirst()) {
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (statusIdx >= 0 && cursor.getInt(statusIdx) == DownloadManager.STATUS_SUCCESSFUL) {
                    val uri = dm.getUriForDownloadedFile(id)
                    val mime = dm.getMimeTypeForDownloadedFile(id) ?: "application/pdf"
                    Toast.makeText(this@MainActivity, "Saved to Downloads!", Toast.LENGTH_SHORT).show()
                    if (uri != null) openUriWithApp(uri, mime)
                }
                cursor.close()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0f172a")

        swipeRefresh = SwipeRefreshLayout(this)
        webView = WebView(this)
        swipeRefresh.addView(webView)
        setContentView(swipeRefresh)

        swipeRefresh.setOnRefreshListener { webView.reload() }
        swipeRefresh.setOnChildScrollUpCallback { _, _ -> webView.scrollY > 0 }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )

        val appHost = Uri.parse(appUrl).host ?: ""

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(WebAppBridge(), "AndroidNative")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                swipeRefresh.isRefreshing = false
                swipeRefresh.isEnabled = true
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val urlStr = uri.toString()

                if (urlStr.startsWith("http://") || urlStr.startsWith("https://")) {
                    return if (uri.host == appHost) {
                        false
                    } else {
                        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {}
                        true
                    }
                }

                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "No app found to open this link.", Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("data:")) {
                val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                saveAndHandleBase64(url, guessedName, openAfter = true, shareInstead = false)
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                enqueueSystemDownload(url, userAgent, contentDisposition, mimeType)
            } else if (url.startsWith("blob:")) {
                Toast.makeText(this, "Use the PDF / Download button inside the portal.", Toast.LENGTH_SHORT).show()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : 'EXIT'") { result ->
                    if (result != null && result.contains("HANDLED")) {
                        // Modal closed or returned to main tab inside web app
                    } else if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000L) {
                            finish()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "Press Back again to exit", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })

        webView.loadUrl(appUrl)
    }

    private fun openUriWithApp(uri: Uri, mime: String) {
        val openIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(openIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "Saved in Downloads folder!", Toast.LENGTH_LONG).show()
        }
    }

    private fun hasLegacyStoragePermission(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun enqueueSystemDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        if (!hasLegacyStoragePermission()) {
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            Toast.makeText(this, "Please grant storage permission and try again.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType ?: "application/pdf")
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimeType ?: "application/pdf")
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
                setTitle(fileName)
                setDescription("Downloading from NivasDesk...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            lastDownloadId = dm.enqueue(request)
            Toast.makeText(this, "Downloading $fileName...", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Download error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveAndHandleBase64(dataUrl: String, rawFileName: String, openAfter: Boolean, shareInstead: Boolean) {
        if (!shareInstead && !hasLegacyStoragePermission()) {
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            Toast.makeText(this, "Please grant storage permission and try again.", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            try {
                val safeName = rawFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifEmpty { "NivasDesk-File.pdf" }
                val parts = dataUrl.split(",", limit = 2)
                if (parts.size != 2) throw IllegalArgumentException("Invalid file data")

                val meta = parts[0]
                val mime = meta.substringAfter("data:").substringBefore(";").ifEmpty {
                    if (safeName.endsWith(".png", true)) "image/png"
                    else if (safeName.endsWith(".csv", true)) "text/csv"
                    else "application/pdf"
                }
                val bytes = Base64.decode(parts[1], Base64.DEFAULT)

                val cacheFile = File(cacheDir, safeName)
                FileOutputStream(cacheFile).use { it.write(bytes) }
                val shareUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", cacheFile)

                if (!shareInstead) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, mime)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val dlUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (dlUri != null) {
                            contentResolver.openOutputStream(dlUri)?.use { it.write(bytes) }
                        }
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        if (!dir.exists()) dir.mkdirs()
                        FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
                    }
                }

                runOnUiThread {
                    if (shareInstead) {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = mime
                            putExtra(Intent.EXTRA_STREAM, shareUri)
                            putExtra(Intent.EXTRA_SUBJECT, safeName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(sendIntent, "Share $safeName"))
                    } else {
                        Toast.makeText(this, "Saved $safeName to Downloads!", Toast.LENGTH_LONG).show()
                        if (openAfter) openUriWithApp(shareUri, mime)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    inner class WebAppBridge {
        @JavascriptInterface
        fun setPullToRefreshEnabled(enabled: Boolean) {
            runOnUiThread {
                swipeRefresh.isEnabled = enabled
                if (!enabled) swipeRefresh.isRefreshing = false
            }
        }

        @JavascriptInterface
        fun downloadFile(url: String, fileName: String, mimeType: String) {
            runOnUiThread {
                val disp = "attachment; filename=\"$fileName\""
                enqueueSystemDownload(url, webView.settings.userAgentString, disp, mimeType)
            }
        }

        @JavascriptInterface
        fun saveBase64File(dataUrl: String, fileName: String, openAfter: Boolean = true) {
            saveAndHandleBase64(dataUrl, fileName, openAfter = openAfter, shareInstead = false)
        }

        @JavascriptInterface
        fun shareBase64File(dataUrl: String, fileName: String) {
            saveAndHandleBase64(dataUrl, fileName, openAfter = false, shareInstead = true)
        }

        @JavascriptInterface
        fun printCurrentPage() {
            runOnUiThread {
                val printManager = getSystemService(Context.PRINT_SERVICE) as PrintManager
                val adapter = webView.createPrintDocumentAdapter("NivasDesk-Document")
                printManager.print("NivasDesk Document", adapter, PrintAttributes.Builder().build())
            }
        }

        @JavascriptInterface
        fun shareText(title: String, text: String) {
            runOnUiThread {
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(sendIntent, "Share via"))
            }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(downloadReceiver) } catch (_: Exception) {}
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
