package com.basepos.pos.host.iso.transaction

import com.basepos.pos.common.domain.enums.HostRoute
import com.basepos.pos.common.domain.enums.PosEntryMode
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.CardInfo
import com.basepos.pos.common.domain.models.EmvTransactionDetails
import com.basepos.pos.common.domain.models.HostParameters
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.AmountUtils
import com.basepos.pos.common.utils.Constants
import com.basepos.pos.common.utils.ISOUtils
import com.basepos.pos.common.utils.PosGeoCoordinates
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.common.utils.cryptographyUtils.Sha256Utils
import com.basepos.pos.host.iso.data.local.entities.ProcessedTransactionEntity
import com.basepos.pos.host.iso.domain.enums.ISOMessageType
import com.basepos.pos.host.iso.domain.enums.ISOProcCode
import com.basepos.pos.host.iso.utils.IsoMessageUtils
import org.jpos.iso.ISODate
import org.jpos.iso.ISOException
import org.jpos.iso.ISOMsg
import org.jpos.iso.ISOUtil
import timber.log.Timber
import java.util.Date
import javax.inject.Inject

/**
 * @Author: ifechukwu.udorji
 * @Date: 6/3/2024
 */
class IsoMessageBuilder @Inject constructor(
    private val sessionManager: SessionManager,
    private val isoPackager: IsoPackager,
    private val terminalSettingsProvider: TerminalSettingsProvider,
) {
    private val date = Date()
    private val transactionDate = ISODate.getDate(date)
    private val transactionTime = ISODate.getTime(date)
    private val transactionDateTime = ISODate.getDateTime(date)

    fun buildKeyExchangeMessage(processingCode: ISOProcCode, terminalParameters: HostParameters): ISOMsg {
        val isoMsg = ISOMsg()
        isoMsg.packager = isoPackager
        isoMsg.mti = ISOMessageType._0800.value
        isoMsg.set(3, processingCode.value)
        isoMsg.set(7, transactionDateTime)
        isoMsg.set(11, ISOUtils.getStan())
        isoMsg.set(12, transactionTime)
        isoMsg.set(13, transactionDate)
        isoMsg.set(41, terminalParameters.terminalId)

        if (processingCode == ISOProcCode.TERM_PARAM_DOWNLOAD_ISO_PROC_CODE) {
            val tsk = terminalParameters.tsk
            if (tsk.isNullOrBlank()) {
                throw ISOException("TSK is required for parameter download")
            }
            isoMsg.set(62, "01008".plus(terminalParameters.terminalId))
            isoMsg.set(64, ISOUtil.hex2byte(Constants.SIXTY_FOUR_ZEROS))
            isoMsg.recalcBitMap()

            val prePack = isoMsg.pack()
            isoMsg.set(
                64,
                Sha256Utils.performSha256Hash(
                    ISOUtil.trim(prePack, prePack.size - 64),
                    ISOUtil.hex2byte(tsk)
                )
            )
        }

        return isoMsg
    }

    fun buildIsoMessage(
        emvTransactionDetails: EmvTransactionDetails,
        existingTransaction: ProcessedTransactionEntity?,
    ): ISOMsg {
        val terminalParameters = sessionManager.getHostParameters()
        val transactionType = emvTransactionDetails.transactionType

        val mti = when (transactionType) {
            TransactionType.PURCHASE,
            TransactionType.PURCHASEWITHCB,
            TransactionType.REFUND,
            TransactionType.CASHADVANCE -> ISOMessageType._0200.value

            TransactionType.PREAUTH,
            TransactionType.BALANCE -> ISOMessageType._0100.value

            TransactionType.PREAUTHCOMPLETE -> ISOMessageType._0220.value
            TransactionType.REVERSAL -> ISOMessageType._0420.value
        }
        val processingCode = IsoMessageUtils.getProcessingCode(
            transactionType,
            emvTransactionDetails.accountType?.code ?: "00",
            existingTransaction?.transactionProcessCode
        )
        // REFUND is a new 0200 — must use a fresh STAN/RRN. Reusing the purchase STAN/RRN
        // yields host RC 26 (duplicate). REVERSAL/PREAUTHCOMPLETE keep the original.
        val stan = when (transactionType) {
            TransactionType.PREAUTHCOMPLETE,
            TransactionType.REVERSAL -> existingTransaction?.stan
            else -> emvTransactionDetails.stan
        }
        val rrn = when (transactionType) {
            TransactionType.PREAUTHCOMPLETE,
            TransactionType.REVERSAL -> existingTransaction?.rrn
            else -> emvTransactionDetails.rrn
        }
        val transactionDateTime = when (transactionType) {
            TransactionType.REVERSAL -> existingTransaction?.hostDateTime
            else -> transactionDateTime
        }
        val transactionTime = when (transactionType) {
            TransactionType.REVERSAL -> existingTransaction?.transactionTime
            else -> transactionTime
        }
        val transactionDate = when (transactionType) {
            TransactionType.REVERSAL -> existingTransaction?.transactionDate
            else -> transactionDate
        }

        val cardInfo = emvTransactionDetails.cardInfo
        val terminalInfo = emvTransactionDetails.terminalInfo

        val isoMessageRequest = ISOMsg()
        isoMessageRequest.packager = isoPackager
        isoMessageRequest.mti = mti
        val pan = cardInfo?.pan?.filter { it.isDigit() }.orEmpty()
        if (pan.length !in 13..19) {
            throw ISOException("PAN is required for ISO transaction")
        }
        isoMessageRequest.set(2, pan)
        isoMessageRequest.set(3, processingCode)
        if (emvTransactionDetails.transactionType == TransactionType.BALANCE) {
            isoMessageRequest.set(4, "000000000000")
        } else {
            val field4Amount = when (emvTransactionDetails.transactionType) {
                // NIBSS / EMV: F4 and 9F02 are the total; F54 / 9F03 carry cashback only.
                TransactionType.PURCHASEWITHCB ->
                    AmountUtils.addCashbackToAmount(
                        emvTransactionDetails.amount,
                        emvTransactionDetails.cashbackAmount,
                    )
                else -> emvTransactionDetails.amount
            }
            isoMessageRequest.set(
                4, AmountUtils.toIsoAmount(
                    amount = field4Amount,
                    currencyCode = terminalInfo?.currencyCode ?: "566"
                )
            )
        }
        isoMessageRequest.set(7, transactionDateTime)
        isoMessageRequest.set(11, stan)
        isoMessageRequest.set(12, transactionTime)
        isoMessageRequest.set(13, transactionDate)
        resolveExpiryForIso(cardInfo)?.let { expiry ->
            isoMessageRequest.set(14, expiry)
        }
        isoMessageRequest.set(18, terminalInfo?.mcc)

        val posEntryMode = emvTransactionDetails.terminalInfo?.posEntryMode
        if ((posEntryMode == PosEntryMode.ICC || posEntryMode == PosEntryMode.CONTACTLESS_ICC) &&
            resolveExpiryForIso(cardInfo).isNullOrBlank()
        ) {
            throw ISOException("Card expiry is required for chip transactions")
        }
        isoMessageRequest.set(22, posEntryMode?.data)

        if (posEntryMode == PosEntryMode.ICC || posEntryMode == PosEntryMode.CONTACTLESS_ICC) {
            isoMessageRequest.set(
                23,
                ISOUtils.normalizePanSequenceForField23(cardInfo?.sequenceNumber),
            )
            isoMessageRequest.set(55, cardInfo?.iccData)
        }

        isoMessageRequest.set(25, terminalInfo?.posConditionCode)
        isoMessageRequest.set(26, terminalInfo?.posPinCaptureCode)
        isoMessageRequest.set(28, "D00000000")
        val hostRoute = terminalSettingsProvider.getSelectedRoute()
        val acquirerInstitutionId = when {
            hostRoute.isNibssFamily() -> Constants.DEFAULT_ACQUIRER_INSTITUTION_ID
            else -> ISOUtils.getAcquirerInstitutionIdFromPan(cardInfo?.pan)
                .takeIf { it.isNotBlank() }
                ?: cardInfo?.acquirerInstitutionId?.takeIf { it.isNotBlank() }
                ?: throw ISOException("Unable to resolve acquirer institution ID from PAN")
        }
        isoMessageRequest.set(32, acquirerInstitutionId)
        when {
            hostRoute.isNibssFamily() -> isoMessageRequest.set(33, Constants.DEFAULT_FORWARDING_INSTITUTION_ID)
            else -> terminalParameters?.forwardingInstitutionId?.takeIf { it.isNotBlank() }
                ?.let { isoMessageRequest.set(33, it) }
        }
        val rawTrack2 = cardInfo?.track2?.takeIf { ISOUtils.isUsableTrack2(it) }
        val track2 = resolveTrack2ForIso(cardInfo, hostRoute, posEntryMode)
        val track2ForPinGate = track2?.takeIf { ISOUtils.isUsableTrack2(it) } ?: rawTrack2
        val isChip = posEntryMode == PosEntryMode.ICC || posEntryMode == PosEntryMode.CONTACTLESS_ICC
        if (isChip) {
            if (track2.isNullOrBlank()) {
                throw ISOException("Track2 is required for chip transactions")
            }
            if (hostRoute.isNibssFamily() && ISOUtils.isMinimalTrack2(track2)) {
                Timber.w("Field 35 F-padded for NIBSS chip (minimal track2): %s", track2)
            }
            isoMessageRequest.set(35, track2)
        } else {
            track2?.let { isoMessageRequest.set(35, it) }
        }
        isoMessageRequest.set(37, rrn)
        cardInfo?.serviceCode?.takeIf { it.isNotBlank() }?.let { serviceCode ->
            when {
                posEntryMode == PosEntryMode.MAG -> isoMessageRequest.set(40, serviceCode)
                isChip && hostRoute.isNibssFamily() -> {
                    // Horizon GA app sends service code on chip (e.g. f40=221 for Verve online PIN).
                    isoMessageRequest.set(40, serviceCode)
                }
            }
        }
        isoMessageRequest.set(41, terminalInfo?.terminalId)
        isoMessageRequest.set(42, terminalInfo?.merchantId)
        isoMessageRequest.set(43, terminalInfo?.merchantNameAndLocation)
        isoMessageRequest.set(49, terminalInfo?.currencyCode)
        val pinBlockHex = cardInfo?.pinData?.takeIf { it.length == 16 }
        when {
            pinBlockHex == null -> Unit
            posEntryMode == PosEntryMode.MAG -> {
                // news60 reference: pass hex string — IFA_BINARY packager hex-decodes it.
                isoMessageRequest.set(52, pinBlockHex)
            }
            hostRoute.isNibssFamily() && isChip && cardInfo.isOnlinePin -> {
                // TID 2070AL30 (and mposaisino XPP reference): chip online PIN is in field 55
                // CVM (9F34=420300). Sending f52 on ICC causes NIBSS peer-disconnect even with
                // full f35. Horizon TID 204435SA sends f52 — different host terminal profile.
                Timber.d(
                    "Skipping field 52 for NIBSS chip online PIN (f35 present=%s cvm in field 55)",
                    if (track2ForPinGate != null) "yes" else "no",
                )
            }
            !cardInfo.pinData.isNullOrBlank() -> {
                Timber.d(
                    "Skipping field 52 for %s on %s (onlinePin=%s)",
                    posEntryMode,
                    hostRoute,
                    cardInfo.isOnlinePin,
                )
            }
        }

        when (transactionType) {
            TransactionType.PURCHASE, TransactionType.BALANCE, TransactionType.CASHADVANCE,
            TransactionType.PREAUTH -> Unit
            TransactionType.PURCHASEWITHCB -> {
                val currencyCode = terminalInfo?.currencyCode ?: "566"
                val field54 =
                    emvTransactionDetails.accountType?.code + "40" + currencyCode +
                            "D" + AmountUtils.toIsoAmount(emvTransactionDetails.cashbackAmount, currencyCode)

                isoMessageRequest.set(54, field54)
            }
            TransactionType.REFUND -> {
                isoMessageRequest.set(56, Constants.REASON_CUSTOMER_CANCELLATION)
            }
            TransactionType.REVERSAL -> {
                isoMessageRequest.set(3, "000000")
                isoMessageRequest.set(38, existingTransaction?.authCode)
                isoMessageRequest.set(56, Constants.REASON_TIMEOUT)
                // F90 acquirer/forwarding must match original ISO F32/F33 — never PAN BIN.
                isoMessageRequest.set(
                    90,
                    IsoMessageUtils.originalDataElement(
                        originalMessageType = ISOMessageType._0200.value,
                        originalSTAN = existingTransaction?.stan ?: "",
                        originalTransmissionDateTime = existingTransaction?.hostDateTime ?: "",
                        originalAcquirerInstitutionId = resolveOriginalAcquirerId(hostRoute, existingTransaction),
                        originalForwardingInstitutionId = resolveOriginalForwardingId(hostRoute, existingTransaction),
                    )
                )

                isoMessageRequest.set(95, IsoMessageUtils.replacementAmountElement(isoMessageRequest.getString(4)))
            }
            TransactionType.PREAUTHCOMPLETE -> {
                isoMessageRequest.set(40, cardInfo?.serviceCode)
                isoMessageRequest.set(
                    90,
                    IsoMessageUtils.originalDataElement(
                        // Pre-auth request was 0100 — F90 must mirror that MTI, not purchase 0200.
                        originalMessageType = ISOMessageType._0100.value,
                        originalSTAN = existingTransaction?.stan ?: "",
                        originalTransmissionDateTime = existingTransaction?.hostDateTime ?: "",
                        originalAcquirerInstitutionId = resolveOriginalAcquirerId(hostRoute, existingTransaction),
                        originalForwardingInstitutionId = resolveOriginalForwardingId(hostRoute, existingTransaction),
                    )
                )
            }
        }

        val field59Serial = terminalInfo?.terminalSerialNumber?.takeIf { it.isNotBlank() } ?: "N/A"
        isoMessageRequest.set(59, "${terminalInfo?.terminalId}-$field59Serial-$rrn")

        if (posEntryMode == PosEntryMode.CONTACTLESS_ICC) {
            isoMessageRequest.set(
                123,
                when {
                    hostRoute.isNibssFamily() -> Constants.POS_DATA_CODE_NIBSS_CONTACTLESS_ICC
                    else -> Constants.POS_DATA_CODE_CONTACTLESS_ICC
                }
            )
        } else {
            isoMessageRequest.set(
                123,
                when {
                    hostRoute.isNibssFamily() -> Constants.POS_DATA_CODE_NIBSS
                    else -> Constants.POS_DATA_CODE
                }
            )
        }

        applyGeoTag(isoMessageRequest, hostRoute)

        isoMessageRequest.set(128, ISOUtil.hex2byte(Constants.SIXTY_FOUR_ZEROS))
        isoMessageRequest.recalcBitMap()

        val tsk = terminalParameters?.tsk?.takeIf { it.isNotBlank() }
            ?: throw ISOException("TSK is missing. Run key exchange before transacting.")
        val prePack = isoMessageRequest.pack()
        isoMessageRequest.set(
            128,
            Sha256Utils.performSha256Hash(
                ISOUtil.trim(prePack, prePack.size - 64),
                ISOUtil.hex2byte(tsk)
            )
        )
        Timber.d(
            "ISO %s route=%s f14=%s f32=%s f35=%s f52=%s f59=%s f120=%s f123=%s",
            mti,
            hostRoute,
            isoMessageRequest.getString(14),
            isoMessageRequest.getString(32),
            isoMessageRequest.getString(35),
            if (isoMessageRequest.hasField(52)) "present" else "absent",
            isoMessageRequest.getString(59),
            isoMessageRequest.getString(120),
            isoMessageRequest.getString(123),
        )
        return isoMessageRequest
    }

    private fun applyGeoTag(isoMessageRequest: ISOMsg, hostRoute: HostRoute) {
        if (!hostRoute.isNibssFamily()) return
        val latitude = sessionManager.getLatitude()?.toDoubleOrNull()
        val longitude = sessionManager.getLongitude()?.toDoubleOrNull()
        if (latitude == null || longitude == null) {
            Timber.w("Field 120 omitted: GPS coordinates not available")
            return
        }
        isoMessageRequest.set(120, PosGeoCoordinates.toField120(latitude, longitude))
        Timber.d("ISO field 120=%s", isoMessageRequest.getString(120))
    }

    private fun resolveExpiryForIso(cardInfo: CardInfo?): String? {
        return ISOUtils.normalizeExpiryForIso(cardInfo?.expiry)
            ?: cardInfo?.track2
                ?.let { ISOUtils.getCardExpiryDateFromTrack2Data(it) }
                ?.takeIf { it.length == 4 }
    }

    private fun resolveTrack2ForIso(
        cardInfo: CardInfo?,
        hostRoute: HostRoute,
        posEntryMode: PosEntryMode?,
    ): String? {
        val fromCard = cardInfo?.track2?.takeIf { ISOUtils.isUsableTrack2(it) }
        val isChip = posEntryMode == PosEntryMode.ICC || posEntryMode == PosEntryMode.CONTACTLESS_ICC
        return when {
            hostRoute == HostRoute.XPP -> ISOUtils.formatTrack2ForXpp(fromCard)
                ?: ISOUtils.buildTrack2FromCardDataForXpp(
                    cardInfo?.pan,
                    resolveExpiryForIso(cardInfo),
                    cardInfo?.serviceCode,
                )
            hostRoute.isNibssFamily() -> when {
                isChip -> {
                    val merged = ISOUtils.formatTrack2ForXpp(fromCard)
                        ?: ISOUtils.buildTrack2FromCardDataForXpp(
                            cardInfo?.pan,
                            resolveExpiryForIso(cardInfo),
                            cardInfo?.serviceCode,
                        )
                    when {
                        merged == null -> null
                        ISOUtils.isMinimalTrack2(merged) -> ISOUtils.normalizeTrack2ForIso(merged)
                        else -> merged
                    }
                }
                else -> ISOUtils.normalizeTrack2ForIso(fromCard)
                    ?: ISOUtils.buildTrack2FromCardData(
                        cardInfo?.pan,
                        resolveExpiryForIso(cardInfo),
                        cardInfo?.serviceCode,
                    )
            }
            else -> ISOUtils.normalizeTrack2ForIso(fromCard)
        }
    }

    /** Original F32 for F90 — NIBSS uses GA/NIBSS institution ID, never PAN BIN. */
    private fun resolveOriginalAcquirerId(
        hostRoute: HostRoute,
        existingTransaction: ProcessedTransactionEntity?,
    ): String {
        return when {
            hostRoute.isNibssFamily() -> Constants.DEFAULT_ACQUIRER_INSTITUTION_ID
            else -> existingTransaction?.cardInfo?.acquirerInstitutionId
                ?.takeIf { it.isNotBlank() }
                ?: Constants.DEFAULT_ACQUIRER_INSTITUTION_ID
        }
    }

    /** Original F33 for F90 — prefer stored response F33, else NIBSS default. */
    private fun resolveOriginalForwardingId(
        hostRoute: HostRoute,
        existingTransaction: ProcessedTransactionEntity?,
    ): String {
        existingTransaction?.forwardingInstitutionId?.takeIf { it.isNotBlank() }?.let { return it }
        return Constants.DEFAULT_FORWARDING_INSTITUTION_ID
    }
}