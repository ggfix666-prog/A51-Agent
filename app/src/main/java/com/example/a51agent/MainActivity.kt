package com.example.a51agent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

class MainActivity : Activity() {

    private val REQ_PERMS = 100
    private var pendingStart = false
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(45, 70, 45, 40)
        }

        val title = TextView(this).apply {
            text = "A51 Агент (Сервер управления)"
            textSize = 22f
        }

        val ipView = TextView(this).apply {
            text = "\nTailscale IP: ${getTailscaleIp() ?: "не найден"}\n" +
                    "Локальный IP: ${getLocalIpAddress()}\n" +
                    "Порт: 8080\n"
            textSize = 14f
        }

        val startBtn = Button(this).apply {
            text = "РАЗРЕШИТЬ И ЗАПУСТИТЬ СЛУЖБУ"
            setOnClickListener { requestAndStart() }
        }

        val writeSettingsBtn = Button(this).apply {
            text = "РАЗРЕШИТЬ ИЗМЕНЕНИЕ ЯРКОСТИ"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (!Settings.System.canWrite(this@MainActivity)) {
                        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } else {
                        Toast.makeText(this@MainActivity, "Уже разрешено", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val checkBtn = Button(this).apply {
            text = "ПРОВЕРИТЬ СВЯЗЬ (ping 127.0.0.1:8080)"
            setOnClickListener { checkConnection() }
        }

        val logBtn = Button(this).apply {
            text = "ПОКАЗАТЬ ЛОГ"
            setOnClickListener { showLog() }
        }

        statusView = TextView(this).apply { textSize = 13f }

        val scroll = ScrollView(this).apply { addView(statusView) }

        layout.addView(title)
        layout.addView(ipView)
        layout.addView(startBtn)
        layout.addView(writeSettingsBtn)
        layout.addView(checkBtn)
        layout.addView(logBtn)
        layout.addView(scroll)

        setContentView(layout)
        statusView.text = buildStatusText()
    }

    private fun buildStatusText(): String {
        val notifOk = if (Build.VERSION.SDK_INT >= 33) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        val locOk = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val smsOk = checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val callsOk = checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
        val contactsOk = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val writeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.System.canWrite(this) else true

        return "Уведомления: ${if (notifOk) "✅" else "❌"}\n" +
                "Геолокация: ${if (locOk) "✅" else "❌"}\n" +
                "SMS: ${if (smsOk) "✅" else "❌"}  Звонки: ${if (callsOk) "✅" else "❌"}  Контакты: ${if (contactsOk) "✅" else "❌"}\n" +
                "Камера: ${if (camOk) "✅" else "❌"}  Микрофон: ${if (micOk) "✅" else "❌"}\n" +
                "Яркость (WRITE_SETTINGS): ${if (writeOk) "✅" else "❌ (нажми кнопку выше)"}\n\n" +
                "Нажми «РАЗРЕШИТЬ И ЗАПУСТИТЬ СЛУЖБУ», затем «ПРОВЕРИТЬ СВЯЗЬ»."
    }

    private fun requestAndStart() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED)
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        val normal = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        for (p in normal) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) needed.add(p)
        }

        if (needed.isNotEmpty()) {
            pendingStart = true
            requestPermissions(needed.toTypedArray(), REQ_PERMS)
        } else {
            startAgent()
        }
    }

    private fun startAgent() {
        try {
            val serviceIntent = Intent(this, BotService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "Служба Агента запущена!", Toast.LENGTH_SHORT).show()
            statusView.text = buildStatusText() + "\n\n✅ Команда запуска отправлена. Нажми «ПРОВЕРИТЬ СВЯЗЬ»."
        } catch (e: Throwable) {
            statusView.text = buildStatusText() + "\n\n❌ Ошибка запуска: ${e.javaClass.simpleName}: ${e.message}"
            Toast.makeText(this, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && pendingStart) {
            pendingStart = false
            Handler(Looper.getMainLooper()).postDelayed({ startAgent() }, 700)
        }
    }

    private fun checkConnection() {
        statusView.text = buildStatusText() + "\n\n⏳ Проверяю 127.0.0.1:8080/ping..."
        Thread {
            val resultText = try {
                val url = URL("http://127.0.0.1:8080/ping")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                val code = conn.responseCode
                val text = if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else "HTTP $code"
                conn.disconnect()
                if (code == 200) "✅ Сервер отвечает:\n$text" else "❌ Ответ HTTP $code"
            } catch (e: Exception) {
                "❌ Сервер не отвечает: ${e.message}\n(Служба не запущена или упала — смотри лог)"
            }
            runOnUiThread { statusView.text = buildStatusText() + "\n\n$resultText" }
        }.start()
    }

    private fun showLog() {
        val file = File(filesDir, "agent_log.txt")
        val text = if (file.exists()) file.readText().takeLast(5000) else "Лог пуст"
        statusView.text = "=== ЛОГ ===\n$text"
    }

    private fun getTailscaleIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addresses = ni.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("100.")) return ip
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addresses = ni.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) return addr.hostAddress ?: continue
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }
}
