package com.xiaoju.xiaozhi

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_settings)

        val rgCharacter = findViewById<RadioGroup>(R.id.rgCharacter)
        val rbCharXiaoju = findViewById<RadioButton>(R.id.rbCharXiaoju)
        val rbCharZero = findViewById<RadioButton>(R.id.rbCharZero)
        val rbCharCharmander = findViewById<RadioButton>(R.id.rbCharCharmander)
        val tvCharPrompt = findViewById<TextView>(R.id.tvCharPrompt)
        val btnCopyPrompt = findViewById<Button>(R.id.btnCopyPrompt)
        val rgMode = findViewById<RadioGroup>(R.id.rgMode)
        val rbOfficial = findViewById<RadioButton>(R.id.rbOfficial)
        val rbCustom = findViewById<RadioButton>(R.id.rbCustom)
        val etCustomUrl = findViewById<EditText>(R.id.etCustomUrl)
        val etCustomToken = findViewById<EditText>(R.id.etCustomToken)
        val cbAutoContinue = findViewById<CheckBox>(R.id.cbAutoContinue)
        val cbVoiceWake = findViewById<CheckBox>(R.id.cbVoiceWake)
        val cbCamera = findViewById<CheckBox>(R.id.cbCamera)
        val cbWeather = findViewById<CheckBox>(R.id.cbWeather)
        val cbAlwaysListen = findViewById<CheckBox>(R.id.cbAlwaysListen)
        val cbPanel = findViewById<CheckBox>(R.id.cbPanel)
        val etPanelIdle = findViewById<EditText>(R.id.etPanelIdle)
        val etSleepAfter = findViewById<EditText>(R.id.etSleepAfter)
        val rgOrientation = findViewById<RadioGroup>(R.id.rgOrientation)
        val rbLand = findViewById<RadioButton>(R.id.rbLand)
        val rbPort = findViewById<RadioButton>(R.id.rbPort)
        val rbAuto = findViewById<RadioButton>(R.id.rbAuto)
        val tvDeviceId = findViewById<TextView>(R.id.tvDeviceId)
        val btnRegen = findViewById<Button>(R.id.btnRegen)
        val btnTest = findViewById<Button>(R.id.btnTest)
        val tvTestResult = findViewById<TextView>(R.id.tvTestResult)
        val btnSave = findViewById<Button>(R.id.btnSave)
        val btnExit = findViewById<Button>(R.id.btnExit)

        // ---- 角色形象 + 角色提示词 ----
        fun selectedCharacter(): String = when {
            rbCharZero.isChecked -> "zero"
            rbCharCharmander.isChecked -> "charmander"
            else -> "xiaoju"
        }
        var promptText = ""
        fun syncPrompt() {
            promptText = Personas.get(selectedCharacter()).prompt
            tvCharPrompt.text = promptText
        }
        when (prefs.character) {
            "zero" -> rbCharZero.isChecked = true
            "charmander" -> rbCharCharmander.isChecked = true
            else -> rbCharXiaoju.isChecked = true
        }
        syncPrompt()
        rgCharacter.setOnCheckedChangeListener { _, _ -> syncPrompt() }
        btnCopyPrompt.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("角色提示词", promptText))
            Toast.makeText(this, "已复制，去 xiaozhi.me → 角色设定 粘贴", Toast.LENGTH_SHORT).show()
        }

        // ---- 载入当前配置 ----
        if (prefs.mode == "custom") rbCustom.isChecked = true else rbOfficial.isChecked = true
        etCustomUrl.setText(prefs.customUrl)
        etCustomToken.setText(prefs.customToken)
        cbAutoContinue.isChecked = prefs.autoContinue
        cbVoiceWake.isChecked = prefs.voiceWake
        cbCamera.isChecked = prefs.cameraEnabled
        cbWeather.isChecked = prefs.weatherEnabled
        cbAlwaysListen.isChecked = prefs.alwaysListen
        cbPanel.isChecked = prefs.panelEnabled
        etPanelIdle.setText(prefs.panelIdleSec.toString())
        etSleepAfter.setText(prefs.sleepAfterSec.toString())
        when (prefs.orientation) {
            1 -> rbPort.isChecked = true
            2 -> rbAuto.isChecked = true
            else -> rbLand.isChecked = true
        }
        tvDeviceId.text = "Device-Id: ${prefs.deviceId}\nClient-Id: ${prefs.clientId}"

        btnRegen.setOnClickListener {
            prefs.regenerateDeviceId()
            tvDeviceId.text = "Device-Id: ${prefs.deviceId}\nClient-Id: ${prefs.clientId}"
            tvTestResult.text = "已重新生成设备 ID，请重新在 xiaozhi.me 绑定（如需要）"
            tvTestResult.setTextColor(0xFFFFE57F.toInt())
        }

        // ---- 保存 ----
        btnSave.setOnClickListener {
            prefs.character = selectedCharacter()
            prefs.mode = if (rbCustom.isChecked) "custom" else "official"
            prefs.customUrl = etCustomUrl.text.toString()
            prefs.customToken = etCustomToken.text.toString()
            prefs.autoContinue = cbAutoContinue.isChecked
            prefs.voiceWake = cbVoiceWake.isChecked
            prefs.cameraEnabled = cbCamera.isChecked
            prefs.weatherEnabled = cbWeather.isChecked
            prefs.alwaysListen = cbAlwaysListen.isChecked
            prefs.panelEnabled = cbPanel.isChecked
            prefs.panelIdleSec = etPanelIdle.text.toString().toIntOrNull() ?: 180
            prefs.sleepAfterSec = etSleepAfter.text.toString().toIntOrNull() ?: 900
            prefs.orientation = when {
                rbPort.isChecked -> 1
                rbAuto.isChecked -> 2
                else -> 0
            }
            finish()
        }

        // ---- 测试连接 ----
        btnTest.setOnClickListener {
            val custom = rbCustom.isChecked
            val url = etCustomUrl.text.toString().trim()
            btnTest.isEnabled = false
            tvTestResult.setTextColor(0xFF8AA0B8.toInt())
            tvTestResult.text = "正在测试…"
            // 用输入框里的值临时测试（先写入 prefs 再由 OtaClient 读取 deviceId/clientId）
            io.execute {
                var msg = ""
                var color = 0xFF8AA0B8.toInt()
                try {
                    if (custom) {
                        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                            throw IllegalStateException("地址需以 ws:// 或 wss:// 开头")
                        }
                        msg = "格式正确：$url\n（连接测试请保存后回主界面轻点一下）"
                        color = 0xFF69F0AE.toInt()
                    } else {
                        val cfg = OtaClient(prefs).fetch()
                        if (!cfg.activationCode.isNullOrEmpty()) {
                            msg = "需要激活：请打开 xiaozhi.me 输入激活码\n\n${cfg.activationCode}\n\n（输入后会自动完成绑定）"
                            color = 0xFFFFE57F.toInt()
                        } else {
                            msg = "连接成功 ✓\nWebSocket: ${cfg.wsUrl}\nToken: ${cfg.token.take(8)}…\nDevice-Id: ${prefs.deviceId}"
                            color = 0xFF69F0AE.toInt()
                        }
                    }
                } catch (t: Throwable) {
                    msg = "失败：${t.message ?: t.javaClass.simpleName}"
                    color = 0xFFFF5252.toInt()
                }
                runOnUiThread {
                    btnTest.isEnabled = true
                    tvTestResult.text = msg
                    tvTestResult.setTextColor(color)
                }
            }
        }

        // ---- 退出应用 ----
        btnExit.setOnClickListener {
            finishAffinity()
            Process.killProcess(Process.myPid())
        }

        // 自定义输入框仅在选择自定义模式时可用
        fun syncCustomEnabled() {
            val en = rbCustom.isChecked
            etCustomUrl.isEnabled = en
            etCustomToken.isEnabled = en
        }
        syncCustomEnabled()
        rgMode.setOnCheckedChangeListener { _, _ -> syncCustomEnabled() }
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }
}
