package com.example.a51agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    private val REQ_PERMS = 100
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 100, 50, 50)
        }

        val title = TextView(this).apply {
            text = "A51 Агент (Сервер управления)"
            textSize = 24f
        }

        val ipView = TextView(this).apply {
            text = "\nIP для ввода в Пулыте:\n${getLocalIpAddress()}\n\n(Если установлен Tailscale, используй адрес 100.x.x.x из приложения Tailscale)\n"
            textSize = 16f
        }

        val startBtn = Button(this).apply {
            text = "РАЗРЕШИТЬ И ЗАПУСТИТЬ СЛУЖБУ"
            textSize = 16f
            setOnClickListener {
                val needed = mutableListOf<String>()

                if (Build.VERSION.SDK_INT >= 33) {
                    if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.READ_MEDIA_AUDIO)
                    }
                } else {
                    if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                    }
                }

                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
                    needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }

                if (needed.isNotEmpty()) {
                    pendingStart = true
                    requestPermissions(needed.toTypedArray(), REQ_PERMS)
                } else {
                    startAgent()
                }
            }
        }

        val statusView = TextView(this).apply {
            text = "\nСтатус: Нажми кнопку выше, разреши все доступы.\n" +
                    "В шторке появится уведомление «Агент активен» — значит, сервер работает на порту 8080.\n\n" +
                    "Доступные команды по HTTP:\n" +
                    "/ping, /battery, /vibrate, /torch, /gps,\n" +
                    "/tracks, /play?id=..., /toggle, /next, /prev, /volume?level=50"
            textSize = 14f
        }

        layout.addView(title)
        layout.addView(ipView)
        layout.addView(startBtn)
        layout.addView(statusView)

        setContentView(layout)
    }

    private fun startAgent() {
        val serviceIntent = Intent(this, BotService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        Toast.makeText(this, "Служба Агента запущена!", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && pendingStart) {
            pendingStart = false
            startAgent()
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("100.")) return "$ip:8080 (Tailscale)"
                    }
                }
            }
            // fallback — любой локальный IPv4
            val interfaces2 = NetworkInterface.getNetworkInterfaces()
            while (interfaces2.hasMoreElements()) {
                val ni = interfaces2.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addresses = ni.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return "${addr.hostAddress}:8080"
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1:8080"
    }
}
