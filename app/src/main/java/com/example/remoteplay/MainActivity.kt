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
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("remoteplay", Context.MODE_PRIVATE) }

    private lateinit var panelReceiver: View
    private lateinit var panelController: View
    private lateinit var tvPin: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvVideoInfo: TextView
    private lateinit var tvReceiverStatus: TextView
    private lateinit var tvStatus: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var btnToggleReceiver: MaterialButton

    /** The phones this controller knows about (saved on this phone). */
    private lateinit var devices: MutableList<Device>
    private val checked: MutableSet<Device> = Collections.newSetFromMap(IdentityHashMap())

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) uploadFromUri(uri)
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
        tvStatus = findViewById(R.id.tvStatus)
        deviceList = findViewById(R.id.deviceList)
        btnToggleReceiver = findViewById(R.id.btnToggleReceiver)

        devices = DeviceStore.load(this)

        // This phone's own pairing PIN (used when it is the one that plays). Made once.
        if (prefs.getString("pin", "").isNullOrEmpty()) {
            prefs.edit().putString("pin", Random.nextInt(100000, 1000000).toString()).apply()
        }

        findViewById<View>(R.id.btnModeReceiver).setOnClickListener { setMode("receiver") }
        findViewById<View>(R.id.btnModeController).setOnClickListener { setMode("controller") }

        // --- receiver side ---
        findViewById<View>(R.id.btnChangePin).setOnClickListener { askChangePin() }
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
        findViewById<View>(R.id.btnAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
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
        findViewById<View>(R.id.btnAddDevice).setOnClickListener { showDeviceDialog(null) }
        findViewById<View>(R.id.btnFind).setOnClickListener { findPhones() }
        findViewById<View>(R.id.btnSendVideo).setOnClickListener {
            if (devices.isEmpty()) {
                tvStatus.text = "Add a phone first."
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Which video?")
                    .setItems(
                        arrayOf("Use the built-in video", "Choose a video from this phone")
                    ) { _, which ->
                        if (which == 0) uploadBuiltIn() else pickVideo.launch(arrayOf("video/*"))
                    }
                    .show()
            }
        }
        findViewById<View>(R.id.btnPlay).setOnClickListener { runCommand("PLAY") }
        findViewById<View>(R.id.btnStop).setOnClickListener { runCommand("STOP") }
        findViewById<View>(R.id.btnCloseApps).setOnClickListener { runCommand("CLOSEAPPS") }
        findViewById<View>(R.id.btnSleep).setOnClickListener { runCommand("SLEEP") }

        setMode(prefs.getString("mode", "controller") ?: "controller")
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        if (prefs.getString("mode", "controller") == "controller") checkAll()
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
        tvIp.text = "This phone's IP: ${localIp()}\nApp version: v${Net.APP_VERSION}"
        val vf = File(filesDir, "video.mp4")
        tvVideoInfo.text = if (vf.exists()) {
            "Video on this phone: ${vf.length() / (1024 * 1024)} MB"
        } else {
            "No custom video yet. The built-in video will play."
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
        renderDevices()
    }

    private fun askChangePin() {
        val input = EditText(this).apply {
            hint = "New PIN (4 to 10 digits)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getString("pin", ""))
        }
        val box = LinearLayout(this).apply {
            setPadding(48, 16, 48, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Change this phone's PIN")
            .setMessage("Controllers use this PIN to pair with this phone.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val p = input.text.toString().trim()
                if (Regex("\\d{4,10}").matches(p)) {
                    prefs.edit().putString("pin", p).apply()
                    refreshUi()
                } else {
                    Toast.makeText(this, "Use 4 to 10 digits.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- controller: the list of phones ----------

    private fun renderDevices() {
        deviceList.removeAllViews()
        if (devices.isEmpty()) {
            deviceList.addView(TextView(this).apply {
                text = "No phones yet. Tap \"Add a phone\" or search the Wi-Fi."
            })
            return
        }
        val inflater = LayoutInflater.from(this)
        for (d in devices) {
            val row = inflater.inflate(R.layout.item_device, deviceList, false)
            val cb = row.findViewById<CheckBox>(R.id.cbDevice)
            row.findViewById<TextView>(R.id.tvDevName).text = d.name
            row.findViewById<TextView>(R.id.tvDevInfo).text =
                if (d.status.isEmpty()) d.ip else "${d.ip} · ${d.status}"
            cb.isChecked = checked.contains(d)
            cb.setOnCheckedChangeListener { _, on ->
                if (on) checked.add(d) else checked.remove(d)
            }
            row.findViewById<View>(R.id.btnReconnect).setOnClickListener { reconnectDevice(d) }
            row.setOnLongClickListener {
                showDeviceMenu(d)
                true
            }
            deviceList.addView(row)
        }
    }

    private fun saveAndRender() {
        DeviceStore.save(this, devices)
        renderDevices()
    }

    private fun targets(): List<Device> {
        val sel = devices.filter { checked.contains(it) }
        return if (sel.isEmpty()) devices.toList() else sel
    }

    private fun showDeviceMenu(d: Device) {
        AlertDialog.Builder(this)
            .setTitle(d.name)
            .setItems(arrayOf("Edit", "Remove")) { _, which ->
                if (which == 0) {
                    showDeviceDialog(d)
                } else {
                    devices.remove(d)
                    checked.remove(d)
                    saveAndRender()
                }
            }
            .show()
    }

    private fun showDeviceDialog(existing: Device?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val nameIn = EditText(this).apply {
            hint = "Name (e.g. Nanay)"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(existing?.name ?: "")
        }
        val ipIn = EditText(this).apply {
            hint = "IP address (e.g. 192.168.1.6)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(existing?.ip ?: "")
        }
        val pinIn = EditText(this).apply {
            hint = "PIN shown on that phone"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(existing?.pin ?: "")
        }
        box.addView(nameIn)
        box.addView(ipIn)
        box.addView(pinIn)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add a phone" else "Edit phone")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                saveDevice(
                    existing,
                    nameIn.text.toString().trim(),
                    ipIn.text.toString().trim(),
                    pinIn.text.toString().trim()
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveDevice(existing: Device?, nameIn: String, ip: String, pin: String) {
        if (!Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(ip)) {
            Toast.makeText(this, "Enter the IP like 192.168.1.6", Toast.LENGTH_LONG).show()
            return
        }
        if (pin.isEmpty() || pin.contains(" ")) {
            Toast.makeText(this, "Enter the PIN (no spaces).", Toast.LENGTH_LONG).show()
            return
        }
        val name = nameIn.ifEmpty { "Phone" }
        val d: Device
        if (existing == null) {
            d = Device(name, ip, pin)
            devices.add(d)
        } else {
            d = existing
            if (d.ip != ip) d.id = null
            d.name = name
            d.ip = ip
            d.pin = pin
        }
        saveAndRender()
        quickCheck(d)
    }

    // ---------- controller: reaching the phones ----------

    private fun ping(ip: String, pin: String): String =
        try {
            Net.talk(ip, "PING $pin")
        } catch (e: Exception) {
            "UNREACHABLE"
        }

    /** Confirms the PIN with a phone we've found, and remembers its id and IP. */
    private fun verify(d: Device, f: Net.Found): String {
        val r = ping(f.ip, d.pin)
        return when {
            // BAD_REQUEST: the very first app version, which can't check PINs but does answer.
            r.startsWith("OK") || r == "BAD_REQUEST" -> {
                if (f.id.isNotEmpty()) d.id = f.id
                d.ip = f.ip
                d.version = if (f.version > 0) f.version else (Net.hello(f.ip, 1500)?.version ?: 0)
                "OK"
            }
            r == "BAD_PIN" -> "BAD_PIN"
            else -> "UNREACHABLE"
        }
    }

    /**
     * Gets back in touch with a phone: first at its saved IP, then by searching the Wi-Fi
     * (so it still works if the router gave the phone a new IP).
     * Returns OK, BAD_PIN or UNREACHABLE. Runs on a background thread.
     */
    private fun reconnect(d: Device, deepScan: Boolean): String {
        val direct = Net.hello(d.ip, 1500)
        if (direct != null && (d.id == null || direct.id.isEmpty() || direct.id == d.id)) {
            return verify(d, direct)
        }

        var found = Net.discover(this, 2500)
        if (found.isEmpty() && deepScan) found = Net.scan(this)

        val id = d.id
        if (id != null) {
            found.firstOrNull { it.id == id }?.let { return verify(d, it) }
        } else {
            // Never met this phone: it's the one that accepts our PIN.
            for (f in found) {
                if (verify(d, f) == "OK") return "OK"
            }
        }
        return "UNREACHABLE"
    }

    private fun reconnectDevice(d: Device) {
        d.status = "Reconnecting..."
        renderDevices()
        Thread {
            val r = reconnect(d, deepScan = true)
            d.status = when (r) {
                "OK" -> "Connected" + versionNote(d.version)
                "BAD_PIN" -> "Wrong PIN. Long-press to edit."
                else -> "Not found. Is its receiver running on the same Wi-Fi?"
            }
            runOnUiThread { saveAndRender() }
        }.start()
    }

    /** Quick look at whether a phone answers at its saved address. */
    private fun quickCheck(d: Device) {
        Thread {
            val f = Net.hello(d.ip, 1500)
            if (f == null) {
                d.version = 0
                d.status = "Not reachable. Tap Reconnect."
            } else if (d.id != null && f.id.isNotEmpty() && f.id != d.id) {
                d.status = "A different phone is at this IP. Tap Reconnect."
            } else {
                if (d.id == null && f.id.isNotEmpty()) d.id = f.id
                d.version = f.version
                d.status = "Online" + versionNote(f.version)
            }
            runOnUiThread { saveAndRender() }
        }.start()
    }

    private fun checkAll() {
        for (d in devices.toList()) quickCheck(d)
    }

    /** Sends a line to a phone; if it can't be reached, looks for it on the Wi-Fi and retries once. */
    private fun command(
        d: Device,
        line: String,
        payload: ((OutputStream) -> Unit)? = null,
        readTimeout: Int = 5000
    ): String {
        try {
            return Net.talk(d.ip, line, payload, readTimeout)
        } catch (_: IOException) {
        }
        if (reconnect(d, deepScan = false) == "OK") {
            try {
                return Net.talk(d.ip, line, payload, readTimeout)
            } catch (_: IOException) {
            }
        }
        return "UNREACHABLE"
    }

    /** " · app v5" for the current version, or a hint to update when the phone runs an older one. */
    private fun versionNote(v: Int): String = when {
        v <= 0 -> ""
        v >= Net.APP_VERSION -> " · app v$v"
        else -> " · older app (v$v), works but update it for all features"
    }

    private fun describe(cmd: String, r: String): String = when {
        r.startsWith("OK") -> when (cmd) {
            "PLAY" -> "Playing"
            "STOP" -> "Stopped"
            "CLOSEAPPS" -> "Closing all apps"
            "SLEEP" -> "Closing apps and locking"
            "UPLOAD" -> "Video sent"
            else -> "OK"
        }
        r == "NO_VIDEO" -> "No video on that phone yet. Use Send video."
        r == "BAD_PIN" -> "Wrong PIN. Long-press to edit."
        r == "NO_ACCESS" -> "Phone control is off on that phone (Allow phone control)."
        r == "BAD_REQUEST" -> "That phone has an older app version that can't do this. Update its app."
        r == "UNREACHABLE" -> "Can't reach it. Tap Reconnect."
        r == "ERROR" -> "That phone couldn't save the video (storage full?)."
        else -> "Reply: $r"
    }

    private fun runCommand(cmd: String) {
        val list = targets()
        if (list.isEmpty()) {
            tvStatus.text = "Add a phone first."
            return
        }
        tvStatus.text = "Sent $cmd to ${list.size} phone(s). Each phone's result is shown in the list."
        for (d in list) {
            d.status = "Sending..."
            Thread {
                val r = command(d, "$cmd ${d.pin}")
                d.status = describe(cmd, r)
                runOnUiThread { saveAndRender() }
            }.start()
        }
        renderDevices()
    }

    private fun uploadFromUri(uri: Uri) {
        val size = sizeOf(uri)
        if (size <= 0) {
            tvStatus.text = "Couldn't read that video's size."
            return
        }
        uploadVideo(size) { contentResolver.openInputStream(uri) }
    }

    /** Sends the video that comes inside the app. */
    private fun uploadBuiltIn() {
        val size = try {
            assets.open(ReceiverService.DEFAULT_VIDEO).use { it.readBytes().size.toLong() }
        } catch (e: Exception) {
            -1L
        }
        if (size <= 0) {
            tvStatus.text = "The built-in video is missing from this app."
            return
        }
        uploadVideo(size) { assets.open(ReceiverService.DEFAULT_VIDEO) }
    }

    private fun uploadVideo(size: Long, open: () -> java.io.InputStream?) {
        val list = targets()
        if (list.isEmpty()) {
            tvStatus.text = "Add a phone first."
            return
        }
        tvStatus.text = "Sending the video to ${list.size} phone(s), one after another..."
        Thread {
            for (d in list) {
                d.status = "Sending video... 0%"
                runOnUiThread { renderDevices() }
                var lastPct = -1
                val r = command(d, "UPLOAD ${d.pin} $size", { out ->
                    open()?.use { inp ->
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
                                d.status = "Sending video... $pct%"
                                runOnUiThread { renderDevices() }
                            }
                        }
                    }
                }, 120000)
                d.status = describe("UPLOAD", r)
                runOnUiThread { renderDevices() }
            }
            runOnUiThread {
                DeviceStore.save(this, devices)
                tvStatus.text = "Finished sending."
            }
        }.start()
    }

    // ---------- controller: searching the Wi-Fi ----------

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

    private fun showPicker(list: List<Net.Found>) {
        if (list.isEmpty()) {
            tvStatus.text = "No phone found. On the other phone open this app, tap " +
                "\"This phone plays\" and tap Start receiver. Both must be on the same Wi-Fi. " +
                "You can also use \"Add a phone\" and type its IP and PIN."
            return
        }
        tvStatus.text = ""
        val names = list.map { "${it.name} (${it.ip})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose the phone")
            .setItems(names) { _, i -> addFound(list[i]) }
            .show()
    }

    private fun addFound(found: Net.Found) {
        val known = devices.firstOrNull { it.id == found.id }
        if (known != null) {
            known.ip = found.ip
            known.status = "Connected"
            saveAndRender()
            tvStatus.text = "${known.name} is already in your list. Its IP was updated."
            return
        }
        val input = EditText(this).apply {
            hint = "PIN shown on that phone"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val box = LinearLayout(this).apply {
            setPadding(48, 16, 48, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("PIN for ${found.name}")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val pin = input.text.toString().trim()
                tvStatus.text = "Pairing..."
                Thread {
                    val r = ping(found.ip, pin)
                    runOnUiThread {
                        when {
                            r.startsWith("OK") -> {
                                devices.add(Device(found.name, found.ip, pin, found.id).also {
                                    it.status = "Connected"
                                })
                                saveAndRender()
                                tvStatus.text = "Added ${found.name}."
                            }
                            r == "BAD_PIN" -> tvStatus.text = "Wrong PIN."
                            else -> tvStatus.text = "Couldn't connect to that phone."
                        }
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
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
