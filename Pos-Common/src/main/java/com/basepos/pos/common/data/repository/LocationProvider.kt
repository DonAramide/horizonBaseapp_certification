package com.basepos.pos.common.data.repository

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.basepos.pos.common.domain.models.LocationResult
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.hasLocationPermission
import timber.log.Timber
import javax.inject.Inject

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */
class LocationProvider @Inject constructor(
    private val context: Context,
    private val sessionManager: SessionManager
) : LocationListener {

    private val handler = Handler(Looper.getMainLooper())
    private var pendingResult: ((LocationResult) -> Unit)? = null
    private var locationManager: LocationManager? = null
    private val timeoutRunnable = Runnable {
        if (pendingResult != null) {
            Timber.w("GPS fix timed out; Field 120 may be omitted")
            complete(LocationResult.Success)
        }
    }

    @SuppressLint("MissingPermission")
    fun getLocation(onLocationResult: ((LocationResult) -> Unit)) {
        if (!context.hasLocationPermission()) {
            Timber.i("Missing location permission")
            onLocationResult(LocationResult.NoPermission("Missing location permission"))
            return
        }

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val isGpsEnabled = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val isNetworkEnabled = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)

        if (!isGpsEnabled && !isNetworkEnabled) {
            onLocationResult(LocationResult.NotEnabled("Location services are disabled"))
            return
        }

        val lastKnown = bestLastKnownLocation(manager)
        if (lastKnown != null) {
            persistLocation(lastKnown)
            onLocationResult(LocationResult.Success)
            return
        }

        pendingResult = onLocationResult
        locationManager = manager
        handler.removeCallbacks(timeoutRunnable)
        if (isNetworkEnabled) {
            manager.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER,
                MIN_TIME_BW_UPDATES,
                MIN_DISTANCE_CHANGE_FOR_UPDATES.toFloat(),
                this,
            )
            Timber.d("Network location updates requested")
        }
        if (isGpsEnabled) {
            manager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                MIN_TIME_BW_UPDATES,
                MIN_DISTANCE_CHANGE_FOR_UPDATES.toFloat(),
                this,
            )
            Timber.d("GPS Enabled")
        }
        handler.postDelayed(timeoutRunnable, GPS_FIX_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnownLocation(manager: LocationManager): Location? {
        val gps = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        val network = manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        return when {
            gps != null && network != null -> if (gps.time >= network.time) gps else network
            gps != null -> gps
            else -> network
        }
    }

    private fun persistLocation(location: Location) {
        sessionManager.saveLatitude(location.latitude.toString())
        sessionManager.saveLongitude(location.longitude.toString())
        Timber.i("LOCATION ::::: ${sessionManager.getLatitude()}, ${sessionManager.getLongitude()}")
    }

    private fun complete(result: LocationResult) {
        handler.removeCallbacks(timeoutRunnable)
        locationManager?.removeUpdates(this)
        locationManager = null
        val callback = pendingResult
        pendingResult = null
        callback?.invoke(result)
    }

    override fun onLocationChanged(location: Location) {
        persistLocation(location)
        complete(LocationResult.Success)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
    }

    override fun onProviderEnabled(provider: String) {
        super.onProviderEnabled(provider)
    }

    override fun onProviderDisabled(provider: String) {
        super.onProviderDisabled(provider)
    }

    companion object {
        const val MIN_DISTANCE_CHANGE_FOR_UPDATES: Long = 0
        const val MIN_TIME_BW_UPDATES = 0L
        const val GPS_FIX_TIMEOUT_MS = 12_000L
    }
}
