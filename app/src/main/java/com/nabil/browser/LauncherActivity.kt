package com.nabil.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Dekh Home: an HTML launcher. The screen itself is assets/launcher.html (clock, speed, weather,
 * tiles, dock, app drawer, settings). This class only provides the native bridge it needs.
 */
class LauncherActivity : Activity() {

    private var web: WebView? = null
    private lateinit var lp: SharedPreferences
    private var watching = false
    private val iconCache = ConcurrentHashMap<String, String>()

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            push(l)
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    inner class Bridge {
        /** JSON array of {p: package, l: label} for every launchable app except this one. */
        @JavascriptInterface
        fun apps(): String {
            val out = JSONArray()
            try {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val pm = packageManager
                pm.queryIntentActivities(i, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .map { Pair(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                    .distinctBy { it.first }
                    .sortedBy { it.second.lowercase() }
                    .forEach { out.put(JSONObject().put("p", it.first).put("l", it.second)) }
            } catch (_: Exception) {
            }
            return out.toString()
        }

        @JavascriptInterface
        fun icon(pkg: String): String = iconUri(pkg)

        @JavascriptInterface
        fun launchApp(pkg: String) {
            runOnUiThread {
                try {
                    val i = packageManager.getLaunchIntentForPackage(pkg)
                    if (i != null) startActivity(i)
                    else Toast.makeText(this@LauncherActivity, "App not found", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@LauncherActivity, "Couldn't open the app", Toast.LENGTH_SHORT).show()
                }
            }
        }

        /** Built-in destinations: browser, car, nav, bset, factory. */
        @JavascriptInterface
        fun open(target: String) {
            runOnUiThread {
                when (target) {
                    "browser" -> startActivity(Intent(this@LauncherActivity, MainActivity::class.java))
                    "car" -> startActivity(Intent(this@LauncherActivity, CarActivity::class.java))
                    "nav" -> startActivity(Intent(this@LauncherActivity, NavActivity::class.java))
                    "bset" -> startActivity(Intent(this@LauncherActivity, SettingsActivity::class.java))
                    "factory" -> openFactoryLauncher()
                }
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url), this@LauncherActivity, MainActivity::class.java))
            }
        }

        @JavascriptInterface
        fun getPref(key: String): String = lp.getString(key, "") ?: ""

        @JavascriptInterface
        fun setPref(key: String, value: String) {
            lp.edit().putString(key, value).apply()
        }

        @JavascriptInterface
        fun isDefault(): Boolean {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val r = packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)
            return r?.activityInfo?.packageName == packageName
        }

        @JavascriptInterface
        fun setDefault() {
            runOnUiThread { requestDefault() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lp = getSharedPreferences("launcher", MODE_PRIVATE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#0B0B0D")
        window.navigationBarColor = Color.parseColor("#0B0B0D")

        val w = try {
            WebView(this)
        } catch (t: Throwable) {
            // No WebView on this device: never leave the user stuck without a home screen.
            Toast.makeText(this, "WebView unavailable - opening the original launcher", Toast.LENGTH_LONG).show()
            openFactoryLauncher()
            finish()
            return
        }
        web = w
        w.setBackgroundColor(Color.parseColor("#0B0B0D"))
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.allowFileAccess = true
        w.settings.setGeolocationEnabled(false)
        w.addJavascriptInterface(Bridge(), "Dekh")
        w.webViewClient = object : WebViewClient() {
            // Only the bundled local page may be shown in this WebView.
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                r.url.scheme != "file"
        }
        setContentView(w)
        w.loadUrl("file:///android_asset/launcher.html")

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startGps()
        else requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 41)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Home pressed while already on the launcher: return to the main screen.
        web?.evaluateJavascript("window.goHome&&goHome()", null)
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
        web?.evaluateJavascript("window.onResumed&&onResumed()", null)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startGps()
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // A launcher never closes itself; let the page close drawers and dialogs.
        web?.evaluateJavascript("window.onBackKey&&onBackKey()", null)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startGps()
    }

    override fun onDestroy() {
        stopGps()
        web?.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- native helpers

    private fun iconUri(pkg: String): String {
        iconCache[pkg]?.let { return it }
        val uri = try {
            val d = packageManager.getApplicationIcon(pkg)
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, 96, 96)
            d.draw(c)
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
            "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            ""
        }
        iconCache[pkg] = uri
        return uri
    }

    private fun requestDefault() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 31)
                    return
                }
            }
            startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
        } catch (e: Exception) {
            // Last resort: pressing Home will show Android's own "choose a home app" picker.
            try {
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
            } catch (_: Exception) {
                Toast.makeText(this, "Open Android Settings > Apps > Default apps > Home app", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openFactoryLauncher() {
        val pm = packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val others = pm.queryIntentActivities(i, 0).filter { it.activityInfo.packageName != packageName }
        if (others.isEmpty()) {
            Toast.makeText(this, "No other launcher found", Toast.LENGTH_LONG).show()
            return
        }
        fun go(idx: Int) {
            val a = others[idx].activityInfo
            val n = Intent(Intent.ACTION_MAIN)
            n.addCategory(Intent.CATEGORY_HOME)
            n.setClassName(a.packageName, a.name)
            n.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(n)
            } catch (e: Exception) {
                Toast.makeText(this, "Couldn't open that launcher", Toast.LENGTH_SHORT).show()
            }
        }
        if (others.size == 1) go(0)
        else AlertDialog.Builder(this)
            .setTitle("Open which launcher?")
            .setItems(others.map { it.loadLabel(pm).toString() }.toTypedArray()) { _, which -> go(which) }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (watching) return
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            val providers = mutableListOf(LocationManager.GPS_PROVIDER)
            if (getSharedPreferences("nb", MODE_PRIVATE).getBoolean("net_loc", true)) providers.add(LocationManager.NETWORK_PROVIDER)
            for (p in providers) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0f, listener)
                    lm.getLastKnownLocation(p)?.let { push(it) }
                    watching = true
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun stopGps() {
        if (!watching) return
        try {
            (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(listener)
        } catch (_: Exception) {
        }
        watching = false
    }

    private var lastGps = 0L

    private fun push(l: Location) {
        // Network fixes are rough: only use them when there has been no GPS fix for 10 seconds.
        val network = l.provider == LocationManager.NETWORK_PROVIDER
        if (!network) lastGps = System.currentTimeMillis()
        else if (System.currentTimeMillis() - lastGps < 10000) return
        // Speed is -1 when unknown (network fix), so the page can leave the speedometer alone.
        val sp = if (l.hasSpeed()) l.speed else if (network) -1f else 0f
        val br = if (l.hasBearing()) l.bearing else -1f
        web?.evaluateJavascript("window.onPos&&onPos(${l.latitude},${l.longitude},$sp,$br)", null)
    }
}
