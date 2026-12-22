// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Empfängerseite der PIN-Kopplung (`/pair-setup-pin`): SRP-6a mit SHA-1 und 2048 Bit in drei Schritten,
 * danach tauschen beide Seiten ihre Ed25519-Schlüssel per AES-GCM aus.
 */
internal class SrpPinServer(private val pin: String, private val identityKey: ByteArray) {
    sealed interface Result {
        class Reply(val values: Map<String, Any>) : Result
        class Paired(val values: Map<String, Any>, val senderKey: ByteArray) : Result
        data object WrongPin : Result
    }

    private val random = SecureRandom()
    private var user = ""
    private var salt = ByteArray(0)
    private var privateKey = BigInteger.ZERO
    private var publicKey = BigInteger.ZERO
    private var verifier = BigInteger.ZERO
    private var sessionKey: ByteArray? = null

    fun handle(message: Map<String, Any?>): Result = when {
        "epk" in message -> exchangeKeys(message.data("epk"), message.data("authTag"))
        "proof" in message -> checkProof(message.data("pk"), message.data("proof"))
        else -> begin(message["user"] as? String ?: "")
    }

    private fun begin(user: String): Result {
        this.user = user
        sessionKey = null
        // Das erste Byte darf nicht 0 sein, sonst kürzt es der Sender beim Umrechnen weg.
        salt = ByteArray(16).also { random.nextBytes(it); if (it[0].toInt() == 0) it[0] = 1 }
        val x = unsigned(sha1(salt, sha1("$user:$pin".toByteArray())))
        verifier = G.modPow(x, N)
        privateKey = BigInteger(256, random)
        val k = unsigned(sha1(padded(N), padded(G)))
        publicKey = k.multiply(verifier).add(G.modPow(privateKey, N)).mod(N)
        return Result.Reply(mapOf("pk" to bytes(publicKey), "salt" to salt))
    }

    private fun checkProof(theirKeyBytes: ByteArray, proof: ByteArray): Result {
        check(verifier.signum() != 0) { "Beweis vor dem ersten Schritt" }
        val theirKey = unsigned(theirKeyBytes)
        // Mit A = 0 wäre das Geheimnis ohne PIN bekannt.
        if (theirKey.mod(N).signum() == 0) return Result.WrongPin
        val u = unsigned(sha1(padded(theirKey), padded(publicKey)))
        val secret = bytes(theirKey.multiply(verifier.modPow(u, N)).modPow(privateKey, N))
        val key = sha1(secret, byteArrayOf(0, 0, 0, 0)) + sha1(secret, byteArrayOf(0, 0, 0, 1))

        val groupHash = sha1(bytes(N)).zip(sha1(bytes(G))) { a, b -> (a.toInt() xor b.toInt()).toByte() }.toByteArray()
        val expected = sha1(groupHash, sha1(user.toByteArray()), salt, bytes(theirKey), bytes(publicKey), key)
        if (!MessageDigest.isEqual(expected, proof)) return Result.WrongPin
        sessionKey = key
        return Result.Reply(mapOf("proof" to sha1(bytes(theirKey), proof, key)))
    }

    private fun exchangeKeys(encryptedKey: ByteArray, tag: ByteArray): Result {
        val session = checkNotNull(sessionKey) { "Schlüsseltausch vor dem Beweis" }
        val key = sha512("Pair-Setup-AES-Key".toByteArray(), session).copyOf(16)
        val iv = sha512("Pair-Setup-AES-IV".toByteArray(), session).copyOf(16)
        increment(iv)
        val senderKey = try {
            aesGcm(encrypt = false, key, iv, encryptedKey + tag)
        } catch (e: InvalidCipherTextException) {
            return Result.WrongPin
        }
        require(senderKey.size == 32) { "Sender-Schlüssel mit ${senderKey.size} Bytes" }
        increment(iv)
        val answer = aesGcm(encrypt = true, key, iv, identityKey)
        val split = answer.size - TAG_BYTES
        return Result.Paired(
            mapOf("epk" to answer.copyOf(split), "authTag" to answer.copyOfRange(split, answer.size)),
            senderKey,
        )
    }

    // BouncyCastle statt javax.crypto: Conscrypt auf Android nimmt für GCM nur 12 Bytes IV, Apple benutzt 16.
    private fun aesGcm(encrypt: Boolean, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(encrypt, AEADParameters(KeyParameter(key), TAG_BYTES * 8, iv))
        val output = ByteArray(cipher.getOutputSize(input.size))
        val written = cipher.processBytes(input, 0, input.size, output, 0)
        cipher.doFinal(output, written)
        return output
    }

    private fun increment(iv: ByteArray) {
        for (i in iv.indices.reversed()) if (++iv[i] != 0.toByte()) break
    }

    private fun Map<String, Any?>.data(name: String) =
        this[name] as? ByteArray ?: throw IllegalArgumentException("Feld $name fehlt")

    private fun sha1(vararg parts: ByteArray) = digest("SHA-1", *parts)

    private fun unsigned(value: ByteArray) = BigInteger(1, value)

    private fun bytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
    }

    private fun padded(value: BigInteger): ByteArray {
        val raw = bytes(value)
        return if (raw.size >= GROUP_BYTES) raw else ByteArray(GROUP_BYTES - raw.size) + raw
    }

    private companion object {
        const val GROUP_BYTES = 256
        const val TAG_BYTES = 16
        val G: BigInteger = BigInteger.valueOf(2)

        /** RFC 5054, 2048 Bit. */
        val N = BigInteger(
            "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050" +
                "A37329CBB4A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50" +
                "E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8" +
                "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773B" +
                "CA97B43A23FB801676BD207A436C6481F1D2B9078717461A5B9D32E688F87748" +
                "544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB3786160279004E57AE6" +
                "AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB6" +
                "94B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73",
            16,
        )
    }
}
