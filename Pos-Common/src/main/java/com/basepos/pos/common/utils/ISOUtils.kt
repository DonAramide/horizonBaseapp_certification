package com.basepos.pos.common.utils

import com.basepos.pos.common.domain.enums.EmvTags
import com.basepos.pos.common.utils.cryptographyUtils.TripleDESUtils
import org.jpos.iso.ISODate
import org.jpos.iso.ISOException
import org.jpos.iso.ISOUtil
import timber.log.Timber
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

/**
 * @Author: ifechukwu.udorji
 * @Date: 6/3/2024
 */
object ISOUtils {
    private const val TAG = "ISOUtils"
    fun getStan(): String? {
        var random: String? = "999999"

        try {
            random = ISOUtil.zeropad(Random().nextInt(999999).toString(), 6)
        } catch (e: ISOException) {
            e.stackTrace
        }
        return random
    }

    fun generateRetrievalReferenceNumber(stan: String): String {
        val transDateTime = ISODate.getDateTime(Date())
        val date = ISODate.parseISODate(transDateTime)
        val hour = SimpleDateFormat("HH", Locale.getDefault()).format(date)

        val julianDate = ISODate.getJulianDate(date)
        return julianDate + hour + stan
    }

    fun isUsableTrack2(track2Data: String?): Boolean {
        if (track2Data.isNullOrBlank()) return false
        val normalized = track2Data.replace('=', 'D').uppercase()
        val separatorIndex = normalized.indexOf('D')
        if (separatorIndex !in 13..19) return false
        val pan = normalized.substring(0, separatorIndex)
        if (!pan.all { it.isDigit() }) return false
        val afterSeparator = normalized.substring(separatorIndex + 1)
        if (afterSeparator.length < 7) return false
        if (!afterSeparator.take(4).all { it.isDigit() }) return false
        if (!afterSeparator.substring(4, 7).all { it.isDigit() }) return false
        return true
    }

    fun normalizeExpiryForIso(expiry: String?): String? {
        val digits = expiry?.filter { it.isDigit() }.orEmpty()
        return if (digits.length >= 4) digits.take(4) else null
    }

    fun isValidIsoTrack2(track2Data: String?): Boolean {
        if (!isUsableTrack2(track2Data)) return false
        return track2Data!!.replace('=', 'D').all { it.isDigit() || it == 'D' || it == 'F' }
    }

    fun normalizeTrack2ForIso(track2Data: String?): String? {
        if (!isUsableTrack2(track2Data)) return null
        val normalized = track2Data!!
            .replace('=', 'D')
            .uppercase()
            .trimEnd('\u0000')
            .take(37)
        return normalized.padEnd(37, 'F').take(37)
    }

    fun formatTrack2ForXpp(track2Data: String?): String? {
        if (!isUsableTrack2(track2Data)) return null
        return track2Data!!
            .replace('=', 'D')
            .uppercase()
            .trimEnd('F', '\u0000')
            .take(37)
    }

    fun buildTrack2FromCardDataForXpp(pan: String?, expiry: String?, serviceCode: String?): String? {
        val cleanPan = pan?.filter { it.isDigit() }.orEmpty()
        val cleanExpiry = expiry?.filter { it.isDigit() }?.take(4).orEmpty()
        val service = serviceCode?.filter { it.isDigit() }?.take(3)?.takeIf { it.length == 3 }
            ?: return null
        if (cleanPan.length !in 13..19 || cleanExpiry.length != 4) return null
        return formatTrack2ForXpp("${cleanPan}D${cleanExpiry}$service")
    }

    /** True when track2 has PAN + expiry + service code only (no discretionary data). */
    fun isMinimalTrack2(track2Data: String?): Boolean {
        if (!isUsableTrack2(track2Data)) return false
        return getTrackDataFromSeparator(track2Data!!).trimEnd('F', 'f').length == 7
    }

    /** True when track2 includes discretionary data beyond expiry + service code. */
    fun hasFullTrack2(track2Data: String?): Boolean {
        return isUsableTrack2(track2Data) && !isMinimalTrack2(track2Data)
    }

    /**
     * DSpread [anlysEmvIccData] often returns discretionary track2 bytes in [partialTrack]
     * while PAN/expiry/service are separate fields — merge into a full ISO track2.
     */
    fun mergeTrack2WithPartial(baseTrack2: String?, partialTrack: String?): String? {
        val normalizedPartial = normalizePartialTrackInput(partialTrack)
        if (!normalizedPartial.isNullOrBlank()) {
            val partial = normalizedPartial.replace('=', 'D').uppercase().trim()
            if (isUsableTrack2(partial)) {
                return formatTrack2ForXpp(partial)
            }
        }
        val base = formatTrack2ForXpp(baseTrack2) ?: baseTrack2 ?: return null
        if (!isUsableTrack2(base)) return null
        if (normalizedPartial.isNullOrBlank()) return base

        val discretionary = normalizedPartial
            .replace('=', 'D')
            .uppercase()
            .filter { it.isDigit() || it == 'D' || it == 'F' }
        if (discretionary.isBlank()) return base
        if (base.endsWith(discretionary)) return base

        val merged = (base + discretionary).take(37)
        return formatTrack2ForXpp(merged) ?: merged.takeIf { isUsableTrack2(it) }
    }

    private fun normalizePartialTrackInput(partialTrack: String?): String? {
        if (partialTrack.isNullOrBlank()) return null
        val trimmed = partialTrack.trim()
        if (isUsableTrack2(trimmed)) return trimmed
        if (trimmed.all { it.isDigit() || it == 'D' || it == 'F' }) return trimmed
        if (trimmed.length % 2 == 0 && trimmed.all { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }) {
            val ascii = buildString(trimmed.length / 2) {
                for (i in trimmed.indices step 2) {
                    val code = trimmed.substring(i, i + 2).toIntOrNull(16) ?: return null
                    if (code !in 0x20..0x7E) return null
                    append(code.toChar())
                }
            }
            if (ascii.isNotBlank()) return ascii
        }
        return trimmed
    }

    fun getAcquirerInstitutionIdFromTrack2Data(track2Data: String?): String {
        if (!isUsableTrack2(track2Data)) return ""
        return track2Data!!.substring(0, 6)
    }

    fun getAcquirerInstitutionIdFromPan(pan: String?): String {
        val digits = pan?.filter { it.isDigit() }.orEmpty()
        return if (digits.length >= 6) digits.take(6) else ""
    }

    fun buildTrack2FromCardData(pan: String?, expiry: String?, serviceCode: String?): String? {
        val cleanPan = pan?.filter { it.isDigit() }.orEmpty()
        val cleanExpiry = expiry?.filter { it.isDigit() }?.take(4).orEmpty()
        val service = serviceCode?.filter { it.isDigit() }?.take(3)?.takeIf { it.length == 3 }
            ?: return null
        if (cleanPan.length !in 13..19 || cleanExpiry.length != 4) return null
        val track2 = "${cleanPan}D${cleanExpiry}$service"
        return normalizeTrack2ForIso(track2)
    }

    fun convertEmvTrack2EquivalentToIso(hexTrack2: String?): String? {
        if (hexTrack2.isNullOrBlank()) return null
        val normalized = hexTrack2.uppercase().replace(" ", "")
        val result = StringBuilder()
        var i = 0
        while (i < normalized.length) {
            val high = normalized[i].digitToIntOrNull(16) ?: return null
            val low = if (i + 1 < normalized.length) {
                normalized[i + 1].digitToIntOrNull(16) ?: return null
            } else {
                0xF
            }
            for (nibble in intArrayOf(high, low)) {
                when (nibble) {
                    in 0..9 -> result.append(nibble)
                    0xD -> result.append('D')
                    0xF -> Unit
                    else -> return null
                }
            }
            i += 2
        }
        val track2 = result.toString()
        return normalizeTrack2ForIso(track2)
    }

    fun getServiceCodeFromTrack2Data(track2Data: String): String {
        if (!isUsableTrack2(track2Data)) return ""
        val value = getTrackDataFromSeparator(track2Data)
        return if (value.length >= 7) value.substring(4, 7) else ""
    }

    fun getCardPanFromTrack2Data(track2Data: String): String {
        if (!isUsableTrack2(track2Data)) return ""
        return track2Data.substring(0, track2Data.indexOf('D'))
    }

    fun getCardExpiryDateFromTrack2Data(track2Data: String): String {
        if (!isUsableTrack2(track2Data)) return ""
        val value = getTrackDataFromSeparator(track2Data)
        return if (value.length >= 4) value.substring(0, 4) else ""
    }

    fun getPinVerificationValueFromTrack2Data(track2Data: String): String {
        val value = getTrackDataFromSeparator(track2Data)
        return value.substring(7, 11)
    }

    fun getCardVerificationValueFromTrack2Data(track2Data: String): String {
        val value = getTrackDataFromSeparator(track2Data)
        return value.substring(11, 14)
    }

    private fun getTrackDataFromSeparator(track2Data: String): String {
        val separator = "D"
        val sepPos = track2Data.indexOf(separator)

        return track2Data.substring(sepPos + separator.length)
    }

    fun removeTagLengthFromTLV(key: String, tlv: String): String {
        val removePrefix = tlv.removePrefix(key)
        return removePrefix.substring(2)
    }

    fun maskCardPAN(cardPAN: String): String {
        return String.format(
            "%s************%s",
            cardPAN.substring(0, 4),
            cardPAN.substring(cardPAN.length - 3)
        )
    }

    fun getNibssMessage(responseCode: String): String {
        return when (responseCode) {
            "00" -> "Approve"
            "01" -> "Refer to card issuer"
            "02" -> "Refer to card issuer, special condition"
            "03" -> "Invalid merchant"
            "04" -> "Pick-up card"
            "05" -> "Do not honor"
            "06" -> "Error"
            "07" -> "Pick-up card, special condition"
            "08" -> "Honor with identification"
            "09" -> "Request in progress"
            "10" -> "Approved, partial"
            "11" -> "Approved, VIP"
            "12" -> "Invalid transaction"
            "13" -> "Invalid amount"
            "14" -> "Invalid card number"
            "15" -> "No such issuer"
            "16" -> "Approved, update track 3"
            "17" -> "Customer cancellation"
            "18" -> "Customer dispute"
            "19" -> "Re-enter transaction"
            "20" -> "Invalid response"
            "21" -> "No action taken"
            "22" -> "Suspected malfunction"
            "23" -> "Unacceptable transaction fee"
            "24" -> "File update not supported"
            "25" -> "Unable to locate record"
            "26" -> "Duplicate record"
            "27" -> "File update edit error"
            "28" -> "File update file locked"
            "29" -> "File update failed"
            "30" -> "Format error"
            "31" -> "Bank not supported"
            "32" -> "Completed partially"
            "33" -> "Expired card, pick-up"
            "34" -> "Suspected fraud, pick-up"
            "35" -> "Contact acquirer, pick-up"
            "36" -> "Restricted card, pick-up"
            "37" -> "Call acquirer security, pick-up"
            "38" -> "PIN tries exceeded, pick-up"
            "39" -> "No credit account"
            "40" -> "Function not supported"
            "41" -> "Lost card"
            "42" -> "No universal account"
            "43" -> "Stolen card"
            "44" -> "No investment account"
            "51" -> "Not sufficient funds"
            "52" -> "No check account"
            "53" -> "No savings account"
            "54" -> "Expired card"
            "55" -> "Incorrect PIN"
            "56" -> "No card record"
            "57" -> "Transaction not permitted to cardholder"
            "58" -> "Transaction not permitted on terminal"
            "59" -> "Suspected fraud"
            "60" -> "Contact acquirer"
            "61" -> "Exceeds withdrawal limit"
            "62" -> "Restricted card"
            "63" -> "Security violation"
            "64" -> "Original amount incorrect"
            "65" -> "Exceeds withdrawal frequency"
            "66" -> "Call acquirer security"
            "67" -> "Hard capture"
            "68" -> "Response received too late"
            "75" -> "PIN tries exceeded"
            "77" -> "Intervene, bank approval required"
            "78" -> "Intervene, bank approval required for partial amount"
            "90" -> "Cut-off in progress"
            "91" -> "Issuer or switch inoperative"
            "92" -> "Routing error"
            "93" -> "Violation of law"
            "94" -> "Duplicate transaction"
            "95" -> "Reconcile error"
            "96" -> "System malfunction"
            "98" -> "Exceeds cash limit"
            else -> "Unknown error"
        }
    }

    /**
     * ISO field 23 — Card Sequence Number (3-digit numeric).
     * EMV tag 5F34 is typically one byte in hex (e.g. "01" = sequence 1 → "001").
     * NIBSS expects field 23 on chip transactions even when the card omits 5F34.
     */
    fun normalizePanSequenceForField23(raw: String?): String {
        if (raw.isNullOrBlank()) {
            return "001"
        }
        val trimmed = raw.trim()
        val decimal = when {
            trimmed.length <= 2 && trimmed.all { Character.digit(it, 16) >= 0 } ->
                trimmed.toInt(16).toString()
            trimmed.all { it.isDigit() } ->
                trimmed.trimStart('0').ifEmpty { "0" }
            else -> trimmed
        }
        return try {
            ISOUtil.zeropad(decimal, 3)
        } catch (e: ISOException) {
            "001"
        }
    }

    /** Build EMV tag 5F34 TLV for field 55 when the terminal did not supply it. */
    fun panSequenceTlvFromField23(field23: String): String {
        val seq = field23.toIntOrNull()?.coerceIn(0, 255) ?: 1
        val hexValue = seq.toString(16).uppercase().padStart(2, '0')
        return "5F3401$hexValue"
    }

    fun getIccDataTags(): List<String> {
        return listOf(
            "71",
            "72",
            "82",
            "84",
            "95",
            "9A",
            "9C",
            "5F2A",
            "5F3A",
            "9F02",
            "9F03",
            "9F06",
            "9F09",
            "9F10",
            "9F1A",
            "9F26",
            "9F27",
            "9F33",
            "9F34",
            "9F35",
            "9F36",
            "9F37",
            "9F41",
            "5F34",
            "9F6E",
        )
    }

    fun isCardExpired(expiryDate: String): Boolean {
        try {
            val dateFormat = SimpleDateFormat("yyMM")
            val currentDate = Date()
            val cardExpiry = dateFormat.parse(expiryDate)

            // Compare the card expiry date with the current date
            return cardExpiry.before(currentDate)
        } catch (e: Exception) {
            // Handle parsing or other exceptions
            return true // Consider the card expired if there's an error
        }
    }

    fun getDecryptedTMKFromHost(field53: String, ctmk: String): String? {
        val encryptedKey = field53.substring(0, 32) //This is the encrypted TMK from CTMS

        var plainKey: ByteArray? = null
        try {
            val bytesXORKeyComponents = ISOUtil.hex2byte(ctmk)
            val bytesEncryptedKeyFromCTMS = ISOUtil.hex2byte(encryptedKey)
            val cipherForKeyDecryption = TripleDESUtils(bytesXORKeyComponents)

            //decrypt
            plainKey = cipherForKeyDecryption.decode(bytesEncryptedKeyFromCTMS)
        } catch (ex: Exception) {
            Timber.tag(TAG)
                .e("getDecryptedTMKFromHost: Error (Decrypting TMK) - " + ex.message.toString())
        }

        return ISOUtil.byte2hex(plainKey)
    }

    fun getDecryptedKeyFromHost(field53: String, masterKey: String): String? {
        val encryptedKey = field53.substring(0, 32)

        var plainKey: ByteArray? = null

        try {
            val bytesXORKeyComponents = ISOUtil.hex2byte(masterKey)
            val bytesEncryptedKeyFromCTMS = ISOUtil.hex2byte(encryptedKey)
            val cipherForKeyDecryption = TripleDESUtils(bytesXORKeyComponents)

            //decrypt
            plainKey = cipherForKeyDecryption.decode(bytesEncryptedKeyFromCTMS)
        } catch (ex: Exception) {
            Timber.tag(TAG)
                .e("getDecryptedTSKFromHost: Error (Decrypting TSK) - " + ex.message.toString())
        }

        return ISOUtil.byte2hex(plainKey)
    }

    fun parseTLV(resp: String, Tag: String): String? {
        var resp = resp
        var data = ""
        var len = ""
        val nextTag = 0
        for (i in resp.indices) {
            val tag = resp.substring(nextTag, nextTag + Tag.length)
            if (tag == Tag) {
                len = resp.substring(Tag.length, Tag.length + 3)
                data = resp.substring(5, 5 + len.toInt())
                return data
            }
            len = resp.substring(2, 5)
            data = resp.substring(5, 5 + len.toInt())
            resp = resp.substring(data.length + 5)
        }
        return data
    }

    fun extractAmountFromField54(field54: String): Double {
        return if (field54.isNotEmpty()) {
            val f54 = field54.substring(9, 20).toDouble()
            val amount = f54 / 100
            amount
        } else 0.00
    }

    fun hexToAscii(hexStr: String?): String {
        if (hexStr.isNullOrEmpty() || hexStr.length % 2 != 0) {
            return ""
        }
        val output = StringBuilder("")
        var i = 0
        while (i < hexStr.length) {
            val str = hexStr.substring(i, i + 2)
            output.append(str.toInt(16).toChar())
            i += 2
        }
        return output.toString()
    }
}

fun String.toAscii(): String {
    var output = ""
    var s: String
    for (i in 0 until length / 2) {
        s = substring(i * 2, (i * 2) + 2)
        output += s.toInt(16).toChar()
    }
    return output
}

fun String.fromAscii(): String {
    var output = ""
    var s: String

    forEach { c ->
        s = c.code.toByte().toString(16)
        output += s
    }

    return output
}