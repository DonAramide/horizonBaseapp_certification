package com.basepos.pos.k11.device

import android.content.Context
import android.os.IBinder
import com.horizonpay.smartpossdk.PosAidlDeviceServiceUtil
import com.horizonpay.smartpossdk.aidl.IAidlDevice
import com.horizonpay.smartpossdk.aidl.cardreader.IAidlCardReader
import com.horizonpay.smartpossdk.aidl.emv.IAidlEmvL2
import com.horizonpay.smartpossdk.aidl.pinpad.IAidlPinpad
import com.horizonpay.smartpossdk.aidl.printer.IAidlPrinter
import com.horizonpay.smartpossdk.aidl.sys.IAidlSys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Binds the Horizon SmartPOS driver service used by the K11.
 */
@Singleton
class HorizonDevice @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val waiters = mutableListOf<CompletableDeferred<Boolean>>()

    @Volatile
    private var device: IAidlDevice? = null

    @Volatile
    private var binding = false

    private val deathRecipient = object : IBinder.DeathRecipient {
        override fun binderDied() {
            Timber.e("Horizon device service died — rebinding")
            device?.asBinder()?.unlinkToDeath(this, 0)
            device = null
            binding = false
            bind()
        }
    }

    fun isReady(): Boolean = device != null && PosAidlDeviceServiceUtil.isDeviceServiceAlive()

    fun bind() {
        if (isReady()) {
            completeWaiters(true)
            return
        }
        if (binding) return
        binding = true
        Timber.d("Connecting Horizon device service")
        PosAidlDeviceServiceUtil.connectDeviceService(
            context,
            object : PosAidlDeviceServiceUtil.DeviceServiceListen {
                override fun onConnected(connected: IAidlDevice) {
                    device = connected
                    binding = false
                    try {
                        connected.asBinder().linkToDeath(deathRecipient, 0)
                    } catch (e: Exception) {
                        Timber.w(e, "linkToDeath failed")
                    }
                    Timber.d("Horizon device service connected")
                    completeWaiters(true)
                }

                override fun error(errorCode: Int) {
                    binding = false
                    Timber.e("Horizon device service error %s", errorCode)
                    completeWaiters(false)
                }

                override fun onDisconnected() {
                    binding = false
                    device = null
                    Timber.w("Horizon device service disconnected")
                }

                override fun onUnCompatibleDevice() {
                    binding = false
                    Timber.e("Horizon device service is not compatible with this terminal")
                    completeWaiters(false)
                }
            }
        )
    }

    suspend fun awaitConnected(timeoutMs: Long = CONNECT_TIMEOUT_MS): Boolean {
        if (isReady()) return true
        val waiter = CompletableDeferred<Boolean>()
        synchronized(waiters) { waiters.add(waiter) }
        bind()
        val connected = withTimeoutOrNull(timeoutMs) { waiter.await() } ?: isReady()
        if (!connected) {
            synchronized(waiters) { waiters.remove(waiter) }
        }
        return connected && isReady()
    }

    fun emv(): IAidlEmvL2 = requireDevice().emvL2

    fun pinpad(): IAidlPinpad = requireDevice().getPinpad(false)

    fun printer(): IAidlPrinter = requireDevice().printer

    fun cardReader(): IAidlCardReader = requireDevice().cardReader

    fun sys(): IAidlSys = requireDevice().sysHandler

    fun disconnect() {
        try {
            PosAidlDeviceServiceUtil.disconnectedDeviceService(
                context,
                object : PosAidlDeviceServiceUtil.DeviceServiceListen {
                    override fun onConnected(connected: IAidlDevice?) = Unit
                    override fun error(errorCode: Int) = Unit
                    override fun onDisconnected() = Unit
                    override fun onUnCompatibleDevice() = Unit
                }
            )
        } catch (e: Exception) {
            Timber.w(e, "disconnect failed")
        }
        device = null
        binding = false
    }

    private fun requireDevice(): IAidlDevice {
        return device ?: throw IllegalStateException("Horizon device service is not connected")
    }

    private fun completeWaiters(success: Boolean) {
        val pending = synchronized(waiters) {
            val copy = waiters.toList()
            waiters.clear()
            copy
        }
        pending.forEach { waiter ->
            if (!waiter.isCompleted) waiter.complete(success)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
