package com.floatingweb.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import kotlin.math.hypot
import kotlin.math.roundToInt

class FloatingWebService : Service() {

    private class FloatingWindowSession(
        val id: Int,
        val windowParams: WindowManager.LayoutParams,
        val overlayRoot: OverlayRootLayout,
        val windowContainer: LinearLayout,
        val bubbleView: View,
        val tvBubbleBadge: TextView,
        val topBar: DraggableBarLayout,
        val tvWindowTitle: TextView,
        val btnZoomOut: TextView,
        val tvZoomLabel: TextView,
        val btnZoomIn: TextView,
        val btnDesktop: TextView,
        val btnUnfocus: TextView,
        val btnFullscreen: ImageView,
        val urlBar: LinearLayout,
        val etUrl: EditText,
        val pageProgress: ProgressBar,
        val webViewContainer: FrameLayout,
        val resizeHandle: ImageView,
        val webView: WebView,
        var isDesktopMode: Boolean,
        var zoomPercent: Int,
        var currentTitle: String,
        var currentUrl: String,
        var savedX: Int,
        var savedY: Int,
        var savedWidth: Int,
        var savedHeight: Int,
        var favicon: Bitmap? = null,
        var usesAudioCapture: Boolean = false,
        var usesVideoCapture: Boolean = false,
        var isMinimized: Boolean = false,
        var isFullscreen: Boolean = false,
        var isAttached: Boolean = false,
        var viewportOverridden: Boolean = false
    )

    private class PendingWebPermission(
        val sessionId: Int,
        val request: PermissionRequest
    )

    private inner class StellarScreenBridge(private val sessionId: Int) {
        @JavascriptInterface
        fun requestScreenShare() {
            mainHandler.post { beginScreenSharePrompt(sessionId) }
        }

        @JavascriptInterface
        fun stopScreenShare() {
            mainHandler.post {
                if (activeScreenShareSessionId == sessionId) {
                    stopScreenShareCapture(notifyJs = false)
                }
            }
        }
    }

    private inner class StartAppsAdapter : BaseAdapter() {
        private var allApps: List<InstalledApp> = emptyList()
        private var filteredApps: List<InstalledApp> = emptyList()
        private var currentQuery: String = ""

        fun submitApps(apps: List<InstalledApp>) {
            allApps = apps
            filter(currentQuery)
        }

        fun filter(query: String) {
            currentQuery = query.trim()
            filteredApps = if (currentQuery.isEmpty()) {
                allApps
            } else {
                val q = currentQuery.lowercase()
                allApps.filter { it.label.lowercase().contains(q) }
            }
            notifyDataSetChanged()
        }

        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): InstalledApp = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tileView = convertView ?: LayoutInflater.from(this@FloatingWebService)
                .inflate(R.layout.item_start_app, parent, false)
            val iconView = tileView.findViewById<ImageView>(R.id.ivAppIcon)
            val labelView = tileView.findViewById<TextView>(R.id.tvAppLabel)
            val app = getItem(position)
            iconView.setImageDrawable(app.icon)
            labelView.text = app.label
            return tileView
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var notificationManager: NotificationManager
    private val defaultMobileUserAgent: String by lazy { WebSettings.getDefaultUserAgent(this) }
    private val animInterpolator = DecelerateInterpolator()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessions = ArrayList<FloatingWindowSession>()
    private var nextWindowId = 1

    // Pending runtime WebRTC permissions & MediaProjection screen share
    private val pendingWebPermissions = HashMap<Int, PendingWebPermission>()
    private var nextPermRequestId = 1
    private var pendingScreenShareSessionId: Int = -1
    private var activeScreenShareSessionId: Int = -1
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var lastFrameSentMs = 0L

    // Persistent Bottom Taskbar
    private var taskbarRoot: View? = null
    private var taskbarParams: WindowManager.LayoutParams? = null
    private var taskbarBar: View? = null
    private var tuckChip: View? = null
    private var btnStopShareChip: View? = null
    private var taskPillsContainer: LinearLayout? = null
    private var isTaskbarAttached = false
    private var isTaskbarTucked = false

    // Fullscreen Start Menu Overlay
    private var startMenuRoot: OverlayRootLayout? = null
    private var startMenuParams: WindowManager.LayoutParams? = null
    private var startMenuCard: View? = null
    private var startAppsPanel: View? = null
    private var startSettingsPanel: View? = null
    private var etStartSearch: EditText? = null
    private var pinnedWebContainer: LinearLayout? = null
    private var tvAppsStatus: TextView? = null
    private var btnStartCloseWebs: View? = null
    private var appsAdapter: StartAppsAdapter? = null
    private var isStartMenuOpen = false
    private var isStartMenuClosing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        syncForegroundServiceNotification()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        ensureTaskbarAttached()
        AdBlocker.init(this)
        AppCatalog.loadAppsAsync(this) { apps ->
            appsAdapter?.submitApps(apps)
            updateAppsStatusLabel()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopOverlayService()
            return START_NOT_STICKY
        }

        ensureTaskbarAttached()

        when (intent?.action) {
            ACTION_STOP_SERVICE -> closeAllAndStopService()
            ACTION_CLOSE_ALL -> closeAllWebSessions()

            ACTION_ENSURE_TASKBAR -> {
                if (isTaskbarTucked) setTaskbarTucked(false)
            }

            ACTION_TOGGLE_START_MENU -> {
                if (isStartMenuOpen) hideStartMenu() else showStartMenu(focusSearch = false)
            }

            ACTION_OPEN_START_MENU_SEARCH -> {
                if (isStartMenuOpen && !isStartMenuClosing) {
                    switchStartSubPanel(showSettings = false)
                    etStartSearch?.let { setStartMenuFocusable(true, it) }
                } else {
                    showStartMenu(focusSearch = true)
                }
            }

            ACTION_CLOSE_START_MENU -> {
                if (isStartMenuOpen) hideStartMenu()
                unfocusAllSessions()
            }

            ACTION_OPEN_WINDOW -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: "https://duckduckgo.com"
                val title = intent.getStringExtra(EXTRA_TITLE) ?: HubPrefs.deriveTitleFromUrl(url)
                val desktop = intent.getBooleanExtra(EXTRA_DESKTOP_MODE, false)
                val zoom = intent.getIntExtra(EXTRA_ZOOM_PERCENT, 100)
                createFloatingWindow(url, title, desktop, zoom, loadImmediately = true)
            }

            ACTION_FOCUS_WINDOW -> {
                val id = intent.getIntExtra(EXTRA_WINDOW_ID, -1)
                sessions.find { it.id == id }?.let { focusWindowSession(it) }
            }

            ACTION_CLOSE_WINDOW -> {
                val id = intent.getIntExtra(EXTRA_WINDOW_ID, -1)
                sessions.find { it.id == id }?.let { closeSession(it) }
            }

            ACTION_UPDATE_BUBBLE_SIZE -> {
                sessions.forEach { applyBubbleAppearance(it) }
            }

            ACTION_MEDIA_PERMISSION_RESULT -> {
                val reqId = intent.getIntExtra(PermissionProxyActivity.EXTRA_REQUEST_ID, -1)
                handleMediaPermissionResult(reqId)
            }

            ACTION_SCREEN_CAPTURE_RESULT -> {
                val reqId = intent.getIntExtra(PermissionProxyActivity.EXTRA_REQUEST_ID, -1)
                val resultCode = intent.getIntExtra(
                    PermissionProxyActivity.EXTRA_RESULT_CODE,
                    Activity.RESULT_CANCELED
                )
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(PermissionProxyActivity.EXTRA_PROJECTION_DATA)
                handleScreenCaptureResult(reqId, resultCode, data)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        sessions.forEach { session ->
            if (!session.isAttached) return@forEach
            clampBoundsAfterRotation(session)
            windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_MODERATE) {
            sessions.forEachIndexed { index, session ->
                if (index < sessions.lastIndex) {
                    session.webView.clearCache(false)
                }
            }
        }
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        stopScreenShareCapture(notifyJs = false)
        pendingWebPermissions.values.forEach {
            try {
                it.request.deny()
            } catch (_: Exception) {
            }
        }
        pendingWebPermissions.clear()
        detachStartMenuImmediate()
        detachTaskbar()
        sessions.toList().forEach { destroySessionViews(it) }
        sessions.clear()
        HubBridge.publishWindows(emptyList())
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun syncForegroundServiceNotification() {
        val notification = buildNotification(sessions.size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (sessions.any { it.usesAudioCapture } && hasPermission(Manifest.permission.RECORD_AUDIO)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (sessions.any { it.usesVideoCapture } && hasPermission(Manifest.permission.CAMERA)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (mediaProjection != null) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            try {
                startForeground(NOTIFICATION_ID, notification, types)
            } catch (_: SecurityException) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(windowCount: Int): Notification {
        val startIntent = Intent(this, FloatingWebService::class.java).apply {
            action = ACTION_TOGGLE_START_MENU
        }
        val startPendingIntent = PendingIntent.getService(
            this,
            0,
            startIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val exitIntent = Intent(this, FloatingWebService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val exitPendingIntent = PendingIntent.getService(
            this,
            1,
            exitIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val startAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_web),
            getString(R.string.notif_action_start),
            startPendingIntent
        ).build()

        val exitAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.notif_action_exit),
            exitPendingIntent
        ).build()

        val contentText = when (windowCount) {
            0 -> getString(R.string.notif_text_idle)
            1 -> getString(R.string.notif_text_single)
            else -> getString(R.string.notif_text_plural, windowCount)
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_web)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setContentIntent(startPendingIntent)
            .setOngoing(true)
            .addAction(startAction)
            .addAction(exitAction)
            .build()
    }

    private fun updateNotification() {
        syncForegroundServiceNotification()
    }

    // region Taskbar (Icon-Only)

    @SuppressLint("InflateParams")
    private fun ensureTaskbarAttached() {
        if (isTaskbarAttached) return

        val root = LayoutInflater.from(this).inflate(R.layout.overlay_taskbar, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            x = 0
            y = 0
        }

        taskbarRoot = root
        taskbarParams = params
        taskbarBar = root.findViewById(R.id.taskbarBar)
        tuckChip = root.findViewById(R.id.tuckChip)
        btnStopShareChip = root.findViewById(R.id.btnStopShareChip)
        taskPillsContainer = root.findViewById(R.id.taskPillsContainer)

        root.findViewById<View>(R.id.btnStart).setOnClickListener {
            if (isStartMenuOpen) hideStartMenu() else showStartMenu(focusSearch = false)
        }
        root.findViewById<View>(R.id.btnTuckTaskbar).setOnClickListener {
            if (isStartMenuOpen) hideStartMenu()
            setTaskbarTucked(true)
        }
        tuckChip?.setOnClickListener {
            setTaskbarTucked(false)
        }
        btnStopShareChip?.setOnClickListener {
            stopScreenShareCapture(notifyJs = true)
            Toast.makeText(this, R.string.screenshare_stopped, Toast.LENGTH_SHORT).show()
        }

        windowManager.addView(root, params)
        isTaskbarAttached = true
        refreshTaskbarPills()
    }

    private fun setTaskbarTucked(tuck: Boolean) {
        val root = taskbarRoot ?: return
        val params = taskbarParams ?: return
        if (!isTaskbarAttached || isTaskbarTucked == tuck) return

        isTaskbarTucked = tuck
        if (tuck) {
            taskbarBar?.visibility = View.GONE
            tuckChip?.visibility = View.VISIBLE
            params.width = WindowManager.LayoutParams.WRAP_CONTENT
            params.gravity = Gravity.BOTTOM or Gravity.END
            windowManager.updateViewLayout(root, params)
            if (animationsEnabled()) {
                tuckChip?.let {
                    it.alpha = 0f
                    it.animate().alpha(1f).setDuration(120L).setInterpolator(animInterpolator).start()
                }
            }
        } else {
            tuckChip?.visibility = View.GONE
            taskbarBar?.visibility = View.VISIBLE
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            windowManager.updateViewLayout(root, params)
            if (animationsEnabled()) {
                taskbarBar?.let {
                    it.alpha = 0f
                    it.translationY = dp(10).toFloat()
                    it.animate().alpha(1f).translationY(0f).setDuration(130L)
                        .setInterpolator(animInterpolator).start()
                }
            }
        }
    }

    private fun detachTaskbar() {
        val root = taskbarRoot ?: return
        if (isTaskbarAttached) {
            isTaskbarAttached = false
            try {
                windowManager.removeViewImmediate(root)
            } catch (_: IllegalArgumentException) {
            }
        }
        taskbarRoot = null
        taskbarParams = null
        taskbarBar = null
        tuckChip = null
        btnStopShareChip = null
        taskPillsContainer = null
    }

    private fun refreshTaskbarPills() {
        val container = taskPillsContainer ?: return
        container.removeAllViews()

        val topSession = sessions.lastOrNull { !it.isMinimized }
        val gap = dp(5)
        val iconTileW = dp(34)
        val iconTileH = dp(34)

        sessions.sortedBy { it.id }.forEach { session ->
            val isActive = !session.isMinimized && session === topSession
            val tile = FrameLayout(this).apply {
                setBackgroundResource(
                    if (isActive) R.drawable.bg_task_pill_active else R.drawable.bg_task_pill_idle
                )
                alpha = if (session.isMinimized) 0.72f else 1.0f
                layoutParams = LinearLayout.LayoutParams(iconTileW, iconTileH).apply {
                    marginEnd = gap
                }
            }

            val iconBmp = session.favicon
            if (iconBmp != null && !iconBmp.isRecycled) {
                val iv = ImageView(this).apply {
                    setImageBitmap(iconBmp)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                }
                tile.addView(iv)
            } else {
                val monogram = session.currentTitle.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "W"
                val tv = TextView(this).apply {
                    text = monogram
                    setTextColor(
                        getColor(if (isActive) R.color.stellar_glow else R.color.text_primary)
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                tile.addView(tv)
            }

            if (!session.isMinimized) {
                val indicator = View(this).apply {
                    setBackgroundColor(
                        getColor(if (isActive) R.color.stellar_glow else R.color.border_window)
                    )
                    layoutParams = FrameLayout.LayoutParams(
                        dp(if (isActive) 14 else 8),
                        dp(2),
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    ).apply { bottomMargin = dp(2) }
                }
                tile.addView(indicator)
            }

            tile.setOnClickListener {
                if (isStartMenuOpen) hideStartMenu()
                val topVisible = sessions.lastOrNull { !it.isMinimized }
                when {
                    session.isMinimized -> restoreFromBubble(session)
                    topVisible !== session -> bringSessionToFront(session)
                    else -> minimizeToBubble(session)
                }
            }
            tile.setOnLongClickListener {
                closeSession(session)
                true
            }
            container.addView(tile)
        }
    }

    // endregion

    // region Fullscreen Start Menu & Settings

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun showStartMenu(focusSearch: Boolean) {
        if (isTaskbarTucked) setTaskbarTucked(false)
        if (isStartMenuOpen && !isStartMenuClosing) return

        detachStartMenuImmediate()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        val root = LayoutInflater.from(this)
            .inflate(R.layout.overlay_start_menu, null) as OverlayRootLayout
        val card = root.findViewById<View>(R.id.startMenuCard)
        val appsPanel = root.findViewById<View>(R.id.startAppsPanel)
        val settingsPanel = root.findViewById<View>(R.id.startSettingsPanel)
        val searchBox = root.findViewById<EditText>(R.id.etStartSearch)
        val pinnedContainer = root.findViewById<LinearLayout>(R.id.pinnedWebContainer)
        val appsStatus = root.findViewById<TextView>(R.id.tvAppsStatus)
        val gvApps = root.findViewById<GridView>(R.id.gvApps)
        val btnCloseWebs = root.findViewById<View>(R.id.btnStartCloseWebs)

        startMenuRoot = root
        startMenuParams = params
        startMenuCard = card
        startAppsPanel = appsPanel
        startSettingsPanel = settingsPanel
        etStartSearch = searchBox
        pinnedWebContainer = pinnedContainer
        tvAppsStatus = appsStatus
        btnStartCloseWebs = btnCloseWebs

        val adapter = StartAppsAdapter()
        appsAdapter = adapter
        gvApps.adapter = adapter
        val cached = AppCatalog.getCachedApps()
        if (cached.isNotEmpty()) {
            adapter.submitApps(cached)
        } else {
            appsStatus.visibility = View.VISIBLE
            appsStatus.setText(R.string.start_loading_apps)
        }
        AppCatalog.loadAppsAsync(this, forceRefresh = true) { apps ->
            adapter.submitApps(apps)
            updateAppsStatusLabel()
        }

        renderPinnedWebApps()
        btnCloseWebs.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE

        root.findViewById<View>(R.id.btnStartClose).setOnClickListener { hideStartMenu() }
        root.findViewById<View>(R.id.btnStartSettings).setOnClickListener {
            val showingSettings = settingsPanel.visibility == View.VISIBLE
            switchStartSubPanel(showSettings = !showingSettings)
        }
        root.findViewById<View>(R.id.btnSettingsBack).setOnClickListener {
            switchStartSubPanel(showSettings = false)
        }

        searchBox.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                setStartMenuFocusable(true, view)
            }
            false
        }
        searchBox.setOnFocusChangeListener { view, hasFocus ->
            if (hasFocus) {
                setStartMenuFocusable(true, view)
            }
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                adapter.filter(s?.toString().orEmpty())
                updateAppsStatusLabel()
            }
        })
        searchBox.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isAction) {
                if (adapter.count > 0 && !looksLikeUrl(searchBox.text.toString())) {
                    launchInstalledApp(adapter.getItem(0))
                } else {
                    launchUrlFromStartMenu(searchBox.text.toString())
                }
                true
            } else {
                false
            }
        }

        root.findViewById<View>(R.id.btnStartGoWeb).setOnClickListener {
            launchUrlFromStartMenu(searchBox.text.toString())
        }
        root.findViewById<View>(R.id.btnStartPinUrl).setOnClickListener {
            val raw = searchBox.text.toString().trim()
            if (raw.isEmpty()) return@setOnClickListener
            val resolved = HubPrefs.resolveUrlInput(raw)
            val title = HubPrefs.deriveTitleFromUrl(resolved)
            HubPrefs.addCustomShortcut(
                this,
                ShortcutItem(title, resolved, desktopMode = HubPrefs.getDefaultDesktop(this), custom = true)
            )
            renderPinnedWebApps()
            Toast.makeText(this, R.string.pinned_msg, Toast.LENGTH_SHORT).show()
        }

        gvApps.setOnItemClickListener { _, _, position, _ ->
            launchInstalledApp(adapter.getItem(position))
        }
        gvApps.setOnItemLongClickListener { _, _, position, _ ->
            showAppOptionsDialog(adapter.getItem(position))
            true
        }

        root.findViewById<View>(R.id.btnStartDesktop).setOnClickListener {
            hideStartMenu()
            sessions.forEach { if (!it.isMinimized) minimizeToBubble(it) }
            openLauncherDesktop()
        }

        btnCloseWebs.setOnClickListener {
            closeAllWebSessions()
            hideStartMenu()
        }

        bindStartSettingsPanel(root)

        root.onBackPressed = {
            if (settingsPanel.visibility == View.VISIBLE) {
                switchStartSubPanel(showSettings = false)
            } else {
                hideStartMenu()
            }
            true
        }

        windowManager.addView(root, params)
        isStartMenuOpen = true
        isStartMenuClosing = false

        if (animationsEnabled()) {
            card.alpha = 0f
            card.translationY = dp(18).toFloat()
            card.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(140L)
                .setInterpolator(animInterpolator)
                .withEndAction {
                    if (focusSearch && isStartMenuOpen) {
                        setStartMenuFocusable(true, searchBox)
                    }
                }
                .start()
        } else {
            card.alpha = 1f
            card.translationY = 0f
            if (focusSearch) {
                searchBox.post { setStartMenuFocusable(true, searchBox) }
            }
        }
    }

    private fun switchStartSubPanel(showSettings: Boolean) {
        val apps = startAppsPanel ?: return
        val settings = startSettingsPanel ?: return
        setStartMenuFocusable(false)

        if (showSettings) {
            apps.visibility = View.GONE
            settings.visibility = View.VISIBLE
            if (animationsEnabled()) {
                settings.alpha = 0f
                settings.animate().alpha(1f).setDuration(120L).setInterpolator(animInterpolator).start()
            } else {
                settings.alpha = 1f
            }
        } else {
            settings.visibility = View.GONE
            apps.visibility = View.VISIBLE
            if (animationsEnabled()) {
                apps.alpha = 0f
                apps.animate().alpha(1f).setDuration(120L).setInterpolator(animInterpolator).start()
            } else {
                apps.alpha = 1f
            }
        }
    }

    private fun bindStartSettingsPanel(root: View) {
        val swAnimations = root.findViewById<Switch>(R.id.swAnimations)
        val swMinimizeTaskbarOnly = root.findViewById<Switch>(R.id.swMinimizeTaskbarOnly)
        val swDesktopDefault = root.findViewById<Switch>(R.id.swDesktopDefault)
        val swDarkWebsites = root.findViewById<Switch>(R.id.swDarkWebsites)
        val swAdBlocker = root.findViewById<Switch>(R.id.swAdBlocker)
        val tvZoomValue = root.findViewById<TextView>(R.id.tvSettingsZoomValue)
        val seekBubbleSize = root.findViewById<SeekBar>(R.id.seekSettingsBubbleSize)
        val tvBubbleValue = root.findViewById<TextView>(R.id.tvSettingsBubbleValue)
        val vBubblePreview = root.findViewById<TextView>(R.id.vSettingsBubblePreview)

        swAnimations.isChecked = HubPrefs.getAnimationsEnabled(this)
        swAnimations.setOnCheckedChangeListener { _, checked ->
            HubPrefs.setAnimationsEnabled(this, checked)
        }

        swMinimizeTaskbarOnly.isChecked = HubPrefs.getMinimizeToTaskbarOnly(this)
        swMinimizeTaskbarOnly.setOnCheckedChangeListener { _, checked ->
            HubPrefs.setMinimizeToTaskbarOnly(this, checked)
            sessions.filter { it.isMinimized }.forEach { applyBubbleAppearance(it) }
        }

        swDesktopDefault.isChecked = HubPrefs.getDefaultDesktop(this)
        swDesktopDefault.setOnCheckedChangeListener { _, checked ->
            HubPrefs.setDefaultDesktop(this, checked)
        }

        swDarkWebsites.isChecked = HubPrefs.getDarkWebsitesEnabled(this)
        swDarkWebsites.setOnCheckedChangeListener { _, checked ->
            HubPrefs.setDarkWebsitesEnabled(this, checked)
            sessions.forEach { session ->
                applyDarkModeToWebView(session)
                session.webView.reload()
            }
        }

        swAdBlocker.isChecked = HubPrefs.getAdBlockerEnabled(this)
        swAdBlocker.setOnCheckedChangeListener { _, checked ->
            HubPrefs.setAdBlockerEnabled(this, checked)
            sessions.forEach { session ->
                AdBlocker.applyCosmeticFilter(session.webView, checked)
                session.webView.reload()
            }
        }

        var currentDefaultZoom = HubPrefs.getDefaultZoom(this)
        tvZoomValue.text = "$currentDefaultZoom%"
        root.findViewById<View>(R.id.btnSettingsZoomOut).setOnClickListener {
            currentDefaultZoom = HubPrefs.stepZoom(currentDefaultZoom, -1)
            HubPrefs.setDefaultZoom(this, currentDefaultZoom)
            tvZoomValue.text = "$currentDefaultZoom%"
        }
        root.findViewById<View>(R.id.btnSettingsZoomIn).setOnClickListener {
            currentDefaultZoom = HubPrefs.stepZoom(currentDefaultZoom, +1)
            HubPrefs.setDefaultZoom(this, currentDefaultZoom)
            tvZoomValue.text = "$currentDefaultZoom%"
        }
        tvZoomValue.setOnClickListener {
            currentDefaultZoom = 100
            HubPrefs.setDefaultZoom(this, currentDefaultZoom)
            tvZoomValue.text = "100%"
        }

        fun updatePreview(sizeDp: Int) {
            tvBubbleValue.text = "${sizeDp}dp"
            val px = dp(sizeDp)
            vBubblePreview.layoutParams = vBubblePreview.layoutParams.apply {
                width = px
                height = px
            }
            vBubblePreview.setTextSize(TypedValue.COMPLEX_UNIT_SP, (sizeDp * 0.36f).coerceIn(8.5f, 18f))
            vBubblePreview.requestLayout()
        }

        val currentBubbleDp = HubPrefs.getBubbleSizeDp(this)
        seekBubbleSize.max = HubPrefs.MAX_BUBBLE_DP - HubPrefs.MIN_BUBBLE_DP
        seekBubbleSize.progress = currentBubbleDp - HubPrefs.MIN_BUBBLE_DP
        updatePreview(currentBubbleDp)

        seekBubbleSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sizeDp = HubPrefs.MIN_BUBBLE_DP + progress
                updatePreview(sizeDp)
                if (fromUser) {
                    HubPrefs.setBubbleSizeDp(this@FloatingWebService, sizeDp)
                    sessions.forEach { applyBubbleAppearance(it) }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        root.findViewById<Button>(R.id.btnSetDefaultLauncher).setOnClickListener {
            hideStartMenu()
            val homeIntent = Intent(Settings.ACTION_HOME_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                if (homeIntent.resolveActivity(packageManager) != null) {
                    startActivity(homeIntent)
                } else {
                    startActivity(fallback)
                }
            } catch (_: Exception) {
            }
        }

        root.findViewById<Button>(R.id.btnExitStellar).setOnClickListener {
            closeAllAndStopService()
        }
    }

    private fun renderPinnedWebApps() {
        val container = pinnedWebContainer ?: return
        container.removeAllViews()
        val items = HubPrefs.loadAllShortcuts(this)
        val gap = dp(8)

        items.forEach { item ->
            val chip = TextView(this).apply {
                text = when {
                    item.desktopMode -> "${item.title} · PC"
                    item.custom -> "${item.title} ★"
                    else -> item.title
                }
                setBackgroundResource(R.drawable.bg_tab_inactive)
                setTextColor(getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(34)
                ).apply { marginEnd = gap }

                setOnClickListener {
                    hideStartMenu()
                    val desktop = HubPrefs.getDefaultDesktop(this@FloatingWebService) || item.desktopMode
                    val zoom = HubPrefs.getDefaultZoom(this@FloatingWebService)
                    createFloatingWindow(item.url, item.title, desktop, zoom, loadImmediately = true)
                }
                setOnLongClickListener {
                    showPinnedWebOptionsDialog(item)
                    true
                }
            }
            container.addView(chip)
        }
    }

    private fun updateAppsStatusLabel() {
        val status = tvAppsStatus ?: return
        val adapter = appsAdapter ?: return
        if (adapter.count == 0) {
            status.visibility = View.VISIBLE
            status.setText(
                if (AppCatalog.getCachedApps().isEmpty()) {
                    R.string.start_loading_apps
                } else {
                    R.string.start_no_apps_match
                }
            )
        } else {
            status.visibility = View.GONE
        }
    }

    private fun looksLikeUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            (!trimmed.contains(' ') && trimmed.contains('.'))
    }

    private fun launchUrlFromStartMenu(rawInput: String) {
        val raw = rawInput.trim()
        val url = if (raw.isEmpty()) "https://duckduckgo.com" else HubPrefs.resolveUrlInput(raw)
        val title = HubPrefs.deriveTitleFromUrl(url)
        hideStartMenu()
        createFloatingWindow(
            url = url,
            title = title,
            desktopMode = HubPrefs.getDefaultDesktop(this),
            zoomPercent = HubPrefs.getDefaultZoom(this),
            loadImmediately = true
        )
    }

    private fun launchInstalledApp(app: InstalledApp) {
        hideStartMenu()
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(app.packageName, app.activityName)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.app_launch_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAppOptionsDialog(app: InstalledApp) {
        val options = arrayOf(
            getString(R.string.app_opt_open),
            getString(R.string.app_opt_info),
            getString(R.string.app_opt_uninstall)
        )
        try {
            val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(app.label)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> launchInstalledApp(app)
                        1 -> openAppInfo(app.packageName)
                        2 -> uninstallApp(app.packageName)
                    }
                }
                .setNegativeButton(R.string.btn_close, null)
            app.icon?.let { builder.setIcon(it) }
            val dialog = builder.create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
        } catch (_: Exception) {
        }
    }

    private fun showPinnedWebOptionsDialog(item: ShortcutItem) {
        val options = mutableListOf(
            getString(R.string.app_opt_open),
            getString(R.string.app_opt_open_desktop)
        )
        if (item.custom) {
            options.add(getString(R.string.app_opt_unpin))
        }
        try {
            val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(item.title)
                .setItems(options.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> {
                            hideStartMenu()
                            val desktop = HubPrefs.getDefaultDesktop(this) || item.desktopMode
                            val zoom = HubPrefs.getDefaultZoom(this)
                            createFloatingWindow(item.url, item.title, desktop, zoom, loadImmediately = true)
                        }
                        1 -> {
                            hideStartMenu()
                            val zoom = HubPrefs.getDefaultZoom(this)
                            createFloatingWindow(item.url, item.title, desktopMode = true, zoomPercent = zoom, loadImmediately = true)
                        }
                        2 -> {
                            HubPrefs.removeCustomShortcut(this, item.url)
                            renderPinnedWebApps()
                        }
                    }
                }
                .setNegativeButton(R.string.btn_close, null)
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
        } catch (_: Exception) {
        }
    }

    private fun openAppInfo(packageName: String) {
        hideStartMenu()
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.app_launch_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun uninstallApp(packageName: String) {
        hideStartMenu()
        try {
            val intent = Intent(Intent.ACTION_DELETE).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.app_launch_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setStartMenuFocusable(focusable: Boolean, target: View? = null) {
        val root = startMenuRoot ?: return
        val params = startMenuParams ?: return
        if (!isStartMenuOpen) return

        if (focusable) {
            unfocusAllSessions()
        }

        val currentlyFocusable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        if (currentlyFocusable != focusable) {
            if (focusable) {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            } else {
                hideKeyboard(root)
                root.clearFocus()
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            windowManager.updateViewLayout(root, params)
        }

        if (focusable && target != null) {
            target.requestFocus()
            if (target is EditText) {
                target.post {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun hideStartMenu() {
        if (!isStartMenuOpen || isStartMenuClosing) return
        setStartMenuFocusable(false)

        val card = startMenuCard
        if (card != null && animationsEnabled()) {
            isStartMenuClosing = true
            card.animate()
                .alpha(0f)
                .translationY(dp(12).toFloat())
                .setDuration(110L)
                .setInterpolator(animInterpolator)
                .withEndAction { detachStartMenuImmediate() }
                .start()
        } else {
            detachStartMenuImmediate()
        }
    }

    private fun detachStartMenuImmediate() {
        val root = startMenuRoot
        if (root != null && isStartMenuOpen) {
            try {
                windowManager.removeViewImmediate(root)
            } catch (_: IllegalArgumentException) {
            }
        }
        isStartMenuOpen = false
        isStartMenuClosing = false
        startMenuRoot = null
        startMenuParams = null
        startMenuCard = null
        startAppsPanel = null
        startSettingsPanel = null
        etStartSearch = null
        pinnedWebContainer = null
        tvAppsStatus = null
        btnStartCloseWebs = null
        appsAdapter = null
    }

    // endregion

    // region WebRTC Mic / Camera / Screen Share

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun handleWebPermissionRequest(
        session: FloatingWindowSession,
        request: PermissionRequest
    ) {
        val resources = request.resources ?: emptyArray()
        val missing = ArrayList<String>()

        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources &&
            !hasPermission(Manifest.permission.RECORD_AUDIO)
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in resources &&
            !hasPermission(Manifest.permission.CAMERA)
        ) {
            missing.add(Manifest.permission.CAMERA)
        }

        if (missing.isEmpty()) {
            grantWebResources(session, request)
            return
        }

        val reqId = nextPermRequestId++
        pendingWebPermissions[reqId] = PendingWebPermission(session.id, request)
        val proxyIntent = Intent(this, PermissionProxyActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_WEB_MEDIA_PERMS)
            putExtra(PermissionProxyActivity.EXTRA_REQUEST_ID, reqId)
            putExtra(PermissionProxyActivity.EXTRA_PERMISSIONS, missing.toTypedArray())
        }
        startActivity(proxyIntent)
    }

    private fun handleMediaPermissionResult(reqId: Int) {
        val pending = pendingWebPermissions.remove(reqId) ?: return
        val session = sessions.find { it.id == pending.sessionId }
        if (session == null) {
            try {
                pending.request.deny()
            } catch (_: Exception) {
            }
            return
        }
        grantWebResources(session, pending.request)
    }

    private fun grantWebResources(session: FloatingWindowSession, request: PermissionRequest) {
        val allowed = ArrayList<String>()
        for (res in request.resources.orEmpty()) {
            when (res) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                    if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                        session.usesAudioCapture = true
                        allowed.add(res)
                    }
                }

                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (hasPermission(Manifest.permission.CAMERA)) {
                        session.usesVideoCapture = true
                        allowed.add(res)
                    }
                }

                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> allowed.add(res)
            }
        }

        if (allowed.isNotEmpty()) {
            syncForegroundServiceNotification()
            try {
                request.grant(allowed.toTypedArray())
            } catch (_: Exception) {
            }
        } else {
            try {
                request.deny()
            } catch (_: Exception) {
            }
        }
    }

    private fun beginScreenSharePrompt(sessionId: Int) {
        if (sessions.none { it.id == sessionId }) return
        pendingScreenShareSessionId = sessionId
        val reqId = nextPermRequestId++
        val proxyIntent = Intent(this, PermissionProxyActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_SCREEN_CAPTURE)
            putExtra(PermissionProxyActivity.EXTRA_REQUEST_ID, reqId)
        }
        startActivity(proxyIntent)
    }

    private fun handleScreenCaptureResult(reqId: Int, resultCode: Int, data: Intent?) {
        val targetId = pendingScreenShareSessionId
        pendingScreenShareSessionId = -1
        val session = sessions.find { it.id == targetId }

        if (resultCode != Activity.RESULT_OK || data == null || session == null) {
            session?.webView?.evaluateJavascript(
                "window.__stellarOnScreenError && window.__stellarOnScreenError('Screen capture denied');",
                null
            )
            return
        }

        stopScreenShareCapture(notifyJs = false)

        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // Android 14 requires MEDIA_PROJECTION foreground service type active before getMediaProjection
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (sessions.any { it.usesAudioCapture } && hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (sessions.any { it.usesVideoCapture } && hasPermission(Manifest.permission.CAMERA)) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                startForeground(NOTIFICATION_ID, buildNotification(sessions.size), types)
            }

            val mp = mpm.getMediaProjection(resultCode, data) ?: run {
                session.webView.evaluateJavascript(
                    "window.__stellarOnScreenError && window.__stellarOnScreenError('Screen capture unavailable');",
                    null
                )
                return
            }

            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post { stopScreenShareCapture(notifyJs = true) }
                }
            }
            mp.registerCallback(cb, mainHandler)

            val dm = resources.displayMetrics
            val capW = 360
            val capH = (capW * (dm.heightPixels.toFloat() / dm.widthPixels.coerceAtLeast(1)))
                .roundToInt()
                .coerceIn(320, 760)

            val thread = HandlerThread("StellarScreenCapture").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)

            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastFrameSentMs < 100L) return@setOnImageAvailableListener
                    lastFrameSentMs = now

                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * capW
                    val rawBmp = Bitmap.createBitmap(
                        capW + rowPadding / pixelStride,
                        capH,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBmp.copyPixelsFromBuffer(buffer)
                    val cropped = if (rowPadding > 0) {
                        Bitmap.createBitmap(rawBmp, 0, 0, capW, capH).also { rawBmp.recycle() }
                    } else {
                        rawBmp
                    }

                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 55, out)
                    cropped.recycle()
                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)

                    mainHandler.post {
                        val target = sessions.find { it.id == activeScreenShareSessionId } ?: return@post
                        target.webView.evaluateJavascript(
                            "window.__stellarOnScreenFrame && window.__stellarOnScreenFrame('data:image/jpeg;base64,$b64');",
                            null
                        )
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)

            val vd = mp.createVirtualDisplay(
                "StellarScreenShare",
                capW,
                capH,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            mediaProjection = mp
            projectionCallback = cb
            virtualDisplay = vd
            imageReader = reader
            captureThread = thread
            captureHandler = handler
            activeScreenShareSessionId = session.id
            btnStopShareChip?.visibility = View.VISIBLE

            session.webView.evaluateJavascript(
                "window.__stellarOnScreenStarted && window.__stellarOnScreenStarted();",
                null
            )
        } catch (e: Exception) {
            stopScreenShareCapture(notifyJs = false)
            session.webView.evaluateJavascript(
                "window.__stellarOnScreenError && window.__stellarOnScreenError('Screen capture failed');",
                null
            )
        }
    }

    private fun stopScreenShareCapture(notifyJs: Boolean) {
        val prevId = activeScreenShareSessionId
        activeScreenShareSessionId = -1
        btnStopShareChip?.visibility = View.GONE

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            projectionCallback?.let { cb -> mediaProjection?.unregisterCallback(cb) }
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        projectionCallback = null
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null

        syncForegroundServiceNotification()

        if (notifyJs && prevId != -1) {
            sessions.find { it.id == prevId }?.webView?.evaluateJavascript(
                "window.__stellarOnScreenError && window.__stellarOnScreenError('Stopped');",
                null
            )
        }
    }

    private fun injectScreenShareShim(session: FloatingWindowSession) {
        val url = session.currentUrl
        if (!(url.startsWith("https://") || url.startsWith("http://localhost") || url.startsWith("http://127.0.0.1"))) {
            return
        }
        val js = """
            (function() {
                if (window.__stellarSharePatched || !navigator.mediaDevices || !window.StellarScreenBridge) return;
                window.__stellarSharePatched = true;
                var activeCanvas = null, activeCtx = null, activeStream = null;
                var pendingResolve = null, pendingReject = null;
                window.__stellarOnScreenStarted = function() {
                    if (!pendingResolve) return;
                    try {
                        activeCanvas = document.createElement('canvas');
                        activeCanvas.width = 360;
                        activeCanvas.height = 640;
                        activeCtx = activeCanvas.getContext('2d');
                        activeCtx.fillStyle = '#070D0B';
                        activeCtx.fillRect(0, 0, 360, 640);
                        activeStream = activeCanvas.captureStream(10);
                        var track = activeStream.getVideoTracks()[0];
                        if (track) {
                            var origStop = track.stop.bind(track);
                            track.stop = function() {
                                try { window.StellarScreenBridge.stopScreenShare(); } catch(e) {}
                                origStop();
                            };
                            track.addEventListener('ended', function() {
                                try { window.StellarScreenBridge.stopScreenShare(); } catch(e) {}
                            });
                        }
                        var res = pendingResolve; pendingResolve = null; pendingReject = null;
                        res(activeStream);
                    } catch (err) {
                        var rej = pendingReject; pendingResolve = null; pendingReject = null;
                        if (rej) rej(err);
                    }
                };
                window.__stellarOnScreenError = function(msg) {
                    if (pendingReject) {
                        var rej = pendingReject; pendingResolve = null; pendingReject = null;
                        rej(new DOMException(msg || 'Screen share stopped', 'NotAllowedError'));
                    }
                };
                window.__stellarOnScreenFrame = function(dataUrl) {
                    if (!activeCtx || !activeCanvas) return;
                    var img = new Image();
                    img.onload = function() {
                        if (activeCanvas.width !== img.width || activeCanvas.height !== img.height) {
                            activeCanvas.width = img.width;
                            activeCanvas.height = img.height;
                        }
                        activeCtx.drawImage(img, 0, 0);
                    };
                    img.src = dataUrl;
                };
                navigator.mediaDevices.getDisplayMedia = function() {
                    return new Promise(function(resolve, reject) {
                        pendingResolve = resolve;
                        pendingReject = reject;
                        window.StellarScreenBridge.requestScreenShare();
                    });
                };
            })();
        """.trimIndent()
        session.webView.evaluateJavascript(js, null)
    }

    // endregion

    // region Floating Web Windows

    @SuppressLint("InflateParams")
    private fun createFloatingWindow(
        url: String,
        title: String,
        desktopMode: Boolean,
        zoomPercent: Int,
        loadImmediately: Boolean
    ): FloatingWindowSession? {
        if (sessions.size >= MAX_WINDOWS) {
            Toast.makeText(
                this,
                getString(R.string.max_windows_msg, MAX_WINDOWS),
                Toast.LENGTH_SHORT
            ).show()
            return null
        }

        val dm = resources.displayMetrics
        val width = (dm.widthPixels * 0.88f).roundToInt().coerceIn(minWidthPx(), maxWidthPx())
        val height = (dm.heightPixels * 0.54f).roundToInt().coerceIn(minHeightPx(), maxHeightPx())
        val cascade = (sessions.size % 5) * dp(18)
        val baseX = ((dm.widthPixels - width) / 2).coerceAtLeast(0)
        val baseY = dp(32)
        val posX = (baseX + cascade).coerceIn(0, (dm.widthPixels - dp(64)).coerceAtLeast(0))
        val posY = (baseY + cascade).coerceIn(0, (dm.heightPixels - dp(96)).coerceAtLeast(0))

        val params = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = posX
            y = posY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        val overlayRoot = LayoutInflater.from(this)
            .inflate(R.layout.overlay_floating_web, null) as OverlayRootLayout
        val windowContainer = overlayRoot.findViewById<LinearLayout>(R.id.windowContainer)
        windowContainer.clipToOutline = true
        val bubbleView = overlayRoot.findViewById<View>(R.id.bubbleView)
        val tvBubbleBadge = overlayRoot.findViewById<TextView>(R.id.tvBubbleBadge)
        val topBar = overlayRoot.findViewById<DraggableBarLayout>(R.id.topBar)
        val tvWindowTitle = overlayRoot.findViewById<TextView>(R.id.tvWindowTitle)
        val btnZoomOut = overlayRoot.findViewById<TextView>(R.id.btnZoomOut)
        val tvZoomLabel = overlayRoot.findViewById<TextView>(R.id.tvZoomLabel)
        val btnZoomIn = overlayRoot.findViewById<TextView>(R.id.btnZoomIn)
        val btnDesktop = overlayRoot.findViewById<TextView>(R.id.btnDesktop)
        val btnUnfocus = overlayRoot.findViewById<TextView>(R.id.btnUnfocus)
        val btnFullscreen = overlayRoot.findViewById<ImageView>(R.id.btnFullscreen)
        val urlBar = overlayRoot.findViewById<LinearLayout>(R.id.urlBar)
        val etUrl = overlayRoot.findViewById<EditText>(R.id.etUrl)
        val pageProgress = overlayRoot.findViewById<ProgressBar>(R.id.pageProgress)
        val webViewContainer = overlayRoot.findViewById<FrameLayout>(R.id.webViewContainer)
        val resizeHandle = overlayRoot.findViewById<ImageView>(R.id.resizeHandle)

        val webView = WebView(createWebViewContext()).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isFocusable = true
            isFocusableInTouchMode = true
        }
        webViewContainer.addView(webView)

        val clampedZoom = zoomPercent.coerceIn(
            HubPrefs.ZOOM_STEPS.first(),
            HubPrefs.ZOOM_STEPS.last()
        )
        val session = FloatingWindowSession(
            id = nextWindowId++,
            windowParams = params,
            overlayRoot = overlayRoot,
            windowContainer = windowContainer,
            bubbleView = bubbleView,
            tvBubbleBadge = tvBubbleBadge,
            topBar = topBar,
            tvWindowTitle = tvWindowTitle,
            btnZoomOut = btnZoomOut,
            tvZoomLabel = tvZoomLabel,
            btnZoomIn = btnZoomIn,
            btnDesktop = btnDesktop,
            btnUnfocus = btnUnfocus,
            btnFullscreen = btnFullscreen,
            urlBar = urlBar,
            etUrl = etUrl,
            pageProgress = pageProgress,
            webViewContainer = webViewContainer,
            resizeHandle = resizeHandle,
            webView = webView,
            isDesktopMode = desktopMode,
            zoomPercent = clampedZoom,
            currentTitle = title,
            currentUrl = url,
            savedX = posX,
            savedY = posY,
            savedWidth = width,
            savedHeight = height
        )

        configureWebView(session)
        applyDarkModeToWebView(session)
        bindSessionControls(session)
        applyBubbleAppearance(session)
        updateWindowHeaderUi(session)
        updateUnfocusButtonState(session, false)

        windowManager.addView(overlayRoot, params)
        session.isAttached = true
        sessions.add(session)

        if (animationsEnabled()) {
            windowContainer.alpha = 0f
            windowContainer.scaleX = 0.96f
            windowContainer.scaleY = 0.96f
            windowContainer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(130L)
                .setInterpolator(animInterpolator)
                .start()
        }

        if (loadImmediately && url != "about:blank") {
            etUrl.setText(url)
            webView.loadUrl(url)
        }

        updateNotification()
        publishHubState()
        return session
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun configureWebView(session: FloatingWindowSession) {
        val webView = session.webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = if (session.isDesktopMode) DESKTOP_USER_AGENT else defaultMobileUserAgent
            textZoom = if (session.zoomPercent > 100) session.zoomPercent else 100
        }

        webView.addJavascriptInterface(StellarScreenBridge(session.id), "StellarScreenBridge")

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (HubPrefs.getAdBlockerEnabled(this@FloatingWebService) &&
                    AdBlocker.shouldBlock(request)
                ) {
                    return AdBlocker.emptyResponse()
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                session.pageProgress.visibility = View.GONE
                if (!url.isNullOrBlank() && url != "about:blank") {
                    session.currentUrl = url
                    if (!session.etUrl.hasFocus()) {
                        session.etUrl.setText(url)
                    }
                    if (session.currentTitle.isBlank() || session.currentTitle == "Web") {
                        session.currentTitle = HubPrefs.deriveTitleFromUrl(url)
                    }
                    updateWindowHeaderUi(session)
                    publishHubState()
                }
                applyZoomAndViewport(session)
                applyLegacyDarkCssIfNeeded(session)
                AdBlocker.applyCosmeticFilter(
                    session.webView,
                    HubPrefs.getAdBlockerEnabled(this@FloatingWebService)
                )
                injectScreenShareShim(session)
                CookieManager.getInstance().flush()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    session.pageProgress.visibility = View.VISIBLE
                    session.pageProgress.progress = newProgress
                } else {
                    session.pageProgress.visibility = View.GONE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val cleaned = title?.trim().orEmpty()
                if (cleaned.isNotEmpty() && cleaned != "about:blank") {
                    session.currentTitle = cleaned
                    updateWindowHeaderUi(session)
                    publishHubState()
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null && !icon.isRecycled) {
                    session.favicon = icon
                    refreshTaskbarPills()
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                handleWebPermissionRequest(session, request)
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request == null) return
                pendingWebPermissions.entries.removeAll { it.value.request == request }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (!isUserGesture) return false
                val newSession = createFloatingWindow(
                    url = "about:blank",
                    title = "Web",
                    desktopMode = session.isDesktopMode,
                    zoomPercent = session.zoomPercent,
                    loadImmediately = false
                ) ?: return false

                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = newSession.webView
                resultMsg.sendToTarget()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean = showOverlayJsDialog(message, result, isConfirm = false)

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean = showOverlayJsDialog(message, result, isConfirm = true)

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }
        }

        webView.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                if (isStartMenuOpen) hideStartMenu()
                setSessionFocusable(session, true, view)
            }
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindSessionControls(session: FloatingWindowSession) {
        session.tvWindowTitle.setOnClickListener {
            session.urlBar.visibility =
                if (session.urlBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        session.btnZoomOut.setOnClickListener {
            session.zoomPercent = HubPrefs.stepZoom(session.zoomPercent, -1)
            updateWindowHeaderUi(session)
            applyZoomAndViewport(session)
            publishHubState()
        }

        session.btnZoomIn.setOnClickListener {
            session.zoomPercent = HubPrefs.stepZoom(session.zoomPercent, +1)
            updateWindowHeaderUi(session)
            applyZoomAndViewport(session)
            publishHubState()
        }

        session.tvZoomLabel.setOnClickListener {
            session.zoomPercent = 100
            updateWindowHeaderUi(session)
            applyZoomAndViewport(session)
            publishHubState()
        }

        session.btnDesktop.setOnClickListener {
            session.isDesktopMode = !session.isDesktopMode
            session.webView.settings.userAgentString =
                if (session.isDesktopMode) DESKTOP_USER_AGENT else defaultMobileUserAgent
            updateWindowHeaderUi(session)
            publishHubState()
            session.webView.reload()
        }

        session.btnUnfocus.setOnClickListener { setSessionFocusable(session, false) }
        session.overlayRoot.findViewById<View>(R.id.btnMinimize)
            .setOnClickListener { minimizeToBubble(session) }
        session.btnFullscreen.setOnClickListener { toggleFullscreen(session) }
        session.overlayRoot.findViewById<View>(R.id.btnClose)
            .setOnClickListener { closeSession(session) }

        session.overlayRoot.findViewById<View>(R.id.btnBack).setOnClickListener {
            if (session.webView.canGoBack()) {
                session.webView.goBack()
            }
        }
        session.overlayRoot.findViewById<View>(R.id.btnReload).setOnClickListener {
            session.webView.reload()
        }
        session.overlayRoot.findViewById<View>(R.id.btnGo).setOnClickListener {
            submitUrlInput(session, inNewWindow = false)
        }
        session.overlayRoot.findViewById<View>(R.id.btnNewWin).setOnClickListener {
            submitUrlInput(session, inNewWindow = true)
        }
        session.overlayRoot.findViewById<View>(R.id.btnOpenHub).setOnClickListener {
            setSessionFocusable(session, false)
            if (isStartMenuOpen) hideStartMenu() else showStartMenu(focusSearch = false)
        }

        session.etUrl.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                if (isStartMenuOpen) hideStartMenu()
                setSessionFocusable(session, true, view)
            }
            false
        }
        session.etUrl.setOnFocusChangeListener { view, hasFocus ->
            if (hasFocus) {
                setSessionFocusable(session, true, view)
            }
        }
        session.etUrl.setOnEditorActionListener { _, actionId, event ->
            val isGo = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isGo) {
                submitUrlInput(session, inNewWindow = false)
                true
            } else {
                false
            }
        }

        session.overlayRoot.onTouchUp = {
            session.overlayRoot.post { bringSessionToFront(session) }
        }

        session.overlayRoot.onBackPressed = {
            when {
                session.urlBar.visibility == View.VISIBLE && session.etUrl.hasFocus() -> {
                    setSessionFocusable(session, false)
                    true
                }

                session.webView.canGoBack() -> {
                    session.webView.goBack()
                    true
                }

                isSessionFocusable(session) -> {
                    setSessionFocusable(session, false)
                    true
                }

                else -> false
            }
        }

        setupTopBarDrag(session)
        setupResizeHandle(session)
        setupBubbleTouch(session)
    }

    private fun setupTopBarDrag(session: FloatingWindowSession) {
        var dragX = 0f
        var dragY = 0f

        session.topBar.dragListener = object : DraggableBarLayout.DragListener {
            override fun onDragStart() {
                setSessionFocusable(session, false)
                dragX = session.windowParams.x.toFloat()
                dragY = session.windowParams.y.toFloat()
            }

            override fun onDragBy(dx: Float, dy: Float) {
                if (!session.isAttached || session.isMinimized || session.isFullscreen) return
                val dm = resources.displayMetrics
                val minX = (-session.windowParams.width + dp(80)).coerceAtMost(0)
                val maxX = (dm.widthPixels - dp(48)).coerceAtLeast(0)
                val maxY = (dm.heightPixels - dp(80)).coerceAtLeast(0)
                dragX = (dragX + dx).coerceIn(minX.toFloat(), maxX.toFloat())
                dragY = (dragY + dy).coerceIn(0f, maxY.toFloat())
                session.windowParams.x = dragX.roundToInt()
                session.windowParams.y = dragY.roundToInt()
                session.savedX = session.windowParams.x
                session.savedY = session.windowParams.y
                windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
            }

            override fun onDragEnd() = Unit
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupResizeHandle(session: FloatingWindowSession) {
        var startRawX = 0f
        var startRawY = 0f
        var startW = 0
        var startH = 0

        session.resizeHandle.setOnTouchListener { _, event ->
            if (!session.isAttached || session.isMinimized) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    setSessionFocusable(session, false)
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startW = session.windowParams.width
                    startH = session.windowParams.height
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val newW = (startW + (event.rawX - startRawX).roundToInt())
                        .coerceIn(minWidthPx(), maxWidthPx())
                    val newH = (startH + (event.rawY - startRawY).roundToInt())
                        .coerceIn(minHeightPx(), maxHeightPx())
                    session.windowParams.width = newW
                    session.windowParams.height = newH
                    session.savedWidth = newW
                    session.savedHeight = newH
                    windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    applyZoomAndViewport(session)
                    true
                }

                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupBubbleTouch(session: FloatingWindowSession) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        session.bubbleView.setOnTouchListener { _, event ->
            if (!session.isAttached || !session.isMinimized) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = session.windowParams.x
                    startY = session.windowParams.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        moved = true
                    }
                    if (moved) {
                        val dm = resources.displayMetrics
                        val bubbleSize = bubbleSizePx()
                        session.windowParams.x = (startX + dx.roundToInt())
                            .coerceIn(0, (dm.widthPixels - bubbleSize).coerceAtLeast(0))
                        session.windowParams.y = (startY + dy.roundToInt())
                            .coerceIn(0, (dm.heightPixels - bubbleSize - dp(48)).coerceAtLeast(0))
                        windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        restoreFromBubble(session)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun createWebViewContext(): android.content.Context {
        val nightMode = if (HubPrefs.getDarkWebsitesEnabled(this)) {
            Configuration.UI_MODE_NIGHT_YES
        } else {
            Configuration.UI_MODE_NIGHT_NO
        }
        val nightConfig = Configuration(resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        }
        return ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault).apply {
            applyOverrideConfiguration(nightConfig)
        }
    }

    private fun applyDarkModeToWebView(session: FloatingWindowSession) {
        val darkEnabled = HubPrefs.getDarkWebsitesEnabled(this)
        val wv = session.webView
        wv.setBackgroundColor(
            if (darkEnabled) getColor(R.color.bg_app) else android.graphics.Color.WHITE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wv.settings.setAlgorithmicDarkeningAllowed(darkEnabled)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            wv.settings.forceDark = if (darkEnabled) {
                WebSettings.FORCE_DARK_ON
            } else {
                WebSettings.FORCE_DARK_OFF
            }
        } else if (!darkEnabled) {
            wv.evaluateJavascript(
                "var s=document.getElementById('__stellar_dark_css');if(s)s.remove();",
                null
            )
        }
    }

    private fun applyLegacyDarkCssIfNeeded(session: FloatingWindowSession) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        if (!HubPrefs.getDarkWebsitesEnabled(this)) return

        val js = """
            (function() {
                if (document.getElementById('__stellar_dark_css')) return;
                var bg = getComputedStyle(document.body || document.documentElement).backgroundColor;
                var m = bg && bg.match(/\d+/g);
                var lum = 255;
                if (m && m.length >= 3) {
                    var a = m.length >= 4 ? parseFloat(m[3]) : 1;
                    lum = a === 0 ? 255 : (0.299 * m[0] + 0.587 * m[1] + 0.114 * m[2]);
                }
                if (lum < 140) return;
                var st = document.createElement('style');
                st.id = '__stellar_dark_css';
                st.textContent = 'html{filter:invert(0.9) hue-rotate(180deg);background:#070D0B!important;}img,video,picture,canvas,svg{filter:invert(1) hue-rotate(180deg);}';
                (document.head || document.documentElement).appendChild(st);
            })();
        """.trimIndent()
        session.webView.evaluateJavascript(js, null)
    }

    private fun updateWindowHeaderUi(session: FloatingWindowSession) {
        val title = session.currentTitle.ifBlank { "Web" }
        session.tvWindowTitle.text = title
        session.tvBubbleBadge.text = title.firstOrNull()?.uppercaseChar()?.toString() ?: "W"
        session.tvZoomLabel.text = "${session.zoomPercent}%"
        session.tvZoomLabel.setTextColor(
            getColor(
                if (session.zoomPercent != 100) R.color.text_primary else R.color.text_secondary
            )
        )
        session.btnDesktop.setBackgroundResource(
            if (session.isDesktopMode) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive
        )
        session.btnFullscreen.setBackgroundResource(
            if (session.isFullscreen) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive
        )
        session.btnFullscreen.setImageResource(
            if (session.isFullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
        )
    }

    private fun applyZoomAndViewport(session: FloatingWindowSession) {
        val wv = session.webView
        wv.settings.textZoom = if (session.zoomPercent > 100) session.zoomPercent else 100

        if (session.isDesktopMode || session.zoomPercent < 100) {
            val baseWidth = if (session.isDesktopMode) {
                1024f
            } else {
                val px = if (wv.width > 0) wv.width else session.savedWidth
                (px / resources.displayMetrics.density).coerceAtLeast(260f)
            }
            val targetWidth = if (session.zoomPercent < 100) {
                (baseWidth * 100f / session.zoomPercent).roundToInt().coerceAtMost(3200)
            } else {
                baseWidth.roundToInt()
            }

            val js = """
                (function() {
                    var m = document.querySelector('meta[name="viewport"]');
                    if (!m) {
                        m = document.createElement('meta');
                        m.name = 'viewport';
                        (document.head || document.documentElement).appendChild(m);
                    }
                    m.setAttribute('content', 'width=$targetWidth, user-scalable=yes');
                })();
            """.trimIndent()
            wv.evaluateJavascript(js, null)
            session.viewportOverridden = true
        } else if (session.viewportOverridden) {
            val restoreJs = """
                (function() {
                    var m = document.querySelector('meta[name="viewport"]');
                    if (m) {
                        m.setAttribute('content', 'width=device-width, initial-scale=1.0, user-scalable=yes');
                    }
                })();
            """.trimIndent()
            wv.evaluateJavascript(restoreJs, null)
            session.viewportOverridden = false
        }
    }

    private fun submitUrlInput(session: FloatingWindowSession, inNewWindow: Boolean) {
        val raw = session.etUrl.text.toString().trim()
        if (raw.isEmpty()) return

        val resolved = HubPrefs.resolveUrlInput(raw)
        val title = HubPrefs.deriveTitleFromUrl(resolved)
        setSessionFocusable(session, false)

        if (inNewWindow) {
            createFloatingWindow(
                url = resolved,
                title = title,
                desktopMode = session.isDesktopMode,
                zoomPercent = session.zoomPercent,
                loadImmediately = true
            )
        } else {
            session.currentUrl = resolved
            session.currentTitle = title
            session.favicon = null
            updateWindowHeaderUi(session)
            session.webView.loadUrl(resolved)
            publishHubState()
        }
    }

    private fun minimizeToBubble(session: FloatingWindowSession) {
        if (!session.isAttached || session.isMinimized) return
        setSessionFocusable(session, false)
        CookieManager.getInstance().flush()

        if (!session.isFullscreen) {
            session.savedX = session.windowParams.x
            session.savedY = session.windowParams.y
            session.savedWidth = session.windowParams.width
            session.savedHeight = session.windowParams.height
        }

        session.isMinimized = true
        session.windowContainer.animate().cancel()
        session.windowContainer.alpha = 1f
        session.windowContainer.scaleX = 1f
        session.windowContainer.scaleY = 1f
        session.windowContainer.visibility = View.GONE
        applyBubbleAppearance(session)
        publishHubState()
    }

    private fun applyBubbleAppearance(session: FloatingWindowSession) {
        val taskbarOnly = HubPrefs.getMinimizeToTaskbarOnly(this)
        val sizeDp = HubPrefs.getBubbleSizeDp(this)
        val sizePx = dp(sizeDp)

        session.bubbleView.layoutParams = session.bubbleView.layoutParams.apply {
            width = sizePx
            height = sizePx
        }
        session.tvBubbleBadge.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (sizeDp * 0.36f).coerceIn(8.5f, 18f)
        )
        session.bubbleView.requestLayout()

        if (session.isMinimized && session.isAttached) {
            if (taskbarOnly) {
                session.bubbleView.visibility = View.GONE
                session.overlayRoot.visibility = View.GONE
                session.windowParams.width = 1
                session.windowParams.height = 1
                session.windowParams.flags =
                    session.windowParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
            } else {
                session.overlayRoot.visibility = View.VISIBLE
                session.bubbleView.visibility = View.VISIBLE
                session.windowParams.flags =
                    session.windowParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                val dm = resources.displayMetrics
                session.windowParams.width = sizePx
                session.windowParams.height = sizePx
                session.windowParams.x =
                    session.savedX.coerceIn(0, (dm.widthPixels - sizePx).coerceAtLeast(0))
                session.windowParams.y =
                    session.savedY.coerceIn(0, (dm.heightPixels - sizePx - dp(48)).coerceAtLeast(0))
                windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
            }
        }
    }

    private fun restoreFromBubble(session: FloatingWindowSession) {
        if (!session.isAttached || !session.isMinimized) return
        session.isMinimized = false
        session.windowContainer.animate().cancel()
        session.overlayRoot.visibility = View.VISIBLE
        session.bubbleView.visibility = View.GONE
        session.windowContainer.visibility = View.VISIBLE
        session.windowParams.flags =
            session.windowParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        session.resizeHandle.visibility = if (session.isFullscreen) View.GONE else View.VISIBLE

        clampBoundsAfterRotation(session)
        windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
        bringSessionToFront(session)

        if (animationsEnabled()) {
            session.windowContainer.alpha = 0f
            session.windowContainer.scaleX = 0.96f
            session.windowContainer.scaleY = 0.96f
            session.windowContainer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(120L)
                .setInterpolator(animInterpolator)
                .start()
        } else {
            session.windowContainer.alpha = 1f
            session.windowContainer.scaleX = 1f
            session.windowContainer.scaleY = 1f
        }

        session.webView.post { applyZoomAndViewport(session) }
        publishHubState()
    }

    private fun toggleFullscreen(session: FloatingWindowSession) {
        if (!session.isAttached || session.isMinimized) return
        if (!session.isFullscreen) {
            session.savedX = session.windowParams.x
            session.savedY = session.windowParams.y
            session.savedWidth = session.windowParams.width
            session.savedHeight = session.windowParams.height
            session.isFullscreen = true
            session.resizeHandle.visibility = View.GONE
            clampBoundsAfterRotation(session)
            windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
            bringSessionToFront(session)
        } else {
            session.isFullscreen = false
            session.resizeHandle.visibility = View.VISIBLE
            clampBoundsAfterRotation(session)
            windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
        }
        updateWindowHeaderUi(session)
        session.webView.post { applyZoomAndViewport(session) }
        publishHubState()
    }

    private fun focusWindowSession(session: FloatingWindowSession) {
        if (session.isMinimized) {
            restoreFromBubble(session)
        } else {
            bringSessionToFront(session)
        }
    }

    private fun bringSessionToFront(session: FloatingWindowSession) {
        if (!session.isAttached || session.isMinimized || !sessions.contains(session)) return
        if (sessions.lastOrNull() === session) return

        val wasFocusable = isSessionFocusable(session)
        val focusedChild = if (wasFocusable) session.overlayRoot.findFocus() else null

        try {
            windowManager.removeViewImmediate(session.overlayRoot)
            windowManager.addView(session.overlayRoot, session.windowParams)
            sessions.remove(session)
            sessions.add(session)

            if (wasFocusable) {
                val target = focusedChild ?: session.webView
                session.overlayRoot.post {
                    if (!session.isAttached) return@post
                    target.requestFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            publishHubState()
        } catch (_: Exception) {
        }
    }

    private fun isSessionFocusable(session: FloatingWindowSession): Boolean =
        (session.windowParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0

    private fun unfocusAllSessions() {
        sessions.forEach { if (isSessionFocusable(it)) setSessionFocusable(it, false) }
    }

    private fun setSessionFocusable(
        session: FloatingWindowSession,
        focusable: Boolean,
        targetForIme: View? = null
    ) {
        if (!session.isAttached) return

        if (focusable) {
            setStartMenuFocusable(false)
            sessions.forEach { other ->
                if (other !== session && isSessionFocusable(other)) {
                    setSessionFocusable(other, false)
                }
            }
        }

        val currentlyFocusable = isSessionFocusable(session)
        if (currentlyFocusable != focusable) {
            if (focusable) {
                session.windowParams.flags =
                    session.windowParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            } else {
                hideKeyboard(session.overlayRoot)
                session.overlayRoot.clearFocus()
                session.windowParams.flags =
                    session.windowParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            windowManager.updateViewLayout(session.overlayRoot, session.windowParams)
            updateUnfocusButtonState(session, focusable)
        }

        if (focusable && targetForIme != null) {
            targetForIme.requestFocus()
            if (targetForIme is EditText) {
                targetForIme.post {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(targetForIme, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun updateUnfocusButtonState(session: FloatingWindowSession, focusable: Boolean) {
        session.btnUnfocus.setBackgroundResource(
            if (focusable) R.drawable.bg_unfocus_active else R.drawable.bg_unfocus_idle
        )
        session.btnUnfocus.setTextColor(
            getColor(if (focusable) R.color.text_primary else R.color.text_secondary)
        )
    }

    private fun hideKeyboard(root: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val token = root.windowToken ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun showOverlayJsDialog(
        message: String?,
        result: JsResult?,
        isConfirm: Boolean
    ): Boolean {
        if (result == null) return false
        return try {
            val builder = AlertDialog.Builder(this)
                .setMessage(message.orEmpty())
                .setOnCancelListener { result.cancel() }
                .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
            if (isConfirm) {
                builder.setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
            }
            val dialog = builder.create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
            true
        } catch (_: Exception) {
            result.cancel()
            true
        }
    }

    private fun closeSession(session: FloatingWindowSession) {
        CookieManager.getInstance().flush()
        if (activeScreenShareSessionId == session.id) {
            stopScreenShareCapture(notifyJs = false)
        }
        pendingWebPermissions.entries.removeAll { it.value.sessionId == session.id }
        sessions.remove(session)
        destroySessionViews(session)
        publishHubState()
        updateNotification()
        btnStartCloseWebs?.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun closeAllWebSessions() {
        CookieManager.getInstance().flush()
        stopScreenShareCapture(notifyJs = false)
        pendingWebPermissions.clear()
        sessions.toList().forEach { destroySessionViews(it) }
        sessions.clear()
        publishHubState()
        updateNotification()
        btnStartCloseWebs?.visibility = View.GONE
    }

    private fun closeAllAndStopService() {
        CookieManager.getInstance().flush()
        stopScreenShareCapture(notifyJs = false)
        pendingWebPermissions.clear()
        detachStartMenuImmediate()
        detachTaskbar()
        sessions.toList().forEach { destroySessionViews(it) }
        sessions.clear()
        HubBridge.publishWindows(emptyList())
        stopOverlayService()
    }

    private fun destroySessionViews(session: FloatingWindowSession) {
        if (session.isAttached) {
            session.isAttached = false
            try {
                windowManager.removeViewImmediate(session.overlayRoot)
            } catch (_: IllegalArgumentException) {
            }
        }
        session.webView.removeJavascriptInterface("StellarScreenBridge")
        session.webView.stopLoading()
        session.webView.loadUrl("about:blank")
        session.webView.clearHistory()
        (session.webView.parent as? ViewGroup)?.removeView(session.webView)
        session.webView.removeAllViews()
        session.webView.destroy()
    }

    private fun publishHubState() {
        refreshTaskbarPills()
        btnStartCloseWebs?.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE
        HubBridge.publishWindows(
            sessions.sortedBy { it.id }.map {
                WindowSummary(
                    id = it.id,
                    title = it.currentTitle,
                    url = it.currentUrl,
                    desktopMode = it.isDesktopMode,
                    zoomPercent = it.zoomPercent,
                    isMinimized = it.isMinimized,
                    isFullscreen = it.isFullscreen
                )
            }
        )
    }

    private fun openLauncherDesktop() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        )
    }

    private fun clampBoundsAfterRotation(session: FloatingWindowSession) {
        val dm = resources.displayMetrics
        session.savedWidth = session.savedWidth.coerceIn(minWidthPx(), maxWidthPx())
        session.savedHeight = session.savedHeight.coerceIn(minHeightPx(), maxHeightPx())
        session.savedX = session.savedX.coerceIn(0, (dm.widthPixels - dp(48)).coerceAtLeast(0))
        session.savedY = session.savedY.coerceIn(0, (dm.heightPixels - dp(80)).coerceAtLeast(0))
        if (session.isMinimized) {
            if (HubPrefs.getMinimizeToTaskbarOnly(this)) {
                session.windowParams.width = 1
                session.windowParams.height = 1
            } else {
                val bubbleSize = bubbleSizePx()
                session.windowParams.width = bubbleSize
                session.windowParams.height = bubbleSize
                session.windowParams.x =
                    session.windowParams.x.coerceIn(0, (dm.widthPixels - bubbleSize).coerceAtLeast(0))
                session.windowParams.y =
                    session.windowParams.y.coerceIn(0, (dm.heightPixels - bubbleSize - dp(48)).coerceAtLeast(0))
            }
        } else if (session.isFullscreen) {
            session.windowParams.width = dm.widthPixels
            session.windowParams.height = (dm.heightPixels - dp(44)).coerceAtLeast(minHeightPx())
            session.windowParams.x = 0
            session.windowParams.y = 0
        } else {
            session.windowParams.width = session.savedWidth
            session.windowParams.height = session.savedHeight
            session.windowParams.x = session.savedX
            session.windowParams.y = session.savedY
        }
    }

    // endregion

    private fun animationsEnabled(): Boolean = HubPrefs.getAnimationsEnabled(this)

    private fun minWidthPx(): Int = dp(260).coerceAtMost(maxWidthPx())

    private fun maxWidthPx(): Int = (resources.displayMetrics.widthPixels * 0.98f).roundToInt()

    private fun minHeightPx(): Int = dp(200).coerceAtMost(maxHeightPx())

    private fun maxHeightPx(): Int = (resources.displayMetrics.heightPixels * 0.86f).roundToInt()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun bubbleSizePx(): Int = dp(HubPrefs.getBubbleSizeDp(this))

    private fun stopOverlayService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "floating_web_channel"
        private const val MAX_WINDOWS = 6

        const val ACTION_STOP_SERVICE = "com.floatingweb.app.ACTION_STOP_SERVICE"
        const val ACTION_CLOSE_ALL = "com.floatingweb.app.ACTION_CLOSE_ALL"
        const val ACTION_ENSURE_TASKBAR = "com.floatingweb.app.ACTION_ENSURE_TASKBAR"
        const val ACTION_TOGGLE_START_MENU = "com.floatingweb.app.ACTION_TOGGLE_START_MENU"
        const val ACTION_OPEN_START_MENU_SEARCH = "com.floatingweb.app.ACTION_OPEN_START_MENU_SEARCH"
        const val ACTION_CLOSE_START_MENU = "com.floatingweb.app.ACTION_CLOSE_START_MENU"
        const val ACTION_OPEN_WINDOW = "com.floatingweb.app.ACTION_OPEN_WINDOW"
        const val ACTION_FOCUS_WINDOW = "com.floatingweb.app.ACTION_FOCUS_WINDOW"
        const val ACTION_CLOSE_WINDOW = "com.floatingweb.app.ACTION_CLOSE_WINDOW"
        const val ACTION_UPDATE_BUBBLE_SIZE = "com.floatingweb.app.ACTION_UPDATE_BUBBLE_SIZE"
        const val ACTION_MEDIA_PERMISSION_RESULT = "com.floatingweb.app.ACTION_MEDIA_PERMISSION_RESULT"
        const val ACTION_SCREEN_CAPTURE_RESULT = "com.floatingweb.app.ACTION_SCREEN_CAPTURE_RESULT"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DESKTOP_MODE = "extra_desktop_mode"
        const val EXTRA_ZOOM_PERCENT = "extra_zoom_percent"
        const val EXTRA_WINDOW_ID = "extra_window_id"

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
