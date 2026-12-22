// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun digest(algorithm: String, vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance(algorithm).run {
        parts.forEach { update(it) }
        digest()
    }

internal fun sha512(vararg parts: ByteArray) = digest("SHA-512", *parts)

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

internal fun hexToBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/** Bei CTR sind Ver- und Entschlüsselung dieselbe Rechnung. */
internal fun aesCtr(key: ByteArray, iv: ByteArray): Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
}

/** Dauerhafte Ed25519-Identität des Empfängers. */
internal class Identity(seed: ByteArray) {
    private val privateKey = Ed25519PrivateKeyParameters(seed, 0)

    val publicKey: ByteArray = privateKey.generatePublicKey().encoded

    fun sign(message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, privateKey)
        update(message, 0, message.size)
        generateSignature()
    }
}

/** Schlüssel einer Sitzung, abgeleitet aus FairPlay-Schlüssel und pair-verify-Geheimnis. */
internal class SessionKeys(aesKey: ByteArray, sharedSecret: ByteArray, val audioIv: ByteArray) {
    val audioKey: ByteArray = sha512(aesKey, sharedSecret).copyOf(16)

    fun videoCipher(streamConnectionId: Long): Cipher {
        val id = java.lang.Long.toUnsignedString(streamConnectionId)
        return aesCtr(
            key = sha512("AirPlayStreamKey$id".toByteArray(), audioKey).copyOf(16),
            iv = sha512("AirPlayStreamIV$id".toByteArray(), audioKey).copyOf(16),
        )
    }
}
