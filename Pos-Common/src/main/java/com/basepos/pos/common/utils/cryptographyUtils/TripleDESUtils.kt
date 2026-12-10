package com.basepos.pos.common.utils.cryptographyUtils

import com.basepos.pos.common.utils.HexUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * @Author: ifechukwu.udorji
 * @Date: 6/3/2024
 */
class TripleDESUtils(key: ByteArray) {
    private var encrypter: Cipher? = null
    private var decrypter: Cipher? = null

    init {
        Security.addProvider(BouncyCastleProvider())

        val algorithm = "DESede"
        // Java/BC DESede expects 24-byte keys. Double-length (16-byte) MK/SK keys
        // are expanded as K1|K2|K1 so encrypt matches DSpread hardware.
        val key24 = expandTo24Bytes(key)
        val keySpec = SecretKeySpec(key24, algorithm)
        val bouncyCastleProvider = "BC"
        val tripleDesTransformation = "DESede/ECB/Nopadding"

        encrypter = Cipher.getInstance(tripleDesTransformation, bouncyCastleProvider)
        encrypter!!.init(Cipher.ENCRYPT_MODE, keySpec)

        decrypter = Cipher.getInstance(tripleDesTransformation, bouncyCastleProvider)
        decrypter!!.init(Cipher.DECRYPT_MODE, keySpec)
    }

    fun encode(input: ByteArray?): ByteArray? {
        return encrypter!!.doFinal(input)
    }

    fun decode(input: ByteArray?): ByteArray? {
        return decrypter!!.doFinal(input)
    }

    fun getKCV(): String {
        val encrypted = encrypter!!.doFinal(HexUtils.hexStringToByte("0000000000000000"))
        return HexUtils.byteArrayToHexString(encrypted)
    }

    companion object {
        fun expandTo24Bytes(key: ByteArray): ByteArray {
            return when (key.size) {
                24 -> key
                16 -> key + key.copyOfRange(0, 8)
                8 -> key + key + key
                else -> key
            }
        }
    }
}