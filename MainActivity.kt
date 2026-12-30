package com.tank300.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastLocation: Location? = null
    private var lastBearing: Float = 0f

    private var obdThread: Thread? = null
    private var obdSocket: BluetoothSocket? = null
    @Volatile private var obdRunning = false

    companion object {
        private const val REQ_LOCATION = 1001
        private const val REQ_BLUETOOTH = 1002
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        @Volatile var instance: MainActivity? = null
        @Volatile var lastNavJson: String = "{\"active\":false}"
    }

    private val syncRunnable = object : Runnable {
        override fun run() {
            pushMediaUpdate()
            pushNavUpdate(lastNavJson)
            mainHandler.postDelayed(this, 1800L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this

        webView = WebView(this)
        setContentView(webView)
        enableImmersiveMode()

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pushInstalledApps()
                pushMediaUpdate()
                pushNavUpdate(lastNavJson)
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/tank300_launcher.html")

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        ensureLocationPermissionAndStart()

        mainHandler.postDelayed(syncRunnable, 1500L)
    }

    override fun onResume() {
        super.onResume()
        instance = this
        enableImmersiveMode()
        ensureLocationPermissionAndStart()
        pushMediaUpdate()
        pushNavUpdate(lastNavJson)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let { controller ->
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(syncRunnable)
        disconnectObdInternal()
        try { locationManager.removeUpdates(this) } catch (_: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            if (::webView.isInitialized) webView.evaluateJavascript(script, null)
        }
    }

    private fun ensureLocationPermissionAndStart() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
            return
        }
        startLocationUpdates()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) startLocationUpdates()
        if (requestCode == REQ_BLUETOOTH && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) connectObdInternal()
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        try {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                if (locationManager.allProviders.contains(provider)) {
                    try { locationManager.requestLocationUpdates(provider, 500L, 0.5f, this, Looper.getMainLooper()) } catch (_: Exception) {}
                    try { locationManager.getLastKnownLocation(provider)?.let { onLocationChanged(it) } } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        var speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
        val prev = lastLocation
        if (prev != null) {
            val dtSec = (location.time - prev.time) / 1000.0
            if (dtSec in 0.25..8.0) {
                val distM = prev.distanceTo(location)
                if (speedKmh < 1f && distM > 1.2f) {
                    val calcKmh = (distM / dtSec * 3.6).toFloat()
                    if (calcKmh in 2f..220f) speedKmh = calcKmh
                }
                if (location.hasBearing() && location.bearing != 0f) lastBearing = location.bearing
                else if (distM > 2.5f) lastBearing = (prev.bearingTo(location) + 360f) % 360f
            }
        } else if (location.hasBearing() && location.bearing != 0f) {
            lastBearing = location.bearing
        }

        if (speedKmh < 1.0f) speedKmh = 0f
        lastLocation = location

        val json = JSONObject().apply {
            put("lat", location.latitude)
            put("lng", location.longitude)
            put("speedKmh", speedKmh)
            put("bearing", lastBearing)
        }
        evalJs("window.onLocationUpdate && window.onLocationUpdate($json);")
    }

    private fun pushInstalledApps() {
        Thread {
            try {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
                val resolveInfos = pm.queryIntentActivities(intent, 0)
                val arr = JSONArray()
                val seen = HashSet<String>()
                for (ri in resolveInfos) {
                    val pkg = ri.activityInfo.packageName ?: continue
                    if (pkg == packageName || !seen.add(pkg)) continue
                    val label = ri.loadLabel(pm)?.toString() ?: pkg
                    arr.put(JSONObject().apply {
                        put("pkg", pkg); put("label", label); put("icon", drawableToBase64(ri.loadIcon(pm), 96))
                    })
                }
                evalJs("window.onAppsLoaded && window.onAppsLoaded($arr);")
            } catch (_: Exception) {}
        }.start()
    }

    private fun pushMediaUpdate() {
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val cn = ComponentName(this, MediaListenerService::class.java)
            val controllers = try { msm.getActiveSessions(cn) } catch (_: Exception) { emptyList() }
            val active = controllers.firstOrNull {
                val s = it.playbackState?.state
                s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
            } ?: controllers.firstOrNull()

            if (active == null) { evalJs("window.onMediaUpdate && window.onMediaUpdate({\"active\":false});"); return }
            val meta = active.metadata
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
            val pkg = active.packageName ?: ""
            if (title.isBlank() && artist.isBlank()) { evalJs("window.onMediaUpdate && window.onMediaUpdate({\"active\":false});"); return }

            val coverBmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            val obj = JSONObject().apply {
                put("active", true); put("pkg", pkg); put("title", title); put("artist", artist)
                put("icon", try { drawableToBase64(packageManager.getApplicationIcon(pkg), 72) } catch (_: Exception) { "" })
                put("cover", if (coverBmp != null) bitmapToBase64(coverBmp, 240) else "")
            }
            evalJs("window.onMediaUpdate && window.onMediaUpdate($obj);")
        } catch (_: Exception) {}
    }

    fun pushNavUpdate(jsonStr: String) {
        lastNavJson = jsonStr
        evalJs("window.onNavUpdate && window.onNavUpdate($jsonStr);")
    }

    private fun pushObdJson(json: JSONObject) {
        evalJs("window.onObdUpdate && window.onObdUpdate($json);")
    }

    @SuppressLint("MissingPermission")
    private fun connectObdInternal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), REQ_BLUETOOTH)
            return
        }
        if (obdRunning) return
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            pushObdJson(JSONObject().apply { put("connected", false); put("message", "กรุณาเปิด Bluetooth ก่อน") })
            return
        }
        val paired: Set<BluetoothDevice> = adapter.bondedDevices ?: emptySet()
        val device = paired.firstOrNull {
            val n = (it.name ?: "").uppercase()
            n.contains("OBD") || n.contains("ELM") || n.contains("VLINK") || n.contains("CAR")
        } ?: paired.firstOrNull()

        if (device == null) {
            pushObdJson(JSONObject().apply { put("connected", false); put("message", "ไม่พบอุปกรณ์ OBD2 ที่จับคู่ไว้") })
            return
        }

        obdRunning = true
        pushObdJson(JSONObject().apply { put("connected", false); put("message", "กำลังเชื่อมต่อ ${device.name}...") })

        obdThread = Thread {
            try {
                val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
                adapter.cancelDiscovery()
                sock.connect()
                obdSocket = sock
                val ins = sock.inputStream
                val outs = sock.outputStream

                sendObdCmd(ins, outs, "ATZ"); Thread.sleep(600)
                sendObdCmd(ins, outs, "ATE0")
                sendObdCmd(ins, outs, "ATL0")
                sendObdCmd(ins, outs, "ATSP0")

                pushObdJson(JSONObject().apply { put("connected", true); put("device", device.name ?: "OBD2") })

                var mafSupported = true
                var mafFailCount = 0

                while (obdRunning && sock.isConnected) {
                    val speedKmh = parseObdOneByte(sendObdCmd(ins, outs, "010D"), "410D") ?: -1
                    var mafGps = 0.0

                    if (mafSupported) {
                        val mafPair = parseObdTwoBytes(sendObdCmd(ins, outs, "0110"), "4110")
                        if (mafPair != null) {
                            mafGps = ((mafPair.first * 256) + mafPair.second) / 100.0
                            mafFailCount = 0
                        } else {
                            mafFailCount++
                            if (mafFailCount >= 3) mafSupported = false
                        }
                    }

                    // Fallback: คำนวณ MAF แบบ Speed-Density สำหรับเครื่อง 2.4T Diesel เมื่อกล่อง ECU ไม่ส่ง 0110
                    if (mafGps <= 0.1 && speedKmh > 0) {
                        val rpmPair = parseObdTwoBytes(sendObdCmd(ins, outs, "010C"), "410C")
                        val mapKpa = parseObdOneByte(sendObdCmd(ins, outs, "010B"), "410B")
                        val iatC = (parseObdOneByte(sendObdCmd(ins, outs, "010F"), "410F") ?: 75) - 40
                        if (rpmPair != null && mapKpa != null) {
                            val rpm = ((rpmPair.first * 256) + rpmPair.second) / 4.0
                            val imap = rpm * mapKpa / (iatC + 273.15)
                            // เครื่องยนต์ 2.4L (2.37L), VE ประมาณ 0.85
                            mafGps = (imap / 120.0) * 0.85 * 2.37 * (28.97 / 8.314)
                        }
                    }

                    val obj = JSONObject().apply {
                        put("connected", true)
                        put("device", device.name ?: "OBD2")
                        if (speedKmh >= 0) put("speedKmh", speedKmh)
                        if (mafGps > 0.1 && speedKmh > 0) {
                            val litersPerHour = (mafGps / (14.5 * 832.0)) * 3600.0
                            if (litersPerHour > 0.05) {
                                put("kmPerL", (speedKmh / litersPerHour).coerceIn(0.0, 50.0))
                            }
                        }
                    }
                    pushObdJson(obj)
                    Thread.sleep(350)
                }
            } catch (_: Exception) {
                pushObdJson(JSONObject().apply { put("connected", false); put("message", "การเชื่อมต่อหลุด หรืออุปกรณ์ไม่ตอบสนอง") })
            } finally {
                disconnectObdInternal()
            }
        }
        obdThread?.start()
    }

    private fun disconnectObdInternal() {
        obdRunning = false
        try { obdSocket?.close() } catch (_: Exception) {}
        obdSocket = null
        pushObdJson(JSONObject().apply { put("connected", false); put("message", "ตัดการเชื่อมต่อแล้ว") })
    }

    private fun sendObdCmd(ins: InputStream, outs: OutputStream, cmd: String): String {
        outs.write((cmd + "\r").toByteArray()); outs.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + 600L
        while (System.currentTimeMillis() < deadline) {
            if (ins.available() > 0) {
                val c = ins.read().toChar()
                if (c == '>') break
                sb.append(c)
            } else Thread.sleep(10)
        }
        return sb.toString().replace("\\s+".toRegex(), "").uppercase()
    }

    private fun parseObdOneByte(raw: String, prefix: String): Int? {
        val idx = raw.indexOf(prefix)
        if (idx < 0 || idx + prefix.length + 2 > raw.length) return null
        return raw.substring(idx + prefix.length, idx + prefix.length + 2).toIntOrNull(16)
    }

    private fun parseObdTwoBytes(raw: String, prefix: String): Pair<Int, Int>? {
        val idx = raw.indexOf(prefix)
        if (idx < 0 || idx + prefix.length + 4 > raw.length) return null
        val a = raw.substring(idx + prefix.length, idx + prefix.length + 2).toIntOrNull(16) ?: return null
        val b = raw.substring(idx + prefix.length + 2, idx + prefix.length + 4).toIntOrNull(16) ?: return null
        return Pair(a, b)
    }

    private fun drawableToBase64(drawable: Drawable, maxSize: Int): String {
        val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) drawable.bitmap
        else Bitmap.createBitmap(drawable.intrinsicWidth.coerceAtLeast(1), drawable.intrinsicHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
            val canvas = Canvas(it); drawable.setBounds(0, 0, canvas.width, canvas.height); drawable.draw(canvas)
        }
        return bitmapToBase64(bmp, maxSize)
    }

    private fun bitmapToBase64(bmp: Bitmap, maxSize: Int): String {
        val scale = minOf(1f, maxSize.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
        val target = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true) else bmp
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.PNG, 90, out)
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    inner class AndroidBridge {
        @JavascriptInterface fun launchApp(pkg: String) {
            mainHandler.post { try { packageManager.getLaunchIntentForPackage(pkg)?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(this) } } catch (_: Exception) {} }
        }
        @JavascriptInterface fun openNotificationAccess() {
            mainHandler.post { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) } catch (_: Exception) {} }
        }
        @JavascriptInterface fun connectObd() { mainHandler.post { connectObdInternal() } }
        @JavascriptInterface fun disconnectObd() { mainHandler.post { disconnectObdInternal() } }
        @JavascriptInterface fun searchMaps(query: String) {
            mainHandler.post {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query))).apply { setPackage("com.google.android.apps.maps"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
                catch (_: Exception) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=" + Uri.encode(query))).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) } catch (_: Exception) {}
                }
            }
        }
    }
}

class MediaListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName == "com.google.android.apps.maps") {
            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
            if (title.isNotEmpty() || text.isNotEmpty()) {
                val obj = JSONObject().apply {
                    put("active", true); put("title", title)
                    put("text", listOf(text, subText).filter { it.isNotBlank() }.joinToString(" • "))
                }
                MainActivity.instance?.pushNavUpdate(obj.toString())
            }
        }
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == "com.google.android.apps.maps") MainActivity.instance?.pushNavUpdate("{\"active\":false}")
    }
}
