package com.basepos.pos.common.domain.repository

import com.basepos.pos.common.domain.enums.CurrencyCode
import com.basepos.pos.common.domain.models.HostParameters
import com.basepos.pos.common.domain.models.TerminalConnectionSettings
import com.basepos.pos.common.domain.models.TmsParameterResponse

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */

interface SessionManager {
    fun saveHostParameters(hostParameters: HostParameters?)
    fun getHostParameters(): HostParameters?
    fun saveLatitude(latitude: String?)
    fun getLatitude(): String?
    fun saveLongitude(longitude: String?)
    fun getLongitude(): String?
    fun getCurrency(): CurrencyCode
    fun saveTerminalSerialNo(serialNo: String)
    fun getTerminalSerialNo(): String
    fun saveTmsParameter(tmsParameterResponse: TmsParameterResponse)
    fun getTmsParameter(): TmsParameterResponse?
    fun saveCTMK(cTMK: String?)
    fun getCTMK(): String?
    fun saveDeviceAddress(deviceAddress: String)
    fun getDeviceAddress(): String
    fun saveCardMode(cardMode: String)
    fun getCardMode(): String
    fun setIsConnected(isConnected: Boolean)
    fun getIsConnected(): Boolean
    fun saveDeviceType(deviceType: String)
    fun getDeviceType(): String
    fun saveTerminalConnectionSettings(settings: TerminalConnectionSettings?)
    fun getTerminalConnectionSettings(): TerminalConnectionSettings?
}