package com.personal.driveai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.provider.CalendarContract
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingSpeechTarget: String = "memo"
    private var pendingCameraUri: Uri? = null
    private var fallbackLoaded: Boolean = false
    private var btReceiverRegistered: Boolean = false
    private var lastAlertDeviceAddress: String = ""
    private var lastAlertTimeMs: Long = 0L
    private var pendingCalendarSyncDays: Int = 14
    private var pendingCalendarExcludeHolidays: Boolean = true

    // 캘린더 읽기 권한 요청 런처 (기기 내 구글 캘린더 포함 로컬 동기화)
    private val calendarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            fetchDeviceCalendarEventsAndNotify(pendingCalendarSyncDays, pendingCalendarExcludeHolidays)
        } else {
            Toast.makeText(this, "캘린더 일정을 불러오려면 캘린더 읽기 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
            webView.post {
                webView.evaluateJavascript(
                    "if(window.onNativeCalendarPermissionDenied){window.onNativeCalendarPermissionDenied();}",
                    null
                )
            }
        }
    }

    // 카메라 권한 요청 런처
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchNativeCamera()
        } else {
            Toast.makeText(this, "카메라 촬영을 위해 카메라 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    // 고화질 카메라 촬영 런처 (MediaStore URI 출력)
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
                val safeDataUrl = JSONObject.quote(dataUrl)
                webView.post {
                    webView.evaluateJavascript(
                        "if(window.onNativeCameraPhoto){window.onNativeCameraPhoto($safeDataUrl);}",
                        null
                    )
                }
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

    // 구형 기기 폴백 카메라 런처 (Bitmap 직접 수신)
    private val takePicturePreviewLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        if (bitmap != null) {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            val safeDataUrl = JSONObject.quote("data:image/jpeg;base64,$b64")
            webView.post {
                webView.evaluateJavascript(
                    "if(window.onNativeCameraPhoto){window.onNativeCameraPhoto($safeDataUrl);}",
                    null
                )
            }
        }
    }

    private val bluetoothConnectReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_ACL_CONNECTED) return

            val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val btAuto = prefs.getBoolean("bt_auto", false)
            if (!btAuto) return

            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }

            val deviceName = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    ""
                } else {
                    device?.name.orEmpty()
                }
            } catch (_: Exception) {
                ""
            }

            val keyword = (prefs.getString("bt_keyword", "") ?: "").trim()
            if (keyword.isNotEmpty()) {
                if (deviceName.isEmpty() || !deviceName.contains(keyword, ignoreCase = true)) {
                    return
                }
            }

            val addr = device?.address ?: deviceName
            val now = System.currentTimeMillis()
            if (addr == lastAlertDeviceAddress && now - lastAlertTimeMs < 15_000L) {
                return
            }
            lastAlertDeviceAddress = addr
            lastAlertTimeMs = now

            val title = prefs.getString("next_title", "") ?: ""
            val place = prefs.getString("next_place", "") ?: ""
            val naviName = prefs.getString("navi_name", "네이버 길찾기") ?: "네이버 길찾기"

            showBluetoothNotification(title, place, naviName, deviceName)

            val speechMsg = if (title.isNotBlank() && place.isNotBlank()) {
                "차량 블루투스가 연결되었습니다. 다음 일정은 $title, 목적지는 $place 입니다. $naviName 로 출발할 수 있습니다."
            } else if (title.isNotBlank()) {
                "차량 블루투스가 연결되었습니다. 다음 일정은 $title 입니다. 목적지가 지정되지 않았습니다."
            } else {
                "차량 블루투스가 연결되었습니다. 등록된 다음 일정이 없습니다."
            }
            runOnUiThread {
                tts?.speak(speechMsg, TextToSpeech.QUEUE_FLUSH, null, "drive_ai_bt_auto")
            }
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_SPEECH = 1002
        private const val REQ_FILE_CHOOSER = 1003
        private const val REQ_PICK_FOLDER = 1004
        private const val PREF_NAME = "drive_ai_prefs"
        private const val KEY_FOLDER_URI = "saved_folder_uri"
        private const val CHANNEL_ID = "drive_ai_bt_channel"
        private const val TRUSTED_HOST = "kimgood11-cloud.github.io"
        private const val LIVE_BASE_URL =
            "https://kimgood11-cloud.github.io/my-drive-ai-apk/app/src/main/assets/index.html"
        private const val LOCAL_FALLBACK_URL = "file:///android_asset/index.html"
    }

    // 허용된 출처(본인 GitHub Pages 또는 로컬 에셋)인지 검증하는 보안 함수
    private fun isTrustedOriginUrl(urlStr: String?): Boolean {
        if (urlStr.isNullOrBlank()) return false
        if (urlStr.startsWith("file:///android_asset/")) return true
        return try {
            val uri = Uri.parse(urlStr)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(TRUSTED_HOST, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)
        requestAppPermissions()
        createNotificationChannel()
        registerBluetoothReceiver()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(true)
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
                if (scheme == "file") {
                    return false
                }
                if (scheme == "http" || scheme == "https") {
                    // 허용된 본인 GitHub Pages 도메인만 WebView 내부에서 열고, 그 외 외부 URL은 외부 브라우저로 분리
                    if (isTrustedOriginUrl(uri.toString())) {
                        return false
                    }
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Exception) {
                    }
                    return true
                }
                try {
                    val intent = if (scheme == "intent") {
                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            component = null
                            selector = null
                        }
                    } else {
                        Intent(Intent.ACTION_VIEW, uri)
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "해당 내비게이션 앱이 설치되어 있지 않습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && !fallbackLoaded) {
                    fallbackLoaded = true
                    view?.loadUrl(LOCAL_FALLBACK_URL)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (intent?.getBooleanExtra("from_bluetooth_alert", false) == true) {
                    intent.removeExtra("from_bluetooth_alert")
                    webView.evaluateJavascript(
                        "if(window.onBluetoothAlertOpened){window.onBluetoothAlertOpened();}",
                        null
                    )
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                val allow = origin != null && (
                    origin.startsWith("file://") ||
                        origin.equals("https://$TRUSTED_HOST", ignoreCase = true) ||
                        origin.startsWith("https://$TRUSTED_HOST/", ignoreCase = true)
                    )
                callback?.invoke(origin, allow, false)
            }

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
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_FILE_CHOOSER)
                    true
                } catch (e: Exception) {
                    fileUploadCallback = null
                    Toast.makeText(this@MainActivity, "파일 선택창을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }

        val liveUrl = "$LIVE_BASE_URL?v=${System.currentTimeMillis()}"
        webView.loadUrl(liveUrl)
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

    private fun registerBluetoothReceiver() {
        if (btReceiverRegistered) return
        try {
            val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(bluetoothConnectReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(bluetoothConnectReceiver, filter)
            }
            btReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("from_bluetooth_alert", false)) {
            webView.post {
                webView.evaluateJavascript(
                    "if(window.onBluetoothAlertOpened){window.onBluetoothAlertOpened();}",
                    null
                )
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.KOREAN
        }
    }

    private fun requestAppPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "차량 블루투스 알림",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "차량 블루투스 연결 시 다음 일정을 안내합니다."
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun showBluetoothNotification(
        title: String,
        place: String,
        naviName: String,
        deviceName: String = ""
    ) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("from_bluetooth_alert", true)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val btPrefix = if (deviceName.isNotBlank()) "[$deviceName 연결됨] " else ""
        val contentText = if (title.isNotBlank() && place.isNotBlank()) {
            "${btPrefix}다음 일정: $title ($place) · $naviName 준비됨"
        } else if (title.isNotBlank()) {
            "${btPrefix}다음 일정: $title (목적지 미지정)"
        } else {
            "${btPrefix}등록된 일정이 없습니다. 앱을 열어 목적지를 검색하세요."
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("🚘 마이 드라이브 AI 출발 준비")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(2001, notification)
    }

    private fun isHolidayOrBirthdayCalendar(calendarName: String, ownerAccount: String): Boolean {
        val nameLower = calendarName.lowercase(Locale.ROOT)
        val ownerLower = ownerAccount.lowercase(Locale.ROOT)
        if (ownerLower.contains("#holiday@group.v.calendar.google.com")) return true
        if (ownerLower.contains("#contacts@group.v.calendar.google.com")) return true
        val blockedKeywords = listOf("공휴일", "대한민국 휴일", "휴일", "생일", "holiday", "birthday")
        return blockedKeywords.any { nameLower.contains(it) }
    }

    private fun readDeviceCalendarEventsJson(daysAhead: Int, excludeHolidays: Boolean): String {
        val root = JSONObject()
        val arr = JSONArray()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR)
            != PackageManager.PERMISSION_GRANTED
        ) {
            root.put("ok", false)
            root.put("error", "PERMISSION_DENIED")
            root.put("events", arr)
            return root.toString()
        }

        val safeDays = daysAhead.coerceIn(1, 60)
        val nowMs = System.currentTimeMillis()
        val startMs = nowMs - 60L * 60L * 1000L // 1시간 전 시작된 일정까지 포함
        val endMs = nowMs + safeDays.toLong() * 24L * 60L * 60L * 1000L

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.OWNER_ACCOUNT
        )

        val localFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        val utcDateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val seenKeys = HashSet<String>()
        try {
            CalendarContract.Instances.query(contentResolver, projection, startMs, endMs)?.use { cursor ->
                val idxEventId = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                val idxTitle = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                val idxLocation = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                val idxBegin = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                val idxAllDay = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val idxCalName = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
                val idxOwner = cursor.getColumnIndex(CalendarContract.Instances.OWNER_ACCOUNT)

                while (cursor.moveToNext() && arr.length() < 80) {
                    val eventId = if (idxEventId >= 0) cursor.getLong(idxEventId) else 0L
                    val title = if (idxTitle >= 0) (cursor.getString(idxTitle) ?: "").trim() else ""
                    val location = if (idxLocation >= 0) (cursor.getString(idxLocation) ?: "").trim() else ""
                    val beginMs = if (idxBegin >= 0) cursor.getLong(idxBegin) else 0L
                    val allDay = if (idxAllDay >= 0) cursor.getInt(idxAllDay) == 1 else false
                    val calName = if (idxCalName >= 0) (cursor.getString(idxCalName) ?: "").trim() else ""
                    val owner = if (idxOwner >= 0) (cursor.getString(idxOwner) ?: "").trim() else ""

                    if (title.isEmpty() && location.isEmpty()) continue
                    if (excludeHolidays && isHolidayOrBirthdayCalendar(calName, owner)) continue

                    val calKey = "${eventId}_${beginMs}"
                    if (!seenKeys.add(calKey)) continue

                    val timeStr = if (allDay) {
                        "${utcDateFmt.format(Date(beginMs))}T09:00"
                    } else {
                        localFmt.format(Date(beginMs))
                    }

                    val item = JSONObject().apply {
                        put("calKey", calKey)
                        put("title", title.ifEmpty { location })
                        put("time", timeStr)
                        put("place", location)
                        put("calendarName", calName)
                        put("allDay", allDay)
                    }
                    arr.put(item)
                }
            }
            root.put("ok", true)
            root.put("events", arr)
        } catch (e: Exception) {
            root.put("ok", false)
            root.put("error", e.message ?: "CALENDAR_QUERY_ERROR")
            root.put("events", arr)
        }
        return root.toString()
    }

    private fun fetchDeviceCalendarEventsAndNotify(daysAhead: Int, excludeHolidays: Boolean) {
        Thread {
            val jsonStr = readDeviceCalendarEventsJson(daysAhead, excludeHolidays)
            val safeJson = JSONObject.quote(jsonStr)
            webView.post {
                if (!isFinishing && !isDestroyed && isTrustedOriginUrl(webView.url)) {
                    webView.evaluateJavascript(
                        "if(window.onNativeCalendarEvents){window.onNativeCalendarEvents($safeJson);}",
                        null
                    )
                }
            }
        }.start()
    }

    private fun getReadableFolderLabel(uriStr: String): String {
        if (uriStr.isBlank()) return ""
        return try {
            val decoded = Uri.decode(uriStr)
            decoded.substringAfterLast("primary:", decoded.substringAfterLast("/"))
        } catch (_: Exception) {
            "지정된 폴더"
        }
    }

    private fun writeBytesToPickedFolder(filename: String, mimeType: String, bytes: ByteArray): Boolean {
        val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val uriStr = prefs.getString(KEY_FOLDER_URI, "") ?: ""
        if (uriStr.isBlank()) return false

        return try {
            val treeUri = Uri.parse(uriStr)
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val fileUri = DocumentsContract.createDocument(contentResolver, parentUri, mimeType, filename)
            if (fileUri != null) {
                contentResolver.openOutputStream(fileUri)?.use { out ->
                    out.write(bytes)
                }
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQ_SPEECH && resultCode == Activity.RESULT_OK) {
            val results = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = results?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                val safeText = JSONObject.quote(spoken)
                val safeTarget = JSONObject.quote(pendingSpeechTarget)
                webView.post {
                    webView.evaluateJavascript(
                        "if(window.onNativeSpeechResult){window.onNativeSpeechResult($safeText, $safeTarget);}",
                        null
                    )
                }
            }
            return
        }

        if (requestCode == REQ_PICK_FOLDER && resultCode == Activity.RESULT_OK) {
            val treeUri = data?.data
            if (treeUri != null) {
                try {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(treeUri, flags)
                } catch (_: Exception) {
                }
                val uriStr = treeUri.toString()
                getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_FOLDER_URI, uriStr)
                    .apply()
                val label = JSONObject.quote(getReadableFolderLabel(uriStr))
                webView.post {
                    webView.evaluateJavascript(
                        "if(window.onLocalFolderSelected){window.onLocalFolderSelected($label);}",
                        null
                    )
                }
            }
            return
        }

        if (requestCode == REQ_FILE_CHOOSER) {
            val result = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            fileUploadCallback?.onReceiveValue(result)
            fileUploadCallback = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        if (btReceiverRegistered) {
            try {
                unregisterReceiver(bluetoothConnectReceiver)
            } catch (_: Exception) {
            }
            btReceiverRegistered = false
        }
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun captureSnapPhoto() {
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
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
        fun vibrate(ms: Long) {
            val duration = ms.coerceIn(1L, 500L)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator.vibrate(
                        VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    v.vibrate(
                        VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun speak(text: String) {
            if (text.isBlank()) return
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "drive_ai_tts")
            }
        }

        @JavascriptInterface
        fun startSpeech(target: String) {
            pendingSpeechTarget = target.ifBlank { "memo" }
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                try {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "천천히 말씀해 주세요")
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 5000L)
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_SPEECH)
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "이 기기에서 음성 인식을 실행할 수 없습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun pickLocalFolder() {
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        )
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_PICK_FOLDER)
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "폴더 선택창을 열 수 없습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun getLocalFolderName(): String {
            val uriStr = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_FOLDER_URI, "") ?: ""
            return getReadableFolderLabel(uriStr)
        }

        @JavascriptInterface
        fun saveTextToLocalFolder(filename: String, content: String, mimeType: String): Boolean {
            val safeName = filename.ifBlank { "my_drive_record.txt" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val safeMime = mimeType.ifBlank { "text/plain" }
            return writeBytesToPickedFolder(safeName, safeMime, content.toByteArray(Charsets.UTF_8))
        }

        @JavascriptInterface
        fun saveBase64ImageToLocalFolder(filename: String, base64Data: String): Boolean {
            if (base64Data.isBlank()) return false
            val safeName = filename.ifBlank { "snap_${System.currentTimeMillis()}.jpg" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            return try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                writeBytesToPickedFolder(safeName, "image/jpeg", bytes)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun saveFile(filename: String, content: String, mimeType: String) {
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                try {
                    val safeName = filename.ifBlank { "my_drive_backup.json" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val safeMime = mimeType.ifBlank { "application/json" }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, safeMime)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            values
                        )
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(content.toByteArray(Charsets.UTF_8))
                            }
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        )
                        if (!dir.exists()) dir.mkdirs()
                        FileOutputStream(File(dir, safeName)).use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                        }
                    }
                    Toast.makeText(
                        this@MainActivity,
                        "다운로드 폴더에 저장 완료: $safeName",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "파일 저장 실패: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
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
            naviName: String
        ) {
            getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean("bt_auto", btAuto)
                .putBoolean("voice_auto", voiceAuto)
                .putString("bt_keyword", btKeyword)
                .putString("next_title", nextTitle)
                .putString("next_place", nextPlace)
                .putString("navi_name", naviName)
                .apply()
        }

        @JavascriptInterface
        fun hasCalendarPermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.READ_CALENDAR
            ) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun syncDeviceCalendar(daysAhead: Int, excludeHolidays: Boolean, requestIfNeeded: Boolean) {
            val safeDays = daysAhead.coerceIn(1, 60)
            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_CALENDAR)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    fetchDeviceCalendarEventsAndNotify(safeDays, excludeHolidays)
                } else if (requestIfNeeded) {
                    pendingCalendarSyncDays = safeDays
                    pendingCalendarExcludeHolidays = excludeHolidays
                    calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR)
                }
            }
        }

        @JavascriptInterface
        fun testBluetoothAlert() {
            val prefs = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val title = prefs.getString("next_title", "") ?: ""
            val place = prefs.getString("next_place", "") ?: ""
            val naviName = prefs.getString("navi_name", "네이버 길찾기") ?: "네이버 길찾기"

            runOnUiThread {
                if (!isTrustedOriginUrl(webView.url)) return@runOnUiThread
                showBluetoothNotification(title, place, naviName, "")
                Toast.makeText(
                    this@MainActivity,
                    "차량 블루투스 테스트 알림을 보냈습니다.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

