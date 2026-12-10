package com.basepos.pos.ui.keyexchange

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import com.basepos.pos.common.domain.models.AppResponseCodes
import com.basepos.pos.common.utils.PermissionHelper
import com.basepos.pos.common.utils.showAlertDialog
import com.basepos.pos.ui.R
import com.basepos.pos.ui.databinding.ActivityKeyExchangeBinding
import dagger.hilt.android.AndroidEntryPoint
import org.json.JSONObject
import timber.log.Timber

@AndroidEntryPoint
class KeyExchangeActivity : AppCompatActivity() {
    private lateinit var binding: ActivityKeyExchangeBinding
    private val viewModel: KeyExchangeViewModel by viewModels()

    private var terminalId: String? = null
    private lateinit var permissionHelper: PermissionHelper
    private var observingResults = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionHelper = PermissionHelper(this)
        binding = ActivityKeyExchangeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.progressBar.visibility = View.VISIBLE
        binding.tvProcessMessage.visibility = View.VISIBLE
        binding.tvProcessMessage.text = getString(R.string.key_exchange)

        logIntent("onCreate")
        observeKeyExchangeResult()
        processIntentData()
    }

    private fun logIntent(where: String) {
        val extras = intent?.extras
        val keys = extras?.keySet()?.joinToString() ?: "(none)"
        val msg = "$where action=${intent?.action} extras=[$keys]"
        Log.i(TAG, msg)
        Timber.i(msg)
        extras?.keySet()?.forEach { key ->
            val value = extras.get(key)
            val preview = value?.toString()?.take(300)
            Log.i(TAG, "extra $key=${value?.javaClass?.simpleName}: $preview")
            Timber.i("KeyExchange extra %s=%s: %s", key, value?.javaClass?.simpleName, preview)
        }
    }

    private fun readRequestPayload(): String? {
        val extras = intent?.extras ?: return intent?.getStringExtra(EXTRA_REQUEST_DATA)
        val candidates = listOf(
            EXTRA_REQUEST_DATA,
            "data",
            "jsonData",
            "payload",
            "request",
            "json",
        )
        for (key in candidates) {
            val value = extras.get(key) ?: continue
            when (value) {
                is String -> if (value.isNotBlank()) return value
                is ByteArray -> {
                    val asText = value.toString(Charsets.UTF_8)
                    if (asText.isNotBlank()) return asText
                }
            }
        }
        // Some callers only pass terminalId as a bare extra.
        val tidOnly = extras.getString("terminalId")?.trim().orEmpty()
        if (tidOnly.isNotEmpty()) {
            return """{"transType":"KEYEXCHANGE","amount":0,"terminalId":"$tidOnly"}"""
        }
        return null
    }

    private fun processIntentData() {
        val intentData = readRequestPayload()
        if (intentData.isNullOrBlank()) {
            val message =
                "Missing requestData. Expected putExtra(\"requestData\", {\"transType\":\"KEYEXCHANGE\",\"amount\":0,\"terminalId\":\"...\"})"
            Log.e(TAG, message)
            Timber.e(message)
            failAndFinish(message)
            return
        }

        try {
            val jsonObject = JSONObject(intentData)
            val transType = jsonObject.optString("transType").trim()
            terminalId = jsonObject.optString("terminalId").trim().ifBlank { null }

            if (transType.isNotEmpty() && !transType.equals("KEYEXCHANGE", ignoreCase = true)) {
                val message = "Unsupported transType: $transType"
                Log.e(TAG, "$message payload=$intentData")
                failAndFinish(message)
                return
            }
            if (terminalId.isNullOrBlank()) {
                val message = "Missing terminalId in requestData"
                Log.e(TAG, "$message payload=$intentData")
                failAndFinish(message)
                return
            }

            val startMsg = "starting TID=$terminalId payload=$intentData"
            Log.i(TAG, startMsg)
            Timber.i("KeyExchange %s", startMsg)
            launchPermissionRequest()
        } catch (e: Exception) {
            Log.e(TAG, "failed to parse requestData=$intentData", e)
            Timber.e(e, "KeyExchange failed to parse requestData=%s", intentData)
            failAndFinish(e.message ?: getString(R.string.key_exchange_failed))
        }
    }

    private fun failAndFinish(message: String) {
        binding.progressBar.visibility = View.GONE
        showAlertDialog(
            title = getString(R.string.key_exchange),
            message = message,
            showNegativeButton = false,
        ) {
            setFinishActivity(
                status = AppResponseCodes.FAILED.code,
                statusMessage = message,
            )
        }
    }

    private fun launchPermissionRequest() {
        permissionHelper.requestPermissions(
            permissionHelper.permissions(),
            object : PermissionHelper.PermissionCallback {
                override fun onPermissionsGranted() {
                    Log.i(TAG, "permissions granted; fetchTerminalParameters TID=$terminalId")
                    Timber.i("KeyExchange permissions granted; starting TID=%s", terminalId)
                    binding.tvProcessMessage.text = getString(R.string.key_exchange)
                    viewModel.fetchTerminalParameters(terminalId ?: "")
                }

                override fun onPermissionsDenied(deniedPermissions: List<String>) {
                    Log.e(TAG, "permissions denied: $deniedPermissions")
                    Timber.e("KeyExchange permissions denied: %s", deniedPermissions)
                }

                override fun onPermissionsPermanentlyDenied(permanentlyDeniedPermissions: List<String>) {
                    Log.e(TAG, "permissions permanently denied: $permanentlyDeniedPermissions")
                    Timber.e(
                        "KeyExchange permissions permanently denied: %s",
                        permanentlyDeniedPermissions,
                    )
                }
            })
    }

    private fun observeKeyExchangeResult() {
        if (observingResults) return
        observingResults = true
        viewModel.keyExchangeResultState.observe(this) { result ->
            Log.i(TAG, "result=${result.javaClass.simpleName}")
            when (result) {
                is KeyExchangeScreenResult.Error -> {
                    Log.e(TAG, "Error: ${result.message}")
                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = result.message,
                    ) {
                        setFinishActivity(
                            status = AppResponseCodes.FAILED.code,
                            statusMessage = result.message,
                        )
                    }
                }

                is KeyExchangeScreenResult.ExchangeError -> {
                    Log.e(TAG, "ExchangeError: ${result.message}")
                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = result.message,
                        positiveTitle = getString(R.string.retry),
                    ) { retry ->
                        if (retry) {
                            launchPermissionRequest()
                        } else {
                            setFinishActivity(
                                status = AppResponseCodes.FAILED.code,
                                statusMessage = result.message,
                            )
                        }
                    }
                }

                is KeyExchangeScreenResult.PinPadError -> {
                    Log.e(TAG, "PinPadError: ${result.message}")
                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = result.message,
                        positiveTitle = getString(R.string.retry),
                    ) { retry ->
                        if (retry) {
                            launchPermissionRequest()
                        } else {
                            setFinishActivity(
                                status = AppResponseCodes.FAILED.code,
                                statusMessage = result.message,
                            )
                        }
                    }
                }

                is KeyExchangeScreenResult.Loading -> {}
                is KeyExchangeScreenResult.Success -> {
                    Log.i(TAG, "Success: ${result.message}")
                    binding.progressBar.visibility = View.GONE
                    binding.tvProcessMessage.visibility = View.GONE

                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = "${result.message}\n\nDo you want to print parameters?",
                        positiveTitle = getString(R.string.ok),
                        negativeTitle = getString(R.string.cancel),
                    ) { confirmed ->
                        if (confirmed) {
                            viewModel.printParameters()
                        } else {
                            setFinishActivity(
                                status = AppResponseCodes.SUCCESS.code,
                                statusMessage = getString(R.string.key_exchange_successful),
                            )
                        }
                    }
                }

                is KeyExchangeScreenResult.PrintSuccess -> {
                    binding.progressBar.visibility = View.GONE
                    binding.tvProcessMessage.visibility = View.GONE

                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = result.message,
                    ) {
                        setFinishActivity(
                            status = AppResponseCodes.SUCCESS.code,
                            statusMessage = getString(R.string.key_exchange_successful),
                        )
                    }
                }

                is KeyExchangeScreenResult.PrintError -> {
                    showAlertDialog(
                        title = getString(R.string.key_exchange),
                        message = result.message,
                        positiveTitle = getString(R.string.retry),
                    ) { retry ->
                        if (retry) {
                            viewModel.printParameters()
                        } else {
                            setFinishActivity(
                                status = AppResponseCodes.SUCCESS.code,
                                statusMessage = getString(R.string.key_exchange_successful),
                            )
                        }
                    }
                }

                is KeyExchangeScreenResult.Printing -> {
                    binding.progressBar.visibility = View.VISIBLE
                    binding.tvProcessMessage.visibility = View.VISIBLE
                    binding.tvProcessMessage.text = getString(R.string.printing)
                }
            }
        }
    }

    private fun setFinishActivity(
        status: String,
        statusMessage: String? = null,
        data: String? = null,
    ) {
        Log.i(TAG, "finish status=$status message=$statusMessage")
        Timber.i("KeyExchange finish status=%s message=%s", status, statusMessage)
        val responseIntent = Intent()
        responseIntent.putExtra("status", status)
        responseIntent.putExtra("data", data)
        responseIntent.putExtra("statusMessage", statusMessage)
        setResult(RESULT_OK, responseIntent)

        viewModel.cleanUp()
        finish()
    }

    companion object {
        private const val TAG = "POS_KEYEXCHANGE"
        private const val EXTRA_REQUEST_DATA = "requestData"
    }
}
