package com.lagradost

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object NxshaCrypto {
    // Passphrase lấy từ bundle của site, có thể đổi khi site deploy lại
    private const val PASSPHRASE = "38c8cd65d781936f4b9fe1fd985234fd7335699855051abf76ea3493bcfc0120"

    /** Giải mã chuỗi "U2FsdGVkX1..." theo định dạng CryptoJS.AES.encrypt(...).toString() */
    fun decrypt(hash: String): String? {
        return try {
            var b64 = hash.replace('-', '+').replace('_', '/')
            while (b64.length % 4 != 0) b64 += "="
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size <= 16 || String(raw, 0, 8, Charsets.US_ASCII) != "Salted__") {
                NxshaLogger.w("Crypto", "Không đúng định dạng Salted__")
                return null
            }
            val salt = raw.copyOfRange(8, 16)
            val cipherBytes = raw.copyOfRange(16, raw.size)
            val (key, iv) = evpBytesToKey(PASSPHRASE.toByteArray(Charsets.UTF_8), salt, 32, 16)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            NxshaLogger.w("Crypto", "Giải mã lỗi: ${e.message}")
            null
        }
    }
    /** Mã hóa JSON thành chuỗi q theo cùng định dạng CryptoJS, dùng base64 URL-safe không có padding */
    fun encrypt(plain: String): String {
        val salt = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
        val (key, iv) = evpBytesToKey(PASSPHRASE.toByteArray(Charsets.UTF_8), salt, 32, 16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val all = "Salted__".toByteArray(Charsets.US_ASCII) + salt + body
        return Base64.encodeToString(all, Base64.NO_WRAP)
            .replace('+', '-')
            .replace('/', '_')
            .trimEnd('=')
    }

    // Tương đương OpenSSL EVP_BytesToKey với MD5, dùng bởi CryptoJS
    private fun evpBytesToKey(pass: ByteArray, salt: ByteArray, keyLen: Int, ivLen: Int): Pair<ByteArray, ByteArray> {
        val md5 = MessageDigest.getInstance("MD5")
        val out = ByteArrayOutputStream()
        var prev = ByteArray(0)
        while (out.size() < keyLen + ivLen) {
            md5.reset()
            md5.update(prev)
            md5.update(pass)
            md5.update(salt)
            prev = md5.digest()
            out.write(prev)
        }
        val all = out.toByteArray()
        return all.copyOfRange(0, keyLen) to all.copyOfRange(keyLen, keyLen + ivLen)
    }
}
