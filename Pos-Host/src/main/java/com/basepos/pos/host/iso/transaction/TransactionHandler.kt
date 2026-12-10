package com.basepos.pos.host.iso.transaction

import android.content.Context
import com.basepos.pos.common.domain.enums.TransactionState
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.EmvTransactionDetails
import com.basepos.pos.common.domain.models.PaymentRequest
import com.basepos.pos.common.domain.models.TransactionResponse
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.Constants
import com.basepos.pos.common.utils.ISOUtils
import com.basepos.pos.common.domain.models.TerminalConnectionSettings
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.common.utils.TimeUtil
import com.basepos.pos.host.R
import com.basepos.pos.host.iso.data.local.ProcessedTransactionDao
import com.basepos.pos.host.iso.data.local.entities.ProcessedTransactionEntity
import com.basepos.pos.host.iso.data.local.entities.toTransactionResponse
import com.basepos.pos.host.iso.data.remote.socket.SocketChannel
import com.basepos.pos.host.iso.utils.IsoMessageUtils.mtiResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.jpos.iso.ISOException
import org.jpos.iso.ISOMsg
import org.jpos.iso.channel.PostChannel
import timber.log.Timber
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import javax.inject.Inject

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/4/2024
 */

sealed class TransactionResult {
    data object Idle: TransactionResult()
    data class Error(val message: String): TransactionResult()
    data object Loading: TransactionResult()
    data class OnlineResponse(val transactionResponse: TransactionResponse, val field55: String): TransactionResult()
    data class ShowAccountTypeDialog(val paymentRequest: PaymentRequest) : TransactionResult()
}

class TransactionHandler @Inject constructor(
    private val context: Context,
    private val socketChannel: SocketChannel,
    private val isoMessageBuilder: IsoMessageBuilder,
    private val transactionDao: ProcessedTransactionDao,
    private val sessionManager: SessionManager,
    private val terminalSettingsProvider: TerminalSettingsProvider,
) {
    val transactionResult = MutableStateFlow<TransactionResult>(TransactionResult.Idle)

    suspend fun doIsoTransaction(emvTransactionDetails: EmvTransactionDetails, isAutoReversal: Boolean = false) {
        validateHostReady()?.let { message ->
            transactionResult.update { TransactionResult.Error(message) }
            return
        }

        val existingTransaction = fetchOriginalTransactionIfNeeded(emvTransactionDetails)
        if (existingTransaction != null) {
            if (existingTransaction.cardInfo?.pan != emvTransactionDetails.cardInfo?.pan) {
                transactionResult.update {
                    TransactionResult.Error(context.getString(R.string.card_not_match_original_transaction))
                }
                return
            }
        }

        val isoMessageRequest = try {
            isoMessageBuilder.buildIsoMessage(emvTransactionDetails, existingTransaction)
        } catch (e: Exception) {
            Timber.e(e, "Failed to build ISO message")
            transactionResult.update {
                TransactionResult.Error(e.message ?: "Failed to build ISO message")
            }
            return
        }
        var isoResponse: ISOMsg? = null
        val settings = terminalSettingsProvider.getEffectiveSettings()
        Timber.i(
            "ISO connect route=%s host=%s:%s ssl=%s tid=%s",
            settings.hostRoute,
            settings.serverIp,
            settings.port,
            settings.enableSsl,
            settings.terminalId,
        )
        val channel = socketChannel.setup()

        try {
            channel.connect()
            channel.send(isoMessageRequest)
            isoResponse = channel.receive()
            disconnectIsoChannel(channel, settings)
        } catch (e: EOFException) {
            Timber.e(e, "Host disconnected without response")
            transactionResult.update {
                TransactionResult.Error(context.getString(R.string.host_disconnect))
            }
            return
        } catch (e: SocketException) {
            Timber.e(e, "Socket error during ISO transaction")
            transactionResult.update {
                TransactionResult.Error(context.getString(R.string.host_disconnect))
            }
            return
        } catch (e: IOException) {
            Timber.e(e, "Network error during ISO transaction")
            transactionResult.update {
                TransactionResult.Error(
                    context.getString(R.string.network_error_please_check_your_connection_and_try_again)
                )
            }
            return
        } catch (e: ISOException) {
            Timber.e(e, "ISO error during transaction")
            transactionResult.update {
                TransactionResult.Error(context.getString(R.string.error_packing_message))
            }
            return
        } catch (e: Exception) {
            Timber.e(e, "Unexpected error during ISO transaction")
            transactionResult.update {
                TransactionResult.Error(context.getString(R.string.an_error_occurred))
            }
            return
        } finally {
            disconnectIsoChannel(channel, settings)
        }

        if (isoResponse == null) {
            isoResponse = buildTimeoutIsoResponse(isoMessageRequest, emvTransactionDetails.transactionType)
        }

        val processedTransaction = processTransactionResponse(
            emvTransactionDetails,
            isoResponse,
            isAutoReversal
        )

        enqueueTransactionNotification(processedTransaction.rrn)

        if (!isAutoReversal) {
            transactionResult.update {
                TransactionResult.OnlineResponse(
                    transactionResponse = processedTransaction.toTransactionResponse(),
                    field55 = isoResponse.getString(55).orEmpty()
                )
            }
        }

        val isoResponseCode = isoResponse.getString(39)
        if (isoResponseCode == Constants.ISO_ISSUER_SWITCH_INOPERATIVE || isoResponseCode == Constants.ISO_SYSTEM_MALFUNCTION) {
            handleNetworkFailure(emvTransactionDetails)
        }
    }

    private fun disconnectIsoChannel(channel: PostChannel, settings: TerminalConnectionSettings) {
        try {
            if (channel.isConnected) {
                channel.disconnect()
                Timber.i(
                    "ISO channel disconnected from %s:%s",
                    settings.serverIp,
                    settings.port,
                )
            }
        } catch (e: Exception) {
            Timber.w(e, "Error disconnecting ISO channel")
        }
    }

    fun validateHostReady(): String? {
        if (terminalSettingsProvider.isKeyExchangeRequired()) {
            return context.getString(R.string.key_exchange_required)
        }
        val host = sessionManager.getHostParameters()
        if (host?.merchantId.isNullOrBlank()) {
            return context.getString(R.string.key_exchange_required)
        }
        if (host?.tsk.isNullOrBlank()) {
            return context.getString(R.string.key_exchange_required)
        }
        return null
    }

    private fun buildTimeoutIsoResponse(
        isoRequest: ISOMsg,
        transactionType: TransactionType
    ): ISOMsg {
        return isoRequest.also {
            it.setMTI(transactionType.mtiResponse().value)
            it.set(38, "")
            it.set(39, "96")
        }
    }

    private suspend fun fetchOriginalTransactionIfNeeded(emvTransactionDetails: EmvTransactionDetails): ProcessedTransactionEntity? {
        return when (emvTransactionDetails.transactionType) {
            TransactionType.REFUND, TransactionType.PREAUTHCOMPLETE, TransactionType.REVERSAL -> {
                transactionDao.fetchValidTransactionByRrnOrStan(
                    emvTransactionDetails.rrn,
                    emvTransactionDetails.stan
                )
            }

            else -> null
        }
    }

    private suspend fun processTransactionResponse(
        emvTransactionDetails: EmvTransactionDetails,
        response: ISOMsg,
        isAutoReversal: Boolean
    ): ProcessedTransactionEntity {
        val responseCode = response.getString(39) ?: ""
        val authCode = response.getString(38)
        val hostTransactionDateTime = response.getString(7) ?: ""
        val additionalAmount = getAdditionalAmount(response)
        val transactionAmount =
            calculateTransactionAmount(emvTransactionDetails, additionalAmount)
        val dateTime = TimeUtil.parseField7ToDateTime(hostTransactionDateTime)

        val processedTransaction = ProcessedTransactionEntity(
            amount = transactionAmount,
            cashbackAmount = emvTransactionDetails.cashbackAmount,
            hostDateTime = hostTransactionDateTime,
            message = ISOUtils.getNibssMessage(responseCode),
            rrn = response.getString(37),
            stan = response.getString(11),
            statusCode = responseCode,
            authCode = authCode,
            transactionType = emvTransactionDetails.transactionType,
            forwardingInstitutionId = response.getString(33),
            createdDate = System.currentTimeMillis(),
            transactionDate = response.getString(13),
            transactionTime = response.getString(12),
            transactionProcessCode = response.getString(3),
            dateTime = dateTime,
            cardInfo = emvTransactionDetails.cardInfo,
            terminalInfo = emvTransactionDetails.terminalInfo
        )

        saveProcessedTransaction(processedTransaction, isAutoReversal)

        return processedTransaction
    }

    private fun enqueueTransactionNotification(rrn: String) {
        //Todo -> Transaction should be posted to a db service
    }

    private suspend fun handleNetworkFailure(emvDetails: EmvTransactionDetails) {
        val transaction = transactionDao.fetchTransactionByRrnAndStan(emvDetails.rrn ?: "", emvDetails.stan ?: "")

        when (emvDetails.transactionType) {
            TransactionType.PURCHASE,
            TransactionType.PURCHASEWITHCB,
            TransactionType.REFUND,
            TransactionType.CASHADVANCE,
            TransactionType.PREAUTH,
            TransactionType.PREAUTHCOMPLETE -> {
//                transaction?.let {
//                    transactionDao.updateTransactionStateByRrnAndStan(
//                        it.rrn,
//                        it.stan,
//                        TransactionState.REQUIRE_AUTO_REVERSAL
//                    )
//
//                    val transactionDetails = emvDetails.copy(transactionType = TransactionType.REVERSAL)
//                    doIsoTransaction(transactionDetails, true)
//                }
            }

            else -> Unit
        }
    }

    private fun getAdditionalAmount(response: ISOMsg?): Double {
        return if (response?.hasField(54) == true) {
            ISOUtils.extractAmountFromField54(response.getString(54))
        } else {
            0.00
        }
    }

    private fun calculateTransactionAmount(
        emvDetails: EmvTransactionDetails,
        additionalAmount: Double
    ): Double {
        return when (emvDetails.transactionType) {
            TransactionType.BALANCE -> additionalAmount
            else -> emvDetails.amount
        }
    }

    private fun subtractCashbackAmount(amount: Double, cashbackAmount: Double): Double {
        return amount - cashbackAmount
    }

    private suspend fun saveProcessedTransaction(processedTransaction: ProcessedTransactionEntity, isAutoReversal: Boolean) {
        if (processedTransaction.transactionType != TransactionType.BALANCE) {
            if (isAutoReversal) {
                transactionDao.updateTransactionStateByRrnAndStan(
                    processedTransaction.rrn,
                    processedTransaction.stan,
                    processedTransaction.transactionState
                )
                return
            }

            when (processedTransaction.transactionType) {
                TransactionType.REVERSAL, TransactionType.PREAUTHCOMPLETE, TransactionType.REFUND -> {
                    val transactionState = if (processedTransaction.statusCode == "00") {
                        when (processedTransaction.transactionType) {
                            TransactionType.REVERSAL -> TransactionState.REVERSED
                            TransactionType.PREAUTHCOMPLETE -> TransactionState.COMPLETED
                            TransactionType.REFUND -> TransactionState.REFUNDED
                            else -> TransactionState.NORMAL
                        }
                    } else {
                        TransactionState.NORMAL
                    }

                    val existingTransaction = transactionDao.fetchTransactionByRrnAndStan(processedTransaction.rrn, processedTransaction.stan)
                    if (existingTransaction != null) {
                        val transaction = existingTransaction.copy(transactionState = transactionState)
                        transactionDao.insertTransaction(transaction)
                    }
                }

                else -> {
                    transactionDao.insertTransaction(processedTransaction)
                }
            }
        }
    }
}