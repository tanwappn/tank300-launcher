/*
 * ============================================================================
 * GWM TANK 300 (2025) CAR LAUNCHER — ANDROID 13 (CarlinKit CPC200-Tbox Ambient)
 * ============================================================================
 * วิธีนำไป Build เป็นไฟล์ .apk ใน Android Studio (ใช้เวลาไม่เกิน 10 นาที):
 *
 * 1. สร้างโปรเจกต์ใหม่แบบ "Empty Views Activity" (ภาษา Kotlin, Min SDK 29+)
 * 2. นำไฟล์ tank300_launcher.html ไปวางไว้ที่:
 *      app/src/main/assets/tank300_launcher.html
 * 3. เพิ่มสิทธิ์และตั้งค่าเป็นหน้าจอหลัก (Launcher) ในไฟล์ AndroidManifest.xml:
 *
 *    <uses-permission android:name="android.permission.INTERNET" />
 *    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
 *    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
 *    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
 *
 *    <activity
 *        android:name=".MainActivity"
 *        android:exported="true"
 *        android:launchMode="singleTask"
 *        android:screenOrientation="sensorLandscape"
 *        android:configChanges="uiMode|orientation|screenSize|smallestScreenSize">
 *        <intent-filter>
 *            <action android:name="android.intent.action.MAIN" />
 *            <category android:name="android.intent.category.LAUNCHER" />
 *            <!-- บรรทัดด้านล่างทำให้ตั้งเป็นหน้าหลัก (Default Home) ของกล่อง Tbox ได้ -->
 *            <category android:name="android.intent.category.HOME" />
 *            <category android:name="android.intent.category.DEFAULT" />
 *        </intent-filter>
 *    </activity>
 *
 * 4. กดเมนู Build > Build Bundle(s) / APK(s) > Build APK(s)
 *    แล้วนำไฟล์ app-debug.apk ใส่แฟลชไดรฟ์/ดาวน์โหลดลงกล่อง CarlinKit Tbox Ambient
 * ============================================================================
 */

package com.tank300.launcher

import android.Manifest
import android.annotation.SuppressLint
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
import android.os.Bundle
import android.os.SystemClock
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private lateinit var locationManager: LocationManager
    private val LOCATION_PERMISSION_REQ = 1001

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 1. เปิดโหมดเต็มจอ 100% ซ่อนแถบสถานะให้พอดีจอ 1920 x 720 (8:3)
        enableFullScreenImmersive()

        // 2. สร้าง WebView แบบเร่งความเร็วด้วยการ์ดจอ (Adreno 610)
        webView = WebView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // ซิงก์โหมดมืด/สว่างเริ่มต้นตามสัญญาณไฟหน้ารถทันทีที่โหลดเสร็จ
                    syncCarNightMode(resources.configuration)
                }
            }
            webChromeClient = WebChromeClient()

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            // เชื่อมสะพานคำสั่งให้ HTML เรียกใช้ฟังก์ชัน Android ได้ผ่าน window.TankAndroid
            addJavascriptInterface(TankAndroidBridge(this@MainActivity), "TankAndroid")
            loadUrl("file:///android_asset/tank300_launcher.html")
        }

        setContentView(webView)

        // 3. เริ่มรับสัญญาณ GPS จริงจากชิปดาวเทียมในกล่อง CarlinKit Tbox
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        startGpsTracking()
    }

    override fun onResume() {
        super.onResume()
        enableFullScreenImmersive()
    }

    /**
     * ซ่อน Status Bar และ Navigation Bar เพื่อให้แสดงผลเต็มสัดส่วน 8:3
     */
    private fun enableFullScreenImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /**
     * ดักจับสัญญาณเปลี่ยนโหมดมืด/สว่างอัตโนมัติจากเซ็นเซอร์ไฟหน้ารถ Tank 300 (เช่น ตอนขับเข้าอุโมงค์)
     */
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

    /**
     * ขอสิทธิ์และเริ่มอ่านค่าความเร็ว + เข็มทิศจาก GPS ของกล่อง AI Box
     */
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
            // อัปเดตทุก 500ms เพื่อความลื่นของตัวเลขความเร็วและเข็มทิศ
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                500L,
                0f,
                this
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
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

    /**
     * เมื่อได้รับพิกัด GPS ใหม่ -> ส่งความเร็ว (km/h), ทิศทางเข็มทิศ, ละติจูด, ลองจิจูด เข้าหน้าจอ HTML
     */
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

    private fun runJs(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    // ป้องกันการกดปุ่ม Back แล้วหลุดออกจากหน้าจอ Home Launcher
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        runJs("if (typeof handleAndroidBack === 'function') handleAndroidBack();")
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {}
    }

    /**
     * ========================================================================
     * JAVASCRIPT BRIDGE — เชื่อมปุ่มบนหน้าจอ HTML เข้ากับระบบจริงของ Android 13
     * ========================================================================
     */
    inner class TankAndroidBridge(private val ctx: Context) {

        /**
         * ดึงรายชื่อแอปทั้งหมดที่ติดตั้งอยู่ในกล่อง CarlinKit Tbox Ambient (รวมปุ่มจอรถเดิม OEM)
         */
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
                    if (pkg == ctx.packageName) continue // ไม่แสดงตัวแอป Launcher เองในรายการ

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

        /**
         * เปิดแอปพลิเคชันจริงตามชื่อ Package (เช่น YouTube, Google Maps, Spotify, จอรถเดิม OEM)
         */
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

        /**
         * สั่งเปิดโหมดแบ่ง 2 หน้าจอ (Split Screen) บน Android 13 โดยเปิดแอปฝั่งขวาเคียงข้างฝั่งซ้าย
         */
        @JavascriptInterface
        fun launchSplitScreen(leftPackage: String, rightPackage: String) {
            try {
                val leftIntent = ctx.packageManager.getLaunchIntentForPackage(leftPackage)
                val rightIntent = ctx.packageManager.getLaunchIntentForPackage(rightPackage)

                if (leftIntent != null && rightIntent != null) {
                    leftIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(leftIntent)

                    // หน่วงเล็กน้อยแล้วส่งแอปที่ 2 เข้าโหมด Adjacent Split Screen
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

        /**
         * ควบคุมการเล่นสื่อ (YouTube / YouTube Music / Spotify) ผ่านปุ่ม Media Key ของระบบ
         * @param action "play_pause", "next", "prev"
         */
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

        /**
         * แปลงไอคอนแอป Android เป็น Base64 PNG ขนาดกะทัดรัด (96x96) เพื่อโหลดเร็วบน WebView
         */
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