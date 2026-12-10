package com.basepos.pos.common.utils.cryptographyUtils

import com.basepos.pos.common.utils.HexUtils
import com.basepos.pos.common.utils.ISOUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import timber.log.Timber
import java.security.Security
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * ANSI X9.24-1 3DES DUKPT helpers aligned with DSpread SDK decryption samples.
 */
object DukptUtils {
    private const val KEY_REGISTER_BITMASK = "C0C0C0C000000000C0C0C0C000000000"
    private val ZERO_IV = ByteArray(8)

    init {
        Security.addProvider(BouncyCastleProvider())
    }

    fun deriveIpek(bdkHex: String, ksnHex: String): String? {
        val ksnBytes = HexUtils.hexStringToByte(ksnHex) ?: return null
        if (ksnBytes.size < 8) return null
        val maskedKsn = ksnBytes.copyOf()
        if (maskedKsn.size >= 10) {
            maskedKsn[7] = (maskedKsn[7].toInt() and 0xE0).toByte()
            maskedKsn[8] = 0
            maskedKsn[9] = 0
        }
        val maskedKsnHex = HexUtils.byteArrayToHexString(maskedKsn.copyOf(8))
        val leftIpek = tripleDesEcbEncrypt(bdkHex, maskedKsnHex) ?: return null
        val bdkXored = xorHex(bdkHex, KEY_REGISTER_BITMASK)
        val rightIpek = tripleDesEcbEncrypt(bdkXored, maskedKsnHex) ?: return null
        return leftIpek + rightIpek
    }

    fun deriveSessionKey(ipekHex: String, ksnHex: String): String? {
        val ksnBytes = HexUtils.hexStringToByte(ksnHex) ?: return null
        if (ksnBytes.size < 10) return null
        val counter = ((ksnBytes[7].toInt() and 0x1F) shl 16) or
            ((ksnBytes[8].toInt() and 0xFF) shl 8) or
            (ksnBytes[9].toInt() and 0xFF)

        val baseKsn = ksnBytes.copyOf()
        baseKsn[7] = (baseKsn[7].toInt() and 0xE0).toByte()
        baseKsn[8] = 0
        baseKsn[9] = 0

        var currentKey = ipekHex
        var currentKsn = baseKsn.copyOf()
        var shiftReg = 0x100000
        while (shiftReg > 0) {
            if ((counter and shiftReg) != 0) {
                val bitPos = 21 - Integer.numberOfTrailingZeros(Integer.highestOneBit(shiftReg))
                val byteIndex = 7 + (bitPos / 8)
                val bitIndex = 7 - (bitPos % 8)
                if (byteIndex < currentKsn.size) {
                    currentKsn[byteIndex] =
                        (currentKsn[byteIndex].toInt() or (1 shl bitIndex)).toByte()
                }
                currentKey = deriveKey(
                    currentKey,
                    HexUtils.byteArrayToHexString(currentKsn.copyOf(8)),
                ) ?: return null
            }
            shiftReg = shiftReg shr 1
        }
        return currentKey
    }

    /** DSpread track2 decrypt uses DATA_KEY_VARIANT (XOR bytes 5 and 13). */
    fun getDataKeyVariant(ipekHex: String, ksnHex: String): ByteArray? {
        val sessionKey = deriveSessionKey(ipekHex, ksnHex) ?: return null
        val key = HexUtils.hexStringToByte(sessionKey) ?: return null
        val variant = key.copyOf()
        variant[5] = (variant[5].toInt() xor 0xFF).toByte()
        variant[13] = (variant[13].toInt() xor 0xFF).toByte()
        return variant
    }

    /** DSpread C2 online-message decrypt uses TDES_ECB(DATA_KEY_VARIANT, DATA_KEY_VARIANT). */
    fun getDataKey(ipekHex: String, ksnHex: String): ByteArray? {
        val variant = getDataKeyVariant(ipekHex, ksnHex) ?: return null
        return tripleDesEcbEncrypt(variant, variant)
    }

    fun decryptTrack2Cbc(bdkHex: String, ksnHex: String, cipherHex: String): String? {
        val ipek = deriveIpek(bdkHex, ksnHex) ?: return null
        val key = getDataKeyVariant(ipek, ksnHex) ?: return null
        val plain = tripleDesCbcDecrypt(key, cipherHex) ?: run {
            Timber.w("DUKPT track2 CBC decrypt failed cipherLen=%s", cipherHex.length)
            return null
        }
        return parseTrack2FromPlainBytes(plain, "dukpt-track2")
    }

    fun decryptOnlineMessageCbc(bdkHex: String, ksnHex: String, cipherHex: String): ByteArray? {
        val ipek = deriveIpek(bdkHex, ksnHex) ?: return null
        val key = getDataKey(ipek, ksnHex) ?: return null
        return tripleDesCbcDecrypt(key, cipherHex) ?: run {
            Timber.w("DUKPT online-msg CBC decrypt failed cipherLen=%s", cipherHex.length)
            null
        }
    }

    fun findTrack2InDecryptedOnlineMessage(plainHex: String): String? {
        val normalized = plainHex.uppercase()
        scanTag57InHex(normalized)?.let { return it }
        TLVParserLite.parse(normalized).forEach { tlv ->
            if (tlv.tag == "70" || tlv.tag == "57") {
                if (tlv.tag == "57") {
                    ISOUtils.convertEmvTrack2EquivalentToIso(tlv.value)
                        ?.takeIf { ISOUtils.isUsableTrack2(it) }
                        ?.let { return ISOUtils.formatTrack2ForXpp(it) }
                } else {
                    scanTag57InHex(tlv.value)?.let { return it }
                }
            }
        }
        return null
    }

    private fun parseTrack2FromPlainBytes(bytes: ByteArray, source: String): String? {
        val hex = HexUtils.byteArrayToHexString(bytes).uppercase().trimEnd('F', 'f', '0')
        ISOUtils.convertEmvTrack2EquivalentToIso(hex)
            ?.takeIf { ISOUtils.isUsableTrack2(it) }
            ?.let {
                Timber.d("DUKPT track2 (%s): %s", source, it)
                return ISOUtils.formatTrack2ForXpp(it)
            }
        val ascii = bytes.map { (it.toInt() and 0xFF).toChar() }.joinToString("").trimEnd('\u0000', 'F', 'f')
        Regex("(\\d{13,19}D\\d{4}\\d{3}[0-9A-F]*)")
            .find(ascii)
            ?.value
            ?.let { ISOUtils.formatTrack2ForXpp(it) }
            ?.takeIf { ISOUtils.isUsableTrack2(it) }
            ?.let {
                Timber.d("DUKPT track2 ASCII (%s): %s", source, it)
                return it
            }
        return null
    }

    private fun scanTag57InHex(hex: String): String? {
        var index = 0
        while (index + 4 < hex.length) {
            if (hex.substring(index, index + 2) == "57") {
                val len = hex.substring(index + 2, index + 4).toIntOrNull(16) ?: break
                val valueStart = index + 4
                val valueEnd = valueStart + len * 2
                if (valueEnd <= hex.length) {
                    val value = hex.substring(valueStart, valueEnd)
                    ISOUtils.convertEmvTrack2EquivalentToIso(value)
                        ?.takeIf { ISOUtils.isUsableTrack2(it) }
                        ?.let { return ISOUtils.formatTrack2ForXpp(it) }
                }
            }
            index += 2
        }
        return null
    }

    private fun deriveKey(keyHex: String, dataHex: String): String? {
        val keyXored = xorHex(keyHex, KEY_REGISTER_BITMASK)
        val rightData = dataHex.takeLast(16).padStart(16, '0')
        val leftKey = keyHex.take(16)
        val rightKey = keyHex.drop(16).take(16)
        val curKeyLeft = xorHex(rightData, rightKey)
        val encLeft = desEcbEncrypt(leftKey, curKeyLeft) ?: return null
        val newLeft = xorHex(encLeft, rightKey)

        val leftKeyXored = keyXored.take(16)
        val rightKeyXored = keyXored.drop(16).take(16)
        val curKeyRight = xorHex(rightData, rightKeyXored)
        val encRight = desEcbEncrypt(leftKeyXored, curKeyRight) ?: return null
        val newRight = xorHex(encRight, rightKeyXored)
        return newLeft + newRight
    }

    private fun desEcbEncrypt(keyHex: String, dataHex: String): String? {
        val keyBytes = HexUtils.hexStringToByte(keyHex.take(16)) ?: return null
        val dataBytes = HexUtils.hexStringToByte(dataHex.take(16)) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("DES/ECB/NoPadding", "BC")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "DES"))
            HexUtils.byteArrayToHexString(cipher.doFinal(dataBytes))
        }.getOrNull()
    }

    private fun tripleDesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray? {
        return runCatching {
            val fullKey = if (key.size == 16) key + key.copyOfRange(0, 8) else key
            val cipher = Cipher.getInstance("DESede/ECB/NoPadding", "BC")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fullKey, "DESede"))
            cipher.doFinal(data.copyOf(8))
        }.getOrNull()
    }

    private fun tripleDesEcbEncrypt(keyHex: String, dataHex: String): String? {
        val keyBytes = HexUtils.hexStringToByte(keyHex) ?: return null
        val dataBytes = HexUtils.hexStringToByte(dataHex.take(16)) ?: return null
        val fullKey = if (keyBytes.size == 16) keyBytes + keyBytes.copyOfRange(0, 8) else keyBytes
        return runCatching {
            val cipher = Cipher.getInstance("DESede/ECB/NoPadding", "BC")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fullKey, "DESede"))
            HexUtils.byteArrayToHexString(cipher.doFinal(dataBytes))
        }.getOrNull()
    }

    private fun tripleDesCbcDecrypt(key: ByteArray, cipherHex: String): ByteArray? {
        val cipherBytes = HexUtils.hexStringToByte(cipherHex) ?: return null
        if (cipherBytes.isEmpty() || cipherBytes.size % 8 != 0) return null
        val fullKey = if (key.size == 16) key + key.copyOfRange(0, 8) else key
        return runCatching {
            val cipher = Cipher.getInstance("DESede/CBC/NoPadding", "BC")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(fullKey, "DESede"),
                IvParameterSpec(ZERO_IV),
            )
            cipher.doFinal(cipherBytes)
        }.getOrNull()
    }

    private fun xorHex(a: String, b: String): String {
        val aBytes = HexUtils.hexStringToByte(a) ?: ByteArray(0)
        val bBytes = HexUtils.hexStringToByte(b) ?: ByteArray(0)
        val result = ByteArray(maxOf(aBytes.size, bBytes.size))
        for (i in result.indices) {
            val av = if (i < aBytes.size) aBytes[i].toInt() and 0xFF else 0
            val bv = if (i < bBytes.size) bBytes[i].toInt() and 0xFF else 0
            result[i] = (av xor bv).toByte()
        }
        return HexUtils.byteArrayToHexString(result)
    }

    private data class SimpleTlv(val tag: String, val value: String)

    private object TLVParserLite {
        fun parse(hex: String): List<SimpleTlv> {
            val data = HexUtils.hexStringToByte(hex) ?: return emptyList()
            val result = mutableListOf<SimpleTlv>()
            var index = 0
            while (index + 2 <= data.size) {
                val tagStart = index
                val tag: Int
                if ((data[index].toInt() and 0x1F) == 0x1F) {
                    var last = index + 1
                    while (last < data.size && (data[last].toInt() and 0x80) == 0x80) last++
                    index = last + 1
                    tag = ((data[tagStart].toInt() and 0xFF) shl 8) or (data[tagStart + 1].toInt() and 0xFF)
                } else {
                    tag = data[index].toInt() and 0xFF
                    index++
                }
                if (index >= data.size) break
                val length = data[index].toInt() and 0xFF
                index++
                if (index + length > data.size) break
                val value = data.copyOfRange(index, index + length)
                    .joinToString("") { byte ->
                        ((byte.toInt() and 0xFF) + 0x100).toString(16).substring(1)
                    }
                    .uppercase()
                result.add(SimpleTlv(tag.toString(16).uppercase().padStart(2, '0'), value))
                index += length
            }
            return result
        }
    }
}
