package com.example.wifiaudiostreamer

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hybrid Audio Streamer — Renamed from WebRTCManager (no WebRTC is used).
 *
 * Runs two parallel servers:
 *  - Port 50005 (Raw TCP): Ultra-low-latency PCM for Android listener app.
 *  - Port 8080  (HTTP WAV): Infinite WAV stream compatible with any web browser.
 *
 * Audio config: 44.1 kHz · Stereo · 16-bit PCM
 * CHUNK_SIZE is intentionally kept at 1 KB — do NOT increase, it adds latency.
 */
class AudioStreamManager(
    private val context: Context,
    private val ended: () -> Unit,
    private val browser: BrowserSession?,
    private val pin: String,
    private val intercom: Boolean,
    private val screen: Boolean,
    private val synchronizedPlay: Boolean,
    private val saver: Boolean,
    private val meter: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onClientCountChanged: ((Int) -> Unit)? = null,
    private val micBridge: Boolean = false,
    private val onPinRequired: (() -> Unit)? = null
) {

    private val isStreaming = AtomicBoolean(false)
    private val isMicBridgeActive = AtomicBoolean(false)
    private var micBridgeJob: Job? = null
    private var streamScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // ── Audio Config ────────────────────────────────────────────────────────
    private val SAMPLE_RATE = 44100
    private val CHANNEL_CONFIG_IN  = AudioFormat.CHANNEL_IN_STEREO
    private val CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_STEREO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT)
    private val CHUNK_SIZE = 1024  // 1 KB — keep small for low latency

    // ── Ports ────────────────────────────────────────────────────────────────
    private val APP_PORT  = 50005
    private val HTTP_PORT = 8080

    // ── Sockets ──────────────────────────────────────────────────────────────
    private var appServerSocket: ServerSocket? = null
    private var httpServer: ServerSocket? = null
    private var clientSocket: Socket? = null   // Listener mode only

    // ── Broadcast list (shared by both App and Browser clients) ──────────────


    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val udpSendBuf = ByteArray(16384)
    private val udpSendHeader = ByteBuffer.wrap(udpSendBuf)
    private val udpDatagram = java.net.DatagramPacket(udpSendBuf, udpSendBuf.size)

    // ════════════════════════════════════════════════════════════════════════
    //  HOST
    // ════════════════════════════════════════════════════════════════════════

    fun startHost(projection: MediaProjection?) {
        isStreaming.set(true)
        streamScope.launch {
            try {
                if (!isStreaming.get()) return@launch
                // WebRTC pairing is private. Do not advertise or open the LAN servers.
                if (browser != null) {
                    startAudioCapture(projection)
                    return@launch
                }
                if (screen && projection != null) feed = ScreenFeed(context,projection,saver)
                onStatus("Host: Starting servers…")

                if (pin.isEmpty()) launch(Dispatchers.IO) { runAppServer() }
                launch(Dispatchers.IO) { runCatching { Nearby.respond { isStreaming.get() } }.onFailure { onStatus("Discovery unavailable") } }
                launch(Dispatchers.IO) { runCatching { runAdvanced() }.onFailure { if (isStreaming.get()) onStatus("Android server failed: $it") } }
                launch(Dispatchers.IO) { runCatching { runUdpAudioServer() } }
                launch(Dispatchers.IO) { runHttpServer() }
                startAudioCapture(projection)

            } catch (e: Exception) {
                onStatus("Host Error: ${e.message}")
                close()
            } finally {
                ended()
            }
        }
    }

    /** Accepts raw-TCP connections from Android listener apps. */
    private fun runAppServer() {
        try {
            appServerSocket = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(APP_PORT))
            }
            onStatus("Host: App server ready on port $APP_PORT")

            while (isStreaming.get()) {
                val client = appServerSocket?.accept() ?: continue
                client.tcpNoDelay = true   // Nagle OFF — critical for low latency
                onStatus("App client connected: ${client.inetAddress.hostAddress}")
                if (client.inetAddress.hostAddress.orEmpty() in blocked) client.close()
                else streamScope.launch { runCatching { serve(client,false) } }
            }
        } catch (e: Exception) {
            if (isStreaming.get()) onStatus("App server stopped: ${e.message}")
        }
    }

    /** Accepts HTTP connections from web browsers. */
    private fun runHttpServer() {
        try {
            httpServer = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(HTTP_PORT))
            }
            onStatus("Host: Web server ready on port $HTTP_PORT")
            onStatus("Browser → http://<IP>:8080")

            while (isStreaming.get()) {
                val client = httpServer?.accept() ?: continue
                streamScope.launch(Dispatchers.IO) { handleHttpClient(client) }
            }
        } catch (e: Exception) {
            if (isStreaming.get()) onStatus("Web server stopped: ${e.message}")
        }
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input  = socket.getInputStream()
            val output = socket.getOutputStream()

            socket.soTimeout = 5000
            // Consume HTTP request headers
            val buf = ByteArray(4096)
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n == -1) break
                total += n
                if (String(buf, 0, total).contains("\r\n\r\n")) break
            }

            val requestStr = String(buf, 0, total)
            val firstLine = requestStr.lines().firstOrNull() ?: ""
            val path = firstLine.substringAfter("GET ", "").substringBefore(' ').substringBefore('?')
            fun reply(status: String, type: String, data: ByteArray) {
                socket.use {
                    output.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nCache-Control: no-store\r\n" +
                        "Content-Length: ${data.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    output.write(data)
                }
            }
            val media = path in listOf("/stream","/screen.jpg","/opus","/access")
            if (media && socket.inetAddress.hostAddress.orEmpty() in blocked) {
                reply("403 Forbidden","text/plain",byteArrayOf())
                return
            }
            if (media && pin.isNotEmpty()) {
                val token = android.util.Base64.encodeToString("audio:$pin".toByteArray(),android.util.Base64.NO_WRAP)
                val authorized = requestStr.lines().any {
                    it.substringBefore(':').equals("Authorization",true) && it.substringAfter(':').trim() == "Basic $token"
                }
                if (!authorized) {
                    socket.use { output.write("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"Use audio and host PIN\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) }
                    return
                }
            }
            if (path == "/access") {
                socket.use { output.write("HTTP/1.1 303 See Other\r\nLocation: /\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) }
                return
            }
            if (path == "/screen.jpg") {
                val jpeg = feed?.jpeg
                reply(if (jpeg == null) "404 Not Found" else "200 OK","image/jpeg",jpeg ?: byteArrayOf())
                return
            }
            if (path == "/opus") {
                val codec = runCatching { OpusStream() }.getOrNull()
                if (codec == null) {
                    reply("501 Not Implemented","text/plain",byteArrayOf())
                    return
                }
                codec.use {
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/ogg; codecs=opus\r\n" +
                        "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
                    codec.begin(output)
                    serve(socket,false,opus=codec)
                }
                return
            }
            if (path != "/stream") {
                val file = if (path == "/") "index.html" else path.removePrefix("/")
                val mime = when (file) {
                    "index.html" -> "text/html; charset=utf-8"
                    "sw.js", "player.js" -> "application/javascript"
                    "manifest.webmanifest" -> "application/manifest+json"
                    "192.png", "512.png" -> "image/png"
                    else -> null
                }
                socket.use {
                    val body = if (mime == null) byteArrayOf()
                        else context.assets.open(file).use { it.readBytes() }
                    val status = if (mime == null) "404 Not Found" else "200 OK"
                    output.write(("HTTP/1.1 $status\r\n" +
                        "Content-Type: ${mime ?: "text/plain"}\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    output.write(body)
                    output.flush()
                }
                return
            }

            // Stream audio response
            output.write(
                ("HTTP/1.1 200 OK\r\n" +
                 "Content-Type: audio/wav\r\n" +
                 "Connection: close\r\n" +
                 "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                 "Pragma: no-cache\r\n" +
                 "Expires: 0\r\n" +

                 "\r\n").toByteArray()
            )
            // WAV header with fake-infinite length so browsers treat it as a continuous stream
            output.write(createWavHeader(SAMPLE_RATE, 2, 16))
            output.flush()

            onStatus("Browser client connected: ${socket.inetAddress.hostAddress}")
            serve(socket,false)

        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(projection: MediaProjection?) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            val captureBufSize = MIN_BUFFER_SIZE.coerceAtLeast(CHUNK_SIZE * 16)
            audioRecord = if (projection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Internal system audio via MediaProjection
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AUDIO_FORMAT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_CONFIG_IN)
                            .build()
                    )
                    .setBufferSizeInBytes(captureBufSize)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            } else {
                // Microphone — try stereo, fall back to mono for device compatibility
                tryCreateMicRecord(captureBufSize)
            }

            audioRecord?.startRecording()
            val buffer = ByteArray(CHUNK_SIZE)
            val isMic = projection == null
            // Both network protocols expect stereo, even on mono-only microphones.
            val stereo = if (audioRecord?.channelCount == 1) ByteArray(CHUNK_SIZE * 2) else null

            while (isStreaming.get()) {
                val read = audioRecord?.read(buffer, 0, CHUNK_SIZE) ?: 0
                if (read < 0) error("AudioRecord read failed ($read)")
                if (read == 0) continue
                if (isMic) applyMicHeadroom(buffer, read)
                if (stereo == null) {
                    broadcastAudio(buffer, read)
                } else {
                    for (i in 0 until read step 2) {
                        val offset = 2 * i
                        stereo[offset] = buffer[i]
                        stereo[offset + 1] = buffer[i + 1]
                        stereo[offset + 2] = buffer[i]
                        stereo[offset + 3] = buffer[i + 1]
                    }
                    broadcastAudio(stereo, read * 2)
                }
            }
        } catch (e: Exception) {
            onStatus("Capture error: ${e.message}")
        } finally {
            close()
        }
    }

    /** Applies 0.90x headroom to raw PCM16 mic audio to avoid ADC peak clipping on PC speakers. */
    private fun applyMicHeadroom(pcm: ByteArray, length: Int) {
        var i = 0
        while (i + 1 < length) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            val scaled = (sample * 29491) / 32768
            pcm[i] = (scaled and 0xFF).toByte()
            pcm[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun attachNoiseSuppressor(rec: AudioRecord) {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else null
    }

    /**
     * Tries stereo mic first; silently falls back to mono if the device doesn't support it.
     * Each mono sample is sent to both output channels.
     */
    @SuppressLint("MissingPermission")
    private fun tryCreateMicRecord(bufSize: Int = MIN_BUFFER_SIZE.coerceAtLeast(CHUNK_SIZE * 16)): AudioRecord {
        return try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT, bufSize
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                attachNoiseSuppressor(rec)
                rec
            } else { rec.release(); createMonoMicRecord() }
        } catch (_: Exception) {
            onStatus("Stereo mic unavailable — falling back to mono")
            createMonoMicRecord()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createMonoMicRecord(): AudioRecord {
        val monoBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AUDIO_FORMAT
        ).coerceAtLeast(CHUNK_SIZE * 8)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AUDIO_FORMAT, monoBuffer
        )
        if (rec.state == AudioRecord.STATE_INITIALIZED) attachNoiseSuppressor(rec)
        return rec
    }

    private val peers = java.util.concurrent.ConcurrentHashMap<Socket,java.util.concurrent.ArrayBlockingQueue<ByteArray>>()
    private val udpPeers = java.util.concurrent.ConcurrentHashMap<java.net.SocketAddress, Long>()
    private var udpServerSocket: java.net.DatagramSocket? = null
    private var udpSeq = 0
    private val blocked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var advanced: ServerSocket? = null
    private var feed: ScreenFeed? = null
    private var eq: android.media.audiofx.Equalizer? = null
    @Volatile private var volume = 85
    private var bass = 50
    private var treble = 50

    @Volatile private var outputDevice: AudioDeviceInfo? = null

    fun routeTo(device: AudioDeviceInfo?) {
        outputDevice = device
        val track = audioTrack ?: return
        if (!track.setPreferredDevice(device)) onStatus("Output unavailable. Using system routing.")
    }

    fun tone(level: Int, low: Int, high: Int) {
        volume = level
        bass = low
        treble = high
        runCatching {
            audioTrack?.setVolume(level / 100f)
            eq?.let { effect ->
                val range = effect.bandLevelRange
                for (i in 0 until effect.numberOfBands) {
                    val value = when (i) {
                        0 -> low
                        effect.numberOfBands - 1 -> high
                        else -> 50
                    }
                    effect.setBandLevel(i.toShort(), ((value-50)*20).coerceIn(range[0].toInt(),range[1].toInt()).toShort())
                }
            }
        }
    }

    fun listeners() = (peers.keys.mapNotNull { it.inetAddress.hostAddress } +
        udpPeers.keys.mapNotNull { (it as? java.net.InetSocketAddress)?.address?.hostAddress }).distinct()
    fun block(ip: String) {
        blocked.add(ip)
        peers.keys.filter { it.inetAddress.hostAddress == ip }.forEach { runCatching { it.close() } }
        udpPeers.keys.filter { (it as? java.net.InetSocketAddress)?.address?.hostAddress == ip }.forEach { udpPeers.remove(it) }
    }

    private fun updateTotalClients() {
        onClientCountChanged?.invoke(peers.size + udpPeers.size)
    }

    private fun serve(socket: Socket, framed: Boolean, talk: Boolean = false, opus: OpusStream? = null) {
        val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(32)
        peers[socket] = queue
        updateTotalClients()
        try {
            if (talk) streamScope.launch { runCatching { playReply(socket) } }
            while (isStreaming.get() && !socket.isClosed) {
                val packet = queue.poll(1,java.util.concurrent.TimeUnit.SECONDS) ?: continue
                val start = if (framed) 0 else 12
                if (opus == null) socket.getOutputStream().write(packet,start,packet.size-start)
                else opus.write(packet)
            }
        } finally {
            peers.remove(socket)
            socket.close()
            updateTotalClients()
        }
    }

    private fun runUdpAudioServer() {
        val sock = java.net.DatagramSocket(null).apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress(50008))
            runCatching { trafficClass = 0xB8 } // WMM AC_VO low-latency Wi-Fi QoS priority
            soTimeout = 500
            sendBufferSize = 65536
        }
        udpServerSocket = sock
        onStatus("Host: Low-latency UDP ready on port 50008")
        val recvBuf = ByteArray(256)
        sock.use {
            while (isStreaming.get()) {
                val pkt = java.net.DatagramPacket(recvBuf, recvBuf.size)
                try {
                    sock.receive(pkt)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val ip = pkt.address.hostAddress.orEmpty()
                if (ip in blocked) continue
                val msg = String(pkt.data, 0, pkt.length).trim()
                if (msg.startsWith("JOIN:") || msg.startsWith("PING:")) {
                    val reqPin = msg.substringAfter(":", "")
                    if (reqPin == pin) {
                        val isNew = udpPeers.put(pkt.socketAddress, System.currentTimeMillis()) == null
                        if (isNew) {
                            updateTotalClients()
                            onStatus("UDP listener connected: $ip")
                        }
                        if (msg.startsWith("JOIN:")) {
                            val ack = "OK:${System.currentTimeMillis()}".toByteArray()
                            runCatching { sock.send(java.net.DatagramPacket(ack, ack.size, pkt.socketAddress)) }
                        }
                    } else if (msg.startsWith("JOIN:")) {
                        val rej = "ERR_PIN".toByteArray()
                        runCatching { sock.send(java.net.DatagramPacket(rej, rej.size, pkt.socketAddress)) }
                    }
                } else if (msg == "BYE") {
                    if (udpPeers.remove(pkt.socketAddress) != null) updateTotalClients()
                }
            }
        }
    }

    private fun runAdvanced() {
        val server = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(50006)) }
        advanced = server
        server.use {
            while (isStreaming.get()) {
                val socket = server.accept()
                streamScope.launch {
                    runCatching {
                        socket.use connection@{
                            if (socket.inetAddress.hostAddress.orEmpty() in blocked) return@connection
                            socket.soTimeout = 4000
                            socket.tcpNoDelay = true
                            val input = java.io.DataInputStream(socket.getInputStream())
                            val output = java.io.DataOutputStream(socket.getOutputStream())
                            val size = input.readUnsignedByte()
                            require(size <= 8)
                            val key = ByteArray(size).also { input.readFully(it) }
                            val talk = input.readBoolean() && intercom
                            if (String(key) != pin) { output.writeByte(0); return@connection }
                            output.writeByte(if (talk) 2 else 1)
                            output.writeLong(System.currentTimeMillis())
                            socket.soTimeout = 0
                            serve(socket,true,talk)
                        }
                    }
                }
            }
        }
    }

    private fun playReply(socket: Socket) {
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AUDIO_FORMAT).build())
            .setBufferSizeInBytes(maxOf(4096,AudioTrack.getMinBufferSize(16000,AudioFormat.CHANNEL_OUT_MONO,AUDIO_FORMAT))).build()
        try {
            track.play()
            val data = ByteArray(640)
            val source = java.io.DataInputStream(socket.getInputStream())
            while (isStreaming.get() && !socket.isClosed) {
                source.readFully(data)
                track.write(data,0,data.size)
            }
        } catch (_: Exception) {} finally { track.release() }
    }

    @SuppressLint("MissingPermission")
    private fun sendReply(socket: Socket) {
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,
            AudioFormat.CHANNEL_IN_MONO,AUDIO_FORMAT,maxOf(4096,AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AUDIO_FORMAT)))
        try {
            mic.startRecording()
            val data = ByteArray(640)
            while (isStreaming.get() && !socket.isClosed) {
                val size = mic.read(data,0,data.size)
                if (size <= 0) break
                socket.getOutputStream().write(data,0,size)
            }
        } finally { mic.release() }
    }

    private fun broadcastAudio(buffer: ByteArray, length: Int) {
        if (browser != null) {
            browser.offer(buffer, length)
            return
        }
        val uSock = udpServerSocket
        if (uSock != null && udpPeers.isNotEmpty() && length + 10 <= udpSendBuf.size) {
            synchronized(udpSendBuf) {
                val now = System.currentTimeMillis()
                udpSeq = (udpSeq + 1) and 0xFFFF
                udpSendHeader.clear()
                udpSendHeader.putShort(udpSeq.toShort())
                udpSendHeader.putLong(now)
                System.arraycopy(buffer, 0, udpSendBuf, 10, length)
                udpDatagram.length = length + 10
                var removed = false
                val it = udpPeers.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (now - entry.value > 5000L) {
                        it.remove()
                        removed = true
                    } else {
                        udpDatagram.socketAddress = entry.key
                        runCatching { uSock.send(udpDatagram) }
                    }
                }
                if (removed) updateTotalClients()
            }
        }
        if (peers.isNotEmpty()) {
            val packet = ByteBuffer.allocate(length+12).putLong(System.currentTimeMillis())
                .putInt(length).put(buffer,0,length).array()
            for (queue in peers.values) {
                if (!queue.offer(packet)) { queue.poll(); queue.offer(packet) }
            }
        }
    }

    fun startListener(hostIp: String) {
        isStreaming.set(true)
        streamScope.launch {
            var failures = 0
            while (isStreaming.get()) {
                try {
                    val socket = Socket()
                    clientSocket = socket
                    socket.use {
                        socket.tcpNoDelay = true
                        socket.soTimeout = 5000
                        try {
                            socket.connect(java.net.InetSocketAddress(hostIp,50006),3500)
                        } catch (e: java.net.ConnectException) {
                            if (pin.isNotEmpty() || intercom || synchronizedPlay) throw e
                            Socket().use { legacy ->
                                clientSocket = legacy
                                legacy.soTimeout = 5000
                                legacy.connect(java.net.InetSocketAddress(hostIp,APP_PORT),3000)
                                onStatus("Connected to $hostIp")
                                startAudioPlayback(java.io.DataInputStream(legacy.getInputStream()),0,0,true)
                            }
                            return@use
                        }
                        val input = java.io.DataInputStream(socket.getInputStream())
                        val output = java.io.DataOutputStream(socket.getOutputStream())
                        val sent = System.currentTimeMillis()
                        output.write(byteArrayOf(pin.length.toByte()) + pin.toByteArray() + byteArrayOf(if (intercom) 1 else 0))
                        val accepted = input.readUnsignedByte()
                        if (accepted == 0) {
                            isStreaming.set(false)
                            onStatus("PIN rejected. Enter Host PIN.")
                            onPinRequired?.invoke()
                            return@launch
                        }
                        val remote = input.readLong()
                        val rtt = System.currentTimeMillis() - sent
                        val offset = sent + rtt/2 - remote
                        if (accepted == 2 && intercom) launch(Dispatchers.IO) {
                            runCatching { sendReply(socket) }.onFailure { onStatus("Intercom stopped") }
                        } else if (intercom) onStatus("Host disabled intercom")
                        if (micBridge) setMicBridgeEnabled(true, hostIp)
                        failures = 0
                        onStatus("Connected to $hostIp")
                        startAudioPlayback(input,offset,rtt)
                    }
                } catch (e: Exception) {
                    if (isStreaming.get()) onStatus("Connection lost. Retrying…")
                }
                if (isStreaming.get()) delay(minOf(10000L,1000L shl minOf(4,failures++)))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun setBluetoothScoActive(enable: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (enable) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val bt = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    }
                    if (bt != null) am.setCommunicationDevice(bt)
                } else {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.clearCommunicationDevice()
                } else {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    fun setMicBridgeEnabled(enabled: Boolean, hostIp: String) {
        if (enabled) {
            if (isMicBridgeActive.getAndSet(true)) return
            micBridgeJob = streamScope.launch(Dispatchers.IO) { runUdpMicSender(hostIp) }
        } else {
            isMicBridgeActive.set(false)
            micBridgeJob?.cancel()
            micBridgeJob = null
            setBluetoothScoActive(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun runUdpMicSender(hostIp: String) {
        var mic: AudioRecord? = null
        var aec: android.media.audiofx.AcousticEchoCanceler? = null
        var ns: android.media.audiofx.NoiseSuppressor? = null
        var sock: java.net.DatagramSocket? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            setBluetoothScoActive(true)
            val addr = java.net.InetAddress.getByName(hostIp.trim().substringBefore(":"))
            sock = java.net.DatagramSocket().apply { soTimeout = 900 }
            val joinMsg = "JOIN:$pin".toByteArray()
            sock.send(java.net.DatagramPacket(joinMsg, joinMsg.size, addr, 50009))

            val ackBuf = ByteArray(128)
            val ackPkt = java.net.DatagramPacket(ackBuf, ackBuf.size)
            try {
                sock.receive(ackPkt)
            } catch (_: java.net.SocketTimeoutException) {
                onStatus("Mic Bridge: Host did not respond on UDP 50009")
                isMicBridgeActive.set(false)
                return
            }
            val reply = String(ackPkt.data, 0, ackPkt.length).trim()
            if (reply == "ERR_PIN") {
                onStatus("Mic Bridge: Host PIN rejected.")
                isMicBridgeActive.set(false)
                onPinRequired?.invoke()
                return
            }
            if (!reply.startsWith("OK_MIC")) {
                isMicBridgeActive.set(false)
                return
            }

            val rate = 16000
            val chunkBytes = 640 // 20ms @ 16kHz mono PCM16
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AUDIO_FORMAT)
                .coerceAtLeast(chunkBytes * 4)
            mic = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AUDIO_FORMAT,
                minBuf
            )
            if (mic.state != AudioRecord.STATE_INITIALIZED) {
                onStatus("Mic Bridge: Could not open microphone")
                return
            }
            runCatching {
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    aec = android.media.audiofx.AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true }
                }
                if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns = android.media.audiofx.NoiseSuppressor.create(mic.audioSessionId)?.apply { enabled = true }
                }
            }
            mic.startRecording()
            onStatus("Mic Bridge active -> $hostIp:50009 (BT Headset)")

            val pingJob = streamScope.launch(Dispatchers.IO) {
                val pingBytes = "PING:$pin".toByteArray()
                val pingPkt = java.net.DatagramPacket(pingBytes, pingBytes.size, addr, 50009)
                while (isMicBridgeActive.get() && isStreaming.get()) {
                    runCatching { sock.send(pingPkt) }
                    delay(1200)
                }
            }

            val pcm = ByteArray(chunkBytes)
            val pktBuf = ByteArray(chunkBytes + 2)
            var seq = 0
            while (isMicBridgeActive.get() && isStreaming.get()) {
                val read = mic.read(pcm, 0, chunkBytes)
                if (read <= 0) break
                seq = (seq + 1) and 0xFFFF
                pktBuf[0] = ((seq ushr 8) and 0xFF).toByte()
                pktBuf[1] = (seq and 0xFF).toByte()
                System.arraycopy(pcm, 0, pktBuf, 2, read)
                sock.send(java.net.DatagramPacket(pktBuf, read + 2, addr, 50009))
            }
            pingJob.cancel()
        } catch (e: Exception) {
            if (isMicBridgeActive.get()) onStatus("Mic Bridge stopped: ${e.message}")
        } finally {
            runCatching { sock?.send(java.net.DatagramPacket("BYE".toByteArray(), 3, java.net.InetAddress.getByName(hostIp.trim().substringBefore(":")), 50009)) }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { mic?.stop(); mic?.release() }
            runCatching { sock?.close() }
            isMicBridgeActive.set(false)
            setBluetoothScoActive(false)
        }
    }

    private fun startAudioPlayback(input: java.io.DataInputStream, offset: Long, rtt: Long, legacy: Boolean = false) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val forVoiceCall = isMicBridgeActive.get() || micBridge

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(if (forVoiceCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                        .setContentType(if (forVoiceCall) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AUDIO_FORMAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG_OUT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(MIN_BUFFER_SIZE,AudioTrack.getMinBufferSize(SAMPLE_RATE,CHANNEL_CONFIG_OUT,AUDIO_FORMAT)))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)  // Keep — critical for A/V sync
                .build()

            val track = audioTrack ?: return
            routeTo(outputDevice)
            eq = runCatching { android.media.audiofx.Equalizer(0,track.audioSessionId).apply { enabled = true } }.getOrNull()
            tone(volume,bass,treble)
            track.play()
            val buffer = ByteArray(16384)
            var target = if (synchronizedPlay) 250L else if (saver) 90L else 24L
            var last = 0L
            var underruns = 0
            var frames = 0L
            while (isStreaming.get()) {
                val captured = if (legacy) System.currentTimeMillis() else input.readLong() + offset
                val n = if (legacy) CHUNK_SIZE else input.readInt()
                require(n in 4..buffer.size && n % 4 == 0)
                input.readFully(buffer,0,n)
                val now = System.currentTimeMillis()
                val age = now - captured
                val queued = (frames - (track.playbackHeadPosition.toLong() and 0xffffffffL)).coerceAtLeast(0)*1000/SAMPLE_RATE
                if (now-last > 2000) {
                    val drops = track.underrunCount - underruns
                    underruns = track.underrunCount
                    if (!synchronizedPlay && !saver) target = (target + if (drops > 0) 12 else -2).coerceIn(18L,120L)
                    val network = if (legacy) "Legacy" else "RTT ${rtt}ms at join • age ${age}ms"
                    meter("$network • buffer ${queued}ms • ${if (drops > 0) "Unstable" else "Stable"}")
                    last = now
                }
                if (age > target + 100 && age < 5000) continue
                val wait = target - age - queued
                if (wait in 3..500) Thread.sleep(wait)
                var written = 0
                while (written < n) {
                    val count = track.write(buffer,written,n-written)
                    if (count <= 0) return
                    written += count
                }
                frames += n/4
            }
        } catch (e: Exception) {
            if (isStreaming.get()) onStatus("Playback error: ${e.message}")
        } finally {
            eq?.release()
            eq = null
            audioTrack?.stop()
            audioTrack?.release()
            audioTrack = null
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    //  CONTROL & UTILS
    // ════════════════════════════════════════════════════════════════════════

    fun stop() {
        isStreaming.set(false)
        close()
        onStatus("Stopped.")
    }

    @Synchronized private fun close() {
        isStreaming.set(false)
        isMicBridgeActive.set(false)
        micBridgeJob?.cancel()
        micBridgeJob = null
        setBluetoothScoActive(false)
        streamScope.cancel()
        runCatching { feed?.close() }
        feed = null
        peers.keys.forEach { runCatching { it.close() } }
        peers.clear()
        udpPeers.clear()
        runCatching { udpServerSocket?.close() }
        udpServerSocket = null
        onClientCountChanged?.invoke(0)
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        listOf(appServerSocket,httpServer,advanced).forEach { runCatching { it?.close() } }
        runCatching { clientSocket?.close() }
    }

    /**
     * Builds a 44-byte WAV header.
     * Data length is set to Int.MAX_VALUE so browsers see an "infinite" stream.
     */
    private fun createWavHeader(sampleRate: Int, channels: Short, bitDepth: Short): ByteArray {
        val dataLen  = Int.MAX_VALUE - 44
        val byteRate = sampleRate * channels * (bitDepth / 8)
        val header   = ByteArray(44)
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(dataLen + 36)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels)
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * (bitDepth / 8)).toShort())
            putShort(bitDepth)
            put("data".toByteArray())
            putInt(dataLen)
        }
        return header
    }
}
