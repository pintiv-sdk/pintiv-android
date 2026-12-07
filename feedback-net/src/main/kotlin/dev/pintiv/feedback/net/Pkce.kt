package dev.pintiv.feedback.net

import java.security.MessageDigest
import java.security.SecureRandom

/** PKCE (RFC 7636, S256): a fresh verifier per sign-in and its challenge. */
internal class Pkce(randomSource: () -> SecureRandom = { SecureRandom() }) {
    /** Made at the first sign-in, never at configure (creating it can load the security providers). */
    private val random by lazy(randomSource)

    /** 32 random bytes, base64url without padding: 43 characters of `[A-Za-z0-9_-]`. */
    fun newVerifier(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64Url.encode(bytes)
    }

    companion object {
        /** base64url (no padding) of the verifier's SHA-256. */
        fun challenge(verifier: String): String =
            Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
}

/** base64url without padding (RFC 4648 §5). `java.util.Base64` needs API 26; the SDK supports 24. */
internal object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 3 <= bytes.size) {
            val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8) or (bytes[i + 2].toInt() and 0xff)
            out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = bytes[i].toInt() and 0xff shl 16
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
            }
            2 -> {
                val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8)
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63])
            }
        }
        return out.toString()
    }
}
