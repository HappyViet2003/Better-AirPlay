package io.github.happyviet2003.betterairplay.simulator

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Die Krypto der Sender-Seite nutzt bewusst nur das JDK und nichts aus :core. So fällt ein Fehler im Empfänger
// auf, statt sich mit demselben Fehler im Sender aufzuheben.

private val random = SecureRandom()

internal fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

internal fun String.unhex() = ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }

private fun hash(algorithm: String, vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance(algorithm).run { parts.forEach(::update); digest() }

private fun key16(vararg parts: ByteArray) = hash("SHA-512", *parts).copyOf(16)

private fun aes(transformation: String, mode: Int, key: ByteArray, iv: ByteArray): Cipher =
    Cipher.getInstance(transformation).apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }

/** Vor dem rohen 32-Byte-Schlüssel steht in der X.509-Kodierung ein fester Kopf, der sich nur in der Kennung unterscheidet. */
private val ED25519_HEADER = "302a300506032b6570032100".unhex()
private val X25519_HEADER = "302a300506032b656e032100".unhex()

private fun KeyPair.rawPublic() = public.encoded.copyOfRange(12, 44)

/** Dauerhafter Schlüssel des Macs. Ein Empfänger mit PIN erkennt ihn beim nächsten Verbinden wieder. */
class SenderIdentity {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publicKey: ByteArray = keys.rawPublic()

    fun sign(message: ByteArray): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(keys.private)
        update(message)
        sign()
    }
}

/** Sender-Seite von pair-verify. */
internal class PairVerify(private val identity: SenderIdentity) {
    private val keys = KeyPairGenerator.getInstance("X25519").generateKeyPair()
    private val ourPublic = keys.rawPublic()
    private lateinit var theirPublic: ByteArray
    private lateinit var cipher: Cipher
    lateinit var sharedSecret: ByteArray
        private set

    fun message1() = byteArrayOf(1, 0, 0, 0) + ourPublic + identity.publicKey

    /** Prüft die Signatur des Empfängers und liefert unsere zweite Nachricht. */
    fun message2(reply: ByteArray, receiverIdentity: ByteArray): ByteArray {
        check(reply.size == 96) { "pair-verify M1: 96 Bytes erwartet, ${reply.size} erhalten" }
        theirPublic = reply.copyOf(32)
        sharedSecret = KeyAgreement.getInstance("X25519").run {
            init(keys.private)
            doPhase(KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(X25519_HEADER + theirPublic)), true)
            generateSecret()
        }
        // Ein Schlüsselstrom für beide Signaturen: erst ihre 64 Bytes, dann unsere.
        cipher = aes(
            "AES/CTR/NoPadding", Cipher.ENCRYPT_MODE,
            key16("Pair-Verify-AES-Key".toByteArray(), sharedSecret), key16("Pair-Verify-AES-IV".toByteArray(), sharedSecret),
        )
        val signature = cipher.update(reply, 32, 64)
        val valid = Signature.getInstance("Ed25519").run {
            initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_HEADER + receiverIdentity)))
            update(theirPublic + ourPublic)
            verify(signature)
        }
        check(valid) { "pair-verify: Signatur des Empfängers ist ungültig" }
        return byteArrayOf(0, 0, 0, 0) + cipher.update(identity.sign(ourPublic + theirPublic))
    }
}

/** Sender-Seite der Kopplung mit PIN: SRP-6a mit SHA-1 und 2048 Bit, Sitzungsschlüssel nach Apples Art. */
internal class PinPairing(private val user: String, private val pin: String) {
    private lateinit var sessionKey: ByteArray
    private lateinit var expectedProof: ByteArray

    /** @return Schlüssel A und Nachweis M1 */
    fun prove(salt: ByteArray, theirPublic: ByteArray): Pair<ByteArray, ByteArray> {
        val b = BigInteger(1, theirPublic)
        check(b.mod(N).signum() != 0) { "PIN-Kopplung: ungültiger Schlüssel des Empfängers" }
        var secret: BigInteger
        var a: BigInteger
        // Ein A mit führender Null wird je nach Gegenstelle verschieden gehasht, deshalb so lange würfeln, bis keine da ist.
        do {
            secret = BigInteger(256, random)
            a = G.modPow(secret, N)
        } while (a.unsigned().size != MODULUS_BYTES)
        val k = number(padded(N), padded(G))
        val u = number(padded(a), padded(b))
        val x = number(salt, hash("SHA-1", "$user:$pin".toByteArray()))
        val s = b.subtract(k.multiply(G.modPow(x, N))).mod(N).modPow(secret.add(u.multiply(x)), N).unsigned()
        sessionKey = hash("SHA-1", s, byteArrayOf(0, 0, 0, 0)) + hash("SHA-1", s, byteArrayOf(0, 0, 0, 1))

        val hashN = hash("SHA-1", N.unsigned())
        val hashG = hash("SHA-1", G.unsigned())
        val mixed = ByteArray(20) { (hashN[it].toInt() xor hashG[it].toInt()).toByte() }
        val proof = hash("SHA-1", mixed, hash("SHA-1", user.toByteArray()), salt, a.unsigned(), theirPublic, sessionKey)
        expectedProof = hash("SHA-1", a.unsigned(), proof, sessionKey)
        return a.unsigned() to proof
    }

    fun checkProof(proof: ByteArray) = check(proof.contentEquals(expectedProof)) { "PIN-Kopplung: Nachweis des Empfängers ist falsch" }

    /** Verschlüsselt unseren dauerhaften Schlüssel. @return Schlüsseltext und Prüfsumme */
    fun sealIdentity(identity: SenderIdentity): Pair<ByteArray, ByteArray> {
        val sealed = gcm(Cipher.ENCRYPT_MODE, 1).doFinal(identity.publicKey)
        return sealed.copyOf(32) to sealed.copyOfRange(32, 48)
    }

    fun openReceiverIdentity(encrypted: ByteArray, tag: ByteArray): ByteArray = try {
        gcm(Cipher.DECRYPT_MODE, 2).doFinal(encrypted + tag)
    } catch (e: GeneralSecurityException) {
        throw IllegalStateException("PIN-Kopplung: Schlüssel des Empfängers lässt sich nicht öffnen", e)
    }

    /** Der abgeleitete IV zählt vor jeder Nachricht um eins hoch. */
    private fun gcm(mode: Int, message: Long): Cipher {
        val iv = BigInteger(1, key16("Pair-Setup-AES-IV".toByteArray(), sessionKey)).add(BigInteger.valueOf(message)).toByteArray()
        val iv16 = ByteArray(16).also { for (i in 1..minOf(16, iv.size)) it[16 - i] = iv[iv.size - i] }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key16("Pair-Setup-AES-Key".toByteArray(), sessionKey), "AES"), GCMParameterSpec(128, iv16))
        }
    }

    private fun number(vararg parts: ByteArray) = BigInteger(1, hash("SHA-1", *parts))

    private fun BigInteger.unsigned(): ByteArray = toByteArray().let { if (it.size > 1 && it[0].toInt() == 0) it.copyOfRange(1, it.size) else it }

    private fun padded(value: BigInteger) = value.unsigned().let { ByteArray(MODULUS_BYTES - it.size) + it }

    private companion object {
        const val MODULUS_BYTES = 256
        val G: BigInteger = BigInteger.TWO

        /** 2048-Bit-Gruppe aus RFC 5054. */
        val N = BigInteger(
            "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050A37329CBB4A099ED8193E0757767A13D" +
                "D52312AB4B03310DCD7F48A9DA04FD50E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8" +
                "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773BCA97B43A23FB801676BD207A436C6481" +
                "F1D2B9078717461A5B9D32E688F87748544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB3786160279004E57AE6" +
                "AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB694B5C803D89F7AE435DE236D525F5475" +
                "9B65E372FCD68EF20FA7111F9E4AFF73",
            16,
        )
    }
}

/**
 * Feste FairPlay-Antwort samt passendem Schlüssel. Der Sender kann FairPlay nicht selbst rechnen, deshalb wurden diese
 * drei Werte einmalig mit der Bibliothek "playfair" bestimmt: `playfair(MESSAGE3, EKEY) == AES_KEY`.
 */
object FairPlayTriple {
    const val MODE = 3

    val MESSAGE1 = "46504c590301010000000004020003bb".unhex()

    val MESSAGE3 = (
        "46504c590301030000000098038f1a9c07dbdd76de2a99062b6ddf6c80401870918c6e6b9f8116a3a853606850b480ef8d141af1169b8f0389e2" +
            "0ab45f75496990092cf7057dff05c2938720cf6bce9bebc3ae2cf0f01f48059b423a853d2905b2586cff1a7b6d2ac5f36651245137e7b9a0" +
            "f29f856322ca3651df740dcf923e913188faf5b13a084a2b5773659e95cb8e633cc0ed2b6f83b5ba39dd0d655b0cc34cd860"
        ).unhex()

    val EKEY = (
        "46504c59010201000000003c00000000b0583c9ae9f3b0ffaa8abf3f03c4e609407fde6b198fa8ea9e355c65e161b2aa60a84dd53903cb6d0c4d" +
            "8e3daf7a47f295984779fb888516"
        ).unhex()

    val AES_KEY = "a919a6a3dab5c508f15a6dbdb9815e06".unhex()
}

/** Verschlüsselung von Bild und Ton einer Sitzung. */
internal class StreamCrypto(private val sharedSecret: ByteArray) {
    val audioIv = randomBytes(16)
    private val mixedKey = key16(FairPlayTriple.AES_KEY, sharedSecret)

    /** Ein Schlüsselstrom für alle Bilder des Streams, auch über eine neue Verbindung hinweg. */
    fun videoCipher(streamConnectionId: Long): Cipher {
        val id = streamConnectionId.toULong().toString()
        return aes(
            "AES/CTR/NoPadding", Cipher.ENCRYPT_MODE,
            key16("AirPlayStreamKey$id".toByteArray(), mixedKey), key16("AirPlayStreamIV$id".toByteArray(), mixedKey),
        )
    }

    /** Jedes Paket beginnt neu beim IV. Der Rest hinter dem letzten vollen Block bleibt unverschlüsselt. */
    fun encryptAudio(payload: ByteArray): ByteArray {
        val full = payload.size / 16 * 16
        return aes("AES/CBC/NoPadding", Cipher.ENCRYPT_MODE, mixedKey, audioIv).doFinal(payload, 0, full) + payload.copyOfRange(full, payload.size)
    }
}
