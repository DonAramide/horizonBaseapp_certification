package com.accelerexnetwork.baseapp

import android.os.Bundle
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.basepos.pos.common.domain.enums.HostRoute
import com.basepos.pos.common.domain.models.TerminalConnectionSettings
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class SettingsActivity : AppCompatActivity() {

    @Inject
    lateinit var terminalSettingsProvider: TerminalSettingsProvider

    private lateinit var rgHostRoute: RadioGroup
    private lateinit var etTerminalId: TextInputEditText
    private lateinit var etHostIp: TextInputEditText
    private lateinit var etHostPort: TextInputEditText
    private lateinit var switchEnableSsl: SwitchMaterial

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        title = getString(R.string.settings)

        rgHostRoute = findViewById(R.id.rg_host_route)
        etTerminalId = findViewById(R.id.et_terminal_id)
        etHostIp = findViewById(R.id.et_host_ip)
        etHostPort = findViewById(R.id.et_host_port)
        switchEnableSsl = findViewById(R.id.switch_enable_ssl)

        rgHostRoute.setOnCheckedChangeListener { _, _ ->
            applyRouteDefaults(selectedRoute())
        }

        loadSettings()

        findViewById<android.widget.Button>(R.id.btn_save_settings).setOnClickListener {
            saveSettings()
        }
    }

    private fun loadSettings() {
        val settings = terminalSettingsProvider.getEffectiveSettings()
        when (settings.hostRoute ?: HostRoute.NIBSS) {
            HostRoute.XPP -> rgHostRoute.check(R.id.rb_route_xpp)
            HostRoute.NIBSS -> rgHostRoute.check(R.id.rb_route_nibss)
            HostRoute.NIBSS_TEST -> rgHostRoute.check(R.id.rb_route_nibss_test)
        }
        etTerminalId.setText(settings.terminalId)
        etHostIp.setText(settings.serverIp)
        etHostPort.setText(settings.port.toString())
        switchEnableSsl.isChecked = settings.enableSsl
    }

    private fun selectedRoute(): HostRoute {
        return when (rgHostRoute.checkedRadioButtonId) {
            R.id.rb_route_nibss -> HostRoute.NIBSS
            R.id.rb_route_nibss_test -> HostRoute.NIBSS_TEST
            else -> HostRoute.XPP
        }
    }

    private fun applyRouteDefaults(route: HostRoute) {
        val defaults = terminalSettingsProvider.getDefaultsForRoute(route)
        etTerminalId.setText(defaults.terminalId)
        etHostIp.setText(defaults.serverIp)
        etHostPort.setText(defaults.port.toString())
        switchEnableSsl.isChecked = defaults.enableSsl
    }

    private fun saveSettings() {
        val route = selectedRoute()
        val terminalId = etTerminalId.text?.toString()?.trim().orEmpty()
        val serverIp = etHostIp.text?.toString()?.trim().orEmpty()
        val portText = etHostPort.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()

        if (portText.isNotEmpty() && (port == null || port !in 1..65535)) {
            Toast.makeText(this, R.string.invalid_port, Toast.LENGTH_SHORT).show()
            return
        }

        terminalSettingsProvider.saveUserSettings(
            TerminalConnectionSettings(
                hostRoute = route,
                terminalId = terminalId,
                serverIp = serverIp,
                port = port ?: 0,
                enableSsl = switchEnableSsl.isChecked,
            )
        )

        loadSettings()
        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        finish()
    }
}
