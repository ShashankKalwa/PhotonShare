package app.photonshare.protocol

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class TurboKeys(
    val salt: ByteArray,
    val sessionKey: ByteArray,
    val sasCode: String
)

data class OpticalKeys(
    val segmentKey: ByteArray,
    val manifestKey: ByteArray
)

object ProtocolCrypto {
    private val rng = SecureRandom()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { rng.nextBytes(it) }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = toHex(sha256(data))

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prkMac = Mac.getInstance("HmacSHA256")
        prkMac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = prkMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))

        val okm = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            expandMac.reset()
            expandMac.update(t)
            expandMac.update(info)
            expandMac.update(counter.toByte())
            t = expandMac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, okm, offset, copyLen)
            offset += copyLen
            counter++
        }
        return okm
    }

    // Fixed ASN.1 DER SubjectPublicKeyInfo header for P-256 (secp256r1) uncompressed point (65 bytes)
    private val P256_SPKI_PREFIX = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01,
        0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00
    )

    fun generateEcdhKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        return kpg.generateKeyPair()
    }

    /**
     * Exports a P-256 public key as the 65-byte uncompressed SEC1 point (0x04 || X || Y)
     * matching Web Crypto `exportKey('raw', publicKey)` for cross-platform pairing.
     */
    fun exportEcdhPublicKeyRaw(publicKey: java.security.PublicKey): ByteArray {
        val spki = publicKey.encoded
        if (spki.size == 91 && spki[26].toInt() == 0x04) {
            return spki.copyOfRange(26, 91)
        }
        return spki
    }

    /**
     * Accepts either a 65-byte raw uncompressed SEC1 point (Web Crypto) or a 91-byte X.509 SPKI DER key.
     */
    fun deriveEcdhSharedSecret(privateKey: java.security.PrivateKey, peerPubKeyBytes: ByteArray): ByteArray {
        val spkiBytes = if (peerPubKeyBytes.size == 65 && peerPubKeyBytes[0].toInt() == 0x04) {
            P256_SPKI_PREFIX + peerPubKeyBytes
        } else {
            peerPubKeyBytes
        }
        val kf = KeyFactory.getInstance("EC")
        val peerPub = kf.generatePublic(X509EncodedKeySpec(spkiBytes))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPub, true)
        return ka.generateSecret()
    }

    fun deriveTurboKeys(ecdhSecret: ByteArray, qrSecret: ByteArray, transferId: ByteArray): TurboKeys {
        val ikm = ecdhSecret + qrSecret
        val salt = sha256("PhotonShare-v1-salt".toByteArray(Charsets.UTF_8) + transferId)
        val sessionKey = hkdfSha256(
            ikm,
            salt,
            "PhotonShare-v1-turbo-enc".toByteArray(Charsets.UTF_8) + transferId,
            32
        )
        val sasBytes = hkdfSha256(
            ikm,
            salt,
            "PhotonShare-v1-turbo-sas".toByteArray(Charsets.UTF_8) + transferId,
            4
        )
        val rawInt = ByteBuffer.wrap(sasBytes).order(ByteOrder.BIG_ENDIAN).int and 0x7fffffff
        val sasCode = (rawInt % 1_000_000).toString().padStart(6, '0')
        return TurboKeys(salt, sessionKey, sasCode)
    }

    fun deriveOpticalKeysFromRaw(kdfOut: ByteArray, salt: ByteArray, transferId: ByteArray): OpticalKeys {
        val segKey = hkdfSha256(
            kdfOut,
            salt,
            "PhotonShare-v1-optical-seg".toByteArray(Charsets.UTF_8) + transferId,
            32
        )
        val manKey = hkdfSha256(
            kdfOut,
            salt,
            "PhotonShare-v1-optical-manifest".toByteArray(Charsets.UTF_8) + transferId,
            32
        )
        return OpticalKeys(segKey, manKey)
    }

    fun deriveOpticalKeysFromPassphrase(
        passphrase: String,
        salt: ByteArray,
        transferId: ByteArray,
        memoryKiB: Int = 65536,
        iterations: Int = 2,
        parallelism: Int = 1
    ): OpticalKeys {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(iterations)
            .withMemoryAsKB(memoryKiB)
            .withParallelism(parallelism)
            .withSalt(salt)
            .build()
        val gen = Argon2BytesGenerator()
        gen.init(params)
        val passBytes = passphrase.toByteArray(Charsets.UTF_8)
        val out = ByteArray(32)
        return try {
            gen.generateBytes(passBytes, out)
            deriveOpticalKeysFromRaw(out, salt, transferId)
        } finally {
            passBytes.fill(0)
            out.fill(0)
        }
    }

    fun makeTurboNonce(direction: String, seq: ULong): ByteArray {
        require(direction.length == 4)
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(direction.toByteArray(Charsets.US_ASCII))
        buf.putLong(seq.toLong())
        return buf.array()
    }

    fun makeOpticalNonce(isManifest: Boolean, segmentIndex: UInt, attempt: UInt = 0u): ByteArray {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        buf.put(0x4f.toByte())
        buf.put(0x50.toByte())
        buf.put((if (isManifest) 0x4d else 0x53).toByte())
        buf.put(0x01.toByte())
        buf.putInt(segmentIndex.toInt())
        buf.putInt(attempt.toInt())
        return buf.array()
    }

    fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, ciphertextAndTag: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextAndTag)
    }

    fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            append("%02x".format(b.toInt() and 0xff))
        }
    }

    fun fromHex(hex: String): ByteArray {
        val clean = hex.trim().lowercase()
        require(clean.length % 2 == 0) { "Odd hex string length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
