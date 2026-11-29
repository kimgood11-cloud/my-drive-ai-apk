package com.personal.driveai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        private const val WEB_URL = "https://kimgood11-cloud.github.io/my-drive-ai-apk/app/src/main/assets/index.html"
        private const val PREFS_NAME = "my_drive_ai_prefs"
        private const val KEY_LOCAL_FOLDER_URI = "local_folder_uri"
        private const val KEY_LOCAL_FOLDER_NAME = "local_folder_name"
    }

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingSpeechTarget: String = "quick"
    private var pendingCameraUri: Uri? = null

    // 1) 앨범/파일 선택 런처
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val results = if (result.resultCode == Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } else {
            null
        }
        filePathCallback?.onReceiveValue(results)
        filePathCallback = null
    }

    // 2) 카메라 권한 요청 런처
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchNativeCamera()
        } else {
            Toast.makeText(this, "카메라 촬영을 위해 카메라 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    // 3) 고화질 카메라 촬영 런처 (MediaStore URI 출력)
    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) {
            val dataUrl = compressUriToDataUrl(uri)
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            if (dataUrl != null) {
                callJs("window.onNativeCameraPhoto(${JSONObject.quote(dataUrl)})")
            } else {
                Toast.makeText(this, "촬영한 사진을 불러오지 못했습니다.", Toast.LENGTH_SHORT).show()
            }
        } else if (uri != null) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }
    }

    // 4) 구형 기기 폴백 카메라 런처 (Bitmap 직접 수신)
    private val takePicturePreviewLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        if (bitmap != null) {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            val dataUrl = "data:image/jpeg;base64,$b64"
            callJs("window.onNativeCameraPhoto(${JSONObject.quote(dataUrl)})")
        }
    }

    // 5) 음성 인식(STT) 런처
    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty()) {
                callJs("window.onNativeSpeechResult(${JSONObject.quote(spoken)}, ${JSONObject.quote(pendingSpeechTarget)})")
            }
        }
    }

    // 6) 내 폰 지정 폴더 선택 런처
    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val treeUri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val label = treeUri.lastPathSegment?.substringAfter(":")?.ifBlank { "지정 폴더" } ?: "지정 폴더"
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_LOCAL_FOLDER_URI, treeUri.toString())
                .putString(KEY_LOCAL_FOLDER_NAME, label)
                .apply()
            callJs("window.onLocalFolderSelected(${JSONObject.quote(label)})")
        }
    }

    // 7) 위치 권한 요청 런처
    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            setGeolocationEnabled(true)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("file://")) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "해당 내비게이션 앱이 설치되어 있지 않습니다.", Toast.LENGTH_SHORT).show()
                    true
                } catch (_: Exception) {
                    true
                }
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

                val acceptTypes = fileChooserParams?.acceptTypes ?: emptyArray()
                val isImage = acceptTypes.any { it.contains("image") }
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (isImage) "image/*" else "*/*"
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, if (isImage) "앨범에서 사진 선택" else "파일 선택"))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                }
                callback?.invoke(origin, true, false)
            }
        }

        webView.loadUrl("$WEB_URL?v=${System.currentTimeMillis()}")
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.KOREAN
            ttsReady = true
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun callJs(script: String) {
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    private fun launchNativeCamera() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "snap_temp_${System.currentTimeMillis()}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MyDriveAI")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    pendingCameraUri = uri
                    takePictureLauncher.launch(uri)
                    return
                }
            } catch (_: Exception) {
            }
        }
        try {
            takePicturePreviewLauncher.launch(null)
        } catch (_: Exception) {
            Toast.makeText(this, "카메라를 실행할 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun compressUriToDataUrl(uri: Uri): String? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
            var sampleSize = 1
            val maxDim = 1000
            while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 74, baos)
            bitmap.recycle()
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        } catch (_: Exception) {
            null
        }
    }

    private fun saveBytesToLocalFolder(fileName: String, bytes: ByteArray, mimeType: String): Boolean {
        val uriStr = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LOCAL_FOLDER_URI, null) ?: return false
        return try {
            val treeUri = Uri.parse(uriStr)
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val docUri = DocumentsContract.createDocument(contentResolver, parentUri, mimeType, fileName)
                ?: return false
            contentResolver.openOutputStream(docUri)?.use { it.write(bytes) }
            true
        } catch (_: Exception) {
            false
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun captureSnapPhoto() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    launchNativeCamera()
                } else {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        @JavascriptInterface
        fun startSpeech(target: String) {
            runOnUiThread {
                pendingSpeechTarget = target
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "말씀해 주세요")
                }
                try {
                    speechLauncher.launch(intent)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "음성 인식을 사용할 수 없습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun speak(text: String) {
            runOnUiThread {
                if (ttsReady) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "drive_ai_tts")
                }
            }
        }

        @JavascriptInterface
        fun vibrate(ms: Long) {
            runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                        vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                    } else {
                        @Suppress("DEPRECATION")
                        val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                        } else {
                            @Suppress("DEPRECATION")
                            v.vibrate(ms)
                        }
                    }
                } catch (_: Exception) {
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
            naviLabel: String
        ) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean("btAuto", btAuto)
                .putBoolean("voiceAuto", voiceAuto)
                .putString("btKeyword", btKeyword)
                .putString("nextTitle", nextTitle)
                .putString("nextPlace", nextPlace)
                .putString("naviLabel", naviLabel)
                .apply()
        }

        @JavascriptInterface
        fun testBluetoothAlert() {
            runOnUiThread {
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val title = prefs.getString("nextTitle", "") ?: ""
                val place = prefs.getString("nextPlace", "") ?: ""
                if (title.isBlank() && place.isBlank()) {
                    val msg = "등록된 일정이 없습니다."
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    speak(msg)
                } else {
                    callJs("if(window.speakNextSchedule){window.speakNextSchedule();}")
                }
            }
        }

        @JavascriptInterface
        fun pickLocalFolder() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                folderPickerLauncher.launch(intent)
            }
        }

        @JavascriptInterface
        fun getLocalFolderName(): String {
            return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LOCAL_FOLDER_NAME, "") ?: ""
        }

        @JavascriptInterface
        fun saveTextToLocalFolder(fileName: String, content: String, mimeType: String): Boolean {
            return saveBytesToLocalFolder(fileName, content.toByteArray(Charsets.UTF_8), mimeType)
        }

        @JavascriptInterface
        fun saveBase64ImageToLocalFolder(fileName: String, base64Data: String): Boolean {
            return try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                saveBytesToLocalFolder(fileName, bytes, "image/jpeg")
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun saveFile(fileName: String, content: String, mimeType: String) {
            runOnUiThread {
                try {
                    val bytes = content.toByteArray(Charsets.UTF_8)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            Toast.makeText(this@MainActivity, "다운로드 폴더에 저장됨: $fileName", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        if (!dir.exists()) dir.mkdirs()
                        FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
                        Toast.makeText(this@MainActivity, "다운로드 폴더에 저장됨: $fileName", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "파일 저장에 실패했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
