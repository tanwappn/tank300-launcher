package com.tank300.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Service สำหรับอ่านชื่อคลิป YouTube / ชื่อเพลง Spotify ที่กำลังเล่นอยู่ในระบบ
 */
class MediaListenerService : NotificationListenerService()

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val LOCATION_PERMISSION_REQ = 1001
    private val mediaHandler = Handler(Looper.getMainLooper())
    private var lastMediaPayload = ""

    private val mediaPollRunnable = object : Runnable {
        override fun run() {
            syncActiveMediaSession()
            mediaHandler.postDelayed(this, 1500L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableFullScreenImmersive()

        webView = WebView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    syncCarNightMode(resources.configuration)
                    pushLastKnownLocation()
                    syncActiveMediaSession()
                }
            }
            webChromeClient = WebChromeClient()

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString =
                    "Mozilla/5.0 (Linux; Android 13; Tank300) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            }

            addJavascriptInterface(TankAndroidBridge(this@MainActivity), "TankAndroid")
            loadUrl("file:///android_asset/tank300_launcher.html")
        }

        setContentView(webView)

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        startGpsTracking()
    }

    override fun onResume() {
        super.onResume()
        enableFullScreenImmersive()
        runJs("if (typeof updateMediaPermUI === 'function') updateMediaPermUI();")
        mediaHandler.removeCallbacks(mediaPollRunnable)
        mediaHandler.post(mediaPollRunnable)
    }

    override fun onPause() {
        super.onPause()
        mediaHandler.removeCallbacks(mediaPollRunnable)
    }

    private fun enableFullScreenImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncCarNightMode(newConfig)
    }

    private fun syncCarNightMode(config: Configuration) {
        val isNight = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val themeName = if (isNight) "dark" else "light"
        runJs("if (typeof setThemeMode === 'function') setThemeMode('$themeName');")
    }

    private fun startGpsTracking() {
        val fineGranted = ActivityCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                LOCATION_PERMISSION_REQ
            )
            return
        }

        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 500L, 0f, this
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 2000L, 5f, this
                )
            }
            pushLastKnownLocation()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushLastKnownLocation() {
        val fineGranted = ActivityCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted) return

        try {
            val lastLoc = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (lastLoc != null) {
                onLocationChanged(lastLoc)
            }
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_PERMISSION_REQ &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startGpsTracking()
        }
    }

    override fun onLocationChanged(location: Location) {
        val speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
        val bearing = if (location.hasBearing()) location.bearing else -1f
        val lat = location.latitude
        val lon = location.longitude

        runJs(
            "if (typeof onAndroidGpsUpdate === 'function') " +
                    "onAndroidGpsUpdate(${String.format(Locale.US, "%.1f", speedKmh)}, ${String.format(Locale.US, "%.1f", bearing)}, $lat, $lon);"
        )
    }

    /**
     * อ่านสถานะสื่อที่กำลังเล่นจริง (YouTube / YouTube Music / Spotify) ส่งเข้าแถบสื่อตรงกลาง
     */
    private fun syncActiveMediaSession() {
        val granted = NotificationManagerCompat.getEnabledListenerPackages(this)
            .contains(packageName)
        if (!granted) return

        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(this, MediaListenerService::class.java)
            val controllers = msm.getActiveSessions(comp)

            val activeCtrl = controllers.firstOrNull { ctrl ->
                val st = ctrl.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            }

            if (activeCtrl != null) {
                val meta = activeCtrl.metadata
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?: ""
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: ""
                val pkg = activeCtrl.packageName ?: ""
                val isPlaying = activeCtrl.playbackState?.state == PlaybackState.STATE_PLAYING ||
                        activeCtrl.playbackState?.state == PlaybackState.STATE_BUFFERING

                val payload = "1|$isPlaying|$title|$artist|$pkg"
                if (payload != lastMediaPayload) {
                    lastMediaPayload = payload
                    runJs(
                        "if (typeof onAndroidMediaUpdate === 'function') " +
                                "onAndroidMediaUpdate(true, $isPlaying, ${JSONObject.quote(title)}, ${JSONObject.quote(artist)}, ${JSONObject.quote(pkg)});"
                    )
                }
            } else {
                val payload = "0"
                if (payload != lastMediaPayload) {
                    lastMediaPayload = payload
                    runJs("if (typeof onAndroidMediaUpdate === 'function') onAndroidMediaUpdate(false, false, '', '', '');")
                }
            }
        } catch (_: SecurityException) {
            // ยังไม่ได้เปิดสิทธิ์ Notification Access
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun runJs(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        runJs("if (typeof handleAndroidBack === 'function') handleAndroidBack();")
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaHandler.removeCallbacks(mediaPollRunnable)
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {}
    }

    inner class TankAndroidBridge(private val ctx: Context) {

        @JavascriptInterface
        fun isNotificationAccessGranted(): Boolean {
            return NotificationManagerCompat.getEnabledListenerPackages(ctx)
                .contains(ctx.packageName)
        }

        @JavascriptInterface
        fun openNotificationAccessSettings() {
            try {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        @JavascriptInterface
        fun getInstalledApps(): String {
            val pm = ctx.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveList = pm.queryIntentActivities(mainIntent, 0)
            val result = JSONArray()

            for (ri in resolveList) {
                try {
                    val pkg = ri.activityInfo.packageName
                    if (pkg == ctx.packageName) continue

                    val label = ri.loadLabel(pm).toString()
                    val iconBase64 = drawableToBase64(ri.loadIcon(pm))

                    val obj = JSONObject().apply {
                        put("packageName", pkg)
                        put("name", label)
                        put("icon", "data:image/png;base64,$iconBase64")
                    }
                    result.put(obj)
                } catch (_: Exception) {}
            }
            return result.toString()
        }

        @JavascriptInterface
        fun launchApp(packageName: String) {
            try {
                val launchIntent = ctx.packageManager.getLaunchIntentForPackage(packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launchIntent)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        @JavascriptInterface
        fun launchSplitScreen(leftPackage: String, rightPackage: String) {
            try {
                val leftIntent = ctx.packageManager.getLaunchIntentForPackage(leftPackage)
                val rightIntent = ctx.packageManager.getLaunchIntentForPackage(rightPackage)

                if (leftIntent != null && rightIntent != null) {
                    leftIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(leftIntent)

                    webView.postDelayed({
                        rightIntent.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                        )
                        ctx.startActivity(rightIntent)
                    }, 350)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        @JavascriptInterface
        fun controlMedia(action: String) {
            val keyCode = when (action) {
                "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> return
            }
            val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }

        private fun drawableToBase64(drawable: Drawable): String {
            val size = 96
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 85, stream)
            return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        }
    }
}
