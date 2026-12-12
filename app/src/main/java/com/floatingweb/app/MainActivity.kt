package com.floatingweb.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var desktopCanvas: View
    private lateinit var permissionPanel: View
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var btnGrantNotif: Button
    private lateinit var cardNotif: View

    private var promptedOnLaunch = false
    private var backCallback: OnBackInvokedCallback? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        desktopCanvas = findViewById(R.id.desktopCanvas)
        permissionPanel = findViewById(R.id.permissionPanel)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnGrantNotif = findViewById(R.id.btnGrantNotif)
        cardNotif = findViewById(R.id.cardNotif)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            cardNotif.visibility = View.GONE
        }

        btnGrantOverlay.setOnClickListener { openOverlaySettings() }
        btnGrantNotif.setOnClickListener { requestOrOpenNotificationSettings() }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeThreshold = (42f * resources.displayMetrics.density).roundToInt()
        var downX = 0f
        var downY = 0f
        var triggeredSwipe = false

        desktopCanvas.setOnTouchListener { _, event ->
            if (!hasAllPermissions()) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    triggeredSwipe = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!triggeredSwipe) {
                        val dyUp = downY - event.rawY
                        val dx = abs(event.rawX - downX)
                        if (dyUp > swipeThreshold && dyUp > dx) {
                            triggeredSwipe = true
                            sendServiceCommand(FloatingWebService.ACTION_OPEN_START_MENU_SEARCH)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!triggeredSwipe) {
                        val dyUp = downY - event.rawY
                        val dx = abs(event.rawX - downX)
                        if (dyUp > swipeThreshold && dyUp > dx) {
                            sendServiceCommand(FloatingWebService.ACTION_OPEN_START_MENU_SEARCH)
                        } else if (hypot(dx.toDouble(), abs(dyUp).toDouble()) < touchSlop) {
                            sendServiceCommand(FloatingWebService.ACTION_CLOSE_START_MENU)
                        }
                    }
                    true
                }

                else -> false
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                if (hasAllPermissions()) {
                    sendServiceCommand(FloatingWebService.ACTION_CLOSE_START_MENU)
                }
            }
            backCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Handled via OnBackInvokedCallback on API 33+")
    override fun onBackPressed() {
        if (hasAllPermissions()) {
            sendServiceCommand(FloatingWebService.ACTION_CLOSE_START_MENU)
        } else {
            super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasAllPermissions()) {
            permissionPanel.visibility = View.GONE
            sendServiceCommand(FloatingWebService.ACTION_ENSURE_TASKBAR)
        } else {
            permissionPanel.visibility = View.VISIBLE
            updatePermissionUi()
            if (!promptedOnLaunch) {
                promptedOnLaunch = true
                showMissingPermissionPrompt()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NOTIF_REQUESTED, true)
                .apply()

            if (hasAllPermissions()) {
                permissionPanel.visibility = View.GONE
                sendServiceCommand(FloatingWebService.ACTION_ENSURE_TASKBAR)
            } else {
                updatePermissionUi()
            }
        }
    }

    private fun sendServiceCommand(action: String) {
        startForegroundService(
            Intent(this, FloatingWebService::class.java).apply {
                this.action = action
            }
        )
    }

    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasAllPermissions(): Boolean =
        hasOverlayPermission() && hasNotificationPermission()

    private fun updatePermissionUi() {
        val overlayGranted = hasOverlayPermission()
        val notifGranted = hasNotificationPermission()

        tvOverlayStatus.setText(
            if (overlayGranted) R.string.status_granted else R.string.status_missing
        )
        tvOverlayStatus.setTextColor(
            getColor(if (overlayGranted) R.color.status_ok else R.color.status_missing)
        )
        btnGrantOverlay.isEnabled = !overlayGranted
        btnGrantOverlay.alpha = if (overlayGranted) 0.5f else 1.0f

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            tvNotifStatus.setText(
                if (notifGranted) R.string.status_granted else R.string.status_missing
            )
            tvNotifStatus.setTextColor(
                getColor(if (notifGranted) R.color.status_ok else R.color.status_missing)
            )
            btnGrantNotif.isEnabled = !notifGranted
            btnGrantNotif.alpha = if (notifGranted) 0.5f else 1.0f
            btnGrantNotif.setText(
                if (shouldOpenNotifSettings()) {
                    R.string.btn_open_notif_settings
                } else {
                    R.string.btn_grant_notif
                }
            )
        }
    }

    private fun showMissingPermissionPrompt() {
        if (!hasOverlayPermission()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dialog_overlay_title)
                .setMessage(R.string.dialog_overlay_msg)
                .setPositiveButton(R.string.dialog_open_settings) { _, _ ->
                    openOverlaySettings()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        } else if (!hasNotificationPermission()) {
            val openSettings = shouldOpenNotifSettings()
            AlertDialog.Builder(this)
                .setTitle(R.string.dialog_notif_title)
                .setMessage(R.string.dialog_notif_msg)
                .setPositiveButton(
                    if (openSettings) R.string.dialog_open_settings else R.string.dialog_allow
                ) { _, _ ->
                    requestOrOpenNotificationSettings()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        }
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun shouldOpenNotifSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val askedBefore = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_REQUESTED, false)
        return askedBefore && !shouldShowRequestPermissionRationale(
            Manifest.permission.POST_NOTIFICATIONS
        )
    }

    private fun requestOrOpenNotificationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (shouldOpenNotifSettings()) {
            val notifSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            if (notifSettings.resolveActivity(packageManager) != null) {
                startActivity(notifSettings)
            } else {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 101
        private const val PREFS_NAME = "floating_web_prefs"
        private const val KEY_NOTIF_REQUESTED = "notif_requested"
    }
}
