package io.github.benrafshoon.androidtvremoteplus

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class SettingsActivity : Activity() {
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
        }
        statusText = TextView(this).apply {
            textSize = 16f
            setPadding(0, pad / 2, 0, pad / 2)
        }

        val resetBtn = Button(this).apply {
            text = "Reset Pairing / New Code"
            setOnClickListener {
                MediaBridgeService.activeInstance?.resetPairing()
                renderStatus()
            }
        }
        val notifBtn = Button(this).apply {
            text = "Open Notification Access Settings"
            setOnClickListener {
                startSafe(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        val listingsBtn = Button(this).apply {
            text = "Grant Watch Next Permission (READ_TV_LISTINGS)"
            setOnClickListener {
                requestPermissions(arrayOf(PERMISSION_READ_TV_LISTINGS), 101)
            }
        }
        val overlayBtn = Button(this).apply {
            text = "Open Display Over Other Apps (Screensaver Launch)"
            setOnClickListener {
                startSafe(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
        val usageBtn = Button(this).apply {
            text = "Open Usage Access Settings (Overlay Visibility)"
            setOnClickListener {
                startSafe(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }

        container.addView(title)
        container.addView(statusText)
        container.addView(resetBtn)
        container.addView(notifBtn)
        container.addView(listingsBtn)
        container.addView(overlayBtn)
        container.addView(usageBtn)

        setContentView(ScrollView(this).apply { addView(container) })
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderStatus()
    }

    private fun renderStatus() {
        val svc = MediaBridgeService.activeInstance
        val notifGranted = isNotificationListenerEnabled()
        val listingsGranted =
            checkSelfPermission(PERMISSION_READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED
        val overlayGranted = Settings.canDrawOverlays(this)
        val usageGranted = MediaBridgeService.hasUsageStatsPermission(this)

        statusText.text = buildString {
            if (svc != null) {
                val s = svc.getStatusSummary()
                appendLine("Server: Listening on port ${s.port} (TLS)")
                appendLine("Paired: ${if (s.isPaired) "Yes" else "No"} (WS clients: ${s.connectedClients})")
                appendLine("Pairing code: ${s.pairingCode}")
                appendLine("Cert SHA-256: ${s.fingerprint.take(16)}...")
            } else {
                appendLine("Server: Not running (enable Notification Access first)")
            }
            appendLine()
            appendLine("Notification access: ${if (notifGranted) "Granted" else "Missing"}")
            appendLine("Watch Next (READ_TV_LISTINGS): ${if (listingsGranted) "Granted" else "Missing"}")
            appendLine("Display over apps (SYSTEM_ALERT_WINDOW): ${if (overlayGranted) "Granted" else "Missing"}")
            appendLine("Usage access (PACKAGE_USAGE_STATS): ${if (usageGranted) "Granted" else "Missing"}")
            appendLine("Version: ${BuildConfig.VERSION_NAME}")
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val expected = ComponentName(this, MediaBridgeService::class.java).flattenToString()
        return flat.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun startSafe(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val PERMISSION_READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS"
    }
}
