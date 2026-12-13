package com.amnabd.nabdphone

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var packagesInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootScroll)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        statusText = findViewById(R.id.statusText)
        statusDetail = findViewById(R.id.statusDetail)
        packagesInput = findViewById(R.id.packagesInput)
        packagesInput.setText(Prefs.extraSensitive(this).joinToString("\n"))
        findViewById<MaterialSwitch>(R.id.guardSwitch).apply {
            isChecked = Prefs.guardOn(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_GUARD, checked).apply() }
        }
        findViewById<MaterialSwitch>(R.id.pauseSwitch).apply {
            isChecked = Prefs.pauseOn(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_PAUSE, checked).apply() }
        }
        findViewById<MaterialButton>(R.id.openAccessibility).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            catch (_: android.content.ActivityNotFoundException) { Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_LONG).show() }
        }
        findViewById<MaterialButton>(R.id.savePackages).setOnClickListener {
            val list = PackageList.parse(packagesInput.text.toString())
            if (PackageList.invalid(list).isNotEmpty()) {
                packagesInput.error = getString(R.string.packages_invalid)
            } else {
                Prefs.prefs(this).edit().putString(Prefs.KEY_EXTRA_SENSITIVE, list.joinToString(",")).apply()
                packagesInput.setText(list.joinToString("\n"))
                Toast.makeText(this, R.string.packages_saved, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val enabled = isAccessibilityEnabled()
        statusText.setText(if (enabled) R.string.status_on else R.string.status_off)
        statusDetail.setText(if (enabled) R.string.status_on_detail else R.string.status_off_detail)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val target = ComponentName(this, PhoneAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any { it == target }
    }
}
