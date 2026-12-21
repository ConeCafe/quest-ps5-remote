package com.questps5.remote.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.questps5.remote.R
import com.questps5.remote.protocol.ConsoleState
import com.questps5.remote.protocol.DiscoveredConsole
import com.questps5.remote.protocol.Ps5Discovery
import com.questps5.remote.protocol.Ps5Registration
import com.questps5.remote.storage.ConsoleStore
import com.questps5.remote.storage.SavedConsole
import com.questps5.remote.storage.StreamPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Meta Quest 3 Horizon OS 2D Panel for discovering, pairing (PIN), waking, and settings.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var store: ConsoleStore
    private lateinit var locCtx: Context
    private lateinit var gamepadBadge: TextView
    private lateinit var consolesContainer: LinearLayout
    private lateinit var discoveredContainer: LinearLayout
    private lateinit var logView: TextView
    private lateinit var presetSpinner: Spinner
    private var discoveredConsoles: List<DiscoveredConsole> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConsoleStore(this)
        locCtx = store.localizedContext(this)
        setContentView(buildUi())
        intent.getStringExtra("xr_error")?.let {
            appendLog(locCtx.getString(R.string.main_log_xr_fallback, it))
        }
        refreshGamepadBadge()
        renderSavedConsoles()
        scanLan()
    }

    override fun onResume() {
        super.onResume()
        refreshGamepadBadge()
        renderSavedConsoles()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(dp(28), dp(22), dp(28), dp(22))
        }

        // Top header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = locCtx.getString(R.string.main_title)
            textSize = 26f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = locCtx.getString(R.string.main_subtitle)
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
        })
        header.addView(titleCol)

        header.addView(styledButton(locCtx.getString(R.string.lang_current_badge), "#30363D") {
            store.toggleLanguage()
            recreate()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(40)
            ).apply { rightMargin = dp(10) }
        })

        header.addView(styledButton(locCtx.getString(R.string.main_btn_back_xr), "#1F6FEB") {
            startActivity(Intent(this, XrCinemaActivity::class.java))
            finish()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(40)
            ).apply { rightMargin = dp(10) }
        })

        gamepadBadge = TextView(this).apply {
            textSize = 13f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = pillDrawable("#161B22", "#30363D")
        }
        header.addView(gamepadBadge)
        root.addView(header)

        // Controls row (Scan + Pair + Quality preset)
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(16))
        }
        controlsRow.addView(styledButton(locCtx.getString(R.string.main_btn_scan), "#1F6FEB") { scanLan() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(46)
            ).apply { rightMargin = dp(12) }
        })
        controlsRow.addView(styledButton(locCtx.getString(R.string.main_btn_pair_new), "#238636") {
            showPairDialog(discoveredConsoles.firstOrNull()?.hostAddress ?: "")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(46)
            ).apply { rightMargin = dp(16) }
        })

        val presetLabel = TextView(this).apply {
            text = locCtx.getString(R.string.main_label_quality)
            textSize = 14f
            setTextColor(Color.parseColor("#C9D1D9"))
        }
        controlsRow.addView(presetLabel)

        presetSpinner = Spinner(this).apply {
            val labels = StreamPreset.ALL.map { it.label(locCtx) }
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(store.getSelectedPresetIndex())
            setBackgroundColor(Color.parseColor("#161B22"))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    (v as? TextView)?.setTextColor(Color.WHITE)
                    store.setSelectedPresetIndex(pos)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        }
        controlsRow.addView(presetSpinner)
        root.addView(controlsRow)

        // Two-column main content
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        // Left: Saved + Discovered consoles
        val leftScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.35f).apply {
                rightMargin = dp(16)
            }
        }
        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftCol.addView(sectionHeader(locCtx.getString(R.string.main_section_paired)))
        consolesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftCol.addView(consolesContainer)

        leftCol.addView(sectionHeader(locCtx.getString(R.string.main_section_discovered)).apply {
            setPadding(0, dp(16), 0, dp(8))
        })
        discoveredContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftCol.addView(discoveredContainer)
        leftScroll.addView(leftCol)
        columns.addView(leftScroll)

        // Right: Live diagnostics log
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#161B22", "#30363D")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.85f)
        }
        rightCol.addView(TextView(this).apply {
            text = locCtx.getString(R.string.main_section_log)
            textSize = 14f
            setTextColor(Color.parseColor("#58A6FF"))
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        logView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#8B949E"))
        }
        logScroll.addView(logView)
        rightCol.addView(logScroll)
        columns.addView(rightCol)

        root.addView(columns)
        return root
    }

    private fun refreshGamepadBadge() {
        val dualSense = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
            .firstOrNull { dev ->
                val src = dev.sources
                (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            }
        if (dualSense != null) {
            gamepadBadge.text = locCtx.getString(R.string.main_gamepad_connected, dualSense.name)
            gamepadBadge.setTextColor(Color.parseColor("#3FB950"))
        } else {
            gamepadBadge.text = locCtx.getString(R.string.main_gamepad_none)
            gamepadBadge.setTextColor(Color.parseColor("#D29922"))
        }
    }

    private fun scanLan() {
        appendLog(locCtx.getString(R.string.main_log_scanning))
        lifecycleScope.launch {
            val savedIps = store.listConsoles().map { it.hostAddress }
            val found = withContext(Dispatchers.IO) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lock = wifi?.createMulticastLock("ps5_discovery")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire() }
                }
                try {
                    Ps5Discovery.discover(timeoutMs = 2200, directHosts = savedIps)
                } finally {
                    runCatching { if (lock?.isHeld == true) lock.release() }
                }
            }
            discoveredConsoles = found
            appendLog(locCtx.getString(R.string.main_log_found, found.size))
            for (c in found) {
                appendLog("  ${c.hostName} @ ${c.hostAddress} [${c.state}] fw=${c.systemVersion}")
            }
            renderDiscoveredConsoles()
        }
    }

    private fun renderSavedConsoles() {
        consolesContainer.removeAllViews()
        val list = store.listConsoles()
        if (list.isEmpty()) {
            consolesContainer.addView(emptyCard(locCtx.getString(R.string.main_empty_paired)))
            return
        }
        for (c in list) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillDrawable("#161B22", "#30363D")
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = c.nickname
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })
            info.addView(TextView(this).apply {
                text = "${c.hostAddress}  ·  MAC ${c.macHex}"
                textSize = 13f
                setTextColor(Color.parseColor("#8B949E"))
            })
            card.addView(info)

            card.addView(styledButton(locCtx.getString(R.string.main_btn_connect_2d), "#1F6FEB") { launchStream(c) }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                    rightMargin = dp(8)
                }
            })
            card.addView(styledButton(locCtx.getString(R.string.main_btn_wake), "#30363D") { wakeConsole(c) }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                    rightMargin = dp(8)
                }
            })
            card.addView(styledButton("X", "#6E2B2B") {
                store.deleteConsole(c.hostAddress)
                renderSavedConsoles()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            })

            consolesContainer.addView(card)
        }
    }

    private fun renderDiscoveredConsoles() {
        discoveredContainer.removeAllViews()
        if (discoveredConsoles.isEmpty()) {
            discoveredContainer.addView(emptyCard(locCtx.getString(R.string.main_empty_discovered)))
            return
        }
        val savedByIp = store.listConsoles().associateBy { it.hostAddress }
        for (c in discoveredConsoles) {
            val saved = savedByIp[c.hostAddress]
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillDrawable("#161B22", "#30363D")
                setPadding(dp(16), dp(12), dp(16), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val stateColor = when (c.state) {
                ConsoleState.READY -> "#3FB950"
                ConsoleState.STANDBY -> "#D29922"
                ConsoleState.UNKNOWN -> "#8B949E"
            }
            info.addView(TextView(this).apply {
                text = "${c.hostName} (${c.state.name})"
                textSize = 16f
                setTextColor(Color.parseColor(stateColor))
                setTypeface(null, Typeface.BOLD)
            })
            info.addView(TextView(this).apply {
                text = "IP: ${c.hostAddress}  ·  ID: ${c.hostId}  ·  FW: ${c.systemVersion}"
                textSize = 12f
                setTextColor(Color.parseColor("#8B949E"))
            })
            card.addView(info)

            if (saved != null) {
                card.addView(styledButton(locCtx.getString(R.string.main_btn_play), "#238636") { launchStream(saved) }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40))
                })
            } else {
                card.addView(styledButton(locCtx.getString(R.string.main_btn_pair), "#1F6FEB") { showPairDialog(c.hostAddress) }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40))
                })
            }
            discoveredContainer.addView(card)
        }
    }

    private fun showPairDialog(prefillIp: String) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val ipInput = EditText(this).apply {
            hint = locCtx.getString(R.string.main_hint_ip)
            setText(prefillIp)
        }
        val accountInput = EditText(this).apply {
            hint = locCtx.getString(R.string.main_hint_account_id)
            setText(store.getSavedAccountId())
        }
        val pinInput = EditText(this).apply {
            hint = locCtx.getString(R.string.main_hint_pin)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        layout.addView(TextView(this).apply {
            text = locCtx.getString(R.string.main_dialog_pair_info)
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        })
        layout.addView(ipInput)
        layout.addView(accountInput)
        layout.addView(pinInput)

        AlertDialog.Builder(this)
            .setTitle(locCtx.getString(R.string.main_dialog_pair_title))
            .setView(layout)
            .setPositiveButton(locCtx.getString(R.string.main_btn_pair)) { _, _ ->
                val ip = ipInput.text.toString().trim()
                val acc = accountInput.text.toString().trim()
                val pin = pinInput.text.toString().trim()
                store.saveAccountId(acc)
                doPair(ip, acc, pin)
            }
            .setNegativeButton(locCtx.getString(R.string.main_btn_cancel), null)
            .show()
    }

    private fun doPair(ip: String, accountId: String, pin: String) {
        appendLog(locCtx.getString(R.string.main_log_pairing, ip))
        lifecycleScope.launch {
            try {
                val registered = withContext(Dispatchers.IO) {
                    Ps5Registration.register(ip, accountId, pin)
                }
                store.saveConsole(registered)
                appendLog(locCtx.getString(R.string.main_log_pair_ok, registered.nickname, registered.macHex))
                renderSavedConsoles()
                renderDiscoveredConsoles()
            } catch (e: Exception) {
                appendLog(locCtx.getString(R.string.main_log_pair_err, e.message ?: ""))
            }
        }
    }

    private fun wakeConsole(c: SavedConsole) {
        appendLog(locCtx.getString(R.string.main_log_waking, c.hostAddress))
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    Ps5Discovery.sendWakeup(c.hostAddress, c.registKeyBytes())
                }
            }.onSuccess {
                appendLog(locCtx.getString(R.string.main_log_woke, c.nickname))
            }.onFailure {
                appendLog(locCtx.getString(R.string.main_log_wake_err, it.message ?: ""))
            }
        }
    }

    private fun launchStream(console: SavedConsole) {
        val preset = StreamPreset.ALL[store.getSelectedPresetIndex()]
        appendLog(locCtx.getString(R.string.main_log_connecting, console.nickname, console.hostAddress, preset.label(locCtx)))
        val intent = Intent(this, StreamActivity::class.java).apply {
            putExtra(StreamActivity.EXTRA_HOST, console.hostAddress)
            putExtra(StreamActivity.EXTRA_NICKNAME, console.nickname)
            putExtra(StreamActivity.EXTRA_REGIST_KEY_HEX, console.registKeyHex)
            putExtra(StreamActivity.EXTRA_RP_KEY_HEX, console.rpKeyHex)
            putExtra(StreamActivity.EXTRA_PRESET_IDX, store.getSelectedPresetIndex())
        }
        startActivity(intent)
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            logView.append("• $msg\n")
        }
    }

    private fun sectionHeader(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(Color.parseColor("#58A6FF"))
        setTypeface(null, Typeface.BOLD)
        setPadding(0, 0, 0, dp(8))
    }

    private fun emptyCard(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.parseColor("#8B949E"))
        background = pillDrawable("#161B22", "#30363D")
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun styledButton(label: String, hexBg: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = pillDrawable(hexBg, hexBg)
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnClickListener { onClick() }
        }

    private fun pillDrawable(fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
