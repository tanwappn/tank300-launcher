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

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastLocation: Location? = null
    private var lastBearing: Float = 0f

    companion object {
        private const val REQ_LOCATION = 1001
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        enableImmersiveMode()
        evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged($isInMultiWindowMode);")
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        enableImmersiveMode()
        mainHandler.postDelayed({ enableImmersiveMode() }, 250L)
        evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged($isInMultiWindowMode);")
    }

    override fun onResume() {
        super.onResume()
        instance = this
        enableImmersiveMode()
        ensureLocationPermissionAndStart()
        pushMediaUpdate()
        pushNavUpdate(lastNavJson)
        evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged($isInMultiWindowMode);")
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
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
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        try {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                if (locationManager.allProviders.contains(provider)) {
                    try { locationManager.requestLocationUpdates(provider, 250L, 0.0f, this, Looper.getMainLooper()) } catch (_: Exception) {}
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
            put("accuracy", if (location.hasAccuracy()) location.accuracy.toDouble() else -1.0)
            put("provider", location.provider ?: "unknown")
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

    private fun getActiveMediaController(): MediaController? {
        return try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val cn = ComponentName(this, MediaListenerService::class.java)
            val controllers = msm.getActiveSessions(cn)
            controllers.firstOrNull {
                val s = it.playbackState?.state
                s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
            } ?: controllers.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun pushMediaUpdate() {
        try {
            val active = getActiveMediaController()
            if (active == null) { evalJs("window.onMediaUpdate && window.onMediaUpdate({\"active\":false});"); return }
            val meta = active.metadata
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
            val pkg = active.packageName ?: ""
            val isPlaying = active.playbackState?.state == PlaybackState.STATE_PLAYING
            if (title.isBlank() && artist.isBlank()) { evalJs("window.onMediaUpdate && window.onMediaUpdate({\"active\":false});"); return }

            val coverBmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            val obj = JSONObject().apply {
                put("active", true); put("pkg", pkg); put("title", title); put("artist", artist)
                put("isPlaying", isPlaying)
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
        @JavascriptInterface fun uninstallApp(pkg: String) {
            mainHandler.post {
                try {
                    val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun openSplitScreen() {
            openSplitScreenWith("__home__", "com.google.android.youtube")
        }
        @JavascriptInterface fun exitSplitScreen() {
            mainHandler.post {
                try {
                    val intent = Intent(this@MainActivity, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(intent)
                    enableImmersiveMode()
                    evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged(false);")
                } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun openSplitScreenWith(leftPkg: String, rightPkg: String) {
            mainHandler.post {
                try {
                    val dm = resources.displayMetrics
                    val screenW = dm.widthPixels
                    val screenH = dm.heightPixels
                    val splitX = (screenW * 0.45f).toInt()
                    val leftBounds = android.graphics.Rect(0, 0, splitX, screenH)
                    val rightBounds = android.graphics.Rect(splitX, 0, screenW, screenH)

                    val leftOpts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        android.app.ActivityOptions.makeBasic().setLaunchBounds(leftBounds).toBundle()
                    } else null
                    val rightOpts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        android.app.ActivityOptions.makeBasic().setLaunchBounds(rightBounds).toBundle()
                    } else null

                    val launchIntent = { pkg: String ->
                        if (pkg == "__home__") {
                            Intent(this@MainActivity, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                        } else {
                            packageManager.getLaunchIntentForPackage(pkg)?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                            }
                        }
                    }

                    val iLeft = launchIntent(leftPkg)
                    val iRight = launchIntent(rightPkg)

                    if (leftPkg == "__home__" && iRight != null) {
                        startActivity(iRight, rightOpts)
                        mainHandler.postDelayed({
                            iLeft?.let { startActivity(it, leftOpts) }
                            enableImmersiveMode()
                            evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged(true);")
                        }, 220L)
                    } else if (rightPkg == "__home__" && iLeft != null) {
                        startActivity(iLeft, leftOpts)
                        mainHandler.postDelayed({
                            iRight?.let { startActivity(it, rightOpts) }
                            enableImmersiveMode()
                            evalJs("window.onMultiWindowChanged && window.onMultiWindowChanged(true);")
                        }, 220L)
                    } else if (iLeft != null && iRight != null) {
                        startActivity(iLeft, leftOpts)
                        mainHandler.postDelayed({ startActivity(iRight, rightOpts) }, 380L)
                    } else if (iRight != null) {
                        iRight.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        startActivity(iRight)
                    } else if (iLeft != null) {
                        iLeft.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        startActivity(iLeft)
                    }
                } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun goCarHome() {
            mainHandler.post {
                try {
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(homeIntent)
                } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun openNotificationAccess() {
            mainHandler.post { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) } catch (_: Exception) {} }
        }
        @JavascriptInterface fun mediaPrev() {
            mainHandler.post { getActiveMediaController()?.transportControls?.skipToPrevious() }
        }
        @JavascriptInterface fun mediaPlayPause() {
            mainHandler.post {
                val c = getActiveMediaController() ?: return@post
                if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause()
                else c.transportControls.play()
                mainHandler.postDelayed({ pushMediaUpdate() }, 250L)
            }
        }
        @JavascriptInterface fun mediaNext() {
            mainHandler.post { getActiveMediaController()?.transportControls?.skipToNext() }
        }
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