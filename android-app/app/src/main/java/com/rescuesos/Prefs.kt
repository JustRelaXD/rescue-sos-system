package com.rescuesos

import android.content.Context
import java.util.UUID

object Prefs {
    private const val NAME = "rescue_sos"

    // St. Joseph Engineering College, Vamanjoor, Mangalore (manual demo pin)
    const val DEMO_LAT = 12.91080
    const val DEMO_LNG = 74.89868
    // Instabox Redroid has no GPS — fall back to the sandbox host pin
    const val INSTABOX_LAT = 48.5839
    const val INSTABOX_LNG = 7.7455
    const val DEFAULT_BACKEND = "https://safeskies.eu1.netbird.services"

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
        get(context).getString("display_name", "Safe Skies user") ?: "Safe Skies user"

    fun backendBase(context: Context): String {
        val stored = (get(context).getString("backend_url", null) ?: "").trim().trimEnd('/')
        if (stored != DEFAULT_BACKEND) {
            get(context).edit().putString("backend_url", DEFAULT_BACKEND).apply()
        }
        return DEFAULT_BACKEND
    }

    fun contactName(context: Context) = get(context).getString("contact_name", "") ?: ""

    fun contactPhone(context: Context) = get(context).getString("contact_phone", "") ?: ""

    fun contactName2(context: Context) = get(context).getString("contact_name_2", "") ?: ""

    fun contactPhone2(context: Context) = get(context).getString("contact_phone_2", "") ?: ""

    fun notifyContacts(context: Context) = get(context).getBoolean("notify_contacts", true)

    fun notifyPolice(context: Context) = get(context).getBoolean("notify_police", false)

    fun shareLiveLocation(context: Context) = get(context).getBoolean("share_live_location", true)

    fun groqModel(context: Context) = get(context).getString("groq_model", "").orEmpty()

    fun setGroqModel(context: Context, model: String) {
        val next = model.trim()
        if (next.isBlank()) return
        get(context).edit().putString("groq_model", next).apply()
    }

    fun addSosEvent(context: Context, line: String) {
        val next = (sosEvents(context) + line).takeLast(8)
        get(context).edit().putString("sos_log", next.joinToString("\n")).apply()
    }

    fun sosEvents(context: Context): List<String> {
        val raw = get(context).getString("sos_log", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }
    }

    fun save(
        context: Context,
        displayName: String,
        contactName: String,
        contactPhone: String,
        contactName2: String,
        contactPhone2: String,
        notifyContacts: Boolean,
        notifyPolice: Boolean,
        shareLiveLocation: Boolean
    ) {
        get(context).edit()
            .putString("display_name", displayName.trim().ifBlank { "Safe Skies user" })
            .putString("backend_url", DEFAULT_BACKEND)
            .putBoolean("demo_pin", false)
            .putString("contact_name", contactName.trim())
            .putString("contact_phone", contactPhone.trim())
            .putString("contact_name_2", contactName2.trim())
            .putString("contact_phone_2", contactPhone2.trim())
            .putBoolean("notify_contacts", notifyContacts)
            .putBoolean("notify_police", notifyPolice)
            .putBoolean("share_live_location", shareLiveLocation)
            .apply()
    }
}
