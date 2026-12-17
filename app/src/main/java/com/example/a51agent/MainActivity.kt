package com.example.a51agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
        }

        val title = TextView(this).apply {
            text = "Настройка Агента"
            textSize = 24f
        }

        val tokenInput = EditText(this).apply {
            hint = "Токен бота от @BotFather"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(prefs.getString("token", ""))
        }

        val chatIdInput = EditText(this).apply {
            hint = "Твой Chat ID (сначала оставь 0)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getLong("chat_id", 0L).toString())
        }

        val startBtn = Button(this).apply {
            text = "Сохранить и запустить Агент"
            setOnClickListener {
                val token = tokenInput.text.toString().trim()
                val chatId = chatIdInput.text.toString().trim().toLongOrNull() ?: 0L

                if (token.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Введи токен бота!", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                prefs.edit()
                    .putString("token", token)
                    .putLong("chat_id", chatId)
                    .apply()

                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
                }

                val serviceIntent = Intent(this@MainActivity, BotService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }

                Toast.makeText(this@MainActivity, "Агент запущен!", Toast.LENGTH_SHORT).show()
            }
        }

        val statusView = TextView(this).apply {
            text = "\nСтатус: после запуска проверь шторку уведомлений.\nНапиши боту /ping в Telegram."
            textSize = 14f
        }

        layout.addView(title)
        layout.addView(tokenInput)
        layout.addView(chatIdInput)
        layout.addView(startBtn)
        layout.addView(statusView)

        setContentView(layout)
    }
}
