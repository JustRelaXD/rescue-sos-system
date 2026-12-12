package com.rescuesos

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private var protectionOn = false
    private var holdStartedAt = 0L
    private var holdSecondsLeft = 1
    private var chatSeeded = false
    private var groqUnavailableNoted = false
    private var chatSessionId = UUID.randomUUID().toString()
    private val chatLog = mutableListOf<Pair<Boolean, String>>()
    private var legalInfo: LegalLibrary.LegalInfo? = null
    private var actionPlan: List<LegalLibrary.Step> = emptyList()
    private val holdHandler = Handler(Looper.getMainLooper())
    private val holdFireRunnable = Runnable {
        if (SystemClock.elapsedRealtime() - holdStartedAt >= 900) {
            sendManualSos()
            holdHint().text = getString(R.string.tap_and_hold)
        }
    }

    private val requiredPermissions = mutableListOf(
        Manifest.permission.ACCESS_FINE_LOCATION
    ).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private val permissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startProtection()
        } else {
            status().visibility = View.VISIBLE
            status().text = "Location is needed"
            shakeHint().text = "Allow location to turn protection on."
        }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                when (intent?.action) {
                    ShakeForegroundService.ACTION_SOS_RESULT -> {
                        val ok = intent.getBooleanExtra("ok", false)
                        val drone = intent.getStringExtra("droneId") ?: "a drone"
                        refreshHistory()
                        showSosPanel(
                            if (ok) "Command center has your pin. $drone is moving."
                            else "SOS did not reach the server."
                        )
                    }
                    ShakeForegroundService.ACTION_LOCATION -> {
                        val lat = intent.getDoubleExtra("latitude", 0.0)
                        val lon = intent.getDoubleExtra("longitude", 0.0)
                        gpsChip().text = "GPS: %.5f, %.5f".format(lat, lon)
                        gpsChip().setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ok))
                    }
                    ShakeForegroundService.ACTION_SHAKE_PROGRESS -> {
                        val count = intent.getIntExtra("count", 0)
                        val needed = intent.getIntExtra("needed", 3)
                        if (count > 0) {
                            shakeHint().text = "Shake $count of $needed — keep going"
                        } else if (protectionOn) {
                            shakeHint().text = "Shake three times close together, or hold SOS."
                        }
                    }
                }
            } catch (error: Exception) {
                android.util.Log.e("RescueSOS", "UI update failed: ${error.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyProtectionUi()
        loadSettingsIntoForm()
        pingBackend()
        registerAppReceiver()
        renderSidePanels()

        findViewById<View>(R.id.toggleButton).setOnClickListener {
            if (!protectionOn) requestAndStart() else stopProtection()
        }

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            refreshHistory()
            settingsOverlay().visibility = View.VISIBLE
        }
        findViewById<ImageButton>(R.id.settingsCloseButton).setOnClickListener {
            settingsOverlay().visibility = View.GONE
        }
        findViewById<View>(R.id.settingsScrim).setOnClickListener {
            settingsOverlay().visibility = View.GONE
        }

        findViewById<ImageButton>(R.id.chatButton).setOnClickListener { openChat() }
        findViewById<ImageButton>(R.id.chatCloseButton).setOnClickListener { chatOverlay().visibility = View.GONE }
        findViewById<Button>(R.id.chatSendButton).setOnClickListener { sendChat() }
        findViewById<EditText>(R.id.chatInput).setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendChat()
                true
            } else false
        }
        findViewById<Button>(R.id.suggestSos).setOnClickListener { sendChat(getString(R.string.suggest_sos)) }
        findViewById<Button>(R.id.suggestPosh).setOnClickListener { sendChat(getString(R.string.suggest_posh)) }
        findViewById<Button>(R.id.suggestNumbers).setOnClickListener { sendChat(getString(R.string.suggest_numbers)) }
        findViewById<Button>(R.id.suggestPrivacy).setOnClickListener { sendChat(getString(R.string.suggest_privacy)) }
        findViewById<Button>(R.id.tabChat).setOnClickListener { showChatSection("chat") }
        findViewById<Button>(R.id.tabLegal).setOnClickListener { showChatSection("legal") }
        findViewById<Button>(R.id.tabPlan).setOnClickListener { showChatSection("plan") }
        findViewById<Button>(R.id.tabPrivacy).setOnClickListener { showChatSection("privacy") }
        findViewById<Button>(R.id.exportChatButton).setOnClickListener { exportConversation() }
        findViewById<Button>(R.id.clearConversationButton).setOnClickListener { clearCaseDetails() }
        findViewById<Button>(R.id.clearChatButton).setOnClickListener { resetConversation(delete = false) }
        findViewById<Button>(R.id.deleteChatButton).setOnClickListener {
            findViewById<View>(R.id.deleteConfirmRow).visibility = View.VISIBLE
        }
        findViewById<Button>(R.id.deleteChatNo).setOnClickListener {
            findViewById<View>(R.id.deleteConfirmRow).visibility = View.GONE
        }
        findViewById<Button>(R.id.deleteChatYes).setOnClickListener { resetConversation(delete = true) }

        findViewById<Button>(R.id.saveSettingsButton).setOnClickListener {
            Prefs.save(
                this,
                findViewById<EditText>(R.id.nameInput).text.toString(),
                findViewById<EditText>(R.id.contactNameInput).text.toString(),
                findViewById<EditText>(R.id.contactPhoneInput).text.toString(),
                findViewById<EditText>(R.id.contactName2Input).text.toString(),
                findViewById<EditText>(R.id.contactPhone2Input).text.toString(),
                findViewById<Switch>(R.id.notifyContactsSwitch).isChecked,
                findViewById<Switch>(R.id.notifyPoliceSwitch).isChecked,
                findViewById<Switch>(R.id.shareLocationSwitch).isChecked
            )
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            pingBackend()
            if (protectionOn) startProtection()
            maybeAskSmsPermission()
            settingsOverlay().visibility = View.GONE
        }

        findViewById<Button>(R.id.imSafeButton).setOnClickListener { resolveSos() }

        findViewById<View>(R.id.holdSosHit).setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdStartedAt = SystemClock.elapsedRealtime()
                    holdSecondsLeft = 1
                    holdHint().text = getString(R.string.keep_holding, 1)
                    holdHandler.removeCallbacksAndMessages(null)
                    holdHandler.postDelayed(holdFireRunnable, 1000)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdHandler.removeCallbacksAndMessages(null)
                    holdHint().text = getString(R.string.tap_and_hold)
                    true
                }
                else -> true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pingBackend()
    }

    override fun onDestroy() {
        holdHandler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(events)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }

    private fun registerAppReceiver() {
        val filter = IntentFilter().apply {
            addAction(ShakeForegroundService.ACTION_SOS_RESULT)
            addAction(ShakeForegroundService.ACTION_LOCATION)
            addAction(ShakeForegroundService.ACTION_SHAKE_PROGRESS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(events, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(events, filter)
        }
    }

    private fun requestAndStart() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startProtection()
        }
    }

    private fun startProtection() {
        ShakeForegroundService.enqueue(this) { putServiceExtras(this) }
        protectionOn = true
        shakeHint().text = "Shake three times close together, or hold SOS."
        applyProtectionUi()
    }

    private fun stopProtection() {
        stopService(Intent(this, ShakeForegroundService::class.java))
        protectionOn = false
        shakeHint().text = getString(R.string.stay_alert)
        applyProtectionUi()
    }

    private fun refreshHistory() {
        val events = Prefs.sosEvents(this)
        findViewById<TextView>(R.id.historyText).text =
            if (events.isEmpty()) getString(R.string.history_empty) else events.asReversed().joinToString("\n")
    }

    private fun applyProtectionUi() {
        val card = findViewById<View>(R.id.toggleButton)
        val title = findViewById<TextView>(R.id.toggleTitle)
        val subtitle = findViewById<TextView>(R.id.toggleSubtitle)
        val badge = findViewById<TextView>(R.id.protectionBadge)
        val bar = findViewById<View>(R.id.toggleBar)
        val shield = findViewById<ImageView>(R.id.toggleShield)
        if (protectionOn) {
            card.setBackgroundResource(R.drawable.bg_protection_on)
            title.setText(R.string.protection_on_title)
            title.setTextColor(ContextCompat.getColor(this, R.color.ok))
            subtitle.setText(R.string.protection_on_sub)
            badge.setText(R.string.protection_badge_on)
            badge.setBackgroundResource(R.drawable.bg_badge_on)
            badge.setTextColor(ContextCompat.getColor(this, android.R.color.white))
            bar.setBackgroundColor(ContextCompat.getColor(this, R.color.ok))
            shield.setColorFilter(ContextCompat.getColor(this, R.color.ok))
            status().visibility = View.VISIBLE
            status().text = getString(R.string.you_are_protected)
        } else {
            card.setBackgroundResource(R.drawable.bg_protection_off)
            title.setText(R.string.protection_off_title)
            title.setTextColor(ContextCompat.getColor(this, R.color.text))
            subtitle.setText(R.string.protection_off_sub)
            badge.setText(R.string.protection_badge_off)
            badge.setBackgroundResource(R.drawable.bg_badge_off)
            badge.setTextColor(ContextCompat.getColor(this, R.color.badge_off_text))
            bar.setBackgroundColor(ContextCompat.getColor(this, R.color.muted))
            shield.clearColorFilter()
            status().visibility = View.GONE
        }
    }

    private fun sendManualSos() {
        if (!protectionOn) {
            if (requiredPermissions.any {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
            ) {
                requestAndStart()
                Toast.makeText(this, "Turn protection on, then hold SOS again", Toast.LENGTH_SHORT).show()
                return
            }
            startProtection()
        }
        maybeAskSmsPermission()
        showSosPanel("Sending your location…")
        ShakeForegroundService.enqueue(this) {
            putServiceExtras(this)
            putExtra("triggerSos", true)
            putExtra("trigger", "button")
        }
    }

    private fun maybeAskSmsPermission() {
        val wantsSms = Prefs.notifyContacts(this) &&
            (Prefs.contactPhone(this).isNotBlank() || Prefs.contactPhone2(this).isNotBlank())
        if (!wantsSms) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), 42)
        }
    }

    private fun showSosPanel(detail: String) {
        findViewById<LinearLayout>(R.id.sosPanel).visibility = View.VISIBLE
        findViewById<TextView>(R.id.sosDetailText).text = detail
    }

    private fun putServiceExtras(intent: Intent) {
        val base = Prefs.backendBase(this)
        intent.putExtra("sosApiUrl", "$base/sos")
        intent.putExtra("userId", Prefs.userId(this))
        intent.putExtra("displayName", Prefs.displayName(this))
        intent.putExtra("demoPin", false)
        intent.putExtra("demoLat", Prefs.DEMO_LAT)
        intent.putExtra("demoLng", Prefs.DEMO_LNG)
        intent.putExtra("contactName", Prefs.contactName(this))
        intent.putExtra("contactPhone", Prefs.contactPhone(this))
        intent.putExtra("contactPhone2", Prefs.contactPhone2(this))
        intent.putExtra("notifyContacts", Prefs.notifyContacts(this))
        intent.putExtra("notifyPolice", Prefs.notifyPolice(this))
        intent.putExtra("shareLiveLocation", Prefs.shareLiveLocation(this))
    }

    private fun resolveSos() {
        val base = Prefs.backendBase(this)
        val userId = Prefs.userId(this)
        Thread {
            try {
                val body = JSONObject().put("user_id", userId)
                val connection = URL("$base/sos/resolve").openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.connectTimeout = 4000
                connection.readTimeout = 4000
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
                connection.responseCode
                connection.disconnect()
            } catch (_: Exception) {
            }
            runOnUiThread {
                findViewById<LinearLayout>(R.id.sosPanel).visibility = View.GONE
                if (protectionOn) {
                    shakeHint().text = "Shake three times close together, or hold SOS."
                } else {
                    shakeHint().text = getString(R.string.stay_alert)
                }
                applyProtectionUi()
                Toast.makeText(this, "SOS ended", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun pingBackend() {
        val base = Prefs.backendBase(this)
        backendChip().text = "Server…"
        Thread {
            val ok = try {
                val connection = URL("$base/health").openConnection() as HttpURLConnection
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                val code = connection.responseCode
                connection.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                if (ok) {
                    backendChip().text = "Server ok"
                    backendChip().setTextColor(ContextCompat.getColor(this, R.color.ok))
                } else {
                    backendChip().text = "Server offline"
                    backendChip().setTextColor(ContextCompat.getColor(this, R.color.accent))
                }
            }
        }.start()
    }

    private fun loadSettingsIntoForm() {
        findViewById<EditText>(R.id.nameInput).setText(Prefs.displayName(this))
        findViewById<EditText>(R.id.contactNameInput).setText(Prefs.contactName(this))
        findViewById<EditText>(R.id.contactPhoneInput).setText(Prefs.contactPhone(this))
        findViewById<EditText>(R.id.contactName2Input).setText(Prefs.contactName2(this))
        findViewById<EditText>(R.id.contactPhone2Input).setText(Prefs.contactPhone2(this))
        findViewById<Switch>(R.id.notifyContactsSwitch).isChecked = Prefs.notifyContacts(this)
        findViewById<Switch>(R.id.notifyPoliceSwitch).isChecked = Prefs.notifyPolice(this)
        findViewById<Switch>(R.id.shareLocationSwitch).isChecked = Prefs.shareLiveLocation(this)
    }

    private fun openChat() {
        chatOverlay().visibility = View.VISIBLE
        chatSeeded = true
        showChatSection("chat")
    }

    private fun showChatSection(section: String) {
        findViewById<View>(R.id.chatPane).visibility = if (section == "chat") View.VISIBLE else View.GONE
        findViewById<View>(R.id.legalPane).visibility = if (section == "legal") View.VISIBLE else View.GONE
        findViewById<View>(R.id.planPane).visibility = if (section == "plan") View.VISIBLE else View.GONE
        findViewById<View>(R.id.privacyPane).visibility = if (section == "privacy") View.VISIBLE else View.GONE
        styleTab(R.id.tabChat, section == "chat")
        styleTab(R.id.tabLegal, section == "legal")
        styleTab(R.id.tabPlan, section == "plan")
        styleTab(R.id.tabPrivacy, section == "privacy")
    }

    private fun styleTab(id: Int, on: Boolean) {
        val tab = findViewById<Button>(id)
        tab.setBackgroundResource(if (on) R.drawable.bg_chat_tab_on else R.drawable.bg_chat_tab)
        tab.setTextColor(
            ContextCompat.getColor(this, if (on) android.R.color.white else R.color.chat_sage_deep)
        )
    }

    private fun sendChat(preset: String? = null) {
        val input = findViewById<EditText>(R.id.chatInput)
        val text = preset ?: input.text.toString()
        if (text.isBlank()) return
        if (preset == null) input.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
        showChatSection("chat")
        findViewById<View>(R.id.chatHero).visibility = View.GONE
        val prior = chatLog.toList()
        appendChat(text, fromUser = true)
        val typing = findViewById<View>(R.id.chatTyping)
        typing.visibility = View.VISIBLE
        scrollChat()
        val session = chatSessionId
        val watchdog = Runnable {
            if (findViewById<View>(R.id.chatTyping).visibility == View.VISIBLE) {
                android.util.Log.w("RescueSOS", "chat watchdog: Groq took too long")
                finishChatReply(SafetyChat.reply(text), SafetyChat.isUrgent(text))
            }
        }
        holdHandler.postDelayed(watchdog, 14000)
        Thread {
            var failReason: String? = null
            val remote = try {
                if (ChatClient.groqReady()) {
                    ChatClient.sendGroq(this, prior, text)
                } else {
                    ChatClient.send(Prefs.backendBase(this), session, text)
                }
            } catch (error: Exception) {
                failReason = error.message ?: error.javaClass.simpleName
                android.util.Log.w("RescueSOS", "chat failed: $failReason")
                null
            }
            runOnUiThread {
                holdHandler.removeCallbacks(watchdog)
                if (findViewById<View>(R.id.chatTyping).visibility != View.VISIBLE) return@runOnUiThread
                if (failReason != null && !groqUnavailableNoted) {
                    groqUnavailableNoted = true
                    val why = if (!ChatClient.groqReady()) "No Groq key in this APK"
                    else "Chat fallback ($failReason)"
                    Toast.makeText(this, why, Toast.LENGTH_LONG).show()
                }
                if (remote?.sessionId?.isNotBlank() == true) chatSessionId = remote.sessionId
                val reply = remote?.text?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                    ?: SafetyChat.reply(text)
                val urgent = remote?.urgent == true || SafetyChat.isUrgent(text)
                finishChatReply(reply, urgent, remote)
            }
        }.start()
    }

    private fun finishChatReply(
        reply: String,
        urgent: Boolean,
        remote: ChatClient.Reply? = null
    ) {
        findViewById<View>(R.id.chatTyping).visibility = View.GONE
        appendChat(reply, fromUser = false)
        findViewById<View>(R.id.chatBanner).visibility = if (urgent) View.VISIBLE else View.GONE
        updateSidePanels(remote)
    }

    private fun updateSidePanels(remote: ChatClient.Reply?) {
        val blob = chatLog.joinToString("\n") { it.second }
        val topics = LegalLibrary.topicsFrom(blob, remote?.legalTopics.orEmpty())
        legalInfo = LegalLibrary.retrieve(this, topics)
        actionPlan = remote?.actionPlan?.takeIf { it.isNotEmpty() } ?: LegalLibrary.defaultPlan()
        renderSidePanels()
    }

    private fun renderSidePanels() {
        LegalLibrary.fillLegal(findViewById(R.id.legalItems), legalInfo)
        LegalLibrary.fillPlan(findViewById(R.id.planItems), actionPlan)
    }

    private fun clearCaseDetails() {
        legalInfo = null
        actionPlan = emptyList()
        renderSidePanels()
        Toast.makeText(this, "Case details cleared", Toast.LENGTH_SHORT).show()
    }

    private fun resetConversation(delete: Boolean) {
        findViewById<LinearLayout>(R.id.chatMessages).removeAllViews()
        findViewById<View>(R.id.chatHero).visibility = View.VISIBLE
        findViewById<View>(R.id.chatBanner).visibility = View.GONE
        findViewById<View>(R.id.deleteConfirmRow).visibility = View.GONE
        chatLog.clear()
        chatSeeded = false
        legalInfo = null
        actionPlan = emptyList()
        renderSidePanels()
        val oldSession = chatSessionId
        chatSessionId = UUID.randomUUID().toString()
        val base = Prefs.backendBase(this)
        Thread {
            try {
                if (delete) ChatClient.delete(base, oldSession) else ChatClient.clear(base, oldSession)
            } catch (_: Exception) {
            }
        }.start()
        Toast.makeText(this, if (delete) "Conversation deleted" else "Chat cleared", Toast.LENGTH_SHORT).show()
        showChatSection("chat")
    }

    private fun exportConversation() {
        if (chatLog.isEmpty()) {
            Toast.makeText(this, "Nothing to export yet", Toast.LENGTH_SHORT).show()
            return
        }
        val body = chatLog.joinToString("\n\n") { (fromUser, text) ->
            (if (fromUser) "You: " else "Listener: ") + text
        }
        val share = Intent(Intent.ACTION_SEND)
        share.type = "text/plain"
        share.putExtra(Intent.EXTRA_SUBJECT, "Safe Skies conversation")
        share.putExtra(Intent.EXTRA_TEXT, body)
        startActivity(Intent.createChooser(share, getString(R.string.export_chat)))
    }

    private fun appendChat(text: String, fromUser: Boolean) {
        val list = findViewById<LinearLayout>(R.id.chatMessages)
        val bubble = TextView(this)
        val density = resources.displayMetrics.density
        val padH = (18 * density).toInt()
        val padV = (14 * density).toInt()
        val gap = (8 * density).toInt()
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = if (fromUser) Gravity.END else Gravity.START
        params.topMargin = gap
        params.marginStart = if (fromUser) (48 * density).toInt() else 0
        params.marginEnd = if (fromUser) 0 else (48 * density).toInt()
        bubble.layoutParams = params
        bubble.text = text
        bubble.setPadding(padH, padV, padH, padV)
        bubble.textSize = 15.5f
        bubble.setLineSpacing(0f, 1.15f)
        bubble.setTextColor(
            ContextCompat.getColor(this, if (fromUser) android.R.color.white else R.color.chat_ink)
        )
        bubble.setBackgroundResource(if (fromUser) R.drawable.bg_chat_out else R.drawable.bg_chat_in)
        list.addView(bubble)
        chatLog.add(fromUser to text)
        scrollChat()
    }

    private fun scrollChat() {
        findViewById<ScrollView>(R.id.chatScroll).post {
            findViewById<ScrollView>(R.id.chatScroll).fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun status() = findViewById<TextView>(R.id.statusText)
    private fun shakeHint() = findViewById<TextView>(R.id.shakeHintText)
    private fun holdHint() = findViewById<TextView>(R.id.holdHintText)
    private fun backendChip() = findViewById<TextView>(R.id.backendChip)
    private fun gpsChip() = findViewById<TextView>(R.id.gpsChip)
    private fun settingsOverlay() = findViewById<View>(R.id.settingsOverlay)
    private fun chatOverlay() = findViewById<View>(R.id.chatOverlay)
}
