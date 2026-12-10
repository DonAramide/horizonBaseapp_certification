package com.accelerexnetwork.baseapp

import android.app.Application
import com.basepos.pos.common.domain.repository.EmvListener
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class K11BaseApp : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob())

    @Inject
    lateinit var emvListener: EmvListener

    override fun onCreate() {
        super.onCreate()
        Timber.plant(Timber.DebugTree())
        applicationScope.launch(Dispatchers.IO) {
            if (emvListener.initSdk()) {
                Timber.d("Horizon SDK initialized")
            } else {
                Timber.e("Horizon SDK initialization failed")
            }
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        applicationScope.launch(Dispatchers.IO) {
            emvListener.closeSdk()
        }
    }
}
