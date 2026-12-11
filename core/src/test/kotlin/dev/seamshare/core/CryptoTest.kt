package dev.seamshare.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CryptoTest {
    @Test
    fun bothSidesDeriveSameSecret() {
        val a = KeyAgreement()
        val b = KeyAgreement()
        assertArrayEquals(a.secretWith(b.publicKeyB64), b.secretWith(a.publicKeyB64))
        assertEquals(32, a.secretWith(b.publicKeyB64).size)
    }

    @Test
    fun signatureVerifies() {
        val s = ByteArray(32) { 7 }
        val sig = Signer.sign(s, "id", 1000, "n", "m")
        assertTrue(Signer.verify(s, "id", 1000, "n", "m", sig))
    }

    @Test
    fun anyChangedFieldFails() {
        val s = ByteArray(32) { 7 }
        val sig = Signer.sign(s, "id", 1000, "n", "m")
        assertFalse(Signer.verify(s, "id2", 1000, "n", "m", sig), "changed id")
        assertFalse(Signer.verify(s, "id", 1001, "n", "m", sig), "changed ts")
        assertFalse(Signer.verify(s, "id", 1000, "n2", "m", sig), "changed nonce")
        assertFalse(Signer.verify(s, "id", 1000, "n", "m2", sig), "changed meta")
        assertFalse(Signer.verify(ByteArray(32) { 8 }, "id", 1000, "n", "m", sig), "changed secret")
    }

    @Test
    fun garbageSignatureFailsWithoutThrowing() {
        assertFalse(Signer.verify(ByteArray(32), "id", 1, "n", "m", "!!not base64"))
    }
}
