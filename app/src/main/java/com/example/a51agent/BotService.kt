package com.example.a51agent

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class BotService : Service() {

    private var isRunning = false
    private var isTorchOn = false
    private var offset = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundService()
        if (!isRunning) {
            isRunning = true
            startPolling()
        }
        return START_STICKY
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

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            Notification.Builder(this)
        }
            .setContentTitle("Агент активен")
            .setContentText("Слушаю команды Telegram...")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startPolling() {
        Thread {
            val prefs = getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)

            while (isRunning) {
                val token = prefs.getString("token", "") ?: ""
                val allowedChatId = prefs.getLong("chat_id", 0L)

                if (token.isNotEmpty()) {
                    try {
                        val url = URL("https://api.telegram.org/bot$token/getUpdates?timeout=20&offset=$offset")
                        val conn = url.openConnection() as HttpURLConnection
                        conn.connectTimeout = 30000
                        conn.readTimeout = 30000

                        val response = BufferedReader(conn.inputStream.bufferedReader()).use { it.readText() }
                        val json = JSONObject(response)

                        if (json.optBoolean("ok")) {
                            val updates = json.optJSONArray("result")
                            if (updates != null) {
                                for (i in 0 until updates.length()) {
                                    val update = updates.getJSONObject(i)
                                    offset = update.getLong("update_id") + 1

                                    val message = update.optJSONObject("message") ?: continue
                                    val chatId = message.optJSONObject("chat")?.optLong("id") ?: continue
                                    val text = message.optString("text", "").trim()

                                    if (text.isEmpty()) continue

                                    if (allowedChatId == 0L) {
                                        sendMessage(token, chatId, "Твой Chat ID: $chatId. Впиши его в приложение Агент.")
                                        continue
                                    }

                                    if (chatId != allowedChatId) continue

                                    handleCommand(token, chatId, text)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Thread.sleep(3000)
                    }
                } else {
                    Thread.sleep(5000)
                }
            }
        }.start()
    }

    private fun handleCommand(token: String, chatId: Long, text: String) {
        when {
            text == "/ping" || text == "/start" -> {
                sendMessage(token, chatId, "✅ Агент на связи!\nМодель: ${Build.MODEL}\nAndroid: ${Build.VERSION.RELEASE}")
            }
            text == "/battery" -> {
                val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                sendMessage(token, chatId, "🔋 Батарея: $level%")
            }
            text == "/vibrate" -> {
                vibrate()
                sendMessage(token, chatId, "📳 Вибрация включена на 1 сек")
            }
            text == "/torch" -> {
                val result = toggleTorch()
                sendMessage(token, chatId, result)
            }
            else -> {
                sendMessage(token, chatId, "❓ Неизвестная команда. Доступно: /ping, /battery, /vibrate, /torch")
            }
        }
    }

    private fun sendMessage(token: String, chatId: Long, text: String) {
        Thread {
            try {
                val encoded = URLEncoder.encode(text, "UTF-8")
                val url = URL("https://api.telegram.org/bot$token/sendMessage?chat_id=$chatId&text=$encoded")
                (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    inputStream.close()
                }
            } catch (_: Exception) {}
        }.start()
    }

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
        if (isTorchOn) toggleTorch()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
