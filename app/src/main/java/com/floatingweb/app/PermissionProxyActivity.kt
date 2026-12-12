package com.floatingweb.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

class PermissionProxyActivity : Activity() {

    private var dispatchedResult = false
    private var mode: String? = null
    private var requestId: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mode = intent.getStringExtra(EXTRA_MODE)
        requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)

        when (mode) {
            MODE_WEB_MEDIA_PERMS -> {
                val perms = intent.getStringArrayExtra(EXTRA_PERMISSIONS)
                if (perms.isNullOrEmpty()) {
                    sendMediaResult()
                    finish()
                    return
                }
                requestPermissions(perms, REQ_MEDIA_PERMS)
            }

            MODE_SCREEN_CAPTURE -> {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE)
            }

            else -> finish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MEDIA_PERMS) {
            sendMediaResult()
            finish()
        }
    }

    @Deprecated("Required for MediaProjection system capture consent without AndroidX")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCREEN_CAPTURE) {
            sendScreenCaptureResult(resultCode, data)
            finish()
        }
    }

    override fun onDestroy() {
        if (!dispatchedResult) {
            when (mode) {
                MODE_WEB_MEDIA_PERMS -> sendMediaResult()
                MODE_SCREEN_CAPTURE -> sendScreenCaptureResult(RESULT_CANCELED, null)
            }
        }
        super.onDestroy()
    }

    private fun sendMediaResult() {
        if (dispatchedResult) return
        dispatchedResult = true
        startService(
            Intent(this, FloatingWebService::class.java).apply {
                action = FloatingWebService.ACTION_MEDIA_PERMISSION_RESULT
                putExtra(EXTRA_REQUEST_ID, requestId)
            }
        )
    }

    private fun sendScreenCaptureResult(resultCode: Int, data: Intent?) {
        if (dispatchedResult) return
        dispatchedResult = true
        startService(
            Intent(this, FloatingWebService::class.java).apply {
                action = FloatingWebService.ACTION_SCREEN_CAPTURE_RESULT
                putExtra(EXTRA_REQUEST_ID, requestId)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                if (data != null) {
                    putExtra(EXTRA_PROJECTION_DATA, data)
                }
            }
        )
    }

    companion object {
        private const val REQ_MEDIA_PERMS = 201
        private const val REQ_SCREEN_CAPTURE = 202

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PERMISSIONS = "extra_permissions"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        const val MODE_WEB_MEDIA_PERMS = "mode_web_media_perms"
        const val MODE_SCREEN_CAPTURE = "mode_screen_capture"
    }
}
