package com.basepos.pos.host.iso.di

import android.content.Context
import com.basepos.pos.common.data.remote.rest.api.RetrofitClient
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.host.iso.data.local.ProcessedTransactionDao
import com.basepos.pos.host.iso.data.remote.rest.api.PosHostApiClient
import com.basepos.pos.host.iso.data.remote.socket.SocketChannel
import com.basepos.pos.host.iso.transaction.IsoMessageBuilder
import com.basepos.pos.host.iso.transaction.IsoPackager
import com.basepos.pos.host.iso.transaction.KeyExchangeHandler
import com.basepos.pos.host.iso.transaction.TransactionHandler
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */
@Module
@InstallIn(SingletonComponent::class)
object HostModule {

    @Provides
    fun provideNibbsPackager(): IsoPackager {
        return IsoPackager()
    }

    @Provides
    fun provideIsoMessageBuilder(
        sessionManager: SessionManager,
        isoPackager: IsoPackager,
        terminalSettingsProvider: TerminalSettingsProvider,
    ): IsoMessageBuilder {
        return IsoMessageBuilder(sessionManager, isoPackager, terminalSettingsProvider)
    }

    @Provides
    fun provideKeyExchangeHandler(
        @ApplicationContext context: Context,
        sessionManager: SessionManager,
        socketChannel: SocketChannel,
        isoMessageBuilder: IsoMessageBuilder,
        terminalSettingsProvider: TerminalSettingsProvider,
    ): KeyExchangeHandler {
        return KeyExchangeHandler(
            context,
            sessionManager,
            socketChannel,
            isoMessageBuilder,
            terminalSettingsProvider,
        )
    }

    @Provides
    fun provideTransactionHandler(
        @ApplicationContext context: Context,
        socketChannel: SocketChannel,
        isoMessageBuilder: IsoMessageBuilder,
        transactionDao: ProcessedTransactionDao,
        sessionManager: SessionManager,
        terminalSettingsProvider: TerminalSettingsProvider,
    ): TransactionHandler {
        return TransactionHandler(
            context,
            socketChannel,
            isoMessageBuilder,
            transactionDao,
            sessionManager,
            terminalSettingsProvider,
        )
    }

    @Provides
    fun providePosHostApiClient(): PosHostApiClient {
        return RetrofitClient
            .getRetrofitClient("http://80.88.8.56:552/")
            .create(PosHostApiClient::class.java)
    }
}