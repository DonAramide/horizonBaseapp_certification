package com.basepos.pos.common.domain.models

import android.os.Parcelable
import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import kotlinx.parcelize.Parcelize

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */

@Keep
@Parcelize
data class ParameterResponse(
    @SerializedName("MerchantID")
    var merchantId: String?,
    @SerializedName("TerminalID")
    var terminalId: String?,
    @SerializedName("SerialNo")
    var serialNumber: String?,
    @SerializedName("PTSP")
    var ptsp: String?,
    @SerializedName("FooterMessage")
    var footerMessage: String?,
    @SerializedName("MerchantName")
    var merchantName: String?,
    @SerializedName("BankName")
    var bankName: String?,
    @SerializedName("BankLogo")
    var bankLogo: String?,
    @SerializedName("baseAppVersion")
    var baseAppVersion: String?,
    @SerializedName("Location")
    var location: String?,
    var merchantCategoryCode: String?,
    var currency: String?
): Parcelable

