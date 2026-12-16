package com.amnabd.nabdphone

import android.content.Intent
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Binds the opt-in «الشاشة الخلفية» consent and Wireless debugging pairing card
 * inside [R.layout.layout_protection].
 */
internal object BgDisplaySettingsUi {
    private var listener: ((BgDisplaySnapshot) -> Unit)? = null
    private var suppressingSwitch = false

    fun bind(activity: AppCompatActivity) {
        val switchView = activity.findViewById<MaterialSwitch>(R.id.bgDisplaySwitch) ?: return
        val statusView = activity.findViewById<TextView>(R.id.bgDisplayStatusText) ?: return
        val panel = activity.findViewById<LinearLayout>(R.id.bgDisplayPairingPanel) ?: return
        val hostInput = activity.findViewById<EditText>(R.id.bgDisplayHostInput) ?: return
        val portInput = activity.findViewById<EditText>(R.id.bgDisplayPortInput) ?: return
        val codeInput = activity.findViewById<EditText>(R.id.bgDisplayCodeInput) ?: return
        val detailView = activity.findViewById<TextView>(R.id.bgDisplayDetailText) ?: return

        val openDevBtn = activity.findViewById<MaterialButton>(R.id.bgDisplayOpenDev)
        val discoverBtn = activity.findViewById<MaterialButton>(R.id.bgDisplayDiscover)
        val pairBtn = activity.findViewById<MaterialButton>(R.id.bgDisplayPairBtn)
        val reconnectBtn = activity.findViewById<MaterialButton>(R.id.bgDisplayReconnectBtn)
        val statusBtn = activity.findViewById<MaterialButton>(R.id.bgDisplayStatusBtn)

        fun errorText(err: BgDisplayError): String = activity.getString(
            when (err) {
                BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED -> R.string.bg_display_err_wrong_code
                BgDisplayError.MDNS_TIMEOUT -> R.string.bg_display_err_mdns
                BgDisplayError.TLS_FAILED -> R.string.bg_display_err_tls
                BgDisplayError.HELPER_INTEGRITY_FAILED -> R.string.bg_display_err_integrity
                BgDisplayError.HELPER_START_FAILED -> R.string.bg_display_err_helper_start
                BgDisplayError.NONE, BgDisplayError.UNKNOWN -> R.string.bg_display_err_unknown
            },
        )

        fun render(snap: BgDisplaySnapshot) {
            activity.runOnUiThread {
                suppressingSwitch = true
                switchView.isEnabled = snap.supported
                switchView.isChecked = snap.enabled
                suppressingSwitch = false
                panel.visibility = if (snap.supported && snap.enabled) View.VISIBLE else View.GONE
                statusView.text = when (snap.status) {
                    BgDisplayStatus.UNSUPPORTED -> activity.getString(R.string.bg_display_state_unsupported)
                    BgDisplayStatus.UNPAIRED -> activity.getString(R.string.bg_display_state_unpaired)
                    BgDisplayStatus.PAIRING -> activity.getString(R.string.bg_display_state_pairing)
                    BgDisplayStatus.PAIRED -> activity.getString(R.string.bg_display_state_paired)
                    BgDisplayStatus.CONNECTED -> activity.getString(R.string.bg_display_state_connected)
                    BgDisplayStatus.WIFI_REQUIRED -> activity.getString(R.string.bg_display_state_wifi_required)
                    BgDisplayStatus.HELPER_DOWN -> activity.getString(R.string.bg_display_state_helper_down)
                    BgDisplayStatus.ERROR -> activity.getString(
                        R.string.bg_display_state_error,
                        errorText(snap.error),
                    )
                }
            }
        }

        val l: (BgDisplaySnapshot) -> Unit = { snap -> render(snap) }
        listener?.let { BgDisplayController.removeListener(it) }
        listener = l
        BgDisplayController.addListener(activity, l)

        switchView.setOnCheckedChangeListener { _, checked ->
            if (suppressingSwitch) return@setOnCheckedChangeListener
            if (checked) {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.bg_display_consent_title)
                    .setMessage(R.string.bg_display_consent_message)
                    .setPositiveButton(R.string.bg_display_consent_ok) { _, _ ->
                        BgDisplayController.setEnabled(activity, true)
                    }
                    .setNegativeButton(R.string.cancel_button) { _, _ ->
                        suppressingSwitch = true
                        switchView.isChecked = false
                        suppressingSwitch = false
                    }
                    .setOnCancelListener {
                        suppressingSwitch = true
                        switchView.isChecked = false
                        suppressingSwitch = false
                    }
                    .show()
            } else {
                BgDisplayController.setEnabled(activity, false)
                AlertDialog.Builder(activity)
                    .setTitle(R.string.bg_display_disable_title)
                    .setMessage(R.string.bg_display_disable_message)
                    .setPositiveButton(R.string.bg_display_unpair_now) { _, _ ->
                        BgDisplayController.markUnpaired(activity)
                    }
                    .setNegativeButton(R.string.bg_display_keep_paired, null)
                    .show()
            }
        }

        openDevBtn.setOnClickListener {
            try {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (_: Throwable) {
            }
        }

        discoverBtn.setOnClickListener {
            BgDisplayController.startPairingDiscovery(
                activity,
                onFound = { host, port ->
                    activity.runOnUiThread {
                        hostInput.setText(host)
                        portInput.setText(port.toString())
                    }
                },
                onError = { err ->
                    activity.runOnUiThread { detailView.text = errorText(err) }
                },
            )
        }

        pairBtn.setOnClickListener {
            val host = hostInput.text?.toString()?.trim().orEmpty()
            val port = portInput.text?.toString()?.trim()?.toIntOrNull() ?: 0
            val code = codeInput.text?.toString()?.trim().orEmpty()
            // Clear secret immediately from UI; never log or persist.
            codeInput.setText("")
            if (host.isEmpty() || port <= 0 || code.isEmpty()) {
                detailView.text = activity.getString(R.string.bg_display_pair_missing)
                return@setOnClickListener
            }
            BgDisplayController.pairAndConnect(activity, host, port, code)
        }

        reconnectBtn.setOnClickListener {
            BgDisplayController.reconnectAndStartHelper(activity)
        }

        statusBtn.setOnClickListener {
            BgDisplayController.queryHelperStatus(activity) { res ->
                val text = when (res) {
                    BgDisplayController.StatusQueryResult.Disabled ->
                        activity.getString(R.string.bg_display_status_disabled)
                    BgDisplayController.StatusQueryResult.Unsupported ->
                        activity.getString(R.string.bg_display_state_unsupported)
                    is BgDisplayController.StatusQueryResult.Active ->
                        "${res.version} | ${res.status} | ${res.keystore}"
                    is BgDisplayController.StatusQueryResult.Failed ->
                        errorText(res.error)
                }
                activity.runOnUiThread { detailView.text = text }
            }
        }
    }

    fun unbind() {
        listener?.let { BgDisplayController.removeListener(it) }
        listener = null
    }
}
