package com.example.remoteplay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A phone the controller knows about. Only name, ip, pin and id are saved. */
data class Device(
    var name: String,
    var ip: String,
    var pin: String,
    var id: String? = null
) {
    /** Shown under the name; not saved. */
    @Transient
    var status: String = ""

    /** App version found on that phone (0 = not known); not saved. */
    @Transient
    var version: Int = 0
}

object DeviceStore {
    private const val PREFS = "remoteplay"
    private const val KEY = "devices_json"
    private const val SEEDED = "devices_seeded"

    /** The devices every fresh install starts with. */
    private val DEFAULTS = listOf(
        Device("Nanay", "192.168.1.6", "844577"),
        Device("Col", "192.168.1.59", "936719")
    )

    fun load(ctx: Context): MutableList<Device> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(SEEDED, false)) {
            // First run: start with the default devices (only ever done once, so
            // removing them later keeps them removed).
            val list = DEFAULTS.map { Device(it.name, it.ip, it.pin) }.toMutableList()
            save(ctx, list)
            prefs.edit().putBoolean(SEEDED, true).apply()
            return list
        }
        val out = mutableListOf<Device>()
        try {
            val arr = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Device(
                        o.optString("name", "Phone"),
                        o.optString("ip", ""),
                        o.optString("pin", ""),
                        if (o.has("id") && !o.isNull("id")) o.getString("id") else null
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun save(ctx: Context, list: List<Device>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(
                JSONObject()
                    .put("name", d.name)
                    .put("ip", d.ip)
                    .put("pin", d.pin)
                    .put("id", d.id ?: JSONObject.NULL)
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }
}
