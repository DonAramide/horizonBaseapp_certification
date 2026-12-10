package com.basepos.pos.common.domain.enums

/**
 * @Author: ifechukwu.udorji
 * @Date: 7/3/2024
 */
enum class CurrencyCode(val isoCode: String, val code: String, val symbol: String) {
    NIGERIA("0566", "566", "₦"),
    GHANA("0936", "936", "GH₵"),
    KENYA("0404", "404", "KSh");

    companion object {
        fun fromCode(code: String?): CurrencyCode {
            val normalized = code?.trim()?.trimStart('0')?.ifBlank { null } ?: return NIGERIA
            return entries.find { it.code == normalized || it.isoCode.trimStart('0') == normalized }
                ?: NIGERIA
        }
    }
}