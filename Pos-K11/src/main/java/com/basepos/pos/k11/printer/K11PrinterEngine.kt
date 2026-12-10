package com.basepos.pos.k11.printer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.RemoteException
import com.basepos.pos.common.domain.models.ReceiptFields
import com.basepos.pos.common.domain.printer.PrinterEngine
import com.basepos.pos.common.domain.printer.PrinterState
import com.basepos.pos.common.utils.FileDownloadUtils
import com.basepos.pos.k11.device.HorizonDevice
import com.horizonpay.smartpossdk.aidl.printer.AidlPrinterListener
import com.horizonpay.smartpossdk.data.PrinterConst
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import kotlin.coroutines.resume

class K11PrinterEngine(
    private val context: Context,
    private val dispatcher: CoroutineDispatcher,
    private val fileDownloadUtils: FileDownloadUtils,
    private val device: HorizonDevice,
) : PrinterEngine {

    override suspend fun printReceipt(receipt: ReceiptFields, isEod: Boolean) = callbackFlow {
        trySend(PrinterState.Printing)
        try {
            if (!device.awaitConnected()) {
                trySend(PrinterState.Error("Printer is not available"))
                close()
                return@callbackFlow
            }
            val printer = device.printer()
            printer.setPrintGray(PRINT_GRAY)
            val logo = receipt.logoPath?.takeIf { it.isNotBlank() }?.let {
                fileDownloadUtils.fetchBitmapFromUrl(context, it)
            }
            val bitmap = renderReceipt(receipt, isEod, logo)
            val printed = suspendCancellableCoroutine<Result<Unit>> { cont ->
                try {
                    printer.printBmp(true, false, bitmap, 0, object : AidlPrinterListener.Stub() {
                        override fun onError(code: Int) {
                            if (cont.isActive) {
                                cont.resume(Result.failure(Exception(printerMessage(code))))
                            }
                        }

                        override fun onPrintSuccess() {
                            if (cont.isActive) cont.resume(Result.success(Unit))
                        }
                    })
                } catch (e: RemoteException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }
            }
            printed.fold(
                onSuccess = { trySend(PrinterState.Done()) },
                onFailure = { error ->
                    trySend(PrinterState.Error(error.message ?: "Print failed"))
                },
            )
        } catch (e: Exception) {
            Timber.e(e, "printReceipt failed")
            trySend(PrinterState.Error(e.message ?: "Print failed"))
        }
        close()
        awaitClose { }
    }.flowOn(dispatcher)

    private fun renderReceipt(receipt: ReceiptFields, isEod: Boolean, logo: Bitmap?): Bitmap {
        val lines = mutableListOf<String>()
        for (field in receipt.stringFields) {
            if (field.isMultiline) {
                if (field.header.text.isNotBlank()) lines.add(field.header.text)
                val body = field.body?.text.orEmpty()
                if (body.isNotBlank()) lines.add(body)
            } else if (field.header.text.isNotBlank() || !field.body?.text.isNullOrBlank()) {
                val left = field.header.text.uppercase()
                val right = field.body?.text.orEmpty()
                lines.add(if (isEod || left.isBlank()) "$left $right".trim() else "$left: $right")
            }
        }
        lines.add("")

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 22f
            typeface = Typeface.MONOSPACE
        }
        val wrapped = lines.flatMap { wrapLine(it, paint, PAPER_WIDTH - 16) }
        val lineHeight = 28
        val logoHeight = logo?.let { (it.height * (PAPER_WIDTH.toFloat() / it.width)).toInt().coerceAtMost(160) } ?: 0
        val height = 24 + logoHeight + wrapped.size * lineHeight + 40
        val bitmap = Bitmap.createBitmap(PAPER_WIDTH, height.coerceAtLeast(80), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        var y = 8
        if (logo != null && logoHeight > 0) {
            val scaled = Bitmap.createScaledBitmap(logo, PAPER_WIDTH, logoHeight, true)
            canvas.drawBitmap(scaled, 0f, y.toFloat(), null)
            y += logoHeight + 8
        }
        for (line in wrapped) {
            y += lineHeight
            canvas.drawText(line, 8f, y.toFloat(), paint)
        }
        return bitmap
    }

    private fun wrapLine(text: String, paint: Paint, maxWidth: Int): List<String> {
        if (text.isEmpty()) return listOf("")
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val words = text.split(' ')
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = candidate
            } else {
                if (current.isNotEmpty()) lines.add(current)
                current = word
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return lines.ifEmpty { listOf(text) }
    }

    private fun printerMessage(code: Int): String {
        return when (code) {
            PrinterConst.RetCode.ERROR_PRINT_NOPAPER -> "Printer is out of paper"
            PrinterConst.RetCode.ERROR_DEV_IS_BUSY -> "Printer is busy"
            PrinterConst.RetCode.ERROR_BATTERY_LOW -> "Battery is too low to print"
            PrinterConst.RetCode.ERROR_HIGHTEMP -> "Connect the terminal to power and try again"
            PrinterConst.RetCode.ERROR_DEV,
            PrinterConst.RetCode.ERROR_DEV_NOT_OPEN -> "Printer is not available"
            else -> "Print failed ($code)"
        }
    }

    companion object {
        private const val PAPER_WIDTH = 384
        private const val PRINT_GRAY = 6
    }
}
