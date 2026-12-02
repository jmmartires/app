package com.example.remoteplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

class ReceiverService : Service() {

    companion object {
        const val ACTION_START = "com.example.remoteplay.START"
        const val ACTION_QUIT = "com.example.remoteplay.QUIT"
        const val ACTION_STOP_PLAYBACK = "com.example.remoteplay.STOP_PLAYBACK"
        const val KEY_ENABLED = "receiver_enabled"
        const val DEFAULT_VIDEO = "default_video.mp4"
        private const val CHANNEL_ID = "receiver"
        private const val ALERT_CHANNEL = "alert"
        private const val NOTIF_ID = 1
        private const val ALERT_ID = 2

        @Volatile
        var isRunning = false

        /** The looping player. PlayerActivity attaches its screen to this. */
        @Volatile
        var currentPlayer: MediaPlayer? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var helperOverlay: View? = null
    private var playWakeLock: PowerManager.WakeLock? = null
    private var listenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var savedVolume = -1

    private fun prefs(): SharedPreferences =
        getSharedPreferences("remoteplay", Context.MODE_PRIVATE)

    private fun videoFile() = File(filesDir, "video.mp4")

    /** Uses the video that ships inside the app when no video has been sent yet. */
    private fun copyDefaultVideo(): Boolean {
        return try {
            val tmp = File(filesDir, "video.tmp")
            assets.open(DEFAULT_VIDEO).use { inp ->
                FileOutputStream(tmp).use { inp.copyTo(it) }
            }
            tmp.renameTo(videoFile())
        } catch (e: Exception) {
            false
        }
    }

    private fun deviceId(): String = prefs().getString("device_id", null)
        ?: UUID.randomUUID().toString().replace("-", "").take(12).also {
            prefs().edit().putString("device_id", it).apply()
        }

    private fun deviceName(): String = Build.MODEL.replace("\n", " ").ifBlank { "Android phone" }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUIT -> {
                prefs().edit().putBoolean(KEY_ENABLED, false).apply()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_PLAYBACK -> {
                main.post { stopPlayback() }
                return START_STICKY
            }
        }

        // Reached by: the Start button, a reboot, or Android restarting us after a kill
        // (null intent). In the last case only continue if the receiver was switched on.
        if (intent == null && !prefs().getBoolean(KEY_ENABLED, false)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            try {
                showForeground()
            } catch (e: Exception) {
                // Android refused to start us in the background; the user can reopen the app.
                stopSelf()
                return START_NOT_STICKY
            }
            prefs().edit().putBoolean(KEY_ENABLED, true).apply()
            isRunning = true
            acquireListenLocks()
            ensureHelperOverlay()
            Thread { listen() }.start()
            Thread { answerDiscovery() }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        stopPlayback()
        releaseListenLocks()
        try {
            helperOverlay?.let {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it)
            }
        } catch (_: Exception) {
        }
        helperOverlay = null
        super.onDestroy()
    }

    // ---------- keep the phone reachable ----------

    private fun acquireListenLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            listenWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remoteplay:listen")
                .apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "remoteplay:wifi")
                .apply { setReferenceCounted(false); acquire() }
            multicastLock = wm.createMulticastLock("remoteplay:multicast")
                .apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
    }

    private fun releaseListenLocks() {
        try {
            listenWakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        listenWakeLock = null
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    /**
     * A 1-pixel invisible window. Having an overlay window on screen is what lets Android
     * allow this service to open the player screen from the background.
     */
    private fun ensureHelperOverlay() {
        if (helperOverlay != null || !Settings.canDrawOverlays(this)) return
        try {
            val v = View(this)
            val lp = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, lp)
            helperOverlay = v
        } catch (_: Exception) {
        }
    }

    // ---------- foreground notification ----------

    private fun showForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Receiver", NotificationManager.IMPORTANCE_LOW)
        )
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req,
            Intent(this, ReceiverService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Remote Play receiver is on")
            .setContentText("Waiting for PLAY / STOP from your other phone")
            .setOngoing(true)
            .addAction(0, "Stop video", action(ACTION_STOP_PLAYBACK, 1))
            .addAction(0, "Quit receiver", action(ACTION_QUIT, 2))
            .build()

        ServiceCompat.startForeground(
            this, NOTIF_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        )
    }

    // ---------- network: discovery + commands ----------

    /** Answers "who is there?" shouts from the controller phone. */
    private fun answerDiscovery() {
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(Net.UDP_PORT))
            udpSocket = s
            val buf = ByteArray(256)
            while (!s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (String(p.data, 0, p.length).trim() == "REMOTEPLAY_WHO") {
                    val reply = "REMOTEPLAY_HERE ${deviceId()} ${deviceName()}".toByteArray()
                    s.send(DatagramPacket(reply, reply.size, p.address, p.port))
                }
            }
        } catch (_: Exception) {
            // socket closed on shutdown, or port in use
        }
    }

    private fun listen() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(Net.TCP_PORT))
            serverSocket = ss
            while (!ss.isClosed) {
                val client = ss.accept()
                Thread { serve(client) }.start()
            }
        } catch (_: Exception) {
            // socket closed on shutdown, or port in use
        }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = 15000
            val inp = BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()
            fun reply(s: String) {
                out.write((s + "\n").toByteArray())
                out.flush()
            }

            val header = Net.readLine(inp) ?: return
            val parts = header.trim().split(" ")
            val cmd = parts.getOrNull(0)
            val pin = parts.getOrNull(1)
            if (cmd == "VERSION") {
                reply("VERSION ${Net.APP_VERSION}")
                return
            }
            if (cmd == "HELLO") {
                reply("HERE ${deviceId()} ${deviceName()}")
                return
            }
            val saved = prefs().getString("pin", "") ?: ""
            if (saved.isEmpty() || pin != saved) {
                reply("BAD_PIN")
                return
            }

            when (cmd) {
                "PING" -> reply("OK ${deviceId()} ${deviceName()}")
                "PLAY" -> {
                    if (!videoFile().exists() && !copyDefaultVideo()) {
                        reply("NO_VIDEO")
                    } else {
                        main.post { startPlayback() }
                        reply("OK")
                    }
                }
                "STOP" -> {
                    main.post { stopPlayback() }
                    reply("OK")
                }
                "CLOSEAPPS", "SLEEP" -> {
                    val svc = PhoneControlService.instance
                    if (svc == null) {
                        reply("NO_ACCESS")
                    } else {
                        reply("OK")
                        val lock = cmd == "SLEEP"
                        main.post {
                            stopPlayback()
                            svc.closeAllApps(lock)
                        }
                    }
                }
                "UPLOAD" -> {
                    val size = parts.getOrNull(2)?.toLongOrNull()
                    if (size == null || size <= 0) {
                        reply("BAD_REQUEST")
                        return
                    }
                    val tmp = File(filesDir, "video.tmp")
                    var ok = false
                    try {
                        FileOutputStream(tmp).use { fos ->
                            val buf = ByteArray(64 * 1024)
                            var left = size
                            while (left > 0) {
                                val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (n < 0) break
                                fos.write(buf, 0, n)
                                left -= n
                            }
                            ok = left == 0L
                        }
                    } catch (_: Exception) {
                    }
                    if (ok) {
                        main.post { stopPlayback() }
                        tmp.renameTo(videoFile())
                        reply("OK")
                    } else {
                        tmp.delete()
                        reply("ERROR")
                    }
                }
                else -> reply("BAD_REQUEST")
            }
        } catch (_: Exception) {
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    // ---------- playback ----------

    private fun startPlayback() {
        if (currentPlayer != null) return
        val file = videoFile()
        if (!file.exists()) return
        ensureHelperOverlay()

        // Max media volume (remember the old one so STOP can put it back).
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            am.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            0
        )

        // Wake the screen.
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        playWakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "remoteplay:playback"
        ).apply { acquire(60 * 60 * 1000L) }

        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.isLooping = true
            mp.setOnPreparedListener { it.start() }
            mp.setOnErrorListener { _, _, _ ->
                main.post { stopPlayback() }
                true
            }
            mp.prepareAsync()
            currentPlayer = mp
        } catch (_: Exception) {
            stopPlayback()
            return
        }

        openPlayerScreen()
    }

    /** Opens the full-screen player. Sound already plays even if Android blocks this. */
    private fun openPlayerScreen() {
        val intent = Intent(this, PlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            this, 10, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Backup route: a full-screen notification, in case a direct launch is blocked.
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL, "Playing video", NotificationManager.IMPORTANCE_HIGH)
            )
            val n = NotificationCompat.Builder(this, ALERT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Playing video")
                .setContentText("Tap to open")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .build()
            nm.notify(ALERT_ID, n)
        } catch (_: Exception) {
        }

        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun stopPlayback() {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ALERT_ID)
        } catch (_: Exception) {
        }
        PlayerActivity.current?.finish()

        val mp = currentPlayer
        currentPlayer = null
        try {
            mp?.setDisplay(null)
        } catch (_: Exception) {
        }
        try {
            mp?.stop()
        } catch (_: Exception) {
        }
        try {
            mp?.release()
        } catch (_: Exception) {
        }

        if (savedVolume >= 0) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
            savedVolume = -1
        }

        try {
            playWakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        playWakeLock = null
    }
}
