package com.tank300.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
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

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastLocation: Location? = null
    private var lastBearing: Float = 0f

    companion object {
        private const val REQ_LOCATION = 1001
        @Volatile
        var instance: MainActivity? = null
        @Volatile
        var lastNavJson: String = "{\"active\":false}"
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
        ensureLocationPermissionAndStart()
        pushMediaUpdate()
        pushNavUpdate(lastNavJson)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(syncRunnable)
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun ensureLocationPermissionAndStart() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
            return
        }
        startLocationUpdates()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            startLocationUpdates()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val providers = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            providers.add(LocationManager.FUSED_PROVIDER)
        }
        providers.add(LocationManager.GPS_PROVIDER)
        providers.add(LocationManager.NETWORK_PROVIDER)
        providers.add(LocationManager.PASSIVE_PROVIDER)

        for (provider in providers) {
            try {
                if (locationManager.isProviderEnabled(provider)) {
                    locationManager.requestLocationUpdates(provider, 350L, 0f, this)
                    locationManager.getLastKnownLocation(provider)?.let { loc ->
                        if (lastLocation == null) onLocationChanged(loc)
                    }
                }
            } catch (_: Exception) {}
        }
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
                    if (calcKmh in 2f..220f) {
                        speedKmh = calcKmh
                    }
                }
                if (location.hasBearing() && location.bearing != 0f) {
                    lastBearing = location.bearing
                } else if (distM > 2.5f) {
                    lastBearing = (prev.bearingTo(location) + 360f) % 360f
                }
            }
        } else if (location.hasBearing() && location.bearing != 0f) {
            lastBearing = location.bearing
        }

        if (speedKmh < 1.0f) speedKmh = 0f
        lastLocation = location

        val json = JSONObject().apply {
            put("lat", location.latitude)
            put("lng", location.longitude)
            put("speedKmh", speedKmh.toDouble())
            put("bearing", lastBearing.toDouble())
        }.toString()

        evalJs("window.onLocationUpdate && window.onLocationUpdate($json);")
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun pushInstalledApps() {
        Thread {
            try {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .sortedBy { it.loadLabel(pm).toString().lowercase() }

                val arr = JSONArray()
                for (ri in resolved) {
                    val pkg = ri.activityInfo.packageName
                    val label = ri.loadLabel(pm).toString()
                    val obj = JSONObject().apply {
                        put("pkg", pkg)
                        put("label", label)
                        put("icon", getAppIconBase64(pkg, 96))
                    }
                    arr.put(obj)
                }
                evalJs("window.onAppsLoaded && window.onAppsLoaded(${arr});")
            } catch (_: Exception) {}
        }.start()
    }

    private fun pushMediaUpdate() {
        val obj = JSONObject()
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(this, MediaListenerService::class.java)
            val controllers: List<MediaController> = msm.getActiveSessions(comp)
            val activeCtrl = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull()

            if (activeCtrl != null) {
                val meta = activeCtrl.metadata
                val pkg = activeCtrl.packageName ?: ""
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?: ""
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_AUTHOR)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: ""
                val appLabel = try {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) { pkg }

                val isPlaying = activeCtrl.playbackState?.state == PlaybackState.STATE_PLAYING
                if (title.isNotEmpty()) {
                    var coverB64 = ""
                    try {
                        val artBmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                        if (artBmp != null) {
                            val scaled = Bitmap.createScaledBitmap(artBmp, 240, 135, true)
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
                            coverB64 = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        }
                    } catch (_: Exception) {}

                    obj.put("active", true)
                    obj.put("playing", isPlaying)
                    obj.put("title", title)
                    obj.put("artist", artist)
                    obj.put("app", appLabel)
                    obj.put("pkg", pkg)
                    obj.put("icon", getAppIconBase64(pkg, 96))
                    obj.put("cover", coverB64)
                } else {
                    obj.put("active", false)
                }
            } else {
                obj.put("active", false)
            }
        } catch (_: Exception) {
            obj.put("active", false)
        }
        evalJs("window.onMediaUpdate && window.onMediaUpdate($obj);")
    }

    fun pushNavUpdate(json: String) {
        lastNavJson = json
        evalJs("window.onNavUpdate && window.onNavUpdate($json);")
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {}
        }
    }

    private fun getAppIconBase64(pkg: String, sizePx: Int): String {
        return try {
            val drawable = packageManager.getApplicationIcon(pkg)
            val bmp = drawableToBitmap(drawable, sizePx)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 85, out)
            "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
        }
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun launchApp(pkg: String) {
            mainHandler.post {
                try {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openNotificationAccess() {
            mainHandler.post {
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun searchMaps(query: String) {
            mainHandler.post {
                try {
                    val uri = Uri.parse("geo:0,0?q=" + Uri.encode(query))
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage("com.google.android.apps.maps")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        val fallback = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.google.com/maps/search/?api=1&query=" + Uri.encode(query))
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        startActivity(fallback)
                    } catch (_: Exception) {}
                }
            }
        }
    }
}

class MediaListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == "com.google.android.apps.maps") {
            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
            if (title.isNotEmpty() || text.isNotEmpty()) {
                val obj = JSONObject().apply {
                    put("active", true)
                    put("title", title)
                    put("text", listOf(text, subText).filter { it.isNotBlank() }.joinToString(" • "))
                }
                MainActivity.instance?.pushNavUpdate(obj.toString())
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == "com.google.android.apps.maps") {
            MainActivity.instance?.pushNavUpdate("{\"active\":false}")
        }
    }
}