package com.basepos.pos.k11

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.view.View
import com.basepos.pos.common.domain.enums.PosEntryMode
import com.basepos.pos.common.domain.enums.TerminalCapability
import com.basepos.pos.common.domain.enums.TerminalType
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.CardInfo
import com.basepos.pos.common.domain.models.CardSlotType
import com.basepos.pos.common.domain.models.EmvResult
import com.basepos.pos.common.domain.models.EmvTransactionDetails
import com.basepos.pos.common.domain.models.PaymentRequest
import com.basepos.pos.common.domain.models.TerminalInfo
import com.basepos.pos.common.domain.repository.EmvListener
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.AmountUtils
import com.basepos.pos.common.utils.HexUtils
import com.basepos.pos.common.utils.ISOUtils
import com.basepos.pos.k11.device.HorizonDevice
import com.basepos.pos.k11.emv.AidsUtil
import com.horizonpay.smartpossdk.aidl.cardreader.IAidlCardReader
import com.horizonpay.smartpossdk.aidl.emv.AidlCheckCardListener
import com.horizonpay.smartpossdk.aidl.emv.AidlEmvStartListener
import com.horizonpay.smartpossdk.aidl.emv.CandidateAID
import com.horizonpay.smartpossdk.aidl.emv.EmvFinalSelectData
import com.horizonpay.smartpossdk.aidl.emv.EmvTermConfig
import com.horizonpay.smartpossdk.aidl.emv.EmvTransData
import com.horizonpay.smartpossdk.aidl.emv.EmvTransOutputData
import com.horizonpay.smartpossdk.aidl.emv.IAidlEmvL2
import com.horizonpay.smartpossdk.aidl.magcard.TrackData
import com.horizonpay.smartpossdk.aidl.pinpad.AidlPinPadInputListener
import com.horizonpay.smartpossdk.data.EmvConstant
import com.horizonpay.smartpossdk.data.PinpadConst
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.math.roundToLong

/**
 * Horizon K11 EMV, card, and PIN implementation of the certification [EmvListener].
 * Online authorization stays in Pos-Host. This class only collects card data and
 * completes the second generate AC after the host responds.
 */
class K11EmvListener(
    private val sessionManager: SessionManager,
    private val dispatcher: CoroutineDispatcher,
    private val device: HorizonDevice,
) : EmvListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var emvResult: (EmvResult) -> Unit = {}
    private var details = EmvTransactionDetails()
    private var activity: Activity? = null
    private var aidsLoaded = false
    private var magOnly = false
    private var onlineRequested = false
    private var hostApproved = false
    private var pinBlock: String? = null
    private var amountMinor: Long = 0
    private var otherAmountMinor: Long = 0

    override suspend fun initSdk(): Boolean = withContext(dispatcher) {
        try {
            if (!device.awaitConnected()) {
                Timber.e("Horizon device service did not connect")
                return@withContext false
            }
            val serial = device.sys().sn?.trim().orEmpty()
            if (serial.isNotBlank() && serial != "N/A") {
                sessionManager.saveTerminalSerialNo(serial)
                Timber.d("Terminal serial %s", serial)
            }
            loadAidsAndCapks()
            true
        } catch (e: Exception) {
            Timber.e(e, "Horizon SDK init failed")
            false
        }
    }

    override suspend fun startCardTransaction(
        context: Activity?,
        parent: View?,
        paymentRequest: PaymentRequest,
        callback: (EmvResult) -> Unit,
    ) = withContext(dispatcher) {
        emvResult = callback
        activity = context
        magOnly = false
        onlineRequested = false
        hostApproved = false
        pinBlock = null
        prepareAmounts(paymentRequest)
        details = buildBaseDetails(paymentRequest)

        if (context == null) {
            emit(EmvResult.Error("Context is null"))
            return@withContext
        }
        if (!device.awaitConnected()) {
            emit(EmvResult.Error("POS device not connected"))
            return@withContext
        }
        try {
            device.emv().stopEmvProcess()
        } catch (e: Exception) {
            Timber.w(e, "stopEmvProcess before trade")
        }
        emit(EmvResult.Loading("Insert, tap, or swipe card"))
        try {
            device.cardReader().searchCard(true, true, true, CARD_SEARCH_TIMEOUT_SEC, checkCardListener)
        } catch (e: Exception) {
            Timber.e(e, "searchCard failed")
            emit(EmvResult.Error(e.message ?: "Card reader failed"))
        }
    }

    override suspend fun injectPinpadKeys(): Boolean = withContext(dispatcher) {
        val params = sessionManager.getHostParameters()
        val tmk = params?.tmk?.trim().orEmpty()
        val tmkKcv = params?.tmkKCV?.trim().orEmpty()
        val encTpk = params?.encryptedTpk?.trim().orEmpty()
        val tpkKcv = params?.tpkKCV?.trim().orEmpty()
        if (tmk.isBlank() || tmkKcv.isBlank() || encTpk.isBlank() || tpkKcv.isBlank()) {
            Timber.e("TMK or TPK missing for pin injection")
            return@withContext false
        }
        if (!device.awaitConnected()) {
            Timber.e("POS device not connected for pin injection")
            return@withContext false
        }
        try {
            val pinpad = device.pinpad()
            pinpad.setKeyAlgorithm(PinpadConst.KeyAlgorithm.DES)
            val tmkBytes = HexUtils.hexStringToByte(tmk.take(32)) ?: return@withContext false
            val tmkKcvBytes = HexUtils.hexStringToByte(tmkKcv.take(6)) ?: return@withContext false
            if (!pinpad.injectClearTMK(KEY_INDEX, tmkBytes, tmkKcvBytes)) {
                Timber.e("injectClearTMK failed: %s", pinpad.getErrorDescription(pinpad.lastError))
                return@withContext false
            }
            val tpkBytes = HexUtils.hexStringToByte(encTpk.take(32)) ?: return@withContext false
            val tpkKcvBytes = HexUtils.hexStringToByte(tpkKcv.take(6)) ?: return@withContext false
            if (!pinpad.injectWorkKey(KEY_INDEX, PinpadConst.WKeyType.WKEY_PIK, tpkBytes, tpkKcvBytes)) {
                Timber.e("inject PIN key failed: %s", pinpad.getErrorDescription(pinpad.lastError))
                return@withContext false
            }
            val encTsk = params?.encryptedTsk?.trim().takeUnless { it.isNullOrBlank() } ?: encTpk
            val tskKcv = params?.tskKCV?.trim().takeUnless { it.isNullOrBlank() } ?: tpkKcv
            val tskBytes = HexUtils.hexStringToByte(encTsk.take(32))
            val tskKcvBytes = HexUtils.hexStringToByte(tskKcv.take(6))
            if (tskBytes != null && tskKcvBytes != null) {
                pinpad.injectWorkKey(KEY_INDEX, PinpadConst.WKeyType.WKEY_MAK, tskBytes, tskKcvBytes)
                pinpad.injectWorkKey(KEY_INDEX, PinpadConst.WKeyType.WKEY_TDK, tskBytes, tskKcvBytes)
            }
            Timber.d("Horizon pinpad keys injected")
            true
        } catch (e: Exception) {
            Timber.e(e, "Pin injection failed")
            false
        }
    }

    override suspend fun endTransactionSession() {
        withContext(dispatcher) {
            magOnly = false
            onlineRequested = false
            hostApproved = false
            stopCardAndEmv()
            Timber.d("Transaction session ended")
        }
    }

    override suspend fun closeSdk() {
        withContext(dispatcher) {
            stopCardAndEmv()
        }
    }

    override fun doSecondGenAc(rsp55: String, approved: Boolean, authCode: String?) {
        Timber.d("generateSecondAC approved=%s field55Len=%s auth=%s", approved, rsp55.length, authCode)
        hostApproved = approved
        if (magOnly) {
            emit(if (approved) EmvResult.CardApprove else EmvResult.CardDecline)
            return
        }
        try {
            val responseCode = if (approved) "00" else "05"
            device.emv().requestOnlineResp(responseCode, rsp55.takeIf { it.isNotBlank() })
        } catch (e: Exception) {
            Timber.e(e, "requestOnlineResp failed")
            emit(EmvResult.Error(e.message ?: "Second generate AC failed"))
        }
    }

    private fun prepareAmounts(paymentRequest: PaymentRequest) {
        val authorized = if (paymentRequest.transType == TransactionType.PURCHASEWITHCB) {
            AmountUtils.addCashbackToAmount(paymentRequest.amount, paymentRequest.cashbackAmount)
        } else {
            paymentRequest.amount
        }
        amountMinor = (authorized * 100).roundToLong()
        otherAmountMinor = (paymentRequest.cashbackAmount * 100).roundToLong()
    }

    private fun buildBaseDetails(paymentRequest: PaymentRequest): EmvTransactionDetails {
        val host = sessionManager.getHostParameters()
        val tms = sessionManager.getTmsParameter()
        val connectionSettings = sessionManager.getTerminalConnectionSettings()
        val terminalId = connectionSettings?.terminalId?.takeIf { it.isNotBlank() } ?: host?.terminalId
        val currencyCode = host?.currencyCode?.takeIf { it.isNotBlank() } ?: "566"
        val merchantId = host?.merchantId?.takeIf { it.isNotBlank() } ?: tms?.merchantID
        val merchantLocation = host?.merchantName?.takeIf { it.isNotBlank() }
            ?: tms?.location?.takeIf { it.isNotBlank() }
            ?: tms?.merchantName
        return EmvTransactionDetails(
            amount = paymentRequest.amount,
            cashbackAmount = paymentRequest.cashbackAmount,
            transactionType = paymentRequest.transType,
            accountType = paymentRequest.accountType,
            rrn = paymentRequest.rrn,
            stan = paymentRequest.stan,
            terminalInfo = TerminalInfo(
                countryCode = currencyCode,
                currencyCode = currencyCode,
                mcc = host?.mcc,
                merchantId = merchantId,
                merchantNameAndLocation = merchantLocation,
                posConditionCode = "00",
                posPinCaptureCode = "12",
                terminalCapability = TerminalCapability.TERMINAL_CAPABILITY_CVM.value,
                additionalTerminalCapabilities = TerminalCapability.ADDITIONAL_TERMINAL_CAPABILITY.value,
                terminalId = terminalId,
                terminalSerialNumber = sessionManager.getTerminalSerialNo(),
                terminalType = TerminalType.ATTENDED_ONLINE_ONLY.code,
                receiptLogo = paymentRequest.receiptLogo,
            ),
        )
    }

    private fun applyTerminalConfig() {
        val host = sessionManager.getHostParameters()
        val tms = sessionManager.getTmsParameter()
        val terminalId = (details.terminalInfo?.terminalId ?: "00000000").padEnd(8, ' ').take(8)
        val merchantId = (details.terminalInfo?.merchantId ?: "000000000000000").padEnd(15, ' ').take(15)
        val merchantName = (details.terminalInfo?.merchantNameAndLocation ?: tms?.merchantName ?: "MERCHANT")
            .take(40)
        val currency = (host?.currencyCode?.takeIf { it.isNotBlank() } ?: "566").padStart(4, '0').takeLast(4)
        val config = EmvTermConfig()
        config.merchId = merchantId
        config.termId = terminalId
        config.merchName = merchantName
        config.capability = TerminalCapability.TERMINAL_CAPABILITY_CVM.value
        config.extCapability = "E000F0A001"
        config.termType = 0x22
        config.countryCode = currency
        config.transCurrCode = currency
        config.transCurrExp = 2
        config.merchCateCode = (host?.mcc ?: "0000").padStart(4, '0').takeLast(4)
        device.emv().termConfig = config
    }

    private fun loadAidsAndCapks() {
        if (aidsLoaded) return
        val emv = device.emv()
        val aids = AidsUtil.getAllAids()
        val capks = AidsUtil.getAllCapks()
        emv.deleteAllAids()
        emv.deleteAllCapks()
        val aidsOk = emv.addAids(aids)
        val capksOk = emv.addCapks(capks)
        aidsLoaded = aidsOk && capksOk
        Timber.d("AID/CAPK load aids=%s (%s) capks=%s (%s)", aidsOk, aids?.size, capksOk, capks?.size)
    }

    private fun startEmv(slot: CardSlotType) {
        magOnly = false
        details = details.copy(
            terminalInfo = details.terminalInfo?.copy(
                posEntryMode = if (slot == CardSlotType.RF) PosEntryMode.CONTACTLESS_ICC else PosEntryMode.ICC
            ),
            cardInfo = (details.cardInfo ?: CardInfo()).copy(
                cardSlotType = slot,
            ),
        )
        applyTerminalConfig()
        applyContactlessConfig()
        val transData = EmvTransData()
        transData.amount = amountMinor
        transData.otherAmount = if (details.transactionType == TransactionType.PURCHASEWITHCB) otherAmountMinor else 0
        transData.isForceOnline = true
        transData.emvFlowType = EmvConstant.EmvTransFlow.FULL
        transData.transType = details.transactionType.code.toByte()
        transData.transTime = "60000"
        Timber.d("startEmvProcess amount=%s other=%s type=%s", amountMinor, transData.otherAmount, details.transactionType)
        device.emv().startEmvProcess(transData, emvStartListener)
    }

    private fun applyContactlessConfig() {
        try {
            val config = Bundle()
            config.putInt(EmvConstant.EmvTransDataConstants.KERNEL_MODE, 0x01)
            config.putByte(EmvConstant.EmvTransDataConstants.TRANS_TYPE, details.transactionType.code.toByte())
            config.putStringArrayList(
                EmvConstant.EmvTerminalConstraints.CONFIG,
                arrayListOf("DF81180170", "DF81190118", "DF811B0130"),
            )
            device.emv().setTransDataConfigExt(config)
        } catch (e: Exception) {
            Timber.w(e, "setTransDataConfigExt failed")
        }
    }

    private val checkCardListener = object : AidlCheckCardListener.Stub() {
        override fun onFindMagCard(data: TrackData) {
            Timber.d("Mag card found")
            stopSearch()
            publishMagstripe(data)
        }

        override fun onSwipeCardFail() {
            emit(EmvResult.Error("Card swipe failed"))
        }

        override fun onFindICCard() {
            Timber.d("ICC found")
            stopSearch()
            emit(EmvResult.Loading("Reading chip"))
            try {
                startEmv(CardSlotType.ICC)
            } catch (e: Exception) {
                Timber.e(e, "startEmv ICC failed")
                emit(EmvResult.Error(e.message ?: "Chip read failed"))
            }
        }

        override fun onFindRFCard(ctlsCardType: Int) {
            Timber.d("Contactless card found type=%s", ctlsCardType)
            stopSearch()
            emit(EmvResult.Loading("Reading contactless card"))
            try {
                startEmv(CardSlotType.RF)
            } catch (e: Exception) {
                Timber.e(e, "startEmv RF failed")
                emit(EmvResult.Error(e.message ?: "Contactless read failed"))
            }
        }

        override fun onTimeout() {
            emit(EmvResult.Error("Card read timed out"))
        }

        override fun onCancelled() {
            emit(EmvResult.Error("Card read cancelled"))
        }

        override fun onError(errCode: Int) {
            emit(EmvResult.Error("Card reader error $errCode"))
        }
    }

    private val emvStartListener = object : AidlEmvStartListener.Stub() {
        override fun onRequestAmount() {
            device.emv().requestAmountResp(amountMinor.toString())
        }

        override fun onRequestAidSelect(times: Int, aids: MutableList<CandidateAID>?) {
            val list = aids.orEmpty()
            Timber.d("AID select count=%s try=%s", list.size, times)
            if (list.isEmpty()) {
                device.emv().requestAidSelectResp(0)
                return
            }
            val host = activity
            if (host == null || list.size == 1) {
                device.emv().requestAidSelectResp(0)
                return
            }
            val labels = list.map { it.appLabel?.takeIf { label -> label.isNotBlank() } ?: it.aid ?: "Application" }
            mainHandler.post {
                if (host.isFinishing) {
                    device.emv().requestAidSelectResp(0)
                    return@post
                }
                AlertDialog.Builder(host)
                    .setTitle("Select EMV App")
                    .setItems(labels.toTypedArray()) { _, index ->
                        try {
                            device.emv().requestAidSelectResp(index)
                        } catch (e: Exception) {
                            emit(EmvResult.Error(e.message ?: "Application selection failed"))
                        }
                    }
                    .setOnCancelListener {
                        try {
                            device.emv().stopEmvProcess()
                        } catch (e: Exception) {
                            Timber.w(e, "cancel AID select")
                        }
                        emit(EmvResult.Error("Application selection cancelled"))
                    }
                    .show()
            }
        }

        override fun onFinalSelectAid(emvFinalSelectData: EmvFinalSelectData?) {
            val aid = emvFinalSelectData?.aid.orEmpty()
            Timber.d("Final AID %s", aid)
            device.emv().requestFinalSelectAidResp(aid)
        }

        override fun onConfirmCardNo(cardNo: String?) {
            Timber.d("Confirm PAN present=%s", !cardNo.isNullOrBlank())
            device.emv().confirmCardNoResp(true)
        }

        override fun onRequestPin(isOnlinePin: Boolean, leftTimes: Int) {
            val pan = readPan(device.emv())
            Timber.d("PIN request online=%s left=%s", isOnlinePin, leftTimes)
            emit(EmvResult.OnPinInputRequired(isOnlinePin, leftTimes))
            if (isOnlinePin) {
                inputOnlinePin(pan, respondToKernel = true)
            } else {
                inputOfflinePin(leftTimes)
            }
        }

        override fun onResquestOfflinePinDisp(result: Int) {
            Timber.d("Offline PIN display result=%s", result)
        }

        override fun onRequestOnline(emvTransOutputData: EmvTransOutputData?) {
            Timber.d("EMV online request acType=%s", emvTransOutputData?.acType)
            publishChipOnline()
        }

        override fun onFinish(emvResultCode: Int, emvTransOutputData: EmvTransOutputData?) {
            Timber.d("EMV finish code=%s acType=%s", emvResultCode, emvTransOutputData?.acType)
            when (emvResultCode) {
                EmvConstant.EmvTransResultCode.SUCCESS -> {
                    when (emvTransOutputData?.acType) {
                        EmvConstant.EmvACType.TC -> emit(EmvResult.CardApprove)
                        EmvConstant.EmvACType.AAC -> emit(EmvResult.CardDecline)
                        else -> emit(if (hostApproved) EmvResult.CardApprove else EmvResult.CardDecline)
                    }
                }
                EmvConstant.EmvTransResultCode.EMV_RESULT_NOAPP -> startMagFallback()
                EmvConstant.EmvTransResultCode.EMV_RESULT_STOP -> emit(EmvResult.Error("Transaction cancelled"))
                else -> {
                    if (onlineRequested) {
                        emit(EmvResult.CardDecline)
                    } else {
                        emit(EmvResult.Error("EMV failed ($emvResultCode)"))
                    }
                }
            }
        }

        override fun onError(errCode: Int) {
            Timber.e("EMV error %s", errCode)
            if (onlineRequested) {
                emit(EmvResult.CardDecline)
            } else {
                emit(EmvResult.Error("EMV error $errCode"))
            }
        }
    }

    private fun startMagFallback() {
        Timber.d("No chip application — swipe fallback")
        emit(EmvResult.Loading("Swipe card"))
        try {
            device.cardReader().searchCard(true, false, false, CARD_SEARCH_TIMEOUT_SEC, object : AidlCheckCardListener.Stub() {
                override fun onFindMagCard(data: TrackData) {
                    stopSearch()
                    publishMagstripe(data)
                }

                override fun onSwipeCardFail() {
                    emit(EmvResult.Error("Card swipe failed"))
                }

                override fun onFindICCard() = Unit
                override fun onFindRFCard(ctlsCardType: Int) = Unit
                override fun onTimeout() {
                    emit(EmvResult.Error("Card read timed out"))
                }

                override fun onCancelled() {
                    emit(EmvResult.Error("Card read cancelled"))
                }

                override fun onError(errCode: Int) {
                    emit(EmvResult.Error("Card reader error $errCode"))
                }
            })
        } catch (e: Exception) {
            emit(EmvResult.Error(e.message ?: "Swipe fallback failed"))
        }
    }

    private fun publishMagstripe(data: TrackData) {
        magOnly = true
        val track2 = ISOUtils.formatTrack2ForXpp(data.track2Data)
            ?: ISOUtils.buildTrack2FromCardDataForXpp(data.cardNo, data.expiryDate, data.serviceCode)
        val pan = data.cardNo?.filter { it.isDigit() }.orEmpty().ifBlank {
            track2?.let { ISOUtils.getCardPanFromTrack2Data(it) }.orEmpty()
        }
        val expiry = ISOUtils.normalizeExpiryForIso(
            track2?.let { ISOUtils.getCardExpiryDateFromTrack2Data(it) } ?: data.expiryDate
        )
        val service = data.serviceCode?.filter { it.isDigit() }?.takeLast(3)?.takeIf { it.length == 3 }
            ?: track2?.let { ISOUtils.getServiceCodeFromTrack2Data(it) }
        details = details.copy(
            terminalInfo = details.terminalInfo?.copy(posEntryMode = PosEntryMode.MAG),
            cardInfo = CardInfo(
                cardHolderName = data.cardholderName,
                cardSlotType = CardSlotType.SWIPE,
                expiry = expiry,
                pan = pan,
                serviceCode = service,
                track2 = track2,
                acquirerInstitutionId = acquirerId(track2, pan),
            ),
        )
        emit(EmvResult.OnPinInputRequired(isOnlinePin = true, offlinePinTrialCount = 0))
        inputOnlinePin(pan, respondToKernel = false)
    }

    private fun publishChipOnline() {
        val emv = device.emv()
        val track2Raw = firstTag(emv, "57", "9F6B")
        val track2 = ISOUtils.formatTrack2ForXpp(track2Raw?.trimEnd('F', 'f'))
        val pan = readPan(emv).ifBlank { track2?.let { ISOUtils.getCardPanFromTrack2Data(it) }.orEmpty() }
        val expiry = ISOUtils.normalizeExpiryForIso(
            track2?.let { ISOUtils.getCardExpiryDateFromTrack2Data(it) }
                ?: firstTag(emv, "5F24")
        )
        val service = firstTag(emv, "5F30")?.takeLast(3)?.takeIf { it.length == 3 && it.all { c -> c.isDigit() } }
            ?: track2?.let { ISOUtils.getServiceCodeFromTrack2Data(it) }?.takeIf { it.isNotBlank() }
        val aid = firstTag(emv, "4F", "84", "9F06")
        val label = hexToText(firstTag(emv, "50", "9F12"))
        val holder = hexToText(firstTag(emv, "5F20"))
        val sequence = firstTag(emv, "5F34")
        val resolvedPin = pinBlock?.takeIf { it.length == 16 }
        val entry = details.terminalInfo?.posEntryMode
            ?: if (details.cardInfo?.cardSlotType == CardSlotType.RF) PosEntryMode.CONTACTLESS_ICC else PosEntryMode.ICC
        details = details.copy(
            appCryptogram = firstTag(emv, "9F26"),
            cryptogramInformationData = firstTag(emv, "9F27")?.toIntOrNull(16)?.toByte() ?: 0,
            issuerApplicationData = firstTag(emv, "9F10"),
            unpredictableNumber = firstTag(emv, "9F37"),
            appTransactionCounter = firstTag(emv, "9F36"),
            terminalVerificationResults = firstTag(emv, "95"),
            applicationInterchangeProfile = firstTag(emv, "82"),
            cvmResult = firstTag(emv, "9F34"),
            dedicatedFileName = firstTag(emv, "84"),
            terminalInfo = details.terminalInfo?.copy(posEntryMode = entry),
            cardInfo = (details.cardInfo ?: CardInfo()).copy(
                aid = aid,
                cardLabel = label,
                cardHolderName = holder,
                cardSlotType = if (entry == PosEntryMode.CONTACTLESS_ICC) CardSlotType.RF else CardSlotType.ICC,
                expiry = expiry,
                iccData = readIccData(emv, aid),
                isOnlinePin = !resolvedPin.isNullOrBlank(),
                pan = pan,
                pinData = resolvedPin,
                sequenceNumber = sequence,
                track2 = track2,
                serviceCode = service,
                acquirerInstitutionId = acquirerId(track2, pan),
            ),
        )
        onlineRequested = true
        Timber.d(
            "Chip online panLen=%s track2=%s iccLen=%s pin=%s entry=%s",
            pan.length,
            track2?.length ?: 0,
            details.cardInfo?.iccData?.length ?: 0,
            if (resolvedPin.isNullOrBlank()) "absent" else "present",
            entry,
        )
        emit(EmvResult.OnRequestOnline(details))
    }

    private fun inputOnlinePin(pan: String, respondToKernel: Boolean) {
        val bundle = pinpadUi(online = true)
        try {
            device.pinpad().inputOnlinePin(
                bundle,
                intArrayOf(4, 6),
                PIN_TIMEOUT_SEC,
                pan,
                KEY_INDEX,
                PinpadConst.PinAlgorithmMode.ISO9564FMT1,
                object : AidlPinPadInputListener.Stub() {
                    override fun onConfirm(data: ByteArray?, noPin: Boolean, ksn: String?) {
                        val block = data?.let { HexUtils.byteArrayToHexString(it) }?.uppercase()
                        pinBlock = block?.takeIf { it.length == 16 }
                        Timber.d("Online PIN noPin=%s block=%s", noPin, if (pinBlock == null) "absent" else "present")
                        if (respondToKernel) {
                            device.emv().requestPinResp(data, noPin)
                        } else {
                            details = details.copy(
                                cardInfo = details.cardInfo?.copy(
                                    pinData = pinBlock,
                                    isOnlinePin = pinBlock != null,
                                )
                            )
                            onlineRequested = true
                            emit(EmvResult.OnPinInputCompleted)
                            emit(EmvResult.OnRequestOnline(details))
                        }
                    }

                    override fun onSendKey(keyCode: Int) = Unit

                    override fun onCancel() {
                        if (respondToKernel) {
                            device.emv().requestPinResp(null, false)
                        }
                        emit(EmvResult.Error("PIN entry cancelled"))
                    }

                    override fun onError(errorCode: Int) {
                        Timber.e("Online PIN error %s", errorCode)
                        if (respondToKernel) {
                            device.emv().requestPinResp(null, false)
                        }
                        emit(EmvResult.Error("PIN entry failed ($errorCode)"))
                    }

                    override fun getPinPadKey(keys: ByteArray?) = Unit

                    override fun getPinNum(num: String?) {
                        emit(EmvResult.OnPinInput(num.orEmpty()))
                    }
                }
            )
        } catch (e: Exception) {
            Timber.e(e, "inputOnlinePin failed")
            emit(EmvResult.Error(e.message ?: "PIN pad failed"))
        }
    }

    private fun inputOfflinePin(leftTimes: Int) {
        val bundle = pinpadUi(online = false)
        val title = when (leftTimes) {
            1 -> "Please enter PIN (last chance)"
            2 -> "Please enter PIN (2 chances left)"
            else -> "Please enter offline PIN"
        }
        bundle.putString(PinpadConst.PinpadShow.TITLE_HEAD_CONTENT, title)
        try {
            device.pinpad().inputOfflinePin(
                bundle,
                intArrayOf(4, 6),
                PIN_TIMEOUT_SEC,
                object : AidlPinPadInputListener.Stub() {
                    override fun onConfirm(data: ByteArray?, noPin: Boolean, ksn: String?) {
                        device.emv().requestPinResp(data, noPin)
                    }

                    override fun onSendKey(keyCode: Int) = Unit

                    override fun onCancel() {
                        device.emv().requestPinResp(null, false)
                        emit(EmvResult.Error("PIN entry cancelled"))
                    }

                    override fun onError(errorCode: Int) {
                        device.emv().requestPinResp(null, false)
                        emit(EmvResult.Error("Offline PIN failed ($errorCode)"))
                    }

                    override fun getPinPadKey(keys: ByteArray?) = Unit

                    override fun getPinNum(num: String?) {
                        emit(EmvResult.OnPinInput(num.orEmpty()))
                    }
                }
            )
        } catch (e: Exception) {
            Timber.e(e, "inputOfflinePin failed")
            emit(EmvResult.Error(e.message ?: "PIN pad failed"))
        }
    }

    private fun pinpadUi(online: Boolean): Bundle {
        return Bundle().apply {
            putBoolean(PinpadConst.PinpadShow.COMMON_NEW_LAYOUT, true)
            putString(PinpadConst.PinpadShow.COMMON_OK_TEXT, "Enter")
            putBoolean(PinpadConst.PinpadShow.COMMON_SUPPORT_BYPASS, false)
            putBoolean(PinpadConst.PinpadShow.COMMON_SUPPORT_KEYVOICE, true)
            putBoolean(PinpadConst.PinpadShow.COMMON_IS_RANDOM, true)
            putBoolean(PinpadConst.PinpadShow.IS_SHOW_PASSWORD_BOX, true)
            putString(
                PinpadConst.PinpadShow.TITLE_HEAD_CONTENT,
                if (online) "Please enter PIN" else "Please enter offline PIN",
            )
        }
    }

    private fun readPan(emv: IAidlEmvL2): String {
        val raw = firstTag(emv, "5A").orEmpty().trimEnd('F', 'f')
        val digits = raw.filter { it.isDigit() }
        if (digits.length in 13..19) return digits
        val track = firstTag(emv, "57", "9F6B")
        return ISOUtils.getCardPanFromTrack2Data(track.orEmpty())
    }

    private fun readIccData(emv: IAidlEmvL2, aid: String?): String {
        val tags = ISOUtils.getIccDataTags().toTypedArray()
        val blob = try {
            emv.getTlvByTags(tags).orEmpty()
        } catch (e: RemoteException) {
            Timber.w(e, "getTlvByTags failed")
            ""
        }.uppercase().filter { it.isDigit() || it in 'A'..'F' }
        if (blob.contains("9F06") || aid.isNullOrBlank()) return blob
        val value = aid.uppercase().filter { it.isDigit() || it in 'A'..'F' }
        if (value.isEmpty() || value.length % 2 != 0) return blob
        val length = (value.length / 2).toString(16).padStart(2, '0').uppercase()
        return blob + "9F06" + length + value
    }

    private fun firstTag(emv: IAidlEmvL2, vararg tags: String): String? {
        for (tag in tags) {
            val value = try {
                emv.getTagValue(tag)
            } catch (e: Exception) {
                null
            }?.trim()?.uppercase()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    private fun hexToText(hex: String?): String? {
        if (hex.isNullOrBlank()) return null
        val bytes = HexUtils.hexStringToByte(hex) ?: return null
        val text = bytes.toString(Charsets.ISO_8859_1).trim().trim('\u0000')
        return text.takeIf { it.isNotBlank() }
    }

    private fun acquirerId(track2: String?, pan: String): String {
        return ISOUtils.getAcquirerInstitutionIdFromTrack2Data(track2).takeIf { it.isNotBlank() }
            ?: ISOUtils.getAcquirerInstitutionIdFromPan(pan).takeIf { it.isNotBlank() }
            ?: sessionManager.getHostParameters()?.acquirerInstitutionId
            ?: "000000"
    }

    private fun stopSearch() {
        try {
            device.cardReader().cancelSearchCard()
        } catch (e: Exception) {
            Timber.w(e, "cancelSearchCard")
        }
    }

    private fun stopCardAndEmv() {
        stopSearch()
        try {
            device.emv().stopEmvProcess()
        } catch (e: Exception) {
            Timber.w(e, "stopEmvProcess")
        }
    }

    private fun emit(result: EmvResult) {
        emvResult(result)
    }

    companion object {
        private const val KEY_INDEX = 0
        private const val CARD_SEARCH_TIMEOUT_SEC = 60
        private const val PIN_TIMEOUT_SEC = 60
    }
}
