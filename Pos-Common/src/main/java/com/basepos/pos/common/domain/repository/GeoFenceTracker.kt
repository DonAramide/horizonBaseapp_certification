package com.basepos.pos.common.domain.repository

interface GeoFenceTracker {
    fun start(terminalId: String?)
}
