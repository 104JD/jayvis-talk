package com.jayvis.talk.ui

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jayvis.talk.R
import com.jayvis.talk.data.AssistantControl
import com.jayvis.talk.data.SecurePrefs
import com.jayvis.talk.service.ExternalLauncher
import com.jayvis.talk.service.JayvisVoiceService
import java.util.Locale

class SetupActivity : Activity() {
    private lateinit var list: LinearLayout
    private var brand = detectBrand()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@SetupActivity, R.color.bg_cream))
            isFillViewport = true
            addView(list)
        }
        setContentView(scroll)
        ScreenInsets.apply(this)
    }

    override fun onResume() {
        super.onResume()
        ExternalLauncher.resumed(this)
        render()
    }

    override fun onPause() {
        ExternalLauncher.paused(this)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (micGranted(this) && !AssistantControl.isOff(this)) startStandby()
        render()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        SpeechInterruptUi.volumeKey(event)
        return super.dispatchKeyEvent(event)
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply {
            text = "MyJayvis hands-free setup"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_primary))
        })
        list.addView(TextView(this).apply {
            text = "Tap each item to allow listening and open apps when the screen is off."
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_secondary))
            setPadding(0, dp(3), 0, dp(8))
        })

        row("Microphone", "Listen for MyJayvis, even with the screen off", micGranted(this)) {
            if (micGranted(this)) appDetails()
            else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3101)
        }
        row("Notifications", "Show listening status, the Stop button and fallback alerts", notifications(this)) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("notification_asked", false)) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("notification_asked", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3102)
            } else if (Build.VERSION.SDK_INT >= 26) {
                open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } else appDetails()
        }
        row("Unrestricted battery", "Keep listening when Android saves power", batteryExempt(this)) {
            requestBattery(this)
        }
        row("Display over other apps", "Open YouTube, lectures and other apps from the background", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)) {
            open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        row("Full-screen alerts", "Wake the screen to open an app if overlay access is unavailable", ExternalLauncher.canUseFullScreen(this)) {
            if (Build.VERSION.SDK_INT >= 34) {
                open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
            } else {
                Toast.makeText(this, "Full-screen alerts are available on this Android version", Toast.LENGTH_SHORT).show()
            }
        }

        val prefs = SecurePrefs(this)
        if (!prefs.wakePhraseEnabled) {
            row("Wake word", "Wake-word listening is disabled in MyJayvis settings", false) {
                prefs.wakePhraseEnabled = true
                if (!AssistantControl.isOff(this)) {
                    try {
                        ContextCompat.startForegroundService(this, Intent(this, JayvisVoiceService::class.java).apply {
                            action = JayvisVoiceService.ACTION_REFRESH_SETTINGS
                            putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
                        })
                    } catch (_: Exception) {}
                }
                render()
            }
        }

        val instruction = when (brand) {
            "Xiaomi" -> "Enable Autostart. In App info → Battery saver, choose No restrictions. Lock MyJayvis in recent apps."
            "Samsung" -> "Set Battery to Unrestricted. In Device care → Battery → Background usage limits, add MyJayvis to Never sleeping apps."
            "vivo" -> "Enable Autostart and allow background power consumption or high background power usage for MyJayvis."
            "OPPO" -> "Enable Auto launch / Auto startup, and allow background activity for MyJayvis."
            else -> "Allow MyJayvis to run in the background and start automatically, if your phone has these options."
        }
        row("$brand autostart and background settings", instruction, null) { openManufacturer() }

        val brands = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (name in listOf("Xiaomi", "Samsung", "vivo", "OPPO")) {
            val b = Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    brand = name
                    render()
                }
            }
            brands.addView(b, LinearLayout.LayoutParams(0, dp(42), 1f))
        }
        list.addView(brands)
        list.addView(TextView(this).apply {
            text = "Android 14 or newer may block the microphone after a restart or update. If that happens, tap the MyJayvis notification to resume."
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_secondary))
            setPadding(0, dp(6), 0, dp(6))
        })
        list.addView(HelpUi.button(this, "Done") { finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun row(title: String, detail: String, ready: Boolean?, action: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@SetupActivity, if (ready == true) R.color.pastel_mint else R.color.white))
                cornerRadius = dp(16).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_primary))
        })
        texts.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_primary))
        })
        card.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(TextView(this).apply {
            text = when (ready) { true -> "✓ Ready"; false -> "Allow"; null -> "Open" }
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@SetupActivity, R.color.text_primary))
            setPadding(dp(8), 0, 0, 0)
        })
        list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(7)
        })
    }

    private fun component(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))

    private fun openManufacturer() {
        val options = when (brand) {
            "Xiaomi" -> listOf(
                component("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                Intent("miui.intent.action.APP_PERM_EDITOR").setPackage("com.miui.securitycenter")
                    .putExtra("extra_pkgname", packageName)
            )
            "Samsung" -> listOf(
                component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                component("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
            )
            "vivo" -> listOf(
                component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
            )
            "OPPO" -> listOf(
                component("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                component("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                component("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
            )
            else -> emptyList()
        } + detailsIntent()
        for (i in options) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {}
        }
    }

    private fun detailsIntent() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
    private fun appDetails() = open(detailsIntent())

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try { startActivity(detailsIntent()) } catch (_: Exception) {
                Toast.makeText(this, "Open Android Settings and select MyJayvis", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startStandby() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, JayvisVoiceService::class.java).apply {
                action = JayvisVoiceService.ACTION_START_STANDBY
                putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
            })
        } catch (_: Exception) {}
    }

    companion object {
        private const val PREFS = "myjayvis_handsfree_setup"

        fun detectBrand(): String {
            val d = (Build.MANUFACTURER + " " + Build.BRAND).lowercase(Locale.ROOT)
            return when {
                listOf("xiaomi", "redmi", "poco").any { d.contains(it) } -> "Xiaomi"
                d.contains("samsung") -> "Samsung"
                d.contains("vivo") || d.contains("iqoo") -> "vivo"
                listOf("oppo", "realme", "oneplus").any { d.contains(it) } -> "OPPO"
                else -> Build.MANUFACTURER.ifBlank { "Phone" }
            }
        }

        private fun micGranted(c: Context) =
            ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        private fun notifications(c: Context) = NotificationManagerCompat.from(c).areNotificationsEnabled()

        private fun batteryExempt(c: Context): Boolean =
            Build.VERSION.SDK_INT < 23 ||
                (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)

        private fun requestBattery(a: Activity) {
            a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("battery_asked", true).commit()
            try {
                if (Build.VERSION.SDK_INT >= 23 && !batteryExempt(a)) {
                    a.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.packageName)))
                } else {
                    a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.packageName)))
                }
            } catch (_: Exception) {
                try { a.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
            }
        }

        /** Show the checklist once after upgrading, only after microphone permission is available. */
        fun showFirstSetup(a: Activity): Boolean {
            if (!micGranted(a) || AssistantControl.isOff(a)) return false
            val p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (p.getBoolean("shown", false)) return false
            p.edit().putBoolean("shown", true).commit()
            a.startActivity(Intent(a, SetupActivity::class.java).putExtra("first_setup", true))
            return true
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (intent.getBooleanExtra("first_setup", false)) {
            intent.removeExtra("first_setup")
            val p = getSharedPreferences(PREFS, MODE_PRIVATE)
            if (!p.getBoolean("battery_asked", false)) {
                p.edit().putBoolean("battery_asked", true).commit()
                if (!batteryExempt(this) && !AssistantControl.isOff(this)) requestBattery(this)
            }
        }
    }
}
