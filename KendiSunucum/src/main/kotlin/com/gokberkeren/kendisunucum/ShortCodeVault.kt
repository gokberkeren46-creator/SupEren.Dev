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
 * Neither the short code, target bridge URL, nor Drive root folder ID exists in plaintext in the repository.
 */
object ShortCodeVault {

    private const val SALT = "SupEren.DepoRen.Vault.v4"
    private const val KDF_ROUNDS = 4096
    private const val IV_B64 = "BoGI31svDXo4aABCJkA2zg=="
    private const val CIPHER_B64 =
        "0ece/hS1Pgja2Unz9oINWAQ2owWHR6dxHbXOIvQv4wqMfEBfERgvq+AYm22/gpzPVmj7LrskEKwqoXQa95lqgjzbJOqzOAxNCo5SzhD9mIWtWZ/Jyu6RhlKQiUppO9gf/C6oYZvMiHBgYHk4tXo3pNja87DSs4rxo4qGiaUOBlQ3M1Pkw6XR1MPIp5dtd8nOckrRny/fIljquwbW1VOheHTFxJ6PyIfyio1R6HnOY9s="
    private const val TAG_B64 = "nwJUCA5kooC7L7nUwrcMuVEXnpg/VFMezKEgiywM0mo="

    private val memo = ConcurrentHashMap<String, String>()
    private const val MISS_SENTINEL = "__MISS__"

    private fun decryptRaw(rawInput: String?): String? {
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

    fun tryResolve(rawInput: String?): String? =
        decryptRaw(rawInput)?.substringBefore('|')?.takeIf { it.startsWith("https://") }

    fun tryResolveRootFolderId(rawInput: String?): String? =
        decryptRaw(rawInput)?.substringAfter('|', "")?.trim()?.takeIf { it.length >= 15 }
}
