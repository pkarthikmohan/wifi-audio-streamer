package com.example.wifiaudiostreamer

import java.net.*
import android.os.SystemClock

object Nearby {
    private const val PORT = 50007
    private const val QUERY = "WIFI_AUDIO_DISCOVER_21"
    private const val REPLY = "WIFI_AUDIO_HOST_21 "

    fun respond(active: () -> Boolean) {
        DatagramSocket(PORT).use { socket ->
            socket.soTimeout = 500
            while (active()) {
                val packet = DatagramPacket(ByteArray(128), 128)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                if (String(packet.data, 0, packet.length) != QUERY) continue
                val data = (REPLY + android.os.Build.MODEL.take(40)).toByteArray()
                socket.send(DatagramPacket(data, data.size, packet.socketAddress))
            }
        }
    }

    fun scan(): Map<String, String> {
        val found = linkedMapOf<String, String>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 300
            val data = QUERY.toByteArray()
            val destinations = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.toSet() +
                InetAddress.getByName("255.255.255.255")
            repeat(3) {
                destinations.forEach { addr ->
                    runCatching { socket.send(DatagramPacket(data, data.size, addr, PORT)) }
                }
                val until = SystemClock.elapsedRealtime() + 800
                while (SystemClock.elapsedRealtime() < until) {
                    val p = DatagramPacket(ByteArray(128), 128)
                    try { socket.receive(p) } catch (_: SocketTimeoutException) { continue }
                    val text = String(p.data, 0, p.length)
                    if (text.startsWith(REPLY) && p.address is Inet4Address)
                        found[p.address.hostAddress ?: continue] = text.removePrefix(REPLY).take(40)
                }
            }
        }
        return found
    }
}
