package com.basepos.pos.common.utils

import android.content.Context
import com.basepos.pos.common.domain.enums.HostRoute
import com.basepos.pos.common.domain.models.HostParameters
import com.basepos.pos.common.domain.models.TerminalConnectionSettings
import com.basepos.pos.common.domain.models.TmsParameterResponse
import com.basepos.pos.common.domain.repository.SessionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TerminalSettingsProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionManager: SessionManager,
) {
    fun loadTmsParameters(route: HostRoute = getSelectedRoute()): TmsParameterResponse {
        return AssetFileReader.readParameterJsonFile(context, route)
    }

    fun getSelectedRoute(): HostRoute {
        return sessionManager.getTerminalConnectionSettings()?.hostRoute ?: HostRoute.NIBSS
    }

    fun getSocketTimeoutMs(): Int {
        return when (getSelectedRoute()) {
            HostRoute.NIBSS, HostRoute.NIBSS_TEST -> Constants.DEFAULT_NIBSS_SOCKET_TIMEOUT_MS
            HostRoute.XPP -> Constants.DEFAULT_SOCKET_TIMEOUT_MS
        }
    }

    fun getDefaultsForRoute(route: HostRoute): TerminalConnectionSettings {
        val routeTms = loadTmsParameters(route)
        return when (route) {
            HostRoute.NIBSS -> TerminalConnectionSettings(
                hostRoute = HostRoute.NIBSS,
                terminalId = routeTms.terminalID?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_NIBSS_TERMINAL_ID,
                serverIp = routeTms.ipAddress?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_SERVER_IP,
                port = routeTms.portNumber?.toIntOrNull()?.takeIf { it > 0 }
                    ?: Constants.DEFAULT_NIBSS_SERVER_PORT,
                enableSsl = true,
            )
            HostRoute.NIBSS_TEST -> TerminalConnectionSettings(
                hostRoute = HostRoute.NIBSS_TEST,
                terminalId = routeTms.terminalID?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_NIBSS_TEST_TERMINAL_ID,
                serverIp = routeTms.ipAddress?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_NIBSS_TEST_SERVER_IP,
                port = routeTms.portNumber?.toIntOrNull()?.takeIf { it > 0 }
                    ?: Constants.DEFAULT_NIBSS_TEST_SERVER_PORT,
                enableSsl = routeTms.enableSsl,
            )
            HostRoute.XPP -> TerminalConnectionSettings(
                hostRoute = HostRoute.XPP,
                terminalId = routeTms.terminalID?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_TERMINAL_ID,
                serverIp = routeTms.ipAddress?.takeIf { it.isNotBlank() }
                    ?: Constants.DEFAULT_SERVER_IP,
                port = routeTms.portNumber?.toIntOrNull()?.takeIf { it > 0 }
                    ?: Constants.DEFAULT_XPP_SERVER_PORT,
                enableSsl = routeTms.enableSsl,
            )
        }
    }

    fun getDefaults(): TerminalConnectionSettings {
        return getDefaultsForRoute(getSelectedRoute())
    }

    fun getEffectiveSettings(): TerminalConnectionSettings {
        val saved = sessionManager.getTerminalConnectionSettings()
        val route = saved?.hostRoute ?: HostRoute.NIBSS
        val routeDefaults = getDefaultsForRoute(route)

        return TerminalConnectionSettings(
            hostRoute = route,
            terminalId = saved?.terminalId?.takeIf { it.isNotBlank() }
                ?: routeDefaults.terminalId,
            serverIp = saved?.serverIp?.takeIf { it.isNotBlank() }
                ?: routeDefaults.serverIp,
            port = saved?.port?.takeIf { it > 0 } ?: routeDefaults.port,
            enableSsl = saved?.enableSsl ?: routeDefaults.enableSsl,
        )
    }

    /**
     * Caller passes only the terminal ID. Intent-driven key exchange always uses
     * NIBSS credentials (IP/port/keys), not a previously saved TEST/XPP route.
     */
    fun applyTerminalIdFromIntent(terminalId: String) {
        val tid = terminalId.trim()
        if (tid.isEmpty()) return

        val saved = sessionManager.getTerminalConnectionSettings()
        val defaults = getDefaultsForRoute(HostRoute.NIBSS)
        val updated = TerminalConnectionSettings(
            hostRoute = HostRoute.NIBSS,
            terminalId = tid,
            serverIp = defaults.serverIp,
            port = defaults.port,
            enableSsl = defaults.enableSsl,
        )
        if (saved == updated) return
        saveUserSettings(updated)
    }

    fun isKeyExchangeRequired(): Boolean {
        val host = sessionManager.getHostParameters() ?: return true
        val tms = sessionManager.getTmsParameter() ?: return true
        val settings = getEffectiveSettings()

        if (host.tmk.isNullOrBlank() || host.tsk.isNullOrBlank() || host.tpk.isNullOrBlank()) {
            return true
        }
        if (host.merchantId.isNullOrBlank()) {
            return true
        }
        val expectedTerminalId = settings.terminalId
        if (host.terminalId != expectedTerminalId || tms.terminalID != expectedTerminalId) {
            return true
        }
        return false
    }

    fun applyToHostParameters(hostParameters: HostParameters): HostParameters {
        val settings = getEffectiveSettings()
        return hostParameters.copy(
            terminalId = settings.terminalId,
            serverIP = settings.serverIp,
            port = settings.port,
            enableSSL = settings.enableSsl,
        )
    }

    fun applyToTmsParameters(tms: TmsParameterResponse): TmsParameterResponse {
        val settings = getEffectiveSettings()
        return tms.copy(
            terminalID = settings.terminalId,
            ipAddress = settings.serverIp,
            portNumber = settings.port.toString(),
            enableSsl = settings.enableSsl,
        )
    }

    fun buildHostParametersForConnection(): HostParameters {
        val settings = getEffectiveSettings()
        return HostParameters(
            terminalId = settings.terminalId,
            serverIP = settings.serverIp,
            port = settings.port,
            enableSSL = settings.enableSsl,
        )
    }

    fun saveUserSettings(settings: TerminalConnectionSettings) {
        val previous = sessionManager.getTerminalConnectionSettings()
        val route = settings.hostRoute ?: HostRoute.NIBSS
        val routeDefaults = getDefaultsForRoute(route)

        val normalized = TerminalConnectionSettings(
            hostRoute = route,
            terminalId = settings.terminalId.ifBlank { routeDefaults.terminalId },
            serverIp = settings.serverIp.ifBlank { routeDefaults.serverIp },
            port = settings.port.takeIf { it > 0 } ?: routeDefaults.port,
            enableSsl = settings.enableSsl,
        )

        sessionManager.saveTerminalConnectionSettings(normalized)

        if (previous?.hostRoute != normalized.hostRoute) {
            sessionManager.saveHostParameters(null)
        }

        val tms = applyToTmsParameters(loadTmsParameters(normalized.hostRoute ?: HostRoute.NIBSS))
        sessionManager.saveTmsParameter(tms)

        sessionManager.getHostParameters()?.let { host ->
            sessionManager.saveHostParameters(applyToHostParameters(host))
        }
    }
}
