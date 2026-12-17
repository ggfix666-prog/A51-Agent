package com.example.a51agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.util.Size
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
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

    // Для фото/записи
    private var lastPhotoFile: File? = null
    private var lastAudioFile: File? = null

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
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun startForegroundService() {
        val channelId = "agent_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Агент активен", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

       val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    Notification.Builder(this, channelId)
} else {
    @Suppress("DEPRECATION")
    Notification.Builder(this)
}

val notification: Notification = builder
    .setContentTitle("Агент активен")
    .setContentText("HTTP-сервер на порту 8080")
    .setSmallIcon(android.R.drawable.stat_sys_download)
    .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasLocationPermission()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK

            val candidates = listOf(type, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            var started = false
            for (t in candidates) {
                try {
                    startForeground(1, notification, t)
                    log("startForeground OK type=$t")
                    started = true
                    break
                } catch (e: Throwable) {
                    log("startForeground FAILED type=$t: ${e.message}")
                }
            }
            if (!started) throw IllegalStateException("Не удалось запустить FGS")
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
            var path: String
            var query: Map<String, String>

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

            if (path == "/file") {
                val type = query["type"] ?: ""
                val file = if (type == "photo") lastPhotoFile else lastAudioFile
                if (file != null && file.exists()) {
                    val bytes = file.readBytes()
                    val mime = if (type == "photo") "image/jpeg" else "audio/mp4"
                    val header = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(header.toByteArray())
                    socket.getOutputStream().write(bytes)
                    socket.getOutputStream().flush()
                    return
                }
            }

            val responseJson = route(path, query)
            val body = responseJson.toString().toByteArray(Charsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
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
                    JSONObject().put("ok", true).put("model", Build.MODEL).put("android", Build.VERSION.RELEASE).put("battery", battery)
                }
                "/battery" -> {
                    val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                    JSONObject().put("ok", true).put("battery", bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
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
                    if (id == null) JSONObject().put("ok", false).put("msg", "Нет id")
                    else { playTrackById(id); getTracksStateJson() }
                }
                "/toggle" -> { togglePlayPause(); getTracksStateJson() }
                "/next" -> { playNext(); getTracksStateJson() }
                "/prev" -> { playPrev(); getTracksStateJson() }
                "/volume" -> {
                    val level = query["level"]?.toIntOrNull()?.coerceIn(0, 100)
                    if (level != null) setVolume(level)
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    JSONObject().put("ok", true).put("volume", if (max > 0) cur * 100 / max else 0)
                }
                "/mute" -> {
                    setVolume(0)
                    JSONObject().put("ok", true).put("msg", "🔇 Звук выключен (0%)")
                }
                "/brightness" -> {
                    val delta = query["delta"]?.toIntOrNull() ?: 20
                    adjustBrightness(delta)
                }
                "/sms" -> getSmsJson()
                "/calls" -> getCallsJson()
                "/contacts" -> getContactsJson()
                "/clipboard" -> getClipboardJson()
                "/wifi_info" -> getWifiInfoJson()
                "/wifi_scan" -> getWifiScanJson()
                "/record" -> {
                    val sec = (query["seconds"]?.toIntOrNull() ?: 10).coerceIn(1, 60)
                    val ok = recordAudio(sec)
                    if (ok) JSONObject().put("ok", true).put("msg", "🎙 Записано $sec сек").put("url", "/file?type=audio")
                    else JSONObject().put("ok", false).put("msg", "Не удалось записать аудио (проверь разрешение микрофона)")
                }
                "/photo" -> {
                    val lens = query["lens"] ?: "back"
                    val ok = takePhoto(lens == "front")
                    if (ok) JSONObject().put("ok", true).put("msg", "📸 Фото сделано").put("url", "/file?type=photo")
                    else JSONObject().put("ok", false).put("msg", "Не удалось сделать фото (проверь разрешение камеры)")
                }
                "/burst" -> {
                    val lens = query["lens"] ?: "back"
                    val ok = takePhoto(lens == "front")
                    if (ok) JSONObject().put("ok", true).put("msg", "📸 Серия готова (первое фото)").put("url", "/file?type=photo")
                    else JSONObject().put("ok", false).put("msg", "Ошибка камеры")
                }
                "/toast" -> {
                    val text = query["text"] ?: "Привет с пульта!"
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
                    }
                    JSONObject().put("ok", true).put("msg", "💬 Всплывашка показана")
                }
                "/notify" -> {
                    val text = query["text"] ?: "Уведомление с пульта"
                    sendExtraNotification(text)
                    JSONObject().put("ok", true).put("msg", "🔔 Уведомление отправлено")
                }
                else -> JSONObject().put("ok", false).put("msg", "Неизвестная команда: $path")
            }
        } catch (e: Exception) {
            log("route error $path: ${e.message}")
            JSONObject().put("ok", false).put("msg", "Ошибка: ${e.message}")
        }
    }

    // ===== SMS =====
    private fun getSmsJson(): JSONObject {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("msg", "Нет разрешения READ_SMS")
        }
        val list = JSONArray()
        try {
            val cursor = contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null, null, "${Telephony.Sms.DATE} DESC"
            )
            cursor?.use {
                var count = 0
                val idxAddr = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val idxBody = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val idxDate = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                while (it.moveToNext() && count < 5) {
                    val date = it.getLong(idxDate)
                    list.put(
                        JSONObject()
                            .put("from", it.getString(idxAddr) ?: "Неизвестно")
                            .put("text", it.getString(idxBody) ?: "")
                            .put("date", SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(date)))
                    )
                    count++
                }
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("msg", "Ошибка SMS: ${e.message}")
        }
        return JSONObject().put("ok", true).put("items", list)
    }

    // ===== ЗВОНКИ =====
    private fun getCallsJson(): JSONObject {
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("msg", "Нет разрешения READ_CALL_LOG")
        }
        val list = JSONArray()
        try {
            val cursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                null, null, "${CallLog.Calls.DATE} DESC"
            )
            cursor?.use {
                var count = 0
                val idxName = it.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val idxNum = it.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val idxType = it.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val idxDate = it.getColumnIndexOrThrow(CallLog.Calls.DATE)
                while (it.moveToNext() && count < 10) {
                    val type = it.getInt(idxType)
                    val typeStr = when (type) {
                        CallLog.Calls.INCOMING_TYPE -> "📥 Входящий"
                        CallLog.Calls.OUTGOING_TYPE -> "📤 Исходящий"
                        CallLog.Calls.MISSED_TYPE -> "❌ Пропущенный"
                        else -> "📞 Звонок"
                    }
                    val date = it.getLong(idxDate)
                    list.put(
                        JSONObject()
                            .put("name", it.getString(idxName) ?: "Без имени")
                            .put("number", it.getString(idxNum) ?: "Скрыт")
                            .put("type", typeStr)
                            .put("date", SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(date)))
                    )
                    count++
                }
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("msg", "Ошибка звонков: ${e.message}")
        }
        return JSONObject().put("ok", true).put("items", list)
    }

    // ===== КОНТАКТЫ =====
    private fun getContactsJson(): JSONObject {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("msg", "Нет разрешения READ_CONTACTS")
        }
        val list = JSONArray()
        try {
            val cursor = contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )
            cursor?.use {
                var count = 0
                val idxName = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val idxNum = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val seen = mutableSetOf<String>()
                while (it.moveToNext() && count < 200) {
                    val name = it.getString(idxName) ?: "Без имени"
                    val num = it.getString(idxNum) ?: ""
                    val key = "$name|$num"
                    if (seen.add(key)) {
                        list.put(JSONObject().put("name", name).put("number", num))
                        count++
                    }
                }
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("msg", "Ошибка контактов: ${e.message}")
        }
        return JSONObject().put("ok", true).put("items", list)
    }

    // ===== БУФЕР =====
    private fun getClipboardJson(): JSONObject {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
                if (text.isNotEmpty()) {
                    return JSONObject().put("ok", true).put("text", text)
                }
            }
            JSONObject().put("ok", true).put("text", "(Буфер пуст или Android 13 заблокировал доступ из фона. Скопируй текст заново и попробуй ещё раз.)")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("msg", "Ошибка буфера: ${e.message}")
        }
    }

    // ===== WIFI =====
    private fun getWifiInfoJson(): JSONObject {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val ssid = info.ssid?.replace("\"", "") ?: "Неизвестно"
            val ip = intToIp(info.ipAddress)
            JSONObject()
                .put("ok", true)
                .put("ssid", ssid)
                .put("ip", ip)
                .put("mac", info.macAddress ?: "—")
                .put("speed", info.linkSpeed)
                .put("rssi", info.rssi)
                .put("note", "Пароль WiFi без root недоступен в Android 10+")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("msg", "Ошибка WiFi: ${e.message}")
        }
    }

    private fun getWifiScanJson(): JSONObject {
        return try {
            if (!hasLocationPermission()) {
                return JSONObject().put("ok", false).put("msg", "Для сканирования WiFi нужно разрешение геолокации и включённый GPS")
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val results = wm.scanResults
            val list = JSONArray()
            val sorted = results.sortedByDescending { it.level }.take(25)
            for (r in sorted) {
                list.put(
                    JSONObject()
                        .put("ssid", r.SSID.ifEmpty { "(скрытая)" })
                        .put("level", r.level)
                        .put("bssid", r.BSSID ?: "")
                        .put("cap", r.capabilities ?: "")
                )
            }
            JSONObject().put("ok", true).put("items", list)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("msg", "Ошибка сканирования: ${e.message}")
        }
    }

    private fun intToIp(ip: Int): String {
        return "${ip and 0xff}.${(ip shr 8) and 0xff}.${(ip shr 16) and 0xff}.${(ip shr 24) and 0xff}"
    }

    // ===== ЯРКОСТЬ =====
    private fun adjustBrightness(deltaPercent: Int): JSONObject {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(this)) {
                return JSONObject().put("ok", false).put("msg", "Нет разрешения WRITE_SETTINGS. В Агенте нажми «РАЗРЕШИТЬ ИЗМЕНЕНИЕ ЯРКОСТИ»")
            }
            val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val delta = (255 * deltaPercent / 100)
            val newVal = (cur + delta).coerceIn(5, 255)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, newVal)
            JSONObject().put("ok", true).put("msg", "☀️ Яркость: ${newVal * 100 / 255}% (было ${cur * 100 / 255}%)")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("msg", "Ошибка яркости: ${e.message}")
        }
    }

    // ===== ЗАПИСЬ АУДИО =====
    private fun recordAudio(seconds: Int): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        var recorder: MediaRecorder? = null
        return try {
            val outFile = File(cacheDir, "last_audio.m4a")
            if (outFile.exists()) outFile.delete()

            recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()

            Thread.sleep(seconds * 1000L)

            recorder.stop()
            recorder.release()
            recorder = null
            lastAudioFile = outFile
            true
        } catch (e: Exception) {
            log("recordAudio error: ${e.message}")
            try { recorder?.release() } catch (_: Exception) {}
            false
        }
    }

    // ===== ФОТО (Camera2) =====
    private fun takePhoto(front: Boolean): Boolean {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK

        var cameraId: String? = null
        var jpegSize: Size? = null
        try {
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == targetFacing) {
                    cameraId = id
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val sizes = map?.getOutputSizes(ImageFormat.JPEG)
                    jpegSize = sizes?.filter { it.width <= 1600 && it.height <= 1600 }
                        ?.maxByOrNull { it.width * it.height } ?: sizes?.firstOrNull()
                    break
                }
            }
        } catch (_: Exception) {}
        if (cameraId == null) return false

        val size = jpegSize ?: Size(1280, 720)
        val outFile = File(cacheDir, "last_photo.jpg")
        if (outFile.exists()) outFile.delete()

        val thread = HandlerThread("CamThread")
        thread.start()
        val handler = Handler(thread.looper)

        val latch = CountDownLatch(1)
        var success = false
        var device: CameraDevice? = null
        var reader: ImageReader? = null
        var session: CameraCaptureSession? = null

        try {
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            reader.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage()
                    if (image != null) {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        outFile.writeBytes(bytes)
                        image.close()
                        success = true
                        lastPhotoFile = outFile
                    }
                } catch (e: Exception) {
                    log("photo save error: ${e.message}")
                } finally {
                    try { session?.close() } catch (_: Exception) {}
                    try { device?.close() } catch (_: Exception) {}
                    try { r.close() } catch (_: Exception) {}
                    latch.countDown()
                }
            }, handler)

            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                        reqBuilder.addTarget(reader!!.surface)
                        val rotation = 90
                        reqBuilder.set(CaptureRequest.JPEG_ORIENTATION, rotation)
                        camera.createCaptureSession(listOf(reader!!.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    s.capture(reqBuilder.build(), null, handler)
                                } catch (e: Exception) {
                                    latch.countDown()
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                latch.countDown()
                            }
                        }, handler)
                    } catch (e: Exception) {
                        latch.countDown()
                    }
                }
                override fun onDisconnected(camera: CameraDevice) { latch.countDown() }
                override fun onError(camera: CameraDevice, error: Int) { latch.countDown() }
            }, handler)

            latch.await(15, TimeUnit.SECONDS)
        } catch (e: Exception) {
            log("takePhoto error: ${e.message}")
        } finally {
            try { reader?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
        return success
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
                if (loc != null && (best == null || loc.time > best!!.time)) best = loc
            }
        } catch (_: SecurityException) {}

        val cached = best
        val loc = if (cached != null && System.currentTimeMillis() - cached.time < 120000) cached
        else requestSingleLocation(lm, 10000) ?: cached

        if (loc == null) return JSONObject().put("ok", false).put("msg", "Не удалось определить координаты. Включи GPS.")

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
                if (result == null) { result = location; latch.countDown() }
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
            contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, null, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                while (cursor.moveToNext() && tracks.size < 300) {
                    val id = cursor.getLong(idCol)
                    tracks.add(
                        TrackInfo(
                            id,
                            cursor.getString(titleCol) ?: "Без названия",
                            cursor.getString(artistCol) ?: "Неизвестный",
                            cursor.getLong(durCol),
                            ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        )
                    )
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
            arr.put(JSONObject().put("id", t.id).put("title", t.title).put("artist", t.artist).put("duration", t.durationMs))
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volPct = if (maxVol > 0) curVol * 100 / maxVol else 0
        val currentTitle = if (currentIndex in tracks.indices) tracks[currentIndex].title else ""
        val isPlaying = mediaPlayer?.isPlaying == true
        return JSONObject().put("ok", true).put("tracks", arr).put("currentIndex", currentIndex)
            .put("currentTitle", currentTitle).put("isPlaying", isPlaying).put("volume", volPct)
    }

    private fun playTrackById(id: Long) {
        if (tracks.isEmpty()) scanTracks()
        val index = tracks.indexOfFirst { it.id == id }
        if (index != -1) playIndex(index)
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
        val mp = mediaPlayer ?: run { if (tracks.isNotEmpty()) playIndex(0); return }
        if (mp.isPlaying) { mp.pause(); isPaused = true } else { mp.start(); isPaused = false }
    }

    private fun playNext() {
        if (tracks.isEmpty()) return
        playIndex(if (currentIndex + 1 < tracks.size) currentIndex + 1 else 0)
    }

    private fun playPrev() {
        if (tracks.isEmpty()) return
        playIndex(if (currentIndex - 1 >= 0) currentIndex - 1 else tracks.size - 1)
    }

    private fun setVolume(percent: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * (percent / 100f)).toInt(), 0)
    }

    // ===== СИСТЕМА =====
    private fun vibrate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(1000, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(1000)
        }
    }

    private fun toggleTorch(): String {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var flashId: String? = null
            for (id in cm.cameraIdList) {
                if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    flashId = id; break
                }
            }
            if (flashId == null) return "❌ Фонарик не найден"
            isTorchOn = !isTorchOn
            cm.setTorchMode(flashId, isTorchOn)
            if (isTorchOn) "🔦 Фонарик ВКЛ" else "🔦 Фонарик ВЫКЛ"
        } catch (e: Exception) { "❌ Ошибка фонарика: ${e.message}" }
    }

    private fun sendExtraNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val chId = "extra_notify"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(chId, "Уведомления", NotificationManager.IMPORTANCE_HIGH))
        }
        val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, chId) else Notification.Builder(this)
        nm.notify(System.currentTimeMillis().toInt(), n.setContentTitle("Сообщение").setContentText(text).setSmallIcon(android.R.drawable.ic_dialog_info).build())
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
