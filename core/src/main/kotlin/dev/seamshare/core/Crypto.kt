package dev.seamshare.core

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECParameterSpec
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.crypto.KeyAgreement as JcaKeyAgreement

private val SECRET_CONTEXT = SECRET_LABEL.toByteArray(Charsets.UTF_8)

/** One ECDH P-256 key pair per pairing attempt. */
class KeyAgreement {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    /** Base64 X.509 encoding of this side's public key. */
    val publicKeyB64: String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    /**
     * SHA-256(ECDH shared secret || "seamshare-v1"), 32 bytes. Throws [IllegalArgumentException]
     * or a [java.security.GeneralSecurityException] when the peer's key is malformed or not a
     * P-256 key ([decodePeerPublicKey]).
     */
    fun secretWith(peerPublicKeyB64: String): ByteArray = secretWith(decodePeerPublicKey(peerPublicKeyB64))

    /** As [secretWith], for a key already decoded by [decodePeerPublicKey]. */
    internal fun secretWith(peerKey: PublicKey): ByteArray {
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

/** The curve parameters of P-256, read once from a key the platform made for that curve. */
private val P256: ECParameterSpec by lazy {
    KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        (generateKeyPair().public as ECPublicKey).params
    }
}

/**
 * The peer's public key from its standard Base64 X.509 encoding. Cheap (no key agreement): the
 * server runs it before generating a key pair of its own. Throws [IllegalArgumentException] for
 * malformed Base64 or a key on any other curve, and a [java.security.GeneralSecurityException]
 * for anything that is not an EC public key.
 */
internal fun decodePeerPublicKey(b64: String): PublicKey {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(b64)))
    val params = (key as? ECPublicKey)?.params ?: throw IllegalArgumentException("not an EC key")
    val p256 = P256
    if (params.curve != p256.curve || params.order != p256.order || params.generator != p256.generator) {
        throw IllegalArgumentException("not a P-256 key")
    }
    return key
}

object Signer {
    private const val ALGORITHM = "HmacSHA256"

    /** Base64 HMAC-SHA256 over "$id\n$ts\n$nonce\n$metaB64". */
    fun sign(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String): String =
        Base64.getEncoder().encodeToString(mac(secret, id, ts, nonce, metaB64))

    /**
     * Constant-time check of [sig]; returns false (does not throw) for malformed base64. Throws
     * [IllegalArgumentException] for an empty [secret], which no pairing ever produces (secrets
     * are 32 bytes).
     */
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
