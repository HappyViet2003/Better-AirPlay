// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom
import javax.crypto.Cipher

/** pair-setup und pair-verify einer RTSP-Verbindung. */
internal class PairingSession(
    private val identity: Identity,
    private val isAllowed: (senderKey: ByteArray) -> Boolean,
) {
    private class Exchange(val cipher: Cipher, val ourKey: ByteArray, val theirKey: ByteArray, val theirIdentity: ByteArray)

    private var exchange: Exchange? = null

    /** 32 Bytes X25519-Geheimnis, sobald der erste Schritt von pair-verify durch ist. */
    var sharedSecret: ByteArray? = null
        private set

    /** Der Sender hat bewiesen, dass ihm der (erlaubte) Schlüssel gehört. */
    var verified = false
        private set

    fun setup(body: ByteArray): ByteArray {
        require(body.size == 32) { "pair-setup mit ${body.size} Bytes" }
        return identity.publicKey
    }

    /** @return die Antwort oder null, wenn der Sender sich erst koppeln muss. */
    fun verify(body: ByteArray): ByteArray? {
        require(body.size == 68) { "pair-verify mit ${body.size} Bytes" }
        return if (body[0].toInt() == 1) begin(body) else finish(body)
    }

    private fun begin(body: ByteArray): ByteArray? {
        verified = false
        val theirKey = body.copyOfRange(4, 36)
        val theirIdentity = body.copyOfRange(36, 68)
        if (!isAllowed(theirIdentity)) return null

        val privateKey = X25519PrivateKeyParameters(SecureRandom())
        val ourKey = privateKey.generatePublicKey().encoded
        val secret = ByteArray(32)
        X25519Agreement().apply { init(privateKey) }.calculateAgreement(X25519PublicKeyParameters(theirKey, 0), secret, 0)
        val cipher = aesCtr(
            key = sha512("Pair-Verify-AES-Key".toByteArray(), secret).copyOf(16),
            iv = sha512("Pair-Verify-AES-IV".toByteArray(), secret).copyOf(16),
        )
        sharedSecret = secret
        exchange = Exchange(cipher, ourKey, theirKey, theirIdentity)
        return ourKey + cipher.update(identity.sign(ourKey + theirKey))
    }

    private fun finish(body: ByteArray): ByteArray? {
        val current = checkNotNull(exchange) { "pair-verify ohne ersten Schritt" }
        exchange = null
        // Derselbe Schlüsselstrom wie bei unserer Signatur läuft weiter.
        val signature = current.cipher.update(body, 4, 64)
        val message = current.theirKey + current.ourKey
        verified = Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(current.theirIdentity, 0))
            update(message, 0, message.size)
            verifySignature(signature)
        }
        if (!verified) {
            Log.w("pair-verify: Signatur passt nicht")
            sharedSecret = null
            return null
        }
        return ByteArray(0)
    }
}
