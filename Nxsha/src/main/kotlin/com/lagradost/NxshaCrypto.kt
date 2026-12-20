package com.lagradost

import android.util.Base64
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object NxshaCrypto {
    // Passphrase lấy từ cấu hình người dùng cung cấp; hỗ trợ dự phòng qua NxshaConfig.PASSPHRASE_FALLBACKS / REMOTE_PASSPHRASE_URL
    private const val DEFAULT_PASSPHRASE =
        "ade88f5cd26319282b1500491a38a7c47af208c642a20c5966f009a7e7c66eb0"
    private const val LEGACY_PASSPHRASE =
        "38c8cd65d781936f4b9fe1fd985234fd7335699855051abf76ea3493bcfc0120"

    data class DecryptResult(val plain: String?, val badDecrypt: Boolean)

    @Volatile
    private var activeRequestPassphrase: String = DEFAULT_PASSPHRASE

    @Volatile
    private var activeResponsePassphrase: String = DEFAULT_PASSPHRASE

    private val extraPassphrases = CopyOnWriteArrayList<String>()
    private val remoteRefreshTried = AtomicBoolean(false)

    private fun candidatePassphrases(): List<String> {
        val ordered = LinkedHashSet<String>()
        if (activeResponsePassphrase.isNotBlank()) ordered.add(activeResponsePassphrase)
        NxshaConfig.RESPONSE_PASSPHRASE_FALLBACKS.filter { it.isNotBlank() }.forEach { ordered.add(it.trim()) }
        extraPassphrases.filter { it.isNotBlank() }.forEach { ordered.add(it) }
        NxshaConfig.PASSPHRASE_FALLBACKS.filter { it.isNotBlank() }.forEach { ordered.add(it.trim()) }
        if (activeRequestPassphrase.isNotBlank()) ordered.add(activeRequestPassphrase)
        ordered.add(DEFAULT_PASSPHRASE)
        ordered.add(LEGACY_PASSPHRASE)
        return ordered.toList()
    }

    /**
     * Tải danh sách passphrase dự phòng từ URL cấu hình riêng của người dùng (nếu có).
     * Hỗ trợ JSON {"passphrase":"..."}, {"passphrases":["..."]}, mảng JSON ["..."] hoặc text thuần.
     */
    suspend fun refreshRemotePassphrase(): Boolean {
        val url = NxshaConfig.REMOTE_PASSPHRASE_URL.trim()
        if (url.isBlank() || !remoteRefreshTried.compareAndSet(false, true)) return false
        return try {
            val raw = withTimeoutOrNull(6_000L) { app.get(url, timeout = 5L).text.trim() }.orEmpty()
            if (raw.isBlank()) return false
            val added = parsePassphrasePayload(raw)
            var changed = false
            for (p in added) {
                if (p.length >= 8 && !extraPassphrases.contains(p)) {
                    extraPassphrases.add(p)
                    changed = true
                }
            }
            if (changed) NxshaLogger.i("Crypto", "Đã nạp ${added.size} passphrase dự phòng từ cấu hình")
            changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxshaLogger.w("Crypto", "Không tải được passphrase dự phòng: ${e.message}")
            false
        }
    }

    private fun parsePassphrasePayload(raw: String): List<String> {
        val out = mutableListOf<String>()
        when {
            raw.startsWith("{") -> {
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
                obj.optString("passphrase").trim().takeIf { it.isNotBlank() }?.let { out.add(it) }
                obj.optString("response_passphrase").trim().takeIf { it.isNotBlank() }?.let { out.add(it) }
                val arr = obj.optJSONArray("passphrases")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { out.add(it) }
                    }
                }
            }
            raw.startsWith("[") -> {
                val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            }
            else -> {
                raw.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { out.add(it) }
            }
        }
        return out.distinct()
    }

    /** Giải mã chuỗi "U2FsdGVkX1..." theo định dạng CryptoJS.AES.encrypt(...).toString() */
    fun decrypt(hash: String): String? = decryptWithFallback(hash).plain

    fun decryptWithFallback(hash: String): DecryptResult {
        val raw = decodeSaltedBytes(hash) ?: return DecryptResult(null, badDecrypt = false)
        val salt = raw.copyOfRange(8, 16)
        val cipherBytes = raw.copyOfRange(16, raw.size)

        var lastErr: Exception? = null
        var sawBadDecrypt = false
        for (pass in candidatePassphrases()) {
            try {
                val (key, iv) = evpBytesToKey(pass.toByteArray(Charsets.UTF_8), salt, 32, 16)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
                activeResponsePassphrase = pass
                return DecryptResult(plain, badDecrypt = false)
            } catch (e: Exception) {
                lastErr = e
                val msg = e.message.orEmpty()
                if (msg.contains("BAD_DECRYPT", ignoreCase = true) ||
                    msg.contains("pad block", ignoreCase = true) ||
                    msg.contains("padding", ignoreCase = true)
                ) {
                    sawBadDecrypt = true
                }
            }
        }
        if (lastErr != null) {
            NxshaLogger.w("Crypto", "Giải mã lỗi (${candidatePassphrases().size} passphrase): ${lastErr.message}")
        }
        return DecryptResult(null, badDecrypt = sawBadDecrypt)
    }

    private fun decodeSaltedBytes(hash: String): ByteArray? = try {
        var b64 = hash.replace('-', '+').replace('_', '/')
        while (b64.length % 4 != 0) b64 += "="
        val raw = Base64.decode(b64, Base64.DEFAULT)
        if (raw.size <= 16 || String(raw, 0, 8, Charsets.US_ASCII) != "Salted__") {
            NxshaLogger.w("Crypto", "Không đúng định dạng Salted__")
            null
        } else raw
    } catch (e: Exception) {
        NxshaLogger.w("Crypto", "Base64 lỗi: ${e.message}")
        null
    }

    /** Mã hóa JSON thành chuỗi q theo cùng định dạng CryptoJS, dùng base64 URL-safe không có padding */
    fun encrypt(plain: String, passphrase: String = activeRequestPassphrase): String {
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt, 32, 16)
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
