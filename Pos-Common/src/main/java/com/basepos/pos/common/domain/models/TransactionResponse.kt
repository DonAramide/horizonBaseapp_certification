package com.basepos.pos.common.domain.models

import android.os.Parcelable
import androidx.annotation.Keep
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.utils.Constants
import com.google.gson.annotations.SerializedName
import kotlinx.parcelize.Parcelize

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */
@Keep
@Parcelize
data class TransactionResponse(
    var aid: String? = null,
    var amount: String,
    var cashbackAmount: String? = null,

    @SerializedName("applabel")
    var cardScheme: String? = null,

    @SerializedName("authcode")
    var authCode: String? = null,

    var cardExpireDate: String? = null,
    var cardHolderName: String? = null,
    var datetime: String? = null,
    var maskedPan: String? = null,
    var message: String,
    var nuban: String? = null,
    var pinType: String? = null,
    var rrn: String,
    var stan: String,

    @SerializedName("statuscode")
    var statusCode: String,

    @SerializedName("terminalID")
    var terminalId: String,

    var transactionType: TransactionType? = null,
    var transactionId: String? = null,
    var merchantName: String? = null,
    var merchantId: String? = null,
    var merchantAddress: String? = null,
    var merchantCategoryCode: String? = null,
    var bankName: String? = null,
    var bankLogo: String? = null,
    var ptsp: String? = null,
    var ptspContact: String? = null,
    var footerMessage: String? = null,
    var deviceSerialNumber: String? = null,
    var baseAppVersion: String? = null,
    var currency: String? = null,
    var posEntryMode: String? = null
): Parcelable {
    fun isApproved(): Boolean = statusCode == Constants.ISO_SUCCESS
    fun isDeclined(): Boolean = statusCode != Constants.ISO_SUCCESS
    fun isTimeOut(): Boolean = message.lowercase().contains("timeout")
    fun isReversal(): Boolean =
        (transactionType == TransactionType.REVERSAL) && statusCode == Constants.ISO_SUCCESS

    fun calculateTotalAmount(): Double {
        val cashbackAmount = cashbackAmount
        return (amount.toDoubleOrNull() ?: 0.0) + (cashbackAmount?.toDoubleOrNull() ?: 0.0)
    }
}