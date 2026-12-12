package com.rescuesos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.sqrt
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class ShakeForegroundService : Service(), SensorEventListener, LocationListener {

    private lateinit var sensorManager: SensorManager
    private var motionSensor: Sensor? = null
    private var usingLinear = false
    private var locationManager: LocationManager? = null

    private var sosApiUrl: String = ""
    private var locationApiUrl: String = ""
    private var userId: String = ""
    private var displayName: String = ""
    private var demoPin = false
    private var demoLat = Prefs.DEMO_LAT
    private var demoLng = Prefs.DEMO_LNG
    private var contactName: String = ""
    private var contactPhone: String = ""
    private var contactPhone2: String = ""
    private var notifyContacts = true
    private var notifyPolice = false
    private var shareLiveLocation = true

    private var missionActive = false
    private val normalSendIntervalMs = 15000L
    private val activeMissionSendIntervalMs = 4000L
    private var lastLocationSentAt = 0L
    private var latestLocation: Location? = null
    private var lastSosAt = 0L

    private val shakeThreshold = 11f
    private val cooldownMs = 280L
    private val windowMs = 1800L
    private val requiredShakeCount = 3
    private val recentShakeTimestamps = mutableListOf<Long>()
    private var lastCountedAt = 0L
    private var previousMagnitude = 0f
    private val mainHandler = Handler(Looper.getMainLooper())
    private val shakeResetRunnable = Runnable {
        recentShakeTimestamps.clear()
        publishShakeProgress(0)
    }

    companion object {
        const val CHANNEL_ID = "sos_shake_monitor"
        const val NOTIFICATION_ID = 1001
        const val ACTION_SOS_RESULT = "com.rescuesos.SOS_RESULT"
        const val ACTION_LOCATION = "com.rescuesos.LOCATION"
        const val ACTION_SHAKE_PROGRESS = "com.rescuesos.SHAKE_PROGRESS"

        @Volatile
        var isRunning = false
            private set

        fun enqueue(context: Context, extras: Intent.() -> Unit) {
            val intent = Intent(context, ShakeForegroundService::class.java).apply(extras)
            try {
                if (isRunning) {
                    context.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
            } catch (error: Exception) {
                android.util.Log.e("ShakeSOS", "Could not start monitor: ${error.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        motionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        usingLinear = motionSensor != null
        if (motionSensor == null) {
            motionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (motionSensor == null) {
            android.util.Log.w("ShakeSOS", "No motion sensor — hold SOS still works")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startAsForeground()
        } catch (error: Exception) {
            android.util.Log.e("ShakeSOS", "startForeground failed: ${error.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        sosApiUrl = intent?.getStringExtra("sosApiUrl") ?: sosApiUrl
        if (sosApiUrl.isNotBlank()) {
            locationApiUrl = sosApiUrl.removeSuffix("/sos") + "/location"
        }
        userId = intent?.getStringExtra("userId") ?: userId.ifBlank { "unknown" }
        displayName = intent?.getStringExtra("displayName") ?: displayName
        demoPin = intent?.getBooleanExtra("demoPin", demoPin) ?: demoPin
        demoLat = intent?.getDoubleExtra("demoLat", demoLat) ?: demoLat
        demoLng = intent?.getDoubleExtra("demoLng", demoLng) ?: demoLng
        contactName = intent?.getStringExtra("contactName") ?: contactName
        contactPhone = intent?.getStringExtra("contactPhone") ?: contactPhone
        contactPhone2 = intent?.getStringExtra("contactPhone2") ?: contactPhone2
        notifyContacts = intent?.getBooleanExtra("notifyContacts", notifyContacts) ?: notifyContacts
        notifyPolice = intent?.getBooleanExtra("notifyPolice", notifyPolice) ?: notifyPolice
        shareLiveLocation = intent?.getBooleanExtra("shareLiveLocation", shareLiveLocation) ?: shareLiveLocation

        motionSensor?.let { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
        startLocationUpdates()

        if (intent?.getBooleanExtra("triggerSos", false) == true) {
            sendSOS(intent.getStringExtra("trigger") ?: "button")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            sensorManager.unregisterListener(this)
        } catch (_: Exception) {
        }
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startLocationUpdates() {
        val manager = locationManager ?: return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
            try {
                if (manager.allProviders.contains(provider)) {
                    manager.requestLocationUpdates(provider, 2000L, 5f, this)
                }
            } catch (error: Exception) {
                android.util.Log.w("ShakeSOS", "Skip $provider: ${error.message}")
            }
        }
        try {
            latestLocation = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            latestLocation?.let { publishLocation(it) }
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        try {
            latestLocation = location
            publishLocation(location)
            maybeSendLocation()
        } catch (error: Exception) {
            android.util.Log.e("ShakeSOS", "Location callback failed: ${error.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {}

    override fun onProviderDisabled(provider: String) {}

    private fun publishLocation(location: Location) {
        sendBroadcast(
            Intent(ACTION_LOCATION).apply {
                setPackage(packageName)
                putExtra("latitude", location.latitude)
                putExtra("longitude", location.longitude)
            }
        )
    }

    private fun maybeSendLocation() {
        val location = latestLocation ?: return
        val now = System.currentTimeMillis()
        val interval = if (missionActive) activeMissionSendIntervalMs else normalSendIntervalMs
        if (now - lastLocationSentAt < interval) return
        lastLocationSentAt = now
        sendLocationUpdate(location)
    }

    private fun sendLocationUpdate(location: Location) {
        if (!shareLiveLocation && !missionActive) return
        if (locationApiUrl.isBlank()) return
        val lat = if (demoPin) demoLat else location.latitude
        val lon = if (demoPin) demoLng else location.longitude
        Thread {
            try {
                val body = JSONObject()
                    .put("user_id", userId)
                    .put("latitude", lat)
                    .put("longitude", lon)
                postJson(locationApiUrl, body)
            } catch (error: Exception) {
                android.util.Log.e("ShakeSOS", "Location POST failed: ${error.message}")
            }
        }.start()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val magnitude = sqrt(x * x + y * y + z * z)
        val spike = if (usingLinear) {
            magnitude
        } else {
            if (previousMagnitude == 0f) {
                previousMagnitude = magnitude
                return
            }
            val delta = abs(magnitude - previousMagnitude)
            previousMagnitude = magnitude
            val linear = abs(magnitude - SensorManager.GRAVITY_EARTH)
            maxOf(delta, linear)
        }
        if (spike < shakeThreshold) return

        val now = System.currentTimeMillis()
        if (now - lastCountedAt < cooldownMs) return
        lastCountedAt = now
        if (recentShakeTimestamps.isNotEmpty() && now - recentShakeTimestamps.first() > windowMs) {
            recentShakeTimestamps.clear()
        }
        recentShakeTimestamps.add(now)
        val count = recentShakeTimestamps.size
        publishShakeProgress(count)
        mainHandler.removeCallbacks(shakeResetRunnable)
        if (count >= requiredShakeCount) {
            recentShakeTimestamps.clear()
            sendSOS("shake")
        } else {
            val remaining = windowMs - (now - recentShakeTimestamps.first())
            mainHandler.postDelayed(shakeResetRunnable, remaining.coerceAtLeast(50L))
        }
    }

    private fun publishShakeProgress(count: Int) {
        sendBroadcast(
            Intent(ACTION_SHAKE_PROGRESS).apply {
                setPackage(packageName)
                putExtra("count", count)
                putExtra("needed", requiredShakeCount)
            }
        )
    }

    private fun sendSOS(trigger: String) {
        val now = System.currentTimeMillis()
        if (now - lastSosAt < 4000L) return
        lastSosAt = now
        Thread {
            try {
                val location = latestLocation ?: getBestKnownLocation()
                val hasFix = location != null &&
                    !(location.latitude == 0.0 && location.longitude == 0.0)
                val latitude = when {
                    demoPin -> demoLat
                    hasFix -> location!!.latitude
                    else -> Prefs.INSTABOX_LAT
                }
                val longitude = when {
                    demoPin -> demoLng
                    hasFix -> location!!.longitude
                    else -> Prefs.INSTABOX_LNG
                }
                val body = JSONObject()
                    .put("user_id", userId)
                    .put("display_name", displayName.ifBlank { userId })
                    .put("trigger", trigger)
                    .put("latitude", latitude)
                    .put("longitude", longitude)
                    .put("notify_contacts", notifyContacts)
                    .put("notify_police", notifyPolice)
                val (code, responseText) = postJson(sosApiUrl, body)
                var droneId = "drone"
                var message = "SOS sent"
                if (responseText.isNotBlank()) {
                    try {
                        val json = JSONObject(responseText)
                        droneId = json.optString("drone_id", droneId)
                        message = json.optString("message", message)
                    } catch (_: Exception) {
                    }
                }
                val ok = code in 200..299
                if (ok) {
                    missionActive = true
                    maybeSendEmergencySms(latitude, longitude)
                }
                val stamp = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date())
                Prefs.addSosEvent(
                    this,
                    "$stamp  $trigger  ${if (ok) "sent" else "failed"}"
                )
                sendBroadcast(
                    Intent(ACTION_SOS_RESULT).apply {
                        setPackage(packageName)
                        putExtra("ok", ok)
                        putExtra("droneId", droneId)
                        putExtra("message", if (ok) message else "HTTP $code")
                        putExtra("latitude", latitude)
                        putExtra("longitude", longitude)
                    }
                )
            } catch (error: Exception) {
                android.util.Log.e("ShakeSOS", "SOS failed: ${error.message}")
                sendBroadcast(
                    Intent(ACTION_SOS_RESULT).apply {
                        setPackage(packageName)
                        putExtra("ok", false)
                        putExtra("message", error.message ?: "network error")
                    }
                )
            }
        }.start()
    }

    private fun postJson(url: String, body: JSONObject): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.connectTimeout = 12000
        connection.readTimeout = 12000
        connection.doOutput = true
        connection.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = connection.responseCode
        val text = try {
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            stream?.bufferedReader()?.readText().orEmpty()
        } catch (_: Exception) {
            ""
        }
        connection.disconnect()
        return code to text
    }

    private fun maybeSendEmergencySms(latitude: Double, longitude: Double) {
        if (!notifyContacts) return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val numbers = listOf(contactPhone, contactPhone2).filter { it.isNotBlank() }
        if (numbers.isEmpty()) return
        val body =
            "SOS from ${displayName.ifBlank { userId }} at https://maps.google.com/?q=$latitude,$longitude."
        numbers.forEach { number ->
            try {
                SmsManager.getDefault().sendTextMessage(number, null, body, null, null)
            } catch (error: Exception) {
                android.util.Log.e("ShakeSOS", "SMS failed: ${error.message}")
            }
        }
    }

    private fun getBestKnownLocation(): Location? {
        val manager = locationManager ?: return null
        return try {
            manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            null
        }
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Safety monitoring",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Safe Skies")
            .setContentText("Listening for three shakes")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setOngoing(true)
            .setSilent(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
