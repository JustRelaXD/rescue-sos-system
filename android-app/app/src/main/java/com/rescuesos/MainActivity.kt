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
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private var protectionOn = false
    private var holdStartedAt = 0L
    private var holdSecondsLeft = 3
    private val holdHandler = Handler(Looper.getMainLooper())
    private val holdFireRunnable = Runnable {
        if (SystemClock.elapsedRealtime() - holdStartedAt >= 2900) {
            sendManualSos()
            holdHint().text = "Tap and hold for 3 seconds"
        }
    }
    private val holdTickRunnable = object : Runnable {
        override fun run() {
            holdSecondsLeft -= 1
            if (holdSecondsLeft > 0) {
                holdHint().text = "Keep holding… $holdSecondsLeft"
                holdHandler.postDelayed(this, 1000)
            }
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
                        val lat = intent.getDoubleExtra("latitude", 0.0)
                        val lon = intent.getDoubleExtra("longitude", 0.0)
                        val message = intent.getStringExtra("message") ?: ""
                        showSosPanel(
                            if (ok) "$drone is on the way\n%.5f, %.5f\n$message".format(lat, lon)
                            else "SOS did not reach the server.\n$message"
                        )
                    }
                    ShakeForegroundService.ACTION_LOCATION -> {
                        val lat = intent.getDoubleExtra("latitude", 0.0)
                        val lon = intent.getDoubleExtra("longitude", 0.0)
                        findViewById<TextView>(R.id.locationText).text =
                            "%.5f, %.5f".format(lat, lon)
                        gpsChip().text = "GPS ok"
                        gpsChip().setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ok))
                    }
                    ShakeForegroundService.ACTION_SHAKE_PROGRESS -> {
                        val count = intent.getIntExtra("count", 0)
                        val needed = intent.getIntExtra("needed", 3)
                        if (count > 0) {
                            shakeHint().text = "Shake $count of $needed"
                        } else if (protectionOn) {
                            shakeHint().text = "Shake three times, or hold SOS."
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
        loadSettingsIntoForm()
        pingBackend()
        registerAppReceiver()

        findViewById<View>(R.id.toggleButton).setOnClickListener {
            if (!protectionOn) requestAndStart() else stopProtection()
        }

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            val panel = findViewById<ScrollView>(R.id.settingsScroll)
            panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        findViewById<Button>(R.id.saveSettingsButton).setOnClickListener {
            Prefs.save(
                this,
                findViewById<EditText>(R.id.nameInput).text.toString(),
                findViewById<EditText>(R.id.backendInput).text.toString(),
                findViewById<CheckBox>(R.id.demoPinCheck).isChecked,
                findViewById<EditText>(R.id.contactNameInput).text.toString(),
                findViewById<EditText>(R.id.contactPhoneInput).text.toString()
            )
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            pingBackend()
            if (protectionOn) startProtection()
        }

        findViewById<Button>(R.id.imSafeButton).setOnClickListener { resolveSos() }

        findViewById<View>(R.id.holdSosHit).setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdStartedAt = SystemClock.elapsedRealtime()
                    holdSecondsLeft = 3
                    holdHint().text = "Keep holding… 3"
                    holdHandler.removeCallbacksAndMessages(null)
                    holdHandler.postDelayed(holdTickRunnable, 1000)
                    holdHandler.postDelayed(holdFireRunnable, 3000)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdHandler.removeCallbacksAndMessages(null)
                    holdHint().text = "Tap and hold for 3 seconds"
                    true
                }
                else -> true
            }
        }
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
        status().text = "You are protected."
        shakeHint().text = "Shake three times, or hold SOS."
        findViewById<TextView>(R.id.toggleTitle).text = "Protection is on"
        findViewById<TextView>(R.id.toggleSubtitle).text = "Listening for three shakes"
    }

    private fun stopProtection() {
        stopService(Intent(this, ShakeForegroundService::class.java))
        protectionOn = false
        status().text = "You are safe."
        shakeHint().text = "Stay alert. We’re here to help."
        findViewById<TextView>(R.id.toggleTitle).text = "Turn on protection"
        findViewById<TextView>(R.id.toggleSubtitle).text = "Get real-time safety alerts"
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
        val sms = Manifest.permission.SEND_SMS
        if (Prefs.contactPhone(this).isNotBlank() &&
            ContextCompat.checkSelfPermission(this, sms) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(sms), 42)
        }
        showSosPanel("Sending SOS…")
        ShakeForegroundService.enqueue(this) {
            putServiceExtras(this)
            putExtra("triggerSos", true)
            putExtra("trigger", "button")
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
        intent.putExtra("demoPin", Prefs.demoPin(this))
        intent.putExtra("demoLat", Prefs.DEMO_LAT)
        intent.putExtra("demoLng", Prefs.DEMO_LNG)
        intent.putExtra("contactName", Prefs.contactName(this))
        intent.putExtra("contactPhone", Prefs.contactPhone(this))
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
                    status().text = "You are protected."
                    shakeHint().text = "Shake three times, or hold SOS."
                } else {
                    status().text = "You are safe."
                    shakeHint().text = "Stay alert. We’re here to help."
                }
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
                connection.connectTimeout = 2500
                connection.readTimeout = 2500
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
        findViewById<EditText>(R.id.backendInput).setText(Prefs.backendBase(this))
        findViewById<CheckBox>(R.id.demoPinCheck).isChecked = Prefs.demoPin(this)
        findViewById<EditText>(R.id.contactNameInput).setText(Prefs.contactName(this))
        findViewById<EditText>(R.id.contactPhoneInput).setText(Prefs.contactPhone(this))
    }

    private fun status() = findViewById<TextView>(R.id.statusText)
    private fun shakeHint() = findViewById<TextView>(R.id.shakeHintText)
    private fun holdHint() = findViewById<TextView>(R.id.holdHintText)
    private fun backendChip() = findViewById<TextView>(R.id.backendChip)
    private fun gpsChip() = findViewById<TextView>(R.id.gpsChip)
}
