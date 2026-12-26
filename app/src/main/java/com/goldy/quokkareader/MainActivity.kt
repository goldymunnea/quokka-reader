package com.goldy.quokkareader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.webkit.JavascriptInterface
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var googleSignInClient: GoogleSignInClient
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressTime = 0L
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingBackup = ""

    @Volatile
    private var cachedVoicesJson = "[]"

    private val saveBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val ok = runCatching {
                contentResolver.openOutputStream(uri)!!.use { it.write(pendingBackup.toByteArray()) }
            }.isSuccess
            Toast.makeText(this, if (ok) "Backup saved" else "Backup failed", Toast.LENGTH_SHORT).show()
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris: Array<Uri>? = if (result.resultCode == RESULT_OK) {
            val data = result.data
            if (data?.clipData != null) {
                Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
            } else if (data?.data != null) {
                arrayOf(data.data!!)
            } else null
        } else null

        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account.idToken
            if (idToken != null) {
                val safeToken = idToken.replace("'", "\\'")
                webView.post {
                    webView.evaluateJavascript(
                        "if (window.__onAndroidGoogleSignIn) window.__onAndroidGoogleSignIn('$safeToken');",
                        null
                    )
                }
            } else {
                notifyGoogleSignInError("No ID token returned.")
            }
        } catch (e: ApiException) {
            notifyGoogleSignInError("Sign-in cancelled or failed (code ${e.statusCode}).")
        }
    }

    private fun notifyGoogleSignInError(message: String) {
        val safeMsg = message.replace("'", "\\'")
        webView.post {
            webView.evaluateJavascript(
                "if (window.__onAndroidGoogleSignInError) window.__onAndroidGoogleSignInError('$safeMsg');",
                null
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Allow app to extend into the camera notch/cutout when status bar is hidden
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        // Start with the last used theme colour so there is no white flash
        val look = getSharedPreferences("look", MODE_PRIVATE)
        val startColor = look.getString("color", "#F6F4EF")!!
        applySystemBarColor(startColor, look.getBoolean("light", true))
        runCatching { window.decorView.setBackgroundColor(Color.parseColor(startColor)) }

        setContentView(R.layout.activity_main)

        // Configure native Google Sign-In using your Firebase Web Client ID
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken("174836006353-c1jjus3ou5og579v94t4hgg0285fa1if.apps.googleusercontent.com")
            .requestEmail()
            .build()
        googleSignInClient = GoogleSignIn.getClient(this, gso)

        webView = findViewById(R.id.webview)
        runCatching { webView.setBackgroundColor(Color.parseColor(startColor)) }

        // Web links open in the phone's browser instead of covering the reader
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (!request.isForMainFrame || url.scheme == "file") return false
                if (url.scheme == "http" || url.scheme == "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                filePickerLauncher.launch(Intent.createChooser(intent, "Select Book"))
                return true
            }
        }

        // Expose bridge to JavaScript as window.AndroidBridge
        webView.addJavascriptInterface(WebAppBridge(), "AndroidBridge")

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        // Initialize native Android Text-to-Speech once with end-of-paragraph callback
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                ttsReady = true
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.__onAndroidTtsEnd && window.__onAndroidTtsEnd();",
                                null
                            )
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "window.__onAndroidTtsEnd && window.__onAndroidTtsEnd();",
                                null
                            )
                        }
                    }
                })

                // Cache voices ONCE in a background thread so tapping Audio never freezes the UI
                Thread {
                    try {
                        val arr = JSONArray()
                        val voices = tts?.voices
                        if (voices != null) {
                            val defaultVoiceName = tts?.defaultVoice?.name
                            val filtered = voices
                                .filter {
                                    it.locale.language.equals("en", ignoreCase = true) ||
                                            it.name == defaultVoiceName
                                }
                                .sortedWith(compareBy({ it.locale.displayName }, { it.name }))
                            for (v in filtered) {
                                val obj = JSONObject()
                                obj.put("voiceURI", v.name)
                                obj.put(
                                    "name",
                                    "${v.locale.displayName} (${v.name.substringAfterLast('-')})"
                                )
                                obj.put("lang", v.locale.toLanguageTag())
                                obj.put("localService", !v.isNetworkConnectionRequired)
                                obj.put("default", v.name == defaultVoiceName)
                                arr.put(obj)
                            }
                        }
                        cachedVoicesJson = arr.toString()
                    } catch (_: Exception) {
                    }

                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.__onAndroidTtsVoicesReady && window.__onAndroidTtsVoicesReady();",
                            null
                        )
                    }
                }.start()
            }
        }

        webView.loadUrl("file:///android_asset/index.html")

        // Back button: the app decides what to close; double-back on Home exits
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })();"
                ) { result ->
                    if (result != "true") {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000) {
                            finish()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(
                                this@MainActivity,
                                "Press back again to exit",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarColor(hexColor: String, isLight: Boolean) {
        try {
            val color = Color.parseColor(hexColor)
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            window.statusBarColor = color
            window.navigationBarColor = color
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = isLight
                isAppearanceLightNavigationBars = isLight
            }
        } catch (_: Exception) {
        }
    }

    private fun setImmersiveStatusBar(hide: Boolean) {
        // Tell Android whether the WebView layout should extend into the hidden status bar area
        WindowCompat.setDecorFitsSystemWindows(window, !hide)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    inner class WebAppBridge {
        @Suppress("unused")
        @JavascriptInterface
        fun startGoogleSignIn() {
            runOnUiThread {
                // Sign out locally first so the account picker always lets you choose an account
                googleSignInClient.signOut().addOnCompleteListener {
                    googleSignInLauncher.launch(googleSignInClient.signInIntent)
                }
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun signOutGoogle() {
            runOnUiThread {
                googleSignInClient.signOut()
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun saveBackup(fileName: String, json: String) {
            runOnUiThread {
                pendingBackup = json
                saveBackupLauncher.launch(fileName)
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun setTheme(hexColor: String, isLight: Boolean) {
            runOnUiThread {
                applySystemBarColor(hexColor, isLight)
                getSharedPreferences("look", MODE_PRIVATE).edit()
                    .putString("color", hexColor)
                    .putBoolean("light", isLight)
                    .apply()
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun setFullscreen(hide: Boolean) {
            runOnUiThread {
                setImmersiveStatusBar(hide)
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun getVoicesJson(): String {
            return cachedVoicesJson
        }

        @Suppress("unused")
        @JavascriptInterface
        fun speakWithVoice(text: String, rate: Float, pitch: Float, voiceName: String) {
            runOnUiThread {
                if (!ttsReady) return@runOnUiThread
                if (voiceName.isNotBlank()) {
                    try {
                        val match = tts?.voices?.firstOrNull { it.name == voiceName }
                        if (match != null) tts?.voice = match
                    } catch (_: Exception) { }
                }
                tts?.setSpeechRate(rate.coerceIn(0.5f, 2.5f))
                tts?.setPitch(pitch.coerceIn(0.5f, 2.0f))
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "quokka_tts")
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun speak(text: String, rate: Float) {
            speakWithVoice(text, rate, 1.0f, "")
        }

        @Suppress("unused")
        @JavascriptInterface
        fun stopSpeech() {
            runOnUiThread {
                tts?.stop()
            }
        }
    }
}