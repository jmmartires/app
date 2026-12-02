package com.example.remoteplay

import android.content.Context
import android.net.wifi.WifiManager
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Small helpers shared by the controller and the receiver. */
object Net {
    const val TCP_PORT = 8765
    const val UDP_PORT = 8766

    /** The version of this app. Receivers report it, so controllers can tell older apps apart. */
    const val APP_VERSION = 5

    /**
     * A phone that answered. [version] is the app version on it (0 = not known yet).
     * [id] is empty for very old apps that can't tell us their id.
     */
    data class Found(val id: String, val name: String, val ip: String, val version: Int = 0)

    /** Reads one text line (up to '\n') without buffering past it, so binary data can follow. */
    fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 512) return null
        }
    }

    /** Sends one command line (plus optional binary payload) and returns the one-line reply. */
    fun talk(
        ip: String,
        line: String,
        payload: ((OutputStream) -> Unit)? = null,
        readTimeout: Int = 5000
    ): String {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, TCP_PORT), 2000)
            s.soTimeout = readTimeout
            val out = BufferedOutputStream(s.getOutputStream())
            out.write((line + "\n").toByteArray())
            payload?.invoke(out)
            out.flush()
            return readLine(s.getInputStream()) ?: "NO_REPLY"
        }
    }

    private fun subnetBroadcast(ctx: Context): InetAddress? {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val d = wm.dhcpInfo
            if (d.ipAddress == 0 || d.netmask == 0) return null
            val b = (d.ipAddress and d.netmask) or d.netmask.inv()
            val bytes = ByteArray(4) { i -> ((b shr (8 * i)) and 0xff).toByte() }
            InetAddress.getByAddress(bytes)
        } catch (e: Exception) {
            null
        }
    }

    /** Asks a receiver which app version it runs. Returns 0 if it doesn't say. */
    private fun askVersion(ip: String, connectTimeout: Int): Int {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, TCP_PORT), connectTimeout)
                s.soTimeout = 1500
                s.getOutputStream().apply { write("VERSION\n".toByteArray()); flush() }
                val r = readLine(s.getInputStream())
                if (r != null && r.startsWith("VERSION ")) r.substring(8).trim().toIntOrNull() ?: 0 else 0
            }
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Asks one address "HELLO". A current receiver answers "HERE id name" without needing the PIN.
     * Older versions of the app don't know HELLO but still answer with an error line, which is
     * enough to tell that a Remote Play receiver is there:
     *   BAD_PIN      -> an earlier pairing version (can still PLAY / STOP / UPLOAD)
     *   BAD_REQUEST  -> the very first version (can only PLAY / STOP)
     */
    fun hello(ip: String, connectTimeout: Int = 2000): Found? {
        val reply: String? = try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, TCP_PORT), connectTimeout)
                s.soTimeout = 1500
                s.getOutputStream().apply { write("HELLO\n".toByteArray()); flush() }
                readLine(s.getInputStream())
            }
        } catch (e: Exception) {
            null
        }
        if (reply == null) return null

        val p = reply.split(" ", limit = 3)
        if (p.size >= 3 && p[0] == "HERE") {
            val v = askVersion(ip, connectTimeout)
            return Found(p[1], p[2], ip, if (v > 0) v else 4)
        }
        if (reply == "BAD_PIN") return Found("", "Older app version", ip, 3)
        if (reply == "BAD_REQUEST") return Found("", "Very old app version", ip, 1)
        return null
    }

    /** Backup search: tries every address on this Wi-Fi (x.x.x.1 to x.x.x.254) one by one. */
    fun scan(ctx: Context): List<Found> {
        val base = try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ip = wm.dhcpInfo.ipAddress
            if (ip == 0) null else "${ip and 0xff}.${(ip shr 8) and 0xff}.${(ip shr 16) and 0xff}"
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val found = java.util.Collections.synchronizedList(mutableListOf<Found>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        for (i in 1..254) {
            pool.execute {
                hello("$base.$i", 400)?.let { found.add(it) }
            }
        }
        pool.shutdown()
        try {
            pool.awaitTermination(12, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        return found.toList()
    }

    /** Shouts "who is there?" on the Wi-Fi and collects answers from receivers for a moment. */
    fun discover(ctx: Context, timeoutMs: Int): List<Found> {
        val found = LinkedHashMap<String, Found>()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 400
                val msg = "REMOTEPLAY_WHO".toByteArray()
                val targets = listOfNotNull(
                    subnetBroadcast(ctx),
                    InetAddress.getByName("255.255.255.255")
                )
                repeat(2) {
                    for (t in targets) {
                        try {
                            s.send(DatagramPacket(msg, msg.size, t, UDP_PORT))
                        } catch (_: Exception) {
                        }
                    }
                }
                val end = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(256)
                while (System.currentTimeMillis() < end) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val text = String(p.data, 0, p.length).trim()
                        if (text.startsWith("REMOTEPLAY_HERE ")) {
                            val parts = text.split(" ", limit = 3)
                            val ip = p.address.hostAddress
                            if (parts.size >= 3 && ip != null) {
                                found[parts[1]] = Found(parts[1], parts[2], ip)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found.values.toList()
    }
}
