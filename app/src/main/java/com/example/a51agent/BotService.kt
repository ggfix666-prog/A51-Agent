package com.example.a51agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BotService : Service() {

    private var isRunning = false
    private var isTorchOn = false
    private var serverSocket: ServerSocket? = null

    private var mediaPlayer: MediaPlayer? = null
    private val tracks = mutableListOf<TrackInfo>()
    private var currentIndex = -1
    private var isPaused = false

    data class TrackInfo(
        val id: Long,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val uri: Uri
    )

    private fun log(msg: String) {
        try {
            val file = File(applicationContext.filesDir, "agent_log.txt")
            val line = "${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $msg\n"
            file.appendText(line)
        } catch (_: Exception) {}
        android.util.Log.d("A51Agent", msg)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForegroundService()
        } catch (e: Throwable) {
            log("onStartCommand startForeground error: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!isRunning) {
            isRunning = true
            startHttpServer()
        }
        return START_STICKY
    }

    private fun hasLocationPermission(): Boolean {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startForegroundService() {
        val channelId = "agent_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Агент активен",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            Notification.Builder(this)
        }
            .setContentTitle("Агент активен")
            .setContentText("HTTP-сервер на порту 8080")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val candidates = mutableListOf<Int>()
            var withLocation = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasLocationPermission()) {
                withLocation = withLocation or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            candidates.add(withLocation)
            candidates.add(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            candidates.add(0)

            var started = false
            for (type in candidates) {
                try {
                    if (type == 0) {
                        startForeground(1, notification)
                        log("startForeground 2-arg OK")
                    } else {
                        startForeground(1, notification, type)
                        log("startForeground OK type=$type")
                    }
                    started = true
                    break
                } catch (e: Throwable) {
                    log("startForeground FAILED type=$type: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            if (!started) {
                log("startForeground: все попытки провалились")
                throw IllegalStateException("Не удалось запустить foreground service")
            }
        } else {
            startForeground(1, notification)
        }
    }

    private fun startHttpServer() {
        Thread {
            try {
                serverSocket = ServerSocket(8080)
                log("HTTP server started on 8080")
                while (isRunning) {
                    val client = serverSocket?.accept() ?: continue
                    Thread { handleClient(client) }.start()
                }
            } catch (e: Exception) {
                log("HTTP server error: ${e.message}")
            }
        }.start()
    }

    private fun handleClient(socket: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return

            val fullPath = parts[1]
            val path: String
            val query: Map<String, String>

            if (fullPath.contains("?")) {
                path = fullPath.substringBefore("?")
                val q = fullPath.substringAfter("?")
                query = q.split("&").associate {
                    val kv = it.split("=")
                    val k = kv.getOrNull(0) ?: ""
                    val v = kv.getOrNull(1)?.let { vv -> URLDecoder.decode(vv, "UTF-8") } ?: ""
                    k to v
                }
            } else {
                path = fullPath
                query = emptyMap()
            }

            val responseJson = route(path, query)
            val body = responseJson.toString().toByteArray(Charsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
            socket.getOutputStream().write(header.toByteArray())
            socket.getOutputStream().write(body)
            socket.getOutputStream().flush()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun route(path: String, query: Map<String, String>): JSONObject {
        return try {
            when (path) {
                "/ping" -> {
                    val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                    val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    JSONObject()
                        .put("ok", true)
                        .put("model", Build.MODEL)
                        .put("android", Build.VERSION.RELEASE)
                        .put("battery", battery)
                }
                "/battery" -> {
                    val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                    val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    JSONObject().put("ok", true).put("battery", level)
                }
                "/vibrate" -> {
                    vibrate()
                    JSONObject().put("ok", true).put("msg", "📳 Вибрация 1 сек")
                }
                "/torch" -> {
                    val result = toggleTorch()
                    JSONObject().put("ok", true).put("state", isTorchOn).put("msg", result)
                }
                "/gps" -> getLocationJson()
                "/tracks" -> getTracksStateJson()
                "/play" -> {
                    val id = query["id"]?.toLongOrNull()
                    if (id == null) {
                        JSONObject().put("ok", false).put("msg", "Не указан id трека")
                    } else {
                        playTrackById(id)
                        getTracksStateJson()
                    }
                }
                "/toggle" -> {
                    togglePlayPause()
                    getTracksStateJson()
                }
                "/next" -> {
                    playNext()
                    getTracksStateJson()
                }
                "/prev" -> {
                    playPrev()
                    getTracksStateJson()
                }
                "/volume" -> {
                    val level = query["level"]?.toIntOrNull()?.coerceIn(0, 100)
                    if (level != null) setVolume(level)
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val pct = if (max > 0) cur * 100 / max else 0
                    JSONObject().put("ok", true).put("volume", pct)
                }
                else -> JSONObject().put("ok", false).put("msg", "Неизвестная команда: $path")
            }
        } catch (e: Exception) {
            log("route error $path: ${e.message}")
            JSONObject().put("ok", false).put("msg", "Ошибка: ${e.message}")
        }
    }

    // ===== GPS =====
    private fun getLocationJson(): JSONObject {
        if (!hasLocationPermission()) {
            return JSONObject().put("ok", false).put("msg", "Нет разрешения на геолокацию")
        }

        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null

        try {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                val loc = lm.getLastKnownLocation(provider)
                if (loc != null && (best == null || loc.time > best!!.time)) {
                    best = loc
                }
            }
        } catch (_: SecurityException) {}

        val cached = best
        val loc = if (cached != null && System.currentTimeMillis() - cached.time < 120000) {
            cached
        } else {
            requestSingleLocation(lm, 10000) ?: cached
        }

        if (loc == null) {
            return JSONObject().put("ok", false).put("msg", "Не удалось определить координаты. Включи GPS.")
        }

        val lat = loc.latitude
        val lon = loc.longitude
        val accuracy = loc.accuracy.toInt()
        val mapsLink = "https://maps.google.com/?q=$lat,$lon"
        var addressText = "Адрес не определён"

        try {
            val url = URL("https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$lat&lon=$lon&accept-language=ru&zoom=18")
            val conn = url.openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", "A51Agent/1.0")
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            val response = BufferedReader(conn.inputStream.bufferedReader()).use { it.readText() }
            val json = JSONObject(response)
            val addr = json.optJSONObject("address")
            if (addr != null) {
                val parts = mutableListOf<String>()
                val city = addr.optString("city").ifEmpty { addr.optString("town") }.ifEmpty { addr.optString("village") }
                val suburb = addr.optString("suburb").ifEmpty { addr.optString("city_district") }.ifEmpty { addr.optString("district") }
                val road = addr.optString("road")
                val house = addr.optString("house_number")
                val state = addr.optString("state")
                val country = addr.optString("country")
                if (city.isNotEmpty()) parts.add(city)
                if (suburb.isNotEmpty()) parts.add(suburb)
                if (road.isNotEmpty()) parts.add(road)
                if (house.isNotEmpty()) parts.add("д. $house")
                if (state.isNotEmpty()) parts.add(state)
                if (country.isNotEmpty()) parts.add(country)
                if (parts.isNotEmpty()) addressText = parts.joinToString(", ")
                else {
                    val d = json.optString("display_name")
                    if (d.isNotEmpty()) addressText = d
                }
            }
        } catch (_: Exception) {}

        return JSONObject()
            .put("ok", true)
            .put("address", addressText)
            .put("lat", lat)
            .put("lon", lon)
            .put("accuracy", accuracy)
            .put("link", mapsLink)
    }

    @Suppress("MissingPermission")
    private fun requestSingleLocation(lm: LocationManager, timeoutMs: Long): Location? {
        val provider = when {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> return null
        }

        val latch = CountDownLatch(1)
        var result: Location? = null

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (result == null) {
                    result = location
                    latch.countDown()
                }
            }
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }

        try {
            lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            lm.removeUpdates(listener)
        } catch (_: Exception) {}

        return result
    }

    // ===== МУЗЫКА =====
    private fun scanTracks() {
        tracks.clear()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)

                while (cursor.moveToNext() && tracks.size < 300) {
                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol) ?: "Без названия"
                    val artist = cursor.getString(artistCol) ?: "Неизвестный"
                    val duration = cursor.getLong(durCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    tracks.add(TrackInfo(id, title, artist, duration, uri))
                }
            }
        } catch (e: Exception) {
            log("scanTracks error: ${e.message}")
        }
    }

    private fun getTracksStateJson(): JSONObject {
        if (tracks.isEmpty()) scanTracks()

        val arr = JSONArray()
        for (t in tracks) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("artist", t.artist)
                    .put("duration", t.durationMs)
            )
        }

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volPct = if (maxVol > 0) curVol * 100 / maxVol else 0

        val currentTitle = if (currentIndex in tracks.indices) tracks[currentIndex].title else ""
        val isPlaying = mediaPlayer?.isPlaying == true

        return JSONObject()
            .put("ok", true)
            .put("tracks", arr)
            .put("currentIndex", currentIndex)
            .put("currentTitle", currentTitle)
            .put("isPlaying", isPlaying)
            .put("volume", volPct)
    }

    private fun playTrackById(id: Long) {
        if (tracks.isEmpty()) scanTracks()
        val index = tracks.indexOfFirst { it.id == id }
        if (index == -1) return
        playIndex(index)
    }

    private fun playIndex(index: Int) {
        if (index !in tracks.indices) return
        try {
            mediaPlayer?.release()
            mediaPlayer = null

            val track = tracks[index]
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(applicationContext, track.uri)
                prepare()
                start()
                setOnCompletionListener { playNext() }
            }
            currentIndex = index
            isPaused = false
        } catch (e: Exception) {
            log("playIndex error: ${e.message}")
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: run {
            if (tracks.isNotEmpty()) playIndex(0)
            return
        }
        if (mp.isPlaying) {
            mp.pause()
            isPaused = true
        } else {
            mp.start()
            isPaused = false
        }
    }

    private fun playNext() {
        if (tracks.isEmpty()) return
        val next = if (currentIndex + 1 < tracks.size) currentIndex + 1 else 0
        playIndex(next)
    }

    private fun playPrev() {
        if (tracks.isEmpty()) return
        val prev = if (currentIndex - 1 >= 0) currentIndex - 1 else tracks.size - 1
        playIndex(prev)
    }

    private fun setVolume(percent: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val newVol = (max * (percent / 100f)).toInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
    }

    // ===== СИСТЕМА =====
    private fun vibrate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibManager.defaultVibrator.vibrate(VibrationEffect.createOneShot(1000, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vib.vibrate(1000)
        }
    }

    private fun toggleTorch(): String {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var flashCameraId: String? = null
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    flashCameraId = id
                    break
                }
            }
            if (flashCameraId == null) return "❌ Фонарик не найден"

            isTorchOn = !isTorchOn
            cm.setTorchMode(flashCameraId, isTorchOn)
            if (isTorchOn) "🔦 Фонарик ВКЛ" else "🔦 Фонарик ВЫКЛ"
        } catch (e: Exception) {
            "❌ Ошибка фонарика: ${e.message}"
        }
    }

    override fun onDestroy() {
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        if (isTorchOn) toggleTorch()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
