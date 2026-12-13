package com.amnabd.nabdphone

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.statusText)
        val guardSwitch = findViewById<Switch>(R.id.guardSwitch)
        val pauseSwitch = findViewById<Switch>(R.id.pauseSwitch)
        val openSettings = findViewById<Button>(R.id.openAccessibility)

        guardSwitch.isChecked = Prefs.guardOn(this)
        pauseSwitch.isChecked = Prefs.pauseOn(this)
        guardSwitch.setOnCheckedChangeListener { _, v ->
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_GUARD, v).apply()
        }
        pauseSwitch.setOnCheckedChangeListener { _, v ->
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_PAUSE, v).apply()
        }
        openSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        updateAccessibilityStatus()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
    }

    private fun updateAccessibilityStatus() {
        statusText.text = if (isAccessibilityEnabled()) "خدمة الإمكانية: مفعلة" else "خدمة الإمكانية: غير مفعلة"
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.contains(packageName)
    }
}