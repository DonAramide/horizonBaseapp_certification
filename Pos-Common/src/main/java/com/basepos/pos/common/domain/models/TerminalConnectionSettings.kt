package com.basepos.pos.common.domain.models

import androidx.annotation.Keep
import com.basepos.pos.common.domain.enums.HostRoute

@Keep
data class TerminalConnectionSettings(
    val hostRoute: HostRoute? = HostRoute.NIBSS,
    val terminalId: String = "",
    val serverIp: String = "",
    val port: Int = 0,
    val enableSsl: Boolean = true,
)
