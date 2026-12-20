package dev.urgencia.app

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A signed, short-lived permission to open one session. */
data class Opening(val nonce: String, val expiresAt: Instant)

object SessionTokens {
    private val random = SecureRandom()
    private val sessionShape = Regex("[A-Za-z0-9_-]{43}")

    fun newSession(): String = randomText(32)

    /** The stored form of a session identifier, or null when the text cannot be one. */
    fun sessionDigest(session: String?): String? = session?.takeIf(sessionShape::matches)?.let { digest(it) }

    fun digest(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    /**
     * Signed with the key of the server, so a client cannot make the token of a cookie that it invented. A reload, a
     * restart or a replica gets the same value and nothing is stored.
     */
    fun csrf(key: ByteArray, session: String): String = sign(key, "csrf.$session")

    fun recovery(key: ByteArray, session: String): String = sign(key, "recovery.$session")

    fun issueOpening(key: ByteArray, expiresAt: Instant): String {
        val content = "${randomText(16)}.${expiresAt.epochSecond}"
        return "$content.${sign(key, "opening.$content")}"
    }

    fun readOpening(key: ByteArray, token: String?, now: Instant): Opening? {
        val (nonce, expiry, signature) = token?.split('.')?.takeIf { it.size == 3 } ?: return null
        if (!matches(sign(key, "opening.$nonce.$expiry"), signature)) return null
        return Opening(nonce, Instant.ofEpochSecond(expiry.toLong())).takeIf { now < it.expiresAt }
    }

    fun matches(expected: String, supplied: String?): Boolean =
        MessageDigest.isEqual(expected.toByteArray(), supplied.orEmpty().toByteArray())

    private fun randomText(size: Int): String = encode(ByteArray(size).also(random::nextBytes))

    private fun sign(key: ByteArray, content: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return encode(mac.doFinal(content.toByteArray()))
    }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
