package com.basepos.pos.common.utils

import com.basepos.pos.common.domain.models.HostParameters
import com.basepos.pos.common.domain.models.TmsParameterResponse
import com.basepos.pos.common.utils.cryptographyUtils.AESUtils

/**
 * @Author: ifechukwu.udorji
 * @Date: 12/5/2024
 */
object TMSUtils {
    fun resolveComponentKey(tmsParameterResponse: TmsParameterResponse): String {
        val key1 = tmsParameterResponse.key1?.trim().orEmpty()
        val key2 = tmsParameterResponse.key2?.trim().orEmpty()

        if (key1.isNotEmpty() && (key2.isEmpty() || key2.all { it == '0' })) {
            return key1.uppercase()
        }

        if (key1.equals(Constants.DEFAULT_NIBSS_CTMK, ignoreCase = true)) {
            return Constants.DEFAULT_NIBSS_CTMK
        }

        require(key1.isNotEmpty()) { "Component key1 is missing from terminal parameters" }

        // NIBSS dual clear components (e.g. NIBSS TEST): ZMK = key1 XOR key2.
        // XPP encrypted halves are longer and still go through AES unwrap.
        if (key2.isNotEmpty() &&
            key1.length == key2.length &&
            key1.length == 32 &&
            key1.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } &&
            key2.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        ) {
            val a = HexUtils.hexStringToByteArray(key1)
            val b = HexUtils.hexStringToByteArray(key2)
            require(a != null && b != null && a.size == b.size) {
                "Invalid NIBSS key components"
            }
            val xor = ByteArray(a.size) { i -> (a[i].toInt() xor b[i].toInt()).toByte() }
            return HexUtils.byteArrayToHexString(xor).uppercase()
        }

        return AESUtils.decryptHexFormat(key1 + key2)
    }

    fun mapTmsParamToHostParam(tmsParameterResponse: TmsParameterResponse, terminalId: String): HostParameters {
        return HostParameters(
            terminalId = terminalId,
            serverIP = tmsParameterResponse.ipAddress,
            port = tmsParameterResponse.portNumber?.toInt() ?: 0,
            componentKey = resolveComponentKey(tmsParameterResponse),
            enableSSL = tmsParameterResponse.enableSsl,
        )
    }
}