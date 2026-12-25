package com.proprince.proxy

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvActiveConns: TextView
    private lateinit var tvActiveEndpoint: TextView
    private lateinit var switchMaster: MaterialSwitch

    private lateinit var tvMirrorStatus: TextView
    private lateinit var btnToggleMirror: MaterialButton
    private lateinit var btnAccessibilitySettings: MaterialButton

    private lateinit var tvDownSpeed: TextView
    private lateinit var tvUpSpeed: TextView
    private lateinit var tvTotalDown: TextView
    private lateinit var tvTotalUp: TextView
    private lateinit var btnResetStats: MaterialButton

    private lateinit var tvIpAddress: TextView
    private lateinit var tvOtherIps: TextView
    private lateinit var btnCopyIp: MaterialButton
    private lateinit var btnRefreshIp: MaterialButton
    private lateinit var tvFileShareUrl: TextView
    private lateinit var btnCopyShareUrl: MaterialButton

    private lateinit var etPin: TextInputEditText
    private lateinit var btnSavePin: MaterialButton
    private lateinit var tvShareQueueCount: TextView
    private lateinit var btnPickFiles: MaterialButton
    private lateinit var btnAllFilesAccess: MaterialButton
    private lateinit var btnClearQueue: MaterialButton

    private lateinit var switchHttp: MaterialSwitch
    private lateinit var etHttpPort: TextInputEditText
    private lateinit var switchSocks: MaterialSwitch
    private lateinit var etSocksPort: TextInputEditText

    private lateinit var switchAuth: MaterialSwitch
    private lateinit var authFieldsContainer: LinearLayout
    private lateinit var etUsername: TextInputEditText
    private lateinit var etPassword: TextInputEditText

    private lateinit var tvLogs: TextView
    private lateinit var btnClearLogs: MaterialButton

    private var isUpdatingSwitch = false
    private var pendingStart = false
    private var pendingMirrorStart = false
    private var currentPrimaryIp = "Unavailable"

    private val stateListener: () -> Unit = {
        syncUiWithService()
        ProxyService.lastError?.let { errorMsg ->
            Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
            ProxyService.clearLastError()
        }
    }

    private val shareQueueListener: () -> Unit = {
        updateShareQueueUi()
        tvLogs.text = TrafficStats.getLogsText()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (pendingStart) {
            pendingStart = false
            startProxyService()
        }
        if (pendingMirrorStart) {
            pendingMirrorStart = false
            requestScreenCapturePermission()
        }
    }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updateAllFilesAccessUi()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ProxyService::class.java).apply {
                action = ProxyService.ACTION_START_MIRROR
                putExtra(ProxyService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ProxyService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(this, "Screen Mirror started on Port ${FileShareServer.PORT}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
        }
        val added = ShareQueueManager.addUris(this, uris)
        if (added > 0) {
            val label = if (added == 1) "1 file" else "$added files"
            Toast.makeText(this, "Added $label to Laptop Share Queue", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Selected file(s) already in share queue", Toast.LENGTH_SHORT).show()
        }
        updateShareQueueUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        loadSavedConfigIntoUi()
        setupListeners()
        refreshIpDisplay()
        updateShareQueueUi()
        updateAllFilesAccessUi()
        syncUiWithService()
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvUptime = findViewById(R.id.tvUptime)
        tvActiveConns = findViewById(R.id.tvActiveConns)
        tvActiveEndpoint = findViewById(R.id.tvActiveEndpoint)
        switchMaster = findViewById(R.id.switchMaster)

        tvMirrorStatus = findViewById(R.id.tvMirrorStatus)
        btnToggleMirror = findViewById(R.id.btnToggleMirror)
        btnAccessibilitySettings = findViewById(R.id.btnAccessibilitySettings)

        tvDownSpeed = findViewById(R.id.tvDownSpeed)
        tvUpSpeed = findViewById(R.id.tvUpSpeed)
        tvTotalDown = findViewById(R.id.tvTotalDown)
        tvTotalUp = findViewById(R.id.tvTotalUp)
        btnResetStats = findViewById(R.id.btnResetStats)

        tvIpAddress = findViewById(R.id.tvIpAddress)
        tvOtherIps = findViewById(R.id.tvOtherIps)
        btnCopyIp = findViewById(R.id.btnCopyIp)
        btnRefreshIp = findViewById(R.id.btnRefreshIp)
        tvFileShareUrl = findViewById(R.id.tvFileShareUrl)
        btnCopyShareUrl = findViewById(R.id.btnCopyShareUrl)

        etPin = findViewById(R.id.etPin)
        btnSavePin = findViewById(R.id.btnSavePin)
        tvShareQueueCount = findViewById(R.id.tvShareQueueCount)
        btnPickFiles = findViewById(R.id.btnPickFiles)
        btnAllFilesAccess = findViewById(R.id.btnAllFilesAccess)
        btnClearQueue = findViewById(R.id.btnClearQueue)

        switchHttp = findViewById(R.id.switchHttp)
        etHttpPort = findViewById(R.id.etHttpPort)
        switchSocks = findViewById(R.id.switchSocks)
        etSocksPort = findViewById(R.id.etSocksPort)

        switchAuth = findViewById(R.id.switchAuth)
        authFieldsContainer = findViewById(R.id.authFieldsContainer)
        etUsername = findViewById(R.id.etUsername)
        etPassword = findViewById(R.id.etPassword)

        tvLogs = findViewById(R.id.tvLogs)
        btnClearLogs = findViewById(R.id.btnClearLogs)
    }

    private fun loadSavedConfigIntoUi() {
        val cfg = ProxyPrefs.load(this)
        switchHttp.isChecked = cfg.httpEnabled
        etHttpPort.setText(cfg.httpPort.toString())
        switchSocks.isChecked = cfg.socksEnabled
        etSocksPort.setText(cfg.socksPort.toString())
        switchAuth.isChecked = cfg.authEnabled
        authFieldsContainer.visibility = if (cfg.authEnabled) View.VISIBLE else View.GONE
        etUsername.setText(cfg.username)
        etPassword.setText(cfg.password)
        etPin.setText(cfg.pin)
    }

    private fun setupListeners() {
        switchAuth.setOnCheckedChangeListener { _, isChecked ->
            authFieldsContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        btnToggleMirror.setOnClickListener {
            if (ProxyService.isMirroring) {
                val intent = Intent(this, ProxyService::class.java).apply {
                    action = ProxyService.ACTION_STOP_MIRROR
                }
                startService(intent)
            } else {
                if (!saveCurrentConfigIfValid()) return@setOnClickListener
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingMirrorStart = true
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return@setOnClickListener
                }
                requestScreenCapturePermission()
            }
        }

        btnAccessibilitySettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "Enable 'Pro Prince Remote Touch' in Accessibility", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Unable to open Accessibility Settings", Toast.LENGTH_SHORT).show()
            }
        }

        btnAllFilesAccess.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Unable to open All Files Access settings", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        btnRefreshIp.setOnClickListener {
            refreshIpDisplay()
            if (ProxyService.isRunning) {
                val intent = Intent(this, ProxyService::class.java).apply {
                    action = ProxyService.ACTION_REFRESH_NOTIFICATION
                }
                startService(intent)
            }
            Toast.makeText(this, "IP refreshed", Toast.LENGTH_SHORT).show()
        }

        btnCopyIp.setOnClickListener {
            if (hasValidPrimaryIp()) {
                val port = etHttpPort.text?.toString()?.trim().orEmpty().ifEmpty { "8080" }
                val value = "$currentPrimaryIp:$port"
                copyToClipboard("Pro Prince Proxy", value)
                Toast.makeText(this, "Copied $value", Toast.LENGTH_SHORT).show()
            }
        }

        btnCopyShareUrl.setOnClickListener {
            if (hasValidPrimaryIp()) {
                val url = "http://$currentPrimaryIp:${FileShareServer.PORT}"
                copyToClipboard("Pro Prince Dashboard", url)
                Toast.makeText(this, "Copied $url", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Turn on Hotspot or Wi-Fi first", Toast.LENGTH_SHORT).show()
            }
        }

        btnSavePin.setOnClickListener {
            val pin = etPin.text?.toString()?.trim().orEmpty()
            if (!ProxyPrefs.isValidPin(pin)) {
                Toast.makeText(this, "Enter a valid 4-digit numeric PIN", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ProxyPrefs.savePin(this, pin)
            ProxyService.invalidateShareSessions()
            TrafficStats.addLog("Security PIN updated")
            tvLogs.text = TrafficStats.getLogsText()
            Toast.makeText(this, "Security PIN saved", Toast.LENGTH_SHORT).show()
        }

        btnPickFiles.setOnClickListener {
            pickFilesLauncher.launch(arrayOf("*/*"))
        }

        btnClearQueue.setOnClickListener {
            ShareQueueManager.clear()
            updateShareQueueUi()
            Toast.makeText(this, "Share queue cleared", Toast.LENGTH_SHORT).show()
        }

        btnResetStats.setOnClickListener {
            TrafficStats.resetCounters()
            updateTrafficMetrics()
            Toast.makeText(this, "Stats reset", Toast.LENGTH_SHORT).show()
        }

        btnClearLogs.setOnClickListener {
            TrafficStats.clearLogs()
            tvLogs.text = TrafficStats.getLogsText()
        }

        switchMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            if (isChecked) {
                handleStartRequested()
            } else {
                stopProxyService()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ProxyService.addStateListener(stateListener)
        ShareQueueManager.addListener(shareQueueListener)
        refreshIpDisplay()
        updateShareQueueUi()
        updateAllFilesAccessUi()
        syncUiWithService()
    }

    override fun onResume() {
        super.onResume()
        updateMirrorUi()
        updateAllFilesAccessUi()
    }

    override fun onStop() {
        ProxyService.removeStateListener(stateListener)
        ShareQueueManager.removeListener(shareQueueListener)
        super.onStop()
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updateAllFilesAccessUi() {
        val granted = hasAllFilesAccess()
        btnAllFilesAccess.text = getString(
            if (granted) R.string.action_all_files_granted else R.string.action_grant_all_files
        )
        btnAllFilesAccess.setTextColor(
            ContextCompat.getColor(
                this,
                if (granted) R.color.accent_green else R.color.accent_cyan
            )
        )
    }

    private fun requestScreenCapturePermission() {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun handleIncomingShareIntent(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                uris.add(it)
            }
        } else {
            IntentCompat.getParcelableArrayListExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                uris.addAll(it)
            }
        }

        if (uris.isEmpty()) {
            val clip = incoming.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
        }

        incoming.action = Intent.ACTION_MAIN

        if (uris.isEmpty()) return

        val added = ShareQueueManager.addUris(this, uris)
        val countText = if (added == 1) "1 file" else "$added files"
        val msg = if (added > 0) {
            if (ProxyService.isRunning) {
                "Shared $countText to Laptop Dashboard"
            } else {
                "Queued $countText — turn on Pro Prince to download on laptop"
            }
        } else {
            "File(s) already in Laptop Share Queue"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        updateShareQueueUi()
    }

    private fun saveCurrentConfigIfValid(): Boolean {
        val httpOn = switchHttp.isChecked
        val socksOn = switchSocks.isChecked
        if (!httpOn && !socksOn) {
            Toast.makeText(this, "Enable HTTP/HTTPS or SOCKS5 first", Toast.LENGTH_SHORT).show()
            return false
        }

        val httpPort = etHttpPort.text?.toString()?.trim()?.toIntOrNull()
        val socksPort = etSocksPort.text?.toString()?.trim()?.toIntOrNull()

        if (httpOn && (httpPort == null || httpPort !in 1024..65535)) {
            Toast.makeText(this, "Enter valid HTTP port (1024–65535)", Toast.LENGTH_SHORT).show()
            return false
        }
        if (socksOn && (socksPort == null || socksPort !in 1024..65535)) {
            Toast.makeText(this, "Enter valid SOCKS5 port (1024–65535)", Toast.LENGTH_SHORT).show()
            return false
        }
        if (httpOn && socksOn && httpPort == socksPort) {
            Toast.makeText(this, "HTTP and SOCKS5 ports must be different", Toast.LENGTH_SHORT).show()
            return false
        }
        if ((httpOn && httpPort == FileShareServer.PORT) || (socksOn && socksPort == FileShareServer.PORT)) {
            Toast.makeText(this, "Port ${FileShareServer.PORT} is reserved for Dashboard", Toast.LENGTH_SHORT).show()
            return false
        }

        val authOn = switchAuth.isChecked
        val user = etUsername.text?.toString()?.trim().orEmpty()
        val pass = etPassword.text?.toString().orEmpty()
        if (authOn && (user.isEmpty() || pass.isEmpty())) {
            Toast.makeText(this, "Enter both username and password for auth", Toast.LENGTH_SHORT).show()
            return false
        }

        val pinText = etPin.text?.toString()?.trim().orEmpty()
        val pinToSave = if (ProxyPrefs.isValidPin(pinText)) pinText else ProxyPrefs.loadPin(this)

        val config = ProxyConfig(
            httpEnabled = httpOn,
            httpPort = httpPort ?: 8080,
            socksEnabled = socksOn,
            socksPort = socksPort ?: 1080,
            authEnabled = authOn,
            username = user,
            password = pass,
            pin = pinToSave
        )
        ProxyPrefs.save(this, config)
        return true
    }

    private fun handleStartRequested() {
        if (!saveCurrentConfigIfValid()) {
            setMasterSwitchSilently(false)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = true
            setMasterSwitchSilently(false)
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        startProxyService()
    }

    private fun startProxyService() {
        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopProxyService() {
        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_STOP
        }
        startService(intent)
    }

    private fun refreshIpDisplay() {
        val ipInfo = NetworkUtils.getLocalIpInfo()
        currentPrimaryIp = ipInfo.primaryIp
        tvIpAddress.text = ipInfo.primaryIp

        tvFileShareUrl.text = if (hasValidPrimaryIp()) {
            "http://$currentPrimaryIp:${FileShareServer.PORT}"
        } else {
            "http://<Hotspot-IP>:${FileShareServer.PORT}"
        }

        val others = ipInfo.allInterfaces.drop(1)
        if (others.isNotEmpty()) {
            tvOtherIps.visibility = View.VISIBLE
            tvOtherIps.text = "Other IPs: " + others.joinToString(", ") { "${it.second} (${it.first})" }
        } else {
            tvOtherIps.visibility = View.GONE
        }
    }

    private fun updateShareQueueUi() {
        val count = ShareQueueManager.count()
        val label = if (count == 1) "1 file" else "$count files"
        tvShareQueueCount.text = "Share queue: $label ready for laptop"
        btnClearQueue.isEnabled = count > 0
    }

    private fun updateMirrorUi() {
        val mirroring = ProxyService.isMirroring
        val touchReady = MirrorAccessibilityService.isEnabled()

        val mirrorText = if (mirroring) "LIVE" else "Off"
        val touchText = if (touchReady) "Ready" else "Off"
        tvMirrorStatus.text = "Mirror: $mirrorText  •  Remote Touch: $touchText"
        tvMirrorStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (mirroring) R.color.accent_green else R.color.text_primary
            )
        )

        btnToggleMirror.text = getString(
            if (mirroring) R.string.action_stop_mirror else R.string.action_start_mirror
        )

        btnAccessibilitySettings.text = getString(
            if (touchReady) R.string.action_accessibility_enabled else R.string.action_accessibility_settings
        )
        btnAccessibilitySettings.setTextColor(
            ContextCompat.getColor(
                this,
                if (touchReady) R.color.accent_green else R.color.accent_cyan
            )
        )
    }

    private fun syncUiWithService() {
        val running = ProxyService.isRunning
        setMasterSwitchSilently(running)

        val editable = !running
        switchHttp.isEnabled = editable
        etHttpPort.isEnabled = editable
        switchSocks.isEnabled = editable
        etSocksPort.isEnabled = editable
        switchAuth.isEnabled = editable
        etUsername.isEnabled = editable
        etPassword.isEnabled = editable

        if (running) {
            tvStatus.text = getString(R.string.status_running)
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            setStatusDotColor(R.color.accent_green)

            val cfg = ProxyService.activeConfig
            val endpoints = mutableListOf<String>()
            if (cfg.httpEnabled) endpoints.add("HTTP/S $currentPrimaryIp:${cfg.httpPort}")
            if (cfg.socksEnabled) endpoints.add("SOCKS5 $currentPrimaryIp:${cfg.socksPort}")
            endpoints.add("Web http://$currentPrimaryIp:${FileShareServer.PORT}")
            tvActiveEndpoint.visibility = View.VISIBLE
            tvActiveEndpoint.text = endpoints.joinToString("  •  ")
        } else {
            tvStatus.text = getString(R.string.status_stopped)
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            setStatusDotColor(R.color.text_muted)
            tvActiveEndpoint.visibility = View.GONE
        }

        updateMirrorUi()
        updateTrafficMetrics()
        tvLogs.text = TrafficStats.getLogsText()
    }

    private fun updateTrafficMetrics() {
        tvDownSpeed.text = TrafficStats.formatSpeed(TrafficStats.rxBytesPerSec)
        tvUpSpeed.text = TrafficStats.formatSpeed(TrafficStats.txBytesPerSec)
        tvTotalDown.text = TrafficStats.formatBytes(TrafficStats.getTotalRx())
        tvTotalUp.text = TrafficStats.formatBytes(TrafficStats.getTotalTx())
        tvActiveConns.text = "${TrafficStats.getActiveConnections()} active"
        tvUptime.text = TrafficStats.formatDuration(TrafficStats.getUptimeMs())
    }

    private fun hasValidPrimaryIp(): Boolean {
        return currentPrimaryIp != "Unavailable" && currentPrimaryIp != "Not connected"
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    private fun setStatusDotColor(colorRes: Int) {
        val drawable = statusDot.background as? GradientDrawable
        drawable?.setColor(ContextCompat.getColor(this, colorRes))
    }

    private fun setMasterSwitchSilently(checked: Boolean) {
        isUpdatingSwitch = true
        switchMaster.isChecked = checked
        isUpdatingSwitch = false
    }
}
