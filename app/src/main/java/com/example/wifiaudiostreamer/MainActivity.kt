package com.example.wifiaudiostreamer

import android.content.pm.ServiceInfo
import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import androidx.appcompat.app.AppCompatDelegate
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.wifiaudiostreamer.databinding.ActivityMainBinding
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pairing: BrowserSession? = null
    private var browserMode = false
    private var audioStreamManager: AudioStreamManager? = null
    private var sessionNumber = 0
    private var isStreaming = false
    private var isHostMode = true
    private var preferredOutput: android.media.AudioDeviceInfo? = null
    private var activeProjection: MediaProjection? = null
    private var bestIp: String? = null
    private var pendingStartAction: (() -> Unit)? = null
    private var lastListenerIp: String? = null
    private var isPinDialogOpen = false

    private val MAX_LOG_LINES = 50

    // Locks to prevent WiFi/CPU sleep during streaming
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Pulse animation for the LIVE indicator
    private var pulseAnimatorSet: AnimatorSet? = null

    // ── MediaProjection result ────────────────────────────────────────────
    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            isStreaming = true
            lockControls(true)
            startForegroundServiceCompat(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) {
                if (isStreaming && !isDestroyed) {
                    val projection = mgr.getMediaProjection(result.resultCode, result.data!!)
                    if (projection == null) sleep.run() else {
                        projection.registerCallback(object : MediaProjection.Callback() {
                            override fun onStop() {
                                if (activeProjection === projection) sleep.run()
                            }
                        }, handler)
                        activeProjection = projection
                        startHostWithProjection(projection)
                    }
                }
            }
        } else {
            Toast.makeText(this, "Screen Capture Permission Denied", Toast.LENGTH_SHORT).show()
            isStreaming = false
            setHostButtonIdle()
        }
    }

    // ── Camera permission is requested only by the QR scanner ─────────────────────────────
    private val PERMISSIONS = buildList {
        add(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    // ═════════════════════════════════════════════════════════════════════
    //  Lifecycle
    // ═════════════════════════════════════════════════════════════════════

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.settingsScreen.visibility == View.VISIBLE) {
                    closeSettingsScreen()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        setupUI()
        displayLocalIp()
    }

    private fun openSettingsScreen() {
        binding.settingsScreen.visibility = View.VISIBLE
        binding.homeScreen.visibility = View.GONE
    }

    private fun closeSettingsScreen() {
        binding.settingsScreen.visibility = View.GONE
        binding.homeScreen.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (isStreaming) stopStreaming()
        super.onDestroy()
        pulseAnimatorSet?.cancel()
        pulseAnimatorSet = null
        // Guard: binding may not be initialized if onCreate crashed early
        if (::binding.isInitialized) {
            binding.liveIndicator.visibility = View.GONE
        }
        releaseLocks()
    }

    // ═════════════════════════════════════════════════════════════════════
    //  UI Setup
    // ═════════════════════════════════════════════════════════════════════

    private val prefs by lazy { getSharedPreferences("audio", MODE_PRIVATE) }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val sleep = Runnable {
        stopStreaming()
        setHostButtonIdle()
        setListenerButtonIdle()
        binding.timer.text = "Sleep timer • Off"
    }
    private val scanner = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) {
        val url = it.contents ?: return@registerForActivityResult
        pairing?.let {
            it.scanned(url)
            return@registerForActivityResult
        }
        val host = android.net.Uri.parse(url).host
        if (host != null && android.util.Patterns.IP_ADDRESS.matcher(host).matches() &&
            runCatching { java.net.InetAddress.getByName(host).isSiteLocalAddress }.getOrDefault(false)) {
            binding.etHostIp.setText(host)
        } else appendStatus("Scan the QR displayed on a local host.")
    }

    private fun openPairing(host: Boolean) {
        pairing = BrowserSession(this,host,scan = {
            scanner.launch(com.journeyapps.barcodescanner.ScanOptions()
                .setCaptureActivity(PortraitCaptureActivity::class.java)
                .setDesiredBarcodeFormats("QR_CODE").setPrompt("Scan the WebRTC pairing code")
                .setBeepEnabled(false).setOrientationLocked(true))
        },finish = { sleep.run() })
        pairing?.show()
    }

    private fun setupExtras() = with(binding) {
        btnSettings.setOnClickListener {
            openSettingsScreen()
        }
        btnCloseSettings.setOnClickListener {
            closeSettingsScreen()
        }
        logHeader.setOnClickListener {
            val showing = logScroll.visibility == View.VISIBLE
            logScroll.visibility = if (showing) View.GONE else View.VISIBLE
            tvLogToggle.text = if (showing) "Show" else "Hide"
        }
        browserHost.setOnClickListener { startHost(web = true) }
        browserListen.setOnClickListener {
            isStreaming = true
            lockControls(true)
            acquireLocks()
            openPairing(false)
        }
        fun choose(title: String, items: List<String>, action: (Int) -> Unit) {
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(title).setItems(items.toTypedArray()) { _, index -> action(index) }
                .setNegativeButton("Close", null).show()
        }
        nearby.setOnClickListener {
            nearby.isEnabled = false
            nearby.text = "Scanning Wi-Fi..."
            Thread {
                val hosts = runCatching { Nearby.scan() }.getOrDefault(emptyMap())
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    nearby.isEnabled = !isStreaming
                    nearby.text = "Scan for nearby hosts"
                    if (isStreaming || isHostMode) return@runOnUiThread
                    if (hosts.isEmpty()) {
                        Toast.makeText(this@MainActivity, "No hosts found. Check Wi-Fi or try QR.", Toast.LENGTH_LONG).show()
                    } else choose("Nearby hosts", hosts.map { "${it.value} • ${it.key}" }) {
                        etHostIp.setText(hosts.keys.elementAt(it))
                    }
                }
            }.start()
        }
        scanQr.setOnClickListener {
            scanner.launch(com.journeyapps.barcodescanner.ScanOptions()
                .setCaptureActivity(PortraitCaptureActivity::class.java)
                .setDesiredBarcodeFormats("QR_CODE").setPrompt("Scan the host QR code")
                .setBeepEnabled(false).setOrientationLocked(true))
        }
        history.setOnClickListener {
            val recent = prefs.getString("recent","").orEmpty().split(",").filter { it.isNotBlank() }
            choose("Recent hosts", recent + "Clear history") {
                if (it == recent.size) prefs.edit().remove("recent").apply()
                else etHostIp.setText(recent[it])
            }
        }
        clients.setOnClickListener {
            val ids = audioStreamManager?.listeners().orEmpty()
            choose(if (ids.isEmpty()) "No listeners" else "Select to disconnect and block until stop", ids) {
                audioStreamManager?.block(ids[it])
            }
        }
        timer.setOnClickListener {
            val times = listOf(0, 5, 15, 30, 60, 120)
            choose("Stop streaming after", times.map { if (it == 0) "Off" else "$it min" }) {
                val n = times[it]
                handler.removeCallbacks(sleep)
                if (n > 0) handler.postDelayed(sleep, n * 60000L)
                timer.text = "Sleep timer • " + if (n == 0) "Off" else "$n min"
            }
        }
        theme.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                prefs.edit().putBoolean("dark", true).apply()
                delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
                tvThemeHint.text = "Developers don't like light."
                handler.postDelayed({
                    if (!isDestroyed && ::binding.isInitialized) {
                        theme.isChecked = true
                    }
                }, 260)
                Toast.makeText(this@MainActivity, "Nice try — developers don't like light.", Toast.LENGTH_SHORT).show()
            }
        }
        hotspot.setOnClickListener {
            runCatching { startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                .onFailure { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) }
        }
        route.setOnClickListener {
            val outputs = getSystemService(android.media.AudioManager::class.java)
                .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).filter {
                    it.type in listOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        android.media.AudioDeviceInfo.TYPE_BLE_HEADSET, android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
                        android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        android.media.AudioDeviceInfo.TYPE_USB_HEADSET)
                }
            val choices = outputs.map { "${it.productName} • ${it.id}" } + listOf("System default","Pair Bluetooth device")
            choose("Audio output",choices) { index ->
                if (index == choices.lastIndex) startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                else {
                    preferredOutput = outputs.getOrNull(index)
                    audioStreamManager?.routeTo(preferredOutput)
                    appendStatus("Requested ${choices[index]}")
                }
            }
        }
        for (slider in listOf(volume,bass,treble)) {
            slider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, user: Boolean) {
                    audioStreamManager?.tone(volume.progress,bass.progress,treble.progress)
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar) {}
            })
        }
    }

    private fun lockControls(active: Boolean) = with(binding) {
        listOf(browserHost,browserListen,btnModeHost,btnModeListener,theme,hostPin,joinPin,shareScreen,allowTalk,talk,
            syncMode,saver,switchInternalAudio,etHostIp,nearby,scanQr,history).forEach { it.isEnabled = !active }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized && !isStreaming) displayLocalIp()
    }

    private fun setupUI() {
        setupExtras()
        // ── Mode toggle ──────────────────────────────────────────────────
        binding.btnModeHost.setOnClickListener {
            if (!isHostMode) {
                isHostMode = true
                updateModeToggle()
            }
        }
        binding.btnModeListener.setOnClickListener {
            if (isHostMode) {
                isHostMode = false
                updateModeToggle()
            }
        }
        // Start in host mode
        updateModeToggle()

        // ── Host button ──────────────────────────────────────────────────
        binding.btnStartHost.setOnClickListener {
            if (isStreaming) {
                stopStreaming()
                setHostButtonIdle()
            } else {
                startHost()
            }
        }

        // ── Connect button ───────────────────────────────────────────────
        binding.btnConnect.setOnClickListener {
            if (isStreaming) {
                stopStreaming()
                setListenerButtonIdle()
            } else {
                val rawInput = binding.etHostIp.text.toString().trim()
                // Strip 'http://' and any port ':8080' or ':50005' automatically in case pasted
                val ip = rawInput
                    .removePrefix("http://")
                    .removePrefix("https://")
                    .substringBefore(":")
                    .trim()

                if (ip.isNotEmpty()) {
                    startListener(ip)
                    if (isStreaming) setListenerButtonActive()
                } else {
                    Toast.makeText(this, "Enter the host IP address", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.switchMicBridge.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !hasPermissions()) {
                binding.switchMicBridge.isChecked = false
                pendingStartAction = {
                    binding.switchMicBridge.isChecked = true
                }
                checkPermissions()
                return@setOnCheckedChangeListener
            }
            if (isStreaming && !isHostMode) {
                val ip = lastListenerIp ?: binding.etHostIp.text.toString().trim()
                if (ip.isNotEmpty()) {
                    audioStreamManager?.setMicBridgeEnabled(isChecked, ip)
                }
            }
        }

        // ── Copy IP ──────────────────────────────────────────────────────
        binding.btnCopyIp.setOnClickListener {
            val ip = bestIp ?: return@setOnClickListener
            val fullAddress = "$ip:8080"
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Host IP", fullAddress))
            Toast.makeText(this, "Copied: $fullAddress", Toast.LENGTH_SHORT).show()
        }

        // ── Footer Links (GitHub Star & Issue Tracker) ───────────────────
        binding.btnFooterStar.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/pkarthikmohan/wifi-audio-streamer"))
            startActivity(intent)
        }

        binding.btnFooterIssue.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/pkarthikmohan/wifi-audio-streamer/issues"))
            startActivity(intent)
        }
    }

    /** Updates the HOST / LISTENER toggle visual state. */
    private fun updateModeToggle() {
        if (isHostMode) {
            binding.btnModeHost.setBackgroundResource(R.drawable.bg_btn_primary)
            binding.btnModeHost.setTextColor(Color.parseColor("#0D0D0D"))
            binding.btnModeListener.setBackgroundResource(android.R.color.transparent)
            binding.btnModeListener.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.hostInfoLayout.visibility = View.VISIBLE
            binding.listenerInputLayout.visibility = View.GONE
        } else {
            binding.btnModeListener.setBackgroundResource(R.drawable.bg_btn_primary)
            binding.btnModeListener.setTextColor(Color.parseColor("#0D0D0D"))
            binding.btnModeHost.setBackgroundResource(android.R.color.transparent)
            binding.btnModeHost.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.hostInfoLayout.visibility = View.GONE
            binding.listenerInputLayout.visibility = View.VISIBLE
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Button State Helpers
    // ═════════════════════════════════════════════════════════════════════

    private fun setHostButtonActive() {
        binding.btnStartHost.setBackgroundResource(R.drawable.bg_btn_stop)
        binding.btnStartHost.setTextColor(Color.WHITE)
        binding.btnStartHost.text = "Stop streaming"
        binding.tvClientCount.visibility = View.VISIBLE
        startPulseAnimation()
    }

    private fun setHostButtonIdle() {
        binding.btnStartHost.setBackgroundResource(R.drawable.bg_btn_primary)
        binding.btnStartHost.setTextColor(Color.parseColor("#0D0D0D"))
        binding.btnStartHost.text = "Start streaming"
        binding.tvClientCount.visibility = View.GONE
        binding.tvClientCount.text = "0 clients connected"
        stopPulseAnimation()
    }

    private fun setListenerButtonActive() {
        binding.btnConnect.setBackgroundResource(R.drawable.bg_btn_stop)
        binding.btnConnect.setTextColor(Color.WHITE)
        binding.btnConnect.text = "Disconnect"
        startPulseAnimation()
    }

    private fun setListenerButtonIdle() {
        binding.btnConnect.setBackgroundResource(R.drawable.bg_btn_primary)
        binding.btnConnect.setTextColor(Color.parseColor("#0D0D0D"))
        binding.btnConnect.text = "Connect"
        stopPulseAnimation()
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Host Mode
    // ═════════════════════════════════════════════════════════════════════

    private fun startHost(web: Boolean = false) {
        browserMode = web
        if (!hasPermissions()) {
            pendingStartAction = { startHost(web) }
            checkPermissions()
            return
        }

        val pin = binding.hostPin.text.toString()
        if (!web && (pin.isNotEmpty() || binding.shareScreen.isChecked || binding.allowTalk.isChecked) && pin.length < 4) {
            binding.hostPin.error = "Use 4–8 digits"
            return
        }
        if (!web && binding.shareScreen.isChecked && !binding.switchInternalAudio.isChecked) {
            Toast.makeText(this, "Enable internal audio for screen sharing", Toast.LENGTH_LONG).show()
            return
        }
        if (binding.switchInternalAudio.isChecked) {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
        } else {
            isStreaming = true
            startForegroundServiceCompat(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            startHostWithProjection(null)
        }

        // Debounce
        binding.btnStartHost.isEnabled = false
        binding.btnStartHost.postDelayed({ binding.btnStartHost.isEnabled = true }, 1000)
    }

    private fun startHostWithProjection(projection: MediaProjection?) {
        if (browserMode) openPairing(true)
        initAudioStreamManager()
        acquireLocks()
        audioStreamManager?.startHost(projection)
        setHostButtonActive()
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Listener Mode
    // ═════════════════════════════════════════════════════════════════════

    private fun startListener(ip: String) {
        lastListenerIp = ip
        val needsMic = binding.talk.isChecked || binding.switchMicBridge.isChecked
        if (binding.talk.isChecked && binding.joinPin.text.length < 4) {
            binding.joinPin.error = "Enter the host PIN to use intercom"
            return
        }
        if (needsMic && !hasPermissions()) {
            pendingStartAction = { startListener(ip) }
            checkPermissions()
            setListenerButtonIdle()
            return
        }
        initAudioStreamManager()
        acquireLocks()
        startForegroundServiceCompat(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
            (if (needsMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0))

        audioStreamManager?.tone(binding.volume.progress,binding.bass.progress,binding.treble.progress)
        audioStreamManager?.routeTo(preferredOutput)
        audioStreamManager?.startListener(ip)
        isStreaming = true
        setListenerButtonActive()
    }

    private fun promptForPinAndReconnect(ip: String) {
        if (isDestroyed || isFinishing || isPinDialogOpen) return
        isPinDialogOpen = true
        stopStreaming()
        setListenerButtonIdle()

        val input = android.widget.EditText(this).apply {
            hint = "4-8 digit PIN"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(8))
            setTextColor(Color.parseColor("#ECECEC"))
            setHintTextColor(Color.parseColor("#9B9B9B"))
            setPadding(48, 32, 48, 32)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Host PIN required")
            .setMessage("Enter the session PIN shown on $ip to connect.")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                isPinDialogOpen = false
                val entered = input.text.toString().trim()
                if (entered.length in 4..8) {
                    binding.joinPin.setText(entered)
                    startListener(ip)
                } else {
                    Toast.makeText(this, "Enter a valid 4-8 digit PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                isPinDialogOpen = false
            }
            .setOnCancelListener {
                isPinDialogOpen = false
            }
            .show()
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Stop
    // ═════════════════════════════════════════════════════════════════════

    private fun stopStreaming() {
        ++sessionNumber
        pairing?.close()
        pairing = null
        browserMode = false
        lockControls(false)
        binding.meter.text = "Adaptive low latency"
        activeProjection?.let { activeProjection = null; it.stop() }
        audioStreamManager?.stop()
        audioStreamManager = null
        stopService(Intent(this, AudioCaptureService::class.java))
        releaseLocks()
        isStreaming = false
    }

    // ═════════════════════════════════════════════════════════════════════
    //  AudioStreamManager
    // ═════════════════════════════════════════════════════════════════════

    private fun initAudioStreamManager() {
        lockControls(true)
        if (audioStreamManager == null) {
            val session = ++sessionNumber
            audioStreamManager = AudioStreamManager(
                browser = pairing,
                ended = { runOnUiThread { if (sessionNumber == session && !isDestroyed) sleep.run() } },
                context = this,
                pin = (if (isHostMode) binding.hostPin else binding.joinPin).text.toString(),
                screen = binding.shareScreen.isChecked,
                intercom = if (isHostMode) binding.allowTalk.isChecked else binding.talk.isChecked,
                synchronizedPlay = binding.syncMode.isChecked,
                saver = binding.saver.isChecked,
                micBridge = !isHostMode && binding.switchMicBridge.isChecked,
                onPinRequired = {
                    val target = lastListenerIp ?: binding.etHostIp.text.toString().trim()
                    runOnUiThread {
                        if (target.isNotEmpty()) promptForPinAndReconnect(target)
                    }
                },
                meter = { value -> runOnUiThread { binding.meter.text = value } },
                onStatus = { msg -> runOnUiThread {
                    if (session == sessionNumber) {
                        if (msg.startsWith("Connected to ")) {
                            val ip = msg.removePrefix("Connected to ")
                            val recent = prefs.getString("recent","").orEmpty().split(",")
                            prefs.edit().putString("recent",(listOf(ip)+recent).distinct().take(6).joinToString(",")).apply()
                        }
                        appendStatus(msg)
                    }
                } },
                onClientCountChanged = { count ->
                    runOnUiThread {
                        binding.tvClientCount.text = "$count client(s) connected"
                    }
                }
            )
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  LIVE Pulse Animation
    // ═════════════════════════════════════════════════════════════════════

    private fun startPulseAnimation() {
        if (binding.saver.isChecked) return
        binding.liveIndicator.visibility = View.VISIBLE
        val ring = binding.viewPulseRing

        val sx = ObjectAnimator.ofFloat(ring, "scaleX", 1f, 2.8f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode  = ValueAnimator.RESTART
        }
        val sy = ObjectAnimator.ofFloat(ring, "scaleY", 1f, 2.8f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode  = ValueAnimator.RESTART
        }
        val alpha = ObjectAnimator.ofFloat(ring, "alpha", 0.8f, 0f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode  = ValueAnimator.RESTART
        }

        pulseAnimatorSet = AnimatorSet().apply {
            playTogether(sx, sy, alpha)
            duration     = 1200L
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimatorSet?.cancel()
        pulseAnimatorSet = null
        binding.liveIndicator.visibility = View.GONE
        binding.viewPulseRing.apply {
            scaleX = 1f; scaleY = 1f; alpha = 0.8f
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Status Log
    // ═════════════════════════════════════════════════════════════════════

    private fun appendStatus(message: String) {
        val lines = binding.tvStatus.text.split("\n").toMutableList()
        lines.add(message)
        if (lines.size > MAX_LOG_LINES) lines.subList(0, lines.size - MAX_LOG_LINES).clear()
        binding.tvStatus.text = lines.joinToString("\n")
        (binding.tvStatus.parent as? android.widget.ScrollView)
            ?.post { (binding.tvStatus.parent as android.widget.ScrollView).fullScroll(View.FOCUS_DOWN) }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  IP Address + QR Code
    // ═════════════════════════════════════════════════════════════════════

    private fun displayLocalIp() {
        val ips = mutableListOf<String>()
        try {
            // getNetworkInterfaces() returns null on some Android devices
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            ips.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        if (ips.isEmpty()) {
            binding.tvLocalIp.text = "No IP found"
            binding.btnCopyIp.isEnabled = false
        } else {
            bestIp = ips.firstOrNull { it.startsWith("192.168.") } ?: ips.first()
            val fullAddress = "$bestIp:8080"
            binding.tvLocalIp.text = if (ips.size == 1) fullAddress else ips.joinToString("\n") { "$it:8080" }
            binding.btnCopyIp.isEnabled = true

            val url = "http://$bestIp:8080"
            Thread {
                val bmp = generateQrBitmap(url)
                runOnUiThread {
                    if (bmp != null) {
                        binding.ivQrCode.setImageBitmap(bmp)
                        binding.cardQrCode.visibility = View.VISIBLE
                    }
                }
            }.start()
        }
    }

    private fun generateQrBitmap(text: String, size: Int = 400): Bitmap? {
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size) { i ->
                if (matrix[i % size, i / size]) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) { null }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  WiFi Lock + Wake Lock
    // ═════════════════════════════════════════════════════════════════════

    @SuppressLint("WifiManagerLeak")
    private fun acquireLocks() {
        if (binding.saver.isChecked) return
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "WifiAudioStreamer:WifiLock")
        }
        if (wifiLock?.isHeld == false) wifiLock?.acquire()

        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WifiAudioStreamer:WakeLock")
        }
        if (wakeLock?.isHeld == false) wakeLock?.acquire()
    }

    private fun releaseLocks() {
        if (wifiLock?.isHeld == true) wifiLock?.release()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wifiLock = null; wakeLock = null
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Permissions + helpers
    // ═════════════════════════════════════════════════════════════════════

    private fun startForegroundServiceCompat(type: Int, ready: (() -> Unit)? = null) {
        val intent = Intent(this, AudioCaptureService::class.java).putExtra("type",type)
        if (ready != null) intent.putExtra("ready",object : android.os.ResultReceiver(handler) {
            override fun onReceiveResult(code: Int, data: Bundle?) { ready() }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun hasPermissions() =
        ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun checkPermissions() {
        val missing = PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            val action = pendingStartAction
            pendingStartAction = null
            if (hasPermissions()) {
                action?.invoke()
            } else {
                Toast.makeText(this, "Microphone permission is needed to stream audio", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
