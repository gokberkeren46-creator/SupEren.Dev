package com.gokberkeren.izlemegunlugu

import android.util.Base64
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object FirebaseVault {

    private const val SALT = "SupEren.Firebase.Vault.v1"
    private const val KDF_ROUNDS = 4096
    private const val IV_B64 = "eyTpEahcMPdinUWOGcMK1g=="
    private const val CIPHER_B64 =
        "5KO9C/3Szn5Xk5HfZXwiGcSBi9xWIeHrw0SNPttWZXvoDeruUjEucZXI/y/P5b1q+tRrcRguvf5JHNMQFoq0CCMoZChneCnyp9Kb+EwGUNk="
    private const val TAG_B64 = "0wbJLIDaG1oZC1cc3L4uI1tHEWzJcEMSN+hycmk44Zc="

    private val memo = ConcurrentHashMap<String, String>()
    private const val MISS = "__MISS__"

    fun tryResolve(rawInput: String?): String? {
        val code = rawInput?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (code.length !in 4..24 || code.startsWith("http")) return null
        memo[code]?.let { return if (it == MISS) null else it }

        val decrypted = try {
            val kdfMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(code.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            }
            var state = kdfMac.doFinal(SALT.toByteArray(Charsets.UTF_8))
            repeat(KDF_ROUNDS) { state = kdfMac.doFinal(state) }
            val encKey = kdfMac.doFinal(state + byteArrayOf(1))
            val macKey = kdfMac.doFinal(state + byteArrayOf(2))

            val iv = Base64.decode(IV_B64, Base64.DEFAULT)
            val cipherBytes = Base64.decode(CIPHER_B64, Base64.DEFAULT)
            val expectedTag = Base64.decode(TAG_B64, Base64.DEFAULT)

            val tagMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(macKey, "HmacSHA256"))
            }
            if (!MessageDigest.isEqual(tagMac.doFinal(iv + cipherBytes), expectedTag)) {
                null
            } else {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
                String(cipher.doFinal(cipherBytes), Charsets.UTF_8).trim().trimEnd('/')
                    .takeIf { it.startsWith("https://") }
            }
        } catch (_: Throwable) {
            null
        }

        memo[code] = decrypted ?: MISS
        return decrypted
    }
}
