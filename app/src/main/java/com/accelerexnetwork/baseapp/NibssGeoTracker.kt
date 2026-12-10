package com.accelerexnetwork.baseapp

import android.content.Context
import com.basepos.pos.common.domain.repository.GeoFenceTracker
import com.nibss.nibss_pos_tracker_compact.NibssSdk
import com.nibss.nibss_pos_tracker_compact.core.NibssConfiguration
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NibssGeoTracker @Inject constructor(
    @ApplicationContext private val context: Context,
) : GeoFenceTracker {
    @Volatile
    private var started = false

    override fun start(terminalId: String?) {
        if (!started) {
            initialize(terminalId)
        }
        if (started) {
            try {
                NibssSdk.onPermissionsGranted(context)
            } catch (e: Exception) {
                Timber.e(e, "NIBSS geo tracker permission callback failed")
            }
        }
    }

    private fun initialize(terminalId: String?) {
        val geoBaseUrl = BuildConfig.NIBSS_GEO_BASE_URL
        val geoTokenUrl = BuildConfig.NIBSS_GEO_TOKEN_URL
        if (geoBaseUrl.isBlank() || geoTokenUrl.isBlank() || terminalId.isNullOrBlank()) {
            Timber.w("NIBSS geo tracker not started: missing baseUrl/tokenUrl/terminalId")
            return
        }
        val geoSecretKey = BuildConfig.NIBSS_GEO_SECRET_KEY.ifBlank { terminalId }
        try {
            val configuration = NibssConfiguration.Builder().apply {
                setDeviceTerminalIdNo(terminalId)
                setDeviceTerminalDisabledResId(R.layout.activity_nibss_blocking)
                baseUrl = geoBaseUrl
                tokenUrl = geoTokenUrl
                secretKey = geoSecretKey
            }.build()
            NibssSdk.initialize(context, configuration)
            started = true
            Timber.i("NIBSS geo tracker initialized for TID %s", terminalId)
        } catch (e: Exception) {
            Timber.e(e, "NIBSS geo tracker initialization failed")
        }
    }
}
