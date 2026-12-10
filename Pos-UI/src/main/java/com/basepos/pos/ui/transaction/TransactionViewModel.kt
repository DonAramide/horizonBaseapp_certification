package com.basepos.pos.ui.transaction

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.basepos.pos.common.domain.enums.TransactionState
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.EmvResult
import com.basepos.pos.common.domain.models.EmvTransactionDetails
import com.basepos.pos.common.domain.models.PaymentRequest
import com.basepos.pos.common.domain.models.Receipt
import com.basepos.pos.common.domain.models.ReceiptFields
import com.basepos.pos.common.domain.models.TransactionResponse
import com.basepos.pos.common.domain.printer.PrinterEngine
import com.basepos.pos.common.domain.printer.PrinterHelper
import com.basepos.pos.common.domain.printer.PrinterState
import com.basepos.pos.common.domain.repository.EmvListener
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.AmountUtils
import com.basepos.pos.common.utils.FileDownloadUtils
import com.basepos.pos.common.utils.ISOUtils
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.host.iso.data.local.ProcessedTransactionDao
import com.basepos.pos.host.iso.transaction.TransactionHandler
import com.basepos.pos.host.iso.transaction.TransactionResult
import com.basepos.pos.ui.R
import com.basepos.pos.ui.printer.PrintState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class TransactionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val emvListener: EmvListener,
    private val printerEngine: PrinterEngine,
    private val printerHelper: PrinterHelper,
    private val fileDownloadUtils: FileDownloadUtils,
    private val transactionDao: ProcessedTransactionDao,
    private val transactionHandler: TransactionHandler,
    private val sessionManager: SessionManager,
    private val terminalSettingsProvider: TerminalSettingsProvider,
) : ViewModel() {
    var emvResultState = MutableLiveData<EmvResult>(EmvResult.Idle)
        private set
    private var _transactionResultState: MutableStateFlow<TransactionResult> = transactionHandler.transactionResult
    val transactionResultState = _transactionResultState.asStateFlow()

    private val _printState = MutableLiveData<PrintState>(PrintState.Idle)
    val printState: LiveData<PrintState> = _printState

    private var merchantCopyPrinted = false
    private var transactionResponse: TransactionResponse? = null

    private var parentView: View? = null
    private var activity: Activity? = null

    fun attachView(activity: Activity, view: View) {
        this.activity = activity
        this.parentView = view
    }

    fun detachView() {
        activity = null
        parentView = null
    }

    companion object {
        private const val MIN_AMOUNT = 0.01
        private const val MIN_CASHBACK = 0.01
        private const val MIN_RRN_LENGTH = 12
        private const val MIN_STAN_LENGTH = 6
    }

    sealed class ValidationResult {
        data object Success : ValidationResult()
        data class Error(val message: String) : ValidationResult()
    }

    fun shouldDoKeyExchange(): Boolean = terminalSettingsProvider.isKeyExchangeRequired()

    fun processIntentSteps(paymentRequest: PaymentRequest) {
        when (val result = validatePaymentRequest(paymentRequest)) {
            is ValidationResult.Success -> selectAccountType(paymentRequest)
            is ValidationResult.Error -> _transactionResultState.update {
                TransactionResult.Error(
                    result.message
                )
            }
        }
    }

    private fun validatePaymentRequest(paymentRequest: PaymentRequest): ValidationResult {
        if (!TransactionType.entries.contains(paymentRequest.transType)) {
            return ValidationResult.Error("Transaction type (${paymentRequest.transType} not supported")
        }

        if (!checkTransactionTypeEnabled(paymentRequest.transType)) {
            return ValidationResult.Error("Transaction type (${paymentRequest.transType} not enabled")
        }

        return ValidationResult.Success
    }

    fun selectAccountType(paymentRequest: PaymentRequest) {
        _transactionResultState.update {
            TransactionResult.ShowAccountTypeDialog(paymentRequest)
        }
    }

    fun processIncomingIntentNextStep(paymentRequest: PaymentRequest) {
        when (val result = validateAmounts(paymentRequest)) {
            is ValidationResult.Success -> processValidatedTransaction(paymentRequest)
            is ValidationResult.Error -> _transactionResultState.update {
                TransactionResult.Error(
                    result.message
                )
            }
        }
    }

    private fun validateAmounts(paymentRequest: PaymentRequest): ValidationResult {
        val amount = paymentRequest.amount
        val cashbackAmount = paymentRequest.cashbackAmount

        // Follow-on txns send amount=0; original F4 is filled after RRN lookup.
        // Checking MIN_AMOUNT here aborts as soon as account type is selected.
        if (paymentRequest.transType == TransactionType.REVERSAL ||
            paymentRequest.transType == TransactionType.REFUND ||
            paymentRequest.transType == TransactionType.PREAUTHCOMPLETE
        ) {
            return ValidationResult.Success
        }

        if (amount < MIN_AMOUNT) {
            return ValidationResult.Error(context.getString(R.string.transaction_amount_cannot_be_less_than_0_01))
        }

        if (paymentRequest.transType == TransactionType.PURCHASEWITHCB) {
            if (cashbackAmount < MIN_CASHBACK) {
                return ValidationResult.Error(context.getString(R.string.cashback_amount_cannot_be_less_than_0_01))
            }
            if (cashbackAmount > amount) {
                return ValidationResult.Error(context.getString(R.string.cashback_amount_greater_than_transaction_amount))
            }
        }

        return ValidationResult.Success
    }

    private fun processValidatedTransaction(paymentRequest: PaymentRequest) {
        ensureTransactionReferences(paymentRequest)

        when (paymentRequest.transType) {
            TransactionType.REVERSAL,
            TransactionType.REFUND,
            TransactionType.PREAUTHCOMPLETE -> validateExistingTransaction(paymentRequest)

            else -> {
                startCardEMV(paymentRequest)
            }
        }
    }

    private fun ensureTransactionReferences(paymentRequest: PaymentRequest) {
        when (paymentRequest.transType) {
            TransactionType.REVERSAL,
            TransactionType.REFUND,
            TransactionType.PREAUTHCOMPLETE -> {
                if (!validateRrnAndStan(paymentRequest)) {
                    return
                }
                // Keep the original RRN for lookup. Do not invent a STAN here —
                // a random STAN OR-matches the wrong row, and reversal ISO F11
                // must be the original STAN from the stored purchase.
                return
            }

            else -> Unit
        }

        if (paymentRequest.stan.isNullOrEmpty()) {
            paymentRequest.stan = ISOUtils.getStan()
        }
        if (paymentRequest.rrn.isNullOrEmpty()) {
            paymentRequest.rrn = ISOUtils.generateRetrievalReferenceNumber(paymentRequest.stan!!)
        }
    }

    private fun validateRrnAndStan(paymentRequest: PaymentRequest): Boolean {
        val rrn = paymentRequest.rrn
        val stan = paymentRequest.stan

        // Check if both RRN and STAN are null or empty
        if (rrn.isNullOrEmpty() && stan.isNullOrEmpty()) {
            _transactionResultState.update {
                TransactionResult.Error(context.getString(R.string.rrn_stan_cannot_be_null))
            }
            return false
        }

        // Validate RRN length
        if (rrn != null && rrn.length < MIN_RRN_LENGTH) {
            _transactionResultState.update {
                TransactionResult.Error(context.getString(R.string.rrn_cannot_be_less_than_12))
            }
            return false
        }

        // Validate STAN length
        if (stan != null && stan.length < MIN_STAN_LENGTH) {
            _transactionResultState.update {
                TransactionResult.Error(context.getString(R.string.stan_cannot_be_less_than_six))
            }
            return false
        }

        return true
    }

    private fun validateExistingTransaction(paymentRequest: PaymentRequest) =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val transactionType = paymentRequest.transType

                val existingTransaction =
                    transactionDao.fetchValidTransactionByRrnOrStan(
                        rrn = paymentRequest.rrn,
                        stan = paymentRequest.stan
                    )

                if (existingTransaction == null) {
                    _transactionResultState.update {
                        TransactionResult.Error(context.getString(R.string.transaction_with_rrn_stan_not_found))
                    }
                    return@launch
                }

                if (existingTransaction.statusCode != "00") {
                    _transactionResultState.update {
                        TransactionResult.Error(context.getString(R.string.initial_transaction_is_not_approved))
                    }
                    return@launch
                }

                when (transactionType) {
                    TransactionType.REVERSAL -> {
                        if (existingTransaction.transactionState == TransactionState.REVERSED) {
                            _transactionResultState.update {
                                TransactionResult.Error(context.getString(R.string.transaction_already_reversed))
                            }
                            return@launch
                        }
                    }
                    TransactionType.PREAUTHCOMPLETE -> {
                        if (existingTransaction.transactionState == TransactionState.REVERSED) {
                            _transactionResultState.update {
                                TransactionResult.Error(context.getString(R.string.transaction_already_reversed))
                            }
                            return@launch
                        }

                        if (existingTransaction.transactionState == TransactionState.COMPLETED) {
                            _transactionResultState.update {
                                TransactionResult.Error(context.getString(R.string.transaction_already_completed))
                            }
                            return@launch
                        }

                        if (existingTransaction.transactionType != TransactionType.PREAUTH) {
                            _transactionResultState.update {
                                TransactionResult.Error(context.getString(R.string.you_cannot_do_completion_on_this_transaction))
                            }
                            return@launch
                        }
                    }

                    TransactionType.REFUND -> {
                        if (existingTransaction.transactionState == TransactionState.REFUNDED) {
                            _transactionResultState.update {
                                TransactionResult.Error(context.getString(R.string.transaction_already_refunded))
                            }
                            return@launch
                        }
                    }

                    else -> Unit
                }

                val cashbackAmount =
                    if (existingTransaction.transactionType == TransactionType.PURCHASEWITHCB) existingTransaction.cashbackAmount
                    else 0.00

                val amount =
                    when (transactionType) {
                        TransactionType.REVERSAL,
                        TransactionType.REFUND -> existingTransaction.amount

                        else -> paymentRequest.amount
                    }


                val totalAmount = AmountUtils.addCashbackToAmount(amount, cashbackAmount)

                if (transactionType == TransactionType.REFUND) {
                    // Allow optional partial refund only when caller sends a positive amount.
                    // NIBSS certification requires F4 to match the original purchase when full.
                    if (paymentRequest.amount > 0.0 && paymentRequest.amount > totalAmount) {
                        _transactionResultState.update {
                            TransactionResult.Error(
                                context.getString(R.string.refund_amount_cannot_be_greater_than_original_amount)
                            )
                        }
                        return@launch
                    }
                }

                // Always seed EMV / ISO F4 from the original amount unless a valid partial
                // refund amount was supplied (and already validated above).
                paymentRequest.amount = when {
                    transactionType == TransactionType.REFUND && paymentRequest.amount > 0.0 ->
                        paymentRequest.amount
                    else -> totalAmount
                }
                if (transactionType == TransactionType.REFUND) {
                    val freshStan = ISOUtils.getStan()!!
                    paymentRequest.stan = freshStan
                    paymentRequest.rrn = ISOUtils.generateRetrievalReferenceNumber(freshStan)
                } else {
                    paymentRequest.stan = existingTransaction.stan
                    paymentRequest.rrn = existingTransaction.rrn
                }
                startCardEMV(paymentRequest)
            } catch (e: Exception) {
                Timber.e(e)
                _transactionResultState.update {
                    TransactionResult.Error(
                        e.message ?: context.getString(R.string.an_error_occurred)
                    )
                }
            }
        }

    private fun startCardEMV(paymentRequest: PaymentRequest) {
        viewModelScope.launch {
            try {
                emvResultState.postValue(EmvResult.Idle)
                merchantCopyPrinted = false
                transactionResponse = null
                emvListener.startCardTransaction(activity, parentView, paymentRequest, ::updateEmvResult)
            } catch (exception: Exception) {
                exception.printStackTrace()
                emvResultState.postValue(
                    EmvResult.Error(
                        exception.message ?: context.getString(R.string.an_error_occurred)
                    )
                )
                cleanUp()
            }
        }
    }

    private fun updateEmvResult(emvResult: EmvResult) {
        emvResultState.postValue(emvResult)
    }

    fun doIsoTransaction(emvTransactionDetails: EmvTransactionDetails) = viewModelScope.launch(Dispatchers.IO) {
        transactionHandler.doIsoTransaction(emvTransactionDetails)
    }

    fun printReceipt(paymentResponse: TransactionResponse, receiptType: String) =
        viewModelScope.launch(Dispatchers.IO) {
            _printState.postValue(PrintState.Printing)
            // D60 integrated printer shares UART with POS — release is handled in DSpreadPrinterEngine.
            val receipt = createReceipt(paymentResponse, receiptType)
            handlePrinting(receipt, paymentResponse)
        }

    private fun createReceipt(paymentResponse: TransactionResponse, receiptType: String): Receipt {
        return Receipt(
            receipt = listOf(
                ReceiptFields(
                    logoPath = "",
                    stringFields = printerHelper.setupTransactionPrintFields(
                        receiptType,
                        paymentResponse
                    )
                )
            )
        )
    }

    private suspend fun handlePrinting(receipt: Receipt, paymentResponse: TransactionResponse) {
        printerEngine.printReceipt(receipt.receipt[0]).collectLatest { state ->
            when (state) {
                is PrinterState.Done -> handlePrintDone(paymentResponse)
                is PrinterState.Error -> handlePrintError(state.message, paymentResponse)
                is PrinterState.Printing -> Timber.d("Printing in progress")
            }
        }
    }

    private fun handlePrintDone(paymentResponse: TransactionResponse) {
        updateTransactionPrintStatus(paymentResponse.rrn, paymentResponse.stan)

        //Only print merchant copy if not already printed and
        //transaction type is not balance and the transaction is approved
        if (paymentResponse.transactionType == TransactionType.BALANCE) {
            _printState.postValue(PrintState.PrintDone(paymentResponse))
            return
        }

        if (merchantCopyPrinted || !paymentResponse.isApproved()) {
            _printState.postValue(PrintState.PrintDone(paymentResponse))
            return
        }

        _printState.postValue(PrintState.PrintMerchantCopy(paymentResponse))
    }

    private fun updateTransactionPrintStatus(rrn: String, stan: String, isPrinted: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            transactionDao.updateTransactionPrintStatus(rrn, stan, isPrinted)
        }
    }

    private fun handlePrintError(errorMessage: String, paymentResponse: TransactionResponse) {
        val type =
            if (merchantCopyPrinted) "***** MERCHANT COPY *****" else "***** CUSTOMER COPY *****"
        _printState.postValue(PrintState.PrintError(errorMessage, type, paymentResponse))
    }

    private fun checkTransactionTypeEnabled(transactionType: TransactionType): Boolean {
        return when (transactionType) {
            TransactionType.PURCHASE,
            TransactionType.BALANCE,
            TransactionType.REVERSAL,
            TransactionType.PURCHASEWITHCB,
            TransactionType.CASHADVANCE,
            TransactionType.REFUND,
            TransactionType.PREAUTH,
            TransactionType.PREAUTHCOMPLETE -> true
        }
    }

    fun setMerchantCopyPrinted(isPrinted: Boolean) {
        //We assume that the user has gone ahead to print the merchant copy
        merchantCopyPrinted = isPrinted
    }

    fun cleanUp() = viewModelScope.launch {
        emvListener.endTransactionSession()
    }

    fun resetTransactionState() {
        _transactionResultState.update { TransactionResult.Idle }
    }

    fun resetPrintState() {
        _printState.postValue(PrintState.Idle)
    }

    fun setOnlineTransactionResponse(transactionResponse: TransactionResponse) {
        this.transactionResponse = transactionResponse
    }

    fun doSecondGenAC(field55: String, isApproved: Boolean, authCode: String?) {
        emvListener.doSecondGenAc(field55, isApproved, authCode)
    }

    fun getTransactionResponse(): TransactionResponse? {
        return transactionResponse
    }
}