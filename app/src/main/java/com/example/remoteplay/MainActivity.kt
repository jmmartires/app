package com.example.remoteplay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("remoteplay", Context.MODE_PRIVATE) }

    private lateinit var panelReceiver: View
    private lateinit var panelController: View
    private lateinit var tvPin: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvVideoInfo: TextView
    private lateinit var tvReceiverStatus: TextView
    private lateinit var tvPaired: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnToggleReceiver: MaterialButton

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) uploadVideo(uri)
        }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Start the receiver whether or not it was granted.
            startReceiver()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        panelReceiver = findViewById(R.id.panelReceiver)
        panelController = findViewById(R.id.panelController)
        tvPin = findViewById(R.id.tvPin)
        tvIp = findViewById(R.id.tvIp)
        tvVideoInfo = findViewById(R.id.tvVideoInfo)
        tvReceiverStatus = findViewById(R.id.tvReceiverStatus)
        tvPaired = findViewById(R.id.tvPaired)
        tvStatus = findViewById(R.id.tvStatus)
        btnToggleReceiver = findViewById(R.id.btnToggleReceiver)

        // This phone's own pairing PIN (used when it is the one that plays). Made once.
        if (prefs.getString("pin", "").isNullOrEmpty()) {
            prefs.edit().putString("pin", Random.nextInt(100000, 1000000).toString()).apply()
        }

        findViewById<View>(R.id.btnModeReceiver).setOnClickListener { setMode("receiver") }
        findViewById<View>(R.id.btnModeController).setOnClickListener { setMode("controller") }

        // --- receiver side ---
        findViewById<View>(R.id.btnOverlay).setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
        findViewById<View>(R.id.btnBattery).setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        btnToggleReceiver.setOnClickListener {
            if (ReceiverService.isRunning) {
                startService(
                    Intent(this, ReceiverService::class.java).setAction(ReceiverService.ACTION_QUIT)
                )
                btnToggleReceiver.postDelayed({ refreshUi() }, 400)
            } else if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startReceiver()
            }
        }

        // --- controller side ---
        findViewById<View>(R.id.btnFind).setOnClickListener { findPhones() }
        findViewById<View>(R.id.btnManual).setOnClickListener { askManual() }
        findViewById<View>(R.id.btnSendVideo).setOnClickListener {
            if (prefs.getString("paired_pin", null) == null) {
                tvStatus.text = "Pair a phone first."
            } else {
                pickVideo.launch(arrayOf("video/*"))
            }
        }
        findViewById<View>(R.id.btnPlay).setOnClickListener { runCommand("PLAY") }
        findViewById<View>(R.id.btnStop).setOnClickListener { runCommand("STOP") }
        findViewById<View>(R.id.btnCloseApps).setOnClickListener { runCommand("CLOSEAPPS") }
        findViewById<View>(R.id.btnSleep).setOnClickListener { runCommand("SLEEP") }
        findViewById<View>(R.id.btnAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        setMode(prefs.getString("mode", "controller") ?: "controller")
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun setMode(mode: String) {
        prefs.edit().putString("mode", mode).apply()
        panelReceiver.visibility = if (mode == "receiver") View.VISIBLE else View.GONE
        panelController.visibility = if (mode == "controller") View.VISIBLE else View.GONE
        refreshUi()
    }

    private fun startReceiver() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, ReceiverService::class.java).setAction(ReceiverService.ACTION_START)
        )
        btnToggleReceiver.postDelayed({ refreshUi() }, 400)
    }

    private fun refreshUi() {
        // receiver panel
        tvPin.text = "Pairing PIN: ${prefs.getString("pin", "")}"
        tvIp.text = "This phone's IP: ${localIp()}"
        val vf = File(filesDir, "video.mp4")
        tvVideoInfo.text = if (vf.exists()) {
            "Video on this phone: ${vf.length() / (1024 * 1024)} MB"
        } else {
            "No video yet. Send one from the controller phone."
        }
        btnToggleReceiver.text =
            if (ReceiverService.isRunning) "Stop receiver" else "3. Start receiver"
        tvReceiverStatus.text = buildString {
            append(
                if (ReceiverService.isRunning)
                    "Receiver is running. You can close this app; it also restarts by itself after a reboot."
                else "Receiver is off."
            )
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                append("\nOverlay permission missing: the app can't open by itself. Sound will still play.")
            }
            if (PhoneControlService.instance == null) {
                append("\nPhone control is off: the controller can't close apps or lock this phone yet.")
            } else {
                append("\nPhone control is on.")
            }
        }

        // controller panel
        val name = prefs.getString("paired_name", null)
        tvPaired.text = if (name != null) "Paired with: $name" else "Not paired yet"
    }

    // ---------- controller: pairing ----------

    private fun findPhones() {
        tvStatus.text = "Looking for phones on this Wi-Fi..."
        Thread {
            var list = Net.discover(this, 2500)
            if (list.isEmpty()) {
                runOnUiThread { tvStatus.text = "Still looking (checking every address on this Wi-Fi)..." }
                list = Net.scan(this)
            }
            runOnUiThread { showPicker(list) }
        }.start()
    }

    private fun askManual() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val ipInput = EditText(this).apply {
            hint = "IP shown on the playing phone, e.g. 192.168.1.23"
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val pinInput = EditText(this).apply {
            hint = "Pairing PIN shown on that phone"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(ipInput)
        box.addView(pinInput)
        AlertDialog.Builder(this)
            .setTitle("Pair by IP address")
            .setView(box)
            .setPositiveButton("Pair") { _, _ ->
                pairManual(ipInput.text.toString().trim(), pinInput.text.toString().trim())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pairManual(ip: String, pin: String) {
        if (ip.isEmpty() || pin.isEmpty()) {
            tvStatus.text = "Enter both the IP address and the PIN."
            return
        }
        tvStatus.text = "Connecting to $ip..."
        Thread {
            val found = Net.hello(ip)
            runOnUiThread {
                if (found == null) {
                    tvStatus.text = "Couldn't reach $ip. Check the IP on the playing phone, that its " +
                        "receiver is running, and that both phones use the same Wi-Fi."
                } else {
                    pair(found, pin)
                }
            }
        }.start()
    }

    private fun showPicker(list: List<Net.Found>) {
        if (list.isEmpty()) {
            tvStatus.text = "No phone found. On the other phone open this app, tap " +
                "\"This phone plays\" and tap Start receiver. Both must be on the same Wi-Fi."
            return
        }
        tvStatus.text = ""
        val names = list.map { "${it.name} (${it.ip})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose the phone")
            .setItems(names) { _, i -> askPin(list[i]) }
            .show()
    }

    private fun askPin(found: Net.Found) {
        val input = EditText(this).apply {
            hint = "PIN shown on that phone"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("Enter the pairing PIN")
            .setView(input)
            .setPositiveButton("Pair") { _, _ -> pair(found, input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pair(found: Net.Found, pin: String) {
        tvStatus.text = "Pairing..."
        Thread {
            val reply = try {
                Net.talk(found.ip, "PING $pin")
            } catch (e: Exception) {
                "ERROR"
            }
            val msg = when {
                reply.startsWith("OK") -> {
                    prefs.edit()
                        .putString("paired_id", found.id)
                        .putString("paired_name", found.name)
                        .putString("paired_ip", found.ip)
                        .putString("paired_pin", pin)
                        .apply()
                    "Paired with ${found.name}. Now send a video, then tap PLAY."
                }
                reply == "BAD_PIN" -> "Wrong PIN."
                else -> "Couldn't connect to that phone."
            }
            runOnUiThread {
                tvStatus.text = msg
                refreshUi()
            }
        }.start()
    }

    // ---------- controller: commands ----------

    /** Sends a line to the paired phone; if its IP changed, finds it again and retries once. */
    private fun command(
        line: String,
        payload: ((OutputStream) -> Unit)? = null,
        readTimeout: Int = 5000
    ): String {
        val id = prefs.getString("paired_id", null) ?: return "NOT_PAIRED"
        var ip = prefs.getString("paired_ip", null)
        for (attempt in 0..1) {
            val cur = ip
            if (cur != null) {
                try {
                    return Net.talk(cur, line, payload, readTimeout)
                } catch (_: IOException) {
                }
            }
            if (attempt == 0) {
                val hit = Net.discover(this, 2500).firstOrNull { it.id == id }
                if (hit != null) {
                    ip = hit.ip
                    prefs.edit().putString("paired_ip", hit.ip).apply()
                }
            }
        }
        return "UNREACHABLE"
    }

    private fun runCommand(cmd: String) {
        val pin = prefs.getString("paired_pin", null)
        if (pin == null) {
            tvStatus.text = "Pair a phone first."
            return
        }
        tvStatus.text = "Sending $cmd..."
        Thread {
            val r = command("$cmd $pin")
            val msg = when {
                r.startsWith("OK") -> when (cmd) {
                    "PLAY" -> "Playing on the other phone."
                    "CLOSEAPPS" -> "Closing all apps on the other phone."
                    "SLEEP" -> "Closing all apps and locking the other phone."
                    else -> "Stopped."
                }
                r == "NO_ACCESS" ->
                    "Phone control is off on the other phone. There, open the app, tap \"This phone plays\", tap \"Allow phone control\" and switch it on."
                r == "NO_VIDEO" -> "That phone has no video yet. Tap \"Send a video to that phone\"."
                r == "BAD_PIN" -> "The PIN no longer matches. Pair again."
                r == "UNREACHABLE" ->
                    "Can't find the other phone. Check it's on the same Wi-Fi and its receiver is running."
                else -> "Reply: $r"
            }
            runOnUiThread { tvStatus.text = msg }
        }.start()
    }

    private fun uploadVideo(uri: Uri) {
        val pin = prefs.getString("paired_pin", null)
        if (pin == null) {
            tvStatus.text = "Pair a phone first."
            return
        }
        val size = sizeOf(uri)
        if (size <= 0) {
            tvStatus.text = "Couldn't read that video's size."
            return
        }
        tvStatus.text = "Sending video... 0%"
        Thread {
            var lastPct = -1
            val r = command("UPLOAD $pin $size", { out ->
                contentResolver.openInputStream(uri)?.use { inp ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        val pct = (sent * 100 / size).toInt()
                        if (pct != lastPct && pct % 5 == 0) {
                            lastPct = pct
                            runOnUiThread { tvStatus.text = "Sending video... $pct%" }
                        }
                    }
                }
            }, 60000)
            val msg = when {
                r.startsWith("OK") -> "Video sent. Tap PLAY to try it."
                r == "ERROR" -> "The other phone couldn't save the video (is its storage full?)."
                r == "UNREACHABLE" ->
                    "Can't find the other phone. Check it's on the same Wi-Fi and its receiver is running."
                r == "BAD_PIN" -> "The PIN no longer matches. Pair again."
                else -> "Reply: $r"
            }
            runOnUiThread { tvStatus.text = msg }
        }.start()
    }

    private fun sizeOf(uri: Uri): Long {
        try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                if (it.length > 0) return it.length
            }
        } catch (_: Exception) {
        }
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val l = c.getLong(0)
                    if (l > 0) return l
                }
            }
        } catch (_: Exception) {
        }
        return -1
    }

    private fun localIp(): String {
        try {
            val all = NetworkInterface.getNetworkInterfaces().toList()
            val ordered = all.sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            for (ni in ordered) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        return a.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {
        }
        return "not connected to Wi-Fi"
    }
}
