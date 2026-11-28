package com.personal.driveai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var currentSpeechMode = "memo"
    private var pendingBtAlert = false
    private var pageLoaded = false

    private val allowedNaviSchemes = setOf("nmap", "kakaomap", "kakaonavi", "tmap")

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris: Array<Uri>? = if (result.resultCode == Activity.RESULT_OK) {
            val dataUri = result.data?.data
            when {
                dataUri != null -> arrayOf(dataUri)
                cameraImageUri != null -> arrayOf(cameraImageUri!!)
                else -> null
            }
        } else {
            null
        }
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
        cameraImageUri = null
    }

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val text = matches?.firstOrNull() ?: ""
            val escapedText = JSONObject.quote(text)
            val escapedMode = JSONObject.quote(currentSpeechMode)
            webView.post {
                webView.evaluateJavascript(
                    "window.onNativeSpeechResult && window.onNativeSpeechResult($escapedText, $escapedMode);",
                    null
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        pendingBtAlert = intent?.getBooleanExtra("from_bt_alert", false) == true
        tts = TextToSpeech(this, this)
        requestRuntimePermissions()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false

                if (scheme in allowedNaviSchemes) {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (e: ActivityNotFoundException) {
                        Toast.makeText(this@MainActivity, "해당 내비게이션 앱이 설치되어 있지 않습니다.", Toast.LENGTH_SHORT).show()
                        true
                    }
                }
                return scheme != "file"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                if (pendingBtAlert) {
                    pendingBtAlert = false
                    triggerBtAlertInWeb()
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                callback?.invoke(origin, true, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val acceptTypes = fileChooserParams?.acceptTypes?.joinToString(",") ?: "*/*"
                val wantsImage = acceptTypes.contains("image", ignoreCase = true)

                val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (wantsImage) "image/*" else "*/*"
                }

                val chooserIntent = Intent(Intent.ACTION_CHOOSER).apply {
                    putExtra(Intent.EXTRA_INTENT, contentIntent)
                    putExtra(Intent.EXTRA_TITLE, if (wantsImage) "사진 촬영 또는 갤러리 선택" else "파일 선택")
                }

                if (wantsImage) {
                    createCameraIntent()?.let { camIntent ->
                        chooserIntent.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camIntent))
                    }
                }

                return try {
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    cameraImageUri = null
                    false
                }
            }
        }

        val liveUrl = "https://kimgood11-cloud.github.io/my-drive-ai-apk/app/src/main/assets/index.html?v=" + System.currentTimeMillis()
webView.loadUrl(liveUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("from_bt_alert", false)) {
            if (pageLoaded) {
                triggerBtAlertInWeb()
            } else {
                pendingBtAlert = true
            }
        }
    }

    private fun triggerBtAlertInWeb() {
        webView.post {
            webView.evaluateJavascript("window.onBluetoothAlertOpened && window.onBluetoothAlertOpened();", null)
        }
    }

    private fun createCameraIntent(): Intent? {
        return try {
            val imageDir = File(cacheDir, "images").apply { if (!exists()) mkdirs() }
            val photoFile = File.createTempFile("snap_${System.currentTimeMillis()}_", ".jpg", imageDir)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            cameraImageUri = uri
            Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            cameraImageUri = null
            null
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale.KOREAN)
            ttsReady = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun vibrate(ms: Long) {
            val duration = ms.coerceIn(8L, 120L)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator.vibrate(
                        VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    v.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun speak(text: String) {
            if (text.isBlank()) return
            runOnUiThread {
                if (ttsReady) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "drive_ai_tts")
                } else {
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun startSpeech(mode: String) {
            currentSpeechMode = when (mode) {
                "schedule" -> "schedule"
                "quickPlace" -> "quickPlace"
                else -> "memo"
            }
            runOnUiThread {
                val prompt = when (currentSpeechMode) {
                    "schedule" -> "예: 내일 오후 2시 부천시청역 치과 예약"
                    "quickPlace" -> "검색할 주소나 장소명을 말씀해 주세요"
                    else -> "메모할 내용을 말씀해 주세요"
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
                }
                try {
                    speechLauncher.launch(intent)
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "기기에 음성인식 서비스가 없습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun saveFile(fileName: String, content: String, mimeType: String) {
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val bytes = content.toByteArray(Charsets.UTF_8)
            var savedMsg = ""

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        savedMsg = "다운로드 폴더에 저장 완료: $safeName"
                    }
                } else {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
                    val outFile = File(dir, safeName)
                    FileOutputStream(outFile).use { it.write(bytes) }
                    savedMsg = "저장 완료: ${outFile.name}"
                }
            } catch (e: Exception) {
                savedMsg = "파일 저장 실패: ${e.message}"
            }

            runOnUiThread {
                if (savedMsg.isNotEmpty()) {
                    Toast.makeText(this@MainActivity, savedMsg, Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun syncAutoState(
            btAuto: Boolean,
            voiceAuto: Boolean,
            btKeyword: String,
            nextTitle: String,
            nextPlace: String,
            prefNaviName: String
        ) {
            val prefs = getSharedPreferences(BluetoothReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean("bt_auto", btAuto)
                .putBoolean("voice_auto", voiceAuto)
                .putString("bt_keyword", btKeyword)
                .putString("next_title", nextTitle)
                .putString("next_place", nextPlace)
                .putString("pref_navi_name", prefNaviName)
                .apply()
        }

        @JavascriptInterface
        fun testBluetoothAlert() {
            runOnUiThread {
                BluetoothReceiver.showDriveNotification(this@MainActivity, "테스트 차량 블루투스")
                Toast.makeText(this@MainActivity, "상단 알림창을 확인해 주세요.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
