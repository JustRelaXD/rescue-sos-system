package com.rescuesos

import android.content.Context
import java.util.UUID

object Prefs {
    private const val NAME = "rescue_sos"

    // St. Joseph Engineering College, Vamanjoor, Mangalore
    const val DEMO_LAT = 12.91080
    const val DEMO_LNG = 74.89868
    const val DEFAULT_BACKEND = "http://10.0.2.2:5000"

    fun get(context: Context) =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun userId(context: Context): String {
        val stored = get(context).getString("user_id", null)
        if (!stored.isNullOrBlank()) return stored
        val created = "user-" + UUID.randomUUID().toString().take(8)
        get(context).edit().putString("user_id", created).apply()
        return created
    }

    fun displayName(context: Context) =
        get(context).getString("display_name", "Rescue user") ?: "Rescue user"

    fun backendBase(context: Context) =
        (get(context).getString("backend_url", DEFAULT_BACKEND) ?: DEFAULT_BACKEND)
            .trim()
            .trimEnd('/')

    fun demoPin(context: Context) = get(context).getBoolean("demo_pin", false)

    fun contactName(context: Context) = get(context).getString("contact_name", "") ?: ""

    fun contactPhone(context: Context) = get(context).getString("contact_phone", "") ?: ""

    fun save(
        context: Context,
        displayName: String,
        backend: String,
        demoPin: Boolean,
        contactName: String,
        contactPhone: String
    ) {
        get(context).edit()
            .putString("display_name", displayName.trim().ifBlank { "Rescue user" })
            .putString("backend_url", backend.trim().ifBlank { DEFAULT_BACKEND }.trimEnd('/'))
            .putBoolean("demo_pin", demoPin)
            .putString("contact_name", contactName.trim())
            .putString("contact_phone", contactPhone.trim())
            .apply()
    }
}
