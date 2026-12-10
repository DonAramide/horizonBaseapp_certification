package com.accelerexnetwork.baseapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.accelerexnetwork.baseapp.databinding.ActivityMainBinding
import com.basepos.pos.common.domain.enums.TransactionType
import com.basepos.pos.common.domain.models.PaymentRequest
import com.basepos.pos.common.domain.models.TransactionResponse
import com.basepos.pos.common.domain.models.receipt
import com.basepos.pos.common.domain.repository.GeoFenceTracker
import com.basepos.pos.common.utils.TerminalSettingsProvider
import com.basepos.pos.common.utils.UtilMethods
import com.basepos.pos.ui.keyexchange.KeyExchangeActivity
import com.basepos.pos.ui.printer.PrinterActivity
import com.basepos.pos.ui.transaction.TransactionActivity
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding

    @Inject
    lateinit var terminalSettingsProvider: TerminalSettingsProvider

    @Inject
    lateinit var geoFenceTracker: GeoFenceTracker

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (granted) {
                startGeofencing()
            } else {
                Toast.makeText(this, R.string.geofencing_location_required, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvAppVersion.text = getString(R.string.app_version_label, BuildConfig.VERSION_NAME)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnInitGeofencing.setOnClickListener {
            ensureLocationThenStartGeofencing()
        }

        binding.btnPrint.setOnClickListener {
            lifecycleScope.launch(Dispatchers.Main) {
                val intent = Intent(this@MainActivity, PrinterActivity::class.java)
                intent.putExtra("requestData", Gson().toJson(receipt()))
                startActivity(intent)
            }
        }

        binding.btnKeyExchange.setOnClickListener {
            val terminalId = terminalSettingsProvider.getEffectiveSettings().terminalId
            val intent = Intent(this@MainActivity, KeyExchangeActivity::class.java)
            val jsonString =
                """{"transType":"KEYEXCHANGE","amount":0,"terminalId":"$terminalId"}"""
            intent.putExtra("requestData", jsonString)
            startActivity(intent)
        }

        binding.btnPurchase.setOnClickListener {
            showAmountDialog(TransactionType.PURCHASE, RC_PURCHASE)
        }

        binding.btnCardBalance.setOnClickListener {
            val paymentRequest = PaymentRequest(
                transType = TransactionType.BALANCE,
                amount = 2.00,
                stan = UtilMethods.generateRandomNo(6),
                rrn = UtilMethods.generateRandomNo(12),
                terminalId = configuredTerminalId()
            )

            val intent = Intent(this@MainActivity, TransactionActivity::class.java)
            intent.putExtra("requestData", Gson().toJson(paymentRequest))
            startActivityForResult(intent, RC_BALANCE)
        }

        binding.btnCardReversal.setOnClickListener {
            showRrnDialog(TransactionType.REVERSAL)
        }

        binding.btnCashAdvance.setOnClickListener {
            showAmountDialog(TransactionType.CASHADVANCE, RC_CASH_ADVANCE)
        }

        binding.btnPurchaseWithCb.setOnClickListener {
            showAmountDialog(TransactionType.PURCHASEWITHCB, RC_PURCHASE_WITH_CB)
        }

        binding.btnRefund.setOnClickListener {
            showRrnDialog(TransactionType.REFUND)
        }

        binding.btnPreAuth.setOnClickListener {
            showAmountDialog(TransactionType.PREAUTH, RC_PREAUTH)
        }

        binding.btnPreAuthCompletion.setOnClickListener {
            showRrnDialog(TransactionType.PREAUTHCOMPLETE)
        }
    }

    private fun ensureLocationThenStartGeofencing() {
        val fineGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (fineGranted || coarseGranted) {
            startGeofencing()
        } else {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    private fun startGeofencing() {
        val terminalId = configuredTerminalId()
        if (terminalId.isBlank()) {
            Toast.makeText(this, "Configure a Terminal ID in Settings first", Toast.LENGTH_LONG).show()
            return
        }
        geoFenceTracker.start(terminalId)
        Toast.makeText(this, R.string.geofencing_started, Toast.LENGTH_SHORT).show()
        Timber.i("Geofencing init requested for TID %s", terminalId)
    }

    private fun configuredTerminalId(): String {
        return terminalSettingsProvider.getEffectiveSettings().terminalId
    }

    private fun showAmountDialog(transactionType: TransactionType, requestCode: Int) {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Enter Amount")

        val editText = EditText(this)
        editText.hint = "Amount (NGN)"
        editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        builder.setView(editText)

        builder.setPositiveButton("OK") { dialog, _ ->
            val amount = editText.text.toString().trim().toDoubleOrNull()
            if (amount == null || amount < 0.01) {
                Toast.makeText(this, "Amount must be at least 0.01", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }

            dialog.dismiss()
            if (transactionType == TransactionType.PURCHASEWITHCB) {
                showCashbackAmountDialog(amount, requestCode)
            } else {
                startTransaction(transactionType, amount, cashbackAmount = 0.0, requestCode)
            }
        }

        builder.setNegativeButton("Cancel") { dialog, _ ->
            dialog.dismiss()
        }

        builder.create().show()
    }

    private fun showCashbackAmountDialog(purchaseAmount: Double, requestCode: Int) {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("Enter Cashback Amount")

        val editText = EditText(this)
        editText.hint = "Cashback (NGN)"
        editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        builder.setView(editText)

        builder.setPositiveButton("OK") { dialog, _ ->
            val cashbackAmount = editText.text.toString().trim().toDoubleOrNull()
            if (cashbackAmount == null || cashbackAmount < 0.01) {
                Toast.makeText(this, "Cashback must be at least 0.01", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            if (cashbackAmount > purchaseAmount) {
                Toast.makeText(this, "Cashback cannot be greater than amount", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }

            dialog.dismiss()
            startTransaction(
                TransactionType.PURCHASEWITHCB,
                purchaseAmount,
                cashbackAmount,
                requestCode,
            )
        }

        builder.setNegativeButton("Cancel") { dialog, _ ->
            dialog.dismiss()
        }

        builder.create().show()
    }

    private fun startTransaction(
        transactionType: TransactionType,
        amount: Double,
        cashbackAmount: Double,
        requestCode: Int,
    ) {
        val paymentRequest = PaymentRequest(
            transType = transactionType,
            amount = amount,
            cashbackAmount = cashbackAmount,
            print = true,
            terminalId = configuredTerminalId(),
            receiptLogo = "https://mmcpdocs.s3.eu-west-2.amazonaws.com/46182_gombe.png"
        )

        val intent = Intent(this@MainActivity, TransactionActivity::class.java)
        intent.putExtra("requestData", Gson().toJson(paymentRequest))
        startActivityForResult(intent, requestCode)
    }

    private fun showRrnDialog(transactionType: TransactionType) {
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setTitle("Enter RRN")

        val editText = EditText(this)
        editText.hint = "Enter RRN"
        builder.setView(editText)

        builder.setPositiveButton("OK") { dialog, _ ->
            val rrn = editText.text.toString().trim { it <= ' ' }
            if (rrn.length < 12) {
                Toast.makeText(this@MainActivity, "RRN should be 12 digits", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                return@setPositiveButton
            }

            val paymentRequest = PaymentRequest(
                transType = transactionType,
                // 0 → TransactionViewModel fills the original purchase amount (NIBSS requires match).
                amount = 0.0,
                rrn = rrn,
                print = true,
                terminalId = configuredTerminalId(),
                receiptLogo = "https://mmcpdocs.s3.eu-west-2.amazonaws.com/46182_gombe.png"
            )

            val intent = Intent(this@MainActivity, TransactionActivity::class.java)
            intent.putExtra("requestData", Gson().toJson(paymentRequest))
            startActivityForResult(intent, RC_PURCHASE_WITH_CB)
        }

        builder.setNegativeButton("Cancel") { dialog, _ ->
            dialog.dismiss()
        }

        val alertDialog: AlertDialog = builder.create()
        alertDialog.show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (resultCode == RESULT_OK) {
            if (requestCode == RC_PURCHASE) {
                val status = data?.getStringExtra("status")
                val transactionJson = data?.getStringExtra("data")
                if (transactionJson != null) {
                    val transaction =
                        Gson().fromJson(transactionJson, TransactionResponse::class.java)

                    Timber.d("Transaction Response: $transaction")
                }
                return
            }

            if (requestCode == RC_BALANCE) {
                val status = data?.getStringExtra("status")
                val transactionJson = data?.getStringExtra("data")
                if (transactionJson != null) {
                    val transaction =
                        Gson().fromJson(transactionJson, TransactionResponse::class.java)
                }
            }
        }
    }

    companion object {
        const val RC_PURCHASE = 1000
        const val RC_BALANCE = 2000
        const val RC_REVERSAL = 3000
        const val RC_CASH_ADVANCE = 5000
        const val RC_PURCHASE_WITH_CB = 6000
        const val RC_PREAUTH = 7000
    }
}
