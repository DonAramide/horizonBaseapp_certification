package com.basepos.pos.common.domain.repository

import android.app.Activity
import android.content.Context
import android.view.View
import com.basepos.pos.common.domain.models.EmvResult
import com.basepos.pos.common.domain.models.PaymentRequest

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/18/2024
 */
interface EmvListener {
    suspend fun initSdk(): Boolean
    suspend fun startCardTransaction(
        context: Activity?,
        parent: View?,
        paymentRequest: PaymentRequest,
        callback: (EmvResult) -> Unit
    )

    suspend fun injectPinpadKeys(): Boolean
    /** Release the current trade but keep the device link open for the next transaction. */
    suspend fun endTransactionSession()
    suspend fun closeSdk()
    fun doSecondGenAc(rsp55: String, approved: Boolean, authCode: String?)
}