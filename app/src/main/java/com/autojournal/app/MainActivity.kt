package com.autojournal.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var lockOverlay: LinearLayout
    private lateinit var pinDotsRow: LinearLayout
    private lateinit var pinErrorText: TextView
    private lateinit var pinKeypad: GridLayout
    private lateinit var bioUnlockBtn: Button

    private var printWebView: WebView? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportContent: String? = null
    private var pendingExportToast: String = "Файл сохранён"
    private var pendingTestNotification = false

    private var pageLoaded = false
    private var isUnlocked = true
    private var suppressNextLock = false
    private var lastBackgroundMs = 0L
    private var enteredPin = StringBuilder()

    private val prefs by lazy {
        getSharedPreferences(ReminderWorker.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && pendingTestNotification) {
            pendingTestNotification = false
            ReminderWorker.sendTestNotification(this)
        } else if (!granted && pendingTestNotification) {
            pendingTestNotification = false
            Toast.makeText(this, "Разрешите уведомления в настройках приложения", Toast.LENGTH_SHORT).show()
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        val results: Array<Uri>? = if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            val clipData = data.clipData
            if (clipData != null && clipData.itemCount > 0) {
                Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
            } else {
                data.data?.let { arrayOf(it) }
            }
        } else {
            null
        }
        callback.onReceiveValue(results)
    }

    private val exportFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val content = pendingExportContent
        val okToast = pendingExportToast
        pendingExportContent = null
        if (result.resultCode == Activity.RESULT_OK && content != null) {
            val uri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, okToast, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Ошибка сохранения файла", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(0xFF0E1014.toInt())
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0E1014.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer.addView(webView)

        lockOverlay = buildLockOverlay()
        rootContainer.addView(lockOverlay)

        setContentView(rootContainer)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.overScrollMode = WebView.OVER_SCROLL_NEVER
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                applyPendingWidgetDeltaIfAny()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (url.startsWith("tel:")) {
                    suppressNextLock = true
                    try {
                        startActivity(Intent(Intent.ACTION_DIAL, Uri.parse(url)))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Нет приложения для звонков", Toast.LENGTH_SHORT).show()
                    }
                    return true
                }
                if (url.startsWith("https://appassets.androidplatform.net/")) {
                    return false
                }
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    suppressNextLock = true
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {
                    }
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val acceptTypes = fileChooserParams?.acceptTypes
                    ?.filter { it.isNotBlank() }
                    ?: emptyList()

                val mimeType = when {
                    acceptTypes.any { it.startsWith("image/") } -> "image/*"
                    acceptTypes.any { it.contains("json") } -> "*/*"
                    acceptTypes.isNotEmpty() -> acceptTypes.first()
                    else -> "*/*"
                }

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mimeType
                }

                suppressNextLock = true
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Выберите файл"))
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    Toast.makeText(this@MainActivity, "Не удалось открыть выбор файла", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isUnlocked) {
                    finish()
                    return
                }
                webView.evaluateJavascript("window.__handleAndroidBack ? window.__handleAndroidBack() : false") { result ->
                    if (result != "true") {
                        finish()
                    }
                }
            }
        })

        if (isLockEnabled()) {
            showLockScreen(autoPromptBio = true)
        } else {
            isUnlocked = true
            lockOverlay.visibility = View.GONE
        }

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onStop() {
        super.onStop()
        lastBackgroundMs = System.currentTimeMillis()
    }

    override fun onStart() {
        super.onStart()
        val elapsed = System.currentTimeMillis() - lastBackgroundMs
        if (isLockEnabled() && isUnlocked && !suppressNextLock && lastBackgroundMs > 0L && elapsed > 60_000L) {
            showLockScreen(autoPromptBio = true)
        }
        suppressNextLock = false
    }

    override fun onResume() {
        super.onResume()
        if (pageLoaded) {
            applyPendingWidgetDeltaIfAny()
        }
    }

    private fun applyPendingWidgetDeltaIfAny() {
        val delta = prefs.getInt(AutoJournalWidget.KEY_PENDING_DELTA_KM, 0)
        if (delta <= 0) return
        val carId = prefs.getString(AutoJournalWidget.KEY_PENDING_DELTA_CAR_ID, "") ?: ""
        prefs.edit()
            .putInt(AutoJournalWidget.KEY_PENDING_DELTA_KM, 0)
            .remove(AutoJournalWidget.KEY_PENDING_DELTA_CAR_ID)
            .apply()
        val safeId = carId.replace("\\", "").replace("'", "")
        webView.evaluateJavascript(
            "window.__applyWidgetMileageDelta && window.__applyWidgetMileageDelta('$safeId', $delta);",
            null
        )
    }

    // -------------------- ЭКРАН БЛОКИРОВКИ (ОТПЕЧАТОК / PIN) --------------------
    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun buildLockOverlay(): LinearLayout {
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF0E1014.toInt())
            setPadding(dp(24), dp(36), dp(24), dp(36))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val iconView = TextView(this).apply {
            text = "🔒"
            textSize = 36f
            gravity = Gravity.CENTER
        }
        overlay.addView(iconView)

        val titleView = TextView(this).apply {
            text = "АвтоЖурнал"
            setTextColor(0xFFF3F5F8.toInt())
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        }
        overlay.addView(titleView)

        val subView = TextView(this).apply {
            text = "Подтвердите вход для доступа к журналу"
            setTextColor(0xFF9AA3B2.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        overlay.addView(subView)

        pinDotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }
        for (i in 0 until 4) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                    setMargins(dp(8), 0, dp(8), 0)
                }
                background = makeCircleDrawable(false)
            }
            pinDotsRow.addView(dot)
        }
        overlay.addView(pinDotsRow)

        pinErrorText = TextView(this).apply {
            text = ""
            setTextColor(0xFFEF4444.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        overlay.addView(pinErrorText)

        pinKeypad = GridLayout(this).apply {
            columnCount = 3
            rowCount = 4
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "BIO", "0", "⌫")
        for (key in keys) {
            val btn = Button(this).apply {
                text = if (key == "BIO") "👆" else key
                setTextColor(0xFFF3F5F8.toInt())
                textSize = if (key == "BIO") 22f else 20f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                background = makeKeyBg()
                val lp = GridLayout.LayoutParams().apply {
                    width = dp(72)
                    height = dp(60)
                    setMargins(dp(8), dp(8), dp(8), dp(8))
                }
                layoutParams = lp
                setOnClickListener {
                    when (key) {
                        "⌫" -> {
                            if (enteredPin.isNotEmpty()) {
                                enteredPin.deleteCharAt(enteredPin.length - 1)
                                pinErrorText.text = ""
                                updatePinDots()
                            }
                        }
                        "BIO" -> {
                            if (isBiometricEnabled() && canUseBiometrics()) {
                                promptBiometric()
                            }
                        }
                        else -> onPinDigit(key)
                    }
                }
            }
            pinKeypad.addView(btn)
        }
        overlay.addView(pinKeypad)

        bioUnlockBtn = Button(this).apply {
            text = "Разблокировать по отпечатку"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply {
                setColor(0xFF3B82F6.toInt())
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(20)
            }
            setOnClickListener { promptBiometric() }
        }
        overlay.addView(bioUnlockBtn)

        return overlay
    }

    private fun makeCircleDrawable(filled: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (filled) {
                setColor(0xFF3B82F6.toInt())
            } else {
                setColor(0xFF161A21.toInt())
                setStroke(dp(2), 0xFF323A48.toInt())
            }
        }
    }

    private fun makeKeyBg(): GradientDrawable {
        return GradientDrawable().apply {
            setColor(0xFF1C212B.toInt())
            setStroke(dp(1), 0xFF242A35.toInt())
            cornerRadius = dp(14).toFloat()
        }
    }

    private fun updatePinDots() {
        for (i in 0 until pinDotsRow.childCount) {
            pinDotsRow.getChildAt(i).background = makeCircleDrawable(i < enteredPin.length)
        }
    }

    private fun onPinDigit(digit: String) {
        val savedPin = getSavedPin()
        if (savedPin.length != 4) return
        if (enteredPin.length >= 4) return
        enteredPin.append(digit)
        pinErrorText.text = ""
        updatePinDots()
        if (enteredPin.length == 4) {
            if (enteredPin.toString() == savedPin) {
                unlockApp()
            } else {
                pinErrorText.text = "Неверный PIN-код"
                enteredPin.setLength(0)
                pinDotsRow.postDelayed({ updatePinDots() }, 250)
            }
        }
    }

    private fun showLockScreen(autoPromptBio: Boolean) {
        isUnlocked = false
        enteredPin.setLength(0)
        pinErrorText.text = ""
        updatePinDots()

        val hasPin = getSavedPin().length == 4
        val bioOn = isBiometricEnabled() && canUseBiometrics()

        pinDotsRow.visibility = if (hasPin) View.VISIBLE else View.GONE
        pinKeypad.visibility = if (hasPin) View.VISIBLE else View.GONE
        bioUnlockBtn.visibility = if (bioOn) View.VISIBLE else View.GONE

        if (pinKeypad.childCount > 9) {
            pinKeypad.getChildAt(9).visibility = if (bioOn) View.VISIBLE else View.INVISIBLE
        }

        lockOverlay.visibility = View.VISIBLE
        if (autoPromptBio && bioOn) {
            lockOverlay.post { promptBiometric() }
        }
    }

    private fun unlockApp() {
        isUnlocked = true
        enteredPin.setLength(0)
        pinErrorText.text = ""
        lockOverlay.visibility = View.GONE
    }

    private fun isBiometricEnabled(): Boolean = prefs.getBoolean(KEY_BIO_ENABLED, false)
    private fun getSavedPin(): String = prefs.getString(KEY_PIN_CODE, "") ?: ""
    private fun isLockEnabled(): Boolean = (isBiometricEnabled() && canUseBiometrics()) || getSavedPin().length == 4

    private fun canUseBiometrics(): Boolean {
        val bm = BiometricManager.from(this)
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        }
        return bm.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun promptBiometric() {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                unlockApp()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                    errorCode != BiometricPrompt.ERROR_USER_CANCELED
                ) {
                    pinErrorText.text = errString.toString()
                }
            }
        })

        val hasPin = getSavedPin().length == 4
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Вход в АвтоЖурнал")
            .setSubtitle("Приложите палец или подтвердите личность")

        if (hasPin) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            builder.setNegativeButtonText("Ввести PIN")
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }
        }

        try {
            prompt.authenticate(builder.build())
        } catch (e: Exception) {
            pinErrorText.text = "Биометрия недоступна"
        }
    }

    private fun requestNotificationPermissionIfNeeded(forTest: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingTestNotification = forTest
                suppressNextLock = true
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        if (forTest) {
            ReminderWorker.sendTestNotification(this)
        }
    }

    private fun launchSaveDocument(filename: String, mimeType: String, content: String, okToast: String) {
        pendingExportContent = content
        pendingExportToast = okToast
        suppressNextLock = true
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_TITLE, filename)
        }
        try {
            exportFileLauncher.launch(intent)
        } catch (e: Exception) {
            pendingExportContent = null
            Toast.makeText(this, "Не удалось открыть сохранение файла", Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------- JS BRIDGE --------------------
    inner class AndroidBridge {
        @JavascriptInterface
        fun saveJson(filename: String, jsonContent: String) {
            runOnUiThread {
                launchSaveDocument(filename, "application/json", jsonContent, "Резервная копия сохранена")
            }
        }

        @JavascriptInterface
        fun saveHtml(filename: String, htmlContent: String) {
            runOnUiThread {
                launchSaveDocument(filename, "text/html", htmlContent, "Сервисная книжка сохранена (HTML)")
            }
        }

        @JavascriptInterface
        fun printServiceBook(jobName: String, htmlContent: String) {
            runOnUiThread {
                suppressNextLock = true
                try {
                    val pv = WebView(this@MainActivity)
                    pv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                            val adapter = view.createPrintDocumentAdapter(jobName)
                            pm.print(jobName, adapter, PrintAttributes.Builder().build())
                        }
                    }
                    printWebView = pv
                    pv.loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Не удалось открыть печать PDF", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("АвтоЖурнал", text))
            }
        }

        @JavascriptInterface
        fun syncReminderData(jsonPayload: String) {
            prefs.edit().putString(ReminderWorker.KEY_REMINDER_JSON, jsonPayload).apply()
            val enabled = try {
                JSONObject(jsonPayload).optBoolean("pushEnabled", true)
            } catch (_: Exception) {
                true
            }
            ReminderWorker.schedule(applicationContext, enabled)
            if (enabled) {
                val askedBefore = prefs.getBoolean(KEY_NOTIF_ASKED, false)
                if (!askedBefore) {
                    prefs.edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
                    runOnUiThread { requestNotificationPermissionIfNeeded(forTest = false) }
                }
            }
        }

        @JavascriptInterface
        fun syncWidgetData(jsonPayload: String) {
            prefs.edit().putString(AutoJournalWidget.KEY_WIDGET_JSON, jsonPayload).apply()
            AutoJournalWidget.updateAllWidgets(applicationContext)
        }

        @JavascriptInterface
        fun testNotification() {
            runOnUiThread {
                requestNotificationPermissionIfNeeded(forTest = true)
            }
        }

        @JavascriptInterface
        fun getSecurityState(): String {
            val obj = JSONObject().apply {
                put("supported", true)
                put("biometricAvailable", canUseBiometrics())
                put("biometricEnabled", isBiometricEnabled())
                put("hasPin", getSavedPin().length == 4)
            }
            return obj.toString()
        }

        @JavascriptInterface
        fun setBiometricEnabled(enabled: Boolean) {
            prefs.edit().putBoolean(KEY_BIO_ENABLED, enabled).apply()
        }

        @JavascriptInterface
        fun setPinCode(pin: String) {
            val clean = pin.trim()
            if (clean.length == 4 && clean.all { it.isDigit() }) {
                prefs.edit().putString(KEY_PIN_CODE, clean).apply()
            } else {
                prefs.edit().remove(KEY_PIN_CODE).apply()
            }
        }

        @JavascriptInterface
        fun lockNow() {
            runOnUiThread {
                if (isLockEnabled()) {
                    showLockScreen(autoPromptBio = true)
                }
            }
        }
    }

    companion object {
        private const val KEY_BIO_ENABLED = "sec_biometric_enabled"
        private const val KEY_PIN_CODE = "sec_pin_code"
        private const val KEY_NOTIF_ASKED = "notif_perm_asked"
    }
}
