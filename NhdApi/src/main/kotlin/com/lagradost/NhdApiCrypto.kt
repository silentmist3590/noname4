package com.lagradost

import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Bộ giải mã theo cấu trúc NxshaCrypto.kt:
 * - Base64 / URL-safe Base64 / Hex / ROT13 / XOR
 * - CryptoJS OpenSSL "Salted__" (AES-256-CBC + EVP_BytesToKey MD5)
 * - AES-CBC / AES-GCM
 * - Dean Edwards JS Packer unpacker
 * - Đọc remote passphrase JSON nếu cấu hình REMOTE_PASSPHRASE_URL
 */
object NhdApiCrypto {
    @Volatile
    private var cachedRemotePassphrase: String? = null

    fun fetchRemotePassphrase(): String? {
        cachedRemotePassphrase?.let { return it }
        val url = NhdApiConfig.REMOTE_PASSPHRASE_URL.trim()
        if (url.isBlank()) return null
        return runCatching {
            val (_, body) = run {
                val req = okhttp3.Request.Builder().url(url).get().build()
                CloudflareHelper.safeClient.newCall(req).execute().use { r ->
                    r.code to r.body?.string().orEmpty()
                }
            }
            val trimmed = body.trim()
            val value = if (trimmed.startsWith("{")) {
                JSONObject(trimmed).optString("passphrase", "").trim()
            } else {
                trimmed
            }
            value.takeIf { it.isNotBlank() }?.also { cachedRemotePassphrase = it }
        }.getOrNull()
    }

    fun decodeBase64(input: String): String = runCatching {
        val norm = input.trim().replace("-", "+").replace("_", "/")
        val padded = norm + "=".repeat((4 - norm.length % 4) % 4)
        String(Base64.decode(padded, Base64.DEFAULT), StandardCharsets.UTF_8)
    }.getOrDefault("")

    fun decodeBase64Bytes(input: String): ByteArray {
        val norm = input.trim().replace("-", "+").replace("_", "/")
        val padded = norm + "=".repeat((4 - norm.length % 4) % 4)
        return Base64.decode(padded, Base64.DEFAULT)
    }

    fun decodeHex(input: String): String = runCatching {
        val clean = input.replace(Regex("[^0-9a-fA-F]"), "")
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        String(out, StandardCharsets.UTF_8)
    }.getOrDefault("")

    fun decodeRot13(input: String): String = buildString(input.length) {
        for (ch in input) {
            when (ch) {
                in 'a'..'z' -> append('a' + (ch - 'a' + 13) % 26)
                in 'A'..'Z' -> append('A' + (ch - 'A' + 13) % 26)
                else -> append(ch)
            }
        }
    }

    fun decodeXor(input: String, key: String, inputIsHex: Boolean = false): String {
        if (key.isEmpty()) return input
        val source = if (inputIsHex) decodeHex(input) else input
        val sb = StringBuilder(source.length)
        for (i in source.indices) sb.append((source[i].code xor key[i % key.length].code).toChar())
        return sb.toString()
    }

    fun decryptCryptoJsSalted(base64Payload: String, passphrase: String): String? = runCatching {
        val raw = decodeBase64Bytes(base64Payload)
        if (raw.size < 32) return null
        if (String(raw.copyOfRange(0, 8), StandardCharsets.US_ASCII) != "Salted__") return null

        val salt = raw.copyOfRange(8, 16)
        val cipherBytes = raw.copyOfRange(16, raw.size)
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(StandardCharsets.UTF_8), salt, 32, 16)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val text = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        NhdApiLogger.stage("DECRYPT", "AES Salted__ OK (len=${text.length})")
        text
    }.onFailure {
        NhdApiLogger.stage("DECRYPT", "AES Salted__ thất bại", it)
    }.getOrNull()

    fun decryptAesCbc(base64Cipher: String, keyBytes: ByteArray, ivBytes: ByteArray): String? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        String(cipher.doFinal(decodeBase64Bytes(base64Cipher)), StandardCharsets.UTF_8)
    }.getOrNull()

    fun decryptAesGcm(base64Cipher: String, keyBytes: ByteArray, ivBytes: ByteArray): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
        String(cipher.doFinal(decodeBase64Bytes(base64Cipher)), StandardCharsets.UTF_8)
    }.getOrNull()

    private fun evpBytesToKey(password: ByteArray, salt: ByteArray, keyLen: Int, ivLen: Int): Pair<ByteArray, ByteArray> {
        val md5 = MessageDigest.getInstance("MD5")
        val needed = keyLen + ivLen
        val result = ByteArray(needed)
        var filled = 0
        var prev = ByteArray(0)
        while (filled < needed) {
            md5.reset()
            if (prev.isNotEmpty()) md5.update(prev)
            md5.update(password)
            md5.update(salt)
            val digest = md5.digest()
            val toCopy = minOf(digest.size, needed - filled)
            System.arraycopy(digest, 0, result, filled, toCopy)
            filled += toCopy
            prev = digest
        }
        return result.copyOfRange(0, keyLen) to result.copyOfRange(keyLen, needed)
    }

    fun unpackJsPacker(packedJs: String): String? = runCatching {
        val regex = Regex("""\}\(\s*['"]([\s\S]*?)['"]\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*['"]([\s\S]*?)['"]\.split\(['"]\|['"]\)""")
        val m = regex.find(packedJs) ?: return null
        val payload = m.groupValues[1]
        val radix = m.groupValues[2].toInt()
        val count = m.groupValues[3].toInt()
        val symtab = m.groupValues[4].split("|")
        if (radix !in 2..62) return null

        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun encodeBase(num: Int): String {
            if (num == 0) return "0"
            var n = num
            val sb = StringBuilder()
            while (n > 0) { sb.append(alphabet[n % radix]); n /= radix }
            return sb.reverse().toString()
        }

        val dict = HashMap<String, String>(maxOf(count, symtab.size))
        for (i in 0 until maxOf(count, symtab.size)) {
            val k = encodeBase(i)
            val v = symtab.getOrNull(i)
            dict[k] = if (!v.isNullOrEmpty()) v else k
        }
        val unpacked = Regex("\\b[0-9a-zA-Z]+\\b").replace(payload) { dict[it.value] ?: it.value }
        NhdApiLogger.stage("DECRYPT", "Unpack JS Packer OK (len=${unpacked.length})")
        unpacked
    }.getOrNull()

    fun autoExtractHiddenUrls(rawHtmlOrJs: String, extraPasses: List<String> = emptyList()): List<String> {
        val found = LinkedHashSet<String>()
        val urlRegex = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4|mpd|ts|png|jpg|jpeg|webp|txt)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
        urlRegex.findAll(rawHtmlOrJs).forEach { found.add(it.value.replace("\\/", "/")) }

        if (rawHtmlOrJs.contains("eval(function(p,a,c,k,e,")) {
            unpackJsPacker(rawHtmlOrJs)?.let { u ->
                urlRegex.findAll(u).forEach { found.add(it.value.replace("\\/", "/")) }
            }
        }

        val passes = buildList {
            fetchRemotePassphrase()?.let { add(it) }
            addAll(NhdApiConfig.PASSPHRASE_FALLBACKS)
            addAll(NhdApiConfig.RESPONSE_PASSPHRASE_FALLBACKS)
            addAll(extraPasses)
        }.filter { it.isNotBlank() }.distinct()

        Regex("""["']([A-Za-z0-9+/=_-]{40,})["']""").findAll(rawHtmlOrJs).take(12).forEach { m ->
            val candidate = m.groupValues[1]
            val plain = decodeBase64(candidate)
            if (plain.contains("http")) urlRegex.findAll(plain).forEach { found.add(it.value.replace("\\/", "/")) }
            if (plain.startsWith("Salted__") || candidate.startsWith("U2FsdGVkX1")) {
                passes.forEach { pass ->
                    decryptCryptoJsSalted(candidate, pass)?.let { dec ->
                        urlRegex.findAll(dec).forEach { found.add(it.value.replace("\\/", "/")) }
                    }
                }
            }
        }
        return found.toList()
    }
}
