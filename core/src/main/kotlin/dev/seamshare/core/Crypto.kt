package dev.seamshare.core

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.crypto.KeyAgreement as JcaKeyAgreement

private val SECRET_CONTEXT = "seamshare-v1".toByteArray(Charsets.UTF_8)

/** One ECDH P-256 key pair per pairing attempt. */
class KeyAgreement {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    /** Base64 X.509 encoding of this side's public key. */
    val publicKeyB64: String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    /** SHA-256(ECDH shared secret || "seamshare-v1"), 32 bytes. */
    fun secretWith(peerPublicKeyB64: String): ByteArray {
        val peerKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(peerPublicKeyB64)))
        val shared = JcaKeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(peerKey, true)
            generateSecret()
        }
        return MessageDigest.getInstance("SHA-256").run {
            update(shared)
            update(SECRET_CONTEXT)
            digest()
        }
    }
}

object Signer {
    private const val ALGORITHM = "HmacSHA256"

    /** Base64 HMAC-SHA256 over "$id\n$ts\n$nonce\n$metaB64". */
    fun sign(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String): String =
        Base64.getEncoder().encodeToString(mac(secret, id, ts, nonce, metaB64))

    /** Constant-time check of [sig]; returns false (never throws) for malformed base64. */
    fun verify(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String, sig: String): Boolean {
        val given = try {
            Base64.getDecoder().decode(sig)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return MessageDigest.isEqual(mac(secret, id, ts, nonce, metaB64), given)
    }

    private fun mac(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String): ByteArray =
        Mac.getInstance(ALGORITHM).run {
            init(SecretKeySpec(secret, ALGORITHM))
            doFinal("$id\n$ts\n$nonce\n$metaB64".toByteArray(Charsets.UTF_8))
        }
}
