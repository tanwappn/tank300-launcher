package com.tank300.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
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
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.view.KeyEvent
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MediaListenerService : NotificationListenerService() {
    companion object {
        @Volatile
        var instance: MediaListenerService? = null

        @Volatile
        var onUpdateCallback: (() -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        onUpdateCallback?.invoke()
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == "com.google.android.apps.maps" || pkg == "com.waze" || sbn.isOngoing) {
            onUpdateCallback?.invoke()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == "com.google.android.apps.maps" || pkg == "com.waze" || sbn.isOngoing) {
            onUpdateCallback?.invoke()
        }
    }
}

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconCache = mutableMapOf<String, String>()
    private var lastLocation: Location? = null
    private var lastBearing: Float = 0f

    private val syncRunnable = object : Runnable {
        override fun run() {
            pushMediaUpdate()
            pushNavigationUpdate()
            mainHandler.postDelayed(this, 2000)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        webView.setBackgroundColor(0xFF0A0F18.toInt())
        setContentView(webView)
        enableImmersiveFullscreen()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                loadInstalledAppsAsync()
                pushMediaUpdate()
                pushNavigationUpdate()
                pushLastKnownLocation()
            }
        }

        webView.addJavascriptInterface(TankJsBridge(), "TankAndroid")
        webView.loadUrl("file:///android_asset/tank300_launcher.html")

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        requestLocationUpdates()

        MediaListenerService.onUpdateCallback = {
            mainHandler.post {
                pushMediaUpdate()
                pushNavigationUpdate()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        requestLocationUpdates()
        pushMediaUpdate()
        pushNavigationUpdate()
        mainHandler.removeCallbacks(syncRunnable)
        mainHandler.post(syncRunnable)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(syncRunnable)
    }

    override fun onDestroy() {
        MediaListenerService.onUpdateCallback = null
        mainHandler.removeCallbacks(syncRunnable)
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    private fun requestLocationUpdates() {
        val fineGranted = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                1001
            )
            return
        }
        try {
            locationManager.removeUpdates(this)
            val providers = mutableListOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                providers.add(0, LocationManager.FUSED_PROVIDER)
            }
            for (provider in providers) {
                try {
                    if (locationManager.isProviderEnabled(provider)) {
                        locationManager.requestLocationUpdates(provider, 1000L, 0f, this)
                    }
                } catch (_: Exception) {}
            }
            pushLastKnownLocation()
        } catch (_: Exception) {}
    }

    private fun pushLastKnownLocation() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val providers = mutableListOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                providers.add(0, LocationManager.FUSED_PROVIDER)
            }
            var bestLoc: Location? = null
            for (provider in providers) {
                try {
                    val l = locationManager.getLastKnownLocation(provider)
                    if (l != null && (bestLoc == null || l.time > bestLoc.time)) {
                        bestLoc = l
                    }
                } catch (_: Exception) {}
            }
            if (bestLoc != null) {
                onLocationChanged(bestLoc)
            }
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            requestLocationUpdates()
        }
    }

    override fun onLocationChanged(location: Location) {
        // 1) Try native GPS speed first
        var speedKmh = if (location.hasSpeed() && location.speed >= 0f) {
            location.speed * 3.6f
        } else {
            0f
        }

        // 2) Fallback: calculate speed from distance / time delta (for car boxes that omit speed field)
        val prev = lastLocation
        if (prev != null) {
            val dtSec = (location.time - prev.time) / 1000.0
            if (dtSec in 0.4..12.0) {
                val distM = prev.distanceTo(location)
                if (speedKmh < 1f && distM > 1.8f) {
                    val calcKmh = (distM / dtSec * 3.6).toFloat()
                    if (calcKmh in 2f..220f) {
                        speedKmh = calcKmh
                    }
                }
                if (location.hasBearing() && location.bearing != 0f) {
                    lastBearing = location.bearing
                } else if (distM > 3.0f) {
                    lastBearing = (prev.bearingTo(location) + 360f) % 360f
                }
            }
        } else if (location.hasBearing()) {
            lastBearing = location.bearing
        }

        if (speedKmh < 1.5f) speedKmh = 0f
        lastLocation = location

        val js = "if(window.onAndroidGpsUpdate){window.onAndroidGpsUpdate(${location.latitude},${location.longitude},$speedKmh,$lastBearing);}"
        mainHandler.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun getAppIconBase64(pkg: String, sizePx: Int = 96): String {
        if (pkg.isEmpty()) return ""
        iconCache[pkg]?.let { return it }
        return try {
            val drawable = packageManager.getApplicationIcon(pkg)
            val b64 = drawableToBase64(drawable, sizePx)
            iconCache[pkg] = b64
            b64
        } catch (_: Exception) {
            ""
        }
    }

    private fun drawableToBase64(drawable: Drawable, sizePx: Int): String {
        return try {
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
            } else {
                val b = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(b)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                b
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }

    private fun loadInstalledAppsAsync() {
        Thread {
            try {
                val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = packageManager.queryIntentActivities(intent, 0)
                val arr = JSONArray()
                val seen = mutableSetOf<String>()

                for (info in resolved) {
                    val pkg = info.activityInfo.packageName
                    if (pkg == packageName || !seen.add(pkg)) continue
                    val name = info.loadLabel(packageManager)?.toString() ?: pkg
                    val icon = getAppIconBase64(pkg, 96)
                    val obj = JSONObject().apply {
                        put("name", name)
                        put("pkg", pkg)
                        put("icon", icon)
                    }
                    arr.put(obj)
                }

                val safeJson = arr.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                mainHandler.post {
                    webView.evaluateJavascript("if(window.onAndroidAppsLoaded){window.onAndroidAppsLoaded($safeJson);}", null)
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun pushMediaUpdate() {
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val listenerComp = ComponentName(this, MediaListenerService::class.java)
            val controllers = msm.getActiveSessions(listenerComp)

            val activeCtrl = controllers.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            } ?: controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PAUSED &&
                !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrEmpty()
            }

            val obj = JSONObject()
            if (activeCtrl != null) {
                val meta = activeCtrl.metadata
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?: ""
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: ""
                val pkg = activeCtrl.packageName ?: ""
                val appLabel = try {
                    val ai = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(ai).toString()
                } catch (_: Exception) { "" }

                val isPlaying = activeCtrl.playbackState?.state == PlaybackState.STATE_PLAYING
                if (title.isNotEmpty()) {
                    obj.put("active", true)
                    obj.put("playing", isPlaying)
                    obj.put("title", title)
                    obj.put("artist", artist)
                    obj.put("app", appLabel)
                    obj.put("pkg", pkg)
                    obj.put("icon", getAppIconBase64(pkg, 96))
                } else {
                    obj.put("active", false)
                }
            } else {
                obj.put("active", false)
            }

            val safeJson = obj.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            webView.evaluateJavascript("if(window.onAndroidMediaUpdate){window.onAndroidMediaUpdate($safeJson);}", null)
        } catch (_: SecurityException) {
            // Notification listener permission not yet granted
        } catch (_: Exception) {}
    }

    private fun pushNavigationUpdate() {
        try {
            val listener = MediaListenerService.instance
            val obj = JSONObject()

            val navSbn = listener?.activeNotifications?.firstOrNull { sbn ->
                val isNavApp = sbn.packageName == "com.google.android.apps.maps" || sbn.packageName == "com.waze"
                val isNavState = sbn.isOngoing || sbn.notification.category == Notification.CATEGORY_NAVIGATION
                isNavApp && isNavState
            }

            if (navSbn != null) {
                val extras = navSbn.notification.extras
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
                val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
                val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
                val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""

                var navIconB64 = ""
                try {
                    val largeIcon = navSbn.notification.getLargeIcon()
                    if (largeIcon != null) {
                        val drawable = largeIcon.loadDrawable(this)
                        if (drawable != null) {
                            navIconB64 = drawableToBase64(drawable, 72)
                        }
                    }
                } catch (_: Exception) {}

                if (title.isNotEmpty() || text.isNotEmpty() || bigText.isNotEmpty()) {
                    obj.put("active", true)
                    obj.put("pkg", navSbn.packageName)
                    obj.put("title", if (title.isNotEmpty()) title else (if (bigText.isNotEmpty()) bigText else text))
                    obj.put("text", if (title.isNotEmpty()) (if (bigText.isNotEmpty()) bigText else text) else "")
                    obj.put("subText", subText)
                    obj.put("icon", navIconB64)
                } else {
                    obj.put("active", false)
                }
            } else {
                obj.put("active", false)
            }

            val safeJson = obj.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            webView.evaluateJavascript("if(window.onAndroidNavUpdate){window.onAndroidNavUpdate($safeJson);}", null)
        } catch (_: Exception) {}
    }

    inner class TankJsBridge {
        @JavascriptInterface
        fun requestInitialData() {
            mainHandler.post {
                loadInstalledAppsAsync()
                pushMediaUpdate()
                pushNavigationUpdate()
                pushLastKnownLocation()
            }
        }

        @JavascriptInterface
        fun launchApp(pkg: String) {
            mainHandler.post {
                try {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        startActivity(intent)
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun launchSplitScreen(leftPkg: String, rightPkg: String) {
            mainHandler.post {
                try {
                    val leftIntent = packageManager.getLaunchIntentForPackage(leftPkg)
                    val rightIntent = packageManager.getLaunchIntentForPackage(rightPkg)
                    if (leftIntent != null && rightIntent != null) {
                        leftIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(leftIntent)
                        mainHandler.postDelayed({
                            try {
                                rightIntent.addFlags(
                                    Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                                )
                                val opts = ActivityOptions.makeBasic()
                                startActivity(rightIntent, opts.toBundle())
                            } catch (_: Exception) {}
                        }, 450)
                    }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun mediaControl(action: String) {
            mainHandler.post {
                try {
                    val keyCode = when (action) {
                        "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        else -> return@post
                    }
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                    mainHandler.postDelayed({ pushMediaUpdate() }, 350)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            mainHandler.post {
                try {
                    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openLocationSettings() {
            mainHandler.post {
                try {
                    val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun searchInMaps(query: String) {
            mainHandler.post {
                try {
                    val encoded = android.net.Uri.encode(query)
                    val uri = android.net.Uri.parse("geo:0,0?q=$encoded")
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage("com.google.android.apps.maps")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (intent.resolveActivity(packageManager) != null) {
                        startActivity(intent)
                    } else {
                        startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                } catch (_: Exception) {}
            }
        }
    }
}