package com.basepos.pos.ui.keyexchange

import android.content.Context
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.basepos.pos.common.domain.models.Receipt
import com.basepos.pos.common.domain.models.ReceiptFields
import com.basepos.pos.common.domain.printer.PrinterEngine
import com.basepos.pos.common.domain.printer.PrinterHelper
import com.basepos.pos.common.domain.printer.PrinterState
import com.basepos.pos.common.domain.repository.EmvListener
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.FileDownloadUtils
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.host.iso.data.local.ProcessedTransactionDao
import com.basepos.pos.host.iso.transaction.KeyExchangeHandler
import com.basepos.pos.host.iso.transaction.KeyExchangeResult
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject


/**
 * @Author: ifechukwu.udorji
 * @Date: 7/22/2024
 */
sealed class KeyExchangeScreenResult {
    data class Error(val message: String): KeyExchangeScreenResult()
    data class ExchangeError(val message: String): KeyExchangeScreenResult()
    data class PinPadError(val message: String): KeyExchangeScreenResult()
    data object Loading: KeyExchangeScreenResult()
    data object Printing: KeyExchangeScreenResult()
    data class PrintError(val message: String): KeyExchangeScreenResult()
    data class PrintSuccess(val message: String): KeyExchangeScreenResult()
    data class Success(val message: String): KeyExchangeScreenResult()
}

@HiltViewModel
class KeyExchangeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val emvListener: EmvListener,
    private val printerEngine: PrinterEngine,
    private val printerHelper: PrinterHelper,
    private val sessionManager: SessionManager,
    private val keyExchangeHandler: KeyExchangeHandler,
    private val transactionDao: ProcessedTransactionDao,
    private val fileDownloadUtils: FileDownloadUtils,
    private val terminalSettingsProvider: TerminalSettingsProvider,
) : ViewModel() {

    companion object {
        /** Keep retries low — MKSK_TMK_KCV mismatches (e.g. EDDF30) never heal by retrying. */
        private const val MAX_PIN_INJECTION_ATTEMPTS = 2
        private const val PIN_INJECTION_RETRY_DELAY_MS = 1_000L
        private const val HOST_KEYS_SUCCESS_MESSAGE =
            "TMK Successful\nTSK Successful\nTPK Successful\nDownload Parameter Successful"
    }

    var keyExchangeResultState = MutableLiveData<KeyExchangeScreenResult>(KeyExchangeScreenResult.Loading)
        private set

    init {
        viewModelScope.launch(Dispatchers.IO) {
            keyExchangeHandler.keyExchangeResultFlow.collectLatest { result ->
                when (result) {
                    is KeyExchangeResult.Loading -> Unit

                    is KeyExchangeResult.Error -> {
                        keyExchangeResultState.postValue(KeyExchangeScreenResult.ExchangeError(result.message))
                    }

                    is KeyExchangeResult.OnSuccess -> {
                        // Host download is the gate for Success. Pinpad inject failure is soft:
                        // D60 can keep working with existing pad keys (NIBSS often omits f52).
                        val injectionError = injectPinpadKeysWithRetry()
                        if (injectionError != null) {
                            Timber.w(
                                "Pinpad TMK inject soft-failed after host success; continuing. detail=%s",
                                injectionError,
                            )
                        }
                        keyExchangeResultState.postValue(
                            KeyExchangeScreenResult.Success(HOST_KEYS_SUCCESS_MESSAGE)
                        )
                    }
                }
            }
        }
    }

    private suspend fun injectPinpadKeysWithRetry(): String? {
        var lastError = "Pin Injection failed, please retry again"
        repeat(MAX_PIN_INJECTION_ATTEMPTS) { attempt ->
            val attemptNumber = attempt + 1
            try {
                if (!emvListener.initSdk()) {
                    lastError = "POS device not connected (attempt $attemptNumber/$MAX_PIN_INJECTION_ATTEMPTS)"
                    Timber.w(lastError)
                } else if (emvListener.injectPinpadKeys()) {
                    Timber.i("Pin injection succeeded on attempt $attemptNumber")
                    return null
                } else {
                    lastError = "Master key injection failed (attempt $attemptNumber/$MAX_PIN_INJECTION_ATTEMPTS)"
                    Timber.w(lastError)
                }
            } catch (e: Exception) {
                lastError = e.message?.takeIf { it.isNotBlank() }
                    ?: "Pin Injection failed (attempt $attemptNumber/$MAX_PIN_INJECTION_ATTEMPTS)"
                Timber.e(e, "Pin injection attempt $attemptNumber failed")
            }
            if (attempt < MAX_PIN_INJECTION_ATTEMPTS - 1) {
                delay(PIN_INJECTION_RETRY_DELAY_MS)
            }
        }
        return lastError
    }

    fun fetchTerminalParameters(terminalId: String) = viewModelScope.launch(Dispatchers.IO) {
        try {
            terminalSettingsProvider.applyTerminalIdFromIntent(terminalId)
            var tmsParameterResponse = terminalSettingsProvider.loadTmsParameters(
                terminalSettingsProvider.getSelectedRoute()
            )
            val resolvedTerminalId = terminalId.ifBlank {
                terminalSettingsProvider.getEffectiveSettings().terminalId
            }
            tmsParameterResponse = terminalSettingsProvider.applyToTmsParameters(
                tmsParameterResponse.copy(terminalID = resolvedTerminalId)
            )
            val currentTID = sessionManager.getHostParameters()?.terminalId
            val newTID = tmsParameterResponse.terminalID
            if (currentTID != newTID) {
                transactionDao.deleteAllTransactions()
            }

            sessionManager.saveTmsParameter(tmsParameterResponse)

            val settings = terminalSettingsProvider.getEffectiveSettings()
            Timber.i(
                "KeyExchange host route=%s ip=%s port=%s tid=%s ssl=%s",
                settings.hostRoute,
                settings.serverIp,
                settings.port,
                resolvedTerminalId,
                settings.enableSsl,
            )

            // Never block key exchange on logo download (network/save failures used to stall the flow).
            startKeyExchangeTransaction(resolvedTerminalId)
            val logoUrl = sessionManager.getTmsParameter()?.bankLogo.orEmpty()
            if (logoUrl.isNotBlank()) {
                try {
                    fileDownloadUtils.downloadImageFromUrl(logoUrl) {}
                } catch (logoError: Exception) {
                    Timber.w(logoError, "Logo download skipped; key exchange already started")
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "KeyExchange setup failed")
            keyExchangeResultState.postValue(
                KeyExchangeScreenResult.Error(e.message ?: "Terminal settings error")
            )
        }
    }

    fun printParameters() = viewModelScope.launch(Dispatchers.IO) {
        val receipt = Receipt(
            receipt = listOf(
                ReceiptFields(
                    logoPath = "",
                    stringFields = printerHelper.setupParametersPrintFields(),
                )
            )
        )

        printerEngine.printReceipt(receipt.receipt[0]).collectLatest { state ->
            when (state) {
                is PrinterState.Done -> {
                    keyExchangeResultState.postValue(KeyExchangeScreenResult.PrintSuccess("Print Successful"))
                }

                is PrinterState.Error -> {
                    keyExchangeResultState.postValue(KeyExchangeScreenResult.PrintError(state.message))
                }

                is PrinterState.Printing -> {
                    keyExchangeResultState.postValue(KeyExchangeScreenResult.Printing)
                }
            }
        }
    }

    private fun startKeyExchangeTransaction(terminalId: String) = viewModelScope.launch(Dispatchers.IO) {
        keyExchangeHandler.startKeyExchangeTransaction(terminalId)
    }

    fun cleanUp() = viewModelScope.launch {
        emvListener.closeSdk()
    }
}