package com.basepos.pos.host.iso.transaction

import android.content.Context
import com.basepos.pos.common.domain.models.HostParameters
import com.basepos.pos.common.domain.repository.SessionManager
import com.basepos.pos.common.utils.Constants
import com.basepos.pos.common.utils.ISOUtils
import com.basepos.pos.common.utils.TMSUtils
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.common.utils.cryptographyUtils.TripleDESUtils
import com.basepos.pos.common.utils.HexUtils
import com.basepos.pos.host.BuildConfig
import com.basepos.pos.host.R
import com.basepos.pos.host.iso.data.remote.socket.SocketChannel
import com.basepos.pos.host.iso.domain.enums.ISOProcCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.jpos.iso.ISOException
import org.jpos.iso.ISOMsg
import timber.log.Timber
import java.io.EOFException
import java.io.IOException
import javax.inject.Inject

sealed class KeyExchangeResult {
    data class Error(val message: String) : KeyExchangeResult()
    data object Loading : KeyExchangeResult()
    data class OnSuccess(val message: String) : KeyExchangeResult()
}

class KeyExchangeHandler @Inject constructor(
    private val context: Context,
    private val sessionManager: SessionManager,
    private val socketChannel: SocketChannel,
    private val isoMessageBuilder: IsoMessageBuilder,
    private val terminalSettingsProvider: TerminalSettingsProvider,
) {
    private val _keyExchangeResult = MutableStateFlow<KeyExchangeResult>(KeyExchangeResult.Loading)
    val keyExchangeResultFlow = _keyExchangeResult.asStateFlow()

    private var hostParameters: HostParameters? = null
    private var terminalId: String? = null

    suspend fun startKeyExchangeTransaction(terminalId: String) {
        this.terminalId = terminalId
        hostParameters = null
        doTMKTransaction()
    }

    private fun ensureHostParameters(): HostParameters {
        hostParameters?.let { return it }

        val tmsParameterResponse = sessionManager.getTmsParameter()
            ?: throw IllegalStateException("TMS parameters are null")
        val tid = terminalId ?: throw IllegalStateException("Terminal ID is null")

        hostParameters = TMSUtils.mapTmsParamToHostParam(tmsParameterResponse, tid)
        return hostParameters!!
    }

    private fun persistHostParameters() {
        val params = hostParameters
        if (params == null) {
            Timber.e("Cannot persist host parameters: state is null")
            return
        }
        sessionManager.saveHostParameters(terminalSettingsProvider.applyToHostParameters(params))
    }

    // --- Generic helpers ---

    private suspend fun sendAndReceive(
        procCode: ISOProcCode,
        stepName: String,
    ): ISOMsg? = runIsoStep(stepName) {
        val params = ensureHostParameters()

        val channel = socketChannel.setup(params)
        channel.connect()
        try {
            val request = isoMessageBuilder.buildKeyExchangeMessage(procCode, params)
            channel.send(request)
            channel.receive()
        } finally {
            channel.disconnect()
        }
    }

    private suspend fun <T> runIsoStep(stepName: String, block: suspend () -> T): T? {
        return try {
            block()
        } catch (e: ISOException) {
            Timber.e(e)
            emitError("$stepName\n${context.getString(R.string.error_packing_message)}")
            null
        } catch (e: EOFException) {
            Timber.e(e)
            emitError("$stepName\n${context.getString(R.string.host_disconnect)}")
            null
        } catch (e: IOException) {
            Timber.e(e)
            emitError("$stepName\n${context.getString(R.string.network_error_please_check_your_connection_and_try_again)}")
            null
        } catch (e: Exception) {
            Timber.e(e)
            emitError("$stepName\n${context.getString(R.string.an_error_occurred)}")
            null
        }
    }

    private fun emitError(message: String) {
        hostParameters = null
        sessionManager.saveHostParameters(null)
        _keyExchangeResult.update { KeyExchangeResult.Error(message) }
    }

    private fun ISOMsg.requireSuccess(stepName: String): ISOMsg? {
        val responseCode = getString(39)
        if (responseCode != Constants.ISO_SUCCESS) {
            val message = ISOUtils.getNibssMessage(responseCode)
            Timber.i("$stepName Failed ::::: $message")
            emitError("$stepName Failed. Response code: $responseCode")
            return null
        }
        return this
    }

    // --- Transaction steps ---

    private suspend fun doTMKTransaction() {
        val response = sendAndReceive(ISOProcCode.TMK_DOWNLOAD_ISO_PROC_CODE, "TMK")
            ?.requireSuccess("TMK") ?: return

        val params = ensureHostParameters()
        val field53 = response.getString(53)

        // Decrypt TMK using the component key, matching the original decryption approach
        val componentKey = params.componentKey
        if (componentKey.isNullOrBlank()) {
            emitError("TMK Failed. Component key is missing")
            return
        }

        val masterKey = ISOUtils.getDecryptedTMKFromHost(field53, componentKey).orEmpty()
        if (masterKey.isEmpty()) {
            emitError("TMK Failed. Unable to get Terminal Master Key")
            return
        }

        // Do NOT write host-params.tmk into CTMK here. That value is often a TMK that
        // never landed on the pinpad (failed inject). CTMK is only updated after a
        // successful setMasterKey — see POSManager.onReturnSetMasterKeyResult.

        Timber.i("Master Key :::::::::::::: $masterKey")
        val eTmk = field53.take(32)
        val kcvFromHost = field53.substring(32, 38)
        val kcvComputed = try {
            TripleDESUtils(HexUtils.hexStringToByte(masterKey)!!).getKCV().take(6).uppercase()
        } catch (e: Exception) {
            Timber.w(e, "Unable to compute TMK KCV")
            kcvFromHost
        }
        if (!kcvFromHost.equals(kcvComputed, ignoreCase = true)) {
            Timber.w("TMK KCV mismatch: host=$kcvFromHost computed=$kcvComputed — using computed")
        }
        hostParameters = params.copy(
            tmk = masterKey,
            encryptedTmk = eTmk,
            tmkKCV = kcvComputed.ifBlank { kcvFromHost },
        )
        persistHostParameters()

        doTSKTransaction()
    }

    private suspend fun doTSKTransaction() {
        val response = sendAndReceive(ISOProcCode.TSK_DOWNLOAD_ISO_PROC_CODE, "TSK")
            ?.requireSuccess("TSK") ?: return

        val params = ensureHostParameters()
        val tmk = params.tmk
        if (tmk.isNullOrBlank()) {
            emitError("TSK Failed. TMK is missing")
            return
        }

        val field53 = response.getString(53)
        hostParameters = params.copy(
            tsk = ISOUtils.getDecryptedKeyFromHost(field53, tmk).orEmpty(),
            encryptedTsk = field53.substring(0, 32),
            tskKCV = field53.substring(32, 38),
        )
        persistHostParameters()

        doTPKTransaction()
    }

    private suspend fun doTPKTransaction() {
        val response = sendAndReceive(ISOProcCode.TPK_DOWNLOAD_ISO_PROC_CODE, "TPK")
            ?.requireSuccess("TPK") ?: return

        val params = ensureHostParameters()
        val tmk = params.tmk
        if (tmk.isNullOrBlank()) {
            emitError("TPK Failed. TMK is missing")
            return
        }

        val field53 = response.getString(53)
        hostParameters = params.copy(
            tpk = ISOUtils.getDecryptedKeyFromHost(field53, tmk).orEmpty(),
            encryptedTpk = field53.substring(0, 32),
            tpkKCV = field53.substring(32, 38),
        )
        persistHostParameters()

        doParameterDownloadTransaction()
    }

    private suspend fun doParameterDownloadTransaction() {
        val params = ensureHostParameters()
        if (params.tsk.isNullOrBlank()) {
            emitError("Parameter Download Failed. TSK is missing")
            return
        }

        val response = sendAndReceive(
            ISOProcCode.TERM_PARAM_DOWNLOAD_ISO_PROC_CODE,
            "Parameter Download"
        )?.requireSuccess("Parameter Download") ?: return

        val current = ensureHostParameters()
        val field62 = response.getString(62)
        val merchantId = ISOUtils.parseTLV(field62, "03").toString()
        val merchantLocation = ISOUtils.parseTLV(field62, "52").toString()

        hostParameters = current.copy(
            merchantId = merchantId,
            merchantName = merchantLocation,
            currencyCode = ISOUtils.parseTLV(field62, "05").toString(),
            mcc = ISOUtils.parseTLV(field62, "08").toString(),
            cardAcceptorLocation = merchantLocation,
            cardAcceptorId = merchantId,
        )

        val saved = hostParameters
        if (saved != null && !saved.tmk.isNullOrEmpty() && !saved.tpk.isNullOrEmpty()) {
            persistHostParameters()
            _keyExchangeResult.update { KeyExchangeResult.OnSuccess("Key Exchange Successful") }
        } else {
            emitError("Parameter Download Failed. Keys not available after download")
        }
    }
}