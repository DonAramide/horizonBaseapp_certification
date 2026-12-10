package com.basepos.pos.host.iso.utils

import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.host.iso.domain.enums.ISOMessageType

object IsoMessageUtils {
    fun TransactionType.mtiResponse(): ISOMessageType {
        return when (this) {
            TransactionType.PURCHASE,
            TransactionType.PURCHASEWITHCB,
            TransactionType.CASHADVANCE,
            TransactionType.REFUND -> ISOMessageType._0200

            TransactionType.REVERSAL -> ISOMessageType._0430
            TransactionType.PREAUTH,
            TransactionType.BALANCE -> ISOMessageType._0110

            TransactionType.PREAUTHCOMPLETE -> ISOMessageType._0230
        }
    }

    fun originalDataElement(
        originalMessageType: String,
        originalSTAN: String,
        originalTransmissionDateTime: String,
        originalAcquirerInstitutionId: String,
        originalForwardingInstitutionId: String
    ): String {
        return StringBuilder()
            .append(originalMessageType)
            .append(originalSTAN)
            .append(originalTransmissionDateTime)
            .append(originalAcquirerInstitutionId.padStart(11, '0'))
            .append(originalForwardingInstitutionId.padStart(11, '0'))
            .toString()
    }

    fun additionalAmountElement(
        currencyCode: String,
        amount: String
    ): String {
        return StringBuilder()
            .append("00")
            .append("40")//Todo -> Investigate why this is 40
            .append(currencyCode)
            .append("D")
            .append(amount)
            .toString()
    }

    fun replacementAmountElement(
        amount: String
    ): String {
        return StringBuilder()
            .append(amount)
            .append("000000000000")
            .append("D00000000")
            .append("D00000000")
            .toString()
    }

    fun getProcessingCode(transactionType: TransactionType, accountType: String, reversalProcessingCode: String?): String? {
        return when (transactionType) {
            TransactionType.PURCHASE -> "00" + accountType + "00"
            TransactionType.PURCHASEWITHCB -> "09" + accountType + "00"
            TransactionType.BALANCE -> "31" + accountType + "00"
            TransactionType.REFUND -> "20" + accountType + "00"
            TransactionType.CASHADVANCE -> "01" + accountType + "00"
            TransactionType.PREAUTH -> "60" + accountType + "00"
            TransactionType.PREAUTHCOMPLETE -> "61" + accountType + "00"
            TransactionType.REVERSAL -> reversalProcessingCode
        }
    }
}