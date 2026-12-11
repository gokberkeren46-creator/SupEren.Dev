package com.gokberkeren.kendisunucum

import android.util.Base64
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic short-code resolver (AES-256-CBC + HMAC-SHA256 EtM).
 * Neither the short code nor the target URL exists in plaintext in the repository.
 */
object ShortCodeVault {

    private const val SALT = "SupEren.DepoRen.Vault.v3"
    private const val KDF_ROUNDS = 4096
    private const val IV_B64 = "SpEsfhW4Y9A59IJb4QxnpQ=="
    private const val CIPHER_B64 =
        "eW4EK4nl96wjhiy8ATQG7AZ0l2zixmAQdJ1okY+96QYWxNKho+Z/9c4bQkiq7JvNy/lpUJR61JI3pzGdA9jfZ8ruDTMr3wcTCcZBB8XXxXqhInZaiKlm07zly0IIqVnE"
    private const val TAG_B64 = "vbsWnz5BRnaccyYLOZVP74uM3AI/+T/Gcv4l58odOzg="

    private val memo = ConcurrentHashMap<String, String>()
    private const val MISS_SENTINEL = "__MISS__"

    fun tryResolve(rawInput: String?): String? {
        val code = rawInput?.trim().orEmpty()
        if (code.length !in 3..16 || code.startsWith("http", ignoreCase = true)) return null

        memo[code]?.let { cached ->
            return if (cached == MISS_SENTINEL) null else cached
        }

        val decrypted = try {
            val codeBytes = code.toByteArray(Charsets.UTF_8)
            val kdfMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(codeBytes, "HmacSHA256"))
            }
            var state = kdfMac.doFinal(SALT.toByteArray(Charsets.UTF_8))
            repeat(KDF_ROUNDS) {
                state = kdfMac.doFinal(state)
            }
            val encKey = kdfMac.doFinal(state + byteArrayOf(1))
            val macKey = kdfMac.doFinal(state + byteArrayOf(2))

            val iv = Base64.decode(IV_B64, Base64.DEFAULT)
            val cipherBytes = Base64.decode(CIPHER_B64, Base64.DEFAULT)
            val expectedTag = Base64.decode(TAG_B64, Base64.DEFAULT)

            val tagMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(macKey, "HmacSHA256"))
            }
            val computedTag = tagMac.doFinal(iv + cipherBytes)
            if (!MessageDigest.isEqual(computedTag, expectedTag)) {
                null
            } else {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
                val plainBytes = cipher.doFinal(cipherBytes)
                String(plainBytes, Charsets.UTF_8).takeIf { it.startsWith("https://") }
            }
        } catch (_: Throwable) {
            null
        }

        memo[code] = decrypted ?: MISS_SENTINEL
        return decrypted
    }
}
