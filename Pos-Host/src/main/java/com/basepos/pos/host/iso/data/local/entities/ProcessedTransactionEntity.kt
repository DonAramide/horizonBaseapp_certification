package com.basepos.pos.host.iso.data.local.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.basepos.pos.common.domain.enums.AccountType
import com.basepos.pos.common.domain.enums.TransactionState
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.CardInfo
import com.basepos.pos.common.domain.models.TerminalInfo
import com.basepos.pos.common.domain.models.TransactionResponse
import com.basepos.pos.common.utils.UtilMethods

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */
@Entity(tableName = "processed_transaction")
data class ProcessedTransactionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Int? = null,
    val amount: Double,
    val cashbackAmount: Double = 0.00,
    val authCode: String? = null,
    val dateTime: String,
    val message: String,
    val rrn: String,
    val stan: String,
    val statusCode: String,
    val transactionType: TransactionType,
    val forwardingInstitutionId: String? = null,
    val transactionTime: String,
    val transactionDate: String,
    val transactionProcessCode: String,
    val createdDate: Long = System.currentTimeMillis(),
    var isValid: Boolean = true,
    var transportEchoData: String? = null,
    var managementData: String? = null,
    var cardInfo: CardInfo? = null,
    var terminalInfo: TerminalInfo? = null,
    val hostDateTime: String? = null,
    var transactionState: TransactionState = TransactionState.NORMAL,
    var isPrinted: Boolean = false,
)

fun ProcessedTransactionEntity.toTransactionResponse(): TransactionResponse {
    return TransactionResponse(
        aid = cardInfo?.aid ?: "N/A",
        amount = amount.toString(),
        cashbackAmount = cashbackAmount.toString(),
        cardScheme = cardInfo?.cardLabel ?: "N/A",
        authCode = authCode,
        cardExpireDate = cardInfo?.expiry ?: "N/A",
        cardHolderName = cardInfo?.cardHolderName ?: "N/A",
        datetime = dateTime,
        maskedPan = UtilMethods.maskCardPAN(cardInfo?.pan ?: ""),
        message = message,
        rrn = rrn,
        stan = stan,
        statusCode = statusCode,
        terminalId = terminalInfo?.terminalId ?: "N/A",
        transactionType = transactionType,
        currency = terminalInfo?.currencyCode ?: "NGN",
        bankLogo = terminalInfo?.receiptLogo
    )
}
