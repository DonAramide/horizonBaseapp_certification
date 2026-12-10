package com.basepos.pos.k11.di

import android.content.Context
import com.basepos.pos.common.domain.printer.PrinterEngine
import com.basepos.pos.common.domain.repository.EmvListener
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.FileDownloadUtils
import com.basepos.pos.k11.K11EmvListener
import com.basepos.pos.k11.device.HorizonDevice
import com.basepos.pos.k11.printer.K11PrinterEngine
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers

@Module
@InstallIn(SingletonComponent::class)
interface K11Module {
    @Binds
    fun bindPrinterEngine(engine: K11PrinterEngine): PrinterEngine

    @Binds
    fun bindEmvListener(listener: K11EmvListener): EmvListener

    companion object {
        @Provides
        fun provideK11EmvListener(
            sessionManager: SessionManager,
            device: HorizonDevice,
        ): K11EmvListener {
            return K11EmvListener(sessionManager, Dispatchers.IO, device)
        }

        @Provides
        fun provideK11Printer(
            @ApplicationContext context: Context,
            fileDownloadUtils: FileDownloadUtils,
            device: HorizonDevice,
        ): K11PrinterEngine {
            return K11PrinterEngine(context, Dispatchers.IO, fileDownloadUtils, device)
        }
    }
}
